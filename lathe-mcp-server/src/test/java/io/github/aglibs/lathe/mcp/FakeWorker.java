package io.github.aglibs.lathe.mcp;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.logging.Level;

// A worker for the router's tests: it answers the MCP handshake and every tool call with the JDK it
// was started for (its argument), its pid, its directory and the call's file and query, and exits
// at the end
// of its input, as a real worker does. It compiles nothing.
final class FakeWorker {

  // A tool this worker does not have, as a worker pinned to an older Lathe lacks a newer tool.
  static final String LACKED_TOOL = "run_test";

  // A tool this worker dies of.
  static final String FATAL_TOOL = "format_file";

  // What it logs as it dies, as a real worker does: the running log, then the failure.
  static final String RUNNING_LOG =
      "2026-01-01T10:00:00.000+0000 %-7s [open] App.java".formatted(Level.INFO.getLocalizedName());
  static final String FAILURE = "java.lang.NoSuchFieldError: endPositions";

  // A tool its JVM crashes in, with what a JVM prints on stdout then (a real report, shortened).
  static final String CRASH_TOOL = "rename_symbol";
  static final String CRASH_SIGNAL = "SIGSEGV (0xb) at pc=0x00007b68a24ac8e0";
  static final String CRASH_FRAME = "C  [libc.so.6+0xac8e0]";
  static final String CRASH_FILE = "/repo/hs_err_pid1.log";
  static final String CRASH_FOOTER = "submit a bug report";
  private static final String CRASH_REPORT =
      """
      #
      # A fatal error has been detected by the Java Runtime Environment:
      #
      #  %s, pid=1, tid=1
      #
      # JRE version: OpenJDK Runtime Environment (27.0+35) (build 27+35-FR)
      # Java VM: OpenJDK 64-Bit Server VM (27+35-FR, mixed mode, g1 gc, linux-amd64)
      # Problematic frame:
      # %s
      #
      # No core dump will be written. Core dumps have been disabled.
      #
      # An error report file with more information is saved as:
      # %s
      #
      # Compiler replay data is saved as:
      # /repo/replay_pid1.log
      #
      # If you would like to %s, please visit:
      #   https://example.com/issues/
      #"""
          .formatted(CRASH_SIGNAL, CRASH_FRAME, CRASH_FILE, CRASH_FOOTER);

  // A tool that answers only when the test writes OPEN in the JDK folder; it writes STARTING there.
  static final String SLOW_TOOL = "get_diagnostics";

  // A JDK folder of this name starts slowly: its worker writes its pid to STARTING there, then
  // answers nothing
  // until the test writes OPEN.
  static final String GATED_JDK = "jdk-gated";
  static final String STARTING = "starting";
  static final String OPEN = "open";

  private FakeWorker() {}

  public static void main(final String[] args) throws IOException, InterruptedException {
    final Path jdk = Path.of(args[0]);
    if (jdk.endsWith(GATED_JDK)) {
      Files.writeString(jdk.resolve(STARTING), Long.toString(ProcessHandle.current().pid()));
      awaitFile(jdk.resolve(OPEN));
    }

    final McpJsonMapper mapper = McpJsonDefaults.getMapper();
    final var out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
    // As a debugger agent does on its JVM's stdout, before anything else is written.
    out.println("Listening for transport dt_socket at address: 5005");
    final var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    String line = in.readLine();
    while (line != null) {
      if (McpSchema.deserializeJsonRpcMessage(mapper, line)
          instanceof final JSONRPCRequest request) {
        if (request.params() instanceof final Map<?, ?> params
            && SLOW_TOOL.equals(params.get("name"))) {
          answerSlowly(out, mapper, request, jdk);
        } else {
          out.println(answer(mapper, request, args[0]));
        }
      }

      line = in.readLine();
    }
  }

  // On a thread of its own, as a real worker's tools run: the end of its input still ends it.
  private static void answerSlowly(
      final PrintStream out,
      final McpJsonMapper mapper,
      final JSONRPCRequest request,
      final Path jdk) {
    final var answering =
        new Thread(
            () -> {
              try {
                Files.writeString(jdk.resolve(STARTING), "");
                awaitFile(jdk.resolve(OPEN));
                out.println(answer(mapper, request, jdk.toString()));
              } catch (final IOException | InterruptedException e) {
                throw new IllegalStateException(e);
              }
            },
            "slow-answer");
    answering.setDaemon(true);
    answering.start();
  }

  // Ends too when the folder is gone: a test that failed never writes the file.
  static void awaitFile(final Path file) throws InterruptedException {
    while (Files.notExists(file) && Files.isDirectory(file.getParent())) {
      Thread.sleep(10);
    }
  }

  private static String answer(
      final McpJsonMapper mapper, final JSONRPCRequest request, final String jdk)
      throws IOException {
    final String id = mapper.writeValueAsString(request.id());
    final Map<?, ?> params = request.params() instanceof final Map<?, ?> map ? map : Map.of();
    final boolean lacked =
        "tools/call".equals(request.method()) && LACKED_TOOL.equals(params.get("name"));
    if (CRASH_TOOL.equals(params.get("name"))) {
      System.out.println(CRASH_REPORT);
      System.out.flush();
      Runtime.getRuntime().halt(134);
    }

    if (FATAL_TOOL.equals(params.get("name"))) {
      System.err.println(RUNNING_LOG);
      System.err.println(FAILURE);
      System.err.println("\tat com.example.Processor.init(Processor.java:1)");
      Runtime.getRuntime().halt(1);
    }

    return switch (lacked ? LACKED_TOOL : request.method()) {
      case "initialize" ->
          """
          {"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":%s,"capabilities":{"tools":{}},\
          "serverInfo":{"name":"fake","version":"1"},"instructions":%s}}"""
              .formatted(
                  id,
                  mapper.writeValueAsString(params.get("protocolVersion")),
                  mapper.writeValueAsString("fake worker on %s".formatted(jdk)));
      case LACKED_TOOL ->
          """
          {"jsonrpc":"2.0","id":%s,"error":{"code":-32602,"message":"Unknown tool: %s"}}"""
              .formatted(id, LACKED_TOOL);
      case "tools/call" ->
          """
          {"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":%s}],"isError":false}}"""
              .formatted(id, mapper.writeValueAsString(text(params, jdk)));
      default ->
          """
          {"jsonrpc":"2.0","id":%s,"result":{}}"""
              .formatted(id);
    };
  }

  private static String text(final Map<?, ?> params, final String jdk) {
    final Object arguments = params.get("arguments");
    final Object file = arguments instanceof final Map<?, ?> map ? map.get("file") : null;
    final Object query = arguments instanceof final Map<?, ?> map ? map.get("query") : null;
    return "jdk=%s pid=%d dir=%s file=%s query=%s"
        .formatted(jdk, ProcessHandle.current().pid(), Path.of("").toAbsolutePath(), file, query);
  }
}
