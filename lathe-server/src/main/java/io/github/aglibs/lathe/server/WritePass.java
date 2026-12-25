package io.github.aglibs.lathe.server;

import io.github.aglibs.lathe.analysis.BatchWrite;
import io.github.aglibs.lathe.analysis.TransientSource;
import io.github.aglibs.lathe.core.CompiledStamps;
import io.github.aglibs.lathe.core.IOUtil;
import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.LatheLock;
import io.github.aglibs.lathe.core.LatheUri;
import io.github.aglibs.lathe.core.Stopwatch;
import io.github.aglibs.lathe.core.schema.ContentFingerprint;
import io.github.aglibs.lathe.core.schema.SourceStamp;
import io.github.aglibs.lathe.server.files.ServerFiles;
import io.github.aglibs.lathe.server.module.ModuleSourceConfig;
import io.github.aglibs.lathe.server.module.WorkspaceModuleGraph;
import io.github.aglibs.validcheck.ValidCheck;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DiagnosticTag;
import org.eclipse.lsp4j.Position;

// Keeps .lathe/ current with the sources on disk: each pass scans the source trees for files whose
// content differs from what was last compiled into the mirror, compiles them there tree by tree in
// dependency order, records their stamps, and copies changed resources. One pass at a time, under
// .lathe/'s write lock (shared with any other Lathe server on the workspace). Event-loop state; the
// compiles run on the module workers.
final class WritePass {

  private static final Logger LOG = Logger.getLogger(WritePass.class.getName());

  private static final long DEFAULT_SCAN_INTERVAL_MS = 2_000L;
  private static final String WRITE_LOCK_KEY = "write-lock";
  // javac's code for the error -Werror adds when a compile has warnings.
  private static final String WERROR_CODE = "compiler.err.warnings.and.werror";
  // Error Prone's javac codes, its findings' messages led by the check's name in brackets, and the
  // checks that report an unused declaration, as the analysis's unused hint does (EG-125).
  private static final Set<String> ERROR_PRONE_CODES =
      Set.of("compiler.err.error.prone", "compiler.warn.error.prone", "compiler.note.error.prone");
  private static final Set<String> ERROR_PRONE_UNUSED_CHECKS =
      Set.of("[UnusedVariable]", "[UnusedMethod]");
  // javac's own errors, which an analysis compile finds too, and an annotation processor's, which
  // only a write does.
  // A failed write's error when the file had none of its own: another file of the write failed it.
  private static final String NO_CLASS_WRITTEN = "no class was written";
  private static final String JAVAC_ERROR_PREFIX = "compiler.err.";
  private static final String PROCESSOR_ERROR_CODE = "compiler.err.proc.messager";
  // An annotation processor's findings, of any kind: only a write runs processors.
  private static final Set<String> PROCESSOR_CODES =
      Set.of(PROCESSOR_ERROR_CODE, "compiler.warn.proc.messager", "compiler.note.proc.messager");
  // Long enough for another server's pass after a save; a query waits no longer than this for it.
  static final long OTHER_SERVER_GRACE_MS = 2_000;
  // How often a pass that a query waits on tries the write lock again, as LatheLock's own wait.
  private static final long QUERY_LOCK_RETRY_MS = 100;

  // What a pass needs from the session that owns the open documents.
  // heldByEditor: an open document whose buffer, not the disk, is the truth (an editor's; the
  // engine's documents follow the disk). reread: files changed on disk that the session's
  // documents follow. refreshOpenFiles: re-analyze the open files of these module dirs.
  // keepDiagnostics: what a write reported that analysis cannot (processor, plugin findings).
  // renameMembers: files a rename is applying now, written together when it commits.
  record Hooks(
      Predicate<String> heldByEditor,
      Consumer<List<Path>> reread,
      Consumer<Set<Path>> refreshOpenFiles,
      BiConsumer<List<TransientSource>, BatchWrite> keepDiagnostics,
      Supplier<Set<Path>> renameMembers) {

    Hooks {
      ValidCheck.check()
          .notNull(heldByEditor, "heldByEditor")
          .notNull(reread, "reread")
          .notNull(refreshOpenFiles, "refreshOpenFiles")
          .notNull(keepDiagnostics, "keepDiagnostics")
          .notNull(renameMembers, "renameMembers")
          .validate();
    }
  }

  private final ServerEventLoop eventLoop;
  private final WorkspaceState state;
  private final ReactorTypeIndex reactorIndex;
  private final ProgressReporter progressReporter;
  private final Hooks hooks;
  private final ResourceMirror resourceMirror;
  // Stale sources and their mtimes seen on the previous tick. An outside change is written only
  // once its mtime has held across two ticks, so a file mid-write is left to settle first.
  private Map<Path, Long> pendingStale = Map.of();
  // Sources whose last compile emitted no class (a compile error), with the mtime compiled and the
  // first error. Not retried alone until edited; they join their tree's next write, and a write
  // upstream lets them try again.
  private final Map<Path, FailedWrite> failedCompiles = new HashMap<>();
  // The callers the last writeCallers asked for, and which of them failed since: they did not
  // change
  // themselves, so the pass after theirs takes their failure for one a build has settled.
  private Set<Path> callersWritten = Set.of();
  private final Map<Path, FailedWrite> callerFailures = new HashMap<>();
  // The write pass: one at a time. A request while one runs is answered by the next pass, started
  // when this one ends; eager if any request for it was. A reload bumps the generation, so a pass
  // started before it stops writing.
  private CompletableFuture<List<Path>> runningPass;
  private CompletableFuture<List<Path>> nextPass;
  private boolean nextPassEager;
  // The running pass's hold on .lathe/'s write lock, which another Lathe server on this workspace
  // (an editor's and an agent's) takes for its passes too.
  private Closeable writeLock;
  // The next attempt of a pass waiting for another server to release the write lock; null when
  // none waits.
  private Runnable writeLockRetry;
  // Since a query began waiting on that pass; null when none waits. Past the grace the query has
  // answered, so the pass goes back to trying at the scan pace.
  private Stopwatch queryWaiting;
  // Each source tree's stamps as this server last knew them, its own writes included: stamps that
  // differ at the next pass were written by another server on the workspace (or a build).
  private final Map<ModuleSourceConfig, Map<Path, SourceStamp>> stampsSeen = new HashMap<>();
  private long passGeneration;
  // What the passes owe once none is left to run: the module dirs whose open files to re-analyze,
  // and a reactor type index rebuild. Deferred while another pass is requested, so a `:wa` burst
  // analyzes each open file once and rebuilds the index (~200ms on a large reactor) once.
  private final Set<Path> refreshScope = new HashSet<>();
  // Per module dir, how many passes changed what its sources compile against: its own classes, a
  // module's it depends on, or its failed files. Bumped as the pass records the change, before the
  // refresh it may defer to a later pass, so a query never takes an older compile for current.
  private final Map<Path, Long> moduleGenerations = new HashMap<>();
  // Files the editor saved or the MCP engine wrote, each with the number of its latest report: the
  // pass writes them without waiting for them to settle, while a build holds the reactor lock, and
  // even when their mtime equals their stamp -- the writer said they changed. A file leaves once
  // written, unless reported again after its content was read.
  private final Map<Path, Long> reported = new HashMap<>();
  // Files the pass wrote since a verify_change last took them, reported or caught up from disk: the
  // write stamps them, so verify_change's own stale scan would not list them. At most every source.
  private final Set<Path> writtenSinceVerify = new HashSet<>();
  // The lombok.config files over the source roots (in a directory from one up to the workspace
  // root) when the workspace loaded, with their mtimes as the last pass saw them, 0 once deleted;
  // null until the first pass after a load finds them.
  private Map<Path, Long> lombokConfigMtimes;
  // Sources below a lombok.config edited since the build: their classes change though their text
  // is what the build compiled, so verify_change counts them as changed.
  private final Set<Path> lombokChangedSources = new HashSet<>();
  private long reportCount;

