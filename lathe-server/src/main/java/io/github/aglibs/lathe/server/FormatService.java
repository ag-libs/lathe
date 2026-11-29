package io.github.aglibs.lathe.server;

import io.github.aglibs.lathe.core.ExceptionUtil;
import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.LatheUri;
import io.github.aglibs.lathe.core.Stopwatch;
import io.github.aglibs.lathe.core.schema.FormatterSpec;
import io.github.aglibs.lathe.server.format.FormatEngine;
import io.github.aglibs.lathe.server.format.FormatEngines;
import io.github.aglibs.lathe.server.format.FormatTarget;
import io.github.aglibs.lathe.server.format.JavaFormatter;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.MessageType;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;

// Formats an open document: its text and what the formatter needs from the session (FormatTarget)
// are read on the loop, the format runs on this service's own thread, as an external command waits
// on its process, and the edits come back on the loop. Event-loop state: the formats in flight and
// whether a failure was already reported.
final class FormatService {

  private static final String JAVAC_PACKAGE = "com.sun.tools.javac.";

  private static final Logger LOG = Logger.getLogger(FormatService.class.getName());

  private final ServerEventLoop eventLoop;
  private final LatheLanguageClient client;
  private final WorkspaceState state;
  private final DocumentRegistry docs;
  private final Formatted onFormatted;
  // The workspace's formatter, null for none, and the spec it was built from, null when the
  // workspace names none: what says why there is no engine or why it failed, and what a reload
  // compares the style files with.
  private FormatEngine engine;
  private FormatterSpec spec;

  // Loop state like the rest: a format failure is reported to the user once, then only logged.
  private boolean formatFailureReported;
  // An editor told at initialize that Lathe does not format never asks it to: a formatter a reload
  // finds reaches that editor only after a restart.
  private boolean restartToFormat;
  // Formatting runs here, off the event loop: an external command waits on its process, a build
  // tool for up to a minute. One thread, so two formats never run a build in one module at once.
  private static final Duration STOP_WAIT = Duration.ofSeconds(10);

  private final ExecutorService formatThread =
      Executors.newSingleThreadExecutor(FormatService::newFormatThread);
  // The formats queued or running there, so close() can cancel them: the thread's shutdown drops
  // what is queued, and a caller would otherwise wait for an answer that cannot come.
  private final Set<CompletableFuture<List<TextEdit>>> formatsInFlight = new HashSet<>();

  FormatService(
      final ServerEventLoop eventLoop,
      final LatheLanguageClient client,
      final WorkspaceState state,
      final DocumentRegistry docs,
      final Formatted onFormatted) {
    this.eventLoop = eventLoop;
    this.client = client;
    this.state = state;
    this.docs = docs;
    this.onFormatted = onFormatted;
  }

  // The formatter the workspace style files name, resolved off the loop, before the first format.
  // A pinned spec may have no engine yet: a sync has not resolved its jars.
  void use(final FormatEngine engine, final FormatterSpec spec) {
    eventLoop.checkOnLoop();
    this.engine = engine;
    this.spec = spec;
  }

  void advertise(final boolean formatting) {
    eventLoop.checkOnLoop();
    restartToFormat = !formatting;
  }

  // A sync can change the formatter the style files name: format with the new one at once.
  void reloadStyle() {
    eventLoop.checkOnLoop();
    final FormatterSpec current = FormatEngines.workspaceSpec(state.root());
    if (Objects.equals(current, spec)) {
      return;
    }

    LOG.info(() -> "[format] style now names %s".formatted(describe(current)));
    use(current != null ? FormatEngines.forSpec(current, state.root()) : null, current);
    formatFailureReported = false;
    if (engine != null && restartToFormat) {
      client.showMessage(
          new MessageParams(
              MessageType.Warning,
              "Lathe: the formatter is now %s; restart Lathe to format with it."
                  .formatted(describe(current))));
    }
  }

  private static String describe(final FormatterSpec formatter) {
    if (formatter == null) {
      return LatheFlags.FORMATTER_NONE;
    }

    return formatter.version().isBlank()
        ? formatter.engine()
        : "%s %s".formatted(formatter.engine(), formatter.version());
  }

