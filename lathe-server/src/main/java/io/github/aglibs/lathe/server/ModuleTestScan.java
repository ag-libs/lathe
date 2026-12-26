package io.github.aglibs.lathe.server;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.schema.OtherLanguage;
import io.github.aglibs.lathe.core.schema.TestFilterData;
import io.github.aglibs.lathe.server.run.LaunchReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * What a run of a whole module can cover: whether it has a class the build's test run would take,
 * and its tests such a run leaves out, so an answer never passes for them. Reads the disk, so off
 * the event loop.
 */
record ModuleTestScan(boolean hasTests, List<String> notCovered) {

  private static final String CLASS_SUFFIX = ".class";
  private static final String JAVA_SUFFIX = ".java";
  // Surefire's own, for a module whose build records no filter.
  private static final TestFilterData USUAL_NAMES =
      new TestFilterData(
          List.of("Test[^.]*", "[^.]*Test", "[^.]*Tests", "[^.]*TestCase"), List.of("[^.]*\\$.*"));

  ModuleTestScan {
    notCovered = List.copyOf(notCovered);
  }

  // unread: the languages of the module's sources Lathe does not read.
  static ModuleTestScan of(
      final Path workspaceRoot,
      final String moduleRel,
      final List<Path> testRoots,
      final List<OtherLanguage> unread)
      throws IOException {
    final Optional<TestFilterData> filter = new LaunchReader(workspaceRoot).testFilter(moduleRel);
    final Set<String> names = classNames(workspaceRoot, moduleRel, testRoots);
    final var notCovered = new ArrayList<String>();
    for (final OtherLanguage language : unread) {
      if (hasTestsIn(language, workspaceRoot.resolve(moduleRel), testRoots)) {
        notCovered.add("its %s tests".formatted(language.displayName()));
      }
    }

    // A run selects packages, and JUnit's selector for the unnamed one takes every directory on the
    // class path, other modules' tests included.
    names.stream()
        .filter(name -> name.indexOf('.') < 0 && filter.orElse(USUAL_NAMES).includes(name))
        .map("%s, in no package"::formatted)
        .forEach(notCovered::add);
    return new ModuleTestScan(
        filter.map(taken -> names.stream().anyMatch(taken::includes)).orElse(!names.isEmpty()),
        notCovered);
  }

  // By source, as a new test has no class yet, and by class, as a source may hold more than its
  // own.
  private static Set<String> classNames(
      final Path workspaceRoot, final String moduleRel, final List<Path> testRoots)
      throws IOException {
    final var names = new TreeSet<String>();
    for (final Path root : testRoots) {
      FileUtil.walkFiles(root, FileUtil::isJavaFile).stream()
          .map(file -> className(root, file, JAVA_SUFFIX))
          .forEach(names::add);
    }

    final Path classes =
        SourceLayout.moduleLatheDir(workspaceRoot, moduleRel).resolve(LatheLayout.TEST_CLASSES_DIR);
    if (!testRoots.isEmpty() && Files.isDirectory(classes)) {
      FileUtil.walkFiles(classes, file -> file.toString().endsWith(CLASS_SUFFIX)).stream()
          .map(file -> className(classes, file, CLASS_SUFFIX))
          .forEach(names::add);
    }

    names.removeIf(name -> name.endsWith("package-info") || name.endsWith("module-info"));
    return names;
  }

  private static String className(final Path root, final Path file, final String suffix) {
    final String path = FileUtil.slashed(root.relativize(file));
    return path.substring(0, path.length() - suffix.length()).replace('/', '.');
  }

  // In any tree but the main one: src/test, src/integrationTest, or a test root elsewhere.
  private static boolean hasTestsIn(
      final OtherLanguage language, final Path moduleDir, final List<Path> testRoots)
      throws IOException {
    final Path src = moduleDir.resolve("src");
    final List<Path> roots;
    if (Files.isDirectory(src)) {
      try (Stream<Path> trees = Files.list(src)) {
        roots =
            Stream.concat(
                    trees.filter(tree -> !tree.endsWith("main")).filter(Files::isDirectory),
                    testRoots.stream())
                .toList();
      }
    } else {
      roots = testRoots;
    }

    for (final Path root : roots) {
      if (!FileUtil.walkFiles(
              root,
              file ->
                  OtherLanguage.ofFileName(file.getFileName().toString())
                      .filter(language::equals)
                      .isPresent())
          .isEmpty()) {
        return true;
      }
    }

    return false;
  }
}
