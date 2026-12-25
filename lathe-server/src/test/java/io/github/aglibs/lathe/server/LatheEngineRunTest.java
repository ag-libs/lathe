package io.github.aglibs.lathe.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.aglibs.lathe.analysis.RunTarget;
import io.github.aglibs.lathe.analysis.RunnableKind;
import io.github.aglibs.lathe.analysis.testing.TestJavac;
import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.server.LatheEngine.TestScope;
import io.github.aglibs.lathe.server.engine.LatheFailureTrace;
import io.github.aglibs.lathe.server.engine.LatheTestRun;
import io.github.aglibs.lathe.server.run.FailureCause;
import io.github.aglibs.lathe.server.run.LaunchOutcome;
import io.github.aglibs.lathe.server.run.StackFrame;
import io.github.aglibs.lathe.server.run.TestResult;
import io.github.aglibs.lathe.server.run.TranscriptLine;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.junit.jupiter.api.Test;

// run_test: picking what to run, why nothing ran, and the result an agent reads.
class LatheEngineRunTest extends LatheEngineTestBase {
  // The scan lists a nested class before its enclosing one; running the class runs the outermost,
  // which JUnit runs with its @Nested classes, and every top-level class of the file, not only the
  // first. A method name runs in every class declaring it, nested or top-level.
  @Test
  void selectTargets_nestedAndSecondTopLevelClass_runsEveryOutermostClassAndEveryMethodOfTheName() {
    final List<RunTarget> targets =
        List.of(
            target("demo.Outer$Inner#run()", RunnableKind.TEST_METHOD, "run"),
            target("demo.Outer$Inner", RunnableKind.TEST_CLASS, "Inner"),
            target("demo.Outer#run()", RunnableKind.TEST_METHOD, "run"),
            target("demo.Outer", RunnableKind.TEST_CLASS, "Outer"),
            target("demo.Second", RunnableKind.TEST_CLASS, "Second"),
            target("demo.Second#run()", RunnableKind.TEST_METHOD, "run"));
    final Path file = tmp.resolve("Outer.java");

    assertThat(LatheEngine.selectTargets(targets, TestScope.CLASS, null, file))
        .extracting(RunTarget::id)
        .containsExactly("demo.Outer", "demo.Second");
    assertThat(LatheEngine.selectTargets(targets, TestScope.METHOD, "run", file))
        .extracting(RunTarget::id)
        .containsExactly("demo.Outer$Inner#run()", "demo.Outer#run()", "demo.Second#run()");
    assertThatThrownBy(() -> LatheEngine.selectTargets(targets, TestScope.METHOD, "missing", file))
        .hasMessage("no test method 'missing' in Outer.java");
  }

  // A file with no test says why: its module is outside the build, or it is the class under test,
  // and then its test class is named; one that does not compile is not run on its old classes.
  @Test
  void runTest_fileWithNoTestOrNotCompiling_saysWhy() throws Exception {
    final List<Path> sources =
        TestCompiler.writeMirroredModule(
            tmp,
            "module",
            Map.of(
                "com/example/Shop.java", "package com.example; class Shop {}",
                "com/example/ShopTest.java", "package com.example; class ShopTest {}",
                "com/example/Lone.java", "package com.example; class Lone {}"),
            List.of(),
            1_000L);
    final Path outsideTheBuild =
        TestCompiler.writeAt(
            tmp.resolve("newmodule/src/main/java/com/example/Fresh.java"),
            "package com.example; class Fresh {}",
            1_000L);
    engine = new LatheEngine(tmp);

    assertThatThrownBy(
            () -> engine.runTest(sourceNamed(sources, "Shop"), TestScope.CLASS, null).value())
        .as("a location's path, written with / on every OS")
        .hasMessage(
            "no test in Shop.java; its test class may be module/src/main/java/com/example/ShopTest.java");
    assertThatThrownBy(
            () -> engine.runTest(sourceNamed(sources, "Lone"), TestScope.CLASS, null).value())
        .hasMessage("no test in Lone.java");
    assertThatThrownBy(() -> engine.runTest(outsideTheBuild, TestScope.CLASS, null).value())
        .hasMessageContaining("is outside the modules the last build compiled");

    Files.writeString(
        sourceNamed(sources, "Lone"), "package com.example; class Lone { Missing m; }");
    assertThatThrownBy(
            () -> engine.runTest(sourceNamed(sources, "Shop"), TestScope.CLASS, null).value())
        .as("another file of its module does not compile")
        .hasMessageStartingWith("Shop.java was not run: code it runs does not compile: ")
        .hasMessageContaining("Lone.java")
        .hasMessageContaining("cannot find symbol");
  }