  // A formatter release built for a newer Java than the server's fails to load, and one older than
  // it fails on a javac internal the JDK no longer has: the JVM's text names class file versions or
  // a method, not the formatter or what to do about it.
  static String failureReason(final Throwable failure, final FormatterSpec spec) {
    final Throwable root = ExceptionUtil.rootCause(failure);
    if (root instanceof UnsupportedClassVersionError && spec != null) {
      return "formatter %s does not run on Java %d, the server's: declare a version that runs on it in %s, or set LATHE_JAVA_HOME to a newer JDK"
          .formatted(describe(spec), Runtime.version().feature(), LatheLayout.STYLE_SHARED_FILE);
    }

    if (missesJavacMember(root) && spec != null) {
      return "formatter %s does not support Java %d, the server's (%s): declare a release that does in %s, or set LATHE_JAVA_HOME to a JDK it supports"
          .formatted(
              describe(spec), Runtime.version().feature(), root, LatheLayout.STYLE_SHARED_FILE);
    }

    // Under an Error, its own message is a bare JVM detail; the exception wrapping it says what it
    // means (the formatter loader's "run the sync and restart" when javac's internals are closed).
    return Stream.iterate(failure, Objects::nonNull, Throwable::getCause)
        .filter(Exception.class::isInstance)
        .reduce((outer, inner) -> inner)
        .orElse(root)
        .getMessage();
  }

  // A method or field of javac's internals the formatter reads, which this JDK no longer has; a
  // missing member of a library the formatter brings is a clash on its classpath, which another JDK
  // does not fix.
  private static boolean missesJavacMember(final Throwable root) {
    return (root instanceof NoSuchMethodError || root instanceof NoSuchFieldError)
        && root.getMessage() != null
        && root.getMessage().contains(JAVAC_PACKAGE);
  }

  void close() {
    formatThread.shutdownNow();
    List.copyOf(formatsInFlight).forEach(format -> format.cancel(false));
  }

