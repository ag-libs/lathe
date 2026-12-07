package io.github.aglibs.lathe.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

public final class LatheWorkspace {

  // A linked worktree's or submodule's .git file: one line naming its git directory.
  private static final String GITDIR_PREFIX = "gitdir:";
  // In a linked worktree's git directory: the path of the git directory it shares.
  private static final String COMMONDIR_FILE = "commondir";

  private LatheWorkspace() {}

  public static Optional<Path> findRoot(final Path startDir) {
    return findRoot(startDir, null);
  }

  // For a build: the nearest root, unless the build disables Lathe (lathe.disabled, or on CI).
  public static Optional<Path> findRoot(final Path startDir, final Path ceiling) {
    return LatheFlags.isDisabled() ? Optional.empty() : nearestRoot(startDir, ceiling);
  }

  // Search upward from startDir for a .lathe/, but never climb above ceiling — the directory Maven
  // treats as this build's root. A build inside a nested checkout/worktree therefore cannot adopt a
  // parent repo's .lathe/. A null ceiling leaves the search unbounded. Whether a build disables
  // Lathe does not matter here: a server reads the workspace a build already wrote.
  public static Optional<Path> nearestRoot(final Path startDir, final Path ceiling) {
    var current = startDir;
    while (current != null) {
      if (Files.isDirectory(current.resolve(LatheLayout.LATHE_DIR))) {
        return Optional.of(current);
      }

      if (current.equals(ceiling)) {
        return Optional.empty();
      }

      current = current.getParent();
    }

    return Optional.empty();
  }

  // The nearest root in startDir's own linked worktree: a worktree, sibling or nested, never
  // adopts the .lathe/ of the checkout it was made from. Anywhere else the search is unbounded: a
  // build may span submodules, and a build above several clones (an aggregator, a composite)
  // writes the one .lathe/ they share.
  public static Optional<Path> rootInCheckout(final Path startDir) {
    return nearestRoot(startDir, worktreeRoot(startDir).orElse(null));
  }

  // The directory of the linked worktree holding startDir: the nearest one whose .git file names a
  // git directory that holds a commondir file, which git writes for a linked worktree and never for
  // a submodule. Empty outside any linked worktree.
  public static Optional<Path> worktreeRoot(final Path startDir) {
    var current = startDir;
    while (current != null) {
      if (isLinkedWorktree(current.resolve(LatheLayout.GIT_DIR))) {
        return Optional.of(current);
      }

      current = current.getParent();
    }

    return Optional.empty();
  }

  private static boolean isLinkedWorktree(final Path git) {
    if (!Files.isRegularFile(git)) {
      return false;
    }

    final String content;
    try {
      content = Files.readString(git, StandardCharsets.UTF_8).strip();
    } catch (final IOException e) {
      return false;
    }

    if (!content.startsWith(GITDIR_PREFIX)) {
      return false;
    }

    final Path gitDir = git.getParent().resolve(content.substring(GITDIR_PREFIX.length()).strip());
    return Files.isRegularFile(gitDir.resolve(COMMONDIR_FILE));
  }
}
