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
        public final int prev, next;
        public final List<String> keys;
        public final List<Integer> children;
        // only in the root
        public final Optional<Integer> allocated;
        public final List<Integer> free;

        public NodeData(boolean isLeaf,
                        List<NamedRelativeCapability> entries,
                        int prev,
                        int next,
                        List<String> keys,
                        List<Integer> children,
                        Optional<Integer> allocated,
                        List<Integer> free) {
            this.isLeaf = isLeaf;
            this.entries = entries;
            this.prev = prev;
            this.next = next;
            this.keys = keys;
            this.children = children;
            this.allocated = allocated;
            this.free = free;
        }

        public static NodeData emptyLeaf(Optional<Integer> allocated) {
            return new NodeData(true, Collections.emptyList(), -1, -1, Collections.emptyList(),
                    Collections.emptyList(), allocated, Collections.emptyList());
        }

        /** This node with each entry replaced by the one of the same name in replacements. */
        public NodeData withEntries(Collection<NamedRelativeCapability> replacements) {
            Map<String, NamedRelativeCapability> byName = new HashMap<>();
            for (NamedRelativeCapability r : replacements)
                byName.put(r.name.name, r);
            List<NamedRelativeCapability> updated = entries.stream()
                    .map(e -> Optional.ofNullable(byName.get(e.name.name))
                            .orElseThrow(() -> new IllegalStateException("No replacement for " + e.name.name)))
                    .collect(Collectors.toList());
            return new NodeData(isLeaf, updated, prev, next, keys, children, allocated, free);
        }

        public BPlusTree.Node toNode(int id) {
            if (isLeaf) {
                BPlusTree.LeafNode n = new BPlusTree.LeafNode(Math.max(leafCapacity(), entries.size()));
                for (int i = 0; i < entries.size(); i++) {
                    n.keys[i] = entries.get(i).name.name;
                    n.values[i] = entries.get(i);
                }
                n.keyCount = entries.size();
                n.prev = prev;
                n.next = next;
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

        public static NodeData fromNode(BPlusTree.Node n, Optional<Integer> allocated, List<Integer> free) {
            if (n.isLeaf()) {
                BPlusTree.LeafNode leaf = (BPlusTree.LeafNode) n;
                List<NamedRelativeCapability> entries = new ArrayList<>(leaf.keyCount);
                for (int i = 0; i < leaf.keyCount; i++)
                    entries.add((NamedRelativeCapability) leaf.values[i]);
                return new NodeData(true, entries, leaf.prev, leaf.next, Collections.emptyList(),
                        Collections.emptyList(), allocated, free);
            }
            BPlusTree.InternalNode in = (BPlusTree.InternalNode) n;
            List<String> keys = new ArrayList<>(in.keyCount);
            List<Integer> children = new ArrayList<>(in.keyCount);
            for (int i = 0; i < in.keyCount; i++) {
                keys.add(in.keys[i]);
                children.add(in.children[i]);
            }
            return new NodeData(false, Collections.emptyList(), -1, -1, keys, children, allocated, free);
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("l", new CborObject.CborBoolean(isLeaf));
            if (isLeaf) {
                state.put("c", new CborObject.CborList(entries));
                state.put("p", new CborObject.CborLong(prev));
                state.put("n", new CborObject.CborLong(next));
            } else {
                state.put("k", new CborObject.CborList(keys.stream()
                        .map(CborObject.CborString::new)
                        .collect(Collectors.toList())));
                state.put("i", new CborObject.CborList(children.stream()
                        .map(i -> new CborObject.CborLong(i))
                        .collect(Collectors.toList())));
            }
            allocated.ifPresent(a -> state.put("a", new CborObject.CborLong(a)));
            if (! free.isEmpty())
                state.put("f", new CborObject.CborList(free.stream()
                        .map(i -> new CborObject.CborLong(i))
                        .collect(Collectors.toList())));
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
            if (isLeaf)
                return new NodeData(true, m.getList("c", NamedRelativeCapability::fromCbor),
                        (int) m.getLong("p"), (int) m.getLong("n"), Collections.emptyList(), Collections.emptyList(),
                        allocated, free);
            return new NodeData(false, Collections.emptyList(), -1, -1,
                    m.getList("k", c -> ((CborObject.CborString) c).value),
                    m.getList("i", c -> (int) ((CborObject.CborLong) c).value),
                    allocated, free);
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
    private final Map<Integer, Pair<byte[], Optional<Bat>>> locations = new HashMap<>();
    private final int allocated;
    private final List<Integer> free;

    private DirTree(CryptreeNode root, AbsoluteCapability cap, byte[] secret, NodeData rootData, Snapshot version, NetworkAccess network) {
        this.root = root;
        this.cap = cap;
        this.secret = secret;
        this.version = version;
        this.network = network;
        this.allocated = rootData.allocated.orElseThrow(() -> new IllegalStateException("Directory tree root has no size"));
        this.free = rootData.free;
        raw.put(ROOT, root);
        nodes.put(ROOT, rootData.toNode(ROOT));
    }

    public static CompletableFuture<DirTree> load(CryptreeNode root, AbsoluteCapability cap, Snapshot version, NetworkAccess network) {
        byte[] secret = root.getBaseBlock(cap.rBaseKey).treeSecret
                .orElseThrow(() -> new IllegalStateException("Not a directory tree"));
        return root.getLinkedData(cap.owner, cap.rBaseKey, CryptreeNode.ChildrenLinks::fromCbor, network.hasher, network, x -> {})
                .thenApply(links -> new DirTree(root, cap, secret, links.tree
                        .orElseThrow(() -> new IllegalStateException("Directory tree root has no tree node")), version, network));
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

    /** The tree of a directory about to be modified, rewriting it as a tree first if it is in chunks. */
    static CompletableFuture<Pair<Snapshot, DirTree>> forWrite(CryptreeNode dir,
                                                               Snapshot base,
                                                               Committer committer,
                                                               WritableAbsoluteCapability us,
                                                               SigningPrivateKeyAndPublicHash signer,
                                                               NetworkAccess network,
                                                               SafeRandom random,
                                                               Hasher hasher) {
        if (dir.isDirTree(us.rBaseKey))
            return load(dir, us, base, network).thenApply(t -> new Pair<>(base, t));
        return convert(dir, base, committer, us, signer, network, random, hasher)
                .thenCompose(s -> network.getMetadata(s.get(us.writer), us)
                        .thenCompose(root -> load(root.orElseThrow(() -> new IllegalStateException("Converted directory not found")),
                                us, s, network))
                        .thenApply(t -> new Pair<>(s, t)));
    }

    private static CompletableFuture<Snapshot> convert(CryptreeNode dir,
                                                       Snapshot base,
                                                       Committer committer,
                                                       WritableAbsoluteCapability us,
                                                       SigningPrivateKeyAndPublicHash signer,
                                                       NetworkAccess network,
                                                       SafeRandom random,
                                                       Hasher hasher) {
        List<NamedAbsoluteCapability> children = new ArrayList<>();
        List<Pair<byte[], Optional<Bat>>> oldChunks = new ArrayList<>();
        byte[] secret = random.randomBytes(SECRET_BYTES);
        return walkChunks(dir, us, base, network, children, oldChunks)
                .thenCompose(x -> locationOf(secret, 1, us.bat.isPresent(), hasher))
                .thenCompose(next -> {
                    CryptreeNode root = dir.withTreeRoot(us.rBaseKey, secret,
                            RelativeCapability.buildSubsequentChunk(next.left, next.right, us.rBaseKey));
                    DirTree t = new DirTree(root, us, secret, NodeData.emptyLeaf(Optional.of(1)), base, network);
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
                        return t.commit(p.right, base, committer, us, signer, random, hasher);
                    });
                })
                // only after the tree is committed, so a failure part way never loses a child
                .thenCompose(s -> IpfsTransaction.call(us.owner,
                        tid -> network.deleteAllChunksIfPresent(s, committer, us.owner, signer, oldChunks, tid),
                        network.dhtClient));
    }

    private static CompletableFuture<Boolean> walkChunks(CryptreeNode chunk,
                                                         AbsoluteCapability cap,
                                                         Snapshot version,
                                                         NetworkAccess network,
                                                         List<NamedAbsoluteCapability> children,
                                                         List<Pair<byte[], Optional<Bat>>> chunks) {
        return chunk.getDirectChildrenCapabilities(cap, version, network)
                .thenCompose(direct -> {
                    children.addAll(direct);
                    return chunk.getNextChunk(version, cap, network, Optional.empty(), network.hasher);
                }).thenCompose(next -> {
                    if (next.isEmpty())
                        return Futures.of(true);
                    AbsoluteCapability nextCap = next.get().capability;
                    chunks.add(new Pair<>(nextCap.getMapKey(), nextCap.bat));
                    return walkChunks(next.get().fileAccess, nextCap, version, network, children, chunks);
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
                                if (found.left.size() != missing.size())
                                    throw new IllegalStateException("Missing directory tree nodes, found " +
                                            found.left.size() + " of " + missing.size());
                                return Futures.combineAll(found.left.stream()
                                        .map(rc -> rc.fileAccess.getLinkedData(cap.owner, cap.rBaseKey,
                                                        CryptreeNode.ChildrenLinks::fromCbor, network.hasher, network, x -> {})
                                                .thenApply(links -> {
                                                    int id = idByMapKey.get(new ByteArrayWrapper(rc.capability.getMapKey()));
                                                    synchronized (nodes) {
                                                        raw.put(id, rc.fileAccess);
                                                        nodes.put(id, links.tree
                                                                .orElseThrow(() -> new IllegalStateException("Directory tree node " + id + " has no tree node"))
                                                                .toNode(id));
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

    private <T> CompletableFuture<Pair<T, Overlay>> run(Function<BPlusTree<NamedRelativeCapability>, T> op) {
        Overlay o = new Overlay();
        T res;
        try {
            res = op.apply(new BPlusTree<>(o, leafCapacity(), internalCapacity(), ROOT, 0));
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
        if (o.metaChanged) {
            o.read(ROOT);
            o.dirty.add(ROOT);
        }
        return Futures.reduceAll(new ArrayList<>(o.dirty), base,
                (s, id) -> commitNode(s, committer, id, o, us, signer, random, hasher),
                (a, b) -> b);
    }

    private CompletableFuture<Snapshot> commitNode(Snapshot s,
                                                   Committer committer,
                                                   int id,
                                                   Overlay o,
                                                   WritableAbsoluteCapability us,
                                                   SigningPrivateKeyAndPublicHash signer,
                                                   SafeRandom random,
                                               Hasher hasher) {
        Optional<Integer> allocated = id == ROOT ? Optional.of(o.allocated) : Optional.empty();
        List<Integer> free = id == ROOT ? o.free : Collections.emptyList();
        NodeData data = o.freed.contains(id) ?
                NodeData.emptyLeaf(allocated) :
                NodeData.fromNode(o.working.get(id), allocated, free);
        CryptreeNode.ChildrenLinks links = new CryptreeNode.ChildrenLinks(data);
        CryptreeNode existing = raw.get(id);
        if (existing != null)
            return location(id).thenCompose(loc -> IpfsTransaction.call(us.owner,
                    tid -> existing.withChildren(us.rBaseKey, links, random, hasher)
                            .thenCompose(d -> d.commit(s, committer, us.withMapKey(loc.left, loc.right), signer, network, tid)),
                    network.dhtClient));
        SymmetricKey parentKey = root.getParentKey(us.rBaseKey);
        Optional<RelativeCapability> parentCap = root.getParentBlock(parentKey).parentLink;
        boolean neverStored = id >= this.allocated;
        return location(id).thenCompose(loc -> location(id + 1).thenCompose(next -> CryptreeNode.createDir(MaybeMultihash.empty(),
                        us.rBaseKey, us.wBaseKey.get(), Optional.empty(), FileProperties.EMPTY, parentCap, parentKey,
                        RelativeCapability.buildSubsequentChunk(next.left, next.right, us.rBaseKey), links, loc.right,
                        root.mirrorBatId(), random, hasher)
                .thenCompose(d -> IpfsTransaction.call(us.owner, tid -> {
                    WritableAbsoluteCapability nodeCap = us.withMapKey(loc.left, loc.right);
                    return d.commitChildrenLinks(nodeCap, signer, network, tid)
                            .thenCompose(x -> neverStored ?
                                    network.uploadChunk(s, committer, d.dir, us.owner, loc.left, signer, tid) :
                                    network.uploadChunkOverwriting(s, committer, d.dir, us.owner, loc.left, signer, tid));
                }, network.dhtClient))));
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

    public CompletableFuture<Snapshot> add(Snapshot base,
                                           Committer committer,
                                           List<NamedRelativeCapability> children,
                                           WritableAbsoluteCapability us,
                                           SigningPrivateKeyAndPublicHash signer,
                                           SafeRandom random,
                                               Hasher hasher) {
        List<String> names = children.stream().map(c -> c.name.name).collect(Collectors.toList());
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

    /** Remove the children that are still at the given locations under the given names. */
    public CompletableFuture<Snapshot> remove(Snapshot base,
                                              Committer committer,
                                              List<NamedAbsoluteCapability> children,
                                              WritableAbsoluteCapability us,
                                              SigningPrivateKeyAndPublicHash signer,
                                              SafeRandom random,
                                               Hasher hasher) {
        List<String> names = children.stream().map(c -> c.name.name).collect(Collectors.toList());
        return prefetch(names)
                .thenCompose(x -> run(t -> {
                    for (NamedAbsoluteCapability child : children) {
                        NamedRelativeCapability existing = t.get(child.name.name);
                        if (existing != null && isAt(existing, child.cap))
                            t.remove(child.name.name);
                    }
                    return true;
                }))
                .thenCompose(p -> commit(p.right, base, committer, us, signer, random, hasher));
    }

    /** Point each child at its new capability, keeping its name. */
    public CompletableFuture<Snapshot> update(Snapshot base,
                                              Committer committer,
                                              Collection<Pair<AbsoluteCapability, NamedAbsoluteCapability>> changes,
                                              WritableAbsoluteCapability us,
                                              SigningPrivateKeyAndPublicHash signer,
                                              SafeRandom random,
                                               Hasher hasher) {
        List<String> names = changes.stream().map(c -> c.right.name.name).collect(Collectors.toList());
        return prefetch(names)
                .thenCompose(x -> run(t -> {
                    for (Pair<AbsoluteCapability, NamedAbsoluteCapability> change : changes) {
                        String name = change.right.name.name;
                        NamedRelativeCapability existing = t.get(name);
                        if (existing == null || ! isAt(existing, change.left))
                            throw new IllegalStateException("Child link not present!");
                        t.put(name, relative(us, change.right));
                    }
                    return true;
                }))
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
        return prefetch(Arrays.asList(oldName, newName))
                .thenCompose(x -> run(t -> {
                    NamedRelativeCapability existing = t.get(oldName);
                    if (existing == null || ! isAt(existing, oldCap))
                        throw new IllegalStateException("Child link not present!");
                    if (! oldName.equals(newName) && t.get(newName) != null)
                        throw new IllegalStateException("Name conflict in target directory " + newName);
                    t.remove(oldName);
                    t.put(newName, relative(us, renamed));
                    return true;
                }))
                .thenCompose(p -> commit(p.right, base, committer, us, signer, random, hasher));
    }

    private static NamedRelativeCapability relative(WritableAbsoluteCapability us, NamedAbsoluteCapability child) {
        return new NamedRelativeCapability(child.name, us.relativise(child.cap), child.isDir, child.mimetype, child.created);
    }
}
