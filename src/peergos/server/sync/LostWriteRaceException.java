package peergos.server.sync;

/** Something else wrote to the same file or folder after the scan, before ours or while it was under way, so ours was
 *  refused: another writer, or, on a resume, this sync's own upload sent whole by a pass that stopped before recording it */
public class LostWriteRaceException extends ConcurrentChangeException {
    /** The path of the file the write was to, within the synced folder */
    public final String relPath;

    public LostWriteRaceException(String relPath, String message) {
        super(message);
        this.relPath = relPath;
    }
}
