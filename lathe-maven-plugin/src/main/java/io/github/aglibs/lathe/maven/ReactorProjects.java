package io.github.aglibs.lathe.maven;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.IOUtil;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.schema.OtherLanguage;
import io.github.aglibs.lathe.core.schema.OutputData;
import io.github.aglibs.lathe.install.ResolvedJar;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Build;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.apache.maven.project.MavenProject;
import org.apache.maven.repository.RepositorySystem;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.codehaus.plexus.util.xml.pull.XmlPullParserException;
import org.eclipse.aether.repository.RemoteRepository;

public final class ReactorProjects {

  private static final String POM_XML = "pom.xml";
  private static final String CAPTURE_GA =
      "%s:%s".formatted(LatheLayout.Maven.LATHE_GROUP_ID, LatheLayout.JUNIT_ARTIFACT_ID);
  static final String POM_PACKAGING = "pom";
  private static final String TEST_JAR_CLASSIFIER = "tests";
  // The phase that switches off an inherited plugin execution.
  private static final String NO_PHASE = "none";
  // maven-shade-plugin's shade goal replaces the module's main jar with the shaded one unless it
  // attaches the shaded jar under a classifier, writes it to its own outputFile, or names it with
  // a finalName of its own.
  static final String SHADE_PLUGIN_KEY = "org.apache.maven.plugins:maven-shade-plugin";
  private static final String SHADE_GOAL = "shade";
  private static final String SHADE_ATTACHED_PARAM = "shadedArtifactAttached";
  private static final String SHADE_OUTPUT_FILE_PARAM = "outputFile";
  private static final String SHADE_FINAL_NAME_PARAM = "finalName";

  private ReactorProjects() {}

  public static List<MavenProject> sorted(final MavenSession session, final Path workspaceRoot) {
    return session.getProjects().stream()
        .sorted(Comparator.comparing(project -> moduleRel(workspaceRoot, project)))
        .toList();
  }

  // Only a build of the real reactor root may create .lathe/: a -pl or in-submodule build
  // would drop one into a submodule, which the editor would then take for the workspace
  // root. The compiler still copies into an existing root .lathe/ either way.
  public static boolean isReactorRootBuild(final MavenSession session) {
    return isReactorRoot(session.getTopLevelProject().getBasedir().toPath());
  }

  // A directory is the reactor root when no Maven project on disk aggregates it: no ancestor pom
  // declares a <module> that resolves onto it. This asks the poms directly rather than trusting the
  // .mvn-anchored multiModuleProjectDirectory (which a submodule build with no root .mvn/ spoofs to
  // its own directory) and, unlike a bare "any ancestor pom" check, does not false-skip a project
  // merely nested under an unrelated pom. Package-private and path-only so it is unit-testable
  // without a MavenSession; toRealPath resolves symlinks (basedir always exists during a build, so
  // a
  // failure means the build is already broken -- fail loud).
  static boolean isReactorRoot(final Path basedir) {
    return IOUtil.unchecked(
        () -> {
          final var candidate = basedir.toRealPath();
          var ancestor = candidate.getParent();
          while (ancestor != null) {
            if (aggregates(ancestor, candidate)) {
              return false;
            }

            ancestor = ancestor.getParent();
          }

          return true;
        });
  }

  // True when the pom in dir (if any) declares a <module> that resolves exactly to candidate --
  // i.e.
  // dir aggregates candidate, so candidate is a submodule and must not own a .lathe. Exact match,
  // not
  // startsWith: a <module> points at a child project's basedir, so a directory merely nested
  // *under*
  // a module (e.g. an IT fixture under lathe-maven-plugin/target) is not itself that module.
  private static boolean aggregates(final Path dir, final Path candidate) {
    final var pom = dir.resolve(POM_XML);
    if (!Files.isRegularFile(pom)) {
      return false;
    }

    for (final String module : readModules(pom)) {
      if (candidate.equals(dir.resolve(module).normalize())) {
        return true;
      }
    }

    return false;
  }

