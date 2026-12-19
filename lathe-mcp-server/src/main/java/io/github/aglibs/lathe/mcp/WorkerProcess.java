package io.github.aglibs.lathe.mcp;

import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import reactor.core.publisher.Mono;

/**
 * A worker the router started: a Lathe MCP server on one JDK, which the router talks to as an MCP
 * client over the worker's stdin and stdout. The worker's stderr (its startup lines, a JVM that
 * fails to start) goes to the router's log.
 */
final class WorkerProcess {

  private static final Logger LOG = Logger.getLogger(WorkerProcess.class.getName());

  // A tool takes as long as it needs (a test run, the first compile of a large module): the
  // client's own timeout is the one that ends a call.
  private static final Duration CALL_TIMEOUT = Duration.ofHours(1);
  // A worker opens the checkout it starts in before it answers the handshake.
  private static final Duration START_TIMEOUT = Duration.ofMinutes(2);
  // A worker closes its engines first; one that takes longer is left to end with its input.
  private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(10);

  private final Path javaHome;
  private final McpAsyncClient client;
  // Completed when the process exits, exceptionally when it could not be started.
  private final CompletableFuture<Void> exited;
  // exited, as what a wait for an answer ends on; shared, so a call leaves nothing behind on it.
  private final Mono<Void> gone;
  private final String instructions;

  private WorkerProcess(
      final Path javaHome,
      final McpAsyncClient client,
      final CompletableFuture<Void> exited,
      final Mono<Void> gone) {
    this.javaHome = javaHome;
    this.client = client;
    this.exited = exited;
    this.gone = gone;
    final String given = client.getServerInstructions();
    this.instructions = given == null ? "" : given;
  }

  // Starts command in dir and completes the MCP handshake with it; throws when the worker does not
  // start, exits, or does not answer in time.
  static WorkerProcess start(
      final Path javaHome, final Path dir, final List<String> command, final McpJsonMapper mapper) {
    final var parameters =
        ServerParameters.builder(command.get(0)).args(command.subList(1, command.size())).build();
    final var exited = new CompletableFuture<Void>();
    final Mono<Void> gone = Mono.fromFuture(exited, true).cache();
    final var connected = new AtomicBoolean();
    final var transport =
        new StdioClientTransport(parameters, mapper) {
          // The SDK starts the server in the client's directory; a worker reads the .lathe/ of the
          // directory it starts in.
          @Override
          protected ProcessBuilder getProcessBuilder() {
            return super.getProcessBuilder().directory(dir.toFile());
          }

          // The SDK starts the process here, and only logs a process that does not start. It also
          // connects again for a request that meets a closed client: that would start a second
          // process, and the close under way would end it in place of the first.
          @Override
          public Mono<Void> connect(
              final Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler) {
            if (!connected.compareAndSet(false, true)) {
              return Mono.error(new IllegalStateException("the worker was closed"));
            }

            return super.connect(handler)
                .doOnSuccess(started -> watchExit(this, javaHome, exited))
                .doOnError(exited::completeExceptionally);
          }
        };
    transport.setStdErrorHandler(
        line -> LOG.info(() -> "[worker] %s stderr %s".formatted(javaHome, line)));
    final McpAsyncClient client =
        McpClient.async(transport)
            .requestTimeout(CALL_TIMEOUT)
            .initializationTimeout(START_TIMEOUT)
            .build();
    // Ends the client's threads, also when nothing calls a worker that exited while idle.
    exited.whenComplete((ended, failure) -> client.close());
    try {
      answered(client.initialize(), gone);
    } catch (final RuntimeException e) {
      client.close();
      throw e;
    }

    return new WorkerProcess(javaHome, client, exited, gone);
  }

  Path javaHome() {
    return javaHome;
  }

  String instructions() {
    return instructions;
  }

  boolean hasExited() {
    return exited.isDone();
  }

  // Throws when the worker has exited, or exits before it answers.
  CallToolResult call(final CallToolRequest request) {
    return answered(client.callTool(request), gone);
  }

  // The SDK ends the process once its input closes: a worker closes its engines on that signal
  // (SIGTERM; on Windows the process is ended outright, and the next server sweeps its temp dirs).
  void close() {
    try {
      client.closeGracefully().block(CLOSE_TIMEOUT);
    } catch (final RuntimeException e) {
      LOG.log(Level.WARNING, e, () -> "[worker] %s did not close cleanly".formatted(javaHome));
    } finally {
      client.close();
    }
  }

  // The answer, or the end of the process if that comes first: the SDK leaves a request to a
  // process that is gone waiting for its timeout.
  private static <T> T answered(final Mono<T> answer, final Mono<Void> gone) {
    return Mono.firstWithSignal(
            gone.then(Mono.<T>error(() -> new IllegalStateException("the worker has exited"))),
            answer)
        .block();
  }

  private static void watchExit(
      final StdioClientTransport transport,
      final Path javaHome,
      final CompletableFuture<Void> exited) {
    final var watcher =
        new Thread(
            () -> {
              try {
                transport.awaitForExit();
              } finally {
                LOG.info(() -> "[worker] %s exited".formatted(javaHome));
                exited.complete(null);
              }
            },
            "lathe-worker-exit %s".formatted(javaHome));
    watcher.setDaemon(true);
    watcher.start();
  }
}
