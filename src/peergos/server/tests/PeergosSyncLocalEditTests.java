package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.sync.*;
import peergos.server.util.*;
import peergos.server.crypto.hash.ScryptJava;
import peergos.shared.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** A large file that is only ever edited on one device must never produce a conflict copy */
public class PeergosSyncLocalEditTests {
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    private static UserService service;
    private static final Crypto crypto = Main.initCrypto();
    private final Random random = new Random(7);
    private static final int CHUNK = Chunk.LEGACY_SIZE;
    private static final String NAME = "big.bin";

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    private UserContext signIn(String username) {
        NetworkAccess network = NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
        return PeergosNetworkUtils.ensureSignedUp(username, "password", network, crypto);
    }

    /** Runs an action once, when an upload has read past a given offset of the file */
    static class EditingLocalFS extends LocalFileSystem {
        volatile long triggerAt = -1;
        volatile Runnable onRead = null;

        EditingLocalFS(Path root) {
            super(root, crypto.hasher);
        }

        @Override
        public AsyncReader getBytes(Path p, long fileOffset) throws IOException {
            AsyncReader in = super.getBytes(p, fileOffset);
            AtomicLong pos = new AtomicLong(fileOffset);
            AtomicBoolean fired = new AtomicBoolean(false);
            return new AsyncReader() {
                @Override
                public CompletableFuture<Integer> readIntoArray(byte[] res, int offset, int length) {
                    return in.readIntoArray(res, offset, length).thenApply(r -> {
                        long now = pos.addAndGet(Math.max(r, 0));
                        Runnable action = onRead;
                        if (action != null && triggerAt >= 0 && now >= triggerAt && fired.compareAndSet(false, true)) {
                            onRead = null;
                            action.run();
                        }
                        return r;
                    });
                }

                @Override
                public CompletableFuture<AsyncReader> seek(long offset) {
                    pos.set(offset);
                    return in.seek(offset).thenApply(x -> this);
                }

                @Override
                public CompletableFuture<AsyncReader> reset() {
                    pos.set(0);
                    return in.reset().thenApply(x -> this);
                }

                @Override
                public void close() {
                    in.close();
                }
            };
        }
    }

