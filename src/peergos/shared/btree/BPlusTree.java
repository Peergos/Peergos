package peergos.shared.btree;

import java.util.*;

/**
 * A mutable, high fanout B+ tree mapping String keys to values, layered on an integer indexed
 * node store: a "slow array" supporting random access with high latency, cheap overwrites of
 * existing elements, and much cheaper batched reads than dependent sequential reads.
 *
 * Design notes (targeting the peergos directory use case):
 *  - All entries live in leaves. Internal nodes store, for each child, the smallest key that can
 *    reach that child's subtree along with the child's node id. This makes split promotion trivial
 *    (the promoted separator is just the right node's first key, which stays in the right node)
 *    and makes borrow/merge maintenance uniform between leaves and internal nodes.
 *  - Leaves form a doubly linked chain (prev/next ids) so range scans walk siblings without
 *    revisiting internal nodes, and a store backed implementation can batch/prefetch sibling reads.
 *  - Splits are biased (the left node keeps ~70%) because directory insertions typically cluster
 *    at one end (IMG0001, IMG0002, ...), which reduces churn compared to 50/50 splits.
 *  - Occupancy constraints are relaxed: nodes only rebalance when below ~25% full, trading a
 *    negligible amount of height (fanout is huge) for far fewer node rewrites.
 *  - Nodes reference children by integer id, never by object reference, and every mutation is
 *    written back through the NodeStore, so replacing RamNodeStore with the real encrypted
 *    array only means implementing NodeStore.
 *
 * Keys are Strings compared lexicographically by String.compareTo. Null keys and null values are
 * not permitted. This class is not thread safe, and iterators are not fail fast: modifying the
 * tree during iteration gives undefined results.
 */
public class BPlusTree<V> implements Iterable<BPlusTree.Entry<V>> {

    /** The percentage of entries the left node keeps on a split. */
    private static final int SPLIT_LEFT_PERCENT = 70;

    /** Storage abstraction over the underlying integer indexed array. */
    public interface NodeStore {
        Node read(int id);

        void write(int id, Node node);

        /** Store a new node, returning its assigned id. Must set node.id. */
        int allocate(Node node);

        void free(int id);
    }

    /** In memory NodeStore backed by an ArrayList, with free slot reuse. */
    public static final class RamNodeStore implements NodeStore {
        private final List<Node> nodes = new ArrayList<>();
        private final List<Integer> freeIds = new ArrayList<>();

        @Override
        public Node read(int id) {
            Node n = nodes.get(id);
            if (n == null)
                throw new IllegalStateException("Read of freed node " + id);
            return n;
        }

        @Override
        public void write(int id, Node node) {
            node.id = id;
            nodes.set(id, node);
        }

        @Override
        public int allocate(Node node) {
            int id;
            if (freeIds.isEmpty()) {
                id = nodes.size();
                nodes.add(node);
            } else {
                id = freeIds.remove(freeIds.size() - 1);
                nodes.set(id, node);
            }
            node.id = id;
            return id;
        }

        @Override
        public void free(int id) {
            nodes.set(id, null);
            freeIds.add(id);
        }

        public int storedNodeCount() {
            return nodes.size() - freeIds.size();
        }
    }

    public abstract static class Node {
        public int id = -1;
        public int keyCount;
        // sized capacity + 1 so an insert can transiently overflow before splitting
        public final String[] keys;

        Node(int capacity) {
            this.keys = new String[capacity + 1];
        }

        public abstract boolean isLeaf();

        /** A copy that can be changed without changing this, with room for capacity entries. */
        public abstract Node copy(int capacity);
    }

    public static final class LeafNode extends Node {
        public final Object[] values;
        public int prev = -1;
        public int next = -1;

        public LeafNode(int capacity) {
            super(capacity);
            this.values = new Object[capacity + 1];
        }

        @Override
        public boolean isLeaf() {
            return true;
        }

        @Override
        public LeafNode copy(int capacity) {
            LeafNode res = new LeafNode(Math.max(capacity, keyCount));
            System.arraycopy(keys, 0, res.keys, 0, keyCount);
            System.arraycopy(values, 0, res.values, 0, keyCount);
            res.keyCount = keyCount;
            res.id = id;
            res.prev = prev;
            res.next = next;
            return res;
        }
    }

    public static final class InternalNode extends Node {
        // keyCount == child count; keys[i] <= every key in the subtree of children[i],
        // and keys[i] > every key in the subtree of children[i-1]
        public final int[] children;

