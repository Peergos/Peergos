package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.shared.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.*;

public class CryptreeCacheTests {

    private static final Crypto crypto = Main.initCrypto();

    private static Cid hash() {
        return new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, crypto.random.randomBytes(32));
    }

    /** A commit moves the cached nodes to its new root. A lookup it overtakes reads the node from storage, and
     *  doesn't answer with a null, which made the user's home look missing. */
    @Test
    public void lookupDuringACommit() {
        Cid root = hash(), nextRoot = hash();
        PublicKeyHash writer = new PublicKeyHash(hash());
        AbsoluteCapability cap = new AbsoluteCapability(writer, writer, crypto.random.randomBytes(32), Optional.empty(), SymmetricKey.random());
        CommittedWriterData version = new CommittedWriterData(MaybeMultihash.of(hash()), new WriterData(writer, Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), Collections.emptyMap(), Optional.empty(), Optional.of(root), Optional.empty()), Optional.of(1L));
        ByteArrayWrapper mapKey = new ByteArrayWrapper(cap.getMapKey());
        CryptreeCache cache = new CryptreeCache();
        RAMStorage empty = new RAMStorage(crypto.hasher);
        AtomicBoolean done = new AtomicBoolean();
        CompletableFuture<Void> commits = CompletableFuture.runAsync(() -> {
            while (! done.get()) {
                cache.update(Optional.of(nextRoot), new Pair<>(root, mapKey), Optional.empty());
                cache.update(Optional.of(root), new Pair<>(nextRoot, mapKey), Optional.empty());
            }
        });
        int fromCache = 0;
        try {
            for (int i = 0; i < 20_000; i++) {
                CompletableFuture<Optional<CryptreeNode>> lookup = NetworkAccess.getMetadata(version, cap, Optional.empty(), empty, crypto.hasher, cache);
                // the storage here is empty, so a lookup that gets as far as reading it fails
                if (lookup.handle((node, err) -> err == null).join()) {
                    Assert.assertNotNull("A lookup never gives null", lookup.join());
                    fromCache++;
                }
            }
        } finally {
            done.set(true);
            commits.join();
        }
        Assert.assertTrue("Some lookups were answered by the cache", fromCache > 0);
    }

    private static List<Pair<Multihash, ByteArrayWrapper>> cacheNodes(CryptreeCache cache, int nRoots, int nodesPerRoot) {
        List<Pair<Multihash, ByteArrayWrapper>> nodes = new ArrayList<>();
        List<Cid> roots = Stream.generate(CryptreeCacheTests::hash).limit(nRoots).collect(Collectors.toList());
        for (int i = 0; i < nodesPerRoot; i++) {
            for (Cid root : roots) {
                Pair<Multihash, ByteArrayWrapper> node = new Pair<>(root, new ByteArrayWrapper(crypto.random.randomBytes(32)));
                cache.putAbsent(node);
                nodes.add(node);
            }
        }
        return nodes;
    }

    private static long cached(CryptreeCache cache, List<Pair<Multihash, ByteArrayWrapper>> nodes) {
        SymmetricKey key = SymmetricKey.random();
        return nodes.stream().filter(n -> cache.get(n, key) != null).count();
    }

    /** Each friend's home and each writable share has a root of its own, and a view can go through many of them. */
    @Test
    public void aFewNodesOfManyRoots() {
        CryptreeCache cache = new CryptreeCache();
        List<Pair<Multihash, ByteArrayWrapper>> nodes = cacheNodes(cache, 100, 10);
        Assert.assertEquals(nodes.size(), cached(cache, nodes));
    }

    /** Every commit from elsewhere gives a new root to read again, and the nodes of the old ones must not pile up. */
    @Test
    public void manyNodesOfManyRoots() {
        CryptreeCache cache = new CryptreeCache();
        List<Pair<Multihash, ByteArrayWrapper>> nodes = cacheNodes(cache, 1_000, 1);
        nodes.addAll(cacheNodes(cache, 20, 500));
        long kept = cached(cache, nodes);
        Assert.assertTrue("Nodes kept: " + kept, kept <= 3_000);
        List<Pair<Multihash, ByteArrayWrapper>> latest = nodes.subList(nodes.size() - 1_000, nodes.size());
        Assert.assertEquals(latest.size(), cached(cache, latest));
    }
}
