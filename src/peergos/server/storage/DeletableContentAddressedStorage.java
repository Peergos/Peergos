package peergos.server.storage;

import peergos.shared.routing.IdentityKeys;
import peergos.server.corenode.JdbcIpnsAndSocial;
import peergos.server.space.UsageStore;
import peergos.server.storage.auth.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.io.ipfs.api.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.stream.*;

/** This interface is only used locally on a server and never exposed.
 *  These methods allow garbage collection and local mirroring to be implemented.
 *
 */
public interface DeletableContentAddressedStorage extends ContentAddressedStorage {

    ExecutorService usagePool = Threads.newPool(4, "Usage-updater");
    // Blocks without recorded metadata looked up at once, per calculation, so that sizing a user's commit doesn't
    // queue behind a large background recalculation
    int USAGE_PARALLELISM = 16;

    Stream<Pair<PublicKeyHash, Cid>> getAllBlockHashes(PublicKeyHash owner, boolean useBlockstore);

    Stream<Pair<PublicKeyHash, Cid>> getAllBlockHashes(boolean useBlockstore);

    void getAllBlockHashVersions(PublicKeyHash owner, Consumer<List<BlockVersion>> res);

    default void getAllRawBlockVersions(PublicKeyHash owner, Consumer<List<BlockVersion>> res) {
        getAllBlockHashVersions(owner, all -> res.accept(all.stream().filter(v -> v.cid.isRaw()).collect(Collectors.toList())));
    }

    List<Cid> getOpenTransactionBlocks(PublicKeyHash owner);

    void addToTransaction(PublicKeyHash owner, List<Cid> blocks, TransactionId tid);

    void clearOldTransactions(PublicKeyHash owner, long cutoffMillis);

    /** @see TransactionStore#startDeleting */
    Set<Cid> startDeleting(String batch, Set<PublicKeyHash> owners, List<Cid> blocks);

    void finishDeleting(String batch);

    /** @see TransactionStore#markCollecting */
    void markCollecting(PublicKeyHash owner, String gc);

    void finishCollecting(PublicKeyHash owner, String gc);

    boolean hasBlock(PublicKeyHash owner, Cid hash);

    void delete(PublicKeyHash owner, Cid block);

    default void delete(PublicKeyHash owner, BlockVersion blockVersion) {
        delete(owner, blockVersion.cid);
    }

    default Optional<BlockMetadataStore> getBlockMetadataStore() {
        return Optional.empty();
    }

    default void bulkDelete(PublicKeyHash owner, List<BlockVersion> blockVersions) {
        for (BlockVersion version : blockVersions) {
            delete(owner, version);
        }
    }

    void setPki(CoreNode pki);

    /** Set once the routing log, which starts after storage, can say which identities have rotated. */
    void setIdentityKeys(IdentityKeys keys);

    void partitionByUser(UsageStore usage,
                         JdbcIpnsAndSocial mutable,
                         PublicKeyHash pkiKey);

    /**
     * @param peerIds
     * @param hash
     * @param persistBlock
     * @return The data with the requested hash, deserialized into cbor, or Optional.empty() if no object can be found
     */
    CompletableFuture<Optional<CborObject>> get(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, String auth, boolean persistBlock);

    default CompletableFuture<Optional<CborObject>> get(List<Multihash> peerIds,
                                                        PublicKeyHash owner,
                                                        Cid hash,
                                                        Optional<BatWithId> bat,
                                                        Cid ourId,
                                                        Hasher h,
                                                        boolean persistBlock) {
        if (bat.isEmpty())
            return get(peerIds, owner, hash, "", persistBlock);
        return bat.get().bat.generateAuth(hash, ourId, 300, S3Request.currentDatetime(), bat.get().id, h)
                .thenApply(BlockAuth::encode)
                .thenCompose(auth -> get(peerIds, owner, hash, auth, persistBlock));
    }

