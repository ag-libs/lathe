package io.github.aglibs.lathe.server.module;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.server.workspace.WorkspaceManifest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class WorkspaceModuleRegistry implements AutoCloseable {

  private static final Logger LOG = Logger.getLogger(WorkspaceModuleRegistry.class.getName());

  private final CompilationAdmission compilationAdmission;
  // Where every worker completes its results: the server's event loop.
  private final Executor delivery;
  private final List<ModuleSourceConfig> moduleSources;
  // Modules the server's JDK cannot check as their build does, left out of moduleSources so no
  // compile, search or write reaches them (WS-46).
  private final List<JdkSupport.Mismatch> unsupportedJdks;
  private final Map<Path, ModuleSourceConfig> configsByOutput;
  private final Map<String, CompilationWorker> workers = new HashMap<>();
  private final CompilationWorker externalWorker;

  private WorkspaceModuleRegistry(
      final List<ModuleSourceConfig> moduleSources,
      final List<JdkSupport.Mismatch> unsupportedJdks,
      final WorkspaceManifest manifest,
      final Executor delivery) {
    this.compilationAdmission =
        new CompilationAdmission(Runtime.getRuntime().availableProcessors());
    this.delivery = delivery;
    this.moduleSources = moduleSources;
    this.unsupportedJdks = unsupportedJdks;
    this.configsByOutput =
        moduleSources.stream()
            .collect(
                Collectors.toUnmodifiableMap(
                    ModuleSourceConfig::latheClassesDir,
                    config -> config,
                    (first, ignored) -> first));
    this.externalWorker = CompilationWorker.external(manifest, compilationAdmission, delivery);
  }

  public static WorkspaceModuleRegistry empty(final Executor delivery) {
    return new WorkspaceModuleRegistry(List.of(), List.of(), WorkspaceManifest.empty(), delivery);
  }

  // Module by module, main, then test, then any other tree by name: a file two trees' roots hold (a
  // Gradle test suite sharing test's folder) belongs to the first, the same on every scan.
  private static final Comparator<Path> TREE_ORDER =
      Comparator.comparing(Path::getParent)
          .thenComparingInt(WorkspaceModuleRegistry::treeRank)
          .thenComparing(Path::getFileName);

  private static int treeRank(final Path paramsFile) {
    final String tree = LatheLayout.paramsSourceTree(paramsFile);
    if (LatheLayout.CLASSES_DIR.equals(tree)) {
      return 0;
    }

    return LatheLayout.TEST_CLASSES_DIR.equals(tree) ? 1 : 2;
  }

  public static WorkspaceModuleRegistry scan(
      final Path workspaceRoot, final WorkspaceManifest manifest, final Executor delivery) {
    final var latheDir = workspaceRoot.resolve(LatheLayout.LATHE_DIR);
    if (!Files.isDirectory(latheDir)) {
      LOG.warning(() -> "[workspace] .lathe/ not found at %s".formatted(workspaceRoot));
      return new WorkspaceModuleRegistry(List.of(), List.of(), manifest, delivery);
    }

    final var moduleSources = new ArrayList<ModuleSourceConfig>();
    try {
      for (final var paramsFile :
          FileUtil.walkFiles(latheDir, LatheLayout::isParamsFile).stream()
              .sorted(TREE_ORDER)
              .toList()) {
        final Path moduleRel = latheDir.relativize(paramsFile.getParent());
        if (isNestedWorkspace(workspaceRoot, moduleRel)) {
          LOG.fine(() -> "[workspace] %s ignored — nested workspace".formatted(moduleRel));
          continue;
        }

        try {
          moduleSources.add(
              ModuleSourceConfig.load(
                  paramsFile, paramsFile.getParent(), manifest.reactorRewrite()));
        } catch (final IOException e) {
          LOG.log(Level.WARNING, e, () -> "[workspace] failed to load %s".formatted(paramsFile));
        }
      }
    } catch (final IOException e) {
      LOG.log(Level.WARNING, e, () -> "[workspace] scan failed");
    }

    final int serverFeature = Runtime.version().feature();
    final List<JdkSupport.Mismatch> unsupported =
        moduleSources.stream()
            .map(config -> JdkSupport.check(config, serverFeature))
            .flatMap(Optional::stream)
            .toList();
    LOG.info(
        () ->
            "[workspace] loaded %d module source config(s) to analyze from %s"
                .formatted(moduleSources.size() - unsupported.size(), workspaceRoot));
    if (!unsupported.isEmpty()) {
      LOG.warning(
          () ->
              "[workspace] %d module(s) need a newer JDK than the server's %d and are not analyzed: %s"
                  .formatted(
                      unsupported.size(),
                      serverFeature,
                      unsupported.stream()
                          .map(mismatch -> mismatch.module().moduleDir().toString())
                          .toList()));
    }

    final Set<ModuleSourceConfig> left =
        unsupported.stream().map(JdkSupport.Mismatch::module).collect(Collectors.toSet());
    return new WorkspaceModuleRegistry(
        moduleSources.stream().filter(config -> !left.contains(config)).toList(),
        unsupported,
        manifest,
        delivery);
  }

  // A module whose source dir sits under a directory that has its own .lathe/ belongs to a nested
  // workspace (a git worktree or checkout under the repo) — its params leak into this .lathe/ when
  // a build runs inside it. Only an ancestor .lathe/ marks a nested workspace; a .lathe/ at the
  // module's own dir is a stray and does not disqualify a real module.
  private static boolean isNestedWorkspace(final Path workspaceRoot, final Path moduleRel) {
    Path dir = workspaceRoot.resolve(moduleRel).getParent();
    while (dir != null && dir.startsWith(workspaceRoot) && !dir.equals(workspaceRoot)) {
      if (Files.isDirectory(dir.resolve(LatheLayout.LATHE_DIR))) {
        return true;
      }

      dir = dir.getParent();
    }
    return false;
  }

  public List<ModuleSourceConfig> allConfigs() {
    return moduleSources;
  }

  public Optional<ModuleSourceConfig> moduleSourceFor(final Path filePath) {
    return moduleSources.stream().filter(module -> holds(module, filePath)).findFirst();
  }

  public List<JdkSupport.Mismatch> unsupportedJdks() {
    return unsupportedJdks;
  }

  // The module holding the file when the server's JDK cannot check it, and why.
  public Optional<JdkSupport.Mismatch> unsupportedJdkFor(final Path filePath) {
    return unsupportedJdks.stream()
        .filter(mismatch -> holds(mismatch.module(), filePath))
        .findFirst();
  }

  private static boolean holds(final ModuleSourceConfig module, final Path filePath) {
    return module.sourceRoots().stream().anyMatch(filePath::startsWith)
            && !module.leavesOut(filePath)
        || filePath.startsWith(module.generatedSourcesDir());
  }

  // The tree whose roots hold the file but whose compile leaves it out (its own <excludes>): the
  // build never compiles it, so neither does Lathe.
  public Optional<ModuleSourceConfig> leavingOut(final Path filePath) {
    return moduleSources.stream().filter(module -> module.leavesOut(filePath)).findFirst();
  }

  // The worker of the module whose sources hold the file.
  public Optional<CompilationWorker> moduleWorkerFor(final Path filePath) {
    return moduleSourceFor(filePath).map(this::workerFor);
  }

  public List<Path> allSourceRoots() {
    return moduleSources.stream().flatMap(m -> m.searchRoots().stream()).toList();
  }

  // Every tree's search roots, the file's own tree first, then the trees it compiles against: a
  // source lookup takes the first root holding a class, so a class two trees declare (two Gradle
  // source sets of one module can) resolves to the one the file's compile sees.
  public List<Path> sourceRootsFor(final Path filePath) {
    final Optional<ModuleSourceConfig> asking = moduleSourceFor(filePath);
    if (asking.isEmpty()) {
      return allSourceRoots();
    }

    return Stream.concat(
            visibleConfigs(asking.get()).stream().flatMap(config -> config.searchRoots().stream()),
            allSourceRoots().stream())
        .distinct()
        .toList();
  }

  // Keep the captured path order: two dependencies may provide the same binary name.
  public List<ModuleSourceConfig> visibleConfigs(final ModuleSourceConfig asking) {
    final var ordered = new LinkedHashSet<ModuleSourceConfig>();
    ordered.add(asking);
    final List<Path> paths =
        Stream.concat(asking.remappedClasspath().stream(), asking.remappedModulepath().stream())
            .toList();
    for (final Path path : paths) {
      final ModuleSourceConfig config = configsByOutput.get(path);
      if (config != null) {
        ordered.add(config);
      }
    }

    return List.copyOf(ordered);
  }

  public CompilationWorker workerFor(final ModuleSourceConfig config) {
    return workers.computeIfAbsent(
        key(config), key -> CompilationWorker.module(config, compilationAdmission, delivery));
  }

  public CompilationWorker externalWorker() {
    return externalWorker;
  }

  // Releases every session idle for at least idleMs but those of the modules in keep; returns how
  // many it released.
  public int releaseSessions(final Set<ModuleSourceConfig> keep, final long idleMs) {
    final Set<CompilationWorker> kept =
        keep.stream()
            .map(config -> workers.get(key(config)))
            .filter(Objects::nonNull)
            .collect(Collectors.toUnmodifiableSet());
    final List<CompilationWorker> idle =
        allWorkers().filter(worker -> !kept.contains(worker) && worker.idleFor(idleMs)).toList();
    idle.forEach(CompilationWorker::releaseSession);
    return idle.size();
  }

  // A cheap check before working out which modules have open documents.
  public boolean hasSessionIdleFor(final long idleMs) {
    return allWorkers().anyMatch(worker -> worker.idleFor(idleMs));
  }

  // Test seam, on the event loop: completes there once no worker has a request queued or a result
  // undelivered, again until the results delivered meanwhile start no more requests.
  public CompletableFuture<Void> drained() {
    final long before = submitted();
    return CompletableFuture.allOf(
            allWorkers().map(CompilationWorker::drained).toArray(CompletableFuture[]::new))
        .thenCompose(
            done -> submitted() == before ? CompletableFuture.completedFuture(null) : drained());
  }

  private long submitted() {
    return allWorkers().mapToLong(CompilationWorker::submitted).sum();
  }

  private Stream<CompilationWorker> allWorkers() {
    return Stream.concat(workers.values().stream(), Stream.of(externalWorker));
  }

  private static String key(final ModuleSourceConfig config) {
    return config.latheClassesDir().toString();
  }

  public void dropFromAllCaches(final String uri) {
    for (final var w : workers.values()) {
      w.dropFromCache(uri);
    }
    externalWorker.dropFromCache(uri);
  }

  // Closes every worker once the work queued on it is done; done when all have closed.
  public CompletableFuture<Void> closeAsync() {
    final var closeFutures =
        allWorkers().map(CompilationWorker::closeAsync).toArray(CompletableFuture[]::new);
    workers.clear();
    return CompletableFuture.allOf(closeFutures);
  }

  @Override
  public void close() {
    closeAsync().join();
  }
}
