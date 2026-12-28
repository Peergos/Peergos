package peergos.shared.user.fs.cryptree;

import peergos.shared.*;
import peergos.shared.btree.BPlusTree;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.random.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

/** The children of a directory as a B+ tree sorted by name, so finding, adding or removing one reads a path from the
 *  root, rather than every chunk.
 *
 *  Node 0 is the directory's first chunk. Node i is stored at a map key and BAT derived from the tree secret, in the
 *  first chunk's base block, and i. Each node's next chunk is node i + 1, and a leaf's entries are its chunk's
 *  children, so code that walks a directory's chunks sees every child. A freed node is left as an empty leaf, to keep
 *  that chain whole, and reused by the next allocation.
 *
 *  The tree is synchronous, so each operation runs against the nodes loaded so far, and on reaching one that isn't,
 *  loads it and runs again.
 */
public class DirTree {
    public static final int ROOT = 0;
    private static final int SECRET_BYTES = 32;
    private static boolean NEW_DIRS_ARE_TREES = false;

    public static synchronized void setNewDirsAreTrees(boolean trees) {
        NEW_DIRS_ARE_TREES = trees;
    }

    public static synchronized boolean newDirsAreTrees() {
        return NEW_DIRS_ARE_TREES;
    }

    private static int leafCapacity() {
        return Math.max(2, CryptreeNode.getMaxChildLinksPerBlob());
    }

    private static int internalCapacity() {
        return Math.max(3, CryptreeNode.getMaxChildLinksPerBlob());
    }

    public static final class NodeData implements Cborable {
        public final boolean isLeaf;
        public final List<NamedRelativeCapability> entries;
        public final List<String> keys;
        public final List<Integer> children;
        // only in the root
        public final Optional<Integer> allocated;
        public final List<Integer> free;
        public final Optional<Long> size;
        // the chunk a conversion left at the old chain's end, which a delete of the directory removes
        public final Optional<Pair<byte[], Optional<Bat>>> blocker;

        public NodeData(boolean isLeaf,
                        List<NamedRelativeCapability> entries,
                        List<String> keys,
                        List<Integer> children,
                        Optional<Integer> allocated,
                        List<Integer> free,
                        Optional<Long> size,
                        Optional<Pair<byte[], Optional<Bat>>> blocker) {
            this.isLeaf = isLeaf;
            this.entries = entries;
            this.keys = keys;
            this.children = children;
            this.allocated = allocated;
            this.free = free;
            this.size = size;
            this.blocker = blocker;
        }

        public static NodeData emptyLeaf(Optional<Integer> allocated) {
            return new NodeData(true, Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyList(), allocated, Collections.emptyList(), allocated.map(a -> 0L), Optional.empty());
        }

        /** This node with each entry replaced by the one for its link's old location, under the entry's own name, which
         *  orders it, and dropped if there is none, as for a link to a child that no longer exists. */
        public NodeData withEntries(Map<ByteArrayWrapper, NamedRelativeCapability> byOldLocation) {
            List<NamedRelativeCapability> updated = entries.stream()
                    .map(e -> Optional.ofNullable(byOldLocation.get(new ByteArrayWrapper(e.cap.getMapKey())))
                            .map(r -> new NamedRelativeCapability(e.name, r.cap, r.isDir, r.mimetype, r.created)))
                    .filter(Optional::isPresent)
                    .map(Optional::get)
                    .collect(Collectors.toList());
            return new NodeData(isLeaf, updated, keys, children, allocated, free, size.map(n -> n - (entries.size() - updated.size())), Optional.empty());
        }

        public BPlusTree.Node toNode(int id) {
            if (isLeaf) {
                BPlusTree.LeafNode n = new BPlusTree.LeafNode(Math.max(leafCapacity(), entries.size()));
                for (int i = 0; i < entries.size(); i++) {
                    n.keys[i] = entries.get(i).name.name;
                    n.values[i] = entries.get(i);
                }
                n.keyCount = entries.size();
                n.id = id;
                return n;
            }
            BPlusTree.InternalNode n = new BPlusTree.InternalNode(Math.max(internalCapacity(), keys.size()));
            for (int i = 0; i < keys.size(); i++) {
                n.keys[i] = keys.get(i);
                n.children[i] = children.get(i);
            }
            n.keyCount = keys.size();
            n.id = id;
            return n;
        }

        public static NodeData fromNode(BPlusTree.Node n, Optional<Integer> allocated, List<Integer> free, Optional<Long> size,
                                        Optional<Pair<byte[], Optional<Bat>>> blocker) {
            if (n.isLeaf()) {
                BPlusTree.LeafNode leaf = (BPlusTree.LeafNode) n;
                List<NamedRelativeCapability> entries = new ArrayList<>(leaf.keyCount);
                for (int i = 0; i < leaf.keyCount; i++)
                    entries.add((NamedRelativeCapability) leaf.values[i]);
                return new NodeData(true, entries, Collections.emptyList(),
                        Collections.emptyList(), allocated, free, size, blocker);
            }
            BPlusTree.InternalNode in = (BPlusTree.InternalNode) n;
            List<String> keys = new ArrayList<>(in.keyCount);
            List<Integer> children = new ArrayList<>(in.keyCount);
            for (int i = 0; i < in.keyCount; i++) {
                keys.add(in.keys[i]);
                children.add(in.children[i]);
            }
            return new NodeData(false, Collections.emptyList(), keys, children, allocated, free, size, blocker);
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("l", new CborObject.CborBoolean(isLeaf));
            if (isLeaf) {
                state.put("c", new CborObject.CborList(entries));
            } else {
                state.put("k", new CborObject.CborList(keys.stream()
                        .map(CborObject.CborString::new)
                        .collect(Collectors.toList())));
                state.put("i", new CborObject.CborList(children.stream()
                        .map(i -> new CborObject.CborLong(i))
                        .collect(Collectors.toList())));
            }
            allocated.ifPresent(a -> state.put("a", new CborObject.CborLong(a)));
            size.ifPresent(n -> state.put("n", new CborObject.CborLong(n)));
            if (! free.isEmpty())
                state.put("f", new CborObject.CborList(free.stream()
                        .map(i -> new CborObject.CborLong(i))
                        .collect(Collectors.toList())));
            blocker.ifPresent(b -> {
                state.put("b", new CborObject.CborByteArray(b.left));
                b.right.ifPresent(bat -> state.put("bb", bat));
            });
            return CborObject.CborMap.build(state);
        }

