package io.github.aglibs.lathe.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.aglibs.lathe.core.testing.ZipFixture;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

final class FileUtilTest {

  @TempDir private Path tempDir;

  // A repository jar's version, from its name; none for another artifact's jar, a look-alike
  // artifact (its name goes on with a word, not a version), or a file that is no jar.
  @Test
  void jarVersion_repositoryJarOrOther_versionOrNone() {
    final Path dir = Path.of("m2", "org", "junit");

    assertThat(
            FileUtil.jarVersion(
                dir.resolve("junit-platform-commons-6.1.3.jar"), "junit-platform-commons"))
        .contains("6.1.3");
    assertThat(
            FileUtil.jarVersion(
                dir.resolve("junit-platform-commons-1.14.4.jar"), "junit-platform-commons"))
        .contains("1.14.4");
    assertThat(
            FileUtil.jarVersion(
                dir.resolve("junit-platform-commons-extra-1.0.jar"), "junit-platform-commons"))
        .isEmpty();
    assertThat(
            FileUtil.jarVersion(
                dir.resolve("junit-jupiter-api-6.1.3.jar"), "junit-platform-commons"))
        .isEmpty();
    assertThat(
            FileUtil.jarVersion(
                dir.resolve("junit-platform-commons-6.1.3.pom"), "junit-platform-commons"))
        .isEmpty();
  }

  @Test
  void copyLiveDir_tree_copiedButRejectedFilesLeftOut() throws IOException {
    final Path src = tempDir.resolve("src");
    final Path dest = tempDir.resolve("dest");
    Files.createDirectories(src.resolve("app/classes/com/x"));
    Files.writeString(src.resolve("app/classes/com/x/App.class"), "bytecode");
    Files.writeString(src.resolve("app/.lathe-copy-1.tmp"), "half written");
    Files.createDirectories(src.resolve("empty"));

    FileUtil.copyLiveDir(src, dest, file -> !file.getFileName().toString().endsWith(".tmp"));

    assertThat(dest.resolve("app/classes/com/x/App.class")).hasContent("bytecode");
    assertThat(dest.resolve("app/.lathe-copy-1.tmp")).doesNotExist();
    assertThat(dest.resolve("empty")).isDirectory();
  }

  @Test
  void moveDirUnlessPresent_noTarget_movedIn() throws IOException {
    final Path newDir = Files.createDirectories(tempDir.resolve("new"));
    Files.writeString(newDir.resolve("a.txt"), "new");
    final Path target = tempDir.resolve("target");

    assertThat(FileUtil.moveDirUnlessPresent(newDir, target)).isTrue();
    assertThat(target.resolve("a.txt")).hasContent("new");
    assertThat(newDir).doesNotExist();
  }

  // Another caller moved its copy in first: that one stays, and the caller's is left to delete.
  @Test
  void moveDirUnlessPresent_targetThere_keptAndNewDirLeft() throws IOException {
    final Path newDir = Files.createDirectories(tempDir.resolve("new"));
    Files.writeString(newDir.resolve("a.txt"), "new");
    final Path target = Files.createDirectories(tempDir.resolve("target"));
    Files.writeString(target.resolve("a.txt"), "first");

    assertThat(FileUtil.moveDirUnlessPresent(newDir, target)).isFalse();
    assertThat(target.resolve("a.txt")).hasContent("first");
    assertThat(newDir.resolve("a.txt")).hasContent("new");
  }

  @Test
  void copyMissing_keptFilesDestLacks_copiedExistingAndFilteredLeftAlone() throws IOException {
    final Path src = tempDir.resolve("src");
    final Path dest = tempDir.resolve("dest");
    Files.createDirectories(src.resolve("META-INF/services"));
    Files.createDirectories(src.resolve("com/x"));
    Files.writeString(src.resolve("META-INF/services/javax.Spi"), "com.x.Impl");
    Files.writeString(src.resolve("app.conf"), "build");
    Files.writeString(src.resolve("com/x/App.class"), "build bytecode");
    Files.createDirectories(dest);
    Files.writeString(dest.resolve("app.conf"), "mirror");

    final int copied = FileUtil.copyMissing(src, dest, file -> !FileUtil.isClassFile(file));

    assertThat(copied).isEqualTo(1);
    assertThat(dest.resolve("META-INF/services/javax.Spi")).hasContent("com.x.Impl");
    assertThat(dest.resolve("app.conf")).as("already there: kept").hasContent("mirror");
    assertThat(dest.resolve("com/x/App.class")).as("filtered out").doesNotExist();
    assertThat(FileUtil.copyMissing(tempDir.resolve("absent"), dest, file -> true)).isZero();
  }

