package peergos.server.storage;

import peergos.server.storage.auth.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

public class TransactionalIpfs extends DelegatingDeletableStorage {

    private final DeletableContentAddressedStorage target;
    private final TransactionStore transactions;
    private final BlockRequestAuthoriser authoriser;
    private final Cid id;
    private final String linkHost;
    private final Hasher hasher;
    private CoreNode pki;

    public TransactionalIpfs(DeletableContentAddressedStorage target,
                             TransactionStore transactions,
                             BlockRequestAuthoriser authoriser,
                             Cid id,
                             String linkHost,
                             Hasher hasher) {
        super(target);
        this.target = target;
        this.transactions = transactions;
        this.authoriser = authoriser;
        this.id = id;
        this.linkHost = linkHost;
        this.hasher = hasher;
    }

    @Override
    public CompletableFuture<Cid> id() {
        return Futures.of(id);
    }

    @Override
    public CompletableFuture<String> linkHost(PublicKeyHash owner) {
        return Futures.of(linkHost);
    }

    @Override
    public void setPki(CoreNode pki) {
        this.pki = pki;
        target.setPki(pki);
    }

    @Override
    public ContentAddressedStorage directToOrigin() {
        return this;
    }

    @Override
    public CompletableFuture<TransactionId> startTransaction(PublicKeyHash owner) {
        return Futures.of(transactions.startTransaction(owner));
    }

    @Override
    public CompletableFuture<Boolean> closeTransaction(PublicKeyHash owner, TransactionId tid) {
        transactions.closeTransaction(owner, tid);
        return Futures.of(true);
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
        CompletableFuture<List<Multihash>> providers = hasBlock(owner, hash) ? Futures.of(List.of(id)) : pki.getStorageProviders(owner);
        return providers.thenCompose(ids -> get(ids, owner, hash, bat, id, hasher, true));
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(List<Multihash> peerIds,
                                                       PublicKeyHash owner,
                                                       Cid hash,
                                                       String auth,
                                                       boolean persistBlock) {
        return getRaw(peerIds, owner, hash, auth, persistBlock).thenApply(bopt -> bopt.map(CborObject::fromByteArray));
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(List<Multihash> peerIds,
                                                       PublicKeyHash owner,
                                                       Cid hash,
                                                       Optional<BatWithId> bat,
                                                       Cid ourId,
                                                       Hasher h,
                                                       boolean persistBlock) {
        if (bat.isEmpty())
            return getRaw(peerIds, owner, hash, bat, ourId, hasher, true, persistBlock)
                    .thenApply(opt -> opt.map(CborObject::fromByteArray));
        return Futures.asyncExceptionally(() -> bat.get().bat.generateAuth(hash, ourId, 300, S3Request.currentDatetime(), bat.get().id, h)
                        .thenApply(BlockAuth::encode)
                        .thenCompose(auth -> get(peerIds, owner, hash, auth, persistBlock)),
                t -> AuthedStorage.getWithAbsentMirrorBat(t, peerIds, owner, hash, bat, ourId, h, this)
        );
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner,
                                                      Cid hash,
                                                      Optional<BatWithId> bat) {
        return pki.getStorageProviders(owner).thenCompose(ids -> getRaw(ids, owner, hash, bat, id, hasher, true));
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds,
                                                      PublicKeyHash owner,
                                                      Cid hash,
                                                      Optional<BatWithId> bat,
                                                      Cid ourId,
                                                      Hasher h,
                                                      boolean doAuth,
                                                      boolean persistBlock) {
        return target.getRaw(peerIds, owner, hash, bat, ourId, h, doAuth, persistBlock).thenApply(bopt -> {
            if (bopt.isEmpty())
                return Optional.empty();
            byte[] block = bopt.get();
            if (doAuth) {
                String auth = bat.isEmpty() ? "" : bat.get().bat.generateAuth(hash, ourId, 300, S3Request.currentDatetime(), bat.get().id, h)
                        .thenApply(BlockAuth::encode).join();
                if (! authoriser.allowRead(hash, block, id().join(), auth).join()) {
                    throw new IllegalStateException("Unauthorised!");
                }
            }
            return bopt;
        });
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds,
                                                      PublicKeyHash owner,
                                                      Cid hash,
                                                      String auth,
                                                      boolean persistBlock) {
        return getRaw(peerIds, owner, hash, auth, true, persistBlock);
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds,
                                                      PublicKeyHash owner,
                                                      Cid hash,
                                                      String auth,
                                                      boolean doAuth,
                                                      boolean persistBlock) {
        if (hash.isIdentity())
            return Futures.of(Optional.of(hash.getHash()));
        return target.getRaw(peerIds, owner, hash, auth, persistBlock).thenApply(bopt -> {
            if (bopt.isEmpty())
                return Optional.empty();
            byte[] block = bopt.get();
            if (doAuth && ! authoriser.allowRead(hash, block, id().join(), auth).join())
                throw new IllegalStateException("Unauthorised!");
            return bopt;
        });
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds,
                                                      PublicKeyHash owner,
                                                      Cid hash,
                                                      Optional<BatWithId> bat,
                                                      Cid ourId,
                                                      Hasher h,
                                                      boolean persistBlock) {
        return getRaw(peerIds, owner, hash, bat, ourId, h, true, persistBlock);
    }

    @Override
    public boolean hasBlock(PublicKeyHash owner, Cid hash) {
        return target.hasBlock(owner, hash);
    }

    @Override
    public CompletableFuture<List<Cid>> getLinks(PublicKeyHash owner, Cid root, List<Multihash> peerids) {
        if (root.isRaw())
            return CompletableFuture.completedFuture(Collections.emptyList());
        return getRaw(Arrays.asList(id), owner, root, Optional.empty(), id, hasher, false, true)
                .thenApply(opt -> opt.map(CborObject::fromByteArray))
                .thenApply(opt -> opt
                        .map(cbor -> cbor.links().stream().map(c -> (Cid) c).collect(Collectors.toList()))
                        .orElse(Collections.emptyList())
                );
    }

    @Override
    public CompletableFuture<BlockMetadata> getBlockMetadata(PublicKeyHash owner, Cid block) {
        return getRaw(List.of(id), owner, block, Optional.empty(), id, hasher, false, true)
                .thenApply(data -> BlockMetadataStore.extractMetadata(block, data.get()));
    }

    @Override
    public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner,
                                                          Cid root,
                                                          List<ChunkMirrorCap> caps,
                                                          Optional<Cid> committedRoot) {
        if (! hasBlock(owner, root))
            return Futures.errored(new IllegalStateException("Champ root not present locally: " + root));
        return getChampLookup(owner, root, caps, committedRoot, hasher);
    }

    @Override
    public CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                            PublicKeyHash writer,
                                            List<byte[]> signedHashes,
                                            List<byte[]> blocks,
                                            TransactionId tid) {
        return addToTransaction(owner, blocks, false, tid)
                .thenCompose(x -> target.put(owner, writer, signedHashes, blocks, tid));
    }