        public static NodeData fromCbor(Cborable cbor) {
            if (! (cbor instanceof CborObject.CborMap))
                throw new IllegalStateException("Incorrect cbor for DirTree.NodeData: " + cbor);
            CborObject.CborMap m = (CborObject.CborMap) cbor;
            boolean isLeaf = m.getBoolean("l");
            Optional<Integer> allocated = m.getOptionalLong("a").map(Long::intValue);
            List<Integer> free = m.containsKey("f") ?
                    m.getList("f", c -> (int) ((CborObject.CborLong) c).value) :
                    Collections.emptyList();
            Optional<Long> size = m.getOptionalLong("n");
            Optional<Pair<byte[], Optional<Bat>>> blocker = m.containsKey("b") ?
                    Optional.of(new Pair<>(m.getByteArray("b"), m.containsKey("bb") ? Optional.of(m.get("bb", Bat::fromCbor)) : Optional.empty())) :
                    Optional.empty();
            if (isLeaf)
                return new NodeData(true, m.getList("c", NamedRelativeCapability::fromCbor),
                        Collections.emptyList(), Collections.emptyList(),
                        allocated, free, size, blocker);
            return new NodeData(false, Collections.emptyList(),
                    m.getList("k", c -> ((CborObject.CborString) c).value),
                    m.getList("i", c -> (int) ((CborObject.CborLong) c).value),
                    allocated, free, size, blocker);
        }
    }

    private static final class MissingNode extends RuntimeException {
        final int id;

        MissingNode(int id) {
            super("Directory tree node " + id + " not loaded");
            this.id = id;
        }
    }

    private final CryptreeNode root;
    private final AbsoluteCapability cap;
    private final byte[] secret;
    private final Snapshot version;
    private final NetworkAccess network;
    private final Map<Integer, CryptreeNode> raw = new HashMap<>();
    private final Map<Integer, BPlusTree.Node> nodes = new HashMap<>();
    private final Map<Integer, Pair<byte[], Optional<Bat>>> locations = new ConcurrentHashMap<>();
    private final int allocated;
    private final List<Integer> free;
    private final long size;
    private final Optional<Pair<byte[], Optional<Bat>>> blocker;

    private DirTree(CryptreeNode root, AbsoluteCapability cap, byte[] secret, NodeData rootData, Snapshot version, NetworkAccess network) {
        this.root = root;
        this.cap = cap;
        this.secret = secret;
        this.version = version;
        this.network = network;
        this.allocated = rootData.allocated.orElseThrow(() -> new IllegalStateException("Directory tree root has no size"));
        this.free = rootData.free;
        this.size = rootData.size.orElseThrow(() -> new IllegalStateException("Directory tree root has no count"));
        this.blocker = rootData.blocker;
        raw.put(ROOT, root);
        nodes.put(ROOT, rootData.toNode(ROOT));
    }

    /** The chunk a conversion left at the end of the directory's old chain, if any. */
    public static CompletableFuture<Optional<Pair<byte[], Optional<Bat>>>> blocker(CryptreeNode root, AbsoluteCapability cap, NetworkAccess network) {
        return nodeData(root, cap, network).thenApply(d -> d.blocker);
    }

    public static CompletableFuture<DirTree> load(CryptreeNode root, AbsoluteCapability cap, Snapshot version, NetworkAccess network) {
        byte[] secret = root.getBaseBlock(cap.rBaseKey).treeSecret
                .orElseThrow(() -> new IllegalStateException("Not a directory tree"));
        return nodeData(root, cap, network)
                .thenApply(data -> new DirTree(root, cap, secret, data, version, network));
    }

    // a node's children are a block of their own, fetched again on every read without this
    private static final Map<Pair<Multihash, ByteArrayWrapper>, NodeData> decoded = new LRUCache<>(128);

    public static void clearNodeCache() {
        synchronized (decoded) {
            decoded.clear();
        }
    }

    private static CompletableFuture<NodeData> nodeData(CryptreeNode node, AbsoluteCapability cap, NetworkAccess network) {
        Optional<Pair<Multihash, ByteArrayWrapper>> key = node.committedHash().toOptional()
                .map(h -> new Pair<>(h, new ByteArrayWrapper(cap.rBaseKey.serialize())));
        if (key.isPresent()) {
            synchronized (decoded) {
                NodeData cached = decoded.get(key.get());
                if (cached != null)
                    return Futures.of(cached);
            }
        }
        return node.getLinkedData(cap.owner, cap.rBaseKey, CryptreeNode.ChildrenLinks::fromCbor, network.hasher, network, x -> {})
                .thenApply(links -> {
                    NodeData data = links.tree.orElseThrow(() -> new IllegalStateException("Not a directory tree node"));
                    key.ifPresent(k -> {
                        synchronized (decoded) {
                            decoded.put(k, data);
                        }
                    });
                    return data;
                });
    }

