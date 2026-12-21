package io.github.aglibs.lathe.junit;

import java.util.Collections;
import org.apache.maven.surefire.providerapi.AbstractProvider;
import org.apache.maven.surefire.providerapi.ProviderParameters;
import org.apache.maven.surefire.suite.RunResult;

// lathe-junit's SurefireCaptureProvider for Surefire before 3.0.0-M5, whose provider interface has
// other packages. In a module of its own, as Maven resolves one version of surefire-api for each;
// lathe-junit's jar packs it in.
public final class LegacySurefireCaptureProvider extends AbstractProvider {

  // The constructor Surefire calls.
  public LegacySurefireCaptureProvider(final ProviderParameters parameters) {}

  @Override
  public Iterable<Class<?>> getSuites() {
    return Collections.singletonList(LegacySurefireCaptureProvider.class);
  }

  // By name: lathe-junit depends on this module, so this module cannot depend on it.
  @Override
  public RunResult invoke(final Object forkTestSet) {
    try {
      Class.forName("io.github.aglibs.lathe.junit.TestJvmCapture")
          .getDeclaredMethod("capture")
          .invoke(null);
    } catch (final ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }

    return RunResult.noTestsRun();
  }
}
