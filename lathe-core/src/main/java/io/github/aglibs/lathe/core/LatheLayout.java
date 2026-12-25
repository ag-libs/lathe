package io.github.aglibs.lathe.core;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Properties;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class LatheLayout {

  // The oldest JDK Lathe's code runs on. A compile-time constant, so a class built for an older
  // release (lathe-junit's listener) can compare against it without loading this one.
  public static final int MIN_JAVA_VERSION = 17;

  public static final String LATHE_DIR = ".lathe";
  // A git checkout's marker: the clone's directory, or a linked worktree's or submodule's file.
  public static final String GIT_DIR = ".git";
  public static final String CACHE_DIR = ".cache";
  public static final String CACHE_LATHE_DIR = "lathe";
  public static final String CACHE_DEPS_DIR = "deps";
  public static final String CACHE_JDKS_DIR = "jdks";
  // Beside a cache entry several builds may fill at once (a JDK's sources, its type index): the
  // first holds it while it builds the entry, the others wait and then reuse it.
  public static final String CACHE_LOCK_SUFFIX = ".lock";
  public static final String TYPE_INDEX_DIR = "type-index";
  public static final String LOGS_DIR = "logs";
  public static final String MCP_LOG_PREFIX = "mcp-";
  public static final String LOG_SUFFIX = ".log";
  // The lock JUL's FileHandler keeps beside its file; a server killed outright leaves it behind.
  public static final String LOG_LOCK_SUFFIX = ".lck";
  public static final String SERVERS_DIR = "servers";
  // What brings Lathe into a Maven build that does not register it, on -Dmaven.ext.class.path:
  // lathe-maven-extension and its runtime dependencies, in bootstrap/<version>/lib. lathe:personal
  // fills it and the clients read it (Neovim's :LatheInit fills the same one).
  public static final String BOOTSTRAP_DIR = "bootstrap";
  public static final String BOOTSTRAP_LIB_DIR = "lib";
  // Under a module compiler's temp tree: other modules' sources it attributes with its own files.
  public static final String FOREIGN_SOURCES_DIR = "foreign-sources";

  // Best-effort machine-global copy of the newest installed server's launchers, for the one
  // consumer with no workspace context: a user-global MCP registration. Version-correct clients
  // use the per-workspace launcher instead.
  public static final String LATEST_DIR = "latest";

  // Generated scripts are in the host's dialect only: cmd batch files on Windows, POSIX sh
  // elsewhere.
  private static final String SYNC_SCRIPT_BASE = "lathe-sync";
  public static final String LAUNCHER_SCRIPT = scriptName("lathe-launcher", Platform.WINDOWS);
  public static final String MCP_LAUNCHER_SCRIPT =
      scriptName("lathe-mcp-launcher", Platform.WINDOWS);
  public static final String SYNC_SCRIPT = scriptName(SYNC_SCRIPT_BASE, Platform.WINDOWS);
  // The launchers' fixed Java arguments, next to each copy of the launcher that reads them.
  public static final String SERVER_ARGS_FILE = "lathe-server.args";
  // A Lathe MCP server's: the worker that compiles a checkout's code, which a version's argfile in
  // a
  // checkout's .lathe/ starts, for that checkout's pinned version.
  public static final String MCP_ARGS_FILE = "lathe-mcp.args";
  // The MCP router's, which the MCP launcher starts: it compiles nothing and starts the workers.
  public static final String MCP_ROUTER_ARGS_FILE = "lathe-mcp-router.args";
  // Versions every .lathe/ file; bump it on any .lathe/ format change.
  public static final String SCHEMA_VERSION = "6";
  // Versions the ~/.cache/lathe type-index shards and dependency-source markers, separately so a
  // .lathe/ format change does not force rebuilding every cache.
  public static final String CACHE_SCHEMA_VERSION = "5";
  public static final String WORKSPACE_JSON = "workspace.json";
  public static final String JAVA_HOME_FILE = "java-home";
  public static final String JAVA_HOME_PROPERTY = "java.home";

  // Where a JDK keeps its sources, relative to its home: the build extracts them, the server
  // explains their absence.
  public static final Path JDK_SOURCE_ZIP = Path.of("lib", "src.zip");
  // A JDK's module image, relative to its home: only a JDK 9+ has one, as javac's --system needs.
  public static final Path JDK_MODULES_IMAGE = Path.of("lib", "modules");
  // A JDK's version and vendor, relative to its home, and the key of its version ("21.0.8").
  public static final Path JDK_RELEASE_FILE = Path.of("release");
  public static final String JDK_RELEASE_VERSION_KEY = "JAVA_VERSION";
  public static final String NATIVE_ENCODING_PROPERTY = "native.encoding";
  public static final String BIN_DIR = "bin";
  public static final String JVM_ARGS_FILE = "jvm.args";
  // Lombok's own configuration file, read from a source's directory and each one above it.
  public static final String LOMBOK_CONFIG_FILE = "lombok.config";
  // A server's compile temp dir, followed by the server's pid: a dir whose server is gone is swept.
  public static final String COMPILE_TEMP_DIR_PREFIX = "lathe-compile-";
  // A run/test launch too long for one command line passes its arguments in a temp argfile.
  public static final String LAUNCH_ARGFILE_PREFIX = "lathe-launch-";
  public static final String ARGFILE_SUFFIX = ".args";
  // The environment variables a JVM or the java launcher adds options from. A captured launch
  // already holds what they gave the build's test JVM, so a launch from it does not inherit them.
  public static final List<String> JVM_OPTIONS_VARIABLES =
      List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS");
  // Distinct names so the root module, whose module dir is .lathe/ itself, cannot alias the
  // reactor lock: releasing its module lock would otherwise end the build's lock mid-build.
  public static final String REACTOR_LOCK_FILE = "lathe.lock";
  public static final String MODULE_LOCK_FILE = "module.lock";
  // Held by the Lathe server that is writing .lathe/, so two servers on one workspace (an editor's
  // and an agent's) never write the same output at once.
  public static final String WRITE_LOCK_FILE = "write.lock";
  public static final String MODULE_INFO_JAVA = "module-info.java";
  public static final String MODULE_INFO_CLASS = "module-info.class";
  public static final String PACKAGE_INFO_JAVA = "package-info.java";
  public static final String PACKAGE_INFO_CLASS = "package-info.class";
  public static final String GENERATED_SOURCES = "generated-sources";
  public static final String GENERATED_TEST_SOURCES = "generated-test-sources";
  public static final String CLASSES_DIR = "classes";
  public static final String TEST_CLASSES_DIR = "test-classes";
  public static final String SOURCE_SET_TREE_PREFIX = "classes-";
  public static final String PARAMS_FILE_PREFIX = "lsp-params-";
  public static final String STAMPS_FILE_PREFIX = "lsp-stamps-";
  private static final String JSON_SUFFIX = ".json";
  private static final String CALLERS_FILE_PREFIX = "lsp-callers-";
  public static final String DEPENDENCY_SOURCE_FILENAME = ".lathe-source.json";
  public static final String JAR_MAVEN_METADATA_DIR = "META-INF/maven";
  public static final String TYPE_INDEX_FILENAME = "index.json";
  public static final String TEST_LAUNCH_FILE = "test-launch.json";
  public static final String MAIN_LAUNCH_FILE = "main-launch.json";
  public static final String TEST_FILTER_FILE = "test-filter.json";
  public static final String TEST_DISCOVERY_FILE = "test-discovery.json";
  public static final String RUN_CONFIG_SHARED_FILE = "lathe-run.json";
  public static final String RUN_CONFIG_LOCAL_FILE = "run.json";
  public static final String STYLE_FILE = "style.json";
  public static final String STYLE_SHARED_FILE = "lathe-style.json";
  public static final String TEST_RUNNER_MAIN_CLASS =
      "io.github.aglibs.lathe.runner.LatheTestRunner";
  // JUnit's platform artifacts, whose jars name a test runner's platform version: the launcher a
  // sync resolves for it, and the commons every JUnit Platform test classpath holds.
  public static final String JUNIT_PLATFORM_LAUNCHER = "junit-platform-launcher";
  public static final String JUNIT_PLATFORM_COMMONS = "junit-platform-commons";
  // The engine that runs JUnit 3 and 4 tests on the platform: a sync adds it to a runner, and a
  // run keeps it only for a module whose own test classpath has JUnit 4 and lacks it.
  public static final String JUNIT_VINTAGE_ENGINE = "junit-vintage-engine";
  // The jar that captures a test JVM's launch.
  public static final String JUNIT_ARTIFACT_ID = "lathe-junit";

  // What users and agents run to refresh an already-synced workspace: the script the build wrote,
  // which knows the build tool. Every remediation below and the MCP instructions compose it.
  public static final String SYNC_SCRIPT_COMMAND = syncScriptCommand(Platform.WINDOWS);
  public static final String SYNC_TESTS_FLAG = "--tests";

  public static String scriptName(final String base, final boolean windows) {
    return "%s.%s".formatted(base, windows ? "cmd" : "sh");
  }

  // cmd reads a '/' path as a switch, so on Windows the command uses '\'.
  public static String syncScriptCommand(final boolean windows) {
    return "%s%s%s"
        .formatted(LATHE_DIR, windows ? "\\" : "/", scriptName(SYNC_SCRIPT_BASE, windows));
  }

  // Scoped form: refresh the given modules and their upstream. The module at the reactor root ("")
  // is the whole build, so with it the command names no module.
  public static String scopedSyncCommand(final Collection<String> modules) {
    if (modules.contains("")) {
      return SYNC_SCRIPT_COMMAND;
    }

    return command(Stream.concat(Stream.of(SYNC_SCRIPT_COMMAND), modules.stream()));
  }

  // Re-captures the module's test launch without running its tests.
  public static String captureTestsCommand(final String module) {
    return command(Stream.of(SYNC_SCRIPT_COMMAND, SYNC_TESTS_FLAG, module));
  }

  private static String command(final Stream<String> words) {
    return words.filter(Predicate.not(String::isEmpty)).collect(Collectors.joining(" "));
  }

  // A missing .lathe/ can mean the project is not set up for Lathe at all, or set up but not yet
  // built — so this remediation covers both rather than assuming a build alone will fix it. No sync
  // script exists yet, so it names each front-end's first command instead.
  public static final String SETUP_REMEDIATION =
      "If this project is not set up for Lathe yet: for Maven, run `%s` and the first build it prints, which change nothing in the project, or add the lathe-maven-extension and run `%s`; for Gradle, run `%s` with `--init-script` and the personal init script from %s, which change nothing in the project, or apply the `%s` settings plugin and run that build; for an OpenJDK checkout, run `%s %s:%s:%s`. Each generates %s."
          .formatted(
              Maven.PERSONAL_SETUP_COMMAND,
              Maven.FIRST_BUILD_COMMAND,
              Gradle.FIRST_BUILD_COMMAND,
              Gradle.SETUP_GUIDE,
              Gradle.PLUGIN_ID,
              Maven.MVN,
              Maven.LATHE_GROUP_ID,
              Maven.OPENJDK_PLUGIN_ARTIFACT_ID,
              Maven.SYNC_GOAL,
              LATHE_DIR);

  // The remaining %s pair is the found and expected SCHEMA_VERSION.
  public static final String SCHEMA_REMEDIATION =
      ".lathe/ was written by another Lathe version (schema %%s, expected %%s). Run `%s` to regenerate it."
          .formatted(SYNC_SCRIPT_COMMAND);

  // The remaining %s is the error's root cause.
  public static final String MANIFEST_UNREADABLE_REMEDIATION =
      "%s/%s could not be read (%%s); dependency sources and cross-module features are off. Run `%s` to regenerate it, and report it with the server log if it persists."
          .formatted(LATHE_DIR, WORKSPACE_JSON, SYNC_SCRIPT_COMMAND);

  // Every front-end writes the manifest, so a workspace with modules and no manifest comes from a
  // sync of part of the build (Maven's -pl writes none; Gradle and OpenJDK always write it), or one
  // that stopped before writing it, on any build tool.
  public static final String MANIFEST_MISSING_REMEDIATION =
      "%s/%s is missing: the last sync covered only part of the build (Maven's `-pl`) or stopped before writing it, so cross-module answers cover only each file's own module. Sync the whole build to write it: `%s`, or set Lathe up again where that script is missing."
          .formatted(LATHE_DIR, WORKSPACE_JSON, SYNC_SCRIPT_COMMAND);

  private LatheLayout() {}

  // Names more than one Maven front-end module uses (lathe-compiler, lathe-maven-extension,
  // lathe-maven-plugin, lathe-openjdk-maven-plugin); a name one module uses lives in that module.
  // Build-neutral modules must not reference them; LatheLayoutTest guards that.
  public static final class Maven {

    public static final String LATHE_GROUP_ID = "io.github.ag-libs";
    public static final String OPENJDK_PLUGIN_ARTIFACT_ID = "lathe-openjdk-maven-plugin";
    public static final String PLUGIN_ARTIFACT_ID = "lathe-maven-plugin";
    public static final String EXTENSION_ARTIFACT_ID = "lathe-maven-extension";
    public static final String MAVEN_COMPILER_PLUGIN_GROUP_ID = "org.apache.maven.plugins";
    public static final String MAVEN_COMPILER_PLUGIN_ARTIFACT_ID = "maven-compiler-plugin";
    public static final String SYNC_GOAL = "sync";
    public static final String MAIN_LAUNCH_GOAL = "main-launch";

    public static final String MVN = "mvn";
    // A test run that captures the tests without running them.
    public static final String CAPTURE_ONLY_ARG = "-D%s=true".formatted(LatheFlags.CAPTURE_ONLY);
    // A project's first build: clean, so every module compiles through Lathe, and a capture-only
    // test run. A sync refreshes after that.
    public static final String FIRST_BUILD_COMMAND =
        "%s clean test %s".formatted(MVN, CAPTURE_ONLY_ARG);
    public static final String PERSONAL_GOAL = "personal";
    // Sets a project up without a change to it: the goal fetches the jars that bring Lathe in and
    // prints the first build with them. -N runs it once, at the root.
    public static final String PERSONAL_SETUP_COMMAND =
        "%s -N %s:%s:%s".formatted(MVN, LATHE_GROUP_ID, PLUGIN_ARTIFACT_ID, PERSONAL_GOAL);
    static final String MVND = "mvnd";
    // Every sync script's Maven run: no download progress in the output the user reads.
    public static final String NO_TRANSFER_PROGRESS = "--no-transfer-progress";
    static final String MAVEN_HOME_PROPERTY = "maven.home";
    static final String MVND_HOME_PROPERTY = "mvnd.home";

    // The Maven that runs this build, for the sync script to run again. Under mvnd, maven.home is
    // the Maven it embeds, so mvnd.home's client wins; plain Maven and the wrapper set maven.home.
    public static Path runningTool(final Properties systemProperties, final boolean windows) {
      final String suffix = windows ? ".cmd" : "";
      final String mvndHome = systemProperties.getProperty(MVND_HOME_PROPERTY);
      if (mvndHome != null) {
        return Path.of(mvndHome, BIN_DIR, MVND + suffix);
      }

      return Path.of(systemProperties.getProperty(MAVEN_HOME_PROPERTY), BIN_DIR, MVN + suffix);
    }

    // Hands each compile's scope from the extension to the compiler shim, which sees only an output
    // directory: system properties cross their classloaders in the one Maven JVM, and the key is
    // the output directory, so parallel module builds never collide.
    private static final String TREE_PROPERTY_PREFIX = "lathe.tree:";

    public static String treeProperty(final String outputDirectory) {
      return TREE_PROPERTY_PREFIX + FileUtil.absolute(outputDirectory);
    }

    // The project's build directory, handed to the shim the same way, keyed by output directory.
    private static final String BUILD_DIR_PROPERTY_PREFIX = "lathe.buildDir:";

    public static String buildDirProperty(final String outputDirectory) {
      return BUILD_DIR_PROPERTY_PREFIX + FileUtil.absolute(outputDirectory);
    }

    // Set by the shim when a compile into the output directory failed in this build, for the
    // extension: with -Dmaven.compiler.failOnError=false (a personal setup's builds) Maven still
    // counts the module built, but its sources are not what the build compiled.
    private static final String COMPILE_FAILED_PROPERTY_PREFIX = "lathe.compileFailed:";

    public static String compileFailedProperty(final String outputDirectory) {
      return COMPILE_FAILED_PROPERTY_PREFIX + FileUtil.absolute(outputDirectory);
    }

    private Maven() {}
  }

  // The names the setup message gives for Gradle; the plugin keeps its own.
  public static final class Gradle {

    public static final String PLUGIN_ID = "io.github.ag-libs.lathe";
    // The task the sync script runs, and its argument that captures the tests without running them.
    public static final String SYNC_TASK = "latheSync";
    public static final String CAPTURE_ONLY_ARG = "-P%s=true".formatted(LatheFlags.CAPTURE_ONLY);
    // A project's first run, for the setup message: it writes .lathe/ without running the tests,
    // and
    // goes on past a test task a build fails for its skipped tests, so every one is captured.
    public static final String FIRST_BUILD_COMMAND =
        "./gradlew %s %s --continue".formatted(SYNC_TASK, CAPTURE_ONLY_ARG);
    // Where the setup message sends a Gradle user for the personal init script: the script names
    // the plugin's version, so it is the guide's to give, not the message's.
    public static final String SETUP_GUIDE =
        "https://github.com/ag-libs/lathe/blob/main/docs/guide/gradle.md#setup";

    private Gradle() {}
  }

  public static Path userCacheRoot() {
    final var override = System.getProperty(LatheFlags.CACHE_ROOT);
    if (override != null) {
      return Path.of(override);
    }

    return Path.of(System.getProperty("user.home"), CACHE_DIR, CACHE_LATHE_DIR);
  }

  public static Path bootstrapLibDir(final String version) {
    return userCacheRoot().resolve(BOOTSTRAP_DIR).resolve(version).resolve(BOOTSTRAP_LIB_DIR);
  }

  public static Path serverVersionDir(final String version) {
    return userCacheRoot().resolve(SERVERS_DIR).resolve(version);
  }

  // Nested like ~/.m2: every segment already appears in the artifact's local-repository path, so
  // it is legal wherever that repository lives. A flat "g:a:v" name is illegal on Windows.
  public static Path artifactDir(
      final Path root, final String groupId, final String artifactId, final String version) {
    return root.resolve(groupId).resolve(artifactId).resolve(version);
  }

  public static Path serversDir() {
    return userCacheRoot().resolve(SERVERS_DIR);
  }

  public static Path latestDir() {
    return userCacheRoot().resolve(LATEST_DIR);
  }

  public static Path logsDir() {
    return userCacheRoot().resolve(LOGS_DIR);
  }

  // Per-session MCP log file, agent-independent; sessionId is the caller's process tag so each
  // agent session maps to one file and files sort chronologically.
  public static Path mcpSessionLog(final String sessionId) {
    return logsDir().resolve("%s%s%s".formatted(MCP_LOG_PREFIX, sessionId, LOG_SUFFIX));
  }

  public static boolean isMcpSessionLog(final Path path) {
    final String name = path.getFileName().toString();
    return name.startsWith(MCP_LOG_PREFIX) && name.endsWith(LOG_SUFFIX);
  }

  public static String cacheName(final String value) {
    return value.replaceAll("[^A-Za-z0-9._-]", "-").replaceAll("-+", "-");
  }

  public static Path reactorLockFile(final Path latheDir) {
    return latheDir.resolve(REACTOR_LOCK_FILE);
  }

  // How the module at the workspace root, whose path is empty, is named to a reader; the sync
  // script takes it too, as the whole project.
  public static final String ROOT_MODULE = ".";

  public static String displayedModule(final String moduleRel) {
    return moduleRel.isEmpty() ? ROOT_MODULE : moduleRel;
  }

  // .lathe/<module>/, relative to the workspace root ("" or "." for the root module).
  public static Path moduleDir(final String module) {
    return Path.of(LATHE_DIR, module);
  }

  public static Path writeLockFile(final Path latheDir) {
    return latheDir.resolve(WRITE_LOCK_FILE);
  }

  public static Path moduleLockFile(final Path moduleDir) {
    return moduleDir.resolve(MODULE_LOCK_FILE);
  }

  public static Path cacheLockFile(final Path cacheEntry) {
    return cacheEntry.resolveSibling(cacheEntry.getFileName() + CACHE_LOCK_SUFFIX);
  }

  // The server's record of what a tree's unchanged callers were compiled against.
  public static String callersFileName(final String sourceTree) {
    return CALLERS_FILE_PREFIX + sourceTree + JSON_SUFFIX;
  }

  public static String paramsFileName(final String sourceTree) {
    return "%s%s%s".formatted(PARAMS_FILE_PREFIX, sourceTree, JSON_SUFFIX);
  }

  public static String compiledStampsFileName(final String sourceTree) {
    return "%s%s%s".formatted(STAMPS_FILE_PREFIX, sourceTree, JSON_SUFFIX);
  }

  // Each compile mirrors its annotation-processor output to a dir of its own, as its classes are,
  // so no compile clobbers another's sources: main's and test's by Maven's names, a Gradle source
  // set's by its name.
  public static String generatedSourcesDir(final String sourceTree) {
    if (sourceTree.startsWith(SOURCE_SET_TREE_PREFIX)) {
      return "generated-%s-sources".formatted(sourceSetName(sourceTree));
    }

    return TEST_CLASSES_DIR.equals(sourceTree) ? GENERATED_TEST_SOURCES : GENERATED_SOURCES;
  }

  // The tree of a Gradle source set other than main and test. Prefixed: module dirs nest by project
  // path, so a bare source-set name could be a subproject's dir.
  public static String sourceSetTree(final String sourceSet) {
    return SOURCE_SET_TREE_PREFIX + sourceSet;
  }

  // The source set a classes-<name> tree is named after.
  public static String sourceSetName(final String sourceSetTree) {
    return sourceSetTree.substring(SOURCE_SET_TREE_PREFIX.length());
  }

  // The test launch a tree's tests replay from: the module's test-launch.json for its test tree, a
  // file of its own for a Gradle source set's (whose test task captures it).
  public static String testLaunchFile(final String sourceTree) {
    return TEST_CLASSES_DIR.equals(sourceTree)
        ? TEST_LAUNCH_FILE
        : "test-launch-%s.json".formatted(sourceTree);
  }

  public static boolean isParamsFile(final Path path) {
    final var name = path.getFileName().toString();
    return name.startsWith(PARAMS_FILE_PREFIX) && name.endsWith(JSON_SUFFIX);
  }

  // The source tree an lsp-params file describes: lsp-params-<tree>.json.
  public static String paramsSourceTree(final Path params) {
    final var name = params.getFileName().toString();
    return name.substring(PARAMS_FILE_PREFIX.length(), name.length() - JSON_SUFFIX.length());
  }
}