  WritePass(
      final ServerEventLoop eventLoop,
      final WorkspaceState state,
      final ReactorTypeIndex reactorIndex,
      final ProgressReporter progressReporter,
      final Hooks hooks,
      final ResourceMirror resourceMirror) {
    this.eventLoop = eventLoop;
    this.state = state;
    this.reactorIndex = reactorIndex;
    this.progressReporter = progressReporter;
    this.hooks = hooks;
    this.resourceMirror = resourceMirror;
  }

  // A reload replaces the configs and workers a running pass writes through: the pass started
  // before it stops writing, and the lombok.config state is read afresh.
  void onReload() {
    eventLoop.checkOnLoop();
    lombokChangedSources.clear();
    lombokConfigMtimes = null;
    passGeneration++;
  }

  // The workspace or the reactor mirror was just re-read: the stale sources seen before no longer
  // count as settled.
  void forgetPendingStale() {
    eventLoop.checkOnLoop();
    pendingStale = Map.of();
  }

  // Compiles unchanged sources again, for a run that waits: another server's lock is tried as often
  // as for a query.
  CompletableFuture<Void> writeCallers(final Set<Path> callers) {
    eventLoop.checkOnLoop();
    callersWritten = Set.copyOf(callers);
    callerFailures.clear();
    report(callers);
    return requestPass(true).thenAccept(stale -> {});
  }

  Map<Path, FailedWrite> callerFailures() {
    eventLoop.checkOnLoop();
    return Map.copyOf(callerFailures);
  }

  // Once the run has named them: the next one compiles these callers anew, so a failure whose cause
  // is gone does not refuse it.
  void dropCallerFailures() {
    eventLoop.checkOnLoop();
    failedCompiles.keySet().removeAll(callerFailures.keySet());
    callerFailures.clear();
    callersWritten = Set.of();
  }

  // Bumped by a reload, which ends the pass under way early.
  long generation() {
    eventLoop.checkOnLoop();
    return passGeneration;
  }

  // Done once the pass under way, and the one requested after it, end.
  CompletableFuture<Void> lastRequested() {
    eventLoop.checkOnLoop();
    final CompletableFuture<List<Path>> pass = nextPass != null ? nextPass : runningPass;
    return pass == null ? CompletableFuture.completedFuture(null) : pass.thenAccept(stale -> {});
  }

  // Whether a pass has yet to write one of the reported sources.
  boolean awaitsWrite(final Set<Path> sources) {
    eventLoop.checkOnLoop();
    return sources.stream().anyMatch(reported::containsKey);
  }

  boolean waitingForWriteLock() {
    eventLoop.checkOnLoop();
    return writeLockRetry != null;
  }

  // The sources whose last write failed, with the mtime compiled and the first error.
  Map<Path, FailedWrite> failedCompiles() {
    eventLoop.checkOnLoop();
    return Collections.unmodifiableMap(failedCompiles);
  }

  // Whether a lombok.config over the source changed since the build.
  boolean lombokChanged(final Path source) {
    eventLoop.checkOnLoop();
    return lombokChangedSources.contains(source);
  }

  // What a run's check before it launches reads, leaving verify_change's record as it is.
  List<Path> writtenSinceVerify() {
    eventLoop.checkOnLoop();
    return List.copyOf(writtenSinceVerify);
  }

  List<Path> takeWrittenSinceVerify() {
    eventLoop.checkOnLoop();
    final List<Path> taken = List.copyOf(writtenSinceVerify);
    writtenSinceVerify.clear();
    return taken;
  }

  static long scanIntervalMs() {
    final long configured = Long.getLong(LatheFlags.SCAN_INTERVAL_MS, DEFAULT_SCAN_INTERVAL_MS);
    return configured > 0 ? configured : DEFAULT_SCAN_INTERVAL_MS;
  }

  // The last scan found stale sources: the next tick writes those still settling.
  boolean settling() {
    return !pendingStale.isEmpty();
  }

  // Test/tool seam: request a pass and complete once its writes finish. Must be invoked on the
  // event loop. eager mirrors the startup pass (no two-tick wait).
  CompletableFuture<Void> reconcileNow(final boolean eager) {
    eventLoop.checkOnLoop();
    return requestPass(eager).thenAccept(stale -> {});
  }

