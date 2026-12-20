package io.github.aglibs.lathe.maven;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.model.Build;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Plugin;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SurefireCaptureTest {

  private static final String COMMONS = "org.junit.platform:junit-platform-commons";
  private static final String ENGINE = "org.junit.platform:junit-platform-engine";
  private static final String JUNIT_4 = "junit:junit";
  private static final String TESTNG = "org.testng:testng";

  @TempDir Path dir;

  private Path testClasses;

  @BeforeEach
  void createTestClasses() throws Exception {
    testClasses = Files.createDirectories(dir.resolve("test-classes"));
  }

  @Test
  void captures_junitPlatformTests_true() {
    assertThat(SurefireCapture.captures(project("3.5.6", COMMONS, ENGINE))).isTrue();
    assertThat(SurefireCapture.captures(project("2.22.2", COMMONS, ENGINE, JUNIT_4))).isTrue();
  }

  @Test
  void captures_junit4OrTestNgWithoutThePlatform_onlyFromSurefire36() {
    for (final String framework : List.of(JUNIT_4, TESTNG)) {
      assertThat(SurefireCapture.captures(project("3.5.6", framework))).as(framework).isFalse();
      assertThat(SurefireCapture.captures(project("3.6.0-M1", framework))).as(framework).isTrue();
      assertThat(SurefireCapture.captures(project("3.6.1", framework))).as(framework).isTrue();
    }
  }

  // Surefire knows the platform since 2.22.0.
  @Test
  void captures_platformOnAnOldSurefire_false() {
    assertThat(SurefireCapture.captures(project("2.12.4", COMMONS, ENGINE, JUNIT_4))).isFalse();
    assertThat(SurefireCapture.captures(project("2.22.0", COMMONS, ENGINE, JUNIT_4))).isTrue();
  }

  @Test
  void captures_jupiterApiWithoutAnEngine_onlyWhereSurefireLooksForCommons() {
    assertThat(SurefireCapture.captures(project("3.0.0-M3", COMMONS, JUNIT_4))).isFalse();
    assertThat(SurefireCapture.captures(project("3.0.0-M4", COMMONS, JUNIT_4))).isTrue();
  }

  @Test
  void captures_testNgBesideThePlatform_onlyWhereThePlatformIsFirst() {
    assertThat(SurefireCapture.captures(project("3.0.0-M4", COMMONS, ENGINE, TESTNG))).isFalse();
    assertThat(SurefireCapture.captures(project("3.0.0-M5", COMMONS, ENGINE, TESTNG))).isTrue();
  }

  // JUnit 4's @RunWith(JUnitPlatform.class): Surefire takes its JUnit 4 provider from 3.0.0-M5 on.
  @Test
  void captures_platformRunner_onlyBeforeSurefireGivesItToJunit4() {
    final String runner = "org.junit.platform:junit-platform-runner";

    assertThat(SurefireCapture.captures(project("2.22.2", COMMONS, ENGINE, runner))).isTrue();
    assertThat(SurefireCapture.captures(project("3.5.6", COMMONS, ENGINE, runner))).isFalse();
  }

  @Test
  void captures_providerNamedByTheBuild_decides() {
    final String providers = "org.apache.maven.surefire";
    final MavenProject junit47 = project("3.6.1", COMMONS, ENGINE, JUNIT_4);
    addPluginDependency(junit47, providers, "surefire-junit47");
    final MavenProject mixed = project("3.5.6", COMMONS, ENGINE, TESTNG);
    addPluginDependency(mixed, providers, "surefire-testng");
    addPluginDependency(mixed, providers, "surefire-junit-platform");
    final MavenProject legacy = project("2.19.1", COMMONS, ENGINE);
    addPluginDependency(legacy, "org.junit.platform", "junit-platform-surefire-provider");

    assertThat(SurefireCapture.captures(junit47)).isFalse();
    assertThat(SurefireCapture.captures(mixed)).isTrue();
    assertThat(SurefireCapture.captures(legacy)).isTrue();
  }

  @Test
  void captures_engineAmongThePluginsDependencies_onlyWhereSurefireLooksThere() {
    final MavenProject recent = project("3.5.6", JUNIT_4);
    addPluginDependency(recent, "org.junit.vintage", "junit-vintage-engine");
    final MavenProject older = project("2.22.2", JUNIT_4);
    addPluginDependency(older, "org.junit.vintage", "junit-vintage-engine");

    assertThat(SurefireCapture.captures(recent)).isTrue();
    assertThat(SurefireCapture.captures(older)).isFalse();
  }

  @Test
  void captures_noSurefire_true() {
    final MavenProject project = project("3.5.6", JUNIT_4);
    project.getBuild().getPlugins().clear();
    project.getBuild().flushPluginMap();

    assertThat(SurefireCapture.captures(project)).isTrue();
  }

  @Test
  void reason_moduleWithTests_namesTheFramework() {
    assertThat(SurefireCapture.reason(project("3.5.6", JUNIT_4)))
        .hasValueSatisfying(
            reason -> assertThat(reason).contains("org.junit.vintage:junit-vintage-engine"));
    assertThat(SurefireCapture.reason(project("3.5.6", TESTNG)))
        .hasValueSatisfying(reason -> assertThat(reason).contains("not TestNG"));
  }

  @Test
  void reason_noFrameworkOrNoTestClasses_empty() throws Exception {
    assertThat(SurefireCapture.reason(project("3.5.6"))).isEmpty();

    Files.delete(testClasses);

    assertThat(SurefireCapture.reason(project("3.5.6", JUNIT_4))).isEmpty();
  }

  // dependencies: groupId:artifactId of each resolved test dependency.
  private MavenProject project(final String surefireVersion, final String... dependencies) {
    final var surefire = new Plugin();
    surefire.setGroupId("org.apache.maven.plugins");
    surefire.setArtifactId("maven-surefire-plugin");
    surefire.setVersion(surefireVersion);
    final var build = new Build();
    build.setTestOutputDirectory(testClasses.toString());
    build.addPlugin(surefire);
    final var project = new MavenProject();
    project.setBuild(build);
    project.setResolvedArtifacts(
        Arrays.stream(dependencies)
            .map(SurefireCaptureTest::artifact)
            .collect(Collectors.toUnmodifiableSet()));
    project.setArtifactFilter(artifact -> true);
    return project;
  }

  private static DefaultArtifact artifact(final String coordinates) {
    final String[] parts = coordinates.split(":");
    return new DefaultArtifact(parts[0], parts[1], "1.0", "test", "jar", "", null);
  }

  private static void addPluginDependency(
      final MavenProject project, final String groupId, final String artifactId) {
    final var dependency = new Dependency();
    dependency.setGroupId(groupId);
    dependency.setArtifactId(artifactId);
    project.getBuild().getPlugins().get(0).addDependency(dependency);
  }
}
