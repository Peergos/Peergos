package peergos.shared.user.fs;
import java.util.function.*;
import java.util.logging.*;

import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.random.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

public class FileUploader implements AutoCloseable {
	private static final Logger LOG = Logger.getLogger(FileUploader.class.getName());
    public static void disableLog() {
        LOG.setLevel(Level.OFF);
    }

    private final String name;
    private final long offset, length;
    private final FileProperties props;
    private final Optional<HashTree> hash;
    private final SymmetricKey baseKey;
    private final SymmetricKey dataKey;
    private final long nchunks;
    private final Location parentLocation;
    private final Optional<Bat> parentBat;
    private final SymmetricKey parentparentKey;
    private final ProgressConsumer<Long> monitor;
    private final AsyncReader reader; // resettable input stream
    private final byte[] firstLocation;
    private final Optional<Bat> firstBat;
    private final Supplier<Boolean> isCancelled;
    // uploading through the parent's restricted key, which can't link to the parent
    private final boolean pendingParent;
    private HashTreeBuilder hashBuilder;

    public FileUploader(String name, AsyncReader fileData,
                        int offsetHi, int offsetLow, int lengthHi, int lengthLow,
                        SymmetricKey baseKey,
                        SymmetricKey dataKey,
                        Location parentLocation,
                        Optional<Bat> parentBat,
                        SymmetricKey parentparentKey,
                        ProgressConsumer<Long> monitor,
                        FileProperties fileProperties,
                        Optional<HashTree> hash,
                        byte[] firstLocation,
                        Optional<Bat> firstBat,
                        Supplier<Boolean> isCancelled) {
        this(name, fileData, offsetHi, offsetLow, lengthHi, lengthLow, baseKey, dataKey, parentLocation, parentBat,
                parentparentKey, monitor, fileProperties, hash, firstLocation, firstBat, isCancelled, false);
    }

    public FileUploader(String name, AsyncReader fileData,
                        int offsetHi, int offsetLow, int lengthHi, int lengthLow,
                        SymmetricKey baseKey,
                        SymmetricKey dataKey,
                        Location parentLocation,
                        Optional<Bat> parentBat,
                        SymmetricKey parentparentKey,
                        ProgressConsumer<Long> monitor,
                        FileProperties fileProperties,
                        Optional<HashTree> hash,
                        byte[] firstLocation,
                        Optional<Bat> firstBat,
                        Supplier<Boolean> isCancelled,
                        boolean pendingParent) {
        long length = (lengthLow & 0xFFFFFFFFL) + ((lengthHi & 0xFFFFFFFFL) << 32);
        this.props = fileProperties;
        this.hash = hash;
        if (baseKey == null) baseKey = SymmetricKey.random();

        long offset = (offsetLow & 0xFFFFFFFFL) + ((offsetHi & 0xFFFFFFFFL) << 32);

        // Process and upload chunk by chunk to avoid running out of RAM, in reverse order to build linked list
        int chunkSize = fileProperties.dataChunkSize();
        this.nchunks = length > 0 ? (length + chunkSize - 1) / chunkSize : 1;
        this.name = name;
        this.offset = offset;
        this.length = length;
        this.reader = fileData;
        this.baseKey = baseKey;
        this.dataKey = dataKey;
        this.parentLocation = parentLocation;
        this.parentBat = parentBat;
        this.parentparentKey = parentparentKey;
        this.monitor = monitor;
        this.firstLocation = firstLocation;
        this.firstBat = firstBat;
        this.isCancelled = isCancelled;
        this.pendingParent = pendingParent;
        this.hashBuilder = hash.isEmpty() ? new HashTreeBuilder(length, fileProperties.dataChunkSize()) : null;
    }

    public FileUploader(String name, AsyncReader fileData, long offset, long length,
                        SymmetricKey baseKey, SymmetricKey dataKey, Location parentLocation, Optional<Bat> parentBat,
                        SymmetricKey parentparentKey, ProgressConsumer<Long> monitor, FileProperties fileProperties,
                        Optional<HashTree> hash, byte[] firstLocation, Optional<Bat> firstBat, Supplier<Boolean> isCancelled) {
        this(name, fileData, offset, length, baseKey, dataKey, parentLocation, parentBat, parentparentKey, monitor,
                fileProperties, hash, firstLocation, firstBat, isCancelled, false);
    }

