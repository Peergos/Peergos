package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.corenode.*;
import peergos.server.space.*;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** A block that is garbage when it is listed, but written again before it is deleted, must be kept. */
public class GCConcurrentWriteTests {
    private static final Crypto crypto = Main.initCrypto();
    private static final String USERNAME = "user";

    private static Supplier<Connection> getDb() throws Exception {
        Connection instance = new Sqlite.UncloseableConnection(Sqlite.build(":memory:"));
        return () -> instance;
    }

    /** Runs a write just after the gc's last read of open transactions, after its last pointer read, or during its first deletion */
    private static class Hooked extends DelegatingDeletableStorage {
        private int pendingReads = 0;
        Runnable afterLastCheck = () -> {};
        Runnable duringDelete = () -> {};
        Runnable beforeMark = () -> {};

        Hooked(DeletableContentAddressedStorage target) {
            super(target);
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }

        @Override
        public List<Cid> getOpenTransactionBlocks(PublicKeyHash owner) {
            List<Cid> open = super.getOpenTransactionBlocks(owner);
            if (++pendingReads == 2)
                afterLastCheck.run();
            return open;
        }

        @Override
        public Set<Cid> startDeleting(String batch, Set<PublicKeyHash> owners, List<Cid> blocks) {
            Runnable r = beforeMark;
            beforeMark = () -> {};
            r.run();
            return super.startDeleting(batch, owners, blocks);
        }

        @Override
        public void bulkDelete(PublicKeyHash owner, List<BlockVersion> blocks) {
            Runnable r = duringDelete;
            duringDelete = () -> {};
            r.run();
            super.bulkDelete(owner, blocks);
        }
    }

    private record Setup(Hooked storage, FileContentAddressedStorage files, BlockMetadataStore metadb, GarbageCollector gc,
                         JdbcIpnsAndSocial pointers, SigningKeyPair signer, PublicKeyHash writer, byte[] leaf, Cid leafCid, byte[] root, Cid rootCid, Cid garbageCid) {}

    private static final List<byte[]> NONE = List.of(new byte[0]);

    /** A leaf and a root naming it, and another block, all written in a closed transaction with no pointer, so garbage */
    private static Setup setup() throws Exception {
        Path dir = Files.createTempDirectory("peergos-gc-test");
        SqliteCommands cmds = new SqliteCommands();
        BlockMetadataStore metadb = new JdbcBlockMetadataStore(getDb(), cmds);
        JdbcIpnsAndSocial pointers = new JdbcIpnsAndSocial(getDb(), cmds);
        JdbcUsageStore usage = new JdbcUsageStore(getDb(), cmds);
        RamPki pki = new RamPki() {
            @Override
            public CompletableFuture<String> getUsername(PublicKeyHash key) {
                return Futures.of(USERNAME);
            }
        };
        Cid ourId = new Cid(1, Cid.Codec.LibP2pKey, Multihash.Type.sha2_256, crypto.random.randomBytes(32));
        FileContentAddressedStorage files = new FileContentAddressedStorage(dir.resolve("blocks"), ourId,
                JdbcTransactionStore.build(getDb(), cmds), (b, d, s, auth) -> Futures.of(true), new PartitionStatus() {
                    public boolean isDone() { return true; }
                    public void complete() {}
                }, crypto.hasher, "localhost");
        files.setPki(pki);
        Hooked storage = new Hooked(new MetadataCachingStorage(files, metadb, usage, crypto.hasher));
        GarbageCollector gc = new GarbageCollector(storage, pointers, usage, pki, dir, (x, y, z, u) -> Futures.of(true), u -> Futures.of(true), true);

        SigningKeyPair signer = SigningKeyPair.random(crypto.random, crypto.signer);
        PublicKeyHash writer = ContentAddressedStorage.hashKey(signer.publicSigningKey);
        byte[] leaf = crypto.random.randomBytes(1000);
        byte[] garbage = crypto.random.randomBytes(1000);
        TransactionId first = storage.startTransaction(writer).join();
        Cid leafCid = storage.putRaw(writer, writer, NONE, List.of(leaf), first, x -> {}).join().get(0);
        Cid garbageCid = storage.putRaw(writer, writer, NONE, List.of(garbage), first, x -> {}).join().get(0);
        byte[] root = new CborObject.CborList(List.of(new CborObject.CborMerkleLink(leafCid))).serialize();
        Cid rootCid = storage.put(writer, writer, NONE, List.of(root), first).join().get(0);
        storage.closeTransaction(writer, first).join();
        usage.addUserIfAbsent(USERNAME);
        usage.addWriter(USERNAME, writer);
        return new Setup(storage, files, metadb, gc, pointers, signer, writer, leaf, leafCid, root, rootCid, garbageCid);
    }

    private static void writeAgain(Setup s, TransactionId tid) {
        s.storage.putRaw(s.writer, s.writer, NONE, List.of(s.leaf), tid, x -> {}).join();
        s.storage.put(s.writer, s.writer, NONE, List.of(s.root), tid).join();
    }

