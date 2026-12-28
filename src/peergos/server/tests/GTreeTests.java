package peergos.server.tests;

import org.junit.*;
import peergos.shared.btree.*;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.*;

public class GTreeTests {

    private static ToIntFunction<String> keyedLevels(int base, long seed) {
        byte[] secret = new byte[32];
        new Random(seed).nextBytes(secret);
        return key -> {
            try {
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                sha.update(secret);
                sha.update(key.getBytes(StandardCharsets.UTF_8));
                return GTree.levelFromHash(sha.digest(), base);
            } catch (NoSuchAlgorithmException e) {
                throw new RuntimeException(e);
            }
        };
    }

    /** Records which nodes are read and changed. */
    private static final class Recorder<V> implements GTree.NodeStore<V> {
        final GTree.RamNodeStore<V> target = new GTree.RamNodeStore<>();
        final Set<Integer> read = new HashSet<>(), written = new HashSet<>(), allocated = new HashSet<>(), freed = new HashSet<>();

        void reset() {
            read.clear();
            written.clear();
            allocated.clear();
            freed.clear();
        }

        @Override
        public GTree.Node<V> read(int id) {
            read.add(id);
            return target.read(id);
        }

        @Override
        public void write(int id, GTree.Node<V> node) {
            written.add(id);
            target.write(id, node);
        }

        @Override
        public int allocate(GTree.Node<V> node) {
            int id = target.allocate(node);
            allocated.add(id);
            return id;
        }

        @Override
        public void free(int id) {
            freed.add(id);
            target.free(id);
        }
    }

    private static GTree<String> build(Collection<String> keys, ToIntFunction<String> levels) {
        GTree<String> t = new GTree<>(new GTree.RamNodeStore<>(), levels);
        for (String k : keys)
            t.put(k, "v" + k);
        return t;
    }

    private static void assertSameContents(TreeMap<String, String> expected, GTree<String> tree) {
        Assert.assertEquals(expected.size(), tree.size());
        Iterator<Map.Entry<String, String>> e = expected.entrySet().iterator();
        for (GTree.Entry<String> actual : tree) {
            Map.Entry<String, String> next = e.next();
            Assert.assertEquals(next.getKey(), actual.key);
            Assert.assertEquals(next.getValue(), actual.value);
        }
        Assert.assertFalse(e.hasNext());
    }

    @Test
    public void levels() {
        Assert.assertEquals(0, GTree.levelFromHash(new byte[]{(byte) 0x80, 0}, 128));
        Assert.assertEquals(0, GTree.levelFromHash(new byte[]{0x02, 0}, 128));
        Assert.assertEquals(1, GTree.levelFromHash(new byte[]{0x01, 0}, 128));
        Assert.assertEquals(3, GTree.levelFromHash(new byte[]{0, 0, 0}, 128));
        Assert.assertEquals(3, GTree.levelFromHash(new byte[]{0x10, 0}, 2));
    }

    @Test
    public void emptyAndSingle() {
        GTree<String> t = new GTree<>(new GTree.RamNodeStore<>(), keyedLevels(4, 1));
        Assert.assertNull(t.get("a"));
        Assert.assertNull(t.remove("a"));
        Assert.assertFalse(t.iterator().hasNext());
        Assert.assertNull(t.put("a", "1"));
        Assert.assertEquals("1", t.put("a", "2"));
        Assert.assertEquals("2", t.get("a"));
        Assert.assertEquals("2", t.remove("a"));
        Assert.assertTrue(t.isEmpty());
        Assert.assertEquals(GTree.NONE, t.rootId());
        t.checkInvariants();
    }

    /** With a small base, so the tree is deep and joins and splits go several levels. */
    @Test
    public void randomOpsAgainstTreeMap() {
        Random rnd = new Random(42);
        ToIntFunction<String> levels = keyedLevels(4, 2);
        GTree.RamNodeStore<String> store = new GTree.RamNodeStore<>();
        GTree<String> t = new GTree<>(store, levels);
        TreeMap<String, String> reference = new TreeMap<>();
        for (int i = 0; i < 300_000; i++) {
            String key = "key-" + rnd.nextInt(3_000);
            int op = rnd.nextInt(10);
            if (op < 6) {
                String value = "v" + i;
                Assert.assertEquals(reference.put(key, value), t.put(key, value));
            } else if (op < 9) {
                Assert.assertEquals(reference.remove(key), t.remove(key));
            } else {
                Assert.assertEquals(reference.get(key), t.get(key));
            }
            if (i % 20_000 == 0) {
                t.checkInvariants();
                assertSameContents(reference, t);
                List<String> shuffled = new ArrayList<>(reference.keySet());
                Collections.shuffle(shuffled, rnd);
                Assert.assertEquals("The same keys always give the same tree", build(shuffled, levels).shape(), t.shape());
            }
        }
        t.checkInvariants();
        assertSameContents(reference, t);
        Assert.assertEquals(build(reference.keySet(), levels).shape(), t.shape());
        // every node in use is reachable, so nothing leaks
        for (String k : new ArrayList<>(reference.keySet()))
            t.remove(k);
        Assert.assertEquals(0, store.storedNodeCount());
    }

