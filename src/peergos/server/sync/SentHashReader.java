package peergos.server.sync;

import peergos.shared.crypto.hash.Hasher;
import peergos.shared.user.fs.AsyncReader;
import peergos.shared.user.fs.HashTree;
import peergos.shared.user.fs.HashTreeBuilder;
import peergos.shared.util.Futures;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;

/** Hashes each whole chunk of a file an upload reads through it, as it reads it, so that a file changed while it is
 *  read is labelled with the hash of what was sent rather than of what was scanned.
 */
public class SentHashReader implements AsyncReader {
    // a reader's seek and reset may return a new reader rather than moving the one they're called on, as Android's do
    private AsyncReader in;
    private final HashTreeBuilder hashes;
    private final long size;
    private final int chunkSize;
    private final Hasher hasher;
    private final byte[] chunk;
    private long pos;
    // how much of the chunk at pos has been read, or -1 if it was read from part way, which can't be hashed
    private int filled;

    public SentHashReader(AsyncReader in, long offset, HashTreeBuilder hashes, long size, int chunkSize, Hasher hasher) {
        this.in = in;
        this.hashes = hashes;
        this.size = size;
        this.chunkSize = chunkSize;
        this.hasher = hasher;
        this.chunk = new byte[(int) Math.min(chunkSize, Math.max(size, 1))];
        moveTo(offset);
    }

    /** The hash of what was read, taking that of any chunk not read in full from unsent, of a file of the same size */
    public static CompletableFuture<HashTree> sentHash(HashTreeBuilder hashes, HashTree unsent, Hasher hasher) {
        hashes.keep(unsent);
        return hashes.complete(hasher)
                .thenApply(sent -> sent.rootHash.equals(unsent.rootHash) ? unsent : sent);
    }

    private void moveTo(long offset) {
        pos = offset;
        filled = offset % chunkSize == 0 ? 0 : -1;
    }

    @Override
    public CompletableFuture<Integer> readIntoArray(byte[] res, int offset, int length) {
        return in.readIntoArray(res, offset, length)
                .thenCompose(read -> consume(res, offset, Math.max(read, 0)).thenApply(x -> read));
    }

    private synchronized CompletableFuture<Boolean> consume(byte[] src, int off, int n) {
        CompletableFuture<Boolean> done = Futures.of(true);
        while (n > 0) {
            long chunkEnd = Math.min((pos / chunkSize + 1) * chunkSize, size);
            int take = (int) Math.min(n, chunkEnd - pos);
            if (take <= 0)
                break;
            if (filled >= 0) {
                System.arraycopy(src, off, chunk, filled, take);
                filled += take;
            }
            pos += take;
            off += take;
            n -= take;
            if (pos == chunkEnd) {
                if (filled >= 0) {
                    int index = (int) ((pos - 1) / chunkSize);
                    byte[] data = Arrays.copyOf(chunk, filled);
                    done = done.thenCompose(x -> hashes.setChunk(index, data, hasher));
                }
                filled = 0;
            }
        }
        return done;
    }

    @Override
    public CompletableFuture<AsyncReader> seekJS(int high32, int low32) {
        return seek(((long) high32 << 32) | (low32 & 0xFFFFFFFFL));
    }

    @Override
    public synchronized CompletableFuture<AsyncReader> seek(long offset) {
        moveTo(offset);
        return in.seek(offset).thenApply(this::replace);
    }

    @Override
    public synchronized CompletableFuture<AsyncReader> reset() {
        moveTo(0);
        return in.reset().thenApply(this::replace);
    }

    private synchronized AsyncReader replace(AsyncReader moved) {
        if (moved != in) {
            in.close();
            in = moved;
        }
        return this;
    }

    @Override
    public void close() {
        in.close();
    }
}
