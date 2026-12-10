package io.github.aglibs.lathe.install;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.Platform;
import io.github.aglibs.validcheck.ValidationException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

// Runs the rendered script (the .cmd on Windows) against a stub tool that echoes how it was
// started, so the tests check behavior (tool, JDK, cwd, arguments), not the script's text. The stub
// and the JDK live under paths with a space and a quote, which the script must pass through intact.
class SyncScriptTest {

  private static final List<String> FIXED = List.of("--quiet", "-Dcache=false");

  @TempDir Path tmp;
  private Path root;
  private Path tool;
  private Path jdk;

  @BeforeEach
  void setUp() throws Exception {
    root = Files.createDirectories(tmp.resolve("workspace"));
    tool =
        Files.createDirectories(tmp.resolve("o'neil tools"))
            .resolve(LatheLayout.scriptName("build", Platform.WINDOWS));
    jdk = Files.createDirectories(tmp.resolve("my jdk"));
    Files.writeString(
        tool,
        Platform.WINDOWS
            ? "@echo off\r\necho build cwd=%CD% JAVA_HOME=%JAVA_HOME% args=%*\r\n"
            : "#!/bin/sh\necho \"build cwd=$(pwd -P) JAVA_HOME=$JAVA_HOME args=$*\"\n");
    assertThat(tool.toFile().setExecutable(true)).isTrue();
  }

  @Test
  void render_scopedFrontEnd_runsTheBuildsToolAndJdk_withTestsGoalsAndModuleArgs()
      throws Exception {
    final var maven =
        script(
            List.of("sync"),
            List.of("test", "-Dcapture=true"),
            List.of("-pl", LatheFlags.SYNC_MODULE_TOKEN),
            List.of("-am"));

    final Result full = run(maven);
    // cmd's %CD% keeps the path the script was started by, short names included.
    final Path cwd = Platform.WINDOWS ? root : root.toRealPath();
    assertThat(full.stdout())
        .isEqualTo("build cwd=%s JAVA_HOME=%s args=--quiet -Dcache=false sync".formatted(cwd, jdk));
    assertThat(full.stderr())
        .isEqualTo("lathe-sync: %s --quiet -Dcache=false sync".formatted(tool));
    assertThat(run(maven, "--tests").stdout())
        .endsWith("args=--quiet -Dcache=false test -Dcapture=true");
    assertThat(run(maven, "app", "core").stdout())
        .endsWith("args=--quiet -Dcache=false sync -pl app -pl core -am");
    assertThat(run(maven, "--tests", "app").stdout())
        .endsWith("args=--quiet -Dcache=false test -Dcapture=true -pl app -am");
    // The root module, as the answers name it, is the whole project, whatever else is named.
    assertThat(run(maven, ".").stdout()).endsWith("args=--quiet -Dcache=false sync");
    assertThat(run(maven, "--tests", "app", ".").stdout())
        .endsWith("args=--quiet -Dcache=false test -Dcapture=true");

    // A front-end that resolves upstream itself (Gradle) has nothing after the modules, and its
    // module option belongs to the task, so it must follow it.
    final var gradle =
        script(
            List.of("latheSync"),
            List.of("latheSync", "-Pcapture=true"),
            List.of("--module", LatheFlags.SYNC_MODULE_TOKEN),
            List.of());
    assertThat(run(gradle, "app", "core").stdout())
        .endsWith("args=--quiet -Dcache=false latheSync --module app --module core");
    assertThat(run(gradle, "--tests", "app").stdout())
        .endsWith("args=--quiet -Dcache=false latheSync -Pcapture=true --module app");
    assertThat(run(gradle, ".").stdout()).endsWith("args=--quiet -Dcache=false latheSync");
  }

  // A sync from the editor after the user moved to another JDK: the build runs on it, and records
  // it, as one run by hand would.
  @Test
  void render_callerJavaHomeSet_runsTheBuildOnTheCallersJdk() throws Exception {
    final Path callerJdk = Files.createDirectories(tmp.resolve("newer jdk"));
    final var maven = script(List.of("sync"), List.of(), List.of(), List.of());

    final Result result = run(maven, Map.of("JAVA_HOME", callerJdk.toString()));

    assertThat(result.stdout()).contains("JAVA_HOME=%s args=".formatted(callerJdk));
    assertThat(run(maven).stdout()).contains("JAVA_HOME=%s args=".formatted(jdk));
  }

