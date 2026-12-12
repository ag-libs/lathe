package io.github.aglibs.lathe.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.github.aglibs.lathe.analysis.MissingImportsResult.MissingImport;
import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.Json;
import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.schema.FormatterSpec;
import io.github.aglibs.lathe.core.schema.WorkspaceStyleData;
import io.github.aglibs.lathe.server.engine.LatheFormat;
import io.github.aglibs.lathe.server.engine.LatheImports;
import io.github.aglibs.lathe.server.engine.LatheRename;
import io.github.aglibs.lathe.server.format.FormatterFixtures;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

// The file-editing tools: format_file and fix_imports.
class LatheEngineEditTest extends LatheEngineTestBase {
  @Test
  @EnabledForJreRange(minVersion = FormatterFixtures.GOOGLE_JAVA_FORMAT_MIN_JDK)
  void format_pinnedFormatter_rewritesTheChangedLinesOnce_thenAlreadyFormatted() throws Exception {
    pinGoogleJavaFormat();
    final Path source =
        TestCompiler.writeModuleSource(
            tmp,
            "com/example/Sample.java",
            "package com.example;\n\nclass Sample {\n  int n = 1;\n\n  int  twice( ) {return n*2;}\n}\n");
    engine = new LatheEngine(tmp);

    final Optional<LatheFormat> formatted = engine.format(source);

    assertThat(formatted)
        .hasValueSatisfying(
            format -> {
              assertThat(format.path()).isEqualTo(FileUtil.slashed(tmp.relativize(source)));
              assertThat(format.firstLine()).isEqualTo(5);
              assertThat(format.lastLine()).isEqualTo(7);
            });
    assertThat(Files.readString(source)).contains("  int twice() {\n    return n * 2;\n  }\n");
    assertThat(engine.format(source)).isEmpty();
  }

  @Test
  @EnabledForJreRange(minVersion = FormatterFixtures.GOOGLE_JAVA_FORMAT_MIN_JDK)
  void format_fileThatDoesNotParse_refusesWithTheReasonAndLeavesItAlone() throws Exception {
    pinGoogleJavaFormat();
    final String broken = "package com.example;\nclass Sample { int n = ; }\n";
    final Path source = TestCompiler.writeModuleSource(tmp, "com/example/Sample.java", broken);
    engine = new LatheEngine(tmp);

    assertThatThrownBy(() -> engine.format(source))
        .hasMessageStartingWith("Could not format Sample.java");
    assertThat(Files.readString(source)).isEqualTo(broken);
  }

  // A sync resolves a pinned formatter's jars; it cannot pin one the project does not have.
  @Test
  void format_noFormatter_namesTheStyleFile_unresolvedOne_namesTheSync() throws Exception {
    final Path source =
        TestCompiler.writeModuleSource(
            tmp, "com/example/Sample.java", "package com.example; class Sample {}");
    engine = new LatheEngine(tmp);

    assertThatThrownBy(() -> engine.format(source))
        .hasMessageStartingWith("No formatter for this workspace")
        .hasMessageContaining(LatheLayout.STYLE_SHARED_FILE)
        .hasMessageNotContaining(LatheLayout.SYNC_SCRIPT_COMMAND);

    // Declaring none turns formatting off: no sync would change that.
    engine.close();
    Files.writeString(
        tmp.resolve(LatheLayout.STYLE_SHARED_FILE), "{\"formatter\": {\"engine\": \"none\"}}");
    engine = new LatheEngine(tmp);

    assertThatThrownBy(() -> engine.format(source))
        .hasMessageStartingWith("Formatting is off for this workspace")
        .hasMessageNotContaining(LatheLayout.SYNC_SCRIPT_COMMAND);

    // A declared formatter that cannot run is not "none declared": say what is wrong with it.
    engine.close();
    Files.writeString(
        tmp.resolve(LatheLayout.STYLE_SHARED_FILE), "{\"formatter\": {\"engine\": \"goolge\"}}");
    engine = new LatheEngine(tmp);

    assertThatThrownBy(() -> engine.format(source))
        .hasMessageContaining("cannot run")
        .hasMessageContaining("goolge");

    engine.close();
    Files.writeString(
        tmp.resolve(LatheLayout.STYLE_SHARED_FILE), "{\"formatter\": {\"engine\": \"google\"}}");
    engine = new LatheEngine(tmp);

    assertThatThrownBy(() -> engine.format(source))
        .hasMessage(
            "The project's formatter is not resolved: run `%s` (its output says why when it cannot resolve it)."
                .formatted(LatheLayout.SYNC_SCRIPT_COMMAND));
  }

