package peergos.server.storage;

import peergos.server.corenode.*;
import peergos.server.crypto.hash.*;
import peergos.server.space.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.*;
import java.util.function.*;
import java.util.logging.*;
import java.util.stream.*;

public class GarbageCollector {
    private static final Logger LOG = Logger.getGlobal();

    private final DeletableContentAddressedStorage storage;
    private final JdbcIpnsAndSocial pointers;
    private final UsageStore usage;
    private final CoreNode core;
    private final BlockMetadataStore metadata;
    private final boolean listRawFromBlockstore;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ReentrantLock collecting = new ReentrantLock();
    private final Path reachabilityDbDir;
    private final DeletionConfirmer deleteConfirm;
    private final Function<String, CompletableFuture<Boolean>> deleteUserConfirm;
    private final Function<PublicKeyHash, List<Cid>> keptRoots;

    public interface DeletionConfirmer {
        public CompletableFuture<Boolean> confirmDeleteBlocks(long cborCount, long rawCount, long total, String username);
    }

    public GarbageCollector(DeletableContentAddressedStorage storage,
                            JdbcIpnsAndSocial pointers,
                            UsageStore usage,
                            CoreNode core,
                            Path reachabilityDbDir,
                            DeletionConfirmer deleteConfirm,
                            Function<String, CompletableFuture<Boolean>> deleteUserConfirm,
                            boolean listRawFromBlockstore) {
        this(storage, pointers, usage, core, reachabilityDbDir, deleteConfirm, deleteUserConfirm, listRawFromBlockstore, owner -> List.of());
    }

    /** @param keptRoots roots of an owner's to keep that no pointer names, as the PKI's at the pins a routing log
     *                   diffs the next one against */
    public GarbageCollector(DeletableContentAddressedStorage storage,
                            JdbcIpnsAndSocial pointers,
                            UsageStore usage,
                            CoreNode core,
                            Path reachabilityDbDir,
                            DeletionConfirmer deleteConfirm,
                            Function<String, CompletableFuture<Boolean>> deleteUserConfirm,
                            boolean listRawFromBlockstore,
                            Function<PublicKeyHash, List<Cid>> keptRoots) {
        this.keptRoots = keptRoots;
        this.storage = storage;
        this.pointers = pointers;
        this.usage = usage;
        this.core = core;
        this.reachabilityDbDir = reachabilityDbDir;
        this.deleteConfirm = deleteConfirm;
        this.deleteUserConfirm = deleteUserConfirm;
        this.listRawFromBlockstore = listRawFromBlockstore;
        this.metadata = storage.getBlockMetadataStore().orElseGet(RamBlockMetadataStore::new);
    }

    public void collect(Function<Stream<Map.Entry<PublicKeyHash, byte[]>>, CompletableFuture<Boolean>> snapshotSaver) {
        collecting.lock();
        try {
            collect(storage, pointers, usage, core, reachabilityDbDir, snapshotSaver, metadata, deleteConfirm, deleteUserConfirm, listRawFromBlockstore, keptRoots);
        } finally {
            collecting.unlock();
        }
    }

    /** Run a gc, or if one is already running wait for it to finish instead of starting another.
     *
     * @return whether this call ran the gc
     */
    public boolean collectOrAwait(Function<Stream<Map.Entry<PublicKeyHash, byte[]>>, CompletableFuture<Boolean>> snapshotSaver) {
        if (collecting.tryLock()) {
            try {
                collect(storage, pointers, usage, core, reachabilityDbDir, snapshotSaver, metadata, deleteConfirm, deleteUserConfirm, listRawFromBlockstore, keptRoots);
                return true;
            } finally {
                collecting.unlock();
            }
        }
        collecting.lock();
        collecting.unlock();
        return false;
    }

    public void stop() {
        running.set(false);
    }

    public void start(long periodMillis, Function<Stream<Map.Entry<PublicKeyHash, byte[]>>, CompletableFuture<Boolean>> snapshotSaver) {
        running.set(true);
        Thread garbageCollector = new Thread(() -> {
            while (running.get()) {
                try {
                    collectOrAwait(snapshotSaver);
                } catch (Exception e) {
                    LOG.log(Level.SEVERE, e, e::getMessage);
                }
                try {
                    Thread.sleep(periodMillis);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "Garbage Collector");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            garbageCollector.interrupt();
        }, "Garbage Collector - shutdown"));
        garbageCollector.setDaemon(true);
        garbageCollector.start();
    }

    /** Every identity the user has had. A write is recorded under the identity its cap names, which is the one the
     *  user had when the cap was made, so after a rotation a user's blocks and transactions are under several. Empty
     *  if they can't be found, as collecting under only some of them could delete a block a write is still using. */
    private static Optional<Set<PublicKeyHash>> identities(String username, PublicKeyHash owner, CoreNode core) {
        try {
            Set<PublicKeyHash> res = new HashSet<>();
            res.add(owner);
            core.getChain(username).join().forEach(link -> res.add(link.owner));
            return Optional.of(res);
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Skipping GC for " + username + ": couldn't get its identities", e);
            return Optional.empty();
        }
    }

    private static List<Cid> openTransactionBlocks(Set<PublicKeyHash> identities, DeletableContentAddressedStorage storage) {
        return identities.stream()
                .flatMap(id -> storage.getOpenTransactionBlocks(id).stream())
                .toList();
    }

    private static void listBlocks(PublicKeyHash owner,
                                   Set<PublicKeyHash> identities,
                                   SqliteBlockReachability reachability,
                                   CidVersionInfiniFilter inRdb,
                                   boolean listFromBlockstore,
                                   DeletableContentAddressedStorage storage,
                                   BlockMetadataStore metadata) {
        // the reachability store dedupes on cid + version to guarantee no duplicates which would result in data loss
        if (listFromBlockstore)
            storage.getAllBlockHashVersions(owner, versions -> reachability.addBlocks(versions.stream()
                    .filter(v ->  !inRdb.has(v))
                    .toList()));
        else {
            storage.getAllRawBlockVersions(owner, versions -> reachability.addBlocks(versions.stream()
                    .filter(v ->  !inRdb.has(v))
                    .toList()));
            for (PublicKeyHash identity : identities)
                metadata.listCbor(identity, versions -> reachability.addBlocks(versions.stream()
                        .filter(v ->  !inRdb.has(v))
                        .toList()));
        }
    }

