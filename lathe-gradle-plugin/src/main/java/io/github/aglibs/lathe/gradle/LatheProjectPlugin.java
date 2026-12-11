package io.github.aglibs.lathe.gradle;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.Json;
import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.schema.OtherLanguage;
import io.github.aglibs.lathe.core.schema.OutputData;
import io.github.aglibs.lathe.core.schema.ResourceRootData;
import io.github.aglibs.lathe.install.CompileCapture;
import io.github.aglibs.lathe.install.JvmArgsWriter;
import io.github.aglibs.lathe.install.ServerInstaller;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.inject.Inject;
import org.gradle.api.GradleException;
import org.gradle.api.NamedDomainObjectSet;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.artifacts.ArtifactCollection;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.dsl.DependencyFactory;
import org.gradle.api.artifacts.result.DependencyResult;
import org.gradle.api.artifacts.result.ResolvedArtifactResult;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.attributes.Usage;
import org.gradle.api.configuration.BuildFeatures;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.SourceDirectorySet;
import org.gradle.api.initialization.IncludedBuild;
import org.gradle.api.plugins.ExtensionAware;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.plugins.jvm.JvmTestSuite;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.TaskContainer;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.util.PatternFilterable;
import org.gradle.jvm.tasks.Jar;
import org.gradle.jvm.toolchain.JavaInstallationMetadata;
import org.gradle.jvm.toolchain.JavaToolchainService;
import org.gradle.testing.base.TestingExtension;
import org.gradle.util.GradleVersion;

// Applied to every project by LatheSettingsPlugin. A Java project gets a capture task per main and
// test source set, finalizing its compile; the compile itself is left untouched, so its build-cache
// key is the same with or without Lathe. Every project writes its facts, which the root
// project's latheWorkspace merges.
public class LatheProjectPlugin implements Plugin<Project> {

  private static final String BUILD_SRC_DIR = "buildSrc";
  // The daemon's JVM options; module-access flags there reach a compile that runs in the daemon.
  private static final String DAEMON_JVM_ARGS_PROPERTY = "org.gradle.jvmargs";

  static final String WORKSPACE_TASK = "latheWorkspace";
  static final String FACTS_TASK = "latheFacts";
  private static final String FACTS_USAGE = "io.github.ag-libs.lathe-facts";
  private static final String FACTS_ELEMENTS = "latheFactsElements";
  private static final String PROJECT_FACTS = "latheProjectFacts";
  private static final String SERVER = "latheServer";
  private static final String MCP_SERVER = "latheMcpServer";
  private static final String BUILD_LOCK_SERVICE = "latheBuildLock";
  static final String ROOT_PATH = ":";
  private static final String CAPTURE_VERB = "latheCapture";
  private static final String TEST_NAME = "test";

  // Gradle 8.x under Isolated Projects rejects a project naming another's task, so there only the
  // root's own lifecycle tasks trigger the workspace write: a whole-build run refreshes it, a
  // one-project run does not, as Maven's -pl.
  private static final GradleVersion CROSS_PROJECT_TRIGGER = GradleVersion.version("9.0");
  private static final Set<String> ROOT_LIFECYCLE = Set.of("build", "check", "test");

  // nohttp's Gradle plugin, its extension, and the exclude that keeps its check out of .lathe/.
  private static final String NOHTTP_PLUGIN = "io.spring.nohttp";
  private static final String NOHTTP_EXTENSION = "nohttp";
  private static final String NOHTTP_SOURCE_GETTER = "getSource";
  private static final String LATHE_EXCLUDE = "**/%s/**".formatted(LatheLayout.LATHE_DIR);

  private final BuildFeatures features;

  @Inject
  public LatheProjectPlugin(final BuildFeatures features) {
    this.features = features;
  }

  @Override
  public void apply(final Project project) {
    if (!insideRoot(project.getRootDir().toPath(), project.getProjectDir().toPath())) {
      // Its module would name a directory outside .lathe/ (../shared): left out, as an included
      // build's projects are.
      project
          .getLogger()
          .info(
              "[lathe] {} left out: its directory is outside the root build's", project.getPath());
      return;
    }

    final TaskProvider<LatheFactsTask> facts =
        project
            .getTasks()
            .register(
                FACTS_TASK,
                LatheFactsTask.class,
                task -> {
                  task.getFacts()
                      .set(
                          project.provider(
                              () ->
                                  Json.toJson(
                                      ProjectFacts.of(
                                          module(project),
                                          project
                                              .getPluginManager()
                                              .hasPlugin(LatheFormatter.SPOTLESS_PLUGIN),
                                          buildDir(project)))));
                  task.getFactsFile()
                      .set(
                          LatheWorkspaceTask.factsFile(
                                  project.getRootDir().toPath(), module(project))
                              .toFile());
                  useBuildLock(project, task, task.getBuildLock());
                });
    factsConfiguration(project, FACTS_ELEMENTS, false)
        .getOutgoing()
        .artifact(facts.flatMap(LatheFactsTask::getFactsFile));
    triggerWorkspace(project, facts);
    project.getPlugins().withType(JavaPlugin.class, java -> registerJava(project, facts));
    project.getPluginManager().withPlugin(NOHTTP_PLUGIN, nohttp -> excludeLatheFromNohttp(project));
  }