  // Asks for a write pass; completes with the stale sources it considered once its writes finish.
  // eager treats every stale source as ready (startup, an MCP query) instead of waiting a tick for
  // a file that may still be being written. Runs on the event loop, which owns all pass state; the
  // pass is registered as running before any of its work, so one that finishes at once still ends
  // cleanly.
  CompletableFuture<List<Path>> requestPass(final boolean eager) {
    eventLoop.checkOnLoop();
    if (runningPass != null) {
      if (nextPass == null) {
        nextPass = new CompletableFuture<>();
      }

      nextPassEager |= eager;
      // A query waits on the passes before its own: one waiting for the lock tries it now, as the
      // other server's pass may have ended since its last try.
      if (eager && writeLockRetry != null) {
        queryWaiting = Stopwatch.start();
        eventLoop.schedule(WRITE_LOCK_KEY, 0, writeLockRetry);
      }

      return nextPass;
    }

    final var pass = new CompletableFuture<List<Path>>();
    runningPass = pass;
    pass.whenComplete((stale, error) -> endPass(stale == null ? List.of() : stale));
    runLocked(eager, pass);
    return pass;
  }

  // Two servers writing one module at once can read each other's half-written classes and record a
  // sound file as failed. So a pass runs under .lathe/'s write lock, taken before it scans: after
  // the other server's pass, its stamps show what it wrote as current, and this one skips it.
  // A .lathe/ that is gone (its checkout removed by git worktree remove, or the folder deleted) is
  // not written again: taking the lock would create it, and the pass would fill it, so the removed
  // checkout's folder would come back and the path could not be checked out again.
  private void runLocked(final boolean eager, final CompletableFuture<List<Path>> pass) {
    try {
      final Path latheDir = state.root().resolve(LatheLayout.LATHE_DIR);
      if (Files.notExists(latheDir)) {
        LOG.fine(() -> "[reconcile] %s skipped, it is gone".formatted(latheDir));
        pass.complete(List.of());
        return;
      }

      final Optional<Closeable> lock = LatheLock.tryExclusive(LatheLayout.writeLockFile(latheDir));
      // The other server's pass can run for minutes (a branch switch); trying again only as often
      // as the change scan keeps an editor's idle server from waking more while it waits. During a
      // query's grace it tries sooner, so the query waits about as long as the other pass runs.
      if (lock.isEmpty()) {
        if (writeLockRetry == null) {
          LOG.fine(() -> "[reconcile] write lock held by another server, waiting");
          queryWaiting = eager ? Stopwatch.start() : null;
        }

        writeLockRetry = () -> runLocked(eager, pass);
        final boolean queryInGrace =
            queryWaiting != null && queryWaiting.elapsedMs() < OTHER_SERVER_GRACE_MS;
        eventLoop.schedule(
            WRITE_LOCK_KEY, queryInGrace ? QUERY_LOCK_RETRY_MS : scanIntervalMs(), writeLockRetry);
        return;
      }

      writeLockRetry = null;
      queryWaiting = null;
      writeLock = lock.get();
      runPass(eager, pass);
    } catch (final IOException | RuntimeException e) {
      writeLockRetry = null;
      queryWaiting = null;
      LOG.log(Level.SEVERE, e, () -> "[reconcile] pass failed");
      pass.completeExceptionally(e); // never leave a pass running, or every later request waits
    }
  }

  // One pass: drop the classes of deleted sources, claim the stale sources that are ready, copy
  // changed resources, then write the claimed sources level by level, upstream first. While a
  // build holds the reactor lock only reported files are written; external catch-up waits for it.
  // The open files in and downstream of what it wrote are re-analyzed once it ends -- or after the
  // next pass, if one was requested meanwhile.
  private void runPass(final boolean eager, final CompletableFuture<List<Path>> done) {
    final boolean building = reactorBuildInProgress();
    final var scanned = Stopwatch.start();
    final List<TreeState> trees =
        state.registry().allConfigs().stream().map(TreeState::read).toList();
    final Map<Path, Long> sourceMtimes =
        trees.stream()
            .flatMap(tree -> tree.sourcesByRoot().values().stream())
            .flatMap(sources -> sources.entrySet().stream())
            .collect(
                Collectors.toUnmodifiableMap(
                    Map.Entry::getKey, Map.Entry::getValue, (first, ignored) -> first));
    trees.forEach(this::refreshIfWrittenElsewhere);
    trees.forEach(this::reconcileDeletedSourcesIn);
    // Under a build the configs it compiles with are its own; the first pass after it compares.
    if (!building) {
      eventLoop.checkOnLoop();
      reportLombokConfigChanges(trees);
    }

    // Not under a build: it rewrites the stamps itself, and a touched source is current meanwhile.
    if (!building) {
      trees.forEach(tree -> recordStamps(tree.config(), tree.touched()));
    }

    final StaleScan scan = withReported(staleModules(trees));
    // A failed write keeps its source stale; once a build compiled the source, the failure is gone,
    // and the open files that showed it are analyzed again, or they keep showing it until a save.
    // A build's mirror and classpath are half written, so the first pass after it does this.
    if (!building) {
      final Set<Path> stale = Set.copyOf(scan.staleFiles());
      final Set<Path> built =
          failedCompiles.keySet().stream()
              .filter(source -> !stale.contains(source))
              .collect(Collectors.toUnmodifiableSet());
      if (!built.isEmpty()) {
        failedCompiles.keySet().removeAll(built);
        refreshLater(
            trees.stream()
                .filter(
                    tree ->
                        tree.sourcesByRoot().values().stream()
                            .anyMatch(sources -> !Collections.disjoint(sources.keySet(), built)))
                .map(tree -> tree.config().moduleDir())
                .collect(Collectors.toUnmodifiableSet()));
      }
    }

    final long sourcesMs = scanned.elapsedMs();
    // By mtime, not stamp: the MCP engine stamps the files it writes, so an editor's server on the
    // same workspace never finds them stale.
    final List<Path> reread =
        state.candidateIndex().syncFromDisk(sourceMtimes, hooks.heldByEditor());
    hooks.reread().accept(reread);
    final Map<ModuleSourceConfig, List<Path>> batches = claimReady(scan, eager, building);
    final var resourcesScanned = Stopwatch.start();
    final int resources = building ? 0 : resourceMirror.reconcile();
    // Per pass, so a slow file system (macOS) shows what a scan costs there, and per file.
    LOG.fine(
        () ->
            "[stale] scanned %d source trees: %d sources %dms, %d resources %dms, stale=%d"
                .formatted(
                    trees.size(),
                    sourceMtimes.size(),
                    sourcesMs,
                    resources,
                    resourcesScanned.elapsedMs(),
                    scan.modules().size()));

    reportRecompile(
        batches.values().stream()
            .flatMap(List::stream)
            .filter(source -> !reported.containsKey(source))
            .count(),
        done);
    final List<List<ModuleSourceConfig>> levels =
        WorkspaceModuleGraph.levels(List.copyOf(batches.keySet()));
    writeLevels(new ArrayDeque<>(levels), batches, passGeneration)
        .whenComplete(
            (written, error) -> {
              if (error != null) {
                LOG.log(Level.SEVERE, error, () -> "[reconcile] write failed");
              }

              done.complete(scan.staleFiles());
            });
  }

