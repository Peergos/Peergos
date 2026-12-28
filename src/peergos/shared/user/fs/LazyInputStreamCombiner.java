package peergos.shared.user.fs;

import peergos.shared.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.*;

public class LazyInputStreamCombiner implements AsyncReader {
    private static final Logger LOG = Logger.getLogger(AsyncReader.class.getName());
    public static void disableLog() {
        LOG.setLevel(Level.OFF);
    }
    private final CommittedWriterData version;
    private final NetworkAccess network;
    private final Crypto crypto;
    private final SymmetricKey baseKey;
    private final ProgressConsumer<Long> monitor;
    private final long totalLength;
    /** This file's chunk size: reading at any other spacing assembles the wrong bytes. */
    private final int chunkSize;
    private final long totalChunks;

    private final byte[] originalChunk;
    private final byte[] originalChunkLocation;
    private final Optional<Bat> originalChunkBat;
    private final Optional<byte[]> streamSecret;
    private final AbsoluteCapability originalNextPointer;

    private final Map<Long, Pair<byte[], AbsoluteCapability>> bufferedChunks = new ConcurrentHashMap<>(); // and next chunk pointer
    private final Map<Long, CompletableFuture<Pair<byte[], AbsoluteCapability>>> inProgress = new ConcurrentHashMap<>();
    /** Metadata of the chunks just past those being fetched, so each can start on its data as soon as it is reached */
    private final Map<Long, CompletableFuture<Optional<CryptreeNode>>> metadataAhead = new ConcurrentHashMap<>();
    private final int nBufferedChunks;
    // how long the last chunk took to arrive, over the number arriving together: where that is quick, more chunks
    // ahead cost nothing, and where it is slow, a seek's chunk would wait behind them
    private volatile long lastChunkMillis = -1;
    private long globalIndex; // index of beginning of current chunk in file
    private byte[] currentChunk;
    private AbsoluteCapability currentNextChunkPointer;
    private int index; // index within current chunk

    public LazyInputStreamCombiner(CommittedWriterData version,
                                   long globalIndex,
                                   byte[] chunk,
                                   Location nextChunkLoc,
                                   Optional<Bat> nextChunkBat,
                                   byte[] originalChunk,
                                   byte[] originalChunkLocation,
                                   Optional<Bat> originalChunkBat,
                                   Optional<byte[]> streamSecret,
                                   Location originalNextChunkPointer,
                                   Optional<Bat> originalNextChunkBat,
                                   NetworkAccess network,
                                   Crypto crypto,
                                   SymmetricKey baseKey,
                                   long totalLength,
                                   int chunkSize,
                                   int nBufferedChunks,
                                   ProgressConsumer<Long> monitor) {
        if (chunk == null)
            throw new IllegalStateException("Null initial chunk!");
        this.version = version;
        this.chunkSize = chunkSize;
        this.network = network;
        this.crypto = crypto;
        this.baseKey = baseKey;
        this.monitor = monitor;
        this.totalLength = totalLength;
        this.totalChunks = (totalLength + chunkSize - 1) / chunkSize;
        this.originalChunk = originalChunk;
        this.originalChunkLocation = originalChunkLocation;
        this.originalChunkBat = originalChunkBat;
        this.streamSecret = streamSecret;
        this.originalNextPointer = AbsoluteCapability.build(originalNextChunkPointer, originalNextChunkBat, baseKey);
        this.globalIndex = globalIndex;
        this.currentChunk = chunk;
        this.currentNextChunkPointer = AbsoluteCapability.build(nextChunkLoc, nextChunkBat, baseKey);
        bufferedChunks.put(globalIndex, new Pair<>(chunk, this.currentNextChunkPointer));
        this.index = 0;
        this.nBufferedChunks = nBufferedChunks;
    }

    private void prefetch(int nChunks) {
        ForkJoinPool.commonPool().execute(() -> syncPrefetch(nChunks));
    }

