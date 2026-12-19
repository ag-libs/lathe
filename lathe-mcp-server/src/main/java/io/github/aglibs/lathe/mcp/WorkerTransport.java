package io.github.aglibs.lathe.mcp;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Logger;
import reactor.core.publisher.Mono;

/**
 * The MCP messages of a worker process, one a line over its stdin and stdout. In place of the SDK's
 * own transport, which starts the process itself, again after a close, reads it in the default
 * charset, stops at the first line that is no message, and ends it outright on Windows. This one
 * has no say in the process: closing it ends the worker's input, on which a worker exits by itself.
 */
final class WorkerTransport implements McpClientTransport {

  private static final Logger LOG = Logger.getLogger(WorkerTransport.class.getName());

  private final BufferedReader output;
  private final OutputStream input;
  private final McpJsonMapper mapper;
  private final Consumer<String> crashReport;
  private final AtomicBoolean connected = new AtomicBoolean();
  private final CompletableFuture<Void> outputEnded = new CompletableFuture<>();

  // A JVM that crashes prints its report on stdout, also with the options that send its other
  // output to stderr: the report's lines, which start with #, go to crashReport.
  WorkerTransport(
      final Process process, final McpJsonMapper mapper, final Consumer<String> crashReport) {
    this.output = process.inputReader(StandardCharsets.UTF_8);
    this.input = process.getOutputStream();
    this.mapper = mapper;
    this.crashReport = crashReport;
  }

  // Completes when the worker sends no more, after which no request is answered.
  CompletableFuture<Void> outputEnded() {
    return outputEnded;
  }

  void awaitOutputEnd(final long millis) throws InterruptedException {
    try {
      outputEnded.get(millis, TimeUnit.MILLISECONDS);
    } catch (final ExecutionException | TimeoutException e) {
      LOG.fine(() -> "[worker] output still open after %dms".formatted(millis));
    }
  }

  // Once: the SDK connects again for a request that meets a closed client.
  @Override
  public Mono<Void> connect(final Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler) {
    return Mono.fromRunnable(
        () -> {
          if (!connected.compareAndSet(false, true)) {
            throw new IllegalStateException("the worker was closed");
          }

          final var reader = new Thread(() -> read(handler), "lathe-worker-output");
          reader.setDaemon(true);
          reader.start();
        });
  }

  @Override
  public Mono<Void> sendMessage(final JSONRPCMessage message) {
    return Mono.fromCallable(
        () -> {
          // JSON escapes a line break inside a string, so a message is one line.
          send("%s\n".formatted(mapper.writeValueAsString(message)));
          return null;
        });
  }

  @Override
  public Mono<Void> closeGracefully() {
    return Mono.fromRunnable(this::endInput);
  }

  @Override
  public <T> T unmarshalFrom(final Object data, final TypeRef<T> type) {
    return mapper.convertValue(data, type);
  }

  private void send(final String line) throws IOException {
    synchronized (input) {
      input.write(line.getBytes(StandardCharsets.UTF_8));
      input.flush();
    }
  }

  private void endInput() {
    try {
      input.close();
    } catch (final IOException e) {
      LOG.fine(() -> "[worker] input already closed: %s".formatted(e.getMessage()));
    }
  }

  private void read(final Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler) {
    try {
      String line = output.readLine();
      while (line != null) {
        message(line).ifPresent(message -> handler.apply(Mono.just(message)).subscribe());
        line = output.readLine();
      }
    } catch (final IOException e) {
      LOG.fine(() -> "[worker] output not read: %s".formatted(e.getMessage()));
    } finally {
      // A worker that can no longer answer has nothing left to run for.
      endInput();
      outputEnded.complete(null);
    }
  }

  // Empty for a line that is no message: what a JVM agent or native code prints on stdout.
  private Optional<JSONRPCMessage> message(final String line) {
    try {
      return Optional.of(McpSchema.deserializeJsonRpcMessage(mapper, line));
    } catch (final IOException | RuntimeException e) {
      if (line.startsWith("#")) {
        crashReport.accept(line);
        return Optional.empty();
      }

      LOG.warning(
          () ->
              "[worker] dropped a %d-char line that is not a JSON-RPC message"
                  .formatted(line.length()));
      return Optional.empty();
    }
  }
}
