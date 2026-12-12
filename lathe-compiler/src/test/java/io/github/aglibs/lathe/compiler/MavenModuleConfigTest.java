package io.github.aglibs.lathe.compiler;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.core.Json;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.schema.ModuleConfigData;
import io.github.aglibs.lathe.install.CompileCapture;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.codehaus.plexus.compiler.CompilerConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MavenModuleConfigTest {

  @TempDir Path tmp;

  @Test
  void write_producesCorrectJson() throws Exception {
    final var moduleRoot = tmp.resolve("module-a");
    final var outputDir = moduleRoot.resolve("target/classes");
    final var latheModuleDir = tmp.resolve(".lathe/module-a");
    Files.createDirectories(latheModuleDir);

    final var config = new CompilerConfiguration();
    config.setWorkingDirectory(moduleRoot.toFile());
    config.setOutputLocation(outputDir.toString());
    config.setSourceLocations(List.of(moduleRoot.resolve("src/main/java").toString()));
    config.addClasspathEntry("/root/.m2/repository/guava.jar");
    config.setSourceEncoding("UTF-8");
    config.setReleaseVersion("25");

    CompileCapture.writeParams(latheModuleDir, MavenModuleConfig.of(config));

    final var result =
        Json.read(
            latheModuleDir.resolve(LatheLayout.paramsFileName("classes")), ModuleConfigData.class);
    assertThat(result.sourceTree()).isEqualTo("classes");
    assertThat(result.outputDir()).isEqualTo(outputDir.toString());
    assertThat(result.release()).isEqualTo("25");
    assertThat(result.encoding()).isEqualTo("UTF-8");
    assertThat(result.sourceRoots())
        .containsExactly(moduleRoot.resolve("src/main/java").toString());
    assertThat(result.classpath()).containsExactly("/root/.m2/repository/guava.jar");
  }

  @Test
  void write_customOutputLeaf_namesTreeByDeclaredScopeElseByLeaf() throws Exception {
    final var outputDir = tmp.resolve("module-b/target/main-classes");
    final var latheModuleDir = tmp.resolve(".lathe/module-b");
    Files.createDirectories(latheModuleDir);
    final var config = new CompilerConfiguration();
    config.setOutputLocation(outputDir.toString());
    final String fallback = LatheCompiler.sourceTree(config);
    final String key = LatheLayout.Maven.treeProperty(outputDir.toString());
    System.setProperty(key, LatheLayout.CLASSES_DIR);
    try {
      CompileCapture.writeParams(latheModuleDir, MavenModuleConfig.of(config));

      final var result =
          Json.read(
              latheModuleDir.resolve(LatheLayout.paramsFileName(LatheLayout.CLASSES_DIR)),
              ModuleConfigData.class);
      assertThat(result.sourceTree()).isEqualTo(LatheLayout.CLASSES_DIR);
      assertThat(result.outputDir()).isEqualTo(outputDir.toString());
      assertThat(fallback).isEqualTo("main-classes");
    } finally {
      System.clearProperty(key);
    }
  }

  @Test
  void write_omitsNullForMissingOptionalFields() throws Exception {
    final var moduleRoot = tmp.resolve("module-c");
    final var latheModuleDir = tmp.resolve(".lathe/module-c");
    Files.createDirectories(latheModuleDir);

    final var config = new CompilerConfiguration();
    config.setWorkingDirectory(moduleRoot.toFile());
    config.setOutputLocation(moduleRoot.resolve("target/classes").toString());

    CompileCapture.writeParams(latheModuleDir, MavenModuleConfig.of(config));

    final var result =
        Json.read(
            latheModuleDir.resolve(LatheLayout.paramsFileName("classes")), ModuleConfigData.class);
    assertThat(result.classpath()).isEmpty();
    assertThat(result.modulepath()).isEmpty();
    assertThat(result.processorPath()).isEmpty();
    assertThat(result.proc()).isNull();
    assertThat(result.release()).isNull();
    assertThat(result.buildDir()).isNull();
  }

  @Test
  void write_buildDirDeclaredByExtension_recordsIt() throws Exception {
    final var moduleRoot = tmp.resolve("module-g");
    final var outputDir = moduleRoot.resolve("out/classes");
    final var latheModuleDir = tmp.resolve(".lathe/module-g");
    Files.createDirectories(latheModuleDir);
    final var config = new CompilerConfiguration();
    config.setWorkingDirectory(moduleRoot.toFile());
    config.setOutputLocation(outputDir.toString());
    final String key = LatheLayout.Maven.buildDirProperty(outputDir.toString());
    System.setProperty(key, moduleRoot.resolve("out").toString());
    try {
      CompileCapture.writeParams(latheModuleDir, MavenModuleConfig.of(config));

      final var result =
          Json.read(
              latheModuleDir.resolve(LatheLayout.paramsFileName("classes")),
              ModuleConfigData.class);
      assertThat(result.buildDir()).isEqualTo(moduleRoot.resolve("out").toString());
    } finally {
      System.clearProperty(key);
    }
  }

  @Test
  void write_classpathOrderIsPreserved() throws Exception {
    final var moduleRoot = tmp.resolve("module-d");
    final var latheModuleDir = tmp.resolve(".lathe/module-d");
    Files.createDirectories(latheModuleDir);

    final var config = new CompilerConfiguration();
    config.setWorkingDirectory(moduleRoot.toFile());
    config.setOutputLocation(moduleRoot.resolve("target/classes").toString());
    config.addClasspathEntry("/path/to/dep-a.jar");
    config.addClasspathEntry("/path/to/dep-b.jar");
    config.addClasspathEntry("/path/to/dep-c.jar");

    CompileCapture.writeParams(latheModuleDir, MavenModuleConfig.of(config));

    final var result =
        Json.read(
            latheModuleDir.resolve(LatheLayout.paramsFileName("classes")), ModuleConfigData.class);
    assertThat(result.classpath())
        .containsExactly("/path/to/dep-a.jar", "/path/to/dep-b.jar", "/path/to/dep-c.jar");
  }

  @Test
  void write_compilerArgsStoredAsList() throws Exception {
    final var moduleRoot = tmp.resolve("module-e");
    final var latheModuleDir = tmp.resolve(".lathe/module-e");
    Files.createDirectories(latheModuleDir);

    final var config = new CompilerConfiguration();
    config.setWorkingDirectory(moduleRoot.toFile());
    config.setOutputLocation(moduleRoot.resolve("target/classes").toString());
    config.addCompilerCustomArgument("--module-version", "27.0.0-SNAPSHOT");
    config.addCompilerCustomArgument("-Werror", null);

    CompileCapture.writeParams(latheModuleDir, MavenModuleConfig.of(config));

    final var result =
        Json.read(
            latheModuleDir.resolve(LatheLayout.paramsFileName("classes")), ModuleConfigData.class);
    assertThat(result.compilerArgs())
        .containsExactly("--module-version", "27.0.0-SNAPSHOT", "-Werror");
  }

  @Test
  void of_failOnWarning_recordedAsWerrorOnce() {
    final var config = new CompilerConfiguration();
    config.setOutputLocation(tmp.resolve("target/classes").toString());
    config.addCompilerCustomArgument("-Xlint:all", null);
    config.setShowWarnings(true);
    config.setFailOnWarning(true);

    assertThat(MavenModuleConfig.of(config).compilerArgs())
        .containsExactly("-Xlint:all", "-Werror");

    config.addCompilerCustomArgument("-Werror", null);
    assertThat(MavenModuleConfig.of(config).compilerArgs())
        .containsExactly("-Xlint:all", "-Werror");
  }

  // Plexus passes -nowarn for <showWarnings>false</showWarnings>, so such a build passes with its
  // warnings, and must not fail in Lathe.
  @Test
  void of_failOnWarningWithoutShowWarnings_recordedWithNowarn() {
    final var config = new CompilerConfiguration();
    config.setOutputLocation(tmp.resolve("target/classes").toString());
    config.setShowWarnings(false);
    config.setFailOnWarning(true);

    assertThat(MavenModuleConfig.of(config).compilerArgs()).containsExactly("-nowarn", "-Werror");
  }

  @Test
  void of_noFailOnWarning_recordsNoWerror() {
    final var config = new CompilerConfiguration();
    config.setOutputLocation(tmp.resolve("target/classes").toString());
    config.addCompilerCustomArgument("-Xlint:all", null);

    assertThat(MavenModuleConfig.of(config).compilerArgs()).containsExactly("-Xlint:all");
  }

  // The compile's excludes are the tree's: Gson leaves module-info.java to ModiTect. Its includes
  // are not kept, as a second execution's would narrow the whole tree.
  @Test
  void of_excludes_recordedSortedAndIncludesLeftOut() {
    final var config = new CompilerConfiguration();
    config.setOutputLocation(tmp.resolve("target/classes").toString());
    config.setIncludes(Set.of("module-info.java"));
    config.setExcludes(Set.of("module-info.java", "com/example/Legacy.java"));

    final ModuleConfigData filtered = MavenModuleConfig.of(config);

    assertThat(filtered.excludes()).containsExactly("com/example/Legacy.java", "module-info.java");
  }

  // Gson's test module excludes ${excludeTestCompilation}, an empty property: Maven passes a null
  // pattern, which excludes nothing and must not fail the compile.
  @Test
  void of_nullAndBlankExcludes_droppedNotFailing() {
    final var config = new CompilerConfiguration();
    config.setOutputLocation(tmp.resolve("target/classes").toString());
    final Set<String> excludes = new HashSet<>();
    excludes.add(null);
    excludes.add(" ");
    excludes.add("module-info.java");
    config.setExcludes(excludes);

    assertThat(MavenModuleConfig.of(config).excludes()).containsExactly("module-info.java");
  }

  @Test
  void of_noExcludes_recordsNone() {
    final var config = new CompilerConfiguration();
    config.setOutputLocation(tmp.resolve("target/classes").toString());

    assertThat(MavenModuleConfig.of(config).excludes()).isEmpty();
  }

  // Without a release, Maven passes javac its source and target beside the custom args, and
  // compiles against its own JDK, or a toolchain's, whose javac it forks: they are recorded with
  // them, so the server compiles for the same version and JDK. A toolchain targeting a release
  // newer than Maven's JDK, which the server runs on, keeps its args. A release is recorded as one.
  @Test
  void of_sourceAndTargetWithoutRelease_recordedWithTheCompileJdkUnlessNewerThanMaven()
      throws Exception {
    final Path toolchain = tmp.resolve("jdk-17");
    Files.createDirectories(toolchain.resolve(LatheLayout.JDK_MODULES_IMAGE).getParent());
    Files.writeString(toolchain.resolve(LatheLayout.JDK_MODULES_IMAGE), "image");
    final var config = new CompilerConfiguration();
    config.setOutputLocation(tmp.resolve("target/classes").toString());
    config.setSourceVersion("11");
    config.setTargetVersion("11");
    config.addCompilerCustomArgument("-Werror", null);
    final List<String> inMaven = MavenModuleConfig.of(config).compilerArgs();
    config.setFork(true);
    config.setExecutable(toolchain.resolve("bin").resolve("javac").toString());
    final List<String> forked = MavenModuleConfig.of(config).compilerArgs();
    config.setTargetVersion(Integer.toString(Runtime.version().feature() + 1));
    final List<String> newerThanMaven = MavenModuleConfig.of(config).compilerArgs();
    config.setSourceVersion("1.8");
    config.setTargetVersion("1.8");
    final List<String> legacyName = MavenModuleConfig.of(config).compilerArgs();
    config.setReleaseVersion("17");

    final ModuleConfigData withRelease = MavenModuleConfig.of(config);

    assertThat(inMaven)
        .containsExactly(
            "--system",
            System.getProperty(LatheLayout.JAVA_HOME_PROPERTY),
            "-source",
            "11",
            "-target",
            "11",
            "-Werror");
    assertThat(forked)
        .containsExactly(
            "--system", toolchain.toString(), "-source", "11", "-target", "11", "-Werror");
    assertThat(newerThanMaven).containsExactly("-Werror");
    assertThat(legacyName).containsSubsequence("-source", "1.8", "-target", "1.8", "-Werror");
    assertThat(withRelease.compilerArgs()).containsExactly("-Werror");
    assertThat(withRelease.release()).isEqualTo("17");
  }

  @Test
  void write_producesReadableJsonFile() throws Exception {
    final var moduleRoot = tmp.resolve("module-f");
    final var latheModuleDir = tmp.resolve(".lathe/module-f");
    Files.createDirectories(latheModuleDir);

    final var config = new CompilerConfiguration();
    config.setWorkingDirectory(moduleRoot.toFile());
    config.setOutputLocation(moduleRoot.resolve("target/classes").toString());
    config.addClasspathEntry("/b.jar");
    config.addClasspathEntry("/a.jar");

    CompileCapture.writeParams(latheModuleDir, MavenModuleConfig.of(config));

    final var jsonFile = latheModuleDir.resolve(LatheLayout.paramsFileName("classes"));
    assertThat(Files.exists(jsonFile)).isTrue();
    final var content = Files.readString(jsonFile);
    assertThat(content).contains("\"sourceTree\"").contains("\"classpath\"");
    final var result = Json.read(jsonFile, ModuleConfigData.class);
    assertThat(result.classpath()).containsExactly("/b.jar", "/a.jar");
  }
}
