package io.github.aglibs.lathe.maven.extension;

import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.validcheck.ValidCheck;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.InputLocation;
import org.apache.maven.model.InputSource;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Mutates a resolved {@link MavenProject} model in memory to add the Lathe build wiring the user
 * would otherwise hand-edit into the POM. Extension-wins: a stale Lathe version is overwritten so
 * the effective build always matches the registered extension version.
 */
final class LatheModelInjector {

  private static final Logger LOG = LoggerFactory.getLogger(LatheModelInjector.class);
  private static final String COMPILER_ARTIFACT_ID = "lathe-compiler";
  private static final String PLUGIN_ARTIFACT_ID = "lathe-maven-plugin";
  private static final String COMPILER_ID = "lathe";
  private static final String MAVEN_COMPILER_ID_PROPERTY = "maven.compiler.compilerId";
  private static final String SUREFIRE_PLUGIN_ARTIFACT_ID = "maven-surefire-plugin";
  // The providers a build can name itself, as Surefire's dependencies, by artifactId: Surefire runs
  // each one named.
  private static final Set<String> SUREFIRE_PROVIDERS =
      Set.of(
          "surefire-junit3",
          "surefire-junit4",
          "surefire-junit47",
          "surefire-junit-platform",
          "surefire-testng",
          "junit-platform-surefire-provider");
  // How Surefire runs lathe-junit's provider: no test runs, which must not fail the build; every
  // test class is selected, whatever the module's includes and excludes, as Surefire starts no JVM
  // without one; and it starts one JVM of its own. That last also keeps Surefire from asking the
  // provider for its suites inside Maven, which 2.12 does through another method signature.
  private static final List<SurefireSetting> CAPTURE_SETTINGS =
      List.of(
          new SurefireSetting("failIfNoTests", "failIfNoTests", "false"),
          new SurefireSetting("failIfNoSpecifiedTests", "surefire.failIfNoSpecifiedTests", "false"),
          new SurefireSetting("test", "test", "*"),
          new SurefireSetting("forkCount", "forkCount", "1"),
          new SurefireSetting("reuseForks", "reuseForks", "true"),
          new SurefireSetting("forkMode", "forkMode", "once"));
  private static final String INIT_GOAL = "init";
  private static final String INIT_EXECUTION_ID = "lathe-init";
  private static final String SYNC_EXECUTION_ID = "lathe-sync";
  private static final String MAIN_LAUNCH_EXECUTION_ID = "lathe-main-launch";
  // The model's key for where a plugin's <version> was declared.
  private static final String VERSION_KEY = "version";
  private static final String MAVEN_PLUGINS_GROUP_ID = "org.apache.maven.plugins";
  private static final String CHECKSTYLE_PLUGIN_ARTIFACT_ID = "maven-checkstyle-plugin";
  private static final String NOHTTP_GROUP_ID = "io.spring.nohttp";
  private static final String NOHTTP_ARTIFACT_ID = "nohttp-checkstyle";
  private static final String EXCLUDES = "excludes";
  // The property maven-checkstyle-plugin reads its excludes from when no element sets them.
  private static final String EXCLUDES_PROPERTY = "checkstyle.excludes";
  private static final String LATHE_EXCLUDE = "**/%s/**".formatted(LatheLayout.LATHE_DIR);
  // Excludes that already keep the whole of .lathe/ out; one naming only part of it does not.
  private static final Set<String> LATHE_EXCLUDES =
      Set.of(LATHE_EXCLUDE, "%s/*".formatted(LATHE_EXCLUDE), "%s/".formatted(LATHE_EXCLUDE));

  private final String version;
  // One injector serves a build: a build declaring the extension in every module says so once.
  private boolean extensionsTurnedOff;
  private boolean nohttpExcluded;

  LatheModelInjector(final String version) {
    this.version = version;
  }

