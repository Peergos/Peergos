package peergos.server.tests;

import peergos.shared.crypto.asymmetric.SigningDomain;

import org.junit.*;
import org.peergos.*;
import peergos.server.JavaCrypto;
import peergos.server.corenode.JdbcIpnsAndSocial;
import peergos.server.space.JdbcUsageStore;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.Crypto;
import peergos.shared.MaybeMultihash;
import peergos.shared.cbor.*;
import peergos.shared.crypto.SigningKeyPair;
import peergos.shared.crypto.asymmetric.PublicSigningKey;
import peergos.shared.crypto.hash.PublicKeyHash;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.PointerUpdate;
import peergos.shared.storage.*;
import peergos.shared.util.Futures;
import peergos.shared.util.Pair;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.stream.*;

public class GCTests {
    private static final Crypto crypto = JavaCrypto.init();

    private Supplier<Connection> getDb() throws Exception {
        Connection db = Sqlite.build(":memory:");
        Connection instance = new Sqlite.UncloseableConnection(db);
        return () -> instance;
    }

    @Test
    public void linksInDb() throws Exception {
        SqliteBlockReachability rdb = new SqliteBlockReachability(getDb(), new SqliteCommands());
        Cid block = new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, crypto.random.randomBytes(32));
        List<Cid> links = new ArrayList<>();
        for (int i=0; i<10; i++)
            links.add(new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, crypto.random.randomBytes(32)));
        rdb.addBlocks(Stream.concat(Stream.of(block), links.stream()).map(c -> new BlockVersion(c, null, true)).toList());

        rdb.setLinks(block, links);

        Optional<List<Cid>> fromDb = rdb.getLinks(block);
        Assert.assertEquals(fromDb.get(), links);
    }

    @Test
    public void versionedGC() throws Exception {
        Path dir = Files.createTempDirectory("peergos-gc-test");
        SqliteCommands cmds = new SqliteCommands();
        RequestCountingBlockMetadataStore metadb = new RequestCountingBlockMetadataStore(new JdbcBlockMetadataStore(getDb(), cmds));

        VersionedWriteOnlyStorage storage = new VersionedWriteOnlyStorage(metadb);
        JdbcIpnsAndSocial pointers = new JdbcIpnsAndSocial(getDb(), cmds);
        JdbcUsageStore usage = new JdbcUsageStore(getDb(), cmds);

        GarbageCollector gc = new GarbageCollector(storage, pointers, usage, new RamPki(), dir, (x, y, z, u) -> Futures.of(true), u -> Futures.of(true), true);
        gc.collect(s -> Futures.of(true));

        verifyAllReachableBlocksArePresent(pointers, metadb, storage);

        // write a 2 block tree, gc and verify again
        SigningKeyPair signer = SigningKeyPair.random(crypto.random, crypto.signer);
        PublicKeyHash writer = ContentAddressedStorage.hashKey(signer.publicSigningKey);
        Random r = new Random(42);
        Cid leaf = randomRaw(r);
        byte[] raw = new CborObject.CborList(Stream.of(leaf)
                .map(CborObject.CborMerkleLink::new).toList()
        ).serialize();
        Cid root = new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, Hash.sha256(raw));
        storage.add(writer, leaf);
        BlockVersion rootV1 = storage.add(writer, root);
        metadb.put(writer, root, rootV1.version, raw);
        byte[] signedCas = signer.signMessage(new PointerUpdate(MaybeMultihash.empty(), MaybeMultihash.of(root), Optional.of(1L)).serialize(), SigningDomain.POINTER).join();
        pointers.setPointer(writer, Optional.empty(), signedCas).join();
        String username = "user";
        usage.addUserIfAbsent(username);
        usage.addWriter(username, writer);
        usage.updateWriterUsageAtomically(writer, MaybeMultihash.empty(), MaybeMultihash.of(root),
                Collections.emptySet(), Collections.emptySet(), 1024*1024, 0, false);
        usage.confirmUsage(username, writer, 10*1024*1024, false);

        verifyAllReachableBlocksArePresent(pointers, metadb, storage);
        Assert.assertEquals(2, storage.storage.values().stream().map(Map::size).mapToInt(i -> i).sum());
        List<BlockVersion> versions1 = new ArrayList<>();
        storage.getAllBlockHashVersions(writer, versions1::addAll);
        Assert.assertEquals(2, versions1.size());
        gc.collect(s -> Futures.of(true));

        Path dbFile = dir.resolve("reachability").resolve("reachability-" + username + ".sqlite");
        Assert.assertTrue(Files.exists(dbFile));
        SqliteBlockReachability rdb = SqliteBlockReachability.createReachabilityDb(dbFile);
        Optional<List<Cid>> links = rdb.getLinks(root);
        Assert.assertTrue(links.isPresent());
        Assert.assertTrue(links.get().contains(leaf));

        // Add a new leaf
        Cid leaf2 = randomRaw(r);
        byte[] raw2 = new CborObject.CborList(Stream.of(leaf, leaf2)
                .map(CborObject.CborMerkleLink::new).toList()
        ).serialize();
        Cid root2 = new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, Hash.sha256(raw2));
        storage.add(writer, leaf2);
        BlockVersion rootV1b = storage.add(writer, root2);
        metadb.put(writer, root2, rootV1b.version, raw2);
        byte[] signedCas2 = signer.signMessage(new PointerUpdate(MaybeMultihash.of(root), MaybeMultihash.of(root2), Optional.of(1L)).serialize(), SigningDomain.POINTER).join();
        pointers.setPointer(writer, Optional.of(signedCas), signedCas2).join();
        usage.updateWriterUsageAtomically(writer, MaybeMultihash.of(root), MaybeMultihash.of(root2),
                Collections.emptySet(), Collections.emptySet(), 1024*1024, 0, false);
        // add a new version of the original leaf block, and check it is kept and the original is deleted
        BlockVersion leafV2 = storage.add(writer, leaf);
        gc.collect(s -> Futures.of(true));
        Assert.assertEquals(4, storage.storage.values().stream().map(Map::size).mapToInt(i -> i).sum());
        List<BlockVersion> versions2 = new ArrayList<>();
        storage.getAllBlockHashVersions(writer, versions2::addAll);
        Assert.assertEquals(3, versions2.size());
        Assert.assertTrue(versions2.contains(leafV2));
        Optional<List<Cid>> links2 = rdb.getLinks(root2);
        Assert.assertTrue(links2.isPresent());
        Assert.assertTrue(links2.get().contains(leaf));

        // now add a new version of the root
        BlockVersion rootV2 = storage.add(writer, root2);
        // delete snapshot to force a GC for user
        Files.delete(dir.resolve("pointer-snapshots")
                .resolve(username + ".cbor"));
        gc.collect(s -> Futures.of(true));
        Assert.assertEquals(4, storage.storage.values().stream().map(Map::size).mapToInt(i -> i).sum());
        List<BlockVersion> versions3 = new ArrayList<>();
        storage.getAllBlockHashVersions(writer, versions3::addAll);
        Assert.assertEquals(3, versions3.size());
        Assert.assertTrue(versions3.contains(rootV2));
        Optional<List<Cid>> links3 = rdb.getLinks(root2);
        Assert.assertTrue(links3.isPresent());
        Assert.assertTrue(links3.get().contains(leaf));

        gc.collect(s -> Futures.of(true));
        Assert.assertEquals(4, storage.storage.values().stream().map(Map::size).mapToInt(i -> i).sum());
        List<BlockVersion> versions4 = new ArrayList<>();
        storage.getAllBlockHashVersions(writer, versions4::addAll);
        Assert.assertEquals(3, versions4.size());
        Assert.assertTrue(versions4.contains(rootV2));
    }

    /** A kept root, as the PKI's at the last pin, stays with everything under it though no pointer names it. */
    @Test
    public void keptRootsAreNotCollected() throws Exception {
        Path dir = Files.createTempDirectory("peergos-gc-test");
        SqliteCommands cmds = new SqliteCommands();
        RequestCountingBlockMetadataStore metadb = new RequestCountingBlockMetadataStore(new JdbcBlockMetadataStore(getDb(), cmds));
        VersionedWriteOnlyStorage storage = new VersionedWriteOnlyStorage(metadb);
        JdbcIpnsAndSocial pointers = new JdbcIpnsAndSocial(getDb(), cmds);
        JdbcUsageStore usage = new JdbcUsageStore(getDb(), cmds);

        SigningKeyPair signer = SigningKeyPair.random(crypto.random, crypto.signer);
        PublicKeyHash writer = ContentAddressedStorage.hashKey(signer.publicSigningKey);
        Random r = new Random(7);
        Cid leaf = randomRaw(r);
        byte[] raw = new CborObject.CborList(Stream.of(leaf).map(CborObject.CborMerkleLink::new).toList()).serialize();
        Cid root = new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, Hash.sha256(raw));
        storage.add(writer, leaf);
        metadb.put(writer, root, storage.add(writer, root).version, raw);
        byte[] cas1 = signer.signMessage(new PointerUpdate(MaybeMultihash.empty(), MaybeMultihash.of(root), Optional.of(1L)).serialize(), SigningDomain.POINTER).join();
        pointers.setPointer(writer, Optional.empty(), cas1).join();
        String username = "kept";
        usage.addUserIfAbsent(username);
        usage.addWriter(username, writer);
        usage.updateWriterUsageAtomically(writer, MaybeMultihash.empty(), MaybeMultihash.of(root),
                Collections.emptySet(), Collections.emptySet(), 1024*1024, 0, false);
        usage.confirmUsage(username, writer, 10*1024*1024, false);

        Cid leaf2 = randomRaw(r);
        byte[] raw2 = new CborObject.CborList(Stream.of(leaf2).map(CborObject.CborMerkleLink::new).toList()).serialize();
        Cid root2 = new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, Hash.sha256(raw2));
        storage.add(writer, leaf2);
        metadb.put(writer, root2, storage.add(writer, root2).version, raw2);
        byte[] cas2 = signer.signMessage(new PointerUpdate(MaybeMultihash.of(root), MaybeMultihash.of(root2), Optional.of(1L)).serialize(), SigningDomain.POINTER).join();
        Assert.assertTrue(pointers.setPointer(writer, Optional.of(cas1), cas2).join());
        usage.updateWriterUsageAtomically(writer, MaybeMultihash.of(root), MaybeMultihash.of(root2),
                Collections.emptySet(), Collections.emptySet(), 1024*1024, 0, false);
        usage.confirmUsage(username, writer, 10*1024*1024, false);

        new GarbageCollector(storage, pointers, usage, new RamPki(), dir, (x, y, z, u) -> Futures.of(true), u -> Futures.of(true), true,
                owner -> List.of(root)).collect(s -> Futures.of(true));
        List<BlockVersion> held4 = new ArrayList<>();
        storage.getAllBlockHashVersions(writer, held4::addAll);
        Assert.assertEquals("the kept tree stays", 4, held4.size());

        Files.deleteIfExists(dir.resolve("pointer-snapshots").resolve(username + ".cbor"));
        new GarbageCollector(storage, pointers, usage, new RamPki(), dir, (x, y, z, u) -> Futures.of(true), u -> Futures.of(true), true)
                .collect(s -> Futures.of(true));
        List<BlockVersion> held2 = new ArrayList<>();
        storage.getAllBlockHashVersions(writer, held2::addAll);
        Assert.assertEquals("without it the old tree goes", 2, held2.size());
    }

    @Test
    public void fullGC() throws Exception {
        Path dir = Files.createTempDirectory("peergos-gc-test");
        SqliteCommands cmds = new SqliteCommands();
        RequestCountingBlockMetadataStore metadb = new RequestCountingBlockMetadataStore(new JdbcBlockMetadataStore(getDb(), cmds));

        WriteOnlyStorage storage = new WriteOnlyStorage(metadb);
        JdbcIpnsAndSocial pointers = new JdbcIpnsAndSocial(getDb(), cmds);
        JdbcUsageStore usage = new JdbcUsageStore(getDb(), cmds);

        GarbageCollector gc = new GarbageCollector(storage, pointers, usage, new RamPki(), dir, (x, y, z, u) -> Futures.of(true), u -> Futures.of(true), true);
        gc.collect(s -> Futures.of(true));

        verifyAllReachableBlocksArePresent(pointers, metadb, storage);

        // write a tree, gc and verify again
        SigningKeyPair signer = SigningKeyPair.random(crypto.random, crypto.signer);
        PublicKeyHash writer = ContentAddressedStorage.hashKey(signer.publicSigningKey);
        String username = "user";
        usage.addUserIfAbsent(username);
        usage.addWriter(username, writer);
        usage.updateWriterUsageAtomically(writer, MaybeMultihash.empty(), MaybeMultihash.of(randomCbor(new Random(42))),
                Collections.emptySet(), Collections.emptySet(), 1024*1024, 0, false);
        usage.confirmUsage(username, writer, 10*1024*1024, false);
        List<Pair<String, PublicKeyHash>> owners = usage.getAllOwners();
        Assert.assertTrue(! owners.isEmpty());

        storage.storage.put(writer, new HashMap<>());
        Cid root = generateTree(42, 1000, blocks -> blocks
                        .forEach(b -> storage.storage.get(writer).put(b, true)),
                (b, kids) -> metadb.put(writer, b, null, new BlockMetadata(10, kids, Collections.emptyList())));
        byte[] signedCas = signer.signMessage(new PointerUpdate(MaybeMultihash.empty(), MaybeMultihash.of(root), Optional.of(1L)).serialize(), SigningDomain.POINTER).join();
        pointers.setPointer(writer, Optional.empty(), signedCas).join();
        usage.updateWriterUsageAtomically(writer, MaybeMultihash.of(randomCbor(new Random(42))), MaybeMultihash.of(root),
                Collections.emptySet(), Collections.emptySet(), 1024*1024, 0, false);

        verifyAllReachableBlocksArePresent(pointers, metadb, storage);

        // test deleting a block fails to verify
        Cid toRemove = storage.storage.get(writer).keySet().stream().findAny().get();
        storage.storage.get(writer).remove(toRemove);
        try {
            verifyAllReachableBlocksArePresent(pointers, metadb, storage);
            throw new RuntimeException("Should not get here");
        } catch (IllegalStateException expected) {}
        storage.storage.get(writer).put(toRemove, true);

        metadb.resetRequestCount();
        gc.collect(s -> Futures.of(true));
        long gcMetadbGets = metadb.getRequestCount();
        verifyAllReachableBlocksArePresent(pointers, metadb, storage);
        Assert.assertTrue(gcMetadbGets < 2000);

        Path dbFile = dir.resolve("reachability").resolve("reachability-"+username+".sqlite");
        Assert.assertTrue(Files.exists(dbFile));
        SqliteBlockReachability rdb = SqliteBlockReachability.createReachabilityDb(dbFile);
        Optional<List<Cid>> links = rdb.getLinks(root);
        Assert.assertTrue(rdb.size() < 2000);
        Assert.assertTrue(links.isPresent());

        metadb.resetRequestCount();
        gc.collect(s -> Futures.of(true));
        long gcMetadbGets2 = metadb.getRequestCount();
        verifyAllReachableBlocksArePresent(pointers, metadb, storage);
        Assert.assertTrue(gcMetadbGets2 == 0);

        // test size is stable after repeated GCs
        long bigSize = Files.size(dbFile);
        gc.collect(s -> Futures.of(true));
        gc.collect(s -> Futures.of(true));
        Assert.assertEquals(bigSize, Files.size(dbFile));

        // Remove root so everything is GC'd and test db file size decreases
        usage.updateWriterUsageAtomically(writer, MaybeMultihash.of(root), MaybeMultihash.empty(),
                Collections.emptySet(), Collections.emptySet(), 1024*1024, 0, false);
        boolean setPointer = pointers.setPointer(writer, Optional.of(signedCas), signer.signMessage(new PointerUpdate(MaybeMultihash.of(root), MaybeMultihash.empty(), Optional.of(2L)).serialize(), SigningDomain.POINTER).join()).join();
        gc.collect(s -> Futures.of(true));
        long emptySize = Files.size(dbFile);
        Assert.assertTrue(emptySize < 32*1024);

        // Add a new tree
        SigningKeyPair signer2 = SigningKeyPair.random(crypto.random, crypto.signer);
        PublicKeyHash writer2 = ContentAddressedStorage.hashKey(signer2.publicSigningKey);
        storage.storage.put(writer2, new HashMap<>());
        Cid root2 = generateTree(42, 1000, blocks -> blocks
                        .forEach(b -> storage.storage.get(writer2).put(b, true)),
                (b, kids) -> metadb.put(writer2, b, null, new BlockMetadata(10, kids, Collections.emptyList())));
        byte[] signedCas2 = signer2.signMessage(new PointerUpdate(MaybeMultihash.empty(), MaybeMultihash.of(root2), Optional.of(1L)).serialize(), SigningDomain.POINTER).join();
        pointers.setPointer(writer2, Optional.empty(), signedCas2).join();
        usage.addWriter("user2", writer2);
        usage.updateWriterUsageAtomically(writer2, MaybeMultihash.empty(), MaybeMultihash.of(root2),
                Collections.emptySet(), Collections.emptySet(), 1024*1024, 0, false);

        gc.collect(s -> Futures.of(true));
        verifyAllReachableBlocksArePresent(pointers, metadb, storage);
    }

    public void verifyAllReachableBlocksArePresent(JdbcIpnsAndSocial pointers,
                                                   BlockMetadataStore meta,
                                                   DeletableContentAddressedStorage storage) {
        Map<PublicKeyHash, byte[]> roots = pointers.getAllEntries();
        for (Map.Entry<PublicKeyHash, byte[]> e : roots.entrySet()) {
            PublicKeyHash writerHash = e.getKey();
            PublicSigningKey writer = storage.getSigningKey(null, writerHash).join().get();
            byte[] bothHashes = writer.unsignMessage(e.getValue(), SigningDomain.POINTER).join();
            PointerUpdate cas = PointerUpdate.fromCbor(CborObject.fromByteArray(bothHashes));
            if (cas.updated.isPresent()) {
                Cid root = (Cid) cas.updated.get();
                verifySubtreePresent(writerHash, root, meta, storage);
            }
        }
    }

    public void verifySubtreePresent(PublicKeyHash owner,
                                     Cid block,
                                     BlockMetadataStore meta,
                                     DeletableContentAddressedStorage storage) {
        if (! storage.hasBlock(owner, block))
            throw new IllegalStateException("Absent block " + block);
        if (block.isRaw())
            return;
        BlockMetadata m = meta.get(owner, block).get();
        for (Cid link : m.links) {
            verifySubtreePresent(owner, link, meta, storage);
        }
    }

    @Test
    public void correctMarkPhase() throws Exception {
        BlockMetadataStore metadb = new JdbcBlockMetadataStore(getDb(), new SqliteCommands());

        SqliteBlockReachability reachability = new SqliteBlockReachability(getDb(), new SqliteCommands());
        PublicKeyHash owner = new PublicKeyHash(randomCbor(new Random(42)));

        int nUsers = 1;
        int nRawBlocks = 1 << 9;
        ForkJoinPool listPool = Threads.newFJPool(2, "GC-list-");
        List<ForkJoinTask<Cid>> futs = IntStream.range(0, nUsers)
                .mapToObj(i -> listPool.submit(() -> generateTree(i, nRawBlocks,
                        blocks ->  reachability.addBlocks(blocks.stream().map(c ->  new BlockVersion(c, null, true)).collect(Collectors.toList())),
                        (b, links) -> metadb.put(owner, b, null, new BlockMetadata(0, links, Collections.emptyList()))
                        )))
                .collect(Collectors.toList());
        List<Cid> roots = futs.stream()
                .map(ForkJoinTask::join)
                .collect(Collectors.toList());

        long size = reachability.size();
        Assert.assertTrue(size > 0);

        int markParallelism = 10;
        ForkJoinPool markPool = Threads.newFJPool(markParallelism, "GC-mark-");
        AtomicLong totalReachable = new AtomicLong(0);
        AtomicLong markFailures = new AtomicLong(0);
        List<ForkJoinTask<Boolean>> usageMarked = roots.stream()
                .map(r -> markPool.submit(() -> {
                    try {
                        return GarbageCollector.markReachable(owner, null, r,
                                "user-" + r, reachability, metadb, totalReachable, markFailures);
                    } catch (Exception e) {
                        e.printStackTrace();
                        throw new RuntimeException(e);
                    }
                }))
                .collect(Collectors.toList());
        usageMarked.forEach(ForkJoinTask::join);

        Assert.assertEquals("a complete walk reports no failures", 0, markFailures.get());
        List<BlockVersion> garbage = new ArrayList<>();
        reachability.getUnreachable(garbage::addAll);
        Assert.assertTrue(garbage.isEmpty());
    }

    /** With listRawFromBlockstore off, the gc discovers cbor blocks through BlockMetadataStore.listCbor
     *  rather than by listing the blockstore. Anything that call fails to report is never a candidate
     *  for collection, so a user below one batch keeps their garbage forever.
     */
    @Test
    public void garbageIsCollectedWhenCborBlocksComeFromTheMetadataStore() throws Exception {
        Path dir = Files.createTempDirectory("peergos-gc-test");
        SqliteCommands cmds = new SqliteCommands();
        BlockMetadataStore metadb = new JdbcBlockMetadataStore(getDb(), cmds);
        WriteOnlyStorage storage = new WriteOnlyStorage(metadb);
        JdbcIpnsAndSocial pointers = new JdbcIpnsAndSocial(getDb(), cmds);
        JdbcUsageStore usage = new JdbcUsageStore(getDb(), cmds);

        SigningKeyPair signer = SigningKeyPair.random(crypto.random, crypto.signer);
        PublicKeyHash writer = ContentAddressedStorage.hashKey(signer.publicSigningKey);
        String username = "user";
        usage.addUserIfAbsent(username);
        usage.addWriter(username, writer);
        usage.confirmUsage(username, writer, 10*1024*1024, false);

        // a live tree comfortably below one batch, which is where the dropped batch was the whole user
        storage.storage.put(writer, new HashMap<>());
        Cid root = generateTree(42, 10,
                blocks -> blocks.forEach(b -> storage.storage.get(writer).put(b, true)),
                (b, kids) -> metadb.put(writer, b, null, new BlockMetadata(10, kids, Collections.emptyList())));
        byte[] signedCas = signer.signMessage(new PointerUpdate(MaybeMultihash.empty(),
                MaybeMultihash.of(root), Optional.of(1L)).serialize(), SigningDomain.POINTER).join();
        pointers.setPointer(writer, Optional.empty(), signedCas).join();
        usage.updateWriterUsageAtomically(writer, MaybeMultihash.empty(), MaybeMultihash.of(root),
                Collections.emptySet(), Collections.emptySet(), 1024*1024, 0, false);

        // an unreferenced cbor block - real garbage, reachable from no pointer
        Cid garbage = randomCbor(new Random(7));
        storage.storage.get(writer).put(garbage, true);
        metadb.put(writer, garbage, null, new BlockMetadata(10, Collections.emptyList(), Collections.emptyList()));

        GarbageCollector gc = new GarbageCollector(storage, pointers, usage, new RamPki(), dir,
                (x, y, z, u) -> Futures.of(true), u -> Futures.of(true), false);
        gc.collect(s -> Futures.of(true));

        Assert.assertFalse("the unreferenced cbor block is collected",
                storage.storage.get(writer).containsKey(garbage));
        Assert.assertTrue("the live tree survives", storage.storage.get(writer).containsKey(root));
    }

    /** The sweep itself must not run on an incomplete mark. This drives the whole collect() path with
     *  a block the walk cannot resolve, and asserts nothing is deleted - without the gate the blocks
     *  below the failure are swept, which is the data loss this fixes.
     */
    @Test
    public void nothingIsSweptWhenTheMarkPhaseFailed() throws Exception {
        Path dir = Files.createTempDirectory("peergos-gc-test");
        SqliteCommands cmds = new SqliteCommands();
        BlockMetadataStore metadb = new JdbcBlockMetadataStore(getDb(), cmds);
        WriteOnlyStorage storage = new WriteOnlyStorage(metadb);
        JdbcIpnsAndSocial pointers = new JdbcIpnsAndSocial(getDb(), cmds);
        JdbcUsageStore usage = new JdbcUsageStore(getDb(), cmds);

        SigningKeyPair signer = SigningKeyPair.random(crypto.random, crypto.signer);
        PublicKeyHash writer = ContentAddressedStorage.hashKey(signer.publicSigningKey);
        String username = "user";
        usage.addUserIfAbsent(username);
        usage.addWriter(username, writer);
        usage.confirmUsage(username, writer, 10*1024*1024, false);

        storage.storage.put(writer, new HashMap<>());
        Map<Cid, List<Cid>> tree = new LinkedHashMap<>();
        Cid root = generateTree(42, 1000,
                blocks -> blocks.forEach(b -> storage.storage.get(writer).put(b, true)),
                (b, kids) -> {
                    tree.put(b, kids);
                    metadb.put(writer, b, null, new BlockMetadata(10, kids, Collections.emptyList()));
                });
        byte[] signedCas = signer.signMessage(new PointerUpdate(MaybeMultihash.empty(),
                MaybeMultihash.of(root), Optional.of(1L)).serialize(), SigningDomain.POINTER).join();
        pointers.setPointer(writer, Optional.empty(), signedCas).join();
        usage.updateWriterUsageAtomically(writer, MaybeMultihash.empty(), MaybeMultihash.of(root),
                Collections.emptySet(), Collections.emptySet(), 1024*1024, 0, false);

        // an interior block the walk can no longer resolve: its metadata is gone and WriteOnlyStorage
        // cannot serve links, so marking fails part way down a live tree
        Cid interior = tree.entrySet().stream()
                .filter(e -> ! e.getValue().isEmpty() && ! e.getKey().equals(root))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElseThrow();
        metadb.remove(writer, List.of(interior));

        int before = storage.storage.get(writer).size();
        GarbageCollector gc = new GarbageCollector(storage, pointers, usage, new RamPki(), dir,
                (x, y, z, u) -> Futures.of(true), u -> Futures.of(true), true);
        gc.collect(s -> Futures.of(true));

        Assert.assertEquals("an incomplete mark must not delete anything",
                before, storage.storage.get(writer).size());
        Assert.assertTrue("the live children of the unresolvable block are still there",
                storage.storage.get(writer).keySet().containsAll(tree.get(interior)));
    }

    /** An error while walking a tree leaves everything below it unvisited, which is indistinguishable
     *  from unreachable. The mark phase has to say that it happened, so the sweep can decline to run.
     */
    @Test
    public void aFailureWhileMarkingIsReported() throws Exception {
        BlockMetadataStore metadb = new JdbcBlockMetadataStore(getDb(), new SqliteCommands());
        SqliteBlockReachability reachability = new SqliteBlockReachability(getDb(), new SqliteCommands());
        WriteOnlyStorage storage = new WriteOnlyStorage(metadb);
        PublicKeyHash owner = new PublicKeyHash(randomCbor(new Random(42)));
        storage.storage.put(owner, new HashMap<>());

        Map<Cid, List<Cid>> tree = new LinkedHashMap<>();
        Cid root = generateTree(0, 1 << 9,
                blocks -> {
                    blocks.forEach(b -> storage.storage.get(owner).put(b, true));
                    reachability.addBlocks(blocks.stream()
                            .map(c -> new BlockVersion(c, null, true)).collect(Collectors.toList()));
                },
                (b, links) -> {
                    tree.put(b, links);
                    metadb.put(owner, b, null, new BlockMetadata(0, links, Collections.emptyList()));
                });

        // an interior block that is still stored but whose metadata has gone: present, unreadable, and
        // so of unknown reachability - the shape of a transient read failure part way down a live tree
        Cid interior = tree.entrySet().stream()
                .filter(e -> ! e.getValue().isEmpty() && ! e.getKey().equals(root))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElseThrow();
        metadb.remove(owner, List.of(interior));

        AtomicLong totalReachable = new AtomicLong(0);
        AtomicLong markFailures = new AtomicLong(0);
        GarbageCollector.markReachable(owner, storage, root, "alice",
                reachability, metadb, totalReachable, markFailures);

        Assert.assertTrue("the mark phase reported the failure", markFailures.get() > 0);

        // and this is why it has to: the subtree below the failure now looks collectable
        List<BlockVersion> garbage = new ArrayList<>();
        reachability.getUnreachable(garbage::addAll);
        Assert.assertFalse("live blocks below the failure look unreachable", garbage.isEmpty());
        Assert.assertTrue("the unvisited children are the ones at risk",
                garbage.stream().map(v -> v.cid).collect(Collectors.toSet()).containsAll(tree.get(interior)));
    }

    /** A user controls their own pointers, so a pointer to a block that was never uploaded is a state
     *  they can create at will. It must not be able to stop the gc collecting their garbage.
     */
    @Test
    public void aDanglingPointerDoesNotDisableTheSweep() throws Exception {
        Path dir = Files.createTempDirectory("peergos-gc-test");
        SqliteCommands cmds = new SqliteCommands();
        BlockMetadataStore metadb = new JdbcBlockMetadataStore(getDb(), cmds);
        WriteOnlyStorage storage = new WriteOnlyStorage(metadb);
        JdbcIpnsAndSocial pointers = new JdbcIpnsAndSocial(getDb(), cmds);
        JdbcUsageStore usage = new JdbcUsageStore(getDb(), cmds);

        SigningKeyPair signer = SigningKeyPair.random(crypto.random, crypto.signer);
        PublicKeyHash writer = ContentAddressedStorage.hashKey(signer.publicSigningKey);
        String username = "user";
        usage.addUserIfAbsent(username);
        usage.addWriter(username, writer);
        usage.confirmUsage(username, writer, 10*1024*1024, false);
        storage.storage.put(writer, new HashMap<>());

        // garbage the gc should collect
        Cid garbage = randomCbor(new Random(7));
        storage.storage.get(writer).put(garbage, true);
        metadb.put(writer, garbage, null, new BlockMetadata(10, Collections.emptyList(), Collections.emptyList()));

        // a pointer to a block that was never uploaded - costs the user nothing to create
        Cid neverUploaded = randomCbor(new Random(99));
        byte[] signedCas = signer.signMessage(new PointerUpdate(MaybeMultihash.empty(),
                MaybeMultihash.of(neverUploaded), Optional.of(1L)).serialize(), SigningDomain.POINTER).join();
        pointers.setPointer(writer, Optional.empty(), signedCas).join();

        GarbageCollector gc = new GarbageCollector(storage, pointers, usage, new RamPki(), dir,
                (x, y, z, u) -> Futures.of(true), u -> Futures.of(true), true);
        gc.collect(s -> Futures.of(true));

        Assert.assertFalse("a dangling pointer must not stop the sweep",
                storage.storage.get(writer).containsKey(garbage));
    }

    /** Blocks uploaded in a transaction that closes without a pointer update are counted by no usage, so a gc that
     *  skips a user because their pointers are unchanged would let them store unlimited garbage.
     */
    @Test
    public void garbageIsCollectedWhilePointersAreUnchanged() throws Exception {
        Path dir = Files.createTempDirectory("peergos-gc-test");
        SqliteCommands cmds = new SqliteCommands();
        BlockMetadataStore metadb = new JdbcBlockMetadataStore(getDb(), cmds);
        WriteOnlyStorage storage = new WriteOnlyStorage(metadb);
        JdbcIpnsAndSocial pointers = new JdbcIpnsAndSocial(getDb(), cmds);
        JdbcUsageStore usage = new JdbcUsageStore(getDb(), cmds);
        PublicKeyHash writer = userWithTree(storage, metadb, pointers, usage);

        AtomicInteger fullRuns = new AtomicInteger(0);
        GarbageCollector gc = new GarbageCollector(storage, pointers, usage, new RamPki(), dir,
                (x, y, z, u) -> { fullRuns.incrementAndGet(); return Futures.of(true); }, u -> Futures.of(true), true);
        gc.collect(s -> Futures.of(true));
        int live = storage.storage.get(writer).size();
        gc.collect(s -> Futures.of(true));
        Assert.assertEquals("an idle user is skipped", 1, fullRuns.get());

        Random r = new Random(3);
        for (int i = 0; i < 25; i++)
            addGarbage(writer, storage, metadb, r);
        for (int i = 0; i < 3; i++)
            gc.collect(s -> Futures.of(true));
        Assert.assertEquals("uncommitted blocks were left", live, storage.storage.get(writer).size());
    }

    @Test
    public void garbageUploadedDuringACollectionIsCollectedByTheNext() throws Exception {
        Path dir = Files.createTempDirectory("peergos-gc-test");
        SqliteCommands cmds = new SqliteCommands();
        BlockMetadataStore metadb = new JdbcBlockMetadataStore(getDb(), cmds);
        WriteOnlyStorage storage = new WriteOnlyStorage(metadb);
        JdbcIpnsAndSocial pointers = new JdbcIpnsAndSocial(getDb(), cmds);
        JdbcUsageStore usage = new JdbcUsageStore(getDb(), cmds);
        PublicKeyHash writer = userWithTree(storage, metadb, pointers, usage);

        Random r = new Random(5);
        AtomicBoolean upload = new AtomicBoolean(true);
        GarbageCollector gc = new GarbageCollector(storage, pointers, usage, new RamPki(), dir,
                (x, y, z, u) -> {
                    // after the listing, so this run can't see them
                    if (upload.getAndSet(false))
                        for (int i = 0; i < 5; i++)
                            addGarbage(writer, storage, metadb, r);
                    return Futures.of(true);
                }, u -> Futures.of(true), true);
        gc.collect(s -> Futures.of(true));
        int afterFirst = storage.storage.get(writer).size();
        gc.collect(s -> Futures.of(true));
        Assert.assertEquals("blocks uploaded during the first run are collected by the second",
                afterFirst - 5, storage.storage.get(writer).size());
    }

    private PublicKeyHash userWithTree(WriteOnlyStorage storage,
                                       BlockMetadataStore metadb,
                                       JdbcIpnsAndSocial pointers,
                                       JdbcUsageStore usage) {
        SigningKeyPair signer = SigningKeyPair.random(crypto.random, crypto.signer);
        PublicKeyHash writer = ContentAddressedStorage.hashKey(signer.publicSigningKey);
        String username = "user";
        usage.addUserIfAbsent(username);
        usage.addWriter(username, writer);
        usage.confirmUsage(username, writer, 10*1024*1024, false);
        storage.storage.put(writer, new HashMap<>());
        Cid root = generateTree(42, 10,
                blocks -> blocks.forEach(b -> storage.storage.get(writer).put(b, true)),
                (b, kids) -> metadb.put(writer, b, null, new BlockMetadata(10, kids, Collections.emptyList())));
        byte[] signedCas = signer.signMessage(new PointerUpdate(MaybeMultihash.empty(),
                MaybeMultihash.of(root), Optional.of(1L)).serialize(), SigningDomain.POINTER).join();
        pointers.setPointer(writer, Optional.empty(), signedCas).join();
        usage.updateWriterUsageAtomically(writer, MaybeMultihash.empty(), MaybeMultihash.of(root),
                Collections.emptySet(), Collections.emptySet(), 1024*1024, 0, false);
        return writer;
    }

    private void addGarbage(PublicKeyHash writer, WriteOnlyStorage storage, BlockMetadataStore metadb, Random r) {
        Cid garbage = r.nextBoolean() ? randomRaw(r) : randomCbor(r);
        storage.storage.get(writer).put(garbage, true);
        metadb.put(writer, garbage, null, new BlockMetadata(10, Collections.emptyList(), Collections.emptyList()));
    }

    private Cid generateTree(int seed, int nLeafBlocksLeft, Consumer<List<Cid>> listConsumer, BiConsumer<Cid, List<Cid>> linksConsumer) {
        Random r = new Random(seed);
        List<Cid> buffer = new ArrayList<>(1000);
        Cid root = generateTree(r, nLeafBlocksLeft, buffer, listConsumer, linksConsumer);
        listConsumer.accept(List.of(root));
        listConsumer.accept(buffer);
        System.out.println("Generated tree " + seed);
        return root;
    }

    private Cid generateTree(Random r, int nLeafBlocksLeft, List<Cid> buffer, Consumer<List<Cid>> listConsumer, BiConsumer<Cid, List<Cid>> linksConsumer) {
        if (nLeafBlocksLeft <= 5) {
            List<Cid> leaves = IntStream.range(0, nLeafBlocksLeft)
                    .mapToObj(i -> Math.random() < 0.5 ?
                            randomRaw(r) :
                            randomCbor(r))
                    .toList();
            for (Cid leaf : leaves) {
                linksConsumer.accept(leaf, Collections.emptyList());
            }
            byte[] raw = new CborObject.CborList(leaves.stream()
                    .map(CborObject.CborMerkleLink::new).toList()
            ).serialize();
            Cid parent = new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, Hash.sha256(raw));

            linksConsumer.accept(parent, leaves);
            buffer.addAll(leaves);
            buffer.add(parent);
            return parent;
        }
        int nLeft = nLeafBlocksLeft / 2;
        Cid left = generateTree(r, nLeft, buffer, listConsumer, linksConsumer);
        Cid right = generateTree(r, nLeafBlocksLeft - nLeft, buffer, listConsumer, linksConsumer);
        byte[] raw = new CborObject.CborList(List.of(
                new CborObject.CborMerkleLink(left),
                new CborObject.CborMerkleLink(right)
        )).serialize();
        Cid root = new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, Hash.sha256(raw));
        linksConsumer.accept(root, List.of(left, right));
        buffer.add(left);
        buffer.add(right);
        if (buffer.size() > 1000) {
            listConsumer.accept(buffer);
            buffer.clear();
        }
        return root;
    }

    private Cid randomRaw(Random r) {
        byte[] hash = new byte[32];
        r.nextBytes(hash);
        return new Cid(1, Cid.Codec.Raw, Multihash.Type.sha2_256, hash);
    }

    private Cid randomCbor(Random r) {
        byte[] hash = new byte[32];
        r.nextBytes(hash);
        return new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, hash);
    }
}