  @Test
  void fixImports_mixedNames_addsTheUnambiguousOnes_leavesTheRestToTheAgent() throws Exception {
    TestCompiler.writeModuleSource(
        tmp, "com/example/util/Helper.java", "package com.example.util; public class Helper {}");
    TestCompiler.writeModuleSource(
        tmp, "com/example/a/Widget.java", "package com.example.a; public class Widget {}");
    TestCompiler.writeModuleSource(
        tmp, "com/example/b/Widget.java", "package com.example.b; public class Widget {}");
    final Path source =
        TestCompiler.writeModuleSource(
            tmp,
            "com/example/app/App.java",
            "package com.example.app;\nclass App {\n  Helper h;\n  Widget w;\n  Fooo f;\n}\n");
    engine = new LatheEngine(tmp);

    final LatheImports imports = engine.fixImports(source);

    assertThat(imports.path()).isEqualTo(FileUtil.slashed(tmp.relativize(source)));
    assertThat(imports.added()).containsExactly("com.example.util.Helper");
    assertThat(imports.unresolved())
        .extracting(MissingImport::name, MissingImport::candidates)
        .containsExactlyInAnyOrder(
            tuple("Widget", List.of("com.example.a.Widget", "com.example.b.Widget")),
            tuple("Fooo", List.of()));
    assertThat(Files.readString(source))
        .startsWith("package com.example.app;\n\nimport com.example.util.Helper;\nclass App {");

    final LatheImports again = engine.fixImports(source);

    assertThat(again.added()).as("nothing left to add").isEmpty();
    assertThat(again.unresolved()).extracting(MissingImport::name).contains("Widget", "Fooo");
  }

  // A nested type is never imported: a top-level type of the same name stays the one candidate and
  // is added, and a name only a nested type matches is left to the agent with that type named.
  @Test
  void fixImports_nestedTypes_neverImportedButNamedForAQualifiedName() throws Exception {
    TestCompiler.writeModuleSource(
        tmp,
        "com/example/util/Registry.java",
        "package com.example.util; public class Registry {"
            + " public static class Slot {} public static class Mode {} }");
    TestCompiler.writeModuleSource(
        tmp, "com/example/util/Mode.java", "package com.example.util; public class Mode {}");
    final Path source =
        TestCompiler.writeModuleSource(
            tmp,
            "com/example/app/App.java",
            "package com.example.app;\nclass App {\n  Slot s;\n  Mode m;\n}\n");
    engine = new LatheEngine(tmp);

    final LatheImports imports = engine.fixImports(source);

    assertThat(imports.added()).containsExactly("com.example.util.Mode");
    assertThat(imports.unresolved())
        .containsExactly(
            new MissingImport("Slot", List.of(), List.of("com.example.util.Registry.Slot")));
  }

  // A name a missing supertype nests waits for that supertype's import, which makes it resolve, so
  // the other type of that name is never imported in its place.
  @Test
  void fixImports_supertypeNestsAName_importsTheSupertypeOnly() throws Exception {
    TestCompiler.writeModuleSource(
        tmp,
        "com/example/health/Check.java",
        "package com.example.health; public abstract class Check {"
            + " public static class Result {} protected abstract Result check(); }");
    TestCompiler.writeModuleSource(
        tmp, "com/example/xml/Result.java", "package com.example.xml; public class Result {}");
    final Path source =
        TestCompiler.writeModuleSource(
            tmp,
            "com/example/app/Probe.java",
            "package com.example.app;\nclass Probe extends Check {\n"
                + "  protected Result check() { return null; }\n}\n");
    engine = new LatheEngine(tmp);

    final LatheImports imports = engine.fixImports(source);

    assertThat(imports.added()).containsExactly("com.example.health.Check");
    assertThat(imports.unresolved()).isEmpty();
    assertThat(Files.readString(source)).doesNotContain("com.example.xml.Result");
  }