  // Reads a pom's <modules> via Maven's own model reader. A missing or malformed pom cannot confirm
  // aggregation, so it is treated as non-aggregating (permissive -- better to create .lathe at a
  // genuine root than to wrongly suppress it over an unreadable ancestor pom).
  private static List<String> readModules(final Path pom) {
    try (final var in = Files.newInputStream(pom)) {
      return new MavenXpp3Reader().read(in).getModules();
    } catch (final IOException | XmlPullParserException e) {
      return List.of();
    }
  }

  // Artifact key -> the compile and provided external jars of the first module that has it,
  // for the manifest's per-dependency classpath. Maven has resolved version conflicts, so
  // any module will do.
  public static Map<String, List<Path>> artifactClasspaths(final List<MavenProject> projects) {
    final var reactorGAs = reactorProjects(projects);
    final var result = new TreeMap<String, List<Path>>();
    for (final MavenProject project : projects) {
      final var projectClasspath =
          project.getArtifacts().stream()
              .filter(a -> a.getFile() != null && FileUtil.isJarFile(a.getFile().toPath()))
              .filter(a -> !reactorGAs.contains(ga(a)))
              .filter(a -> isCompileClasspathScope(a.getScope()))
              .map(a -> a.getFile().toPath())
              .toList();
      for (final var a : project.getArtifacts()) {
        result.putIfAbsent(artifactKey(a), projectClasspath);
      }
    }
    return result;
  }

  // Without the capture jar: it is on each module's test path only while Lathe is on, so code that
  // imports its types, its relocated Gson among them, does not compile without Lathe (on CI).
  public static Map<String, Artifact> externalArtifacts(final List<MavenProject> projects) {
    final Set<String> reactorProjects = reactorProjects(projects);
    return projects.stream()
        .flatMap(project -> project.getArtifacts().stream())
        .filter(artifact -> artifact.getFile() != null)
        .filter(artifact -> FileUtil.isJarFile(artifact.getFile().toPath()))
        .filter(artifact -> !reactorProjects.contains(ga(artifact)))
        .filter(artifact -> !CAPTURE_GA.equals(ga(artifact)))
        .collect(
            Collectors.toMap(
                ReactorProjects::artifactKey,
                artifact -> artifact,
                (first, ignored) -> first,
                TreeMap::new));
  }

  // Maps each reactor module's groupId:artifactId to its output dir, so a dependency on a reactor
  // sibling can be placed by its fresh output even when the sibling is not installed or packaged --
  // the case getRuntimeClasspathElements() silently drops (its artifact has no resolved file).
  public static Map<String, String> reactorOutputDirs(final List<MavenProject> projects) {
    return projects.stream()
        .collect(
            Collectors.toUnmodifiableMap(
                ReactorProjects::ga, project -> project.getBuild().getOutputDirectory()));
  }

  // Every build output a sibling's classpath can name, for workspace.json's output map: the output
  // dirs, and the jars a reactor past `package` reuses. Jar names are computed because sync runs
  // before `package`; only the default test-jar classifier is listed.
  public static List<OutputData> outputs(
      final Path workspaceRoot, final List<MavenProject> projects) {
    return captured(workspaceRoot, projects)
        .flatMap(project -> outputs(workspaceRoot, project))
        .toList();
  }

  // Each captured module's source trees the build still has: Java in its compile source roots, or
  // the output an earlier build left. The sync runs on the root project before its modules build,
  // so a source root a plugin adds in this build is not listed yet; the earlier output keeps it.
  public static Map<Path, Set<String>> sourceTrees(
      final Path workspaceRoot, final List<MavenProject> projects) {
    return captured(workspaceRoot, projects)
        .collect(
            Collectors.toUnmodifiableMap(
                project -> workspaceRoot.relativize(project.getBasedir().toPath()),
                project ->
                    Stream.of(LatheLayout.CLASSES_DIR, LatheLayout.TEST_CLASSES_DIR)
                        .filter(tree -> hasTree(project, tree))
                        .collect(Collectors.toUnmodifiableSet())));
  }

