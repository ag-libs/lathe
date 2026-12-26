package io.github.aglibs.lathe.install;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.core.CompiledStamps;
import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.Json;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.schema.ModuleConfigData;
import io.github.aglibs.lathe.core.schema.SourceStamp;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CompileCaptureTest {

  @TempDir Path tmp;

  // The main and the test compile each mirror their classes, their processed resources (a tree
  // without any has no directory), and their annotation-processor output; the test compile, which
  // runs second, must not overwrite the main compile's generated sources.
  @Test
  void mirror_mainThenTestCompile_keepsEachScopeSeparate() throws Exception {
    final Path moduleDir = latheModuleDir();
    final Path mainGen = tmp.resolve("target/generated-sources/annotations");
    final Path testGen = tmp.resolve("target/generated-test-sources/test-annotations");
    write("target/generated-sources/annotations/com/example/Main.java", 1L);
    write("target/generated-test-sources/test-annotations/com/example/TestGen.java", 1L);
    write("target/classes/com/example/Main.class", 1L);
    write("target/test-classes/com/example/MainTest.class", 1L);
    write("build/resources/main/META-INF/services/com.example.Api", 1L);

    CompileCapture.mirror(
        moduleDir,
        config("classes", mainGen, List.of()),
        List.of(tmp.resolve("build/resources/main")),
        Map.of());
    CompileCapture.mirror(
        moduleDir,
        config("test-classes", testGen, List.of()),
        List.of(tmp.resolve("build/resources/test")),
        Map.of());

    assertThat(moduleDir.resolve("classes/com/example/Main.class")).exists();
    assertThat(moduleDir.resolve("classes/META-INF/services/com.example.Api")).exists();
    assertThat(moduleDir.resolve("test-classes/com/example/MainTest.class")).exists();
    assertThat(moduleDir.resolve(LatheLayout.GENERATED_SOURCES).resolve("com/example/Main.java"))
        .exists();
    assertThat(
            moduleDir
                .resolve(LatheLayout.GENERATED_TEST_SOURCES)
                .resolve("com/example/TestGen.java"))
        .exists();
    assertThat(moduleDir.resolve(LatheLayout.GENERATED_SOURCES).resolve("com/example/TestGen.java"))
        .doesNotExist();
  }

  // A stamp per source, keyed root-relative; the annotation-processor output is a source root too
  // but is left out.
  @Test
  void mirror_sourcesAndGeneratedRoot_stampsOnlyTheRealSources() throws Exception {
    final Path moduleDir = latheModuleDir();
    final Path src = tmp.resolve("src/main/java");
    write("src/main/java/com/example/Foo.java", 100L);
    write("src/main/java/com/example/Bar.java", 200L);
    final Path gen = tmp.resolve("target/generated-sources/annotations");
    write("target/generated-sources/annotations/com/example/Gen.java", 300L);
    Files.createDirectories(tmp.resolve("target/classes"));

    final ModuleConfigData config = config("classes", gen, List.of(src.toString(), gen.toString()));

    CompileCapture.mirror(moduleDir, config, List.of(), snapshot(config));

    // Each stamp carries the content compiled, which is also what the build compiled.
    final var foo =
        new SourceStamp(100L, FileUtil.fingerprint(src.resolve("com/example/Foo.java")));
    final var bar =
        new SourceStamp(200L, FileUtil.fingerprint(src.resolve("com/example/Bar.java")));
    assertThat(CompiledStamps.load(moduleDir, "classes"))
        .containsOnly(
            Map.entry(Path.of("com/example/Foo.java"), foo),
            Map.entry(Path.of("com/example/Bar.java"), bar));
    assertThat(CompiledStamps.loadBuilt(moduleDir, "classes"))
        .containsOnly(
            Map.entry(Path.of("com/example/Foo.java"), foo.content()),
            Map.entry(Path.of("com/example/Bar.java"), bar.content()));
  }

  // The server's record is of the classes this build replaces.
  @Test
  void mirror_afterTheServersOwnCompiles_dropsItsCallersRecord() throws Exception {
    final Path moduleDir = latheModuleDir();
    Files.createDirectories(moduleDir);
    Files.createDirectories(tmp.resolve("target/classes"));
    final Path src = tmp.resolve("src/main/java");
    write("src/main/java/com/example/Foo.java", 100L);
    final ModuleConfigData config = config("classes", null, List.of(src.toString()));
    final Path own = Files.writeString(moduleDir.resolve("lsp-callers-classes.json"), "{}");
    final Path other = Files.writeString(moduleDir.resolve("lsp-callers-test-classes.json"), "{}");

    CompileCapture.mirror(moduleDir, config, List.of(), snapshot(config));

    assertThat(own).doesNotExist();
    assertThat(other).exists();
  }

  // A source written while javac compiled, or added since it started, may hold other content than
  // javac read: it gets no stamp and no built record, so the server compiles it as never built.
  @Test
  void mirror_sourceWrittenOrAddedDuringTheCompile_leftUnstamped() throws Exception {
    final Path moduleDir = latheModuleDir();
    final Path src = tmp.resolve("src/main/java");
    write("src/main/java/com/example/Foo.java", 100L);
    write("src/main/java/com/example/Bar.java", 200L);
    Files.createDirectories(tmp.resolve("target/classes"));
    final ModuleConfigData config = config("classes", null, List.of(src.toString()));
    final Map<Path, Long> beforeCompile = snapshot(config);

    write("src/main/java/com/example/Bar.java", 250L);
    write("src/main/java/com/example/New.java", 300L);
    CompileCapture.mirror(moduleDir, config, List.of(), beforeCompile);

    assertThat(CompiledStamps.load(moduleDir, "classes"))
        .containsOnlyKeys(Path.of("com/example/Foo.java"));
    assertThat(CompiledStamps.loadBuilt(moduleDir, "classes"))
        .containsOnlyKeys(Path.of("com/example/Foo.java"));
  }

  @Test
  void writeParams_writesTheParamsFileNamedByItsSourceTree() throws Exception {
    final Path moduleDir = latheModuleDir();
    final ModuleConfigData config = config("test-classes", null, List.of("src/test/java"));

    CompileCapture.writeParams(moduleDir, config);

    assertThat(
            Json.read(
                moduleDir.resolve(LatheLayout.paramsFileName("test-classes")),
                ModuleConfigData.class))
        .isEqualTo(config);
  }

  // A processor removed from the build leaves no output: its generated types leave the editor too.
  @Test
  void mirror_compileWithoutProcessorOutput_removesTheEarlierGeneratedMirror() throws Exception {
    final Path moduleDir = latheModuleDir();
    final Path gen = tmp.resolve("target/generated-sources/annotations");
    write("target/generated-sources/annotations/com/example/Gen.java", 1L);
    Files.createDirectories(tmp.resolve("target/classes"));
    CompileCapture.mirror(moduleDir, config("classes", gen, List.of()), List.of(), Map.of());
    final Path mirrored =
        moduleDir.resolve(LatheLayout.GENERATED_SOURCES).resolve("com/example/Gen.java");
    assertThat(mirrored).exists();

    CompileCapture.mirror(moduleDir, config("classes", null, List.of()), List.of(), Map.of());

    assertThat(moduleDir.resolve(LatheLayout.GENERATED_SOURCES)).doesNotExist();
  }

  private static Map<Path, Long> snapshot(final ModuleConfigData config) {
    return CompileCapture.sourceMtimes(CompiledStamps.sourcesByKey(config).values());
  }

  private Path latheModuleDir() throws Exception {
    return Files.createDirectories(tmp.resolve(".lathe/module-a"));
  }

  // A compile without --release records the JDK it compiled against and its -source and -target
  // ahead of its own args; a JDK before 9, with no module image, only the versions. One whose args
  // already name a version or preview, or with a release or preview of its own, or without both
  // versions, records its args as they are.
  @Test
  void withCompileJdk_noReleaseOrVersionArgs_addsJdkAndVersions_otherwiseArgsAsTheyAre()
      throws Exception {
    final Path jdk = tmp.resolve("jdk-17");
    Files.createDirectories(jdk.resolve(LatheLayout.JDK_MODULES_IMAGE).getParent());
    Files.writeString(jdk.resolve(LatheLayout.JDK_MODULES_IMAGE), "image");
    final Path jdk8 = tmp.resolve("jdk-8");
    Files.createDirectories(jdk8.resolve("lib"));
    final List<String> args =
        List.of("-Xlint:all", "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED");

    assertThat(CompileCapture.withCompileJdk(args, jdk, "17", "17", null, false))
        .containsExactly(
            "--system",
            jdk.toString(),
            "-source",
            "17",
            "-target",
            "17",
            "-Xlint:all",
            "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED");
    assertThat(CompileCapture.withCompileJdk(args, jdk8, "1.8", "1.8", "", false))
        .startsWith("-source", "1.8", "-target", "1.8", "-Xlint:all");
    assertThat(CompileCapture.withCompileJdk(args, null, "17", "11", null, false))
        .startsWith("-source", "17", "-target", "11", "-Xlint:all");
    assertThat(
            CompileCapture.withCompileJdk(List.of("--system=/jdk"), jdk, "17", "17", null, false))
        .containsExactly("-source", "17", "-target", "17", "--system=/jdk");
    assertThat(CompileCapture.withCompileJdk(args, jdk, "17", "17", "17", false)).isEqualTo(args);
    assertThat(CompileCapture.withCompileJdk(args, jdk, "17", "17", null, true)).isEqualTo(args);
    assertThat(CompileCapture.withCompileJdk(args, jdk, null, "17", null, false)).isEqualTo(args);
    assertThat(CompileCapture.withCompileJdk(args, jdk, "17", " ", null, false)).isEqualTo(args);
    for (final List<String> own :
        List.of(
            List.of("--release", "17"),
            List.of("--release=17"),
            List.of("-source", "17"),
            List.of("--target=17"),
            List.of("--enable-preview"))) {
      assertThat(CompileCapture.withCompileJdk(own, jdk, "11", "11", null, false))
          .as("%s", own)
          .isEqualTo(own);
    }
  }

  private ModuleConfigData config(
      final String sourceTree, final Path generatedSourcesDir, final List<String> sourceRoots) {
    return new ModuleConfigData(
        sourceTree,
        tmp.resolve("target").resolve(sourceTree).toString(),
        generatedSourcesDir != null ? generatedSourcesDir.toString() : null,
        sourceRoots,
        List.of(),
        List.of(),
        List.of(),
        null,
        null,
        false,
        false,
        null,
        List.of(),
        null,
        false,
        null,
        null,
        List.of());
  }

  private Path write(final String relative, final long mtime) throws Exception {
    final Path file = tmp.resolve(relative);
    Files.createDirectories(file.getParent());
    Files.writeString(file, "class X {}");
    Files.setLastModifiedTime(file, FileTime.fromMillis(mtime));
    return file;
  }
}