  // nohttp's check scans the whole project directory, so from the second build on it finds the
  // http:// URLs in what Lathe mirrors into .lathe/, and every sync after the first fails (WS-40).
  // Its extension's source is the tree the check reads when it runs, so an exclude added before
  // then counts. A build script may replace that tree after the plugin is applied
  // (nohttp { source = fileTree(...) }), so the tree the project ends its evaluation with gets the
  // exclude too.
  private static void excludeLatheFromNohttp(final Project project) {
    excludeFromNohttpSource(project);
    if (!project.getState().getExecuted()) {
      project.afterEvaluate(LatheProjectPlugin::excludeFromNohttpSource);
    }
  }

  // Lathe does not compile against nohttp: the getter is reached as a build script reaches it, and
  // an extension that changed shape is left alone rather than failing the build.
  private static void excludeFromNohttpSource(final Project project) {
    final Object extension = project.getExtensions().findByName(NOHTTP_EXTENSION);
    if (extension == null) {
      return;
    }

    final Object source;
    try {
      source = extension.getClass().getMethod(NOHTTP_SOURCE_GETTER).invoke(extension);
    } catch (final NoSuchMethodException e) {
      project.getLogger().info("[lathe] nohttp's extension has no source: .lathe/ not excluded");
      return;
    } catch (final ReflectiveOperationException e) {
      project.getLogger().info("[lathe] nohttp's source not read: .lathe/ not excluded", e);
      return;
    }

    if (!(source instanceof final PatternFilterable tree)) {
      project
          .getLogger()
          .info(
              "[lathe] nohttp's source is {}: .lathe/ not excluded",
              source == null ? "not set" : "no file tree");
      return;
    }

    tree.exclude(LATHE_EXCLUDE);
    project
        .getLogger()
        .info(
            "[lathe] {} excluded from the nohttp check, which scans the whole project",
            LATHE_EXCLUDE);
  }

  private void triggerWorkspace(final Project project, final TaskProvider<LatheFactsTask> facts) {
    if (crossProjectAllowed()) {
      facts.configure(task -> task.finalizedBy(ROOT_PATH + WORKSPACE_TASK));
      return;
    }

    if (ROOT_PATH.equals(project.getPath())) {
      project
          .getTasks()
          .matching(task -> ROOT_LIFECYCLE.contains(task.getName()))
          .configureEach(task -> task.finalizedBy(WORKSPACE_TASK));
    }
  }

  private boolean crossProjectAllowed() {
    return !features.getIsolatedProjects().getActive().getOrElse(false)
        || GradleVersion.current().getBaseVersion().compareTo(CROSS_PROJECT_TRIGGER) >= 0;
  }

