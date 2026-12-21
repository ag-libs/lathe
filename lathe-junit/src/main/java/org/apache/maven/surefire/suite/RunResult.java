package org.apache.maven.surefire.suite;

// A stand-in for the class of surefire-api before 3.0.0-M5, only what LegacySurefireCaptureProvider
// compiles against. Never in the jar (see pom.xml): the test JVM has the real one.
public class RunResult {

  public static RunResult noTestsRun() {
    throw new UnsupportedOperationException();
  }
}
