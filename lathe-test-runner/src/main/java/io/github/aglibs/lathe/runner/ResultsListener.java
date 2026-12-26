package io.github.aglibs.lathe.runner;

import java.io.IOException;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.opentest4j.AssertionFailedError;
import org.opentest4j.ValueWrapper;

/**
 * Captures every method-level test outcome and writes one NDJSON {@link TestRecord} line per test
 * to a sink file. A container gets a line only when it fails itself: a class whose class-level
 * setup ({@code @BeforeAll}) broke (the line is the class's), or a parameterized method whose
 * arguments couldn't be produced (the line is the method's). Engines are ignored. A failing static
 * initializer is a method's failure: JUnit initializes the class when it creates the test instance.
 *
 * <p>Sink I/O never aborts the test run: any failure is reported once to {@code err} and the sink
 * is abandoned, leaving the process exit code (owned by the summary listener) untouched.
 */
final class ResultsListener implements TestExecutionListener {

  private static final String STATUS_PASSED = "passed";
  private static final String STATUS_FAILED = "failed";
  private static final String STATUS_SKIPPED = "skipped";
  private static final String STATUS_DISCOVERED = "discovered";
  // Mirror LatheFlags.TEST_STARTED_MARKER / TEST_FINISHED_MARKER by value: the runner can't
  // depend on lathe-core. A drift-guard test pins them equal.
  static final String TEST_STARTED_MARKER = "\u0001lathe:test-started\t";
  static final String TEST_FINISHED_MARKER = "\u0001lathe:test-finished\t";
  // Mirrors LatheFlags.RUN_FINISHED_RECORD, as above.
  static final String RUN_FINISHED_RECORD = "{\"runFinished\":true}";
  // Where a failure's stack leaves the test's own code for the machinery that called it.
  private static final List<String> FRAMEWORK =
      List.of(
          "org.junit.platform.",
          "org.junit.jupiter.engine.",
          "org.junit.vintage.",
          "org.junit.runners.",
          "org.junit.internal.runners.");
  private static final List<String> REFLECTION =
      List.of("jdk.internal.reflect.", "java.lang.reflect.");

  private static final int MAX_CAUSES = 3;

  private final Path sink;
  private final PrintStream stdout;
  private final PrintStream err;
  private final Map<String, Long> startNanos = new ConcurrentHashMap<>();
  private Writer out;
  private TestPlan plan;

  ResultsListener(final Path sink, final PrintStream stdout, final PrintStream err) {
    this.sink = sink;
    this.stdout = stdout;
    this.err = err;
  }

  @Override
  public void testPlanExecutionStarted(final TestPlan testPlan) {
    plan = testPlan;
    try {
      out =
          Files.newBufferedWriter(
              sink,
              StandardCharsets.UTF_8,
              StandardOpenOption.CREATE,
              StandardOpenOption.TRUNCATE_EXISTING,
              StandardOpenOption.WRITE);
    } catch (final IOException e) {
      warn("open", e);
    }
  }

  @Override
  public synchronized void testPlanExecutionFinished(final TestPlan testPlan) {
    if (out == null) {
      return;
    }

    try {
      out.write(RUN_FINISHED_RECORD);
      out.write('\n');
      out.close();
    } catch (final IOException e) {
      warn("close", e);
    } finally {
      out = null;
    }
  }

  // System.nanoTime, not lathe-core's Stopwatch: the runner rides the user's test classpath and
  // can't depend on lathe-core.
  @Override
  public void executionStarted(final TestIdentifier id) {
    startNanos.put(id.getUniqueId(), System.nanoTime());
    mark(TEST_STARTED_MARKER, id);
  }

  @Override
  public void executionFinished(final TestIdentifier id, final TestExecutionResult result) {
    mark(TEST_FINISHED_MARKER, id);
    final Long start = startNanos.remove(id.getUniqueId());
    final long durationMs = start == null ? -1 : (System.nanoTime() - start) / 1_000_000;
    final boolean failedItself = result.getStatus() != TestExecutionResult.Status.SUCCESSFUL;
    if (id.isContainer() && !failedItself) {
      return;
    }

    final Named named = named(id);
    write(
        record(
            named.className(), named.methodName(), named.parameterTypes(), id, result, durationMs));
  }