    /**
     * Get a block of data that is not in ipld cbor format, just raw bytes
     *
     * @param peerIds
     * @param hash
     * @param persistBlock
     * @return
     */
    CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds,
                                               PublicKeyHash owner,
                                               Cid hash,
                                               String auth,
                                               boolean persistBlock);

    default CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds,
                                                       PublicKeyHash owner,
                                                       Cid hash,
                                                       String auth,
                                                       boolean doAuth,
                                                       boolean persistBlock) {
        return getRaw(peerIds, owner, hash, auth, persistBlock);
    }

    default CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds,
                                                       PublicKeyHash owner,
                                                       Cid hash,
                                                       Optional<BatWithId> bat,
                                                       Cid ourId,
                                                       Hasher h,
                                                       boolean persistBlock) {
        return getRaw(peerIds, owner, hash, bat, ourId, h, true, persistBlock);
    }

    default String generateAuth(Cid hash, Optional<BatWithId> bat, Cid ourId, Hasher h) {
        return bat.isEmpty() ? "" : bat.get().bat.generateAuth(hash, ourId, 300, S3Request.currentDatetime(), bat.get().id, h)
                .thenApply(BlockAuth::encode).join();
    }

    CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds,
                                               PublicKeyHash owner,
                                               Cid hash,
                                               Optional<BatWithId> bat,
                                               Cid ourId,
                                               Hasher h,
                                               boolean doAuth,
                                               boolean persistBlock);

    default CompletableFuture<List<Cid>> mirror(String username,
                                                PublicKeyHash owner,
                                               PublicKeyHash writer,
                                               List<Multihash> peerIds,
                                               Optional<Cid> existing,
                                               Optional<Cid> updated,
                                               Optional<BatWithId> mirrorBat,
                                               Cid ourNodeId,
                                               NewBlocksProcessor newBlockProcessor,
                                               TransactionId tid,
                                               Hasher hasher) {
        return mirror(username, owner, writer, peerIds, existing, updated, mirrorBat, ourNodeId, newBlockProcessor, tid, hasher, this);
    }

    /**
     * Ensure that local copies of all blocks in merkle tree referenced are present locally
     *
     * @param owner
     * @param peerIds
     * @param existing
     * @param updated
     * @return
     */
    static CompletableFuture<List<Cid>> mirror(String username,
                                               PublicKeyHash owner,
                                               PublicKeyHash writer,
                                               List<Multihash> peerIds,
                                               Optional<Cid> existing,
                                               Optional<Cid> updated,
                                               Optional<BatWithId> mirrorBat,
                                               Cid ourNodeId,
                                               NewBlocksProcessor newBlockProcessor,
                                               TransactionId tid,
                                               Hasher hasher,
                                               DeletableContentAddressedStorage storage) {
        if (updated.isEmpty())
            return Futures.of(Collections.emptyList());
        Cid newRoot = updated.get();
        if (existing.equals(updated))
            return Futures.of(Collections.singletonList(newRoot));
        boolean isRaw = newRoot.isRaw();

        storage.addToTransaction(owner, List.of(newRoot), tid);
        Optional<byte[]> newVal = RetryStorage.runWithRetry(3, () -> storage.getRaw(peerIds, owner, newRoot, mirrorBat, ourNodeId, hasher, false, true)).join();
        if (newVal.isEmpty())
            throw new IllegalStateException("Couldn't retrieve block: " + newRoot);
        newBlockProcessor.process(writer, List.of(newRoot), newVal.get().length);
        if (isRaw)
            return Futures.of(Collections.singletonList(newRoot));

        CborObject newBlock = CborObject.fromByteArray(newVal.get());
        List<Cid> newLinks = newBlock.links().stream()
                .filter(h -> !h.isIdentity())
                .map(m -> (Cid) m)
                .collect(Collectors.toList());
        List<Cid> existingLinks = existing.map(h -> storage.getLinks(owner, h, Arrays.asList(ourNodeId)).join()
                        .stream()
                        .filter(c -> ! c.isIdentity())
                        .collect(Collectors.toList()))
                .orElse(Collections.emptyList());

        return storage.bulkMirror(owner, writer, peerIds, existingLinks, newLinks, mirrorBat, ourNodeId,
                (peers, o, cs, b) -> storage.bulkGetLinks(peerIds, owner, ourNodeId, cs, mirrorBat, hasher),
                newBlockProcessor, tid, hasher);
    }

    default CompletableFuture<List<Cid>> bulkMirror(PublicKeyHash owner,
                                                    PublicKeyHash writer,
                                                    List<Multihash> peerIds,
                                                    List<Cid> existing,
                                                    List<Cid> updated,
                                                    Optional<BatWithId> mirrorBat,
                                                    Cid ourNodeId,
                                                    P2pBlockGet retriever,
                                                    NewBlocksProcessor newBlockProcessor,
                                                    TransactionId tid,
                                                    Hasher hasher) {
        if (updated.isEmpty())
            return Futures.of(updated);
        Set<Cid> common = new HashSet<>(existing);
        common.retainAll(updated);

        List<Cid> removed = existing.stream()
                .filter(x -> ! common.contains(x))
                .filter(c -> ! c.isIdentity())
                .collect(Collectors.toList());
        List<Cid> added = updated.stream()
                .filter(x -> ! common.contains(x))
                .filter(c -> ! c.isIdentity())
                .collect(Collectors.toList());

        addToTransaction(owner, added, tid);
        List<BlockMetadata> addedLinks = retriever.bulkGet(peerIds, owner, added, mirrorBat);
        newBlockProcessor.process(writer, added, addedLinks.stream().mapToInt(p -> p.size).sum());
        if (removed.isEmpty()) {
            List<Cid> allCbor = addedLinks.stream()
                    .map(p -> p.links)
                    .flatMap(Collection::stream)
                    .filter(c -> !c.isIdentity() && !c.isRaw())
                    .collect(Collectors.toList());
            for (int i=0; i < allCbor.size();) {
                int end = Math.min(allCbor.size(), i + 100);
                bulkMirror(owner, writer, peerIds, Collections.emptyList(), allCbor.subList(i, end), mirrorBat, ourNodeId, retriever, newBlockProcessor, tid, hasher);
                i = end;
            }
            List<Cid> allRaw = addedLinks.stream()
                    .map(p -> p.links)
                    .flatMap(Collection::stream)
                    .filter(c -> !c.isIdentity() && c.isRaw())
                    .collect(Collectors.toList());
            for (int i=0; i < allRaw.size();i++) {
                bulkMirror(owner, writer, peerIds, Collections.emptyList(), allRaw.subList(i, i+1), mirrorBat, ourNodeId, retriever, newBlockProcessor, tid, hasher);
            }
        } else {
            for (int i = 0; i < added.size(); i++) {
                List<Cid> newLinks = addedLinks.get(i).links;
                List<Cid> existingLinks = i >= removed.size() ?
                        Collections.emptyList() :
                        getLinks(owner, removed.get(i), Arrays.asList(ourNodeId)).join().stream()
                                .filter(c -> !c.isIdentity())
                                .collect(Collectors.toList());
                bulkMirror(owner, writer, peerIds, existingLinks, newLinks, mirrorBat, ourNodeId, retriever, newBlockProcessor, tid, hasher);
            }
        }
        return Futures.of(updated);
    }

    default List<BlockMetadata> bulkGetLinks(List<Multihash> peerIds,
                                             PublicKeyHash owner,
                                             Cid ourId,
                                             List<Cid> blocks,
                                             Optional<BatWithId> mirrorBat,
                                             Hasher h) {
        return blocks.stream()
                .map(c -> BlockMetadataStore.extractMetadata(c, getRaw(peerIds, owner, c, mirrorBat, ourId, h, true).join().get()))
                .collect(Collectors.toList());
    }

    /**
     * Get all the merkle-links referenced directly from this object
     * @param root The hash of the object whose links we want
     * @return A list of the multihashes referenced with ipld links in this object
     */
    CompletableFuture<List<Cid>> getLinks(PublicKeyHash owner, Cid root, List<Multihash> peerids);

    default long getRecursiveBlockSizeSync(PublicKeyHash owner, Cid root, List<Multihash> peerids) {
        return root.isIdentity() ? 0 : sizeDifference(owner, new SizeStep(null, root), peerids);
    }

    /** The metadata recorded for these blocks, looked up together. A block missing from this may still be stored. */
    default Map<Cid, BlockMetadata> getRecordedMetadata(PublicKeyHash owner, List<Cid> blocks) {
        return getBlockMetadataStore().map(m -> m.getAll(owner, blocks)).orElse(Collections.emptyMap());
    }

    /** A block replaced by another, or with one of them null, a block whose whole tree is added or removed */
    record SizeStep(Cid before, Cid after) {
        boolean isReplacement() {
            return before != null && after != null;
        }
    }

    private long sizeDifference(PublicKeyHash owner, SizeStep root, List<Multihash> peerids) {
        long total = 0;
        // last in first out, so a wide tree is never all queued at once
        Deque<SizeStep> pending = new ArrayDeque<>();
        pending.push(root);
        while (! pending.isEmpty()) {
            List<SizeStep> batch = new ArrayList<>();
            Set<Cid> blocks = new LinkedHashSet<>();
            while (! pending.isEmpty() && blocks.size() + 2 <= BlockMetadataStore.MAX_LOOKUP) {
                SizeStep step = pending.pop();
                batch.add(step);
                if (step.before != null)
                    blocks.add(step.before);
                if (step.after != null)
                    blocks.add(step.after);
            }
            Map<Cid, BlockMetadata> metadata = new HashMap<>(getRecordedMetadata(owner, new ArrayList<>(blocks)));
            addUnrecorded(owner, batch, metadata, peerids);

            for (SizeStep step : batch) {
                BlockMetadata before = step.before == null ? null : metadata.get(step.before);
                BlockMetadata after = step.after == null ? null : metadata.get(step.after);
                total += (after == null ? 0 : after.size) - (before == null ? 0 : before.size);
                List<Cid> removed = linksNotIn(before, after);
                List<Cid> added = linksNotIn(after, before);
                for (int i = 0; i < Math.max(removed.size(), added.size()); i++)
                    pending.push(new SizeStep(i < removed.size() ? removed.get(i) : null, i < added.size() ? added.get(i) : null));
            }
        }
        return total;
    }

    private static List<Cid> linksNotIn(BlockMetadata block, BlockMetadata other) {
        if (block == null)
            return Collections.emptyList();
        Set<Cid> exclude = other == null ? Collections.emptySet() : new HashSet<>(other.links);
        return block.links.stream()
                .filter(c -> ! c.isIdentity() && ! exclude.contains(c))
                .collect(Collectors.toList());
    }

    private void addUnrecorded(PublicKeyHash owner, List<SizeStep> batch, Map<Cid, BlockMetadata> metadata, List<Multihash> peerids) {
        Map<Cid, Supplier<BlockMetadata>> lookups = new LinkedHashMap<>();
        for (SizeStep step : batch)
            for (Cid block : Arrays.asList(step.before, step.after)) {
                if (block == null || metadata.containsKey(block))
                    continue;
                if (step.isReplacement())
                    lookups.put(block, () -> getBlockMetadata(owner, block).join());
                else // a store can count an absent block in a whole tree as empty
                    lookups.putIfAbsent(block, () -> new BlockMetadata(getSize(owner, block).join().orElse(0),
                            getLinks(owner, block, peerids).join(), Collections.emptyList()));
            }
        if (lookups.isEmpty())
            return;
        ExecutorService pool = new Threads.LimitedExecutor(usagePool, USAGE_PARALLELISM);
        Map<Cid, BlockMetadata> found = new ConcurrentHashMap<>();
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        AtomicInteger remaining = new AtomicInteger(lookups.size());
        for (Map.Entry<Cid, Supplier<BlockMetadata>> lookup : lookups.entrySet()) {
            try {
                pool.execute(() -> {
                    try {
                        found.put(lookup.getKey(), lookup.getValue().get());
                        if (remaining.decrementAndGet() == 0)
                            done.complete(true);
                    } catch (Throwable t) {
                        // the first to fail drops the rest, rather than leaving them to compete with the next attempt
                        done.completeExceptionally(t);
                        pool.shutdownNow();
                    }
                });
            } catch (RejectedExecutionException alreadyFailed) {
                break;
            }
        }
        done.join();
        metadata.putAll(found);
    }

    default CompletableFuture<Long> getRecursiveBlockSize(PublicKeyHash owner, Cid block, List<Multihash> peerids) {
        return Futures.runAsync(() -> CompletableFuture.completedFuture(getRecursiveBlockSizeSync(owner, block, peerids)), usagePool);
    }

    /** The size of a writer's whole tree. A key block named by its hash is written, and linked, by the parent
     *  that created the writer, so it is charged there and not again through the writer's own WriterData.
     */
    default CompletableFuture<Long> getWriterTreeSize(PublicKeyHash owner, PublicKeyHash writer, Cid root, List<Multihash> peerids) {
        return getRecursiveBlockSize(owner, root, peerids)
                .thenCompose(total -> writer.isIdentity() ?
                        Futures.of(total) :
                        getBlockMetadata(owner, root).thenCompose(meta -> meta.links.contains(writer.target) ?
                                getSize(owner, writer.target).thenApply(key -> total - key.orElse(0)) :
                                Futures.of(total)));
    }

    default CompletableFuture<Long> getChangeInWriterSize(PublicKeyHash owner, PublicKeyHash writer, Optional<Cid> original, Cid updated) {
        if (! original.isPresent())
            return getWriterTreeSize(owner, writer, updated, Arrays.asList(id().join()));
        return getChangeInContainedSize(owner, original.get(), updated);
    }

    default CompletableFuture<Long> getChangeInContainedSize(PublicKeyHash owner, Optional<Cid> original, Cid updated) {
        if (! original.isPresent())
            return getRecursiveBlockSize(owner, updated, Arrays.asList(id().join()));
        return getChangeInContainedSize(owner, original.get(), updated);
    }

    CompletableFuture<BlockMetadata> getBlockMetadata(PublicKeyHash owner, Cid block);

    /** Wait, briefly, until this store can take another bulk commit's blocks, or throw a RateLimitException */
    default void awaitWriteCapacity() {}

    /** The blocks of these that are not stored here */
    default CompletableFuture<Set<Cid>> getMissing(PublicKeyHash owner, Collection<Cid> blocks) {
        return Futures.combineAllInOrder(blocks.stream()
                        .map(c -> getSize(owner, c).thenApply(size -> size.isPresent() ? Optional.<Cid>empty() : Optional.of(c)))
                        .collect(Collectors.toList()))
                .thenApply(res -> res.stream().flatMap(Optional::stream).collect(Collectors.toSet()));
    }

    default CompletableFuture<Long> getChangeInContainedSize(PublicKeyHash owner, Cid original, Cid updated) {
        return Futures.runAsync(() -> Futures.of(sizeDifference(owner, new SizeStep(original, updated), Arrays.asList(id().join()))), usagePool);
    }

    class HTTP extends ContentAddressedStorage.HTTP implements DeletableContentAddressedStorage {

        private final HttpPoster poster;

        public HTTP(HttpPoster poster, boolean isPeergosServer, Hasher hasher) {
            super(poster, isPeergosServer, hasher);
            this.poster = poster;
        }

        @Override
        public Stream<Pair<PublicKeyHash, Cid>> getAllBlockHashes(PublicKeyHash owner, boolean useBlockstore) {
            String jsonStream = new String(poster.postUnzip(apiPrefix + REFS_LOCAL +
                    "?use-block-store=" + useBlockstore + "&owner=" + owner, new byte[0], -1).join());
            return JSONParser.parseStream(jsonStream).stream()
                    .map(m -> (String) (((Map) m).get("Ref")))
                    .map(Cid::decode).map(c -> new Pair<>(owner, c));
        }

        @Override
        public Stream<Pair<PublicKeyHash, Cid>> getAllBlockHashes(boolean useBlockstore) {
            String jsonStream = new String(poster.postUnzip(apiPrefix + REFS_LOCAL +
                    "?use-block-store=" + useBlockstore, new byte[0], -1).join());
            return JSONParser.parseStream(jsonStream).stream()
                    .map(m -> new Pair<>(
                            PublicKeyHash.fromString((String) (((Map) m).get("Owner"))),
                            Cid.decode((String) (((Map) m).get("Ref")))));
        }

        @Override
        public void getAllBlockHashVersions(PublicKeyHash owner, Consumer<List<BlockVersion>> res) {
            res.accept(getAllBlockHashes(owner, false)
                    .map(p -> new BlockVersion(p.right, null, true))
                    .collect(Collectors.toList()));
        }

        @Override
        public void delete(PublicKeyHash owner, Cid hash) {
            poster.get(apiPrefix + BLOCK_RM + "?arg=" + hash.toString() + "&owner=" + owner).join();
        }

        @Override
        public void bulkDelete(PublicKeyHash owner, List<BlockVersion> blocks) {
            Map<String, Object> json = new HashMap<>();
            json.put("cids", blocks.stream()
                    .map(v -> v.cid.toString())
                    .collect(Collectors.toList()));
            json.put("owner", owner.toString());
            poster.postUnzip(apiPrefix + BLOCK_RM_BULK, JSONParser.toString(json).getBytes(), -1);
        }

        @Override
        public CompletableFuture<BlockMetadata> getBlockMetadata(PublicKeyHash owner, Cid block) {
            throw new IllegalStateException("Unimplemented!");
        }

        @Override
        public CompletableFuture<List<Cid>> getLinks(PublicKeyHash owner, Cid root, List<Multihash> peerids) {
            throw new IllegalStateException("Unimplemented!");
        }

        @Override
        public boolean hasBlock(PublicKeyHash owner, Cid hash) {
            return poster.get(apiPrefix + BLOCK_PRESENT + "?arg=" + hash.toString() +
                            "&owner=" + owner)
                    .thenApply(raw -> new String(raw).equals("true")).join();
        }

        @Override
        public List<Cid> getOpenTransactionBlocks(PublicKeyHash owner) {
            throw new IllegalStateException("Unimplemented!");
        }

        @Override
        public void addToTransaction(PublicKeyHash owner, List<Cid> blocks, TransactionId tid) {
            throw new IllegalStateException("Unimplemented!");
        }

        @Override
        public void clearOldTransactions(PublicKeyHash owner, long cutoffMillis) {
            throw new IllegalStateException("Unimplemented!");
        }

        @Override
        public Set<Cid> startDeleting(String batch, Set<PublicKeyHash> owners, List<Cid> blocks) {
            throw new IllegalStateException("Unimplemented!");
        }

        @Override
        public void finishDeleting(String batch) {
            throw new IllegalStateException("Unimplemented!");
        }

        @Override
        public void markCollecting(PublicKeyHash owner, String gc) {
            throw new IllegalStateException("Unimplemented!");
        }

        @Override
        public void finishCollecting(PublicKeyHash owner, String gc) {
            throw new IllegalStateException("Unimplemented!");
        }

        @Override
        public void setPki(CoreNode pki) {}

        private volatile IdentityKeys identityKeys = IdentityKeys.INLINE;

        @Override
        public void setIdentityKeys(IdentityKeys keys) {
            this.identityKeys = keys;
        }

        @Override
        public IdentityKeys identityKeys() {
            return identityKeys;
        }

        @Override
        public void partitionByUser(UsageStore usage,
                                    JdbcIpnsAndSocial mutable,
                                    PublicKeyHash pkiKey) {}

        @Override
        public CompletableFuture<Optional<CborObject>> get(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, String auth, boolean persistBlock) {
            if (hash.isIdentity())
                return CompletableFuture.completedFuture(Optional.of(CborObject.fromByteArray(hash.getHash())));
            if (peerIds.isEmpty())
                throw new IllegalStateException("Empty peer list for block "+hash+"!");
            return poster.get(apiPrefix + BLOCK_GET + "?stream-channels=true&arg=" + hash
                            + (peerIds.isEmpty() ? "" : "&peers=" + peerIds.stream().map(p -> p.bareMultihash().toBase58()).collect(Collectors.joining(",")))
                            + "&owner=" + owner
                            + "&auth=" + auth
                            + "&persist=" + persistBlock)
                    .thenApply(raw -> raw.length == 0 ? Optional.empty() : Optional.of(CborObject.fromByteArray(raw)));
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
            if (hash.isIdentity())
                return CompletableFuture.completedFuture(Optional.of(hash.getHash()));
            if (peerIds.isEmpty())
                throw new IllegalStateException("Empty peer list for block "+hash+"!");
            return poster.get(apiPrefix + BLOCK_GET + "?stream-channels=true&arg=" + hash
                            + (peerIds.isEmpty() ? "" : "&peers=" + peerIds.stream().map(p -> p.bareMultihash().toBase58()).collect(Collectors.joining(",")))
                            + "&owner=" + owner
                            + bat.map(b -> "&bat=" + b.encode()).orElse("")
                            + "&persist=" + persistBlock)
                    .thenApply(raw -> raw.length == 0 ? Optional.empty() : Optional.of(raw));
        }

        @Override
        public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, String auth, boolean persistBlock) {
            if (hash.isIdentity())
                return CompletableFuture.completedFuture(Optional.of(hash.getHash()));
            if (peerIds.isEmpty())
                throw new IllegalStateException("Empty peer list for block "+hash+"!");
            return poster.get(apiPrefix + BLOCK_GET + "?stream-channels=true&arg=" + hash
                            + (peerIds.isEmpty() ? "" : "&peers=" + peerIds.stream().map(p -> p.bareMultihash().toBase58()).collect(Collectors.joining(",")))
                            + "&owner=" + owner
                            + "&auth=" + auth
                            + "&persist=" + persistBlock)
                    .thenApply(raw -> raw.length == 0 ? Optional.empty() : Optional.of(raw));
        }
    }

    public static CompletableFuture<Set<PublicKeyHash>> getOwnedKeysRecursive(String username,
                                                                              CoreNode core,
                                                                              MutablePointers mutable,
                                                                              CommittedWriterData.Retriever retriever,
                                                                              ContentAddressedStorage dht,
                                                                              Hasher hasher) {
        List<UserPublicKeyLink> chain = core.getChain(username).join();
        if (chain.isEmpty())
            return Futures.of(Collections.emptySet());
        UserPublicKeyLink last = chain.get(chain.size() - 1);
        PublicKeyHash owner = last.owner;
        return getOwnedKeysRecursive(owner, owner, mutable, retriever, dht, hasher);
    }

    public static CompletableFuture<Set<PublicKeyHash>> getOwnedKeysRecursive(PublicKeyHash owner,
                                                                              PublicKeyHash writer,
                                                                              MutablePointers mutable,
                                                                              CommittedWriterData.Retriever retriever,
                                                                              ContentAddressedStorage ipfs,
                                                                              Hasher hasher) {
        return getOwnedKeysRecursive(owner, writer, Collections.emptySet(), mutable, retriever, ipfs, hasher);
    }

    private static CompletableFuture<Set<PublicKeyHash>> getOwnedKeysRecursive(PublicKeyHash owner,
                                                                               PublicKeyHash writer,
                                                                               Set<PublicKeyHash> alreadyDone,
                                                                               MutablePointers mutable,
                                                                               CommittedWriterData.Retriever retriever,
                                                                               ContentAddressedStorage ipfs,
                                                                               Hasher hasher) {
        return getDirectOwnedKeys(owner, writer, mutable, retriever, ipfs, hasher)
                .thenCompose(directOwned -> {
                    Set<PublicKeyHash> newKeys = directOwned.stream().
                            filter(h -> ! alreadyDone.contains(h))
                            .collect(Collectors.toSet());
                    Set<PublicKeyHash> done = new HashSet<>(alreadyDone);
                    done.add(writer);
                    BiFunction<Set<PublicKeyHash>, PublicKeyHash, CompletableFuture<Set<PublicKeyHash>>> composer =
                            (a, w) -> getOwnedKeysRecursive(owner, w, a, mutable, retriever, ipfs, hasher)
                                    .thenApply(ws ->
                                            Stream.concat(ws.stream(), a.stream())
                                                    .collect(Collectors.toSet()));
                    return Futures.reduceAll(newKeys, done,
                            composer,
                            (a, b) -> Stream.concat(a.stream(), b.stream())
                                    .collect(Collectors.toSet()));
                });
    }

    public static CompletableFuture<Set<PublicKeyHash>> getDirectOwnedKeys(PublicKeyHash owner,
                                                                           PublicKeyHash writer,
                                                                           MutablePointers mutable,
                                                                           CommittedWriterData.Retriever retriever,
                                                                           ContentAddressedStorage ipfs,
                                                                           Hasher hasher) {
        return mutable.getPointerTarget(owner, writer, ipfs)
                .thenCompose(h -> getDirectOwnedKeys(owner, writer, h.updated, retriever, ipfs, hasher));
    }

    public static CompletableFuture<Set<PublicKeyHash>> getDirectOwnedKeys(PublicKeyHash owner,
                                                                           PublicKeyHash writer,
                                                                           MaybeMultihash root,
                                                                           CommittedWriterData.Retriever retriever,
                                                                           ContentAddressedStorage ipfs,
                                                                           Hasher hasher) {
        if (! root.isPresent())
            return CompletableFuture.completedFuture(Collections.emptySet());

        BiFunction<Set<OwnerProof>, Pair<PublicKeyHash, OwnerProof>, CompletableFuture<Set<OwnerProof>>>
                composer = (acc, pair) -> CompletableFuture.completedFuture(Stream.concat(acc.stream(), Stream.of(pair.right))
                .collect(Collectors.toSet()));

        // A proof that doesn't verify proves nothing. A writer can put any it likes in its own root, so one that
        // failed the whole walk would let it stall everything that reads that root, its own revocation included.
        // Only the proof is judged, though: a key that can't be read fails the walk, rather than
        // reading as a key nobody owns, whose space the usage accounting and the garbage collector would then free.
        BiFunction<Set<PublicKeyHash>, OwnerProof, CompletableFuture<Set<PublicKeyHash>>> proofComposer =
                (acc, proof) -> provenOwner(owner, proof, ipfs)
                        .thenApply(claimedWriter -> Stream.concat(acc.stream(), claimedWriter.filter(writer::equals).isPresent() ?
                                Stream.of(proof.ownedKey) :
                                Stream.empty()).collect(Collectors.toSet()));

        return retriever.getWriterData((Cid)root.get(), Optional.empty())
                .thenCompose(wd -> wd.props.get().applyToOwnedKeys(owner, owned ->
                                owned.applyToAllMappings(owner, Collections.emptySet(), composer, ipfs), ipfs, hasher)
                        .thenApply(owned -> Stream.concat(owned.stream(),
                                wd.props.get().namedOwnedKeys.values().stream()).collect(Collectors.toSet())))
                .thenCompose(all -> Futures.reduceAll(all, Collections.emptySet(),
                        proofComposer,
                        (a, b) -> Stream.concat(a.stream(), b.stream())
                                .collect(Collectors.toSet())));
    }

    /** Whether a writer's root holds a valid proof that it directly owns a key, as getDirectOwnedKeys would find. Only
     *  that key's own proofs are read and judged, so the proofs of other keys in the root, which may not verify or be
     *  readable, don't stop it answering. */
    public static CompletableFuture<Boolean> directlyOwnsKey(PublicKeyHash owner,
                                                             PublicKeyHash writer,
                                                             MaybeMultihash root,
                                                             PublicKeyHash key,
                                                             CommittedWriterData.Retriever retriever,
                                                             ContentAddressedStorage ipfs,
                                                             Hasher hasher) {
        if (! root.isPresent())
            return Futures.of(false);
        return retriever.getWriterData((Cid)root.get(), Optional.empty())
                .thenCompose(wd -> wd.props.get().applyToOwnedKeys(owner, owned -> owned.get(owner, key)
                                .thenApply(proof -> proof.map(Set::of).orElse(Collections.emptySet())), ipfs, hasher)
                        .thenApply(inChamp -> Stream.concat(inChamp.stream(), wd.props.get().namedOwnedKeys.values().stream())
                                .filter(proof -> proof.ownedKey.equals(key))
                                .collect(Collectors.toList())))
                .thenCompose(proofs -> Futures.combineAllInOrder(proofs.stream()
                        .map(proof -> provenOwner(owner, proof, ipfs))
                        .collect(Collectors.toList())))
                .thenApply(claimed -> claimed.stream().anyMatch(w -> w.filter(writer::equals).isPresent()));
    }

    /** The writer a proof says owns its key, if the proof verifies; a key that can't be read fails it */
    private static CompletableFuture<Optional<PublicKeyHash>> provenOwner(PublicKeyHash owner, OwnerProof proof, ContentAddressedStorage ipfs) {
        return ownedKeyBytes(owner, proof.ownedKey, ipfs)
                // judged inside a future, so bytes that aren't a key fail it rather than throw past it
                .thenCompose(raw -> Futures.of(raw)
                        .thenCompose(bytes -> proof.verifyOwner(PublicSigningKey.fromByteArray(bytes)))
                        .thenApply(Optional::of)
                        .exceptionally(invalid -> Optional.empty()));
    }

    /** The encoding of an owned key: inline in its hash, or, for a key made before keys were inlined, a block of its own */
    private static CompletableFuture<byte[]> ownedKeyBytes(PublicKeyHash owner, PublicKeyHash key, ContentAddressedStorage ipfs) {
        if (key.isIdentity())
            return Futures.of(key.getHash());
        return ipfs.getRaw(owner, key.target, Optional.empty())
                .thenApply(block -> block.orElseThrow(() -> new IllegalStateException("Couldn't retrieve owned key: " + key)));
    }

    static CompletableFuture<CommittedWriterData> getWriterData(List<Multihash> peerIds,
                                                                PublicKeyHash owner,
                                                                Cid hash,
                                                                Optional<Long> sequence,
                                                                boolean persistBlock,
                                                                Cid ourId,
                                                                Hasher h,
                                                                DeletableContentAddressedStorage dht) {
        return dht.get(peerIds, owner, hash, Optional.empty(), ourId, h, persistBlock)
                .thenApply(cborOpt -> {
                    if (! cborOpt.isPresent())
                        throw new IllegalStateException("Couldn't retrieve WriterData from dht! " + hash);
                    return new CommittedWriterData(MaybeMultihash.of(hash), WriterData.fromCbor(cborOpt.get()), sequence);
                });
    }
}
