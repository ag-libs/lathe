package io.github.aglibs.lathe.mcp;

import io.github.aglibs.lathe.core.IOUtil;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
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
  // A worker closes its engines before it exits.
  private static final long CLOSE_TIMEOUT_SECONDS = 10;

  private final Path javaHome;
  private final Process process;
  private final WorkerTransport transport;
  private final McpAsyncClient client;
  // What a wait for an answer ends on when the worker can give none; shared, so a call leaves
  // nothing behind on it.
  private final Mono<Void> gone;

  private WorkerProcess(final Path javaHome, final Process process, final McpJsonMapper mapper) {
    this.javaHome = javaHome;
    this.process = process;
    this.transport = new WorkerTransport(process, mapper);
    this.client =
        McpClient.async(transport)
            .requestTimeout(CALL_TIMEOUT)
            .initializationTimeout(START_TIMEOUT)
            .build();
    final CompletableFuture<Void> ended =
        CompletableFuture.anyOf(process.onExit(), transport.outputEnded()).thenRun(() -> {});
    this.gone = Mono.fromFuture(ended, true).cache();
  }

  // Starts command in dir and completes the MCP handshake with it; throws when the worker does not
  // start, exits, or does not answer in time.
  static WorkerProcess start(
      final Path javaHome, final Path dir, final List<String> command, final McpJsonMapper mapper) {
    final Process process =
        IOUtil.unchecked(() -> new ProcessBuilder(command).directory(dir.toFile()).start());
    final var worker = new WorkerProcess(javaHome, process, mapper);
    try {
      worker.logErrors();
      worker.answered(worker.client.initialize());
    } catch (final RuntimeException e) {
      worker.close();
      throw e;
    }

    return worker;
  }

  Path javaHome() {
    return javaHome;
  }

  String instructions() {
    final String given = client.getServerInstructions();
    return given == null ? "" : given;
  }

  // By the process itself, as its exit reaches the waits a moment later.
  boolean hasExited() {
    return transport.outputEnded().isDone() || !process.toHandle().isAlive();
  }

  // Throws when the worker has exited, or exits before it answers.
  CallToolResult call(final CallToolRequest request) {
    return answered(client.callTool(request));
  }

  // Ends the worker's input, on which it closes its engines, deletes its temp dirs, kills the test
  // runs it started and exits: on Windows too, where ending the process would skip all of it. One
  // that does not exit in time is killed, with what it started.
  void close() {
    client.close();
    try {
      if (process.waitFor(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        return;
      }
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    }

    LOG.warning(() -> "[worker] %s did not exit, killed".formatted(javaHome));
    process.descendants().forEach(ProcessHandle::destroyForcibly);
    process.destroyForcibly();
  }

  // The answer, or the end of the worker if that comes first: the SDK would leave the request
  // waiting for its timeout.
  private <T> T answered(final Mono<T> answer) {
    return Mono.firstWithSignal(
            gone.then(Mono.<T>error(() -> new IllegalStateException("the worker has exited"))),
            answer)
        .block();
  }

  private void logErrors() {
    final var reader = new Thread(this::readErrors, "lathe-worker-errors");
    reader.setDaemon(true);
    reader.start();
  }

  private void readErrors() {
    try (final BufferedReader errors = process.errorReader(StandardCharsets.UTF_8)) {
      errors
          .lines()
          .forEach(line -> LOG.info(() -> "[worker] %s stderr %s".formatted(javaHome, line)));
    } catch (final IOException | RuntimeException e) {
      LOG.fine(() -> "[worker] %s stderr not read: %s".formatted(javaHome, e.getMessage()));
    }
  }
}
