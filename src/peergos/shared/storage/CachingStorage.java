package peergos.shared.storage;

import peergos.shared.routing.IdentityKeys;
import peergos.shared.cbor.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.auth.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

public class CachingStorage extends DelegatingStorage {
    private final ContentAddressedStorage target;

    @Override
    public IdentityKeys identityKeys() {
        return target.identityKeys();
    }
    private final LRUCache<Multihash, byte[]> cache;
    private final LRUCache<Multihash, CompletableFuture<Optional<CborObject>>> pending;
    private final LRUCache<Multihash, CompletableFuture<Optional<byte[]>>> pendingRaw;
    private final int maxValueSize, cacheSize;
    private final long maxFetchedBytes;
    private long fetchedBytes = 0;

    public CachingStorage(ContentAddressedStorage target, int cacheSize, int maxValueSize) {
        this(target, cacheSize, maxValueSize, Long.MAX_VALUE);
    }

    public CachingStorage(ContentAddressedStorage target, int cacheSize, int maxValueSize, long maxFetchedBytes) {
        super(target);
        this.target = target;
        this.cache = new LRUCache<>(cacheSize);
        this.maxValueSize = maxValueSize;
        this.cacheSize = cacheSize;
        this.maxFetchedBytes = maxFetchedBytes;
        this.pending = new LRUCache<>(100);
        this.pendingRaw = new LRUCache<>(100);
    }

    public Collection<byte[]> getCached() {
        synchronized (cache) {
            return cache.values();
        }
    }

    @Override
    public CompletableFuture<BlockStoreProperties> blockStoreProperties() {
        return target.blockStoreProperties();
    }

    @Override
    public ContentAddressedStorage directToOrigin() {
        return new CachingStorage(target.directToOrigin(), cacheSize, maxValueSize, maxFetchedBytes);
    }

    @Override
    public void clearBlockCache() {
        synchronized (cache) {
            cache.clear();
        }
        target.clearBlockCache();
    }

    private void countFetched(int size) {
        synchronized (cache) {
            fetchedBytes += size;
            if (fetchedBytes > maxFetchedBytes)
                throw new IllegalStateException("Fetched too much data: " + fetchedBytes);
        }
    }

    @Override
    public CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                            PublicKeyHash writer,
                                            List<byte[]> signedHashes,
                                            List<byte[]> blocks,
                                            TransactionId tid) {
        return target.put(owner, writer, signedHashes, blocks, tid)
                .thenApply(res -> {
                    for (int i=0; i < blocks.size(); i++) {
                        byte[] block = blocks.get(i);
                        if (block.length < maxValueSize) {
                            synchronized (cache) {
                                cache.put(res.get(i), block);
                            }
                        }
                    }
                    return res;
                });
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid key, Optional<BatWithId> bat) {
        synchronized (cache) {
            byte[] cached = cache.get(key);
            if (cached != null)
                return CompletableFuture.completedFuture(Optional.of(CborObject.fromByteArray(cached)));
        }

        CompletableFuture<Optional<CborObject>> pipe = new CompletableFuture<>();
        synchronized (pending) {
            CompletableFuture<Optional<CborObject>> inProgress = pending.get(key);
            if (inProgress != null)
                return inProgress;

            pending.put(key, pipe);
        }

        CompletableFuture<Optional<CborObject>> result = new CompletableFuture<>();
        target.get(owner, key, bat).thenAccept(cborOpt -> {
            if (cborOpt.isPresent()) {
                byte[] value = cborOpt.get().toByteArray();
                countFetched(value.length);
                if (value.length > 0 && value.length < maxValueSize) {
                    synchronized (cache) {
                        cache.put(key, value);
                    }
                }
            }
            synchronized (pending) {
                pending.remove(key);
            }
            pipe.complete(cborOpt);
            result.complete(cborOpt);
        }).exceptionally(t -> {
            synchronized (pending) {
                pending.remove(key);
            }
            pipe.completeExceptionally(t);
            result.completeExceptionally(t);
            return null;
        });
        return result;
    }

    @Override
    public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                               PublicKeyHash writer,
                                               List<byte[]> signatures,
                                               List<byte[]> blocks,
                                               TransactionId tid,
                                               ProgressConsumer<Long> progressConsumer) {
        return target.putRaw(owner, writer, signatures, blocks, tid, progressConsumer)
                .thenApply(res -> {
                    for (int i=0; i < blocks.size(); i++) {
                        byte[] block = blocks.get(i);
                        if (block.length < maxValueSize) {
                            synchronized (cache) {
                                cache.put(res.get(i), block);
                            }
                        }
                    }
                    return res;
                });
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid key, Optional<BatWithId> bat) {
        synchronized (cache) {
            byte[] cached = cache.get(key);
            if (cached != null)
                return CompletableFuture.completedFuture(Optional.of(cached));
        }

        synchronized (pendingRaw) {
            CompletableFuture<Optional<byte[]>> inProgress = pendingRaw.get(key);
            if (inProgress != null)
                return inProgress;
        }

        CompletableFuture<Optional<byte[]>> pipe = new CompletableFuture<>();
        synchronized (pendingRaw) {
            pendingRaw.put(key, pipe);
        }
        return target.getRaw(owner, key, bat).thenApply(rawOpt -> {
            if (rawOpt.isPresent()) {
                byte[] value = rawOpt.get();
                countFetched(value.length);
                if (value.length > 0 && value.length < maxValueSize) {
                    synchronized (cache) {
                        cache.put(key, value);
                    }
                }
            }
            synchronized (pendingRaw) {
                pendingRaw.remove(key);
            }
            pipe.complete(rawOpt);
            return rawOpt;
        }).exceptionally(t -> {
            synchronized (pendingRaw) {
                pendingRaw.remove(key);
            }
            pipe.completeExceptionally(t);
            return Optional.empty();
        });
    }
}
