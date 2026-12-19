package io.github.aglibs.lathe.mcp;

import static io.github.aglibs.lathe.mcp.McpFixtures.text;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.core.LatheLayout;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

// One FakeWorker process, without the router.
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class WorkerProcessTest {

  @TempDir private Path tmp;

  // A call that meets the close must not make the SDK start a second process, which the close would
  // end in place of this one.
  @Test
  void close_callsMeanwhile_endsTheWorker() throws Exception {
    final WorkerProcess worker = start();
    final ProcessHandle process = process(worker);

    final CompletableFuture<Void> closing = CompletableFuture.runAsync(worker::close);
    callUntil(closing, worker);
    closing.join();

    assertThat(process.onExit().get(10, TimeUnit.SECONDS).isAlive()).isFalse();
  }

  @Test
  void hasExited_running_false() {
    final WorkerProcess worker = start();
    try {
      assertThat(worker.hasExited()).isFalse();
    } finally {
      worker.close();
    }
  }

  private static void callUntil(final CompletableFuture<Void> closed, final WorkerProcess worker) {
    while (!closed.isDone()) {
      try {
        worker.call(outline());
      } catch (final RuntimeException closing) {
        // The calls after the first that fails are the ones this test is about.
      }
    }
  }

  private static ProcessHandle process(final WorkerProcess worker) {
    final String answer = text(worker.call(outline()));
    final String pid = answer.replaceFirst(".*pid=(\\d+) .*", "$1");
    return ProcessHandle.of(Long.parseLong(pid)).orElseThrow();
  }

  private static CallToolRequest outline() {
    return CallToolRequest.builder("outline").arguments(Map.of()).build();
  }

  private WorkerProcess start() {
    final Path java =
        Path.of(System.getProperty(LatheLayout.JAVA_HOME_PROPERTY), LatheLayout.BIN_DIR, "java");
    return WorkerProcess.start(
        tmp,
        tmp,
        List.of(
            java.toString(),
            "-cp",
            System.getProperty("java.class.path"),
            FakeWorker.class.getName(),
            tmp.toString()),
        McpJsonDefaults.getMapper());
  }
}
