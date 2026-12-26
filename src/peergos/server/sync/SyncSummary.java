package peergos.server.sync;

import peergos.shared.storage.RetryStorage;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The state of the whole sync in the Sync page's own words, for a place anyone nearby can read, like the
 *  tray icon's label and menu: states and counts only, never a file name, a path or an exception's text. */
public class SyncSummary {
    private static final Pattern STOPPED = Pattern.compile("cancelled|canceled|InterruptedException", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILES = Pattern.compile("\\((\\d+)/(\\d+)\\) files synced");

    /** What is going on, in one line. */
    public final String headline;
    /** That something needs the user. It is the headline too, unless syncing is paused: the pause comes
     *  first there, and must not hide this. */
    public final Optional<String> attention;
    /** The sign to draw, named as the Sync page's tones are: ok, busy, paused, pending or error, or none
     *  when no folder is synced. */
    public final String tone;

    private SyncSummary(String headline, Optional<String> attention, String tone) {
        this.headline = headline;
        this.attention = attention;
        this.tone = tone;
    }

    public static SyncSummary of(List<PairStatus> folders, SyncRunner.StatusHolder global, ZoneId zone) {
        if (folders.isEmpty())
            return new SyncSummary("No folders are being synced", Optional.empty(), "none");
        int failed = 0, syncing = -1;
        boolean pending = false;
        for (int i = 0; i < folders.size(); i++) {
            SyncStatus state = folders.get(i).getStatus();
            // the connection went while this folder was syncing: it waits to be reached again, not for the user
            if (folders.get(i).getError().filter(SyncSummary::unreachable).isPresent())
                pending = true;
            else if (state == SyncStatus.ERROR || folders.get(i).getError().filter(SyncSummary::failure).isPresent())
                failed++;
            else if (state == SyncStatus.SYNCING && syncing < 0)
                syncing = i;
            else if (state == SyncStatus.PENDING)
                pending = true;
        }
        // the failure no folder owns
        boolean problem = global.getError().map(SyncSummary::failure).orElse(global.getStatus() == SyncStatus.ERROR);
        // out of reach mends itself when the connection is back, so it is waited for, not flagged
        boolean offline = failed == 0 && global.getError().filter(SyncSummary::unreachable).isPresent();
        Optional<String> attention = failed == 1 ? Optional.of("1 folder needs attention") :
                failed > 1 ? Optional.of(failed + " folders need attention") :
                        problem && ! offline ? Optional.of("Sync reported a problem") : Optional.empty();
        if (global.isPaused())
            return new SyncSummary("Syncing is paused" + until(global.getPausedUntil(), zone), attention, "paused");
        if (attention.isPresent())
            return new SyncSummary(attention.get(), attention, "error");
        if (offline)
            return new SyncSummary("Waiting for a connection", attention, "pending");
        if (syncing >= 0) {
            Matcher files = FILES.matcher(folders.get(syncing).getMessage());
            return new SyncSummary((folders.size() == 1 ? "Syncing 1 folder" : "Syncing " + (syncing + 1) + " of " + folders.size() + " folders")
                    + (files.find() ? ", " + files.group(1) + " of " + files.group(2) + " files" : ""), attention, "busy");
        }
        if (pending)
            return new SyncSummary("Waiting to sync", attention, "pending");
        return new SyncSummary("Everything is up to date", attention, "ok");
    }

    /** A pass stopped on request leaves its interruption behind as an error, which is not one. */
    private static boolean failure(String error) {
        return ! STOPPED.matcher(error).find();
    }

    /** No answer from the server: no way to it, in the words a pass on android leaves or by the exception a
     *  desktop one does, or a connection that timed out or was closed before the answer came. */
    private static boolean unreachable(String error) {
        return error.equals(DirectorySync.UNREACHABLE) || RetryStorage.isOffline(error)
                || error.contains("SocketTimeoutException") || error.contains("header parser received no bytes");
    }

    private static String until(long pausedUntil, ZoneId zone) {
        if (pausedUntil <= 0)
            return "";
        LocalTime end = Instant.ofEpochMilli(pausedUntil).atZone(zone).toLocalTime().withSecond(0).withNano(0);
        // the only pause that ends at midnight is the one until tomorrow
        return end.equals(LocalTime.MIDNIGHT) ? " until tomorrow" : " until " + end;
    }
}