  // A reported file is written even when its mtime equals its stamp, so the scan may not list it.
  private StaleScan withReported(final StaleScan scan) {
    reported.keySet().removeIf(source -> !Files.exists(source));
    return scan.with(
        reported.keySet().stream()
            .flatMap(
                source ->
                    state
                        .registry()
                        .moduleSourceFor(source)
                        // A generated source is the processors' to rewrite, never an input.
                        .filter(config -> !config.isGenerated(source))
                        .map(config -> Map.entry(config, source))
                        .stream())
            .collect(
                Collectors.groupingBy(
                    Map.Entry::getKey,
                    Collectors.mapping(Map.Entry::getValue, Collectors.toList()))));
  }

  // Starts the pass requested meanwhile, handing it this pass's refresh, so each open file is
  // analyzed once after both. A request made during this pass may concern a file this pass already
  // wrote, so its answer covers both passes' stale sources.
  private void endPass(final List<Path> finished) {
    runningPass = null;
    if (writeLock != null) {
      IOUtil.unchecked(writeLock::close);
      writeLock = null;
    }

    final CompletableFuture<List<Path>> next = nextPass;
    if (next == null) {
      refreshAfterPasses();
      return;
    }

    nextPass = null;
    final boolean eager = nextPassEager;
    nextPassEager = false;
    requestPass(eager)
        .whenComplete(
            (stale, error) -> {
              if (error != null) {
                next.completeExceptionally(error);
              } else {
                next.complete(Stream.concat(finished.stream(), stale.stream()).distinct().toList());
              }
            });
  }

  private void refreshLater(final Set<Path> moduleDirs) {
    refreshScope.addAll(moduleDirs);
    moduleDirs.forEach(moduleDir -> moduleGenerations.merge(moduleDir, 1L, Long::sum));
  }

  long moduleGeneration(final Path moduleDir) {
    eventLoop.checkOnLoop();
    return moduleGenerations.getOrDefault(moduleDir, 0L);
  }

  private void refreshAfterPasses() {
    if (!refreshScope.isEmpty()) {
      final Set<Path> scope = Set.copyOf(refreshScope);
      refreshScope.clear();
      hooks.refreshOpenFiles().accept(scope);
    }

    reactorIndex.rebuildIfStale();
  }

  // The stale sources ready to write, by source tree in write order. Ready: reported, or -- unless
  // a build is running -- settled across one tick (or eager) and not failed with no change since;
  // never held by an open rename. A tree that writes anything takes its failed sources along: they
  // may have failed only for want of what this write brings.
  private Map<ModuleSourceConfig, List<Path>> claimReady(
      final StaleScan scan, final boolean eager, final boolean building) {
    final Map<Path, Long> stale = staleMtimes(scan);
    final Map<Path, Long> current = withoutFailedCompiles(stale, failedCompiles);
    final Set<Path> settled = eager ? current.keySet() : stableSources(current, pendingStale);
    pendingStale = current;
    final Set<Path> ready =
        building
            ? Set.copyOf(reported.keySet())
            : Stream.concat(settled.stream(), reported.keySet().stream())
                .collect(Collectors.toUnmodifiableSet());
    final Set<Path> held = hooks.renameMembers().get();
    final Set<Path> failedUnchanged =
        stale.keySet().stream()
            .filter(source -> !current.containsKey(source))
            .collect(Collectors.toUnmodifiableSet());
    final var batches = new LinkedHashMap<ModuleSourceConfig, List<Path>>();
    compileOrder(scan.staleByModule().keySet())
        .forEach(
            config -> {
              final List<Path> batch =
                  treeBatch(scan.staleByModule().get(config), ready, failedUnchanged, held);
              if (!batch.isEmpty()) {
                batches.put(config, batch);
              }
            });
    return Collections.unmodifiableMap(batches);
  }

  // A tree's batch: its ready sources an open rename does not hold, with its failed-unchanged ones
  // riding along -- they may have failed only for want of what this write brings. Nothing when no
  // source of the tree is ready.
  static List<Path> treeBatch(
      final List<Path> treeStale,
      final Set<Path> ready,
      final Set<Path> failedUnchanged,
      final Set<Path> held) {
    if (treeStale.stream().noneMatch(source -> ready.contains(source) && !held.contains(source))) {
      return List.of();
    }

    return treeStale.stream()
        .filter(source -> ready.contains(source) || failedUnchanged.contains(source))
        .filter(source -> !held.contains(source))
        .toList();
  }

  // Files the editor saved or the MCP engine wrote: written by a pass, the next one if a pass is
  // running. The engine calls this holding the reactor lock, which defers everything but these.
  CompletableFuture<Void> writeReported(final Set<Path> changed) {
    eventLoop.checkOnLoop();
    report(changed);
    return requestPass(false).thenAccept(stale -> {});
  }

  private void report(final Collection<Path> changed) {
    changed.forEach(source -> reported.put(source, ++reportCount));
    writtenSinceVerify.addAll(changed);
  }

  // Lombok reads its config when it compiles, so an edited one rewrites every source below it. Only
  // the configs there were at load are watched, each pass a stat apiece (most projects have none);
  // one added later counts from the next reload. A config inside a source root's packages is not
  // watched: the usual one sits above the roots.
  private void reportLombokConfigChanges(final List<TreeState> trees) {
    final Map<Path, Long> previous = lombokConfigMtimes;
    final Set<Path> watched =
        previous != null
            ? previous.keySet()
            : trees.stream()
                .flatMap(tree -> tree.sourcesByRoot().keySet().stream())
                .flatMap(this::lombokConfigCandidates)
                .filter(Files::isRegularFile)
                .collect(Collectors.toUnmodifiableSet());
    final Map<Path, Long> current =
        watched.stream()
            .collect(Collectors.toUnmodifiableMap(Function.identity(), WritePass::mtimeMillis));
    lombokConfigMtimes = current;
    if (previous == null) {
      return;
    }

    final List<Path> changedDirs =
        current.entrySet().stream()
            .filter(config -> !config.getValue().equals(previous.get(config.getKey())))
            .map(config -> config.getKey().getParent())
            .toList();
    final List<Path> below =
        trees.stream()
            .flatMap(tree -> tree.sourcesByRoot().values().stream())
            .flatMap(sources -> sources.keySet().stream())
            .filter(source -> changedDirs.stream().anyMatch(source::startsWith))
            .toList();
    lombokChangedSources.addAll(below);
    report(below);
  }

