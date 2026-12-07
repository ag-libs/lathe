package io.github.aglibs.lathe.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LatheWorkspaceTest {

  @TempDir private Path tempDir;

  // The value the run set (false on CI, which the build's CI variable would otherwise turn true),
  // put back after each test that changes it.
  private String disabledBefore;

  @BeforeEach
  void saveProperty() {
    disabledBefore = System.getProperty(LatheFlags.DISABLED);
  }

  @AfterEach
  void restoreProperty() {
    if (disabledBefore == null) {
      System.clearProperty(LatheFlags.DISABLED);
    } else {
      System.setProperty(LatheFlags.DISABLED, disabledBefore);
    }
  }

  @Test
  void findRoot_nestedPath_returnsWorkspaceRoot() throws IOException {
    final Path workspace = tempDir.resolve("workspace");
    final Path source = workspace.resolve("app/src/main/java/com/example/App.java");
    Files.createDirectories(workspace.resolve(LatheLayout.LATHE_DIR));
    Files.createDirectories(source.getParent());
    Files.writeString(source, "class App {}");

    assertThat(LatheWorkspace.findRoot(source.getParent())).contains(workspace);
  }

  // A build disabled by lathe.disabled (or CI) finds no workspace; a server still reads the one a
  // build wrote.
  @Test
  void findRoot_disabled_returnsEmptyButNearestRootFindsIt() throws IOException {
    final Path workspace = tempDir.resolve("workspace");
    final Path module = Files.createDirectories(workspace.resolve("app/src"));
    Files.createDirectories(workspace.resolve(LatheLayout.LATHE_DIR));
    System.setProperty(LatheFlags.DISABLED, "true");

    assertThat(LatheWorkspace.findRoot(module)).isEmpty();
    assertThat(LatheWorkspace.nearestRoot(module, null)).contains(workspace);
  }

  @Test
  void findRoot_missingMarker_returnsEmpty() throws IOException {
    final Path source = tempDir.resolve("app/src/main/java/com/example/App.java");
    Files.createDirectories(source.getParent());
    Files.writeString(source, "class App {}");

    assertThat(LatheWorkspace.findRoot(source.getParent())).isEmpty();
  }

  @Test
  void findRoot_markerOnlyAboveCeiling_returnsEmpty() throws IOException {
    // A parent repo has .lathe/; a nested checkout under it (e.g. a git worktree) has none. The
    // search from the nested module must stop at the ceiling and NOT adopt the parent's .lathe/.
    final Path parent = tempDir.resolve("parent");
    Files.createDirectories(parent.resolve(LatheLayout.LATHE_DIR));
    final Path nestedRoot = parent.resolve("nested");
    final Path module = nestedRoot.resolve("module-a");
    Files.createDirectories(module);

    assertThat(LatheWorkspace.findRoot(module, nestedRoot)).isEmpty();
    // Unbounded, it would climb into the parent — the leaky behaviour the ceiling prevents.
    assertThat(LatheWorkspace.findRoot(module, null)).contains(parent);
  }

  @Test
  void findRoot_markerAtOrBelowCeiling_returnsIt() throws IOException {
    final Path reactor = tempDir.resolve("reactor");
    Files.createDirectories(reactor.resolve(LatheLayout.LATHE_DIR));
    final Path module = reactor.resolve("app/src/main/java");
    Files.createDirectories(module);

    assertThat(LatheWorkspace.findRoot(module, reactor)).contains(reactor);
  }

  @Test
  void findRoot_disabledPropertyTrue_returnsEmptyEvenWithMarker() throws IOException {
    final Path workspace = tempDir.resolve("workspace");
    Files.createDirectories(workspace.resolve(LatheLayout.LATHE_DIR));
    System.setProperty(LatheFlags.DISABLED, "true");

    assertThat(LatheWorkspace.findRoot(workspace)).isEmpty();
  }

  @Test
  void rootInCheckout_siblingWorktrees_eachFindsItsOwnRoot() throws IOException {
    final Path main = clone(tempDir.resolve("repo"));
    final Path feature = worktree(tempDir.resolve("repo-feature"), main, "repo-feature");
    Files.createDirectories(main.resolve(LatheLayout.LATHE_DIR));
    Files.createDirectories(feature.resolve(LatheLayout.LATHE_DIR));

    assertThat(LatheWorkspace.rootInCheckout(Files.createDirectories(main.resolve("app/src"))))
        .contains(main);
    assertThat(LatheWorkspace.rootInCheckout(Files.createDirectories(feature.resolve("app/src"))))
        .contains(feature);
  }

  // Claude Code's worktrees sit inside the checkout they come from: one without .lathe/ of its own
  // must not take the outer checkout's.
  @Test
  void rootInCheckout_nestedWorktreeWithoutLathe_returnsEmpty() throws IOException {
    final Path main = clone(tempDir.resolve("repo"));
    Files.createDirectories(main.resolve(LatheLayout.LATHE_DIR));
    final Path nested = worktree(main.resolve(".claude/worktrees/x"), main, "x");
    final Path module = Files.createDirectories(nested.resolve("app/src"));

    assertThat(LatheWorkspace.worktreeRoot(module)).contains(nested);
    assertThat(LatheWorkspace.rootInCheckout(module)).isEmpty();
  }

  // A build may span its submodules: their modules belong to the workspace around them. git keeps
  // the submodule at third_party/foo in .git/modules/third_party/foo, with no commondir.
  @Test
  void rootInCheckout_submodule_returnsTheEnclosingRoot() throws IOException {
    final Path main = clone(tempDir.resolve("repo"));
    Files.createDirectories(main.resolve(LatheLayout.LATHE_DIR));
    Files.createDirectories(main.resolve(".git/modules/third_party/foo"));
    final Path submodule = Files.createDirectories(main.resolve("third_party/foo"));
    Files.writeString(
        submodule.resolve(LatheLayout.GIT_DIR), "gitdir: ../../.git/modules/third_party/foo\n");
    final Path module = Files.createDirectories(submodule.resolve("src"));

    assertThat(LatheWorkspace.worktreeRoot(module)).isEmpty();
    assertThat(LatheWorkspace.rootInCheckout(module)).contains(main);
  }

  // A build above several clones (an aggregator, a composite) writes the one .lathe/ they share.
  @Test
  void rootInCheckout_cloneUnderAWorkspace_returnsTheWorkspace() throws IOException {
    final Path workspace = tempDir.resolve("workspace");
    Files.createDirectories(workspace.resolve(LatheLayout.LATHE_DIR));
    final Path module = Files.createDirectories(clone(workspace.resolve("repo-a")).resolve("src"));

    assertThat(LatheWorkspace.worktreeRoot(module)).isEmpty();
    assertThat(LatheWorkspace.rootInCheckout(module)).contains(workspace);
  }

  // A .git file that names no git directory, or one without a commondir, is no worktree's.
  @Test
  void worktreeRoot_gitFileWithoutGitdir_isNoWorktree() throws IOException {
    final Path dir = Files.createDirectories(tempDir.resolve("odd"));
    Files.writeString(dir.resolve(LatheLayout.GIT_DIR), "not a gitdir line");

    assertThat(LatheWorkspace.worktreeRoot(Files.createDirectories(dir.resolve("src")))).isEmpty();
  }

  @Test
  void mainCheckout_siblingAndNestedWorktrees_returnTheMainCheckout() throws IOException {
    final Path main = clone(tempDir.resolve("repo"));
    final Path sibling = worktree(tempDir.resolve("repo-feature"), main, "repo-feature");
    final Path nested = worktree(main.resolve(".claude/worktrees/x"), main, "x");

    assertThat(LatheWorkspace.mainCheckout(sibling)).contains(main);
    assertThat(LatheWorkspace.mainCheckout(nested)).contains(main);
  }

  // A clone is no worktree; a bare repository's worktree has no main checkout to seed from.
  @Test
  void mainCheckout_cloneOrBareRepositoryWorktree_returnsEmpty() throws IOException {
    final Path main = clone(tempDir.resolve("repo"));
    final Path bare = Files.createDirectories(tempDir.resolve("repo.git"));
    final Path gitDir = Files.createDirectories(bare.resolve("worktrees/w"));
    Files.writeString(gitDir.resolve("commondir"), "../..\n");
    final Path worktree = Files.createDirectories(tempDir.resolve("w"));
    Files.writeString(worktree.resolve(LatheLayout.GIT_DIR), "gitdir: %s\n".formatted(gitDir));

    assertThat(LatheWorkspace.mainCheckout(main)).isEmpty();
    assertThat(LatheWorkspace.worktreeRoot(worktree)).contains(worktree);
    assertThat(LatheWorkspace.mainCheckout(worktree)).isEmpty();
  }

  private static Path clone(final Path dir) throws IOException {
    Files.createDirectories(dir.resolve(LatheLayout.GIT_DIR));
    return dir;
  }

  // A linked worktree, as git worktree add writes it: a .git file naming a git directory that holds
  // commondir.
  private static Path worktree(final Path dir, final Path main, final String name)
      throws IOException {
    Files.createDirectories(dir);
    final Path gitDir =
        Files.createDirectories(
            main.resolve(LatheLayout.GIT_DIR).resolve("worktrees").resolve(name));
    Files.writeString(gitDir.resolve("commondir"), "../..\n");
    Files.writeString(dir.resolve(LatheLayout.GIT_DIR), "gitdir: %s\n".formatted(gitDir));
    return dir;
  }
}
