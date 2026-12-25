package io.github.aglibs.lathe.core;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

public final class LatheFlags {

  public static final String DISABLED = "lathe.disabled";
  public static final String FORCE_SYNC = "lathe.sync.force";
  public static final String CAPTURE_ONLY = "lathe.capture.only";
  // The tree whose launch a test JVM captures, when it is not the module's test tree: set by the
  // Gradle plugin on a test task of another source set, in its environment, which is no task input.
  public static final String CAPTURE_TREE_ENV = "LATHE_CAPTURE_TREE";
  // The module directory a test JVM captures for, set by the Gradle plugin on every test task it
  // captures: a build may run the tests elsewhere (Lucene's build/tests-cwd), and the working
  // directory would then name no module.
  public static final String CAPTURE_MODULE_ENV = "LATHE_CAPTURE_MODULE";
  // The Maven phase the sync script builds to, process-test-classes by default: a project whose
  // module compiles against a sibling's shaded jar, which only package makes, sets package.
  public static final String SYNC_PHASE = "lathe.sync.phase";
  // Set by CI services; Lathe stays out of a CI build unless lathe.disabled=false says otherwise.
  public static final String CI_ENV = "CI";
  // JUnit Platform's own switch (1.10+) for discovering tests and reporting them skipped, unrun:
  // how lathe-junit's capture-only mode skips them.
  public static final String JUNIT_DRY_RUN = "junit.platform.execution.dryRun.enabled";
  public static final String BUILD_DIR = "lathe.buildDir";
  public static final String RESULTS_SINK = "lathe.results.sink";
  // Set on a test launch to list the tests it would run, into the results sink, without running
  // them.
  public static final String DISCOVER = "lathe.discover";
  // Lines the test runner prints on stdout around each test, so the server can tell which test's
  // output follows: the marker, then the class, method and parameter types separated by tabs. The
  // leading control character keeps a test's own output from ever matching.
  public static final String TEST_STARTED_MARKER = "\u0001lathe:test-started\t";
  public static final String TEST_FINISHED_MARKER = "\u0001lathe:test-finished\t";
  // The results sink's last line, once every test has run: without it the JVM ended early, whatever
  // its exit code (code under test may call System.exit(0)).
  public static final String RUN_FINISHED_RECORD = "{\"runFinished\":true}";
  // How often the server scans for files changed outside the editor, in ms (default 2000).
  public static final String SCAN_INTERVAL_MS = "lathe.scanIntervalMs";
  // Overrides the user cache root, ~/.cache/lathe by default.
  public static final String CACHE_ROOT = "lathe.cache";
  // Variables naming the agent session that started the MCP server; the first one set tags its log.
  // Claude Code documents its own and Copilot sets its own; Codex and Gemini give theirs only to
  // shell commands or hooks so far, so theirs are listed for when they pass them on.
  public static final List<String> AGENT_SESSION_VARIABLES =
      List.of(
          "CLAUDE_CODE_SESSION_ID",
          "COPILOT_AGENT_SESSION_ID",
          "CODEX_THREAD_ID",
          "GEMINI_SESSION_ID");
  // A launcher's and the MCP router's: the JDK a server runs on instead of the build's (the
  // recorded .lathe/java-home), and JVM options added after the workspace's .lathe/jvm.args.
  public static final String JAVA_HOME_ENV = "LATHE_JAVA_HOME";
  public static final String JVM_OPTS_ENV = "LATHE_JVM_OPTS";

  // For every JVM Lathe starts (its server, launched runs and tests): stdout and stderr in UTF-8,
  // as Lathe reads them, instead of the console code page on Windows. JDK 19+; older JDKs ignore
  // the properties.
  public static final List<String> UTF8_OUTPUT_JVM_ARGS =
      List.of("-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8");

  // For a server JVM whose stdout is its protocol channel (LSP, MCP): JVM startup errors and -Xlog
  // output go to stderr, and both streams are UTF-8. A launcher passes them, and so does the MCP
  // router when it starts a worker.
  public static final List<String> SERVER_STDOUT_GUARD_JVM_ARGS =
      Stream.concat(
              Stream.of(
                  "-XX:+DisplayVMOutputToStderr", "-Xlog:disable", "-Xlog:all=warning:stderr"),
              UTF8_OUTPUT_JVM_ARGS.stream())
          .toList();

  public static final String FORMATTER_GOOGLE = "google";
  public static final String FORMATTER_AOSP = "aosp";
  public static final String FORMATTER_PALANTIR = "palantir";
  public static final String FORMATTER_ECLIPSE = "eclipse";
  public static final String FORMATTER_SPRING = "spring";
  public static final String FORMATTER_NONE = "none";
  public static final String FORMATTER_COMMAND = "command";
  public static final String FORMATTER_COMMAND_FILE = "command-file";
  // The formatters run in-process from jars a sync resolves, rather than an external command.
  public static final Set<String> PINNED_FORMATTERS =
      Set.of(
          FORMATTER_GOOGLE,
          FORMATTER_AOSP,
          FORMATTER_PALANTIR,
          FORMATTER_ECLIPSE,
          FORMATTER_SPRING);
  public static final String FORMAT_FILE_TOKEN = "%FILE%";
  public static final String FORMAT_MODULE_TOKEN = "%MODULE%";
  public static final String FORMAT_MVN_TOKEN = "%MVN%";
  // Stands for each module name in a sync script's per-module arguments.
  public static final String SYNC_MODULE_TOKEN = "{module}";
  // A compile's recorded annotation-processing policy (the build's <proc>) that runs none.
  public static final String PROC_NONE = "none";

