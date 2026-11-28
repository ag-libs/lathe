package io.github.aglibs.lathe.maven;

import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.install.SyncException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.codehaus.plexus.languages.java.jpms.LocationManager;

// Rewrites one module's main-launch.json once its reactor dependencies have compiled. lathe:sync
// writes every module's at the reactor root, which builds first: after a clean, no sibling has a
// module-info.class yet, so a modular main's reactor dependencies land on the class path and the
// launch fails to resolve its boot layer. Per module, the reactor order has built them by now.
@SuppressWarnings("unused")
@Mojo(
    name = LatheLayout.Maven.MAIN_LAUNCH_GOAL,
    defaultPhase = LifecyclePhase.PROCESS_CLASSES,
    requiresDependencyResolution = ResolutionScope.RUNTIME,
    threadSafe = true)
public final class MainLaunchMojo extends AbstractMojo {

  @Parameter(defaultValue = "${session}", readonly = true, required = true)
  private MavenSession session;

  @Override
  public void execute() throws MojoExecutionException {
    if (LatheFlags.isDisabled() || !ReactorProjects.isReactorRootBuild(session)) {
      return;
    }

    final var workspaceRoot = session.getTopLevelProject().getBasedir().toPath();
    if (ReactorProjects.escapesReactorRoot(workspaceRoot, session.getCurrentProject())) {
      return;
    }

    try {
      new MavenMainLaunch(
              new LocationManager(), ReactorProjects.reactorOutputDirs(session.getProjects()))
          .write(workspaceRoot, session.getCurrentProject());
    } catch (final SyncException e) {
      throw new MojoExecutionException(e.getMessage(), e);
    }
  }
}