  private static boolean hasTree(final MavenProject project, final String tree) {
    final boolean main = LatheLayout.CLASSES_DIR.equals(tree);
    final Build build = project.getBuild();
    final String output = main ? build.getOutputDirectory() : build.getTestOutputDirectory();
    final List<String> sourceRoots =
        main ? project.getCompileSourceRoots() : project.getTestCompileSourceRoots();
    return Files.isDirectory(Path.of(output))
        || sourceRoots.stream().anyMatch(ReactorProjects::hasJavaFile);
  }

  // A project with Java sources, main or test, to compile.
  static boolean compilesJava(final MavenProject project) {
    return !POM_PACKAGING.equals(project.getPackaging())
        && Stream.concat(
                project.getCompileSourceRoots().stream(),
                project.getTestCompileSourceRoots().stream())
            .anyMatch(ReactorProjects::hasJavaFile);
  }

  private static boolean hasJavaFile(final String sourceRoot) {
    return !IOUtil.unchecked(() -> FileUtil.walkFiles(Path.of(sourceRoot), FileUtil::isJavaFile))
        .isEmpty();
  }

  // The projects .lathe/ captures: a pom-packaged one compiles nothing, and one outside the reactor
  // root cannot be mirrored.
  private static Stream<MavenProject> captured(
      final Path workspaceRoot, final List<MavenProject> projects) {
    return projects.stream()
        .filter(project -> !POM_PACKAGING.equals(project.getPackaging()))
        .filter(project -> !escapesReactorRoot(workspaceRoot, project));
  }

  // A shaded main jar is marked: it holds the classes it relocated, which the mirror lacks.
  private static Stream<OutputData> outputs(final Path workspaceRoot, final MavenProject project) {
    final Build build = project.getBuild();
    final String module = FileUtil.slashed(workspaceRoot.relativize(project.getBasedir().toPath()));
    final Path buildDir = Path.of(build.getDirectory());
    final String finalName = build.getFinalName();
    final Function<Path, String> relative =
        path -> FileUtil.slashed(workspaceRoot.relativize(path));
    return Stream.of(
        new OutputData(
            relative.apply(Path.of(build.getOutputDirectory())), module, LatheLayout.CLASSES_DIR),
        new OutputData(
            relative.apply(Path.of(build.getTestOutputDirectory())),
            module,
            LatheLayout.TEST_CLASSES_DIR),
        new OutputData(
            relative.apply(buildDir.resolve("%s.jar".formatted(finalName))),
            module,
            LatheLayout.CLASSES_DIR,
            shadesMainJar(project)),
        new OutputData(
            relative.apply(buildDir.resolve("%s-%s.jar".formatted(finalName, TEST_JAR_CLASSIFIER))),
            module,
            LatheLayout.TEST_CLASSES_DIR));
  }

  // Whether maven-shade-plugin replaces the module's main jar: an enabled shade execution that
  // neither attaches the shaded jar under a classifier, nor writes it to an outputFile, nor names
  // it
  // with a finalName other than the build's. Each execution's configuration is read over the
  // plugin-level one, merged into a copy: Maven's own model stays as it is for the build.
  static boolean shadesMainJar(final MavenProject project) {
    final Plugin shade =
        project.getBuild() == null
            ? null
            : project.getBuild().getPluginsAsMap().get(SHADE_PLUGIN_KEY);
    if (shade == null) {
      return false;
    }

    final String finalName = project.getBuild().getFinalName();
    return shade.getExecutions().stream()
        .filter(execution -> execution.getGoals().contains(SHADE_GOAL))
        .filter(execution -> !NO_PHASE.equals(execution.getPhase()))
        .map(execution -> mergedConfiguration(execution, shade))
        .anyMatch(configuration -> replacesMainJar(configuration, finalName));
  }