  // JUnit reports a class or template skipped as a whole once, by itself: each test method in it is
  // one that did not run.
  @Override
  public void executionSkipped(final TestIdentifier id, final String reason) {
    Stream.concat(Stream.of(id), plan.getDescendants(id).stream())
        .filter(at -> at.isTest() || at.getSource().orElse(null) instanceof MethodSource)
        .forEach(at -> write(skipped(named(at), at)));
  }

  private static TestRecord skipped(final Named named, final TestIdentifier id) {
    return new TestRecord(
        named.className(),
        named.methodName(),
        named.parameterTypes(),
        STATUS_SKIPPED,
        "",
        -1,
        -1,
        id.getDisplayName(),
        null,
        null,
        List.of(),
        List.of());
  }

  // By its method, or the one that made it (a dynamic test may name a file); a class that failed
  // itself by the class alone; any other test (an ArchUnit rule is a field) by its class and
  // display name. Left out, a failure would read as a pass.
  private Named named(final TestIdentifier id) {
    final List<TestIdentifier> path =
        Stream.iterate(Optional.of(id), Optional::isPresent, at -> plan.getParent(at.orElseThrow()))
            .map(Optional::orElseThrow)
            .toList();
    final Optional<MethodSource> method = firstSource(path, MethodSource.class);
    if (method.isPresent()) {
      return new Named(
          method.get().getClassName(), method.get().getMethodName(), parameterTypes(method.get()));
    }

    final boolean isClass = id.isContainer() && id.getSource().orElse(null) instanceof ClassSource;
    return new Named(
        firstSource(path, ClassSource.class)
            .map(ClassSource::getClassName)
            .orElseGet(() -> path.get(path.size() - 1).getDisplayName()),
        isClass ? "" : id.getDisplayName(),
        "");
  }

  private static <T extends TestSource> Optional<T> firstSource(
      final List<TestIdentifier> path, final Class<T> kind) {
    return path.stream()
        .flatMap(at -> at.getSource().stream())
        .filter(kind::isInstance)
        .map(kind::cast)
        .findFirst();
  }

  private record Named(String className, String methodName, String parameterTypes) {}

  // On both streams a test's own output goes to: the server reads each in the order it was written
  // but never one against the other, so each stream's own markers tell which test printed a line.
  private void mark(final String marker, final TestIdentifier id) {
    if (id.isContainer() || !(id.getSource().orElse(null) instanceof final MethodSource method)) {
      return;
    }

    final String line =
        "%s%s\t%s\t%s"
            .formatted(
                marker, method.getClassName(), method.getMethodName(), parameterTypes(method));
    for (final PrintStream stream : List.of(stdout, err)) {
      stream.println(line);
      stream.flush();
    }
  }

  // JUnit's parallel execution reports from several threads: one record's line must not interleave
  // with another's.
  private synchronized void write(final TestRecord record) {
    if (out == null) {
      return;
    }

    try {
      out.write(toJson(record));
      out.write('\n');
      out.flush();
    } catch (final IOException e) {
      warn("write", e);
      out = null;
    }
  }

  private void warn(final String op, final IOException e) {
    err.printf("[results] sink %s %s failed: %s%n", sink, op, e.getMessage());
  }

  private static TestRecord record(
      final String className,
      final String methodName,
      final String parameterTypes,
      final TestIdentifier id,
      final TestExecutionResult result,
      final long durationMs) {
    final Throwable throwable = result.getThrowable().orElse(null);
    // Values for a diff only when the failure carries both, never parsed out of its message.
    final AssertionFailedError comparison =
        throwable instanceof final AssertionFailedError failed
                && failed.isExpectedDefined()
                && failed.isActualDefined()
            ? failed
            : null;
    return new TestRecord(
        className,
        methodName,
        parameterTypes,
        statusOf(result.getStatus()),
        throwable == null ? "" : describe(throwable),
        failureLine(throwable, className),
        durationMs,
        id.getDisplayName(),
        comparison == null ? null : text(comparison.getExpected()),
        comparison == null ? null : text(comparison.getActual()),
        stackTrace(throwable),
        causes(throwable));
  }

  // Text as it is: JUnit's own representation quotes it. Anything else (an array, an object) as
  // JUnit represents it.
  private static String text(final ValueWrapper value) {
    return value.getValue() instanceof final CharSequence chars
        ? chars.toString()
        : value.getStringRepresentation();
  }

