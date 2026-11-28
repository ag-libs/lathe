package io.github.aglibs.lathe.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.junit.jupiter.api.Test;

class IdleReleaseTest extends ServiceTestBase {

  private static final long QUIET = 0;
  private static final long BUSY = Long.MAX_VALUE;

  private final AtomicInteger collections = new AtomicInteger();

  // The round that releases the closed file's session collects nothing yet; the next collects once,
  // and the one after it, with nothing more released, does not collect again.
  @Test
  void releaseIdleSessions_editorClosedFile_releasesThenCollectsOnce() throws Exception {
    final Path user = openUser(false);
    service.didClose(
        new DidCloseTextDocumentParams(new TextDocumentIdentifier(user.toUri().toString())));

    assertThat(rounds(QUIET, QUIET, QUIET)).containsExactly(1, 0, 0);
    assertThat(collections).hasValue(1);
  }

  @Test
  void releaseIdleSessions_editorOpenFile_keepsTheSessionWithoutCollecting() throws Exception {
    openUser(false);

    assertThat(rounds(QUIET, QUIET, QUIET)).containsExactly(0, 0, 0);
    assertThat(collections).hasValue(0);
  }

  // The engine's documents follow the disk and no one sees them, so their modules' sessions go.
  @Test
  void releaseIdleSessions_engineOpenFile_releasesThenCollectsOnce() throws Exception {
    openUser(true);

    assertThat(rounds(QUIET, QUIET, QUIET)).containsExactly(1, 0, 0);
    assertThat(collections).hasValue(1);
  }

  // A session unused long enough goes while the user works in another module; the collection,
  // which stops every thread, waits until the server is quiet.
  @Test
  void releaseIdleSessions_serverBusy_collectsOnlyOnceQuiet() throws Exception {
    final Path user = openUser(false);
    service.didClose(
        new DidCloseTextDocumentParams(new TextDocumentIdentifier(user.toUri().toString())));

    assertThat(rounds(BUSY, BUSY, BUSY)).containsExactly(1, 0, 0);
    assertThat(collections).hasValue(0);
    assertThat(rounds(QUIET, QUIET)).containsExactly(0, 0);
    assertThat(collections).hasValue(1);
  }

  private Path openUser(final boolean documentsFollowDisk) throws Exception {
    final Path user = depWithUsers(1).users().get(0);
    host.setDocumentsFollowDisk(documentsFollowDisk);
    host.initialize(tmp);
    awaitStartup();
    openDoc(user, Files.readString(user));
    awaitWorkerIdle();
    return user;
  }

  // One round per quiet time, all in one loop task, so the server's own scan ticks cannot run
  // between them; the sessions each round released.
  private List<Integer> rounds(final long... quietMs) throws Exception {
    final var released = new ArrayList<Integer>();
    host.onLoopFuture(
            session -> {
              for (final long quiet : quietMs) {
                released.add(session.releaseIdleSessions(0, quiet, collections::incrementAndGet));
              }

              return CompletableFuture.completedFuture(null);
            })
        .get(TIMEOUT_S, TimeUnit.SECONDS);
    return List.copyOf(released);
  }
}
