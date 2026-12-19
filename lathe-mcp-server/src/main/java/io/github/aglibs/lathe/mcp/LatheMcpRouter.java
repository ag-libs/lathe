package io.github.aglibs.lathe.mcp;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.LatheLock;
import io.github.aglibs.lathe.core.LatheWorkspace;
import io.github.aglibs.lathe.core.Platform;
import io.github.aglibs.lathe.core.Stopwatch;
import io.github.aglibs.lathe.mcp.EngineRegistry.CheckoutEngine;
import io.github.aglibs.validcheck.ValidCheck;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * The MCP server a client starts. It compiles nothing: each tool call goes to a worker, a Lathe MCP
 * server on the JDK the call's checkout records. Checkouts with one setup (the JDK, the Lathe
 * version, the JVM options) share a worker, which serves them as one session does (a main checkout
 * and its worktrees); any other gets its own, so no JVM compiles a checkout on a JDK it does not
 * record.
 */
public final class LatheMcpRouter {

  private static final Logger LOG = Logger.getLogger(LatheMcpRouter.class.getName());

  // What sets one worker's JVM apart from another's: the JDK a checkout records, the lines of its
  // MCP argfile, which names the jars of the Lathe version it pins, and the options .lathe/jvm.args
  // adds to it. Checkouts share a worker only when all of it is equal: on the JDK alone, a project
  // would run with the options and the version of whichever project was opened first.
  record Setup(Path javaHome, List<String> mcpArgs, List<String> addedOptions) {
    Setup {
      ValidCheck.check()
          .notNull(javaHome, "javaHome")
          .notNull(mcpArgs, "mcpArgs")
          .notNull(addedOptions, "addedOptions")
          .validate();
      mcpArgs = List.copyOf(mcpArgs);
      addedOptions = List.copyOf(addedOptions);
    }
  }

  // Where a worker starts: in dir, which a call naming no file is about, from the .lathe/ of
  // checkout, with the setup checkout records. The two differ in a linked worktree with no .lathe/
  // yet: the worker starts from its main checkout's, and seeds the worktree it starts in.
  record WorkerStart(Path dir, Path checkout, Setup setup) {
    WorkerStart {
      ValidCheck.check()
          .notNull(dir, "dir")
          .notNull(checkout, "checkout")
          .notNull(setup, "setup")
          .validate();
    }

    Path javaHome() {
      return setup.javaHome();
    }
  }

  // Where a call goes: the worker that takes it, or why none can, for the agent, with the step.
  private record Route(WorkerProcess worker, String refusal) {
    Route {
      ValidCheck.check()
          .assertTrue((worker == null) != (refusal == null), "either a worker or a refusal")
          .validate();
    }

    static Route to(final WorkerProcess worker) {
      return new Route(worker, null);
    }

    static Route refused(final String refusal) {
      return new Route(null, refusal);
    }

    boolean isRunning() {
      return worker != null && !worker.hasExited();
    }

    void close() {
      if (worker != null) {
        worker.close();
      }
    }
  }

  private final Path startDir;
  private final Map<String, String> env;
  private final BiFunction<WorkerStart, Map<String, String>, List<String>> command;
  private final McpJsonMapper mapper;
  // By setup: a worker, or the start under way that calls about checkouts of that setup wait for.
  // This and the fields below change only under the lock, which is never held while a worker
  // starts, answers or closes: a worker slow to start holds up no call to another.
  private final Map<Setup, CompletableFuture<Route>> workers = new LinkedHashMap<>();
  // The checkouts called about and the setup each records. A worker whose setup none of them has,
  // as after a sync, is closed, unless calls naming no file still go to it.
  private final Map<Path, Setup> served = new HashMap<>();
  // The calls each worker is answering, the workers to close once they answer none, and those
  // closing, which the end of the session waits for.
  private final Map<WorkerProcess, Integer> calls = new HashMap<>();
  private final Set<WorkerProcess> superseded = new HashSet<>();
  private final Set<WorkerProcess> closing = new HashSet<>();
  // The last call's start, whose worker a call naming no file goes to, as in a session's engines.
  // With the setup it had: a sync since may have recorded one whose worker last answered for
  // another checkout, and would answer this call for that one.
  private volatile WorkerStart last;
  // A tool call still running when the session ends must not start a worker nothing will close.
  private boolean closed;

