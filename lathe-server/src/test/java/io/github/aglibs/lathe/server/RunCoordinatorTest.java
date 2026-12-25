package io.github.aglibs.lathe.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import io.github.aglibs.lathe.analysis.testing.TestJavac;
import io.github.aglibs.lathe.core.Json;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.LatheUri;
import io.github.aglibs.lathe.core.launch.TestSelection;
import io.github.aglibs.lathe.core.launch.TestSelectionKind;
import io.github.aglibs.lathe.core.schema.LaunchMode;
import io.github.aglibs.lathe.core.schema.MainLaunchData;
import io.github.aglibs.lathe.core.schema.TestFilterData;
import io.github.aglibs.lathe.server.debug.DebugStartResult;
import io.github.aglibs.lathe.server.run.DiscoveredTest;
import io.github.aglibs.lathe.server.run.JdwpOptions;
import io.github.aglibs.lathe.server.run.LaunchOutcome;
import io.github.aglibs.lathe.server.run.LaunchTarget;
import io.github.aglibs.lathe.server.run.TestResult;
import io.github.aglibs.lathe.server.run.TranscriptLine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunCoordinatorTest extends ServiceTestBase {

  private static final String MAIN = TestProcess.class.getName();
  // A debuggee that dies fails well inside RunCoordinator's 15s wait for the JDWP agent, so its
  // failure is not that wait running out.
  private static final long AT_ONCE_S = 10;

  @Test
  void unsupportedFramework_testNgOrOldJUnit4WithoutThePlatform_saysWhyLatheCannotRunIt() {
    final String testNg = "/repo/testng-7.12.0.jar";
    final String oldJUnit4 = "/repo/junit-4.11.jar";

    assertThat(RunCoordinator.unsupportedFramework(List.of("test-classes", testNg)))
        .singleElement()
        .asString()
        .contains("not TestNG");
    assertThat(RunCoordinator.unsupportedFramework(List.of("test-classes", oldJUnit4)))
        .singleElement()
        .asString()
        .contains("4.12 or newer", "JUnit 4.11");
    assertThat(
            RunCoordinator.unsupportedFramework(
                List.of(testNg, oldJUnit4, "/repo/junit-platform-commons-1.14.4.jar")))
        .isEmpty();
    assertThat(RunCoordinator.unsupportedFramework(List.of(testNg, "/repo/junit-4.13.2.jar")))
        .isEmpty();
    assertThat(RunCoordinator.unsupportedFramework(List.of("test-classes"))).isEmpty();
  }

  // TE-21: a module replays on the runner of the JUnit platform its own test classpath holds, so a
  // reactor on JUnit 5 and 6 at once runs both; the workspace's runner when the sync resolved none
  // for that platform, or the module holds no platform jar.
  @Test
  void runnerFor_moduleOnEitherPlatform_itsOwnRunnerElseTheWorkspaces() {
    final List<Path> junit5 = List.of(Path.of("runner5.jar"));
    final List<Path> junit6 = List.of(Path.of("runner6.jar"));
    final List<Path> fallback = List.of(Path.of("fallback.jar"));
    final Map<String, List<Path>> runners = Map.of("1.14.4", junit5, "6.1.3", junit6);
    final String repo = Path.of("m2", "org", "junit").toString();

    assertThat(
            RunCoordinator.runnerFor(
                List.of(
                    Path.of(repo, "junit-jupiter-api-5.14.4.jar").toString(),
                    Path.of(repo, "junit-platform-commons-1.14.4.jar").toString()),
                runners,
                fallback))
        .isEqualTo(junit5);
    assertThat(
            RunCoordinator.runnerFor(
                List.of(Path.of(repo, "junit-platform-commons-6.1.3.jar").toString()),
                runners,
                fallback))
        .isEqualTo(junit6);
    assertThat(
            RunCoordinator.runnerFor(
                List.of(Path.of(repo, "junit-platform-commons-1.9.0.jar").toString()),
                runners,
                fallback))
        .isEqualTo(fallback);
    assertThat(RunCoordinator.runnerFor(List.of("classes"), runners, fallback)).isEqualTo(fallback);
  }

  // Surefire 3.6 runs a JUnit 4 module with a vintage engine of its own, which its captured
  // classpath lacks: the runner's vintage engine stays for it. A module with its own vintage engine
  // (two engines with one ID fail the launch), or without a JUnit 4 it runs, goes without.
  @Test
  void runnerFor_junit4WithoutVintage_keepsTheRunnersVintageEngineOnlyThere() {
    final String repo = Path.of("m2", "org", "junit").toString();
    final Path vintage = Path.of(repo, "junit-vintage-engine-6.1.3.jar");
    final List<Path> runner = List.of(Path.of("lathe-test-runner.jar"), vintage);
    final String junit4 = Path.of(repo, "junit-4.13.2.jar").toString();

    assertThat(RunCoordinator.runnerFor(List.of("test-classes", junit4), Map.of(), runner))
        .isEqualTo(runner);
    assertThat(
            RunCoordinator.runnerFor(
                List.of(junit4, Path.of(repo, "junit-vintage-engine-6.0.0.jar").toString()),
                Map.of(),
                runner))
        .containsExactly(Path.of("lathe-test-runner.jar"));
    assertThat(
            RunCoordinator.runnerFor(
                List.of(Path.of(repo, "junit-jupiter-api-6.1.3.jar").toString()), Map.of(), runner))
        .containsExactly(Path.of("lathe-test-runner.jar"));
    // The engine refuses JUnit 4 before 4.12, which a Jupiter module may hold through a library.
    assertThat(
            RunCoordinator.runnerFor(
                List.of(Path.of(repo, "junit-4.11.jar").toString()), Map.of(), runner))
        .containsExactly(Path.of("lathe-test-runner.jar"));
  }

  // The debug readiness gate: attachDebugHost waits on the future jdwpReadyConsumer completes when
  // the JVM's JDWP "Listening for transport ..." banner is drained -- replacing the old TCP probe
  // that the agent misread as a failed handshake. Covered here at the consumer, so no suspended JVM
  // or socket is needed; a probe-based test would exercise only the removed
  // PortUtil.awaitAccepting.
  @Test
  void jdwpReadyConsumer_listeningBanner_completesReadyAndForwards() {
    final var ready = new CompletableFuture<Void>();
    final var seen = new AtomicReference<TranscriptLine>();
    final Consumer<TranscriptLine> consumer =
        RunCoordinator.jdwpReadyConsumer(new JdwpOptions(37591), ready, seen::set);

    final var banner =
        new TranscriptLine(
            TranscriptLine.Stream.STDOUT, "Listening for transport dt_socket at address: 37591");
    consumer.accept(banner);

    assertThat(ready).isCompleted();
    assertThat(seen.get()).isEqualTo(banner);
  }

  @Test
  void jdwpReadyConsumer_nonBannerLine_forwardsWithoutCompleting() {
    final var ready = new CompletableFuture<Void>();
    final var seen = new AtomicReference<TranscriptLine>();
    final Consumer<TranscriptLine> consumer =
        RunCoordinator.jdwpReadyConsumer(new JdwpOptions(37591), ready, seen::set);

    final var line = new TranscriptLine(TranscriptLine.Stream.STDOUT, "Starting AppServer");
    consumer.accept(line);

    assertThat(ready).isNotCompleted();
    assertThat(seen.get()).isEqualTo(line);
  }

  // The debug session-end outcome: attachDebugHost publishes what session.onExit() produced, or a
  // blocked outcome when the JVM died before one was read -- so the client's results wait always
  // completes. Covered here at the derivation, so no suspended JVM or DAP host is needed.
  @Test
  void finishedOutcome_completedOutcome_returnedAsIs() {
    final var completed =
        LaunchOutcome.completed(
            0,
            List.of(new TranscriptLine(TranscriptLine.Stream.STDOUT, "ok")),
            List.of(
                new TestResult(
                    "com.example.Foo",
                    "bar",
                    "",
                    "passed",
                    "",
                    -1,
                    -1,
                    "bar()",
                    null,
                    null,
                    List.of(),
                    List.of(),
                    null)));

    assertThat(RunCoordinator.finishedOutcome(completed, null)).isSameAs(completed);
  }

  @Test
  void finishedOutcome_nullOutcome_returnsBlockedNamingTheFailure() {
    final var error = new IllegalStateException("jvm crashed");

    final LaunchOutcome finished = RunCoordinator.finishedOutcome(null, error);

    assertThat(finished.launched()).isFalse();
    assertThat(finished.blockedReasons()).hasSize(1);
    assertThat(finished.blockedReasons().get(0)).contains("jvm crashed");
  }

  // A discover run's records become one entry per position id (an inherited @Nested class reaches
  // the same test twice), labelled by method, with the source file's URI when there is one.
  @Test
  void discoveredTests_discoverRecords_oneEntryPerPositionWithItsSource(@TempDir final Path dir) {
    final Path source = dir.resolve("FooTest.java");
    final List<TestResult> records =
        List.of(
            discovered("com.x.FooTest", "a", ""),
            discovered("com.x.FooTest", "a", ""),
            discovered("com.x.FooTest", "p", "java.lang.String"),
            discovered("com.x.NoSourceTest", "b", ""));

    assertThat(
            RunCoordinator.discoveredTests(
                records, Map.of("com.x.FooTest", source.toString(), "com.x.NoSourceTest", "")))
        .containsExactly(
            new DiscoveredTest("com.x.FooTest#a()", "a", LatheUri.fromPath(source)),
            new DiscoveredTest("com.x.FooTest#p(java.lang.String)", "p", LatheUri.fromPath(source)),
            new DiscoveredTest("com.x.NoSourceTest#b()", "b", ""));
  }

  private static TestResult discovered(
      final String className, final String methodName, final String parameterTypes) {
    return new TestResult(
        className,
        methodName,
        parameterTypes,
        "discovered",
        "",
        -1,
        -1,
        methodName,
        null,
        null,
        List.of(),
        List.of(),
        null);
  }

  // Every run takes the build's class-name filter; the runner decides what it narrows.
  @Test
  void withClassNameFilter_anyRun_appendsTheFilter() {
    final var filter = new TestFilterData(List.of(".*Test"), List.of(".*\\$.*"));
    final var pkg = new TestSelection(TestSelectionKind.PACKAGE, "com.x");
    final var cls = new TestSelection(TestSelectionKind.CLASS, "com.x.FooIT");

    assertThat(RunCoordinator.withClassNameFilter(List.of(pkg, cls), filter))
        .containsExactly(
            pkg,
            cls,
            new TestSelection(TestSelectionKind.CLASS_NAME_INCLUDE, ".*Test"),
            new TestSelection(TestSelectionKind.CLASS_NAME_EXCLUDE, ".*\\$.*"));
  }

  @Test
  void withClassNameFilter_emptyFilter_keepsTheSelections() {
    final var cls = new TestSelection(TestSelectionKind.CLASS, "com.x.FooIT");

    assertThat(RunCoordinator.withClassNameFilter(List.of(cls), new TestFilterData(null, null)))
        .containsExactly(cls);
  }

  // A cancel that comes while the launch is still being prepared, off the loop, is kept: the JVM
  // is cancelled as soon as it is spawned, for a run (its outcome is the killed JVM's) and for a
  // debug (no debugger attaches to it).
  @Test
  void runAndDebugMain_cancelledBeforeTheJvmStarts_killedAsItStarts() throws Exception {
    writeMainLaunch(List.of("sleep"), List.of());
    host.initialize(tmp);

    final LaunchOutcome run =
        host.onLoopFuture(
                session -> {
                  final var started =
                      session.runs().runFuture(new LaunchTarget.Main("app", MAIN), "run-1");
                  session.runs().cancelRun("run-1");
                  return started;
                })
            .get(TIMEOUT_S, TimeUnit.SECONDS);
    final CompletableFuture<DebugStartResult> debug =
        host.onLoopFuture(
            session -> {
              final var started =
                  session.runs().debugFuture(new LaunchTarget.Main("app", MAIN), "debug-1");
              session.runs().cancelRun("debug-1");
              return started;
            });

    assertThat(run.launched()).isTrue();
    assertThat(run.exitCode()).isNotZero();
    assertThatThrownBy(() -> debug.get(TIMEOUT_S, TimeUnit.SECONDS))
        .hasMessageContaining("the debuggee ended before the debugger attached");
    verify(client, timeout(TIMEOUT_MS))
        .testFinished(argThat(finished -> finished.token().equals("debug-1")));
  }

  // A module's tests are looked up off the loop before anything launches: a cancel meanwhile keeps
  // its JVM from starting, and frees the token.
  @Test
  void runModule_cancelledWhileItsTestsAreLookedUp_startsNothing() throws Exception {
    writeMainLaunch(List.of("sleep"), List.of());
    host.initialize(tmp);

    for (int run = 0; run < 2; run++) {
      final RunCoordinator.ModuleRun cancelled =
          host.onLoopFuture(
                  session -> {
                    final var started = session.runs().runModuleFuture("app", "module-1");
                    session.runs().cancelRun("module-1");
                    return started;
                  })
              .get(TIMEOUT_S, TimeUnit.SECONDS);

      assertThat(cancelled.outcome().blockedReasons())
          .containsExactly("cancelled before it started");
    }
  }

  // A debuggee whose agent listens gets a DAP host; one whose JVM exits first (a bad JVM option)
  // fails at once rather than after the JDWP wait.
  @Test
  void debugMainFuture_agentListensOrJvmExitsFirst_attachesOrFailsAtOnce() throws Exception {
    writeMainLaunch(List.of("sleep"), List.of());
    host.initialize(tmp);

    final DebugStartResult attached =
        host.onLoopFuture(
                session ->
                    session.runs().debugFuture(new LaunchTarget.Main("app", MAIN), "debug-1"))
            .get(TIMEOUT_S, TimeUnit.SECONDS);
    host.onLoop(
            session -> {
              session.runs().cancelRun("debug-1");
              return true;
            })
        .get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(attached.dapPort()).isPositive();
    assertThat(attached.jdwpPort()).isPositive();
    verify(client, timeout(TIMEOUT_MS))
        .testFinished(argThat(finished -> finished.token().equals("debug-1")));

    writeMainLaunch(List.of("sleep"), List.of("-XX:+LatheNoSuchOption"));
    final CompletableFuture<DebugStartResult> failed =
        host.onLoopFuture(
            session -> session.runs().debugFuture(new LaunchTarget.Main("app", MAIN), "debug-2"));

    // The JVM's own reason, which the editor otherwise never shows.
    assertThatThrownBy(() -> failed.get(AT_ONCE_S, TimeUnit.SECONDS))
        .hasMessageContaining("the debuggee ended before the debugger attached")
        .hasMessageContaining("(exit 1)")
        .hasMessageContaining("LatheNoSuchOption");
  }

  // The module's main launch runs TestProcess on the test JDK, with the arguments and JVM options
  // of the module's default main run config, read fresh by every launch.
  private void writeMainLaunch(final List<String> args, final List<String> jvmArgs)
      throws Exception {
    final Path moduleDir =
        Files.createDirectories(tmp.resolve(LatheLayout.LATHE_DIR).resolve("app"));
    Json.write(
        new MainLaunchData(
            LaunchMode.CLASSPATH,
            System.getProperty(LatheLayout.JAVA_HOME_PROPERTY),
            null,
            List.of(),
            List.of(TestJavac.jarOf(TestProcess.class).toString()),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            tmp.toString()),
        moduleDir.resolve(LatheLayout.MAIN_LAUNCH_FILE));
    Files.writeString(
        tmp.resolve(LatheLayout.LATHE_DIR).resolve(LatheLayout.RUN_CONFIG_LOCAL_FILE),
        Json.toJson(
            Map.of(
                "defaults",
                List.of(
                    Map.of("module", "app", "kind", "MAIN", "args", args, "jvmArgs", jvmArgs)))));
  }
}
