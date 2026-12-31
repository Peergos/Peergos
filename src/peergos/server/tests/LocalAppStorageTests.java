package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.shared.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

/** The local app acknowledges a page's blocks before the remote server has them, so whatever makes them reachable has to
 *  wait for them, and fail if they didn't make it. */
public class LocalAppStorageTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final PublicKeyHash OWNER = new PublicKeyHash(RAMStorage.hashToCid("owner".getBytes(), true));
    private static final String TID = "1", OTHER_TID = "2";

    private static class Remote extends DelegatingStorage {
        final List<CompletableFuture<Boolean>> writes = new CopyOnWriteArrayList<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<CompletableFuture<Boolean>> reads = new CopyOnWriteArrayList<>();
        volatile boolean hold = false;

        Remote() {
            super(null);
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }

        @Override
        public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner, PublicKeyHash writer, List<byte[]> signatures,
                                                   List<byte[]> blocks, TransactionId tid, ProgressConsumer<Long> progress) {
            CompletableFuture<Boolean> write = new CompletableFuture<>();
            writes.add(write);
            if (! hold)
                write.complete(true);
            return write.thenApply(x -> blocks.stream().map(b -> RAMStorage.hashToCid(b, true)).collect(Collectors.toList()));
        }

        @Override
        public CompletableFuture<List<Cid>> bulkCommit(PublicKeyHash owner, BulkCommit commit) {
            calls.add("commit");
            return Futures.of(Collections.emptyList());
        }

        @Override
        public CompletableFuture<Boolean> closeTransaction(PublicKeyHash owner, TransactionId tid) {
            calls.add("close");
            return Futures.of(true);
        }

        @Override
        public CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash owner, List<Cid> hashes, List<BatWithId> bats,
                                                                           Hasher h, ProgressConsumer<Long> monitor, double factor) {
            CompletableFuture<Boolean> read = new CompletableFuture<>();
            reads.add(read);
            monitor.accept(7L);
            return read.thenApply(x -> hashes.stream()
                    .map(c -> new FragmentWithHash(new Fragment(c.toBytes()), Optional.of(c)))
                    .collect(Collectors.toList()));
        }
    }

    private static byte[] block(int seed) {
        byte[] res = new byte[1024 * 1024];
        new Random(seed).nextBytes(res);
        return res;
    }

    private static CompletableFuture<List<Cid>> put(LocalAppStorage storage, int seed, String tid) {
        return storage.putRaw(OWNER, OWNER, List.of(new byte[64]), List.of(block(seed)), new TransactionId(tid), x -> {});
    }

    // each request parses its own instance of the transaction's id
    private static BulkCommit commit(String tid) {
        return new BulkCommit(Optional.of(new TransactionId(tid)), Collections.emptyList());
    }

    /** Quick writes first, so that later ones are acknowledged early */
    private static LocalAppStorage onFastLink(Remote remote) {
        LocalAppStorage storage = new LocalAppStorage(remote, crypto.hasher);
        for (int i = 0; i < 4; i++)
            put(storage, i, TID).join();
        remote.writes.clear();
        remote.hold = true;
        return storage;
    }

    @Test
    public void onlyTheStartingWindowIsAcknowledgedBeforeAnyWriteFinishes() {
        Remote remote = new Remote();
        remote.hold = true;
        LocalAppStorage storage = new LocalAppStorage(remote, crypto.hasher);
        List<CompletableFuture<List<Cid>>> puts = IntStream.range(0, 9)
                .mapToObj(i -> put(storage, i, TID))
                .collect(Collectors.toList());
        Assert.assertEquals(8, puts.stream().filter(CompletableFuture::isDone).count());
        Assert.assertFalse(puts.get(8).isDone());
        remote.writes.get(8).complete(true);
        Assert.assertEquals(List.of(RAMStorage.hashToCid(block(8), true)), puts.get(8).join());
    }

    @Test
    public void anAcknowledgedBlockIsServedUntilWritten() {
        Remote remote = new Remote();
        LocalAppStorage storage = onFastLink(remote);
        Cid cid = put(storage, 10, TID).join().get(0);
        Assert.assertArrayEquals(block(10), storage.getRaw(OWNER, cid, Optional.empty()).join().get());
        ChunkBlocks chunk = storage.readChunkBlocks(OWNER, List.of(new BlockMirrorCap(cid, Optional.empty()))).join();
        Assert.assertArrayEquals(block(10), chunk.blocks.get(0));
        Assert.assertTrue("nothing asked of the remote", remote.reads.isEmpty());

        remote.writes.get(0).complete(true);
        storage.readChunkBlocks(OWNER, List.of(new BlockMirrorCap(cid, Optional.empty())));
        Assert.assertEquals("read from the remote once written", 1, remote.reads.size());
    }

    @Test
    public void commitWaitsForAcknowledgedBlocks() {
        Remote remote = new Remote();
        LocalAppStorage storage = onFastLink(remote);
        Assert.assertEquals(List.of(RAMStorage.hashToCid(block(10), true)), put(storage, 10, TID).join());
        put(storage, 11, TID).join();

        CompletableFuture<List<Cid>> commit = storage.bulkCommit(OWNER, commit(TID));
        remote.writes.get(0).complete(true);
        Assert.assertFalse(commit.isDone());
        Assert.assertEquals(List.of(), remote.calls);
        remote.writes.get(1).complete(true);
        commit.join();
        Assert.assertEquals(List.of("commit"), remote.calls);
    }

    @Test
    public void commitFailsIfAnAcknowledgedBlockDid() {
        Remote remote = new Remote();
        LocalAppStorage storage = onFastLink(remote);
        put(storage, 10, TID).join();
        remote.writes.get(0).completeExceptionally(new IllegalStateException("Storage quota reached!"));
        try {
            storage.bulkCommit(OWNER, commit(TID)).join();
            Assert.fail("Committed without its blocks!");
        } catch (CompletionException e) {
            Assert.assertEquals("Storage quota reached!", peergos.shared.util.Exceptions.getRootCause(e).getMessage());
        }
        Assert.assertEquals(List.of(), remote.calls);
        // another transaction's commit doesn't depend on it
        storage.bulkCommit(OWNER, commit(OTHER_TID)).join();
    }

    private static MutablePointers pointers(LocalAppStorage storage, Remote remote) {
        return storage.afterWrites(new MutablePointers() {
            @Override
            public CompletableFuture<Boolean> setPointer(PublicKeyHash owner, PublicKeyHash writer, byte[] signed) {
                remote.calls.add("pointer");
                return Futures.of(true);
            }

            @Override
            public CompletableFuture<Boolean> setPointers(PublicKeyHash owner, List<SignedPointerUpdate> updates) {
                remote.calls.add("pointers");
                return Futures.of(true);
            }

            @Override
            public void recordApplied(PublicKeyHash owner, List<SignedPointerUpdate> updates) {
                updates.forEach(u -> remote.calls.add("applied"));
            }

            @Override
            public CompletableFuture<Optional<byte[]>> getPointer(PublicKeyHash owner, PublicKeyHash writer) {
                return Futures.of(Optional.empty());
            }

            @Override
            public MutablePointers clearCache() {
                return this;
            }
        });
    }

    @Test
    public void theAppsPointersHearOfTheUpdatesInACommit() {
        Remote remote = new Remote();
        LocalAppStorage storage = new LocalAppStorage(remote, crypto.hasher);
        pointers(storage, remote);
        SignedPointerUpdate update = new SignedPointerUpdate(OWNER, new byte[64]);
        storage.bulkCommit(OWNER, new BulkCommit(Optional.empty(), List.of(
                new WriterCommit(OWNER, List.of(), List.of(), List.of(), Optional.of(update), Optional.empty())))).join();
        Assert.assertEquals(List.of("commit", "applied"), remote.calls);
    }

    private static Throwable failure(CompletableFuture<?> f) {
        try {
            f.join();
        } catch (CompletionException e) {
            return peergos.shared.util.Exceptions.getRootCause(e);
        }
        throw new AssertionError("Didn't fail");
    }

    @Test
    public void aFailedAcknowledgedBlockFailsEveryRetryUntilItsTransactionCloses() {
        Remote remote = new Remote();
        LocalAppStorage storage = onFastLink(remote);
        MutablePointers pointers = pointers(storage, remote);
        put(storage, 10, TID).join();
        remote.writes.get(0).completeExceptionally(new IllegalStateException("Storage quota reached!"));
        for (int attempt = 0; attempt < 3; attempt++) {
            failure(storage.bulkCommit(OWNER, commit(TID)));
            failure(pointers.setPointers(OWNER, Collections.emptyList()));
            failure(pointers.setPointer(OWNER, OWNER, new byte[0]));
        }
        Assert.assertEquals(List.of(), remote.calls);

        storage.closeTransaction(OWNER, new TransactionId(TID)).join();
        pointers.setPointers(OWNER, Collections.emptyList()).join();
        Assert.assertEquals(List.of("close", "pointers"), remote.calls);
    }

    @Test
    public void aRateLimitedAcknowledgedBlockIsNotReportedAsRateLimited() {
        Remote remote = new Remote();
        LocalAppStorage storage = onFastLink(remote);
        put(storage, 10, TID).join();
        remote.writes.get(0).completeExceptionally(new RateLimitException());
        Throwable t = failure(storage.bulkCommit(OWNER, commit(TID)));
        Assert.assertFalse(t instanceof RateLimitException);
        Assert.assertFalse(failure(storage.bulkCommit(OWNER, commit(TID))) instanceof RateLimitException);
    }

    @Test
    public void transactionCloseAndPointerUpdatesWait() {
        Remote remote = new Remote();
        LocalAppStorage storage = onFastLink(remote);
        MutablePointers pointers = pointers(storage, remote);
        put(storage, 10, TID).join();
        CompletableFuture<Boolean> one = pointers.setPointer(OWNER, OWNER, new byte[0]);
        CompletableFuture<Boolean> many = pointers.setPointers(OWNER, Collections.emptyList());
        CompletableFuture<Boolean> close = storage.closeTransaction(OWNER, new TransactionId(TID));
        Assert.assertEquals(List.of(), remote.calls);
        remote.writes.get(0).complete(true);
        one.join();
        many.join();
        close.join();
        Assert.assertEquals(Set.of("pointer", "pointers", "close"), new HashSet<>(remote.calls));
    }

    @Test
    public void unwrittenBytesAreBounded() {
        Remote remote = new Remote();
        LocalAppStorage storage = onFastLink(remote);
        List<CompletableFuture<List<Cid>>> puts = IntStream.range(0, 14)
                .mapToObj(i -> put(storage, 10 + i, TID))
                .collect(Collectors.toList());
        // as many as the starting window and the 4 quick writes before allow
        Assert.assertEquals(12, puts.stream().filter(CompletableFuture::isDone).count());
        Assert.assertEquals(14, remote.writes.size());
    }

    /** The starting window's worth of writes, held, with any taking over 100ms counted as slow */
    private static LocalAppStorage fullWindow(Remote remote) {
        remote.hold = true;
        LocalAppStorage storage = new LocalAppStorage(remote, crypto.hasher, 100);
        for (int i = 0; i < 8; i++)
            Assert.assertTrue(put(storage, i, TID).isDone());
        return storage;
    }

    @Test
    public void oneSlowWriteKeepsTheWindow() throws Exception {
        Remote remote = new Remote();
        LocalAppStorage storage = fullWindow(remote);
        Thread.sleep(150);
        remote.writes.get(0).complete(true);
        Assert.assertTrue(put(storage, 10, TID).isDone());
    }

    @Test
    public void slowWritesInARowShrinkTheWindow() throws Exception {
        Remote remote = new Remote();
        LocalAppStorage storage = fullWindow(remote);
        Thread.sleep(150);
        remote.writes.get(0).complete(true);
        remote.writes.get(1).complete(true);
        // half the window, with 6 of the first 8 still unwritten
        Assert.assertFalse(put(storage, 10, TID).isDone());
    }

    @Test
    public void chunkReadReportsProgressAndIsFetchedOnce() {
        Remote remote = new Remote();
        LocalAppStorage storage = new LocalAppStorage(remote, crypto.hasher);
        List<Cid> cids = List.of(RAMStorage.hashToCid(block(1), true), RAMStorage.hashToCid(block(2), true));
        List<BlockMirrorCap> caps = cids.stream().map(c -> new BlockMirrorCap(c, Optional.empty())).collect(Collectors.toList());

        ChunkBlocks partial = storage.readChunkBlocks(OWNER, caps).join();
        Assert.assertEquals(7, partial.bytesDone);
        Assert.assertTrue(partial.blocks.isEmpty());
        CompletableFuture<ChunkBlocks> rest = storage.readChunkBlocks(OWNER, caps);
        remote.reads.get(0).complete(true);
        ChunkBlocks done = ChunkBlocks.fromCbor(rest.join().toCbor());
        Assert.assertEquals(1, remote.reads.size());
        Assert.assertArrayEquals(cids.get(1).toBytes(), done.blocks.get(1));
    }

    @Test
    public void chunkReadsAreAdvertisedOnlyByTheLocalApp() {
        BlockStoreProperties plain = BlockStoreProperties.empty();
        Assert.assertFalse(BlockStoreProperties.fromCbor(plain.toCbor()).chunkReads);
        Assert.assertTrue(BlockStoreProperties.fromCbor(plain.withChunkReads().toCbor()).chunkReads);
    }
}
