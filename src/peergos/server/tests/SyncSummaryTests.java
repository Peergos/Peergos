package peergos.server.tests;

import org.junit.Assert;
import org.junit.Test;
import peergos.server.sync.DirectorySync;
import peergos.server.sync.PairStatus;
import peergos.server.sync.SyncRunner;
import peergos.server.sync.SyncStatus;
import peergos.server.sync.SyncSummary;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** What the tray icon says: the Sync page's words, and nothing that names a file or a folder. */
public class SyncSummaryTests {
    private static final ZoneId UTC = ZoneId.of("UTC");

    private final Path dir;
    private final List<PairStatus> folders = new ArrayList<>();
    private final SyncRunner.StatusHolder global = new SyncRunner.StatusHolder();

    public SyncSummaryTests() throws Exception {
        dir = Files.createTempDirectory("peergos-sync-summary");
    }

    private void folder(SyncStatus state, String message, String error) {
        PairStatus status = new PairStatus(dir, "folder" + folders.size());
        status.setStatus(message);
        status.setStatus(state);
        status.setError(error);
        folders.add(status);
    }

    private void expect(String headline, Optional<String> attention, String tone) {
        SyncSummary summary = SyncSummary.of(folders, global, UTC);
        Assert.assertEquals(headline, summary.headline);
        Assert.assertEquals(attention, summary.attention);
        Assert.assertEquals(tone, summary.tone);
    }

    @Test
    public void noFolders() {
        expect("No folders are being synced", Optional.empty(), "none");
    }

    @Test
    public void upToDate() {
        folder(SyncStatus.SYNCED, "Dir sync took 0s", null);
        folder(SyncStatus.SYNCED, "Dir sync took 2s", null);
        expect("Everything is up to date", Optional.empty(), "ok");
    }

    @Test
    public void syncingSaysHowFarWithoutNames() {
        folder(SyncStatus.SYNCING, "Uploaded 1 / 1 MiB of Norway/IMG2106.jpg (105/300) files synced", null);
        expect("Syncing 1 folder, 105 of 300 files", Optional.empty(), "busy");
    }

    @Test
    public void syncingSaysWhichFolderItIsOn() {
        folder(SyncStatus.SYNCED, "Dir sync took 0s", null);
        folder(SyncStatus.SYNCING, "Checking files in Drive", null);
        folder(SyncStatus.SYNCED, "Dir sync took 0s", null);
        expect("Syncing 2 of 3 folders", Optional.empty(), "busy");
    }

    @Test
    public void folderWaitingForTheNextPass() {
        folder(SyncStatus.PENDING, "This folder changed elsewhere meanwhile; trying again shortly", null);
        expect("Waiting to sync", Optional.empty(), "pending");
    }

    @Test
    public void failedFoldersAreCounted() {
        folder(SyncStatus.SYNCED, "Dir sync took 0s", null);
        folder(SyncStatus.ERROR, "Syncing /home/me/Photos to+from /me/Photos", "java.lang.IllegalStateException: No secret link present!");
        expect("1 folder needs attention", Optional.of("1 folder needs attention"), "error");
        // skipped names leave the folder synced, with an error to read
        folder(SyncStatus.SYNCED, "Dir sync took 0s", "2 files were skipped");
        expect("2 folders need attention", Optional.of("2 folders need attention"), "error");
    }

    @Test
    public void aStoppedPassIsNotAFailure() {
        folder(SyncStatus.SYNCED, "", "java.util.concurrent.CancellationException: cancelled");
        global.setError("java.lang.InterruptedException");
        expect("Everything is up to date", Optional.empty(), "ok");
    }

    @Test
    public void aFailureNoFolderOwns() {
        folder(SyncStatus.SYNCED, "Dir sync took 0s", null);
        global.setError("java.io.IOException: Unexpected Error. Status code: 500");
        expect("Sync reported a problem", Optional.of("Sync reported a problem"), "error");
        global.setError(null);
        global.setStatus(SyncStatus.ERROR);
        expect("Sync reported a problem", Optional.of("Sync reported a problem"), "error");
    }

    @Test
    public void outOfReachIsWaitedFor() {
        folder(SyncStatus.SYNCED, "Dir sync took 0s", null);
        global.setError(DirectorySync.UNREACHABLE);
        expect("Waiting for a connection", Optional.empty(), "pending");
        // as a desktop pass words it
        global.setError("java.net.ConnectException: Connection refused");
        expect("Waiting for a connection", Optional.empty(), "pending");
        // a connection gone silent, and one closed before the answer
        global.setError("java.net.SocketTimeoutException: Socket timeout on: https://example.com/api/v0/link/get");
        expect("Waiting for a connection", Optional.empty(), "pending");
        global.setError("java.io.IOException: HTTP/1.1 header parser received no bytes");
        expect("Waiting for a connection", Optional.empty(), "pending");
    }

    /** A connection that goes in the middle of a transfer leaves the failure on the folder it was in. */
    @Test
    public void aFolderCutOffIsWaitedFor() {
        folder(SyncStatus.ERROR, "Syncing /home/me/Photos to+from /me/Photos", "java.net.ConnectException: Connection refused");
        global.setError("java.net.ConnectException: Connection refused");
        expect("Waiting for a connection", Optional.empty(), "pending");
        // back, and not reached yet
        global.setError(null);
        expect("Waiting to sync", Optional.empty(), "pending");
        folder(SyncStatus.SYNCING, "Uploaded 1 / 1 MiB of a.jpg (1/3) files synced", null);
        expect("Syncing 2 of 2 folders, 1 of 3 files", Optional.empty(), "busy");
    }

    @Test
    public void aFolderCutOffByADroppedConnectionIsWaitedFor() {
        folder(SyncStatus.ERROR, "Syncing /home/me/Photos to+from /me/Photos", "java.io.IOException: HTTP/1.1 header parser received no bytes");
        global.setError("java.net.SocketTimeoutException: Socket timeout on: https://example.com/api/v0/link/get");
        expect("Waiting for a connection", Optional.empty(), "pending");
    }

    @Test
    public void aPauseDoesNotHideAFailure() {
        folder(SyncStatus.SYNCING, "Uploaded 1 / 1 MiB of a.jpg (1/3) files synced", null);
        global.pause();
        expect("Syncing is paused", Optional.empty(), "paused");
        folder(SyncStatus.ERROR, "", "No secret link present!");
        expect("Syncing is paused", Optional.of("1 folder needs attention"), "paused");
    }

    @Test
    public void aTimedPauseSaysUntilWhen() {
        folder(SyncStatus.SYNCED, "Dir sync took 0s", null);
        LocalDateTime tomorrow = LocalDateTime.now(UTC).plusDays(1);
        global.pause(tomorrow.withHour(18).withMinute(30).toInstant(ZoneOffset.UTC).toEpochMilli());
        expect("Syncing is paused until 18:30", Optional.empty(), "paused");
        global.pause(tomorrow.toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli());
        expect("Syncing is paused until tomorrow", Optional.empty(), "paused");
    }
}
