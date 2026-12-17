package io.github.aglibs.lathe.mcp;

import io.github.aglibs.lathe.core.IOUtil;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.LatheWorkspace;
import io.github.aglibs.lathe.core.Stopwatch;
import io.github.aglibs.lathe.server.LatheEngine;
import io.github.aglibs.validcheck.ValidCheck;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The engines of one MCP session, one per checkout, each opened at the first call about a file in
 * it and closed once its checkout is removed: one session serves the checkout it started in and
 * every worktree the agent works in.
 */
final class EngineRegistry {

  private static final Logger LOG = Logger.getLogger(EngineRegistry.class.getName());

  // A checkout's root and the engine that answers for it.
  record CheckoutEngine(Path root, LatheEngine engine) {
    CheckoutEngine {
      ValidCheck.check().notNull(root, "root").notNull(engine, "engine").validate();
    }
  }

  private final Path startDir;
  // By real root, so two spellings of one checkout never open two engines on it.
  private final Map<Path, CheckoutEngine> engines = new HashMap<>();
  // The checkout of the last call, which a call naming no file goes to.
  private CheckoutEngine last;
  // A tool call still running when the session ends must not open an engine nothing will close.
  private boolean closed;

  EngineRegistry(final Path startDir) {
    this.startDir = startDir;
  }

  // The engines of the checkouts a call is about, from its paths: files, or a directory it names
  // as its root. A file in Lathe's cache (a dependency's or the JDK's sources, where a definition
  // leads) belongs to no checkout of its own; a call with no other path goes to the checkout of the
  // last call, before any call the one the session started in. More than one engine means the
  // caller refuses the call, so only a call one checkout answers becomes the last.
  // The engines of checkouts removed meanwhile (git worktree remove) go first, closed outside the
  // lock, as a close waits for the engine's loop and the calls about other checkouts need not.
  // Between calls such an engine holds little: an engine releases its module sessions and pauses
  // its scan once no request has come for a while. A call still running on it fails, its checkout
  // being gone.
  List<CheckoutEngine> route(final List<Path> paths) {
    for (final CheckoutEngine removed : takeRemoved()) {
      final var watch = Stopwatch.start();
      closeEngine(removed);
      LOG.info(
          () ->
              "[workspace] closed %s, its checkout was removed %dms"
                  .formatted(removed.root(), watch.elapsedMs()));
    }

    return routeTo(paths);
  }

  // Each engine closes on its own, so one that fails leaves no other's compile temp dirs behind.
  // Once: the end of input and a shutdown hook may both close the session.
  synchronized void close() {
    if (closed) {
      return;
    }

    closed = true;
    for (final CheckoutEngine opened : engines.values()) {
      closeEngine(opened);
    }
  }

  // Synchronized because the SDK runs each sync tool handler on Reactor's boundedElastic pool, so
  // an agent's parallel calls reach it on several threads, and two engines opened on one checkout
  // would each start a worker, a watcher and write passes. The lock covers only the lookup and an
  // engine's start, not the tool call.
  private synchronized List<CheckoutEngine> routeTo(final List<Path> paths) {
    checkOpen();
    final Set<CheckoutEngine> routed = new LinkedHashSet<>();
    for (final Path path : paths) {
      if (!path.startsWith(LatheLayout.userCacheRoot())) {
        routed.add(forPath(path));
      }
    }

    if (routed.isEmpty()) {
      routed.add(lastOrStart());
    }

    if (routed.size() == 1) {
      last = routed.iterator().next();
    }

    return List.copyOf(routed);
  }

  // Only a checkout known to be gone: an I/O error on a live one must not close its engine.
  private synchronized List<CheckoutEngine> takeRemoved() {
    checkOpen();
    final List<CheckoutEngine> removed = new ArrayList<>();
    final Iterator<CheckoutEngine> opened = engines.values().iterator();
    while (opened.hasNext()) {
      final CheckoutEngine checkout = opened.next();
      if (Files.notExists(checkout.root())) {
        opened.remove();
        removed.add(checkout);
      }
    }

    if (removed.contains(last)) {
      last = null;
    }

    return List.copyOf(removed);
  }

