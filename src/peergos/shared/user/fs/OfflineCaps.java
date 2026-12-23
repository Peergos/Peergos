package peergos.shared.user.fs;

import jsinterop.annotations.*;
import peergos.shared.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.bases.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

/** The champ mappings, per writer, that a local server must keep to read a file or folder offline.
 *
 *  This is the subtree itself and the directory chunks of its ancestors. It also includes the
 *  location after the last chunk of each file or folder, so a reader that probes past the end
 *  can resolve it offline too.
 */
@JsType
public class OfflineCaps {
    public final String owner, writer;
    public final String[] caps;

    public OfflineCaps(String owner, String writer, String[] caps) {
        this.owner = owner;
        this.writer = writer;
        this.caps = caps;
    }

    private static final class Chunk {
        final PublicKeyHash owner, writer;
        final byte[] mapKey;
        final Optional<Bat> bat;

        Chunk(AbsoluteCapability cap) {
            this.owner = cap.owner;
            this.writer = cap.writer;
            this.mapKey = cap.getMapKey();
            this.bat = cap.bat;
        }
    }

    /** Per page, as only a browser signing in starts it: owner/writer to hex map key to cap */
    private static Map<String, Map<String, ChunkMirrorCap>> recording = null;
    private static Map<PublicKeyHash, Set<Cid>> recordedFragments = null;

    /** Collects every champ mapping read from now until stopRecording */
    public static synchronized void startRecording() {
        recording = new LinkedHashMap<>();
        recordedFragments = new HashMap<>();
    }

    public static synchronized boolean isRecording() {
        return recording != null;
    }

    /** The data read, as opposed to the cryptree nodes listing it, e.g. every file in a listed folder */
    public static synchronized void recordFragments(PublicKeyHash owner, List<Cid> fragments) {
        if (recordedFragments != null)
            recordedFragments.computeIfAbsent(owner, o -> new LinkedHashSet<>()).addAll(fragments);
    }

    public static synchronized void record(PublicKeyHash owner, PublicKeyHash writer, List<ChunkMirrorCap> caps) {
        if (recording == null)
            return;
        Map<String, ChunkMirrorCap> writerCaps = recording.computeIfAbsent(owner + "/" + writer, k -> new LinkedHashMap<>());
        for (ChunkMirrorCap cap : caps)
            writerCaps.put(ArrayOps.bytesToHex(cap.mapKey), cap);
    }

    /** What was read since startRecording in the identity's own space, with its own writer even if none of its
     *  mappings were. Friends' spaces are left out: a local server keeping them up to date would keep asking for
     *  each friend's writers, which tells the network who our friends are. */
    public static synchronized OfflineLogin stopRecording(UserContext context) {
        Map<String, Map<String, ChunkMirrorCap>> recorded = recording == null ? new LinkedHashMap<>() : recording;
        PublicKeyHash identity = context.signer.publicKeyHash;
        Set<Cid> fragments = recordedFragments == null ?
                Collections.emptySet() :
                recordedFragments.getOrDefault(identity, Collections.emptySet());
        cancelRecording();
        recorded.putIfAbsent(identity + "/" + identity, new LinkedHashMap<>());
        OfflineCaps[] groups = recorded.entrySet().stream()
                .filter(e -> e.getKey().startsWith(identity + "/"))
                .map(e -> {
                    String[] ownerWriter = e.getKey().split("/");
                    return new OfflineCaps(ownerWriter[0], ownerWriter[1],
                            e.getValue().values().stream().map(ChunkMirrorCap::encodeToString).toArray(String[]::new));
                })
                .toArray(OfflineCaps[]::new);
        return new OfflineLogin(identity.toString(), groups,
                fragments.stream().map(Cid::toString).toArray(String[]::new));
    }

    public static synchronized void cancelRecording() {
        recording = null;
        recordedFragments = null;
    }

    /** The writer and champ key that name the pin for this file or folder */
    public static String rootWriter(FileWrapper target) {
        return target.getPointer().capability.writer.toString();
    }

    public static String rootMapKey(FileWrapper target) {
        return Multibase.encode(Multibase.Base.Base58BTC, target.getPointer().capability.getMapKey());
    }

    /**
     * @param parentPath the path of the directory holding target, e.g. /alice/photos
     */
    public static CompletableFuture<List<OfflineCaps>> collect(FileWrapper target, String parentPath, UserContext context) {
        NetworkAccess network = context.network;
        Map<String, Chunk> res = new LinkedHashMap<>();
        return addSubtree(target, res, network)
                .thenCompose(x -> addAncestors(parentPath, res, context))
                .thenCompose(x -> group(res.values(), network.hasher));
    }

