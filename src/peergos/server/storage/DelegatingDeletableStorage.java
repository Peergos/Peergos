package peergos.server.storage;

import peergos.shared.routing.IdentityKeys;
import peergos.server.corenode.JdbcIpnsAndSocial;
import peergos.server.space.UsageStore;
import peergos.server.storage.auth.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

public class DelegatingDeletableStorage implements DeletableContentAddressedStorage {

    private final DeletableContentAddressedStorage target;


    @Override

    public IdentityKeys identityKeys() {

        return target.identityKeys();

    }

    public DelegatingDeletableStorage(DeletableContentAddressedStorage target) {
        this.target = target;
    }

    @Override
    public Optional<BlockMetadataStore> getBlockMetadataStore() {
        return target.getBlockMetadataStore();
    }

    @Override
    public void setPki(CoreNode pki) {
        target.setPki(pki);
    }

    @Override
    public void setIdentityKeys(IdentityKeys keys) {
        target.setIdentityKeys(keys);
    }

    @Override
    public void partitionByUser(UsageStore usage,
                                JdbcIpnsAndSocial mutable,
                                PublicKeyHash pkiKey) {
        target.partitionByUser(usage, mutable, pkiKey);
    }

    @Override
    public Stream<Pair<PublicKeyHash, Cid>> getAllBlockHashes(PublicKeyHash owner, boolean useBlockstore) {
        return target.getAllBlockHashes(owner, useBlockstore);
    }

    @Override
    public Stream<Pair<PublicKeyHash, Cid>> getAllBlockHashes(boolean useBlockstore) {
        return target.getAllBlockHashes(useBlockstore);
    }

    @Override
    public void getAllBlockHashVersions(PublicKeyHash owner, Consumer<List<BlockVersion>> res) {
        target.getAllBlockHashVersions(owner, res);
    }

    @Override
    public List<Cid> getOpenTransactionBlocks(PublicKeyHash owner) {
        return target.getOpenTransactionBlocks(owner);
    }

    @Override
    public void addToTransaction(PublicKeyHash owner, List<Cid> blocks, TransactionId tid) {
        target.addToTransaction(owner, blocks, tid);
    }

    @Override
    public void clearOldTransactions(PublicKeyHash owner, long cutoffMillis) {
        target.clearOldTransactions(owner, cutoffMillis);
    }

    @Override
    public Set<Cid> startDeleting(String batch, Set<PublicKeyHash> owners, List<Cid> blocks) {
        return target.startDeleting(batch, owners, blocks);
    }

    @Override
    public void finishDeleting(String batch) {
        target.finishDeleting(batch);
    }

    @Override
    public void markCollecting(PublicKeyHash owner, String gc) {
        target.markCollecting(owner, gc);
    }

    @Override
    public void finishCollecting(PublicKeyHash owner, String gc) {
        target.finishCollecting(owner, gc);
    }

