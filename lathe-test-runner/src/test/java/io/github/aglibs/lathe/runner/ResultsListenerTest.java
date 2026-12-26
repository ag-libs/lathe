package io.github.aglibs.lathe.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.github.aglibs.lathe.core.Json;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.platform.engine.EngineDiscoveryRequest;
import org.junit.platform.engine.EngineExecutionListener;
import org.junit.platform.engine.ExecutionRequest;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestEngine;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.EngineDescriptor;
import org.junit.platform.launcher.core.LauncherConfig;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

final class ResultsListenerTest {

  @Test
  void execute_mixedFixture_recordsEachMethodWithStatusMessageAndLine(@TempDir final Path dir)
      throws IOException {
    final List<JsonObject> records = run(dir, MixedFixture.class);

    assertThat(records).hasSize(4);
    assertThat(recordFor(records, "passing_test").get("status").getAsString()).isEqualTo("passed");
    assertThat(recordFor(records, "passing_test").get("failureLine").getAsInt()).isEqualTo(-1);
    assertThat(recordFor(records, "disabled_test").get("status").getAsString())
        .isEqualTo("skipped");
    assertThat(recordFor(records, "aborted_test").get("status").getAsString()).isEqualTo("skipped");
    final JsonObject failing = recordFor(records, "failing_test");
    assertThat(failing.get("status").getAsString()).isEqualTo("failed");
    assertThat(failing.get("failureMessage").getAsString()).contains("boom failure");
    assertThat(failing.get("failureLine").getAsInt()).isPositive();
  }

  // Duration, display name and a stack cut where JUnit called into the test.
  @Test
  void execute_failingMethod_recordsDurationDisplayNameAndCutStack(@TempDir final Path dir)
      throws IOException {
    final JsonObject failing = recordFor(run(dir, MixedFixture.class), "failing_test");

    assertThat(failing.get("durationMs").getAsLong()).isNotNegative();
    assertThat(failing.get("displayName").getAsString()).isEqualTo("failing_test()");
    final List<JsonObject> frames = objects(failing.getAsJsonArray("stackTrace"));
    assertThat(frames).isNotEmpty();
    assertThat(frames.get(0).get("className").getAsString())
        .isEqualTo(MixedFixture.class.getName());
    assertThat(frames.get(0).get("methodName").getAsString()).isEqualTo("failing_test");
    assertThat(frames.get(0).get("fileName").getAsString()).isEqualTo("ResultsListenerTest.java");
    assertThat(frames)
        .extracting(frame -> frame.get("className").getAsString())
        .noneMatch(className -> className.startsWith("org.junit.platform."))
        .noneMatch(className -> className.startsWith("jdk.internal.reflect."));
  }

  @Test
  void execute_parameterizedFixture_recordsEachInvocationNamedNotTheTemplate(
      @TempDir final Path dir) throws IOException {
    final List<JsonObject> records = run(dir, ParameterizedFixture.class);

    assertThat(records).hasSize(3);
    assertThat(records)
        .filteredOn(record -> record.get("methodName").getAsString().equals("param_test"))
        .extracting(record -> record.get("displayName").getAsString())
        .containsExactly("[1] \"a\"", "[2] \"b\"");
  }

  // The values come from the failure itself, never from its message: a plain fail() has none.
  @Test
  void execute_comparisonFailures_recordExpectedAndActualOnlyWhenTheFailureHasThem(
      @TempDir final Path dir) throws IOException {
    final List<JsonObject> records = run(dir, ComparisonFixture.class);

    assertThat(recordFor(records, "single_line").get("expected").getAsString()).isEqualTo("Alice");
    assertThat(recordFor(records, "single_line").get("actual").getAsString()).isEqualTo("alice");
    assertThat(recordFor(records, "multi_line").get("expected").getAsString())
        .isEqualTo("one\ntwo");
    assertThat(recordFor(records, "multi_line").get("actual").getAsString()).isEqualTo("one\nTWO");
    // AssertJ hands over its own formatted representation, quotes included; kept as it comes.
    assertThat(recordFor(records, "assertj").get("expected").getAsString()).isEqualTo("\"Alice\"");
    assertThat(recordFor(records, "assertj").get("actual").getAsString()).isEqualTo("\"alice\"");
    assertThat(recordFor(records, "no_values").has("expected")).isFalse();
    assertThat(recordFor(records, "no_values").has("actual")).isFalse();
  }

