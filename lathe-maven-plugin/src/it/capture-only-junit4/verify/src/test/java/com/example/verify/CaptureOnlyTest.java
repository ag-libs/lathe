package com.example.verify;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.itsupport.LspSession;
import io.github.aglibs.lathe.itsupport.McpSession;
import io.github.aglibs.lathe.itsupport.Os;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;

// The capture-only build before this one ran no JUnit 4 test of legacy or current, on Surefire 2.22
// and 3.5, and captured the launch of both.
class CaptureOnlyTest {

  private static final Path ROOT = LspSession.ROOT;

  // Before and after in one test: the replay leaves the mark no build may.
  @Test
  @Timeout(value = 120, unit = SECONDS, threadMode = ThreadMode.SEPARATE_THREAD)
  void captureOnlyBuild_junit4WithoutVintage_runsNoTestAndItsLaunchReplays() throws Exception {
    for (final String module : new String[] {"legacy", "current"}) {
      assertThat(ROOT.resolve(module).resolve("ran.txt")).doesNotExist();
      assertThat(ROOT.resolve(".lathe").resolve(module).resolve("test-launch.json"))
          .isRegularFile();
    }

    final McpSession mcp = McpSession.start();
    try {
      for (final String test :
          new String[] {
            "legacy/src/test/java/com/example/LegacyTest.java",
            "current/src/test/java/com/example/CurrentTest.java"
          }) {
        assertThat(
                mcp.callTool(
                    "run_test", "{\"file\":\"%s\"}".formatted(Os.json(ROOT.resolve(test)))))
            .contains("1 passed, 0 failed");
      }
    } finally {
      mcp.stop();
    }

    assertThat(ROOT.resolve("legacy/ran.txt")).exists();
    assertThat(ROOT.resolve("current/ran.txt")).exists();
  }
}
