package peergos.server.tests;

import org.junit.*;
import peergos.shared.btree.*;

import java.util.*;

public class BPlusTreeTests {

    private static BPlusTree<String> newTree(int leafCapacity, int internalCapacity) {
        return new BPlusTree<>(new BPlusTree.RamNodeStore(), leafCapacity, internalCapacity);
    }

    private static void assertSameContents(TreeMap<String, String> expected, BPlusTree<String> tree) {
        Assert.assertEquals(expected.size(), tree.size());
        Iterator<Map.Entry<String, String>> e = expected.entrySet().iterator();
        Iterator<BPlusTree.Entry<String>> t = tree.iterator();
        while (e.hasNext()) {
            Assert.assertTrue(t.hasNext());
            Map.Entry<String, String> expectedEntry = e.next();
            BPlusTree.Entry<String> actual = t.next();
            Assert.assertEquals(expectedEntry.getKey(), actual.key);
            Assert.assertEquals(expectedEntry.getValue(), actual.value);
        }
        Assert.assertFalse(t.hasNext());
    }

    @Test
    public void emptyAndSingle() {
        BPlusTree<String> tree = newTree(4, 4);
        Assert.assertTrue(tree.isEmpty());
        Assert.assertNull(tree.get("a"));
        Assert.assertFalse(tree.iterator().hasNext());
        Assert.assertNull(tree.remove("a"));

        Assert.assertNull(tree.put("a", "1"));
        Assert.assertEquals("1", tree.get("a"));
        Assert.assertEquals(1, tree.size());
        Assert.assertEquals("1", tree.put("a", "2"));
        Assert.assertEquals("2", tree.get("a"));
        Assert.assertEquals(1, tree.size());

        Assert.assertEquals("2", tree.remove("a"));
        Assert.assertTrue(tree.isEmpty());
        Assert.assertNull(tree.get("a"));
        tree.checkInvariants();
    }

    @Test
    public void randomOpsAgainstTreeMap() {
        Random rnd = new Random(42);
        BPlusTree<String> tree = newTree(4, 4);
        TreeMap<String, String> reference = new TreeMap<>();
        for (int i = 0; i < 2_000_000; i++) {
            String key = "key-" + rnd.nextInt(2_000);
            int op = rnd.nextInt(10);
            if (op < 6) {
                String value = "v" + i;
                Assert.assertEquals(reference.put(key, value), tree.put(key, value));
            } else if (op < 9) {
                Assert.assertEquals(reference.remove(key), tree.remove(key));
            } else {
                Assert.assertEquals(reference.get(key), tree.get(key));
            }
            if (i % 500 == 0) {
                tree.checkInvariants();
                assertSameContents(reference, tree);
            }
        }
        tree.checkInvariants();
        assertSameContents(reference, tree);
    }

    @Test
    public void ascendingInserts() {
        BPlusTree<String> tree = newTree(8, 8);
        int n = 10_000;
        for (int i = 0; i < n; i++)
            tree.put(String.format("file%06d", i), "v" + i);
        tree.checkInvariants();
        Assert.assertEquals(n, tree.size());
        int i = 0;
        for (BPlusTree.Entry<String> entry : tree) {
            Assert.assertEquals(String.format("file%06d", i), entry.key);
            Assert.assertEquals("v" + i, entry.value);
            i++;
        }
        Assert.assertEquals(n, i);
        Assert.assertEquals("v1234", tree.get("file001234"));
    }

    @Test
    public void descendingInserts() {
        BPlusTree<String> tree = newTree(8, 8);
        int n = 10_000;
        for (int i = n - 1; i >= 0; i--)
            tree.put(String.format("file%06d", i), "v" + i);
        tree.checkInvariants();
        Assert.assertEquals(n, tree.size());
        for (int i = 0; i < n; i += 997)
            Assert.assertEquals("v" + i, tree.get(String.format("file%06d", i)));
    }

    @Test
    public void rangeQueries() {
        Random rnd = new Random(1234);
        BPlusTree<String> tree = newTree(4, 4);
        TreeMap<String, String> reference = new TreeMap<>();
        for (int i = 0; i < 3_000; i++) {
            String key = "k" + rnd.nextInt(10_000);
            reference.put(key, "v" + i);
            tree.put(key, "v" + i);
        }
        tree.checkInvariants();
        for (int i = 0; i < 200; i++) {
            String from = "k" + rnd.nextInt(11_000);
            String to = "k" + rnd.nextInt(11_000);
            if (from.compareTo(to) > 0) {
                String tmp = from;
                from = to;
                to = tmp;
            }
            Iterator<Map.Entry<String, String>> expected = reference.subMap(from, true, to, false).entrySet().iterator();
            Iterator<BPlusTree.Entry<String>> actual = tree.range(from, to);
            while (expected.hasNext()) {
                Assert.assertTrue(actual.hasNext());
                Map.Entry<String, String> e = expected.next();
                BPlusTree.Entry<String> a = actual.next();
                Assert.assertEquals(e.getKey(), a.key);
                Assert.assertEquals(e.getValue(), a.value);
            }
            Assert.assertFalse(actual.hasNext());
        }
        // open ended ranges
        Iterator<BPlusTree.Entry<String>> fromStart = tree.range(null, "k5");
        Iterator<Map.Entry<String, String>> refFromStart = reference.headMap("k5", false).entrySet().iterator();
        while (refFromStart.hasNext())
            Assert.assertEquals(refFromStart.next().getKey(), fromStart.next().key);
        Assert.assertFalse(fromStart.hasNext());

        Iterator<BPlusTree.Entry<String>> toEnd = tree.range("k5", null);
        Iterator<Map.Entry<String, String>> refToEnd = reference.tailMap("k5", true).entrySet().iterator();
        while (refToEnd.hasNext())
            Assert.assertEquals(refToEnd.next().getKey(), toEnd.next().key);
        Assert.assertFalse(toEnd.hasNext());
    }