    @Override
    public boolean hasBlock(PublicKeyHash owner, Cid hash) {
        return target.hasBlock(owner, hash);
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
    public CompletableFuture<Optional<CborObject>> get(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, String auth, boolean persistBlock) {
        return target.get(peerIds, owner, hash, auth, persistBlock);
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, String auth, boolean persistBlock) {
        return target.getRaw(peerIds, owner, hash, auth, persistBlock);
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
        return target.getRaw(peerIds, owner, hash, bat, ourId, h, doAuth, persistBlock);
    }

    @Override
    public CompletableFuture<List<Cid>> mirror(String username, PublicKeyHash owner, PublicKeyHash writer, List<Multihash> peerIds, Optional<Cid> existing,
                                               Optional<Cid> updated, Optional<BatWithId> mirrorBat, Cid ourNodeId,
                                               NewBlocksProcessor newBlockProcessor, TransactionId tid, Hasher hasher) {
        return target.mirror(username, owner, writer, peerIds, existing, updated, mirrorBat, ourNodeId, newBlockProcessor, tid, hasher);
    }

    @Override
    public CompletableFuture<BlockStoreProperties> blockStoreProperties() {
        return target.blockStoreProperties();
    }

    @Override
    public CompletableFuture<String> linkHost(PublicKeyHash owner) {
        return target.linkHost(owner);
    }

    @Override
    public void clearBlockCache() {
        target.clearBlockCache();
    }

    @Override
    public ContentAddressedStorage directToOrigin() {
        return target.directToOrigin();
    }

    @Override
    public CompletableFuture<List<PresignedUrl>> authReads(PublicKeyHash owner, List<BlockMirrorCap> blocks) {
        return target.authReads(owner, blocks);
    }

    @Override
    public CompletableFuture<List<PresignedUrl>> authWrites(PublicKeyHash owner,
                                                            PublicKeyHash writer,
                                                            List<byte[]> signedHashes,
                                                            List<Integer> blockSizes,
                                                            List<List<BatId>> batIds,
                                                            boolean isRaw,
                                                            TransactionId tid) {
        return target.authWrites(owner, writer, signedHashes, blockSizes, batIds, isRaw, tid);
    }

    @Override
    public CompletableFuture<List<PresignedUrl>> authWrites(PublicKeyHash owner,
                                                            PublicKeyHash writer,
                                                            BlockWriteAuth auth,
                                                            boolean isRaw,
                                                            TransactionId tid) {
        return target.authWrites(owner, writer, auth, isRaw, tid);
    }

    @Override
    public CompletableFuture<List<Cid>> putBatch(PublicKeyHash owner,
                                                 SigningPrivateKeyAndPublicHash signer,
                                                 List<byte[]> blocks,
                                                 TransactionId tid,
                                                 Hasher hasher) {
        return target.putBatch(owner, signer, blocks, tid, hasher);
    }

    @Override
    public CompletableFuture<List<Cid>> putRawBatch(PublicKeyHash owner,
                                                    SigningPrivateKeyAndPublicHash signer,
                                                    List<byte[]> blocks,
                                                    TransactionId tid,
                                                    ProgressConsumer<Long> progress,
                                                    Hasher hasher) {
        return target.putRawBatch(owner, signer, blocks, tid, progress, hasher);
    }

    @Override
    public CompletableFuture<List<Cid>> putBatch(PublicKeyHash owner,
                                                 PublicKeyHash writer,
                                                 BlockWriteBatch batch,
                                                 boolean isRaw,
                                                 TransactionId tid) {
        return target.putBatch(owner, writer, batch, isRaw, tid);
    }

    @Override
    public CompletableFuture<List<Cid>> bulkCommit(PublicKeyHash owner, BulkCommit commit) {
        return target.bulkCommit(owner, commit);
    }

    @Override
    public CompletableFuture<Cid> id() {
        return target.id();
    }

    @Override
    public CompletableFuture<List<Cid>> ids() {
        return target.ids();
    }

    @Override
    public CompletableFuture<TransactionId> startTransaction(PublicKeyHash owner) {
        return target.startTransaction(owner);
    }

    @Override
    public CompletableFuture<Boolean> closeTransaction(PublicKeyHash owner, TransactionId tid) {
        return target.closeTransaction(owner, tid);
    }

    @Override
    public CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                            PublicKeyHash writer,
                                            List<byte[]> signedHashes,
                                            List<byte[]> blocks,
                                            TransactionId tid) {
        return target.put(owner, writer, signedHashes, blocks, tid);
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
        return target.get(owner, hash, bat);
    }

    @Override
    public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                               PublicKeyHash writer,
                                               List<byte[]> signedHashes,
                                               List<byte[]> blocks,
                                               TransactionId tid,
                                               ProgressConsumer<Long> progressCounter) {
        return target.putRaw(owner, writer, signedHashes, blocks, tid, progressCounter);
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
        return target.getRaw(owner, hash, bat);
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, Optional<BatWithId> bat, Cid ourId, Hasher h, boolean persistBlock) {
        return target.get(peerIds, owner, hash, bat, ourId, h, persistBlock);
    }

    @Override
    public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner, Cid root, List<ChunkMirrorCap> caps, Optional<Cid> committedRoot) {
        return target.getChampLookup(owner, root, caps, committedRoot);
    }

    @Override
    public CompletableFuture<EncryptedCapability> getSecretLink(SecretLink link) {
        return target.getSecretLink(link);
    }

    @Override
    public CompletableFuture<LinkCounts> getLinkCounts(String owner, LocalDateTime after, BatWithId mirrorBat) {
        return target.getLinkCounts(owner, after, mirrorBat);
    }

    @Override
    public CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash owner,
                                                                       List<Cid> hashes,
                                                                       List<BatWithId> bats,
                                                                       Hasher h,
                                                                       ProgressConsumer<Long> monitor,
                                                                       double spaceIncreaseFactor) {
        return target.downloadFragments(owner, hashes, bats, h, monitor, spaceIncreaseFactor);
    }

    @Override
    public CompletableFuture<Optional<Integer>> getSize(PublicKeyHash owner, Multihash block) {
        return target.getSize(owner, block);
    }

    @Override
    public CompletableFuture<IpnsEntry> getIpnsEntry(Multihash signer) {
        return target.getIpnsEntry(signer);
    }

    @Override
    public CompletableFuture<List<Cid>> getLinks(PublicKeyHash owner, Cid root, List<Multihash> peerids) {
        return target.getLinks(owner, root, peerids);
    }

    @Override
    public CompletableFuture<BlockMetadata> getBlockMetadata(PublicKeyHash owner, Cid block) {
        return target.getBlockMetadata(owner, block);
    }

    @Override
    public void awaitWriteCapacity() {
        target.awaitWriteCapacity();
    }

    @Override
    public CompletableFuture<Set<Cid>> getMissing(PublicKeyHash owner, Collection<Cid> blocks) {
        return target.getMissing(owner, blocks);
    }

    @Override
    public Optional<BlockCache> getBlockCache() {
        return target.getBlockCache();
    }
}
