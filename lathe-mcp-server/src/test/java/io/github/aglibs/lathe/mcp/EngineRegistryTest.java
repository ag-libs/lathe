package io.github.aglibs.lathe.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.mcp.EngineRegistry.CheckoutEngine;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EngineRegistryTest {

  private static final int MOVE_ATTEMPTS = 50;
  private static final long MOVE_RETRY_MS = 100L;

  @TempDir private Path tmp;
  private EngineRegistry registry;

  @AfterEach
  void close() {
    if (registry != null) {
      registry.close();
    }
  }

  @Test
  void route_siblingCheckouts_oneEngineForEach() throws IOException {
    final Path main = checkout("repo");
    final Path feature = checkout("repo-feature");
    registry = new EngineRegistry(main);

    final CheckoutEngine inMain = route(source(main));
    final CheckoutEngine inFeature = route(source(feature));

    assertThat(inMain.root()).isEqualTo(main);
    assertThat(inFeature.root()).isEqualTo(feature);
    assertThat(inFeature.engine()).isNotSameAs(inMain.engine());
    assertThat(route(source(main))).isSameAs(inMain);
  }

  // A call naming no file goes where the last call went; before any, to the start's checkout.
  @Test
  void route_noPath_lastCheckoutUsedElseTheStartsCheckout() throws IOException {
    final Path main = checkout("repo");
    final Path feature = checkout("repo-feature");
    registry = new EngineRegistry(main);

    assertThat(route(null).root()).isEqualTo(main);
    route(source(feature));
    assertThat(route(null).root()).isEqualTo(feature);
  }

  // A worktree removed (git worktree remove): its engine is closed at the next call, which no
  // longer goes there, and a checkout made again at its place gets an engine of its own. Moved
  // away rather than deleted, in one step.
  @Test
  void route_lastCheckoutRemoved_engineClosedAndTheStartsCheckoutUsed() throws IOException {
    final Path main = checkout("repo");
    final Path feature = checkout("repo-feature");
    registry = new EngineRegistry(main);
    final CheckoutEngine removed = route(source(feature));

    moveAway(feature, tmp.resolve("removed"));

    assertThat(route(null).root()).isEqualTo(main);
    assertThatThrownBy(() -> removed.engine().modules()).isInstanceOf(RuntimeException.class);
    checkout("repo-feature");
    assertThat(route(source(feature)).engine()).isNotSameAs(removed.engine());
  }

  @Test
  void route_checkoutStillThere_engineKept() throws IOException {
    final Path main = checkout("repo");
    final Path feature = checkout("repo-feature");
    registry = new EngineRegistry(main);
    final CheckoutEngine kept = route(source(feature));

    route(source(main));

    assertThat(route(source(feature))).isSameAs(kept);
  }

  @Test
  void route_rootDirectory_routesToItsCheckout() throws IOException {
    final Path main = checkout("repo");
    final Path feature = checkout("repo-feature");
    registry = new EngineRegistry(main);

    assertThat(route(feature).root()).isEqualTo(feature);
  }

  // A new worktree is set up from its main checkout's .lathe/ and answered by an engine of its own,
  // never by the checkout it sits in.
  @Test
  void route_worktreeWithoutLathe_seededFromItsMainCheckout() throws IOException {
    final Path main = checkout("repo");
    final Path nested = worktree(main, ".claude/worktrees/x");
    registry = new EngineRegistry(main);
    final CheckoutEngine inMain = route(source(main));

    final CheckoutEngine inNested = route(source(nested));

    assertThat(inNested.root()).isEqualTo(nested);
    assertThat(inNested.engine()).isNotSameAs(inMain.engine());
    assertThat(nested.resolve(LatheLayout.LATHE_DIR)).isDirectory();
  }

  // A session started in a new worktree: its first call naming no file is about that worktree.
  @Test
  void route_noPathFromANewWorktree_seedsTheStartsWorktree() throws IOException {
    final Path main = checkout("repo");
    final Path nested = worktree(main, ".claude/worktrees/x");
    registry = new EngineRegistry(nested);

    assertThat(route(null).root()).isEqualTo(nested);
    assertThat(nested.resolve(LatheLayout.LATHE_DIR)).isDirectory();
  }

  @Test
  void route_worktreeOfACheckoutWithoutLathe_refusedNamingIt() throws IOException {
    final Path main = Files.createDirectories(tmp.resolve("plain"));
    Files.createDirectories(main.resolve(LatheLayout.GIT_DIR));
    final Path nested = worktree(main, ".claude/worktrees/x");
    registry = new EngineRegistry(checkout("repo"));

    assertThatThrownBy(() -> route(source(nested)))
        .isInstanceOf(LatheMcpTools.NoWorkspaceException.class)
        .hasMessage(EngineRegistry.notSetUp(nested));
  }

  @Test
  void route_noLatheAnywhere_refusedNamingTheStart() throws IOException {
    final Path bare = Files.createDirectories(tmp.resolve("bare"));
    registry = new EngineRegistry(bare);

    assertThatThrownBy(() -> route(null))
        .isInstanceOf(LatheMcpTools.NoWorkspaceException.class)
        .hasMessage(EngineRegistry.noWorkspace(bare));
  }

  // A definition leads into Lathe's cache (a dependency's or the JDK's sources): the calls that
  // follow are about the checkout that asked.
  @Test
  void route_fileInLathesCache_goesToTheLastCheckout() throws IOException {
    final Path main = checkout("repo");
    final Path feature = checkout("repo-feature");
    final Path cache = Files.createDirectories(tmp.resolve("cache"));
    final Path dependencySource =
        Files.createDirectories(cache.resolve("deps/g/a/1/com/example")).resolve("Dep.java");
    final String before = System.getProperty(LatheFlags.CACHE_ROOT);
    System.setProperty(LatheFlags.CACHE_ROOT, cache.toString());
    try {
      registry = new EngineRegistry(main);
      route(source(feature));

      assertThat(route(dependencySource).root()).isEqualTo(feature);
    } finally {
      restoreCacheRoot(before);
    }
  }

  // A dependency's file beside the checkout's own is about that checkout, whatever the last was.
  @Test
  void route_checkoutFileAndCacheFile_oneCheckout() throws IOException {
    final Path main = checkout("repo");
    final Path feature = checkout("repo-feature");
    final Path cache = Files.createDirectories(tmp.resolve("cache"));
    final String before = System.getProperty(LatheFlags.CACHE_ROOT);
    System.setProperty(LatheFlags.CACHE_ROOT, cache.toString());
    try {
      registry = new EngineRegistry(main);
      route(source(feature));

      assertThat(registry.route(List.of(cache.resolve("deps/Dep.java"), source(main))))
          .extracting(CheckoutEngine::root)
          .containsExactly(main);
    } finally {
      restoreCacheRoot(before);
    }
  }

  // A call refused for naming two checkouts leaves the last checkout as it was.
  @Test
  void route_twoCheckouts_bothReturnedAndTheLastKept() throws IOException {
    final Path main = checkout("repo");
    final Path feature = checkout("repo-feature");
    registry = new EngineRegistry(main);
    route(source(main));

    assertThat(registry.route(List.of(source(main), source(feature))))
        .extracting(CheckoutEngine::root)
        .containsExactly(main, feature);
    assertThat(route(null).root()).isEqualTo(main);
  }

  // An agent's parallel calls reach the registry on several threads: one checkout, one engine.
  @Test
  void route_parallelFirstCalls_openOneEngine() throws Exception {
    final Path main = checkout("repo");
    final Path feature = checkout("repo-feature");
    registry = new EngineRegistry(main);
    final var start = new CountDownLatch(1);
    final List<CompletableFuture<CheckoutEngine>> calls = new ArrayList<>();
    final ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      for (int i = 0; i < 4; i++) {
        calls.add(
            CompletableFuture.supplyAsync(
                () -> {
                  awaitQuietly(start);
                  return route(source(feature));
                },
                pool));
      }

      start.countDown();

      assertThat(calls)
          .map(CompletableFuture::join)
          .map(CheckoutEngine::engine)
          .containsOnly(calls.get(0).join().engine());
    } finally {
      pool.shutdownNow();
    }
  }

  // Once the session ends, a tool call still running opens no engine nothing would close.
  @Test
  void route_afterClose_opensNone() throws IOException {
    final Path main = checkout("repo");
    registry = new EngineRegistry(main);

    registry.close();

    assertThatThrownBy(() -> route(source(main))).isInstanceOf(IllegalStateException.class);
  }

  private CheckoutEngine route(final Path path) {
    final List<CheckoutEngine> routed = registry.route(path == null ? List.of() : List.of(path));
    assertThat(routed).hasSize(1);
    return routed.get(0);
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

  // A clone's directory under tmp, with a .lathe/.
  private Path checkout(final String name) throws IOException {
    final Path dir = Files.createDirectories(tmp.resolve(name));
    Files.createDirectories(dir.resolve(LatheLayout.GIT_DIR));
    Files.createDirectories(dir.resolve(LatheLayout.LATHE_DIR));
    return dir;
  }

  // The engine holds .lathe/'s write lock open during a pass, and Windows renames no folder with a
  // file open inside: the move is tried again, as a git worktree remove would be.
  private static void moveAway(final Path dir, final Path target) throws IOException {
    for (int attempt = 1; ; attempt++) {
      try {
        Files.move(dir, target);
        return;
      } catch (final AccessDeniedException e) {
        if (attempt == MOVE_ATTEMPTS) {
          throw e;
        }

        pause();
      }
    }
  }

  private static void pause() {
    try {
      Thread.sleep(MOVE_RETRY_MS);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void restoreCacheRoot(final String before) {
    if (before == null) {
      System.clearProperty(LatheFlags.CACHE_ROOT);
    } else {
      System.setProperty(LatheFlags.CACHE_ROOT, before);
    }
  }

  private static Path source(final Path checkout) {
    return checkout.resolve("app/src/main/java/com/example/App.java");
  }

  private static void awaitQuietly(final CountDownLatch latch) {
    try {
      latch.await();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