  @Test
  void extractEntry_singleEntry_writesReadOnlyAndNothingElse() throws IOException {
    final Path jar =
        ZipFixture.create(
            tempDir.resolve("lib.jar"),
            Map.of("com/x/schema.graphqls", "type Query", "com/x/App.class", "bytecode"));
    final Path dest = tempDir.resolve("out/schema.graphqls");

    FileUtil.extractEntry(jar, "com/x/schema.graphqls", dest);

    assertThat(dest).hasContent("type Query");
    assertThat(dest.toFile().canWrite()).isFalse();
    assertThat(tempDir.resolve("out/com/x/App.class")).doesNotExist();
  }

  @Test
  void extractEntry_missingEntry_throwsIOException() throws IOException {
    final Path jar = ZipFixture.create(tempDir.resolve("lib.jar"), "a.txt", "x");

    assertThatThrownBy(() -> FileUtil.extractEntry(jar, "nope.txt", tempDir.resolve("d/nope.txt")))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("no entry");
  }

  @Test
  void readEntry_fileOrMissingOrDirectoryEntry_textOrEmpty() throws IOException {
    final Path jar =
        ZipFixture.create(
            tempDir.resolve("lib.jar"),
            Map.of("META-INF/services/javax.Spi", "com.x.Impl\n", "dir/", ""));

    assertThat(FileUtil.readEntry(jar, "META-INF/services/javax.Spi")).contains("com.x.Impl\n");
    assertThat(FileUtil.readEntry(jar, "nope.txt")).isEmpty();
    assertThat(FileUtil.readEntry(jar, "dir/")).isEmpty();
  }

  @Test
  void unzip_absoluteAndEscapingEntries_neutralizesAbsoluteSkipsEscapingReturnsCount()
      throws IOException {
    final Path zip =
        ZipFixture.create(
            tempDir.resolve("bad.jar"),
            Map.of(
                "com/example/Hello.java", "class Hello {}",
                "/home/x/Abs.java", "abs",
                "../escape.java", "bad"));

    final Path dest = tempDir.resolve("dest");
    final int skipped = FileUtil.unzip(zip, dest);

    // Normal entry extracted, absolute entry neutralized to a path under dest.
    assertThat(dest.resolve("com/example/Hello.java")).hasContent("class Hello {}");
    assertThat(dest.resolve("home/x/Abs.java")).hasContent("abs");
    // The escaping entry is skipped, never written outside dest, and counted.
    assertThat(tempDir.resolve("escape.java")).doesNotExist();
    assertThat(skipped).isEqualTo(1);
  }

  // The entries are written in parallel: every one lands, however their directories are shared.
  @Test
  void unzip_manyNestedEntries_writesEveryOne() throws IOException {
    final Map<String, String> entries =
        IntStream.range(0, 400)
            .boxed()
            .collect(
                Collectors.toMap(
                    i -> "p%d/q%d/F%d.java".formatted(i % 20, i % 7, i),
                    i -> "class F%d {}".formatted(i)));
    final Path zip = ZipFixture.create(tempDir.resolve("many.jar"), entries);
    final Path dest = tempDir.resolve("dest");

    assertThat(FileUtil.unzip(zip, dest)).isZero();

    assertThat(entries)
        .allSatisfy((name, content) -> assertThat(dest.resolve(name)).hasContent(content));
  }

  // A jar can list the same file twice (asm 5.0.3's sources jar lists every entry twice); the
  // parallel writes must not race on it, and the last entry wins as in a sequential unzip.
  @Test
  void unzip_entriesListedTwice_writesEachFileOnceLastWins() throws IOException {
    final Map<String, String> entries = new LinkedHashMap<>();
    IntStream.range(0, 200)
        .forEach(
            i -> {
              entries.put("d%d/F%d.java".formatted(i % 5, i), "first");
              entries.put("d%d/./F%d.java".formatted(i % 5, i), "class F%d {}".formatted(i));
            });
    final Path zip = ZipFixture.create(tempDir.resolve("twice-sources.jar"), entries);
    final Path dest = tempDir.resolve("dest");

    assertThat(FileUtil.unzip(zip, dest)).isZero();

    IntStream.range(0, 200)
        .forEach(
            i ->
                assertThat(dest.resolve("d%d/F%d.java".formatted(i % 5, i)))
                    .hasContent("class F%d {}".formatted(i)));
  }