  // Each module answers for itself: one that cannot run says why, and the others still get their
  // turn. A module is named as an agent may write it, once.
  @Test
  void runModules_moduleThatCannotRun_saysWhyAndUnknownNameRunsNothing() throws Exception {
    TestCompiler.writeMirroredModule(
        tmp,
        "module",
        Map.of("com/example/Shop.java", "package com.example; class Shop {}"),
        List.of(),
        1_000L);
    engine = new LatheEngine(tmp);

    assertThat(
            engine
                .runModules(List.of("module/", tmp.resolve("module").toString(), "./module"))
                .value())
        .singleElement()
        .satisfies(
            run -> {
              assertThat(run.module()).isEqualTo("module");
              assertThat(run.run().launched()).isFalse();
              assertThat(run.run().blockedReasons()).isNotEmpty();
            });
    assertThatThrownBy(() -> engine.runModules(List.of("module", "elsewhere")))
        .hasMessageStartingWith("no module elsewhere: ");
  }

  // A class the test uses deleted, the test unchanged: no build compile failed, but the test no
  // longer compiles, so it is not run on the old classes, where it would only fail at runtime.
  @Test
  void runTest_classItUsesDeleted_notRunNamingItsError() throws Exception {
    final List<Path> sources =
        TestCompiler.writeMirroredModule(
            tmp,
            "module",
            Map.of(
                "com/example/Edge.java", "package com.example; class Edge {}",
                "com/example/EdgeTest.java", "package com.example;\nclass EdgeTest { Edge e; }\n"),
            List.of(),
            1_000L);
    engine = new LatheEngine(tmp);
    final Path test = sourceNamed(sources, "EdgeTest");
    assertThatThrownBy(() -> engine.runTest(test, TestScope.CLASS, null).value())
        .as("compiling, it is looked at for tests")
        .hasMessage("no test in EdgeTest.java");

    Files.delete(sourceNamed(sources, "Edge"));

    assertThatThrownBy(() -> engine.runTest(test, TestScope.CLASS, null).value())
        .hasMessageStartingWith(
            "EdgeTest.java was not run: code it runs does not compile: "
                + "module/src/main/java/com/example/EdgeTest.java:2: ")
        .hasMessageContaining("cannot find symbol");
  }

  // A class the test uses changed so it still compiles but the unchanged test does not: refused
  // too, by the test's own error.
  @Test
  void runTest_classItUsesChangedUnderIt_notRunNamingItsError() throws Exception {
    final List<Path> sources =
        TestCompiler.writeMirroredModule(
            tmp,
            "module",
            Map.of(
                "com/example/Edge.java",
                    "package com.example; class Edge { int weight() { return 1; } }",
                "com/example/EdgeTest.java",
                    "package com.example;\nclass EdgeTest { int w = new Edge().weight(); }\n"),
            List.of(),
            1_000L);
    engine = new LatheEngine(tmp);
    final Path test = sourceNamed(sources, "EdgeTest");

    writeNewer(
        sourceNamed(sources, "Edge"),
        "package com.example; class Edge { int cost() { return 1; } }");

    assertThatThrownBy(() -> engine.runTest(test, TestScope.CLASS, null).value())
        .hasMessageStartingWith(
            "EdgeTest.java was not run: code it runs does not compile: "
                + "module/src/main/java/com/example/EdgeTest.java:2: ")
        .hasMessageContaining("cannot find symbol");
  }