    private void syncPrefetch(int nChunks) {
        if (streamSecret.isEmpty()) // can only parallelise download in non legacy files
            return;

        long globalIndexCopy = globalIndex;
        if (globalIndexCopy + chunkSize > totalLength)
            return;

        // always keep the next nChunks on their way, rather than waiting for a batch to drain
        int count = (int) Math.min(nChunks, (totalLength - globalIndexCopy - 1) / chunkSize);
        Pair<byte[], AbsoluteCapability> current = bufferedChunks.get(globalIndexCopy);
        if (count <= 0 || current == null)
            return;
        int ahead = (int) Math.min(2L * count, (totalLength - globalIndexCopy - 1) / chunkSize);
        metadataAhead.keySet().removeIf(offset -> offset <= globalIndexCopy || offset > globalIndexCopy + (long) ahead * chunkSize);
        FileProperties.calculateSubsequentMapKeys(streamSecret.get(), current.right.getMapKey(), current.right.bat, ahead - 1, crypto.hasher)
                .thenAccept(mapKeys -> {
                    parallelChunksDownload(count, globalIndexCopy, mapKeys, current.right);
                    for (int i = count + 1; i <= ahead; i++) {
                        long chunkOffset = globalIndexCopy + (long) i * chunkSize;
                        CompletableFuture<Optional<CryptreeNode>> found = new CompletableFuture<>();
                        if (inProgress.containsKey(chunkOffset) || bufferedChunks.containsKey(chunkOffset) || metadataAhead.putIfAbsent(chunkOffset, found) != null)
                            continue;
                        Pair<byte[], Optional<Bat>> mapKey = mapKeys.get(i - 1);
                        // not within a computeIfAbsent: an answer that comes at once can run our next read, which takes from this map
                        Futures.asyncExceptionally(() -> network.getMetadata(version, current.right.withMapKey(mapKey.left, mapKey.right)),
                                t -> Futures.of(Optional.<CryptreeNode>empty())).thenAccept(found::complete);
                    }
                });
    }

    private void parallelChunksDownload(int finalCount,
                                        long lastBufferedChunk,
                                        List<Pair<byte[], Optional<Bat>>> mapKeys,
                                        AbsoluteCapability nextChunkCap) {
        for (int i=1; i < finalCount + 1; i++) {
            long lastChunkLen = totalLength % chunkSize;
            int size = lastBufferedChunk / chunkSize + i < totalChunks - 1 ? chunkSize : (int) (lastChunkLen == 0 ? chunkSize : lastChunkLen);
            Pair<byte[], Optional<Bat>> mapKey = mapKeys.get(i - 1);
            long chunkOffset = lastBufferedChunk + (i * chunkSize);
            if (inProgress.containsKey(chunkOffset) || bufferedChunks.containsKey(chunkOffset))
                continue;

//            LOG.info("Submitting chunk download " + (chunkOffset / chunkSize));
            ForkJoinPool.commonPool().execute(() -> getChunk(nextChunkCap.withMapKey(mapKey.left, mapKey.right), chunkOffset, size));
        }
    }

    private CompletableFuture<Pair<byte[], AbsoluteCapability>> getChunk(AbsoluteCapability cap, long chunkOffset, int len) {
        Pair<byte[], AbsoluteCapability> existing = bufferedChunks.get(chunkOffset);
        if (existing != null)
            return Futures.of(existing);
        CompletableFuture<Pair<byte[], AbsoluteCapability>> pending = inProgress.putIfAbsent(chunkOffset, new CompletableFuture<>());
        if (pending != null)
            return pending;
        // it may have arrived between those two checks
        Pair<byte[], AbsoluteCapability> arrived = bufferedChunks.get(chunkOffset);
        if (arrived != null) {
            CompletableFuture<Pair<byte[], AbsoluteCapability>> ours = inProgress.remove(chunkOffset);
            if (ours != null)
                ours.complete(arrived);
            return Futures.of(arrived);
        }
        int arrivingAtStart = inProgress.size();

//        LOG.info("Downloading chunk " + (chunkOffset / chunkSize));
        long start = System.currentTimeMillis();
        CompletableFuture<Optional<CryptreeNode>> ahead = metadataAhead.remove(chunkOffset);
        CompletableFuture<CryptreeNode> metadata = ahead == null ?
                getSubsequentMetadata(cap, 0) :
                Futures.asyncExceptionally(() -> ahead, t -> Futures.of(Optional.<CryptreeNode>empty()))
                        .thenCompose(found -> metadataOf(found, cap));
        return metadata
                .thenCompose(access -> getChunk(access, cap.getMapKey(), cap.bat, len))
                .thenApply(p -> {
                    lastChunkMillis = (System.currentTimeMillis() - start) / Math.max(1, Math.max(arrivingAtStart, inProgress.size()));
                    Pair<byte[], AbsoluteCapability> res = new Pair<>(p.left, p.right);
                    bufferedChunks.put(chunkOffset, res);
                    CompletableFuture<Pair<byte[], AbsoluteCapability>> fut = inProgress.remove(chunkOffset);
                    if (fut != null)
                        fut.complete(res);
//                    LOG.info("Completed chunk " + (chunkOffset / chunkSize));
                    return res;
                }).exceptionally(t -> {
                    CompletableFuture<Pair<byte[], AbsoluteCapability>> fut = inProgress.remove(chunkOffset);
                    if (fut != null)
                        fut.completeExceptionally(t);
                    throw new RuntimeException(t);
                });
    }