    public static CompletableFuture<CryptreeNode.DirAndChildren> createEmptyRoot(SymmetricKey rBaseKey,
                                                                                SymmetricKey wBaseKey,
                                                                                Optional<SigningPrivateKeyAndPublicHash> signingPair,
                                                                                FileProperties props,
                                                                                Optional<RelativeCapability> parentCap,
                                                                                SymmetricKey parentKey,
                                                                                Optional<Bat> inlineBat,
                                                                                Optional<BatId> mirrorBat,
                                                                                SafeRandom random,
                                                                                Hasher hasher) {
        byte[] secret = random.randomBytes(SECRET_BYTES);
        return locationOf(secret, 1, inlineBat.isPresent(), hasher)
                .thenCompose(next -> CryptreeNode.createDir(MaybeMultihash.empty(), rBaseKey, wBaseKey, signingPair, props,
                        parentCap, parentKey, RelativeCapability.buildSubsequentChunk(next.left, next.right, rBaseKey),
                        new CryptreeNode.ChildrenLinks(NodeData.emptyLeaf(Optional.of(1))), inlineBat, mirrorBat,
                        Optional.of(secret), random, hasher));
    }

    static CompletableFuture<Pair<byte[], Optional<Bat>>> locationOf(byte[] secret, int id, boolean withBat, Hasher hasher) {
        byte[] idBytes = new byte[]{(byte) (id >> 24), (byte) (id >> 16), (byte) (id >> 8), (byte) id};
        return hasher.sha256(ArrayOps.concat(secret, ArrayOps.concat(new byte[]{0}, idBytes)))
                .thenCompose(mapKey -> (withBat ?
                        hasher.sha256(ArrayOps.concat(secret, ArrayOps.concat(new byte[]{1}, idBytes))).thenApply(b -> Optional.of(new Bat(b))) :
                        Futures.of(Optional.<Bat>empty()))
                        .thenApply(bat -> new Pair<>(mapKey, bat)));
    }

    /** The tree of the directory at us, about to be modified. Its root comes from base, not from a copy the caller
     *  holds, which an earlier step of the same operation may have changed. A chunked directory is rewritten as a tree
     *  first, unless two of its children share a name, which a tree can't hold, when this is empty.
     */
    static CompletableFuture<Optional<Pair<Snapshot, DirTree>>> forWrite(WritableAbsoluteCapability us,
                                                                         Snapshot base,
                                                                         Committer committer,
                                                                         SigningPrivateKeyAndPublicHash signer,
                                                                         NetworkAccess network,
                                                                         SafeRandom random,
                                                                         Hasher hasher) {
        return current(us, base, network).thenCompose(dir -> {
            if (dir.isDirTree(us.rBaseKey))
                return load(dir, us, base, network).thenApply(t -> Optional.of(new Pair<>(base, t)));
            return convert(dir, base, committer, us, signer, network, random, hasher)
                    .thenCompose(converted -> converted.isEmpty() ?
                            Futures.of(Optional.empty()) :
                            current(us, converted.get(), network)
                                    .thenCompose(root -> load(root, us, converted.get(), network))
                                    .thenApply(t -> Optional.of(new Pair<>(converted.get(), t))));
        });
    }

    static CompletableFuture<CryptreeNode> current(AbsoluteCapability us, Snapshot version, NetworkAccess network) {
        return network.getMetadata(version.get(us.writer), us)
                .thenApply(opt -> opt.orElseThrow(() -> new IllegalStateException("Directory not found")));
    }

    private static CompletableFuture<Optional<Snapshot>> convert(CryptreeNode dir,
                                                                 Snapshot base,
                                                                 Committer committer,
                                                                 WritableAbsoluteCapability us,
                                                                 SigningPrivateKeyAndPublicHash signer,
                                                                 NetworkAccess network,
                                                                 SafeRandom random,
                                                                 Hasher hasher) {
        List<NamedAbsoluteCapability> children = new ArrayList<>();
        List<byte[]> oldChunks = new ArrayList<>();
        byte[] secret = random.randomBytes(SECRET_BYTES);
        return walkChunks(dir, us, base, network, children, oldChunks).thenCompose(end -> {
            Set<String> names = new HashSet<>();
            for (NamedAbsoluteCapability c : children)
                if (! names.add(c.name.name))
                    return Futures.of(Optional.<Snapshot>empty());
            return locationOf(secret, 1, us.bat.isPresent(), hasher).thenCompose(next -> {
                CryptreeNode root = dir.withTreeRoot(us.rBaseKey, secret,
                        RelativeCapability.buildSubsequentChunk(next.left, next.right, us.rBaseKey));
                NodeData empty = new NodeData(true, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                        Optional.of(1), Collections.emptyList(), Optional.of(0L), Optional.of(end));
                DirTree t = new DirTree(root, us, secret, empty, base, network);
                List<NamedRelativeCapability> sorted = children.stream()
                        .map(c -> relative(us, c))
                        .sorted(Comparator.comparing(c -> c.name.name))
                        .collect(Collectors.toList());
                return t.run(tree -> {
                    for (NamedRelativeCapability c : sorted)
                        tree.put(c.name.name, c);
                    return true;
                }).thenCompose(p -> {
                    p.right.read(ROOT);
                    p.right.dirty.add(ROOT);
                    // A client without trees adds a chunk at end when the last one is full, which nothing else here
                    // writes. Writing there too makes the two commits conflict, rather than the chunk being lost.
                    SymmetricKey parentKey = dir.getParentKey(us.rBaseKey);
                    return CryptreeNode.createDir(MaybeMultihash.empty(), us.rBaseKey, us.wBaseKey.get(), Optional.empty(),
                                    FileProperties.EMPTY, dir.getParentBlock(parentKey).parentLink, parentKey,
                                    RelativeCapability.buildSubsequentChunk(random.randomBytes(RelativeCapability.MAP_KEY_LENGTH),
                                            Optional.of(Bat.random(random)), us.rBaseKey),
                                    new CryptreeNode.ChildrenLinks(Collections.emptyList()), end.right, dir.mirrorBatId(),
                                    random, hasher)
                            .thenCompose(blocker -> t.commit(p.right, base, committer, us, signer,
                                    Collections.singletonList(new Pair<>(end.left, blocker)), oldChunks, random, hasher));
                }).thenApply(Optional::of);
            });
        });
    }

