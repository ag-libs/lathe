package io.github.aglibs.lathe.server.module;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.source.tree.ClassTree;
import io.github.aglibs.lathe.analysis.BatchWrite;
import io.github.aglibs.lathe.analysis.CompileMode;
import io.github.aglibs.lathe.analysis.CompilerResult;
import io.github.aglibs.lathe.analysis.LearnedStaticImports;
import io.github.aglibs.lathe.analysis.Positions;
import io.github.aglibs.lathe.analysis.SourceAnalysisSession;
import io.github.aglibs.lathe.analysis.TransientAnalysis;
import io.github.aglibs.lathe.analysis.TransientSource;
import io.github.aglibs.lathe.analysis.WorkspaceTypeIndex;
import io.github.aglibs.lathe.analysis.testing.JavacCrashFixtures;
import io.github.aglibs.lathe.analysis.testing.TempSourceCompiler;
import io.github.aglibs.lathe.analysis.testing.TestJavac;
import io.github.aglibs.lathe.core.IOUtil;
import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.launch.ReactorRewrite;
import io.github.aglibs.lathe.core.schema.OutputData;
import io.github.aglibs.lathe.core.typeindex.ClassFileTypeScanner;
import io.github.aglibs.lathe.server.LombokFixtures;
import io.github.aglibs.lathe.server.TestCompiler;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import org.eclipse.lsp4j.CompletionItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.io.TempDir;

class ModuleSourceCompilerTest {

  @TempDir private Path td;

  @Test
  void modeCompilerArgs_interactiveModesDropJavacPluginsAndErrorProneOptions() {
    final var args =
        List.of(
            "-Xlint:unchecked",
            "-Xplugin:ErrorProne",
            "-Xep:DeadException:WARN",
            "-XepDisableWarningsInGeneratedCode",
            "-XepOpt:NullAway:AnnotatedPackages=com.example",
            "--add-reads",
            "com.example=ALL-UNNAMED");

    assertThat(ModuleSourceCompiler.modeCompilerArgs(args, CompileMode.FAST))
        .containsExactly("-Xlint:unchecked", "--add-reads", "com.example=ALL-UNNAMED");
    assertThat(ModuleSourceCompiler.modeCompilerArgs(args, CompileMode.OPEN))
        .containsExactly("-Xlint:unchecked", "--add-reads", "com.example=ALL-UNNAMED");
  }

  @Test
  void modeCompilerArgs_fullModeKeepsJavacPluginsAndErrorProneOptions() {
    final var args =
        List.of(
            "-Xlint:unchecked",
            "-Xplugin:ErrorProne",
            "-Xep:DeadException:WARN",
            "-XepDisableWarningsInGeneratedCode",
            "-XepOpt:NullAway:AnnotatedPackages=com.example");

    assertThat(ModuleSourceCompiler.modeCompilerArgs(args, CompileMode.FULL)).isSameAs(args);
  }

