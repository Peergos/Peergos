package peergos.server.storage;

import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.user.fs.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.*;

/** What the local app's server serves its page. The page only has 6 connections, so none is held for the round trips
 *  to a distant server: a large block is acknowledged once we have it, and a chunk is read in a single request.
 *
 *  Nothing can name a block before it is stored: a commit or pointer update waits for the blocks acknowledged before
 *  it, and fails if any of them did. The failure sticks until the transaction is closed, because the page retries a
 *  commit or pointer update that fails, and closes the transaction once it gives up. The page drops a block once we've acknowledged it, so
 *  until it is written we serve it. */
public class LocalAppStorage extends DelegatingStorage {
    private static final long MAX_UNWRITTEN_BYTES = 48 * 1024 * 1024;
    private static final long SLOW_WRITE_MILLIS = 10_000;
    private static final long PROGRESS_INTERVAL_MILLIS = 1_000;
    /** For a transaction nobody closes, e.g. its page went away, so its owner's pointer updates don't fail forever */
    private static final long FAILURE_MEMORY_MILLIS = 60 * 60 * 1000;

    private final ContentAddressedStorage target;
    private final Hasher hasher;
    private final Map<PublicKeyHash, Map<String, Set<CompletableFuture<?>>>> unconfirmed = new HashMap<>();
    private final Map<CompletableFuture<?>, Long> failedAt = new HashMap<>();
    /** How much may be acknowledged but not written. It grows while writes are quick, so on a slow link what a commit
     *  has to wait for stays well inside its timeout. It starts where that holds down to about 1 Mbit/s. */
    private long window = 8 * 1024 * 1024;
    private long unwritten = 0;
    private final Map<List<Cid>, ChunkRead> reads = new ConcurrentHashMap<>();
    private final Map<Cid, byte[]> acknowledgedUnwritten = new ConcurrentHashMap<>();

    private static class ChunkRead {
        final AtomicLong bytesDone = new AtomicLong();
        final CompletableFuture<List<byte[]>> blocks = new CompletableFuture<>();
    }

    private final long slowWriteMillis;
    /** One slow write among many quick ones is usually a single slow request, not a slow link */
    private boolean lastWriteSlow = false;
    /** The app's pointers, whose cache has to hear of the updates a commit carries, as they don't go through it */
    private volatile Optional<MutablePointers> appPointers = Optional.empty();

    public LocalAppStorage(ContentAddressedStorage target, Hasher hasher) {
        this(target, hasher, SLOW_WRITE_MILLIS);
    }

    public LocalAppStorage(ContentAddressedStorage target, Hasher hasher, long slowWriteMillis) {
        super(target);
        this.target = target;
        this.hasher = hasher;
        this.slowWriteMillis = slowWriteMillis;
    }

    @Override
    public ContentAddressedStorage directToOrigin() {
        return target.directToOrigin();
    }

    @Override
    public CompletableFuture<BlockStoreProperties> blockStoreProperties() {
        return target.blockStoreProperties().thenApply(BlockStoreProperties::withChunkReads);
    }

    @Override
    public CompletableFuture<ChunkBlocks> readChunkBlocks(PublicKeyHash owner, List<BlockMirrorCap> caps) {
        if (caps.isEmpty() || caps.size() > MAX_BLOCK_AUTHS)
            return Futures.errored(new IllegalStateException("Invalid number of blocks to read: " + caps.size()));
        List<Cid> hashes = caps.stream().map(c -> c.hash).collect(Collectors.toList());
        List<BatWithId> bats = caps.stream().flatMap(c -> c.bat.stream()).collect(Collectors.toList());
        if (! bats.isEmpty() && bats.size() != hashes.size())
            return Futures.errored(new IllegalStateException("Either all or none of a chunk's blocks need a bat!"));
        List<byte[]> unwritten = hashes.stream().map(acknowledgedUnwritten::get).collect(Collectors.toList());
        if (unwritten.stream().allMatch(Objects::nonNull))
            return Futures.of(new ChunkBlocks(unwritten.stream().mapToLong(b -> b.length).sum(), unwritten));
        ChunkRead fresh = new ChunkRead();
        ChunkRead existing = reads.putIfAbsent(hashes, fresh);
        ChunkRead read = existing == null ? fresh : existing;
        if (existing == null)
            Futures.asyncExceptionally(
                    () -> downloadFragments(owner, hashes, bats, read.bytesDone::addAndGet),
                    Futures::errored)
                    .whenComplete((fragments, t) -> {
                        // a later request for these finds them in the block cache
                        reads.remove(hashes, read);
                        if (t != null)
                            read.blocks.completeExceptionally(t);
                        else
                            read.blocks.complete(fragments.stream().map(f -> f.fragment.data).collect(Collectors.toList()));
                    });
        return read.blocks
                .thenApply(blocks -> new ChunkBlocks(blocks.stream().mapToLong(b -> b.length).sum(), blocks))
                .completeOnTimeout(null, PROGRESS_INTERVAL_MILLIS, TimeUnit.MILLISECONDS)
                .thenApply(done -> done != null ? done : new ChunkBlocks(read.bytesDone.get(), Collections.emptyList()));
    }