  LatheMcpRouter(
      final Path startDir,
      final Map<String, String> env,
      final BiFunction<WorkerStart, Map<String, String>, List<String>> command,
      final McpJsonMapper mapper) {
    this.startDir = startDir;
    this.env = Map.copyOf(env);
    this.command = command;
    this.mapper = mapper;
  }

  // The MCP launcher's entry point. Its workers are not killed with it: closing the session closes
  // them, so they delete their temp dirs, and a worker whose input ends exits on its own.
  public static void main(final String[] args) throws InterruptedException {
    LatheMcpServer.serve("router", LatheMcpRouter::session);
  }

  private static LatheMcpServer.Session session(final Path cwd, final Map<String, String> env) {
    final var router =
        new LatheMcpRouter(cwd, env, LatheMcpRouter::workerCommand, McpJsonDefaults.getMapper());
    return new LatheMcpServer.Session(router.startInstructions(), router.tools(), router::close);
  }

  // The worker of the start directory starts now, so the first call finds it warm, as a session's
  // engine does; its instructions are the session's. In no checkout, the reason, after the prolog.
  // A checkout whose worker did not start gets this version's instructions: the session has a
  // workspace, and each call says why it is not answered until a worker starts.
  String startInstructions() {
    final Route route = routeFor(List.of());
    if (route.worker() != null) {
      release(route.worker());
      return route.worker().instructions();
    }

    LOG.warning(() -> "[startup] %s".formatted(route.refusal()));
    return workerStart(startDir).isPresent()
        ? LatheMcpServer.INSTRUCTIONS
        : LatheMcpServer.NO_WORKSPACE_PROLOG.formatted(route.refusal());
  }

  // This version's tools, each answered by the worker of the call's checkout. A worker checks the
  // arguments: one pinned to an older Lathe answers with its own error.
  List<SyncToolSpecification> tools() {
    return LatheMcpTools.all(LatheMcpRouter::noEngine, mapper).stream()
        .map(spec -> forwarded(spec.tool().name(), spec))
        .toList();
  }

  // Once: the end of input and a shutdown hook may both close the session. A worker still starting
  // closes when its start completes; it also ends with its input, which this process's exit closes.
  void close() {
    for (final CompletableFuture<Route> worker : takeAll()) {
      worker.thenAccept(Route::close);
    }
  }

  private synchronized List<CompletableFuture<Route>> takeAll() {
    closed = true;
    final var taken = new ArrayList<CompletableFuture<Route>>(workers.values());
    for (final WorkerProcess worker : superseded) {
      taken.add(CompletableFuture.completedFuture(Route.to(worker)));
    }

    for (final WorkerProcess worker : closing) {
      taken.add(CompletableFuture.completedFuture(Route.to(worker)));
    }

    workers.clear();
    superseded.clear();
    return List.copyOf(taken);
  }

  // The worker's command: the recorded JDK's java with the launcher's options, the checkout's
  // .lathe/jvm.args and LATHE_JVM_OPTS, then its MCP argfile, which ends with the entry point.
  static List<String> workerCommand(final WorkerStart start, final Map<String, String> env) {
    final Path lathe = start.checkout().resolve(LatheLayout.LATHE_DIR);
    final Path jvmArgs = lathe.resolve(LatheLayout.JVM_ARGS_FILE);
    final String opts = env.getOrDefault(LatheFlags.JVM_OPTS_ENV, "").strip();
    return Stream.of(
            Stream.of(javaBinary(start.javaHome()).toString()),
            LatheFlags.SERVER_STDOUT_GUARD_JVM_ARGS.stream(),
            Files.isRegularFile(jvmArgs) ? Stream.of(argfile(jvmArgs)) : Stream.<String>empty(),
            opts.isEmpty() ? Stream.<String>empty() : Arrays.stream(opts.split("\\s+")),
            Stream.of(argfile(lathe.resolve(LatheLayout.MCP_ARGS_FILE))))
        .flatMap(args -> args)
        .toList();
  }

