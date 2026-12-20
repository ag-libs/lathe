package io.github.aglibs.lathe.maven;

import io.github.aglibs.lathe.core.LatheLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Plugin;
import org.apache.maven.project.MavenProject;

// Whether Surefire runs a module's tests on the JUnit Platform, the only provider a capture works
// on: its JUnit 4, JUnit 3 and TestNG providers load no lathe-junit, so a capture-only run would
// run the tests for real and record nothing. Follows Surefire's own choice of provider.
final class SurefireCapture {

  private static final String SUREFIRE_PLUGIN = "org.apache.maven.plugins:maven-surefire-plugin";
  private static final String PLATFORM_PROVIDER = "surefire-junit-platform";
  // The platform provider JUnit itself shipped for Surefire before 2.22.
  private static final String LEGACY_PLATFORM_PROVIDER = "junit-platform-surefire-provider";
  // The providers a build can name itself, as the plugin's dependency, in place of Surefire's pick.
  private static final Set<String> PROVIDERS =
      Set.of(
          PLATFORM_PROVIDER,
          LEGACY_PLATFORM_PROVIDER,
          "surefire-junit3",
          "surefire-junit4",
          "surefire-junit47",
          "surefire-testng");
  // Where Surefire's choice changed. It knows the platform since 2.22.0, and looked only for the
  // engine among the module's own dependencies until 3.0.0-M4; 3.0.0-M5 put the platform before
  // TestNG and gave the platform runner's modules to JUnit 4; 3.6.0 runs everything on the
  // platform.
  private static final String KNOWS_PLATFORM = "2.22.0";
  private static final String LOOKS_FOR_COMMONS = "3.0.0-M4";
  private static final String PLATFORM_BEFORE_TESTNG = "3.0.0-M5";
  private static final String PLATFORM_ONLY = "3.6.0-M1";
  private static final String PLATFORM_COMMONS = "org.junit.platform:junit-platform-commons";
  private static final String PLATFORM_ENGINE = "org.junit.platform:junit-platform-engine";
  private static final Set<String> ENGINE_GROUPS =
      Set.of("org.junit.platform", "org.junit.jupiter", "org.junit.vintage");
  // The JUnit 4 runner that starts the platform itself: Surefire takes a JUnit 4 provider with it.
  private static final String PLATFORM_RUNNER = "org.junit.platform:junit-platform-runner";
  private static final String TESTNG = "org.testng:testng";
  private static final String JUNIT_4 = "junit:junit";
  // Surefire's older switch: a POM that sets <skipTests> itself would win over that property.
  private static final String SKIP_PROPERTY = "maven.test.skip.exec";

  private SurefireCapture() {}

  // Whether a capture-only run records the module's launch without running its tests.
  static boolean captures(final MavenProject project) {
    final Plugin surefire = project.getPlugin(SUREFIRE_PLUGIN);
    return surefire == null || runsOnPlatform(surefire, dependencies(project));
  }

  // Why it does not, for a module that has tests: one without test classes, or without a test
  // framework, has nothing to say (a parent POM often gives every module JUnit).
  static Optional<String> reason(final MavenProject project) {
    if (!Files.isDirectory(Path.of(project.getBuild().getTestOutputDirectory()))) {
      return Optional.empty();
    }

    final Set<String> dependencies = dependencies(project);
    if (dependencies.contains(TESTNG)) {
      return Optional.of("Lathe runs JUnit Platform tests only, not TestNG");
    }

    return dependencies.contains(JUNIT_4)
        ? Optional.of(
            "JUnit 4 tests need `org.junit.vintage:%s` as a test dependency and maven-surefire-plugin 2.22.0 or newer, or maven-surefire-plugin 3.6.0 or newer alone"
                .formatted(LatheLayout.JUNIT_VINTAGE_ENGINE))
        : Optional.empty();
  }

  static void skipTests(final MavenProject project) {
    project.getProperties().setProperty(SKIP_PROPERTY, "true");
  }

  private static Set<String> dependencies(final MavenProject project) {
    return project.getArtifacts().stream()
        .map(ReactorProjects::ga)
        .collect(Collectors.toUnmodifiableSet());
  }

  private static boolean runsOnPlatform(final Plugin surefire, final Set<String> dependencies) {
    final List<String> named =
        surefire.getDependencies().stream()
            .map(Dependency::getArtifactId)
            .filter(PROVIDERS::contains)
            .toList();
    if (!named.isEmpty()) {
      // Surefire runs every provider named. One beside the platform's still runs its tests for
      // real: skipping them would lose the platform tests' launch, which the editor needs.
      return named.contains(PLATFORM_PROVIDER) || named.contains(LEGACY_PLATFORM_PROVIDER);
    }

    // Maven has put a version in every plugin by now; one without is taken as capturing, as a
    // needless skip loses a launch the editor needs.
    if (surefire.getVersion() == null) {
      return true;
    }

    final var version = new ComparableVersion(surefire.getVersion());
    if (!isOlder(version, PLATFORM_ONLY)) {
      return true;
    }

    final boolean platformFirst = !isOlder(version, PLATFORM_BEFORE_TESTNG);
    if (isOlder(version, KNOWS_PLATFORM)
        || dependencies.contains(platformFirst ? PLATFORM_RUNNER : TESTNG)) {
      return false;
    }

    return isOlder(version, LOOKS_FOR_COMMONS)
        ? dependencies.contains(PLATFORM_ENGINE)
        : dependencies.contains(PLATFORM_COMMONS) || bringsEngine(surefire);
  }

  // An engine among the plugin's dependencies, itself or as Jupiter or Vintage, which bring it.
  private static boolean bringsEngine(final Plugin surefire) {
    return surefire.getDependencies().stream()
        .anyMatch(dependency -> ENGINE_GROUPS.contains(dependency.getGroupId()));
  }

  private static boolean isOlder(final ComparableVersion version, final String other) {
    return version.compareTo(new ComparableVersion(other)) < 0;
  }
}
