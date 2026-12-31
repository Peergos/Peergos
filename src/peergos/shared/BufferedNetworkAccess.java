package peergos.shared;

import peergos.shared.crypto.asymmetric.SigningDomain;

import peergos.shared.cbor.CborObject;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.hamt.ChampUtil;
import peergos.shared.hamt.ChampWrapper;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.*;
import peergos.shared.social.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.storage.controller.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.stream.*;

/** This will buffer block writes, and mutable pointer updates and commit in bulk
 *
 */
public class BufferedNetworkAccess extends NetworkAccess {

    public interface Flusher {
        CompletableFuture<Snapshot> commit(PublicKeyHash owner, Set<PublicKeyHash> writers, Snapshot v, Supplier<Boolean> commitWatcher);
    }

    private final BufferedStorage blockBuffer;
    private final BufferedPointers pointerBuffer;
    private final BulkCommitter bulkCommitter;
    private final int bufferSize;
    /** Whether we write to the local app's server. It holds a commit until the blocks it acknowledged early are written,
     *  so one slow block holds up its commit. Rather than wait for that before taking the next commit's blocks, a full
     *  buffer is taken for a commit at once, to be sent after the ones before it, and we let go of a large block once
     *  the server has it. What we hold is then bounded by what the server has yet to acknowledge. */
    private final boolean toLocalApp;
    private final long maxHeldBytes;
    /** Commits are sent one at a time, in order. A full buffer commits in the background while the next one fills, and
     *  if that fails, the next commit for one of its writers fails with its error, as the writes after it built on it. */
    private CompletableFuture<Boolean> lastCommit = Futures.of(true);
    private final Map<PublicKeyHash, Throwable> backgroundFailures = new HashMap<>();
    private boolean safeToCommit = true;

    public BufferedNetworkAccess(BufferedStorage blockBuffer,
                                 BufferedPointers mutableBuffer,
                                 int bufferSize,
                                 CoreNode coreNode,
                                 Account account,
                                 SocialNetwork social,
                                 MutablePointers unbufferedMutable,
                                 BatCave batCave,
                                 Optional<EncryptedBatCache> batCache,
                                 MutableTree tree,
                                 WriteSynchronizer synchronizer,
                                 InstanceAdmin instanceAdmin,
                                 SpaceUsage spaceUsage,
                                 ServerMessager serverMessager,
                                 Hasher hasher,
                                 List<String> usernames,
                                 boolean isJavascript) {
        this(blockBuffer, mutableBuffer, bufferSize, false, coreNode, account, social, unbufferedMutable, batCave,
                batCache, tree, synchronizer, instanceAdmin, spaceUsage, serverMessager, hasher, usernames, isJavascript);
    }

    public BufferedNetworkAccess(BufferedStorage blockBuffer,
                                 BufferedPointers mutableBuffer,
                                 int bufferSize,
                                 boolean toLocalApp,
                                 CoreNode coreNode,
                                 Account account,
                                 SocialNetwork social,
                                 MutablePointers unbufferedMutable,
                                 BatCave batCave,
                                 Optional<EncryptedBatCache> batCache,
                                 MutableTree tree,
                                 WriteSynchronizer synchronizer,
                                 InstanceAdmin instanceAdmin,
                                 SpaceUsage spaceUsage,
                                 ServerMessager serverMessager,
                                 Hasher hasher,
                                 List<String> usernames,
                                 boolean isJavascript) {
        super(coreNode, account, social, blockBuffer, batCave, batCache, unbufferedMutable, tree, synchronizer, instanceAdmin, spaceUsage,
                serverMessager, hasher, usernames, isJavascript);
        this.blockBuffer = blockBuffer;
        this.pointerBuffer = mutableBuffer;
        this.bulkCommitter = new ServerBulkCommitter(blockBuffer.target(),
                new LegacyBulkCommitter(blockBuffer.target(), unbufferedMutable, hasher), hasher);
        this.bufferSize = bufferSize;
        this.toLocalApp = toLocalApp;
        this.maxHeldBytes = 3L * bufferSize;
        synchronizer.setCommitterBuilder(this::buildCommitter);
        synchronizer.setFlusher((o, writers, v, w) -> commit(o, w, writers).thenApply(b -> v));
        synchronizer.setDiscardBuffered(this::discard);
    }