  private SyncToolSpecification forwarded(final String tool, final SyncToolSpecification spec) {
    return SyncToolSpecification.builder()
        .tool(spec.tool())
        .callHandler((exchange, request) -> answer(tool, request))
        .build();
  }

  private CallToolResult answer(final String tool, final CallToolRequest request) {
    final var t = Stopwatch.start();
    final Route route = routeFor(request);
    if (route.worker() == null) {
      LOG.info(() -> "[route] %s %dms refused".formatted(tool, t.elapsedMs()));
      return McpText.error(route.refusal());
    }

    final WorkerProcess worker = route.worker();
    try {
      final CallToolResult result = worker.call(request);
      LOG.info(() -> "[route] %s jdk=%s %dms ok".formatted(tool, worker.javaHome(), t.elapsedMs()));
      return result;
    } catch (final McpError e) {
      // The worker answered, with an error (a tool its pinned version lacks): it keeps serving.
      LOG.info(
          () ->
              "[route] %s jdk=%s %dms error %s"
                  .formatted(tool, worker.javaHome(), t.elapsedMs(), e.getMessage()));
      return McpText.error(
          "Lathe's worker on %s could not answer %s: %s"
              .formatted(worker.javaHome(), tool, e.getMessage()));
    } catch (final RuntimeException e) {
      dropped(worker);
      LOG.log(
          Level.WARNING,
          e,
          () ->
              "[route] %s jdk=%s %dms worker failed"
                  .formatted(tool, worker.javaHome(), t.elapsedMs()));
      return McpText.error(
          "Lathe's worker on %s stopped while answering %s (%s); the next call starts a new one. Its log is in %s."
              .formatted(worker.javaHome(), tool, e.getMessage(), LatheLayout.logsDir()));
    } finally {
      release(worker);
    }
  }

  // A path the OS rejects is the agent's to correct, so it is told as any refusal.
  private Route routeFor(final CallToolRequest request) {
    final List<Path> paths;
    try {
      paths = LatheMcpTools.routingPaths(request);
    } catch (final InvalidPathException e) {
      return Route.refused(e.getMessage());
    }

    return routeFor(paths);
  }

  // The worker for the checkouts a call's paths are in. A path in Lathe's cache (a dependency's or
  // the JDK's sources) or in no checkout goes to the last worker, which says whether it reads it;
  // a call with no other path goes there too, before any call to the start directory's. Only a
  // call a worker can take becomes the last. The caller releases the worker once it has answered.
  private Route routeFor(final List<Path> paths) {
    final Map<Setup, WorkerStart> starts = new LinkedHashMap<>();
    for (final Path path : paths) {
      if (!path.startsWith(LatheLayout.userCacheRoot())) {
        workerStart(path).ifPresent(start -> starts.putIfAbsent(start.setup(), start));
      }
    }

    if (starts.size() > 1) {
      return Route.refused(
          "The files are in checkouts that Lathe serves with separate workers (%s): call once for each checkout."
              .formatted(
                  String.join(
                      ", ",
                      starts.values().stream().map(start -> start.dir().toString()).toList())));
    }

    final Optional<WorkerStart> start = starts.values().stream().findFirst().or(this::lastOrStart);
    if (start.isEmpty()) {
      return Route.refused(EngineRegistry.noWorkspace(startDir));
    }

    note(start.get());
    final Route route = running(start.get());
    if (route.worker() == null) {
      return route;
    }

    // A worker may take seconds to start: after a sync meanwhile, the call is routed again. Not for
    // a borrowed worker, which is right for whatever setup the checkout had.
    final boolean named = !starts.isEmpty();
    final Map<Path, Setup> recorded = recordedSetups();
    final Setup setup = start.get().setup();
    final boolean outdated =
        named
            && !setup.mcpArgs().isEmpty()
            && !recorded.getOrDefault(start.get().dir(), setup).equals(setup);
    if (outdated || !take(start.get(), named, route.worker(), recorded)) {
      return routeFor(paths);
    }

    closeSuperseded();
    return route;
  }

