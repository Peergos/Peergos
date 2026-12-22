package peergos.server.sync;

import peergos.shared.user.Snapshot;
import peergos.shared.user.fs.RootHash;

import java.io.Closeable;
import java.util.List;
import java.util.Map;
import java.util.Set;

public interface SyncState extends Closeable {

    boolean hasCompletedSync();

    void setCompletedSync(boolean done);

    long filesCount();

    Set<String> allFilePaths();

    /** Every file, by path, read at once, as a pass over every path is far slower one lookup at a time. Without hash
     *  trees, which would be most of the memory, and too much on a phone. */
    Map<String, FileSummary> summaries();

    /** Records a file both sides now hold, which ends any delete of it from either that hasn't been synced */
    void add(FileState fs);

    /** Copy this state to a new db at the given path, overwriting anything already there.
     *  A rebuild on top of the copy only has to write the entries that have actually changed.
     *  A no-op for states that aren't db backed, which just makes the rebuild slower.
     */
    default void copyTo(String targetFile) {}

    void remove(String path);

    FileState byPath(String path);

    List<FileState> byHash(RootHash b3);

    void addDir(String path);

    void removeDir(String path);

    boolean hasDir(String path);

    Set<String> getDirs();

    void addLocalDelete(String path);

    void removeLocalDelete(String path);

    boolean hasLocalDelete(String p);

    Set<String> getLocalDeletes();

    void addRemoteDelete(String path);

    void removeRemoteDelete(String path);

    boolean hasRemoteDelete(String p);

    Set<String> getRemoteDeletes();

    void startCopies(List<CopyOp> ops);

    void finishCopies(List<CopyOp> ops);

    List<CopyOp> getInProgressCopies();

    void setSnapshot(String basePath, Snapshot s);

    Snapshot getSnapshot(String basePath);

    /** What Drive held, at its last scan, that this device can't store. A pass that finds Drive unchanged since
     *  doesn't scan it again, so this is how it still knows. */
    Set<String> getUnstorable();

    void setUnstorable(Set<String> relPaths);
}