  @Test
  void unzip_mavenMetadataEntries_dropsThemKeepsOtherMetaInfNotCounted() throws IOException {
    final Path zip =
        ZipFixture.create(
            tempDir.resolve("lib-sources.jar"),
            Map.of(
                "com/example/Hello.java", "class Hello {}",
                "META-INF/maven/com.example/lib/pom.properties", "version=1",
                "META-INF/versions/9/com/example/Hello.java", "class Hello {}"));

    final Path dest = tempDir.resolve("dest");
    final int skipped = FileUtil.unzip(zip, dest);

    assertThat(dest.resolve("com/example/Hello.java")).exists();
    assertThat(dest.resolve("META-INF/versions/9/com/example/Hello.java")).exists();
    assertThat(dest.resolve("META-INF/maven")).doesNotExist();
    assertThat(skipped).isZero();
  }

  // On Windows '\' separates names and becomes '/'; on Linux it is an ordinary file-name
  // character, so it stays inside its name.
  @Test
  void deleteDir_treeThenMissing_deletesItThenDoesNothing() throws IOException {
    final Path dir = tempDir.resolve("tree");
    Files.createDirectories(dir.resolve("a/b"));
    Files.writeString(dir.resolve("a/b/file.txt"), "x");

    FileUtil.deleteDir(dir);
    FileUtil.deleteDir(dir);

    assertThat(dir).doesNotExist();
  }

  @Test
  void slashed_relativePath_joinsNamesWithSlash_keepingABackslashInsideAName() {
    assertThat(FileUtil.slashed(Path.of("core", "src", "Foo.java"))).isEqualTo("core/src/Foo.java");
    assertThat(FileUtil.slashed(Path.of("odd\\name", "Foo.java")))
        .isEqualTo(Platform.WINDOWS ? "odd/name/Foo.java" : "odd\\name/Foo.java");
    assertThat(FileUtil.slashed(tempDir.relativize(tempDir))).isEmpty();
  }

  @Test
  void touch_existingFile_bumpsMtimeKeepsContent_missingFileThrows() throws IOException {
    final Path file = Files.writeString(tempDir.resolve("workspace.json"), "{}");
    Files.setLastModifiedTime(file, FileTime.fromMillis(1_000L));

    FileUtil.touch(file);

    assertThat(Files.getLastModifiedTime(file).toMillis()).isGreaterThan(1_000L);
    assertThat(Files.readString(file)).isEqualTo("{}");
    assertThatThrownBy(() -> FileUtil.touch(tempDir.resolve("missing.json")))
        .isInstanceOf(IOException.class);
  }

  @Test
  void deleteDir_nestedTreeWithReadOnlyFile_deletesRecursively() throws IOException {
    final Path nested = tempDir.resolve("tree/a/b");
    Files.createDirectories(nested);
    Files.writeString(nested.resolve("file.txt"), "content");
    // Like an extracted source file.
    assertThat(nested.resolve("file.txt").toFile().setReadOnly()).isTrue();

    FileUtil.deleteDir(tempDir.resolve("tree"));

    assertThat(tempDir.resolve("tree")).doesNotExist();
  }

  // A file another process holds for a moment, such as a virus scanner reading one just written,
  // is deleted once released; one held throughout fails with the delete's own error. A
  // FileInputStream holds it as they do: NIO channels let others delete the file while open.
  @Test
  @EnabledOnOs(value = OS.WINDOWS, disabledReason = "only Windows refuses to delete an open file")
  void deleteDir_fileHeldOpen_deletedOnceReleased_elseFailsWithTheDeleteError() throws Exception {
    final Path released = Files.createDirectories(tempDir.resolve("released"));
    Files.writeString(released.resolve("file.txt"), "content");
    final var stream = new FileInputStream(released.resolve("file.txt").toFile());
    final CompletableFuture<Void> release =
        CompletableFuture.runAsync(
            () ->
                IOUtil.unchecked(
                    () -> {
                      IOUtil.sleep(30);
                      stream.close();
                    }));

    FileUtil.deleteDir(released);
    release.join();

    assertThat(released).doesNotExist();

    final Path held = Files.createDirectories(tempDir.resolve("held"));
    Files.writeString(held.resolve("file.txt"), "content");
    final var heldOpen = new FileInputStream(held.resolve("file.txt").toFile());
    try {
      assertThatThrownBy(() -> FileUtil.deleteDir(held))
          .isInstanceOf(FileSystemException.class)
          .hasMessageContaining("file.txt");
    } finally {
      heldOpen.close();
    }
  }