  // A change in a module the run depends on still blocks the run where the run's own code reaches
  // it only through a chain of calls (its compiled class names the type, its source does not), now
  // that the check reads the classes of the run's modules alone; another module the change breaks,
  // which the run never loads, is not the run's error.
  @Test
  void runTest_changeInAModuleItDependsOn_blockedByItsOwnChainedCaller() throws Exception {
    final var api = new LinkedHashMap<String, String>();
    api.put(
        "com/example/api/Span.java",
        "package com.example.api;\npublic class Span {\n  public int seconds() { return 1; }\n}\n");
    api.put(
        "com/example/api/Holder.java",
        "package com.example.api;\npublic class Holder {\n  public Span span() { return new Span(); }\n}\n");
    final Path span = TestCompiler.writeMirroredModule(tmp, "api", api, List.of(), 1_000L).get(0);
    final String chained = "  int u(com.example.api.Holder h) { return h.span().seconds(); }\n}\n";
    final Path use =
        TestCompiler.writeMirroredModule(
                tmp,
                "user",
                Map.of(
                    "com/example/user/Use.java",
                    "package com.example.user;\nclass Use {\n" + chained),
                List.of("api"),
                1_000L)
            .get(0);
    TestCompiler.writeMirroredModule(
        tmp,
        "bystander",
        Map.of("com/example/by/By.java", "package com.example.by;\nclass By {\n" + chained),
        List.of("api"),
        1_000L);
    engine = new LatheEngine(tmp);
    writeNewer(
        span,
        "package com.example.api;\npublic class Span {\n  public int secs() { return 1; }\n}\n");

    assertThatThrownBy(() -> engine.runTest(use, TestScope.CLASS, null).value())
        .hasMessageStartingWith(
            "Use.java was not run: code it runs does not compile: "
                + "user/src/main/java/com/example/user/Use.java:3: ")
        .hasMessageContaining("cannot find symbol");
  }

  // Unchanged callers still compile, but their old classes call the old signature or hold the old
  // constant: they are compiled again before a run, in the module and in one it depends on, those
  // that reach the change through a subtype or a constant of their own too.
  @Test
  void runTest_signatureAndConstantChanged_unchangedCallersRunAgainstThem() throws Exception {
    final CallersFixture callers = callersFixture();
    engine = new LatheEngine(tmp);
    TestCompiler.writeAt(callers.api(), API_WIDENED, 10_000L);

    runUse(callers);

    assertThat(use()).isEqualTo("new near, new far, new sub, 20, 21");
  }

  // Put back while no server ran: the callers were compiled against the edit, so they follow it
  // back. A run with nothing changed since the last one compiles nothing.
  @Test
  void runTest_changePutBackAfterARestart_callersFollow() throws Exception {
    final CallersFixture callers = callersFixture();
    engine = new LatheEngine(tmp);
    TestCompiler.writeAt(callers.api(), API_WIDENED, 10_000L);
    runUse(callers);
    final Path useClass = tmp.resolve(".lathe/user/classes/com/example/user/Use.class");
    final FileTime written = Files.getLastModifiedTime(useClass);
    runUse(callers);
    assertThat(Files.getLastModifiedTime(useClass)).as("nothing changed").isEqualTo(written);
    engine.close();

    TestCompiler.writeAt(callers.api(), API_AS_BUILT, 20_000L);
    engine = new LatheEngine(tmp);
    runUse(callers);

    assertThat(use()).isEqualTo("old near, old far, old sub, 10, 11");
  }

  // The constant's own module run first, which leaves the other module's callers for its own run.
  @Test
  void runTest_moduleOfTheConstantRunFirst_laterModuleStillFollows() throws Exception {
    final CallersFixture callers = callersFixture();
    engine = new LatheEngine(tmp);
    TestCompiler.writeAt(callers.api(), API_WIDENED, 10_000L);
    engine.runTest(callers.nearTest(), TestScope.CLASS, null);

    runUse(callers);

    assertThat(use()).isEqualTo("new near, new far, new sub, 20, 21");
  }

  // Next's field stops being a constant, so its callers must read it from then on.
  @Test
  void runTest_constantBecomesARunTimeValue_itsCallersReadIt() throws Exception {
    final CallersFixture callers = callersFixture();
    engine = new LatheEngine(tmp);
    TestCompiler.writeAt(
        callers.api(),
        API_AS_BUILT.replace("LIMIT = 10", "LIMIT = Integer.getInteger(\"none\", 20)"),
        10_000L);

    runUse(callers);

    assertThat(use()).endsWith(", 20, 21");
  }