    /** With the root pinned to id 0, as a directory's first chunk, it stays there through every change of root. */
    @Test
    public void pinnedRoot() {
        Random rnd = new Random(43);
        ToIntFunction<String> levels = keyedLevels(4, 6);
        GTree.RamNodeStore<String> store = new GTree.RamNodeStore<>();
        Assert.assertEquals(0, store.allocate(GTree.emptyNode()));
        GTree<String> t = new GTree<>(store, levels, GTree.NONE, 0, 0);
        TreeMap<String, String> reference = new TreeMap<>();
        for (int i = 0; i < 200_000; i++) {
            String key = "key-" + rnd.nextInt(i < 100_000 ? 2_000 : 30);
            if (rnd.nextInt(10) < 6) {
                String value = "v" + i;
                Assert.assertEquals(reference.put(key, value), t.put(key, value));
            } else
                Assert.assertEquals(reference.remove(key), t.remove(key));
            Assert.assertEquals(reference.isEmpty() ? GTree.NONE : 0, t.rootId());
            if (reference.isEmpty())
                Assert.assertTrue(store.read(0).keys.isEmpty());
            if (i % 10_000 == 0) {
                t.checkInvariants();
                assertSameContents(reference, t);
                Assert.assertEquals(build(reference.keySet(), levels).shape(), t.shape());
            }
        }
        for (String k : new ArrayList<>(reference.keySet()))
            t.remove(k);
        Assert.assertEquals(1, store.storedNodeCount());
        Assert.assertTrue(store.read(0).keys.isEmpty());
    }

    /** An insert changes only its search path, apart from the node it creates, and so does a delete of a level 0 key.
     *  A higher key's delete also changes the nodes down the edges of the subtrees it joins. */
    @Test
    public void writesStayOnTheSearchPath() {
        ToIntFunction<String> levels = keyedLevels(4, 3);
        Recorder<String> store = new Recorder<>();
        GTree<String> t = new GTree<>(store, levels);
        Random rnd = new Random(5);
        List<String> keys = IntStream.range(0, 20_000).mapToObj(i -> "k" + i).collect(Collectors.toList());
        Collections.shuffle(keys, rnd);
        for (String k : keys) {
            store.reset();
            t.get(k);
            Set<Integer> path = new HashSet<>(store.read);
            store.reset();
            t.put(k, "v");
            Set<Integer> off = new HashSet<>(store.written);
            off.addAll(store.freed);
            off.removeAll(path);
            off.removeAll(store.allocated);
            Assert.assertEquals("insert of " + k, Collections.emptySet(), off);
            if (levels.applyAsInt(k) == 0 && store.allocated.isEmpty())
                Assert.assertEquals("insert of " + k + " changes only its own node", 1, store.written.size());
        }
        Collections.shuffle(keys, rnd);
        for (String k : keys) {
            store.reset();
            t.get(k);
            Set<Integer> path = new HashSet<>(store.read);
            store.reset();
            t.remove(k);
            Set<Integer> off = new HashSet<>(store.written);
            off.addAll(store.freed);
            off.removeAll(path);
            Assert.assertTrue(store.allocated.isEmpty());
            if (levels.applyAsInt(k) == 0) {
                Assert.assertEquals("delete of " + k, Collections.emptySet(), off);
                if (store.freed.isEmpty())
                    Assert.assertEquals("delete of " + k + " changes only its own node", 1, store.written.size());
            }
        }
        t.checkInvariants();
    }

    private static final class Stats {
        int nodes, maxKeys, maxDepth;
        long totalDepthOfKeys;
        final List<Integer> sizes = new ArrayList<>();
    }

    private static void walk(GTree.NodeStore<String> store, int id, int depth, Stats s) {
        if (id == GTree.NONE)
            return;
        GTree.Node<String> n = store.read(id);
        s.nodes++;
        s.sizes.add(n.keys.size());
        s.maxKeys = Math.max(s.maxKeys, n.keys.size());
        s.maxDepth = Math.max(s.maxDepth, depth);
        s.totalDepthOfKeys += (long) depth * n.keys.size();
        for (int c : n.children)
            walk(store, c, depth + 1, s);
    }