  // Per-project injection: the compiler shim, its tree scopes, the capture dependency, and the
  // module's main launch. Only where Maven compiles: it has already put the compiler plugin, at the
  // project's version, in every module whose packaging compiles. A pom module has none, and one
  // created without a version would make Maven look up the newest plugin online on every build.
  void injectProject(final MavenProject project) {
    excludeLatheFromNohttp(project);
    compilerPlugin(project)
        .ifPresent(
            compiler -> {
              injectCompilerShim(project, compiler);
              injectTreeScopes(project);
              injectCaptureDependency(project);
              injectMainLaunch(project);
            });
  }

  // nohttp's checkstyle execution scans the whole project directory, and from the second build on
  // .lathe/ holds mirrored files with http:// URLs (a copied SBOM), so every sync after the first
  // fails (WS-40). Maven has merged the plugin's configuration into each execution's by now, so
  // each execution's own is edited; the plugin's too, for a goal run from the command line
  // (default-cli). Every execution of a plugin that runs nohttp gets the exclude: one that checks
  // style over src/ never reaches .lathe/, so it changes nothing there. Any project, not only one
  // that compiles: a parent pom can carry the check.
  void excludeLatheFromNohttp(final MavenProject project) {
    final Optional<Plugin> checkstyle =
        findPlugin(project, MAVEN_PLUGINS_GROUP_ID, CHECKSTYLE_PLUGIN_ARTIFACT_ID);
    if (checkstyle.isEmpty() || !runsNohttp(checkstyle.get())) {
      return;
    }

    final String inherited = inheritedExcludes(project);
    boolean excluded =
        checkstyle.get().getConfiguration() instanceof final Xpp3Dom pluginConfiguration
            && excludeLathe(pluginConfiguration, inherited);
    for (final PluginExecution execution : checkstyle.get().getExecutions()) {
      if (execution.getConfiguration() instanceof final Xpp3Dom configuration) {
        excluded |= excludeLathe(configuration, inherited);
      }
    }

    if (excluded && !nohttpExcluded) {
      nohttpExcluded = true;
      LOG.info(
          "[setup] {} excluded from the nohttp check, which scans the whole project",
          LATHE_EXCLUDE);
    }
  }

  private static boolean runsNohttp(final Plugin checkstyle) {
    return checkstyle.getDependencies().stream()
        .anyMatch(
            dependency ->
                NOHTTP_GROUP_ID.equals(dependency.getGroupId())
                    && NOHTTP_ARTIFACT_ID.equals(dependency.getArtifactId()));
  }

  // The excludes a configuration without its own element takes from the checkstyle.excludes
  // property: a -D one (Maven sets those as system properties too), else the project's. An element
  // Lathe adds would hide the property, so it starts from that value.
  private static String inheritedExcludes(final MavenProject project) {
    final String fromCommandLine = System.getProperty(EXCLUDES_PROPERTY);
    return fromCommandLine != null
        ? fromCommandLine
        : project.getProperties().getProperty(EXCLUDES_PROPERTY);
  }

  // Whether it changed the configuration: an execution whose excludes already name .lathe/ keeps
  // them, so a second pass changes nothing.
  private static boolean excludeLathe(final Xpp3Dom configuration, final String inherited) {
    final Xpp3Dom excludes = configuration.getChild(EXCLUDES);
    if (excludes == null) {
      final var added = new Xpp3Dom(EXCLUDES);
      added.setValue(withLathe(inherited));
      configuration.addChild(added);
      return true;
    }

    final String value = excludes.getValue();
    if (value != null
        && Arrays.stream(value.split(",")).map(String::trim).anyMatch(LATHE_EXCLUDES::contains)) {
      return false;
    }

    excludes.setValue(withLathe(value));
    return true;
  }

  private static String withLathe(final String excludes) {
    return excludes == null || excludes.isBlank()
        ? LATHE_EXCLUDE
        : "%s,%s".formatted(excludes, LATHE_EXCLUDE);
  }

  static Optional<Plugin> compilerPlugin(final MavenProject project) {
    return findPlugin(
        project,
        LatheLayout.Maven.MAVEN_COMPILER_PLUGIN_GROUP_ID,
        LatheLayout.Maven.MAVEN_COMPILER_PLUGIN_ARTIFACT_ID);
  }