  @Test
  void subdirectories_nestedTree_returnsDescendantsSortedExcludingRoot() throws IOException {
    Files.createDirectories(tempDir.resolve("com/example/sub"));
    Files.writeString(tempDir.resolve("com/example/Foo.java"), "");

    assertThat(FileUtil.subdirectories(tempDir))
        .containsExactly(
            tempDir.resolve("com"),
            tempDir.resolve("com/example"),
            tempDir.resolve("com/example/sub"));
  }

  @Test
  void subdirectories_missingRoot_returnsEmpty() throws IOException {
    assertThat(FileUtil.subdirectories(tempDir.resolve("nope"))).isEmpty();
  }

  // Only the files directly in the dir: a module's params, not its child module's below it.
  @Test
  void filesIn_nestedDirs_returnsTheDirsOwnMatchingFilesOnly() throws IOException {
    Files.createDirectories(tempDir.resolve("child"));
    Files.writeString(tempDir.resolve("lsp-params-classes.json"), "");
    Files.writeString(tempDir.resolve("lsp-params-classes-jmh.json"), "");
    Files.writeString(tempDir.resolve("notes.txt"), "");
    Files.writeString(tempDir.resolve("child/lsp-params-classes.json"), "");

    assertThat(FileUtil.filesIn(tempDir, LatheLayout::isParamsFile))
        .containsExactly(
            tempDir.resolve("lsp-params-classes-jmh.json"),
            tempDir.resolve("lsp-params-classes.json"));
    assertThat(FileUtil.filesIn(tempDir.resolve("nope"), LatheLayout::isParamsFile)).isEmpty();
  }

  @Test
  void packagesWithClasses_nestedPackagesWithClasses_returnsDottedPackages() throws IOException {
    writeEmpty(tempDir.resolve("com/example/app/Foo.class"));
    writeEmpty(tempDir.resolve("com/example/app/Bar.class"));
    writeEmpty(tempDir.resolve("com/example/util/Util.class"));

    assertThat(FileUtil.packagesWithClasses(tempDir))
        .containsExactly("com.example.app", "com.example.util");
  }

  @Test
  void packagesWithClasses_nonClassFilesAndDefaultPackage_areExcluded() throws IOException {
    writeEmpty(tempDir.resolve("Root.class"));
    writeEmpty(tempDir.resolve("com/example/resources/data.txt"));
    writeEmpty(tempDir.resolve("com/example/app/Foo.class"));

    assertThat(FileUtil.packagesWithClasses(tempDir)).containsExactly("com.example.app");
  }

  @Test
  void packagesWithClasses_missingRoot_returnsEmpty() throws IOException {
    assertThat(FileUtil.packagesWithClasses(tempDir.resolve("nope"))).isEmpty();
  }

  @Test
  void moveDirReplacing_existingTarget_replacedAndNoBackupLeft() throws IOException {
    final Path target = copyOf("old");
    final Path newDir = copyOf("new");

    FileUtil.moveDirReplacing(newDir, target);

    assertThat(target.resolve("a")).hasContent("new");
    assertThat(newDir).doesNotExist();
    assertThat(siblingNames()).containsExactly(target.getFileName().toString());
  }

  @Test
  void moveDirReplacing_moveFails_throwsInsteadOfReportingSuccess() throws IOException {
    final Path target = copyOf("old");

    assertThatThrownBy(() -> FileUtil.moveDirReplacing(tempDir.resolve("missing"), target))
        .isInstanceOf(NoSuchFileException.class);
  }

  @Test
  void moveDirReplacing_concurrentCallers_leaveOneCompleteCopy() throws Exception {
    final Path target = tempDir.resolve("target");
    final List<Callable<Void>> replacements =
        IntStream.range(0, 8)
            .mapToObj(i -> IOUtil.unchecked(() -> copyOf("v" + i)))
            .<Callable<Void>>map(
                copy ->
                    () -> {
                      FileUtil.moveDirReplacing(copy, target);
                      return null;
                    })
            .toList();
    final var pool = Executors.newFixedThreadPool(replacements.size());
    try {
      for (final Future<Void> replaced : pool.invokeAll(replacements)) {
        replaced.get();
      }
    } finally {
      pool.shutdown();
    }

    assertThat(Files.readString(target.resolve("a")))
        .as("both files come from the same copy")
        .isEqualTo(Files.readString(target.resolve("b")));
    assertThat(siblingNames()).noneMatch(name -> name.endsWith(".old"));
  }

