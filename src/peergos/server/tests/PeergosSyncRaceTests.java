package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.sync.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.hash.PublicKeyHash;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** Two devices putting files in one folder at the same time: the commit that lands second can't be merged with the
 *  first, as both change the folder, so it fails. That failed the whole pass with "Concurrent modification of a file
 *  or directory!", again on every pass for as long as the other device was uploading.
 */
public class PeergosSyncRaceTests {
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    private static UserService service;
    private static final Crypto crypto = Main.initCrypto();
    private final Random random = new Random();
    /** What a test writes locally, deleted after it */
    private Path tmp;

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    @AfterClass
    public static void deleteServerData() {
        Path dir = args.getPeergosDir();
        // the test server's own temporary folder, never a real one
        if (dir.startsWith(Paths.get(System.getProperty("java.io.tmpdir"))))
            UserTests.deleteFiles(dir.toFile());
    }

    @Before
    public void createTmp() throws IOException {
        tmp = Files.createTempDirectory("peergos-race");
    }

    @After
    public void deleteTmp() {
        UserTests.deleteFiles(tmp.toFile());
    }

    private NetworkAccess network() {
        return NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    /** As Android's DocumentFile.delete() does, a folder goes with what is in it */
    private static class RecursiveDelete extends LocalFileSystem {
        private final Path base;

        RecursiveDelete(Path base) {
            super(base, crypto.hasher);
            this.base = base;
        }

        @Override
        public void delete(Path p) {
            Path full = base.resolve(p);
            if (! Files.isDirectory(full)) {
                super.delete(p);
                return;
            }
            try (Stream<Path> all = Files.walk(full)) {
                for (Path f : all.sorted(Comparator.reverseOrder()).toList())
                    Files.delete(f);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }

    /** A local folder in which one file can't be read past its middle, as at a bad sector */
    private static class BadSector extends LocalFileSystem {
        private final String bad;

        BadSector(Path base, String bad) {
            super(base, crypto.hasher);
            this.bad = bad;
        }

        @Override
        public AsyncReader getBytes(Path p, long fileOffset) throws IOException {
            AsyncReader in = super.getBytes(p, fileOffset);
            return slashes(p.toString()).equals(bad) ? new FailsFrom(in, fileOffset, size(p) / 2, bad) : in;
        }
    }

    /** A reader of path, now at pos, whose reads up to byte at work and whose reads past it fail */
    private static class FailsFrom implements AsyncReader {
        private final long at;
        private final String path;
        private AsyncReader in;
        private long pos;

        FailsFrom(AsyncReader in, long pos, long at, String path) {
            this.in = in;
            this.pos = pos;
            this.at = at;
            this.path = path;
        }

        @Override
        public CompletableFuture<Integer> readIntoArray(byte[] res, int offset, int length) {
            if (pos + length > at)
                return Futures.errored(new IOException("Bad sector in " + path));
            return in.readIntoArray(res, offset, length).thenApply(n -> {
                pos += n;
                return n;
            });
        }

        @Override
        public CompletableFuture<AsyncReader> seekJS(int high32, int low32) {
            return in.seekJS(high32, low32).thenApply(r -> movedTo(r, (low32 & 0xFFFFFFFFL) | (((long) high32) << 32)));
        }

        @Override
        public CompletableFuture<AsyncReader> reset() {
            return in.reset().thenApply(r -> movedTo(r, 0));
        }

        /** The same reader, as a caller that gets another back closes the one it had */
        private AsyncReader movedTo(AsyncReader r, long to) {
            in = r;
            pos = to;
            return this;
        }

        @Override
        public void close() {
            in.close();
        }
    }

    private class Folder {
        final String link;
        final PublicKeyHash owner;
        final PeergosSyncFS otherDevice;
        final Path base;
        final LocalFileSystem local;
        final SyncState state = new JdbcTreeState(":memory:");
        final List<String> lastLog = Collections.synchronizedList(new ArrayList<>());

        Folder(boolean recursiveDelete) throws IOException {
            UserContext context = PeergosNetworkUtils.ensureSignedUp("sr" + Math.abs(random.nextInt() % 1_000_000), "password", network(), crypto);
            context.getUserRoot().join().mkdir("music", context.network, false, context.mirrorBatId(), crypto).join();
            Path remoteRoot = PathUtil.get(context.username, "music");
            context.shareWriteAccessWith(remoteRoot, Collections.emptySet()).join();
            link = context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                    .join().toLinkString(context.signer.publicKeyHash);
            owner = context.signer.publicKeyHash;
            otherDevice = DirectorySync.buildRemote(link, network(), crypto);
            base = Files.createTempDirectory(tmp, "peergos-sync");
            local = recursiveDelete ? new RecursiveDelete(base) : new LocalFileSystem(base, crypto.hasher);
        }

        void otherDevicePuts(String folder, String name, byte[] data) {
            otherDevice.uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(Arrays.asList(folder.split("/")),
                    List.of(new FileWrapper.FileUploadProperties(name, () -> AsyncReader.build(data),
                            0, data.length, Optional.empty(), Optional.empty(), false, false, x -> {})))));
        }

        boolean pass() throws IOException {
            return pass(null, null);
        }

        /** A pass in which the other device writes as this one logs a line starting with trigger */
        boolean pass(String trigger, Runnable otherDeviceWrites) throws IOException {
            AtomicBoolean fired = new AtomicBoolean(false);
            lastLog.clear();
            Consumer<String> log = m -> {
                DirectorySync.log(m);
                lastLog.add(m);
                if (trigger != null && slashes(m).startsWith(trigger) && fired.compareAndSet(false, true))
                    otherDeviceWrites.run();
            };
            NetworkAccess network = network();
            boolean complete = DirectorySync.syncDir(local, DirectorySync.buildRemote(link, network, crypto), true, true, owner,
                    network, state, 32, 5, Files.createTempDirectory(tmp, "peergos-sync"), crypto, () -> false, log);
            Assert.assertEquals(trigger != null, fired.get());
            return complete;
        }

        byte[] remoteBytes(String path) throws IOException {
            PeergosSyncFS now = DirectorySync.buildRemote(link, network(), crypto);
            Path p = PathUtil.get(path);
            byte[] res = new byte[(int) now.size(p)];
            try (AsyncReader in = now.getBytes(p, 0)) {
                for (int read = 0; read < res.length; )
                    read += in.readIntoArray(res, read, res.length - read).join();
            }
            return res;
        }

        void assertHolds(String path) {
            Assert.assertTrue(path, DirectorySync.buildRemote(link, network(), crypto).exists(PathUtil.get(path)));
            Assert.assertTrue(path, Files.exists(base.resolve(path)));
        }
    }

    /** A pass as the desktop and Android runners make it, in which the other device writes as this one logs a line
     *  starting with trigger */
    private boolean syncDirs(Folder f, Path peergosDir, String trigger, Runnable otherDeviceWrites) {
        AtomicBoolean fired = new AtomicBoolean(false);
        Consumer<String> log = m -> {
            DirectorySync.log(m);
            if (trigger != null && slashes(m).startsWith(trigger) && fired.compareAndSet(false, true))
                otherDeviceWrites.run();
        };
        boolean clean = DirectorySync.syncDirs(List.of(f.link), List.of(f.base.toString()), List.of(true), List.of(true), 32, 5,
                true, root -> new LocalFileSystem(Paths.get(root), crypto.hasher), peergosDir, new SyncRunner.StatusHolder(), log,
                e -> {}, network(), crypto);
        Assert.assertEquals(trigger != null, fired.get());
        return clean;
    }

    /** A log line or message with / between the parts of its paths: a local path is written with the
     *  platform's separator, which on Windows is \. A message read back from a folder's status file has each \
     *  doubled, as JSONParser escapes it when writing but doesn't unescape it when reading. */
    private static String slashes(String s) {
        return s.replaceAll("\\\\+", "/");
    }

    private static void write(Path base, String path, int size, Random random) throws IOException {
        byte[] data = new byte[size];
        random.nextBytes(data);
        Files.createDirectories(base.resolve(path).getParent());
        Files.write(base.resolve(path), data);
    }

    @Test
    public void smallUploadThatLosesARaceForItsFolder() throws Exception {
        Folder f = new Folder(false);
        f.otherDevice.mkdirs(PathUtil.get("album"));
        write(f.base, "album/ours.mp3", 1024, random);
        // an upload logs its progress from inside its update
        Assert.assertFalse(f.pass("REMOTE: Uploading album/ours.mp3", () -> f.otherDevicePuts("album", "other.mp3", new byte[1000])));
        Assert.assertTrue(f.pass());
        f.assertHolds("album/ours.mp3");
        f.assertHolds("album/other.mp3");
    }

    @Test
    public void largeUploadThatLosesARaceForItsFolder() throws Exception {
        Folder f = new Folder(false);
        f.otherDevice.mkdirs(PathUtil.get("album"));
        Files.createDirectories(f.base.resolve("album"));
        f.pass();
        write(f.base, "album/ours.mp3", 6 * 1024 * 1024, random);
        Assert.assertFalse(f.pass("Uploaded ", () -> f.otherDevicePuts("album", "other.mp3", new byte[1000])));
        Assert.assertTrue(f.pass());
        f.assertHolds("album/ours.mp3");
        f.assertHolds("album/other.mp3");
    }

    /** A pass that skips a file leaves its folder waiting for the next one, with no error, and that one marks it synced */
    @Test
    public void folderWaitsForTheNextPassAfterARace() throws Exception {
        Folder f = new Folder(false);
        f.otherDevice.mkdirs(PathUtil.get("album"));
        write(f.base, "album/ours.mp3", 1024, random);
        String linkPath = UserContext.fromSecretLinksV2(List.of(f.link), List.of(() -> Futures.of("")), network(), crypto)
                .join().getEntryPath().join();
        Path peergosDir = Files.createTempDirectory(tmp, "peergos-dir");
        Assert.assertFalse(syncDirs(f, peergosDir, "REMOTE: Uploading album/ours.mp3",
                () -> f.otherDevicePuts("album", "other.mp3", new byte[1000])));
        PairStatus status = new PairStatus(peergosDir, DirectorySync.pairHash(linkPath, f.base.toString()));
        Assert.assertEquals(SyncStatus.PENDING, status.getStatus());
        Assert.assertEquals("This folder changed elsewhere meanwhile; trying again shortly", status.getMessage());
        Assert.assertEquals(Optional.empty(), status.getError());
        Assert.assertTrue(syncDirs(f, peergosDir, null, null));
        Assert.assertEquals(SyncStatus.SYNCED, new PairStatus(peergosDir, DirectorySync.pairHash(linkPath, f.base.toString())).getStatus());
    }

    /** A file skipped in a first sync isn't taken for moved to a file in Drive with the same contents */
    @Test
    public void skippedFileIsNotTakenForMovedToACopyInDrive() throws Exception {
        Folder f = new Folder(false);
        byte[] song = new byte[2 * 1024 * 1024], other = new byte[1000];
        random.nextBytes(song);
        random.nextBytes(other);
        f.otherDevice.mkdirs(PathUtil.get("New"));
        f.otherDevicePuts("Old", "x.mp3", song);
        Files.createDirectories(f.base.resolve("New"));
        Files.write(f.base.resolve("New/x.mp3"), song);
        Assert.assertFalse(f.pass("Uploaded 1 / 2 MiB of New/x.mp3", () -> f.otherDevicePuts("New", "other.mp3", other)));
        Assert.assertTrue(f.pass());
        for (String path : List.of("New/x.mp3", "Old/x.mp3", "New/other.mp3")) {
            byte[] expected = path.endsWith("other.mp3") ? other : song;
            Assert.assertArrayEquals(path, expected, Files.readAllBytes(f.base.resolve(path)));
            Assert.assertArrayEquals(path, expected, f.remoteBytes(path));
        }
    }

    /** Two copies here and one elsewhere of the same new file, and a race lost by the first here: each of the three was
     *  put where it is by someone, so none is taken for moved */
    @Test
    public void skippedCopyLeavesTheOtherCopiesWhereTheyAre() throws Exception {
        Folder f = new Folder(false);
        f.otherDevice.mkdirs(PathUtil.get("a"));
        f.otherDevice.mkdirs(PathUtil.get("b"));
        Files.createDirectories(f.base.resolve("a"));
        Files.createDirectories(f.base.resolve("b"));
        f.pass();
        byte[] song = new byte[6 * 1024 * 1024];
        random.nextBytes(song);
        Files.write(f.base.resolve("a/p1.mp3"), song);
        Files.write(f.base.resolve("a/p2.mp3"), song);
        f.otherDevicePuts("b", "r.mp3", song);
        Assert.assertFalse(f.pass("Uploaded ", () -> f.otherDevicePuts("a", "other.mp3", new byte[1000])));
        Assert.assertTrue(f.pass());
        for (String path : List.of("a/p1.mp3", "a/p2.mp3", "b/r.mp3")) {
            Assert.assertArrayEquals(path, song, Files.readAllBytes(f.base.resolve(path)));
            Assert.assertArrayEquals(path, song, f.remoteBytes(path));
        }
    }

    /** In a first sync, a file whose upload is skipped may have been moved there from a synced one gone since: that one
     *  stays in Drive until the skipped one is there */
    @Test
    public void syncedTwinOfASkippedFileStaysInDriveUntilItIsSent() throws Exception {
        Folder f = new Folder(false);
        byte[] song = new byte[2 * 1024 * 1024];
        random.nextBytes(song);
        f.otherDevice.mkdirs(PathUtil.get("b"));
        f.otherDevicePuts("a", "D.mp3", song);
        Files.createDirectories(f.base.resolve("a"));
        Files.createDirectories(f.base.resolve("b"));
        Files.write(f.base.resolve("a/D.mp3"), song);
        // a first sync stopped once D is synced, so D is synced before F is sent whatever order the folders are listed in
        AtomicBoolean stop = new AtomicBoolean(false);
        NetworkAccess network = network();
        try {
            DirectorySync.syncDir(f.local, DirectorySync.buildRemote(f.link, network, crypto), true, true, f.owner, network, f.state,
                    32, 5, Files.createTempDirectory(tmp, "peergos-sync"), crypto, stop::get, m -> {
                        DirectorySync.log(m);
                        if (slashes(m).startsWith("Skipping identical remote file in initial sync: a/D.mp3"))
                            stop.set(true);
                    });
            Assert.fail("a stopped pass returned");
        } catch (RuntimeException e) {
            Assert.assertTrue(e.toString(), e.getMessage() != null && e.getMessage().startsWith("Sync cancelled"));
        }
        Assert.assertNotNull(f.state.byPath("a/D.mp3"));
        Assert.assertFalse(f.state.hasCompletedSync());
        Files.write(f.base.resolve("b/F.mp3"), song);
        // D is moved to F here while F is sent
        Assert.assertFalse(f.pass("Uploaded 1 / 2 MiB of b/F.mp3", () -> {
            f.otherDevicePuts("b", "other.mp3", new byte[1000]);
            try {
                Files.delete(f.base.resolve("a/D.mp3"));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }));
        Assert.assertArrayEquals(song, f.remoteBytes("a/D.mp3"));
        Assert.assertTrue(f.pass());
        Assert.assertArrayEquals(song, f.remoteBytes("b/F.mp3"));
        Assert.assertFalse(DirectorySync.buildRemote(f.link, network(), crypto).exists(PathUtil.get("a/D.mp3")));
        f.assertHolds("b/other.mp3");
    }

    /** What a write that lost a race to someone else's fails with, as it arrives */
    @Test
    public void lostWriteRaceCauses() {
        Assert.assertTrue(PeergosSyncFS.lostWriteRace(new CompletionException(
                new PointerCasException(MaybeMultihash.empty(), Optional.empty(), MaybeMultihash.empty()))));
        Assert.assertTrue(PeergosSyncFS.lostWriteRace(new CompletionException(new FileExistsException("album/x.mp3"))));
        Assert.assertTrue(PeergosSyncFS.lostWriteRace(new RuntimeException(new CompletionException(
                new IllegalStateException("Concurrent modification of a file or directory!")))));
        Assert.assertTrue(PeergosSyncFS.lostWriteRace(new CompletionException(
                new IllegalStateException("Name conflict in target directory [song.mp3]"))));
        Assert.assertFalse(PeergosSyncFS.lostWriteRace(new CompletionException(new IllegalStateException("Cannot replace folder x with a file"))));
    }

    /** A large new file that loses the race at its end, with most of it sent, is resumed by the next pass, not sent again */
    @Test
    public void largeUploadThatLosesARaceAtItsEndIsResumed() throws Exception {
        largeUploadThatLosesARaceAtItsEnd(false);
    }

    /** The same in a first sync, whose full sync mustn't send the file again in the same pass */
    @Test
    public void largeUploadThatLosesARaceAtItsEndInAFirstSyncIsResumed() throws Exception {
        largeUploadThatLosesARaceAtItsEnd(true);
    }

    private void largeUploadThatLosesARaceAtItsEnd(boolean firstSync) throws Exception {
        Folder f = new Folder(false);
        f.otherDevice.mkdirs(PathUtil.get("album"));
        Files.createDirectories(f.base.resolve("album"));
        if (! firstSync)
            f.pass();
        byte[] big = new byte[30 * 1024 * 1024];
        random.nextBytes(big);
        Files.write(f.base.resolve("album/big.mp3"), big);
        Assert.assertFalse(f.pass("Uploaded 29 / 30 MiB of album/big.mp3", () -> f.otherDevicePuts("album", "other.mp3", new byte[1000])));
        Assert.assertEquals(1, f.state.getInProgressCopies().size());
        Assert.assertTrue(f.pass());
        String resumedAt = f.lastLog.stream().filter(m -> m.startsWith("Uploaded ") && slashes(m).contains("album/big.mp3")).findFirst().get();
        Assert.assertFalse(resumedAt, resumedAt.startsWith("Uploaded 1 / 30 MiB"));
        Assert.assertArrayEquals(big, f.remoteBytes("album/big.mp3"));
        f.assertHolds("album/other.mp3");
        Assert.assertEquals(List.of(), f.state.getInProgressCopies());
    }

    /** A synced file edited here and elsewhere at once: the write here loses, and the next pass keeps both edits */
    @Test
    public void overwriteThatLosesARaceKeepsBothEdits() throws Exception {
        overwriteThatLosesARace("Uploaded ");
    }

    /** The same with the edit elsewhere landing after the scan, before the write here starts */
    @Test
    public void overwriteOfAFileEditedSinceTheScanKeepsBothEdits() throws Exception {
        overwriteThatLosesARace("Sync Remote: Copying changes to album/x.mp3");
    }

    private void overwriteThatLosesARace(String trigger) throws Exception {
        Folder f = new Folder(false);
        byte[] original = new byte[6 * 1024 * 1024], ours = new byte[original.length], theirs = new byte[original.length];
        random.nextBytes(original);
        random.nextBytes(ours);
        random.nextBytes(theirs);
        Files.createDirectories(f.base.resolve("album"));
        Files.write(f.base.resolve("album/x.mp3"), original);
        f.pass();
        UserContext other = UserContext.fromSecretLinksV2(List.of(f.link), List.of(() -> Futures.of("")), network(), crypto).join();
        Path theirFile = PathUtil.get(other.getEntryPath().join()).resolve("album/x.mp3");
        Files.write(f.base.resolve("album/x.mp3"), ours);
        Files.setLastModifiedTime(f.base.resolve("album/x.mp3"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        Assert.assertFalse(f.pass(trigger, () -> other.getByPath(theirFile).join().get().overwriteSectionJS(AsyncReader.build(theirs),
                0, 0, 0, theirs.length, Optional.empty(), other.network, crypto, x -> {}).join()));
        Assert.assertTrue(f.pass());
        for (String path : List.of("album/x.mp3", "album/x[conflict-0].mp3")) {
            byte[] expected = path.contains("conflict") ? ours : theirs;
            Assert.assertArrayEquals(path, expected, Files.readAllBytes(f.base.resolve(path)));
            Assert.assertArrayEquals(path, expected, f.remoteBytes(path));
        }
    }

    /** Folders the other device deleted, holding a file added here whose upload was skipped, are left as they are, the
     *  folder above the file's own too */
    private void folderHoldingASkippedUpload(boolean recursiveDelete) throws Exception {
        Folder f = new Folder(recursiveDelete);
        write(f.base, "B/C/x.mp3", 1024, random);
        f.pass();
        f.otherDevice.delete(PathUtil.get("B", "C", "x.mp3"));
        f.otherDevice.delete(PathUtil.get("B", "C"));
        f.otherDevice.delete(PathUtil.get("B"));
        write(f.base, "B/C/new.mp3", 6 * 1024 * 1024, random);
        Assert.assertFalse(f.pass("Uploaded ", () -> f.otherDevicePuts("B/C", "other.mp3", new byte[1000])));
        Assert.assertTrue(Files.exists(f.base.resolve("B/C/new.mp3")));
        Assert.assertTrue(f.pass());
        f.assertHolds("B/C/new.mp3");
        f.assertHolds("B/C/other.mp3");
    }

    /** Only a write that loses a race is left for the next pass: any other change made meanwhile still fails it */
    @Test
    public void otherChangeMeanwhileStillFailsThePass() throws Exception {
        Folder f = new Folder(false);
        byte[] first = new byte[2 * 1024 * 1024], second = new byte[2 * 1024 * 1024 + 1];
        random.nextBytes(first);
        random.nextBytes(second);
        f.otherDevicePuts("album", "x.mp3", first);
        UserContext other = UserContext.fromSecretLinksV2(List.of(f.link), List.of(() -> Futures.of("")), network(), crypto).join();
        Path otherRoot = PathUtil.get(other.getEntryPath().join());
        Path peergosDir = Files.createTempDirectory(tmp, "peergos-dir");
        AtomicBoolean fired = new AtomicBoolean(false);
        Consumer<String> log = m -> {
            DirectorySync.log(m);
            // the download's source is changed while it is copied
            if (m.startsWith("Downloaded ") && fired.compareAndSet(false, true))
                other.getByPath(otherRoot.resolve("album")).join().get().uploadOrReplaceFile("x.mp3", AsyncReader.build(second),
                        second.length, other.network, crypto, () -> false, x -> {}).join();
        };
        boolean clean = DirectorySync.syncDirs(List.of(f.link), List.of(f.base.toString()), List.of(true), List.of(true), 32, 5,
                true, root -> new LocalFileSystem(Paths.get(root), crypto.hasher), peergosDir, new SyncRunner.StatusHolder(), log,
                e -> {}, network(), crypto);
        Assert.assertTrue(fired.get());
        Assert.assertFalse(clean);
        PairStatus status = new PairStatus(peergosDir, DirectorySync.pairHash(other.getEntryPath().join(), f.base.toString()));
        Assert.assertEquals(SyncStatus.ERROR, status.getStatus());
        Assert.assertTrue(status.getError().orElse(""), slashes(status.getError().orElse("")).contains("album/x.mp3 changed while it was being copied"));
    }

    /** Only a write that loses a race is left for the next pass: a small file's batch, a new file's upload and a write
     *  over a file that fail for another reason, here a read, still fail it, and the folder says why */
    @Test
    public void writeThatFailsOtherwiseStillFailsThePass() throws Exception {
        Folder f = new Folder(false);
        write(f.base, "album/x.mp3", 2 * 1024 * 1024, random);
        String linkPath = UserContext.fromSecretLinksV2(List.of(f.link), List.of(() -> Futures.of("")), network(), crypto)
                .join().getEntryPath().join();
        Path peergosDir = Files.createTempDirectory(tmp, "peergos-dir");
        Assert.assertTrue(syncDirsReading(f, peergosDir, null));
        for (String path : List.of("album/small.mp3", "album/big.mp3", "album/x.mp3")) {
            write(f.base, path, path.endsWith("small.mp3") ? 1000 : path.endsWith("big.mp3") ? 6 * 1024 * 1024 : 2 * 1024 * 1024, random);
            Files.setLastModifiedTime(f.base.resolve(path), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000));
            Assert.assertFalse(path, syncDirsReading(f, peergosDir, path));
            PairStatus status = new PairStatus(peergosDir, DirectorySync.pairHash(linkPath, f.base.toString()));
            Assert.assertEquals(path, SyncStatus.ERROR, status.getStatus());
            Assert.assertTrue(status.getError().orElse(""), status.getError().orElse("").contains("Bad sector in " + path));
            // and the next pass, which can read it, sends it
            Assert.assertTrue(path, syncDirsReading(f, peergosDir, null));
            Assert.assertArrayEquals(path, Files.readAllBytes(f.base.resolve(path)), f.remoteBytes(path));
        }
    }

    /** A pass as the runners make it, in which the local file at bad, if any, can't be read past its middle */
    private boolean syncDirsReading(Folder f, Path peergosDir, String bad) {
        return DirectorySync.syncDirs(List.of(f.link), List.of(f.base.toString()), List.of(true), List.of(true), 32, 5,
                true, root -> new BadSector(Paths.get(root), bad), peergosDir, new SyncRunner.StatusHolder(), DirectorySync::log,
                e -> {}, network(), crypto);
    }

    @Test
    public void folderHoldingASkippedUploadIsKept() throws Exception {
        folderHoldingASkippedUpload(false);
    }

    @Test
    public void folderHoldingASkippedUploadIsKeptWhereDeletesAreRecursive() throws Exception {
        folderHoldingASkippedUpload(true);
    }
}