    public FileUploader(String name, AsyncReader fileData, long offset, long length,
                        SymmetricKey baseKey, SymmetricKey dataKey, Location parentLocation, Optional<Bat> parentBat,
                        SymmetricKey parentparentKey, ProgressConsumer<Long> monitor, FileProperties fileProperties,
                        Optional<HashTree> hash, byte[] firstLocation, Optional<Bat> firstBat, Supplier<Boolean> isCancelled,
                        boolean pendingParent) {
        this(name, fileData, (int)(offset >> 32), (int) offset, (int) (length >> 32), (int) length,
                baseKey, dataKey, parentLocation, parentBat, parentparentKey, monitor, fileProperties, hash, firstLocation, firstBat,
                isCancelled, pendingParent);
    }

    private static class AsyncUploadQueue {
        private final LinkedList<CompletableFuture<ChunkUpload>> toUpload = new LinkedList<>();
        private final LinkedList<CompletableFuture<Boolean>> waitingWorkers = new LinkedList<>();
        private final LinkedList<CompletableFuture<ChunkUpload>> waitingUploaders = new LinkedList<>();
        private Throwable failure = null;
        private static final int MAX_QUEUE_SIZE = 10;

        /** No more chunks are coming. Whatever was already encrypted can still be taken, and a
         *  poll after that fails with the reason, as does one already waiting. */
        public synchronized void fail(Throwable t) {
            failure = t;
            while (! waitingUploaders.isEmpty())
                waitingUploaders.poll().completeExceptionally(t);
        }

        public synchronized CompletableFuture<Boolean> add(ChunkUpload chunk) {
            if (! waitingUploaders.isEmpty()) {
                waitingUploaders.poll().complete(chunk);
                return Futures.of(true);
            }
            toUpload.add(Futures.of(chunk));
            if (toUpload.size() < MAX_QUEUE_SIZE) {
                return Futures.of(true);
            }
            CompletableFuture<Boolean> wait = new CompletableFuture<>();
            waitingWorkers.add(wait);
            return wait;
        }

        public synchronized CompletableFuture<ChunkUpload> poll() {
            if (! toUpload.isEmpty()) {
                CompletableFuture<ChunkUpload> res = toUpload.poll();
                if (! waitingWorkers.isEmpty()) {
                    CompletableFuture<Boolean> worker = waitingWorkers.poll();
                    Futures.runAsync(() -> Futures.of(worker.complete(true)));
                }
                return res;
            }
            if (failure != null)
                return Futures.errored(failure);
            CompletableFuture<ChunkUpload> wait = new CompletableFuture<>();
            waitingUploaders.add(wait);
            return wait;
        }
    }

    public CompletableFuture<Snapshot> upload(Snapshot current,
                                              Committer c,
                                              NetworkAccess network,
                                              PublicKeyHash owner,
                                              SigningPrivateKeyAndPublicHash writer,
                                              Optional<BatId> mirrorBat,
                                              SafeRandom random,
                                              Hasher hasher) {
        return uploadFrom(current, c, network, 0, owner, writer, mirrorBat, random, hasher);
    }

    public CompletableFuture<Snapshot> uploadFrom(Snapshot current,
                                                  Committer c,
                                                  NetworkAccess network,
                                                  int startChunkIndex,
                                                  PublicKeyHash owner,
                                                  SigningPrivateKeyAndPublicHash writer,
                                                  Optional<BatId> mirrorBat,
                                                  SafeRandom random,
                                                  Hasher hasher) {
        if (startChunkIndex > 0) hashBuilder = null;
        return reader.seek((long) startChunkIndex * props.dataChunkSize()).thenCompose(seeked -> {
            long t1 = System.currentTimeMillis();

            AsyncUploadQueue queue = new AsyncUploadQueue();
            List<Integer> input = IntStream.range(startChunkIndex, (int) nchunks).mapToObj(i -> Integer.valueOf(i)).collect(Collectors.toList());
            CompletableFuture<Snapshot> res = new CompletableFuture<>();
            Futures.reduceAll(input, true,
                            (p, i) -> Futures.runAsync(() -> encryptChunk(i, owner, writer, mirrorBat, MaybeMultihash.empty(), random, hasher, network.isJavascript())
                                    .thenCompose(queue::add)),
                            (a, b) -> b)
                    // failing the upload from here would let it finish while a chunk it is writing is still
                    // landing, so the upload fails when it next asks for a chunk instead
                    .exceptionally(t -> {
                        queue.fail(t);
                        return true;
                    });
            Futures.reduceAll(input, current,
                            (s, i) -> {
                                // else every already encrypted chunk still uploads first
                                if (isCancelled.get())
                                    throw new IllegalStateException("Upload cancelled!");
                                return queue.poll().thenCompose(chunk -> uploadChunk(s, c, chunk, writer, network, monitor));
                            },
                            (a, b) -> b)
                    .thenApply(x -> {
                        LOG.info("File encryption, upload took: " + (System.currentTimeMillis() - t1) + " mS");
                        return x;
                    }).thenApply(res::complete)
                    .exceptionally(res::completeExceptionally);

            return res;
        });
    }

