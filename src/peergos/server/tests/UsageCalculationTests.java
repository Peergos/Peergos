package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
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