  // Before its worker starts, so no other call finds that worker without a checkout. A checkout
  // with no MCP argfile yet borrows a worker: it has no setup to note.
  private synchronized void note(final WorkerStart start) {
    if (!start.setup().mcpArgs().isEmpty()) {
      served.put(start.dir(), start.setup());
    }
  }

  // What each checkout served so far records now. One whose .lathe/ a sync is writing again keeps
  // the setup it had; one removed (git worktree remove) has none.
  private Map<Path, Setup> recordedSetups() {
    final Map<Path, Setup> known;
    synchronized (this) {
      known = Map.copyOf(served);
    }

    final var recorded = new HashMap<Path, Setup>();
    for (final Map.Entry<Path, Setup> checkout : known.entrySet()) {
      if (Files.isDirectory(checkout.getKey())) {
        final Setup now =
            workerStart(checkout.getKey())
                .map(WorkerStart::setup)
                .filter(setup -> !setup.mcpArgs().isEmpty())
                .orElse(checkout.getValue());
        recorded.put(checkout.getKey(), now);
      }
    }

    return Map.copyOf(recorded);
  }

  // Counts a call on worker, which keeps it open, and gives up the workers no call can need. False
  // when another call gave up this one.
  private synchronized boolean take(
      final WorkerStart start,
      final boolean named,
      final WorkerProcess worker,
      final Map<Path, Setup> recorded) {
    if (workers.values().stream().noneMatch(current -> isDoneWith(current, worker))) {
      return false;
    }

    calls.merge(worker, 1, Integer::sum);
    // A call naming no file follows the last one, and must not undo one made meanwhile.
    if (named || last == null || !Files.isDirectory(last.dir())) {
      last = start;
    }

    served.keySet().removeIf(dir -> !Files.isDirectory(dir));
    served.putAll(recorded);
    final var needed = new HashSet<Setup>(served.values());
    needed.add(last.setup());
    for (final Setup setup : List.copyOf(workers.keySet())) {
      if (!needed.contains(setup)) {
        supersede(setup);
      }
    }

    return true;
  }

  // One still starting is looked at again by the next call.
  private void supersede(final Setup setup) {
    final CompletableFuture<Route> worker = workers.get(setup);
    if (worker.isDone() && isUsable(worker)) {
      workers.remove(setup);
      superseded.add(worker.join().worker());
    }
  }

  private void release(final WorkerProcess worker) {
    synchronized (this) {
      calls.computeIfPresent(worker, (key, count) -> count == 1 ? null : count - 1);
    }

    closeSuperseded();
  }

  // On threads of their own: a worker may take seconds to close its engines, and the call that
  // finds it superseded has its answer from another.
  private void closeSuperseded() {
    for (final WorkerProcess worker : takeIdleSuperseded()) {
      LOG.info(() -> "[worker] closing jdk=%s superseded".formatted(worker.javaHome()));
      final var closer = new Thread(() -> closeIdle(worker), "lathe-worker-close");
      closer.setDaemon(true);
      closer.start();
    }
  }

  private void closeIdle(final WorkerProcess worker) {
    try {
      worker.close();
    } finally {
      synchronized (this) {
        closing.remove(worker);
      }
    }
  }

  private synchronized List<WorkerProcess> takeIdleSuperseded() {
    final List<WorkerProcess> idle =
        superseded.stream().filter(worker -> !calls.containsKey(worker)).toList();
    idle.forEach(superseded::remove);
    closing.addAll(idle);
    return idle;
  }

  // A last checkout removed since (git worktree remove) has nothing to start a worker from.
  private Optional<WorkerStart> lastOrStart() {
    final WorkerStart previous = last;
    return previous != null && Files.isDirectory(previous.dir())
        ? Optional.of(previous)
        : workerStart(startDir);
  }

