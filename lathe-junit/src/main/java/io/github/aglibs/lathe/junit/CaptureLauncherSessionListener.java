package io.github.aglibs.lathe.junit;

import io.github.aglibs.lathe.core.LatheFlags;
import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

// The entry point JUnit loads in every test JVM, so it is compiled for Java 8 (see pom.xml): a
// test JVM older than Lathe's code loads it, captures nothing, and runs its tests as usual.
public final class CaptureLauncherSessionListener implements LauncherSessionListener {

  @Override
  public void launcherSessionOpened(final LauncherSession session) {
    try {
      // Before the capture: an old test JVM captures nothing, but still skips its tests.
      if (CaptureOnly.requested() && CaptureOnly.dryRunSupported()) {
        System.setProperty(LatheFlags.JUNIT_DRY_RUN, "true");
      }
    } catch (final Throwable e) {
      // As a failed capture: it must never change the user's test result.
      TestJvmCapture.notCaptured(System.err, e);
      return;
    }

    TestJvmCapture.capture();
  }
}