    /** A chunk some of whose blocks we have yet to write, which can't be read from anywhere else */
    private CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash owner,
                                                                        List<Cid> hashes,
                                                                        List<BatWithId> bats,
                                                                        ProgressConsumer<Long> monitor) {
        if (hashes.stream().noneMatch(acknowledgedUnwritten::containsKey))
            return target.downloadFragments(owner, hashes, bats, hasher, monitor, 1.0);
        return Futures.combineAllInOrder(IntStream.range(0, hashes.size())
                .mapToObj(i -> getRaw(owner, hashes.get(i), bats.isEmpty() ? Optional.empty() : Optional.of(bats.get(i)))
                        .thenApply(b -> {
                            byte[] block = b.orElseThrow(() -> new IllegalStateException("Block not found: " + hashes.get(i)));
                            monitor.accept((long) block.length);
                            return new FragmentWithHash(new Fragment(block), Optional.of(hashes.get(i)));
                        }))
                .collect(Collectors.toList()));
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
        byte[] unwritten = acknowledgedUnwritten.get(hash);
        if (unwritten != null)
            return Futures.of(Optional.of(unwritten));
        return target.getRaw(owner, hash, bat);
    }

    @Override
    public CompletableFuture<Optional<Integer>> getSize(PublicKeyHash owner, Multihash block) {
        byte[] unwritten = block instanceof Cid ? acknowledgedUnwritten.get((Cid) block) : null;
        if (unwritten != null)
            return Futures.of(Optional.of(unwritten.length));
        return target.getSize(owner, block);
    }

    @Override
    public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                               PublicKeyHash writer,
                                               List<byte[]> signatures,
                                               List<byte[]> blocks,
                                               TransactionId tid,
                                               ProgressConsumer<Long> progressCounter) {
        return acknowledge(owner, tid, blocks, () -> target.putRaw(owner, writer, signatures, blocks, tid, progressCounter));
    }

    @Override
    public CompletableFuture<List<Cid>> putBatch(PublicKeyHash owner,
                                                 PublicKeyHash writer,
                                                 BlockWriteBatch batch,
                                                 boolean isRaw,
                                                 TransactionId tid) {
        if (! isRaw)
            return target.putBatch(owner, writer, batch, isRaw, tid);
        return acknowledge(owner, tid, batch.blocks, () -> target.putBatch(owner, writer, batch, isRaw, tid));
    }

    private CompletableFuture<List<Cid>> acknowledge(PublicKeyHash owner,
                                                     TransactionId tid,
                                                     List<byte[]> blocks,
                                                     java.util.function.Supplier<CompletableFuture<List<Cid>>> write) {
        long size = blocks.stream().mapToLong(b -> b.length).sum();
        if (size < DirectS3BlockStore.MAX_SMALL_BLOCK_SIZE)
            return write.get();
        CompletableFuture<List<Cid>> written = new CompletableFuture<>();
        boolean early;
        synchronized (this) {
            early = unwritten + size <= window;
            unwritten += size;
            if (early)
                unconfirmed.computeIfAbsent(owner, o -> new HashMap<>())
                        .computeIfAbsent(tid.id, t -> new HashSet<>())
                        .add(written);
        }
        long start = System.nanoTime();
        Futures.asyncExceptionally(write, Futures::errored).whenComplete((cids, t) -> {
            finished(size, t == null, (System.nanoTime() - start) / 1_000_000);
            if (t != null) {
                if (early)
                    synchronized (this) { // stays unconfirmed, to fail whatever waits for it
                        failedAt.put(written, System.currentTimeMillis());
                    }
                written.completeExceptionally(early ? notRetriable(t) : t);
            } else {
                written.complete(cids);
                if (early)
                    confirm(owner, tid.id, Collections.singleton(written));
            }
        });
        if (! early)
            return written;
        return Futures.combineAllInOrder(blocks.stream()
                .map(b -> hasher.hash(b, true))
                .collect(Collectors.toList()))
                .thenApply(cids -> {
                    for (int i = 0; i < cids.size(); i++)
                        acknowledgedUnwritten.put(cids.get(i), blocks.get(i));
                    // the write may have finished first, and the disk cache has it then
                    written.whenComplete((x, t) -> cids.forEach(acknowledgedUnwritten::remove));
                    return cids;
                });
    }

    private synchronized void finished(long size, boolean succeeded, long millis) {
        unwritten -= size;
        boolean slow = millis > slowWriteMillis;
        if (! succeeded || (slow && lastWriteSlow))
            window /= 2;
        else if (millis < slowWriteMillis / 2)
            window = Math.min(MAX_UNWRITTEN_BYTES, window + size);
        lastWriteSlow = slow;
    }

    private synchronized void confirm(PublicKeyHash owner, String tid, Collection<CompletableFuture<?>> writes) {
        Map<String, Set<CompletableFuture<?>>> forOwner = unconfirmed.get(owner);
        if (forOwner == null || ! forOwner.containsKey(tid))
            return;
        forOwner.get(tid).removeAll(writes);
        writes.forEach(failedAt::remove);
        if (forOwner.get(tid).isEmpty())
            forOwner.remove(tid);
        if (forOwner.isEmpty())
            unconfirmed.remove(owner);
    }

    /** A 429 would have the page retry what can't succeed */
    private static Throwable notRetriable(Throwable t) {
        Throwable cause = Exceptions.getRootCause(t);
        if (cause instanceof RateLimitException || cause instanceof MajorRateLimitException)
            return new IllegalStateException("Couldn't store an acknowledged block: " + cause.getMessage());
        return t;
    }

    private synchronized void forgetExpiredFailures(PublicKeyHash owner) {
        long cutoff = System.currentTimeMillis() - FAILURE_MEMORY_MILLIS;
        Map<String, Set<CompletableFuture<?>>> forOwner = unconfirmed.getOrDefault(owner, Collections.emptyMap());
        for (String tid : new ArrayList<>(forOwner.keySet()))
            confirm(owner, tid, forOwner.get(tid).stream()
                    .filter(w -> failedAt.getOrDefault(w, Long.MAX_VALUE) < cutoff)
                    .collect(Collectors.toList()));
    }

    /** Forgets this transaction's writes, failed ones too, once they are done */
    private CompletableFuture<Boolean> forget(PublicKeyHash owner, String tid) {
        List<CompletableFuture<?>> writes;
        synchronized (this) {
            writes = new ArrayList<>(unconfirmed.getOrDefault(owner, Collections.emptyMap())
                    .getOrDefault(tid, Collections.emptySet()));
        }
        return CompletableFuture.allOf(writes.toArray(new CompletableFuture[0]))
                .handle((x, t) -> {
                    confirm(owner, tid, writes);
                    return true;
                });
    }

    /** Completes once everything acknowledged under this transaction is written, and fails while any of it failed */
    private CompletableFuture<Boolean> allWritten(PublicKeyHash owner, String tid) {
        List<CompletableFuture<?>> writes;
        synchronized (this) {
            forgetExpiredFailures(owner);
            writes = new ArrayList<>(unconfirmed.getOrDefault(owner, Collections.emptyMap())
                    .getOrDefault(tid, Collections.emptySet()));
        }
        return CompletableFuture.allOf(writes.toArray(new CompletableFuture[0]))
                .thenApply(x -> true);
    }

    private CompletableFuture<Boolean> allWritten(PublicKeyHash owner) {
        List<String> tids;
        synchronized (this) {
            forgetExpiredFailures(owner);
            tids = new ArrayList<>(unconfirmed.getOrDefault(owner, Collections.emptyMap()).keySet());
        }
        return Futures.combineAll(tids.stream().map(t -> allWritten(owner, t)).collect(Collectors.toList()))
                .thenApply(x -> true);
    }

    @Override
    public CompletableFuture<List<Cid>> bulkCommit(PublicKeyHash owner, BulkCommit commit) {
        return (commit.tid.isPresent() ? allWritten(owner, commit.tid.get().id) : Futures.of(true))
                .thenCompose(x -> target.bulkCommit(owner, commit))
                .thenApply(written -> {
                    appPointers.ifPresent(p -> p.recordApplied(owner, commit.writers.stream()
                            .flatMap(w -> w.pointer.stream())
                            .collect(Collectors.toList())));
                    return written;
                });
    }

    @Override
    public CompletableFuture<Boolean> closeTransaction(PublicKeyHash owner, TransactionId tid) {
        // the page closes a transaction whose commit failed, which ends what that commit could retry
        return forget(owner, tid.id).thenCompose(x -> target.closeTransaction(owner, tid));
    }

    /** These pointers, with an update waiting until the owner's acknowledged blocks are written */
    public MutablePointers afterWrites(MutablePointers pointers) {
        appPointers = Optional.of(pointers);
        return new MutablePointers() {
            @Override
            public CompletableFuture<Boolean> setPointer(PublicKeyHash owner, PublicKeyHash writer, byte[] signed) {
                return allWritten(owner).thenCompose(x -> pointers.setPointer(owner, writer, signed));
            }

            @Override
            public CompletableFuture<Boolean> setPointers(PublicKeyHash owner, List<SignedPointerUpdate> updates) {
                return allWritten(owner).thenCompose(x -> pointers.setPointers(owner, updates));
            }

            @Override
            public void recordApplied(PublicKeyHash owner, List<SignedPointerUpdate> updates) {
                pointers.recordApplied(owner, updates);
            }

            @Override
            public CompletableFuture<Optional<byte[]>> getPointer(PublicKeyHash owner, PublicKeyHash writer) {
                return pointers.getPointer(owner, writer);
            }

            @Override
            public MutablePointers clearCache() {
                return afterWrites(pointers.clearCache());
            }
        };
    }
}
