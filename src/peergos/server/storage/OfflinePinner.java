package peergos.server.storage;

import peergos.server.util.Logging;
import peergos.shared.cbor.*;
import peergos.shared.crypto.hash.*;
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
import java.util.logging.*;
import java.util.stream.*;

/** Keeps every block needed to resolve a set of champ mappings available locally.
 *
 *  All it is told is a writer and the champ keys (with the bat for each value) to keep in that writer's space.
 *  It never sees a key that decrypts anything, so it can't tell which files or directories these are.
 *  Whenever the writer's root moves, it resolves the pointer, WriterData, champ path, value block and the
 *  value's fragments again, and drops any block no longer needed by any mapping.
 */
public class OfflinePinner {
    private static final Logger LOG = Logging.LOG();
    private static final String STATE_FILENAME = "pins.cbor";
    private static final int FRAGMENT_BATCH = 20;

    private final PinnedBlockCache cache;
    private final ContentAddressedStorage storage;
    private final MutablePointers pointers;
    private final Hasher hasher;
    private final Path stateFile;
    private final Map<PublicKeyHash, WriterPins> pins = new LinkedHashMap<>();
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
        load();
    }

    public void start(long refreshPeriodMillis) {
        worker.submit(this::sweepOrphans);
        worker.scheduleWithFixedDelay(this::refreshAll, 0, refreshPeriodMillis, TimeUnit.MILLISECONDS);
    }

    public synchronized void add(PublicKeyHash owner, PublicKeyHash writer, List<ChunkMirrorCap> caps) {
        WriterPins existing = pins.get(writer);
        if (existing != null && ! existing.owner.equals(owner))
            throw new IllegalStateException("Writer " + writer + " is already pinned under a different owner");
        WriterPins p = existing != null ? existing : new WriterPins(owner, writer, new LinkedHashMap<>(), Optional.empty(), new HashSet<>());
        for (ChunkMirrorCap cap : caps)
            p.caps.put(new ByteArrayWrapper(cap.mapKey), cap);
        p.changed();
        pins.put(writer, p);
        persist();
        worker.submit(() -> refresh(p));
    }

    public synchronized boolean remove(PublicKeyHash writer, List<byte[]> mapKeys) {
        WriterPins p = pins.get(writer);
        if (p == null)
            return false;
        for (byte[] mapKey : mapKeys)
            p.caps.remove(new ByteArrayWrapper(mapKey));
        p.changed();
        if (p.caps.isEmpty()) {
            pins.remove(writer);
            persist();
            release(p.blocks);
        } else {
            persist();
            worker.submit(() -> refresh(p));
        }
        return true;
    }

    public synchronized Map<String, Object> status() {
        List<Map<String, Object>> writers = pins.values().stream()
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
        res.put("writers", writers);
        res.put("size", cache.pinned.getTotalSize());
        return res;
    }

    private void refreshAll() {
        List<WriterPins> all;
        synchronized (this) {
            all = new ArrayList<>(pins.values());
        }
        for (WriterPins p : all)
            refresh(p);
    }

    /** Only ever run on the worker thread */
    private void refresh(WriterPins p) {
        List<ChunkMirrorCap> caps;
        long generation;
        Optional<Cid> resolvedRoot;
        synchronized (this) {
            if (pins.get(p.writer) != p)
                return;
            caps = new ArrayList<>(p.caps.values());
            generation = p.generation;
            resolvedRoot = p.resolvedRoot;
        }
        try {
            PointerUpdate pointer = pointers.getPointerTarget(p.owner, p.writer, storage).join();
            Optional<Cid> root = pointer.updated.toOptional().map(m -> (Cid) m);
            if (resolvedRoot.isPresent() && resolvedRoot.equals(root))
                return;
            Set<Cid> needed = resolve(p.owner, p.writer, caps, root);
            synchronized (this) {
                if (pins.get(p.writer) != p) {
                    release(needed); // removed while we were resolving
                    return;
                }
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
            }
            LOG.info("Pinned " + needed.size() + " blocks for " + caps.size() + " mappings in writer " + p.writer);
        } catch (Throwable t) {
            LOG.info("Couldn't refresh offline pins for writer " + p.writer + ": " + t.getMessage());
        }
    }

    private Set<Cid> resolve(PublicKeyHash owner, PublicKeyHash writer, List<ChunkMirrorCap> caps, Optional<Cid> root) {
        Set<Cid> needed = new HashSet<>();
        // the writer's key is needed to verify its pointer
        if (! writer.target.isIdentity())
            pin(owner, writer.target, Optional.empty(), needed);
        if (root.isEmpty())
            return needed;
        byte[] wdBlock = pin(owner, root.get(), Optional.empty(), needed);
        Optional<Cid> champRoot = WriterData.fromCbor(CborObject.fromByteArray(wdBlock)).tree.map(m -> (Cid) m);
        if (champRoot.isEmpty())
            return needed;

        List<Pair<Cid, Optional<BatWithId>>> fragments = new ArrayList<>();
        for (int i = 0; i < caps.size(); i += ContentAddressedStorage.MAX_CHAMP_GETS) {
            List<ChunkMirrorCap> batch = caps.subList(i, Math.min(caps.size(), i + ContentAddressedStorage.MAX_CHAMP_GETS));
            List<byte[]> blocks = storage.getChampLookup(owner, champRoot.get(), batch, Optional.empty()).join();
            for (byte[] block : blocks) {
                Cid c = hasher.hash(block, false).join();
                cache.pinned.put(c, block).join();
                needed.add(c);
                collectFragments(CborObject.fromByteArray(block), fragments);
            }
        }

        List<Pair<Cid, Optional<BatWithId>>> missing = new ArrayList<>();
        for (Pair<Cid, Optional<BatWithId>> f : fragments) {
            if (f.left.isIdentity())
                continue;
            needed.add(f.left);
            if (! cache.pinned.hasBlock(f.left))
                missing.add(f);
        }
        // bats are matched to fragments by index, so don't mix fragments with and without one
        downloadFragments(owner, missing.stream().filter(f -> f.right.isPresent()).collect(Collectors.toList()));
        downloadFragments(owner, missing.stream().filter(f -> f.right.isEmpty()).collect(Collectors.toList()));
        return needed;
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
        Set<Cid> stillNeeded = pins.values().stream()
                .flatMap(p -> p.blocks.stream())
                .collect(Collectors.toSet());
        for (Cid c : candidates)
            if (! stillNeeded.contains(c))
                cache.pinned.delete(c);
    }

    /** Blocks left behind by a crash between pinning a new set and recording it */
    private synchronized void sweepOrphans() {
        try {
            Set<Cid> needed = pins.values().stream()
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
        } catch (Throwable t) {
            LOG.log(Level.WARNING, "Couldn't sweep offline blocks: " + t.getMessage(), t);
        }
    }

    private void load() {
        if (! Files.exists(stateFile))
            return;
        try {
            CborObject.CborMap m = (CborObject.CborMap) CborObject.fromByteArray(Files.readAllBytes(stateFile));
            for (WriterPins p : m.getList("w", WriterPins::fromCbor))
                pins.put(p.writer, p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void persist() {
        try {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("w", new CborObject.CborList(new ArrayList<>(pins.values())));
            Path tmp = stateFile.resolveSibling(STATE_FILENAME + ".tmp");
            Files.write(tmp, CborObject.CborMap.build(state).toByteArray());
            Files.move(tmp, stateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static class WriterPins implements Cborable {
        final PublicKeyHash owner, writer;
        final Map<ByteArrayWrapper, ChunkMirrorCap> caps;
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
                   Optional<Cid> resolvedRoot,
                   Set<Cid> blocks) {
            this.owner = owner;
            this.writer = writer;
            this.caps = caps;
            this.resolvedRoot = resolvedRoot;
            this.blocks = blocks;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("o", owner);
            state.put("w", writer);
            state.put("c", new CborObject.CborList(new ArrayList<>(caps.values())));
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
            Optional<Cid> root = m.getOptional("r", c -> (Cid) ((CborObject.CborMerkleLink) c).target);
            Set<Cid> blocks = new HashSet<>(m.getList("b", c -> (Cid) ((CborObject.CborMerkleLink) c).target));
            return new WriterPins(m.getObject("o", PublicKeyHash::fromCbor), m.getObject("w", PublicKeyHash::fromCbor),
                    caps, root, blocks);
        }
    }
}
