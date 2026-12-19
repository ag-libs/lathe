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

// A worker for the router's tests: it answers the MCP handshake and every tool call with the JDK it
// was started for (its argument), its pid, its directory and the call's file and query, and exits
// at the end
// of its input, as a real worker does. It compiles nothing.
final class FakeWorker {

  // A tool this worker does not have, as a worker pinned to an older Lathe lacks a newer tool.
  static final String LACKED_TOOL = "run_test";

  // A tool this worker dies of.
  static final String FATAL_TOOL = "format_file";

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
        out.println(answer(mapper, request, args[0]));
      }

      line = in.readLine();
    }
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
    if (FATAL_TOOL.equals(params.get("name"))) {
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