  // Use fails its rebuild when Next already holds the new constant: each run is refused while the
  // cause lasts, no longer, and then still finds that Next's callers have the old constant.
  @Test
  void runTest_callerFailsHalfway_refusedThenItsConstantFollowed() throws Exception {
    final CallersFixture callers = callersFixture();
    final Path ban = Files.createFile(tmp.resolve("ban"));
    TestCompiler.writeModuleParams(
        tmp,
        "user",
        List.of(tmp.resolve("user/src/main/java")),
        null,
        List.of(tmp.resolve("api/target/classes")),
        List.of(banProcessor()),
        List.of("-processor", "proc.BanProcessor", "-Aban=%s".formatted(ban)));
    engine = new LatheEngine(tmp);
    TestCompiler.writeAt(callers.api(), API_WIDENED, 10_000L);

    for (int run = 0; run < 3; run++) {
      assertThat(whyNotRun(callers)).endsWith("Use.java:3: banned");
    }

    Files.delete(ban);

    assertThat(whyNotRun(callers)).startsWith("no lathe-test-runner jar recorded");
    assertThat(use()).isEqualTo("new near, new far, new sub, 20, 21");
  }

  // A failure known before the run refuses it; one its own rebuild finds blocks the launch.
  private String whyNotRun(final CallersFixture callers) {
    try {
      return String.join(
          "; ", engine.runTest(callers.use(), TestScope.CLASS, null).value().blockedReasons());
    } catch (final IllegalStateException e) {
      return e.getMessage();
    }
  }

  // Refuses Use while the file named by -Aban exists. Analysis runs no processors: only a write
  // fails.
  private Path banProcessor() throws IOException {
    final Path source =
        TestCompiler.writeAt(
            tmp.resolve("processor-src/proc/BanProcessor.java"),
            """
            package proc;
            import java.nio.file.*;
            import java.util.Set;
            import javax.annotation.processing.*;
            import javax.lang.model.SourceVersion;
            import javax.lang.model.element.TypeElement;
            import javax.tools.Diagnostic;
            @SupportedAnnotationTypes("*")
            @SupportedOptions("ban")
            public class BanProcessor extends AbstractProcessor {
              @Override public SourceVersion getSupportedSourceVersion() {
                return SourceVersion.latestSupported();
              }
              @Override public boolean process(Set<? extends TypeElement> types, RoundEnvironment round) {
                boolean banned = Files.exists(Path.of(processingEnv.getOptions().get("ban")));
                round.getRootElements().stream()
                    .filter(root -> banned && root.getSimpleName().contentEquals("Use"))
                    .forEach(root -> processingEnv.getMessager()
                        .printMessage(Diagnostic.Kind.ERROR, "banned", root));
                return false;
              }
            }
            """,
            1_000L);
    final Path processors = tmp.resolve("processors");
    TestJavac.compileToDir(processors, source);
    return processors;
  }

  // A module only the tests of a dependency use is no part of the run; one a dependency's own code
  // uses is, though the module's class path does not name it (Gradle's implementation).
  @Test
  void runTest_brokenModule_refusesOnlyWhereItsCodeRuns() throws Exception {
    final Path broken =
        TestCompiler.writeMirroredModule(
                tmp,
                "utils",
                Map.of("u/Util.java", "package u; public class Util {}"),
                List.of(),
                1_000L)
            .get(0);
    TestCompiler.writeMirroredModule(
        tmp, "core", Map.of("c/Core.java", "package c; public class Core {}"), List.of(), 1_000L);
    final Path coreTests = Files.createDirectories(tmp.resolve("core/src/test/java"));
    final Path utils = tmp.resolve("utils/target/classes");
    TestCompiler.writeTestPathParams(tmp, "core", coreTests, List.of(utils), List.of());
    final var app = new LinkedHashMap<String, String>();
    app.put("a/App.java", "package a; class App { @org.junit.jupiter.api.Test void test() {} }");
    app.put(
        "org/junit/jupiter/api/Test.java",
        "package org.junit.jupiter.api; public @interface Test {}");
    final Path appTest =
        TestCompiler.writeMirroredModule(tmp, "app", app, List.of("core"), 1_000L).get(0);
    engine = new LatheEngine(tmp);
    TestCompiler.writeAt(broken, "package u; public class Util { int x = ; }", 10_000L);

    assertThat(engine.runTest(appTest, TestScope.CLASS, null).value().launched()).isFalse();

    engine.close();
    TestCompiler.writeModuleParams(
        tmp, "core", tmp.resolve("core/src/main/java"), null, List.of(utils));
    engine = new LatheEngine(tmp);
    assertThatThrownBy(() -> engine.runTest(appTest, TestScope.CLASS, null))
        .hasMessageContaining("does not compile");
  }

