package io.github.aglibs.lathe.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.junit.jupiter.api.Test;

class IdleReleaseTest extends ServiceTestBase {

  private static final int ROUNDS = 3;

  // The round that releases the closed file's session collects nothing yet; the next collects once,
  // and the one after it, with nothing more released, does not collect again.
  @Test
  void releaseIdleSessions_editorClosedFile_collectsOnceOnTheTickAfterTheRelease()
      throws Exception {
    final Path user = openUser(false);
    service.didClose(
        new DidCloseTextDocumentParams(new TextDocumentIdentifier(user.toUri().toString())));

    assertThat(collectionsOver(ROUNDS)).isEqualTo(1);
  }

  @Test
  void releaseIdleSessions_editorOpenFile_keepsItsSession_collectsNothing() throws Exception {
    openUser(false);

    assertThat(collectionsOver(ROUNDS)).isZero();
  }

  // The engine's documents follow the disk and no one sees them, so their modules' sessions go.
  @Test
  void releaseIdleSessions_engineOpenFile_releasesItsSession_collectsOnce() throws Exception {
    openUser(true);

    assertThat(collectionsOver(ROUNDS)).isEqualTo(1);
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

  // Every round in one loop task, so the server's own scan ticks cannot run between them.
  private int collectionsOver(final int rounds) throws Exception {
    final var collections = new AtomicInteger();
    host.onLoopFuture(
            session -> {
              for (int i = 0; i < rounds; i++) {
                session.releaseIdleSessions(0, collections::incrementAndGet);
              }

              return CompletableFuture.completedFuture(null);
            })
        .get(TIMEOUT_S, TimeUnit.SECONDS);
    return collections.get();
  }
}
