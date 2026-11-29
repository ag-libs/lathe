package io.github.aglibs.lathe.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.schema.FormatterSpec;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

class FormatServiceTest {

  private static final FormatterSpec GOOGLE =
      new FormatterSpec("google", List.of(), "1.24.0", Map.of(), List.of());
  private static final String GONE_METHOD =
      "'java.util.Queue com.sun.tools.javac.util.Log$DeferredDiagnosticHandler.getDiagnostics()'";

  // google-java-format 1.24.0 on JDK 25 calls a javac method JDK 25 removed: the reason names the
  // formatter, the JDK and the way out, not only the missing method.
  @Test
  void failureReason_formatterOlderThanTheJdk_namesTheFormatterAndTheWayOut() {
    final var failure =
        new CompletionException(
            new IllegalStateException(
                "com.google.googlejavaformat.java.Formatter does not support Java 25",
                new NoSuchMethodError(GONE_METHOD)));

    assertThat(FormatService.failureReason(failure, GOOGLE))
        .startsWith(
            "formatter google 1.24.0 does not support Java %d, the server's (java.lang.NoSuchMethodError: %s): declare a release that does in %s"
                .formatted(
                    Runtime.version().feature(), GONE_METHOD, LatheLayout.STYLE_SHARED_FILE));
  }

  // A library the formatter brings, missing a method its other jars call, is a classpath clash
  // another JDK does not fix: the reason is the loader's, not the JDK advice.
  @Test
  void failureReason_libraryMemberMissing_keepsTheWrappersMessage() {
    final var failure =
        new CompletionException(
            new IllegalStateException(
                "com.google.googlejavaformat.java.Formatter does not support Java 25",
                new NoSuchMethodError(
                    "'java.util.stream.Collector com.google.common.collect.ImmutableList.toImmutableList()'")));

    assertThat(FormatService.failureReason(failure, GOOGLE))
        .isEqualTo("com.google.googlejavaformat.java.Formatter does not support Java 25");
  }

  // Any other Error keeps the message of the exception wrapping it, which says what it means.
  @Test
  void failureReason_otherErrorUnderAWrapper_keepsTheWrappersMessage() {
    final var failure =
        new CompletionException(
            new IllegalStateException(
                "Formatter cannot access javac; run `.lathe/lathe-sync.sh` and restart the server",
                new IllegalAccessError("module jdk.compiler does not export")));

    assertThat(FormatService.failureReason(failure, GOOGLE))
        .startsWith("Formatter cannot access javac; run `.lathe/lathe-sync.sh`");
  }

  // A formatter's own exception, a syntax error say, is the reason as it is.
  @Test
  void failureReason_formatterException_isItsMessage() {
    final var failure =
        new CompletionException(new IllegalArgumentException("1:7: error: <identifier> expected"));

    assertThat(FormatService.failureReason(failure, GOOGLE))
        .isEqualTo("1:7: error: <identifier> expected");
  }
}