  // -J flags only reach a forked javac executable (maven-compiler-plugin fork=true); the in-process
  // javac API rejects them as "invalid flag", so they are dropped before any compile while every
  // other arg is preserved in order. Every module's compiler drops them, so the note stays at FINE.
  @Test
  void dropForkedLauncherArgs_removesOnlyForkedJvmOptions_notedAtFine() {
    final var levels = new CopyOnWriteArrayList<Level>();
    final var handler =
        new Handler() {
          @Override
          public void publish(final LogRecord record) {
            if (record.getMessage().contains("-J-Xmx2g")) {
              levels.add(record.getLevel());
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    final var log = Logger.getLogger(ModuleSourceCompiler.class.getName());
    // Its own level, not the inherited one: a FINE record must be published to be seen at all.
    final Level inherited = log.getLevel();
    log.setLevel(Level.FINE);
    log.addHandler(handler);
    try {
      assertThat(
              ModuleSourceCompiler.dropForkedLauncherArgs(
                  List.of(
                      "-Xlint:unchecked",
                      "-J--add-exports=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
                      "-J-Xmx2g",
                      "-Xplugin:ErrorProne")))
          .containsExactly("-Xlint:unchecked", "-Xplugin:ErrorProne");
    } finally {
      log.removeHandler(handler);
      log.setLevel(inherited);
    }

    assertThat(levels).containsExactly(Level.FINE);

    final var withoutForked = List.of("-Xlint:unchecked", "-Xplugin:ErrorProne");
    assertThat(ModuleSourceCompiler.dropForkedLauncherArgs(withoutForked))
        .containsExactlyElementsOf(withoutForked);
  }

  @Test
  void compileBatch_innerClassAddedThenRemoved_reportsWhatEachWriteWrote_leavesOldOutputs()
      throws Exception {
    final Path sourceRoot = td.resolve("src/main/java");
    final String fooUri = sourceRoot.resolve("Foo.java").toUri().toString();
    Files.createDirectories(sourceRoot);
    final var config =
        TestCompiler.moduleConfig(td.resolve(".lathe"), td.resolve("target/classes"), sourceRoot);

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      final BatchWrite withInner =
          compiler.compileBatch(
              List.of(new TransientSource(fooUri, "class Foo { static class Inner {} }")),
              () -> {});
      assertThat(withInner.writtenBinaryNames()).containsExactlyInAnyOrder("Foo", "Foo$Inner");
      assertThat(config.latheClassesDir().resolve("Foo.class")).exists();
      assertThat(config.latheClassesDir().resolve("Foo$Inner.class")).exists();

      final BatchWrite withoutInner =
          compiler.compileBatch(List.of(new TransientSource(fooUri, "class Foo {}")), () -> {});
      assertThat(withoutInner.writtenBinaryNames()).containsExactly("Foo");
      assertThat(config.latheClassesDir().resolve("Foo$Inner.class"))
          .as("deleting outputs a write no longer produces is the session's job")
          .exists();
    }
  }

  // A detached compile or analysis (a check of edited text, as codeAction/resolve, verify_change
  // and a rename's meaning check run) leaves the document's own compile undisturbed: javac reads
  // text lazily from the per-document temp file, so a tree cached from that compile, which code
  // actions cut text by, keeps reading its own text, while the check reads the edited text.
  @Test
  void detached_otherText_cachedTreeKeepsItsOwnText() throws Exception {
    final Path sourceRoot = td.resolve("src/main/java");
    final String fooUri = sourceRoot.resolve("Foo.java").toUri().toString();
    Files.createDirectories(sourceRoot);
    final var config =
        TestCompiler.moduleConfig(td.resolve(".lathe"), td.resolve("target/classes"), sourceRoot);

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      final var document = compiler.compile(fooUri, "class Foo { int a; }", CompileMode.OPEN);
      final var check = compiler.compileDetached(fooUri, "class Foo { int renamed; }");
      final List<CompilerResult> batchCheck =
          compiler.analyzeOpenBatchDetached(
              List.of(new TransientSource(fooUri, "class Foo { int batched; }")),
              List.of(),
              () -> {});
      final String analyzed =
          compiler.analyzeDetached(
              List.of(new TransientSource(fooUri, "class Foo { int other; }")),
              () -> {},
              analyses ->
                  IOUtil.unchecked(
                      () ->
                          analyses
                              .get(0)
                              .analysis()
                              .tree()
                              .getSourceFile()
                              .getCharContent(false)
                              .toString()));

      assertThat(check.diagnostics()).isEmpty();
      assertThat(batchCheck)
          .singleElement()
          .satisfies(run -> assertThat(run.diagnostics()).isEmpty());
      assertThat(analyzed).isEqualTo("class Foo { int other; }");
      assertThat(document.fileAnalysis().tree().getSourceFile().getCharContent(false).toString())
          .isEqualTo("class Foo { int a; }");
    }
  }

  // A detached analysis attributes a file of its own module that was never compiled here and a file
  // of another module (the declaring module's edits in a rename's check) together, then removes the
  // temp files it created; any other compile still refuses a file outside the module.
  @Test
  void analyzeDetached_newAndForeignFiles_attributesThemAndLeavesNoTempFileBehind()
      throws Exception {
    final Path sourceRoot = td.resolve("src/main/java");
    final Path otherRoot = td.resolve("other/src/main/java");
    final String barUri = sourceRoot.resolve("com/example/Bar.java").toUri().toString();
    final String apiUri = otherRoot.resolve("com/example/api/Api.java").toUri().toString();
    final var config =
        TestCompiler.moduleConfig(td.resolve(".lathe"), td.resolve("target/classes"), sourceRoot);

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      final List<Path> tempFiles =
          compiler.analyzeDetached(
              List.of(
                  new TransientSource(
                      apiUri, "package com.example.api;\npublic class Api { public int n; }\n"),
                  new TransientSource(
                      barUri,
                      "package com.example;\nclass Bar { int m(com.example.api.Api a) { return a.n; } }\n")),
              () -> {},
              analyses -> {
                assertThat(analyses)
                    .allSatisfy(
                        analysis ->
                            assertThat(
                                    analysis
                                        .analysis()
                                        .elements()
                                        .getTypeElement("com.example.api.Api"))
                                .isNotNull());
                return analyses.stream()
                    .map(analysis -> Path.of(analysis.analysis().tree().getSourceFile().toUri()))
                    .toList();
              });

      assertThat(tempFiles)
          .hasSize(2)
          .anySatisfy(
              tempFile -> assertThat(tempFile.toString()).contains(LatheLayout.FOREIGN_SOURCES_DIR))
          .allSatisfy(tempFile -> assertThat(tempFile).doesNotExist());
      assertThatThrownBy(() -> compiler.compile(apiUri, "class Api {}", CompileMode.OPEN))
          .hasMessageContaining("no source root");
    }
  }