  /**
   * A discovered test as a record with status {@code discovered}: a test method, or a template
   * (parameterized, repeated, factory) listed once; empty for classes and engines.
   */
  static Optional<TestRecord> discovered(final TestIdentifier id) {
    if (!(id.getSource().orElse(null) instanceof final MethodSource method)) {
      return Optional.empty();
    }

    return Optional.of(
        new TestRecord(
            method.getClassName(),
            method.getMethodName(),
            parameterTypes(method),
            STATUS_DISCOVERED,
            "",
            -1,
            -1,
            id.getDisplayName(),
            null,
            null,
            List.of(),
            List.of()));
  }

  private static String parameterTypes(final MethodSource method) {
    final String params = method.getMethodParameterTypes();
    return params == null ? "" : params;
  }

  /**
   * The exceptions behind the failure: its chain of causes, whose last, the root, is always among
   * them, then those it suppressed, which is how {@code assertAll} carries its failures.
   */
  static List<TestRecord.Cause> causes(final Throwable throwable) {
    if (throwable == null) {
      return List.of();
    }

    final List<Throwable> chain = chain(throwable);
    final var causes = new ArrayList<TestRecord.Cause>();
    final int last = chain.size() - 1;
    for (int i = 1; i <= last; i++) {
      if (i < MAX_CAUSES || i == last) {
        final int leftOut = i == last ? Math.max(0, last - MAX_CAUSES) : 0;
        causes.add(
            behind(
                leftOut == 0 ? "caused by" : "caused by, after %d more".formatted(leftOut),
                chain.get(i),
                chain.get(i - 1)));
      }
    }

    final List<Throwable> suppressed = present(throwable::getSuppressed);
    for (int i = 0; i < Math.min(suppressed.size(), MAX_CAUSES); i++) {
      causes.add(
          behind(
              "suppressed %d of %d".formatted(i + 1, suppressed.size()),
              suppressed.get(i),
              throwable));
    }

    return List.copyOf(causes);
  }

  // The throwable, then each cause; a chain that loops ends where it does.
  private static List<Throwable> chain(final Throwable throwable) {
    final Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    final var chain = new ArrayList<Throwable>();
    Throwable next = throwable;
    while (next != null && seen.add(next)) {
      chain.add(next);
      next = causeOf(next);
    }

    return chain;
  }

  private static TestRecord.Cause behind(
      final String relation, final Throwable cause, final Throwable effect) {
    final List<TestRecord.Frame> frames = stackTrace(cause);
    return new TestRecord.Cause(
        relation,
        describe(cause),
        frames.subList(0, frames.size() - shared(frames, stackTrace(effect))));
  }

  // An exception's own methods may throw or answer null; the test's record is written all the same.
  private static Throwable causeOf(final Throwable throwable) {
    try {
      return throwable.getCause();
    } catch (final RuntimeException | StackOverflowError | LinkageError e) {
      return null;
    }
  }

  private static String describe(final Throwable throwable) {
    try {
      return Objects.requireNonNullElseGet(
          throwable.toString(), () -> throwable.getClass().getName());
    } catch (final RuntimeException | StackOverflowError | LinkageError e) {
      return throwable.getClass().getName();
    }
  }

  // How many frames two traces end with alike: a printed trace's "... n more".
  private static int shared(
      final List<TestRecord.Frame> frames, final List<TestRecord.Frame> others) {
    int count = 0;
    while (count < Math.min(frames.size(), others.size())
        && frames.get(frames.size() - 1 - count).equals(others.get(others.size() - 1 - count))) {
      count++;
    }

    return count;
  }

  // A mocked exception answers null for its stack trace.
  private static <T> List<T> present(final Supplier<T[]> values) {
    try {
      final T[] found = values.get();
      return found == null ? List.of() : Arrays.stream(found).filter(Objects::nonNull).toList();
    } catch (final RuntimeException | StackOverflowError | LinkageError e) {
      return List.of();
    }
  }

  /** The failure's frames down to where the test framework called into the test's own code. */
  static List<TestRecord.Frame> stackTrace(final Throwable throwable) {
    if (throwable == null) {
      return List.of();
    }

    final List<StackTraceElement> elements = present(throwable::getStackTrace);
    int end = 0;
    while (end < elements.size() && !startsWithAny(elements.get(end), FRAMEWORK)) {
      end++;
    }

    // The reflection the framework called the test through. The code under test may use reflection
    // itself, so only what is right above the framework goes.
    while (end < elements.size() && end > 0 && startsWithAny(elements.get(end - 1), REFLECTION)) {
      end--;
    }

    return elements.subList(0, end).stream().map(ResultsListener::frame).toList();
  }

