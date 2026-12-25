package io.github.aglibs.lathe.server;

import io.github.aglibs.lathe.core.CompiledStamps;
import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.IOUtil;
import io.github.aglibs.lathe.core.Json;
import io.github.aglibs.lathe.core.schema.ContentFingerprint;
import io.github.aglibs.lathe.core.typeindex.ClassFileTypeScanner;
import io.github.aglibs.lathe.server.module.ModuleSourceConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

// Before a run: compiles the unchanged callers of changed sources again, as the build does. A pass
// writes only the sources that changed, and a caller that still compiles may not still link (a
// parameter's type widened), or hold an old value (a constant javac copied into it), so the run
// would fail where the build passes, or pass where it fails.
final class CallerRebuild {

  private static final Logger LOG = Logger.getLogger(CallerRebuild.class.getName());
  // The attribute, named in the class's constant pool, of a field whose value javac copies.
  private static final String CONSTANT_VALUE = "ConstantValue";

  private final ServerEventLoop eventLoop;
  private final WorkspaceState state;
  private final ReactorTypeIndex reactorIndex;
  private final WritePass writePass;
  private final ChangeVerifier verifier;
  // One at a time: a second run's finds the modules they share done, so it writes no class the
  // first one's JVM is reading.
  private CompletableFuture<?> last = CompletableFuture.completedFuture(null);

  CallerRebuild(
      final ServerEventLoop eventLoop,
      final WorkspaceState state,
      final ReactorTypeIndex reactorIndex,
      final WritePass writePass,
      final ChangeVerifier verifier) {
    this.eventLoop = eventLoop;
    this.state = state;
    this.reactorIndex = reactorIndex;
    this.writePass = writePass;
    this.verifier = verifier;
  }

  // For a run of the module: the callers in it and the modules it depends on. Completes with the
  // first error of a caller that no longer compiles.
  CompletableFuture<Optional<String>> beforeRun(final Path moduleDir) {
    eventLoop.checkOnLoop();
    final CompletableFuture<Optional<String>> rebuilt =
        last.handle((done, error) -> null).thenCompose(done -> rebuild(moduleDir));
    last = rebuilt;
    return rebuilt;
  }

  private CompletableFuture<Optional<String>> rebuild(final Path moduleDir) {
    // A build compiles the callers itself, and another server's pass may take minutes: the run
    // goes ahead on the classes there are, as it does then for a changed source.
    if (writePass.reactorBuildInProgress() || writePass.waitingForWriteLock()) {
      return CompletableFuture.completedFuture(Optional.empty());
    }

    final Set<Path> reach = verifier.moduleReach(moduleDir);
    final var trees = Trees.read(state, reach);
    final Map<ModuleSourceConfig, Set<Path>> changedFor = changedFor(trees);
    if (changedFor.isEmpty()) {
      return CompletableFuture.completedFuture(Optional.empty());
    }

    final Map<Path, Set<Path>> callers =
        callers(
            changedFor.values().stream().flatMap(Set::stream).collect(Collectors.toSet()), reach);
    final Set<Path> outdated =
        changedFor.entrySet().stream()
            .flatMap(
                tree ->
                    tree.getValue().stream()
                        .flatMap(source -> callers.get(source).stream())
                        .filter(caller -> isIn(tree.getKey(), caller)))
            .collect(Collectors.toUnmodifiableSet());
    final var constants = new HashMap<Path, ContentFingerprint>();
    final CompletableFuture<Optional<String>> rebuilt =
        write(outdated, reach, constants)
            .thenApply(
                complete -> {
                  final Optional<String> failing = verifier.failingInModule(moduleDir);
                  if (complete && failing.isEmpty()) {
                    record(trees, changedFor, constants);
                  }

                  return failing;
                });
    CompletableFuture.delayedExecutor(
            WritePass.OTHER_SERVER_GRACE_MS, TimeUnit.MILLISECONDS, eventLoop::execute)
        .execute(
            () -> {
              if (writePass.waitingForWriteLock()) {
                rebuilt.complete(Optional.empty());
              }
            });
    return rebuilt;
  }

  // The trees with classes compiled against another version of a source they can see than it has
  // now, with those sources.
  private Map<ModuleSourceConfig, Set<Path>> changedFor(final Trees trees) {
    final var changedFor = new HashMap<ModuleSourceConfig, Set<Path>>();
    trees
        .records()
        .forEach(
            (tree, record) -> {
              final Set<Path> changed =
                  trees.versions().entrySet().stream()
                      .filter(
                          source ->
                              !source
                                  .getValue()
                                  .equals(
                                      record
                                          .compiledAgainst()
                                          .getOrDefault(
                                              trees.key(source.getKey()),
                                              trees.asBuilt().get(source.getKey()))))
                      .map(Map.Entry::getKey)
                      .filter(source -> verifier.reach(source).contains(tree.moduleDir()))
                      .collect(Collectors.toUnmodifiableSet());
              if (!changed.isEmpty()) {
                changedFor.put(tree, changed);
              }
            });
    return Map.copyOf(changedFor);
  }

