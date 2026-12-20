package io.github.aglibs.lathe.maven;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.aglibs.lathe.install.ArtifactResolver;
import io.github.aglibs.lathe.install.SyncException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PersonalSetupTest {

  @TempDir private Path tmp;

  @Test
  void fetch_extensionAndItsDependencies_copiedIntoLibSorted() throws IOException {
    final Path repo = Files.createDirectories(tmp.resolve("repo"));
    final List<Path> resolved =
        List.of(jar(repo, "lathe-maven-extension-1.jar"), jar(repo, "gson-2.jar"));
    final List<String> requested = new ArrayList<>();
    final Path lib = tmp.resolve("cache/bootstrap/1/lib");

    final List<Path> jars = PersonalSetup.fetch(resolving(requested, resolved), "1", lib);

    assertThat(requested).containsExactly("io.github.ag-libs:lathe-maven-extension:1");
    assertThat(jars)
        .containsExactly(lib.resolve("gson-2.jar"), lib.resolve("lathe-maven-extension-1.jar"));
    assertThat(lib.resolve("gson-2.jar")).hasContent("gson-2.jar");
    assertThat(lib.getParent()).isDirectoryNotContaining(path -> !path.equals(lib));
  }

  // A snapshot fetched again, or a dependency dropped: lib holds this fetch's jars only.
  @Test
  void fetch_earlierLib_replacedWhole() throws IOException {
    final Path repo = Files.createDirectories(tmp.resolve("repo"));
    final Path lib = Files.createDirectories(tmp.resolve("cache/bootstrap/1/lib"));
    jar(lib, "dropped-1.jar");

    PersonalSetup.fetch(resolving(new ArrayList<>(), List.of(jar(repo, "gson-2.jar"))), "1", lib);

    assertThat(lib).isDirectoryContaining(path -> path.endsWith("gson-2.jar"));
    assertThat(lib).isDirectoryNotContaining(path -> path.endsWith("dropped-1.jar"));
  }

  // A release's jars never change, and on Windows a build holding them would block the replace.
  @Test
  void fetch_releaseAlreadyInLib_leftAlone() throws IOException {
    final Path repo = Files.createDirectories(tmp.resolve("repo"));
    final Path lib = Files.createDirectories(tmp.resolve("cache/bootstrap/1/lib"));
    Files.writeString(lib.resolve("gson-2.jar"), "held", StandardCharsets.UTF_8);

    final List<Path> jars =
        PersonalSetup.fetch(
            resolving(new ArrayList<>(), List.of(jar(repo, "gson-2.jar"))), "1", lib);

    assertThat(jars).containsExactly(lib.resolve("gson-2.jar"));
    assertThat(lib.resolve("gson-2.jar")).hasContent("held");
  }

  @Test
  void fetch_snapshotAlreadyInLib_copiedAgain() throws IOException {
    final Path repo = Files.createDirectories(tmp.resolve("repo"));
    final Path lib = Files.createDirectories(tmp.resolve("cache/bootstrap/1-SNAPSHOT/lib"));
    Files.writeString(lib.resolve("gson-2.jar"), "older build", StandardCharsets.UTF_8);

    PersonalSetup.fetch(
        resolving(new ArrayList<>(), List.of(jar(repo, "gson-2.jar"))), "1-SNAPSHOT", lib);

    assertThat(lib.resolve("gson-2.jar")).hasContent("gson-2.jar");
  }

  @Test
  void fetch_resolutionFails_earlierLibKept() throws IOException {
    final Path lib = Files.createDirectories(tmp.resolve("cache/bootstrap/1/lib"));
    jar(lib, "gson-2.jar");
    final ArtifactResolver failing =
        new ArtifactResolver() {
          @Override
          public Path resolve(final String coordinates) {
            throw new SyncException("offline");
          }

          @Override
          public List<Path> resolveTransitive(final String coordinates) {
            throw new SyncException("offline");
          }
        };

    assertThatThrownBy(() -> PersonalSetup.fetch(failing, "1", lib))
        .isInstanceOf(SyncException.class);
    assertThat(lib.resolve("gson-2.jar")).isRegularFile();
  }

  @Test
  void firstBuild_noWrapper_mvnWithTheJarsQuotedForTheShell() {
    final List<Path> jars = List.of(Path.of("/c/lib/a.jar"), Path.of("/c/lib/b.jar"));

    assertThat(PersonalSetup.firstBuild(tmp, jars, false))
        .isEqualTo(
            "mvn '-Dmaven.ext.class.path=%s:%s' -Dlathe.capture.only=true -DfailIfNoTests=false -Dmaven.compiler.failOnError=false clean test"
                .formatted(jars.get(0), jars.get(1)));
    assertThat(PersonalSetup.firstBuild(tmp, jars, true))
        .startsWith("mvn \"-Dmaven.ext.class.path=%s;%s\" ".formatted(jars.get(0), jars.get(1)));
  }

  @Test
  void firstBuild_quoteInPath_keptInsideTheWord() {
    final Path jar = Path.of("home", "o'neil", "a.jar");

    assertThat(PersonalSetup.firstBuild(tmp, List.of(jar), false))
        .startsWith(
            "mvn '-Dmaven.ext.class.path=%s' ".formatted(jar.toString().replace("'", "'\\''")));
  }

  @Test
  void firstBuild_projectWrapper_runsIt() throws IOException {
    Files.writeString(tmp.resolve("mvnw"), "", StandardCharsets.UTF_8);
    Files.writeString(tmp.resolve("mvnw.cmd"), "", StandardCharsets.UTF_8);
    final List<Path> jars = List.of(Path.of("a.jar"));

    assertThat(PersonalSetup.firstBuild(tmp, jars, false)).startsWith("./mvnw '-D");
    assertThat(PersonalSetup.firstBuild(tmp, jars, true)).startsWith(".\\mvnw.cmd \"-D");
  }

  private static Path jar(final Path dir, final String name) throws IOException {
    return Files.writeString(dir.resolve(name), name, StandardCharsets.UTF_8);
  }

  private static ArtifactResolver resolving(final List<String> requested, final List<Path> jars) {
    return new ArtifactResolver() {
      @Override
      public Path resolve(final String coordinates) {
        throw new UnsupportedOperationException();
      }

      @Override
      public List<Path> resolveTransitive(final String coordinates) {
        requested.add(coordinates);
        return jars;
      }
    };
  }
}
