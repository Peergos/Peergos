package peergos.shared.user.fs.cryptree;

import peergos.shared.*;
import peergos.shared.gtree.GTree;
import peergos.shared.gtree.GTree.MalformedTree;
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

/** The children of a directory as a G-tree sorted by name, so finding, adding or removing one reads a path from the
 *  root, rather than every chunk. Each name's level comes from a hash of it keyed with the tree secret, so the tree's
 *  shape depends only on its names, and nothing ever needs rebalancing or compacting.
 *
 *  Node 0 is the directory's first chunk, and always the root. Node i is stored at a map key and BAT derived from the
 *  tree secret, in the root's own data, and i. Each node's next chunk is node i + 1, and a node's entries are
 *  its chunk's children, so code that walks a directory's chunks sees every child. A freed node is left as an empty
 *  node, to keep that chain whole, and reused by the next allocation.
 *
 *  The tree is synchronous, so each operation runs against the nodes loaded so far, and on reaching one that isn't,
 *  loads it and runs again.
 *
 *  A later format must leave the secret out of its root, which this version then reads as chunks and loses nothing,
 *  or raise its nodes' cryptree version, which this version refuses to read or change.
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

    /** The base of new trees: about the mean number of names in a node. Each tree keeps the base it was made with, in
     *  its root, so this can change without touching existing trees. */
    public static final int DEFAULT_BASE = 256;
    private static int BASE = DEFAULT_BASE;

    public static synchronized void setBase(int base) {
        if (Integer.bitCount(base) != 1 || base < 2)
            throw new IllegalArgumentException("A directory tree's base must be a power of 2");
        BASE = base;
    }

    // tests with few links per chunk get small trees too
    private static synchronized int defaultBase() {
        return Integer.highestOneBit(Math.max(2, Math.min(BASE, CryptreeNode.getMaxChildLinksPerBlob())));
    }

    public static final class NodeData implements Cborable {
        public final int level;
        public final List<NamedRelativeCapability> entries;
        // one more than entries, NONE for an empty subtree
        public final List<Integer> children;
        // only in the root
        public final Optional<Integer> allocated;
        public final List<Integer> free;
        public final Optional<Integer> base;
        // hashed with a name to give its level, which a rotation keeps, as the tree's shape depends on it
        public final Optional<byte[]> levelKey;
        // only in the root: locates the other nodes. Here rather than in the base block, so a tree's first chunk
        // can't be told from any other directory's by its size
        public final Optional<byte[]> secret;
        // the chunk a conversion left at the old chain's end, which a delete of the directory removes
        public final Optional<Pair<byte[], Optional<Bat>>> blocker;
        // fields a later version added, kept when this one rewrites the node
        public final SortedMap<String, Cborable> unknown;

        public NodeData(int level,
                        List<NamedRelativeCapability> entries,
                        List<Integer> children,
                        Optional<Integer> allocated,
                        List<Integer> free,
                        Optional<Integer> base,
                        Optional<byte[]> levelKey,
                        Optional<byte[]> secret,
                        Optional<Pair<byte[], Optional<Bat>>> blocker) {
            this(level, entries, children, allocated, free, base, levelKey, secret, blocker, new TreeMap<>());
        }

        public NodeData(int level,
                        List<NamedRelativeCapability> entries,
                        List<Integer> children,
                        Optional<Integer> allocated,
                        List<Integer> free,
                        Optional<Integer> base,
                        Optional<byte[]> levelKey,
                        Optional<byte[]> secret,
                        Optional<Pair<byte[], Optional<Bat>>> blocker,
                        SortedMap<String, Cborable> unknown) {
            if (children.size() != entries.size() + 1)
                throw new IllegalStateException("A directory tree node needs one more child than entries");
            this.level = level;
            this.entries = entries;
            this.children = children;
            this.allocated = allocated;
            this.free = free;
            this.base = base;
            this.levelKey = levelKey;
            this.secret = secret;
            this.blocker = blocker;
            this.unknown = unknown;
        }

        public static NodeData empty() {
            return new NodeData(0, Collections.emptyList(), Collections.singletonList(GTree.NONE), Optional.empty(),
                    Collections.emptyList(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
        }

        public static NodeData emptyRoot(int base, byte[] secret, byte[] levelKey, Optional<Pair<byte[], Optional<Bat>>> blocker) {
            return new NodeData(0, Collections.emptyList(), Collections.singletonList(GTree.NONE), Optional.of(1),
                    Collections.emptyList(), Optional.of(base), Optional.of(levelKey), Optional.of(secret), blocker);
        }

        public boolean isRoot() {
            return secret.isPresent();
        }

        public NodeData withEntryList(List<NamedRelativeCapability> newEntries) {
            if (newEntries.size() != entries.size())
                throw new IllegalStateException("A directory tree node's entries can only be replaced one for one");
            return new NodeData(level, newEntries, children, allocated, free, base, levelKey, secret, blocker, unknown);
        }

        public NodeData withSecret(byte[] newSecret) {
            return new NodeData(level, entries, children, allocated, free, base, levelKey, Optional.of(newSecret), blocker, unknown);
        }

        /** This node with each entry pointed at the new link for its old location, keeping the entry's own name, which
         *  orders it. An entry with none, a link to a child that no longer exists, is kept, as removing it would change
         *  other nodes. */
        public NodeData withEntries(Map<ByteArrayWrapper, NamedRelativeCapability> byOldLocation, AbsoluteCapability us, WritableAbsoluteCapability newUs) {
            List<NamedRelativeCapability> updated = entries.stream()
                    .map(e -> Optional.ofNullable(byOldLocation.get(new ByteArrayWrapper(e.cap.getMapKey())))
                            .map(r -> new NamedRelativeCapability(e.name, r.cap, r.isDir, r.mimetype, r.created))
                            // one whose full key we couldn't open stays as it was
                            .orElseGet(() -> e.cap.hasWrappedFullKey() ? e : relative(newUs, e.toAbsolute(us))))
                    .collect(Collectors.toList());
            return new NodeData(level, updated, children, allocated, free, base, levelKey, secret, Optional.empty(), unknown);
        }

        public GTree.Node<NamedRelativeCapability> toNode(int id) {
            GTree.Node<NamedRelativeCapability> n = new GTree.Node<>(level,
                    entries.stream().map(e -> e.name.name).collect(Collectors.toCollection(ArrayList::new)),
                    new ArrayList<>(entries), new ArrayList<>(children));
            n.id = id;
            return n;
        }

        public static NodeData fromNode(GTree.Node<NamedRelativeCapability> n,
                                        Optional<Integer> allocated,
                                        List<Integer> free,
                                        Optional<Integer> base,
                                        Optional<byte[]> levelKey,
                                        Optional<byte[]> secret,
                                        Optional<Pair<byte[], Optional<Bat>>> blocker,
                                        SortedMap<String, Cborable> unknown) {
            return new NodeData(n.level, new ArrayList<>(n.values), new ArrayList<>(n.children), allocated, free, base,
                    levelKey, secret, blocker, unknown);
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>(unknown);
            state.put("v", new CborObject.CborLong(level));
            state.put("c", new CborObject.CborList(entries));
            state.put("i", new CborObject.CborList(children.stream()
                    .map(i -> new CborObject.CborLong(i))
                    .collect(Collectors.toList())));
            allocated.ifPresent(a -> state.put("a", new CborObject.CborLong(a)));
            base.ifPresent(b -> state.put("B", new CborObject.CborLong(b)));
            levelKey.ifPresent(k -> state.put("k", new CborObject.CborByteArray(k)));
            secret.ifPresent(t -> state.put("s", new CborObject.CborByteArray(t)));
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

        // "e" is the sealing key of a restricted format directory, which ChildrenLinks keeps
        private static final Set<String> KNOWN = Set.of("v", "c", "i", "a", "B", "k", "s", "f", "b", "bb", "e");

        public static NodeData fromCbor(Cborable cbor) {
            if (! (cbor instanceof CborObject.CborMap))
                throw new IllegalStateException("Incorrect cbor for DirTree.NodeData: " + cbor);
            CborObject.CborMap m = (CborObject.CborMap) cbor;
            Optional<Integer> allocated = m.getOptionalLong("a").map(Long::intValue);
            List<Integer> free = m.containsKey("f") ?
                    m.getList("f", c -> (int) ((CborObject.CborLong) c).value) :
                    Collections.emptyList();
            Optional<Integer> base = m.getOptionalLong("B").map(Long::intValue);
            Optional<byte[]> levelKey = m.getOptionalByteArray("k");
            Optional<byte[]> secret = m.getOptionalByteArray("s");
            Optional<Pair<byte[], Optional<Bat>>> blocker = m.containsKey("b") ?
                    Optional.of(new Pair<>(m.getByteArray("b"), m.containsKey("bb") ? Optional.of(m.get("bb", Bat::fromCbor)) : Optional.empty())) :
                    Optional.empty();
            SortedMap<String, Cborable> unknown = new TreeMap<>();
            for (String key : m.keySet())
                if (! KNOWN.contains(key))
                    unknown.put(key, m.get(key));
            return new NodeData((int) m.getLong("v"), m.getList("c", NamedRelativeCapability::fromCbor),
                    m.getList("i", c -> (int) ((CborObject.CborLong) c).value), allocated, free, base, levelKey, secret, blocker, unknown);
        }
    }

    private static boolean isMalformed(Throwable t) {
        return Exceptions.getRootCause(t) instanceof MalformedTree;
    }

    // far more than a tree of any size has, as levels come from a hash
    private static final int MAX_LEVEL = 64;
    private static final int MAX_NODES = 1 << 24;
    private static final int COUNT_BATCH = 4;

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
    private final Map<Integer, GTree.Node<NamedRelativeCapability>> nodes = new HashMap<>();
    private final Map<Integer, SortedMap<String, Cborable>> unknownFields = new HashMap<>();
    // the loaded nodes that point to each node, to check each edge whichever end is loaded last
    private final Map<Integer, List<Integer>> parentsOf = new HashMap<>();
    // a loaded node or edge breaks the tree's rules, so its structure can't be followed
    private volatile boolean malformed = false;
    // the root's node count, free ids, base and level key can be trusted, which a write needs
    private final boolean metaSound;
    private final Map<Integer, Pair<byte[], Optional<Bat>>> locations = new ConcurrentHashMap<>();
    // leave out nodes that are stored but can't be read, rather than failing
    private boolean onlyReadable = false;
    private final int allocated;
    private final List<Integer> free;
    private final int base;
    private final byte[] levelKey;
    private final boolean empty;
    private final Optional<Pair<byte[], Optional<Bat>>> blocker;

    private DirTree(CryptreeNode root, AbsoluteCapability cap, NodeData rootData, Snapshot version, NetworkAccess network) {
        this.root = root;
        this.cap = cap;
        this.secret = rootData.secret.orElseThrow(() -> new IllegalStateException("Not a directory tree"));
        this.version = version;
        this.network = network;
        this.allocated = rootData.allocated.orElse(0);
        this.free = rootData.free;
        this.base = rootData.base.orElse(0);
        this.levelKey = rootData.levelKey.orElse(new byte[0]);
        this.empty = rootData.entries.isEmpty();
        this.blocker = rootData.blocker;
        this.metaSound = allocated >= 1 && allocated <= MAX_NODES
                && base >= 2 && Integer.bitCount(base) == 1
                && levelKey.length > 0
                && new HashSet<>(free).size() == free.size()
                && free.stream().allMatch(id -> id >= 1 && id < allocated)
                && (! empty || rootData.children.equals(List.of(GTree.NONE)));
        raw.put(ROOT, root);
        GTree.Node<NamedRelativeCapability> rootNode = rootData.toNode(ROOT);
        nodes.put(ROOT, rootNode);
        unknownFields.put(ROOT, rootData.unknown);
        loaded(ROOT, rootNode);
    }

    /** Check a node just loaded, and each edge between it and the nodes loaded before it. */
    private void loaded(int id, GTree.Node<NamedRelativeCapability> n) {
        boolean ok = n.level >= 0 && n.level <= MAX_LEVEL;
        for (int i = 1; i < n.keys.size(); i++)
            ok &= n.keys.get(i - 1).compareTo(n.keys.get(i)) < 0;
        for (int c : n.children) {
            if (c == GTree.NONE)
                continue;
            ok &= c >= 1 && c != id;
            parentsOf.computeIfAbsent(c, k -> new ArrayList<>()).add(id);
            GTree.Node<NamedRelativeCapability> child = nodes.get(c);
            if (child != null)
                ok &= child.level < n.level;
        }
        for (int p : parentsOf.getOrDefault(id, Collections.emptyList()))
            ok &= nodes.get(p) == null || n.level < nodes.get(p).level;
        if (! ok)
            malformed = true;
    }

    private void checkSound() {
        if (malformed)
            throw new MalformedTree("Malformed directory tree");
    }

    /** The chunk a conversion left at the end of the directory's old chain, if any. */
    public static CompletableFuture<Optional<Pair<byte[], Optional<Bat>>>> blocker(CryptreeNode root, AbsoluteCapability cap, NetworkAccess network) {
        return nodeData(root, cap, network).thenApply(d -> d.blocker);
    }

    public static CompletableFuture<DirTree> load(CryptreeNode root, AbsoluteCapability cap, Snapshot version, NetworkAccess network) {
        return nodeData(root, cap, network)
                .thenApply(data -> new DirTree(root, cap, data, version, network));
    }

    // a node's children are a block of their own, fetched again on every read without this
    private static final Map<Pair<Multihash, ByteArrayWrapper>, CryptreeNode.ChildrenLinks> decoded = new LRUCache<>(32);

    public static void clearNodeCache() {
        synchronized (decoded) {
            decoded.clear();
        }
    }

    /** The decoded children of a directory chunk, which say whether it is a tree. */
    static CompletableFuture<CryptreeNode.ChildrenLinks> links(CryptreeNode node, AbsoluteCapability cap, NetworkAccess network) {
        Optional<Pair<Multihash, ByteArrayWrapper>> key = node.committedHash().toOptional()
                .map(h -> new Pair<>(h, new ByteArrayWrapper(cap.rBaseKey.serialize())));
        if (key.isPresent()) {
            synchronized (decoded) {
                CryptreeNode.ChildrenLinks cached = decoded.get(key.get());
                if (cached != null)
                    return Futures.of(cached);
            }
        }
        return node.getLinkedData(cap.owner, node.restrictedKey(cap.rBaseKey), DirTree::parse, network.hasher, network, x -> {})
                .thenApply(links -> {
                    key.ifPresent(k -> {
                        synchronized (decoded) {
                            decoded.put(k, links);
                        }
                    });
                    return links;
                });
    }

    private static CryptreeNode.ChildrenLinks parse(CborObject cbor) {
        try {
            return CryptreeNode.ChildrenLinks.fromCbor(cbor);
        } catch (RuntimeException e) {
            throw new MalformedTree("Unreadable list of children: " + e.getMessage());
        }
    }

    private static CompletableFuture<NodeData> nodeData(CryptreeNode node, AbsoluteCapability cap, NetworkAccess network) {
        return links(node, cap, network)
                .thenApply(links -> links.tree.orElseThrow(() -> new MalformedTree("Not a directory tree node")));
    }

    static CompletableFuture<Boolean> isTreeRoot(CryptreeNode node, AbsoluteCapability cap, NetworkAccess network) {
        if (! node.isDirectory())
            return Futures.of(false);
        return links(node, cap, network).thenApply(l -> l.tree.map(NodeData::isRoot).orElse(false));
    }

    public static CompletableFuture<CryptreeNode.DirAndChildren> createEmptyRoot(SymmetricKey rBaseKey,
                                                                                SymmetricKey wBaseKey,
                                                                                Optional<SigningPrivateKeyAndPublicHash> signingPair,
                                                                                FileProperties props,
                                                                                Optional<RelativeCapability> parentCap,
                                                                                SymmetricKey parentKey,
                                                                                Optional<Bat> inlineBat,
                                                                                Optional<BatId> mirrorBat,
                                                                                boolean prePathlessLinks,
                                                                                SafeRandom random,
                                                                                Hasher hasher) {
        byte[] secret = random.randomBytes(SECRET_BYTES);
        return locationOf(secret, 1, inlineBat.isPresent(), hasher)
                .thenCompose(next -> CryptreeNode.createDir(MaybeMultihash.empty(), rBaseKey, wBaseKey, signingPair, props,
                        parentCap, Optional.empty(), parentKey, RelativeCapability.buildSubsequentChunk(next.left, next.right, rBaseKey),
                        new CryptreeNode.ChildrenLinks(NodeData.emptyRoot(defaultBase(), secret, random.randomBytes(SECRET_BYTES), Optional.empty())),
                        inlineBat, mirrorBat, prePathlessLinks, random, hasher));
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
        return current(us, base, network).thenCompose(dir -> isTreeRoot(dir, us, network).thenCompose(isTree -> {
            if (isTree)
                return load(dir, us, base, network).thenApply(t -> Optional.of(new Pair<>(base, t)));
            return convert(dir, base, committer, us, signer, network, random, hasher)
                    .thenCompose(converted -> converted.isEmpty() ?
                            Futures.of(Optional.empty()) :
                            current(us, converted.get(), network)
                                    .thenCompose(root -> load(root, us, converted.get(), network))
                                    .thenApply(t -> Optional.of(new Pair<>(converted.get(), t))));
        }));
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
        // as each chunk's links are, so full keys we can't open are kept as they are
        List<NamedRelativeCapability> children = new ArrayList<>();
        List<byte[]> oldChunks = new ArrayList<>();
        byte[] secret = random.randomBytes(SECRET_BYTES);
        Set<ByteArrayWrapper> seen = new HashSet<>();
        seen.add(new ByteArrayWrapper(us.getMapKey()));
        return walkChunks(dir, us, base, network, children, oldChunks, seen).thenCompose(endOpt -> {
            // a chain that loops has no end to block, so the directory stays in chunks
            if (endOpt.isEmpty())
                return Futures.of(Optional.<Snapshot>empty());
            Pair<byte[], Optional<Bat>> end = endOpt.get();
            Set<String> names = new HashSet<>();
            for (NamedRelativeCapability c : children)
                if (! names.add(c.name.name))
                    return Futures.of(Optional.<Snapshot>empty());
            return locationOf(secret, 1, us.bat.isPresent(), hasher).thenCompose(next -> {
                CryptreeNode root = dir.withNextChunk(us.rBaseKey,
                        RelativeCapability.buildSubsequentChunk(next.left, next.right, us.rBaseKey));
                DirTree t = new DirTree(root, us, NodeData.emptyRoot(defaultBase(), secret, random.randomBytes(SECRET_BYTES),
                        Optional.of(end)), base, network);
                return t.run(tree -> {
                    for (NamedRelativeCapability c : children)
                        tree.put(c.name.name, c);
                    return true;
                }).thenCompose(p -> {
                    p.right.read(ROOT);
                    p.right.dirty.add(ROOT);
                    p.right.idsChecked = true;
                    // A client without trees adds a chunk at end when the last one is full, which nothing else here
                    // writes. Writing there too makes the two commits conflict, rather than the chunk being lost.
                    return dir.createLaterChunk(us, RelativeCapability.buildSubsequentChunk(
                                            random.randomBytes(RelativeCapability.MAP_KEY_LENGTH), Optional.of(Bat.random(random)), us.rBaseKey),
                                    new CryptreeNode.ChildrenLinks(Collections.emptyList()), end.right, network, random, hasher)
                            .thenCompose(blocker -> t.commit(p.right, base, committer, us, signer,
                                    Collections.singletonList(new Pair<>(end.left, blocker)), oldChunks, random, hasher));
                }).thenApply(Optional::of);
            });
        });
    }

    /** Collect the children and later chunks of a chunked directory.
     *
     * @return the location after the last chunk, or nothing if the chain loops
     */
    private static CompletableFuture<Optional<Pair<byte[], Optional<Bat>>>> walkChunks(CryptreeNode chunk,
                                                                                      AbsoluteCapability cap,
                                                                                      Snapshot version,
                                                                                      NetworkAccess network,
                                                                                      List<NamedRelativeCapability> children,
                                                                                      List<byte[]> chunks,
                                                                                      Set<ByteArrayWrapper> seen) {
        return chunk.getDirectChildren(cap, version, network)
                .thenCompose(direct -> {
                    children.addAll(direct);
                    return chunk.getNextChunkLocation(cap.rBaseKey, Optional.empty(), cap.getMapKey(), cap.bat, network.hasher);
                }).thenCompose(loc -> {
                    AbsoluteCapability nextCap = cap.withMapKey(loc.left, loc.right);
                    // a chunk that is there but can't be read isn't the end, as converting without it would drop its children
                    return chunk.getNextChunk(version, nextCap, network).thenCompose(found -> found.isPresent() ?
                            Futures.of(found) :
                            network.readAgain(Collections.singletonList(nextCap), version)
                                    .thenApply(l -> l.stream().findFirst())).thenCompose(next -> {
                        if (next.isEmpty())
                            return Futures.of(Optional.of(loc));
                        if (! seen.add(new ByteArrayWrapper(loc.left)))
                            return Futures.of(Optional.empty());
                        chunks.add(loc.left);
                        return walkChunks(next.get().fileAccess, nextCap, version, network, children, chunks, seen);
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
        return fetch(ids, required, ! onlyReadable);
    }

    /** @param readAgain fail rather than take a node for missing when the server just doesn't have a block. Not for ids that
     *                   are normally missing, as it is another look-up. */
    private CompletableFuture<Boolean> fetch(Collection<Integer> ids, boolean required, boolean readAgain) {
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
                            .thenCompose(res -> ! readAgain ? Futures.of(res.left) : network.readAgain(res.right, version)
                                    .thenApply(more -> Stream.concat(res.left.stream(), more.stream()).collect(Collectors.toList())))
                            .thenCompose(found -> Futures.combineAll(found.stream()
                                    .map(rc -> Futures.asyncExceptionally(() -> nodeData(rc.fileAccess, rc.capability, network)
                                                    .thenApply(data -> {
                                                        int id = idByMapKey.get(new ByteArrayWrapper(rc.capability.getMapKey()));
                                                        synchronized (nodes) {
                                                            raw.put(id, rc.fileAccess);
                                                            GTree.Node<NamedRelativeCapability> node = data.toNode(id);
                                                            nodes.put(id, node);
                                                            unknownFields.put(id, data.unknown);
                                                            loaded(id, node);
                                                        }
                                                        return true;
                                                    }),
                                            // its writer put something else there, which holds no children of the tree
                                            t -> isMalformed(t) ? Futures.of(true) : Futures.errored(t)))
                                    .collect(Collectors.toList())))
                            .thenApply(x -> {
                                if (required && ! nodes.keySet().containsAll(missing))
                                    throw new MalformedTree("Missing directory tree nodes " + missing);
                                return true;
                            });
                });
    }

    /** Load the nodes on the paths from the root to each of keys, a level at a time. */
    private CompletableFuture<Boolean> prefetch(Collection<String> keys) {
        Map<Integer, List<String>> start = new HashMap<>();
        start.put(ROOT, new ArrayList<>(keys));
        return prefetchLevel(start);
    }

    private CompletableFuture<Boolean> prefetchLevel(Map<Integer, List<String>> keysByNode) {
        checkSound();
        if (keysByNode.isEmpty())
            return Futures.of(true);
        return fetch(keysByNode.keySet()).thenCompose(x -> {
            checkSound();
            Map<Integer, List<String>> next = new HashMap<>();
            for (Map.Entry<Integer, List<String>> e : keysByNode.entrySet()) {
                GTree.Node<NamedRelativeCapability> n = nodes.get(e.getKey());
                for (String key : e.getValue()) {
                    int pos = Collections.binarySearch(n.keys, key);
                    if (pos >= 0)
                        continue;
                    int child = n.children.get(-pos - 1);
                    if (child != GTree.NONE)
                        next.computeIfAbsent(child, k -> new ArrayList<>()).add(key);
                }
            }
            return prefetchLevel(next);
        });
    }

    /** The changes one run of an operation makes, over the nodes loaded so far. */
    private final class Overlay implements GTree.NodeStore<NamedRelativeCapability> {
        final Map<Integer, GTree.Node<NamedRelativeCapability>> working = new HashMap<>();
        final SortedSet<Integer> dirty = new TreeSet<>();
        final Set<Integer> freed = new HashSet<>();
        int allocated = DirTree.this.allocated;
        final List<Integer> free = new ArrayList<>(DirTree.this.free);
        final Set<Integer> startFree = new HashSet<>(DirTree.this.free);
        // ids that were free before this run and are taken again, which must hold empty nodes
        final Set<Integer> reused = new HashSet<>();
        // the node ids are new, as in a tree made anew, so there is nothing to check before writing them
        boolean idsChecked = false;
        boolean metaChanged = false;

        @Override
        public GTree.Node<NamedRelativeCapability> read(int id) {
            if (freed.contains(id))
                throw new IllegalStateException("Read of freed directory tree node " + id);
            GTree.Node<NamedRelativeCapability> n = working.get(id);
            if (n != null)
                return n;
            GTree.Node<NamedRelativeCapability> loaded = nodes.get(id);
            if (loaded == null)
                throw new MissingNode(id);
            GTree.Node<NamedRelativeCapability> copy = new GTree.Node<>(loaded.level, new ArrayList<>(loaded.keys),
                    new ArrayList<>(loaded.values), new ArrayList<>(loaded.children));
            copy.id = id;
            working.put(id, copy);
            return copy;
        }

        @Override
        public void write(int id, GTree.Node<NamedRelativeCapability> node) {
            node.id = id;
            working.put(id, node);
            dirty.add(id);
        }

        @Override
        public int allocate(GTree.Node<NamedRelativeCapability> node) {
            boolean fresh = free.isEmpty();
            int id = fresh ? allocated++ : free.remove(free.size() - 1);
            // a root that undercounts its nodes hands out one in use, which can make a loop before the ids are checked
            if (fresh && (nodes.containsKey(id) || parentsOf.containsKey(id)))
                throw new MalformedTree("New directory tree node " + id + " is in use");
            if (startFree.contains(id))
                reused.add(id);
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
            metaChanged = true;
            if (id == allocated - 1 && id >= DirTree.this.allocated) {
                // never stored, so the id goes back. Any other is written as an empty node, to keep the chain whole
                dirty.remove(id);
                allocated--;
                return;
            }
            freed.add(id);
            free.add(id);
            dirty.add(id);
        }
    }

    /** The number of children, counted only up to limit, as a chunked directory's first chunk holds at most that many. */
    public CompletableFuture<Integer> countUpTo(int limit) {
        return walk(limit).thenApply(w -> Math.min(limit, w.entries));
    }

    public int level(String name) {
        byte[] nameBytes = new CborObject.CborString(name).serialize();
        return GTree.levelFromHash(Hash.sha256(ArrayOps.concat(levelKey, nameBytes)), base);
    }

    private GTree<NamedRelativeCapability> tree(GTree.NodeStore<NamedRelativeCapability> store) {
        return new GTree<>(store, this::level, empty ? GTree.NONE : ROOT, ROOT, 0);
    }

    private <T> CompletableFuture<Pair<T, Overlay>> run(Function<GTree<NamedRelativeCapability>, T> op) {
        checkSound();
        Overlay o = new Overlay();
        T res;
        try {
            res = op.apply(tree(o));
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
        if (o.metaChanged) {
            o.read(ROOT);
            o.dirty.add(ROOT);
        }
        return checkNewIds(o).thenCompose(checked -> Futures.combineAllInOrder(o.dirty.stream()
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
                }));
    }

    /** That a node id the root says is free holds an empty node, and one past the end holds nothing, while the last
     *  one before it does, as otherwise a write would overwrite a node in use or leave a hole in the chain. */
    private CompletableFuture<Boolean> checkNewIds(Overlay o) {
        if (o.idsChecked)
            return Futures.of(true);
        List<Integer> toCheck = new ArrayList<>(o.reused);
        int grownFrom = allocated;
        if (o.allocated > grownFrom) {
            if (grownFrom > 1)
                toCheck.add(grownFrom - 1);
            for (int id = grownFrom; id < o.allocated; id++)
                toCheck.add(id);
        }
        if (toCheck.isEmpty())
            return Futures.of(true);
        return fetch(toCheck, false, false).thenApply(x -> {
            synchronized (nodes) {
                for (int id : o.reused) {
                    GTree.Node<NamedRelativeCapability> n = nodes.get(id);
                    if (n == null || ! n.keys.isEmpty())
                        throw new MalformedTree("Free directory tree node " + id + " isn't empty");
                }
                if (o.allocated > grownFrom) {
                    if (grownFrom > 1 && ! nodes.containsKey(grownFrom - 1))
                        throw new MalformedTree("Directory tree node " + (grownFrom - 1) + " is missing");
                    for (int id = grownFrom; id < o.allocated; id++)
                        if (nodes.containsKey(id))
                            throw new MalformedTree("Directory tree node " + id + " is past the end");
                }
            }
            return true;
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
                NodeData.empty() :
                NodeData.fromNode(o.working.get(id), allocated, free, id == ROOT ? Optional.of(base) : Optional.empty(),
                        id == ROOT ? Optional.of(levelKey) : Optional.empty(), id == ROOT ? Optional.of(secret) : Optional.empty(),
                        id == ROOT ? blocker : Optional.empty(),
                        unknownFields.getOrDefault(id, new TreeMap<>()));
        // as a chunk rewrite does, a full key holder links a sealed full key from ours, which is quicker to open
        CryptreeNode.ChildrenLinks links = new CryptreeNode.ChildrenLinks(data.withEntryList(data.entries.stream()
                .map(e -> e.cap.sealedFullKey.isPresent() ? opened(e) : e)
                .collect(Collectors.toList())));
        CryptreeNode existing = raw.get(id);
        if (existing != null)
            return location(id).thenCompose(loc -> existing.withChildren(us, links, network, random, hasher)
                    .thenApply(d -> new Pair<>(loc.left, d)));
        return location(id).thenCompose(loc -> location(id + 1).thenCompose(next -> root.createLaterChunk(us,
                        RelativeCapability.buildSubsequentChunk(next.left, next.right, us.rBaseKey), links, loc.right,
                        network, random, hasher)
                .thenApply(d -> new Pair<>(loc.left, d))));
    }

    // a link as our key opens it, which is how CryptreeNode.updatedLink takes it
    private NamedRelativeCapability opened(NamedRelativeCapability stored) {
        return root.openChildren(cap.rBaseKey, Collections.singletonList(stored)).get(0);
    }

    private boolean isAt(NamedRelativeCapability link, AbsoluteCapability target) {
        return link.cap.toAbsolute(cap).getLocation().equals(target.getLocation());
    }

    public CompletableFuture<Optional<NamedRelativeCapability>> get(String name) {
        return getByNames(Collections.singletonList(name))
                .thenApply(found -> found.stream().findFirst());
    }

    public CompletableFuture<List<NamedRelativeCapability>> getByNames(Collection<String> names) {
        return Futures.asyncExceptionally(() -> prefetch(names)
                        .thenCompose(x -> run(t -> names.stream()
                                .map(t::get)
                                .filter(Objects::nonNull)
                                .collect(Collectors.toList())))
                        .thenApply(p -> p.left),
                t -> ! isMalformed(t) ? Futures.errored(t) :
                        getAll().thenApply(all -> {
                            Set<String> wanted = new HashSet<>(names);
                            return all.stream()
                                    .filter(e -> wanted.contains(e.name.name))
                                    .collect(Collectors.toList());
                        }));
    }

    /** Run a change, first making the tree anew from the children it can reach if it is malformed. */
    private CompletableFuture<Snapshot> repairing(Snapshot base,
                                                  Committer committer,
                                                  WritableAbsoluteCapability us,
                                                  SigningPrivateKeyAndPublicHash signer,
                                                  SafeRandom random,
                                                  Hasher hasher,
                                                  BiFunction<DirTree, Snapshot, CompletableFuture<Snapshot>> change) {
        Function<Snapshot, CompletableFuture<Snapshot>> rebuildThenChange = b -> rebuild(b, committer, us, signer, random, hasher)
                .thenCompose(rebuilt -> current(us, rebuilt, network)
                        .thenCompose(r -> load(r, us, rebuilt, network))
                        .thenCompose(t -> change.apply(t, rebuilt)));
        if (! metaSound || malformed)
            return rebuildThenChange.apply(base);
        return Futures.asyncExceptionally(() -> change.apply(this, base),
                t -> isMalformed(t) ? rebuildThenChange.apply(base) : Futures.errored(t));
    }

    /** Write the tree anew from the children a walk from the root reaches, each name once, and remove the old nodes
     *  past the new ones that the chain of chunks would still reach. */
    private CompletableFuture<Snapshot> rebuild(Snapshot base,
                                                Committer committer,
                                                WritableAbsoluteCapability us,
                                                SigningPrivateKeyAndPublicHash signer,
                                                SafeRandom random,
                                                Hasher hasher) {
        int newBase = this.base >= 2 && Integer.bitCount(this.base) == 1 ? this.base : defaultBase();
        byte[] newLevelKey = levelKey.length > 0 ? levelKey : random.randomBytes(SECRET_BYTES);
        NodeData emptyRoot = new NodeData(0, Collections.emptyList(), Collections.singletonList(GTree.NONE), Optional.of(1),
                Collections.emptyList(), Optional.of(newBase), Optional.of(newLevelKey), Optional.of(secret), blocker,
                unknownFields.getOrDefault(ROOT, new TreeMap<>()));
        return walk(Integer.MAX_VALUE).thenCompose(w -> location(1).thenCompose(second -> {
            // the chain of chunks starts with the second node again, wherever a writer led it
            DirTree fresh = new DirTree(root.withNextChunk(us.rBaseKey,
                    RelativeCapability.buildSubsequentChunk(second.left, second.right, us.rBaseKey)), cap, emptyRoot, base, network);
            List<NamedRelativeCapability> children = inOrder(w);
            Set<Integer> reached = new TreeSet<>(w.parentOf.keySet());
            return fresh.run(t -> {
                for (NamedRelativeCapability c : children)
                    t.put(c.name.name, c);
                return true;
            }).thenCompose(p -> {
                p.right.read(ROOT);
                p.right.dirty.add(ROOT);
                p.right.metaChanged = true;
                p.right.idsChecked = true;
                int used = p.right.allocated;
                return chainPast(used, new ArrayList<>()).thenCompose(chained -> {
                    Set<Integer> stale = new TreeSet<>(chained);
                    reached.stream().filter(id -> id >= used).forEach(stale::add);
                    return Futures.combineAllInOrder(stale.stream().map(this::location).collect(Collectors.toList()))
                            .thenCompose(locs -> fresh.commit(p.right, base, committer, us, signer, Collections.emptyList(),
                                    locs.stream().map(l -> l.left).collect(Collectors.toList()), random, hasher));
                });
            });
        }));
    }

    /** The root of the tree at us, for a rotation, which copies its nodes along the chain of chunks. A malformed tree is made
     *  anew first, as in any other write: the rotation would fail on it, or drop every child after a gap in the chain. */
    static CompletableFuture<Pair<Snapshot, CryptreeNode>> forRotation(WritableAbsoluteCapability us,
                                                                       Snapshot base,
                                                                       Committer committer,
                                                                       SigningPrivateKeyAndPublicHash signer,
                                                                       NetworkAccess network,
                                                                       SafeRandom random,
                                                                       Hasher hasher) {
        return base.withWriter(us.owner, us.writer, network).thenCompose(version -> current(us, version, network)
                .thenCompose(root -> load(root, us, version, network))
                .thenCompose(t -> t.walk(Integer.MAX_VALUE).thenCompose(w -> {
                    t.inOrder(w);
                    return t.metaSound && ! t.malformed && w.sound ?
                            t.chainReaches(w.parentOf.keySet()) :
                            Futures.of(false);
                }).thenCompose(sound -> sound ?
                        Futures.of(new Pair<>(version, t.root)) :
                        t.rebuild(version, committer, us, signer, random, hasher)
                                .thenCompose(rebuilt -> current(us, rebuilt, network)
                                        .thenApply(root -> new Pair<>(rebuilt, root))))));
    }

    /** Whether the chain of chunks, which a rotation follows, gets to every node in use. */
    private CompletableFuture<Boolean> chainReaches(Set<Integer> inUse) {
        int last = inUse.stream().mapToInt(id -> id).max().orElse(ROOT);
        // each id up to the last one in use is in use or free
        Set<Integer> ids = Stream.concat(inUse.stream(), free.stream())
                .filter(id -> id > ROOT && id <= last)
                .collect(Collectors.toSet());
        if (ids.size() != last)
            return Futures.of(false);
        // a root that claims more nodes than there are can be too large to copy
        if (allocated > 1)
            ids.add(allocated - 1);
        return fetch(ids, false).thenCompose(x -> ! nodes.keySet().containsAll(ids) ?
                Futures.of(false) :
                Futures.combineAllInOrder(IntStream.range(ROOT, last)
                                .mapToObj(id -> location(id)
                                        .thenCompose(at -> raw.get(id).getNextChunkLocation(cap.rBaseKey, Optional.empty(), at.left, at.right, network.hasher))
                                        .thenCompose(next -> location(id + 1).thenApply(l -> Arrays.equals(l.left, next.left))))
                                .collect(Collectors.toList()))
                        .thenApply(links -> ! links.contains(false)));
    }

    /** The stored node ids from start on, up to the first that isn't: those the chain of chunks reaches. */
    private CompletableFuture<List<Integer>> chainPast(int start, List<Integer> found) {
        List<Integer> batch = IntStream.range(start, start + 32).boxed().collect(Collectors.toList());
        return fetch(batch, false, false).thenCompose(x -> {
            for (int id : batch) {
                if (! nodes.containsKey(id))
                    return Futures.of(found);
                found.add(id);
            }
            return found.size() >= MAX_NODES ? Futures.of(found) : chainPast(start + 32, found);
        });
    }

    /** The nodes reached from the root, each from one parent, so a walk ends whatever the nodes say. */
    private static final class Walk {
        final Map<Integer, Integer> parentOf = new HashMap<>();
        boolean sound = true;
        // whether a node it should have reached is missing, and with it the children below
        boolean hasGaps = false;
        int entries = 0;
    }

    /** Walk down from the root a level at a time, fetching each level's nodes together, until at least limit entries
     *  are found. Nothing the root says about the node ids is trusted. */
    private CompletableFuture<Walk> walk(int limit) {
        Walk w = new Walk();
        GTree.Node<NamedRelativeCapability> r = nodes.get(ROOT);
        w.entries += r.keys.size();
        Map<Integer, Integer> frontier = new HashMap<>();
        followChildren(ROOT, r, w, frontier);
        return walkLevel(frontier, w, limit, 0);
    }

    private static void followChildren(int id, GTree.Node<NamedRelativeCapability> n, Walk w, Map<Integer, Integer> next) {
        for (int c : n.children) {
            if (c == GTree.NONE)
                continue;
            if (c < 1 || c == ROOT || w.parentOf.containsKey(c) || next.containsKey(c)) {
                w.sound = false;
                w.hasGaps = true;
                continue;
            }
            next.put(c, id);
        }
    }

    private CompletableFuture<Walk> walkLevel(Map<Integer, Integer> frontier, Walk w, int limit, int depth) {
        if (frontier.isEmpty() || w.entries >= limit)
            return Futures.of(w);
        if (depth > MAX_LEVEL) {
            w.sound = false;
            w.hasGaps = true;
            return Futures.of(w);
        }
        // a count needs only a few nodes of a level, which can be most of the tree
        Map<Integer, Integer> level = new TreeMap<>(frontier);
        if (limit < Integer.MAX_VALUE)
            level.keySet().retainAll(level.keySet().stream().limit(COUNT_BATCH).collect(Collectors.toSet()));
        return fetch(level.keySet(), false).thenCompose(x -> {
            // this level's ids stay in it while its nodes are followed, to catch one of them pointing to another
            Map<Integer, Integer> next = new HashMap<>(frontier);
            synchronized (nodes) {
                for (Map.Entry<Integer, Integer> e : level.entrySet()) {
                    GTree.Node<NamedRelativeCapability> n = nodes.get(e.getKey());
                    if (n == null) {
                        w.sound = false;
                        w.hasGaps = true;
                        continue;
                    }
                    // a wrong level doesn't hide the children below it, as a node is only visited once
                    if (n.level < 0 || n.level >= nodes.get(e.getValue()).level)
                        w.sound = false;
                    w.parentOf.put(e.getKey(), e.getValue());
                    w.entries += n.keys.size();
                    followChildren(e.getKey(), n, w, next);
                }
            }
            next.keySet().removeAll(level.keySet());
            return walkLevel(next, w, limit, level.size() == frontier.size() ? depth + 1 : depth);
        });
    }

    /** The entries a walk reached, in order, each name once. */
    private List<NamedRelativeCapability> inOrder(Walk w) {
        List<NamedRelativeCapability> res = new ArrayList<>();
        inOrder(ROOT, w, res, new HashSet<>(), new String[1]);
        return res;
    }

    private void inOrder(int id, Walk w, List<NamedRelativeCapability> res, Set<String> names, String[] last) {
        GTree.Node<NamedRelativeCapability> n = nodes.get(id);
        for (int i = 0; i <= n.keys.size(); i++) {
            int c = n.children.get(i);
            if (c != GTree.NONE && w.parentOf.getOrDefault(c, GTree.NONE) == id)
                inOrder(c, w, res, names, last);
            if (i == n.keys.size())
                break;
            String key = n.keys.get(i);
            if (last[0] != null && key.compareTo(last[0]) <= 0)
                w.sound = false;
            last[0] = key;
            if (names.add(key))
                res.add(n.values.get(i));
            else
                w.sound = false;
        }
    }

    /** Every child, a level of nodes at a time. */
    public CompletableFuture<List<NamedRelativeCapability>> getAll() {
        return walk(Integer.MAX_VALUE).thenApply(this::inOrder);
    }

    /** Like getAll, but fails where a node can't be read, for a caller that takes what isn't listed as gone. */
    public CompletableFuture<List<NamedRelativeCapability>> getAllOrFail() {
        return walk(Integer.MAX_VALUE).thenApply(w -> {
            if (w.hasGaps)
                throw new IllegalStateException("Couldn't read a node of this folder, so there may be more in it");
            return inOrder(w);
        });
    }

    /** The children that can be found, for a directory being deleted, which a lost block mustn't prevent. */
    public CompletableFuture<List<NamedRelativeCapability>> getReadable() {
        onlyReadable = true;
        return getAll();
    }

    /** Check the tree's structure, throwing if it is broken.
     *
     * @return the number of children
     */
    public CompletableFuture<Integer> verify() {
        if (! metaSound)
            throw new MalformedTree("Directory tree root is malformed");
        return fetch(IntStream.range(0, allocated).boxed().collect(Collectors.toList()))
                .thenCompose(x -> walk(Integer.MAX_VALUE))
                .thenApply(w -> {
                    List<NamedRelativeCapability> all = inOrder(w);
                    Set<Integer> inUse = new HashSet<>(w.parentOf.keySet());
                    inUse.add(ROOT);
                    Set<Integer> expected = IntStream.range(0, allocated).boxed().collect(Collectors.toSet());
                    expected.removeAll(free);
                    if (! w.sound || malformed || ! inUse.equals(expected))
                        throw new MalformedTree("Malformed directory tree");
                    for (int id : free)
                        if (! nodes.get(id).keys.isEmpty())
                            throw new MalformedTree("Free directory tree node " + id + " holds entries");
                    GTree<NamedRelativeCapability> t = new GTree<>(new Overlay(), this::level, empty ? GTree.NONE : ROOT, ROOT, all.size());
                    t.checkInvariants();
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
        return repairing(base, committer, us, signer, random, hasher,
                (t, b) -> t.addTo(b, committer, children, us, signer, random, hasher));
    }

    private CompletableFuture<Snapshot> addTo(Snapshot base,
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
        return repairing(base, committer, us, signer, random, hasher,
                (t, b) -> t.removeFrom(b, committer, children, us, signer, random, hasher));
    }

    private CompletableFuture<Snapshot> removeFrom(Snapshot base,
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
        return repairing(base, committer, us, signer, random, hasher,
                (t, b) -> t.updateIn(b, committer, changes, us, signer, random, hasher));
    }

    private CompletableFuture<Snapshot> updateIn(Snapshot base,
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
                                    t.put(name, CryptreeNode.updatedLink(us, opened(existing), existing.name, change.right));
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
        return repairing(base, committer, us, signer, random, hasher,
                (t, b) -> t.renameIn(b, committer, oldName, oldCap, renamed, us, signer, random, hasher));
    }

    private CompletableFuture<Snapshot> renameIn(Snapshot base,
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
                                .thenCompose(v -> network.getMetadata(v.get(p.left.cap.toAbsolute(cap).writer), p.left.cap.toAbsolute(cap))
                                        .thenCompose(c -> c.isPresent() ? Futures.of(c) :
                                                network.readAgain(Collections.singletonList(p.left.cap.toAbsolute(cap)), v)
                                                        .thenApply(l -> l.stream().map(r -> r.fileAccess).findFirst())))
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
                    t.put(newName, CryptreeNode.updatedLink(us, opened(existing), renamed.name, renamed));
                    return true;
                }))
                .thenCompose(p -> commit(p.right, base, committer, us, signer, random, hasher));
    }

    boolean metaSound() {
        return metaSound;
    }

    CryptreeNode rootNode() {
        return root;
    }

    byte[] secret() {
        return secret;
    }

    /** The number of node ids in use or free. */
    public int allocated() {
        return allocated;
    }

    public int nodesInUse() {
        return allocated - free.size();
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
                GTree.Node<NamedRelativeCapability> n = nodes.get(id);
                if (n == null)
                    continue;
                for (int i = 0; i < n.keys.size(); i++)
                    res.put(n.keys.get(i), n.values.get(i));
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
        return repairing(base, committer, us, signer, random, hasher,
                (t, b) -> t.applyTo(b, committer, changes, us, signer, random, hasher));
    }

    private CompletableFuture<Snapshot> applyTo(Snapshot base,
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
