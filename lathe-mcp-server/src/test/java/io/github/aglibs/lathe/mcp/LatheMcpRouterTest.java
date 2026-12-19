package io.github.aglibs.lathe.mcp;

import static io.github.aglibs.lathe.mcp.McpFixtures.text;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.LatheLock;
import io.github.aglibs.lathe.core.Platform;
import io.github.aglibs.lathe.mcp.LatheMcpRouter.Setup;
import io.github.aglibs.lathe.mcp.LatheMcpRouter.WorkerStart;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

// The router against fake workers (FakeWorker on the test JDK): a checkout's recorded java-home
// names a fake JDK, a folder with a bin/java, so two checkouts can record two JDKs on a test JDK.
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LatheMcpRouterTest {

  private static final Pattern PID = Pattern.compile("pid=(\\d+)");

  @TempDir private Path tmp;
  private LatheMcpRouter router;

  @AfterEach
  void close() {
    if (router != null) {
      router.close();
    }
  }

  @Test
  void tools_noWorkerYet_everyToolOfThisVersion() {
    router = router(tmp, Map.of());

    assertThat(router.tools())
        .extracting(spec -> spec.tool().name())
        .containsExactlyElementsOf(
            LatheMcpTools.all(paths -> List.of(), McpJsonDefaults.getMapper()).stream()
                .map(spec -> spec.tool().name())
                .toList());
  }

  @Test
  void startInstructions_startInACheckout_theWorkersInstructions() throws IOException {
    final Path checkout = checkout("repo", jdk("jdk-a"));
    router = router(checkout, Map.of());

    assertThat(router.startInstructions()).isEqualTo("fake worker on %s".formatted(jdk("jdk-a")));
  }

  // The session has a workspace: each call says why it is not answered, until a worker starts.
  @Test
  void startInstructions_workerDoesNotStart_thisVersionsInstructions() throws IOException {
    final Path checkout = checkout("repo", tmp.resolve("jdk-removed"));
    router = router(checkout, Map.of());

    assertThat(router.startInstructions()).isEqualTo(LatheMcpServer.INSTRUCTIONS);
  }

  @Test
  void startInstructions_noCheckout_theReasonAfterTheProlog() throws IOException {
    final Path bare = Files.createDirectories(tmp.resolve("bare"));
    router = router(bare, Map.of());

    assertThat(router.startInstructions())
        .startsWith("Lathe has no workspace for this session yet")
        .contains(bare.toString(), LatheLayout.LATHE_DIR);
  }

  // A main checkout and its worktrees, as a session serves them now: one JVM.
  @Test
  void call_twoCheckoutsOnOneJdk_oneWorker() throws IOException {
    final Path main = checkout("repo", jdk("jdk-a"));
    final Path feature = checkout("repo-feature", jdk("jdk-a"));
    router = router(main, Map.of());

    final String inMain = call(source(main));
    final String inFeature = call(source(feature));

    assertThat(pid(inFeature)).isEqualTo(pid(inMain));
    assertThat(inFeature).contains("jdk=%s".formatted(jdk("jdk-a")));
  }

  @Test
  void call_checkoutsOnTwoJdks_aWorkerOnEach() throws IOException {
    final Path lathe = checkout("lathe", jdk("jdk-a"));
    final Path other = checkout("other", jdk("jdk-b"));
    router = router(lathe, Map.of());

    final String inLathe = call(source(lathe));
    final String inOther = call(source(other));

    assertThat(inLathe).contains("jdk=%s".formatted(jdk("jdk-a")), "dir=%s".formatted(lathe));
    assertThat(inOther).contains("jdk=%s".formatted(jdk("jdk-b")), "dir=%s".formatted(other));
    assertThat(pid(inOther)).isNotEqualTo(pid(inLathe));
    assertThat(pid(call(source(lathe)))).isEqualTo(pid(inLathe));
  }

  // Two projects on one JDK: each with its own build's options, whichever was opened first.
  @Test
  void call_checkoutsWithOtherJvmArgsOnOneJdk_aWorkerEach() throws IOException {
    final Path plain = checkout("plain", jdk("jdk-a"));
    final Path flags = checkout("flags", jdk("jdk-a"));
    record(flags, LatheLayout.JVM_ARGS_FILE, "--add-opens=java.base/java.lang=ALL-UNNAMED");
    router = router(plain, Map.of());

    final String inPlain = call(source(plain));
    final String inFlags = call(source(flags));

    assertThat(pid(inFlags)).isNotEqualTo(pid(inPlain));
    assertThat(inFlags).containsAnyOf(startedIn(flags));
    assertThat(pid(call(source(plain)))).isEqualTo(pid(inPlain));
  }

  // What Error Prone's builds record is what every worker is started with.
  @Test
  void call_jvmArgsTheWorkerHasAnyway_oneWorker() throws IOException {
    final String access = "jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED";
    final Path plain = checkout("plain", jdk("jdk-a"));
    final Path flags = checkout("flags", jdk("jdk-a"));
    record(plain, LatheLayout.MCP_ARGS_FILE, "--add-exports\n%s\n".formatted(access));
    record(flags, LatheLayout.MCP_ARGS_FILE, "--add-exports\n%s\n".formatted(access));
    record(flags, LatheLayout.JVM_ARGS_FILE, "--add-exports=%s\n".formatted(access));
    router = router(plain, Map.of());

    assertThat(pid(call(source(flags)))).isEqualTo(pid(call(source(plain))));
  }

  @Test
  void call_checkoutsPinningOtherLatheVersionsOnOneJdk_aWorkerEach() throws IOException {
    final Path older = checkout("older", jdk("jdk-a"));
    final Path newer = checkout("newer", jdk("jdk-a"));
    record(older, LatheLayout.MCP_ARGS_FILE, "-cp lathe-1.jar");
    record(newer, LatheLayout.MCP_ARGS_FILE, "-cp lathe-2.jar");
    router = router(older, Map.of());

    assertThat(pid(call(source(newer)))).isNotEqualTo(pid(call(source(older))));
  }

  @Test
  void call_checkoutSyncedWithOtherJvmArgsSince_aNewWorker() throws IOException {
    final Path checkout = checkout("repo", jdk("jdk-a"));
    router = router(tmp, Map.of());
    final long first = pid(call(source(checkout)));

    record(checkout, LatheLayout.JVM_ARGS_FILE, "--add-opens=java.base/java.lang=ALL-UNNAMED");

    final String after = call(source(checkout));
    assertThat(pid(after)).isNotEqualTo(first);
    assertThat(after).containsAnyOf(startedIn(checkout));
    assertThat(pid(call(null))).isEqualTo(pid(after));
  }

  // The worker of the setup it has now last answered for the other checkout, so it would answer a
  // call naming no file for that one.
  @Test
  void call_noFileAfterASyncToAnotherWorkersSetup_theLastCallsWorker() throws IOException {
    final Path main = checkout("main", jdk("jdk-a"));
    final Path feature = checkout("feature", jdk("jdk-a"));
    record(feature, LatheLayout.MCP_ARGS_FILE, "-cp lathe-older.jar");
    router = router(main, Map.of());
    call(source(main));
    final long inFeature = pid(call(source(feature)));

    Files.copy(
        main.resolve(LatheLayout.LATHE_DIR).resolve(LatheLayout.MCP_ARGS_FILE),
        feature.resolve(LatheLayout.LATHE_DIR).resolve(LatheLayout.MCP_ARGS_FILE),
        StandardCopyOption.REPLACE_EXISTING);

    assertThat(pid(call(null))).isEqualTo(inFeature);
  }

  // Its first sync has not finished: the worker says so, for that checkout.
  @Test
  void call_checkoutWithoutMcpArgs_theWorkerOnItsJdk() throws IOException {
    final Path synced = checkout("synced", jdk("jdk-a"));
    final Path fresh = checkout("fresh", jdk("jdk-a"));
    Files.delete(fresh.resolve(LatheLayout.LATHE_DIR).resolve(LatheLayout.MCP_ARGS_FILE));
    router = router(synced, Map.of());
    final long inSynced = pid(call(source(synced)));

    assertThat(pid(call(source(fresh)))).isEqualTo(inSynced);
  }

  @Test
  void call_checkoutWithoutMcpArgsNoWorkerOnItsJdk_answersWithTheStep() throws IOException {
    final Path synced = checkout("synced", jdk("jdk-a"));
    final Path fresh = checkout("fresh", jdk("jdk-b"));
    Files.delete(fresh.resolve(LatheLayout.LATHE_DIR).resolve(LatheLayout.MCP_ARGS_FILE));
    router = router(synced, Map.of());
    call(source(synced));

    final CallToolResult result = callResult(source(fresh));

    assertThat(result.isError()).isTrue();
    assertThat(text(result)).contains(fresh.toString(), LatheLayout.MCP_ARGS_FILE, "Sync it again");
  }

  // A call naming no file goes where the last call went, as a session's does.
  @Test
  void call_noFile_theLastCallsWorker() throws IOException {
    final Path lathe = checkout("lathe", jdk("jdk-a"));
    final Path other = checkout("other", jdk("jdk-b"));
    router = router(lathe, Map.of());

    call(source(other));

    assertThat(call(null)).contains("jdk=%s".formatted(jdk("jdk-b")));
  }

  // A worktree not yet synced is served on its main checkout's JDK, by a worker started in the
  // worktree, which seeds it: a call naming no file is about the worktree.
  @Test
  void call_linkedWorktreeWithoutLathe_aWorkerInTheWorktree() throws IOException {
    final Path main = checkout("repo", jdk("jdk-a"));
    final Path worktree = worktree(main, "wt");
    router = router(worktree, Map.of());

    assertThat(call(null))
        .contains("jdk=%s".formatted(jdk("jdk-a")))
        .containsAnyOf(startedIn(worktree));
  }

  // A build in a subdirectory of the repository keeps its .lathe/ there.
  @Test
  void call_linkedWorktreeOfABuildInASubdirectory_aWorkerAtItsPlaceInTheWorktree()
      throws IOException {
    final Path main = Files.createDirectories(tmp.resolve("repo"));
    checkout("repo/backend", jdk("jdk-a"));
    Files.delete(main.resolve("backend").resolve(LatheLayout.GIT_DIR));
    final Path backend = Files.createDirectories(worktree(main, "wt").resolve("backend"));
    router = router(tmp, Map.of());

    assertThat(call(source(backend))).containsAnyOf(startedIn(backend));
  }

  @Test
  void call_javaHomeOverride_everyCheckoutOnIt() throws IOException {
    final Path lathe = checkout("lathe", jdk("jdk-a"));
    final Path other = checkout("other", jdk("jdk-b"));
    router = router(lathe, Map.of(LatheFlags.JAVA_HOME_ENV, jdk("jdk-c").toString()));

    assertThat(pid(call(source(other)))).isEqualTo(pid(call(source(lathe))));
    assertThat(call(source(other))).contains("jdk=%s".formatted(jdk("jdk-c")));
  }

  // A JDK update changes the folder the checkout recorded.
  @Test
  void call_recordedJdkNotInstalled_answersWithTheStep() throws IOException {
    final Path checkout = checkout("repo", tmp.resolve("jdk-removed"));
    router = router(tmp, Map.of());

    final CallToolResult result = callResult(source(checkout));

    assertThat(result.isError()).isTrue();
    assertThat(text(result))
        .contains("jdk-removed", "not installed", "Sync", LatheFlags.JAVA_HOME_ENV);
  }

  // As Windows rejects a glob: told to the agent as a tool's error, which it can act on.
  @Test
  void call_pathTheOsRejects_toolError() {
    router = router(tmp, Map.of());

    final CallToolResult result = forward("outline", Map.of("file", "a\0b"));

    assertThat(result.isError()).isTrue();
    assertThat(text(result)).endsWith(": a\0b");
  }

  @Test
  void call_filesOnTwoJdks_refused() throws IOException {
    final Path lathe = checkout("lathe", jdk("jdk-a"));
    final Path other = checkout("other", jdk("jdk-b"));
    router = router(lathe, Map.of());

    final CallToolResult result =
        forward(
            "verify_change",
            Map.of("files", List.of(source(lathe).toString(), source(other).toString())));

    assertThat(result.isError()).isTrue();
    assertThat(text(result))
        .contains(lathe.toString(), other.toString(), "call once for each checkout");
  }

  // An error the worker answers with is the call's answer; the worker keeps serving.
  @Test
  void call_toolTheWorkerLacks_errorAndTheWorkerKept() throws IOException {
    final Path checkout = checkout("repo", jdk("jdk-a"));
    router = router(checkout, Map.of());
    final long worker = pid(call(source(checkout)));

    final CallToolResult lacked =
        forward(FakeWorker.LACKED_TOOL, Map.of("file", source(checkout).toString()));

    assertThat(lacked.isError()).isTrue();
    assertThat(text(lacked)).contains("Unknown tool").doesNotContain("stopped");
    assertThat(pid(call(source(checkout)))).isEqualTo(worker);
  }

  // A worker that dies of a call is replaced: that call says so, and the next starts a new one.
  @Test
  void call_workerDiesAnswering_theNextCallStartsANewOne() throws IOException {
    final Path checkout = checkout("repo", jdk("jdk-a"));
    router = router(checkout, Map.of());
    final long first = pid(call(source(checkout)));

    final CallToolResult failed =
        forward(FakeWorker.FATAL_TOOL, Map.of("file", source(checkout).toString()));

    assertThat(failed.isError()).isTrue();
    assertThat(text(failed))
        .contains("stopped", "the next call starts a new one", "code 1", FakeWorker.FAILURE)
        .doesNotContain(FakeWorker.RUNNING_LOG, "Processor.java");
    assertThat(pid(call(source(checkout)))).isNotEqualTo(first);
  }

  // A JVM's crash report comes on the stream the answers come on.
  @Test
  void call_workersJvmCrashes_saysWhereAndTheReportFile() throws IOException {
    final Path checkout = checkout("repo", jdk("jdk-a"));
    router = router(checkout, Map.of());

    final CallToolResult failed =
        forward(FakeWorker.CRASH_TOOL, Map.of("file", source(checkout).toString()));

    assertThat(failed.isError()).isTrue();
    assertThat(text(failed))
        .contains(FakeWorker.CRASH_SIGNAL, FakeWorker.CRASH_FRAME, FakeWorker.CRASH_FILE)
        .doesNotContain(FakeWorker.CRASH_FOOTER, "core dump", "replay");
  }

  // One that died between calls costs no call; a call naming no file stays with its checkout.
  @Test
  void call_workerDiedIdle_answeredByANewOne() throws Exception {
    final Path start = checkout("repo", jdk("jdk-a"));
    final Path other = checkout("other", jdk("jdk-b"));
    router = router(start, Map.of());
    final long first = pid(call(source(other)));

    final ProcessHandle worker = ProcessHandle.of(first).orElseThrow();
    worker.destroyForcibly();
    worker.onExit().join();

    assertThat(call(null))
        .contains("jdk=%s".formatted(jdk("jdk-b")))
        .doesNotContain("pid=%d ".formatted(first));
  }

  @Test
  void call_anotherJdksWorkerStarting_answeredMeanwhile() throws Exception {
    final Path gated = jdk(FakeWorker.GATED_JDK);
    final Path slow = checkout("slow", gated);
    final Path fast = checkout("fast", jdk("jdk-a"));
    router = router(fast, Map.of());
    final CompletableFuture<String> starting = async(() -> call(source(slow)));
    FakeWorker.awaitFile(gated.resolve(FakeWorker.STARTING));

    assertThat(call(source(fast))).contains("jdk=%s".formatted(jdk("jdk-a")));

    assertThat(starting).isNotDone();
    Files.writeString(gated.resolve(FakeWorker.OPEN), "");
    assertThat(starting.join()).contains("jdk=%s".formatted(gated));
  }

  @Test
  void call_parallelFirstCallsOnOneJdk_oneWorker() throws Exception {
    final Path gated = jdk(FakeWorker.GATED_JDK);
    final Path checkout = checkout("repo", gated);
    router = router(checkout, Map.of());
    final List<CompletableFuture<String>> calls =
        Stream.generate(() -> async(() -> call(source(checkout)))).limit(4).toList();
    FakeWorker.awaitFile(gated.resolve(FakeWorker.STARTING));
    Files.writeString(gated.resolve(FakeWorker.OPEN), "");

    assertThat(calls.stream().map(CompletableFuture::join).map(LatheMcpRouterTest::pid).distinct())
        .hasSize(1);
  }

  // Well within the time a worker that starts but does not answer is given.
  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void call_javaCannotRun_saysSoAtOnce() throws IOException {
    final Path checkout = checkout("repo", jdk("jdk-a"));
    final Path missing = tmp.resolve("no-such-java");
    router =
        new LatheMcpRouter(
            checkout,
            Map.of(),
            (start, env) -> List.of(missing.toString()),
            McpJsonDefaults.getMapper());

    final CallToolResult result = callResult(source(checkout));

    assertThat(result.isError()).isTrue();
    assertThat(text(result)).contains("could not start its worker", missing.toString());
  }

  // As when a jar of the Lathe version it pins is gone: what java says, and the step.
  @Test
  void call_workerExitsStarting_saysWhyAndTheStep() throws IOException {
    final Path checkout = checkout("repo", jdk("jdk-a"));
    router = router(checkout, List.of(testJava(), "-cp", tmp.toString(), "com.example.Gone"));

    final CallToolResult result = callResult(source(checkout));

    assertThat(result.isError()).isTrue();
    assertThat(text(result)).contains("code 1", "com.example.Gone", "Sync that checkout again");
  }

  @Test
  void call_syncedToAnotherSetup_theOldWorkerEnds() throws IOException {
    final Path checkout = checkout("repo", jdk("jdk-a"));
    router = router(checkout, Map.of());
    final ProcessHandle old = worker(call(source(checkout)));

    addOption(checkout);
    final ProcessHandle current = worker(call(source(checkout)));

    old.onExit().join();
    assertThat(current.isAlive()).isTrue();
    assertThat(worker(call(source(checkout)))).isEqualTo(current);
  }

  @Test
  void call_syncedToAnotherSetupWhileAnotherCheckoutHasTheOld_theOldWorkerKept()
      throws IOException {
    final Path synced = checkout("synced", jdk("jdk-a"));
    final Path other = checkout("other", jdk("jdk-a"));
    router = router(synced, Map.of());
    final long old = pid(call(source(synced)));
    call(source(other));

    addOption(synced);

    assertThat(pid(call(source(synced)))).isNotEqualTo(old);
    assertThat(pid(call(source(other)))).isEqualTo(old);
  }

  // Main and worktree move to a new version, and the work goes on in one of them.
  @Test
  void call_everyCheckoutSyncedOneCalled_theOldWorkerEnds() throws IOException {
    final Path main = checkout("main", jdk("jdk-a"));
    final Path feature = checkout("feature", jdk("jdk-a"));
    router = router(main, Map.of());
    final ProcessHandle old = worker(call(source(main)));
    call(source(feature));

    addOption(main);
    addOption(feature);
    call(source(main));

    old.onExit().join();
  }

  // The worker runs in main, as Windows deletes no running process's directory.
  @Test
  void call_lastCheckoutOfASetupRemoved_itsWorkerEnds() throws IOException {
    final Path main = checkout("main", jdk("jdk-a"));
    final Path feature = checkout("feature", jdk("jdk-a"));
    router = router(main, Map.of());
    final ProcessHandle old = worker(call(source(main)));
    call(source(feature));
    addOption(main);
    call(source(main));
    assertThat(old.isAlive()).isTrue();

    FileUtil.deleteDir(feature);
    call(source(main));

    old.onExit().join();
  }

  // As while a sync writes the files again.
  @Test
  void call_mcpArgsMissingForAWhile_theWorkerKept() throws IOException {
    final Path checkout = checkout("repo", jdk("jdk-a"));
    router = router(checkout, Map.of());
    final long worker = pid(call(source(checkout)));
    final Path args = checkout.resolve(LatheLayout.LATHE_DIR).resolve(LatheLayout.MCP_ARGS_FILE);
    final String recorded = Files.readString(args);

    Files.delete(args);
    assertThat(pid(call(source(checkout)))).isEqualTo(worker);

    Files.writeString(args, recorded);
    assertThat(pid(call(source(checkout)))).isEqualTo(worker);
  }

  // A build writes the files one by one, so what they say meanwhile is no setup of the checkout's.
  @Test
  void call_setupChangesDuringABuild_theWorkerKeptUntilItEnds() throws IOException {
    final Path main = checkout("main", jdk("jdk-a"));
    final Path building = checkout("building", jdk("jdk-b"));
    final Path lock = LatheLayout.reactorLockFile(building.resolve(LatheLayout.LATHE_DIR));
    router = router(main, Map.of());
    final ProcessHandle old = worker(call(source(building)));

    LatheLock.acquire(lock);
    addOption(building);
    call(source(main));
    assertThat(worker(call(source(building)))).isEqualTo(old);

    LatheLock.release(lock);
    assertThat(worker(call(source(building)))).isNotEqualTo(old);
    old.onExit().join();
  }

  // The call that started the old worker must not take the checkout back to it.
  @Test
  void call_syncedWhileItsWorkerStarts_answeredByTheNewOne() throws Exception {
    final Path gated = jdk(FakeWorker.GATED_JDK);
    final Path checkout = checkout("repo", gated);
    router = router(checkout, Map.of());
    final CompletableFuture<String> starting = async(() -> call(source(checkout)));
    FakeWorker.awaitFile(gated.resolve(FakeWorker.STARTING));

    record(checkout, LatheLayout.JAVA_HOME_FILE, jdk("jdk-a").toString());
    final long current = pid(call(source(checkout)));
    Files.writeString(gated.resolve(FakeWorker.OPEN), "");

    assertThat(pid(starting.join())).isEqualTo(current);
    assertThat(pid(call(null))).isEqualTo(current);
    final long old = Long.parseLong(Files.readString(gated.resolve(FakeWorker.STARTING)));
    ProcessHandle.of(old).ifPresent(worker -> worker.onExit().join());
  }

  // A test run under way keeps its worker, which ends once it has answered.
  @Test
  void call_syncedToAnotherSetupWhileTheOldWorkerAnswers_answeredThenEnds() throws Exception {
    final Path jdk = jdk("jdk-a");
    final Path checkout = checkout("repo", jdk);
    router = router(checkout, Map.of());
    final ProcessHandle old = worker(call(source(checkout)));
    final CompletableFuture<CallToolResult> slow =
        async(() -> forward(FakeWorker.SLOW_TOOL, Map.of("file", source(checkout).toString())));
    FakeWorker.awaitFile(jdk.resolve(FakeWorker.STARTING));

    addOption(checkout);
    assertThat(worker(call(source(checkout)))).isNotEqualTo(old);

    assertThat(slow).isNotDone();
    Files.writeString(jdk.resolve(FakeWorker.OPEN), "");
    assertThat(worker(text(slow.join()))).isEqualTo(old);
    old.onExit().join();
  }

  @Test
  void close_supersededWorkerAnswering_endsIt() throws Exception {
    final Path jdk = jdk("jdk-a");
    final Path checkout = checkout("repo", jdk);
    router = router(checkout, Map.of());
    final ProcessHandle old = worker(call(source(checkout)));
    final CompletableFuture<CallToolResult> slow =
        async(() -> forward(FakeWorker.SLOW_TOOL, Map.of("file", source(checkout).toString())));
    FakeWorker.awaitFile(jdk.resolve(FakeWorker.STARTING));
    addOption(checkout);
    call(source(checkout));

    router.close();

    old.onExit().join();
    assertThat(slow.join().isError()).isTrue();
  }

  @Test
  void call_syncedToASetupThatDoesNotStart_theOldWorkerKept() throws IOException {
    final Path checkout = checkout("repo", jdk("jdk-a"));
    router =
        new LatheMcpRouter(
            checkout,
            Map.of(),
            (start, env) ->
                start.setup().addedOptions().isEmpty()
                    ? fakeWorker(start, env)
                    : List.of(tmp.resolve("no-such-java").toString()),
            McpJsonDefaults.getMapper());
    final long old = pid(call(source(checkout)));

    addOption(checkout);

    assertThat(callResult(source(checkout)).isError()).isTrue();
    assertThat(pid(call(null))).isEqualTo(old);
  }

  @Test
  void close_workerStarting_returnsAndTheWorkerEnds() throws Exception {
    final Path gated = jdk(FakeWorker.GATED_JDK);
    final Path checkout = checkout("repo", gated);
    router = router(checkout, Map.of());
    final CompletableFuture<CallToolResult> starting = async(() -> callResult(source(checkout)));
    FakeWorker.awaitFile(gated.resolve(FakeWorker.STARTING));

    router.close();

    assertThat(starting).isNotDone();
    Files.writeString(gated.resolve(FakeWorker.OPEN), "");
    starting.join();
    final long pid = Long.parseLong(Files.readString(gated.resolve(FakeWorker.STARTING)));
    ProcessHandle.of(pid).ifPresent(worker -> worker.onExit().join());
  }

  @Test
  void close_workersRunning_endsThem() throws IOException {
    final Path lathe = checkout("lathe", jdk("jdk-a"));
    final Path other = checkout("other", jdk("jdk-b"));
    router = router(lathe, Map.of());
    final List<ProcessHandle> workers =
        List.of(
            ProcessHandle.of(pid(call(source(lathe)))).orElseThrow(),
            ProcessHandle.of(pid(call(source(other)))).orElseThrow());

    router.close();

    workers.forEach(worker -> worker.onExit().join());
    assertThat(workers).noneMatch(ProcessHandle::isAlive);
  }

  // The launcher's order: its fixed options, the workspace's .lathe/jvm.args, LATHE_JVM_OPTS, then
  // the argfile that ends with the entry point.
  @Test
  void workerCommand_jvmArgsAndOptions_inTheLaunchersOrder() throws IOException {
    final Path checkout = checkout("repo", jdk("jdk-a"));
    final Path lathe = checkout.resolve(LatheLayout.LATHE_DIR);
    Files.writeString(lathe.resolve(LatheLayout.JVM_ARGS_FILE), "-Xmx1g");

    final List<String> command =
        LatheMcpRouter.workerCommand(
            new WorkerStart(checkout, checkout, new Setup(jdk("jdk-a"), List.of(), List.of())),
            Map.of(LatheFlags.JVM_OPTS_ENV, " -Da=1  -Db=2 "));

    assertThat(command.get(0)).isEqualTo(javaBinary(jdk("jdk-a")).toString());
    assertThat(command.subList(1, 1 + LatheFlags.SERVER_STDOUT_GUARD_JVM_ARGS.size()))
        .isEqualTo(LatheFlags.SERVER_STDOUT_GUARD_JVM_ARGS);
    assertThat(command)
        .endsWith(
            "@%s".formatted(lathe.resolve(LatheLayout.JVM_ARGS_FILE)),
            "-Da=1",
            "-Db=2",
            "@%s".formatted(lathe.resolve(LatheLayout.MCP_ARGS_FILE)));
  }

  @Test
  void workerCommand_noJvmArgsNoOptions_onlyTheArgfile() throws IOException {
    final Path checkout = checkout("repo", jdk("jdk-a"));

    final List<String> command =
        LatheMcpRouter.workerCommand(
            new WorkerStart(checkout, checkout, new Setup(jdk("jdk-a"), List.of(), List.of())),
            Map.of());

    assertThat(command)
        .hasSize(2 + LatheFlags.SERVER_STDOUT_GUARD_JVM_ARGS.size())
        .endsWith(
            "@%s"
                .formatted(
                    checkout.resolve(LatheLayout.LATHE_DIR).resolve(LatheLayout.MCP_ARGS_FILE)));
  }

  private LatheMcpRouter router(final Path startDir, final Map<String, String> env) {
    return new LatheMcpRouter(
        startDir, env, LatheMcpRouterTest::fakeWorker, McpJsonDefaults.getMapper());
  }

  private static LatheMcpRouter router(final Path startDir, final List<String> command) {
    return new LatheMcpRouter(
        startDir, Map.of(), (start, env) -> command, McpJsonDefaults.getMapper());
  }

  private static String testJava() {
    return javaBinary(Path.of(System.getProperty(LatheLayout.JAVA_HOME_PROPERTY))).toString();
  }

  // FakeWorker on the test JDK, told the JDK its checkout records.
  private static List<String> fakeWorker(final WorkerStart start, final Map<String, String> env) {
    return List.of(
        testJava(),
        "-cp",
        System.getProperty("java.class.path"),
        FakeWorker.class.getName(),
        start.javaHome().toString());
  }

  private static <T> CompletableFuture<T> async(final Supplier<T> call) {
    return CompletableFuture.supplyAsync(call, task -> new Thread(task, "parallel-call").start());
  }

  // A process sees its directory as it was given (a Windows short name) or with its links resolved
  // (macOS).
  private static String[] startedIn(final Path dir) throws IOException {
    return new String[] {"dir=%s ".formatted(dir), "dir=%s ".formatted(dir.toRealPath())};
  }

  private String call(final Path file) {
    final CallToolResult result = callResult(file);
    assertThat(result.isError()).as(text(result)).isNotEqualTo(Boolean.TRUE);
    return text(result);
  }

  private CallToolResult callResult(final Path file) {
    return forward("outline", file == null ? Map.of() : Map.of("file", file.toString()));
  }

  private CallToolResult forward(final String tool, final Map<String, Object> arguments) {
    final SyncToolSpecification spec =
        router.tools().stream()
            .filter(candidate -> candidate.tool().name().equals(tool))
            .findFirst()
            .orElseThrow();
    return spec.callHandler()
        .apply(null, CallToolRequest.builder(tool).arguments(arguments).build());
  }

  // A JDK folder under tmp with a bin/java, real path, as the router keys it.
  private Path jdk(final String name) throws IOException {
    final Path home = Files.createDirectories(tmp.resolve(name).resolve(LatheLayout.BIN_DIR));
    final Path java = javaBinary(home.getParent());
    if (Files.notExists(java)) {
      Files.createFile(java);
    }

    return home.getParent().toRealPath();
  }

  // A clone's directory under tmp, with a .lathe/ that records javaHome and holds an MCP argfile.
  private Path checkout(final String name, final Path javaHome) throws IOException {
    final Path dir = Files.createDirectories(tmp.resolve(name));
    Files.createDirectories(dir.resolve(LatheLayout.GIT_DIR));
    final Path lathe = Files.createDirectories(dir.resolve(LatheLayout.LATHE_DIR));
    Files.writeString(lathe.resolve(LatheLayout.JAVA_HOME_FILE), javaHome.toString());
    Files.writeString(lathe.resolve(LatheLayout.MCP_ARGS_FILE), "-cp lathe.jar");
    return dir.toRealPath();
  }

  private static void record(final Path checkout, final String file, final String text)
      throws IOException {
    Files.writeString(checkout.resolve(LatheLayout.LATHE_DIR).resolve(file), text);
  }

  // A linked worktree of main at name below it, as git worktree add writes one.
  private static Path worktree(final Path main, final String name) throws IOException {
    final Path dir = Files.createDirectories(main.resolve(name));
    final Path gitDir =
        Files.createDirectories(main.resolve(LatheLayout.GIT_DIR).resolve("worktrees/x"));
    Files.writeString(gitDir.resolve("commondir"), "../..");
    Files.writeString(dir.resolve(LatheLayout.GIT_DIR), "gitdir: %s%n".formatted(gitDir));
    return dir;
  }

  private static Path source(final Path checkout) {
    return checkout.resolve("app/src/main/java/com/example/App.java");
  }

  private static Path javaBinary(final Path javaHome) {
    return javaHome.resolve(LatheLayout.BIN_DIR).resolve(Platform.WINDOWS ? "java.exe" : "java");
  }

  // What a sync leaves when the build has come to need an option.
  private static void addOption(final Path checkout) throws IOException {
    record(checkout, LatheLayout.JVM_ARGS_FILE, "--add-opens=java.base/java.lang=ALL-UNNAMED");
  }

  private static ProcessHandle worker(final String answer) {
    return ProcessHandle.of(pid(answer)).orElseThrow();
  }

  private static long pid(final String answer) {
    final Matcher matcher = PID.matcher(answer);
    assertThat(matcher.find()).as(answer).isTrue();
    return Long.parseLong(matcher.group(1));
  }
}