        public InternalNode(int capacity) {
            super(capacity);
            this.children = new int[capacity + 1];
        }

        @Override
        public boolean isLeaf() {
            return false;
        }

        @Override
        public InternalNode copy(int capacity) {
            InternalNode res = new InternalNode(Math.max(capacity, keyCount));
            System.arraycopy(keys, 0, res.keys, 0, keyCount);
            System.arraycopy(children, 0, res.children, 0, keyCount);
            res.keyCount = keyCount;
            res.id = id;
            return res;
        }
    }

    public static final class Entry<V> {
        public final String key;
        public final V value;

        public Entry(String key, V value) {
            this.key = key;
            this.value = value;
        }

        @Override
        public String toString() {
            return key + "=" + value;
        }
    }

    private static final class Step {
        final InternalNode node;
        final int childIndex;

        Step(InternalNode node, int childIndex) {
            this.node = node;
            this.childIndex = childIndex;
        }
    }

    private final NodeStore store;
    private final int leafCapacity;
    private final int internalCapacity;
    private final int minLeafKeys;
    private final int minInternalChildren;
    // the root keeps its id for the life of the tree, so a store can keep it somewhere fixed
    private final int root;
    private long size;

    /** Create a new empty tree. Capacities are max entries per leaf / max children per internal node. */
    public BPlusTree(NodeStore store, int leafCapacity, int internalCapacity) {
        if (leafCapacity < 2)
            throw new IllegalArgumentException("leafCapacity must be >= 2");
        if (internalCapacity < 3)
            throw new IllegalArgumentException("internalCapacity must be >= 3");
        this.store = store;
        this.leafCapacity = leafCapacity;
        this.internalCapacity = internalCapacity;
        this.minLeafKeys = Math.max(1, leafCapacity / 4);
        this.minInternalChildren = Math.max(2, internalCapacity / 4);
        this.root = store.allocate(new LeafNode(leafCapacity));
        this.size = 0;
    }

    /** Reopen an existing tree from its root id. Counts entries by walking the leaf chain. */
    public BPlusTree(NodeStore store, int leafCapacity, int internalCapacity, int rootId) {
        this(store, leafCapacity, internalCapacity, rootId, -1);
    }

    /** Reopen an existing tree from its root id, holding size entries, or counting them by walking the leaves if size is negative. */
    public BPlusTree(NodeStore store, int leafCapacity, int internalCapacity, int rootId, long size) {
        if (leafCapacity < 2)
            throw new IllegalArgumentException("leafCapacity must be >= 2");
        if (internalCapacity < 3)
            throw new IllegalArgumentException("internalCapacity must be >= 3");
        this.store = store;
        this.leafCapacity = leafCapacity;
        this.internalCapacity = internalCapacity;
        this.minLeafKeys = Math.max(1, leafCapacity / 4);
        this.minInternalChildren = Math.max(2, internalCapacity / 4);
        this.root = rootId;
        this.size = size < 0 ? computeSize() : size;
    }

    public int rootId() {
        return root;
    }

    public long size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    /*
     * ------------------------------------------------------------------
     * Search
     * ------------------------------------------------------------------
     */

    /** The index of the child whose subtree may contain key: the largest i with keys[i] <= key, else 0. */
    public static int childIndex(InternalNode n, String key) {
        int lo = 1, hi = n.keyCount - 1, result = 0;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (n.keys[mid].compareTo(key) <= 0) {
                result = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return result;
    }

    /** Binary search a leaf: index if found, otherwise -(insertionPoint + 1). */
    private static int searchLeaf(LeafNode leaf, String key) {
        int lo = 0, hi = leaf.keyCount - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int cmp = leaf.keys[mid].compareTo(key);
            if (cmp < 0)
                lo = mid + 1;
            else if (cmp > 0)
                hi = mid - 1;
            else
                return mid;
        }
        return -(lo + 1);
    }

    private LeafNode leafFor(String key) {
        Node n = store.read(root);
        while (!n.isLeaf()) {
            InternalNode in = (InternalNode) n;
            n = store.read(in.children[childIndex(in, key)]);
        }
        return (LeafNode) n;
    }

    private LeafNode firstLeaf() {
        Node n = store.read(root);
        while (!n.isLeaf())
            n = store.read(((InternalNode) n).children[0]);
        return (LeafNode) n;
    }

