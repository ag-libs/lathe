package io.github.aglibs.lathe.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.server.WorkspaceWatcher.PollResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceWatcherTest {

  private static final FileTime PAST = FileTime.fromMillis(1_000_000_000L);

  @TempDir Path workspaceRoot;

  private Path latheDir;

  @BeforeEach
  void setUp() throws IOException {
    latheDir = workspaceRoot.resolve(LatheLayout.LATHE_DIR);
    Files.createDirectories(latheDir);
    final var path = latheDir.resolve(LatheLayout.WORKSPACE_JSON);
    Files.writeString(path, "{}");
    Files.setLastModifiedTime(path, PAST);
  }

  @Test
  void poll_noChange_returnsNoChange() throws IOException {
    final var watcher = new WorkspaceWatcher(workspaceRoot);
    assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);
  }

  @Test
  void poll_workspaceJsonChanged_returnsWorkspaceChanged() throws IOException {
    final var watcher = new WorkspaceWatcher(workspaceRoot);
    Files.writeString(latheDir.resolve(LatheLayout.WORKSPACE_JSON), "{updated}");
    assertThat(watcher.poll()).isEqualTo(PollResult.WORKSPACE_CHANGED);
  }

  @Test
  void poll_pomChanged_returnsPomChanged() throws IOException {
    final var pom = workspaceRoot.resolve("pom.xml");
    Files.writeString(pom, "<project/>");
    Files.setLastModifiedTime(pom, PAST);

    final var watcher = new WorkspaceWatcher(workspaceRoot);
    watcher.updateBuildFiles(List.of(pom), Map.of());

    // Update mtime and size
    Files.writeString(pom, "<project>updated</project>");
    assertThat(watcher.poll()).isEqualTo(PollResult.BUILD_FILES_CHANGED);
  }

  @Test
  void poll_pomMtimeOnlyChanged_returnsPomChanged() throws IOException {
    final var pom = workspaceRoot.resolve("pom.xml");
    Files.writeString(pom, "<project/>");
    Files.setLastModifiedTime(pom, PAST);

    final var watcher = new WorkspaceWatcher(workspaceRoot);
    watcher.updateBuildFiles(List.of(pom), Map.of());

    // Mtime changes but size stays same (touch)
    Files.setLastModifiedTime(pom, FileTime.fromMillis(PAST.toMillis() + 10_000L));
    assertThat(watcher.poll()).isEqualTo(PollResult.BUILD_FILES_CHANGED);
  }

  @Test
  void poll_updateBuildFiles_resetsBaseline() throws IOException {
    final var pom = workspaceRoot.resolve("pom.xml");
    Files.writeString(pom, "<project/>");
    Files.setLastModifiedTime(pom, PAST);

    final var watcher = new WorkspaceWatcher(workspaceRoot);
    watcher.updateBuildFiles(List.of(pom), Map.of());

    // Make it stale
    Files.writeString(pom, "<project>updated</project>");

    // A sync rewrites the manifest; the reload that change triggers resets the baseline
    Files.writeString(manifest(), "{synced}");
    assertThat(watcher.poll()).isEqualTo(PollResult.WORKSPACE_CHANGED);
    watcher.updateBuildFiles(List.of(pom), Map.of());

    assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);
  }

  @Test
  void poll_bothWorkspaceAndPomChanged_returnsWorkspaceChanged() throws IOException {
    final var pom = workspaceRoot.resolve("pom.xml");
    Files.writeString(pom, "<project/>");
    Files.setLastModifiedTime(pom, PAST);

    final var watcher = new WorkspaceWatcher(workspaceRoot);
    watcher.updateBuildFiles(List.of(pom), Map.of());

    // Change both
    Files.writeString(latheDir.resolve(LatheLayout.WORKSPACE_JSON), "{updated}");
    Files.writeString(pom, "<project>updated</project>");

    assertThat(watcher.poll()).isEqualTo(PollResult.WORKSPACE_CHANGED);
  }

  // A manifest that is not UTF-8 starts the watcher instead of failing the load, and is no change
  // while it stays so, touched or not (no reactor refresh for nothing); rewritten, it is one.
  @Test
  void poll_unreadableManifestRewritten_workspaceChanged() throws IOException {
    writeUnreadable(PAST);

    final var watcher = new WorkspaceWatcher(workspaceRoot);

    assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);
    writeUnreadable(later(1));
    assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);
    Files.writeString(manifest(), "{}");
    Files.setLastModifiedTime(manifest(), later(2));
    assertThat(watcher.poll()).isEqualTo(PollResult.WORKSPACE_CHANGED);
    assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);
  }

  // A manifest that stops reading mid-session (a sync replacing it on Windows, a broken write) is
  // no
  // change: the last content stands, and the next content it reads is compared with that.
  @Test
  void poll_readableManifestTurnsUnreadable_noChangeUntilItReadsAgain() throws IOException {
    final var watcher = new WorkspaceWatcher(workspaceRoot);

    writeUnreadable(later(1));
    assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);
    Files.writeString(manifest(), "{}");
    Files.setLastModifiedTime(manifest(), later(2));
    assertThat(watcher.poll()).isEqualTo(PollResult.REACTOR_REFRESH);
    Files.writeString(manifest(), "{updated}");
    Files.setLastModifiedTime(manifest(), later(3));
    assertThat(watcher.poll()).isEqualTo(PollResult.WORKSPACE_CHANGED);
  }

  // A manifest without read permission is read again on every poll: restoring the permission leaves
  // its mtime as it was. Permissions are POSIX's; root reads the file anyway.
  @Test
  @DisabledOnOs(OS.WINDOWS)
  void poll_unreadableManifestPermissionRestored_workspaceChanged() throws IOException {
    Files.writeString(manifest(), "{\"modules\": []}");
    Files.setLastModifiedTime(manifest(), PAST);
    final Set<PosixFilePermission> readable = Files.getPosixFilePermissions(manifest());
    Files.setPosixFilePermissions(manifest(), Set.of(PosixFilePermission.OWNER_WRITE));
    assumeFalse(Files.isReadable(manifest()), "the file is readable without its permission");
    try {
      final var watcher = new WorkspaceWatcher(workspaceRoot);

      assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);
      Files.setPosixFilePermissions(manifest(), readable);
      assertThat(watcher.poll()).isEqualTo(PollResult.WORKSPACE_CHANGED);
    } finally {
      Files.setPosixFilePermissions(manifest(), readable);
    }
  }

  @Test
  void poll_afterChange_secondPollReturnsNoChange() throws IOException {
    final var watcher = new WorkspaceWatcher(workspaceRoot);
    Files.writeString(latheDir.resolve(LatheLayout.WORKSPACE_JSON), "{updated}");
    assertThat(watcher.poll()).isEqualTo(PollResult.WORKSPACE_CHANGED);
    assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);
  }

  @Test
  void poll_manifestTouchedSameContent_returnsMirrorRefreshOnceThenNoChange() throws IOException {
    final var watcher = new WorkspaceWatcher(workspaceRoot);

    // A mtime bump with unchanged content yields one REACTOR_REFRESH, then quiet.
    touchManifest();

    assertThat(watcher.poll()).isEqualTo(PollResult.REACTOR_REFRESH);
    assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);
  }

  @Test
  void poll_contentChangeAfterMirrorTouch_returnsWorkspaceChanged() throws IOException {
    final var watcher = new WorkspaceWatcher(workspaceRoot);

    // A reactor-only touch is REACTOR_REFRESH; a later real content change is still a full reload.
    touchManifest();
    assertThat(watcher.poll()).isEqualTo(PollResult.REACTOR_REFRESH);

    Files.writeString(manifest(), "{updated}");
    assertThat(watcher.poll()).isEqualTo(PollResult.WORKSPACE_CHANGED);
  }

  @Test
  void poll_syncAddsSourceTreeSameManifest_returnsWorkspaceChangedOnce() throws IOException {
    writeParams(LatheLayout.CLASSES_DIR, "{}");
    final var watcher = watchingModule();

    writeParams(LatheLayout.TEST_CLASSES_DIR, "{}");
    assertThat(watcher.poll()).as("before the sync ends").isEqualTo(PollResult.NO_CHANGE);

    touchManifest();
    assertThat(watcher.poll()).isEqualTo(PollResult.WORKSPACE_CHANGED);
    assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);
  }

  @Test
  void poll_syncRemovesSourceTreeSameManifest_returnsWorkspaceChanged() throws IOException {
    writeParams(LatheLayout.CLASSES_DIR, "{}");
    writeParams(LatheLayout.TEST_CLASSES_DIR, "{}");
    final var watcher = watchingModule();

    Files.delete(moduleDir().resolve(LatheLayout.paramsFileName(LatheLayout.TEST_CLASSES_DIR)));
    touchManifest();
    assertThat(watcher.poll()).isEqualTo(PollResult.WORKSPACE_CHANGED);
  }

  @Test
  void poll_syncRewritesParams_reloadsOnlyWhenContentDiffers() throws IOException {
    writeParams(LatheLayout.CLASSES_DIR, "{\"release\":17}");
    final var watcher = watchingModule();

    writeParams(LatheLayout.CLASSES_DIR, "{\"release\":17}");
    touchManifest();
    assertThat(watcher.poll()).as("same content").isEqualTo(PollResult.REACTOR_REFRESH);

    writeParams(LatheLayout.CLASSES_DIR, "{\"release\":21}");
    Files.setLastModifiedTime(manifest(), later(2));
    assertThat(watcher.poll()).as("changed content").isEqualTo(PollResult.WORKSPACE_CHANGED);
  }

  // A params file the sync left unreadable is not a change: the sync is reported once it reads.
  // Permissions are POSIX's; root reads the file anyway.
  @Test
  @DisabledOnOs(OS.WINDOWS)
  void poll_paramsUnreadableAfterSync_noChangeUntilItReads() throws IOException {
    writeParams(LatheLayout.CLASSES_DIR, "{}");
    final var watcher = watchingModule();

    writeParams(LatheLayout.TEST_CLASSES_DIR, "{}");
    final var params =
        moduleDir().resolve(LatheLayout.paramsFileName(LatheLayout.TEST_CLASSES_DIR));
    final Set<PosixFilePermission> readable = Files.getPosixFilePermissions(params);
    Files.setPosixFilePermissions(params, Set.of(PosixFilePermission.OWNER_WRITE));
    assumeFalse(Files.isReadable(params), "the file is readable without its permission");
    try {
      touchManifest();
      assertThat(watcher.poll()).as("unreadable").isEqualTo(PollResult.NO_CHANGE);
      assertThat(watcher.poll()).as("still unreadable").isEqualTo(PollResult.NO_CHANGE);

      Files.setPosixFilePermissions(params, readable);
      assertThat(watcher.poll()).isEqualTo(PollResult.WORKSPACE_CHANGED);
    } finally {
      Files.setPosixFilePermissions(params, readable);
    }
  }

  @Test
  void poll_buildFileChanged_reportedOnce_againOnlyWhenItChangesAgain() throws IOException {
    final var pom = workspaceRoot.resolve("pom.xml");
    Files.writeString(pom, "<project/>");
    Files.setLastModifiedTime(pom, PAST);
    final var watcher = new WorkspaceWatcher(workspaceRoot);
    watcher.updateBuildFiles(List.of(pom), Map.of());

    Files.writeString(pom, "<project>updated</project>");
    assertThat(watcher.poll()).isEqualTo(PollResult.BUILD_FILES_CHANGED);
    assertThat(watcher.poll())
        .as("not again while its sync prompt may still be unanswered")
        .isEqualTo(PollResult.NO_CHANGE);

    Files.writeString(pom, "<project>updated again</project>");
    assertThat(watcher.poll()).isEqualTo(PollResult.BUILD_FILES_CHANGED);
  }

  @Test
  void poll_buildFileEditedBeforeStartup_reportedOnFirstPollOnlyWhenNewerThanManifest()
      throws IOException {
    final var edited = workspaceRoot.resolve("pom.xml");
    Files.writeString(edited, "<project/>");
    Files.setLastModifiedTime(edited, FileTime.fromMillis(PAST.toMillis() + 10_000L));
    final var watcher = new WorkspaceWatcher(workspaceRoot);
    watcher.updateBuildFiles(List.of(edited), Map.of());

    assertThat(watcher.poll()).isEqualTo(PollResult.BUILD_FILES_CHANGED);
    assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);

    final var synced = workspaceRoot.resolve("module.xml");
    Files.writeString(synced, "<project/>");
    Files.setLastModifiedTime(synced, FileTime.fromMillis(PAST.toMillis() - 10_000L));
    final var syncedWatcher = new WorkspaceWatcher(workspaceRoot);
    syncedWatcher.updateBuildFiles(List.of(synced), Map.of());

    assertThat(syncedWatcher.poll())
        .as("older than the manifest: the last sync saw it")
        .isEqualTo(PollResult.NO_CHANGE);
  }

  @Test
  void poll_contentWatchedBuildFile_touchIgnored_editReported_revertReportedAsRestored()
      throws IOException {
    final var pom = workspaceRoot.resolve("pom.xml");
    Files.writeString(pom, "<project/>");
    Files.setLastModifiedTime(pom, PAST);
    final var watcher = new WorkspaceWatcher(workspaceRoot);
    watcher.updateBuildFiles(List.of(pom), Map.of(pom, FileUtil.fingerprint(pom)));

    Files.setLastModifiedTime(pom, FileTime.fromMillis(PAST.toMillis() + 10_000L));
    assertThat(watcher.poll()).as("touched only").isEqualTo(PollResult.NO_CHANGE);

    Files.writeString(pom, "<project>edited</project>");
    assertThat(watcher.poll()).isEqualTo(PollResult.BUILD_FILES_CHANGED);

    Files.writeString(pom, "<project/>");
    assertThat(watcher.poll()).isEqualTo(PollResult.BUILD_FILES_RESTORED);
    assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);
  }

  @Test
  void poll_contentWatchedBuildFileNewerThanManifestAtStartup_reportedOnlyIfContentDiffers()
      throws IOException {
    final var pom = workspaceRoot.resolve("pom.xml");
    Files.writeString(pom, "<project/>");
    final var synced = Map.of(pom, FileUtil.fingerprint(pom));
    Files.setLastModifiedTime(pom, FileTime.fromMillis(PAST.toMillis() + 10_000L));
    final var touchedWatcher = new WorkspaceWatcher(workspaceRoot);
    touchedWatcher.updateBuildFiles(List.of(pom), synced);
    assertThat(touchedWatcher.poll()).isEqualTo(PollResult.NO_CHANGE);

    Files.writeString(pom, "<project>edited</project>");
    final var editedWatcher = new WorkspaceWatcher(workspaceRoot);
    editedWatcher.updateBuildFiles(List.of(pom), synced);
    assertThat(editedWatcher.poll()).isEqualTo(PollResult.BUILD_FILES_CHANGED);
  }

  // The style file is a sync input even when the last sync saw none: declaring a formatter there is
  // reported like a build-file edit, deleting it again as restored, and a style file the sync
  // fingerprinted only when its content changes.
  @Test
  void poll_styleFileCreatedAfterSync_reportedAsBuildFileChange() throws IOException {
    final var watcher = new WorkspaceWatcher(workspaceRoot);
    watcher.updateBuildFiles(List.of(), Map.of());
    assertThat(watcher.poll()).isEqualTo(PollResult.NO_CHANGE);

    final Path style = workspaceRoot.resolve(LatheLayout.STYLE_SHARED_FILE);
    Files.writeString(style, "{\"formatter\":{\"engine\":\"google\"}}");

    assertThat(watcher.poll()).isEqualTo(PollResult.BUILD_FILES_CHANGED);

    Files.delete(style);

    assertThat(watcher.poll()).isEqualTo(PollResult.BUILD_FILES_RESTORED);

    Files.writeString(style, "{\"formatter\":{\"engine\":\"google\"}}");
    final var synced = new WorkspaceWatcher(workspaceRoot);
    synced.updateBuildFiles(List.of(style), Map.of(style, FileUtil.fingerprint(style)));
    Files.setLastModifiedTime(style, FileTime.fromMillis(PAST.toMillis() + 10_000L));

    assertThat(synced.poll()).isEqualTo(PollResult.NO_CHANGE);
  }

  private Path manifest() {
    return latheDir.resolve(LatheLayout.WORKSPACE_JSON);
  }

  private void writeUnreadable(final FileTime mtime) throws IOException {
    Files.write(manifest(), new byte[] {(byte) 0xC3, (byte) 0x28});
    Files.setLastModifiedTime(manifest(), mtime);
  }

  private static FileTime later(final int steps) {
    return FileTime.fromMillis(PAST.toMillis() + steps * 10_000L);
  }

  private Path moduleDir() {
    return latheDir.resolve("app");
  }

  private WorkspaceWatcher watchingModule() {
    final var watcher = new WorkspaceWatcher(workspaceRoot);
    watcher.updateModuleDirs(List.of(moduleDir()));
    return watcher;
  }

  private void writeParams(final String tree, final String content) throws IOException {
    Files.createDirectories(moduleDir());
    Files.writeString(moduleDir().resolve(LatheLayout.paramsFileName(tree)), content);
  }

  private void touchManifest() throws IOException {
    Files.setLastModifiedTime(manifest(), FileTime.fromMillis(PAST.toMillis() + 10_000L));
  }
}
