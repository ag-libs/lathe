package io.github.aglibs.lathe.junit;

import java.util.Collections;
import org.apache.maven.surefire.providerapi.AbstractProvider;
import org.apache.maven.surefire.providerapi.ProviderParameters;
import org.apache.maven.surefire.suite.RunResult;

// SurefireCaptureProvider for Surefire before 3.0.0-M5, whose provider interface has other
// packages. Compiled against stand-ins in this module, as Maven resolves one version of
// surefire-api.
public final class LegacySurefireCaptureProvider extends AbstractProvider {

  // The constructor Surefire calls.
  public LegacySurefireCaptureProvider(final ProviderParameters parameters) {}

  @Override
  public Iterable<Class<?>> getSuites() {
    return Collections.singletonList(LegacySurefireCaptureProvider.class);
  }

  @Override
  public RunResult invoke(final Object forkTestSet) {
    TestJvmCapture.capture();
    return RunResult.noTestsRun();
  }
}
