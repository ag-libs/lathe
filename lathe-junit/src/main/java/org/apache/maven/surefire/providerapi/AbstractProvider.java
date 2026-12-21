package org.apache.maven.surefire.providerapi;

// A stand-in for the class of surefire-api before 3.0.0-M5, only what LegacySurefireCaptureProvider
// compiles against. Never in the jar (see pom.xml): the test JVM has the real one.
public abstract class AbstractProvider implements SurefireProvider {

  @Override
  public void cancel() {}
}