  // A use with type arguments takes only a type with as many parameters; a bare name takes any.
  @Test
  void fixImports_genericUse_onlyTheTypeTakingItsTypeArguments() throws Exception {
    TestCompiler.writeModuleSource(
        tmp, "com/example/a/Box.java", "package com.example.a; public class Box {}");
    TestCompiler.writeModuleSource(
        tmp, "com/example/b/Box.java", "package com.example.b; public class Box<T> {}");
    final Path generic =
        TestCompiler.writeModuleSource(
            tmp,
            "com/example/app/Generic.java",
            "package com.example.app;\nclass Generic {\n  Box<String> box;\n}\n");
    final Path bare =
        TestCompiler.writeModuleSource(
            tmp,
            "com/example/app/Bare.java",
            "package com.example.app;\nclass Bare {\n  Box box;\n}\n");
    engine = new LatheEngine(tmp);

    assertThat(engine.fixImports(generic).added()).containsExactly("com.example.b.Box");
    assertThat(engine.fixImports(bare).unresolved())
        .extracting(MissingImport::name, MissingImport::candidates)
        .containsExactly(tuple("Box", List.of("com.example.a.Box", "com.example.b.Box")));
  }

  // A call that another file of the same scope imports statically gets that static import, learned
  // from the workspace's own import lines with nothing configured.
  @Test
  void fixImports_memberImportedStaticallyElsewhere_addsTheStaticImport() throws Exception {
    TestCompiler.writeModuleSource(
        tmp,
        "com/example/Checked.java",
        "package com.example;\nimport static java.util.Objects.requireNonNull;\n"
            + "class Checked { Checked(Object o) { requireNonNull(o); } }\n");
    final Path source =
        TestCompiler.writeModuleSource(
            tmp,
            "com/example/Unchecked.java",
            "package com.example;\nclass Unchecked { Unchecked(Object o) { requireNonNull(o); } }\n");
    engine = new LatheEngine(tmp);

    final LatheImports imports = engine.fixImports(source);

    assertThat(imports.added()).containsExactly("static java.util.Objects.requireNonNull");
    assertThat(imports.unresolved()).isEmpty();
    assertThat(Files.readString(source))
        .startsWith(
            "package com.example;\n\nimport static java.util.Objects.requireNonNull;\n"
                + "class Unchecked {");
  }

  @Test
  void fixImports_nothingMissing_writesNothing() throws Exception {
    final String clean =
        "package com.example;\nimport java.util.List;\nclass Sample { List<String> s; }\n";
    final Path source = TestCompiler.writeModuleSource(tmp, "com/example/Sample.java", clean);
    engine = new LatheEngine(tmp);

    final LatheImports imports = engine.fixImports(source);

    assertThat(imports.added()).isEmpty();
    assertThat(imports.unresolved()).isEmpty();
    assertThat(Files.readString(source)).isEqualTo(clean);
  }

  @ParameterizedTest
  @ValueSource(strings = {"\n", "\r\n"})
  void fixImports_uniformLineEndings_preservesTheSeparator(final String separator)
      throws Exception {
    TestCompiler.writeModuleSource(
        tmp, "com/example/util/Helper.java", "package com.example.util; public class Helper {}");
    final Path source =
        TestCompiler.writeModuleSource(
            tmp,
            "com/example/app/App.java",
            "package com.example.app;\nclass App { Helper helper; }\n".replace("\n", separator));
    engine = new LatheEngine(tmp);

    assertThat(engine.fixImports(source).added()).containsExactly("com.example.util.Helper");
    final String updated = Files.readString(source, StandardCharsets.UTF_8);
    assertThat(updated).contains("import com.example.util.Helper;" + separator);
    assertThat(updated.replace(separator, "")).doesNotContain("\n", "\r");
    assertThat(engine.fixImports(source).added()).isEmpty();
    assertThat(Files.readString(source, StandardCharsets.UTF_8)).isEqualTo(updated);
  }