  // A class whose @BeforeAll fails gets a record of its own (empty method name); a parameterized
  // method whose arguments can't be produced gets one on the method. A failing static initializer
  // is the method's failure: JUnit initializes the class when it creates the test instance.
  @Test
  void execute_containerFailures_recordTheClassOrTemplateThatFailed(@TempDir final Path dir)
      throws IOException {
    final JsonObject setup = single(run(dir, BrokenSetupFixture.class));
    final JsonObject init = single(run(dir, BrokenInitFixture.class));
    final JsonObject template = single(run(dir, BrokenTemplateFixture.class));

    assertThat(setup.get("className").getAsString()).isEqualTo(BrokenSetupFixture.class.getName());
    assertThat(setup.get("methodName").getAsString()).isEmpty();
    assertThat(setup.get("status").getAsString()).isEqualTo("failed");
    assertThat(setup.get("failureMessage").getAsString()).contains("setup exploded");
    assertThat(setup.get("failureLine").getAsInt()).isPositive();
    assertThat(init.get("methodName").getAsString()).isEqualTo("never_runs");
    assertThat(init.get("status").getAsString()).isEqualTo("failed");
    assertThat(init.get("failureMessage").getAsString()).contains("ExceptionInInitializerError");
    assertThat(template.get("methodName").getAsString()).isEqualTo("broken_param");
    assertThat(template.get("status").getAsString()).isEqualTo("failed");
  }

  // A test JUnit links to a file, not to a method, goes by the factory that made it, as an editor
  // knows it: left out, its failure would read as a pass.
  @Test
  void execute_dynamicTestsOfAFile_recordedUnderTheirFactory(@TempDir final Path dir)
      throws IOException {
    assertThat(run(dir, FileSourceFixture.class))
        .extracting(
            record -> record.get("className").getAsString(),
            record -> record.get("methodName").getAsString(),
            record -> record.get("displayName").getAsString(),
            record -> record.get("status").getAsString())
        .contains(
            tuple(FileSourceFixture.class.getName(), "rules", "kept", "passed"),
            tuple(FileSourceFixture.class.getName(), "rules", "violated", "failed"));
  }

  // As an ArchUnit rule, a field, or a JUnit 4 runner's own test: by its class and display name.
  @Test
  void execute_testsOfAnotherEngine_recordedUnderTheirClass(@TempDir final Path dir)
      throws IOException {
    final Path sink = dir.resolve("sink");
    final var request =
        LauncherDiscoveryRequestBuilder.request()
            .selectors(DiscoverySelectors.selectClass(MixedFixture.class))
            .build();
    final var listener =
        new ResultsListener(sink, new PrintStream(OutputStream.nullOutputStream()), System.err);
    LauncherFactory.create(
            LauncherConfig.builder()
                .enableTestEngineAutoRegistration(false)
                .addTestEngines(new RulesEngine())
                .build())
        .execute(request, listener);

    assertThat(Files.readAllLines(sink))
        .filteredOn(line -> !ResultsListener.RUN_FINISHED_RECORD.equals(line))
        .map(line -> Json.fromJson(line, JsonObject.class))
        .extracting(
            record -> record.get("className").getAsString(),
            record -> record.get("methodName").getAsString(),
            record -> record.get("status").getAsString())
        .containsExactly(
            tuple("pkg.Rules", "kept", "passed"),
            tuple("pkg.Rules", "violated", "failed"),
            tuple("pkg.Rules", "ignored", "skipped"));
  }

  // One class with a rule that holds, one that does not and one that is ignored; none is a method.
  private static final class RulesEngine implements TestEngine {
    @Override
    public String getId() {
      return "rules";
    }

    @Override
    public TestDescriptor discover(final EngineDiscoveryRequest request, final UniqueId id) {
      final var engine = new EngineDescriptor(id, "Rules engine");
      final var type =
          new Rule(
              id.append("class", "Rules"),
              "Rules",
              ClassSource.from("pkg.Rules"),
              TestDescriptor.Type.CONTAINER);
      engine.addChild(type);
      type.addChild(rule(type, "kept", null));
      type.addChild(rule(type, "violated", ClassSource.from("pkg.Rules")));
      type.addChild(rule(type, "ignored", null));
      return engine;
    }

    private static Rule rule(
        final TestDescriptor type, final String name, final TestSource source) {
      return new Rule(
          type.getUniqueId().append("field", name), name, source, TestDescriptor.Type.TEST);
    }