    private static class ChunkUpload {
        public final LocatedChunk chunk;
        public final CryptreeNode metadata;
        public final List<FragmentWithHash> fragments;

        public ChunkUpload(LocatedChunk chunk, CryptreeNode metadata, List<FragmentWithHash> fragments) {
            this.chunk = chunk;
            this.metadata = metadata;
            this.fragments = fragments;
        }
    }

    public CompletableFuture<ChunkUpload> encryptChunk(
            long chunkIndex,
            PublicKeyHash owner,
            SigningPrivateKeyAndPublicHash writer,
            Optional<BatId> mirrorBat,
            MaybeMultihash ourExistingHash,
            SafeRandom random,
            Hasher hasher,
            boolean isJS) {
        if (isCancelled.get())
            throw new IllegalStateException("Upload cancelled!");
        LOG.info("encrypting chunk: "+chunkIndex + " of "+name);
        long position = chunkIndex * props.dataChunkSize();

        long fileLength = length;
        boolean isLastChunk = fileLength < position + props.dataChunkSize();
        int length =  isLastChunk ? (int)(fileLength -  position) : props.dataChunkSize();
        byte[] data = new byte[length];
        return reader.readIntoArray(data, 0, data.length).thenCompose(b -> b < data.length ?
                Futures.errored(new IllegalStateException(name + " ended " + (data.length - b) + " bytes early")) :
                (hashBuilder == null
                        ? Futures.of(true)
                        : hashBuilder.setChunk((int) chunkIndex, data, hasher))
                .thenCompose(__ -> {
            byte[] nonce = baseKey.createNonce();
            return FileProperties.calculateMapKey(props.streamSecret.get(), firstLocation, firstBat,
                    chunkIndex * props.dataChunkSize(), props.dataChunkSize(), hasher)
                    .thenCompose(mapKeyAndBat -> {
                        Chunk rawChunk = new Chunk(data, dataKey, mapKeyAndBat.left, nonce);
                        LocatedChunk chunk = new LocatedChunk(new Location(owner, writer.publicKeyHash, rawChunk.mapKey()), mapKeyAndBat.right, ourExistingHash, rawChunk);
                        return FileProperties.calculateNextMapKey(props.streamSecret.get(), mapKeyAndBat.left, mapKeyAndBat.right, hasher)
                                .thenCompose(nextMapKeyAndBat -> {
                                    Optional<Bat> nextChunkBat = nextMapKeyAndBat.right;
                                    Location nextChunkLocation = new Location(owner, writer.publicKeyHash, nextMapKeyAndBat.left);
                                    if (! writer.publicKeyHash.equals(chunk.location.writer))
                                        throw new IllegalStateException("Trying to write a chunk to the wrong signing key space!");
                                    RelativeCapability nextChunk = RelativeCapability.buildSubsequentChunk(nextChunkLocation.getMapKey(), nextChunkBat, baseKey);
                                    return CryptreeNode.createFile(chunk.existingHash, chunk.location.writer, baseKey,
                                                    chunk.chunk.key(), chunkIndex % 1024 == 0 ?
                                                            props.withHash(hash.map(t -> t.branch(chunkIndex))) :
                                                            props, chunk.chunk.data(), parentLocation, parentBat, parentparentKey, pendingParent, nextChunk,
                                                    chunk.bat, mirrorBat, random, hasher, isJS)
                                            .thenApply(p -> new ChunkUpload(chunk, p.left, p.right));
                                });
                    });
        }));
    }

    public CompletableFuture<Optional<HashTree>> completeHash(Hasher hasher) {
        if (hashBuilder == null) return Futures.of(Optional.empty());
        return hashBuilder.complete(hasher).thenApply(Optional::of);
    }