  private Stream<Path> lombokConfigCandidates(final Path sourceRoot) {
    return Stream.iterate(
            sourceRoot, dir -> dir != null && dir.startsWith(state.root()), Path::getParent)
        .map(dir -> dir.resolve(LatheLayout.LOMBOK_CONFIG_FILE));
  }

  private void reconcileDeletedSourcesIn(final TreeState tree) {
    final ModuleSourceConfig config = tree.config();
    final int removed = ClassOutputs.deleteOrphanedClassOutputs(tree);
    if (removed == 0) {
      return;
    }

    // So verify_change checks what used the deleted types.
    final Path root = config.sourceRoots().get(0);
    tree.orphans().forEach(rel -> writtenSinceVerify.add(root.resolve(rel)));
    reactorIndex.refreshShard(config);
    refreshLater(state.moduleGraph().downstreamModuleDirs(config.moduleDir()));
    LOG.fine(() -> "[delete] %s removed=%d".formatted(config.moduleDir().getFileName(), removed));
  }

  // A self-clearing $/progress task spanning the in-process recompile, so the editor shows the
  // catch-up after an external change (a branch switch, a rename) and clears it once written.
  private void reportRecompile(final long count, final CompletableFuture<?> written) {
    if (count == 0) {
      return;
    }

    LOG.fine(() -> "[react] recompiling %d changed file(s)".formatted(count));
    final var progress = progressReporter.open(null, new CompletableFuture<>());
    progress.begin("Lathe: recompiling %d file(s)".formatted(count), 1);
    written.whenComplete((ignored, error) -> progress.finish(error));
  }

  static Map<Path, Long> staleMtimes(final StaleScan scan) {
    // A file can be stale under more than one config (overlapping build-tool source roots); its
    // mtime is the same either way, so dedupe by path rather than letting toMap throw on the
    // duplicate.
    return scan.staleFiles().stream()
        .collect(
            Collectors.toUnmodifiableMap(
                source -> source, WritePass::mtimeMillis, (first, ignored) -> first));
  }

  static boolean failedUnchanged(final FailedWrite failed, final long mtime) {
    return failed != null && failed.mtime() == mtime;
  }

  private static FailedWrite failedWrite(
      final long mtime, final BatchWrite written, final Path source) {
    final List<Diagnostic> causes =
        causes(written.diagnosticsByUri().getOrDefault(LatheUri.fromPath(source), List.of()));
    return new FailedWrite(
        mtime,
        causes.stream().findFirst().map(WritePass::errorLine).orElse(NO_CLASS_WRITTEN),
        causes);
  }

  // Why the build's compile failed the source: its own errors. -Werror's error says only that
  // warnings were found, at line 1, and javac puts it on whichever file of the compile it reached
  // last, so it is no cause: when it is all there is, the source's own warnings are, as errors.
  private static List<Diagnostic> causes(final List<Diagnostic> diagnostics) {
    final List<Diagnostic> errors =
        diagnostics.stream()
            .filter(diagnostic -> diagnostic.getSeverity() == DiagnosticSeverity.Error)
            .filter(diagnostic -> !isWerror(diagnostic))
            .toList();
    if (!errors.isEmpty() || diagnostics.stream().noneMatch(WritePass::isWerror)) {
      return errors;
    }

    return diagnostics.stream()
        .filter(diagnostic -> diagnostic.getSeverity() == DiagnosticSeverity.Warning)
        .map(WritePass::failedWithWerror)
        .toList();
  }

  private static Diagnostic failedWithWerror(final Diagnostic warning) {
    final var error =
        new Diagnostic(
            warning.getRange(),
            "%s (-Werror)".formatted(warning.getMessage().getLeft()),
            DiagnosticSeverity.Error,
            warning.getSource());
    error.setCode(warning.getCode());
    return error;
  }

  // A source's own diagnostics from a write: -Werror's error is javac's, put on whichever file of
  // the compile it reached last, so it belongs to none.
  static List<Diagnostic> ownDiagnostics(final List<Diagnostic> diagnostics) {
    return diagnostics.stream().filter(diagnostic -> !isWerror(diagnostic)).toList();
  }

  private static boolean isWerror(final Diagnostic diagnostic) {
    return diagnostic.getCode() != null && WERROR_CODE.equals(diagnostic.getCode().getLeft());
  }

  static String errorLine(final Diagnostic diagnostic) {
    return "%d: %s"
        .formatted(
            diagnostic.getRange().getStart().getLine() + 1,
            diagnostic.getMessage().getLeft().lines().findFirst().orElse(""));
  }

  // error: the first cause, as the MCP "Not compiled" note shows it. causes: what failed the
  // build's own compile, with its processors and plugins, which verify_change adds to what the
  // analysis compile finds; empty when the compile failed for no reason of the source's own.
  record FailedWrite(long mtime, String error, List<Diagnostic> causes) {
    FailedWrite {
      ValidCheck.check().notNull(error, "error").notNull(causes, "causes").validate();
      causes = List.copyOf(causes);
    }

    // The compiler or Lathe failed, not the code: no other file's fix makes it compile.
    boolean crashed() {
      return causes.isEmpty() && !NO_CLASS_WRITTEN.equals(error);
    }
  }

  // What a write reports that an analysis compile cannot: a javac plugin's or a processor's
  // finding, and a warning -Werror fails. javac's own errors are left to an analysis of the edited
  // sources: a write fails too where it compiled against the old class of a file whose own write
  // failed, and javac writes no class for any file of a write that fails.
  static List<Diagnostic> beyondAnalysis(final List<Diagnostic> causes) {
    return causes.stream().filter(WritePass::isBeyondAnalysis).toList();
  }