    @Override
    public void execute(final ExecutionRequest request) {
      final EngineExecutionListener listener = request.getEngineExecutionListener();
      final TestDescriptor engine = request.getRootTestDescriptor();
      final TestDescriptor type = engine.getChildren().iterator().next();
      listener.executionStarted(engine);
      listener.executionStarted(type);
      for (final TestDescriptor rule : type.getChildren()) {
        if (rule.getDisplayName().equals("ignored")) {
          listener.executionSkipped(rule, "later");
          continue;
        }

        listener.executionStarted(rule);
        listener.executionFinished(
            rule,
            rule.getDisplayName().equals("violated")
                ? TestExecutionResult.failed(new AssertionError("violated"))
                : TestExecutionResult.successful());
      }

      listener.executionFinished(type, TestExecutionResult.successful());
      listener.executionFinished(engine, TestExecutionResult.successful());
    }
  }

  private static final class Rule extends AbstractTestDescriptor {
    private final Type type;

    private Rule(final UniqueId id, final String name, final TestSource source, final Type type) {
      super(id, name, source);
      this.type = type;
    }

    @Override
    public Type getType() {
      return type;
    }
  }

  // JUnit reports the class alone, or the template: left out, a module would seem to have run them.
  @Test
  void execute_classOrTemplateSkippedAsAWhole_recordsEachMethodSkipped(@TempDir final Path dir)
      throws IOException {
    assertThat(run(dir, DisabledFixture.class))
        .extracting(
            record -> record.get("methodName").getAsString(),
            record -> record.get("status").getAsString())
        .containsExactlyInAnyOrder(tuple("one", "skipped"), tuple("nested_one", "skipped"));
    assertThat(run(dir, DisabledTemplateFixture.class))
        .extracting(
            record -> record.get("methodName").getAsString(),
            record -> record.get("status").getAsString())
        .containsExactlyInAnyOrder(tuple("runs", "passed"), tuple("template", "skipped"));
  }

  // Markers around each test on both streams its own output goes to, so the server can tell which
  // test printed a line on either; containers get none.
  @Test
  void execute_eachTest_printsStartedAndFinishedMarkersAroundItsOutput(@TempDir final Path dir) {
    final var stdout = new ByteArrayOutputStream();
    final var stderr = new ByteArrayOutputStream();
    final var out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
    final var err = new PrintStream(stderr, true, StandardCharsets.UTF_8);
    final var original = System.out;
    System.setOut(out);
    try {
      execute(PrintingFixture.class, new ResultsListener(dir.resolve("sink"), out, err));
    } finally {
      System.setOut(original);
    }

    final String fields = "%s\tprints\t".formatted(PrintingFixture.class.getName());
    assertThat(stdout.toString(StandardCharsets.UTF_8).lines().toList())
        .containsExactly(
            ResultsListener.TEST_STARTED_MARKER + fields,
            "printed by the test",
            ResultsListener.TEST_FINISHED_MARKER + fields);
    assertThat(stderr.toString(StandardCharsets.UTF_8).lines().toList())
        .containsExactly(
            ResultsListener.TEST_STARTED_MARKER + fields,
            ResultsListener.TEST_FINISHED_MARKER + fields);
  }

  @Test
  void toJson_specialCharactersAndOptionalValues_singleLineWithAbsentValuesLeftOut() {
    final var frame = new TestRecord.Frame("pkg.C", "m", "C.java", 7);
    final var withValues =
        new TestRecord(
            "pkg.C",
            "m",
            "",
            "failed",
            "he said \"hi\"\nback\\slash\ttab",
            7,
            12,
            "m()",
            "a\nb",
            "a\nc",
            List.of(frame),
            List.of(new TestRecord.Cause("caused by", "why\n\"so\"", List.of(frame))));
    final var withoutValues =
        new TestRecord(
            "pkg.C", "m", "", "passed", "", -1, 3, "m()", null, null, List.of(), List.of());

    final String json = ResultsListener.toJson(withValues);
    final JsonObject parsed = Json.fromJson(json, JsonObject.class);

    assertThat(json).doesNotContain("\n", "\t");
    assertThat(parsed.get("failureMessage").getAsString())
        .isEqualTo("he said \"hi\"\nback\\slash\ttab");
    assertThat(parsed.get("durationMs").getAsLong()).isEqualTo(12);
    assertThat(parsed.get("expected").getAsString()).isEqualTo("a\nb");
    assertThat(parsed.getAsJsonArray("stackTrace").get(0).getAsJsonObject().get("line").getAsInt())
        .isEqualTo(7);
    final JsonObject cause = parsed.getAsJsonArray("causes").get(0).getAsJsonObject();
    assertThat(cause.get("message").getAsString()).isEqualTo("why\n\"so\"");
    assertThat(cause.getAsJsonArray("stackTrace")).hasSize(1);
    assertThat(ResultsListener.toJson(withoutValues))
        .doesNotContain("\"expected\"", "\"actual\"")
        .contains("\"stackTrace\":[]");
  }