  // Saving a file whose `try {` line was deleted: javac's Attr fails an assertion on the stray
  // catch. The write fails like any compile error, and the server keeps running.
  @Test
  void compileBatch_javacAssertionOnBrokenSource_writesNothingAndReportsTheSyntaxError()
      throws Exception {
    final Path sourceRoot = td.resolve("src/main/java");
    final String fooUri = sourceRoot.resolve("Foo.java").toUri().toString();
    Files.createDirectories(sourceRoot);
    final var config =
        TestCompiler.moduleConfig(td.resolve(".lathe"), td.resolve("target/classes"), sourceRoot);

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      final BatchWrite write =
          compiler.compileBatch(
              List.of(new TransientSource(fooUri, JavacCrashFixtures.TRY_LINE_DELETED)), () -> {});

      assertThat(write.writtenBinaryNames()).isEmpty();
      assertThat(config.latheClassesDir().resolve("Foo.class")).doesNotExist();
      assertThat(write.diagnosticsByUri().get(fooUri))
          .extracting(diagnostic -> diagnostic.getMessage().getLeft())
          .anyMatch(message -> message.contains("'catch' without 'try'"));
    }
  }

  // macOS temp dirs live under the /var -> /private/var symlink; javac reports outputs at the
  // resolved path, which must still map back to binary names.
  @Test
  void compileBatch_workspaceBehindSymlink_reportsBinaryNames() throws Exception {
    final Path root =
        Files.createSymbolicLink(td.resolve("link"), Files.createDirectory(td.resolve("real")));
    final Path sourceRoot = root.resolve("src/main/java");
    final String fooUri = sourceRoot.resolve("com/example/Foo.java").toUri().toString();
    Files.createDirectories(sourceRoot);
    final var config =
        TestCompiler.moduleConfig(
            root.resolve(".lathe"), root.resolve("target/classes"), sourceRoot);

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      final BatchWrite write =
          compiler.compileBatch(
              List.of(
                  new TransientSource(
                      fooUri, "package com.example; class Foo { static class Inner {} }")),
              () -> {});

      assertThat(write.writtenBinaryNames())
          .containsExactlyInAnyOrder("com.example.Foo", "com.example.Foo$Inner");
    }
  }

  // Lombok changes the class it compiles in place, so an analysis runs it, alone, when a build has
  // it; a build with <proc>none</proc> runs no processor, and neither does its analysis.
  @Test
  @EnabledForJreRange(maxVersion = LombokFixtures.MAX_JDK)
  void compile_lombokOnTheProcessorPath_analysisSeesGeneratedMembersUnlessProcNone() {
    assertThat(lombokAnalysisErrors(null)).isEmpty();
    assertThat(lombokAnalysisErrors(LatheFlags.PROC_NONE))
        .anyMatch(message -> message.contains("getName()"));
  }

  private List<String> lombokAnalysisErrors(final String proc) {
    final Path sourceRoot = td.resolve("src/main/java");
    final String uri = sourceRoot.resolve("com/example/Person.java").toUri().toString();
    final String source =
        """
        package com.example;
        @lombok.Data
        class Person {
          private String name;
          String greeting() { return "Hello, " + getName(); }
        }
        """;
    try (var compiler =
        new ModuleSourceCompiler(
            LombokFixtures.moduleConfig(td, sourceRoot, proc), new CompilationAdmission(1))) {
      return errorMessages(compiler.compile(uri, source, CompileMode.OPEN));
    }
  }

  // --release limits code to that release's API, as the build does: Stream.toList() came in Java
  // 16,
  // so a module released for 11 cannot call it, though the JDK compiling it has it.
  @Test
  void compile_releaseOlderThanTheJdk_reportsANewerApiAsTheBuildWould() throws Exception {
    final var config = TestCompiler.mainTreeConfig(td, "module");
    final Path sourceRoot = config.sourceRoots().get(0);
    Files.createDirectories(sourceRoot);
    final String uri = sourceRoot.resolve("Names.java").toUri().toString();
    final String source =
        "class Names { java.util.List<String> all() { return java.util.stream.Stream.of(\"a\").toList(); } }";

    try (var compiler =
        new ModuleSourceCompiler(
            withOptions(config, "11", config.proc(), config.encoding(), config.compilerArgs()),
            new CompilationAdmission(1))) {
      assertThat(errorMessages(compiler.compile(uri, source, CompileMode.OPEN)))
          .singleElement()
          .asString()
          .contains("toList");
    }

    try (var compiler =
        new ModuleSourceCompiler(
            withOptions(config, null, config.proc(), config.encoding(), config.compilerArgs()),
            new CompilationAdmission(1))) {
      assertThat(errorMessages(compiler.compile(uri, source, CompileMode.OPEN))).isEmpty();
    }
  }

  // A build's compile JDK comes as --system. One gone since the sync cannot be opened, and one
  // newer than the server's cannot be read by its javac: the server's own stands in for either, the
  // compile writes against it, and both are warned about. The server's own is applied silently.
  @Test
  void compileBatch_systemOfOwnMissingOrNewerJdk_writesAgainstTheServersJdk_warnsOfTheOthers()
      throws Exception {
    final var config = TestCompiler.mainTreeConfig(td, "module");
    final Path sourceRoot = config.sourceRoots().get(0);
    Files.createDirectories(sourceRoot);
    final String uri = sourceRoot.resolve("Names.java").toUri().toString();
    final Path missing = td.resolve("uninstalled-jdk");
    final Path newer = td.resolve("newer-jdk");
    Files.createDirectories(newer.resolve(LatheLayout.JDK_MODULES_IMAGE).getParent());
    Files.writeString(newer.resolve(LatheLayout.JDK_MODULES_IMAGE), "not an image");
    Files.writeString(
        newer.resolve(LatheLayout.JDK_RELEASE_FILE),
        "JAVA_VERSION=\"%d.0.1\"%n".formatted(Runtime.version().feature() + 1));
    final var warned = new CopyOnWriteArrayList<String>();
    final var handler =
        new Handler() {
          @Override
          public void publish(final LogRecord record) {
            if (record.getLevel() == Level.WARNING && record.getMessage().contains(td.toString())) {
              warned.add(record.getMessage());
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    final var log = Logger.getLogger(ModuleSourceCompiler.class.getName());
    log.addHandler(handler);
    try {
      for (final String jdk :
          List.of(
              System.getProperty(LatheLayout.JAVA_HOME_PROPERTY),
              missing.toString(),
              newer.toString())) {
        try (var compiler =
            new ModuleSourceCompiler(
                withOptions(
                    config,
                    null,
                    config.proc(),
                    config.encoding(),
                    List.of(
                        "--system",
                        jdk,
                        "-source",
                        TestCompiler.RELEASE,
                        "-target",
                        TestCompiler.RELEASE)),
                new CompilationAdmission(1))) {
          assertThat(
                  compiler
                      .compileBatch(List.of(new TransientSource(uri, "class Names {}")), () -> {})
                      .writtenBinaryNames())
              .as(jdk)
              .containsExactly("Names");
        }
      }
    } finally {
      log.removeHandler(handler);
    }

    assertThat(warned)
        .satisfiesExactly(
            first -> assertThat(first).contains(missing.toString()).contains("not found"),
            second -> assertThat(second).contains(newer.toString()).contains("newer"));
  }

  // A build with -source older than the server's JDK, under -Xlint:all -Werror: without --system,
  // javac's [options] warning becomes an error before attribution, and the file is reported as
  // "warnings found" with nothing else checked. The server's own JDK stands in for one gone since
  // the sync; beside --release none is given, as javac refuses both. A -source 17 needs a newer
  // JDK to warn.
  @Test
  @EnabledForJreRange(min = JRE.JAVA_18)
  void compile_systemUnderWerror_ownMissingOrReleased_attributesTheFile() throws Exception {
    final var config = TestCompiler.mainTreeConfig(td, "module");
    final Path sourceRoot = config.sourceRoots().get(0);
    Files.createDirectories(sourceRoot);
    final String uri = sourceRoot.resolve("Names.java").toUri().toString();
    final String ownJdk = System.getProperty(LatheLayout.JAVA_HOME_PROPERTY);
    final String missingJdk = td.resolve("uninstalled-jdk").toString();
    final List<String> lint = List.of("-Werror", "-Xlint:all");
    final List<String> versions = List.of("-source", "17", "-target", "17");

    for (final String jdk : List.of(ownJdk, missingJdk)) {
      final List<String> args =
          Stream.of(List.of("--system", jdk), versions, lint).flatMap(List::stream).toList();
      assertThat(
              compileNamesWithTypeError(
                  withOptions(config, null, config.proc(), config.encoding(), args), uri))
          .as(jdk)
          .singleElement()
          .asString()
          .contains("incompatible types");
    }

    final List<String> released =
        Stream.of(List.of("--system", ownJdk), lint).flatMap(List::stream).toList();
    assertThat(
            compileNamesWithTypeError(
                withOptions(config, "17", config.proc(), config.encoding(), released), uri))
        .singleElement()
        .asString()
        .contains("incompatible types");
  }

  // A build that sets its level in its own compiler arguments records no --system: the server's
  // own JDK is given all the same, so javac's [options] warning does not stop the compile.
  @Test
  @EnabledForJreRange(min = JRE.JAVA_18)
  void compile_levelInTheBuildsOwnArgsUnderWerror_noSystemRecorded_attributesTheFile()
      throws Exception {
    final var config = TestCompiler.mainTreeConfig(td, "module");
    final Path sourceRoot = config.sourceRoots().get(0);
    Files.createDirectories(sourceRoot);
    final String uri = sourceRoot.resolve("Names.java").toUri().toString();
    final List<String> args = List.of("-source", "17", "-target", "17", "-Werror", "-Xlint:all");

    assertThat(
            compileNamesWithTypeError(
                withOptions(config, null, config.proc(), config.encoding(), args), uri))
        .singleElement()
        .asString()
        .contains("incompatible types");
  }

  private static List<String> compileNamesWithTypeError(
      final ModuleSourceConfig config, final String uri) {
    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      return errorMessages(
          compiler.compile(uri, "class Names { int n = \"a\"; }", CompileMode.OPEN));
    }
  }

  // The editor's text is compiled from a temp copy javac reads in the module's -encoding: a
  // non-ASCII character before an error must not shift where the error is reported.
  @Test
  void compile_moduleNotInUtf8_errorAfterANonAsciiCharacterAtItsOffset() throws Exception {
    final var config = TestCompiler.mainTreeConfig(td, "module");
    final Path sourceRoot = config.sourceRoots().get(0);
    Files.createDirectories(sourceRoot);
    final String uri = sourceRoot.resolve("Accents.java").toUri().toString();
    final String source = "class Accents { String s = \"é\"; int n = \"oops\"; }";

    try (var compiler =
        new ModuleSourceCompiler(
            withOptions(
                config, config.release(), config.proc(), "ISO-8859-1", config.compilerArgs()),
            new CompilationAdmission(1))) {
      assertThat(compiler.compile(uri, source, CompileMode.OPEN).diagnostics())
          .filteredOn(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
          .singleElement()
          .extracting(Diagnostic::getStartPosition)
          .isEqualTo((long) source.indexOf("\"oops\""));
    }
  }

  private static List<String> errorMessages(final CompilerResult result) {
    return result.diagnostics().stream()
        .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
        .map(diagnostic -> diagnostic.getMessage(null))
        .toList();
  }

  // Lombok reads lombok.config from the source's directory up, and Lathe compiles a copy of the
  // source elsewhere: the copy must see the same chain, the package's own config and the reactor's.
  @Test
  @EnabledForJreRange(maxVersion = LombokFixtures.MAX_JDK)
  void compile_lombokConfigInPackageAndReactor_appliesToAnalysisAndWrite() throws Exception {
    final Path sourceRoot = td.resolve("src/main/java");
    final Path pkg = Files.createDirectories(sourceRoot.resolve("com/example"));
    Files.writeString(td.resolve("lombok.config"), "lombok.log.fieldName = LOGGER\n");
    Files.writeString(pkg.resolve("lombok.config"), "lombok.accessors.prefix += f\n");
    final String uri = pkg.resolve("Counter.java").toUri().toString();
    final String source =
        """
        package com.example;
        @lombok.Getter
        @lombok.extern.java.Log
        class Counter {
          private int fCount;
          int twice() {
            LOGGER.fine("twice");
            return getCount() * 2;
          }
        }
        """;

    try (var compiler =
        new ModuleSourceCompiler(
            LombokFixtures.moduleConfig(td, sourceRoot, null), new CompilationAdmission(1))) {
      assertThat(errorMessages(compiler.compile(uri, source, CompileMode.OPEN))).isEmpty();
      assertThat(
              compiler
                  .compileBatch(List.of(new TransientSource(uri, source)), () -> {})
                  .writtenBinaryNames())
          .containsExactly("com.example.Counter");
    }
  }

  @Test
  void compile_openMode_fileUnderGeneratedSourcesRoot_compilesInsteadOfThrowing() throws Exception {
    final Path sourceRoot = td.resolve("src/main/java");
    final var config =
        TestCompiler.moduleConfig(
            td.resolve(".lathe/module"),
            td.resolve("target/classes"),
            sourceRoot,
            td.resolve("target/generated-sources/annotations"));
    // An opened generated file lives under the .lathe mirror, not Maven's target/ copy.
    final Path genFile = config.generatedSourcesDir().resolve("gen/GenBuilder.java");
    Files.createDirectories(genFile.getParent());

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      final var result =
          compiler.compile(
              genFile.toUri().toString(),
              "package gen; public class GenBuilder {}",
              CompileMode.OPEN);

      assertThat(result.diagnostics()).isEmpty();
    }
  }

  @Test
  void analyzeBatch_multipleFiles_mapsEachAnalysisToItsUri() throws Exception {
    final Path sourceRoot = td.resolve("src/main/java");
    final Path fileA = sourceRoot.resolve("A.java");
    final Path fileB = sourceRoot.resolve("B.java");
    Files.createDirectories(sourceRoot);

    final var config =
        TestCompiler.moduleConfig(td.resolve(".lathe"), td.resolve("target/classes"), sourceRoot);

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      final List<TransientAnalysis> analyses =
          compiler.analyzeBatch(
              List.of(
                  new TransientSource(fileA.toUri().toString(), "class A { String a; }"),
                  new TransientSource(fileB.toUri().toString(), "class B { String b; }")),
              () -> {});

      assertThat(analyses)
          .extracting(TransientAnalysis::uri)
          .containsExactlyInAnyOrder(fileA.toUri().toString(), fileB.toUri().toString());
      for (final var analysis : analyses) {
        final var expected = analysis.uri().endsWith("A.java") ? "A" : "B";
        assertThat(declaredTypeName(analysis)).isEqualTo(expected);
      }
    }
  }

  @Test
  void analyzeBatch_fileWithSyntaxError_stillReturnsValidFile() throws Exception {
    final Path sourceRoot = td.resolve("src/main/java");
    final Path broken = sourceRoot.resolve("Broken.java");
    final Path valid = sourceRoot.resolve("Valid.java");
    Files.createDirectories(sourceRoot);

    final var config =
        TestCompiler.moduleConfig(td.resolve(".lathe"), td.resolve("target/classes"), sourceRoot);

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      final List<TransientAnalysis> analyses =
          compiler.analyzeBatch(
              List.of(
                  new TransientSource(broken.toUri().toString(), "class Broken { void m( { } }"),
                  new TransientSource(valid.toUri().toString(), "class Valid { String v; }")),
              () -> {});

      final var validAnalysis =
          analyses.stream()
              .filter(a -> a.uri().equals(valid.toUri().toString()))
              .findFirst()
              .orElseThrow();
      assertThat(validAnalysis.analysis().tree()).isNotNull();
      assertThat(declaredTypeName(validAnalysis)).isEqualTo("Valid");
    }
  }

  @Test
  void analyzeOpenBatch_eachSourceOwnResultInOrder_withTokens_syntaxErrorStaysLocal_parseFlagged()
      throws Exception {
    final Path sourceRoot = td.resolve("src/main/java");
    Files.createDirectories(sourceRoot);
    final var config =
        TestCompiler.moduleConfig(td.resolve(".lathe"), td.resolve("target/classes"), sourceRoot);
    final List<TransientSource> sources =
        List.of(
            new TransientSource(
                sourceRoot.resolve("Broken.java").toUri().toString(),
                "class Broken { void m( { } }"),
            new TransientSource(
                sourceRoot.resolve("Valid.java").toUri().toString(), "class Valid { String v; }"),
            // Resolves Valid from the batch, as an open sibling, without any compiled class.
            new TransientSource(
                sourceRoot.resolve("User.java").toUri().toString(), "class User { Valid v; }"),
            // Parses, but does not attribute: an error that is not a parse error.
            new TransientSource(
                sourceRoot.resolve("Typo.java").toUri().toString(), "class Typo { Missing m; }"));

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      final List<CompilerResult> results = compiler.analyzeOpenBatch(sources, () -> {});

      assertThat(results).hasSize(4);
      assertThat(hasError(results.get(0))).isTrue();
      for (final CompilerResult result : results.subList(1, 3)) {
        assertThat(hasError(result)).isFalse();
        assertThat(result.fileAnalysis().tree()).isNotNull();
        assertThat(result.fileAnalysis().semanticTokens()).isNotEmpty();
      }

      assertThat(results)
          .as("parsed cleanly: only the file whose parse failed is flagged, in the batch")
          .extracting(CompilerResult::parsedCleanly)
          .containsExactly(false, true, true, true);
      assertThat(
              List.of(sources.get(0), sources.get(3)).stream()
                  .map(source -> compiler.compile(source.uri(), source.content(), CompileMode.OPEN))
                  .map(CompilerResult::parsedCleanly)
                  .toList())
          .as("and in a single-file analysis")
          .containsExactly(false, true);
    }
  }

  private static String declaredTypeName(final TransientAnalysis analysis) {
    final var declared = (ClassTree) analysis.analysis().tree().getTypeDecls().get(0);
    return declared.getSimpleName().toString();
  }

  @Test
  void compileBatch_sealedRootAndNewPermittedSubtype_resolveAgainstEachOther() throws Exception {
    final Path sourceRoot = td.resolve("src/main/java");
    final Path shape = sourceRoot.resolve("shapes/Shape.java");
    final Path circle = sourceRoot.resolve("shapes/Circle.java");
    final Path square = sourceRoot.resolve("shapes/Square.java");
    Files.createDirectories(shape.getParent());

    // A consistent, already-mirrored baseline: Shape permits Circle only.
    Files.writeString(shape, "package shapes; sealed interface Shape permits Circle {}");
    Files.writeString(circle, "package shapes; final class Circle implements Shape {}");
    final var config =
        TestCompiler.moduleConfig(td.resolve(".lathe"), td.resolve("target/classes"), sourceRoot);
    TestJavac.compileToDir(config.latheClassesDir(), shape, circle);

    // The edit: Shape now permits a brand-new Square absent from the mirror.
    final String editedShape = "package shapes; sealed interface Shape permits Circle, Square {}";
    final String newSquare = "package shapes; final class Square implements Shape {}";

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      // Neither file compiles on its own -- each needs the other's fresh bytecode (the deadlock).
      assertThat(
              compiler
                  .compile(shape.toUri().toString(), editedShape, CompileMode.FULL)
                  .diagnostics())
          .anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR);
      assertThat(
              compiler
                  .compile(square.toUri().toString(), newSquare, CompileMode.FULL)
                  .diagnostics())
          .anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR);

      // Batched into one task, they resolve against one another and both .class files are written.
      final var result =
          compiler.compileBatch(
              List.of(
                  new TransientSource(shape.toUri().toString(), editedShape),
                  new TransientSource(square.toUri().toString(), newSquare)),
              () -> {});

      assertThat(result.failedUris()).isEmpty();
      assertThat(result.writtenBinaryNames()).contains("shapes.Shape", "shapes.Square");
      assertThat(config.latheClassesDir().resolve("shapes/Shape.class")).exists();
      assertThat(config.latheClassesDir().resolve("shapes/Square.class")).exists();
    }
  }

  @Test
  void compileBatch_oneBrokenSource_reportsOnlyItAsFailed_andWritesNothing() throws Exception {
    final Path sourceRoot = td.resolve("src/main/java");
    Files.createDirectories(sourceRoot);
    final var config =
        TestCompiler.moduleConfig(td.resolve(".lathe"), td.resolve("target/classes"), sourceRoot);
    final String brokenUri = sourceRoot.resolve("Broken.java").toUri().toString();

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      final BatchWrite result =
          compiler.compileBatch(
              List.of(
                  new TransientSource(brokenUri, "class Broken { int b() { return missing(); } }"),
                  new TransientSource(
                      sourceRoot.resolve("Good.java").toUri().toString(), "class Good {}")),
              () -> {});

      // javac writes no class when any source fails, which is why the session retries without it.
      assertThat(result.failedUris()).containsExactly(brokenUri);
      assertThat(result.writtenBinaryNames()).isEmpty();
    }
  }

  // A module that ships a processor has it in its own class mirror, which is on its processor path.
  // With <proc>none</proc> the build never runs it; without, it runs, and its error (no source,
  // like -Werror's "warnings found") fails every source in the write.
  @Test
  void compileBatch_ownProcessorInClassMirror_runsOnlyWithoutProcNone() throws Exception {
    final Path sourceRoot = td.resolve("src/main/java");
    Files.createDirectories(sourceRoot);
    final var config =
        TestCompiler.moduleConfig(td.resolve(".lathe"), td.resolve("target/classes"), sourceRoot);
    final Path processor = td.resolve("proc/OwnProcessor.java");
    Files.createDirectories(processor.getParent());
    Files.writeString(
        processor,
        """
        import java.util.Set;
        import javax.annotation.processing.*;
        import javax.lang.model.SourceVersion;
        import javax.lang.model.element.TypeElement;
        import javax.tools.Diagnostic;

        @SupportedAnnotationTypes("*")
        public class OwnProcessor extends AbstractProcessor {
          @Override
          public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
            if (!round.processingOver()) {
              processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "own processor ran");
            }
            return false;
          }

          @Override
          public SourceVersion getSupportedSourceVersion() {
            return SourceVersion.latestSupported();
          }
        }
        """);
    TestJavac.compileToDir(config.latheClassesDir(), processor);
    final Path services =
        config.latheClassesDir().resolve("META-INF/services/javax.annotation.processing.Processor");
    Files.createDirectories(services.getParent());
    Files.writeString(services, "OwnProcessor\n");
    final List<TransientSource> sources =
        List.of(
            new TransientSource(sourceRoot.resolve("A.java").toUri().toString(), "class A {}"),
            new TransientSource(sourceRoot.resolve("B.java").toUri().toString(), "class B {}"));

    try (var compiler =
        new ModuleSourceCompiler(
            withOptions(
                config,
                config.release(),
                LatheFlags.PROC_NONE,
                config.encoding(),
                config.compilerArgs()),
            new CompilationAdmission(1))) {
      final BatchWrite write = compiler.compileBatch(sources, () -> {});

      assertThat(write.failedUris()).isEmpty();
      assertThat(write.writtenBinaryNames()).containsExactlyInAnyOrder("A", "B");
    }

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      final BatchWrite write = compiler.compileBatch(sources, () -> {});

      assertThat(write.failedUris())
          .containsExactlyInAnyOrderElementsOf(sources.stream().map(TransientSource::uri).toList());
      assertThat(write.diagnosticsByUri().values())
          .allSatisfy(
              diagnostics ->
                  assertThat(diagnostics)
                      .anySatisfy(
                          diagnostic ->
                              assertThat(diagnostic.getMessage().getLeft())
                                  .contains("own processor ran")));
    }
  }

  private static ModuleSourceConfig withOptions(
      final ModuleSourceConfig config,
      final String release,
      final String proc,
      final String encoding,
      final List<String> compilerArgs) {
    return new ModuleSourceConfig(
        config.moduleDir(),
        config.sourceTree(),
        config.outputDir(),
        config.originalGenSourcesDir(),
        config.sourceRoots(),
        config.classpath(),
        config.modulepath(),
        config.processorPath(),
        release,
        encoding,
        config.parameters(),
        config.enablePreview(),
        proc,
        compilerArgs,
        config.analysisMode(),
        config.externalOutput(),
        null,
        config.reactorRewrite(),
        config.buildDir(),
        SourceFilter.NONE);
  }

  private static boolean hasError(final CompilerResult result) {
    return result.diagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR);
  }

  // MODULE_SYSTEM sets no class/module path: a type from the host JDK's java.base (AbstractList)
  // must still resolve, and declaring into java.util only compiles because --patch-module overlays
  // the source onto the base module.
  @Test
  void compile_moduleSystemMode_resolvesHostModuleTypesWithoutClasspath() throws Exception {
    final Path sourceRoot = td.resolve("src");
    final Path source = sourceRoot.resolve("java/util/LatheProbe.java");
    Files.createDirectories(source.getParent());
    final var config =
        TestCompiler.moduleSystemConfig(td.resolve(".lathe/java.base"), sourceRoot, "java.base");

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      final var result =
          compiler.compile(
              source.toUri().toString(),
              "package java.util; public abstract class LatheProbe extends AbstractList<Object> {}",
              CompileMode.OPEN);

      assertThat(result.diagnostics()).noneMatch(d -> d.getKind() == Diagnostic.Kind.ERROR);
    }
  }

  // An analysis with siblings resolves cross-file references in MODULE_SYSTEM: a producer absent
  // from the host java.base is seen only because the batch writes it into the --patch-module
  // overlay dir alongside the consumer.
  @Test
  void analyzeOpenBatch_moduleSystemMode_siblingResolvedViaPatchOverlay() throws Exception {
    final Path sourceRoot = td.resolve("src");
    final Path consumer = sourceRoot.resolve("java/util/LatheConsumer.java");
    final Path producer = sourceRoot.resolve("java/util/LatheProducer.java");
    Files.createDirectories(consumer.getParent());
    final String consumerSrc =
        "package java.util; public class LatheConsumer { int use() { return new LatheProducer().ping(); } }";
    final String producerSrc =
        "package java.util; public class LatheProducer { public int ping() { return 1; } }";
    final var config =
        TestCompiler.moduleSystemConfig(td.resolve(".lathe/java.base"), sourceRoot, "java.base");

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1))) {
      // The producer is in neither the host java.base nor the overlay, so the consumer alone fails.
      assertThat(
              compiler
                  .compile(consumer.toUri().toString(), consumerSrc, CompileMode.OPEN)
                  .diagnostics())
          .anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR);

      final List<TransientSource> sources =
          List.of(
              new TransientSource(consumer.toUri().toString(), consumerSrc),
              new TransientSource(producer.toUri().toString(), producerSrc));
      assertThat(compiler.analyzeOpenBatch(sources, () -> {}))
          .extracting(ModuleSourceCompilerTest::hasError)
          .containsExactly(false, false);
    }
  }

  // A test tree that declares the main module again (its own module-info.java) is compiled with the
  // main output patched in, as JUnit Pioneer's Gradle build does. The module is then the test
  // sources plus the patch alone, so the patch must keep the main classes, from their mirror, or
  // every main type the module-info or a test names is missing.
  @Test
  void compile_testTreeModuleInfoWithMainPatchedIn_resolvesMainTypesFromTheMirror()
      throws Exception {
    final Path mainSources = td.resolve("lib/src/main/java");
    final Path moduleInfo = mainSources.resolve("module-info.java");
    final Path service = mainSources.resolve("a/Svc.java");
    Files.createDirectories(service.getParent());
    Files.writeString(moduleInfo, "module m { exports a; }");
    Files.writeString(service, "package a; public interface Svc {}");
    TestJavac.compileToDir(td.resolve(".lathe/lib/classes"), moduleInfo, service);

    // Beside the main output, the build's value names a directory no tree outputs, whose class must
    // stay out as an OpenJDK module's source directories do, and an entry that is no path at all.
    final Path mainOutput = td.resolve("lib/target/classes");
    final Path strayDir = td.resolve("stray");
    final Path stray = td.resolve("stray-src/a/Stray.java");
    Files.createDirectories(stray.getParent());
    Files.writeString(stray, "package a; public interface Stray {}");
    TestJavac.compileToDir(strayDir, stray);
    final String patch =
        String.join(File.pathSeparator, mainOutput.toString(), strayDir.toString(), "bad\0entry");

    try (var compiler =
        new ModuleSourceCompiler(
            testTreePatching(patch, TestCompiler.targetRewrite(td, "lib")),
            new CompilationAdmission(1))) {
      assertThat(moduleInfoErrors(compiler, "uses a.Svc;")).isEmpty();
      assertThat(moduleInfoErrors(compiler, "uses a.Missing;"))
          .singleElement()
          .asString()
          .contains("cannot find symbol");
      assertThat(moduleInfoErrors(compiler, "uses a.Stray;"))
          .singleElement()
          .asString()
          .contains("cannot find symbol");
    }
  }

  // A jar holding classes javac's mirror lacks (Kotlin, Groovy) is patched in as a class path takes
  // it: the mirror, then the jar.
  @Test
  void compile_testTreeWithExtraClassesJarPatchedIn_resolvesTheMirrorAndTheJar() throws Exception {
    final Path mainSources = td.resolve("lib/src/main/java");
    final Path moduleInfo = mainSources.resolve("module-info.java");
    final Path service = mainSources.resolve("a/Svc.java");
    final Path other = td.resolve("kotlin-out/a/FromKotlin.java");
    Files.createDirectories(service.getParent());
    Files.createDirectories(other.getParent());
    Files.writeString(moduleInfo, "module m { exports a; }");
    Files.writeString(service, "package a; public interface Svc {}");
    Files.writeString(other, "package a; public interface FromKotlin {}");
    TestJavac.compileToDir(td.resolve(".lathe/lib/classes"), moduleInfo, service);
    final Path jar = td.resolve("lib/build/libs/lib.jar");
    Files.createDirectories(jar.getParent());
    TestJavac.compileToJar(jar, td.resolve("kotlin-classes"), List.of(), other);
    final ReactorRewrite rewrite =
        ReactorRewrite.of(
            td, List.of(new OutputData("lib/build/libs/lib.jar", "lib", "classes", null, true)));

    try (var compiler =
        new ModuleSourceCompiler(
            testTreePatching(jar.toString(), rewrite), new CompilationAdmission(1))) {
      assertThat(moduleInfoErrors(compiler, "uses a.Svc; uses a.FromKotlin;")).isEmpty();
    }
  }

  // A test tree with its own module-info.java, as JUnit Pioneer's: once the module-info is opened,
  // its text stays in the module's overlay, which every later compile of the tree reads. An error
  // saved there is reported in the module-info, and not again, misplaced, in each other file.
  @Test
  void compile_testTreeAfterItsModuleInfoWasOpened_reportsNoneOfTheModuleInfosErrors()
      throws Exception {
    final Path mainSources = td.resolve("lib/src/main/java");
    final Path mainInfo = mainSources.resolve("module-info.java");
    final Path service = mainSources.resolve("a/Svc.java");
    Files.createDirectories(service.getParent());
    Files.writeString(mainInfo, "module m { exports a; }");
    Files.writeString(service, "package a; public interface Svc {}");
    TestJavac.compileToDir(td.resolve(".lathe/lib/classes"), mainInfo, service);
    final Path mainOutput = td.resolve("lib/target/classes");
    final ModuleSourceConfig patching =
        testTreePatching(mainOutput.toString(), TestCompiler.targetRewrite(td, "lib"));
    final ModuleSourceConfig config =
        new ModuleSourceConfig(
            patching.moduleDir(),
            patching.sourceTree(),
            patching.outputDir(),
            patching.originalGenSourcesDir(),
            patching.sourceRoots(),
            List.of(),
            List.of(mainOutput),
            List.of(),
            patching.release(),
            patching.encoding(),
            false,
            false,
            LatheFlags.PROC_NONE,
            patching.compilerArgs(),
            null,
            false,
            null,
            patching.reactorRewrite(),
            null,
            SourceFilter.NONE);
    final Path testInfo = td.resolve("lib/src/test/java/module-info.java");
    final String testInfoText = "module m { exports a; uses a.NoSuchQaType; }";
    Files.writeString(testInfo, testInfoText);
    final Path test = td.resolve("lib/src/test/java/a/SvcTest.java");
    final String testText = "package a;\n\nclass SvcTest {\n  Svc svc;\n  int count = 1;\n}\n";
    Files.createDirectories(test.getParent());
    Files.writeString(test, testText);

    try (var compiler = new ModuleSourceCompiler(config, new CompilationAdmission(1));
        var session = new SourceAnalysisSession(compiler)) {
      assertThat(session.compile(testInfo.toUri().toString(), testInfoText, 1, CompileMode.OPEN))
          .singleElement()
          .satisfies(error -> assertThat(error.getMessage().getLeft()).contains("NoSuchQaType"));
      final String testUri = test.toUri().toString();
      assertThat(compiler.compile(testUri, testText, CompileMode.OPEN).diagnostics())
          .as("the compile reads the module-info and reports its error")
          .anyMatch(
              d -> d.getSource() != null && d.getSource().getName().endsWith("module-info.java"));

      assertThat(session.compile(testUri, testText, 1, CompileMode.OPEN)).isEmpty();
    }
  }

  // The test tree of module lib, declaring module m again, with the build's --patch-module value.
  private ModuleSourceConfig testTreePatching(final String patch, final ReactorRewrite rewrite)
      throws Exception {
    Files.createDirectories(td.resolve("lib/src/test/java"));
    final ModuleSourceConfig testTree = TestCompiler.testTreeConfig(td, "lib", "src/test/java");
    return new ModuleSourceConfig(
        testTree.moduleDir(),
        testTree.sourceTree(),
        testTree.outputDir(),
        testTree.originalGenSourcesDir(),
        testTree.sourceRoots(),
        List.of(),
        List.of(),
        List.of(),
        testTree.release(),
        testTree.encoding(),
        false,
        false,
        LatheFlags.PROC_NONE,
        List.of("--patch-module=m=%s".formatted(patch)),
        null,
        false,
        null,
        rewrite,
        null,
        SourceFilter.NONE);
  }

  private List<String> moduleInfoErrors(
      final ModuleSourceCompiler compiler, final String directives) {
    final String uri = td.resolve("lib/src/test/java/module-info.java").toUri().toString();
    return errorMessages(
        compiler.compile(
            uri, "module m { exports a; %s }".formatted(directives), CompileMode.OPEN));
  }

  @Test
  void complete_reactorOutputTypeInSameModule_suggestsIndexedType() throws Exception {
    final Path sourceRoot = td.resolve("module/src/main/java");
    final Path reactorSource = sourceRoot.resolve("example/ReactorOnlyType.java");
    Files.createDirectories(reactorSource.getParent());
    Files.writeString(reactorSource, "package example; public class ReactorOnlyType {}");

    final var config =
        TestCompiler.moduleConfig(
            td.resolve(".lathe/module"), td.resolve("module/target/classes"), sourceRoot);
    TestJavac.compileToDir(config.latheClassesDir(), reactorSource);
    final var typeIndex =
        WorkspaceTypeIndex.build(
            List.of(),
            TempSourceCompiler.reactorShards(
                ClassFileTypeScanner.scanDirectory(config.latheClassesDir())));

    final String content = "package example; class Test { ReactorOnlyT field; }";
    final String markedContent = "package example; class Test { ReactorOnlyT§ field; }";
    final int cursor = markedContent.indexOf('§');
    final Path sourceFile = sourceRoot.resolve("example/Test.java");

    try (final var ctx =
        new SourceAnalysisSession(new ModuleSourceCompiler(config, new CompilationAdmission(1)))) {
      ctx.compile(sourceFile.toUri().toString(), content, 1, CompileMode.OPEN);

      final var outcome =
          ctx.complete(
              sourceFile.toUri().toString(),
              content,
              1,
              Positions.offsetToPosition(content, cursor),
              null,
              typeIndex,
              List.of(),
              LearnedStaticImports.empty());

      assertThat(outcome.items()).extracting(CompletionItem::getLabel).contains("ReactorOnlyType");
    }
  }
}