    /** By path from the user's root rather than by parent links: a parent link only carries the parent's
     *  parent key, which can't read the base block that locates a directory's further chunks. */
    private static CompletableFuture<Boolean> addAncestors(String parentPath, Map<String, Chunk> res, UserContext context) {
        List<String> names = Arrays.stream(parentPath.split("/"))
                .filter(n -> ! n.isEmpty())
                .collect(Collectors.toList());
        List<String> prefixes = IntStream.range(1, names.size() + 1)
                .mapToObj(i -> "/" + String.join("/", names.subList(0, i)))
                .collect(Collectors.toList());
        return Futures.reduceAll(prefixes, true,
                (b, path) -> context.getByPath(path)
                        .thenCompose(dir -> dir.isPresent() ? addChunks(dir.get(), res, context.network) : Futures.of(true)),
                (a, b) -> a && b);
    }

    private static CompletableFuture<Boolean> addSubtree(FileWrapper f, Map<String, Chunk> res, NetworkAccess network) {
        return addChunks(f, res, network)
                .thenCompose(added -> {
                    if (! added || ! f.isDirectory())
                        return Futures.of(true);
                    return f.getChildren(network.hasher, network)
                            .thenCompose(children -> Futures.reduceAll(children, true,
                                    (b, child) -> addSubtree(child, res, network),
                                    (a, b) -> a && b));
                });
    }

    /** @return false if this file or folder was already included, which also stops a cycle of links */
    private static CompletableFuture<Boolean> addChunks(FileWrapper f, Map<String, Chunk> res, NetworkAccess network) {
        RetrievedCapability first = f.getPointer();
        if (! add(first.capability, res))
            return Futures.of(false);
        FileProperties props = f.getFileProperties();
        if (! f.isDirectory() && ! props.hasSupportedChunkSize())
            return Futures.of(true);
        if (! f.isDirectory() && props.streamSecret.isPresent()) {
            AbsoluteCapability cap = first.capability;
            return FileProperties.calculateSubsequentMapKeys(props.streamSecret.get(), cap.getMapKey(), cap.bat,
                            Math.max(1, props.chunkCount()), network.hasher)
                    .thenApply(labels -> {
                        labels.forEach(l -> add(cap.withMapKey(l.left, l.right), res));
                        return true;
                    });
        }
        return addChunkChain(first, props.streamSecret, f.version, res, network);
    }

    private static CompletableFuture<Boolean> addChunkChain(RetrievedCapability chunk,
                                                            Optional<byte[]> streamSecret,
                                                            Snapshot version,
                                                            Map<String, Chunk> res,
                                                            NetworkAccess network) {
        AbsoluteCapability cap = chunk.capability;
        add(cap, res);
        return chunk.fileAccess.getNextChunkLocation(cap.rBaseKey, streamSecret, cap.getMapKey(), cap.bat, network.hasher)
                .thenCompose(loc -> {
                    AbsoluteCapability nextCap = cap.withMapKey(loc.left, loc.right);
                    if (res.containsKey(key(nextCap)))
                        return Futures.of(true);
                    return chunk.fileAccess.getNextChunk(version, nextCap, network)
                            .thenCompose(next -> {
                                if (next.isPresent())
                                    return addChunkChain(next.get(), streamSecret, version, res, network);
                                add(nextCap, res);
                                return Futures.of(true);
                            });
                });
    }

    private static boolean add(AbsoluteCapability cap, Map<String, Chunk> res) {
        String key = key(cap);
        if (res.containsKey(key))
            return false;
        res.put(key, new Chunk(cap));
        return true;
    }

    private static String key(AbsoluteCapability cap) {
        return cap.owner + "/" + cap.writer + "/" + ArrayOps.bytesToHex(cap.getMapKey());
    }

    private static CompletableFuture<List<OfflineCaps>> group(Collection<Chunk> chunks, Hasher hasher) {
        return Futures.combineAllInOrder(chunks.stream()
                        .map(c -> c.bat.map(b -> b.calculateId(hasher)
                                        .thenApply(id -> Optional.of(new BatWithId(b, id.id))))
                                .orElse(Futures.of(Optional.<BatWithId>empty()))
                                .thenApply(bid -> new Pair<>(c, new ChunkMirrorCap(c.mapKey, bid))))
                        .collect(Collectors.toList()))
                .thenApply(withBats -> {
                    Map<String, List<Pair<Chunk, ChunkMirrorCap>>> byWriter = new LinkedHashMap<>();
                    for (Pair<Chunk, ChunkMirrorCap> p : withBats)
                        byWriter.computeIfAbsent(p.left.owner + "/" + p.left.writer, k -> new ArrayList<>()).add(p);
                    return byWriter.values().stream()
                            .map(l -> new OfflineCaps(l.get(0).left.owner.toString(), l.get(0).left.writer.toString(),
                                    l.stream().map(p -> p.right.encodeToString()).toArray(String[]::new)))
                            .collect(Collectors.toList());
                });
    }
}