    private static void sync(SyncFilesystem local, PeergosSyncFS remote, SyncState state, Supplier<Boolean> cancelled) throws Exception {
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, cancelled, DirectorySync::log);
    }

    private static void sync(SyncFilesystem local, PeergosSyncFS remote, SyncState state) throws Exception {
        sync(local, remote, state, () -> false);
    }

    /** Overwrites len bytes at offset in place, as an app editing the file would, and moves its modification time on */
    private static byte[] edit(Path file, byte[] current, long offset, int len, Random r) {
        byte[] next = current.clone();
        byte[] patch = new byte[len];
        r.nextBytes(patch);
        System.arraycopy(patch, 0, next, (int) offset, len);
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
            raf.seek(offset);
            raf.write(patch);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        bumpModtime(file);
        return next;
    }

    private static final AtomicLong clock = new AtomicLong(System.currentTimeMillis() / 1000 * 1000);

    private static void bumpModtime(Path file) {
        try {
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(clock.addAndGet(2_000)));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static List<String> conflicts(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.contains("[conflict-")).collect(Collectors.toList());
        }
    }

    private static List<String> remoteConflicts(UserContext context, Path remoteRoot) {
        return context.getByPath(remoteRoot).join().get().getChildren(context.crypto.hasher, context.network).join().stream()
                .map(FileWrapper::getName)
                .filter(n -> n.contains("[conflict-"))
                .collect(Collectors.toList());
    }

    private static byte[] remoteBytes(UserContext context, Path remoteRoot) throws Exception {
        FileWrapper f = context.getByPath(remoteRoot.resolve(NAME)).join().get();
        return Serialize.readFully(f.getInputStream(context.network, crypto, x -> {}).join(), f.getSize()).join();
    }

    /** Whether the hash the remote file claims is the hash of its bytes */
    private static boolean remoteHashHonest(UserContext context, Path remoteRoot, Path scratch) throws Exception {
        byte[] bytes = remoteBytes(context, remoteRoot);
        Path tmp = scratch.resolve("check-" + System.nanoTime());
        Files.write(tmp, bytes);
        FileWrapper f = context.getByPath(remoteRoot.resolve(NAME)).join().get();
        HashTree actual = ScryptJava.hashFile(tmp, crypto.hasher, bytes.length, f.getFileProperties().chunkSize);
        Files.delete(tmp);
        return f.getFileProperties().treeHash.get().rootHash.equals(actual.rootHash);
    }

    class Setup {
        UserContext context;
        Path remoteRoot;
        PeergosSyncFS remote1, remote2;
        Path base1, base2;
        EditingLocalFS local1;
        LocalFileSystem local2;
        SyncState state1 = new JdbcTreeState(":memory:"), state2 = new JdbcTreeState(":memory:");

        Setup(String prefix) throws Exception {
            context = signIn(prefix + Math.abs(random.nextInt() % 1_000_000));
            context.getUserRoot().join().mkdir("sync", context.network, false, context.mirrorBatId(), crypto).join();
            remoteRoot = PathUtil.get(context.username, "sync");
            LinkProperties link = context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false).join();
            remote1 = DirectorySync.buildRemote(link.toLinkString(context.signer.publicKeyHash), context.network, crypto);
            remote2 = DirectorySync.buildRemote(link.toLinkString(context.signer.publicKeyHash), context.network, crypto);
            base1 = Files.createTempDirectory("peergos-sync");
            base2 = Files.createTempDirectory("peergos-sync");
            local1 = new EditingLocalFS(base1);
            local2 = new LocalFileSystem(base2, crypto.hasher);
        }

        void assertClean(byte[] expected) throws Exception {
            Assert.assertEquals("local1 conflicts", List.of(), conflicts(base1));
            Assert.assertEquals("local2 conflicts", List.of(), conflicts(base2));
            Assert.assertEquals("remote conflicts", List.of(), remoteConflicts(context, remoteRoot));
            Assert.assertArrayEquals("remote content", expected, remoteBytes(context, remoteRoot));
            Assert.assertArrayEquals("device 2 content", expected, Files.readAllBytes(base2.resolve(NAME)));
            assertRemoteHashHonest();
        }

        void assertRemoteHashHonest() throws Exception {
            Assert.assertTrue("remote hash matches its bytes", remoteHashHonest(context, remoteRoot, base2.getParent()));
        }

        void settle(byte[] expected) throws Exception {
            for (int i = 0; i < 3; i++) {
                sync(local1, remote1, state1);
                sync(local2, remote2, state2);
            }
            assertClean(expected);
        }

        /** Starts an upload of the file's current changes and stops it once it has read past offset */
        void interruptUpload(long offset) throws Exception {
            AtomicBoolean stop = new AtomicBoolean(false);
            local1.triggerAt = offset;
            local1.onRead = () -> stop.set(true);
            try {
                sync(local1, remote1, state1, stop::get);
                Assert.fail("The upload was not interrupted");
            } catch (Exception expected) {}
            Assert.assertFalse(state1.getInProgressCopies().isEmpty());
        }
    }

    private byte[] initial(Setup s, boolean syncFirst) throws Exception {
        byte[] data = new byte[10 * CHUNK + 1234];
        random.nextBytes(data);
        Files.write(s.base1.resolve(NAME), data);
        bumpModtime(s.base1.resolve(NAME));
        if (syncFirst) {
            sync(s.local1, s.remote1, s.state1);
            sync(s.local2, s.remote2, s.state2);
        }
        return data;
    }

    /** An edit to a part of a new file its upload hasn't read yet must not leave it under the scanned hash */
    @Test
    public void editAheadOfNewFileUpload() throws Exception {
        Setup s = new Setup("efu");
        sync(s.local1, s.remote1, s.state1);
        byte[][] current = {initial(s, false)};
        s.local1.triggerAt = CHUNK / 2;
        s.local1.onRead = () -> current[0] = edit(s.base1.resolve(NAME), current[0], 9L * CHUNK + 10, 100, random);
        sync(s.local1, s.remote1, s.state1);
        s.assertRemoteHashHonest();
        s.settle(current[0]);
    }

    /** An edit to a changed chunk the upload of an earlier edit hasn't read yet must not leave it under the scanned hash */
    @Test
    public void editAheadOfOverwrite() throws Exception {
        Setup s = new Setup("eao");
        byte[] data = initial(s, true);
        byte[][] current = {edit(s.base1.resolve(NAME), data, 1L * CHUNK, 100, random)};
        current[0] = edit(s.base1.resolve(NAME), current[0], 8L * CHUNK, 100, random);
        s.local1.triggerAt = 1L * CHUNK + 100;
        s.local1.onRead = () -> current[0] = edit(s.base1.resolve(NAME), current[0], 8L * CHUNK + 500, 100, random);
        sync(s.local1, s.remote1, s.state1);
        s.assertRemoteHashHonest();
        s.settle(current[0]);
    }

    /** A resumed upload, after which the file is edited again before the same pass scans it, must not be a conflict */
    @Test
    public void editAfterResumedOverwrite() throws Exception {
        Setup s = new Setup("ero");
        byte[] data = initial(s, true);
        byte[][] current = {edit(s.base1.resolve(NAME), data, 9L * CHUNK, 100, random)};
        s.interruptUpload(9L * CHUNK + 50);
        s.local1.triggerAt = 9L * CHUNK + 100;
        s.local1.onRead = () -> current[0] = edit(s.base1.resolve(NAME), current[0], 3L * CHUNK, 100, random);
        sync(s.local1, s.remote1, s.state1);
        Assert.assertEquals("local1 conflicts", List.of(), conflicts(s.base1));
        s.settle(current[0]);
    }

    /** An interrupted upload, of a file edited before the resume and again during it, must not be a conflict, nor
     *  leave the remote under a hash its bytes don't have */
    @Test
    public void editsAroundInterruptedOverwrite() throws Exception {
        Setup s = new Setup("eio");
        byte[] data = initial(s, true);
        byte[][] current = {edit(s.base1.resolve(NAME), data, 0, 100, random)};
        current[0] = edit(s.base1.resolve(NAME), current[0], 9L * CHUNK, 100, random);
        s.interruptUpload(9L * CHUNK + 50);
        current[0] = edit(s.base1.resolve(NAME), current[0], 5L * CHUNK, 100, random);
        s.local1.triggerAt = 2L * CHUNK;
        s.local1.onRead = () -> current[0] = edit(s.base1.resolve(NAME), current[0], 7L * CHUNK, 100, random);
        sync(s.local1, s.remote1, s.state1);
        Assert.assertEquals("local1 conflicts", List.of(), conflicts(s.base1));
        s.settle(current[0]);
    }

    /** Sets the file's length, filling any growth with random bytes, and moves its modification time on */
    private static byte[] resize(Path file, byte[] current, long length, Random r) {
        byte[] next = Arrays.copyOf(current, (int) length);
        if (length > current.length) {
            byte[] extra = new byte[(int) length - current.length];
            r.nextBytes(extra);
            System.arraycopy(extra, 0, next, current.length, extra.length);
        }
        try {
            Files.write(file, next);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        bumpModtime(file);
        return next;
    }

    /** A new file's upload stops after writing 4 chunks, and the file is changed before the next pass resumes it: the
     *  resume carries on from the chunks written, writing again only those that changed, under the hash of what was
     *  uploaded */
    private void changeAfterInterruptedNewFileUpload(String prefix, java.util.function.BiFunction<Path, byte[], byte[]> change) throws Exception {
        Setup s = new Setup(prefix);
        sync(s.local1, s.remote1, s.state1);
        byte[][] current = {initial(s, false)};
        s.interruptUpload(5L * CHUNK + 50);
        current[0] = change.apply(s.base1.resolve(NAME), current[0]);
        List<String> log = new ArrayList<>();
        DirectorySync.syncDir(s.local1, s.remote1, true, true, null, null, s.state1, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, m -> {
                    log.add(m);
                    DirectorySync.log(m);
                });
        Assert.assertTrue(log.toString(), log.stream().noneMatch(m -> m.contains("abandoning")));
        Assert.assertTrue(log.toString(), log.stream().noneMatch(m -> m.contains("Sync Remote: Copying " + NAME)));
        Assert.assertArrayEquals("remote content after the resume", current[0], remoteBytes(s.context, s.remoteRoot));
        s.assertRemoteHashHonest();
        s.settle(current[0]);
    }

    @Test
    public void editPastAnInterruptedNewFileUpload() throws Exception {
        changeAfterInterruptedNewFileUpload("enf", (f, d) -> edit(f, d, 9L * CHUNK, 100, random));
    }

    @Test
    public void editInWhatAnInterruptedNewFileUploadWrote() throws Exception {
        changeAfterInterruptedNewFileUpload("enw", (f, d) -> edit(f, d, 1L * CHUNK + 10, 100, random));
    }

    @Test
    public void growAfterAnInterruptedNewFileUpload() throws Exception {
        changeAfterInterruptedNewFileUpload("eng", (f, d) -> resize(f, d, d.length + 3L * CHUNK / 2, random));
    }

    @Test
    public void shrinkPastWhatAnInterruptedNewFileUploadWrote() throws Exception {
        changeAfterInterruptedNewFileUpload("ens", (f, d) -> resize(f, d, 7L * CHUNK + 333, random));
    }

    @Test
    public void shrinkIntoWhatAnInterruptedNewFileUploadWrote() throws Exception {
        changeAfterInterruptedNewFileUpload("eni", (f, d) -> resize(f, d, 2L * CHUNK + CHUNK / 2, random));
    }
}
