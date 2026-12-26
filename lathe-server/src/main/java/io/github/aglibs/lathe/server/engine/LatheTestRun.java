package io.github.aglibs.lathe.server.engine;

import io.github.aglibs.lathe.server.run.LaunchOutcome;
import io.github.aglibs.lathe.server.run.StackFrame;
import io.github.aglibs.lathe.server.run.TestResult;
import io.github.aglibs.lathe.server.run.TranscriptLine;
import io.github.aglibs.validcheck.ValidCheck;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * A replayed test run: whether it launched (else why not), what it ran, the pass/fail/skip counts,
 * the failures, and, when no test ran, the JVM's exit code and its last output lines. notes: what
 * it ran from the last build rather than from .lathe/. finished: every test selected ran, so the
 * counts are not those of a JVM that ended early.
 */
public record LatheTestRun(
    boolean launched,
    List<String> blockedReasons,
    List<String> ran,
    int total,
    int passed,
    int failed,
    int skipped,
    List<LatheTestFailure> failures,
    int exitCode,
    List<String> output,
    List<String> notes,
    boolean finished) {

  // The runner's status wire values (ResultsListener); aborted is reported as skipped.
  private static final String PASSED = "passed";
  private static final String FAILED = "failed";
  private static final String SKIPPED = "skipped";
  // Enough to show an exception or the state a test printed, not a whole log.
  private static final int OUTPUT_LINES = 40;
  // Where the exception came from and who called it; the rest is in the sources.
  private static final int PROJECT_FRAMES = 4;
  private static final int CAUSE_LENGTH = 500;

  public LatheTestRun {
    ValidCheck.check()
        .notNull(blockedReasons, "blockedReasons")
        .notNull(ran, "ran")
        .notNull(failures, "failures")
        .notNull(output, "output")
        .notNull(notes, "notes")
        .validate();
    blockedReasons = List.copyOf(blockedReasons);
    ran = List.copyOf(ran);
    failures = List.copyOf(failures);
    output = List.copyOf(output);
    notes = List.copyOf(notes);
  }

  // ran: the selected classes, methods or package, so a result names what it covers. sourceOf: the
  // workspace path of a frame's source, empty for code that is not the project's.
  public static LatheTestRun from(
      final LaunchOutcome outcome,
      final List<String> ran,
      final Function<StackFrame, Optional<String>> sourceOf) {
    final List<TestResult> results = outcome.testResults();
    final List<LatheTestFailure> failures =
        results.stream()
            .filter(r -> FAILED.equals(r.status()))
            .map(r -> toFailure(r, outcome.output(), sourceOf))
            .toList();
    return new LatheTestRun(
        outcome.launched(),
        outcome.blockedReasons(),
        ran,
        results.size(),
        (int) results.stream().filter(r -> PASSED.equals(r.status())).count(),
        failures.size(),
        (int) results.stream().filter(r -> SKIPPED.equals(r.status())).count(),
        failures,
        outcome.exitCode(),
        failures.isEmpty() && (results.isEmpty() || outcome.exitCode() != 0)
            ? lastLines(outcome.output(), line -> true)
            : List.of(),
        Stream.concat(outcome.notes().stream(), launchNotes(outcome.output())).toList(),
        outcome.finished());
  }

  /**
   * Whether the run got to its end and accounts for how it ended: a failing exit names a failure.
   */
  public boolean ended() {
    return finished && (exitCode == 0 || failed > 0);
  }

  public LatheTestRun withNote(final String note) {
    return new LatheTestRun(
        launched,
        blockedReasons,
        ran,
        total,
        passed,
        failed,
        skipped,
        failures,
        exitCode,
        output,
        Stream.concat(notes.stream(), Stream.of(note)).toList(),
        finished);
  }

  // The launch's own notes, which the editor shows among the command lines.
  private static Stream<String> launchNotes(final List<TranscriptLine> output) {
    return output.stream()
        .filter(
            line ->
                line.stream() == TranscriptLine.Stream.COMMAND
                    && line.text().startsWith(TranscriptLine.NOTE_PREFIX))
        .map(line -> line.text().substring(TranscriptLine.NOTE_PREFIX.length()));
  }

  // A class's own failure (its @BeforeAll broke) has no method, so it is named by the class alone.
  private static LatheTestFailure toFailure(
      final TestResult r,
      final List<TranscriptLine> output,
      final Function<StackFrame, Optional<String>> sourceOf) {
    final String name =
        r.methodName().isEmpty() ? r.className() : "%s#%s".formatted(r.className(), r.methodName());
    return new LatheTestFailure(
        name,
        r.failureMessage(),
        r.failureLine(),
        projectFrames(
            downToTheTest(r.stackTrace(), r).stream()
                .filter(frame -> !isFailureLine(frame, r))
                .toList(),
            sourceOf),
        r.causes().stream()
            .map(
                cause ->
                    new LatheFailureTrace(
                        cause.relation(),
                        shortened(cause.message()),
                        projectFrames(downToTheTest(cause.stackTrace(), r), sourceOf)))
            .toList(),
        lastLines(output, line -> printedBy(line, r)));
  }

  // Without what called the test: a project's own JUnit extension may, and it is no part of the
  // failure. All of them when none is the test class's, as on another thread.
  private static List<StackFrame> downToTheTest(final List<StackFrame> frames, final TestResult r) {
    int end = frames.size();
    while (end > 0 && !frames.get(end - 1).className().equals(r.className())) {
      end--;
    }

    return end == 0 ? frames : frames.subList(0, end);
  }

  // The frame the failure is already named by, all that a plain assertion has.
  private static boolean isFailureLine(final StackFrame frame, final TestResult r) {
    return frame.line() == r.failureLine() && frame.className().equals(r.className());
  }

  private static List<LatheFailureTrace.Frame> projectFrames(
      final List<StackFrame> frames, final Function<StackFrame, Optional<String>> sourceOf) {
    return frames.stream()
        .filter(frame -> frame.line() > 0)
        .flatMap(
            frame ->
                sourceOf.apply(frame).stream()
                    .map(
                        path ->
                            new LatheFailureTrace.Frame(path, frame.line(), frame.methodName())))
        .limit(PROJECT_FRAMES)
        .toList();
  }

  private static String shortened(final String message) {
    return message.length() <= CAUSE_LENGTH
        ? message
        : "%s…".formatted(message.substring(0, CAUSE_LENGTH));
  }

  // A class's own failure (@BeforeAll, a static initializer) prints outside any one test, untagged.
  private static boolean printedBy(final TranscriptLine line, final TestResult r) {
    return Objects.equals(line.positionId(), r.positionId())
        || (r.methodName().isEmpty() && line.positionId() == null);
  }

  // What the test JVM printed, without the launch command itself.
  private static List<String> lastLines(
      final List<TranscriptLine> output, final Predicate<TranscriptLine> belongs) {
    final List<String> printed =
        output.stream()
            .filter(line -> line.stream() != TranscriptLine.Stream.COMMAND)
            .filter(belongs)
            .map(TranscriptLine::text)
            .toList();
    final List<String> kept =
        printed.size() <= OUTPUT_LINES ? printed : withoutDeeperFrames(printed);
    return kept.subList(Math.max(0, kept.size() - OUTPUT_LINES), kept.size());
  }

  // A stack trace's frames past its first: kept, they would push out of the last lines the
  // exception they belong to, the line that says why. Each exception and its cause keep the frame
  // that says where.
  private static List<String> withoutDeeperFrames(final List<String> lines) {
    final var kept = new ArrayList<String>();
    boolean afterFrame = false;
    for (final String line : lines) {
      final boolean frame = isStackFrame(line);
      if (!frame || !afterFrame) {
        kept.add(line);
      }

      afterFrame = frame;
    }

    return List.copyOf(kept);
  }

  // As Throwable.printStackTrace indents them: "\tat ..." and "\t... 12 more".
  private static boolean isStackFrame(final String line) {
    final String text = line.strip();
    return !line.isEmpty()
        && Character.isWhitespace(line.charAt(0))
        && (text.startsWith("at ") || (text.startsWith("... ") && text.endsWith(" more")));
  }
}