  private static Xpp3Dom mergedConfiguration(final PluginExecution execution, final Plugin plugin) {
    final Xpp3Dom own = (Xpp3Dom) execution.getConfiguration();
    return Xpp3Dom.mergeXpp3Dom(
        own == null ? null : new Xpp3Dom(own), (Xpp3Dom) plugin.getConfiguration());
  }

  private static boolean replacesMainJar(final Xpp3Dom configuration, final String finalName) {
    if (configuration == null) {
      return true;
    }

    return !parameter(configuration, SHADE_ATTACHED_PARAM).map(Boolean::parseBoolean).orElse(false)
        && parameter(configuration, SHADE_OUTPUT_FILE_PARAM).isEmpty()
        && parameter(configuration, SHADE_FINAL_NAME_PARAM).map(finalName::equals).orElse(true);
  }

  private static Optional<String> parameter(final Xpp3Dom configuration, final String name) {
    return Optional.ofNullable(configuration.getChild(name))
        .map(Xpp3Dom::getValue)
        .map(String::trim)
        .filter(value -> !value.isEmpty());
  }

  // The shading modules (moduleRel, sorted) the projects compile against, through any number of
  // modules, and how many of the projects do.
  record ShadedUpstreams(List<String> shadingModules, int dependents) {

    ShadedUpstreams {
      shadingModules = List.copyOf(shadingModules);
    }
  }

  static ShadedUpstreams shadedUpstreams(
      final Path workspaceRoot,
      final List<MavenProject> projects,
      final Function<MavenProject, List<MavenProject>> upstream) {
    final Set<String> shading = new TreeSet<>();
    int dependents = 0;
    for (final MavenProject project : projects) {
      final List<String> shaded =
          upstream.apply(project).stream()
              .filter(ReactorProjects::shadesMainJar)
              .map(module -> moduleRel(workspaceRoot, module))
              .toList();
      if (!shaded.isEmpty()) {
        shading.addAll(shaded);
        dependents++;
      }
    }

    return new ShadedUpstreams(List.copyOf(shading), dependents);
  }

  // Maven asks each project's own repositories in declared order, then the super-POM's central, so
  // central goes last even when a module that declares no repository of its own lists it first.
  public static List<RemoteRepository> remoteRepositories(final List<MavenProject> projects) {
    final Map<String, RemoteRepository> repositories =
        projects.stream()
            .flatMap(project -> project.getRemoteProjectRepositories().stream())
            .collect(
                Collectors.toMap(
                    ReactorProjects::repositoryKey,
                    repository -> repository,
                    (first, ignored) -> first,
                    LinkedHashMap::new));
    return repositories.values().stream()
        .sorted(
            Comparator.comparing(
                repository -> RepositorySystem.DEFAULT_REMOTE_REPO_ID.equals(repository.getId())))
        .toList();
  }

  // Per module ("" for the root), the languages besides Java in the source roots its model holds
  // after the build, main and test, by the files there (WS-53); a module with none is left out. A
  // plugin that compiles from folders of its own, outside these roots, is not seen.
  public static Map<String, List<String>> otherLanguages(
      final Path workspaceRoot, final List<MavenProject> projects) {
    final var byModule = new TreeMap<String, List<String>>();
    for (final MavenProject project : projects) {
      final List<String> languages =
          languagesIn(
              Stream.concat(
                      project.getCompileSourceRoots().stream(),
                      project.getTestCompileSourceRoots().stream())
                  .map(Path::of)
                  .toList());
      if (!languages.isEmpty()) {
        byModule.put(
            FileUtil.slashed(workspaceRoot.relativize(project.getBasedir().toPath())), languages);
      }
    }

    return Map.copyOf(byModule);
  }