    public static CompletableFuture<Snapshot> uploadChunk(Snapshot current,
                                                          Committer committer,
                                                          ChunkUpload file,
                                                          SigningPrivateKeyAndPublicHash writer,
                                                          NetworkAccess network,
                                                          ProgressConsumer<Long> monitor) {
        CryptreeNode metadata = file.metadata;
        LocatedChunk chunk = file.chunk;

        List<Fragment> fragments = file.fragments.stream()
                .filter(f -> !f.isInlined())
                .map(f -> f.fragment)
                .collect(Collectors.toList());
        CappedProgressConsumer progress = new CappedProgressConsumer(monitor, chunk.chunk.length());
        if (fragments.size() < file.fragments.size() || fragments.isEmpty())
            progress.accept((long) chunk.chunk.length());
        LOG.info("Uploading chunk with " + fragments.size() + " fragments to mapkey " + chunk.location.toString() + "\n");
        return IpfsTransaction.call(chunk.location.owner,
                tid -> network.uploadFragments(fragments, chunk.location.owner, writer, progress, tid)
                        .thenCompose(hashes -> network.uploadChunk(current, committer, metadata, chunk.location.owner,
                                chunk.chunk.mapKey(), writer, tid)),
                network.dhtClient);
    }

    public static CompletableFuture<Snapshot> uploadChunk(Snapshot current,
                                                          Committer committer,
                                                          SigningPrivateKeyAndPublicHash writer,
                                                          FileProperties props,
                                                          Location parentLocation,
                                                          Optional<Bat> parentBat,
                                                          SymmetricKey parentparentKey,
                                                          SymmetricKey baseKey,
                                                          LocatedChunk chunk,
                                                          Location nextChunkLocation,
                                                          Optional<Bat> nextChunkBat,
                                                          Optional<SymmetricLinkToSigner> writerLink,
                                                          Optional<BatId> mirrorBat,
                                                          SafeRandom random,
                                                          Hasher hasher,
                                                          NetworkAccess network,
                                                          ProgressConsumer<Long> monitor) {
        CappedProgressConsumer progress = new CappedProgressConsumer(monitor, chunk.chunk.length());
        if (! writer.publicKeyHash.equals(chunk.location.writer))
            throw new IllegalStateException("Trying to write a chunk to the wrong signing key space!");
        RelativeCapability nextChunk = RelativeCapability.buildSubsequentChunk(nextChunkLocation.getMapKey(), nextChunkBat, baseKey);
        return CryptreeNode.createFile(chunk.existingHash, chunk.location.writer, baseKey,
                chunk.chunk.key(), props, chunk.chunk.data(), parentLocation, parentBat, parentparentKey, false, nextChunk,
                chunk.bat, mirrorBat, random, hasher, network.isJavascript())
                .thenCompose(file -> uploadChunk(current, committer, new ChunkUpload(chunk, file.left.withWriterLink(baseKey, writerLink), file.right),
                        writer, network, progress));
    }

    /** Write a chunk through a restricted key, which can only copy the parent link from what it replaces. */
    public static CompletableFuture<Snapshot> uploadRestrictedChunk(Snapshot current,
                                                                    Committer committer,
                                                                    SigningPrivateKeyAndPublicHash writer,
                                                                    FileProperties props,
                                                                    Optional<PaddedCipherText> parentLink,
                                                                    SymmetricKey restrictedKey,
                                                                    LocatedChunk chunk,
                                                                    Location nextChunkLocation,
                                                                    Optional<Bat> nextChunkBat,
                                                                    Optional<SymmetricLinkToSigner> writerLink,
                                                                    Optional<BatId> mirrorBat,
                                                                    SafeRandom random,
                                                                    Hasher hasher,
                                                                    NetworkAccess network,
                                                                    ProgressConsumer<Long> monitor) {
        CappedProgressConsumer progress = new CappedProgressConsumer(monitor, chunk.chunk.length());
        if (! writer.publicKeyHash.equals(chunk.location.writer))
            throw new IllegalStateException("Trying to write a chunk to the wrong signing key space!");
        RelativeCapability nextChunk = RelativeCapability.buildSubsequentChunk(nextChunkLocation.getMapKey(), nextChunkBat, restrictedKey);
        return CryptreeNode.createRestrictedFile(chunk.existingHash, restrictedKey, chunk.chunk.key(), props,
                        chunk.chunk.data(), parentLink, nextChunk, chunk.bat, mirrorBat, random, hasher, network.isJavascript())
                .thenCompose(file -> uploadChunk(current, committer, new ChunkUpload(chunk, file.left.withWriterLink(restrictedKey, writerLink), file.right),
                        writer, network, progress));
    }

    public void close() {
        reader.close();
    }
}
