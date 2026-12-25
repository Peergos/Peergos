package peergos.server.storage;

import peergos.server.util.Logging;
import peergos.shared.cbor.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.hamt.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.logging.*;
import java.util.stream.*;

/** Keeps every block needed to resolve a set of champ mappings available locally.
 *
 *  Each pin is named by the writer and champ key of the file or folder the user chose, and lists the champ keys
 *  (with the bat for each value) it needs in each writer's space. Pins can overlap, e.g. in a shared ancestor, so
 *  each writer keeps the union of them. It never sees a key that decrypts anything, so it can't tell which files
 *  or directories these are.
 *  Whenever the writer's root moves, it resolves the pointer, WriterData, champ path, value block and the
 *  value's fragments again, and drops any block no longer needed by any mapping.
 */
public class OfflinePinner {
    private static final Logger LOG = Logging.LOG();
    private static final String STATE_FILENAME = "pins.cbor";
    private static final int FRAGMENT_BATCH = 20;
    private static final byte[] LOGIN = new byte[0];

    private final PinnedBlockCache cache;
    private final ContentAddressedStorage storage;
    private final MutablePointers pointers;
    private final Hasher hasher;
    private final Path stateFile;
    /** What the user chose to keep, keyed by the chosen file or folder's own writer and champ key */
    private final Map<String, Pin> pins = new LinkedHashMap<>();
    /** The union of every pin's mappings in each writer, and the blocks resolved from it */
    private final Map<PublicKeyHash, WriterPins> writers = new LinkedHashMap<>();
    /** The fragments signing in read, the only ones kept of mappings that only a sign in wants */
    private Set<Cid> readFragments = new HashSet<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "OfflinePinner");
        t.setDaemon(true);
        return t;
    });

    public OfflinePinner(PinnedBlockCache cache,
                         Path stateDir,
                         ContentAddressedStorage storage,
                         MutablePointers pointers,
                         Hasher hasher) {
        this.cache = cache;
        this.storage = storage;
        this.pointers = pointers;
        this.hasher = hasher;
        this.stateFile = stateDir.resolve(STATE_FILENAME);
        synchronized (this) {
            load();
            updateWriters();
        }
    }

    public void start(long refreshPeriodMillis) {
        worker.submit(this::sweepOrphans);
        worker.scheduleWithFixedDelay(this::refreshAll, 0, refreshPeriodMillis, TimeUnit.MILLISECONDS);
    }

    /** Replaces any existing pin for the same root */
    public synchronized void add(PublicKeyHash rootWriter, byte[] rootMapKey, List<Group> groups) {
        add(rootWriter, rootMapKey, groups, Collections.emptySet());
    }

    private void add(PublicKeyHash rootWriter, byte[] rootMapKey, List<Group> groups, Set<Cid> readFragments) {
        Map<PublicKeyHash, PublicKeyHash> owners = new HashMap<>();
        writers.values().forEach(w -> owners.put(w.writer, w.owner));
        pins.values().forEach(p -> p.groups.forEach(g -> owners.put(g.writer, g.owner)));
        for (Group g : groups) {
            PublicKeyHash existing = owners.putIfAbsent(g.writer, g.owner);
            if (existing != null && ! existing.equals(g.owner))
                throw new IllegalStateException("Writer " + g.writer + " is already pinned under a different owner");
        }
        pins.put(pinKey(rootWriter, rootMapKey), new Pin(rootWriter, rootMapKey, groups, readFragments, false));
        updateWriters();
    }

    /** What signing in as this identity read, replacing what the last sign in read. It isn't a chosen file or folder,
     *  so its pin is named by the identity alone, an empty map key. */
    public synchronized void setLogin(PublicKeyHash identity, List<Group> groups, Set<Cid> readFragments) {
        add(identity, LOGIN, groups, readFragments);
    }

    public synchronized boolean remove(PublicKeyHash rootWriter, byte[] rootMapKey) {
        if (pins.remove(pinKey(rootWriter, rootMapKey)) == null)
            return false;
        updateWriters();
        return true;
    }

    public synchronized boolean isPinned(PublicKeyHash rootWriter, byte[] rootMapKey) {
        return pins.containsKey(pinKey(rootWriter, rootMapKey));
    }

    private static String pinKey(PublicKeyHash writer, byte[] mapKey) {
        return writer + "/" + ArrayOps.bytesToHex(mapKey);
    }

    /** Brings each writer's mappings in line with the union of all pins, queueing a refresh where they changed */
    private void updateWriters() {
        Map<PublicKeyHash, Pair<PublicKeyHash, Map<ByteArrayWrapper, ChunkMirrorCap>>> wanted = new LinkedHashMap<>();
        Map<PublicKeyHash, Set<ByteArrayWrapper>> whole = new HashMap<>();
        for (Pin pin : pins.values())
            for (Group g : pin.groups) {
                Map<ByteArrayWrapper, ChunkMirrorCap> caps = wanted.computeIfAbsent(g.writer,
                        w -> new Pair<>(g.owner, new LinkedHashMap<>())).right;
                Set<ByteArrayWrapper> writerWhole = whole.computeIfAbsent(g.writer, w -> new HashSet<>());
                for (ChunkMirrorCap cap : g.caps) {
                    ByteArrayWrapper key = new ByteArrayWrapper(cap.mapKey);
                    caps.put(key, cap);
                    if (! pin.isLogin())
                        writerWhole.add(key);
                }
            }

        Set<Cid> read = pins.values().stream()
                .flatMap(p -> p.readFragments.stream())
                .collect(Collectors.toSet());
        boolean readChanged = ! read.equals(readFragments);
        readFragments = read;

        Set<Cid> released = new HashSet<>();
        for (WriterPins w : new ArrayList<>(writers.values()))
            if (! wanted.containsKey(w.writer)) {
                writers.remove(w.writer);
                released.addAll(w.blocks);
            }
        List<WriterPins> toRefresh = new ArrayList<>();
        for (Map.Entry<PublicKeyHash, Pair<PublicKeyHash, Map<ByteArrayWrapper, ChunkMirrorCap>>> e : wanted.entrySet()) {
            WriterPins existing = writers.get(e.getKey());
            Map<ByteArrayWrapper, ChunkMirrorCap> caps = e.getValue().right;
            Set<ByteArrayWrapper> readOnly = new HashSet<>(caps.keySet());
            readOnly.removeAll(whole.get(e.getKey()));
            if (existing != null && existing.caps.keySet().equals(caps.keySet()) && existing.readOnly.equals(readOnly)
                    && ! (readChanged && ! readOnly.isEmpty()))
                continue;
            WriterPins w = existing != null ? existing :
                    new WriterPins(e.getValue().left, e.getKey(), new LinkedHashMap<>(), new HashSet<>(), Optional.empty(), new HashSet<>());
            w.caps.clear();
            w.caps.putAll(caps);
            w.readOnly.clear();
            w.readOnly.addAll(readOnly);
            w.dataRead.retainAll(caps.keySet());
            w.changed();
            writers.put(w.writer, w);
            toRefresh.add(w);
        }
        persist();
        release(released);
        for (WriterPins w : toRefresh)
            worker.submit(() -> refresh(w));
    }

    public synchronized Map<String, Object> status() {
        List<Map<String, Object>> writerStatus = writers.values().stream()
                .map(p -> {
                    Map<String, Object> w = new LinkedHashMap<>();
                    w.put("owner", p.owner.toString());
                    w.put("writer", p.writer.toString());
                    w.put("mappings", p.caps.size());
                    w.put("blocks", p.blocks.size());
                    w.put("synced", p.resolvedRoot.isPresent());
                    return w;
                })
                .collect(Collectors.toList());
        Map<String, Object> res = new LinkedHashMap<>();
        long logins = pins.values().stream().filter(Pin::isLogin).count();
        res.put("pins", pins.size() - logins);
        res.put("logins", logins);
        res.put("writers", writerStatus);
        res.put("size", cache.pinned.getTotalSize());
        return res;
    }

    private void refreshAll() {
        List<WriterPins> all;
        synchronized (this) {
            all = new ArrayList<>(writers.values());
        }
        for (WriterPins p : all)
            refresh(p);
    }

    /** Only ever run on the worker thread */
    private void refresh(WriterPins p) {
        List<ChunkMirrorCap> caps;
        Set<ByteArrayWrapper> readOnly;
        Set<Cid> read;
        long generation;
        Optional<Cid> resolvedRoot;
        List<Pin> rooted;
        synchronized (this) {
            if (writers.get(p.writer) != p)
                return;
            rooted = pins.values().stream()
                    .filter(pin -> ! pin.isLogin() && pin.rootWriter.equals(p.writer))
                    .collect(Collectors.toList());
            caps = new ArrayList<>(p.caps.values());
            readOnly = new HashSet<>(p.readOnly);
            readOnly.removeAll(p.dataRead);
            read = readFragments;
            generation = p.generation;
            resolvedRoot = p.resolvedRoot;
        }
        try {
            PointerUpdate pointer = pointers.getPointerTarget(p.owner, p.writer, storage).join();
            Optional<Cid> root = pointer.updated.toOptional().map(m -> (Cid) m);
            // offline, a writer whose pointer was never cached looks empty too
            if (root.isEmpty() || resolvedRoot.equals(root))
                return;
            Set<ByteArrayWrapper> present = new HashSet<>(), absent = new HashSet<>(), dataRead = new HashSet<>();
            Set<Cid> needed = resolve(p.owner, p.writer, caps, readOnly, read, root.get(),
                    rooted.stream().map(pin -> new ByteArrayWrapper(pin.rootMapKey)).collect(Collectors.toSet()),
                    present, absent, dataRead);
            synchronized (this) {
                if (writers.get(p.writer) != p) {
                    release(needed); // removed while we were resolving
                    return;
                }
                p.dataRead.addAll(dataRead);
                if (p.generation != generation) {
                    // the mappings changed while we were resolving, a refresh is already queued
                    p.blocks.addAll(needed);
                    persist();
                    return;
                }
                Set<Cid> previous = p.blocks;
                p.blocks = needed;
                p.resolvedRoot = root;
                persist();
                previous.removeAll(needed);
                release(previous);
                dropDeleted(rooted, present, absent);
            }
            LOG.info("Pinned " + needed.size() + " blocks for " + caps.size() + " mappings in writer " + p.writer);
        } catch (Throwable t) {
            LOG.info("Couldn't refresh offline pins for writer " + p.writer + ": " + t.getMessage());
        }
    }

    /** A pin whose root was found, and is now absent from a later root, was deleted. One never found yet is
     *  kept: a pointer cached from before it was created would also say it's absent. */
    private void dropDeleted(List<Pin> rooted, Set<ByteArrayWrapper> present, Set<ByteArrayWrapper> absent) {
        boolean dropped = false;
        for (Pin pin : rooted) {
            String key = pinKey(pin.rootWriter, pin.rootMapKey);
            if (pins.get(key) != pin)
                continue;
            ByteArrayWrapper root = new ByteArrayWrapper(pin.rootMapKey);
            if (present.contains(root))
                pin.found = true;
            else if (pin.found && absent.contains(root)) {
                pins.remove(key);
                dropped = true;
                LOG.info("Dropped the offline pin of a deleted file or folder in writer " + pin.rootWriter);
            }
        }
        if (dropped)
            updateWriters();
        else
            persist();
    }

    /** @param readOnly the mappings whose fragments are kept only if they are in read: signing in lists the drive,
     *                 which reads the first chunk of every file there, but only reads the data of a few of them */
    private Set<Cid> resolve(PublicKeyHash owner,
                             PublicKeyHash writer,
                             List<ChunkMirrorCap> caps,
                             Set<ByteArrayWrapper> readOnly,
                             Set<Cid> read,
                             Cid root,
                             Set<ByteArrayWrapper> pinRoots,
                             Set<ByteArrayWrapper> present,
                             Set<ByteArrayWrapper> absent,
                             Set<ByteArrayWrapper> dataRead) {
        Set<Cid> needed = new HashSet<>();
        // the writer's key is needed to verify its pointer
        if (! writer.target.isIdentity())
            pin(owner, writer.target, Optional.empty(), needed);
        byte[] wdBlock = pin(owner, root, Optional.empty(), needed);
        Optional<Cid> champRoot = WriterData.fromCbor(CborObject.fromByteArray(wdBlock)).tree.map(m -> (Cid) m);
        if (champRoot.isEmpty()) {
            absent.addAll(pinRoots);
            return needed;
        }

        List<ChunkMirrorCap> whole = caps.stream()
                .filter(c -> ! readOnly.contains(new ByteArrayWrapper(c.mapKey)))
                .collect(Collectors.toList());
        List<ChunkMirrorCap> partial = caps.stream()
                .filter(c -> readOnly.contains(new ByteArrayWrapper(c.mapKey)))
                .collect(Collectors.toList());
        List<Pair<Cid, Optional<BatWithId>>> fragments = champLookups(owner, champRoot.get(), whole, needed);
        List<Pair<Cid, Optional<BatWithId>>> partialFragments = champLookups(owner, champRoot.get(), partial, needed);

        List<Pair<Cid, Optional<BatWithId>>> missing = new ArrayList<>();
        for (Pair<Cid, Optional<BatWithId>> f : fragments) {
            if (f.left.isIdentity())
                continue;
            needed.add(f.left);
            if (! cache.pinned.hasBlock(f.left))
                missing.add(f);
        }
        for (Pair<Cid, Optional<BatWithId>> f : partialFragments) {
            if (f.left.isIdentity() || ! read.contains(f.left) || ! needed.add(f.left))
                continue;
            if (! cache.pinned.hasBlock(f.left))
                missing.add(f);
        }
        // bats are matched to fragments by index, so don't mix fragments with and without one
        downloadFragments(owner, missing.stream().filter(f -> f.right.isPresent()).collect(Collectors.toList()));
        downloadFragments(owner, missing.stream().filter(f -> f.right.isEmpty()).collect(Collectors.toList()));
        find(owner, champRoot.get(), pinRoots, (key, value) -> (value.isPresent() ? present : absent).add(key));
        // A later version has other fragments, so remember which mappings were read. One with no fragments counts too, as
        // a folder has none until it lists more than a few files, and so does an absent one, a folder's next chunk. A
        // small file that was only listed can't be told from those, so it counts as well
        find(owner, champRoot.get(), readOnly, (key, value) -> {
            List<Pair<Cid, Optional<BatWithId>>> listed = new ArrayList<>();
            if (value.isPresent())
                collectFragments(CborObject.fromByteArray(cache.pinned.get((Cid) value.get().target).join().get()), listed);
            if (listed.stream().allMatch(f -> read.contains(f.left)))
                dataRead.add(key);
        });
        return needed;
    }

    /** From the champ path just pinned for each key, so nothing is fetched */
    private void find(PublicKeyHash owner,
                      Cid champRoot,
                      Set<ByteArrayWrapper> keys,
                      BiConsumer<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> found) {
        if (keys.isEmpty())
            return;
        LocalOnlyStorage local = new LocalOnlyStorage(cache.pinned,
                () -> Futures.errored(new IllegalStateException("Absent block")), hasher);
        try {
            ChampWrapper<CborObject.CborMerkleLink> champ = ChampWrapper.create(owner, champRoot, Optional.empty(),
                    x -> Futures.of(x.data), local, hasher, c -> (CborObject.CborMerkleLink) c).join();
            for (ByteArrayWrapper key : keys) {
                try {
                    found.accept(key, champ.get(key.data).join());
                } catch (Throwable t) {}
            }
        } catch (Throwable t) {}
    }

    private List<Pair<Cid, Optional<BatWithId>>> champLookups(PublicKeyHash owner,
                                                              Cid champRoot,
                                                              List<ChunkMirrorCap> caps,
                                                              Set<Cid> needed) {
        List<Pair<Cid, Optional<BatWithId>>> fragments = new ArrayList<>();
        for (int i = 0; i < caps.size(); i += ContentAddressedStorage.MAX_CHAMP_GETS) {
            List<ChunkMirrorCap> batch = caps.subList(i, Math.min(caps.size(), i + ContentAddressedStorage.MAX_CHAMP_GETS));
            List<byte[]> blocks = storage.getChampLookup(owner, champRoot, batch, Optional.empty()).join();
            for (byte[] block : blocks) {
                Cid c = hasher.hash(block, false).join();
                cache.pinned.put(c, block).join();
                needed.add(c);
                collectFragments(CborObject.fromByteArray(block), fragments);
            }
        }
        return fragments;
    }

    private void downloadFragments(PublicKeyHash owner, List<Pair<Cid, Optional<BatWithId>>> fragments) {
        for (int i = 0; i < fragments.size(); i += FRAGMENT_BATCH) {
            List<Pair<Cid, Optional<BatWithId>>> batch = fragments.subList(i, Math.min(fragments.size(), i + FRAGMENT_BATCH));
            List<Cid> cids = batch.stream().map(f -> f.left).collect(Collectors.toList());
            List<BatWithId> bats = batch.stream().flatMap(f -> f.right.stream()).collect(Collectors.toList());
            List<FragmentWithHash> retrieved = storage.downloadFragments(owner, cids, bats, hasher, x -> {}, 1.0).join();
            for (FragmentWithHash f : retrieved)
                cache.pinned.put(f.hash.get(), f.fragment.data).join();
        }
    }

    private byte[] pin(PublicKeyHash owner, Cid c, Optional<BatWithId> bat, Set<Cid> needed) {
        byte[] block = storage.getRaw(owner, c, bat).join()
                .orElseThrow(() -> new IllegalStateException("Block not found: " + c));
        cache.pinned.put(c, block).join();
        needed.add(c);
        return block;
    }

    /** Fragments are listed, with their bats, in the plaintext of a cryptree node (see FragmentedPaddedCipherText) */
    private static void collectFragments(Cborable cbor, List<Pair<Cid, Optional<BatWithId>>> res) {
        if (cbor instanceof CborObject.CborMap m) {
            if (m.containsKey("f") && m.get("f") instanceof CborObject.CborList frags) {
                List<Cid> cids = frags.value.stream()
                        .filter(c -> c instanceof CborObject.CborMerkleLink)
                        .map(c -> (Cid) ((CborObject.CborMerkleLink) c).target)
                        .collect(Collectors.toList());
                List<BatWithId> bats = m.containsKey("bats") ? m.getList("bats", BatWithId::fromCbor) : Collections.emptyList();
                for (int i = 0; i < cids.size(); i++)
                    res.add(new Pair<>(cids.get(i), i < bats.size() ? Optional.of(bats.get(i)) : Optional.empty()));
            }
            for (String key : m.keySet())
                collectFragments(m.get(key), res);
        } else if (cbor instanceof CborObject.CborList l) {
            for (Cborable child : l.value)
                collectFragments(child, res);
        }
    }

    private void release(Set<Cid> candidates) {
        if (candidates.isEmpty())
            return;
        Set<Cid> stillNeeded = writers.values().stream()
                .flatMap(p -> p.blocks.stream())
                .collect(Collectors.toSet());
        for (Cid c : candidates)
            if (! stillNeeded.contains(c))
                cache.pinned.delete(c);
    }

    /** Blocks left behind by a crash between pinning a new set and recording it */
    private synchronized void sweepOrphans() {
        try {
            Set<Cid> needed = writers.values().stream()
                    .flatMap(p -> p.blocks.stream())
                    .collect(Collectors.toSet());
            List<Cid> orphans = new ArrayList<>();
            cache.pinned.applyToAll((path, attrs) -> {
                String name = path.getFileName().toString();
                Cid c = DirectS3BlockStore.keyToHash(name.substring(0, name.length() - ".data".length()));
                if (! needed.contains(c))
                    orphans.add(c);
            });
            orphans.forEach(cache.pinned::delete);
            if (! orphans.isEmpty())
                LOG.info("Removed " + orphans.size() + " unreferenced offline blocks");
            // a crash can leave pinned blocks empty or lost: resolved again by the next refresh, which fetches them
            for (WriterPins p : writers.values())
                if (! p.blocks.stream().allMatch(cache.pinned::hasBlock))
                    p.resolvedRoot = Optional.empty();
        } catch (Throwable t) {
            LOG.log(Level.WARNING, "Couldn't sweep offline blocks: " + t.getMessage(), t);
        }
    }

    private void load() {
        // empty, as a crash soon after it was written could leave it before writes were synced: no pins
        if (stateFile.toFile().length() == 0)
            return;
        try {
            CborObject.CborMap m = (CborObject.CborMap) CborObject.fromByteArray(Files.readAllBytes(stateFile));
            for (WriterPins p : m.getList("w", WriterPins::fromCbor))
                writers.put(p.writer, p);
            if (m.containsKey("p"))
                for (Pin p : m.getList("p", Pin::fromCbor))
                    pins.put(pinKey(p.rootWriter, p.rootMapKey), p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void persist() {
        try {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("w", new CborObject.CborList(new ArrayList<>(writers.values())));
            state.put("p", new CborObject.CborList(new ArrayList<>(pins.values())));
            Path tmp = stateFile.resolveSibling(STATE_FILENAME + ".tmp");
            // synced before the move, so a crash leaves the old state or the new one, never an empty file
            try (FileOutputStream fout = new FileOutputStream(tmp.toFile())) {
                fout.write(CborObject.CborMap.build(state).toByteArray());
                fout.getFD().sync();
            }
            Files.move(tmp, stateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static class Group implements Cborable {
        public final PublicKeyHash owner, writer;
        public final List<ChunkMirrorCap> caps;

        public Group(PublicKeyHash owner, PublicKeyHash writer, List<ChunkMirrorCap> caps) {
            this.owner = owner;
            this.writer = writer;
            this.caps = caps;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("o", owner);
            state.put("w", writer);
            state.put("c", new CborObject.CborList(caps));
            return CborObject.CborMap.build(state);
        }

        static Group fromCbor(Cborable cbor) {
            CborObject.CborMap m = (CborObject.CborMap) cbor;
            return new Group(m.getObject("o", PublicKeyHash::fromCbor), m.getObject("w", PublicKeyHash::fromCbor),
                    m.getList("c", ChunkMirrorCap::fromCbor));
        }
    }

    private static class Pin implements Cborable {
        final PublicKeyHash rootWriter;
        final byte[] rootMapKey;
        final List<Group> groups;
        /** For a sign in, the fragments it read */
        final Set<Cid> readFragments;
        /** Whether its root has been seen in the champ */
        boolean found;

        Pin(PublicKeyHash rootWriter, byte[] rootMapKey, List<Group> groups, Set<Cid> readFragments, boolean found) {
            this.rootWriter = rootWriter;
            this.rootMapKey = rootMapKey;
            this.groups = groups;
            this.readFragments = readFragments;
            this.found = found;
        }

        boolean isLogin() {
            return rootMapKey.length == 0;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("w", rootWriter);
            state.put("m", new CborObject.CborByteArray(rootMapKey));
            state.put("g", new CborObject.CborList(groups));
            state.put("f", new CborObject.CborList(readFragments.stream()
                    .map(CborObject.CborMerkleLink::new)
                    .collect(Collectors.toList())));
            state.put("e", new CborObject.CborBoolean(found));
            return CborObject.CborMap.build(state);
        }

        static Pin fromCbor(Cborable cbor) {
            CborObject.CborMap m = (CborObject.CborMap) cbor;
            Set<Cid> read = m.containsKey("f") ?
                    new HashSet<>(m.getList("f", c -> (Cid) ((CborObject.CborMerkleLink) c).target)) :
                    new HashSet<>();
            return new Pin(m.getObject("w", PublicKeyHash::fromCbor), m.getByteArray("m"),
                    m.getList("g", Group::fromCbor), read, m.getBoolean("e", false));
        }
    }

    private static class WriterPins implements Cborable {
        final PublicKeyHash owner, writer;
        final Map<ByteArrayWrapper, ChunkMirrorCap> caps;
        /** The keys in caps that only a sign in wants */
        final Set<ByteArrayWrapper> readOnly;
        /** Those of them whose data it read, which is kept in every later version too */
        final Set<ByteArrayWrapper> dataRead = new HashSet<>();
        /** The WriterData the current blocks were resolved from, empty if they need resolving again */
        Optional<Cid> resolvedRoot;
        Set<Cid> blocks;
        long generation;

        void changed() {
            generation++;
            resolvedRoot = Optional.empty();
        }

        WriterPins(PublicKeyHash owner,
                   PublicKeyHash writer,
                   Map<ByteArrayWrapper, ChunkMirrorCap> caps,
                   Set<ByteArrayWrapper> readOnly,
                   Optional<Cid> resolvedRoot,
                   Set<Cid> blocks) {
            this.owner = owner;
            this.writer = writer;
            this.caps = caps;
            this.readOnly = readOnly;
            this.resolvedRoot = resolvedRoot;
            this.blocks = blocks;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("o", owner);
            state.put("w", writer);
            state.put("c", new CborObject.CborList(new ArrayList<>(caps.values())));
            state.put("s", new CborObject.CborList(readOnly.stream()
                    .map(k -> new CborObject.CborByteArray(k.data))
                    .collect(Collectors.toList())));
            state.put("d", new CborObject.CborList(dataRead.stream()
                    .map(k -> new CborObject.CborByteArray(k.data))
                    .collect(Collectors.toList())));
            resolvedRoot.ifPresent(r -> state.put("r", new CborObject.CborMerkleLink(r)));
            state.put("b", new CborObject.CborList(blocks.stream()
                    .map(CborObject.CborMerkleLink::new)
                    .collect(Collectors.toList())));
            return CborObject.CborMap.build(state);
        }

        static WriterPins fromCbor(Cborable cbor) {
            CborObject.CborMap m = (CborObject.CborMap) cbor;
            Map<ByteArrayWrapper, ChunkMirrorCap> caps = new LinkedHashMap<>();
            for (ChunkMirrorCap cap : m.getList("c", ChunkMirrorCap::fromCbor))
                caps.put(new ByteArrayWrapper(cap.mapKey), cap);
            Set<ByteArrayWrapper> readOnly = m.containsKey("s") ?
                    new HashSet<>(m.getList("s", c -> new ByteArrayWrapper(((CborObject.CborByteArray) c).value))) :
                    new HashSet<>();
            Optional<Cid> root = m.getOptional("r", c -> (Cid) ((CborObject.CborMerkleLink) c).target);
            Set<Cid> blocks = new HashSet<>(m.getList("b", c -> (Cid) ((CborObject.CborMerkleLink) c).target));
            WriterPins pins = new WriterPins(m.getObject("o", PublicKeyHash::fromCbor), m.getObject("w", PublicKeyHash::fromCbor),
                    caps, readOnly, root, blocks);
            if (m.containsKey("d"))
                pins.dataRead.addAll(m.getList("d", c -> new ByteArrayWrapper(((CborObject.CborByteArray) c).value)));
            return pins;
        }
    }
}