  @Test
  void render_frontEndIgnoringArguments_warnsAndRunsTheWholeSync() throws Exception {
    final var openJdk = script(List.of("plugin:sync"), List.of(), List.of(), List.of());

    final Result result = run(openJdk, "--tests", "java.base");

    assertThat(result.stdout()).endsWith("args=--quiet -Dcache=false plugin:sync");
    assertThat(result.stderr()).startsWith("lathe-sync: arguments ignored;");
  }

  @Test
  void write_unchangedScript_isNotRewritten() throws Exception {
    final SyncScript script = script(List.of("sync"), List.of(), List.of(), List.of());
    script.write(root);
    final Path file = root.resolve(LatheLayout.LATHE_DIR).resolve(LatheLayout.SYNC_SCRIPT);
    final var stamp = FileTime.fromMillis(1_000_000L);
    Files.setLastModifiedTime(file, stamp);

    script.write(root);

    assertThat(Files.getLastModifiedTime(file)).isEqualTo(stamp);
    assertThat(file).isExecutable();
    assertThat(Files.readString(file)).isEqualTo(script.render());
  }

  @Test
  void render_toolGone_failsWithTheRegenerateHint() throws Exception {
    final var script = script(List.of("sync"), List.of(), List.of(), List.of());
    Files.delete(tool);

    final Process process = start(script, Map.of());

    assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
    assertThat(process.exitValue()).isEqualTo(1);
    assertThat(read(process.getErrorStream().readAllBytes()))
        .contains("%s not found; run a Lathe-enabled build".formatted(tool));
  }

  @Test
  void render_requiredFileGone_failsWithTheSetupHint_whilePresentRunsTheBuild() throws Exception {
    final Path extension =
        Files.writeString(tool.resolveSibling("lathe ext'1.jar"), "", StandardCharsets.UTF_8);
    // An ext class path may name a classes directory too.
    final Path classes = Files.createDirectories(tool.resolveSibling("ext classes"));
    final Path core =
        Files.writeString(tool.resolveSibling("lathe-core.jar"), "", StandardCharsets.UTF_8);
    final var script =
        new SyncScript(
            tool,
            jdk,
            List.of(extension, classes, core),
            FIXED,
            List.of("sync"),
            List.of(),
            List.of(),
            List.of());
    assertThat(run(script).stdout()).endsWith("args=--quiet -Dcache=false sync");
    Files.delete(core);

    final Process process = start(script, Map.of());

    assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
    assertThat(process.exitValue()).isEqualTo(1);
    assertThat(read(process.getInputStream().readAllBytes())).isEmpty();
    assertThat(read(process.getErrorStream().readAllBytes()))
        .contains(
            "%s not found; it brought Lathe into this build, so set Lathe up for this project again"
                .formatted(core));
  }

  // The render_ tests run the cmd script on Windows; this checks the text for what cmd.exe needs.
  @Test
  void cmd_crlfScriptRunsTheBuildsTool_withTestsAndModuleArgs_quotingAndDoublingPercent() {
    final var maven =
        new SyncScript(
            tool,
            jdk,
            List.of(tmp.resolve("o'neil tools").resolve("ext 100%.jar")),
            List.of("--quiet", "-Dlog=100%"),
            List.of("sync"),
            List.of("test", "-Dcapture=true"),
            List.of("-pl", LatheFlags.SYNC_MODULE_TOKEN),
            List.of("-am"));
    final String script = maven.cmd();
    final List<String> lines = List.of(script.split("\r\n"));

    assertThat(script.replace("\r\n", "")).doesNotContain("\n");
    assertThat(lines)
        .startsWith("@echo off")
        .contains(
            "chcp 65001 >nul",
            "set \"tool=%s\"".formatted(tool),
            "set \"goal=sync\"",
            "if not \"%~1\"==\"--tests\" goto modules",
            "set \"goal=test -Dcapture=true\"",
            "set \"scope=%scope% -pl %~1\"",
            "if \"%~1\"==\".\" set \"whole=1\"",
            "if defined whole set \"scope=\"",
            "if defined scope set \"scope=%scope% -am\"",
            "set \"required=%s\"".formatted(tmp.resolve("o'neil tools").resolve("ext 100%%.jar")),
            "if not exist \"%required%\" goto missing",
            "if not defined JAVA_HOME set \"JAVA_HOME=%s\"".formatted(jdk),
            "call \"%tool%\" \"--quiet\" \"-Dlog=100%%\" %goal% %scope%",
            "exit /b %ERRORLEVEL%");
    // A ')' in an expanded path (Program Files (x86)) would end a parenthesized block early.
    assertThat(lines).noneMatch(line -> line.contains("(") && line.contains("%"));

    final String openJdk = script(List.of("plugin:sync"), List.of(), List.of(), List.of()).cmd();
    assertThat(openJdk)
        .contains("lathe-sync: arguments ignored;")
        .contains("call \"%tool%\" \"--quiet\" \"-Dcache=false\" plugin:sync");
  }

