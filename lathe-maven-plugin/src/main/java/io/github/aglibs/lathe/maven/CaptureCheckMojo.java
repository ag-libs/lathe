package io.github.aglibs.lathe.maven;

import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

// In a capture-only build, before the tests: turns the test run off in a module whose tests
// Surefire would run for real while nothing captures their launch. A goal, as which provider
// Surefire takes follows from the resolved dependencies, which the extension does not have yet.
@SuppressWarnings("unused")
@Mojo(
    name = LatheLayout.Maven.CAPTURE_CHECK_GOAL,
    defaultPhase = LifecyclePhase.PROCESS_TEST_CLASSES,
    requiresDependencyResolution = ResolutionScope.TEST,
    threadSafe = true)
public final class CaptureCheckMojo extends AbstractMojo {

  @Parameter(defaultValue = "${project}", readonly = true, required = true)
  private MavenProject project;

  @Override
  public void execute() {
    if (!LatheFlags.isCaptureOnly()
        || LatheFlags.isDisabled()
        || SurefireCapture.captures(project)) {
      return;
    }

    SurefireCapture.skipTests(project);
    SurefireCapture.reason(project)
        .ifPresent(
            reason ->
                getLog()
                    .info(
                        "[capture] %s tests not run and their launch not recorded: %s"
                            .formatted(project.getArtifactId(), reason)));
  }
}
