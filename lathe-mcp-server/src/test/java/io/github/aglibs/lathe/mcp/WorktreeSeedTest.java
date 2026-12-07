package io.github.aglibs.lathe.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.Json;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.schema.AnalysisMode;
import io.github.aglibs.lathe.core.schema.ModuleConfigData;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorktreeSeedTest {

  private static final Path SOURCE = Path.of("app/src/main/java/com/example/App.java");
  private static final Path GENERATED = Path.of("app/target/generated-sources/annotations");
  private static final Path PARAMS = Path.of("app/lsp-params-classes.json");

  @TempDir private Path tmp;

  @Test
  void seed_newWorktree_copiesTheLatheDirWithItsPathsMoved() throws IOException {
    final Path main = mainCheckout("repo");
    final Path worktree = worktree(main, tmp.resolve("repo-feature"));

    assertThat(WorktreeSeed.seed(worktree, worktree.resolve(SOURCE).getParent()))
        .contains(worktree);

    final ModuleConfigData module =
        Json.read(worktree.resolve(LatheLayout.LATHE_DIR).resolve(PARAMS), ModuleConfigData.class);
    assertThat(module.outputDir()).isEqualTo(worktree.resolve("app/target/classes").toString());
    assertThat(module.buildDir()).isEqualTo(worktree.resolve("app/target").toString());
    assertThat(module.classpath())
        .containsExactly(
            worktree.resolve("app/target/classes").toString(),
            // A sibling whose name starts as the main checkout's does stays as it is.
            tmp.resolve("repo-other/lib.jar").toString());
    assertThat(worktree.resolve(".lathe/app/classes/App.class")).exists();
  }

  // A build plugin's sources sit in the build directory, which a new worktree lacks; a source root
  // the worktree's branch removed stays removed.
  @Test
  void seed_generatedRootMissing_copiedButARemovedSourceRootIsNot() throws IOException {
    final Path main = mainCheckout("repo");
    final Path worktree = worktree(main, tmp.resolve("repo-feature"));
    Files.createDirectories(main.resolve("app/src/extra/java"));

    WorktreeSeed.seed(worktree, worktree.resolve(SOURCE).getParent());

    assertThat(worktree.resolve(GENERATED).resolve("com/example/App_.java")).exists();
    assertThat(worktree.resolve("app/src/extra/java")).doesNotExist();
  }

  @Test
  void seed_mainCheckoutWithoutLathe_returnsEmpty() throws IOException {
    final Path main = mainCheckout("repo");
    FileUtil.deleteDir(main.resolve(LatheLayout.LATHE_DIR));
    final Path worktree = worktree(main, tmp.resolve("repo-feature"));

    assertThat(WorktreeSeed.seed(worktree, worktree.resolve(SOURCE).getParent())).isEmpty();
    assertThat(worktree.resolve(LatheLayout.LATHE_DIR)).doesNotExist();
  }

  // A build or a write pass running in the main checkout: its lock and its half-written file stay
  // behind, and no seeding directory is left in the worktree.
  @Test
  void seed_mainCheckoutBeingWritten_locksAndTempFilesLeftOut() throws IOException {
    final Path main = mainCheckout("repo");
    final Path lathe = main.resolve(LatheLayout.LATHE_DIR);
    Files.writeString(LatheLayout.reactorLockFile(lathe), "pid", StandardCharsets.UTF_8);
    Files.writeString(lathe.resolve("app/.lathe-copy-1.tmp"), "half", StandardCharsets.UTF_8);
    final Path worktree = worktree(main, tmp.resolve("repo-feature"));

    WorktreeSeed.seed(worktree, worktree);

    final Path seeded = worktree.resolve(LatheLayout.LATHE_DIR);
    assertThat(LatheLayout.reactorLockFile(seeded)).doesNotExist();
    assertThat(seeded.resolve("app/.lathe-copy-1.tmp")).doesNotExist();
    try (final var entries = Files.list(worktree)) {
      assertThat(entries.map(entry -> entry.getFileName().toString()))
          .noneMatch(name -> name.startsWith(".lathe.seeding"));
    }
  }

  // On Windows the build may have written the drive letter, or any part of the path, in another
  // case than git did.
  @Test
  void mainPath_otherCase_matchedOnlyWhenIgnoringCase() {
    final Path main = tmp.resolve("Repo");
    final String json =
        "\"%s\"".formatted(WorktreeSeed.jsonText(tmp.resolve("repo/app").toString()));

    assertThat(WorktreeSeed.mainPath(Set.of(main), true).matcher(json).find()).isTrue();
    assertThat(WorktreeSeed.mainPath(Set.of(main), false).matcher(json).find()).isFalse();
  }

  // A build in a directory of the checkout: the worktree's workspace is at the same place.
  @Test
  void seed_buildInASubdirectory_seedsTheSameSubdirectory() throws IOException {
    final Path main = clone("repo");
    final Path build = Files.createDirectories(main.resolve("java"));
    Files.createDirectories(build.resolve(LatheLayout.LATHE_DIR));
    final Path worktree = worktree(main, tmp.resolve("repo-feature"));

    assertThat(WorktreeSeed.seed(worktree, worktree.resolve("java/app/src")))
        .contains(worktree.resolve("java"));
    assertThat(worktree.resolve("java").resolve(LatheLayout.LATHE_DIR)).isDirectory();
  }

  // A main checkout set up by a build: one module whose paths are the checkout's, its class mirror,
  // and a generated source root under the build directory.
  private Path mainCheckout(final String name) throws IOException {
    final Path main = clone(name);
    final Path lathe = main.resolve(LatheLayout.LATHE_DIR);
    final Path target = main.resolve("app/target");
    Json.write(
        ModuleConfigData.external(
            LatheLayout.CLASSES_DIR,
            target.resolve("classes").toString(),
            List.of(
                main.resolve("app/src/main/java").toString(), main.resolve(GENERATED).toString()),
            List.of(
                target.resolve("classes").toString(), tmp.resolve("repo-other/lib.jar").toString()),
            "UTF-8",
            List.of(),
            AnalysisMode.CLASSPATH,
            target.toString()),
        lathe.resolve(PARAMS));
    Files.createDirectories(lathe.resolve("app/classes"));
    Files.writeString(lathe.resolve("app/classes/App.class"), "", StandardCharsets.UTF_8);
    final Path generated = Files.createDirectories(main.resolve(GENERATED).resolve("com/example"));
    Files.writeString(generated.resolve("App_.java"), "class App_ {}", StandardCharsets.UTF_8);
    return main;
  }

  private Path clone(final String name) throws IOException {
    final Path dir = Files.createDirectories(tmp.resolve(name));
    Files.createDirectories(dir.resolve(LatheLayout.GIT_DIR));
    return dir;
  }

  // A linked worktree, as git worktree add writes it, with the main checkout's source file.
  private static Path worktree(final Path main, final Path dir) throws IOException {
    final Path gitDir =
        Files.createDirectories(
            main.resolve(LatheLayout.GIT_DIR).resolve("worktrees").resolve(dir.getFileName()));
    Files.writeString(gitDir.resolve("commondir"), "../..\n", StandardCharsets.UTF_8);
    Files.createDirectories(dir.resolve(SOURCE).getParent());
    Files.writeString(
        dir.resolve(LatheLayout.GIT_DIR), "gitdir: %s\n".formatted(gitDir), StandardCharsets.UTF_8);
    return dir;
  }
}
