package io.github.aglibs.lathe.mcp;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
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
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * The MCP server a client starts. It compiles nothing: each tool call goes to a worker, a Lathe MCP
 * server on the JDK the call's checkout records. Checkouts that record one JDK share its worker,
 * which serves them as one session does (a main checkout and its worktrees); a checkout on another
 * JDK gets its own, so no JVM compiles a checkout on a JDK it does not record.
 */
public final class LatheMcpRouter {

  private static final Logger LOG = Logger.getLogger(LatheMcpRouter.class.getName());

  // Where a worker starts: the checkout whose .lathe/ it starts from (its launcher arguments, the
  // Lathe version that checkout pins), on the JDK that checkout records.
  record WorkerStart(Path checkout, Path javaHome) {
    WorkerStart {
      ValidCheck.check().notNull(checkout, "checkout").notNull(javaHome, "javaHome").validate();
    }
  }

  // A call no worker can answer, with the reason and the step.
  static final class RouteException extends RuntimeException {
    @Serial private static final long serialVersionUID = 1L;

    RouteException(final String message) {
      super(message, null, false, false);
    }
  }

  private final Path startDir;
  private final Map<String, String> env;
  private final BiFunction<WorkerStart, Map<String, String>, List<String>> command;
  private final McpJsonMapper mapper;
  // By the JDK each records: a worker, or the start under way that calls about that JDK wait for.
  // This, last and closed change only under the lock, which is never held while a worker starts,
  // answers or closes: a JDK whose worker is slow to start holds up no call about another.
  private final Map<Path, CompletableFuture<WorkerProcess>> workers = new HashMap<>();
  // The checkout of the last call, which a call naming no file goes to, as in a session's engines.
  private WorkerStart last;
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
    try {
      return workerFor(List.of()).instructions();
    } catch (final RouteException e) {
      LOG.warning(() -> "[startup] %s".formatted(e.getMessage()));
      return workerStart(startDir).isPresent()
          ? LatheMcpServer.INSTRUCTIONS
          : LatheMcpServer.NO_WORKSPACE_PROLOG.formatted(e.getMessage());
    }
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
    for (final CompletableFuture<WorkerProcess> worker : takeAll()) {
      worker.thenAccept(WorkerProcess::close);
    }
  }

  private synchronized List<CompletableFuture<WorkerProcess>> takeAll() {
    closed = true;
    final List<CompletableFuture<WorkerProcess>> taken = List.copyOf(workers.values());
    workers.clear();
    return taken;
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
    final WorkerProcess worker;
    try {
      worker = workerFor(LatheMcpTools.routingPaths(request));
    } catch (final RuntimeException e) {
      LOG.info(() -> "[route] %s %dms refused".formatted(tool, t.elapsedMs()));
      return McpText.error(e.getMessage());
    }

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
    }
  }

  // The worker for the checkouts a call's paths are in. A path in Lathe's cache (a dependency's or
  // the JDK's sources) or in no checkout goes to the last worker, which says whether it reads it;
  // a call with no other path goes there too, before any call to the start directory's. Only a
  // call a worker can take becomes the last.
  private WorkerProcess workerFor(final List<Path> paths) {
    final WorkerStart start = startFor(paths);
    final WorkerProcess worker = running(start);
    setLast(start);
    return worker;
  }

  private WorkerStart startFor(final List<Path> paths) {
    final Map<Path, WorkerStart> starts = new LinkedHashMap<>();
    for (final Path path : paths) {
      if (!path.startsWith(LatheLayout.userCacheRoot())) {
        workerStart(path).ifPresent(start -> starts.putIfAbsent(start.javaHome(), start));
      }
    }

    if (starts.size() > 1) {
      throw new RouteException(
          "The files are in checkouts on %d JDKs (%s): call once for each checkout."
              .formatted(
                  starts.size(),
                  String.join(", ", starts.keySet().stream().map(Path::toString).toList())));
    }

    return starts.isEmpty() ? lastOrStart() : starts.values().iterator().next();
  }

  // A last checkout removed since (git worktree remove) has nothing to start a worker from.
  private WorkerStart lastOrStart() {
    final WorkerStart previous = last();
    if (previous != null && Files.isDirectory(previous.checkout())) {
      return previous;
    }

    return workerStart(startDir)
        .orElseThrow(() -> new RouteException(EngineRegistry.noWorkspace(startDir)));
  }

  private synchronized WorkerStart last() {
    return last;
  }

  private synchronized void setLast(final WorkerStart start) {
    last = start;
  }

  // The worker on start's JDK. The SDK runs tool handlers on several threads: the call that
  // reserves the JDK starts its worker, on its own thread, and others about that JDK wait for it.
  private WorkerProcess running(final WorkerStart start) {
    final var reserved = new CompletableFuture<WorkerProcess>();
    final CompletableFuture<WorkerProcess> worker = reserve(start.javaHome(), reserved);
    if (worker == reserved) {
      reserved.completeAsync(() -> started(start), Runnable::run);
    }

    try {
      return worker.join();
    } catch (final CompletionException e) {
      if (e.getCause() instanceof final RouteException reason) {
        throw reason;
      }

      throw e;
    }
  }

  // The JDK's worker or start under way, else reserved in its place: there was none, its start
  // failed, or it has exited since.
  private synchronized CompletableFuture<WorkerProcess> reserve(
      final Path javaHome, final CompletableFuture<WorkerProcess> reserved) {
    if (closed) {
      throw new RouteException("the session has ended");
    }

    final CompletableFuture<WorkerProcess> current = workers.get(javaHome);
    if (current != null && (!current.isDone() || isRunning(current))) {
      return current;
    }

    workers.put(javaHome, reserved);
    return reserved;
  }

  private static boolean isRunning(final CompletableFuture<WorkerProcess> completed) {
    return !completed.isCompletedExceptionally() && !completed.join().hasExited();
  }

  private WorkerProcess started(final WorkerStart start) {
    if (!Files.isRegularFile(javaBinary(start.javaHome()))) {
      throw new RouteException(
          "%s records the JDK %s, which is not installed (a JDK update changes its folder). Sync that checkout again to record the JDK its build uses, or set %s."
              .formatted(start.checkout(), start.javaHome(), LatheFlags.JAVA_HOME_ENV));
    }

    final Path argfile =
        start.checkout().resolve(LatheLayout.LATHE_DIR).resolve(LatheLayout.MCP_ARGS_FILE);
    if (!Files.isRegularFile(argfile)) {
      throw new RouteException(
          "%s has no %s. Sync it again: %s"
              .formatted(start.checkout(), argfile, LatheLayout.SETUP_REMEDIATION));
    }

    final var t = Stopwatch.start();
    final WorkerProcess worker;
    try {
      worker =
          WorkerProcess.start(
              start.javaHome(), start.checkout(), command.apply(start, env), mapper);
    } catch (final RuntimeException e) {
      LOG.log(Level.SEVERE, e, () -> "[worker] %s did not start".formatted(start.javaHome()));
      throw new RouteException(
          "Lathe could not start its worker on %s for %s (%s). Its log is in %s."
              .formatted(
                  start.javaHome(), start.checkout(), e.getMessage(), LatheLayout.logsDir()));
    }

    LOG.info(
        () ->
            "[worker] started jdk=%s checkout=%s %dms"
                .formatted(start.javaHome(), start.checkout(), t.elapsedMs()));
    return worker;
  }

  // A worker that failed a call is closed and forgotten, so the next call starts another. Once, by
  // the first of the calls that fail with it.
  private void dropped(final WorkerProcess worker) {
    if (forget(worker)) {
      worker.close();
    }
  }

  private synchronized boolean forget(final WorkerProcess worker) {
    final CompletableFuture<WorkerProcess> current = workers.get(worker.javaHome());
    return current != null
        && current.isDone()
        && !current.isCompletedExceptionally()
        && current.join() == worker
        && workers.remove(worker.javaHome(), current);
  }

  // The checkout a worker for path starts from: path's own (the nearest .lathe/ in its checkout),
  // or, in a linked worktree with none yet, its main checkout's, which the worker seeds the
  // worktree from. Empty for a path in no Lathe checkout.
  private Optional<WorkerStart> workerStart(final Path path) {
    final Path dir = Files.isDirectory(path) ? path : path.getParent();
    if (dir == null) {
      return Optional.empty();
    }

    final Optional<Path> own = LatheWorkspace.rootInCheckout(dir);
    final Optional<Path> checkout =
        own.isPresent()
            ? own
            : LatheWorkspace.worktreeRoot(dir)
                .flatMap(LatheWorkspace::mainCheckout)
                .flatMap(LatheWorkspace::rootInCheckout);
    return checkout.map(root -> new WorkerStart(root, javaHome(root)));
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
