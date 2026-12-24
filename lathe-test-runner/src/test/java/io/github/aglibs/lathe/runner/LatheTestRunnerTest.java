package io.github.aglibs.lathe.runner;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.launch.TestSelectionKind;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LatheTestRunnerTest {

  @Test
  void run_selectClassPassingFixture_returnsOk() {
    assertThat(runClass(PassingFixture.class)).isEqualTo(LatheTestRunner.EXIT_OK);
  }

  @Test
  void run_selectClassFailingFixture_returnsFailure() {
    assertThat(runClass(FailingFixture.class)).isEqualTo(LatheTestRunner.EXIT_FAILURE);
  }

  @Test
  void run_missingSelectors_returnsUsage() {
    final var err = new ByteArrayOutputStream();

    assertThat(
            LatheTestRunner.run(
                new String[] {}, System.out, new PrintStream(err, true, StandardCharsets.UTF_8)))
        .isEqualTo(LatheTestRunner.EXIT_USAGE);
    assertThat(err.toString(StandardCharsets.UTF_8)).contains("No test selectors provided");
  }

  @Test
  void run_failingFixture_printsFailureStackTraceToOut() {
    final var out = new ByteArrayOutputStream();

    final int code =
        LatheTestRunner.run(
            new String[] {TestSelectorParser.SELECT_CLASS, FailingFixture.class.getName()},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            System.err);

    assertThat(code).isEqualTo(LatheTestRunner.EXIT_FAILURE);
    final String text = out.toString(StandardCharsets.UTF_8);
    assertThat(text).contains("failing_test_returnsRed").contains("expected");
    // The client's stack-frame parser keys on the "at <fqcn>(<File>.java:<line>)" shape.
    assertThat(text).containsPattern("at .+\\.java:\\d+\\)");
  }

  @Test
  void run_passingFixture_printsNothingToOut() {
    final var out = new ByteArrayOutputStream();

    LatheTestRunner.run(
        new String[] {TestSelectorParser.SELECT_CLASS, PassingFixture.class.getName()},
        new PrintStream(out, true, StandardCharsets.UTF_8),
        System.err);

    assertThat(out.toString(StandardCharsets.UTF_8)).isEmpty();
  }

  // Discover mode lists what a run would execute and runs none of it: a failing test comes back
  // discovered, not failed, and a parameterized method is listed once, as its template.
  @Test
  void run_discoverProperty_listsEachTestOnceWithoutRunningIt(@TempDir final Path dir)
      throws IOException {
    final Path sink = dir.resolve("discovered.ndjson");
    System.setProperty(LatheTestRunner.RESULTS_SINK, sink.toString());
    System.setProperty(LatheTestRunner.DISCOVER, "true");
    try {
      final int exit =
          LatheTestRunner.run(
              new String[] {
                TestSelectorParser.SELECT_CLASS, FailingFixture.class.getName(),
                TestSelectorParser.SELECT_CLASS, ParameterizedFixture.class.getName()
              });
      assertThat(exit).isEqualTo(LatheTestRunner.EXIT_OK);
    } finally {
      System.clearProperty(LatheTestRunner.RESULTS_SINK);
      System.clearProperty(LatheTestRunner.DISCOVER);
    }

    final List<String> lines = Files.readAllLines(sink);
    assertThat(lines).allMatch(line -> line.contains("\"status\":\"discovered\""));
    assertThat(lines).filteredOn(line -> line.contains("\"methodName\":\"param_test\"")).hasSize(1);
    assertThat(lines).anyMatch(line -> line.contains(FailingFixture.class.getName()));
  }

  @Test
  void run_withResultsSinkProperty_writesPerTestRecords(@TempDir final Path dir)
      throws IOException {
    final Path sink = dir.resolve("results.ndjson");
    System.setProperty(LatheTestRunner.RESULTS_SINK, sink.toString());
    try {
      assertThat(runClass(PassingFixture.class)).isEqualTo(LatheTestRunner.EXIT_OK);
    } finally {
      System.clearProperty(LatheTestRunner.RESULTS_SINK);
    }

    assertThat(Files.readAllLines(sink))
        .anyMatch(line -> line.contains("\"methodName\":\"passing_test_returnsGreen\""))
        .last()
        .isEqualTo(LatheFlags.RUN_FINISHED_RECORD);
  }

  @Test
  void inlinedWireLiterals_matchLatheCoreSourceOfTruth() {
    assertThat(LatheTestRunner.RESULTS_SINK).isEqualTo(LatheFlags.RESULTS_SINK);
    assertThat(LatheTestRunner.DISCOVER).isEqualTo(LatheFlags.DISCOVER);
    assertThat(ResultsListener.TEST_STARTED_MARKER).isEqualTo(LatheFlags.TEST_STARTED_MARKER);
    assertThat(ResultsListener.TEST_FINISHED_MARKER).isEqualTo(LatheFlags.TEST_FINISHED_MARKER);
    assertThat(ResultsListener.RUN_FINISHED_RECORD).isEqualTo(LatheFlags.RUN_FINISHED_RECORD);
    assertThat(TestSelectorParser.SELECT_CLASS).isEqualTo(TestSelectionKind.CLASS.runnerFlag());
    assertThat(TestSelectorParser.SELECT_METHOD).isEqualTo(TestSelectionKind.METHOD.runnerFlag());
    assertThat(TestSelectorParser.SELECT_PACKAGE).isEqualTo(TestSelectionKind.PACKAGE.runnerFlag());
    assertThat(TestSelectorParser.SELECT_MODULE).isEqualTo(TestSelectionKind.MODULE.runnerFlag());
    assertThat(TestSelectorParser.INCLUDE_CLASS_NAME)
        .isEqualTo(TestSelectionKind.CLASS_NAME_INCLUDE.runnerFlag());
    assertThat(TestSelectorParser.EXCLUDE_CLASS_NAME)
        .isEqualTo(TestSelectionKind.CLASS_NAME_EXCLUDE.runnerFlag());
  }

  // run_test on a method name declared in an outer class and its @Nested one selects both, by
  // their binary class names: the nested one must run too.
  @Test
  void run_selectMethodOfANestedClass_runsIt() {
    final String outer = "%s#run".formatted(NestedFixture.class.getName());
    final String inner = "%s#run".formatted(NestedFixture.Inner.class.getName());

    assertThat(runMethods(outer)).isEqualTo(LatheTestRunner.EXIT_OK);
    assertThat(runMethods(inner)).isEqualTo(LatheTestRunner.EXIT_FAILURE);
    assertThat(runMethods(outer, inner)).isEqualTo(LatheTestRunner.EXIT_FAILURE);
  }

  private static int runMethods(final String... methods) {
    return LatheTestRunner.run(
        Arrays.stream(methods)
            .flatMap(method -> Stream.of(TestSelectorParser.SELECT_METHOD, method))
            .toArray(String[]::new));
  }

  private static int runClass(final Class<?> testClass) {
    return LatheTestRunner.run(new String[] {TestSelectorParser.SELECT_CLASS, testClass.getName()});
  }
}

final class PassingFixture {

  @Test
  void passing_test_returnsGreen() {}
}

final class FailingFixture {

  @Test
  void failing_test_returnsRed() {
    throw new AssertionError("expected");
  }
}

final class NestedFixture {

  @Test
  void run() {}

  @Nested
  final class Inner {

    @Test
    void run() {
      throw new AssertionError("expected");
    }
  }
}
