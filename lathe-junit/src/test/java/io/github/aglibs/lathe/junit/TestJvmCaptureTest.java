package io.github.aglibs.lathe.junit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.core.LatheLayout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import org.junit.jupiter.api.Test;

final class TestJvmCaptureTest {

  private static final int JAVA_8_CLASS_FILE = 52;
  private static final int JAVA_17_CLASS_FILE = 61;

  @Test
  void featureVersion_oldAndNewSchemes_readTheFeatureRelease() {
    assertThat(TestJvmCapture.featureVersion("1.8")).isEqualTo(8);
    assertThat(TestJvmCapture.featureVersion("11"))
        .isEqualTo(11)
        .isLessThan(LatheLayout.MIN_JAVA_VERSION);
    assertThat(TestJvmCapture.featureVersion("17")).isEqualTo(LatheLayout.MIN_JAVA_VERSION);
    assertThat(TestJvmCapture.featureVersion("25")).isEqualTo(25);
  }

  // A failed capture leaves the tests running as usual, and one line in the build's test output
  // that says why the editor cannot run them.
  @Test
  void notCaptured_failure_printsOneLineNamingTheCauseAndWhere() {
    final var out = new ByteArrayOutputStream();
    final var err = new PrintStream(out, true, StandardCharsets.UTF_8);
    final var cause = new AccessDeniedException("/repo/.lathe/core/test-launch.json");

    TestJvmCapture.notCaptured(err, cause);

    assertThat(out.toString(StandardCharsets.UTF_8))
        .isEqualTo(
            "[lathe] test launch not captured: %s at %s%s"
                .formatted(cause, cause.getStackTrace()[0], System.lineSeparator()));
  }

  // Reporting the failure must not fail the tests either.
  @Test
  void notCaptured_causeWhoseToStringThrows_returnsQuietly() {
    final var out = new ByteArrayOutputStream();
    final var err = new PrintStream(out, true, StandardCharsets.UTF_8);
    final var cause =
        new IllegalStateException() {
          @Override
          public String toString() {
            throw new IllegalStateException("toString");
          }
        };

    TestJvmCapture.notCaptured(err, cause);

    assertThat(out.toString(StandardCharsets.UTF_8)).isEmpty();
  }

  // A test JVM older than Lathe's code loads the classes JUnit and Surefire find through their
  // service files; only the capture they lead to is Java 17.
  @Test
  void classFileVersion_entryPointsAndCapture_entryPointsLoadOnJava8() {
    assertThat(classFileVersion(CaptureLauncherSessionListener.class)).isEqualTo(JAVA_8_CLASS_FILE);
    assertThat(classFileVersion(CaptureOnlyPostDiscoveryFilter.class)).isEqualTo(JAVA_8_CLASS_FILE);
    assertThat(classFileVersion(LatheAgent.class)).isEqualTo(JAVA_8_CLASS_FILE);
    assertThat(classFileVersion(CaptureOnly.class)).isEqualTo(JAVA_8_CLASS_FILE);
    assertThat(classFileVersion(TestJvmCapture.class)).isEqualTo(JAVA_8_CLASS_FILE);
    assertThat(classFileVersion(SurefireCaptureProvider.class)).isEqualTo(JAVA_8_CLASS_FILE);
    assertThat(classFileVersion("LegacySurefireCaptureProvider")).isEqualTo(JAVA_8_CLASS_FILE);
    assertThat(classFileVersion(LaunchCapture.class)).isEqualTo(JAVA_17_CLASS_FILE);
  }

  private static int classFileVersion(final Class<?> type) {
    return classFileVersion(type.getSimpleName());
  }

  // The major version follows the 4-byte magic and the 2-byte minor version. By name, as the legacy
  // provider does not load here: this module has the newer Surefire's interface.
  private static int classFileVersion(final String simpleName) {
    try (final InputStream in =
        TestJvmCapture.class.getResourceAsStream("%s.class".formatted(simpleName))) {
      return ByteBuffer.wrap(in.readNBytes(8)).getShort(6);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
