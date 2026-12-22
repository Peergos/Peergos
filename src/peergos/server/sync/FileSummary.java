package peergos.server.sync;

import peergos.shared.user.fs.RootHash;

import java.util.Objects;

/** What FileState.equals compares, without the hash tree, which is most of the memory of a FileState */
public final class FileSummary {
    public final long modificationTime;
    public final long size;
    public final RootHash rootHash;

    public FileSummary(long modificationTime, long size, RootHash rootHash) {
        this.modificationTime = modificationTime;
        this.size = size;
        this.rootHash = rootHash;
    }

    public static FileSummary of(FileState f) {
        return new FileSummary(f.modificationTime, f.size, f.hashTree.rootHash);
    }

    public boolean matches(FileState f) {
        return f != null && modificationTime == f.modificationTime && size == f.size && rootHash.equals(f.hashTree.rootHash);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (! (o instanceof FileSummary)) return false;
        FileSummary s = (FileSummary) o;
        return modificationTime == s.modificationTime && size == s.size && rootHash.equals(s.rootHash);
    }

    @Override
    public int hashCode() {
        return Objects.hash(modificationTime, size, rootHash);
    }
}