    @SuppressWarnings("unchecked")
    public V get(String key) {
        Objects.requireNonNull(key);
        LeafNode leaf = leafFor(key);
        int pos = searchLeaf(leaf, key);
        return pos >= 0 ? (V) leaf.values[pos] : null;
    }

    public boolean containsKey(String key) {
        return get(key) != null;
    }

    /*
     * ------------------------------------------------------------------
     * Insertion
     * ------------------------------------------------------------------
     */

    /** Insert or replace. Returns the previous value for key, or null if it was absent. */
    @SuppressWarnings("unchecked")
    public V put(String key, V value) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(value);
        List<Step> path = new ArrayList<>();
        Node n = store.read(root);
        while (!n.isLeaf()) {
            InternalNode in = (InternalNode) n;
            // maintain keys[0] as a true lower bound of the subtree, needed for merges of internal nodes
            if (key.compareTo(in.keys[0]) < 0) {
                in.keys[0] = key;
                store.write(in.id, in);
            }
            int idx = childIndex(in, key);
            path.add(new Step(in, idx));
            n = store.read(in.children[idx]);
        }
        LeafNode leaf = (LeafNode) n;
        int pos = searchLeaf(leaf, key);
        if (pos >= 0) {
            V old = (V) leaf.values[pos];
            leaf.values[pos] = value;
            store.write(leaf.id, leaf);
            return old;
        }
        int insertAt = -pos - 1;
        System.arraycopy(leaf.keys, insertAt, leaf.keys, insertAt + 1, leaf.keyCount - insertAt);
        System.arraycopy(leaf.values, insertAt, leaf.values, insertAt + 1, leaf.keyCount - insertAt);
        leaf.keys[insertAt] = key;
        leaf.values[insertAt] = value;
        leaf.keyCount++;
        size++;
        store.write(leaf.id, leaf);
        if (leaf.keyCount > leafCapacity)
            splitLeaf(leaf, path);
        return null;
    }

    private static int splitPoint(int total, int minEach) {
        int left = (total * SPLIT_LEFT_PERCENT) / 100;
        return Math.max(minEach, Math.min(total - minEach, left));
    }

    /** Move the root's contents to a new node, below a root with it as the only child, so the root can split. */
    private Node pushDownRoot(Node rootNode, List<Step> path) {
        Node moved = rootNode.copy(rootNode.isLeaf() ? leafCapacity : internalCapacity);
        int movedId = store.allocate(moved);
        InternalNode newRoot = new InternalNode(internalCapacity);
        newRoot.keys[0] = moved.keys[0];
        newRoot.children[0] = movedId;
        newRoot.keyCount = 1;
        store.write(root, newRoot);
        path.add(new Step(newRoot, 0));
        return moved;
    }

    private void splitLeaf(LeafNode leaf, List<Step> path) {
        if (path.isEmpty())
            leaf = (LeafNode) pushDownRoot(leaf, path);
        int total = leaf.keyCount;
        int leftCount = splitPoint(total, 1);
        LeafNode right = new LeafNode(leafCapacity);
        int rightCount = total - leftCount;
        System.arraycopy(leaf.keys, leftCount, right.keys, 0, rightCount);
        System.arraycopy(leaf.values, leftCount, right.values, 0, rightCount);
        right.keyCount = rightCount;
        for (int i = leftCount; i < total; i++) {
            leaf.keys[i] = null;
            leaf.values[i] = null;
        }
        leaf.keyCount = leftCount;
        int rightId = store.allocate(right);
        right.prev = leaf.id;
        right.next = leaf.next;
        if (leaf.next != -1) {
            LeafNode after = (LeafNode) store.read(leaf.next);
            after.prev = rightId;
            store.write(after.id, after);
        }
        leaf.next = rightId;
        store.write(leaf.id, leaf);
        store.write(rightId, right);
        insertIntoParent(path, leaf, right.keys[0], rightId);
    }

    private void splitInternal(InternalNode node, List<Step> path) {
        if (path.isEmpty())
            node = (InternalNode) pushDownRoot(node, path);
        int total = node.keyCount;
        int leftCount = splitPoint(total, 2);
        InternalNode right = new InternalNode(internalCapacity);
        int rightCount = total - leftCount;
        System.arraycopy(node.keys, leftCount, right.keys, 0, rightCount);
        System.arraycopy(node.children, leftCount, right.children, 0, rightCount);
        right.keyCount = rightCount;
        for (int i = leftCount; i < total; i++)
            node.keys[i] = null;
        node.keyCount = leftCount;
        int rightId = store.allocate(right);
        store.write(node.id, node);
        store.write(rightId, right);
        // with the smallest-key-per-child convention the separator stays in the right node
        insertIntoParent(path, node, right.keys[0], rightId);
    }

    private void insertIntoParent(List<Step> path, Node left, String separator, int rightId) {
        Step step = path.remove(path.size() - 1);
        InternalNode parent = step.node;
        int at = step.childIndex + 1;
        System.arraycopy(parent.keys, at, parent.keys, at + 1, parent.keyCount - at);
        System.arraycopy(parent.children, at, parent.children, at + 1, parent.keyCount - at);
        parent.keys[at] = separator;
        parent.children[at] = rightId;
        parent.keyCount++;
        store.write(parent.id, parent);
        if (parent.keyCount > internalCapacity)
            splitInternal(parent, path);
    }

    /*
     * ------------------------------------------------------------------
     * Deletion
     * ------------------------------------------------------------------
     */

    /** Remove key if present. Returns the removed value, or null if it was absent. */
    @SuppressWarnings("unchecked")
    public V remove(String key) {
        Objects.requireNonNull(key);
        List<Step> path = new ArrayList<>();
        Node n = store.read(root);
        while (!n.isLeaf()) {
            InternalNode in = (InternalNode) n;
            int idx = childIndex(in, key);
            path.add(new Step(in, idx));
            n = store.read(in.children[idx]);
        }
        LeafNode leaf = (LeafNode) n;
        int pos = searchLeaf(leaf, key);
        if (pos < 0)
            return null;
        V old = (V) leaf.values[pos];
        System.arraycopy(leaf.keys, pos + 1, leaf.keys, pos, leaf.keyCount - pos - 1);
        System.arraycopy(leaf.values, pos + 1, leaf.values, pos, leaf.keyCount - pos - 1);
        leaf.keyCount--;
        leaf.keys[leaf.keyCount] = null;
        leaf.values[leaf.keyCount] = null;
        size--;
        store.write(leaf.id, leaf);
        rebalanceAfterDelete(leaf, path);
        return old;
    }

    private void rebalanceAfterDelete(Node n, List<Step> path) {
        while (true) {
            if (path.isEmpty()) {
                // n is the root: pull up its only child if it has just one
                if (!n.isLeaf() && n.keyCount == 1) {
                    Node child = store.read(((InternalNode) n).children[0]);
                    Node pulled = child.copy(child.isLeaf() ? leafCapacity : internalCapacity);
                    if (pulled.isLeaf()) {
                        ((LeafNode) pulled).prev = -1;
                        ((LeafNode) pulled).next = -1;
                    }
                    store.free(child.id);
                    store.write(root, pulled);
                }
                return;
            }
            int min = n.isLeaf() ? minLeafKeys : minInternalChildren;
            if (n.keyCount >= min)
                return;
            Step step = path.remove(path.size() - 1);
            InternalNode parent = step.node;
            int idx = step.childIndex;
            if (idx > 0) {
                Node left = store.read(parent.children[idx - 1]);
                if (left.keyCount > min) {
                    borrowFromLeft(parent, idx, left, n);
                    return;
                }
            }
            if (idx < parent.keyCount - 1) {
                Node right = store.read(parent.children[idx + 1]);
                if (right.keyCount > min) {
                    borrowFromRight(parent, idx, n, right);
                    return;
                }
            }
            if (idx > 0)
                mergeChildren(parent, idx - 1);
            else
                mergeChildren(parent, idx);
            n = parent;
        }
    }

    /** Move the last entry of left to the front of node, and update node's separator in parent. */
    private void borrowFromLeft(InternalNode parent, int nodeIdx, Node left, Node node) {
        int from = left.keyCount - 1;
        if (node.isLeaf()) {
            LeafNode l = (LeafNode) left, n = (LeafNode) node;
            System.arraycopy(n.keys, 0, n.keys, 1, n.keyCount);
            System.arraycopy(n.values, 0, n.values, 1, n.keyCount);
            n.keys[0] = l.keys[from];
            n.values[0] = l.values[from];
            l.keys[from] = null;
            l.values[from] = null;
        } else {
            InternalNode l = (InternalNode) left, n = (InternalNode) node;
            System.arraycopy(n.keys, 0, n.keys, 1, n.keyCount);
            System.arraycopy(n.children, 0, n.children, 1, n.keyCount);
            n.keys[0] = l.keys[from];
            n.children[0] = l.children[from];
            l.keys[from] = null;
        }
        left.keyCount--;
        node.keyCount++;
        parent.keys[nodeIdx] = node.keys[0];
        store.write(left.id, left);
        store.write(node.id, node);
        store.write(parent.id, parent);
    }

    /** Move the first entry of right to the end of node, and update right's separator in parent. */
    private void borrowFromRight(InternalNode parent, int nodeIdx, Node node, Node right) {
        if (node.isLeaf()) {
            LeafNode n = (LeafNode) node, r = (LeafNode) right;
            n.keys[n.keyCount] = r.keys[0];
            n.values[n.keyCount] = r.values[0];
            System.arraycopy(r.keys, 1, r.keys, 0, r.keyCount - 1);
            System.arraycopy(r.values, 1, r.values, 0, r.keyCount - 1);
            r.keys[r.keyCount - 1] = null;
            r.values[r.keyCount - 1] = null;
        } else {
            InternalNode n = (InternalNode) node, r = (InternalNode) right;
            n.keys[n.keyCount] = r.keys[0];
            n.children[n.keyCount] = r.children[0];
            System.arraycopy(r.keys, 1, r.keys, 0, r.keyCount - 1);
            System.arraycopy(r.children, 1, r.children, 0, r.keyCount - 1);
            r.keys[r.keyCount - 1] = null;
        }
        node.keyCount++;
        right.keyCount--;
        parent.keys[nodeIdx + 1] = right.keys[0];
        store.write(node.id, node);
        store.write(right.id, right);
        store.write(parent.id, parent);
    }

    /** Merge parent's children i and i+1 into child i, removing the i+1 entry from parent. */
    private void mergeChildren(InternalNode parent, int i) {
        Node l = store.read(parent.children[i]);
        Node r = store.read(parent.children[i + 1]);
        if (l.isLeaf()) {
            LeafNode left = (LeafNode) l, right = (LeafNode) r;
            System.arraycopy(right.keys, 0, left.keys, left.keyCount, right.keyCount);
            System.arraycopy(right.values, 0, left.values, left.keyCount, right.keyCount);
            left.keyCount += right.keyCount;
            left.next = right.next;
            if (right.next != -1) {
                LeafNode after = (LeafNode) store.read(right.next);
                after.prev = left.id;
                store.write(after.id, after);
            }
        } else {
            InternalNode left = (InternalNode) l, right = (InternalNode) r;
            System.arraycopy(right.keys, 0, left.keys, left.keyCount, right.keyCount);
            System.arraycopy(right.children, 0, left.children, left.keyCount, right.keyCount);
            left.keyCount += right.keyCount;
        }
        store.free(r.id);
        int tail = parent.keyCount - i - 2;
        System.arraycopy(parent.keys, i + 2, parent.keys, i + 1, tail);
        System.arraycopy(parent.children, i + 2, parent.children, i + 1, tail);
        parent.keyCount--;
        parent.keys[parent.keyCount] = null;
        store.write(l.id, l);
        store.write(parent.id, parent);
    }

    /*
     * ------------------------------------------------------------------
     * Iteration
     * ------------------------------------------------------------------
     */

    /** All entries in key order. */
    @Override
    public Iterator<Entry<V>> iterator() {
        return range(null, null);
    }

    /**
     * Entries with fromInclusive <= key < toExclusive, in key order.
     * A null fromInclusive means from the start, a null toExclusive means to the end.
     */
    public Iterator<Entry<V>> range(String fromInclusive, String toExclusive) {
        LeafNode startLeaf = fromInclusive == null ? firstLeaf() : leafFor(fromInclusive);
        int pos;
        if (fromInclusive == null) {
            pos = 0;
        } else {
            int found = searchLeaf(startLeaf, fromInclusive);
            pos = found >= 0 ? found : -found - 1;
        }
        return new RangeIterator(startLeaf, pos, toExclusive);
    }

    private final class RangeIterator implements Iterator<Entry<V>> {
        private LeafNode leaf;
        private int pos;
        private final String toExclusive;

        RangeIterator(LeafNode leaf, int pos, String toExclusive) {
            this.leaf = leaf;
            this.pos = pos;
            this.toExclusive = toExclusive;
            skipExhaustedLeaves();
        }

        private void skipExhaustedLeaves() {
            while (leaf != null && pos >= leaf.keyCount) {
                leaf = leaf.next == -1 ? null : (LeafNode) store.read(leaf.next);
                pos = 0;
            }
        }

        @Override
        public boolean hasNext() {
            return leaf != null
                    && (toExclusive == null || leaf.keys[pos].compareTo(toExclusive) < 0);
        }

        @Override
        @SuppressWarnings("unchecked")
        public Entry<V> next() {
            if (!hasNext())
                throw new NoSuchElementException();
            Entry<V> result = new Entry<>(leaf.keys[pos], (V) leaf.values[pos]);
            pos++;
            skipExhaustedLeaves();
            return result;
        }
    }

    private long computeSize() {
        long count = 0;
        LeafNode leaf = firstLeaf();
        while (true) {
            count += leaf.keyCount;
            if (leaf.next == -1)
                return count;
            leaf = (LeafNode) store.read(leaf.next);
        }
    }

    /*
     * ------------------------------------------------------------------
     * Invariant checking (for tests)
     * ------------------------------------------------------------------
     */

    /** Verify all structural invariants, throwing IllegalStateException on any violation. */
    public void checkInvariants() {
        Node rootNode = store.read(root);
        int leafDepth = 0;
        for (Node n = rootNode; !n.isLeaf(); n = store.read(((InternalNode) n).children[0]))
            leafDepth++;
        List<Integer> leafIds = new ArrayList<>();
        long counted = checkNode(rootNode, true, null, null, 0, leafDepth, leafIds);
        if (counted != size)
            throw new IllegalStateException("Size mismatch: counted " + counted + " but size = " + size);
        // verify the leaf chain matches the in-order leaves
        for (int i = 0; i < leafIds.size(); i++) {
            LeafNode leaf = (LeafNode) store.read(leafIds.get(i));
            int expectedPrev = i == 0 ? -1 : leafIds.get(i - 1);
            int expectedNext = i == leafIds.size() - 1 ? -1 : leafIds.get(i + 1);
            if (leaf.prev != expectedPrev)
                throw new IllegalStateException("Leaf " + leaf.id + " prev = " + leaf.prev + ", expected " + expectedPrev);
            if (leaf.next != expectedNext)
                throw new IllegalStateException("Leaf " + leaf.id + " next = " + leaf.next + ", expected " + expectedNext);
        }
    }

    private long checkNode(Node n,
                           boolean isRoot,
                           String lowerInclusive,
                           String upperExclusive,
                           int depth,
                           int leafDepth,
                           List<Integer> leafIds) {
        for (int i = 1; i < n.keyCount; i++)
            if (n.keys[i - 1].compareTo(n.keys[i]) >= 0)
                throw new IllegalStateException("Keys not strictly ascending in node " + n.id);
        if (n.keyCount > 0) {
            if (lowerInclusive != null && n.keys[0].compareTo(lowerInclusive) < 0)
                throw new IllegalStateException("Node " + n.id + " violates lower bound " + lowerInclusive);
            if (upperExclusive != null && n.keys[n.keyCount - 1].compareTo(upperExclusive) >= 0)
                throw new IllegalStateException("Node " + n.id + " violates upper bound " + upperExclusive);
        }
        if (n.isLeaf()) {
            if (depth != leafDepth)
                throw new IllegalStateException("Leaf " + n.id + " at depth " + depth + ", expected " + leafDepth);
            if (n.keyCount > leafCapacity)
                throw new IllegalStateException("Leaf " + n.id + " over capacity");
            if (!isRoot && n.keyCount < minLeafKeys)
                throw new IllegalStateException("Leaf " + n.id + " under min occupancy");
            leafIds.add(n.id);
            return n.keyCount;
        }
        InternalNode in = (InternalNode) n;
        if (in.keyCount > internalCapacity)
            throw new IllegalStateException("Internal " + n.id + " over capacity");
        if (in.keyCount < (isRoot ? 2 : minInternalChildren))
            throw new IllegalStateException("Internal " + n.id + " under min occupancy");
        long count = 0;
        for (int i = 0; i < in.keyCount; i++) {
            String childLower = i == 0 ? lowerInclusive : in.keys[i];
            String childUpper = i == in.keyCount - 1 ? upperExclusive : in.keys[i + 1];
            count += checkNode(store.read(in.children[i]), false, childLower, childUpper, depth + 1, leafDepth, leafIds);
        }
        return count;
    }
}