  // Off the loop, after close(): a running format stops its process and deletes its scratch file
  // only once its thread sees the interrupt, and the JVM may exit right after shutdown, leaving the
  // process running and the file in the user's sources. Bounded beyond FormatProcess's own wait
  // for a killed process, so a stuck format cannot hold up the exit.
  void awaitStopped() {
    try {
      if (!formatThread.awaitTermination(STOP_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
        LOG.warning(
            () ->
                "[shutdown] format thread still running after %dms"
                    .formatted(STOP_WAIT.toMillis()));
      }
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  // Told of a format that changed a document, with the text it formatted, on the loop: a pending
  // rename keeps the formatted text of its files.
  @FunctionalInterface
  interface Formatted {
    void accept(String uri, String content, List<TextEdit> edits);
  }

  private static Thread newFormatThread(final Runnable task) {
    final var thread = new Thread(task, "lathe-format");
    thread.setDaemon(true);
    return thread;
  }

  // The registry module owning the file, as a command formatter's %MODULE% names it: "." for the
  // root module.
  Optional<String> moduleRelOf(final Path file) {
    return state
        .registry()
        .moduleSourceFor(file)
        .map(state.layout()::moduleRel)
        .map(LatheLayout::displayedModule);
  }

  // No edits without a formatter.
  CompletableFuture<List<TextEdit>> formatFuture(final String uri) {
    eventLoop.checkOnLoop();
    final FormatEngine engine = this.engine;
    if (engine == null) {
      return CompletableFuture.completedFuture(List.of());
    }

    return formatDocument(uri, (content, target) -> JavaFormatter.format(engine, content, target));
  }

  // Only in-process engines format ranges; whole-file ones do not advertise the capability, so a
  // stray request gets no edits.
  CompletableFuture<List<TextEdit>> formatRangesFuture(final String uri, final List<Range> ranges) {
    eventLoop.checkOnLoop();
    final FormatEngine engine = this.engine;
    if (engine == null || !engine.formatsRanges()) {
      return CompletableFuture.completedFuture(List.of());
    }

    return formatDocument(
        uri, (content, target) -> JavaFormatter.formatRanges(engine, content, target, ranges));
  }

  // Why a workspace whose style files name `spec` (null for none) has no formatter: the agent's
  // refusal and, through the initialize capabilities, the editor's answer to a format request.
  // Only a pinned formatter whose jars are missing is one a sync can supply; "none" is the
  // project's own choice.
  static String unavailable(final FormatterSpec spec) {
    if (spec != null && LatheFlags.PINNED_FORMATTERS.contains(spec.engine())) {
      return "The project's formatter is not resolved: run `%s` (its output says why when it cannot resolve it)."
          .formatted(LatheLayout.SYNC_SCRIPT_COMMAND);
    }

    if (spec != null && LatheFlags.FORMATTER_NONE.equals(spec.engine())) {
      return "Formatting is off for this workspace: %s declares the engine none."
          .formatted(LatheLayout.STYLE_SHARED_FILE);
    }

    if (spec != null) {
      return "The formatter %s declares cannot run: engine %s is unknown, or a command engine has no command."
          .formatted(LatheLayout.STYLE_SHARED_FILE, spec.engine());
    }

    return "No formatter for this workspace: the project declares none. Declare one in %s to format here. On Maven, a Spotless Java step is found without it; on Gradle, name the formatter Spotless runs, as Lathe cannot read Spotless's settings there."
        .formatted(LatheLayout.STYLE_SHARED_FILE);
  }

  // For the agent, which must tell a failure from an already formatted file: a refusal that
  // carries the formatter's reason, or why there is no formatter.
  CompletableFuture<List<TextEdit>> formatOrRefuseFuture(final String uri) {
    eventLoop.checkOnLoop();
    final FormatEngine engine = this.engine;
    if (engine == null) {
      return CompletableFuture.failedFuture(FeatureAnswers.refused(unavailable(spec)));
    }

    return formatted(uri, (content, target) -> JavaFormatter.format(engine, content, target))
        .exceptionally(
            failure -> {
              throw FeatureAnswers.refused(
                  "Could not format %s: %s"
                      .formatted(LatheUri.toPath(uri).getFileName(), failureReason(failure, spec)));
            });
  }

  // Formats the open document's text, reporting the outcome once and answering no edits on a
  // failure.
  private CompletableFuture<List<TextEdit>> formatDocument(
      final String uri, final DocumentFormat format) {
    final var t = Stopwatch.start();
    return formatted(uri, format)
        .handle(
            (result, failure) -> {
              if (failure == null) {
                // Formatting is a synchronous request (format-on-save blocks the editor), so a
                // progress spinner would only paint after the edit; report the outcome once it is
                // done instead. Stay quiet when nothing changed, so saving an already-formatted
                // file does not nag.
                if (!result.isEmpty()) {
                  client.showMessage(
                      new MessageParams(
                          MessageType.Info, "Lathe: formatted in %dms".formatted(t.elapsedMs())));
                }

                return result;
              }

              final Throwable cause = ExceptionUtil.completionCause(failure);
              if (cause instanceof CancellationException) {
                LOG.fine(() -> "[format] %s cancelled: the server is closing".formatted(uri));
                return List.of();
              }

              LOG.log(
                  Level.SEVERE,
                  cause,
                  () -> "[format] %s failed %dms".formatted(uri, t.elapsedMs()));
              // Format-on-save would repeat the same failure (a formatter that cannot run on this
              // JDK, a file that does not parse) on every save; say why once, then only log.
              if (!formatFailureReported) {
                formatFailureReported = true;
                client.showMessage(
                    new MessageParams(
                        MessageType.Warning,
                        "Lathe: formatting failed: %s (further failures are only logged)"
                            .formatted(failureReason(cause, spec))));
              }

              return List.of();
            });
  }

  // The open document's text and its FormatTarget are read on the loop; the format runs on the
  // format thread, as an external command waits on its process; the result comes back on the loop,
  // where a pending rename hears of it.
  private CompletableFuture<List<TextEdit>> formatted(
      final String uri, final DocumentFormat format) {
    final var t = Stopwatch.start();
    final OpenDocument openFile = docs.get(uri);
    final String content = openFile != null ? openFile.content() : null;
    final FormatTarget target = formatTarget(LatheUri.toPath(uri));
    final CompletableFuture<List<TextEdit>> running =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return format.apply(content, target);
              } catch (final Exception e) {
                if (e instanceof InterruptedException) {
                  Thread.currentThread().interrupt();
                }

                throw ExceptionUtil.asCompletion(e);
              }
            },
            formatThread);
    formatsInFlight.add(running);
    return eventLoop
        .rejoin(running)
        .whenComplete((result, failure) -> formatsInFlight.remove(running))
        .thenApply(
            result -> {
              LOG.info(
                  () -> "[format] %s %dms edits=%d".formatted(uri, t.elapsedMs(), result.size()));
              if (!result.isEmpty()) {
                onFormatted.accept(uri, content, result);
              }

              return result;
            });
  }

  private FormatTarget formatTarget(final Path file) {
    return new FormatTarget(
        file, moduleRelOf(file).orElse("."), state.manifest().buildTool().orElse(null));
  }

  @FunctionalInterface
  private interface DocumentFormat {
    List<TextEdit> apply(String content, FormatTarget target) throws Exception;
  }
}