  private static boolean isBeyondAnalysis(final Diagnostic diagnostic) {
    final String code = codeOf(diagnostic);
    return !code.startsWith(JAVAC_ERROR_PREFIX)
        || ERROR_PRONE_CODES.contains(code)
        || PROCESSOR_ERROR_CODE.equals(code);
  }

  // Of a file's diagnostics, analysis and write merged, what only the build's compile finds: a
  // plugin's or processor's finding, and an error -Werror made of a warning. An analysis redoes
  // the rest, javac's warnings and Lathe's hints among them.
  static List<Diagnostic> buildOnly(final List<Diagnostic> diagnostics) {
    return diagnostics.stream()
        .filter(
            diagnostic ->
                ERROR_PRONE_CODES.contains(codeOf(diagnostic))
                    || PROCESSOR_CODES.contains(codeOf(diagnostic))
                    || diagnostic.getSeverity() == DiagnosticSeverity.Error
                        && isBeyondAnalysis(diagnostic))
        .toList();
  }

  private static String codeOf(final Diagnostic diagnostic) {
    return diagnostic.getCode() != null && diagnostic.getCode().isLeft()
        ? diagnostic.getCode().getLeft()
        : "";
  }

  // The analysis compile's diagnostics plus those only the build's compile found: the processors
  // and plugins it runs report what the analysis cannot. A declaration Error Prone reports unused,
  // at its name as the analysis's unused hint is, is reported once: by Error Prone's finding,
  // which takes the hint's tag so an editor still fades the declaration, unless it is an error
  // that fails the build (EG-125). With the check off or suppressed there is no finding, and the
  // hint stays.
  static List<Diagnostic> withWriteOnly(
      final List<Diagnostic> analyzed, final List<Diagnostic> written) {
    final Set<Position> unusedByPlugin =
        written.stream()
            .filter(WritePass::reportsUnused)
            .map(diagnostic -> diagnostic.getRange().getStart())
            .collect(Collectors.toUnmodifiableSet());
    final List<Diagnostic> own =
        analyzed.stream()
            .filter(
                diagnostic ->
                    !isUnusedHint(diagnostic)
                        || !unusedByPlugin.contains(diagnostic.getRange().getStart()))
            .toList();
    final Set<String> seen =
        own.stream().map(WritePass::diagnosticKey).collect(Collectors.toUnmodifiableSet());
    return Stream.concat(
            own.stream(),
            written.stream()
                .filter(diagnostic -> !seen.contains(diagnosticKey(diagnostic)))
                .map(
                    diagnostic ->
                        reportsUnused(diagnostic)
                                && diagnostic.getSeverity() != DiagnosticSeverity.Error
                            ? unnecessary(diagnostic)
                            : diagnostic))
        .toList();
  }

  // The analysis's unused hint: tagged unnecessary, as a merge also tags Error Prone's own finding,
  // which a second merge (a failed write's causes, then its kept findings) must not drop as a hint.
  private static boolean isUnusedHint(final Diagnostic diagnostic) {
    return diagnostic.getTags() != null
        && diagnostic.getTags().contains(DiagnosticTag.Unnecessary)
        && !reportsUnused(diagnostic);
  }

  private static boolean reportsUnused(final Diagnostic diagnostic) {
    return diagnostic.getCode() != null
        && diagnostic.getCode().isLeft()
        && ERROR_PRONE_CODES.contains(diagnostic.getCode().getLeft())
        && diagnostic.getMessage().isLeft()
        && ERROR_PRONE_UNUSED_CHECKS.stream()
            .anyMatch(diagnostic.getMessage().getLeft()::startsWith);
  }

  // A copy, with every field and its tags kept: the write's diagnostics serve later publishes.
  private static Diagnostic unnecessary(final Diagnostic diagnostic) {
    final var copy = new Diagnostic();
    copy.setRange(diagnostic.getRange());
    copy.setSeverity(diagnostic.getSeverity());
    copy.setCode(diagnostic.getCode());
    copy.setCodeDescription(diagnostic.getCodeDescription());
    copy.setSource(diagnostic.getSource());
    copy.setMessage(diagnostic.getMessage());
    copy.setRelatedInformation(diagnostic.getRelatedInformation());
    copy.setData(diagnostic.getData());
    final List<DiagnosticTag> tags =
        diagnostic.getTags() == null ? List.of() : diagnostic.getTags();
    copy.setTags(
        Stream.concat(tags.stream(), Stream.of(DiagnosticTag.Unnecessary)).distinct().toList());
    return copy;
  }

  private static String diagnosticKey(final Diagnostic diagnostic) {
    return "%s|%s".formatted(diagnostic.getRange(), diagnostic.getMessage());
  }