    public static void checkIntegrity(DeletableContentAddressedStorage storage,
                                      BlockMetadataStore metadata,
                                      JdbcIpnsAndSocial pointers,
                                      UsageStore usage,
                                      CoreNode pki,
                                      boolean fixMetadata,
                                      Hasher h) {
        Map<PublicKeyHash, byte[]> allPointers = pointers.getAllEntries();

        List<Triple<Multihash, String, PublicKeyHash>> usageRoots = usage.getAllTargets();
        Set<Multihash> done = new HashSet<>();
        System.out.println("Checking integrity from pointer targets...");
        allPointers.forEach((writerHash, signedRawCas) -> {
            PublicKeyHash owner = usage.getOwnerKey(writerHash);
            PublicSigningKey writer = getWithBackoff(() -> storage.getSigningKey(owner, writerHash).join().get());
            byte[] bothHashes = writer.unsignMessage(signedRawCas, SigningDomain.POINTER).join();
            PointerUpdate cas = PointerUpdate.fromCbor(CborObject.fromByteArray(bothHashes));
            MaybeMultihash updated = cas.updated;
            if (updated.isPresent() && !done.contains(updated.get())) {
                done.add(updated.get());
                try {
                    String username = usage.getOwner(writerHash);
                    Cid homeServer = (Cid) pki.getHomeServer(username).join().get();
                    traverseDag(owner, updated.get(), homeServer, metadata, done, fixMetadata, storage, h);
                } catch (Exception e) {
                    try {
                        String username = usage.getOwner(writerHash);
                        String msg = "Error marking reachable for user: " + username + ", writer " + writerHash + " " + e.getMessage();
                        System.err.println(msg);
                    } catch (Exception f) {
//                        System.err.println("Error processing writer: " + e.getMessage() + " " + f.getMessage());
                    }
                }
            }
        });
        System.out.println("Checking integrity from usage roots...");

        for (Triple<Multihash, String, PublicKeyHash> usageRoot : usageRoots) {
            if (! done.contains(usageRoot.left)) {
                try {
                    Cid homeServer = (Cid) pki.getHomeServer(usageRoot.middle).join().get();
                    traverseDag(usageRoot.right, usageRoot.left, homeServer, metadata, done, fixMetadata, storage, h);
                } catch (Exception e) {
                    String username = usageRoot.middle;
                    String msg = "Error marking reachable for user: " + username + ", from usage root " + usageRoot.left;
                    System.err.println(msg);
                }
            }
        }
        System.out.println("Finished checking block DAG integrity");
    }

    public static void checkUserIntegrity(String username,
                                          DeletableContentAddressedStorage storage,
                                          BlockMetadataStore metadata,
                                          JdbcIpnsAndSocial pointers,
                                          UsageStore usage,
                                          CoreNode pki,
                                          boolean fixMetadata,
                                          Hasher h) {
        Set<PublicKeyHash> writers = usage.getAllWriters(username);
        Set<Multihash> done = new HashSet<>();
        System.out.println("Checking integrity for user " + username);
        Cid homeServer = (Cid) pki.getHomeServer(username).join().get();
        PublicKeyHash fromUsage = usage.getOwnerKey(writers.stream().findAny().get());
        PublicKeyHash fromPki = pki.getPublicKeyHash(username).join().get();
        if (! fromPki.equals(fromUsage)) {
            List<PublicKeyHash> identityKeys = pki.getChain(username).join()
                    .stream()
                    .map(c -> c.owner)
                    .toList();
            System.out.println("Owner mismatch! " + fromUsage + " != " + fromPki);
            System.out.println("PKI chain " + identityKeys);
            System.out.println("writers from usage: " + writers);
            Queue<PublicKeyHash> queue = new LinkedBlockingQueue<>();
            queue.add(fromPki);
            System.out.println("From pki:");
            while (! queue.isEmpty()) {
                PublicKeyHash parent = queue.poll();
                PublicSigningKey writer = getWithBackoff(() -> storage.getSigningKey(fromPki, parent).join().get());
                Optional<byte[]> pointer = pointers.getPointer(parent).join();
                if (pointer.isEmpty()) {
                    System.out.println("No pointer for " + parent);
                    continue;
                }
                byte[] bothHashes = writer.unsignMessage(pointer.get(), SigningDomain.POINTER).join();
                PointerUpdate cas = PointerUpdate.fromCbor(CborObject.fromByteArray(bothHashes));
                List<Cid> ids = storage.ids().join();
                List<Multihash> peerIds = ids.stream().map(m -> (Multihash) m).collect(Collectors.toList());
                Set<PublicKeyHash> kids = DeletableContentAddressedStorage.getDirectOwnedKeys(fromPki, parent,
                        cas.updated,
                        (c, s) -> DeletableContentAddressedStorage.getWriterData(peerIds, fromPki, c, s, false, ids.get(ids.size() - 1), h, storage), storage, h).join();
                for (PublicKeyHash kid : kids) {
                    System.out.println(parent + " owns " + kid);
                    queue.add(kid);
                }
            }
            System.out.println("From usage:");
            for (PublicKeyHash writer : writers) {
                System.out.println(usage.getOwnerKey(writer) + " owns " + writer);
            }
        }

        Map<PublicKeyHash, byte[]> userPointers = writers.stream()
                .map(w -> new Pair<>(w, pointers.getPointer(w).join()))
                .filter(p -> p.right.isPresent())
                .collect(Collectors.toMap(p -> p.left, p -> p.right.get()));
        userPointers.forEach((writerHash, signedRawCas) -> {
            PublicSigningKey writer = getWithBackoff(() -> storage.getSigningKey(fromPki, writerHash).join().get());
            byte[] bothHashes = writer.unsignMessage(signedRawCas, SigningDomain.POINTER).join();
            PointerUpdate cas = PointerUpdate.fromCbor(CborObject.fromByteArray(bothHashes));
            MaybeMultihash updated = cas.updated;
            if (updated.isPresent() && !done.contains(updated.get())) {
                done.add(updated.get());
                try {
                    traverseDag(fromPki, updated.get(), homeServer, metadata, done, fixMetadata, storage, h);
                } catch (Exception e) {
                    String msg = "Error marking reachable for user: " + username + ", writer " + writerHash + " " + e.getMessage();
                    System.err.println(msg);
                }
            }
        });
        System.out.println("Finished checking block DAG integrity");
    }