  // Spotless step options carried in FormatterSpec.options, named as in the Spotless POM config.
  // Sync fills unset ones from the step's own default<Option>() (a step without one does not
  // support the option).
  public static final String FORMAT_STYLE = "style";
  public static final String FORMAT_STYLE_GOOGLE = "GOOGLE";
  public static final String FORMAT_STYLE_AOSP = "AOSP";
  public static final String FORMAT_STYLE_PALANTIR = "PALANTIR";
  public static final String FORMAT_REFLOW_LONG_STRINGS = "reflowLongStrings";
  public static final String FORMAT_REORDER_IMPORTS = "reorderImports";
  public static final String FORMAT_JAVADOC = "formatJavadoc";
  public static final List<String> FORMAT_STEP_OPTIONS =
      List.of(FORMAT_STYLE, FORMAT_REFLOW_LONG_STRINGS, FORMAT_REORDER_IMPORTS, FORMAT_JAVADOC);
  // The Eclipse formatter profile (Spotless <file>), as an absolute path.
  public static final String FORMAT_FILE = "file";
  // A custom build of the formatter (Spotless <groupArtifact>), groupId:artifactId.
  public static final String FORMAT_GROUP_ARTIFACT = "groupArtifact";

  // The javac internals google-java-format and palantir reach into. A pinned formatter runs in the
  // unnamed module (an isolated classloader), so sync grants them to ALL-UNNAMED in jvm.args.
  public static final List<String> FORMATTER_JAVAC_GRANTS =
      Stream.of("api", "code", "file", "parser", "tree", "util")
          .map("--add-exports=jdk.compiler/com.sun.tools.javac.%s=ALL-UNNAMED"::formatted)
          .toList();

  // Coarse client<->server contract version. The server advertises it via
  // capabilities.experimental.latheProtocol; the standalone client compares it against its own
  // (lua/lathe/version.lua) at on_init and warns on a mismatch, since a git-installed client and a
  // Maven-pinned server can drift. Bump ONLY on a breaking contract change (executeCommand names,
  // init_options shape, custom notifications such as lathe/sync) -- not on every release. A
  // drift-guard test keeps this in lockstep with version.lua's PROTOCOL.
  public static final int LATHE_PROTOCOL = 2;

  // Key under InitializeResult capabilities.experimental that carries LATHE_PROTOCOL to the client.
  public static final String PROTOCOL_CAPABILITY = "latheProtocol";

  private LatheFlags() {}

  public static boolean isDisabled() {
    return isDisabled(System.getProperty(DISABLED), System.getenv(CI_ENV) != null);
  }

  // An explicit lathe.disabled wins either way; otherwise a CI environment disables Lathe. Gradle
  // passes its -P value and its CI variable, which it reads through its own providers.
  public static boolean isDisabled(final String disabled, final boolean ci) {
    if ("true".equals(disabled)) {
      return true;
    }

    if ("false".equals(disabled)) {
      return false;
    }

    return ci;
  }

  // Why lathe.disabled or CI turns Lathe off, worded the same by each build tool, which says it
  // once: a developer whose shell sets CI would otherwise not know why .lathe/ stops updating.
  // option is how that tool sets a property on its command line (-D, -P).
  public static Optional<String> disabledNotice(
      final String disabled, final boolean ci, final String option) {
    if (!isDisabled(disabled, ci)) {
      return Optional.empty();
    }

    return Optional.of(
        "true".equals(disabled)
            ? "[lathe] Off: %s=true; .lathe/ is not updated.".formatted(DISABLED)
            : "[lathe] Off: the %s environment variable is set; .lathe/ is not updated. Add %s%s=false to keep Lathe on."
                .formatted(CI_ENV, option, DISABLED));
  }

  // One message for every unmet requirement, worded the same by each build tool; option is how
  // that tool sets a property on its command line (-D, -P).
  public static String unsupportedBuild(final List<String> unmet, final String option) {
    return "[lathe] This build is older than Lathe supports:%n  - %s%n  To build without Lathe, add %s%s=true"
        .formatted(String.join("%n  - ".formatted(), unmet), option, DISABLED);
  }

  public static boolean isForcedSync() {
    return "true".equals(System.getProperty(FORCE_SYNC));
  }

  public static boolean isCaptureOnly() {
    return "true".equals(System.getProperty(CAPTURE_ONLY));
  }
}