    /** Collect the children and later chunks of a chunked directory.
     *
     * @return the location after the last chunk
     */
    private static CompletableFuture<Pair<byte[], Optional<Bat>>> walkChunks(CryptreeNode chunk,
                                                                            AbsoluteCapability cap,
                                                                            Snapshot version,
                                                                            NetworkAccess network,
                                                                            List<NamedAbsoluteCapability> children,
                                                                            List<byte[]> chunks) {
        return chunk.getDirectChildrenCapabilities(cap, version, network)
                .thenCompose(direct -> {
                    children.addAll(direct);
                    return chunk.getNextChunkLocation(cap.rBaseKey, Optional.empty(), cap.getMapKey(), cap.bat, network.hasher);
                }).thenCompose(loc -> {
                    AbsoluteCapability nextCap = cap.withMapKey(loc.left, loc.right);
                    return chunk.getNextChunk(version, nextCap, network).thenCompose(next -> {
                        if (next.isEmpty())
                            return Futures.of(loc);
                        chunks.add(loc.left);
                        return walkChunks(next.get().fileAccess, nextCap, version, network, children, chunks);
                    });
                });
    }

    private CompletableFuture<Pair<byte[], Optional<Bat>>> location(int id) {
        if (id == ROOT)
            return Futures.of(new Pair<>(cap.getMapKey(), cap.bat));
        Pair<byte[], Optional<Bat>> cached = locations.get(id);
        if (cached != null)
            return Futures.of(cached);
        return locationOf(secret, id, cap.bat.isPresent(), network.hasher)
                .thenApply(loc -> {
                    locations.put(id, loc);
                    return loc;
                });
    }

    private CompletableFuture<Boolean> fetch(Collection<Integer> ids) {
        return fetch(ids, true);
    }

    private CompletableFuture<Boolean> fetch(Collection<Integer> ids, boolean required) {
        List<Integer> missing = ids.stream()
                .filter(id -> ! nodes.containsKey(id))
                .distinct()
                .collect(Collectors.toList());
        if (missing.isEmpty())
            return Futures.of(true);
        return Futures.combineAllInOrder(missing.stream().map(this::location).collect(Collectors.toList()))
                .thenCompose(locs -> {
                    Map<ByteArrayWrapper, Integer> idByMapKey = new HashMap<>();
                    List<AbsoluteCapability> caps = new ArrayList<>();
                    for (int i = 0; i < missing.size(); i++) {
                        idByMapKey.put(new ByteArrayWrapper(locs.get(i).left), missing.get(i));
                        caps.add(cap.withMapKey(locs.get(i).left, locs.get(i).right));
                    }
                    return network.retrieveAllMetadata(caps, version)
                            .thenCompose(found -> {
                                if (required && found.left.size() != missing.size())
                                    throw new IllegalStateException("Missing directory tree nodes, found " +
                                            found.left.size() + " of " + missing.size());
                                return Futures.combineAll(found.left.stream()
                                        .map(rc -> nodeData(rc.fileAccess, rc.capability, network)
                                                .thenApply(data -> {
                                                    int id = idByMapKey.get(new ByteArrayWrapper(rc.capability.getMapKey()));
                                                    synchronized (nodes) {
                                                        raw.put(id, rc.fileAccess);
                                                        nodes.put(id, data.toNode(id));
                                                    }
                                                    return true;
                                                }))
                                        .collect(Collectors.toList()));
                            })
                            .thenApply(x -> true);
                });
    }

    /** Load the nodes on the paths from the root to each of keys, a level at a time. */
    private CompletableFuture<Boolean> prefetch(Collection<String> keys) {
        Map<Integer, List<String>> start = new HashMap<>();
        start.put(ROOT, new ArrayList<>(keys));
        return prefetchLevel(start);
    }

    private CompletableFuture<Boolean> prefetchLevel(Map<Integer, List<String>> keysByNode) {
        if (keysByNode.isEmpty())
            return Futures.of(true);
        return fetch(keysByNode.keySet()).thenCompose(x -> {
            Map<Integer, List<String>> next = new HashMap<>();
            for (Map.Entry<Integer, List<String>> e : keysByNode.entrySet()) {
                BPlusTree.Node n = nodes.get(e.getKey());
                if (n.isLeaf())
                    continue;
                BPlusTree.InternalNode in = (BPlusTree.InternalNode) n;
                for (String key : e.getValue())
                    next.computeIfAbsent(in.children[BPlusTree.childIndex(in, key)], k -> new ArrayList<>()).add(key);
            }
            return prefetchLevel(next);
        });
    }