    private static void traverseDag(PublicKeyHash owner,
                                    Multihash cid,
                                    Cid homeServer,
                                    BlockMetadataStore metadata,
                                    Set<Multihash> done,
                                    boolean fixMetadata,
                                    DeletableContentAddressedStorage storage,
                                    Hasher h) {
        if (cid.isIdentity())
            return;
        Optional<BlockMetadata> meta = metadata.get(owner, (Cid) cid);
        Cid ourId = storage.id().join();
        if (meta.isEmpty() && fixMetadata) {
            // retrieving the block should add it to the metadata store under this owner
            Optional<byte[]> block = storage.getRaw(Arrays.asList(homeServer), owner, (Cid) cid, Optional.empty(), ourId, h, false, true).join();
            meta = metadata.get(owner, (Cid) cid);
            if (meta.isPresent())
                System.out.println("Fixed block metadata for " + cid);
        }
        if (meta.isEmpty())
            throw new IllegalStateException("Absent block! " + cid + ", key: " + DirectS3BlockStore.hashToKey(cid));
        for (Cid link : meta.get().links) {
            done.add(link);
            traverseDag(owner, link, homeServer, metadata, done, fixMetadata, storage, h);
        }
    }

    /** The pointers a completed collection marked from, and the user's block count when it finished. Unchanged
     *  pointers mean unchanged reachability, not unchanged storage: blocks uploaded in a transaction that closed
     *  without a pointer update are garbage that no usage counts. */
    private static class PointerSnapshot implements Cborable {
        private static final long UNKNOWN = -1;

        public final Map<PublicKeyHash, Multihash> roots;
        public final long blocks;
        // blocks were kept for an open transaction, or added while collecting, so may be garbage
        public final boolean dirty;

        public PointerSnapshot(Map<PublicKeyHash, Multihash> roots, long blocks, boolean dirty) {
            this.roots = roots;
            this.blocks = blocks;
            this.dirty = dirty;
        }

        public boolean canSkip(Map<PublicKeyHash, Multihash> currentRoots, long currentBlocks) {
            // no roots doesn't mean unchanged: a user with none yet, or whose blocks were still pending, looks the same
            // once their account is deleted, with blocks to collect
            return ! dirty && blocks != UNKNOWN && blocks == currentBlocks && ! roots.isEmpty() && roots.equals(currentRoots);
        }

        @Override
        public CborObject toCbor() {
            CborObject.CborList rootsList = new CborObject.CborList(roots.entrySet()
                .stream()
                .sorted(Comparator.comparing(Map.Entry::getKey))
                .flatMap(e -> Stream.of(e.getKey().toCbor(), new CborObject.CborMerkleLink(e.getValue())))
                .collect(Collectors.toList()));
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("r", rootsList);
            state.put("b", new CborObject.CborLong(blocks));
            state.put("d", new CborObject.CborBoolean(dirty));
            return CborObject.CborMap.build(state);
        }

        private static Map<PublicKeyHash, Multihash> parseRoots(CborObject.CborList list) {
            if (list.value.size() % 2 != 0)
                throw new IllegalStateException("Invalid cbor list length for PointerSnapshot!");
            HashMap<PublicKeyHash, Multihash> res = new HashMap<>();
            for (int i=0; i < list.value.size()/2; i++)
                res.put(list.get(2*i, PublicKeyHash::fromCbor), list.get(2*i + 1, c -> ((CborObject.CborMerkleLink)c).target));
            return res;
        }

        public static PointerSnapshot fromCbor(Cborable cbor) {
            // the legacy format has only the roots
            if (cbor instanceof CborObject.CborList list)
                return new PointerSnapshot(parseRoots(list), UNKNOWN, true);
            if (! (cbor instanceof CborObject.CborMap m))
                throw new IllegalStateException("Invalid cbor for PointerSnapshot!");
            return new PointerSnapshot(parseRoots(m.get("r", c -> (CborObject.CborList) c)), m.getLong("b"), m.getBoolean("d"));
        }
    }

    private static long blockCount(Set<PublicKeyHash> identities, BlockMetadataStore metadata) {
        return identities.stream().mapToLong(metadata::size).sum();
    }