    private CompletableFuture<CryptreeNode> metadataOf(Optional<CryptreeNode> found, AbsoluteCapability cap) {
        if (found.isPresent())
            return Futures.of(found.get());
        return getSubsequentMetadata(cap, 0);
    }

    private CompletableFuture<Pair<byte[], AbsoluteCapability>> getChunk(CryptreeNode access, byte[] chunkLocation, Optional<Bat> bat, int truncateTo) {
        if (access.isDirectory())
                throw new IllegalStateException("File linked to a directory for its next chunk!");
        return access.retriever(baseKey, streamSecret, chunkLocation, bat, crypto.hasher)
                .thenCompose(retriever -> {
                    return access.getNextChunkLocation(baseKey, streamSecret, chunkLocation, bat, crypto.hasher)
                            .thenCompose(mapKeyAndBat -> {
                                AbsoluteCapability newNextChunkPointer = originalNextPointer.withMapKey(mapKeyAndBat.left, mapKeyAndBat.right);
                                return retriever.getChunk(version, network, crypto, 0, truncateTo, chunkSize,
                                                originalNextPointer.withMapKey(chunkLocation, bat), streamSecret, access.committedHash(), monitor)
                                        .thenApply(x -> {
                                            byte[] nextData = x.get().chunk.data();
                                            return new Pair<>(nextData, newNextChunkPointer);
                                        });
                            });
                });
    }

    private CompletableFuture<CryptreeNode> getSubsequentMetadata(AbsoluteCapability nextCap, long chunks) {
        if (nextCap == null) {
            CompletableFuture<CryptreeNode> err = new CompletableFuture<>();
            err.completeExceptionally(new EOFException());
            return err;
        }

        return network.getMetadata(version, nextCap)
                .thenCompose(meta -> {
                    if (!meta.isPresent()) {
                        CompletableFuture<CryptreeNode> err = new CompletableFuture<>();
                        err.completeExceptionally(new EOFException());
                        return err;
                    }
                    return CompletableFuture.completedFuture(meta.get());
                }).thenCompose(access -> {
                    if (chunks == 0)
                        return CompletableFuture.completedFuture(access);
                    return access.getNextChunkLocation(baseKey, streamSecret, nextCap.getMapKey(), nextCap.bat, crypto.hasher)
                            .thenCompose(mapKeyAndBat -> {
                                AbsoluteCapability newNextCap = nextCap.withMapKey(mapKeyAndBat.left, mapKeyAndBat.right);
                                return getSubsequentMetadata(newNextCap, chunks - 1);
                            });
                });
    }

    private CompletableFuture<AsyncReader> skip(long skip) {
        long available = bytesReady();

        if (skip <= available) {
            index += (int) skip;
            return CompletableFuture.completedFuture(this);
        }

        long toRead = Math.min(available, skip);

        long toSkipAfterThisChunk = skip - toRead;
            // skip through the cryptree nodes without downloading the data
            long finalOffset = index + globalIndex + skip;
            long finalInternalIndex = finalOffset % chunkSize;
            long startOfTargetChunk = finalOffset - finalInternalIndex;
            long chunksToSkip = toSkipAfterThisChunk / chunkSize;
            int truncateTo = (int) Math.min(chunkSize, totalLength - startOfTargetChunk);
            // short circuit for files in the new deterministic (but still secret) format
            if (streamSecret.isPresent()) {
                return FileProperties.calculateMapKey(streamSecret.get(), originalChunkLocation, originalChunkBat,
                        finalOffset, chunkSize, crypto.hasher)
                        .thenCompose(targetChunkLocation -> {
                            AbsoluteCapability targetPointer = nextChunkPointer().withMapKey(targetChunkLocation.left, targetChunkLocation.right);
                            // through the buffer, so a chunk read or prefetched already isn't downloaded again
                            return getChunk(targetPointer, startOfTargetChunk, truncateTo)
                                    .thenCompose(p -> {
                                        updateState(0, startOfTargetChunk, p.left, p.right);
                                        return skip(finalInternalIndex);});
                        });
            }
            return getSubsequentMetadata(nextChunkPointer(), chunksToSkip)
                    .thenCompose(access -> getChunk(access, nextChunkPointer().getMapKey(), nextChunkPointer().bat, truncateTo))
                    .thenCompose(p -> {
                        updateState(0, startOfTargetChunk, p.left, p.right);
                        return skip(finalInternalIndex);
                    });
    }

