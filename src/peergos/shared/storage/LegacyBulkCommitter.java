package peergos.shared.storage;

import peergos.shared.crypto.asymmetric.SigningDomain;

import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.mutable.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

/** Applies a {@link BulkCommit} over the pre-bulk endpoints: batched block/put/bulk posts per writer,
 *  then one setPointers. This is the fallback for a server that doesn't support bulk/commit, so it
 *  keeps the batching, per-block signatures and upload concurrency limit that path has always had.
 */
public class LegacyBulkCommitter implements BulkCommitter {

    private static final int MAX_CONCURRENT_BATCH_UPLOADS = 4;
    private static final int MAX_CBOR_BATCH_SIZE = 1024 * 1024;
    private static final int MAX_CBOR_BLOCKS_PER_BATCH = 1000;

    private final ContentAddressedStorage target;
    private final MutablePointers mutable;
    private final Hasher hasher;

    public LegacyBulkCommitter(ContentAddressedStorage target, MutablePointers mutable, Hasher hasher) {
        this.target = target;
        this.mutable = mutable;
        this.hasher = hasher;
    }

    @Override
    public CompletableFuture<List<Cid>> commit(PublicKeyHash owner, BulkCommit commit, CommitContext context) {
        // same contract as the bulk endpoint: a commit carrying pointer updates is the last call
        // under its transaction, so it closes it rather than making the sender do a round trip for it
        if (commit.tid.isPresent() && ! commit.hasPointerUpdate())
            return applyWithin(owner, commit, context, commit.tid.get());
        return (commit.tid.isPresent() ? Futures.of(commit.tid.get()) : target.startTransaction(owner))
                .thenCompose(tid -> Futures.asyncExceptionally(() -> applyWithin(owner, commit, context, tid),
                                t -> closeAfterFailure(owner, tid, t))
                        .thenCompose(res -> target.closeTransaction(owner, tid).thenApply(x -> res)));
    }

    private CompletableFuture<List<Cid>> closeAfterFailure(PublicKeyHash owner, TransactionId tid, Throwable failure) {
        CompletableFuture<List<Cid>> res = new CompletableFuture<>();
        target.closeTransaction(owner, tid).whenComplete((x, e) -> res.completeExceptionally(failure));
        return res;
    }

    private CompletableFuture<List<Cid>> applyWithin(PublicKeyHash owner,
                                                     BulkCommit commit,
                                                     CommitContext context,
                                                     TransactionId tid) {
        List<Cid> written = new ArrayList<>();
        if (! context.newWriters.isEmpty())
            // A brand new writer's blocks are rejected until its parent's pointer update has registered
            // it, so each writer's blocks and pointer must land before the next writer's blocks.
            return Futures.reduceAll(commit.writers, true,
                            (done, w) -> writeBlocks(owner, w, context.signers.get(w.writer), tid)
                                    .thenApply(hashes -> {
                                        written.addAll(hashes);
                                        return done;
                                    })
                                    .thenCompose(x -> w.pointer.map(p -> setPointers(owner, Collections.singletonList(p)))
                                            .orElse(Futures.of(true))),
                            (x, y) -> x && y)
                    .thenApply(x -> written);
        return Futures.reduceAll(commit.writers, true,
                        (done, w) -> writeBlocks(owner, w, context.signers.get(w.writer), tid)
                                .thenApply(hashes -> {
                                    written.addAll(hashes);
                                    return done;
                                }),
                        (x, y) -> x && y)
                .thenCompose(x -> {
                    List<SignedPointerUpdate> pointers = commit.writers.stream()
                            .flatMap(w -> w.pointer.stream())
                            .collect(Collectors.toList());
                    if (pointers.isEmpty())
                        return Futures.of(written);
                    return setPointers(owner, pointers).thenApply(b -> written);
                });
    }

    /** The server answers false, and sets none of them, if one moved after it checked them */
    private CompletableFuture<Boolean> setPointers(PublicKeyHash owner, List<SignedPointerUpdate> pointers) {
        return mutable.setPointers(owner, pointers).thenApply(set -> {
            if (! set)
                throw new IllegalStateException("Pointers changed since this commit was checked");
            return true;
        });
    }

    private CompletableFuture<List<Cid>> writeBlocks(PublicKeyHash owner,
                                                     WriterCommit w,
                                                     SigningPrivateKeyAndPublicHash signer,
                                                     TransactionId tid) {
        if (w.blockCount() == 0)
            return Futures.of(Collections.emptyList());
        List<List<byte[]>> cborBatches = groupBySize(w.cborBlocks);
        List<List<byte[]>> rawBatches = ArrayOps.group(w.rawBlocks, ContentAddressedStorage.MAX_BLOCK_AUTHS);

        AsyncSemaphore semaphore = new AsyncSemaphore(MAX_CONCURRENT_BATCH_UPLOADS);
        List<CompletableFuture<List<Cid>>> futures = Stream.concat(
                        cborBatches.stream().map(b -> new Pair<>(false, b)),
                        rawBatches.stream().map(b -> new Pair<>(true, b)))
                .filter(p -> ! p.right.isEmpty())
                .map(p -> {
                    CompletableFuture<List<Cid>> work = semaphore.acquire()
                            .thenCompose(v -> sign(signer, p.right)
                                    .thenCompose(sigs -> p.left ?
                                            target.putRaw(owner, w.writer, sigs, p.right, tid, x -> {}) :
                                            target.put(owner, w.writer, sigs, p.right, tid)));
                    work.exceptionally(t -> {
                        semaphore.release();
                        return null;
                    });
                    return work.thenApply(r -> {
                        semaphore.release();
                        return r;
                    });
                })
                .collect(Collectors.toList());
        return Futures.combineAllInOrder(futures)
                .thenApply(groups -> groups.stream().flatMap(List::stream).collect(Collectors.toList()));
    }

    private CompletableFuture<List<byte[]>> sign(SigningPrivateKeyAndPublicHash signer, List<byte[]> blocks) {
        return Futures.combineAllInOrder(blocks.stream()
                .map(b -> hasher.sha256(b).thenCompose(h -> signer.secret.signMessage(h, SigningDomain.BLOCK)))
                .collect(Collectors.toList()));
    }

    private static List<List<byte[]>> groupBySize(List<byte[]> blocks) {
        List<List<byte[]>> batches = new ArrayList<>();
        int size = 0;
        for (byte[] block : blocks) {
            if (batches.isEmpty() ||
                    size + block.length > MAX_CBOR_BATCH_SIZE ||
                    batches.get(batches.size() - 1).size() >= MAX_CBOR_BLOCKS_PER_BATCH) {
                batches.add(new ArrayList<>());
                size = 0;
            }
            batches.get(batches.size() - 1).add(block);
            size += block.length;
        }
        return batches;
    }
}