  // Each cause with the frames its effect lacks; a chain that loops ends all the same.
  @Test
  void causes_wrappedFailure_eachWithItsOwnFrames() {
    final var called = new StackTraceElement("pkg.Client", "send", "Client.java", 9);
    final var test = new StackTraceElement("pkg.FooTest", "test", "FooTest.java", 42);
    final var root = new IllegalStateException("closed");
    root.setStackTrace(
        new StackTraceElement[] {
          new StackTraceElement("pkg.Socket", "write", "Socket.java", 5), called, test
        });
    final var wrapper = new RuntimeException("failed", root);
    wrapper.setStackTrace(new StackTraceElement[] {called, test});

    assertThat(ResultsListener.causes(wrapper))
        .containsExactly(
            new TestRecord.Cause(
                "caused by",
                "java.lang.IllegalStateException: closed",
                List.of(new TestRecord.Frame("pkg.Socket", "write", "Socket.java", 5))));
    assertThat(ResultsListener.causes(root)).isEmpty();
    assertThat(ResultsListener.causes(null)).isEmpty();

    root.initCause(wrapper);
    assertThat(ResultsListener.causes(wrapper)).hasSize(1);
  }

  // The root explains the most, so a long chain loses its middle.
  @Test
  void causes_longChainAndSuppressed_keepTheRootAndSayWhatIsLeftOut() {
    Throwable failure = new IllegalArgumentException("root");
    for (int i = 0; i < 5; i++) {
      failure = new RuntimeException("wrapper %d".formatted(i), failure);
    }

    failure.addSuppressed(new IllegalStateException("on close"));

    assertThat(ResultsListener.causes(failure))
        .extracting(TestRecord.Cause::relation, TestRecord.Cause::message)
        .containsExactly(
            tuple("caused by", "java.lang.RuntimeException: wrapper 3"),
            tuple("caused by", "java.lang.RuntimeException: wrapper 2"),
            tuple("caused by, after 2 more", "java.lang.IllegalArgumentException: root"),
            tuple("suppressed 1 of 1", "java.lang.IllegalStateException: on close"));
  }

  // Its record is lost if this throws, and the failure with it.
  @Test
  void causes_exceptionWhoseOwnMethodsFail_namedByItsClass() {
    final var broken =
        new RuntimeException("x") {
          private static final long serialVersionUID = 1L;

          @Override
          public String getMessage() {
            throw new IllegalStateException("no message");
          }
        };

    assertThat(ResultsListener.causes(new RuntimeException("failed", broken)))
        .extracting(TestRecord.Cause::message)
        .containsExactly(broken.getClass().getName());
  }

  // As a mocked exception does.
  @Test
  void causes_exceptionWithoutAStackTrace_keptWithoutFrames() {
    final var mocked =
        new RuntimeException("mocked") {
          private static final long serialVersionUID = 1L;

          @Override
          public StackTraceElement[] getStackTrace() {
            return null;
          }
        };

    assertThat(ResultsListener.causes(new RuntimeException("failed", mocked)))
        .singleElement()
        .satisfies(cause -> assertThat(cause.stackTrace()).isEmpty());
    assertThat(ResultsListener.failureLine(mocked, "pkg.FooTest")).isEqualTo(-1);
  }

  // Only the reflection right above the framework is the framework's.
  @Test
  void stackTrace_reflectionInTheCodeUnderTest_isKept() {
    final var throwable = new RuntimeException("x");
    throwable.setStackTrace(
        new StackTraceElement[] {
          new StackTraceElement("java.lang.reflect.Field", "set", "Field.java", 1),
          new StackTraceElement("pkg.Mapper", "map", "Mapper.java", 8),
          new StackTraceElement("java.lang.reflect.Method", "invoke", "Method.java", 2),
          new StackTraceElement("org.junit.platform.X", "call", "X.java", 3),
          new StackTraceElement("java.util.ArrayList", "forEach", "ArrayList.java", 4)
        });

    assertThat(ResultsListener.stackTrace(throwable))
        .extracting(TestRecord.Frame::className)
        .containsExactly("java.lang.reflect.Field", "pkg.Mapper");
  }