    @Override
    public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                               PublicKeyHash writer,
                                               List<byte[]> signedHashes,
                                               List<byte[]> blocks,
                                               TransactionId tid,
                                               ProgressConsumer<Long> progressConsumer) {
        return addToTransaction(owner, blocks, true, tid)
                .thenCompose(x -> target.putRaw(owner, writer, signedHashes, blocks, tid, progressConsumer));
    }

    /** Name each block so the transaction holds it until the write that references it is committed.
     *
     *  This used to read the hash out of the last 32 bytes of the block's signature, which a bulk
     *  commit doesn't have: there the pointer update signs a root that names every block instead.
     */
    private CompletableFuture<Boolean> addToTransaction(PublicKeyHash owner,
                                                       List<byte[]> blocks,
                                                       boolean isRaw,
                                                       TransactionId tid) {
        return Futures.combineAllInOrder(blocks.stream()
                        .map(b -> hasher.hash(b, isRaw))
                        .collect(Collectors.toList()))
                .thenApply(cids -> {
                    cids.forEach(cid -> transactions.addBlock(cid, tid, owner));
                    return true;
                });
    }

    @Override
    public Stream<Pair<PublicKeyHash, Cid>> getAllBlockHashes(PublicKeyHash owner, boolean useBlockstore) {
        return target.getAllBlockHashes(owner, useBlockstore);
    }

    @Override
    public void getAllBlockHashVersions(PublicKeyHash owner, Consumer<List<BlockVersion>> res) {
        target.getAllBlockHashVersions(owner, res);
    }

    @Override
    public void delete(PublicKeyHash owner, Cid hash) {
        target.delete(owner, hash);
    }

    @Override
    public void bulkDelete(PublicKeyHash owner, List<BlockVersion> blocks) {
        target.bulkDelete(owner, blocks);
    }

    @Override
    public List<Cid> getOpenTransactionBlocks(PublicKeyHash owner) {
        return transactions.getOpenTransactionBlocks(owner);
    }

    @Override
    public void addToTransaction(PublicKeyHash owner, List<Cid> blocks, TransactionId tid) {
        transactions.addBlocks(new ArrayList<>(blocks), tid, owner);
    }

    @Override
    public void clearOldTransactions(PublicKeyHash owner, long cutoffMillis) {
        transactions.clearOldTransactions(owner, cutoffMillis);
    }

    @Override
    public Set<Cid> startDeleting(String batch, Set<PublicKeyHash> owners, List<Cid> blocks) {
        return transactions.startDeleting(batch, owners, blocks);
    }

    @Override
    public void finishDeleting(String batch) {
        transactions.finishDeleting(batch);
    }

    @Override
    public void markCollecting(PublicKeyHash owner, String gc) {
        transactions.markCollecting(owner, gc);
    }

    @Override
    public void finishCollecting(PublicKeyHash owner, String gc) {
        transactions.finishCollecting(owner, gc);
    }
}
