package peergos.shared.user.fs.transaction;

import jsinterop.annotations.JsMethod;
import peergos.shared.NetworkAccess;
import peergos.shared.cbor.CborObject;
import peergos.shared.cbor.Cborable;
import peergos.shared.crypto.SigningPrivateKeyAndPublicHash;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.*;

public class FileUploadTransaction implements Transaction {
    private final long startTimeEpochMillis;
    private final String path, name;
    private final PublicKeyHash owner;
    private final SigningPrivateKeyAndPublicHash writer;
    private final Location firstChunk;
    public final FileProperties props;
    public final Optional<HashTree> hash;
    public final Optional<Bat> firstBat;
    public final SymmetricKey baseKey, dataKey, writeKey;
    private final long size;
    private final byte[] streamSecret;

    public FileUploadTransaction(long startTimeEpochMillis,
                                 String path,
                                 String name,
                                 FileProperties props,
                                 Optional<HashTree> hash,
                                 SigningPrivateKeyAndPublicHash writer,
                                 Location firstChunk,
                                 Optional<Bat> firstBat,
                                 long size,
                                 SymmetricKey baseKey,
                                 SymmetricKey dataKey,
                                 SymmetricKey writeKey,
                                 byte[] streamSecret) {
        this.startTimeEpochMillis = startTimeEpochMillis;
        this.path = path;
        this.name = name;
        this.props = props;
        this.hash = hash;
        this.writer = writer;
        this.firstChunk = firstChunk;
        this.firstBat = firstBat;
        this.size = size;
        this.baseKey = baseKey;
        this.dataKey = dataKey;
        this.writeKey = writeKey;
        this.streamSecret = streamSecret;
        this.owner = firstChunk.owner;
    }

    public boolean isLegacy() {
        return props == null;
    }

    public long size() {
        return size;
    }

    public byte[] streamSecret() {
        return streamSecret;
    }

    public Location getFirstLocation() {
        return firstChunk;
    }

    public PublicKeyHash writer() {
        return writer.publicKeyHash;
    }

    public byte[] firstMapKey() {
        return firstChunk.getMapKey();
    }

    private CompletableFuture<Snapshot> clear(Snapshot version, Committer committer, NetworkAccess networkAccess, Location location) {
        return IpfsTransaction.call(owner,
                tid -> version.withWriter(owner, writer.publicKeyHash, networkAccess)
                        .thenCompose(v -> v.contains(writer.publicKeyHash) ?
                                networkAccess.deleteChunkIfPresent(v, committer, location.owner, writer, location.getMapKey(), tid) :
                                Futures.of(v)), networkAccess.dhtClient);
    }

    public CompletableFuture<Snapshot> clear(Snapshot version, Committer committer, NetworkAccess network, Hasher h) {
        int chunkSize = isLegacy() ? Chunk.LEGACY_SIZE : props.dataChunkSize();
        return Futures.reduceAll(LongStream.range(0, (size + chunkSize - 1)/chunkSize).boxed(),
                        new Pair<>(version, firstChunk),
                        (p, i) -> clear(p.left, committer, network, p.right)
                                .thenCompose(s -> FileProperties.calculateNextMapKey(streamSecret, p.right.getMapKey(), Optional.empty(), h)
                                        .thenApply(mapKey -> new Pair<>(s, firstChunk.withMapKey(mapKey.left)))),
                        (a, b) -> b)
                .thenApply(p -> p.left);
    }

    @JsMethod
    public String getPath() {
        return path;
    }

    @Override
    public String name() {
        return name;
    }

    @JsMethod
    public String targetFilename() {
        // not via a Path, which would trim the name or, on Windows, reject one ending in a space
        String canonical = path.replaceAll("\\\\", "/");
        return canonical.substring(canonical.lastIndexOf("/") + 1);
    }

    /** The path of the folder the upload went into, when it started. */
    public String folderPath() {
        // an older client on Windows recorded the path with backslashes; a name may hold one
        String canonical = path.contains("/") ? path : path.replaceAll("\\\\", "/");
        return canonical.substring(0, Math.max(0, canonical.lastIndexOf("/")));
    }

    @Override
    public long startTimeEpochMillis() {
        return startTimeEpochMillis;
    }

    public LocalDateTime startTime() {
        return LocalDateTime.ofEpochSecond(startTimeEpochMillis / 1000, (int)(startTimeEpochMillis % 1000)* 1_000_000, ZoneOffset.UTC);
    }

    public WritableAbsoluteCapability writeCap() {
        return new WritableAbsoluteCapability(owner, writer.publicKeyHash, firstMapKey(), firstBat, baseKey, writeKey);
    }