    @Override
    public Committer buildCommitter(Committer c, PublicKeyHash owner, Supplier<Set<PublicKeyHash>> updateWriters, Supplier<Boolean> commitWatcher) {
        return (o, w, wd, e, tid) -> (wd.isEmpty() ? Futures.of(MaybeMultihash.empty()) :
                blockBuffer.hashToCid(wd.get().serialize(), false).thenApply(MaybeMultihash::new))
                .thenCompose(unchanged -> {
                    // nothing has changed, as WriterData.commit has it: a step redone after an interruption
                    if (unchanged.equals(e.hash)) {
                        // what the step buffered on its way here is stored already or unused, as after a commit
                        synchronized (this) {
                            blockBuffer.gc(pointerBuffer.getRoots(), Collections.singleton(w.publicKeyHash));
                        }
                        return Futures.of(new Snapshot(w.publicKeyHash, new CommittedWriterData(unchanged, wd, e.sequence)));
                    }
                    return (wd.isEmpty() ? Futures.of(MaybeMultihash.empty()) :
                            blockBuffer.put(o, w.publicKeyHash, new byte[0], wd.get().serialize(), tid).thenApply(MaybeMultihash::new))
                            .thenCompose(newHash -> {
                                PointerUpdate update = pointerBuffer.addWrite(o, w, newHash, e.hash, e.sequence);
                                return maybeCommit(o, commitWatcher, updateWriters.get())
                                        .thenApply(x -> new Snapshot(w.publicKeyHash, new CommittedWriterData(newHash, wd, update.sequence)));
                            });
                });
    }

    public int bufferedSize() {
        return blockBuffer.totalSize();
    }

    public NetworkAccess disableCommits() {
        safeToCommit = false;
        return this;
    }

    public NetworkAccess enableCommits() {
        safeToCommit = true;
        return this;
    }

    @Override
    public NetworkAccess clear() {
        if (!blockBuffer.isEmpty())
            throw new IllegalStateException("Unwritten blocks!");
        NetworkAccess base = super.clear();
        BufferedStorage blockBuffer = this.blockBuffer.clone();
        WriteSynchronizer synchronizer = new WriteSynchronizer(base.mutable, blockBuffer, hasher);
        MutableTree tree = new MutableTreeImpl(base.mutable, blockBuffer, hasher, synchronizer);
        return new BufferedNetworkAccess(blockBuffer, pointerBuffer, bufferSize, toLocalApp, base.coreNode, base.account, base.social,
                base.mutable, base.batCave, base.batCache, tree, synchronizer, base.instanceAdmin, base.spaceUsage, base.serverMessager, hasher, usernames, isJavascript());
    }

    public void forceClear() {
        blockBuffer.clear();
        pointerBuffer.clear();
        synchronizer.clear();
    }

    @Override
    public NetworkAccess withStorage(Function<ContentAddressedStorage, ContentAddressedStorage> modifiedStorage) {
        BufferedStorage blockBuffer = this.blockBuffer.withStorage(modifiedStorage);
        WriteSynchronizer synchronizer = new WriteSynchronizer(super.mutable, blockBuffer, hasher);
        MutableTree tree = new MutableTreeImpl(mutable, blockBuffer, hasher, synchronizer);
        return new BufferedNetworkAccess(blockBuffer, pointerBuffer, bufferSize, toLocalApp, coreNode, account, social,
                mutable, batCave, batCache, tree, synchronizer, instanceAdmin, spaceUsage, serverMessager, hasher, usernames, isJavascript());
    }

    @Override
    public NetworkAccess withMutablePointerOfflineCache(Function<MutablePointers, MutablePointers> modifiedPointers) {
        MutablePointers newMutable = modifiedPointers.apply(mutable);
        BufferedPointers pointerBuffer = new BufferedPointers(newMutable);
        WriteSynchronizer synchronizer = new WriteSynchronizer(newMutable, blockBuffer, hasher);
        MutableTree tree = new MutableTreeImpl(newMutable, blockBuffer, hasher, synchronizer);
        return new BufferedNetworkAccess(blockBuffer, pointerBuffer, bufferSize, toLocalApp, coreNode, account, social,
                newMutable, batCave, batCache, tree, synchronizer, instanceAdmin, spaceUsage, serverMessager, hasher, usernames, isJavascript());
    }

    @Override
    public NetworkAccess withBatOfflineCache(Optional<EncryptedBatCache> batCache) {
        return new BufferedNetworkAccess(blockBuffer, pointerBuffer, bufferSize, toLocalApp, coreNode, account, social,
                mutable, batCave, batCache, tree, synchronizer, instanceAdmin, spaceUsage, serverMessager, hasher, usernames, isJavascript());
    }