  private Path copyOf(final String content) throws IOException {
    final Path dir = Files.createDirectories(tempDir.resolve("copy-%s".formatted(content)));
    Files.writeString(dir.resolve("a"), content);
    Files.writeString(dir.resolve("b"), content);
    return dir;
  }

  private List<String> siblingNames() throws IOException {
    try (final var children = Files.list(tempDir)) {
      return children.map(child -> child.getFileName().toString()).toList();
    }
  }

  @Test
  void moveReplacing_existingDest_replacesFile() throws IOException {
    final Path src = tempDir.resolve("src.txt");
    final Path dest = tempDir.resolve("dest.txt");
    Files.writeString(src, "new");
    Files.writeString(dest, "old");

    FileUtil.moveReplacing(src, dest);

    assertThat(src).doesNotExist();
    assertThat(dest).hasContent("new");
  }

  @Test
  void moveReplacing_missingSource_throwsAtOnce() {
    assertThatThrownBy(
            () -> FileUtil.moveReplacing(tempDir.resolve("missing"), tempDir.resolve("dest")))
        .isInstanceOf(NoSuchFileException.class);
  }

  // Two builds writing one cache entry at once: on Windows a replace fails while another is under
  // way, so each caller retries, and the file is one caller's whole copy.
  @Test
  void moveReplacing_concurrentCallers_leaveOneCompleteFile() throws Exception {
    final Path dest = tempDir.resolve("index.json");
    final List<Callable<Void>> replacements =
        IntStream.range(0, 8)
            .mapToObj(
                i -> IOUtil.unchecked(() -> Files.writeString(tempDir.resolve("v" + i), "v" + i)))
            .<Callable<Void>>map(
                src ->
                    () -> {
                      FileUtil.moveReplacing(src, dest);
                      return null;
                    })
            .toList();
    final var pool = Executors.newFixedThreadPool(replacements.size());
    try {
      for (final Future<Void> replaced : pool.invokeAll(replacements)) {
        replaced.get();
      }
    } finally {
      pool.shutdown();
    }

    assertThat(Files.readString(dest)).matches("v[0-7]");
  }

  @Test
  void writeIfChanged_newSameAndChangedContent_writesOnlyWhenDifferent() throws IOException {
    final Path dir = tempDir.resolve("nested");
    final Path file = dir.resolve("args");

    assertThat(FileUtil.writeIfChanged(dir, file, "a\n", false)).isTrue();
    assertThat(FileUtil.writeIfChanged(dir, file, "a\n", false)).isFalse();
    assertThat(FileUtil.writeIfChanged(dir, file, "b\n", false)).isTrue();
    assertThat(file).hasContent("b");
  }

  @Test
  @DisabledOnOs(value = OS.WINDOWS, disabledReason = "Windows has no executable bit")
  void writeIfChanged_sameContentNotYetExecutable_rewritesItExecutable() throws IOException {
    final Path file = tempDir.resolve("launcher");
    assertThat(FileUtil.writeIfChanged(tempDir, file, "b\n", false)).isTrue();

    // Same content but not yet executable: rewritten so the launcher can run.
    assertThat(FileUtil.writeIfChanged(tempDir, file, "b\n", true)).isTrue();
    assertThat(Files.isExecutable(file)).isTrue();
    assertThat(FileUtil.writeIfChanged(tempDir, file, "b\n", true)).isFalse();
  }

  // Workspaces synced by older versions hold launcher symlinks; the replacement must not write
  // through the link into the shared target.
  @Test
  void writeIfChanged_symlinkToSameContent_replacedByFile_targetUntouched() throws IOException {
    final Path target = tempDir.resolve("target.sh");
    final Path link = tempDir.resolve("link.sh");
    Files.writeString(target, "same\n");
    Files.createSymbolicLink(link, target);

    assertThat(FileUtil.writeIfChanged(tempDir, link, "same\n", false)).isTrue();
    assertThat(FileUtil.writeIfChanged(tempDir, link, "new\n", false)).isTrue();
    assertThat(link).hasContent("new");
    assertThat(target).hasContent("same");
  }

  private static void writeEmpty(final Path file) throws IOException {
    Files.createDirectories(file.getParent());
    Files.writeString(file, "");
  }
}