  // The worker for start's setup. The SDK runs tool handlers on several threads: the call that
  // reserves the setup starts its worker, on its own thread, and others of that setup wait for it.
  private Route running(final WorkerStart start) {
    final var reserved = new CompletableFuture<Route>();
    final CompletableFuture<Route> worker = reserve(start.setup(), reserved);
    if (worker == reserved) {
      reserved.completeAsync(() -> started(start), Runnable::run);
    }

    return worker.join();
  }

  // The setup's worker or start under way, else reserved in its place: there was none, its start
  // failed, or it has exited since.
  private synchronized CompletableFuture<Route> reserve(
      final Setup setup, final CompletableFuture<Route> reserved) {
    if (closed) {
      return CompletableFuture.completedFuture(Route.refused("the session has ended"));
    }

    final CompletableFuture<Route> current =
        setup.mcpArgs().isEmpty() ? onJdk(setup.javaHome()) : workers.get(setup);
    if (current != null && isUsable(current)) {
      return current;
    }

    workers.put(setup, reserved);
    return reserved;
  }

  // A checkout whose first sync has not finished has no MCP argfile to start a worker from, but any
  // worker on its JDK can answer for it, and says what is missing. The first one started, if any.
  private CompletableFuture<Route> onJdk(final Path javaHome) {
    return workers.entrySet().stream()
        .filter(entry -> entry.getKey().javaHome().equals(javaHome) && isUsable(entry.getValue()))
        .map(Map.Entry::getValue)
        .findFirst()
        .orElse(null);
  }

  // Starting or running.
  private static boolean isUsable(final CompletableFuture<Route> worker) {
    return !worker.isDone() || (!worker.isCompletedExceptionally() && worker.join().isRunning());
  }

  private Route started(final WorkerStart start) {
    if (!Files.isRegularFile(javaBinary(start.javaHome()))) {
      return Route.refused(
          "%s records the JDK %s, which is not installed (a JDK update changes its folder). Sync that checkout again to record the JDK its build uses, or set %s."
              .formatted(start.checkout(), start.javaHome(), LatheFlags.JAVA_HOME_ENV));
    }

    final Path argfile =
        start.checkout().resolve(LatheLayout.LATHE_DIR).resolve(LatheLayout.MCP_ARGS_FILE);
    if (!Files.isRegularFile(argfile)) {
      return Route.refused(
          "%s has no %s. Sync it again: %s"
              .formatted(start.checkout(), argfile, LatheLayout.SETUP_REMEDIATION));
    }

    final var t = Stopwatch.start();
    final WorkerProcess worker;
    try {
      worker =
          WorkerProcess.start(start.javaHome(), start.dir(), command.apply(start, env), mapper);
    } catch (final RuntimeException e) {
      LOG.log(Level.SEVERE, e, () -> "[worker] %s did not start".formatted(start.javaHome()));
      return Route.refused(
          "Lathe could not start its worker on %s for %s (%s). Sync that checkout again if a file it starts from is gone. Its log is in %s."
              .formatted(
                  start.javaHome(), start.checkout(), e.getMessage(), LatheLayout.logsDir()));
    }

    LOG.info(
        () ->
            "[worker] started jdk=%s checkout=%s %dms"
                .formatted(start.javaHome(), start.checkout(), t.elapsedMs()));
    return Route.to(worker);
  }

  // A worker that failed a call is closed and forgotten, so the next call starts another. Once, by
  // the first of the calls that fail with it.
  private void dropped(final WorkerProcess worker) {
    if (forget(worker)) {
      worker.close();
    }
  }

  private synchronized boolean forget(final WorkerProcess worker) {
    return workers.values().removeIf(current -> isDoneWith(current, worker));
  }

  private static boolean isDoneWith(
      final CompletableFuture<Route> start, final WorkerProcess worker) {
    return start.isDone() && !start.isCompletedExceptionally() && start.join().worker() == worker;
  }

