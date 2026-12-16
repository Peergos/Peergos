package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.stream.*;

public class UsageCalculationTests {
    private static final Crypto crypto = Main.initCrypto();
    private static final PublicKeyHash owner = new PublicKeyHash(
            new Cid(Cid.V1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, new byte[32]));

    private final RAMStorage ram = new RAMStorage(crypto.hasher);
    private final AtomicLong stored = new AtomicLong();

    private Cid put(Cborable block) {
        byte[] raw = block.serialize();
        stored.addAndGet(raw.length);
        TransactionId tid = ram.startTransaction(owner).join();
        return ram.put(owner, owner, List.of(new byte[0]), List.of(raw), tid).join().get(0);
    }

    /** Every block of the tree is distinct, so its size is the bytes stored for it */
    private Cid tree(String label, int depth, int width) {
        List<Cborable> children = new ArrayList<>();
        children.add(new CborObject.CborString(label));
        if (depth > 0)
            IntStream.range(0, width)
                    .forEach(i -> children.add(new CborObject.CborMerkleLink(tree(label + "/" + i, depth - 1, width))));
        return put(new CborObject.CborList(children));
    }

    private static class SlowLookups extends DelegatingDeletableStorage {
        final AtomicInteger inFlight = new AtomicInteger(), peak = new AtomicInteger(), lookups = new AtomicInteger();
        volatile int failAt = -1;

        SlowLookups(DeletableContentAddressedStorage target) {
            super(target);
        }

        private <V> V lookup(Callable<V> read) {
            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                Thread.sleep(2);
                if (lookups.incrementAndGet() == failAt)
                    throw new IllegalStateException("Connection is not available");
                return read.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                inFlight.decrementAndGet();
            }
        }

        @Override
        public CompletableFuture<BlockMetadata> getBlockMetadata(PublicKeyHash owner, Cid block) {
            return lookup(() -> super.getBlockMetadata(owner, block));
        }

        @Override
        public CompletableFuture<Optional<Integer>> getSize(PublicKeyHash owner, Multihash block) {
            return lookup(() -> super.getSize(owner, block));
        }