    @Override
    public CompletableFuture<AsyncReader> seekJS(int hi32, int low32) {
        long seek = ((long) (hi32) << 32) | (low32 & 0xFFFFFFFFL);

        if (totalLength < seek)
            throw new IllegalStateException("Cannot seek to position "+ seek + " in file of length " + totalLength);
        long globalOffset = globalIndex + index;
        if (seek > globalOffset)
            return skip(seek - globalOffset);
        return reset().thenCompose(x -> ((LazyInputStreamCombiner)x).skip(seek));
    }

    private AbsoluteCapability nextChunkPointer() {
        return bufferedChunks.get(globalIndex).right;
    }

    private synchronized int bytesReady() {
        return currentChunk.length - index;
    }

    public void close() {}

    private void resetBuffer() {
        bufferedChunks.put(0L, new Pair<>(originalChunk, originalNextPointer));
    }

    public synchronized CompletableFuture<AsyncReader> reset() {
        resetBuffer();
        this.globalIndex = 0;
        this.currentChunk = originalChunk;
        this.currentNextChunkPointer = originalNextPointer;
        this.index = 0;
        return CompletableFuture.completedFuture(this);
    }

    /**
     *
     * @param res array to store data in
     * @param offset initial index to store data in res
     * @param length number of bytes to read
     * @return number of bytes read
     */
    public CompletableFuture<Integer> readIntoArray(byte[] res, int offset, int length) {
        int available = bytesReady();
        int toRead = Math.min(available, length);
        synchronized (this) {
            System.arraycopy(currentChunk, index, res, offset, toRead);
            index += toRead;
        }
        long globalOffset = globalIndex + index;

        // fast until a chunk shows otherwise, as most of a download's start was spent finding out
        boolean fastLink = lastChunkMillis < 1000;
        prefetch(Math.min(fastLink ? 8 : 2, nBufferedChunks));

        if (available >= length) // we are done
            return CompletableFuture.completedFuture(length);
        if (globalOffset > totalLength) {
            CompletableFuture<Integer> err=  new CompletableFuture<>();
            err.completeExceptionally(new EOFException());
            return err;
        }
        int nextChunkSize = totalLength - globalOffset > chunkSize ?
                chunkSize :
                (int) (totalLength - globalOffset);
        long nextChunk = globalIndex + chunkSize;
        return getChunk(nextChunkPointer(), nextChunk, nextChunkSize).thenCompose(current -> {
            index = 0;
            globalIndex = nextChunk;
            currentChunk = current.left;
            currentNextChunkPointer = current.right;
            ensureBufferWithinLimit();
            return this.readIntoArray(res, offset + toRead, length - toRead).thenApply(bytesRead -> bytesRead + toRead);
        });
    }

    private void ensureBufferWithinLimit() {
        if (bufferedChunks.size() > nBufferedChunks) {
            List<Long> sorted = bufferedChunks.keySet().stream()
                    .sorted()
                    .collect(Collectors.toList());
            long first = sorted.get(0);
            if (first < globalIndex)
                bufferedChunks.remove(first);
            else {
                long last = sorted.get(sorted.size() - 1);
                if (last > globalIndex)
                    bufferedChunks.remove(last);
            }
        }
    }

    private synchronized void updateState(int index,
                                          long globalIndex,
                                          byte[] chunk,
                                          AbsoluteCapability nextChunkPointer) {
        this.index = index;
        this.globalIndex = globalIndex;
        this.currentChunk = chunk;
        this.currentNextChunkPointer = nextChunkPointer;
        bufferedChunks.put(globalIndex, new Pair<>(chunk, nextChunkPointer));
        // a seek can leave any number of chunks behind, so all of those over the limit go
        for (int i = bufferedChunks.size(); i > nBufferedChunks; i--)
            ensureBufferWithinLimit();
    }
}
