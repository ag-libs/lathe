package io.github.aglibs.lathe.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

public final class LatheWorkspace {

  // A linked worktree's or submodule's .git file: one line naming its git directory.
  private static final String GITDIR_PREFIX = "gitdir:";
  // Where git keeps a submodule's git directory, under the git directory of the repository that
  // holds it: modules/<the submodule's path>, which may be several directories deep.
  private static final String SUBMODULES_DIR = "modules";
  // Where git keeps a linked worktree's git directory, under its repository's git directory.
  private static final String WORKTREES_DIR = "worktrees";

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

  // The nearest root in startDir's own git checkout: a linked worktree, sibling or nested, never
  // adopts the .lathe/ of the checkout it was made from. A clone with none of its own may be one of
  // several that a build above it spans (an aggregator or a composite of clones), so its search
  // goes on upward, as it does outside any checkout.
  public static Optional<Path> rootInCheckout(final Path startDir) {
    final Optional<Path> checkout = checkoutRoot(startDir);
    final Optional<Path> bounded = nearestRoot(startDir, checkout.orElse(null));
    if (bounded.isPresent()
        || checkout.isEmpty()
        || Files.isRegularFile(checkout.get().resolve(LatheLayout.GIT_DIR))) {
      return bounded;
    }

    return nearestRoot(startDir, null);
  }

  // The directory of the git checkout holding startDir: the nearest one with a .git directory (a
  // clone) or a .git file (a linked worktree). A submodule's .git file is passed over, as a build
  // may span its submodules. Empty outside any checkout.
  public static Optional<Path> checkoutRoot(final Path startDir) {
    var current = startDir;
    while (current != null) {
      final Path git = current.resolve(LatheLayout.GIT_DIR);
      if (Files.isDirectory(git) || (Files.isRegularFile(git) && !isSubmodule(git))) {
        return Optional.of(current);
      }

      current = current.getParent();
    }

    return Optional.empty();
  }

  // A .git file whose git directory sits under its repository's modules/ (a worktree of a
  // submodule is a worktree): a submodule. A file that cannot be read counts as a checkout's edge,
  // the safe side for a lookup that must not cross one.
  private static boolean isSubmodule(final Path gitFile) {
    final String content;
    try {
      content = Files.readString(gitFile, StandardCharsets.UTF_8).strip();
    } catch (final IOException e) {
      return false;
    }

    if (!content.startsWith(GITDIR_PREFIX)) {
      return false;
    }

    final Path gitDir =
        gitFile.getParent().resolve(content.substring(GITDIR_PREFIX.length()).strip()).normalize();
    final Path parent = gitDir.getParent();
    if (parent == null || parent.getFileName().toString().equals(WORKTREES_DIR)) {
      return false;
    }

    boolean inGitDir = false;
    for (final Path name : parent) {
      if (inGitDir && name.toString().equals(SUBMODULES_DIR)) {
        return true;
      }

      inGitDir = inGitDir || name.toString().equals(LatheLayout.GIT_DIR);
    }

    return false;
  }
}
