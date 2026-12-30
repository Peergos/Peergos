package peergos.shared.btree;

import java.util.*;
import java.util.function.*;

/**
 * A G-tree (a B-tree form of a zip tree) mapping String keys to values, layered on an integer indexed node store.
 *
 * Each key has a level, from a hash of the key, with level L having probability about 1/B^L for a base B. A node holds
 * the keys of one level in order, with a child between each two of them, and at each end, holding the keys between,
 * all of lower levels. A child may be several levels lower, so no node is ever empty. The shape is thus a function of
 * the set of keys alone, whatever order they were added and removed in, and there is never anything to rebalance.
 *
 * An insert changes only the nodes on its search path, splitting those below its level, plus the node it creates.
 * A delete of a level 0 key changes only its search path. Of those, a node changes only if a key in it does, or one
 * of its children moves to another id, so most inserts and deletes change only the node the key is in. A delete of a
 * higher key joins the two subtrees either side of it, which changes the nodes down the right edge of the one and the
 * left edge of the other.
 *
 * The level function must be keyed with a secret where others choose keys, or they could choose keys which build a
 * deep or unbalanced tree.
 *
 * The root may be pinned to an id, where it then always is, as when it is a directory's first chunk: when another node
 * becomes the root, the two swap ids. The pinned id is never freed, and holds a node without keys when the tree is
 * empty.
 */
public class GTree<V> implements Iterable<GTree.Entry<V>> {

    public interface NodeStore<V> {
        Node<V> read(int id);

        void write(int id, Node<V> node);

        /** Store a new node, returning its assigned id. Must set node.id. */
        int allocate(Node<V> node);

        void free(int id);
    }

    public static final class RamNodeStore<V> implements NodeStore<V> {
        private final List<Node<V>> nodes = new ArrayList<>();
        private final List<Integer> freeIds = new ArrayList<>();

        @Override
        public Node<V> read(int id) {
            Node<V> n = nodes.get(id);
            if (n == null)
                throw new IllegalStateException("Read of freed node " + id);
            return n;
        }

        @Override
        public void write(int id, Node<V> node) {
            node.id = id;
            nodes.set(id, node);
        }

