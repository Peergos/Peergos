package peergos.server.storage;

import peergos.shared.io.ipfs.Cid;
import peergos.shared.storage.*;

import java.util.*;
import java.util.concurrent.*;

/** An LRU block cache in front of a store of blocks that are never evicted, which holds what
 *  is needed to resolve the mappings an {@link OfflinePinner} has been asked to keep.
 */
public class PinnedBlockCache implements BlockCache {
    private final BlockCache lru;
    final FileBlockCache pinned;

    public PinnedBlockCache(BlockCache lru, FileBlockCache pinned) {
        this.lru = lru;
        this.pinned = pinned;
    }

    @Override
    public CompletableFuture<Boolean> put(Cid hash, byte[] data) {
        if (pinned.hasBlock(hash))
            return CompletableFuture.completedFuture(true);
        return lru.put(hash, data);
    }

    @Override
    public CompletableFuture<Optional<byte[]>> get(Cid hash) {
        return pinned.get(hash)
                .thenCompose(res -> res.isPresent() ?
                        CompletableFuture.completedFuture(res) :
                        lru.get(hash));
    }

    @Override
    public boolean hasBlock(Cid hash) {
        return pinned.hasBlock(hash) || lru.hasBlock(hash);
    }

    /** Clearing the cache must not drop what the user asked to keep offline */
    @Override
    public CompletableFuture<Boolean> clear() {
        return lru.clear();
    }

    @Override
    public long getMaxSize() {
        return lru.getMaxSize();
    }

    @Override
    public void setMaxSize(long maxSizeBytes) {
        lru.setMaxSize(maxSizeBytes);
    }
}