  private static final String API_AS_BUILT =
      """
      package com.example.api;
      public class Api {
        public static final int LIMIT = 10;
        public static String greet(String name) { return "old " + name; }
      }
      """;
  private static final String API_WIDENED =
      """
      package com.example.api;
      public class Api {
        public static final int LIMIT = 20;
        public static String greet(CharSequence name) { return "new " + name; }
      }
      """;

  private CallersFixture callersFixture() throws IOException {
    final var api = new LinkedHashMap<String, String>();
    api.put("com/example/api/Api.java", API_AS_BUILT);
    api.put(
        "com/example/api/Near.java",
        "package com.example.api; public class Near { public static String hello() { return Api.greet(\"near\"); } }");
    api.put("com/example/api/Sub.java", "package com.example.api; public class Sub extends Api {}");
    api.put(
        "com/example/api/Next.java",
        "package com.example.api; public class Next { public static final int VALUE = Api.LIMIT + 1; }");
    // A test, so that a run gets as far as launching.
    api.put(
        "org/junit/jupiter/api/Test.java",
        "package org.junit.jupiter.api; public @interface Test {}");
    api.put(
        "com/example/api/NearTest.java",
        "package com.example.api; class NearTest { @org.junit.jupiter.api.Test void test() {} }");
    final List<Path> sources = TestCompiler.writeMirroredModule(tmp, "api", api, List.of(), 1_000L);
    final var user = new LinkedHashMap<String, String>();
    user.put(
        "com/example/user/Use.java",
        """
        package com.example.user;
        import com.example.api.*;
        public class Use {
          @org.junit.jupiter.api.Test void test() {}
          public static String all() {
            return String.join(", ", Near.hello(), Api.greet("far"), ViaSub.hello(),
                "" + Api.LIMIT, "" + ViaNext.value());
          }
        }
        """);
    user.put(
        "com/example/user/ViaSub.java",
        "package com.example.user; class ViaSub { static String hello() { return com.example.api.Sub.greet(\"sub\"); } }");
    user.put(
        "com/example/user/ViaNext.java",
        "package com.example.user; class ViaNext { static int value() { return com.example.api.Next.VALUE; } }");
    final Path use =
        TestCompiler.writeMirroredModule(tmp, "user", user, List.of("api"), 1_000L).get(0);
    return new CallersFixture(sources.get(0), use, sourceNamed(sources, "NearTest"));
  }

  private record CallersFixture(Path api, Path use, Path nearTest) {}

  // The module has no captured launch, which is said only once its code is checked.
  private void runUse(final CallersFixture callers) {
    assertThat(engine.runTest(callers.use(), TestScope.CLASS, null).value().launched()).isFalse();
  }

  private String use() throws Exception {
    final URL[] classes = {
      tmp.resolve(".lathe/api/classes").toUri().toURL(),
      tmp.resolve(".lathe/user/classes").toUri().toURL()
    };
    try (final var loader = new URLClassLoader(classes)) {
      return (String) loader.loadClass("com.example.user.Use").getMethod("all").invoke(null);
    }
  }

  // Lathe's error for a package that is not its directory is not javac's: the build compiles and
  // runs such a test, so run_test does not refuse it.
  @Test
  void runTest_packageNotItsDirectory_notRefused() throws Exception {
    final List<Path> sources =
        TestCompiler.writeMirroredModule(
            tmp,
            "module",
            Map.of("com/example/MisplacedTest.java", "package com.other; class MisplacedTest {}"),
            List.of(),
            1_000L);
    engine = new LatheEngine(tmp);

    assertThatThrownBy(
            () ->
                engine
                    .runTest(sourceNamed(sources, "MisplacedTest"), TestScope.CLASS, null)
                    .value())
        .hasMessage("no test in MisplacedTest.java");
  }

  private static Path sourceNamed(final List<Path> sources, final String type) {
    return sources.stream()
        .filter(source -> FileUtil.javaTypeName(source).equals(type))
        .findFirst()
        .orElseThrow();
  }

  private static RunTarget target(final String id, final RunnableKind kind, final String label) {
    final var start = new Position(0, 0);
    return new RunTarget(id, "", kind, label, "app", "file:///Outer.java", new Range(start, start));
  }