    @Override
    public NetworkAccess withAccountCache(Function<Account, Account> wrapper) {
        return new BufferedNetworkAccess(blockBuffer, pointerBuffer, bufferSize, toLocalApp, coreNode, wrapper.apply(account), social,
                mutable, batCave, batCache, tree, synchronizer, instanceAdmin, spaceUsage, serverMessager, hasher, usernames, isJavascript());
    }

    public NetworkAccess withCorenode(CoreNode newCore) {
        return new BufferedNetworkAccess(blockBuffer, pointerBuffer, bufferSize, toLocalApp, newCore, account, social,
                mutable, batCave, batCache, tree, synchronizer, instanceAdmin, spaceUsage, serverMessager, hasher, usernames, isJavascript());
    }

    @Override
    public CompletableFuture<Optional<Cid>> getLastCommittedRoot(PublicKeyHash writer, CommittedWriterData base) {
        Optional<Pair<Optional<Cid>, Optional<Long>>> lastCommitTarget = pointerBuffer.getCommittedPointerTarget(writer);
        if (lastCommitTarget.isEmpty()) {
            return Futures.of(base.hash.toOptional().map(c -> (Cid) c));
        }
        boolean higherBaseVersion = base.sequence.orElse(-1L) > lastCommitTarget.get().right.orElse(-1L);
        // If a later commit is not in local buffer or a merged pointer,
        // then there must have been an external commit, use it
        boolean isBufferedWrite = pointerBuffer.isBufferedWrite(writer, base.hash);
        if (higherBaseVersion && base.hash.isPresent() && !isBufferedWrite && ! blockBuffer.hasBufferedBlock((Cid) base.hash.get()))
            return Futures.of(base.hash.toOptional().map(c -> (Cid) c));
        return Futures.of(lastCommitTarget.get().left);
    }

    @Override
    public CompletableFuture<Optional<CryptreeNode>> getMetadata(CommittedWriterData base, AbsoluteCapability cap) {
        return getLastCommittedRoot(cap.writer, base)
                .thenCompose(committed -> super.getMetadata(base, cap, committed));
    }

    public boolean isFull() {
        return bufferedSize() >= bufferSize;
    }

    private CompletableFuture<Boolean> maybeCommit(PublicKeyHash owner, Supplier<Boolean> commitWatcher, Set<PublicKeyHash> writers) {
        if (! safeToCommit)
            return Futures.of(true);
        if (createsWriterAndNearsOneCall(writers))
            return commit(owner, commitWatcher, writers);
        if (isFull())
            return toLocalApp ?
                    queueCommit(owner, writers) :
                    commitInBackground(owner, commitWatcher, writers);
        return Futures.of(true);
    }

    /** Takes what is buffered for a commit, to be sent after the ones before it. Completes once we hold little enough. */
    private synchronized CompletableFuture<Boolean> queueCommit(PublicKeyHash owner, Set<PublicKeyHash> writers) {
        Throwable earlier = takeBackgroundFailure(writers);
        if (earlier != null)
            return Futures.errored(earlier);
        // the watcher hears from the commit that ends the operation, which links what this one wrote
        CompletableFuture<Boolean> commit = commitNow(owner, () -> true, writers, true, lastCommit);
        lastCommit = commit.exceptionally(t -> {
            recordBackgroundFailure(writers, t);
            return true;
        });
        return blockBuffer.roomFor(maxHeldBytes);
    }

    /** Completes once this commit has started, after any earlier ones have finished */
    private synchronized CompletableFuture<Boolean> commitInBackground(PublicKeyHash owner,
                                                                       Supplier<Boolean> commitWatcher,
                                                                       Set<PublicKeyHash> writers) {
        CompletableFuture<Boolean> started = new CompletableFuture<>();
        lastCommit = lastCommit.thenCompose(x -> {
            Throwable earlier = takeBackgroundFailure(writers);
            if (earlier != null) {
                started.completeExceptionally(earlier);
                return Futures.of(true);
            }
            // the watcher hears from the commit that ends the operation, which links what this one wrote
            CompletableFuture<Boolean> commit = commitNow(owner, () -> true, writers, true);
            started.complete(true);
            return commit.exceptionally(t -> {
                recordBackgroundFailure(writers, t);
                return true;
            });
        });
        return started;
    }