    /** The changes one run of an operation makes, over the nodes loaded so far. */
    private final class Overlay implements BPlusTree.NodeStore {
        final Map<Integer, BPlusTree.Node> working = new HashMap<>();
        final SortedSet<Integer> dirty = new TreeSet<>();
        final Set<Integer> freed = new HashSet<>();
        int allocated = DirTree.this.allocated;
        final List<Integer> free = new ArrayList<>(DirTree.this.free);
        long size = DirTree.this.size;
        boolean metaChanged = false;

        @Override
        public BPlusTree.Node read(int id) {
            if (freed.contains(id))
                throw new IllegalStateException("Read of freed directory tree node " + id);
            BPlusTree.Node n = working.get(id);
            if (n != null)
                return n;
            BPlusTree.Node loaded = nodes.get(id);
            if (loaded == null)
                throw new MissingNode(id);
            BPlusTree.Node copy = loaded.copy(loaded.isLeaf() ? leafCapacity() : internalCapacity());
            working.put(id, copy);
            return copy;
        }

        @Override
        public void write(int id, BPlusTree.Node node) {
            node.id = id;
            working.put(id, node);
            dirty.add(id);
        }

        @Override
        public int allocate(BPlusTree.Node node) {
            int id = free.isEmpty() ? allocated++ : free.remove(free.size() - 1);
            freed.remove(id);
            node.id = id;
            working.put(id, node);
            dirty.add(id);
            metaChanged = true;
            return id;
        }

        @Override
        public void free(int id) {
            working.remove(id);
            freed.add(id);
            free.add(id);
            dirty.add(id);
            metaChanged = true;
        }
    }

    /** The number of children, counted only up to limit, as a chunked directory's first chunk holds at most that many. */
    public CompletableFuture<Integer> countUpTo(int limit) {
        return run(t -> {
            int n = 0;
            for (Iterator<BPlusTree.Entry<NamedRelativeCapability>> it = t.iterator(); n < limit && it.hasNext(); it.next())
                n++;
            return n;
        }).thenApply(p -> p.left);
    }

    private <T> CompletableFuture<Pair<T, Overlay>> run(Function<BPlusTree<NamedRelativeCapability>, T> op) {
        Overlay o = new Overlay();
        T res;
        try {
            BPlusTree<NamedRelativeCapability> t = new BPlusTree<>(o, leafCapacity(), internalCapacity(), ROOT, size);
            res = op.apply(t);
            if (t.size() != size) {
                o.size = t.size();
                o.metaChanged = true;
            }
        } catch (MissingNode m) {
            return fetch(Collections.singletonList(m.id)).thenCompose(x -> run(op));
        }
        return Futures.of(new Pair<>(res, o));
    }

    private CompletableFuture<Snapshot> commit(Overlay o,
                                               Snapshot base,
                                               Committer committer,
                                               WritableAbsoluteCapability us,
                                               SigningPrivateKeyAndPublicHash signer,
                                               SafeRandom random,
                                               Hasher hasher) {
        return commit(o, base, committer, us, signer, Collections.emptyList(), Collections.emptyList(), random, hasher);
    }

    /** Every node the operation changed, with any other chunks to write or remove, in one commit. Otherwise a reader
     *  can find a node pointing at one not written yet, and if the session ends there, the directory stays unreadable.
     */
    private CompletableFuture<Snapshot> commit(Overlay o,
                                               Snapshot base,
                                               Committer committer,
                                               WritableAbsoluteCapability us,
                                               SigningPrivateKeyAndPublicHash signer,
                                               List<Pair<byte[], CryptreeNode.DirAndChildren>> others,
                                               List<byte[]> toRemove,
                                               SafeRandom random,
                                               Hasher hasher) {
        // a listing reads every id below allocated, free ones too
        if (o.allocated > 2 * minNodes(o.size))
            return compact(o).thenCompose(c -> Futures.combineAllInOrder(c.right.stream()
                            .map(id -> location(id).thenApply(loc -> loc.left))
                            .collect(Collectors.toList()))
                    .thenCompose(removed -> {
                        for (byte[] key : removed)
                            DirTreeMerge.record(us.writer, key, us, random);
                        List<byte[]> allRemoved = new ArrayList<>(toRemove);
                        allRemoved.addAll(removed);
                        return write(c.left, base, committer, us, signer, others, allRemoved, random, hasher);
                    }));
        return write(o, base, committer, us, signer, others, toRemove, random, hasher);
    }