  // The project's frames, not a library's, nor the test's own line again or what called the test; a
  // plain assertion has none left.
  @Test
  void latheTestRun_failureThrownBelowTheTest_keepsTheProjectsFramesAndTheCauses() {
    final var test = new StackFrame("com.example.FooTest", "fails", "FooTest.java", 42);
    final var client = new StackFrame("com.example.Client", "send", "Client.java", 9);
    final var extension = new StackFrame("com.example.Extension", "call", "Extension.java", 3);
    final var library = new StackFrame("org.lib.Pipe", "write", "Pipe.java", 5);
    final var cause =
        new FailureCause("caused by", "java.io.IOException: closed", List.of(library, client));

    final LatheTestRun run =
        LatheTestRun.from(
            LaunchOutcome.completed(
                1,
                List.of(),
                List.of(
                    failure(List.of(library, client, test, extension), List.of(cause)),
                    failure(List.of(test, extension), List.of()))),
            List.of("com.example.FooTest"),
            frame ->
                frame.className().startsWith("com.example.")
                    ? Optional.of("app/%s".formatted(frame.fileName()))
                    : Optional.empty());

    final var sent = new LatheFailureTrace.Frame("app/Client.java", 9, "send");
    assertThat(run.failures().get(0).frames()).containsExactly(sent);
    assertThat(run.failures().get(0).causes())
        .containsExactly(
            new LatheFailureTrace("caused by", "java.io.IOException: closed", List.of(sent)));
    assertThat(run.failures().get(1).frames()).isEmpty();
    assertThat(run.failures().get(1).causes()).isEmpty();
  }

  private static TestResult failure(
      final List<StackFrame> stackTrace, final List<FailureCause> causes) {
    return new TestResult(
        "com.example.FooTest",
        "fails",
        "",
        "failed",
        "boom",
        42,
        -1,
        "",
        null,
        null,
        stackTrace,
        causes,
        null);
  }

  @Test
  void latheTestRun_completedOutcome_mapsCountsAndFailureWithItsOutput() {
    final var outcome =
        LaunchOutcome.completed(
            0,
            List.of(
                new TranscriptLine(TranscriptLine.Stream.COMMAND, "java -cp ..."),
                new TranscriptLine(TranscriptLine.Stream.STDOUT, "ok", "passes-id"),
                new TranscriptLine(TranscriptLine.Stream.STDOUT, "edits: [a, b]", "fails-id"),
                new TranscriptLine(TranscriptLine.Stream.STDERR, "WARN retry", "fails-id"),
                new TranscriptLine(TranscriptLine.Stream.STDERR, "setup: no database")),
            List.of(
                new TestResult(
                    "com.example.FooTest",
                    "passes",
                    "",
                    "passed",
                    "",
                    -1,
                    -1,
                    "passes()",
                    null,
                    null,
                    List.of(),
                    List.of(),
                    null),
                new TestResult(
                    "com.example.FooTest",
                    "fails",
                    "",
                    "failed",
                    "java.lang.AssertionError: boom",
                    42,
                    -1,
                    "fails()",
                    null,
                    null,
                    List.of(),
                    List.of(),
                    "fails-id"),
                new TestResult(
                    "com.example.FooTest",
                    "skips",
                    "",
                    "skipped",
                    "",
                    -1,
                    -1,
                    "skips()",
                    null,
                    null,
                    List.of(),
                    List.of(),
                    null),
                // A class whose @BeforeAll broke: its own record, without a method.
                new TestResult(
                    "com.example.BrokenTest",
                    "",
                    "",
                    "failed",
                    "setup exploded",
                    9,
                    -1,
                    "BrokenTest",
                    null,
                    null,
                    List.of(),
                    List.of(),
                    null)));

    final LatheTestRun run =
        LatheTestRun.from(
            outcome.withNotes(List.of("dep/target/classes-jdk21 runs as the last build left it")),
            List.of("com.example.FooTest"),
            frame -> Optional.empty());

    assertThat(run.launched()).isTrue();
    assertThat(run.notes())
        .containsExactly("dep/target/classes-jdk21 runs as the last build left it");
    assertThat(run.ran()).containsExactly("com.example.FooTest");
    assertThat(run.total()).isEqualTo(4);
    assertThat(run.passed()).isEqualTo(1);
    assertThat(run.failed()).isEqualTo(2);
    assertThat(run.skipped()).isEqualTo(1);
    assertThat(run.failures())
        .anySatisfy(
            f -> {
              assertThat(f.test()).isEqualTo("com.example.FooTest#fails");
              assertThat(f.summary()).contains("boom");
              assertThat(f.line()).isEqualTo(42);
              assertThat(f.output()).containsExactly("edits: [a, b]", "WARN retry");
            })
        .anySatisfy(
            f -> {
              assertThat(f.test()).isEqualTo("com.example.BrokenTest");
              assertThat(f.output())
                  .as("printed outside any test")
                  .containsExactly("setup: no database");
            });
  }