  // Where a worker for path starts: at the nearest .lathe/ in path's own checkout, or, in a linked
  // worktree with none yet, where the worker seeds one. Empty for a path in no Lathe checkout.
  private Optional<WorkerStart> workerStart(final Path path) {
    final Path dir = Files.isDirectory(path) ? path : path.getParent();
    if (dir == null) {
      return Optional.empty();
    }

    return LatheWorkspace.rootInCheckout(dir)
        .map(root -> new WorkerStart(root, root, setup(root, root)))
        .or(
            () ->
                LatheWorkspace.worktreeRoot(dir)
                    .flatMap(worktree -> WorktreeSeed.source(worktree, dir))
                    .map(
                        seed ->
                            new WorkerStart(
                                seed.root(),
                                seed.mainRoot(),
                                setup(seed.root(), seed.mainRoot()))));
  }

  // Error Prone's and the formatters' module access is what most builds record in jvm.args, and the
  // MCP argfile grants every worker the same: such a build needs no worker of its own.
  // A build writes the files one by one: until it ends, dir keeps the setup it was served with.
  private Setup setup(final Path dir, final Path checkout) {
    final Path lathe = checkout.resolve(LatheLayout.LATHE_DIR);
    final Setup known = servedSetup(dir);
    if (known != null && LatheLock.isBuilding(LatheLayout.reactorLockFile(lathe))) {
      return known;
    }

    final List<String> mcpArgs = lines(lathe.resolve(LatheLayout.MCP_ARGS_FILE));
    final List<String> addedOptions =
        lines(lathe.resolve(LatheLayout.JVM_ARGS_FILE)).stream()
            .filter(option -> !isGranted(option, mcpArgs))
            .sorted()
            .toList();
    return new Setup(javaHome(checkout), mcpArgs, addedOptions);
  }

  private synchronized Setup servedSetup(final Path dir) {
    return served.get(dir);
  }

  // jvm.args has an option as --add-exports=x, the MCP argfile as --add-exports and x, a line each.
  private static boolean isGranted(final String option, final List<String> mcpArgs) {
    return Collections.indexOfSubList(mcpArgs, List.of(option.split("=", 2))) >= 0;
  }

  // Only compared, so in a charset that decodes any bytes: an argfile is in the OS's own. Empty for
  // a file that is missing, as jvm.args is for a build that needs no options.
  private static List<String> lines(final Path file) {
    try {
      return Files.readAllLines(file, StandardCharsets.ISO_8859_1);
    } catch (final IOException e) {
      return List.of();
    }
  }

  // LATHE_JAVA_HOME, else the JDK the checkout's build recorded, else this router's: what the
  // launcher picks, the last as the JDK the launcher started this router on. By real path, so two
  // spellings of one JDK share a worker.
  private Path javaHome(final Path checkout) {
    final String override = env.getOrDefault(LatheFlags.JAVA_HOME_ENV, "").strip();
    if (!override.isEmpty()) {
      return realPath(Path.of(override));
    }

    final Path recorded =
        checkout.resolve(LatheLayout.LATHE_DIR).resolve(LatheLayout.JAVA_HOME_FILE);
    try {
      final String home = Files.readString(recorded, StandardCharsets.UTF_8).strip();
      if (!home.isEmpty()) {
        return realPath(Path.of(home));
      }
    } catch (final IOException e) {
      LOG.fine(() -> "[route] %s not read: %s".formatted(recorded, e.getMessage()));
    }

    return realPath(Path.of(System.getProperty(LatheLayout.JAVA_HOME_PROPERTY)));
  }

  private static Path realPath(final Path path) {
    try {
      return path.toRealPath();
    } catch (final IOException e) {
      return FileUtil.absolute(path.toString());
    }
  }

  private static Path javaBinary(final Path javaHome) {
    return javaHome.resolve(LatheLayout.BIN_DIR).resolve(Platform.WINDOWS ? "java.exe" : "java");
  }

  private static String argfile(final Path file) {
    return "@%s".formatted(file);
  }

  // The router's tool list is built without engines: a worker answers every call.
  private static List<CheckoutEngine> noEngine(final List<Path> paths) {
    throw new IllegalStateException("the router answers no call itself");
  }
}