  static Map<Path, Long> withoutFailedCompiles(
      final Map<Path, Long> stale, final Map<Path, FailedWrite> failedCompiles) {
    return stale.entrySet().stream()
        .filter(entry -> !failedUnchanged(failedCompiles.get(entry.getKey()), entry.getValue()))
        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  // A source is safe to recompile once its mtime has held across two ticks, so a file still being
  // written (an agent or editor mid-flush) is skipped until it settles.
  static Set<Path> stableSources(final Map<Path, Long> current, final Map<Path, Long> previous) {
    return current.entrySet().stream()
        .filter(entry -> entry.getValue().equals(previous.get(entry.getKey())))
        .map(Map.Entry::getKey)
        .collect(Collectors.toUnmodifiableSet());
  }

  // Writes one level's trees together and starts the next level once all of them finish, so every
  // write resolves against the freshly written upstream classes. Stops at a reload (another
  // generation), and while a build holds the reactor lock writes only reported files; what is left
  // stays stale for the next pass. Completes on the event loop.
  private CompletableFuture<Void> writeLevels(
      final Deque<List<ModuleSourceConfig>> levels,
      final Map<ModuleSourceConfig, List<Path>> batches,
      final long generation) {
    if (levels.isEmpty() || generation != passGeneration) {
      return CompletableFuture.completedFuture(null);
    }

    final boolean building = reactorBuildInProgress();
    final CompletableFuture<?>[] writes =
        levels.removeFirst().stream()
            .map(
                tree ->
                    compileChangedBatch(
                        tree,
                        building ? onlyReported(batches.get(tree)) : batches.get(tree),
                        Set.of()))
            .toArray(CompletableFuture[]::new);
    return CompletableFuture.allOf(writes)
        .thenCompose(written -> writeLevels(levels, batches, generation));
  }

  // External changes wait for a pass after the build.
  private List<Path> onlyReported(final List<Path> batch) {
    return batch.stream().filter(reported::containsKey).toList();
  }

  // Modules upstream-first, and within a module the main tree before the test tree, the order
  // WorkspaceModuleGraph.levels groups into write levels.
  private List<ModuleSourceConfig> compileOrder(final Set<ModuleSourceConfig> configs) {
    final Map<Path, List<ModuleSourceConfig>> byModule =
        configs.stream().collect(Collectors.groupingBy(ModuleSourceConfig::moduleDir));
    return state.moduleGraph().upstreamFirst(byModule.keySet()).stream()
        .flatMap(dir -> byModule.get(dir).stream().sorted(mainTreeFirst()))
        .toList();
  }

  private static Comparator<ModuleSourceConfig> mainTreeFirst() {
    return Comparator.comparing(ModuleSourceConfig::isTestTree);
  }

  // One FULL compile over the tree's whole changed set, so mutually referencing files (a sealed
  // root and a new permitted subtype) resolve inside the batch. Each source's mtime is read with
  // its content, so an edit landing during the compile is not stamped as written. javac writes
  // nothing when any source fails, so a failing batch is written once more without the sources that
  // failed (failedFirst, empty on the first attempt).
  private CompletableFuture<Void> compileChangedBatch(
      final ModuleSourceConfig config, final List<Path> sources, final Set<Path> failedFirst) {
    final var transientSources = new ArrayList<TransientSource>(sources.size());
    final var stamps = new LinkedHashMap<Path, SourceStamp>();
    for (final var source : sources) {
      final long mtime = mtimeMillis(source);
      final Optional<String> read = ServerFiles.readIfPresent(source);
      if (read.isEmpty()) {
        reported.remove(source);
        continue;
      }

      final String content = read.get();

      transientSources.add(new TransientSource(LatheUri.fromPath(source), content));
      // The content compiled, not a later read: a save during a long batch must not stamp it.
      stamps.put(
          source,
          new SourceStamp(mtime, ContentFingerprint.of(content.getBytes(StandardCharsets.UTF_8))));
    }

    if (transientSources.isEmpty()) {
      return CompletableFuture.completedFuture(null);
    }

    LOG.fine(
        () -> {
          final String names =
              stamps.keySet().stream()
                  .limit(20)
                  .map(source -> source.getFileName().toString())
                  .collect(Collectors.joining(", "));
          return "[react] writing %d file(s) in %s: %s%s"
              .formatted(
                  stamps.size(),
                  state.layout().moduleRel(config),
                  names,
                  stamps.size() > 20 ? " +%d more".formatted(stamps.size() - 20) : "");
        });

    // Reported again after this read, a file stays reported for the next pass.
    final Map<Path, Long> reports =
        stamps.keySet().stream()
            .filter(reported::containsKey)
            .collect(Collectors.toUnmodifiableMap(source -> source, reported::get));
    final List<TransientSource> batch = List.copyOf(transientSources);
    return state
        .registry()
        .workerFor(config)
        .submit(session -> session.compileBatch(batch, () -> {}))
        .handle(
            (written, error) -> {
              reports.forEach(reported::remove);
              if (written != null) {
                // Kept until the file changes, which a caller that failed for another's change may
                // never do: the run it failed for names it.
                hooks
                    .keepDiagnostics()
                    .accept(
                        transientSources.stream()
                            .filter(
                                source ->
                                    !written.failedUris().contains(source.uri())
                                        || !callersWritten.contains(LatheUri.toPath(source.uri())))
                            .toList(),
                        written);
              }

              return afterChangedBatch(config, Map.copyOf(stamps), written, error, failedFirst);
            })
        .thenCompose(next -> next);
  }

  private CompletableFuture<Void> afterChangedBatch(
      final ModuleSourceConfig config,
      final Map<Path, SourceStamp> stamps,
      final BatchWrite written,
      final Throwable error,
      final Set<Path> failedFirst) {
    if (error != null || written == null) {
      LOG.log(
          Level.FINE,
          error,
          () -> "[react] batch compile failed in %s".formatted(state.layout().moduleRel(config)));
      stamps.forEach(
          (source, stamp) ->
              failed(source, new FailedWrite(stamp.mtime(), "the compiler failed", List.of())));
      return CompletableFuture.completedFuture(null);
    }

    if (!written.failedUris().isEmpty() && failedFirst.isEmpty()) {
      final Map<Boolean, List<Path>> byFailure =
          stamps.keySet().stream()
              .collect(
                  Collectors.partitioningBy(
                      source -> written.failedUris().contains(LatheUri.fromPath(source))));
      byFailure
          .get(true)
          .forEach(
              source -> failed(source, failedWrite(stamps.get(source).mtime(), written, source)));
      LOG.fine(
          () ->
              "[react] %d of %d file(s) failed in %s, writing the rest"
                  .formatted(
                      byFailure.get(true).size(), stamps.size(), state.layout().moduleRel(config)));
      // The failed files' open buffers get their write diagnostics.
      refreshLater(Set.of(config.moduleDir()));
      final List<Path> rest = byFailure.get(false);
      return rest.isEmpty()
          ? CompletableFuture.completedFuture(null)
          : compileChangedBatch(config, rest, Set.copyOf(byFailure.get(true)));
    }

    if (!written.writtenBinaryNames().isEmpty()) {
      retryFailuresDownstream(config, failedFirst);
    }

    stamps.forEach(
        (source, stamp) -> {
          try {
            freshenClassOutputs(config, source, written, stamp);
          } catch (final RuntimeException e) {
            // Left unstamped, the file would be rewritten by every next pass.
            LOG.log(Level.SEVERE, e, () -> "[react] freshening %s failed".formatted(source));
            failed(
                source,
                new FailedWrite(stamp.mtime(), "internal error, see the server log", List.of()));
          }
        });
    writtenSinceVerify.addAll(stamps.keySet());
    refreshLater(state.moduleGraph().downstreamModuleDirs(config.moduleDir()));
    reactorIndex.refreshShard(config);
    LOG.fine(
        () ->
            "[react] recompiled %d file(s) in %s"
                .formatted(stamps.size(), state.layout().moduleRel(config)));
    return CompletableFuture.completedFuture(null);
  }

  // A write that produced classes may supply what earlier failures here or downstream were missing,
  // so they get another try; the files that failed in this very write (failedFirst) keep their
  // record. A retry that failed too wrote nothing, so it must not reopen them -- or every pass
  // would retry them and fail again. Unchanged since they failed, they count as settled and the
  // next pass, run right after this one, writes them: waiting for them to settle again kept an
  // open file's stale error for two more scans.
  private void retryFailuresDownstream(
      final ModuleSourceConfig config, final Set<Path> failedFirst) {
    final Set<Path> downstream = state.moduleGraph().downstreamModuleDirs(config.moduleDir());
    final Map<Path, Long> retried =
        failedCompiles.entrySet().stream()
            .filter(
                failed ->
                    !failedFirst.contains(failed.getKey())
                        && state
                            .registry()
                            .moduleSourceFor(failed.getKey())
                            .map(failedConfig -> downstream.contains(failedConfig.moduleDir()))
                            .orElse(true))
            .collect(
                Collectors.toUnmodifiableMap(
                    Map.Entry::getKey, failed -> failed.getValue().mtime()));
    if (retried.isEmpty()) {
      return;
    }

    failedCompiles.keySet().removeAll(retried.keySet());
    final var settled = new HashMap<>(pendingStale);
    settled.putAll(retried);
    pendingStale = Map.copyOf(settled);
    requestPass(false);
  }

  private void failed(final Path source, final FailedWrite failure) {
    failedCompiles.put(source, failure);
    if (callersWritten.contains(source)) {
      callerFailures.put(source, failure);
    }
  }

  // Only prune + stamp a source the compile actually emitted a class for. A source that failed to
  // compile keeps its old mirror class and stays unstamped, so a later batch retries it once its
  // dependencies land -- otherwise the stamp would mark it fresh while its mirror class is stale.
  private void freshenClassOutputs(
      final ModuleSourceConfig config,
      final Path source,
      final BatchWrite written,
      final SourceStamp stamp) {
    final Set<String> writtenBinaryNames = written.writtenBinaryNames();
    if (!ClassOutputs.wroteClassOf(config, source, writtenBinaryNames)) {
      failed(source, failedWrite(stamp.mtime(), written, source));
      return;
    }

    callerFailures.remove(source);
    ClassOutputs.deleteClassOutputs(config, source, writtenBinaryNames);
    recordCompileStamp(config, source, stamp);
  }

  // The Maven extension holds a heartbeated .lathe/lathe.lock for the whole reactor build; while it
  // is held, all reconciliation is suppressed, so a mid-build snapshot (some modules recompiled,
  // others not, workspace.json being rewritten) neither prompts spuriously nor copies against a
  // half-written mirror. A crashed build is reclaimed by the lock's staleness TTL.
  boolean reactorBuildInProgress() {
    return LatheLock.isBuilding(
        LatheLayout.reactorLockFile(state.root().resolve(LatheLayout.LATHE_DIR)));
  }

  // The stale sources by source tree; the annotation-processor root is excluded.
  record StaleScan(Map<ModuleSourceConfig, List<Path>> staleByModule) {
    StaleScan {
      staleByModule =
          staleByModule.entrySet().stream()
              .collect(
                  Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> List.copyOf(e.getValue())));
    }

    Set<ModuleSourceConfig> modules() {
      return staleByModule.keySet();
    }

    List<Path> staleFiles() {
      return staleByModule.values().stream().flatMap(List::stream).toList();
    }

    StaleScan with(final Map<ModuleSourceConfig, List<Path>> more) {
      return new StaleScan(
          Stream.concat(staleByModule.entrySet().stream(), more.entrySet().stream())
              .collect(
                  Collectors.toMap(
                      Map.Entry::getKey,
                      Map.Entry::getValue,
                      (listed, added) ->
                          Stream.concat(listed.stream(), added.stream()).distinct().toList())));
    }
  }