  void injectCompilerShim(final MavenProject project, final Plugin compiler) {
    // A plugin loaded as a build extension gets its class realm while Maven reads the projects,
    // before this adds lathe-compiler, so the build would fail with "No such compiler 'lathe'"
    // (WS-41). The compiler plugin contributes nothing as an extension: load it as a plain plugin,
    // whose realm Maven builds when it first runs, with lathe-compiler in it.
    if (compiler.isExtensions()) {
      compiler.setExtensions(false);
      if (!extensionsTurnedOff) {
        extensionsTurnedOff = true;
        LOG.info(
            "[setup] maven-compiler-plugin loaded as a plain plugin, not a build extension,"
                + " so its realm holds the lathe compiler");
      }
    }

    putLatheDependency(compiler.getDependencies(), COMPILER_ARTIFACT_ID, null);
    // The compiler is selected via the property, not a <compilerId> config node: a node added in
    // afterProjectsRead does not reach the default compile executions (lathe-maven-extension.md
    // §9).
    project.getProperties().setProperty(MAVEN_COMPILER_ID_PROPERTY, COMPILER_ID);
  }

  // The shim names a .lathe/ tree by scope, not by the output directory's leaf: tell it which
  // scope each of this project's output directories compiles, and the build directory it is in. A
  // compile failure the shim marked in an earlier build, in a daemon that outlives it (mvnd), is
  // cleared: only this build's count.
  void injectTreeScopes(final MavenProject project) {
    System.clearProperty(
        LatheLayout.Maven.compileFailedProperty(project.getBuild().getOutputDirectory()));
    System.clearProperty(
        LatheLayout.Maven.compileFailedProperty(project.getBuild().getTestOutputDirectory()));
    System.setProperty(
        LatheLayout.Maven.treeProperty(project.getBuild().getOutputDirectory()),
        LatheLayout.CLASSES_DIR);
    System.setProperty(
        LatheLayout.Maven.treeProperty(project.getBuild().getTestOutputDirectory()),
        LatheLayout.TEST_CLASSES_DIR);
    final String buildDir = project.getBuild().getDirectory();
    if (buildDir == null) {
      return;
    }

    System.setProperty(
        LatheLayout.Maven.buildDirProperty(project.getBuild().getOutputDirectory()), buildDir);
    System.setProperty(
        LatheLayout.Maven.buildDirProperty(project.getBuild().getTestOutputDirectory()), buildDir);
  }

  void injectCaptureDependency(final MavenProject project) {
    putLatheDependency(project.getDependencies(), LatheLayout.JUNIT_ARTIFACT_ID, "test");
  }

  // In a capture-only build, Surefire runs lathe-junit's provider instead of the one that runs the
  // tests: it captures the test JVM's launch, whatever framework the module tests with, and no test
  // can run. The module's own configuration of a setting wins over its property, so both are set.
  void injectCaptureProvider(final MavenProject project) {
    final Optional<Plugin> found =
        findPlugin(project, MAVEN_PLUGINS_GROUP_ID, SUREFIRE_PLUGIN_ARTIFACT_ID);
    if (found.isEmpty() || compilerPlugin(project).isEmpty()) {
      return;
    }

    final Plugin surefire = found.get();
    surefire
        .getDependencies()
        .removeIf(dependency -> SUREFIRE_PROVIDERS.contains(dependency.getArtifactId()));
    putLatheDependency(surefire.getDependencies(), LatheLayout.JUNIT_ARTIFACT_ID, null);
    for (final SurefireSetting setting : CAPTURE_SETTINGS) {
      project.getProperties().setProperty(setting.property(), setting.value());
    }

    overrideConfigured(surefire.getConfiguration());
    surefire.getExecutions().forEach(execution -> overrideConfigured(execution.getConfiguration()));
  }

  private static void overrideConfigured(final Object configuration) {
    if (!(configuration instanceof final Xpp3Dom dom)) {
      return;
    }

    for (final SurefireSetting setting : CAPTURE_SETTINGS) {
      final Xpp3Dom configured = dom.getChild(setting.element());
      if (configured != null) {
        configured.setValue(setting.value());
      }
    }
  }