    private static void assertKeptThenCollected(Setup s, TransactionId again) {
        Assert.assertFalse("garbage is still collected", s.files.hasBlock(s.writer, s.garbageCid));
        Assert.assertTrue("lost a raw block that was written during the gc", s.files.hasBlock(s.writer, s.leafCid));
        Assert.assertTrue("lost a cbor block that was written during the gc", s.files.hasBlock(s.writer, s.rootCid));
        Assert.assertTrue(s.metadb.get(s.writer, s.rootCid).isPresent());

        // once nothing holds them they are garbage again
        s.storage.closeTransaction(s.writer, again).join();
        s.gc.collect(x -> Futures.of(true));
        Assert.assertFalse(s.files.hasBlock(s.writer, s.leafCid));
        Assert.assertFalse(s.files.hasBlock(s.writer, s.rootCid));
    }

    @Test
    public void aBlockWrittenAgainBeforeDeletionIsKept() throws Exception {
        Setup s = setup();
        TransactionId again = s.storage.startTransaction(s.writer).join();
        s.storage.afterLastCheck = () -> writeAgain(s, again);
        s.gc.collect(x -> Futures.of(true));
        assertKeptThenCollected(s, again);
    }

    @Test
    public void aBlockCommittedAfterTheLastPointerReadIsKept() throws Exception {
        Setup s = setup();
        s.storage.beforeMark = () -> {
            TransactionId again = s.storage.startTransaction(s.writer).join();
            writeAgain(s, again);
            byte[] signed = s.signer.signMessage(new PointerUpdate(MaybeMultihash.empty(), MaybeMultihash.of(s.rootCid),
                    Optional.of(1L)).serialize(), SigningDomain.POINTER).join();
            s.pointers.setPointer(s.writer, Optional.empty(), signed).join();
            s.storage.closeTransaction(s.writer, again).join();
        };
        s.gc.collect(x -> Futures.of(true));
        Assert.assertFalse("garbage is still collected", s.files.hasBlock(s.writer, s.garbageCid));
        Assert.assertTrue("lost a raw block committed during the gc", s.files.hasBlock(s.writer, s.leafCid));
        Assert.assertTrue("lost a cbor block committed during the gc", s.files.hasBlock(s.writer, s.rootCid));

        // the next gc reaches them from the pointer, and the closed transaction's rows are gone
        Assert.assertTrue(s.storage.getOpenTransactionBlocks(s.writer).isEmpty());
        s.gc.collect(x -> Futures.of(true));
        Assert.assertTrue(s.files.hasBlock(s.writer, s.leafCid));
        Assert.assertTrue(s.files.hasBlock(s.writer, s.rootCid));
    }

    @Test
    public void aBlockWrittenAgainDuringDeletionIsStoredAfterIt() throws Exception {
        Setup s = setup();
        TransactionId again = s.storage.startTransaction(s.writer).join();
        CompletableFuture<Boolean> written = new CompletableFuture<>();
        s.storage.duringDelete = () -> {
            Thread.ofVirtual().start(() -> {
                writeAgain(s, again);
                written.complete(true);
            });
            // time for the write to land before the deletion, if nothing stops it
            Threads.sleep(500);
            Assert.assertFalse("a write of a block being deleted didn't wait", written.isDone());
        };
        s.gc.collect(x -> Futures.of(true));
        written.get(10, TimeUnit.SECONDS);
        assertKeptThenCollected(s, again);
    }

    @Test
    public void aStoppedGcStopsKeepingClosedTransactions() throws Exception {
        Supplier<Connection> db = getDb();
        JdbcTransactionStore store = JdbcTransactionStore.build(db, new SqliteCommands());
        PublicKeyHash owner = new PublicKeyHash(new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, crypto.random.randomBytes(32)));
        Cid block = new Cid(1, Cid.Codec.Raw, Multihash.Type.sha2_256, crypto.random.randomBytes(32));

        store.markCollecting(owner, "gc");
        TransactionId kept = store.startTransaction(owner);
        store.addBlock(block, kept, owner);
        store.closeTransaction(owner, kept);
        Assert.assertEquals("closed during a gc, so kept", List.of(block), store.getOpenTransactionBlocks(owner));

        // the gc stopped without finishing, and its mark has gone stale
        try (PreparedStatement age = db.get().prepareStatement("UPDATE gc_collecting SET time = 0;")) {
            age.executeUpdate();
        }
        TransactionId after = store.startTransaction(owner);
        Cid other = new Cid(1, Cid.Codec.Raw, Multihash.Type.sha2_256, crypto.random.randomBytes(32));
        store.addBlock(other, after, owner);
        store.closeTransaction(owner, after);
        Assert.assertEquals("a stale mark keeps nothing", List.of(block), store.getOpenTransactionBlocks(owner));

        // the next gc of the owner drops what the stopped one kept
        store.markCollecting(owner, "next");
        Assert.assertTrue(store.getOpenTransactionBlocks(owner).isEmpty());
        store.finishCollecting(owner, "next");
    }
}