    /** What B = 256 gives at a million names: node sizes, depth, and what deletes change off their search path. */
    @Test
    public void millionNamesWithBase256() {
        int n = Integer.getInteger("mst.names", 1_000_000);
        ToIntFunction<String> levels = keyedLevels(256, 8);
        Recorder<String> store = new Recorder<>();
        GTree<String> t = new GTree<>(store, levels);
        List<String> names = IntStream.range(0, n).mapToObj(i -> String.format("IMG_%07d.jpg", i)).collect(Collectors.toList());
        Collections.shuffle(names, new Random(42));
        for (String name : names)
            t.put(name, name);
        t.checkInvariants();

        Stats s = new Stats();
        walk(store, t.rootId(), 1, s);
        Collections.sort(s.sizes);
        System.out.printf("GTree %d names, B=256: %d nodes, depth %d, mean key depth %.2f, keys per node mean %.1f, " +
                        "median %d, p99 %d, p99.9 %d, max %d%n", n, s.nodes, s.maxDepth, (double) s.totalDepthOfKeys / n,
                (double) n / s.nodes, s.sizes.get(s.sizes.size() / 2), s.sizes.get(s.sizes.size() * 99 / 100),
                s.sizes.get(s.sizes.size() * 999 / 1000), s.maxKeys);

        Random rnd = new Random(9);
        int deletes = 20_000, offPathDeletes = 0, maxOff = 0, totalPath = 0;
        long totalOff = 0;
        for (int i = 0; i < deletes; i++) {
            String k = names.get(names.size() - 1 - i);
            store.reset();
            t.get(k);
            Set<Integer> path = new HashSet<>(store.read);
            totalPath += path.size();
            store.reset();
            t.remove(k);
            Set<Integer> off = new HashSet<>(store.written);
            off.addAll(store.freed);
            off.removeAll(path);
            if (! off.isEmpty())
                offPathDeletes++;
            totalOff += off.size();
            maxOff = Math.max(maxOff, off.size());
        }
        System.out.printf("GTree %d random deletes: search path mean %.2f nodes; %d of them changed nodes off their path " +
                        "(%.3f per delete, max %d in one)%n", deletes, (double) totalPath / deletes, offPathDeletes,
                (double) totalOff / deletes, maxOff);
        t.checkInvariants();
        Assert.assertTrue(s.maxDepth <= 6);
    }

    private static int linkBytes(String name, String mime, peergos.shared.crypto.random.SafeRandom r) {
        byte[] mapKey = new byte[32];
        new Random(1).nextBytes(mapKey);
        return new peergos.shared.user.fs.NamedRelativeCapability(name,
                new peergos.shared.user.fs.RelativeCapability(Optional.empty(), mapKey,
                        Optional.of(peergos.shared.storage.auth.Bat.random(r)),
                        peergos.shared.crypto.symmetric.SymmetricKey.random(), Optional.empty()),
                Optional.of(false), Optional.of(mime), Optional.of(java.time.LocalDateTime.now())).serialize().length;
    }

    /** The biggest node for each base and secret, in links, and in bytes with typical and with the longest names. */
    @Test
    public void nodeSizesByBase() {
        peergos.shared.crypto.random.SafeRandom r = peergos.server.Main.initCrypto().random;
        int typical = linkBytes("IMG_0000001.jpg", "image/jpeg", r);
        // the longest name, in UTF-16 units, each 3 bytes in UTF-8
        String longest = "\u4E2D".repeat(peergos.shared.user.fs.FileProperties.MAX_FILE_NAME_SIZE);
        int worst = linkBytes(longest, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", r);
        System.out.println("GTree link bytes: typical " + typical + ", longest name " + worst);
        int n = Integer.getInteger("mst.names", 1_000_000);
        List<String> names = IntStream.range(0, n).mapToObj(i -> String.format("IMG_%07d.jpg", i)).collect(Collectors.toList());
        Collections.shuffle(names, new Random(42));
        for (int base : new int[]{128, 256}) {
            for (long seed = 1; seed <= 5; seed++) {
                GTree.RamNodeStore<String> store = new GTree.RamNodeStore<>();
                GTree<String> t = new GTree<>(store, keyedLevels(base, seed));
                for (String name : names)
                    t.put(name, name);
                Stats s = new Stats();
                walk(store, t.rootId(), 1, s);
                Collections.sort(s.sizes);
                System.out.printf("GTree B=%d seed %d: %d nodes, depth %d, mean key depth %.2f, keys per node median %d, " +
                                "p99 %d, max %d; biggest node %d KiB typical, %d KiB longest names (%d fragments)%n",
                        base, seed, s.nodes, s.maxDepth, (double) s.totalDepthOfKeys / n, s.sizes.get(s.sizes.size() / 2),
                        s.sizes.get(s.sizes.size() * 99 / 100), s.maxKeys, (long) s.maxKeys * typical / 1024,
                        (long) s.maxKeys * worst / 1024, ((long) s.maxKeys * worst + (1 << 20) - 1) >> 20);
            }
        }
    }
}