    /** Remove pointers for deleted users, allowing their blocks to be GC'd
     *
     */
    public static void collectPointers(JdbcIpnsAndSocial pointers,
                                       UsageStore usage,
                                       ContentAddressedStorage storage,
                                       CoreNode core,
                                       Function<String, CompletableFuture<Boolean>> deleteUserConfirm,
                                       List<Pair<String, PublicKeyHash>> allUsers) {
        for (Pair<String, PublicKeyHash> user : allUsers) {
            PublicKeyHash identity = user.right;
            String username = user.left;
            WriterUsage wUsage = usage.getUsage(identity);
            if (wUsage.target().isPresent()) {
                continue;
            }
            Optional<byte[]> idSigned = pointers.getPointer(identity).join();
            if (idSigned.isPresent()) {
                PointerUpdate pointer = MutablePointers.parsePointerTarget(idSigned.get(), identity, identity, storage).join();
                if (pointer.updated.isPresent())
                    continue;
            }
            Optional<PublicKeyHash> pkiIdOpt = core.getPublicKeyHash(username).join();
            if (pkiIdOpt.isPresent()) {
                PublicKeyHash idFromPki = pkiIdOpt.get();
                Optional<byte[]> idPkiSigned = pointers.getPointer(idFromPki).join();
                if (idPkiSigned.isPresent()) {
                    PointerUpdate pointer = MutablePointers.parsePointerTarget(idPkiSigned.get(), idFromPki, idFromPki, storage).join();
                    if (pointer.updated.isPresent())
                        continue;
                }
            }

            Set<PublicKeyHash> writers = usage.getAllWriters(username);
            boolean hasData = false;
            for (PublicKeyHash writer : writers) {
                Optional<Multihash> root = pointers.getPointer(writer).join()
                        .flatMap(b -> MutablePointers.parsePointerTarget(b, identity, writer, storage)
                                .join().updated.toOptional());
                if (root.isPresent())
                    hasData = true;
            }
            if (! hasData)
                continue;

            if (! deleteUserConfirm.apply(username).join())
                continue;
            LOG.info("Removing pointers for deleted user: " + username);
            for (PublicKeyHash writer : writers) {
                pointers.removePointer(writer);
            }
            LOG.info("Removed all pointers for deleted user: " + username);
        }
    }

    /** The result of this method is a snapshot of the mutable pointers that is consistent with the blocks store
     * after GC has completed (saved to a file which can be independently backed up).
     *
     * @param storage
     * @param pointers
     * @param snapshotSaver
     * @return
     */
    public static void collect(DeletableContentAddressedStorage storage,
                               JdbcIpnsAndSocial pointers,
                               UsageStore usage,
                               CoreNode core,
                               Path reachabilityDbDir,
                               Function<Stream<Map.Entry<PublicKeyHash, byte[]>>, CompletableFuture<Boolean>> snapshotSaver,
                               BlockMetadataStore metadata,
                               DeletionConfirmer deleteConfirm,
                               Function<String, CompletableFuture<Boolean>> deleteUserConfirm,
                               boolean listFromBlockstore) {
        collect(storage, pointers, usage, core, reachabilityDbDir, snapshotSaver, metadata, deleteConfirm, deleteUserConfirm,
                listFromBlockstore, owner -> List.of());
    }

    public static void collect(DeletableContentAddressedStorage storage,
                               JdbcIpnsAndSocial pointers,
                               UsageStore usage,
                               CoreNode core,
                               Path reachabilityDbDir,
                               Function<Stream<Map.Entry<PublicKeyHash, byte[]>>, CompletableFuture<Boolean>> snapshotSaver,
                               BlockMetadataStore metadata,
                               DeletionConfirmer deleteConfirm,
                               Function<String, CompletableFuture<Boolean>> deleteUserConfirm,
                               boolean listFromBlockstore,
                               Function<PublicKeyHash, List<Cid>> keptRoots) {
        long ts0 = System.currentTimeMillis();
        LOG.info("Starting blockstore garbage collection on node " + storage.id().join() + "...");
        List<Pair<String, PublicKeyHash>> allUsers = usage.getAllOwners()
                .stream()
                .sorted(Comparator.comparing(a -> a.left))
                .distinct()
                .collect(Collectors.toList());
//        collectPointers(pointers, usage, storage, core, deleteUserConfirm, allUsers);
        Set<String> currentUsers = allUsers.stream().map(p -> p.left).collect(Collectors.toSet());
        if (currentUsers.size() != allUsers.size())
            throw new IllegalStateException("Duplicate username getting all owners!");
        for (Pair<String, PublicKeyHash> p : allUsers) {
            try {
                collectUser(p.left, p.right, storage, pointers, usage, core, reachabilityDbDir, snapshotSaver, metadata, deleteConfirm, listFromBlockstore, keptRoots);
            } catch (Exception | StackOverflowError e) {
                // nothing of this user's is deleted after a failure, and the other users are still collected. Marking
                // recurses, so a deep enough tree overflows the stack.
                LOG.log(Level.SEVERE, "GC of " + p.left + " failed: " + e.getMessage(), e);
            }
        }
        long ts1 = System.currentTimeMillis();
        LOG.info("Finished complete GC in " + (ts1 - ts0)/1_000 + "s");
    }

