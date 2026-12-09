package io.github.aglibs.lathe.maven;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.install.ArtifactResolver;
import io.github.aglibs.lathe.install.SyncException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

// Sets a Maven project up for Lathe without a change to it: the jars that bring Lathe in from the
// command line (-Dmaven.ext.class.path takes jars on disk, not coordinates), and the first build
// that uses them. The lib directory is what a client reads; the command is for people.
final class PersonalSetup {

  private static final String FETCHING_PREFIX =
      "%s.fetching-".formatted(LatheLayout.BOOTSTRAP_LIB_DIR);
  private static final String SNAPSHOT_SUFFIX = "-SNAPSHOT";
  private static final String MAVEN_WRAPPER = "mvnw";
  private static final String MAVEN_WRAPPER_WINDOWS = "mvnw.cmd";
  // The first build, as the Maven guide gives it, with compile errors kept from stopping it: a
  // module whose upstream fails still compiles through Lathe, and its errors are what Lathe
  // reports.
  private static final String FIRST_BUILD_FLAGS =
      "%s -DfailIfNoTests=false -Dmaven.compiler.failOnError=false clean test"
          .formatted(LatheLayout.Maven.CAPTURE_ONLY_ARG);

  private PersonalSetup() {}

  // lathe-maven-extension at version with its runtime dependencies, copied into lib whole: they
  // fill a folder of their own moved into place, so an interrupted fetch never looks complete. A
  // release's jars never change, so a lib that holds them already is left alone: on Windows a
  // build that has them loaded would keep it from being replaced. A snapshot is copied each time,
  // its newest build as the session's update policy gives it (-U checks the repositories now).
  // The jars returned are lib's own, as a fetch that ran at the same time may have filled it.
  static List<Path> fetch(final ArtifactResolver artifacts, final String version, final Path lib)
      throws SyncException {
    final List<Path> jars =
        artifacts.resolveTransitive(
            "%s:%s:%s"
                .formatted(
                    LatheLayout.Maven.LATHE_GROUP_ID,
                    LatheLayout.Maven.EXTENSION_ARTIFACT_ID,
                    version));
    try {
      if (version.endsWith(SNAPSHOT_SUFFIX) || !holds(lib, jars)) {
        copyInto(lib, jars);
      }

      return FileUtil.filesIn(lib, FileUtil::isJarFile);
    } catch (final IOException e) {
      throw new SyncException(
          "lathe:personal failed to copy Lathe's jars into %s".formatted(lib), e);
    }
  }

  // The project's Maven wrapper when it has one, so the build runs the Maven it chose.
  static String firstBuild(final Path root, final List<Path> jars, final boolean windows) {
    final String quote = windows ? "\"" : "'";
    // A ' ends a POSIX single-quoted word, so one in a path closes it, adds the ', and reopens it.
    final String classPath =
        jars.stream()
            .map(Path::toString)
            .map(path -> windows ? path : path.replace("'", "'\\''"))
            .collect(Collectors.joining(windows ? ";" : ":"));
    return "%s %s-D%s=%s%s %s"
        .formatted(
            tool(root, windows),
            quote,
            MavenSyncScript.EXT_CLASS_PATH,
            classPath,
            quote,
            FIRST_BUILD_FLAGS);
  }

  // A build that registers Lathe gets it from there: a second copy on the extension class path
  // would win over the project's, and its pinned version with it.
  static String registered() {
    return "this build registers %s already, so it needs no personal setup: run its first build, `%s`"
        .formatted(LatheLayout.Maven.EXTENSION_ARTIFACT_ID, LatheLayout.Maven.FIRST_BUILD_COMMAND);
  }

  static String notRoot(final Path dir) {
    return "%s is a module of a larger build: run `%s` at the build's root"
        .formatted(dir, LatheLayout.Maven.PERSONAL_SETUP_COMMAND);
  }

  private static boolean holds(final Path lib, final List<Path> jars) throws IOException {
    final Set<Path> names =
        jars.stream().map(Path::getFileName).collect(Collectors.toUnmodifiableSet());
    final Set<Path> held =
        FileUtil.filesIn(lib, FileUtil::isJarFile).stream()
            .map(Path::getFileName)
            .collect(Collectors.toUnmodifiableSet());
    return held.equals(names);
  }

  private static void copyInto(final Path lib, final List<Path> jars) throws IOException {
    Files.createDirectories(lib.getParent());
    final Path fetching = Files.createTempDirectory(lib.getParent(), FETCHING_PREFIX);
    try {
      for (final Path jar : jars) {
        Files.copy(jar, fetching.resolve(jar.getFileName()));
      }

      FileUtil.moveDirReplacing(fetching, lib);
    } finally {
      if (Files.exists(fetching)) {
        FileUtil.deleteDir(fetching);
      }
    }
  }

  private static String tool(final Path root, final boolean windows) {
    final String wrapper = windows ? MAVEN_WRAPPER_WINDOWS : MAVEN_WRAPPER;
    if (!Files.isRegularFile(root.resolve(wrapper))) {
      return LatheLayout.Maven.MVN;
    }

    return (windows ? ".\\" : "./") + wrapper;
  }
}