  @ParameterizedTest
  @ValueSource(strings = {"\n", "\r\n"})
  @EnabledForJreRange(minVersion = FormatterFixtures.GOOGLE_JAVA_FORMAT_MIN_JDK)
  void format_uniformLineEndings_preservesTheSeparator(final String separator) throws Exception {
    pinGoogleJavaFormat();
    final Path source =
        TestCompiler.writeModuleSource(
            tmp,
            "com/example/Sample.java",
            "package com.example;\nclass Sample { int twice(int n) {return n*2;} }\n"
                .replace("\n", separator));
    engine = new LatheEngine(tmp);

    assertThat(engine.format(source)).isPresent();
    final String updated = Files.readString(source, StandardCharsets.UTF_8);
    assertThat(updated).contains("return n * 2;" + separator);
    assertThat(updated.replace(separator, "")).doesNotContain("\n", "\r");
    assertThat(engine.format(source)).isEmpty();
  }

  // The style file lathe:sync writes for a project whose Spotless step pins google-java-format.
  // A longer name pushes the caller's line past the formatter's limit: the rename formats the
  // lines it changed, in every file it touched, and leaves the file's other lines as they were.
  @Test
  @EnabledForJreRange(minVersion = FormatterFixtures.GOOGLE_JAVA_FORMAT_MIN_JDK)
  void rename_pinnedFormatter_formatsOnlyTheRenamedLines() throws Exception {
    pinGoogleJavaFormat();
    final String source =
        """
        package com.example;

        class Sample {
          static int go(int first, int second) {
            return first + second;
          }

          int  untouched( ) {return 1;}
        }
        """;
    final Path sample = TestCompiler.writeModuleSource(tmp, "com/example/Sample.java", source);
    final Path caller =
        TestCompiler.writeModuleSource(
            tmp,
            "com/example/Caller.java",
            """
            package com.example;

            class Caller {
              int call(int alphaValue, int betaValue) {
                return Sample.go(alphaValue + alphaValue + alphaValue, betaValue + betaValue + 1);
              }
            }
            """);
    compileIntoMirror(sample, caller);
    engine = new LatheEngine(tmp);

    final LatheRename rename =
        renameAt(sample, source, "go(int", "computeTheSumOfTwoNumbersWithAVeryLongName");

    assertThat(rename.formatted()).containsExactly(FileUtil.slashed(tmp.relativize(caller)));
    assertThat(Files.readString(caller))
        .contains(
            """
                return Sample.computeTheSumOfTwoNumbersWithAVeryLongName(
                    alphaValue + alphaValue + alphaValue, betaValue + betaValue + 1);
            """);
    assertThat(Files.readString(sample)).contains("  int  untouched( ) {return 1;}");
  }

  // Without a formatter the rename leaves the lines as it wrote them.
  @Test
  void rename_noFormatter_formatsNothing() throws Exception {
    final String source = "package com.example; class Sample { int go() { return go(); } }";
    final Path sample = TestCompiler.writeModuleSource(tmp, "com/example/Sample.java", source);
    compileIntoMirror(sample);
    engine = new LatheEngine(tmp);

    assertThat(renameAt(sample, source, "go()", "run").formatted()).isEmpty();
    assertThat(Files.readString(sample)).contains("int run() { return run(); }");
  }

  private void pinGoogleJavaFormat() throws Exception {
    Json.write(
        new WorkspaceStyleData(
            new FormatterSpec(
                LatheFlags.FORMATTER_GOOGLE,
                List.of(),
                "",
                Map.of(),
                FormatterFixtures.googleJavaFormatClasspath()),
            null),
        tmp.resolve(LatheLayout.LATHE_DIR).resolve(LatheLayout.STYLE_FILE));
  }
}