  @Test
  void constructor_invalidComponents_throw() {
    final List<String> goals = List.of("sync");
    final List<String> module = List.of("-pl", LatheFlags.SYNC_MODULE_TOKEN);
    assertThatThrownBy(
            () ->
                new SyncScript(
                    Path.of("mvn"), jdk, List.of(), FIXED, goals, List.of(), List.of(), List.of()))
        .as("relative tool")
        .isInstanceOf(ValidationException.class)
        .hasMessageContaining("tool must be an absolute path");
    assertThatThrownBy(
            () -> new SyncScript(tool, jdk, List.of(), FIXED, goals, List.of(), module, List.of()))
        .as("modules without --tests goals")
        .isInstanceOf(ValidationException.class);
    assertThatThrownBy(
            () ->
                new SyncScript(
                    tool, jdk, List.of(), FIXED, goals, goals, List.of("-pl"), List.of()))
        .as("module args without the module token")
        .isInstanceOf(ValidationException.class)
        .hasMessageContaining("moduleArgs must contain {module}");
    assertThatThrownBy(
            () ->
                new SyncScript(
                    tool,
                    jdk,
                    List.of(),
                    FIXED,
                    List.of("two words"),
                    List.of(),
                    List.of(),
                    List.of()))
        .as("whitespace in an unquoted arg")
        .isInstanceOf(ValidationException.class);
    assertThatThrownBy(
            () ->
                new SyncScript(
                    tool,
                    jdk,
                    List.of(Path.of("ext.jar")),
                    FIXED,
                    goals,
                    List.of(),
                    List.of(),
                    List.of()))
        .as("relative required file")
        .isInstanceOf(ValidationException.class)
        .hasMessageContaining("requiredFiles must be absolute paths");
  }

  private SyncScript script(
      final List<String> goals,
      final List<String> testsGoals,
      final List<String> moduleArgs,
      final List<String> afterModules) {
    return new SyncScript(tool, jdk, List.of(), FIXED, goals, testsGoals, moduleArgs, afterModules);
  }

  private record Result(String stdout, String stderr) {
    private Result {
      stdout = stdout.strip();
      stderr = stderr.strip();
    }
  }

  private Result run(final SyncScript script, final String... args) throws Exception {
    return run(script, Map.of(), args);
  }

  private Result run(
      final SyncScript script, final Map<String, String> callerEnv, final String... args)
      throws Exception {
    final Process process = start(script, callerEnv, args);
    assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
    assertThat(process.exitValue()).isZero();
    return new Result(
        read(process.getInputStream().readAllBytes()),
        read(process.getErrorStream().readAllBytes()));
  }

  // Writes the script where the build would and starts it from an unrelated cwd with a bare
  // environment, so nothing but the script's own literals and callerEnv can pick the tool or the
  // JDK.
  private Process start(
      final SyncScript script, final Map<String, String> callerEnv, final String... args)
      throws Exception {
    final Path latheDir = Files.createDirectories(root.resolve(LatheLayout.LATHE_DIR));
    final Path file = latheDir.resolve(LatheLayout.SYNC_SCRIPT);
    Files.writeString(file, script.render());
    assertThat(file.toFile().setExecutable(true)).isTrue();
    final var command = new ArrayList<String>();
    command.add(file.toString());
    command.addAll(List.of(args));
    final var builder = new ProcessBuilder(command).directory(tmp.toFile());
    final Map<String, String> environment = builder.environment();
    // cmd.exe needs SystemRoot, and chcp from System32. System.getenv ignores case on Windows,
    // where a parent such as Git Bash may pass the name on uppercased.
    final String systemRoot = System.getenv("SystemRoot");
    environment.clear();
    if (Platform.WINDOWS) {
      environment.put("SystemRoot", systemRoot);
      environment.put("PATH", Path.of(systemRoot, "System32").toString());
    } else {
      environment.put("PATH", "/usr/bin:/bin");
    }

    environment.putAll(callerEnv);
    return builder.start();
  }

  // cmd passes arguments on as written, quoted and with an empty scope's spaces, so neither counts.
  private static String read(final byte[] bytes) {
    return new String(bytes, StandardCharsets.UTF_8).replace("\"", "").replaceAll(" +", " ");
  }
}