    /** Whether the chunks may be a file's rather than an unfinished upload's: a file's link can commit while its
     *  transaction stays open (a cross-owner upload whose second commit was lost, or a client from before link and
     *  close were one commit). Asked of the folder now at the path the upload went to: they are a file's if it lists
     *  the first chunk, and aren't if it is the folder the first chunk names as its parent. Otherwise (that folder
     *  renamed, moved or deleted, or the file moved, whose parent link then names its new folder) they may be while
     *  the folder the first chunk names exists. Without a first chunk, or with its writer gone, nothing is linked; a
     *  legacy transaction, a first chunk without a parent link, or what can't be read, may be.
     */
    public CompletableFuture<Boolean> mayBeLinked(Optional<AbsoluteCapability> atPath, Snapshot version, NetworkAccess network, Hasher hasher) {
        if (isLegacy())
            return Futures.of(true);
        return version.withWriter(owner, writer.publicKeyHash, network)
                .thenCompose(v -> ! v.contains(writer.publicKeyHash) ? Futures.of(false) : network.retrieveMetadata(writeCap(), v)
                        .thenCompose(first -> {
                            if (! first.isPresent())
                                return Futures.of(false);
                            Optional<RelativeCapability> up = first.get().fileAccess.getParentCapability(baseKey);
                            if (! up.isPresent())
                                return Futures.of(true);
                            return (atPath.isPresent() ? lists(atPath.get(), v, network, hasher) : Futures.of(false)).thenCompose(listed -> {
                                if (listed)
                                    return Futures.of(true);
                                if (atPath.isPresent() && Arrays.equals(up.get().getMapKey(), atPath.get().getMapKey()))
                                    return Futures.of(false);
                                // a parent link holds the folder's parent key, which finds the folder but can't list it
                                AbsoluteCapability folder = up.get().toAbsolute(writeCap().readOnly());
                                return network.retrieveMetadata(folder, v).thenApply(Optional::isPresent);
                            });
                        }))
                .exceptionally(t -> true);
    }

    private CompletableFuture<Boolean> lists(AbsoluteCapability folder, Snapshot version, NetworkAccess network, Hasher hasher) {
        return version.withWriter(folder.owner, folder.writer, network)
                .thenCompose(v -> network.retrieveMetadata(folder, v)
                        .thenCompose(dir -> dir.get().fileAccess.getAllChildrenCapabilitiesInSnapshot(v, folder, hasher, network))
                        .thenApply(children -> children.stream()
                                .anyMatch(child -> Arrays.equals(child.cap.getMapKey(), firstMapKey()))));
    }

    @Override
    public CborObject toCbor() {
        Map<String, Cborable> map = new HashMap<>();
        map.put("type", new CborObject.CborString(Type.FILE_UPLOAD.name()));
        map.put("path", new CborObject.CborString(path));
        map.put("startTimeEpochMs", new CborObject.CborLong(startTimeEpochMillis()));
        map.put("owner", owner);
        map.put("writer", writer);
        map.put("baseKey", baseKey);
        map.put("dataKey", dataKey);
        map.put("writeKey", writeKey);
        map.put("props", props);
        firstBat.ifPresent(b -> map.put("firstBat", b));
        map.put("mapKey", new CborObject.CborByteArray(firstChunk.getMapKey()));
        map.put("streamSecret", new CborObject.CborByteArray(streamSecret));
        map.put("size", new CborObject.CborLong(size));
        hash.ifPresent(h -> map.put("hash", h.toCbor()));

        return CborObject.CborMap.build(map);
    }

    static Transaction fromCbor(CborObject.CborMap map, String filename) {
        Type type = Type.valueOf(map.getString("type"));
        boolean isFileUpload = type.equals(Type.FILE_UPLOAD);
        if (!isFileUpload)
            throw new IllegalStateException("Cannot parse transaction: wrong type " + type);

        PublicKeyHash owner = map.getObject("owner", PublicKeyHash::fromCbor);
        SigningPrivateKeyAndPublicHash writer = map.getObject("writer", SigningPrivateKeyAndPublicHash::fromCbor);

        if (! map.containsKey("streamSecret"))
            throw new IllegalStateException("Invalid upload transaction");

        long startTimeEpochMs = map.getLong("startTimeEpochMs");
        String path = map.getString("path");
        long size = map.getLong("size");
        byte[] streamSecrets = map.getByteArray("streamSecret");
        if (! map.containsKey("props")) // legacy transactions have enough information to delete, but not to continue
            return new FileUploadTransaction(
                    startTimeEpochMs,
                    path,
                    filename,
                    null,
                    Optional.empty(),
                    writer,
                    new Location(owner, writer.publicKeyHash, map.getByteArray("mapKey")),
                    null,
                    size,
                    null,
                    null,
                    null,
                    streamSecrets);

        return new FileUploadTransaction(
                startTimeEpochMs,
                path,
                filename,
                map.get("props", FileProperties::fromCbor),
                map.getOptional("hash", HashTree::fromCbor),
                writer,
                new Location(owner, writer.publicKeyHash, map.getByteArray("mapKey")),
                map.getOptional("firstBat", Bat::fromCbor),
                size,
                map.getObject("baseKey", SymmetricKey::fromCbor),
                map.getObject("dataKey", SymmetricKey::fromCbor),
                map.getObject("writeKey", SymmetricKey::fromCbor),
                streamSecrets);
    }
}