  // The root's workspace write and sync: the sync builds every other project's facts through a
  // configuration, so the root reads no other project's model, and the server jars are declared
  // now so Gradle can resolve them.
  static void registerSync(
      final Project project, final Map<String, String> modulePaths, final boolean addMavenCentral) {
    final Configuration projectFacts = factsConfiguration(project, PROJECT_FACTS, true);
    for (final String path : modulePaths.values()) {
      if (!path.equals(project.getPath())) {
        project
            .getDependencies()
            .add(PROJECT_FACTS, project.getDependencies().project(Map.of("path", path)));
      }
    }

    final Configuration server = resolvable(project, SERVER, ServerInstaller.SERVER_COORDINATES);
    final Configuration mcpServer =
        resolvable(project, MCP_SERVER, ServerInstaller.MCP_SERVER_COORDINATES);
    // Only when nothing else could resolve the server: a project repository would hide the
    // settings' repositories from this project.
    if (addMavenCentral) {
      project.afterEvaluate(
          evaluated -> {
            if (evaluated.getRepositories().isEmpty()) {
              evaluated.getRepositories().mavenCentral();
            }
          });
    }

    final LatheFormatter formatter = LatheFormatter.of(project);
    final TaskProvider<LatheFactsTask> ownFacts =
        project.getTasks().named(FACTS_TASK, LatheFactsTask.class);
    final TaskProvider<LatheWorkspaceTask> workspace =
        project
            .getTasks()
            .register(
                WORKSPACE_TASK,
                LatheWorkspaceTask.class,
                task -> {
                  task.setDescription(
                      "Writes the Lathe workspace files from every project's facts.");
                  useBuildLock(project, task, task.getBuildLock());
                  task.getModuleDirs().set(modulePaths.keySet().stream().sorted().toList());
                  task.getServerJars().from(lenient(server));
                  task.getMcpServerJars().from(lenient(mcpServer));
                  task.getDeclaredEngine().set(project.provider(formatter::declaredEngine));
                  task.getDetectedEngine().set(project.provider(formatter::detectedEngine));
                  task.getFormatter().set(project.provider(formatter::completedJson));
                  task.getFormatterJars().from(formatter.jars());
                  task.getFormatterUnresolved().set(formatter.unresolved());
                  task.getPinnedSpotlessDefaults().set(project.provider(formatter::pinnedDefaults));
                  task.getWorkspaceRoot().set(project.getLayout().getProjectDirectory());
                  task.getBuildLogicDirs().set(project.provider(() -> buildLogicDirs(project)));
                  task.getGradleHome().set(project.getGradle().getGradleHomeDir().getPath());
                  task.getDaemonJavaHome()
                      .set(project.getProviders().systemProperty(LatheLayout.JAVA_HOME_PROPERTY));
                  task.getInitScripts()
                      .set(
                          project.getGradle().getStartParameter().getInitScripts().stream()
                              .map(File::getPath)
                              .toList());
                  task.getDaemonJvmArgs()
                      .set(project.getProviders().gradleProperty(DAEMON_JVM_ARGS_PROPERTY));
                });
    project
        .getTasks()
        .register(
            LatheLayout.Gradle.SYNC_TASK,
            LatheSyncTask.class,
            task -> {
              task.setDescription("Syncs the workspace for the Lathe language server.");
              task.dependsOn(
                  (Callable<List<Object>>)
                      () ->
                          task.getModules().get().isEmpty()
                              ? List.of(projectFacts, ownFacts)
                              : task.getModules().get().stream()
                                  .<Object>map(module -> factsTaskPath(modulePaths, module))
                                  .toList());
              task.finalizedBy(workspace);
            });
  }

  // buildSrc/ and every included build: where Gradle builds keep their compiler settings.
  private static List<String> buildLogicDirs(final Project project) {
    final File buildSrc = new File(project.getRootDir(), BUILD_SRC_DIR);
    return Stream.concat(
            Stream.of(buildSrc).filter(File::isDirectory),
            project.getGradle().getIncludedBuilds().stream().map(IncludedBuild::getProjectDir))
        .map(File::getPath)
        .toList();
  }

  // One service for the whole build, whichever project registers it first.
  private static void useBuildLock(
      final Project project, final Task task, final Property<LatheBuildLockService> lock) {
    final Provider<LatheBuildLockService> service =
        project
            .getGradle()
            .getSharedServices()
            .registerIfAbsent(
                BUILD_LOCK_SERVICE,
                LatheBuildLockService.class,
                spec ->
                    spec.getParameters()
                        .getLatheDir()
                        .set(new File(project.getRootDir(), LatheLayout.LATHE_DIR)));
    lock.set(service);
    task.usesService(service);
  }

  private static String factsTaskPath(final Map<String, String> modulePaths, final String module) {
    final String path = modulePaths.get(module);
    if (path == null) {
      throw new GradleException(
          "[lathe] no project in directory '%s'; --%s takes a project directory, relative to the root"
              .formatted(module, LatheSyncTask.MODULE_OPTION));
    }

    return ROOT_PATH.equals(path) ? ROOT_PATH + FACTS_TASK : "%s:%s".formatted(path, FACTS_TASK);
  }

  // Its dependencies are added as the configuration resolves, not now: a build script that walks
  // every configuration's dependencies (configurations.all { dependencies.removeAll { ... } })
  // would otherwise remove them.
  static Configuration resolvable(
      final Project project, final String name, final String... coordinates) {
    final Configuration configuration = configuration(project, name, true);
    final DependencyFactory factory = project.getDependencyFactory();
    configuration.withDependencies(
        dependencies ->
            List.of(coordinates)
                .forEach(coordinate -> dependencies.add(factory.create(coordinate))));
    return configuration;
  }

  // A configuration's files, without failing when some cannot be resolved.
  static FileCollection lenient(final Configuration configuration) {
    return configuration.getIncoming().artifactView(view -> view.lenient(true)).getFiles();
  }