    private synchronized Throwable backgroundFailure(Set<PublicKeyHash> writers) {
        return writers.stream()
                .map(backgroundFailures::get)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    private synchronized Throwable takeBackgroundFailure(Set<PublicKeyHash> writers) {
        Throwable res = backgroundFailure(writers);
        writers.forEach(backgroundFailures::remove);
        return res;
    }

    private synchronized void recordBackgroundFailure(Set<PublicKeyHash> writers, Throwable t) {
        writers.forEach(w -> backgroundFailures.put(w, t));
    }

    /** A commit too big for one call is split, and the server only takes a new writer's blocks in the same call as
     *  the update that owns it. So an update creating a writer commits while the new writer still fits in one call,
     *  with room for the operation in progress. Once it has landed, the rest of the update can be split as usual.
     */
    private synchronized boolean createsWriterAndNearsOneCall(Set<PublicKeyHash> writers) {
        if (! nearsOneCall() || pointerBuffer.getUpdates(writers).stream().allMatch(u -> u.prevHash.isPresent()))
            return false;
        // most of what an update buffers is blocks its later writes replaced, which a commit drops, so drop them first
        blockBuffer.gc(pointerBuffer.getRoots(), writers);
        return nearsOneCall();
    }

    private boolean nearsOneCall() {
        return blockBuffer.size() >= ContentAddressedStorage.MAX_BULK_COMMIT_BLOCKS / 2
                || bufferedSize() >= ContentAddressedStorage.MAX_BULK_COMMIT_SIZE / 2;
    }

    /** Throw away what is buffered for these writers, leaving other writers' buffered updates in place. Completes once
     *  commits in flight have landed, so the writer state recovered after it includes what they wrote. If one for these
     *  writers failed, that is forgotten: it belongs to the update being thrown away, and mustn't fail the next one. */
    private synchronized CompletableFuture<Boolean> discard(Set<PublicKeyHash> writers) {
        pointerBuffer.remove(writers);
        blockBuffer.gc(pointerBuffer.getRoots(), writers);
        return lastCommit.thenApply(x -> {
            takeBackgroundFailure(writers);
            return true;
        });
    }

    /**
     * Resolve a known CAS conflict by merging our champ with the one the server actually has,
     * then committing that. Split out so a caller that has already been told the CAS failed can
     * come straight here: re-sending the update the server just rejected only wastes a round trip.
     */
    private CompletableFuture<Boolean> mergeAndCommit(
            PublicKeyHash owner,
            Pair<BufferedPointers.WriterUpdate, Optional<CommittedWriterData>> u,
            Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> writers,
            Optional<TransactionId> tid,
            PointerCasException cas,
            Set<Cid> claimed) {
        MaybeMultihash actualExisting = cas.existing;
        if (actualExisting.equals(u.left.currentHash))
            return Futures.of(true);
        if (! actualExisting.isPresent()) // the writer has been removed, which leaves nothing to merge with
            return Futures.errored(cas);
        SigningPrivateKeyAndPublicHash signer = writers.get(u.left.writer);
        // The merge only writes cbor into the buffer, which doesn't need a real transaction
        TransactionId bufferTid = tid.orElseGet(() -> new TransactionId(Long.toString(System.currentTimeMillis())));
        return WriterData.getWriterData(owner, (Cid) u.left.prevHash.get(), Optional.empty(), blockBuffer)
                .thenCompose(original -> WriterData.getWriterData(owner, (Cid) u.left.currentHash.get(), Optional.empty(), blockBuffer)
                        .thenCompose(updated -> WriterData.getWriterData(owner, (Cid) actualExisting.get(), Optional.empty(), blockBuffer)
                                .thenCompose(remote -> ChampUtil.merge(owner, signer,
                                                MaybeMultihash.of(original.props.get().tree.get()),
                                                MaybeMultihash.of(updated.props.get().tree.get()),
                                                MaybeMultihash.of(remote.props.get().tree.get()),
                                                Optional.empty(), bufferTid, ChampWrapper.BIT_WIDTH,
                                                ChampWrapper.MAX_HASH_COLLISIONS_PER_LEVEL, y -> Futures.of(y.data),
                                                c -> (CborObject.CborMerkleLink) c, blockBuffer, hasher)
                                        .thenApply(p -> remote.props.get().withChamp(p.right)))))
                .thenCompose(newWD -> blockBuffer.put(owner, signer, newWD.serialize(), hasher, bufferTid)
                        .thenCompose(mergedRoot -> {
                            BufferedPointers.WriterUpdate merged = new BufferedPointers.WriterUpdate(u.left.writer,
                                    actualExisting, MaybeMultihash.of(mergedRoot), cas.sequence.map(s -> s + 1));
                            return commitWrites(owner, Collections.singletonList(new Pair<>(merged, Optional.empty())),
                                    writers, tid, false, claimed);
                        }));
    }

    @Override
    public synchronized CompletableFuture<Boolean> commit(PublicKeyHash owner, Supplier<Boolean> commitWatcher) {
        return commit(owner, commitWatcher, pointerBuffer.getWriters());
    }

    /** Commit only these writers' buffered updates. Other writers' may belong to updates still in progress, and must
     *  neither be committed half done nor be lost when this commit clears what it sent.
     */
    @Override
    public synchronized CompletableFuture<Boolean> commit(PublicKeyHash owner, Supplier<Boolean> commitWatcher, Set<PublicKeyHash> toCommit) {
        CompletableFuture<Boolean> res = lastCommit.thenCompose(x -> {
            Throwable earlier = takeBackgroundFailure(toCommit);
            return earlier != null ?
                    Futures.errored(earlier) :
                    commitNow(owner, commitWatcher, toCommit, false);
        });
        lastCommit = res.exceptionally(t -> true);
        return res;
    }

    private synchronized CompletableFuture<Boolean> commitNow(PublicKeyHash owner,
                                                              Supplier<Boolean> commitWatcher,
                                                              Set<PublicKeyHash> toCommit,
                                                              boolean inBackground) {
        return commitNow(owner, commitWatcher, toCommit, inBackground, Futures.of(true));
    }

    /** @param inBackground whether writes carry on while this is in flight, so blocks they've buffered and not yet
     *                     linked must survive it finishing
     *  @param sendAfter what must finish before this is sent. Its blocks are taken now, so later commits can't. */
    private synchronized CompletableFuture<Boolean> commitNow(PublicKeyHash owner,
                                                              Supplier<Boolean> commitWatcher,
                                                              Set<PublicKeyHash> toCommit,
                                                              boolean inBackground,
                                                              CompletableFuture<Boolean> sendAfter) {
        // updates sealed by a commit still to land are that commit's
        List<BufferedPointers.WriterUpdate> writerUpdates = pointerBuffer.getUnsealedUpdates(toCommit);
        if (writerUpdates.isEmpty())
            return Futures.of(true);
        // Condense pointers and do a mini GC to remove superfluous work
        List<Cid> roots = writerUpdates.stream()
                .flatMap(u -> u.currentHash.toOptional().stream())
                .map(c -> (Cid) c)
                .collect(Collectors.toList());
        if (roots.isEmpty())
            return Futures.of(true);
        blockBuffer.gc(pointerBuffer.getRoots(), toCommit);
        Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> writers = pointerBuffer.getSigners();
        List<BufferedPointers.WriterUpdate> sealed = pointerBuffer.seal(toCommit);
        List<Pair<BufferedPointers.WriterUpdate, Optional<CommittedWriterData>>> writes = blockBuffer.getAllWriterData(sealed);

        // One operation can write to more than one owner's space, e.g. uploading a large file to a directory shared
        // with us also writes the upload transaction to our own space. Each write must go to its own owner's server.
        LinkedHashMap<PublicKeyHash, List<Pair<BufferedPointers.WriterUpdate, Optional<CommittedWriterData>>>> byOwner =
                new LinkedHashMap<>();
        for (Pair<BufferedPointers.WriterUpdate, Optional<CommittedWriterData>> write : writes)
            byOwner.computeIfAbsent(pointerBuffer.getOwner(write.left.writer).orElse(owner), o -> new ArrayList<>())
                    .add(write);

        Set<Cid> claimed = new HashSet<>();
        List<OwnerCommit> sends = byOwner.entrySet().stream()
                .map(e -> commitOwner(e.getKey(), e.getValue(), writers, claimed))
                .collect(Collectors.toList());
        CompletableFuture<Boolean> res = new CompletableFuture<>();
        sendAfter.thenCompose(x -> {
                    Throwable earlier = backgroundFailure(toCommit);
                    if (earlier != null) // this builds on what failed
                        return Futures.<Boolean>errored(earlier);
                    return Futures.reduceAll(sends, true, (done, send) -> send.send().thenApply(b -> done && b), (a, b) -> a && b);
                })
                .thenApply(x -> {
                    finishCommit(sealed, toCommit, claimed, x, Optional.empty(), inBackground);
                    return commitWatcher.get();
                }).thenApply(res::complete)
                .exceptionally(t -> {
                    sends.forEach(OwnerCommit::abandon);
                    finishCommit(sealed, toCommit, claimed, false, Optional.of(t), inBackground);
                    res.completeExceptionally(t);
                    return true;
                });
        return res;
    }

    private synchronized void finishCommit(List<BufferedPointers.WriterUpdate> sealed,
                                           Set<PublicKeyHash> committed,
                                           Set<Cid> claimed,
                                           boolean landed,
                                           Optional<Throwable> failure,
                                           boolean inBackground) {
        pointerBuffer.removeCommitted(sealed);
        blockBuffer.commitFinished(claimed, landed, failure);
        // the next commit collects what this leaves, once nothing unlinked is in the buffer
        if (! inBackground)
            blockBuffer.gc(pointerBuffer.getRoots(), committed);
    }

    private static final class OwnerCommit {
        private final Supplier<CompletableFuture<Boolean>> send, after;
        private final Runnable close;
        private final AtomicBoolean done = new AtomicBoolean();

        OwnerCommit(Supplier<CompletableFuture<Boolean>> send, Supplier<CompletableFuture<Boolean>> after, Runnable close) {
            this.send = send;
            this.after = after;
            this.close = close;
        }

        CompletableFuture<Boolean> send() {
            return Futures.asyncExceptionally(send, t -> {
                        abandon();
                        return Futures.errored(t);
                    })
                    .thenCompose(ok -> {
                        done.set(true);
                        return after.get();
                    });
        }

        /** Closes the transaction of a commit that failed or was never sent. That ends what the local app's
         *  server would fail a retry with, should a block it acknowledged have failed to write. */
        void abandon() {
            if (done.compareAndSet(false, true))
                close.run();
        }
    }

    /** Takes this owner's blocks and starts building its commit, returning what sends it */
    private OwnerCommit commitOwner(PublicKeyHash owner,
                                    List<Pair<BufferedPointers.WriterUpdate, Optional<CommittedWriterData>>> writes,
                                    Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> writers,
                                    Set<Cid> claimed) {
        // Every commit's blocks are written before the pointer that names them, so they all need a
        // transaction to hold them across that window. The server opens one for the blocks travelling
        // inside the call, so the only thing we have to open one for here is the blocks we write ahead
        // of the call: the large raw ones going to S3. The commit closes it for us once its pointer
        // updates land, which is one round trip we don't have to spend.
        Optional<CompletableFuture<TransactionId>> writtenAheadUnder = blockBuffer.takeWriteAheadTransaction(owner);
        List<BufferedStorage.Claim> claims = claim(writes, claimed);
        boolean needsTransaction = claims.stream().anyMatch(BufferedStorage.Claim::hasLarge);
        Supplier<CompletableFuture<Optional<TransactionId>>> fresh = () -> needsTransaction ?
                blockBuffer.target().startTransaction(owner).thenApply(Optional::of) :
                Futures.of(Optional.<TransactionId>empty());
        CompletableFuture<Optional<TransactionId>> tid = writtenAheadUnder.isPresent() ?
                Futures.asyncExceptionally(() -> writtenAheadUnder.get().thenApply(Optional::of), t -> fresh.get()) :
                fresh.get();
        CompletableFuture<BulkCommit> built = tid.thenCompose(t -> buildCommit(owner, writes, writers, t, claims));
        Runnable close = () -> tid.thenAccept(t -> t.ifPresent(id -> blockBuffer.target().closeTransaction(owner, id)
                .exceptionally(e -> false)));
        return new OwnerCommit(() -> built.thenCompose(bulk -> send(owner, bulk, writes, writers, true, claimed)),
                () -> Futures.reduceAll(writes.stream(), true,
                        (a, u) -> u.right
                                .map(cwd -> synchronizer.updateWriterState(owner, u.left.writer, new Snapshot(u.left.writer, cwd)))
                                .orElse(Futures.of(true)),
                        (x, y) -> x && y),
                close);
    }

    /** Take the buffered blocks each write's new root reaches */
    private List<BufferedStorage.Claim> claim(List<Pair<BufferedPointers.WriterUpdate, Optional<CommittedWriterData>>> writes,
                                              Set<Cid> claimed) {
        List<Set<Cid>> byRoot = blockBuffer.partitionByRoot(writes.stream()
                .map(u -> u.left.currentHash)
                .collect(Collectors.toList()));
        return byRoot.stream()
                .map(blocks -> blockBuffer.claim(blocks, claimed))
                .collect(Collectors.toList());
    }

    /** Build a single bulk commit covering these writers' buffered blocks and pointer updates, and apply it.
     *
     * @param mergeOnCas whether to resolve a CAS conflict by merging, which is only possible for a single writer
     */
    private CompletableFuture<Boolean> commitWrites(PublicKeyHash owner,
                                                    List<Pair<BufferedPointers.WriterUpdate, Optional<CommittedWriterData>>> writes,
                                                    Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> writers,
                                                    Optional<TransactionId> tid,
                                                    boolean mergeOnCas,
                                                    Set<Cid> claimed) {
        List<BufferedStorage.Claim> claims = claim(writes, claimed);
        return buildCommit(owner, writes, writers, tid, claims)
                .thenCompose(bulk -> send(owner, bulk, writes, writers, mergeOnCas, claimed));
    }

    private CompletableFuture<Boolean> send(PublicKeyHash owner,
                                            BulkCommit bulk,
                                            List<Pair<BufferedPointers.WriterUpdate, Optional<CommittedWriterData>>> writes,
                                            Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> writers,
                                            boolean mergeOnCas,
                                            Set<Cid> claimed) {
        return Futures.asyncExceptionally(
                        () -> bulkCommitter.commit(owner, bulk, new CommitContext(writers, writes.stream()
                                .filter(u -> ! u.left.prevHash.isPresent())
                                .map(u -> u.left.writer)
                                .collect(Collectors.toSet()),
                                writes.stream().collect(Collectors.toMap(u -> u.left.writer, u -> u.left.currentHash)),
                                writes.stream().collect(Collectors.toMap(u -> u.left.writer, u -> u.left.currentSequence))))
                                .thenApply(hashes -> {
                                    // The pointer updates may not have gone through mutable at all, so tell
                                    // any cache of them what they now are rather than leaving it stale.
                                    mutable.recordApplied(owner, bulk.writers.stream()
                                            .flatMap(w -> w.pointer.stream())
                                            .collect(Collectors.toList()));
                                    pointerBuffer.recordCommitted(writes.stream()
                                            .map(u -> u.left)
                                            .collect(Collectors.toList()));
                                    return true;
                                }),
                        t -> {
                            Throwable cause = Exceptions.getRootCause(t);
                            if (! mergeOnCas || writes.size() > 1 || !(cause instanceof PointerCasException))
                                return Futures.errored(t);
                            // The server has just rejected exactly this update, so skip
                            // straight to merging rather than proposing it a second time.
                            return mergeAndCommit(owner, writes.get(0), writers, bulk.tid, (PointerCasException) cause, claimed);
                        });
    }

    private CompletableFuture<BulkCommit> buildCommit(PublicKeyHash owner,
                                                      List<Pair<BufferedPointers.WriterUpdate, Optional<CommittedWriterData>>> writes,
                                                      Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> writers,
                                                      Optional<TransactionId> tid,
                                                      List<BufferedStorage.Claim> claims) {
        return Futures.combineAllInOrder(IntStream.range(0, writes.size())
                        .mapToObj(i -> {
                            BufferedPointers.WriterUpdate u = writes.get(i).left;
                            SigningPrivateKeyAndPublicHash signer = writers.get(u.writer);
                            PointerUpdate update = new PointerUpdate(u.prevHash, u.currentHash, u.currentSequence);
                            return signer.secret.signMessage(update.serialize(), SigningDomain.POINTER)
                                    .thenApply(sig -> new SignedPointerUpdate(u.writer, sig))
                                    .thenCompose(pointer -> blockBuffer.buildWriterCommit(owner, u.writer,
                                            Optional.of(pointer), signer, tid, claims.get(i), toLocalApp));
                        })
                        .collect(Collectors.toList()))
                .thenApply(writerCommits -> new BulkCommit(tid, writerCommits));
    }

    @Override
    public String toString() {
        return "Blocks(" + blockBuffer.size() + "),Pointers(" + pointerBuffer.getUpdates().size()+")";
    }
}