  private static boolean startsWithAny(
      final StackTraceElement element, final List<String> prefixes) {
    return prefixes.stream().anyMatch(element.getClassName()::startsWith);
  }

  private static TestRecord.Frame frame(final StackTraceElement element) {
    final String fileName = element.getFileName();
    return new TestRecord.Frame(
        element.getClassName(),
        element.getMethodName(),
        fileName == null ? "" : fileName,
        element.getLineNumber());
  }

  private static String statusOf(final TestExecutionResult.Status status) {
    return switch (status) {
      case SUCCESSFUL -> STATUS_PASSED;
      case FAILED -> STATUS_FAILED;
      case ABORTED -> STATUS_SKIPPED;
    };
  }

  /** Line of the topmost stack frame declared by the test's own class, or {@code -1} if none. */
  static int failureLine(final Throwable throwable, final String className) {
    if (throwable == null) {
      return -1;
    }

    for (final StackTraceElement element : present(throwable::getStackTrace)) {
      if (className.equals(element.getClassName()) && element.getLineNumber() > 0) {
        return element.getLineNumber();
      }
    }

    return -1;
  }

  static String toJson(final TestRecord record) {
    final var sb = new StringBuilder(128);
    sb.append('{');
    appendString(sb, "className", record.className());
    sb.append(',');
    appendString(sb, "methodName", record.methodName());
    sb.append(',');
    appendString(sb, "methodParameterTypes", record.methodParameterTypes());
    sb.append(',');
    appendString(sb, "status", record.status());
    sb.append(',');
    appendString(sb, "failureMessage", record.failureMessage());
    sb.append(",\"failureLine\":").append(record.failureLine());
    sb.append(",\"durationMs\":").append(record.durationMs());
    sb.append(',');
    appendString(sb, "displayName", record.displayName());
    appendOptionalString(sb, "expected", record.expected());
    appendOptionalString(sb, "actual", record.actual());
    sb.append(',');
    appendFrames(sb, record.stackTrace());
    sb.append(",\"causes\":[");
    for (int i = 0; i < record.causes().size(); i++) {
      if (i > 0) {
        sb.append(',');
      }

      final TestRecord.Cause cause = record.causes().get(i);
      sb.append('{');
      appendString(sb, "relation", cause.relation());
      sb.append(',');
      appendString(sb, "message", cause.message());
      sb.append(',');
      appendFrames(sb, cause.stackTrace());
      sb.append('}');
    }

    sb.append("]}");
    return sb.toString();
  }

  private static void appendFrames(final StringBuilder sb, final List<TestRecord.Frame> frames) {
    sb.append("\"stackTrace\":[");
    for (int i = 0; i < frames.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }

      appendFrame(sb, frames.get(i));
    }

    sb.append(']');
  }

  private static void appendFrame(final StringBuilder sb, final TestRecord.Frame frame) {
    sb.append('{');
    appendString(sb, "className", frame.className());
    sb.append(',');
    appendString(sb, "methodName", frame.methodName());
    sb.append(',');
    appendString(sb, "fileName", frame.fileName());
    sb.append(",\"line\":").append(frame.line()).append('}');
  }

  // Left out entirely when absent, so the server reads it as missing rather than empty.
  private static void appendOptionalString(
      final StringBuilder sb, final String key, final String value) {
    if (value == null) {
      return;
    }

    sb.append(',');
    appendString(sb, key, value);
  }

  private static void appendString(final StringBuilder sb, final String key, final String value) {
    sb.append('"').append(key).append("\":\"");
    appendEscaped(sb, value);
    sb.append('"');
  }

  private static void appendEscaped(final StringBuilder sb, final String value) {
    for (int i = 0; i < value.length(); i++) {
      final char c = value.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        case '\b' -> sb.append("\\b");
        case '\f' -> sb.append("\\f");
        default -> appendPlainOrUnicode(sb, c);
      }
    }
  }

  private static void appendPlainOrUnicode(final StringBuilder sb, final char c) {
    if (c < 0x20) {
      sb.append("\\u%04x".formatted((int) c));
    } else {
      sb.append(c);
    }
  }
}