    private static void collectUser(String username,
                                    PublicKeyHash owner,
                                    DeletableContentAddressedStorage storage,
                                    JdbcIpnsAndSocial pointers,
                                    UsageStore usage,
                                    CoreNode core,
                                    Path reachabilityDbDir,
                                    Function<Stream<Map.Entry<PublicKeyHash, byte[]>>, CompletableFuture<Boolean>> snapshotSaver,
                                    BlockMetadataStore metadata,
                                    DeletionConfirmer deleteConfirm,
                                    boolean listFromBlockstore,
                                    Function<PublicKeyHash, List<Cid>> keptRoots) {

        // TODO: do GC in O(1) RAM with a bloom filter?: mark into bloom. Then list and check bloom to delete.
        long t0 = System.nanoTime();
        Path reachabilityDbFile = reachabilityDbDir.resolve("reachability")
                .resolve("reachability-" + username + ".sqlite");
        reachabilityDbFile.getParent().toFile().mkdirs();
        Path snapshotFile = reachabilityDbDir.resolve("pointer-snapshots")
                .resolve(username + ".cbor");
        snapshotFile.getParent().toFile().mkdirs();
        Optional<Set<PublicKeyHash>> identities = identities(username, owner, core);
        if (identities.isEmpty())
            return;
        boolean relist = metadata.needsBlockstoreListing(owner);
        // load snapshot
        if (! relist && snapshotFile.toFile().exists()) {
            try {
                PointerSnapshot loaded = PointerSnapshot.fromCbor(CborObject.fromByteArray(Files.readAllBytes(snapshotFile)));
                // and the writers the last collection found named in the trees that the usage store lacks
                Set<PublicKeyHash> initialWriters = new HashSet<>(usage.getAllWriters(username));
                initialWriters.addAll(loaded.roots.keySet());
                Map<PublicKeyHash, Multihash> allPointers = initialWriters.stream()
                        .flatMap(w -> pointers.getPointer(w).join()
                                .flatMap(d -> parsePointerTarget(owner, w, d, storage)
                                        .map(m -> Map.entry(w, m))).stream())
                        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
                if (loaded.canSkip(allPointers, blockCount(identities.get(), metadata))
                        && openTransactionBlocks(identities.get(), storage).isEmpty()) {
                    return;
                }
            } catch (IOException e) {
                LOG.log(Level.WARNING, e, e::getMessage);
            }
        }
        LOG.info("Starting GC for " + username);
        // A write can commit its pointer and close its transaction after our last pointer read, so its rows must
        // stay visible to the deletion checks until we finish.
        String gc = UUID.randomUUID().toString();
        Heartbeat heartbeat = new Heartbeat(() -> {
            for (PublicKeyHash identity : identities.get())
                storage.markCollecting(identity, gc);
        });
        try {
            for (PublicKeyHash identity : identities.get())
                storage.clearOldTransactions(identity, System.currentTimeMillis() - 24*3600*1000L);
            SqliteBlockReachability reachability = SqliteBlockReachability.createReachabilityDb(reachabilityDbFile);
            // First build a bloom (infini) filter of the block versions in RDB
            // then use this to efficiently filter the blockstore listing
            long nMetaBlocks = reachability.size();
            reachability.clearReachable();
            CidVersionInfiniFilter inRdb = CidVersionInfiniFilter.build(nMetaBlocks, 0.0001);
            reachability.applyToAllVersions(versions -> versions.forEach(inRdb::add));
            long blocksBeforeListing = blockCount(identities.get(), metadata);
            // Versions are only relevant for versioned S3 buckets, otherwise version is null
            // For S3, clients write raw blocks directly, we need to get their version directly from S3
            listBlocks(owner, identities.get(), reachability, inRdb, listFromBlockstore || relist, storage, metadata);
            // listed blocks stay in the reachability db until they are deleted
            if (relist)
                metadata.blockstoreListed(owner);
            long t1 = System.nanoTime();
            long nBlocks = reachability.size();
            LOG.info("Listing " + nBlocks + " blocks took " + (t1 - t0) / 1_000_000_000 + "s");

            List<Cid> pending = openTransactionBlocks(identities.get(), storage);
            long t2 = System.nanoTime();
            if (! pending.isEmpty())
                LOG.info("Listing " + pending.size() + " pending blocks took " + (t2 - t1) / 1_000_000_000 + "s");

            // This pointers call must happen AFTER the block and pending listing for correctness
            AtomicLong markFailures = new AtomicLong(0);
            Map<PublicKeyHash, byte[]> allPointers = writerPointers(owner, username, identities.get(), usage, pointers, storage, markFailures);
            long t3 = System.nanoTime();
            LOG.info("Listing " + allPointers.size() + " pointers took " + (t3 - t2) / 1_000_000_000 + "s");

            // Get the current roots from the usage store which shouldn't be GC'd until usage has been updated
            List<Triple<Multihash, String, PublicKeyHash>> usageRoots = new ArrayList<>(usage.getAllTargets(username));
            for (Cid kept : keptRoots.apply(owner))
                usageRoots.add(new Triple<>(kept, username, owner));

            int markParallelism = 10;
            ForkJoinPool markPool = Threads.newFJPool(markParallelism, "GC-mark-");
            AtomicLong totalReachable = new AtomicLong(0);
            List<ForkJoinTask<Boolean>> usageMarked = usageRoots.stream()
                    .map(r -> markPool.submit(() -> markReachable(owner, storage, (Cid) r.left, r.middle, reachability, metadata, totalReachable, markFailures)))
                    .collect(Collectors.toList());
            usageMarked.forEach(f -> f.join());
            long t4 = System.nanoTime();
            long reachableAfterUsage = totalReachable.get();
            LOG.info("Marking " + reachableAfterUsage + " reachable from " + usageRoots.size() + " usage roots took " + (t4 - t3) / 1_000_000_000 + "s");

            Set<Multihash> fromUsage = new HashSet<>(usageRoots.size());
            fromUsage.addAll(usageRoots.stream().map(r -> r.left).collect(Collectors.toSet()));
            List<ForkJoinTask<Boolean>> marked = allPointers.entrySet().stream()
                    .map(e -> markPool.submit(() -> markReachable(owner, e.getKey(), e.getValue(), reachability, storage, usage, fromUsage, metadata, totalReachable, markFailures)))
                    .collect(Collectors.toList());
            long rootsProcessed = marked.stream().filter(ForkJoinTask::join).count();
            markPool.shutdown();

            long t5 = System.nanoTime();
            if (totalReachable.get() - reachableAfterUsage > 0)
                LOG.info("Marking " + (totalReachable.get() - reachableAfterUsage) + " reachable from " + rootsProcessed + " pointers took " + (t5 - t4) / 1_000_000_000 + "s");
            reachability.setReachable(pending, totalReachable);

            long t6 = System.nanoTime();
            if (! pending.isEmpty())
                LOG.info("Marking " + pending.size() + " pending blocks reachable took " + (t6 - t5) / 1_000_000_000 + "s");

            // Save pointers snapshot
            snapshotSaver.apply(allPointers.entrySet().stream()).join();

            AtomicLong cborDelCount = new AtomicLong(0);
            AtomicLong rawDelCount = new AtomicLong(0);
            reachability.getUnreachable(del -> {
                cborDelCount.addAndGet(del.stream().filter(v -> ! v.cid.isRaw()).count());
                rawDelCount.addAndGet(del.stream().filter(v -> v.cid.isRaw()).count());
            });
            // A block that could not be read leaves a subtree unvisited, which is indistinguishable
            // from unreachable here, so nothing can be collected this round. No snapshot is written
            // either, so the next run doesn't skip this user and marks again from scratch. Absent
            // blocks are deliberately not counted here - see markReachable.
            long failures = markFailures.get();
            if (failures > 0) {
                LOG.log(Level.SEVERE, "Skipping deletion of " + (cborDelCount.get() + rawDelCount.get())
                        + " apparently unreachable blocks: " + failures + " error(s) during the mark phase");
                return;
            }

            boolean delete = deleteConfirm.confirmDeleteBlocks(cborDelCount.get(), rawDelCount.get(), nBlocks, username).join();
            if (! delete)
                return;

            // A write that started after the pending listing above may have reused a block we listed as
            // unreachable. Pending must be re-read before pointers, as a write commits its pointer before
            // closing its transaction.
            List<Cid> pendingAgain = openTransactionBlocks(identities.get(), storage);
            Map<PublicKeyHash, byte[]> changedPointers = writerPointers(owner, username, identities.get(), usage, pointers, storage, markFailures)
                    .entrySet().stream()
                    .filter(e -> ! allPointers.containsKey(e.getKey()) || ! Arrays.equals(e.getValue(), allPointers.get(e.getKey())))
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
            if (! changedPointers.isEmpty()) {
                ForkJoinPool remarkPool = Threads.newFJPool(markParallelism, "GC-remark-");
                List<ForkJoinTask<Boolean>> remarked = changedPointers.entrySet().stream()
                        .map(e -> remarkPool.submit(() -> markReachable(owner, e.getKey(), e.getValue(), reachability, storage, usage, fromUsage, metadata, totalReachable, markFailures)))
                        .collect(Collectors.toList());
                remarked.forEach(ForkJoinTask::join);
                remarkPool.shutdown();
                LOG.info("Re-marked from " + changedPointers.size() + " pointers changed during GC");
            }
            reachability.setReachable(pendingAgain, totalReachable);
            if (markFailures.get() > 0) {
                LOG.log(Level.SEVERE, "Skipping deletion: " + markFailures.get() + " error(s) re-marking from changed pointers");
                return;
            }

            int deleteParallelism = 4;
            long t7 = System.nanoTime();
            ForkJoinPool pool = Threads.newFJPool(deleteParallelism, "GC-delete-");
            AtomicLong progressCounter = new AtomicLong(0);
            AtomicLong removedMetadataRows = new AtomicLong(0);
            List<ForkJoinTask<Pair<Long, Long>>> futures = new ArrayList<>();
            reachability.getUnreachable(toDel -> futures.add(pool.submit(() ->
                    deleteUnreachableBlocks(owner, identities.get(), toDel, progressCounter, cborDelCount.get() + rawDelCount.get(), storage, metadata, reachability, heartbeat, removedMetadataRows))));
            Pair<Long, Long> deleted = futures.stream()
                    .map(ForkJoinTask::join)
                    .reduce((a, b) -> new Pair<>(a.left + b.left, a.right + b.right))
                    .orElse(new Pair<>(0L, 0L));
            pool.shutdown();
            long deletedCborBlocks = deleted.left;
            long deletedRawBlocks = deleted.right;
            long t8 = System.nanoTime();
            metadata.compact();
            reachability.compact();
            long t9 = System.nanoTime();
            if (cborDelCount.get() + rawDelCount.get() > 0) {
                LOG.info("Deleting blocks took " + (t8 - t7) / 1_000_000_000 + "s");
            }
            // save snapshot to file
            Map<PublicKeyHash, Multihash> allPointerTargets = allPointers.entrySet()
                    .stream()
                    .flatMap(e -> parsePointerTarget(owner, e.getKey(), e.getValue(), storage).map(m -> Map.entry(e.getKey(), m)).stream())
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
            long blocksAfter = blockCount(identities.get(), metadata);
            // any block added after the count before listing makes the counts disagree, whether it was listed or not
            boolean dirty = ! pending.isEmpty() || ! pendingAgain.isEmpty()
                    || blocksAfter != blocksBeforeListing - removedMetadataRows.get();
            PointerSnapshot gcedVersion = new PointerSnapshot(allPointerTargets, blocksAfter, dirty);
            try {
                Files.write(snapshotFile, gcedVersion.serialize(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException e) {
                LOG.log(Level.WARNING, e, e::getMessage);
            }
            LOG.info("GC complete. Freed " + deletedCborBlocks + " cbor blocks and " + deletedRawBlocks +
                    " raw blocks, total duration: " + (t8 - t7 + t6 - t0) / 1_000_000_000 + "s, metadata.compact took " + (t9 - t8) / 1_000_000_000 + "s");
        } finally {
            heartbeat.close();
            for (PublicKeyHash identity : identities.get())
                storage.finishCollecting(identity, gc);
        }
    }

    /** The pointers of the user's writers in the usage store, and of any writers their trees name. The usage store
     *  lags pointer updates, and a writer can be missing from it while its pointer is live, e.g. after a move between
     *  parents is processed out of order, or an event is dropped. */
    private static Map<PublicKeyHash, byte[]> writerPointers(PublicKeyHash owner,
                                                            String username,
                                                            Set<PublicKeyHash> identities,
                                                            UsageStore usage,
                                                            JdbcIpnsAndSocial pointers,
                                                            DeletableContentAddressedStorage storage,
                                                            AtomicLong markFailures) {
        Hasher hasher = new ScryptJava();
        Cid ourId = storage.id().join();
        List<Multihash> us = List.of(ourId.bareMultihash());
        // from the identities too, so the top of the tree doesn't depend on the usage store
        Deque<PublicKeyHash> toVisit = new ArrayDeque<>(usage.getAllWriters(username));
        toVisit.addAll(identities);
        Set<PublicKeyHash> seen = new HashSet<>();
        Map<PublicKeyHash, byte[]> res = new HashMap<>();
        while (! toVisit.isEmpty()) {
            PublicKeyHash writer = toVisit.poll();
            if (! seen.add(writer))
                continue;
            Optional<byte[]> pointer = pointers.getPointer(writer).join();
            if (pointer.isEmpty())
                continue;
            res.put(writer, pointer.get());
            try {
                MaybeMultihash root = parsePointerTarget(owner, writer, pointer.get(), storage);
                if (! root.isPresent() || ((Cid) root.get()).isRaw())
                    continue;
                Optional<CborObject> rootBlock = storage.get(us, owner, (Cid) root.get(), Optional.empty(), ourId, hasher, false).join();
                if (rootBlock.isEmpty())
                    continue;
                WriterData wd;
                try {
                    wd = WriterData.fromCbor(rootBlock.get());
                } catch (Exception notWriterData) {
                    // a writer can point at any block, which then names no writers
                    continue;
                }
                CommittedWriterData committed = new CommittedWriterData(root, wd, Optional.empty());
                Set<PublicKeyHash> named = DeletableContentAddressedStorage.getDirectOwnedKeys(owner, writer, root,
                        (h, seq) -> Futures.of(committed), storage, hasher).join();
                for (PublicKeyHash key : named)
                    if (! seen.contains(key) && ! ownedByOtherUser(key, username, usage))
                        toVisit.add(key);
            } catch (Exception e) {
                if (Exceptions.getRootCause(e) instanceof BlockAbsentException)
                    continue;
                // a writer it names could be missed
                markFailures.incrementAndGet();
                LOG.log(Level.SEVERE, "Error listing writers owned by " + writer + " for user " + username + ": " + e.getMessage(), e);
            }
        }
        Set<PublicKeyHash> unregistered = new HashSet<>(res.keySet());
        // read again, as writers created during the walk aren't missing
        unregistered.removeAll(usage.getAllWriters(username));
        if (! unregistered.isEmpty())
            LOG.warning("Writers of user " + username + " named in their tree but missing from the usage store: " + unregistered);
        return res;
    }

    private static boolean ownedByOtherUser(PublicKeyHash writer, String username, UsageStore usage) {
        try {
            return ! username.equals(usage.getOwner(writer));
        } catch (IllegalStateException unregistered) {
            return false;
        }
    }

    private static MaybeMultihash parsePointerTarget(PublicKeyHash owner,
                                                     PublicKeyHash writerHash,
                                                     byte[] signedRawCas,
                                                     DeletableContentAddressedStorage storage) {
        return getWithBackoff(() -> MutablePointers.parsePointerTarget(signedRawCas, owner, writerHash, storage).join()).updated;
    }

    private static boolean markReachable(PublicKeyHash owner,
                                         PublicKeyHash writerHash,
                                         byte[] signedRawCas,
                                         SqliteBlockReachability reachability,
                                         DeletableContentAddressedStorage storage,
                                         UsageStore usage,
                                         Set<Multihash> done,
                                         BlockMetadataStore metadata,
                                         AtomicLong totalReachable,
                                         AtomicLong markFailures) {
        try {
            MaybeMultihash updated = parsePointerTarget(owner, writerHash, signedRawCas, storage);
            if (updated.isPresent() && !done.contains(updated.get())) {
                markReachable(owner, storage, true, new ArrayList<>(1000), (Cid) updated.get(), reachability, metadata, () -> getUsername(writerHash, usage), totalReachable, markFailures);
                return true;
            }
            return false;
        } catch (BlockAbsentException absent) {
            // A pointer target that was never uploaded - see markReachable above.
            LOG.info("Absent pointer target for user " + getUsername(writerHash, usage) + " " + absent.getMessage());
            return false;
        } catch (Exception e) {
            // The return value only distinguishes "marked something" from "nothing to mark", so a
            // failure has to be recorded separately or this writer's whole tree looks unreachable.
            markFailures.incrementAndGet();
            LOG.info("Error processing user " + getUsername(writerHash, usage) + " " + e.getMessage());
            LOG.log(Level.SEVERE, e, e::getMessage);
            return false;
        }
    }

    private static String getUsername(PublicKeyHash writer, UsageStore usage) {
        try {
            return usage.getOwner(writer);
        } catch (Exception e) {
            return "Orphaned writer: " + writer;
        }
    }

    private static Pair<Long, Long> deleteUnreachableBlocks(PublicKeyHash owner,
                                                            Set<PublicKeyHash> identities,
                                                            List<BlockVersion> toDelete,
                                                            AtomicLong progress,
                                                            long totalBlocksToDelete,
                                                            DeletableContentAddressedStorage storage,
                                                            BlockMetadataStore metadata,
                                                            SqliteBlockReachability reachability,
                                                            Heartbeat heartbeat,
                                                            AtomicLong removedMetadataRows) {
        if (toDelete.isEmpty())
            return new Pair<>(0L, 0L);
        if (heartbeat.safeUntil() <= System.currentTimeMillis()) {
            LOG.warning("Skipped deleting " + toDelete.size() + " blocks: this gc's collecting mark may have gone stale");
            return new Pair<>(0L, 0L);
        }
        // A block written again after the last look at open transactions, e.g. a champ node returning to earlier bytes,
        // must survive. Marking before checking for writers lets a writer on any server wait out the deletion.
        String batch = UUID.randomUUID().toString();
        long deadline = Math.min(System.currentTimeMillis() + JdbcTransactionStore.DELETION_START_DEADLINE_MILLIS,
                heartbeat.safeUntil());
        List<BlockVersion> deleted;
        try {
            Set<Cid> written = storage.startDeleting(batch, identities, toDelete.stream().map(v -> v.cid).distinct().toList());
            deleted = toDelete.stream()
                    .filter(v -> ! written.contains(v.cid))
                    .toList();
            if (deleted.size() < toDelete.size())
                LOG.info("Kept " + (toDelete.size() - deleted.size()) + " blocks written during GC");
            if (! deleted.isEmpty()) {
                List<Cid> cids = deleted.stream().map(v -> v.cid).toList();
                // the user's cbor blocks are listed under each of its identities
                for (PublicKeyHash identity : identities)
                    removedMetadataRows.addAndGet(metadata.remove(identity, cids));
                if (! deleteBefore(deadline, () -> storage.bulkDelete(owner, deleted))) {
                    LOG.warning("Skipped deleting " + deleted.size() + " blocks: rate limited past the deletion deadline");
                    return new Pair<>(0L, 0L);
                }
            }
        } finally {
            storage.finishDeleting(batch);
        }
        for (BlockVersion block : deleted)
            reachability.removeBlock(block);
        long deletedCborBlocks = deleted.stream().filter(v -> ! v.cid.isRaw()).count();
        long deletedRawBlocks = deleted.size() - deletedCborBlocks;

        long logEvery = Math.max(1_000, totalBlocksToDelete / 10);
        long updatedProgress = progress.addAndGet(toDelete.size());
        if (updatedProgress / logEvery > (updatedProgress - toDelete.size()) / logEvery)
            System.out.println("Deleting unreachable blocks: " + updatedProgress * 100 / totalBlocksToDelete + "% done");

        return new Pair<>(deletedCborBlocks, deletedRawBlocks);
    }

    public static boolean markReachable(PublicKeyHash owner,
                                        DeletableContentAddressedStorage storage,
                                        Cid root,
                                        String username,
                                        SqliteBlockReachability reachability,
                                        BlockMetadataStore metadata,
                                        AtomicLong totalReachable,
                                        AtomicLong markFailures) {
        return markReachable(owner, storage, true, new ArrayList<>(1000), root, reachability, metadata, () -> username, totalReachable, markFailures);
    }

    private static boolean markReachable(PublicKeyHash owner,
                                         DeletableContentAddressedStorage storage,
                                         boolean isRoot,
                                         List<Cid> queue,
                                         Cid block,
                                         SqliteBlockReachability reachability,
                                         BlockMetadataStore metadata,
                                         Supplier<String> username,
                                         AtomicLong totalReachable,
                                         AtomicLong markFailures) {
        if (isRoot)
            queue.add(block);

        try {
            Optional<List<Cid>> fromRdb = block.isRaw() ?
                    Optional.of(Collections.emptyList()) :
                    reachability.getLinks(block);
            List<Cid> newLinks = fromRdb
                    .orElseGet(() -> metadata.get(owner, block).map(m -> m.links)
                            .orElseGet(() -> getWithBackoff(() -> storage.getLinks(owner, block, Arrays.asList(storage.id().join())).join())));

            if (fromRdb.isEmpty() && ! block.isRaw()) {
                try {
                    reachability.setLinks(block, newLinks);
                } catch (Exception e) {
                    // Can hit this for new blocks that are not in the block
                    // list in the db and thus don't have an index
                }
            }
            queue.addAll(newLinks);
            if (queue.size() > 1000) {
                reachability.setReachable(queue, totalReachable);
                queue.clear();
            }
            for (Cid link : newLinks) {
                markReachable(owner, storage, false, queue, link, reachability, metadata, username, totalReachable, markFailures);
            }
        } catch (BlockAbsentException absent) {
            // Not a failure: a user can publish a pointer to a block they never uploaded, so this must
            // not be able to stop their collection. Nothing below an absent block can be walked anyway.
            LOG.info("Absent block for user " + username.get() + " " + absent.getMessage());
        } catch (Exception e) {
            // The block is there but could not be read, so everything below it is unvisited and only
            // looks unreachable. Record that the mark is incomplete - deleting on the strength of it
            // would drop live data.
            markFailures.incrementAndGet();
            LOG.info("Error processing user " + username.get() + " " + e.getMessage());
            LOG.log(Level.SEVERE, e, e::getMessage);
        }
        if (isRoot)
            reachability.setReachable(queue, totalReachable);
        return true;
    }

    /** Keeps this gc's gc_collecting rows fresh. Writers ignore stale ones and drop closed transactions' rows, which
     *  the deletion checks rely on, so deleting is only safe while the rows have never been close to stale. */
    static class Heartbeat implements AutoCloseable {
        private static final long INTERVAL_MILLIS = 60_000;
        private static final long SAFE_MILLIS = JdbcTransactionStore.COLLECTING_STALE_MILLIS / 2;
        private final Runnable refresh;
        private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "GC-heartbeat");
            t.setDaemon(true);
            return t;
        });
        private volatile long lastBeat;
        private volatile boolean lapsed = false;

