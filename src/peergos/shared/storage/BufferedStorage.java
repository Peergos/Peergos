package peergos.shared.storage;

import peergos.shared.routing.IdentityKeys;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.hamt.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.mutable.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

public class BufferedStorage extends DelegatingStorage {

    private final Map<Cid, OpLog.BlockWrite> storage = new LinkedHashMap<>();
    /** Blocks taken out of the buffer for a commit that hasn't landed yet. They are still ours to serve:
     *  until the server has them, a reader that goes looking would find them in neither place. */
    private final Map<Cid, OpLog.BlockWrite> inFlight = new LinkedHashMap<>();
    /** Why the commits that took these blocks failed. An operation still running can go on to read a block of one
     *  refused in the background, before any commit reports it, and must fail with the refusal, rather than as
     *  a block that is missing. */
    private final Map<Cid, Throwable> failed = new LRUCache<>(MAX_FAILED_BLOCKS);
    // only the latest failures matter, to the operations still running when they happened
    private static final int MAX_FAILED_BLOCKS = 10 * ContentAddressedStorage.MAX_BULK_COMMIT_BLOCKS;
    /** Small cbor blocks of commits that landed. An update too big for one commit goes on to read
     *  the champ nodes it has just committed, and without these each is a round trip. */
    private final LinkedHashMap<Cid, byte[]> committed = new LinkedHashMap<>(16, 0.75f, true);
    private long committedBytes = 0;
    private static final int MAX_COMMITTED_BLOCK_SIZE = 16 * 1024;
    private static final long MAX_COMMITTED_BYTES = 32 * 1024 * 1024;
    private int bufferedBytes = 0;
    private long inFlightBytes = 0;
    private final List<Pair<Long, CompletableFuture<Boolean>>> roomWaiters = new ArrayList<>();
    /** The transaction each owner's large blocks are written ahead under, while they're still buffered, so an upload
     *  keeps sending while it encrypts rather than in bursts at each commit. The next commit takes it over. */
    private final Map<PublicKeyHash, CompletableFuture<TransactionId>> writeAheadTransactions = new HashMap<>();
    private final Map<Cid, WriteAhead> writtenAhead = new HashMap<>();
    private final ContentAddressedStorage target;

    @Override
    public IdentityKeys identityKeys() {
        return target.identityKeys();
    }
    private final Hasher hasher;

    public BufferedStorage(ContentAddressedStorage target, Hasher hasher) {
        super(target);
        if (target instanceof BufferedStorage)
            throw new IllegalStateException("Nested BufferedStorage!");
        this.target = target;
        this.hasher = hasher;
    }

    public boolean hasBufferedBlock(Cid c) {
        synchronized (storage) {
            return storage.containsKey(c) || inFlight.containsKey(c);
        }
    }

    @Override
    public Optional<byte[]> getLocal(Cid hash) {
        OpLog.BlockWrite b = buffered(hash);
        byte[] held = b != null ? b.block : recentlyCommitted(hash);
        return held != null ? Optional.of(held) : target.getLocal(hash);
    }

    /** A block we hold, whether it is still awaiting a commit or already in one that is in flight. */
    private OpLog.BlockWrite buffered(Cid hash) {
        synchronized (storage) {
            OpLog.BlockWrite block = storage.get(hash);
            return block != null ? block : inFlight.get(hash);
        }
    }

    private byte[] recentlyCommitted(Cid hash) {
        synchronized (storage) {
            return committed.get(hash);
        }
    }

    public boolean isEmpty() {
        synchronized (storage) {
            return storage.isEmpty();
        }
    }

    public ContentAddressedStorage target() {
        return target;
    }

    @Override
    public ContentAddressedStorage directToOrigin() {
        return this;
    }

    @Override
    public CompletableFuture<TransactionId> startTransaction(PublicKeyHash owner) {
        TransactionId tid = new TransactionId(Long.toString(System.currentTimeMillis()));
        return CompletableFuture.completedFuture(tid);
    }

    @Override
    public CompletableFuture<Boolean> closeTransaction(PublicKeyHash owner, TransactionId tid) {
        return CompletableFuture.completedFuture(true);
    }