        @Override
        public CompletableFuture<List<Cid>> getLinks(PublicKeyHash owner, Cid root, List<Multihash> peerids) {
            return lookup(() -> super.getLinks(owner, root, peerids));
        }
    }

    @Test(timeout = 60_000)
    public void aCalculationIsBounded() throws Exception {
        Cid before = tree("before", 2, 10);
        long beforeSize = stored.getAndSet(0);
        Cid after = tree("the tree after", 2, 14);
        long afterSize = stored.get();

        SlowLookups storage = new SlowLookups(ram);
        long change = storage.getChangeInContainedSize(owner, before, after).get();
        Assert.assertEquals(afterSize - beforeSize, change);
        Assert.assertTrue("peak lookups " + storage.peak, storage.peak.get() <= DeletableContentAddressedStorage.USAGE_PARALLELISM);
        Assert.assertTrue("lookups run in parallel", storage.peak.get() > 1);
    }

    private static class CountingMetadata extends RamBlockMetadataStore {
        final AtomicInteger queries = new AtomicInteger();

        @Override
        public Map<Cid, BlockMetadata> getAll(PublicKeyHash owner, List<Cid> blocks) {
            Assert.assertTrue(blocks.size() <= MAX_LOOKUP);
            queries.incrementAndGet();
            return super.getAll(owner, blocks);
        }
    }

    private static class WithMetadata extends SlowLookups {
        private final BlockMetadataStore metadata;

        WithMetadata(DeletableContentAddressedStorage target, BlockMetadataStore metadata) {
            super(target);
            this.metadata = metadata;
        }

        @Override
        public Optional<BlockMetadataStore> getBlockMetadataStore() {
            return Optional.of(metadata);
        }
    }

    private long treeSize(Cid block) {
        if (block.isIdentity())
            return 0;
        long total = ram.getSize(owner, block).join().get();
        for (Cid link : ram.getLinks(owner, block, List.of()).join())
            total += treeSize(link);
        return total;
    }

    private void record(BlockMetadataStore metadata, Cid block, Predicate<Cid> include) {
        if (block.isIdentity())
            return;
        if (include.test(block))
            metadata.put(owner, block, null, ram.getBlockMetadata(owner, block).join());
        for (Cid link : ram.getLinks(owner, block, List.of()).join())
            record(metadata, link, include);
    }

    @Test(timeout = 60_000)
    public void recordedBlocksAreLookedUpTogether() throws Exception {
        Cid before = tree("before", 2, 30);
        Cid after = tree("the tree after", 2, 40);
        CountingMetadata metadata = new CountingMetadata();
        record(metadata, before, c -> true);
        record(metadata, after, c -> true);

        WithMetadata storage = new WithMetadata(ram, metadata);
        Assert.assertEquals(treeSize(after) - treeSize(before), (long) storage.getChangeInContainedSize(owner, before, after).get());
        Assert.assertEquals("no block was looked up alone", 0, storage.lookups.get());
        Assert.assertTrue(metadata.queries + " queries for 2572 blocks", metadata.queries.get() <= 12);

        metadata.queries.set(0);
        Assert.assertEquals(treeSize(after), storage.getRecursiveBlockSizeSync(owner, after, List.of()));
        Assert.assertEquals(0, storage.lookups.get());
        Assert.assertTrue(metadata.queries + " queries for 1641 blocks", metadata.queries.get() <= 8);
    }

    /** Trees that share blocks, repeat them, and hold identity links, with only some of their metadata recorded */
    @Test(timeout = 120_000)
    public void matchesTheSizesOfTheTrees() throws Exception {
        Random r = new Random(42);
        Cid identity = new Cid(1, Cid.Codec.DagCbor, Multihash.Type.id, new CborObject.CborString("inline").toByteArray());
        for (int round = 0; round < 60; round++) {
            List<Cid> level = new ArrayList<>(List.of(identity));
            for (int i = 0; i < 8; i++)
                level.add(put(new CborObject.CborString("leaf" + round + "/" + i + "x".repeat(r.nextInt(50)))));
            List<Cid> blocks = new ArrayList<>(level);
            for (int i = 0; i < 25; i++) {
                List<Cborable> links = new ArrayList<>(List.of(new CborObject.CborString("node" + round + "/" + i)));
                for (int l = r.nextInt(4); l >= 0; l--)
                    links.add(new CborObject.CborMerkleLink(blocks.get(r.nextInt(blocks.size()))));
                blocks.add(put(new CborObject.CborList(links)));
            }
            Cid before = blocks.get(9 + r.nextInt(blocks.size() - 9)), after = blocks.get(9 + r.nextInt(blocks.size() - 9));
            BlockMetadataStore metadata = new RamBlockMetadataStore();
            Predicate<Cid> some = c -> c.hashCode() % 3 != 0;
            record(metadata, before, some);
            record(metadata, after, some);

            WithMetadata storage = new WithMetadata(ram, metadata);
            Assert.assertEquals("round " + round, treeSize(after) - treeSize(before),
                    (long) storage.getChangeInContainedSize(owner, before, after).get());
            Assert.assertEquals("round " + round, treeSize(after), storage.getRecursiveBlockSizeSync(owner, after, List.of()));
        }
    }

    @Test(timeout = 60_000)
    public void theFirstErrorIsReported() throws Exception {
        Cid before = tree("before", 1, 100);
        Cid after = tree("after", 1, 100);
        for (int i = 0; i < 50; i++) {
            SlowLookups storage = new SlowLookups(ram);
            storage.failAt = 3 + i;
            try {
                storage.getChangeInContainedSize(owner, before, after).get();
                Assert.fail("should have failed");
            } catch (ExecutionException e) {
                Assert.assertEquals("Connection is not available", peergos.shared.util.Exceptions.getRootCause(e).getMessage());
            }
        }
    }

    @Test(timeout = 60_000)
    public void aFailedCalculationStops() throws Exception {
        Cid before = tree("before", 2, 20);
        Cid after = tree("after", 2, 20);

        SlowLookups storage = new SlowLookups(ram);
        storage.failAt = 10;
        try {
            storage.getChangeInContainedSize(owner, before, after).get();
            Assert.fail("should have failed");
        } catch (ExecutionException expected) {}
        Thread.sleep(200);
        int afterFailure = storage.lookups.get();
        Thread.sleep(300);
        Assert.assertEquals("nothing is still walking", afterFailure, storage.lookups.get());
        Assert.assertTrue("the rest of the walk was dropped", afterFailure < 400);
    }
}