  @Test
  void latheTestRun_blockedOrNothingRan_carriesTheReasonOrTheLastOutput() {
    final LatheTestRun run =
        LatheTestRun.from(
            LaunchOutcome.blocked(List.of("no runner jar")), List.of(), frame -> Optional.empty());

    assertThat(run.launched()).isFalse();
    assertThat(run.blockedReasons()).containsExactly("no runner jar");
    assertThat(run.total()).isZero();

    // The launch's own note, among the command lines the editor shows, reaches the agent as a note.
    final List<TranscriptLine> printed =
        Stream.concat(
                Stream.of(
                    new TranscriptLine(TranscriptLine.Stream.COMMAND, "java -cp a"),
                    new TranscriptLine(
                        TranscriptLine.Stream.COMMAND,
                        TranscriptLine.NOTE_PREFIX + "JAVA_TOOL_OPTIONS not applied")),
                IntStream.range(0, 45)
                    .mapToObj(
                        i ->
                            new TranscriptLine(
                                TranscriptLine.Stream.STDERR, "line %d".formatted(i))))
            .toList();
    final LatheTestRun nothing =
        LatheTestRun.from(
            LaunchOutcome.completed(1, printed, List.of()),
            List.of("a.FooTest"),
            frame -> Optional.empty());

    assertThat(nothing.total()).isZero();
    assertThat(nothing.exitCode()).isEqualTo(1);
    assertThat(nothing.output()).hasSize(40).startsWith("line 5").endsWith("line 44");
    assertThat(nothing.notes()).containsExactly("JAVA_TOOL_OPTIONS not applied");
  }

  // A JVM that failed before any test (classes too new for it) prints one long stack trace: its
  // last
  // lines are frames, so the exception and its cause, which say why, keep their first frame and
  // the rest go. Output within the limit stays whole.
  @Test
  void latheTestRun_nothingRanWithALongStackTrace_keepsTheExceptionAndItsCause() {
    final List<String> trace =
        Stream.of(
                Stream.of(
                    "Exception in thread \"main\" org.junit.platform.commons.JUnitException: load failed",
                    "\tat org.junit.Loader.load(Loader.java:10)"),
                IntStream.range(0, 40)
                    .mapToObj("\tat org.junit.Frame.call%d(Frame.java:1)"::formatted),
                Stream.of(
                    "Caused by: java.lang.UnsupportedClassVersionError: a/FooTest has been compiled by a more recent version",
                    "\tat java.lang.ClassLoader.defineClass1(Native Method)",
                    "\tat java.lang.ClassLoader.defineClass(ClassLoader.java:1)",
                    "\t... 41 more"))
            .flatMap(lines -> lines)
            .toList();

    final LatheTestRun run =
        LatheTestRun.from(
            LaunchOutcome.completed(1, stderr(trace), List.of()),
            List.of("a.FooTest"),
            frame -> Optional.empty());
    final LatheTestRun shortRun =
        LatheTestRun.from(
            LaunchOutcome.completed(1, stderr(trace.subList(0, 5)), List.of()),
            List.of("a.FooTest"),
            frame -> Optional.empty());

    assertThat(run.output())
        .containsExactly(
            "Exception in thread \"main\" org.junit.platform.commons.JUnitException: load failed",
            "\tat org.junit.Loader.load(Loader.java:10)",
            "Caused by: java.lang.UnsupportedClassVersionError: a/FooTest has been compiled by a more recent version",
            "\tat java.lang.ClassLoader.defineClass1(Native Method)");
    assertThat(shortRun.output()).isEqualTo(trace.subList(0, 5));
  }

  private static List<TranscriptLine> stderr(final List<String> lines) {
    return lines.stream()
        .map(line -> new TranscriptLine(TranscriptLine.Stream.STDERR, line))
        .toList();
  }
}