  // A Surefire parameter: its element in the plugin's configuration, and its property.
  private record SurefireSetting(String element, String property, String value) {

    SurefireSetting {
      ValidCheck.check()
          .notBlank(element, "element")
          .notBlank(property, "property")
          .notBlank(value, "value")
          .validate();
    }
  }

  /**
   * Binds {@code lathe:init} and {@code lathe:sync} on the reactor root only. Mutating the
   * already-resolved top-level model does not propagate to child modules, reproducing the manual
   * {@code <inherited>false</inherited>} setup.
   */
  void injectRootExecutions(final MavenProject topLevelProject) {
    final Plugin plugin = lathePlugin(topLevelProject);
    bindGoal(plugin, INIT_EXECUTION_ID, INIT_GOAL);
    bindGoal(plugin, SYNC_EXECUTION_ID, LatheLayout.Maven.SYNC_GOAL);
  }

  // lathe:sync writes every module's main launch at the reactor root, before any module compiles,
  // which after a clean puts a modular main's reactor dependencies on the class path; this goal
  // writes the module's own again once those have compiled.
  private void injectMainLaunch(final MavenProject project) {
    bindGoal(lathePlugin(project), MAIN_LAUNCH_EXECUTION_ID, LatheLayout.Maven.MAIN_LAUNCH_GOAL);
  }

  // The version says where it comes from: Maven's enforcer rule requirePluginVersions takes a
  // version with no input location for one of Maven's own defaults, so a build that enforces it
  // would fail on the plugin the extension adds.
  private Plugin lathePlugin(final MavenProject project) {
    final Plugin plugin =
        findOrCreatePlugin(project, LatheLayout.Maven.LATHE_GROUP_ID, PLUGIN_ARTIFACT_ID);
    plugin.setVersion(version);
    final var source = new InputSource();
    source.setModelId(
        "%s:%s:%s"
            .formatted(
                LatheLayout.Maven.LATHE_GROUP_ID,
                LatheLayout.Maven.EXTENSION_ARTIFACT_ID,
                version));
    plugin.setLocation(VERSION_KEY, new InputLocation(0, 0, source));
    return plugin;
  }

  private static Optional<Plugin> findPlugin(
      final MavenProject project, final String groupId, final String artifactId) {
    return project.getBuild().getPlugins().stream()
        .filter(
            plugin ->
                groupId.equals(plugin.getGroupId()) && artifactId.equals(plugin.getArtifactId()))
        .findFirst();
  }

  private Plugin findOrCreatePlugin(
      final MavenProject project, final String groupId, final String artifactId) {
    return findPlugin(project, groupId, artifactId)
        .orElseGet(
            () -> {
              final var created = new Plugin();
              created.setGroupId(groupId);
              created.setArtifactId(artifactId);
              project.getBuild().getPlugins().add(created);
              return created;
            });
  }

  private void putLatheDependency(
      final List<Dependency> dependencies, final String artifactId, final String scope) {
    dependencies.stream()
        .filter(
            dependency ->
                LatheLayout.Maven.LATHE_GROUP_ID.equals(dependency.getGroupId())
                    && artifactId.equals(dependency.getArtifactId()))
        .findFirst()
        .ifPresentOrElse(
            existing -> existing.setVersion(version),
            () -> {
              final var dependency = new Dependency();
              dependency.setGroupId(LatheLayout.Maven.LATHE_GROUP_ID);
              dependency.setArtifactId(artifactId);
              dependency.setVersion(version);
              if (scope != null) {
                dependency.setScope(scope);
              }

              dependencies.add(dependency);
            });
  }

  private void bindGoal(final Plugin plugin, final String executionId, final String goal) {
    final boolean alreadyBound =
        plugin.getExecutions().stream().anyMatch(execution -> execution.getGoals().contains(goal));
    if (alreadyBound) {
      return;
    }

    final var execution = new PluginExecution();
    execution.setId(executionId);
    execution.addGoal(goal);
    plugin.getExecutions().add(execution);
  }
}
