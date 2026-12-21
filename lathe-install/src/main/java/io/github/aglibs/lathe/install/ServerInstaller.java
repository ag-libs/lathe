package io.github.aglibs.lathe.install;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.JavaArgfile;
import io.github.aglibs.lathe.core.LatheLayout;
import java.io.File;
import java.io.IOException;
import java.lang.module.ModuleDescriptor.Version;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ServerInstaller {

  private static final Logger LOG = LoggerFactory.getLogger(ServerInstaller.class);
  private static final String PLATFORM_GROUP = "org.junit.platform";
  private static final String JUPITER_GROUP = "org.junit.jupiter";
  private static final String LAUNCHER_ARTIFACT = LatheLayout.JUNIT_PLATFORM_LAUNCHER;
  private static final String ENGINE_ARTIFACT = "junit-jupiter-engine";
  private static final String PLATFORM_COMMONS =
      "%s:%s".formatted(PLATFORM_GROUP, LatheLayout.JUNIT_PLATFORM_COMMONS);
  private static final String JUPITER_API = "%s:junit-jupiter-api".formatted(JUPITER_GROUP);
  private static final String VINTAGE_GROUP = "org.junit.vintage";
  private static final String JUNIT_4 = "junit:junit";
  // JUnit 5's Jupiter runs on platform 1.x; from JUnit 6 on, both share one version.
  private static final int JUNIT_5_PLATFORM_MAJOR = 1;
  private static final int JUNIT_SHARED_VERSION_MAJOR = 6;
  private static final int JUNIT_5_MAJOR = 5;
  // Versions that parse, newest first, then those that do not, in their given order.
  private static final Comparator<Optional<Version>> NEWEST_FIRST =
      Comparator.comparing(
          (Optional<Version> version) -> version.orElse(null),
          Comparator.nullsLast(Comparator.<Version>reverseOrder()));

  // jdk.compiler internals the MCP launcher grants to ALL-UNNAMED: it runs entirely on the
  // classpath, so its in-process javac is in the unnamed module there.
  private static final String[] JAVAC_EXPORT_PACKAGES = {
    "api", "code", "comp", "file", "main", "model", "parser", "processing", "tree", "util"
  };
  private static final String[] JAVAC_OPEN_PACKAGES = {"code", "comp"};

  // java.net.http is not in the default module graph, and lathe-server does not declare it since
  // it never uses it, but Error Prone (loaded as a classpath javac plugin, -Xplugin:ErrorProne)
  // references HttpClient when it loads.
  // The project's javac plugins and processors run in the server JVM, where on JDK 24+ the first
  // sun.misc.Unsafe memory access of a library they bring (Error Prone's Guava) prints a warning
  // to stderr, which an MCP client shows the user. The property is what the JDK's own
  // --sun-misc-unsafe-memory-access option sets; unlike the option, older JDKs accept it.
  private static final List<String> COMMON_JVM_ARGS =
      List.of("--add-modules", "java.net.http", "-Dsun.misc.unsafe.memory.access=allow");

  // What install() resolves, each with its runtime closure. Gradle declares them as configurations
  // before it resolves anything.
  public static final String SERVER_COORDINATES = latheCoordinates(PluginProps.SERVER_ARTIFACT_ID);
  public static final String MCP_SERVER_COORDINATES =
      latheCoordinates(PluginProps.MCP_SERVER_ARTIFACT_ID);
  // What replays a test (resolveRunnerClasspath), and what captures its launch.
  public static final String TEST_RUNNER_COORDINATES =
      latheCoordinates(PluginProps.TEST_RUNNER_ARTIFACT_ID);
  public static final String JUNIT_CAPTURE_COORDINATES =
      latheCoordinates(LatheLayout.JUNIT_ARTIFACT_ID);

  private final ArtifactResolver artifacts;

  public ServerInstaller(final ArtifactResolver artifacts) {
    this.artifacts = artifacts;
  }

  // Installs the server + MCP launchers for this plugin's version into an immutable,
  // version-addressed dir shared across workspaces, and returns it so the caller can copy them into
  // each workspace's .lathe/. Version-correct discovery is per-workspace (see LauncherCopier);
  // `latest` is only the best-effort copy for user-global MCP.
  public Path install() throws SyncException {
    final String version = PluginProps.version();
    final Path versionDir = LatheLayout.serverVersionDir(version);

    final List<Path> serverJars = resolveServerJars();
    final List<Path> mcpJars = resolveMcpServerJars();

    try {
      JavaArgfile.write(
          versionDir,
          versionDir.resolve(LatheLayout.SERVER_ARGS_FILE),
          serverArgs(serverJars),
          JavaArgfile.NATIVE_CHARSET);
      JavaArgfile.write(
          versionDir,
          versionDir.resolve(LatheLayout.MCP_ARGS_FILE),
          mcpArgs(mcpJars),
          JavaArgfile.NATIVE_CHARSET);
      JavaArgfile.write(
          versionDir,
          versionDir.resolve(LatheLayout.MCP_ROUTER_ARGS_FILE),
          mcpRouterArgs(mcpJars),
          JavaArgfile.NATIVE_CHARSET);
      writeLauncher(
          versionDir,
          LatheLayout.LAUNCHER_SCRIPT,
          new LauncherScript(version, LatheLayout.SERVER_ARGS_FILE, true).render());
      writeLauncher(
          versionDir,
          LatheLayout.MCP_LAUNCHER_SCRIPT,
          new LauncherScript(version, LatheLayout.MCP_ROUTER_ARGS_FILE, false).render());
    } catch (final IOException e) {
      throw new SyncException("Lathe sync failed to install server files", e);
    }

    updateLatest();
    return versionDir;
  }

  private void updateLatest() {
    try {
      LauncherCopier.copyNewestToLatest(LatheLayout.serversDir(), LatheLayout.latestDir());
    } catch (final IOException e) {
      LOG.debug("[server] could not update latest: %s".formatted(e.getMessage()));
    }
  }

  // The JDK's version ordering: numeric parts as numbers, a pre-release (-SNAPSHOT) before its
  // release. A directory whose name is no version is not a server install.
  static Path newestVersionDir(final Path serversDir) {
    try {
      return FileUtil.subdirectories(serversDir).stream()
          .filter(path -> serversDir.equals(path.getParent()))
          .flatMap(
              path ->
                  parsedVersion(path.getFileName().toString())
                      .map(version -> Map.entry(version, path))
                      .stream())
          .max(Map.Entry.comparingByKey())
          .map(Map.Entry::getValue)
          .orElse(null);
    } catch (final IOException e) {
      return null;
    }
  }

  private static Optional<Version> parsedVersion(final String version) {
    try {
      return Optional.of(Version.parse(version));
    } catch (final IllegalArgumentException e) {
      return Optional.empty();
    }
  }

  private void writeLauncher(final Path versionDir, final String scriptName, final String script)
      throws IOException {
    final var launcherScript = versionDir.resolve(scriptName);
    final boolean isUpdate = Files.exists(launcherScript);
    if (!FileUtil.writeIfChanged(versionDir, launcherScript, script, true)) {
      LOG.debug("[server] %s unchanged — skipping write".formatted(scriptName));
      return;
    }

    LOG.info(
        "[server] %s %s at %s"
            .formatted(isUpdate ? "updated" : "installed", scriptName, launcherScript));
  }

  // Classpath javac plugins (e.g. Error Prone) and a project's pinned formatter run in the unnamed
  // module and need javac internals exported to it. Those grants are per workspace, in
  // .lathe/jvm.args, copied from the build's own -J / .mvn/jvm.config flags; the server, a named
  // module, needs none itself.
  static List<String> serverArgs(final List<Path> jars) {
    return Stream.of(
            COMMON_JVM_ARGS,
            List.of(
                "--module-path",
                pathList(jars),
                "-m",
                "io.github.aglibs.lathe.server/io.github.aglibs.lathe.server.LatheServer"))
        .flatMap(List::stream)
        .toList();
  }

  // On the classpath lathe-server's module-info is ignored, so LatheEngine and the in-process javac
  // it drives run in the unnamed module, which needs jdk.compiler internals exported to it.
  static List<String> mcpArgs(final List<Path> jars) {
    return Stream.of(
            COMMON_JVM_ARGS,
            javacAccess("--add-exports", JAVAC_EXPORT_PACKAGES),
            javacAccess("--add-opens", JAVAC_OPEN_PACKAGES),
            List.of("-cp", pathList(jars), "io.github.aglibs.lathe.mcp.LatheMcpServer"))
        .flatMap(List::stream)
        .toList();
  }

  // The router loads no javac plugin or processor, so it needs none of their options; its classpath
  // is the MCP server's, whose tool list it offers.
  static List<String> mcpRouterArgs(final List<Path> jars) {
    return List.of("-cp", pathList(jars), "io.github.aglibs.lathe.mcp.LatheMcpRouter");
  }

  private static List<String> javacAccess(final String flag, final String... packages) {
    return Arrays.stream(packages)
        .flatMap(
            pkg ->
                Stream.of(flag, "jdk.compiler/com.sun.tools.javac.%s=ALL-UNNAMED".formatted(pkg)))
        .toList();
  }

  private static String pathList(final List<Path> jars) {
    return jars.stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator));
  }

  Path resolveRunnerJar() throws SyncException {
    return artifacts.resolve(TEST_RUNNER_COORDINATES);
  }

  private List<Path> resolveServerJars() throws SyncException {
    return artifacts.resolveTransitive(SERVER_COORDINATES);
  }

  // The full runtime closure of lathe-mcp-server (itself, lathe-server, lathe-analysis, lathe-core
  // and
  // the MCP SDK)
  // for the classpath launcher.
  private List<Path> resolveMcpServerJars() throws SyncException {
    return artifacts.resolveTransitive(MCP_SERVER_COORDINATES);
  }

  private static String latheCoordinates(final String artifactId) {
    return "%s:%s:%s".formatted(PluginProps.groupId(), artifactId, PluginProps.version());
  }

  // The runner plus the JUnit launcher and engine for replay: the build's test runner brings its
  // own launcher, so the captured classpath lacks it. Resolved at the project's JUnit versions.
  public List<Path> resolveRunnerClasspath(final Collection<String> externalCoordinates)
      throws SyncException {
    final var classpath = new ArrayList<Path>();
    classpath.add(resolveRunnerJar());
    classpath.addAll(resolveJUnitSupportJars(externalCoordinates));
    return List.copyOf(classpath);
  }

  // A runner for each JUnit platform version among the coordinates, by that version: the launcher
  // at it, the engine of the newest Jupiter of its generation when there is one, and the vintage
  // engine when the reactor has JUnit 4. A module replays on the runner of the platform its own
  // test classpath holds, so a reactor on JUnit 5 and 6 at once runs both.
  public Map<String, List<Path>> resolveRunnerClasspaths(
      final Collection<String> externalCoordinates) throws SyncException {
    final Path runnerJar = resolveRunnerJar();
    final List<String> jupiterVersions = versionsOf(externalCoordinates, JUPITER_API);
    final var runners = new LinkedHashMap<String, List<Path>>();
    for (final String platform :
        versionsOf(externalCoordinates, PLATFORM_COMMONS).stream().distinct().toList()) {
      final var classpath = new ArrayList<Path>();
      classpath.add(runnerJar);
      classpath.addAll(resolveTransitiveJars(PLATFORM_GROUP, LAUNCHER_ARTIFACT, platform));
      final Optional<String> jupiter =
          jupiterVersions.stream().filter(version -> sameGeneration(platform, version)).findFirst();
      if (jupiter.isPresent()) {
        classpath.addAll(resolveTransitiveJars(JUPITER_GROUP, ENGINE_ARTIFACT, jupiter.get()));
      }

      classpath.addAll(vintageEngine(externalCoordinates, platform));
      runners.put(platform, List.copyOf(classpath));
    }

    return Map.copyOf(runners);
  }

  // A reactor may hold several JUnit versions (a module, or a dependency, on another): the newest
  // Jupiter, and the newest platform of its generation, so the launcher and engine go together.
  // JUnit 4 alone, which a capture-only build captures on any Surefire, has no Jupiter: its tests
  // run on the vintage engine, on the reactor's platform, else the release Lathe pins.
  private List<Path> resolveJUnitSupportJars(final Collection<String> externalCoordinates)
      throws SyncException {
    final String jupiterVersion =
        versionsOf(externalCoordinates, JUPITER_API).stream().findFirst().orElse(null);
    final String platformVersion =
        jupiterVersion == null
            ? null
            : versionsOf(externalCoordinates, PLATFORM_COMMONS).stream()
                .filter(platform -> sameGeneration(platform, jupiterVersion))
                .findFirst()
                .orElse(null);
    if (jupiterVersion == null && hasJUnit4(externalCoordinates)) {
      final String platform =
          versionsOf(externalCoordinates, PLATFORM_COMMONS).stream()
              .findFirst()
              .orElse(PluginProps.junitVersion());
      return Stream.concat(
              resolveTransitiveJars(PLATFORM_GROUP, LAUNCHER_ARTIFACT, platform).stream(),
              vintageEngine(externalCoordinates, platform).stream())
          .toList();
    }

    if (platformVersion == null || jupiterVersion == null) {
      LOG.debug("[sync] no JUnit Jupiter dependency detected — skipping runner support jars");
      return List.of();
    }

    final var jars = new ArrayList<Path>();
    jars.addAll(resolveTransitiveJars(PLATFORM_GROUP, LAUNCHER_ARTIFACT, platformVersion));
    jars.addAll(resolveTransitiveJars(JUPITER_GROUP, ENGINE_ARTIFACT, jupiterVersion));
    jars.addAll(vintageEngine(externalCoordinates, platformVersion));
    return List.copyOf(jars);
  }

  // Surefire 3.6 runs a JUnit 4 module on the platform with a vintage engine of its own, so the
  // module's test classpath holds none and its replay would find no test. The engine alone: what
  // it needs besides JUnit 4 comes with the launcher, and the module brings its own JUnit 4.
  private List<Path> vintageEngine(
      final Collection<String> externalCoordinates, final String platform) throws SyncException {
    if (!hasJUnit4(externalCoordinates)) {
      return List.of();
    }

    return List.of(
        artifacts.resolve(
            "%s:%s:%s"
                .formatted(
                    VINTAGE_GROUP, LatheLayout.JUNIT_VINTAGE_ENGINE, vintageVersion(platform))));
  }

  private static boolean hasJUnit4(final Collection<String> externalCoordinates) {
    return versionsOf(externalCoordinates, JUNIT_4).stream().anyMatch(v -> v.startsWith("4."));
  }

  // The vintage engine shares the version of the platform it runs on, from JUnit 6 on; before,
  // vintage 5.x.y runs on platform 1.x.y.
  static String vintageVersion(final String platform) {
    final OptionalInt platformMajor = major(platform);
    final int dot = platform.indexOf('.');
    return platformMajor.isPresent()
            && platformMajor.getAsInt() == JUNIT_5_PLATFORM_MAJOR
            && dot > 0
        ? "%d%s".formatted(JUNIT_5_MAJOR, platform.substring(dot))
        : platform;
  }

  // The versions of groupId:artifactId among groupId:artifactId:version coordinates, newest first
  // as versions (as text, 1.10.3 sorts before 6.1.3); one that does not parse comes after them,
  // so it is still used when it is the only one.
  private static List<String> versionsOf(
      final Collection<String> coordinates, final String groupArtifact) {
    final String prefix = "%s:".formatted(groupArtifact);
    return coordinates.stream()
        .filter(gav -> gav.startsWith(prefix))
        .map(gav -> gav.substring(prefix.length()))
        .sorted(Comparator.comparing(ServerInstaller::parsedVersion, NEWEST_FIRST))
        .toList();
  }

  // Jupiter 5 runs on platform 1; from 6 on, platform and Jupiter share their version. A version
  // whose major is not a number is taken to match, as nothing tells otherwise.
  private static boolean sameGeneration(final String platform, final String jupiter) {
    final OptionalInt platformMajor = major(platform);
    final OptionalInt jupiterMajor = major(jupiter);
    if (platformMajor.isEmpty() || jupiterMajor.isEmpty()) {
      return true;
    }

    final int jupiterGeneration = jupiterMajor.getAsInt();
    return platformMajor.getAsInt()
        == (jupiterGeneration < JUNIT_SHARED_VERSION_MAJOR
            ? JUNIT_5_PLATFORM_MAJOR
            : jupiterGeneration);
  }

  private static OptionalInt major(final String version) {
    try {
      return OptionalInt.of(Integer.parseInt(version.split("\\.", 2)[0]));
    } catch (final NumberFormatException e) {
      return OptionalInt.empty();
    }
  }

  private List<Path> resolveTransitiveJars(
      final String groupId, final String artifactId, final String version) throws SyncException {
    return artifacts.resolveTransitive("%s:%s:%s".formatted(groupId, artifactId, version));
  }
}
