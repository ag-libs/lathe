package com.example.verify;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.itsupport.LspSession;
import io.github.aglibs.lathe.itsupport.McpSession;
import io.github.aglibs.lathe.itsupport.Os;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;

/**
 * One MCP session, started in the fixture as an agent starts it in a main checkout, asked about a
 * sibling checkout and a worktree nested inside the fixture, which it sets up from the fixture's
 * .lathe/: each call is answered by the engine of the file's own checkout, and names it. Its own
 * session, as a call naming no file goes to the checkout of the last call, which the smoke test's
 * calls must not see.
 */
@Timeout(value = 60, unit = SECONDS, threadMode = ThreadMode.SEPARATE_THREAD)
class McpWorktreesTest {

  private static final Path ROOT = LspSession.ROOT;
  private static final Path GREETER = Path.of("core/src/main/java/com/example/core/Greeter.java");

  private static Path sibling;
  private static McpSession mcp;

  // The sibling is a checkout of its own with an empty .lathe/: enough for an engine of its own,
  // which compiles none of its files.
  @BeforeAll
  @Timeout(value = 60, unit = SECONDS, threadMode = ThreadMode.SEPARATE_THREAD)
  static void start() throws Exception {
    sibling = ROOT.resolveSibling("%s-feature".formatted(ROOT.getFileName()));
    Files.createDirectories(sibling.resolve(".git"));
    Files.createDirectories(sibling.resolve(".lathe"));
    copyGreeter(sibling);
    mcp = McpSession.start();
  }

  @AfterAll
  static void stop() throws Exception {
    if (mcp != null) {
      mcp.stop();
    }

    // After the session, which held the nested worktree's engine open: Os.deleteTree waits out a
    // Windows JVM that still holds its files for a moment.
    for (final Path made : List.of(sibling, ROOT.resolve(".claude"), ROOT.resolve(".git"))) {
      if (made != null && Files.exists(made)) {
        Os.deleteTree(made);
      }
    }
  }

  @Test
  void getDiagnostics_mainAndSiblingCheckout_eachAnsweredByItsOwn() throws Exception {
    final String main = diagnostics(ROOT.resolve(GREETER));
    final String feature = diagnostics(sibling.resolve(GREETER));

    assertThat(main).contains("Checkout: %s".formatted(Os.json(ROOT)));
    assertThat(feature)
        .contains("was not checked")
        .contains("Checkout: %s".formatted(Os.json(sibling)));
  }

  // The checkout's own sync script, by its absolute path, so the agent can run it from anywhere.
  @Test
  void workspaceSummary_root_answersForThatCheckout() throws Exception {
    final String main =
        mcp.callTool("workspace_summary", "{\"root\":\"%s\"}".formatted(Os.json(ROOT)));
    final String feature =
        mcp.callTool("workspace_summary", "{\"root\":\"%s\"}".formatted(Os.json(sibling)));

    assertThat(main)
        .contains("core")
        .contains(Os.json(ROOT.resolve(".lathe").resolve("lathe-sync")))
        .contains("Checkout: %s".formatted(Os.json(ROOT)));
    assertThat(feature).contains("Checkout: %s".formatted(Os.json(sibling)));
  }

  // Claude Code's worktrees sit inside the checkout they come from: one without its own .lathe/ is
  // set up from the fixture's on its first call, and answered by an engine of its own.
  @Test
  void getDiagnostics_nestedWorktreeWithoutLathe_seededFromTheMainCheckout() throws Exception {
    final Path nested = Files.createDirectories(ROOT.resolve(".claude/worktrees/x"));
    // The fixture as a main checkout, which git worktree add would leave this way.
    final Path gitDir = Files.createDirectories(ROOT.resolve(".git/worktrees/x"));
    Files.writeString(gitDir.resolve("commondir"), "../..");
    Files.writeString(nested.resolve(".git"), "gitdir: %s%n".formatted(gitDir));
    copyGreeter(nested);

    final String response = diagnostics(nested.resolve(GREETER));

    assertThat(response)
        .doesNotContain("\"isError\":true")
        .contains("Checkout: %s".formatted(Os.json(nested)));
    assertThat(nested.resolve(".lathe").resolve("workspace.json"))
        .content()
        .contains(Os.json(nested))
        .doesNotContain(Os.json(ROOT.resolve("core")));
  }

  private static String diagnostics(final Path file) throws Exception {
    return mcp.callTool("get_diagnostics", "{\"file\":\"%s\"}".formatted(Os.json(file)));
  }

  private static void copyGreeter(final Path checkout) throws Exception {
    final Path copy = checkout.resolve(GREETER);
    Files.createDirectories(copy.getParent());
    Files.copy(ROOT.resolve(GREETER), copy, StandardCopyOption.REPLACE_EXISTING);
  }
}