        @Override
        public int allocate(Node<V> node) {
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

    public static final class Node<V> {
        public int id = -1;
        public final int level;
        public final List<String> keys;
        public final List<V> values;
        // keys.size() + 1 of them, -1 for an empty subtree
        public final List<Integer> children;

        public Node(int level, List<String> keys, List<V> values, List<Integer> children) {
            if (children.size() != keys.size() + 1)
                throw new IllegalArgumentException("A node needs one more child than keys");
            this.level = level;
            this.keys = keys;
            this.values = values;
            this.children = children;
        }
    }

    public static final class Entry<V> {
        public final String key;
        public final V value;

        public Entry(String key, V value) {
            this.key = key;
            this.value = value;
        }
    }

    /** A tree no correct client writes: a writer can make one, and the owner must still be able to use it. */
    public static final class MalformedTree extends IllegalStateException {
        public MalformedTree(String message) {
            super(message);
        }
    }

    public static final int NONE = -1;

    private final NodeStore<V> store;
    private final ToIntFunction<String> levelOf;
    private final int pinned;
    private int root;
    private long size;
    // whether the pinned id holds no node of the tree, as when the tree is empty, or its root was just freed
    private boolean pinnedFree;

    public GTree(NodeStore<V> store, ToIntFunction<String> levelOf) {
        this(store, levelOf, NONE, NONE, 0);
    }

    /** @param root the root's id, which is pinned if pinned isn't NONE, or NONE when the tree is empty */
    public GTree(NodeStore<V> store, ToIntFunction<String> levelOf, int root, int pinned, long size) {
        if (pinned != NONE && root != NONE && root != pinned)
            throw new IllegalArgumentException("A pinned root must be at its pinned id");
        this.store = store;
        this.levelOf = levelOf;
        this.pinned = pinned;
        this.root = root;
        this.size = size;
        this.pinnedFree = pinned != NONE && root == NONE;
    }

    /** A node without keys, as the pinned id holds when the tree is empty. */
    public static <V> Node<V> emptyNode() {
        return new Node<>(0, new ArrayList<>(), new ArrayList<>(), list(NONE));
    }

    private void free(int id) {
        if (id == pinned)
            pinnedFree = true;
        else
            store.free(id);
    }

    /** Put the new root at the pinned id, if there is one. */
    private int settle(int newRoot) {
        if (pinned == NONE || newRoot == pinned)
            return newRoot;
        if (newRoot == NONE) {
            store.write(pinned, emptyNode());
            pinnedFree = true;
            return NONE;
        }
        Node<V> top = store.read(newRoot);
        if (pinnedFree) {
            store.write(pinned, top);
            store.free(newRoot);
        } else {
            // a node was put above the old root, which is thus one of its children
            int i = top.children.indexOf(pinned);
            if (i < 0)
                throw new IllegalStateException("The pinned node is neither the root nor its child");
            Node<V> below = store.read(pinned);
            top.children.set(i, newRoot);
            store.write(newRoot, below);
            store.write(pinned, top);
        }
        pinnedFree = false;
        return pinned;
    }

    /** The level of a key, from the first bytes of its hash: how many of its leading groups of log2(base) bits are 0. */
    public static int levelFromHash(byte[] hash, int base) {
        int bits = Integer.numberOfTrailingZeros(base);
        if (Integer.bitCount(base) != 1 || bits == 0)
            throw new IllegalArgumentException("The base must be a power of 2");
        int level = 0;
        for (int start = 0; start + bits <= hash.length * 8; start += bits) {
            for (int b = start; b < start + bits; b++)
                if ((hash[b / 8] & (0x80 >>> (b % 8))) != 0)
                    return level;
            level++;
        }
        return level;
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

    /** The position of key in keys, or -(insertion point) - 1, as Collections.binarySearch. */
    private static int search(List<String> keys, String key) {
        return Collections.binarySearch(keys, key);
    }

    public V get(String key) {
        int id = root;
        while (id != NONE) {
            Node<V> n = store.read(id);
            int pos = search(n.keys, key);
            if (pos >= 0)
                return n.values.get(pos);
            id = n.children.get(-pos - 1);
        }
        return null;
    }

    /** Insert or replace. Returns the previous value for key, or null if it was absent. */
    public V put(String key, V value) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(value);
        int level = levelOf.applyAsInt(key);
        Object[] old = new Object[1];
        root = settle(insert(root, key, value, level, old));
        if (old[0] == null)
            size++;
        return (V) old[0];
    }

    private int insert(int id, String key, V value, int level, Object[] old) {
        if (id == NONE)
            return store.allocate(new Node<>(level, list(key), list(value), list(NONE, NONE)));
        Node<V> n = store.read(id);
        if (n.level > level) {
            int pos = search(n.keys, key);
            if (pos >= 0)
                throw new MalformedTree("Key at the wrong level: " + key);
            int i = -pos - 1;
            int child = n.children.get(i);
            int updated = insert(child, key, value, level, old);
            // a parent only changes if its child moved, so most inserts change only the node they end in
            if (updated != child) {
                n.children.set(i, updated);
                store.write(id, n);
            }
            return id;
        }
        if (n.level == level) {
            int pos = search(n.keys, key);
            if (pos >= 0) {
                old[0] = n.values.set(pos, value);
                store.write(id, n);
                return id;
            }
            int i = -pos - 1;
            int[] halves = split(n.children.get(i), key);
            n.keys.add(i, key);
            n.values.add(i, value);
            n.children.set(i, halves[0]);
            n.children.add(i + 1, halves[1]);
            store.write(id, n);
            return id;
        }
        // the new key goes above this subtree, which splits around it
        int[] halves = split(id, key);
        return store.allocate(new Node<>(level, list(key), list(value), list(halves[0], halves[1])));
    }

    /** Split the subtree at id, which doesn't hold key, into those keys below key and those above. Only the nodes on
     *  key's search path change: each splits in two, keeping its id for one half if it has keys. */
    private int[] split(int id, String key) {
        if (id == NONE)
            return new int[]{NONE, NONE};
        Node<V> n = store.read(id);
        int pos = search(n.keys, key);
        if (pos >= 0)
            throw new MalformedTree("Split at a key present: " + key);
        int i = -pos - 1;
        int[] below = split(n.children.get(i), key);
        Node<V> left = new Node<>(n.level, new ArrayList<>(n.keys.subList(0, i)), new ArrayList<>(n.values.subList(0, i)),
                concat(n.children.subList(0, i), below[0]));
        Node<V> right = new Node<>(n.level, new ArrayList<>(n.keys.subList(i, n.keys.size())),
                new ArrayList<>(n.values.subList(i, n.values.size())),
                concat(below[1], n.children.subList(i + 1, n.children.size())));
        int leftId, rightId;
        if (left.keys.isEmpty() && right.keys.isEmpty()) {
            free(id);
            return below;
        }
        if (left.keys.isEmpty()) {
            leftId = below[0];
            store.write(id, right);
            rightId = id;
        } else if (right.keys.isEmpty()) {
            store.write(id, left);
            leftId = id;
            rightId = below[1];
        } else {
            store.write(id, left);
            leftId = id;
            rightId = store.allocate(right);
        }
        return new int[]{leftId, rightId};
    }

    /** Remove key if present. Returns the removed value, or null if it was absent. */
    public V remove(String key) {
        Objects.requireNonNull(key);
        Object[] old = new Object[1];
        int updated = delete(root, key, old);
        if (old[0] != null)
            root = settle(updated);
        if (old[0] != null)
            size--;
        return (V) old[0];
    }

    private int delete(int id, String key, Object[] old) {
        if (id == NONE)
            return NONE;
        Node<V> n = store.read(id);
        int pos = search(n.keys, key);
        if (pos < 0) {
            int i = -pos - 1;
            int child = n.children.get(i);
            int updated = delete(child, key, old);
            if (updated != child) {
                n.children.set(i, updated);
                store.write(id, n);
            }
            return id;
        }
        old[0] = n.values.get(pos);
        int joined = join(n.children.get(pos), n.children.get(pos + 1));
        n.keys.remove(pos);
        n.values.remove(pos);
        n.children.remove(pos + 1);
        n.children.set(pos, joined);
        if (n.keys.isEmpty()) {
            free(id);
            return joined;
        }
        store.write(id, n);
        return id;
    }

    /** Join two subtrees, all of whose keys in a are below all of those in b. This changes the nodes down the right
     *  edge of a and the left edge of b, as far as their levels meet. */
    private int join(int a, int b) {
        if (a == NONE)
            return b;
        if (b == NONE)
            return a;
        Node<V> na = store.read(a), nb = store.read(b);
        if (na.level > nb.level) {
            int last = na.children.size() - 1;
            int child = na.children.get(last), joined = join(child, b);
            if (joined != child) {
                na.children.set(last, joined);
                store.write(a, na);
            }
            return a;
        }
        if (nb.level > na.level) {
            int child = nb.children.get(0), joined = join(a, child);
            if (joined != child) {
                nb.children.set(0, joined);
                store.write(b, nb);
            }
            return b;
        }
        int middle = join(na.children.get(na.children.size() - 1), nb.children.get(0));
        na.keys.addAll(nb.keys);
        na.values.addAll(nb.values);
        na.children.set(na.children.size() - 1, middle);
        na.children.addAll(nb.children.subList(1, nb.children.size()));
        store.write(a, na);
        free(b);
        return a;
    }

    @Override
    public Iterator<Entry<V>> iterator() {
        return new Iterator<>() {
            // each node on the way down, with the index of the next of its keys to return
            final Deque<int[]> stack = new ArrayDeque<>();

            {
                descend(root);
            }

            private void descend(int id) {
                while (id != NONE) {
                    stack.push(new int[]{id, 0});
                    id = store.read(id).children.get(0);
                }
            }

            @Override
            public boolean hasNext() {
                return ! stack.isEmpty();
            }

            @Override
            public Entry<V> next() {
                if (stack.isEmpty())
                    throw new NoSuchElementException();
                int[] top = stack.peek();
                Node<V> n = store.read(top[0]);
                Entry<V> res = new Entry<>(n.keys.get(top[1]), n.values.get(top[1]));
                top[1]++;
                if (top[1] == n.keys.size())
                    stack.pop();
                descend(n.children.get(top[1]));
                return res;
            }
        };
    }

    /** Check that each node holds keys of its own level only, in order, within its bounds, with lower children, and
     *  that none is empty. Returns the number of keys. */
    public long checkInvariants() {
        long counted = check(root, null, null, Integer.MAX_VALUE);
        if (counted != size)
            throw new IllegalStateException("Size mismatch: counted " + counted + " but size = " + size);
        return counted;
    }

    private long check(int id, String low, String high, int aboveLevel) {
        if (id == NONE)
            return 0;
        Node<V> n = store.read(id);
        if (n.keys.isEmpty())
            throw new IllegalStateException("Empty node " + id);
        if (n.level >= aboveLevel)
            throw new IllegalStateException("Node " + id + " at level " + n.level + " below one at " + aboveLevel);
        long count = n.keys.size();
        for (int i = 0; i < n.keys.size(); i++) {
            String k = n.keys.get(i);
            if (levelOf.applyAsInt(k) != n.level)
                throw new IllegalStateException("Key " + k + " in a node at level " + n.level);
            if (i > 0 && n.keys.get(i - 1).compareTo(k) >= 0)
                throw new IllegalStateException("Keys out of order in node " + id);
            if ((low != null && k.compareTo(low) <= 0) || (high != null && k.compareTo(high) >= 0))
                throw new IllegalStateException("Key " + k + " outside its node's bounds");
        }
        for (int i = 0; i < n.children.size(); i++)
            count += check(n.children.get(i), i == 0 ? low : n.keys.get(i - 1),
                    i == n.keys.size() ? high : n.keys.get(i), n.level);
        return count;
    }

    /** The structure below the root, without node ids: equal for two trees exactly when they have the same shape. */
    public String shape() {
        StringBuilder b = new StringBuilder();
        shape(root, b);
        return b.toString();
    }

    private void shape(int id, StringBuilder b) {
        if (id == NONE) {
            b.append('.');
            return;
        }
        Node<V> n = store.read(id);
        b.append('(').append(n.level);
        for (int i = 0; i < n.keys.size(); i++) {
            shape(n.children.get(i), b);
            b.append(' ').append(n.keys.get(i)).append(' ');
        }
        shape(n.children.get(n.keys.size()), b);
        b.append(')');
    }

    @SafeVarargs
    private static <T> List<T> list(T... items) {
        return new ArrayList<>(Arrays.asList(items));
    }

    private static List<Integer> concat(List<Integer> a, int b) {
        List<Integer> res = new ArrayList<>(a);
        res.add(b);
        return res;
    }

    private static List<Integer> concat(int a, List<Integer> b) {
        List<Integer> res = new ArrayList<>();
        res.add(a);
        res.addAll(b);
        return res;
    }
}