    @Override
    public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner,
                                                          Cid root,
                                                          List<ChunkMirrorCap> caps,
                                                          Optional<Cid> committedRoot) {
        if (isEmpty() || ! hasBufferedBlock(root))
            return Futures.asyncExceptionally(
                    () -> target.getChampLookup(owner, root, caps, committedRoot),
                    t -> getChampRoot(committedRoot, root, owner, this)
                            .thenCompose(updatedRoot -> target.getChampLookup(owner, updatedRoot, caps, Optional.empty()))
                    );
        // If we are in a write transaction, first try local traversal for all caps using only
        // buffered blocks (no HTTP). Caps that can't be resolved locally are then batched into
        // a single remote call instead of making one HTTP call per cap.
        List<CompletableFuture<Optional<List<byte[]>>>> localAttempts = caps.stream()
                .map(cap -> tryLocalChampLookup(owner, root, cap.mapKey, cap.bat))
                .collect(Collectors.toList());
        return Futures.combineAllInOrder(localAttempts)
                .thenCompose(localResults -> {
                    List<byte[]> localBlocks = new ArrayList<>();
                    List<ChunkMirrorCap> remoteCaps = new ArrayList<>();
                    for (int i = 0; i < localResults.size(); i++) {
                        if (localResults.get(i).isPresent())
                            localBlocks.addAll(localResults.get(i).get());
                        else
                            remoteCaps.add(caps.get(i));
                    }
                    if (remoteCaps.isEmpty())
                        return Futures.of(localBlocks);
                    // Single batch HTTP call for all caps that couldn't be resolved from the buffer
                    return Futures.asyncExceptionally(
                            () -> getChampRoot(committedRoot, root, owner, this)
                                    .thenCompose(champRoot -> target.getChampLookup(owner, champRoot, remoteCaps, Optional.empty())),
                            t -> target.getChampLookup(owner, root, remoteCaps, committedRoot)
                    ).thenApply(remoteBlocks -> {
                        List<byte[]> all = new ArrayList<>(localBlocks);
                        all.addAll(remoteBlocks);
                        // The remote call used committedChampRoot (not root), so the buffered
                        // root block itself is absent from remoteBlocks. Include it so that any
                        // caller building a LocalRamStorage from these blocks can serve
                        // ChampWrapper.create(root, ..., fromBlocks) without "Champ root not present".
                        OpLog.BlockWrite rootWrite = buffered(root);
                        if (rootWrite != null)
                            all.add(rootWrite.block);
                        return all;
                    });
                });
    }

    /** Try a CHAMP lookup for a single key using only buffered blocks — no HTTP fallback.
     *  Returns Optional.empty() if any required block is absent from the buffer. */
    private CompletableFuture<Optional<List<byte[]>>> tryLocalChampLookup(PublicKeyHash owner, Cid root,
                                                                           byte[] champKey, Optional<BatWithId> bat) {
        BlockCache bufferOnlyCache = new BlockCache() {
            final Map<Cid, byte[]> localCache = new HashMap<>();

            @Override
            public CompletableFuture<Boolean> put(Cid hash, byte[] data) {
                localCache.put(hash, data);
                return Futures.of(true);
            }

            @Override
            public CompletableFuture<Optional<byte[]>> get(Cid hash) {
                return Futures.of(getLocal(hash)
                        .or(() -> Optional.ofNullable(localCache.get(hash))));
            }

            @Override
            public boolean hasBlock(Cid hash) {
                return getLocal(hash).isPresent() || localCache.containsKey(hash);
            }

            @Override
            public CompletableFuture<Boolean> clear() {
                throw new IllegalStateException("Unimplemented!");
            }

            @Override
            public long getMaxSize() { return 0; }

            @Override
            public void setMaxSize(long maxSizeBytes) {}
        };
        LocalOnlyStorage pureLocal = new LocalOnlyStorage(bufferOnlyCache,
                () -> Futures.errored(new RuntimeException("block not in buffer")), hasher);
        CachingStorage cache = new CachingStorage(pureLocal, 100, 1024 * 1024);
        return Futures.asyncExceptionally(
                () -> Futures.asyncExceptionally(
                        () -> ChampWrapper.create(owner, root, Optional.empty(), x -> Futures.of(x.data), cache, hasher, c -> (CborObject.CborMerkleLink) c),
                        t -> getChampRoot(Optional.empty(), root, owner, pureLocal)
                                .thenCompose(champRoot -> ChampWrapper.create(owner, champRoot, Optional.empty(), x -> Futures.of(x.data), cache, hasher, c -> (CborObject.CborMerkleLink) c))
                )
                .thenCompose(tree -> tree.get(champKey))
                .thenApply(c -> c.map(x -> x.target).map(MaybeMultihash::of).orElse(MaybeMultihash.empty()))
                .thenCompose(btreeValue -> {
                    if (btreeValue.isPresent())
                        return cache.get(owner, (Cid) btreeValue.get(), bat);
                    return Futures.of(Optional.empty());
                })
                .thenApply(x -> Optional.of(new ArrayList<>(cache.getCached()))),
                t -> Futures.of(Optional.empty()));
    }

    public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner,
                                                          Cid root,
                                                          byte[] champKey,
                                                          Optional<BatWithId> bat,
                                                          Optional<Cid> committedRoot,
                                                          Hasher hasher) {
        BlockCache ramBlockCache = new BlockCache() {
            Map<Cid, byte[]> localCache = new HashMap<>();

            @Override
            public CompletableFuture<Boolean> put(Cid hash, byte[] data) {
                localCache.put(hash, data);
                return Futures.of(true);
            }

            @Override
            public CompletableFuture<Optional<byte[]>> get(Cid hash) {
                return Futures.of(getLocal(hash)
                        .or(() -> Optional.ofNullable(localCache.get(hash))));
            }

            @Override
            public boolean hasBlock(Cid hash) {
                return getLocal(hash).isPresent() || localCache.containsKey(hash);
            }

            @Override
            public CompletableFuture<Boolean> clear() {
                throw new IllegalStateException("Unimplemented!");
            }

            @Override
            public long getMaxSize() {
                return 0;
            }

            @Override
            public void setMaxSize(long maxSizeBytes) {

            }
        };
        LocalOnlyStorage localStorage = new LocalOnlyStorage(ramBlockCache,
                () -> committedRoot.isPresent() ?
                        get(owner, committedRoot.get(), Optional.empty())
                                .thenApply(ropt -> ropt.map(WriterData::fromCbor).flatMap(wd -> wd.tree))
                                .thenCompose(champRoot -> target.getChampLookup(owner, (Cid) champRoot.get(), Arrays.asList(new ChunkMirrorCap(champKey, bat)), Optional.empty())) :
                        target.getChampLookup(owner, root, Arrays.asList(new ChunkMirrorCap(champKey, bat)), Optional.empty()), hasher);
        CachingStorage cache = new CachingStorage(localStorage, 100, 1024 * 1024);
        return Futures.asyncExceptionally(() -> Futures.asyncExceptionally(
                                () -> ChampWrapper.create(owner, root, Optional.empty(), x -> Futures.of(x.data), cache, hasher, c -> (CborObject.CborMerkleLink) c),
                                t -> getChampRoot(committedRoot, root, owner, target)
                                        .thenCompose(champRoot -> ChampWrapper.create(owner, champRoot, Optional.empty(), x -> Futures.of(x.data), cache, hasher, c -> (CborObject.CborMerkleLink) c))
                        )
                        .thenCompose(tree -> tree.get(champKey))
                        .thenApply(c -> c.map(x -> x.target).map(MaybeMultihash::of).orElse(MaybeMultihash.empty()))
                        .thenCompose(btreeValue -> {
                            if (btreeValue.isPresent())
                                return Futures.asyncExceptionally(
                                        () -> cache.get(owner, (Cid) btreeValue.get(), bat),
                                        t -> target.get(owner, (Cid) btreeValue.get(), bat).thenCompose(res -> {
                                            if (res.isPresent()) {
                                                // add directly retrieved block to results
                                                ramBlockCache.put((Cid) btreeValue.get(), res.get().serialize());
                                                return cache.get(owner, (Cid) btreeValue.get(), bat);
                                            }
                                            return Futures.of(res);
                                        })
                                );
                            return Futures.of(Optional.empty());
                        }).thenApply(x -> new ArrayList<>(cache.getCached())),
                t -> getChampRoot(committedRoot, root, owner, this)
                        .thenCompose(champRoot -> target.getChampLookup(owner, champRoot, Arrays.asList(new ChunkMirrorCap(champKey, bat)), Optional.empty()))
        );
    }

    @Override
    public CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                            PublicKeyHash writer,
                                            List<byte[]> signedHashes,
                                            List<byte[]> blocks,
                                            TransactionId tid) {
        return put(writer, blocks, signedHashes, false,Optional.empty());
    }

    @Override
    public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                               PublicKeyHash writer,
                                               List<byte[]> signatures,
                                               List<byte[]> blocks,
                                               TransactionId tid,
                                               ProgressConsumer<Long> progressConsumer) {
        return put(writer, blocks, signatures, true, Optional.of(progressConsumer))
                .thenApply(cids -> {
                    writeAhead(owner, writer, cids, signatures, blocks);
                    return cids;
                });
    }

    private static final class WriteAhead {
        final CompletableFuture<TransactionId> tid;
        final CompletableFuture<Cid> written;

        WriteAhead(CompletableFuture<TransactionId> tid, CompletableFuture<Cid> written) {
            this.tid = tid;
            this.written = written;
        }
    }

    /** Start writing the large blocks that are signed already, so the commit only has to wait for what is left */
    private void writeAhead(PublicKeyHash owner, PublicKeyHash writer, List<Cid> cids, List<byte[]> signatures, List<byte[]> blocks) {
        List<Integer> large = IntStream.range(0, blocks.size())
                .filter(i -> blocks.get(i).length >= DirectS3BlockStore.MAX_SMALL_BLOCK_SIZE && signatures.get(i).length > 0)
                .boxed()
                .collect(Collectors.toList());
        if (large.isEmpty())
            return;
        CompletableFuture<TransactionId> tid;
        synchronized (storage) {
            tid = writeAheadTransactions.computeIfAbsent(owner, target::startTransaction);
        }
        CompletableFuture<List<Cid>> written = tid.thenCompose(t -> target.putRaw(owner, writer,
                large.stream().map(signatures::get).collect(Collectors.toList()),
                large.stream().map(blocks::get).collect(Collectors.toList()), t, x -> {}));
        synchronized (storage) {
            for (int j = 0; j < large.size(); j++) {
                Cid cid = cids.get(large.get(j));
                int index = j;
                if (storage.containsKey(cid))
                    writtenAhead.put(cid, new WriteAhead(tid, written.thenApply(res -> {
                        if (! res.get(index).equals(cid))
                            throw new IllegalStateException("Block written ahead came back as " + res.get(index) + " not " + cid);
                        return cid;
                    })));
            }
        }
    }

    /** The transaction a commit for owner must write under, which is the one its blocks were written ahead under,
     *  if any were. The commit closes it, so blocks written ahead from here on go under a new one. */
    public Optional<CompletableFuture<TransactionId>> takeWriteAheadTransaction(PublicKeyHash owner) {
        synchronized (storage) {
            return Optional.ofNullable(writeAheadTransactions.remove(owner));
        }
    }

    /** Held for the commit like any other write, unsigned as the single put with a signer is: the commit signs. */
    @Override
    public CompletableFuture<List<Cid>> putBatch(PublicKeyHash owner,
                                                 SigningPrivateKeyAndPublicHash signer,
                                                 List<byte[]> blocks,
                                                 TransactionId tid,
                                                 Hasher hasher) {
        return put(signer.publicKeyHash, blocks, unsigned(blocks.size()), false, Optional.empty());
    }

    @Override
    public CompletableFuture<List<Cid>> putRawBatch(PublicKeyHash owner,
                                                    SigningPrivateKeyAndPublicHash signer,
                                                    List<byte[]> blocks,
                                                    TransactionId tid,
                                                    ProgressConsumer<Long> progress,
                                                    Hasher hasher) {
        return put(signer.publicKeyHash, blocks, unsigned(blocks.size()), true, Optional.of(progress));
    }

    private static List<byte[]> unsigned(int count) {
        return Collections.nCopies(count, new byte[0]);
    }

    private CompletableFuture<List<Cid>> put(PublicKeyHash writer,
                                             List<byte[]> blocks,
                                             List<byte[]> signatures,
                                             boolean isRaw,
                                             Optional<ProgressConsumer<Long>> progressConsumer) {
        return Futures.combineAllInOrder(IntStream.range(0, blocks.size())
                .mapToObj(i -> hashToCid(blocks.get(i), isRaw)
                        .thenApply(cid -> put(cid, new OpLog.BlockWrite(writer, signatures.get(i), blocks.get(i), isRaw, progressConsumer))))
                .collect(Collectors.toList()));
    }

    private synchronized Cid put(Cid cid, OpLog.BlockWrite block) {
        synchronized (storage) {
            OpLog.BlockWrite existing = storage.put(cid, block);
            bufferedBytes += block.block.length - (existing == null ? 0 : existing.block.length);
            if (cid.isRaw())
                block.progressMonitor.ifPresent(m -> m.accept((long)block.block.length));
        }
        return cid;
    }

    @Override
    public CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash owner,
                                                                       List<Cid> hashes,
                                                                       List<BatWithId> bats,
                                                                       Hasher h,
                                                                       ProgressConsumer<Long> monitor,
                                                                       double spaceIncreaseFactor) {
        if (hashes.stream().noneMatch(c -> buffered(c) != null))
            return target.downloadFragments(owner, hashes, bats, h, monitor, spaceIncreaseFactor);
        return NetworkAccess.downloadFragments(owner, hashes, bats, this, h, monitor, spaceIncreaseFactor);
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
        OpLog.BlockWrite local = buffered(hash);
        if (local != null)
            return Futures.of(Optional.of(local.block));
        byte[] landed = recentlyCommitted(hash);
        if (landed != null)
            return Futures.of(Optional.of(landed));
        return target.getRaw(owner, hash, bat).thenCompose(res -> {
            if (res.isPresent())
                return Futures.of(res);
            Throwable failure;
            synchronized (storage) {
                failure = failed.get(hash);
            }
            return failure != null ? Futures.errored(failure) : Futures.of(res);
        });
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
        return getRaw(owner, hash, bat)
                .thenApply(opt -> opt.map(CborObject::fromByteArray));
    }

    @Override
    public CompletableFuture<Cid> put(PublicKeyHash owner,
                                      SigningPrivateKeyAndPublicHash writer,
                                      byte[] block,
                                      Hasher hasher,
                                      TransactionId tid) {
        // Do NOT do signature as this block will likely be GC'd before being committed, so we can delay calculating signatures until commit
        return put(writer.publicKeyHash, Collections.singletonList(block), Collections.singletonList(new byte[0]), false, Optional.empty())
                .thenApply(hashes -> hashes.get(0));
    }

    /** Remove the blocks these writers buffered that no root reaches. Other writers' blocks are left alone, as an
     *  update to one of them may still be in progress and not have linked its blocks yet.
     */
    public void gc(List<Cid> roots, Set<PublicKeyHash> writers) {
        synchronized (storage) {
            Set<Cid> reachable = new HashSet<>();
            for (Cid root : roots)
                markReachable(root, reachable, storage);
            List<Cid> unreachable = storage.entrySet().stream()
                    .filter(e -> writers.contains(e.getValue().writer) && ! reachable.contains(e.getKey()))
                    .map(Map.Entry::getKey)
                    .collect(Collectors.toList());
            unreachable.forEach(this::remove);
        }
        wakeWaiters();
    }

    /** A commit for these writers has finished, landed or not, so stop holding the blocks it took. */
    /** Must be called whilst holding the storage monitor. */
    private void keepCommitted(Cid cid, byte[] block) {
        byte[] previous = committed.put(cid, block);
        committedBytes += block.length - (previous == null ? 0 : previous.length);
        Iterator<Map.Entry<Cid, byte[]>> eldest = committed.entrySet().iterator();
        while (committedBytes > MAX_COMMITTED_BYTES && eldest.hasNext()) {
            committedBytes -= eldest.next().getValue().length;
            eldest.remove();
        }
    }

    public void commitFinished(Set<Cid> claimed, boolean landed, Optional<Throwable> failure) {
        synchronized (storage) {
            for (Cid cid : claimed) {
                failure.ifPresent(t -> failed.put(cid, t));
                OpLog.BlockWrite block = inFlight.remove(cid);
                if (block == null)
                    continue;
                inFlightBytes -= block.block.length;
                if (landed && ! cid.isRaw() && block.block.length <= MAX_COMMITTED_BLOCK_SIZE)
                    keepCommitted(cid, block.block);
            }
        }
        wakeWaiters();
    }

    /** The local app's server has these and serves them until it has written them, so we needn't hold them */
    private void release(List<Cid> acknowledged) {
        synchronized (storage) {
            for (Cid cid : acknowledged) {
                OpLog.BlockWrite block = inFlight.remove(cid);
                if (block != null)
                    inFlightBytes -= block.block.length;
            }
        }
        wakeWaiters();
    }

    /** Completes once we hold less than max bytes, or nothing a commit will let go of */
    public CompletableFuture<Boolean> roomFor(long max) {
        synchronized (storage) {
            if (bufferedBytes + inFlightBytes < max || inFlightBytes == 0)
                return Futures.of(true);
            CompletableFuture<Boolean> room = new CompletableFuture<>();
            roomWaiters.add(new Pair<>(max, room));
            return room;
        }
    }

    private void wakeWaiters() {
        List<CompletableFuture<Boolean>> ready = new ArrayList<>();
        synchronized (storage) {
            roomWaiters.removeIf(w -> {
                if (bufferedBytes + inFlightBytes >= w.left && inFlightBytes > 0)
                    return false;
                ready.add(w.right);
                return true;
            });
        }
        // outside the lock, as what waits goes on to write
        ready.forEach(f -> f.complete(true));
    }

    public void gc(List<Cid> roots) {
        synchronized (storage) {
            Set<Cid> reachable = new HashSet<>();
            for (Cid root : roots) {
                markReachable(root, reachable, storage);
            }
            if (reachable.size() == storage.size())
                return;
            List<Cid> unreachable = storage.keySet().stream()
                    .filter(c -> ! reachable.contains(c))
                    .collect(Collectors.toList());
            unreachable.forEach(this::remove);
        }
        wakeWaiters();
    }

    /** Remove a buffered block. Must be called whilst holding the storage monitor.
     */
    private void remove(Cid cid) {
        writtenAhead.remove(cid);
        OpLog.BlockWrite removed = storage.remove(cid);
        if (removed != null)
            bufferedBytes -= removed.block.length;
    }

    private static void markReachable(Cid current, Set<Cid> reachable, Map<Cid, OpLog.BlockWrite> storage) {
        OpLog.BlockWrite block = storage.get(current);
        if (block == null)
            return;
        if (! reachable.add(current))
            return;

        if (current.isRaw())
            return;
        List<Multihash> links = CborObject.fromByteArray(block.block).links();
        for (Multihash link : links) {
            markReachable((Cid)link, reachable, storage);
        }
    }

    public List<Pair<BufferedPointers.WriterUpdate, Optional<CommittedWriterData>>> getAllWriterData(List<BufferedPointers.WriterUpdate> updates) {
        synchronized (storage) {
            return updates.stream()
                    .map(u -> new Pair<>(u, u.currentHash.map(h -> new CommittedWriterData(u.currentHash,
                            WriterData.fromCbor(CborObject.fromByteArray(storage.get(h).block)), u.currentSequence))))
                    .collect(Collectors.toList());
        }
    }

    /** Assign each buffered block to the first of these roots that reaches it.
     *
     *  Which writer wrote a block is not a reliable guide to which root reaches it - the same block can
     *  be written under two writers, and only the last one is recorded - and a commit is only accepted
     *  if every block in it hangs off the root it signs, so the graph decides.
     */
    public List<Set<Cid>> partitionByRoot(List<MaybeMultihash> roots) {
        synchronized (storage) {
            Set<Cid> claimed = new HashSet<>();
            List<Set<Cid>> partitions = new ArrayList<>();
            for (MaybeMultihash root : roots) {
                Set<Cid> reachable = new HashSet<>();
                root.toOptional().ifPresent(h -> markReachable((Cid) h, reachable, storage));
                reachable.removeAll(claimed);
                claimed.addAll(reachable);
                partitions.add(reachable);
            }
            return partitions;
        }
    }

    /** Blocks taken out of the buffer for one writer's commit */
    public static final class Claim {
        private final List<byte[]> cborBlocks = new ArrayList<>();
        private final List<byte[]> rawBlocks = new ArrayList<>();
        private final List<OpLog.BlockWrite> inlineRaw = new ArrayList<>();
        private List<Pair<Cid, OpLog.BlockWrite>> large = new ArrayList<>();
        private final Map<Cid, WriteAhead> aheadOf = new HashMap<>();

        /** Whether it has blocks too large to travel inline, which must be written under a transaction that keeps
         *  them alive until the commit naming them lands */
        public boolean hasLarge() {
            return ! large.isEmpty();
        }
    }

    /** Take the given buffered blocks for a commit, adding them to claimed. Later commits can't take them then. */
    public Claim claim(Set<Cid> blocks, Set<Cid> claimed) {
        Claim c = new Claim();
        synchronized (storage) {
            List<Cid> toRemove = new ArrayList<>();
            for (Map.Entry<Cid, OpLog.BlockWrite> e : storage.entrySet()) {
                OpLog.BlockWrite block = e.getValue();
                if (! blocks.contains(e.getKey()))
                    continue;
                toRemove.add(e.getKey());
                if (! block.isRaw)
                    c.cborBlocks.add(block.block);
                else if (block.block.length < DirectS3BlockStore.MAX_SMALL_BLOCK_SIZE) {
                    c.rawBlocks.add(block.block);
                    c.inlineRaw.add(block);
                } else
                    c.large.add(new Pair<>(e.getKey(), block));
            }
            for (Pair<Cid, OpLog.BlockWrite> p : c.large) {
                WriteAhead w = writtenAhead.get(p.left);
                if (w != null)
                    c.aheadOf.put(p.left, w);
            }
            for (Cid taken : toRemove) {
                OpLog.BlockWrite block = storage.get(taken);
                remove(taken);
                inFlight.put(taken, block);
                inFlightBytes += block.block.length;
                claimed.add(taken);
            }
        }
        return c;
    }

    /** Build one writer's commit from what it claimed.
     *
     *  Large raw blocks are written first, direct to S3 where that is available, so only their
     *  hashes travel in the commit itself. Everything else travels inline.
     *
     * @param release whether to let go of a large block once it's written, as the local app's server serves it
     */
    public CompletableFuture<WriterCommit> buildWriterCommit(PublicKeyHash owner,
                                                             PublicKeyHash writer,
                                                             Optional<SignedPointerUpdate> pointer,
                                                             SigningPrivateKeyAndPublicHash signer,
                                                             Optional<TransactionId> tid,
                                                             Claim claim,
                                                             boolean release) {
        List<Pair<Cid, OpLog.BlockWrite>> large = claim.large;
        // a commit can wait a while to be sent, and mustn't hold on to what it has let go of
        claim.large = Collections.emptyList();
        List<Pair<Cid, OpLog.BlockWrite>> toWrite = new ArrayList<>();
        List<CompletableFuture<List<Cid>>> ahead = new ArrayList<>();
        for (Pair<Cid, OpLog.BlockWrite> p : large) {
            WriteAhead w = claim.aheadOf.get(p.left);
            Optional<ProgressConsumer<Long>> monitor = p.right.progressMonitor;
            long size = p.right.block.length;
            // only under the transaction this commit closes: anything else could be gone by the time it lands
            // A write ahead that failed fails the commit, as writing it again would get past a quota: a refusal
            // gives the next write some slack. Only one that never had a transaction is written again.
            if (w != null && tid.isPresent() && w.tid.isDone())
                ahead.add(Futures.asyncExceptionally(() -> w.tid.thenApply(t -> true), t -> Futures.of(false))
                        .thenCompose(hadTransaction -> ! hadTransaction ?
                                preWrite(owner, writer, signer, List.of(p), tid) :
                                w.tid.thenCompose(t -> ! t.equals(tid.get()) ?
                                        preWrite(owner, writer, signer, List.of(p), tid) :
                                        w.written.thenApply(c -> {
                                            monitor.ifPresent(m -> m.accept(size));
                                            return List.of(c);
                                        }))));
            else
                toWrite.add(p);
        }
        ahead.add(preWrite(owner, writer, signer, toWrite, tid));
        List<CompletableFuture<List<Cid>>> written = ahead.stream()
                .map(f -> ! release ? f : f.thenApply(cids -> {
                    release(cids);
                    return cids;
                }))
                .collect(Collectors.toList());
        return Futures.combineAllInOrder(written)
                .thenApply(groups -> groups.stream().flatMap(List::stream).collect(Collectors.toList()))
                .thenApply(preWritten -> {
                    claim.inlineRaw.forEach(b -> b.progressMonitor.ifPresent(m -> m.accept((long) b.block.length)));
                    return new WriterCommit(writer, claim.cborBlocks, claim.rawBlocks, preWritten, pointer, Optional.empty());
                });
    }

    /** Write the blocks that are too large to travel inline, in batches, and return their hashes. */
    private CompletableFuture<List<Cid>> preWrite(PublicKeyHash owner,
                                                  PublicKeyHash writer,
                                                  SigningPrivateKeyAndPublicHash signer,
                                                  List<Pair<Cid, OpLog.BlockWrite>> large,
                                                  Optional<TransactionId> tid) {
        if (large.isEmpty())
            return Futures.of(Collections.emptyList());
        if (tid.isEmpty())
            throw new IllegalStateException("Blocks written ahead of a commit need a transaction to hold them!");
        int MAX_CONCURRENT_BATCH_UPLOADS = 4;
        AsyncSemaphore semaphore = new AsyncSemaphore(MAX_CONCURRENT_BATCH_UPLOADS);
        List<CompletableFuture<List<Cid>>> futures = new ArrayList<>();
        for (List<Pair<Cid, OpLog.BlockWrite>> batch : ArrayOps.group(large, ContentAddressedStorage.MAX_BLOCK_AUTHS)) {
            CompletableFuture<List<Cid>> work = semaphore.acquire()
                    // one signature for the batch where the server supports it, rather than one per block
                    .thenCompose(v -> target.putRawBatch(owner, signer,
                                    batch.stream().map(p -> p.right.block).collect(Collectors.toList()),
                                    tid.get(), x -> {}, hasher)
                            .thenApply(res -> {
                                batch.forEach(p -> p.right.progressMonitor.ifPresent(m -> m.accept((long) p.right.block.length)));
                                return res;
                            }));
            work.exceptionally(t -> {
                semaphore.release();
                return null;
            });
            futures.add(work.thenApply(r -> {
                semaphore.release();
                return r;
            }));
        }
        return Futures.combineAllInOrder(futures)
                .thenApply(groups -> groups.stream().flatMap(List::stream).collect(Collectors.toList()));
    }

    public BufferedStorage clone() {
        return new BufferedStorage(target, hasher);
    }

    public BufferedStorage withStorage(Function<ContentAddressedStorage, ContentAddressedStorage> modifiedStorage) {
        return new BufferedStorage(modifiedStorage.apply(target), hasher);
    }

    public synchronized void clear() {
        synchronized (storage) {
            storage.clear();
            inFlight.clear();
            failed.clear();
            inFlightBytes = 0;
            committed.clear();
            committedBytes = 0;
            bufferedBytes = 0;
        }
        wakeWaiters();
    }

    public int size() {
        synchronized (storage) {
            return storage.size();
        }
    }

    @Override
    public CompletableFuture<Optional<Integer>> getSize(PublicKeyHash owner, Multihash block) {
        OpLog.BlockWrite local = block instanceof Cid ? buffered((Cid) block) : null;
        if (local == null)
            return target.getSize(owner, block);
        return CompletableFuture.completedFuture(Optional.of(local.block.length));
    }

    public CompletableFuture<Cid> hashToCid(byte[] input, boolean isRaw) {
        return hasher.hash(input, isRaw);
    }

    public int totalSize() {
        synchronized (storage) {
            return bufferedBytes;
        }
    }
}