  // A caller's own constant may be made of the one that changed: its callers hold the old value
  // too, so they follow, until no constant changes. constants gathers those sources, with their
  // classes. Completes with whether every caller was written: a reload ends a pass early, and an
  // open rename holds its files back.
  private CompletableFuture<Boolean> write(
      final Set<Path> callers,
      final Set<Path> reach,
      final Map<Path, ContentFingerprint> constants) {
    // Only a source with classes has old ones: one the build cannot compile either has none.
    final Set<Path> compiled =
        callers.stream()
            .filter(caller -> !classFiles(caller).isEmpty())
            .collect(Collectors.toUnmodifiableSet());
    if (compiled.isEmpty()) {
      return CompletableFuture.completedFuture(true);
    }

    LOG.fine(() -> "[callers] compiling %d unchanged caller(s) again".formatted(compiled.size()));
    final Map<Path, ContentFingerprint> before = constantClasses(compiled);
    final long generation = writePass.generation();
    return eventLoop
        .rejoin(writePass.writeReported(compiled))
        // A write that brought classes tries earlier failures again, in a pass of its own.
        .thenCompose(written -> eventLoop.rejoin(writePass.lastRequested()))
        .thenCompose(
            settled -> {
              if (writePass.generation() != generation || writePass.awaitsWrite(compiled)) {
                return CompletableFuture.completedFuture(false);
              }

              final Map<Path, ContentFingerprint> changed =
                  constantClasses(before.keySet()).entrySet().stream()
                      .filter(source -> !source.getValue().equals(before.get(source.getKey())))
                      .collect(
                          Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
              constants.putAll(changed);
              return write(
                  callers(changed.keySet(), reach).values().stream()
                      .flatMap(Set::stream)
                      .collect(Collectors.toUnmodifiableSet()),
                  reach,
                  constants);
            });
  }

  // Each source that declares a constant, with one fingerprint of its classes.
  private Map<Path, ContentFingerprint> constantClasses(final Set<Path> sources) {
    final var bySource = new HashMap<Path, ContentFingerprint>();
    for (final Path source : sources) {
      final List<Path> classes = classFiles(source);
      if (classes.stream()
          .anyMatch(file -> ClassFileTypeScanner.constantStrings(file).contains(CONSTANT_VALUE))) {
        final String fingerprints =
            classes.stream()
                .sorted()
                .map(file -> IOUtil.unchecked(() -> FileUtil.fingerprint(file)).toString())
                .collect(Collectors.joining());
        bySource.put(source, ContentFingerprint.of(fingerprints.getBytes(StandardCharsets.UTF_8)));
      }
    }

    return Map.copyOf(bySource);
  }

  private List<Path> classFiles(final Path source) {
    return state.registry().moduleSourceFor(source).stream()
        .flatMap(
            config ->
                ClassOutputs.classNamesOf(config, source).stream()
                    .map(name -> classFile(config, name)))
        .toList();
  }

  private static Path classFile(final ModuleSourceConfig config, final String binaryName) {
    return config.latheClassesDir().resolve("%s.class".formatted(binaryName.replace('.', '/')));
  }

  // Each source's Java callers in the modules of the run: also those that name only a subtype they
  // reach its members through, and the subtypes.
  private Map<Path, Set<Path>> callers(final Set<Path> sources, final Set<Path> reach) {
    final Map<Path, Set<Path>> withSubtypes =
        sources.stream()
            .collect(Collectors.toUnmodifiableMap(source -> source, this::withSubtypes));
    final Map<Path, List<Path>> referrers =
        verifier.referrersOf(
            withSubtypes.values().stream().flatMap(Set::stream).distinct().toList(),
            reach::contains);
    return withSubtypes.entrySet().stream()
        .collect(
            Collectors.toUnmodifiableMap(
                Map.Entry::getKey,
                entry ->
                    Stream.concat(
                            entry.getValue().stream(),
                            entry.getValue().stream()
                                .flatMap(file -> referrers.getOrDefault(file, List.of()).stream()))
                        .distinct()
                        .filter(file -> !file.equals(entry.getKey()) && isSourceIn(reach, file))
                        .collect(Collectors.toUnmodifiableSet())));
  }

  private boolean isSourceIn(final Set<Path> reach, final Path file) {
    return FileUtil.isJavaFile(file)
        && state
            .registry()
            .moduleSourceFor(file)
            .filter(config -> reach.contains(config.moduleDir()) && !config.isGenerated(file))
            .isPresent();
  }

  private boolean isIn(final ModuleSourceConfig config, final Path file) {
    return state.registry().moduleSourceFor(file).filter(config::equals).isPresent();
  }

  private Set<Path> withSubtypes(final Path source) {
    final var files = new LinkedHashSet<>(Set.of(source));
    final var seen = new HashSet<String>();
    final var queue =
        new ArrayDeque<>(
            state
                .registry()
                .moduleSourceFor(source)
                .map(config -> ClassOutputs.classNamesOf(config, source))
                .orElse(Set.of()));
    while (!queue.isEmpty()) {
      final String type = queue.poll();
      if (!seen.add(type)) {
        continue;
      }

      for (final ReactorTypeIndex.Declaration subtype : reactorIndex.subtypes(type)) {
        final String name = subtype.entry().binaryName();
        queue.add(name);
        final Path classFile = classFile(subtype.owner(), name);
        if (Files.exists(classFile)) {
          ClassOutputs.sourceOf(subtype.owner(), classFile).ifPresent(files::add);
        }
      }
    }

    return files;
  }

  private static void record(
      final Trees trees,
      final Map<ModuleSourceConfig, Set<Path>> changedFor,
      final Map<Path, ContentFingerprint> constants) {
    trees
        .records()
        .forEach(
            (tree, record) -> {
              final var against = new HashMap<>(record.compiledAgainst());
              changedFor
                  .getOrDefault(tree, Set.of())
                  .forEach(source -> against.put(trees.key(source), trees.versions().get(source)));
              final var own = new HashMap<>(record.constants());
              constants.forEach(
                  (source, classes) -> {
                    final Version version = trees.versions().get(source);
                    if (version == null) {
                      return;
                    }

                    against.put(trees.key(source), new Version(version.content(), classes));
                    if (trees.owners().get(source).equals(tree)) {
                      own.put(trees.key(source), classes);
                    }
                  });
              new CallerRecord(against, own).writeIfChanged(tree, record);
            });
  }

  // A source as its class was last written: its content, and its classes when a constant of theirs
  // changed with another source's (null otherwise).
  private record Version(ContentFingerprint content, ContentFingerprint constants) {}

  // What the server compiled a tree's unchanged callers against, by workspace-relative source: one
  // it does not name is as built. And the tree's own sources whose constants changed under them.
  // A file of the server's own: a build leaves it, and at worst callers are compiled once more.
  private record CallerRecord(
      Map<String, Version> compiledAgainst, Map<String, ContentFingerprint> constants) {
    CallerRecord {
      compiledAgainst = compiledAgainst != null ? Map.copyOf(compiledAgainst) : Map.of();
      constants = constants != null ? Map.copyOf(constants) : Map.of();
    }

    static CallerRecord read(final ModuleSourceConfig tree) {
      final Path file = file(tree);
      if (Files.notExists(file)) {
        return new CallerRecord(Map.of(), Map.of());
      }

      try {
        return Json.read(file, CallerRecord.class);
      } catch (final IOException | RuntimeException e) {
        LOG.log(Level.WARNING, e, () -> "[callers] %s not read".formatted(file));
        return new CallerRecord(Map.of(), Map.of());
      }
    }

    void writeIfChanged(final ModuleSourceConfig tree, final CallerRecord before) {
      if (equals(before)) {
        return;
      }

      final Path file = file(tree);
      try {
        FileUtil.writeAtomically(file.getParent(), file, Json.toJson(this), false);
      } catch (final IOException e) {
        LOG.log(Level.WARNING, e, () -> "[callers] %s not written".formatted(file));
      }
    }

    private static Path file(final ModuleSourceConfig tree) {
      return tree.moduleDir().resolve("lsp-callers-%s.json".formatted(tree.sourceTree()));
    }
  }

  // The source trees of a run, as they were when its rebuild started.
  private record Trees(
      Path root,
      Map<ModuleSourceConfig, CallerRecord> records,
      Map<Path, ModuleSourceConfig> owners,
      Map<Path, Version> versions,
      Map<Path, Version> asBuilt) {

    static Trees read(final WorkspaceState state, final Set<Path> reach) {
      final var trees =
          new Trees(
              state.root(), new HashMap<>(), new HashMap<>(), new HashMap<>(), new HashMap<>());
      state.registry().allConfigs().stream()
          .filter(config -> reach.contains(config.moduleDir()) && !config.externalOutput())
          .forEach(trees::add);
      return trees;
    }

    // A tree with no built record (OpenJDK) cannot tell what changed.
    private void add(final ModuleSourceConfig tree) {
      final CallerRecord record = CallerRecord.read(tree);
      records.put(tree, record);
      final Map<Path, ContentFingerprint> built =
          CompiledStamps.loadBuilt(tree.moduleDir(), tree.sourceTree());
      final List<Path> roots =
          tree.sourceRoots().stream().filter(root -> !tree.isGenerated(root)).toList();
      if (built.isEmpty() || roots.isEmpty()) {
        return;
      }

      CompiledStamps.load(tree.moduleDir(), tree.sourceTree())
          .forEach(
              (rel, stamp) -> {
                if (stamp.content() == null) {
                  return;
                }

                final Path source =
                    roots.stream()
                        .map(root -> root.resolve(rel))
                        .filter(file -> roots.size() == 1 || Files.exists(file))
                        .findFirst()
                        .orElseGet(() -> roots.get(0).resolve(rel));
                owners.put(source, tree);
                versions.put(
                    source, new Version(stamp.content(), record.constants().get(key(source))));
                asBuilt.put(source, new Version(built.get(rel), null));
              });
    }

    String key(final Path source) {
      return FileUtil.slashed(root.relativize(source));
    }
  }
}
