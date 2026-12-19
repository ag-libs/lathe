package io.github.aglibs.lathe.mcp;

import io.github.aglibs.lathe.core.IOUtil;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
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
  // Its exit and its last errors reach the router a moment after its output ends.
  private static final long EXIT_TIMEOUT_MILLIS = 1_000;

  // What does not tell why a worker stopped: stack frames, Lathe's running log, and of a crashed
  // JVM's report all but the signal, the frame and the file with the details.
  private static final Pattern NO_ERROR =
      Pattern.compile(
          """
          \\s.*|\\s*|\\d{4}-\\S+ (%s)\\s.*|#\\s*|#.*replay_pid.*|#\\s+(JRE version|Java VM|Core dump|\
          No core dump|CreateCoredump|Compiler replay|If you would|https?:|The crash happened|\
          See problematic).*"""
              .formatted(runningLogLevels()));
  private static final int KEPT_ERRORS = 10;
  private static final int MAX_ERROR_LENGTH = 300;

  private final Path javaHome;
  private final Process process;
  private final WorkerTransport transport;
  private final McpAsyncClient client;
  // What a wait for an answer ends on when the worker can give none; shared, so a call leaves
  // nothing behind on it.
  private final Mono<Void> gone;
  private final Thread errorReader;
  private final Deque<String> lastErrors = new ArrayDeque<>();

  private WorkerProcess(final Path javaHome, final Process process, final McpJsonMapper mapper) {
    this.javaHome = javaHome;
    this.process = process;
    this.transport = new WorkerTransport(process, mapper, this::errorLine);
    this.client =
        McpClient.async(transport)
            .requestTimeout(CALL_TIMEOUT)
            .initializationTimeout(START_TIMEOUT)
            .build();
    final CompletableFuture<Void> ended =
        CompletableFuture.anyOf(process.onExit(), transport.outputEnded()).thenRun(() -> {});
    this.gone = Mono.fromFuture(ended, true).cache();
    this.errorReader = new Thread(this::readErrors, "lathe-worker-errors");
    errorReader.setDaemon(true);
  }

  // As java.util.logging prints them: in the language of the machine, which the worker shares.
  private static String runningLogLevels() {
    return Stream.of(Level.INFO, Level.CONFIG, Level.FINE, Level.FINER, Level.FINEST)
        .map(level -> Pattern.quote(level.getLocalizedName()))
        .collect(Collectors.joining("|"));
  }

  // Starts command in dir and completes the MCP handshake with it; throws when the worker does not
  // start, exits, or does not answer in time.
  static WorkerProcess start(
      final Path javaHome, final Path dir, final List<String> command, final McpJsonMapper mapper) {
    final Process process =
        IOUtil.unchecked(() -> new ProcessBuilder(command).directory(dir.toFile()).start());
    final var worker = new WorkerProcess(javaHome, process, mapper);
    try {
      worker.errorReader.start();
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

  // Throws when the worker has exited, or exits before it answers, with the reason it gave.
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
    try {
      return Mono.firstWithSignal(
              gone.then(Mono.<T>error(() -> new IllegalStateException("the worker has exited"))),
              answer)
          .block();
    } catch (final McpError e) {
      throw e;
    } catch (final RuntimeException e) {
      throw new IllegalStateException(failure(e), e);
    }
  }

  // How the worker ended, or what failed when it still runs.
  private String failure(final RuntimeException e) {
    try {
      if (!process.waitFor(EXIT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
        return e.getMessage();
      }

      errorReader.join(EXIT_TIMEOUT_MILLIS);
      transport.awaitOutputEnd(EXIT_TIMEOUT_MILLIS);
    } catch (final InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return e.getMessage();
    }

    final String exit = "it exited with code %d".formatted(process.exitValue());
    synchronized (lastErrors) {
      return lastErrors.isEmpty()
          ? exit
          : "%s; its last errors: %s".formatted(exit, String.join(" | ", lastErrors));
    }
  }

  private void readErrors() {
    try (final BufferedReader errors = process.errorReader(StandardCharsets.UTF_8)) {
      errors.lines().forEach(this::errorLine);
    } catch (final IOException | RuntimeException e) {
      LOG.fine(() -> "[worker] %s stderr not read: %s".formatted(javaHome, e.getMessage()));
    }
  }

  private void errorLine(final String line) {
    LOG.info(() -> "[worker] %s printed %s".formatted(javaHome, line));
    if (NO_ERROR.matcher(line).matches()) {
      return;
    }

    synchronized (lastErrors) {
      lastErrors.add(line.substring(0, Math.min(line.length(), MAX_ERROR_LENGTH)));
      if (lastErrors.size() > KEPT_ERRORS) {
        lastErrors.remove();
      }
    }
  }
}