  // Facts travel between projects as a variant of their own usage, which no Java configuration
  // matches.
  private static Configuration factsConfiguration(
      final Project project, final String name, final boolean resolvable) {
    final Configuration configuration = configuration(project, name, resolvable);
    configuration
        .getAttributes()
        .attribute(Usage.USAGE_ATTRIBUTE, project.getObjects().named(Usage.class, FACTS_USAGE));
    return configuration;
  }

  static Configuration configuration(
      final Project project, final String name, final boolean resolvable) {
    return project
        .getConfigurations()
        .create(
            name,
            created -> {
              created.setCanBeConsumed(!resolvable);
              created.setCanBeResolved(resolvable);
            });
  }

  private void registerJava(final Project project, final TaskProvider<LatheFactsTask> facts) {
    final var rootDir = project.getRootDir().toPath();
    final Path moduleDir = rootDir.resolve(LatheLayout.moduleDir(module(project)));
    final SourceSetContainer sourceSets =
        project.getExtensions().getByType(JavaPluginExtension.class).getSourceSets();
    final SourceSet main = sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME);
    final SourceSet test = sourceSets.getByName(SourceSet.TEST_SOURCE_SET_NAME);
    final TaskProvider<LatheCaptureTask> mainCapture =
        registerCapture(
            project,
            main,
            "latheCaptureMain",
            LatheLayout.CLASSES_DIR,
            project.provider(() -> false),
            moduleDir);
    final TaskProvider<LatheCaptureTask> testCapture =
        registerCapture(
            project,
            test,
            "latheCaptureTest",
            LatheLayout.TEST_CLASSES_DIR,
            project.provider(() -> true),
            moduleDir);
    final NamedDomainObjectSet<SourceSet> others =
        sourceSets.matching(sourceSet -> sourceSet != main && sourceSet != test);
    final boolean syncing = syncRequested(project);
    others.configureEach(
        sourceSet -> registerSourceSet(project, facts, sourceSet, moduleDir, syncing));
    facts.configure(
        task -> {
          task.dependsOn(mainCapture, testCapture);
          task.getFacts()
              .set(project.provider(() -> Json.toJson(javaFacts(project, main, test, others))));
          task.getMainSources().from(main.getJava());
          task.getTestSources().from(test.getJava());
        });
    // A build may point the test compile at main's generated-sources directory (Apache Fineract
    // does), which that compile cleans and refills: the main capture copies it first.
    project
        .getTasks()
        .named(test.getCompileJavaTaskName())
        .configure(
            task -> {
              task.mustRunAfter(mainCapture);
              task.finalizedBy(facts);
            });
    LatheTestCapture.register(
        project,
        facts,
        test,
        others,
        moduleDir,
        project
            .getProviders()
            .gradleProperty(LatheFlags.CAPTURE_ONLY)
            .map("true"::equals)
            .getOrElse(false),
        crossProjectAllowed());
    registerLibraries(project, facts, main, test, syncing ? others : List.of());
    final TaskProvider<LatheMainLaunchTask> mainLaunch = registerMainLaunch(project, main);
    facts.configure(task -> task.dependsOn(mainLaunch));
  }

  // A source set beyond main and test, as the build script adds it (after the java plugin applies):
  // a tree of its own, captured as main's and test's are, with its own classpath, whenever its
  // compile runs. Only a sync compiles it for that, and resolves its libraries and their sources:
  // the facts finalize the test compile, so a plain test build would otherwise compile and resolve
  // every source set (jmh, integration tests).
  private static void registerSourceSet(
      final Project project,
      final TaskProvider<LatheFactsTask> facts,
      final SourceSet sourceSet,
      final Path moduleDir,
      final boolean syncing) {
    final String tree = LatheLayout.sourceSetTree(sourceSet.getName());
    final TaskProvider<LatheCaptureTask> capture =
        registerCapture(
            project,
            sourceSet,
            sourceSet.getTaskName(CAPTURE_VERB, null),
            tree,
            project.provider(() -> isTestCode(project, sourceSet)),
            moduleDir);
    final SourceSetSources sources = project.getObjects().newInstance(SourceSetSources.class);
    sources.getTree().set(tree);
    sources.getSources().from(sourceSet.getJava());
    final ArtifactCollection libraries = external(compileClasspath(project, sourceSet));
    facts.configure(
        task -> {
          task.getSourceSets().add(sources);
          if (syncing) {
            task.dependsOn(capture);
            addLibraries(task, libraries);
          }
        });
  }

  // The build asked for latheSync, by name or path, as the editor's sync script does.
  private static boolean syncRequested(final Project project) {
    return project.getGradle().getStartParameter().getTaskNames().stream()
        .anyMatch(
            name ->
                name.equals(LatheLayout.Gradle.SYNC_TASK)
                    || name.endsWith(":%s".formatted(LatheLayout.Gradle.SYNC_TASK)));
  }

  // Gradle's own rule, the one its Eclipse model gives the IDEs: a JVM test suite's source set, or
  // one whose name contains "test" (test fixtures among them).
  static boolean isTestCode(final Project project, final SourceSet sourceSet) {
    if (sourceSet.getName().toLowerCase(Locale.ROOT).contains(TEST_NAME)) {
      return true;
    }

    final TestingExtension testing = project.getExtensions().findByType(TestingExtension.class);
    return testing != null
        && testing.getSuites().withType(JvmTestSuite.class).stream()
            .anyMatch(suite -> suite.getSources().equals(sourceSet));
  }

  private static TaskProvider<LatheMainLaunchTask> registerMainLaunch(
      final Project project, final SourceSet main) {
    final JavaPluginExtension java = project.getExtensions().getByType(JavaPluginExtension.class);
    final JavaToolchainService toolchains =
        project.getExtensions().getByType(JavaToolchainService.class);
    final String module = module(project);
    return project
        .getTasks()
        .register(
            "latheMainLaunch",
            LatheMainLaunchTask.class,
            task -> {
              final JavaCompile javac =
                  project.getTasks().named(main.getCompileJavaTaskName(), JavaCompile.class).get();
              task.getRuntimeClasspath().from(main.getRuntimeClasspath());
              // It reads the compiled module-info.class, and the classpath, which only its paths
              // are taken from, no longer orders it after the compile.
              task.dependsOn(javac);
              task.getClassesDir().set(javac.getDestinationDirectory());
              task.getInferModulePath().set(javac.getModularity().getInferModulePath());
              task.getJavaHome()
                  .set(
                      toolchains
                          .launcherFor(java.getToolchain())
                          .map(
                              launcher ->
                                  launcher
                                      .getMetadata()
                                      .getInstallationPath()
                                      .getAsFile()
                                      .getPath()));
              task.getModule().set(LatheLayout.displayedModule(module));
              task.getWorkspaceRoot().set(project.getRootDir());
              useBuildLock(project, task, task.getBuildLock());
            });
  }

  // The external libraries, from the test compile classpath, which holds main's too, and in a sync
  // every other source set's (registerSourceSet), and a -sources dependency for each: the
  // classifier, as
  // on Maven, not Gradle's documentation variant, which libraries such as Guava do not declare.
  // Resolved leniently: a library without sources is not an error.
  private static void registerLibraries(
      final Project project,
      final TaskProvider<LatheFactsTask> facts,
      final SourceSet main,
      final SourceSet test,
      final Collection<SourceSet> others) {
    final ArtifactCollection libraries = external(compileClasspath(project, test));
    final ArtifactCollection mainLibraries =
        external(
            project.getConfigurations().getByName(main.getCompileClasspathConfigurationName()));
    // Detached, so no build script reaches it: one that reads every configuration's dependencies
    // while the build is configured (Apache Kafka's, looking for Mockito) would otherwise run the
    // action below and resolve the test classpath then, while the projects it needs may still be
    // configured. Its dependencies are added as the facts' sources resolve, not before: a provider
    // would be forced by any such read too.
    final Configuration sources = project.getConfigurations().detachedConfiguration();
    sources.setTransitive(false);
    final DependencyFactory dependencies = project.getDependencyFactory();
    sources.withDependencies(
        added -> {
          for (final SourceSet sourceSet :
              Stream.concat(Stream.of(test), others.stream()).toList()) {
            added.addAll(
                sourcesOf(
                    dependencies,
                    compileClasspath(project, sourceSet)
                        .getIncoming()
                        .getResolutionResult()
                        .getRootComponent()
                        .get()));
          }
        });
    final ArtifactCollection librarySources =
        sources.getIncoming().artifactView(view -> view.lenient(true)).getArtifacts();
    facts.configure(
        task -> {
          addLibraries(task, libraries);
          task.getLibrarySources()
              .set(librarySources.getResolvedArtifacts().map(LatheProjectPlugin::byCoordinates));
          task.getLibraryClasspath().from(mainLibraries.getArtifactFiles());
        });
  }

  // Put, never set: a source set added before the libraries are registered (test fixtures) has
  // added its own.
  private static void addLibraries(final LatheFactsTask task, final ArtifactCollection libraries) {
    task.getLibraries()
        .putAll(libraries.getResolvedArtifacts().map(LatheProjectPlugin::byCoordinates));
    task.getLibraryFiles()
        .from(libraries.getArtifactFiles().filter(file -> FileUtil.isJarFile(file.toPath())));
  }

  private static Configuration compileClasspath(final Project project, final SourceSet sourceSet) {
    return project.getConfigurations().getByName(sourceSet.getCompileClasspathConfigurationName());
  }

  private static ArtifactCollection external(final Configuration configuration) {
    return configuration
        .getIncoming()
        .artifactView(view -> view.componentFilter(ModuleComponentIdentifier.class::isInstance))
        .getArtifacts();
  }

  // A -sources dependency for every external module in the resolved graph. From the graph, not the
  // artifacts: a classpath can hold the output of the build's own tasks (Caffeine's codeGen), which
  // the configuration cache would need before those tasks run. A loop: components repeat.
  private static List<Dependency> sourcesOf(
      final DependencyFactory dependencies, final ResolvedComponentResult root) {
    final var modules = new TreeSet<String>();
    final var visited = new HashSet<ComponentIdentifier>();
    final var pending = new ArrayDeque<ResolvedComponentResult>(List.of(root));
    while (!pending.isEmpty()) {
      final ResolvedComponentResult component = pending.pop();
      if (!visited.add(component.getId())) {
        continue;
      }

      if (component.getId() instanceof ModuleComponentIdentifier id) {
        modules.add(coordinates(id));
      }

      for (final DependencyResult dependency : component.getDependencies()) {
        if (dependency instanceof ResolvedDependencyResult resolved) {
          pending.push(resolved.getSelected());
        }
      }
    }

    return modules.stream()
        .<Dependency>map(module -> dependencies.create("%s:sources".formatted(module)))
        .toList();
  }

  // Jars only: a POM-only module (GraalVM's polyglot "tools") puts its .pom on the classpath.
  private static Map<String, String> byCoordinates(final Set<ResolvedArtifactResult> artifacts) {
    return artifacts.stream()
        .filter(artifact -> FileUtil.isJarFile(artifact.getFile().toPath()))
        .collect(
            Collectors.toUnmodifiableMap(
                LatheProjectPlugin::coordinates,
                artifact -> artifact.getFile().getPath(),
                (first, ignored) -> first));
  }

  // group:name:version of an external library: the artifact views keep only modules.
  private static String coordinates(final ResolvedArtifactResult artifact) {
    return coordinates((ModuleComponentIdentifier) artifact.getId().getComponentIdentifier());
  }

  private static String coordinates(final ModuleComponentIdentifier id) {
    return "%s:%s:%s".formatted(id.getGroup(), id.getModule(), id.getVersion());
  }

  // Every shape a sibling takes on another project's classpath, its classes and resources
  // directories and its jar, maps to the mirror, which holds both.
  private static ProjectFacts javaFacts(
      final Project project,
      final SourceSet main,
      final SourceSet test,
      final NamedDomainObjectSet<SourceSet> others) {
    final var tasks = project.getTasks();
    final JavaCompile mainCompile =
        tasks.named(main.getCompileJavaTaskName(), JavaCompile.class).get();
    final JavaCompile testCompile =
        tasks.named(test.getCompileJavaTaskName(), JavaCompile.class).get();
    final Jar jar = tasks.named(JavaPlugin.JAR_TASK_NAME, Jar.class).get();
    final File mainJar = jar.getArchiveFile().get().getAsFile();
    // A disabled jar task leaves its path to another task: a shaded jar, as JUnit's shadow
    // convention writes there, which holds relocated classes the mirror lacks.
    final boolean shaded = !jar.getEnabled();
    // Another JVM language's plugin (Kotlin, Groovy) adds its classes dir to a source set's: that
    // set's jar holds that compiler's classes too, which the mirror of javac's output lacks.
    final Set<File> extraClassJars =
        Stream.concat(Stream.of(main), others.stream())
            .filter(sourceSet -> sourceSet.getOutput().getClassesDirs().getFiles().size() > 1)
            .flatMap(sourceSet -> sourceSetJar(tasks, sourceSet).stream())
            .collect(Collectors.toUnmodifiableSet());
    final String module = module(project);
    final Path root = project.getRootDir().toPath();
    final List<OutputData> outputs =
        Stream.concat(
                Stream.of(
                    Map.entry(
                        mainCompile.getDestinationDirectory().get().getAsFile(),
                        LatheLayout.CLASSES_DIR),
                    Map.entry(mainJar, LatheLayout.CLASSES_DIR),
                    Map.entry(main.getOutput().getResourcesDir(), LatheLayout.CLASSES_DIR),
                    Map.entry(
                        testCompile.getDestinationDirectory().get().getAsFile(),
                        LatheLayout.TEST_CLASSES_DIR),
                    Map.entry(test.getOutput().getResourcesDir(), LatheLayout.TEST_CLASSES_DIR)),
                others.stream().flatMap(sourceSet -> sourceSetOutputs(tasks, sourceSet)))
            .map(
                output ->
                    new OutputData(
                        relative(root, output.getKey()),
                        module,
                        output.getValue(),
                        shaded && output.getKey().equals(mainJar),
                        extraClassJars.contains(output.getKey())))
            .toList();
    final List<ResourceRootData> resourceRoots =
        Stream.concat(Stream.of(main, test), others.stream())
            .flatMap(sourceSet -> resourceRoots(root, module, sourceSet))
            .toList();
    final JavaInstallationMetadata jdk = mainCompile.getJavaCompiler().get().getMetadata();
    return new ProjectFacts(
        module,
        outputs,
        resourceRoots,
        jdk.getInstallationPath().getAsFile().getPath(),
        jdk.getLanguageVersion().asInt(),
        JvmArgsWriter.accessFlags(
            Stream.concat(
                    Stream.of(mainCompile, testCompile),
                    others.stream()
                        .map(
                            sourceSet ->
                                tasks
                                    .named(sourceSet.getCompileJavaTaskName(), JavaCompile.class)
                                    .get()))
                .flatMap(javac -> javac.getOptions().getForkOptions().getAllJvmArgs().stream())
                .toList()),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        project.getPluginManager().hasPlugin(LatheFormatter.SPOTLESS_PLUGIN),
        buildDir(project),
        otherLanguages(Stream.concat(Stream.of(main, test), others.stream()).toList()));
  }

  // The languages besides Java a source set holds: the Kotlin, Groovy and Scala plugins each add
  // their directory set to it under the language's name. Only the language's own files count: the
  // Kotlin plugin's set also holds the Java directories, so Kotlin can see the Java beside it.
  private static List<String> otherLanguages(final List<SourceSet> sourceSets) {
    return Arrays.stream(OtherLanguage.values())
        .filter(
            language ->
                sourceSets.stream()
                    .map(sourceSet -> ((ExtensionAware) sourceSet).getExtensions())
                    .map(extensions -> extensions.findByName(language.key()))
                    .anyMatch(set -> holdsFilesOf(set, language)))
        .map(OtherLanguage::key)
        .toList();
  }

  private static boolean holdsFilesOf(final Object set, final OtherLanguage language) {
    return set instanceof final SourceDirectorySet directories
        && directories.getFiles().stream()
            .anyMatch(file -> OtherLanguage.ofFileName(file.getName()).orElse(null) == language);
  }

  // Read when the facts are, so a build script that moves it is seen; null when it lies outside the
  // root (another drive, a shared output folder), where no search of the workspace reaches.
  private static String buildDir(final Project project) {
    final Path root = project.getRootDir().toPath().toAbsolutePath().normalize();
    final Path dir =
        project
            .getLayout()
            .getBuildDirectory()
            .get()
            .getAsFile()
            .toPath()
            .toAbsolutePath()
            .normalize();
    return dir.startsWith(root) ? FileUtil.slashed(root.relativize(dir)) : null;
  }

  // A source set's classes and resources, and its jar when it has one (test fixtures do): each a
  // shape another project's classpath may hold it in.
  private static Stream<Map.Entry<File, String>> sourceSetOutputs(
      final TaskContainer tasks, final SourceSet sourceSet) {
    final String tree = LatheLayout.sourceSetTree(sourceSet.getName());
    final JavaCompile compile =
        tasks.named(sourceSet.getCompileJavaTaskName(), JavaCompile.class).get();
    return Stream.concat(
            Stream.of(
                compile.getDestinationDirectory().get().getAsFile(),
                sourceSet.getOutput().getResourcesDir()),
            sourceSetJar(tasks, sourceSet).stream())
        .map(file -> Map.entry(file, tree));
  }

  private static Optional<File> sourceSetJar(final TaskContainer tasks, final SourceSet sourceSet) {
    return tasks.getNames().contains(sourceSet.getJarTaskName())
            && tasks.named(sourceSet.getJarTaskName()).get() instanceof Jar jar
        ? Optional.of(jar.getArchiveFile().get().getAsFile())
        : Optional.empty();
  }

  // The args Gradle lists, and what it passes javac apart from them: the -source and -target, and
  // the JDK of the compile's toolchain they are compiled against.
  private static List<String> compilerArgs(final JavaCompile javac) {
    // A Groovy build's argument provider may return GStrings, which Gradle 8 hands javac as they
    // are, typed String only by erasure; read as objects, a cast would fail.
    final List<?> args = javac.getOptions().getAllCompilerArgs();
    return CompileCapture.withCompileJdk(
        args.stream().map(String::valueOf).toList(),
        javac.getJavaCompiler().get().getMetadata().getInstallationPath().getAsFile().toPath(),
        javac.getSourceCompatibility(),
        javac.getTargetCompatibility(),
        javac.getOptions().getRelease().map(String::valueOf).getOrNull(),
        false);
  }

  // Not the project's own directory or one above it, declared for a few files: the server does not
  // read the includes, so it would copy the sources, the build output and, from the root project,
  // .lathe/ itself into .lathe/.
  private static Stream<ResourceRootData> resourceRoots(
      final Path root, final String module, final SourceSet sourceSet) {
    final String output = relative(root, sourceSet.getOutput().getResourcesDir());
    final Path projectDir = root.resolve(module);
    return sourceSet.getResources().getSrcDirs().stream()
        .filter(dir -> !insideRoot(dir.toPath(), projectDir))
        .map(dir -> new ResourceRootData(relative(root, dir), output, "", false, module));
  }

  static boolean insideRoot(final Path root, final Path projectDir) {
    return projectDir.normalize().startsWith(root.normalize());
  }

  private static String module(final Project project) {
    return relative(project.getRootDir().toPath(), project.getProjectDir());
  }

  private static String relative(final Path root, final File file) {
    return FileUtil.slashed(root.relativize(file.toPath()));
  }

  private static TaskProvider<LatheCaptureTask> registerCapture(
      final Project project,
      final SourceSet sourceSet,
      final String name,
      final String sourceTree,
      final Provider<Boolean> testCode,
      final Path moduleDir) {
    final TaskProvider<JavaCompile> compile =
        project.getTasks().named(sourceSet.getCompileJavaTaskName(), JavaCompile.class);
    final File sourceMtimes = moduleDir.resolve(SourceMtimes.fileName(sourceTree)).toFile();
    final TaskProvider<LatheCaptureTask> capture =
        project
            .getTasks()
            .register(
                name,
                LatheCaptureTask.class,
                task -> {
                  final JavaCompile javac = compile.get();
                  task.dependsOn(compile, sourceSet.getProcessResourcesTaskName());
                  useBuildLock(project, task, task.getBuildLock());
                  task.getSourceTree().set(sourceTree);
                  task.getTestCode().set(testCode);
                  task.getModuleDir().set(moduleDir.toFile());
                  task.getBuildDir().set(project.getLayout().getBuildDirectory());
                  task.getSourceMtimesFile().set(sourceMtimes);
                  task.getSources().from(sourceSet.getJava());
                  task.getSourceRoots().from(sourceSet.getJava().getSourceDirectories());
                  task.getCompiledSources().from(javac.getSource());
                  task.getExcludes()
                      .set(project.provider(() -> List.copyOf(sourceSet.getJava().getExcludes())));
                  task.getClassesDir().set(javac.getDestinationDirectory());
                  task.getResourcesDir().set(sourceSet.getOutput().getResourcesDir());
                  task.getGeneratedSourcesDir()
                      .set(javac.getOptions().getGeneratedSourceOutputDirectory());
                  task.getClasspath().from(javac.getClasspath());
                  // A Callable may return null, Gradle's "no processor path".
                  task.getProcessorPath()
                      .from(
                          (Callable<FileCollection>)
                              () -> javac.getOptions().getAnnotationProcessorPath());
                  task.getCompilerArgs().set(project.provider(() -> compilerArgs(javac)));
                  task.getFailOnError()
                      .set(project.provider(() -> javac.getOptions().isFailOnError()));
                  // Only a --release the compile used, as on Maven: one Gradle did not pass
                  // (it compiled with -source/-target) would forbid the --add-exports of JDK
                  // internals the compile may also pass.
                  task.getRelease().set(javac.getOptions().getRelease().map(String::valueOf));
                  task.getEncoding().set(project.provider(() -> javac.getOptions().getEncoding()));
                  task.getInferModulePath().set(javac.getModularity().getInferModulePath());
                });
    final TaskProvider<LatheSourceMtimesTask> snapshot =
        project
            .getTasks()
            .register(
                sourceSet.getTaskName("lathe", "sourceMtimes"),
                LatheSourceMtimesTask.class,
                task -> {
                  // After whatever generates sources into the source set, as the compile is.
                  task.dependsOn(sourceSet.getJava());
                  task.getSourceRoots().from(sourceSet.getJava().getSourceDirectories());
                  task.getMtimesFile().set(sourceMtimes);
                });
    compile.configure(
        javac -> {
          javac.dependsOn(snapshot);
          javac.finalizedBy(capture);
        });
    // Part of building the classes: a task that runs after them and writes into what the capture
    // reads (Apache Fineract's OpenAPI spec, into the resources) then runs after the capture,
    // never alongside it.
    project
        .getTasks()
        .named(sourceSet.getClassesTaskName())
        .configure(classes -> classes.dependsOn(capture));
    return capture;
  }
}