        Heartbeat(Runnable refresh) {
            this.refresh = refresh;
            lastBeat = System.currentTimeMillis();
            refresh.run();
            timer.scheduleWithFixedDelay(this::beat, INTERVAL_MILLIS, INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
        }

        private void beat() {
            long start = System.currentTimeMillis();
            try {
                refresh.run();
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Couldn't refresh the gc's collecting mark: " + e.getMessage(), e);
                return;
            }
            if (start - lastBeat > SAFE_MILLIS)
                lapsed = true;
            lastBeat = start;
        }

        /** @return when deleting stops being safe */
        long safeUntil() {
            return lapsed ? 0 : lastBeat + SAFE_MILLIS;
        }

        @Override
        public void close() {
            timer.shutdownNow();
        }
    }

    /** Writers ignore deletion marks once they are stale, so a deletion must not start after the deadline */
    private static boolean deleteBefore(long deadline, Runnable delete) {
        long sleep = 1000;
        while (System.currentTimeMillis() < deadline) {
            try {
                delete.run();
                return true;
            } catch (RateLimitException e) {
                Threads.sleep(Math.min(sleep, Math.max(0, deadline - System.currentTimeMillis())));
                sleep *= 2;
            }
        }
        return false;
    }

    private static <V> V getWithBackoff(Supplier<V> req) {
        long sleep = 1000;
        for (int i=0; i < 20; i++) {
            try {
                return req.get();
            } catch (RateLimitException e) {
                try {
                    Thread.sleep(sleep);
                } catch (InterruptedException f) {}
                sleep *= 2;
            }
        }
        throw new IllegalStateException("Couldn't process request because of rate limit!");
    }
}
