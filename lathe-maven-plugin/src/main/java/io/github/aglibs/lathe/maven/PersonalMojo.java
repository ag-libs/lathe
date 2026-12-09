package io.github.aglibs.lathe.maven;

import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.Platform;
import io.github.aglibs.lathe.install.PluginProps;
import io.github.aglibs.lathe.install.SyncException;
import io.github.aglibs.lathe.install.maven.MavenArtifactResolver;
import java.nio.file.Path;
import java.util.List;
import javax.inject.Inject;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.RepositorySystem;

/**
 * Sets the project up for Lathe without changing it: fetches the jars that bring Lathe into its
 * builds from the command line and prints the first build that uses them. Run with {@code -N} at
 * the build's root. A client reads the jars from {@link LatheLayout#bootstrapLibDir(String)}.
 */
@SuppressWarnings("unused")
@Mojo(name = LatheLayout.Maven.PERSONAL_GOAL, aggregator = true, threadSafe = true)
public final class PersonalMojo extends AbstractMojo {

  @Inject private RepositorySystem repositorySystem;

  @Parameter(defaultValue = "${session}", readonly = true, required = true)
  private MavenSession session;

  @Override
  public void execute() throws MojoExecutionException, MojoFailureException {
    final MavenProject root = session.getTopLevelProject();
    final Path rootDir = root.getBasedir().toPath();
    if (!ReactorProjects.isReactorRootBuild(session)) {
      throw new MojoFailureException(PersonalSetup.notRoot(rootDir));
    }

    final String version = PluginProps.version();
    final List<Path> jars;
    try {
      if (LatheRegistration.registersLathe(session)) {
        throw new MojoFailureException(PersonalSetup.registered());
      }

      jars =
          PersonalSetup.fetch(
              new MavenArtifactResolver(
                  repositorySystem,
                  session.getRepositorySession(),
                  root.getRemotePluginRepositories()),
              version,
              LatheLayout.bootstrapLibDir(version));
    } catch (final SyncException e) {
      throw new MojoExecutionException(e.getMessage(), e);
    }

    getLog().info("[personal] Lathe %s fetched; run the first build:".formatted(version));
    getLog().info(PersonalSetup.firstBuild(rootDir, jars, Platform.WINDOWS));
  }
}