    @Test
    public void deleteAllFreesNodes() {
        BPlusTree.RamNodeStore store = new BPlusTree.RamNodeStore();
        BPlusTree<String> tree = new BPlusTree<>(store, 4, 4);
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < 2_000; i++)
            keys.add("key-" + i);
        for (String key : keys)
            tree.put(key, key);
        tree.checkInvariants();
        Collections.shuffle(keys, new Random(7));
        for (String key : keys) {
            Assert.assertEquals(key, tree.remove(key));
            tree.checkInvariants();
        }
        Assert.assertTrue(tree.isEmpty());
        // everything except the root leaf should have been freed
        Assert.assertEquals(1, store.storedNodeCount());
    }

    @Test
    public void reopenFromRootId() {
        BPlusTree.RamNodeStore store = new BPlusTree.RamNodeStore();
        BPlusTree<String> tree = new BPlusTree<>(store, 8, 8);
        for (int i = 0; i < 5_000; i++)
            tree.put("key-" + i, "v" + i);
        for (int i = 0; i < 5_000; i += 3)
            tree.remove("key-" + i);

        BPlusTree<String> reopened = new BPlusTree<>(store, 8, 8, tree.rootId());
        Assert.assertEquals(tree.size(), reopened.size());
        reopened.checkInvariants();
        Assert.assertNull(reopened.get("key-0"));
        Assert.assertEquals("v1", reopened.get("key-1"));
        reopened.put("extra", "value");
        Assert.assertEquals("value", reopened.get("extra"));
    }

    @Test
    public void largeCapacities() {
        // directory-like sizing: dirs with < 500 children fit in the root leaf
        BPlusTree.RamNodeStore store = new BPlusTree.RamNodeStore();
        BPlusTree<String> tree = new BPlusTree<>(store, 500, 500);
        for (int i = 0; i < 499; i++)
            tree.put("child-" + i, "cap" + i);
        Assert.assertEquals(1, store.storedNodeCount());
        tree.checkInvariants();

        for (int i = 499; i < 100_000; i++)
            tree.put("child-" + i, "cap" + i);
        tree.checkInvariants();
        Assert.assertEquals(100_000, tree.size());
        Random rnd = new Random(99);
        for (int i = 0; i < 1_000; i++) {
            int k = rnd.nextInt(100_000);
            Assert.assertEquals("cap" + k, tree.get("child-" + k));
        }
    }

    @Test
    public void minimalCapacities() {
        Random rnd = new Random(5);
        BPlusTree<String> tree = newTree(2, 3);
        TreeMap<String, String> reference = new TreeMap<>();
        for (int i = 0; i < 5_000; i++) {
            String key = "k" + rnd.nextInt(300);
            if (rnd.nextBoolean()) {
                String value = "v" + i;
                Assert.assertEquals(reference.put(key, value), tree.put(key, value));
            } else {
                Assert.assertEquals(reference.remove(key), tree.remove(key));
            }
            tree.checkInvariants();
        }
        assertSameContents(reference, tree);
    }

    private static final class RecordingStore implements BPlusTree.NodeStore {
        final BPlusTree.RamNodeStore inner = new BPlusTree.RamNodeStore();
        final Set<Integer> read = new HashSet<>(), written = new HashSet<>(), allocated = new HashSet<>(), freed = new HashSet<>();

        void reset() {
            read.clear();
            written.clear();
            allocated.clear();
            freed.clear();
        }

        public BPlusTree.Node read(int id) {
            read.add(id);
            return inner.read(id);
        }

        public void write(int id, BPlusTree.Node node) {
            written.add(id);
            inner.write(id, node);
        }

        public int allocate(BPlusTree.Node node) {
            int id = inner.allocate(node);
            allocated.add(id);
            return id;
        }

        public void free(int id) {
            freed.add(id);
            inner.free(id);
        }
    }

    @Test
    public void writesOnlyTouchTheSearchPath() {
        Random rnd = new Random(11);
        RecordingStore store = new RecordingStore();
        BPlusTree<String> tree = new BPlusTree<>(store, 4, 4);
        TreeMap<String, String> reference = new TreeMap<>();
        for (int i = 0; i < 200_000; i++) {
            String key = "k" + rnd.nextInt(3_000);
            store.reset();
            if (rnd.nextInt(10) < (i < 100_000 ? 6 : 3))
                Assert.assertEquals(reference.put(key, "v" + i), tree.put(key, "v" + i));
            else
                Assert.assertEquals(reference.remove(key), tree.remove(key));
            // a search for key reads exactly one node per level, plus the root's lone child if it is absorbed
            Assert.assertTrue(store.read.size() <= 2 + depth(store.inner, tree.rootId()));
            for (int id : store.written)
                Assert.assertTrue("wrote unread node " + id, store.read.contains(id) || store.allocated.contains(id));
            Assert.assertTrue(store.read.containsAll(store.freed));
            if (i % 1000 == 0)
                tree.checkInvariants();
        }
        tree.checkInvariants();
        assertSameContents(reference, tree);
    }

    private static int depth(BPlusTree.RamNodeStore store, int root) {
        int d = 0;
        for (BPlusTree.Node n = store.read(root); !n.isLeaf(); n = store.read(((BPlusTree.InternalNode) n).children[0]))
            d++;
        return d;
    }
}
