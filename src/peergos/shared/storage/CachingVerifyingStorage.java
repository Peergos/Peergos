package peergos.shared.storage;

import peergos.shared.routing.IdentityKeys;
import peergos.shared.cbor.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.user.fs.FragmentWithHash;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.auth.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

public class CachingVerifyingStorage extends DelegatingStorage {

    private final ContentAddressedStorage target;


    @Override

    public IdentityKeys identityKeys() {

        return target.identityKeys();

    }
    private final LRUCache<Multihash, byte[]> cache;
    private final LRUCache<Multihash, CompletableFuture<Optional<CborObject>>> pending;
    private final LRUCache<Multihash, CompletableFuture<Optional<byte[]>>> pendingRaw;
    private final int maxValueSize, cacheSize;
    private final List<Cid> nodeIds;
    private final Hasher hasher;

    public CachingVerifyingStorage(ContentAddressedStorage target, int maxValueSize, int cacheSize, List<Cid> nodeIds, Hasher hasher) {
        super(target);
        this.target = target;
        this.cache =  new LRUCache<>(cacheSize);
        this.pending = new LRUCache<>(100);
        this.pendingRaw = new LRUCache<>(100);
        this.maxValueSize = maxValueSize;
        this.cacheSize = cacheSize;
        this.nodeIds = nodeIds;
        this.hasher = hasher;
    }

    @Override
    public CompletableFuture<Cid> id() {
        return Futures.of(nodeIds.get(nodeIds.size() - 1));
    }

    @Override
    public CompletableFuture<List<Cid>> ids() {
        return Futures.of(nodeIds);
    }

    private <T> CompletableFuture<T> verify(byte[] data, Multihash claimed, Supplier<T> result) {
        switch (claimed.type) {
            case sha2_256:
                return hasher.sha256(data)
                        .thenApply(hash -> {
                            Multihash computed = new Multihash(Multihash.Type.sha2_256, hash);
                            if (claimed instanceof Cid)
                                computed = Cid.build(((Cid) claimed).version, ((Cid) claimed).codec, computed);

                            if (computed.equals(claimed))
                                return result.get();

                            throw new IllegalStateException("Incorrect hash! Are you under attack? Expected: " + claimed + " actual: " + computed);
                        });
            case id:
                if (Arrays.equals(data, claimed.getHash()))
                    return Futures.of(result.get());
                throw new IllegalStateException("Incorrect identity hash! This shouldn't ever  happen.");
            default: throw new IllegalStateException("Unimplemented hash algorithm: " + claimed.type);
        }
    }

    @Override
    public CompletableFuture<BlockStoreProperties> blockStoreProperties() {
        return target.blockStoreProperties();
    }

    @Override
    public ContentAddressedStorage directToOrigin() {
        return new CachingVerifyingStorage(target.directToOrigin(), maxValueSize, cacheSize, nodeIds, hasher);
    }

    @Override
    public void clearBlockCache() {
        synchronized (cache) {
            cache.clear();
        }
        target.clearBlockCache();
    }

    @Override
    public Optional<byte[]> getLocal(Cid hash) {
        synchronized (cache) {
            byte[] cached = cache.get(hash);
            if (cached != null)
                return Optional.of(cached);
        }
        return target.getLocal(hash);
    }

    private boolean cache(Multihash h, byte[] block) {
        if (block.length < maxValueSize) {
            synchronized (cache) {
                cache.put(h, block);
            }
        }
        return true;
    }

    @Override
    public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner, Cid root, List<ChunkMirrorCap> caps, Optional<Cid> committedRoot) {
        return target.getChampLookup(owner, root, caps, committedRoot)
                .thenCompose(blocks -> Futures.combineAllInOrder(blocks.stream()
                        .map(b -> hasher.hash(b, false)
                                .thenApply(h -> cache(h, b)))
                        .collect(Collectors.toList()))
                        .thenApply(x -> blocks));
    }

    @Override
    public CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                            PublicKeyHash writer,
                                            List<byte[]> signedHashes,
                                            List<byte[]> blocks,
                                            TransactionId tid) {
        return target.put(owner, writer, signedHashes, blocks, tid)
                .thenCompose(hashes -> Futures.combineAllInOrder(hashes.stream()
                        .map(h -> verify(blocks.get(hashes.indexOf(h)), h, () -> h))
                        .collect(Collectors.toList())))
                .thenApply(res -> {
                    for (int i=0; i < blocks.size(); i++) {
                        byte[] block = blocks.get(i);
                        cache(res.get(i), block);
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
            CompletableFuture<Optional<CborObject>> pend = pending.get(key);
            if (pend != null)
                return pend;

            pending.put(key, pipe);
        }

        CompletableFuture<Optional<CborObject>> result = new CompletableFuture<>();
        target.get(owner, key, bat)
                .thenCompose(cborOpt -> cborOpt.map(cbor -> verify(cbor.toByteArray(), key, () -> cbor)
                        .thenApply(Optional::of))
                        .orElseGet(() -> Futures.of(Optional.empty())))
                .thenAccept(cborOpt -> {
                    if (cborOpt.isPresent()) {
                        byte[] value = cborOpt.get().toByteArray();
                        if (value.length > 0)
                            cache(key, value);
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
                .thenCompose(hashes -> Futures.combineAllInOrder(hashes.stream()
                        .map(h -> verify(blocks.get(hashes.indexOf(h)), h, () -> h))
                        .collect(Collectors.toList())))
                .thenApply(res -> {
                    for (int i=0; i < blocks.size(); i++) {
                        byte[] block = blocks.get(i);
                        cache(res.get(i), block);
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

        CompletableFuture<Optional<byte[]>> pipe = new CompletableFuture<>();
        synchronized (pendingRaw) {
            CompletableFuture<Optional<byte[]>> pend = pendingRaw.get(key);
            if (pend != null)
                return pend;

            pendingRaw.put(key, pipe);
        }
        target.getRaw(owner, key, bat)
                .thenCompose(arrOpt -> arrOpt.map(bytes -> verify(bytes, key, () -> bytes)
                                .thenApply(Optional::of))
                        .orElseGet(() -> Futures.of(Optional.empty())))
                .thenApply(rawOpt -> {
                    rawOpt = rawOpt.filter(b -> b.length > 0);
                    if (rawOpt.isPresent()) {
                        byte[] value = rawOpt.get();
                        if (value.length > 0)
                            cache(key, value);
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
                    return null;
                });
        return pipe;
    }

    /** The storage below us can read them together, and each is checked against the hash we asked for */
    @Override
    public CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash owner,
                                                                       List<Cid> hashes,
                                                                       List<BatWithId> bats,
                                                                       Hasher h,
                                                                       ProgressConsumer<Long> monitor,
                                                                       double spaceIncreaseFactor) {
        return target.downloadFragments(owner, hashes, bats, h, monitor, spaceIncreaseFactor)
                .thenCompose(fragments -> {
                    if (fragments.size() != hashes.size())
                        throw new IllegalStateException("Asked for " + hashes.size() + " fragments, but got " + fragments.size());
                    return Futures.combineAllInOrder(IntStream.range(0, hashes.size())
                            .mapToObj(i -> verify(block(hashes.get(i), fragments.get(i).fragment.data), hashes.get(i), () -> fragments.get(i)))
                            .collect(Collectors.toList()));
                });
    }

    /** Old fragments are a cbor byte array, of which a FragmentWithHash holds the contents */
    private static byte[] block(Cid hash, byte[] fragment) {
        return hash.isIdentity() || hash.isRaw() ? fragment : new CborObject.CborByteArray(fragment).serialize();
    }
}