    /** The fewest nodes that can hold size children. */
    private static int minNodes(long size) {
        long level = Math.max(1, (size + leafCapacity() - 1) / leafCapacity());
        long total = level;
        while (level > 1) {
            level = (level + internalCapacity() - 1) / internalCapacity();
            total += level;
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    /** The tree after o, rebuilt from its children in order, which fills each node as a split does, with the ids of
     *  the nodes it no longer uses that are stored. */
    private CompletableFuture<Pair<Overlay, List<Integer>>> compact(Overlay o) {
        // free ids are stored too, as empty leaves, and the rebuilt tree may reuse them
        List<Integer> stored = IntStream.range(0, allocated).boxed().collect(Collectors.toList());
        return fetch(stored).thenApply(x -> {
            List<NamedRelativeCapability> all = new ArrayList<>();
            Iterator<BPlusTree.Entry<NamedRelativeCapability>> it =
                    new BPlusTree<NamedRelativeCapability>(o, leafCapacity(), internalCapacity(), ROOT, o.size).iterator();
            while (it.hasNext())
                all.add(it.next().value);
            Overlay rebuilt = new Overlay();
            rebuilt.allocated = 1;
            rebuilt.free.clear();
            rebuilt.write(ROOT, new BPlusTree.LeafNode(leafCapacity()));
            BPlusTree<NamedRelativeCapability> t = new BPlusTree<>(rebuilt, leafCapacity(), internalCapacity(), ROOT, 0);
            for (NamedRelativeCapability c : all)
                t.put(c.name.name, c);
            rebuilt.size = all.size();
            rebuilt.metaChanged = true;
            List<Integer> unused = IntStream.range(rebuilt.allocated, allocated)
                    .boxed()
                    .collect(Collectors.toList());
            return new Pair<>(rebuilt, unused);
        });
    }

    private CompletableFuture<Snapshot> write(Overlay o,
                                              Snapshot base,
                                              Committer committer,
                                              WritableAbsoluteCapability us,
                                              SigningPrivateKeyAndPublicHash signer,
                                              List<Pair<byte[], CryptreeNode.DirAndChildren>> others,
                                              List<byte[]> toRemove,
                                              SafeRandom random,
                                              Hasher hasher) {
        if (o.metaChanged) {
            o.read(ROOT);
            o.dirty.add(ROOT);
        }
        return Futures.combineAllInOrder(o.dirty.stream()
                        .map(id -> buildNode(id, o, us, random, hasher))
                        .collect(Collectors.toList()))
                .thenCompose(nodes -> {
                    for (Pair<byte[], CryptreeNode.DirAndChildren> n : nodes)
                        DirTreeMerge.record(us.writer, n.left, us, random);
                    List<Pair<byte[], CryptreeNode.DirAndChildren>> all = new ArrayList<>(nodes);
                    all.addAll(others);
                    return IpfsTransaction.call(us.owner, tid -> Futures.combineAllInOrder(all.stream()
                                            .map(n -> n.right.commitChildrenLinks(us, signer, network, tid))
                                            .collect(Collectors.toList()))
                                    .thenCompose(x -> network.uploadChunks(base, committer, us.owner, signer, all.stream()
                                                    .map(n -> new Pair<>(n.left, n.right.dir))
                                                    .collect(Collectors.toList()),
                                            toRemove, tid)),
                            network.dhtClient);
                });
    }

    private CompletableFuture<Pair<byte[], CryptreeNode.DirAndChildren>> buildNode(int id,
                                                                                  Overlay o,
                                                                                  WritableAbsoluteCapability us,
                                                                                  SafeRandom random,
                                                                                  Hasher hasher) {
        Optional<Integer> allocated = id == ROOT ? Optional.of(o.allocated) : Optional.empty();
        List<Integer> free = id == ROOT ? o.free : Collections.emptyList();
        NodeData data = o.freed.contains(id) ?
                NodeData.emptyLeaf(allocated) :
                NodeData.fromNode(o.working.get(id), allocated, free, id == ROOT ? Optional.of(o.size) : Optional.empty(),
                        id == ROOT ? blocker : Optional.empty());
        CryptreeNode.ChildrenLinks links = new CryptreeNode.ChildrenLinks(data);
        CryptreeNode existing = raw.get(id);
        if (existing != null)
            return location(id).thenCompose(loc -> existing.withChildren(us.rBaseKey, links, random, hasher)
                    .thenApply(d -> new Pair<>(loc.left, d)));
        SymmetricKey parentKey = root.getParentKey(us.rBaseKey);
        Optional<RelativeCapability> parentCap = root.getParentBlock(parentKey).parentLink;
        return location(id).thenCompose(loc -> location(id + 1).thenCompose(next -> CryptreeNode.createDir(MaybeMultihash.empty(),
                        us.rBaseKey, us.wBaseKey.get(), Optional.empty(), FileProperties.EMPTY, parentCap, parentKey,
                        RelativeCapability.buildSubsequentChunk(next.left, next.right, us.rBaseKey), links, loc.right,
                        root.mirrorBatId(), random, hasher)
                .thenApply(d -> new Pair<>(loc.left, d))));
    }

    private boolean isAt(NamedRelativeCapability link, AbsoluteCapability target) {
        return link.cap.toAbsolute(cap).getLocation().equals(target.getLocation());
    }

    public CompletableFuture<Optional<NamedRelativeCapability>> get(String name) {
        return prefetch(Collections.singletonList(name))
                .thenCompose(x -> run(t -> t.get(name)))
                .thenApply(p -> Optional.ofNullable(p.left));
    }

    public CompletableFuture<List<NamedRelativeCapability>> getByNames(Collection<String> names) {
        return prefetch(names)
                .thenCompose(x -> run(t -> names.stream()
                        .map(t::get)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toList())))
                .thenApply(p -> p.left);
    }

    /** Every child, from all the nodes at once. */
    public CompletableFuture<List<NamedRelativeCapability>> getAll() {
        List<Integer> ids = IntStream.range(0, allocated).boxed().collect(Collectors.toList());
        return fetch(ids).thenApply(x -> {
            Set<Integer> freeIds = new HashSet<>(free);
            List<NamedRelativeCapability> res = new ArrayList<>();
            for (int id : ids) {
                if (freeIds.contains(id))
                    continue;
                BPlusTree.Node n = nodes.get(id);
                if (! n.isLeaf())
                    continue;
                BPlusTree.LeafNode leaf = (BPlusTree.LeafNode) n;
                for (int i = 0; i < leaf.keyCount; i++)
                    res.add((NamedRelativeCapability) leaf.values[i]);
            }
            return res;
        });
    }

    /** Check the tree's structure, throwing if it is broken.
     *
     * @return the number of children
     */
    public CompletableFuture<Integer> verify() {
        return getAll().thenApply(all -> {
            new BPlusTree<NamedRelativeCapability>(new Overlay(), leafCapacity(), internalCapacity(), ROOT, all.size()).checkInvariants();
            return all.size();
        });
    }

    /** An unpaired surrogate is written as '?', so the name would be stored where it doesn't sort. */
    private static void checkEncodable(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < name.length() && Character.isLowSurrogate(name.charAt(i + 1)))
                i++;
            else if (c >= 0xD800 && c <= 0xDFFF)
                throw new IllegalArgumentException("Illegal file name: it has half a UTF-16 surrogate pair");
        }
    }

    public CompletableFuture<Snapshot> add(Snapshot base,
                                           Committer committer,
                                           List<NamedRelativeCapability> children,
                                           WritableAbsoluteCapability us,
                                           SigningPrivateKeyAndPublicHash signer,
                                           SafeRandom random,
                                               Hasher hasher) {
        List<String> names = children.stream().map(c -> c.name.name).collect(Collectors.toList());
        names.forEach(DirTree::checkEncodable);
        return prefetch(names)
                .thenCompose(x -> run(t -> {
                    List<String> conflicts = names.stream()
                            .filter(n -> t.get(n) != null)
                            .collect(Collectors.toList());
                    if (! conflicts.isEmpty() || new HashSet<>(names).size() != names.size())
                        throw new IllegalStateException("Name conflict in target directory " + conflicts);
                    for (NamedRelativeCapability child : children)
                        t.put(child.name.name, child);
                    return true;
                }))
                .thenCompose(p -> commit(p.right, base, committer, us, signer, random, hasher));
    }

    /** Remove the children at the given locations, looked up by the given names, and failing that, by location, as
     *  a child renamed elsewhere since the caller listed us is under another name. */
    public CompletableFuture<Snapshot> remove(Snapshot base,
                                              Committer committer,
                                              List<NamedAbsoluteCapability> children,
                                              WritableAbsoluteCapability us,
                                              SigningPrivateKeyAndPublicHash signer,
                                              SafeRandom random,
                                              Hasher hasher) {
        List<String> names = children.stream().map(c -> c.name.name).collect(Collectors.toList());
        return prefetch(names)
                .thenCompose(x -> run(t -> children.stream()
                        .filter(c -> {
                            NamedRelativeCapability existing = t.get(c.name.name);
                            return existing == null || ! isAt(existing, c.cap);
                        }).collect(Collectors.toList())))
                .thenCompose(p -> p.left.isEmpty() ?
                        Futures.of(names) :
                        getAll().thenApply(all -> {
                            Set<Location> missed = p.left.stream()
                                    .map(c -> c.cap.getLocation())
                                    .collect(Collectors.toSet());
                            List<String> actual = all.stream()
                                    .filter(e -> missed.contains(e.cap.toAbsolute(cap).getLocation()))
                                    .map(e -> e.name.name)
                                    .collect(Collectors.toList());
                            List<String> res = new ArrayList<>(names);
                            res.addAll(actual);
                            return res;
                        }))
                .thenCompose(toRemove -> {
                    Set<Location> locations = children.stream()
                            .map(c -> c.cap.getLocation())
                            .collect(Collectors.toSet());
                    return prefetch(toRemove)
                            .thenCompose(x -> run(t -> {
                                for (String name : toRemove) {
                                    NamedRelativeCapability existing = t.get(name);
                                    if (existing != null && locations.contains(existing.cap.toAbsolute(cap).getLocation()))
                                        t.remove(name);
                                }
                                return true;
                            }));
                })
                .thenCompose(p -> commit(p.right, base, committer, us, signer, random, hasher));
    }

    /** Point each child at its new capability, keeping its link's name. A child is found by its link's name, or by its
     *  location if the link's name differs from the child's own. */
    public CompletableFuture<Snapshot> update(Snapshot base,
                                              Committer committer,
                                              Collection<Pair<AbsoluteCapability, NamedAbsoluteCapability>> changes,
                                              WritableAbsoluteCapability us,
                                              SigningPrivateKeyAndPublicHash signer,
                                              SafeRandom random,
                                              Hasher hasher) {
        List<String> names = changes.stream().map(c -> c.right.name.name).collect(Collectors.toList());
        return prefetch(names)
                .thenCompose(x -> run(t -> changes.stream()
                        .filter(c -> {
                            NamedRelativeCapability existing = t.get(c.right.name.name);
                            return existing == null || ! isAt(existing, c.left);
                        }).map(c -> c.left.getLocation())
                        .collect(Collectors.toSet())))
                .thenCompose(p -> p.left.isEmpty() ?
                        Futures.of(Collections.<Location, String>emptyMap()) :
                        getAll().thenApply(all -> {
                            Map<Location, String> byLocation = new HashMap<>();
                            for (NamedRelativeCapability e : all) {
                                Location l = e.cap.toAbsolute(cap).getLocation();
                                if (p.left.contains(l))
                                    byLocation.put(l, e.name.name);
                            }
                            return byLocation;
                        }))
                .thenCompose(renamed -> {
                    List<String> actual = changes.stream()
                            .map(c -> renamed.getOrDefault(c.left.getLocation(), c.right.name.name))
                            .collect(Collectors.toList());
                    return prefetch(actual)
                            .thenCompose(x -> run(t -> {
                                for (Pair<AbsoluteCapability, NamedAbsoluteCapability> change : changes) {
                                    String name = renamed.getOrDefault(change.left.getLocation(), change.right.name.name);
                                    NamedRelativeCapability existing = t.get(name);
                                    if (existing == null || ! isAt(existing, change.left))
                                        throw new IllegalStateException("Child link not present!");
                                    NamedAbsoluteCapability n = change.right;
                                    t.put(name, relative(us, new NamedAbsoluteCapability(existing.name, n.cap, n.isDir, n.mimetype, n.created)));
                                }
                                return true;
                            }));
                })
                .thenCompose(p -> commit(p.right, base, committer, us, signer, random, hasher));
    }

    public CompletableFuture<Snapshot> rename(Snapshot base,
                                              Committer committer,
                                              String oldName,
                                              AbsoluteCapability oldCap,
                                              NamedAbsoluteCapability renamed,
                                              WritableAbsoluteCapability us,
                                              SigningPrivateKeyAndPublicHash signer,
                                              SafeRandom random,
                                               Hasher hasher) {
        String newName = renamed.name.name;
        checkEncodable(newName);
        return prefetch(Arrays.asList(oldName, newName))
                .thenCompose(x -> run(t -> oldName.equals(newName) ? null : t.get(newName)))
                .thenCompose(p -> p.left == null ?
                        Futures.of(true) :
                        // a link to a child that no longer exists doesn't hold its name, as a chunk rewrite drops it
                        base.withWriter(cap.owner, p.left.cap.toAbsolute(cap).writer, network)
                                .thenCompose(v -> network.getMetadata(v.get(p.left.cap.toAbsolute(cap).writer), p.left.cap.toAbsolute(cap)))
                                .thenApply(c -> {
                            if (c.isPresent())
                                throw new IllegalStateException("Name conflict in target directory " + newName);
                            return true;
                        }))
                .thenCompose(x -> run(t -> {
                    NamedRelativeCapability existing = t.get(oldName);
                    if (existing == null || ! isAt(existing, oldCap))
                        throw new IllegalStateException("Child link not present!");
                    t.remove(oldName);
                    t.put(newName, relative(us, renamed));
                    return true;
                }))
                .thenCompose(p -> commit(p.right, base, committer, us, signer, random, hasher));
    }

    CryptreeNode rootNode() {
        return root;
    }

    byte[] secret() {
        return secret;
    }

    /** The number of node ids in use or free: a listing reads this many nodes. */
    public int allocated() {
        return allocated;
    }

    /** The map key of each node id below upTo */
    static CompletableFuture<Map<ByteArrayWrapper, Integer>> nodeKeys(AbsoluteCapability cap, byte[] secret, int upTo, Hasher hasher) {
        return Futures.combineAllInOrder(IntStream.range(1, upTo)
                        .mapToObj(id -> locationOf(secret, id, false, hasher)
                                .thenApply(loc -> new Pair<>(new ByteArrayWrapper(loc.left), id)))
                        .collect(Collectors.toList()))
                .thenApply(keys -> {
                    Map<ByteArrayWrapper, Integer> res = new HashMap<>();
                    res.put(new ByteArrayWrapper(cap.getMapKey()), ROOT);
                    for (Pair<ByteArrayWrapper, Integer> k : keys)
                        res.put(k.left, k.right);
                    return res;
                });
    }

    /** The children in those of the given nodes this version has. */
    CompletableFuture<Map<String, NamedRelativeCapability>> entriesIn(Collection<Integer> ids) {
        return fetch(ids, false).thenApply(x -> {
            Map<String, NamedRelativeCapability> res = new HashMap<>();
            for (int id : ids) {
                BPlusTree.Node n = nodes.get(id);
                if (n == null || ! n.isLeaf())
                    continue;
                BPlusTree.LeafNode leaf = (BPlusTree.LeafNode) n;
                for (int i = 0; i < leaf.keyCount; i++)
                    res.put(leaf.keys[i], (NamedRelativeCapability) leaf.values[i]);
            }
            return res;
        });
    }

    /** Set each name to its link, or remove it if it has none. */
    CompletableFuture<Snapshot> apply(Snapshot base,
                                      Committer committer,
                                      Map<String, Optional<NamedRelativeCapability>> changes,
                                      WritableAbsoluteCapability us,
                                      SigningPrivateKeyAndPublicHash signer,
                                      SafeRandom random,
                                      Hasher hasher) {
        return prefetch(changes.keySet())
                .thenCompose(x -> run(t -> {
                    for (Map.Entry<String, Optional<NamedRelativeCapability>> e : changes.entrySet()) {
                        if (e.getValue().isPresent())
                            t.put(e.getKey(), e.getValue().get());
                        else
                            t.remove(e.getKey());
                    }
                    return true;
                }))
                .thenCompose(p -> commit(p.right, base, committer, us, signer, random, hasher));
    }

    private static NamedRelativeCapability relative(WritableAbsoluteCapability us, NamedAbsoluteCapability child) {
        return new NamedRelativeCapability(child.name, us.relativise(child.cap), child.isDir, child.mimetype, child.created);
    }
}
