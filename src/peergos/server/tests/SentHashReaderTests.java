package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.sync.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

public class SentHashReaderTests {
    private static final Hasher hasher = Main.initCrypto().hasher;

    /** Like Android's reader: seek and reset hand back a new reader, leaving the one they're called on where it was */
    private static AsyncReader reopening(byte[] data, int from) {
        AsyncReader in = AsyncReader.build(data);
        in.seek(from).join();
        return new AsyncReader() {
            @Override
            public CompletableFuture<Integer> readIntoArray(byte[] res, int offset, int length) {
                return in.readIntoArray(res, offset, length);
            }

            @Override
            public CompletableFuture<AsyncReader> seek(long offset) {
                return Futures.of(reopening(data, (int) offset));
            }

            @Override
            public CompletableFuture<AsyncReader> reset() {
                return Futures.of(reopening(data, 0));
            }

            @Override
            public void close() {}
        };
    }

    /** An upload sniffs the mime type from the start of the file, then resets and reads it all */
    @Test
    public void readsFromTheStartAfterReset() {
        int chunkSize = 1024;
        byte[] data = new byte[3 * chunkSize + 100];
        new Random(1).nextBytes(data);
        HashTreeBuilder sent = new HashTreeBuilder(data.length, chunkSize);
        AsyncReader reader = new SentHashReader(reopening(data, 0), 0, sent, data.length, chunkSize, hasher);

        reader.readIntoArray(new byte[40], 0, 40).join();
        AsyncReader reset = reader.reset().join();
        byte[] read = new byte[data.length];
        int n = reset.readIntoArray(read, 0, read.length).join();

        Assert.assertEquals(data.length, n);
        Assert.assertArrayEquals(data, read);
        HashTree expected = HashTree.build(AsyncReader.build(data), 0, data.length, chunkSize, hasher).join();
        Assert.assertEquals(expected.rootHash, sent.complete(hasher).join().rootHash);
    }

    @Test
    public void readsFromWhereItSeeksBackTo() {
        byte[] data = new byte[500];
        new Random(2).nextBytes(data);
        AsyncReader reader = new SentHashReader(reopening(data, 0), 0, new HashTreeBuilder(data.length, 1024),
                data.length, 1024, hasher);
        reader.readIntoArray(new byte[300], 0, 300).join();
        AsyncReader moved = reader.seek(100).join();
        byte[] read = new byte[400];
        moved.readIntoArray(read, 0, read.length).join();
        Assert.assertArrayEquals(Arrays.copyOfRange(data, 100, 500), read);
    }
}