  // The keys of the languages besides Java whose files the roots hold, in OtherLanguage's order. A
  // root that cannot be walked (a folder another build is cleaning) is skipped: the languages only
  // feed a note, which must not fail the sync.
  static List<String> languagesIn(final List<Path> roots) {
    final Set<OtherLanguage> found = EnumSet.noneOf(OtherLanguage.class);
    for (final Path root : roots) {
      final List<Path> files;
      try {
        files =
            FileUtil.walkFiles(
                root, path -> OtherLanguage.ofFileName(path.getFileName().toString()).isPresent());
      } catch (final IOException | UncheckedIOException e) {
        continue;
      }

      for (final Path file : files) {
        OtherLanguage.ofFileName(file.getFileName().toString()).ifPresent(found::add);
      }
    }

    return found.stream().map(OtherLanguage::key).toList();
  }

  public static String moduleRel(final Path workspaceRoot, final MavenProject project) {
    final String rel = FileUtil.slashed(workspaceRoot.relativize(project.getBasedir().toPath()));
    return LatheLayout.displayedModule(rel);
  }

  // A module whose directory lies outside the reactor root (e.g. <module>../shared</module>): its
  // workspace-relative path starts with ".." (or is absolute), so .lathe/<rel> would collapse out
  // of
  // .lathe/ and scatter files. Such a module cannot be mirrored and must be skipped by the sync.
  public static boolean escapesReactorRoot(final Path workspaceRoot, final MavenProject project) {
    final Path rel = workspaceRoot.relativize(project.getBasedir().toPath());
    return rel.isAbsolute() || rel.startsWith("..");
  }

  public static String gav(final MavenProject project) {
    return gav(project.getGroupId(), project.getArtifactId(), project.getVersion());
  }

  public static String gav(final Artifact artifact) {
    return gav(artifact.getGroupId(), artifact.getArtifactId(), artifact.getVersion());
  }

  public static String gav(final org.eclipse.aether.artifact.Artifact artifact) {
    return gav(artifact.getGroupId(), artifact.getArtifactId(), artifact.getVersion());
  }

  // A missing classifier (the main jar) is empty, as ResolvedJar requires.
  public static ResolvedJar resolvedJar(final Artifact artifact) {
    return new ResolvedJar(
        artifact.getGroupId(),
        artifact.getArtifactId(),
        artifact.getVersion(),
        Objects.requireNonNullElse(artifact.getClassifier(), ""),
        artifact.getFile().toPath());
  }

  public static ResolvedJar resolvedJar(final org.eclipse.aether.artifact.Artifact artifact) {
    return new ResolvedJar(
        artifact.getGroupId(),
        artifact.getArtifactId(),
        artifact.getVersion(),
        artifact.getClassifier(),
        artifact.getFile().toPath());
  }

  private static String gav(final String g, final String a, final String v) {
    return "%s:%s:%s".formatted(g, a, v);
  }

  private static Set<String> reactorProjects(final List<MavenProject> projects) {
    return projects.stream().map(ReactorProjects::ga).collect(Collectors.toSet());
  }

  private static String ga(final MavenProject project) {
    return "%s:%s".formatted(project.getGroupId(), project.getArtifactId());
  }

  public static String ga(final Artifact artifact) {
    return "%s:%s".formatted(artifact.getGroupId(), artifact.getArtifactId());
  }

  public static String artifactKey(final Artifact artifact) {
    return "%s:%s:%s:%s:%s"
        .formatted(
            artifact.getGroupId(),
            artifact.getArtifactId(),
            artifact.getType(),
            artifact.getClassifier(),
            artifact.getVersion());
  }

  private static String repositoryKey(final RemoteRepository repository) {
    return "%s %s".formatted(repository.getId(), repository.getUrl());
  }

  private static boolean isCompileClasspathScope(final String scope) {
    return Artifact.SCOPE_COMPILE.equals(scope) || Artifact.SCOPE_PROVIDED.equals(scope);
  }
}
