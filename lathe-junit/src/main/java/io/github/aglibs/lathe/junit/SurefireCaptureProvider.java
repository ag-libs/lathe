package io.github.aglibs.lathe.junit;

import java.util.Collections;
import org.apache.maven.surefire.api.provider.AbstractProvider;
import org.apache.maven.surefire.api.provider.ProviderParameters;
import org.apache.maven.surefire.api.suite.RunResult;

// What Surefire runs in the test JVM of a capture-only build, in place of the provider that runs
// the tests: it captures the JVM's launch and is done. It knows no test framework, so it captures
// the launch of any, and no test can run. Surefire starts a JVM for each suite it is given: one,
// whatever the module's fork settings. Surefire before 3.0.0-M5 has another interface:
// LegacySurefireCaptureProvider.
public final class SurefireCaptureProvider extends AbstractProvider {

  // The constructor Surefire calls.
  public SurefireCaptureProvider(final ProviderParameters parameters) {}

  @Override
  public Iterable<Class<?>> getSuites() {
    return Collections.singletonList(SurefireCaptureProvider.class);
  }

  @Override
  public RunResult invoke(final Object forkTestSet) {
    TestJvmCapture.capture();
    return RunResult.noTestsRun();
  }
}