  private void checkOpen() {
    if (closed) {
      throw new IllegalStateException("the session has ended");
    }
  }

  private static void closeEngine(final CheckoutEngine opened) {
    try {
      opened.engine().close();
    } catch (final RuntimeException e) {
      LOG.log(Level.SEVERE, e, () -> "[workspace] closing %s failed".formatted(opened.root()));
    }
  }

  // A path with no .lathe/ above it in any checkout (a file outside any build) is left to the last
  // checkout's engine, which says whether it reads it.
  private CheckoutEngine forPath(final Path path) {
    final Path dir = Files.isDirectory(path) ? path : path.getParent();
    if (dir == null) {
      return lastOrStart();
    }

    final Optional<CheckoutEngine> inCheckout = inCheckout(dir);
    return inCheckout.isPresent() ? inCheckout.get() : lastOrStart();
  }

  // The engine of dir's workspace. In a linked worktree with no .lathe/, one seeded from its main
  // checkout's, or the reason none can be: never the main checkout's engine. Empty when dir is in
  // no workspace and no worktree.
  private Optional<CheckoutEngine> inCheckout(final Path dir) {
    final Optional<Path> root = LatheWorkspace.rootInCheckout(dir);
    if (root.isPresent()) {
      return Optional.of(open(root.get()));
    }

    final Optional<Path> worktree = LatheWorkspace.worktreeRoot(dir);
    return worktree.isPresent() ? Optional.of(open(seeded(worktree.get(), dir))) : Optional.empty();
  }

  // Under the lock, so parallel first calls about a new worktree seed it once.
  private static Path seeded(final Path worktree, final Path dir) {
    try {
      return WorktreeSeed.seed(worktree, dir)
          .orElseThrow(() -> new LatheMcpTools.NoWorkspaceException(notSetUp(worktree)));
    } catch (final IOException e) {
      LOG.log(Level.SEVERE, e, () -> "[seed] %s failed".formatted(worktree));
      throw new LatheMcpTools.NoWorkspaceException(seedFailed(worktree, e));
    }
  }

  private CheckoutEngine lastOrStart() {
    if (last != null) {
      return last;
    }

    return inCheckout(startDir)
        .orElseThrow(() -> new LatheMcpTools.NoWorkspaceException(noWorkspace(startDir)));
  }

  private CheckoutEngine open(final Path root) {
    final Path real = IOUtil.unchecked(() -> root.toRealPath());
    final CheckoutEngine opened = engines.get(real);
    if (opened != null) {
      return opened;
    }

    final var watch = Stopwatch.start();
    final var engine = new CheckoutEngine(root, new LatheEngine(root));
    engines.put(real, engine);
    LOG.info(() -> "[workspace] opened %s %dms".formatted(root, watch.elapsedMs()));
    return engine;
  }

  static String noWorkspace(final Path dir) {
    return "Lathe found no %s/ in %s or any directory above it, so it has no build to analyze. %s Once a build creates it, the tools use it without a restart."
        .formatted(LatheLayout.LATHE_DIR, dir, LatheLayout.SETUP_REMEDIATION);
  }

  static String notSetUp(final Path worktree) {
    return "The worktree %s has no %s/, and its main checkout has none to set it up from, so Lathe has no build to analyze there. %s Once a build creates it, the tools use it without a restart."
        .formatted(worktree, LatheLayout.LATHE_DIR, LatheLayout.SETUP_REMEDIATION);
  }

  static String seedFailed(final Path worktree, final IOException failure) {
    return "Lathe could not set up the worktree %s from its main checkout's %s/ (%s). %s Once a build creates it, the tools use it without a restart."
        .formatted(
            worktree, LatheLayout.LATHE_DIR, failure.getMessage(), LatheLayout.SETUP_REMEDIATION);
  }
}