  // Servers sharing a workspace take turns writing it, so a change another server compiled first is
  // never compiled here, and only a write here refreshes the open files that depend on it. Stamps
  // this server did not write show that write: the tree's open files and its dependents' are
  // re-analyzed as after one of its own.
  // The stamps of deleted sources are left out: this pass prunes them.
  private void refreshIfWrittenElsewhere(final TreeState tree) {
    final Set<Path> orphans = tree.orphans();
    final Map<Path, SourceStamp> current =
        tree.stamps().entrySet().stream()
            .filter(stamp -> !orphans.contains(stamp.getKey()))
            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    final Map<Path, SourceStamp> seen = stampsSeen.put(tree.config(), current);
    if (seen != null && !seen.equals(current)) {
      refreshLater(Set.of(tree.config().moduleDir()));
      refreshLater(state.moduleGraph().downstreamModuleDirs(tree.config().moduleDir()));
    }
  }

  static StaleScan staleModules(final List<TreeState> trees) {
    return new StaleScan(
        trees.stream()
            .map(tree -> Map.entry(tree.config(), tree.stale()))
            .filter(entry -> !entry.getValue().isEmpty())
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue)));
  }

  static long mtimeMillis(final Path path) {
    try {
      return Files.getLastModifiedTime(path).toMillis();
    } catch (final IOException e) {
      return 0L;
    }
  }

  private void recordCompileStamp(
      final ModuleSourceConfig config, final Path savedSource, final SourceStamp stamp) {
    config
        .sourceRootOf(savedSource)
        .ifPresent(root -> recordStamps(config, Map.of(root.relativize(savedSource), stamp)));
  }

  private void recordStamps(final ModuleSourceConfig config, final Map<Path, SourceStamp> stamps) {
    if (stamps.isEmpty()) {
      return;
    }

    try {
      CompiledStamps.record(config.moduleDir(), config.sourceTree(), stamps);
      stampsSeen.computeIfAbsent(config, tree -> new HashMap<>()).putAll(stamps);
      LOG.fine(
          () ->
              "[stamp] %s recorded %d source(s)"
                  .formatted(config.moduleDir().getFileName(), stamps.size()));
    } catch (final IOException e) {
      LOG.log(
          Level.WARNING,
          e,
          () ->
              "[stamp] %s record failed for %d source(s)"
                  .formatted(config.moduleDir().getFileName(), stamps.size()));
    }
  }
}