  @Test
  void failureLine_topmostFrameOfTestClass_returnsThatLine() {
    final var throwable = new RuntimeException("x");
    throwable.setStackTrace(
        new StackTraceElement[] {
          new StackTraceElement("other.Helper", "help", "Helper.java", 5),
          new StackTraceElement("pkg.FooTest", "synthetic", "FooTest.java", -1),
          new StackTraceElement("pkg.FooTest", "test", "FooTest.java", 42)
        });

    assertThat(ResultsListener.failureLine(throwable, "pkg.FooTest")).isEqualTo(42);
  }

  @Test
  void failureLine_noMatchingFrameOrNoThrowable_returnsMinusOne() {
    final var throwable = new RuntimeException("x");
    throwable.setStackTrace(
        new StackTraceElement[] {new StackTraceElement("other.Helper", "help", "Helper.java", 5)});

    assertThat(ResultsListener.failureLine(throwable, "pkg.FooTest")).isEqualTo(-1);
    assertThat(ResultsListener.failureLine(null, "pkg.FooTest")).isEqualTo(-1);
  }

  private static List<JsonObject> run(final Path dir, final Class<?> fixture) throws IOException {
    final Path sink = dir.resolve("%s.ndjson".formatted(fixture.getSimpleName()));
    execute(
        fixture,
        new ResultsListener(sink, new PrintStream(OutputStream.nullOutputStream()), System.err));
    return Files.readAllLines(sink).stream()
        .filter(line -> !ResultsListener.RUN_FINISHED_RECORD.equals(line))
        .map(line -> Json.fromJson(line, JsonObject.class))
        .toList();
  }

  private static void execute(final Class<?> fixture, final ResultsListener listener) {
    final var request =
        LauncherDiscoveryRequestBuilder.request()
            .selectors(DiscoverySelectors.selectClass(fixture))
            .build();
    LauncherFactory.create().execute(request, listener);
  }

  private static JsonObject recordFor(final List<JsonObject> records, final String methodName) {
    return records.stream()
        .filter(record -> record.get("methodName").getAsString().equals(methodName))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no record for " + methodName));
  }

  private static JsonObject single(final List<JsonObject> records) {
    assertThat(records).hasSize(1);
    return records.get(0);
  }

  private static List<JsonObject> objects(final JsonArray array) {
    return array.asList().stream().map(JsonElement::getAsJsonObject).toList();
  }
}

final class FileSourceFixture {
  @TestFactory
  Stream<DynamicTest> rules() {
    final var file = URI.create("file:///rules.txt");
    return Stream.of(
        DynamicTest.dynamicTest("kept", file, () -> {}),
        DynamicTest.dynamicTest("violated", file, () -> fail("broken rule")));
  }
}

@Disabled("as without Docker")
final class DisabledFixture {
  @Test
  void one() {}

  @Nested
  final class Inner {
    @Test
    void nested_one() {}
  }
}

final class DisabledTemplateFixture {
  @Test
  void runs() {}

  @Disabled("later")
  @ParameterizedTest
  @ValueSource(strings = {"a", "b"})
  void template(final String value) {}
}

final class MixedFixture {

  @Test
  void passing_test() {}

  @Test
  void failing_test() {
    throw new AssertionError("boom failure");
  }

  @Test
  @Disabled("intentionally disabled")
  void disabled_test() {}

  @Test
  void aborted_test() {
    Assumptions.assumeTrue(false, "precondition not met");
  }
}

final class ComparisonFixture {

  @Test
  void single_line() {
    assertEquals("Alice", "alice");
  }

  @Test
  void multi_line() {
    assertEquals("one\ntwo", "one\nTWO");
  }

  @Test
  void assertj() {
    assertThat("alice").isEqualTo("Alice");
  }

  @Test
  void no_values() {
    fail("no comparison");
  }
}

final class BrokenSetupFixture {

  @BeforeAll
  static void setUp() {
    throw new IllegalStateException("setup exploded");
  }

  @Test
  void never_runs() {}
}

final class BrokenInitFixture {

  private static final int VALUE = Integer.parseInt("not a number");

  @Test
  void never_runs() {
    assertEquals(0, VALUE);
  }
}

final class BrokenTemplateFixture {

  static Stream<String> broken() {
    throw new IllegalStateException("no arguments");
  }

  @ParameterizedTest
  @MethodSource("broken")
  void broken_param(final String value) {}
}

final class PrintingFixture {

  @Test
  void prints() {
    System.out.println("printed by the test");
  }
}
