package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.sync.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/** A file this device can't store under its name was skipped while its folder read as up to date */
public class PeergosSyncUnstorableNameTests {
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    private static UserService service;
    private static final Crypto crypto = Main.initCrypto();
    private final Random random = new Random();

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    private NetworkAccess network() {
        return NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    /** Local storage that can't hold a '?' in a name, as a phone's can't */
    private static class NoQuestionMarks extends LocalFileSystem {
        NoQuestionMarks(Path root) {
            super(root, crypto.hasher);
        }

        @Override
        protected void completeCopy(Path p, List<Pair<Long, Long>> ranges, long size) throws IOException {
            if (p.getFileName().toString().contains("?"))
                throw new UnrepresentableNameException("Couldn't create " + p.getFileName());
            super.completeCopy(p, ranges, size);
        }

        @Override
        public void moveTo(Path src, Path target) {
            if (target.getFileName().toString().contains("?"))
                throw new UncheckedIOException(new UnrepresentableNameException("Couldn't rename " + src.getFileName() +
                        " to " + target.getFileName()));
            super.moveTo(src, target);
        }
    }

    private static void put(PeergosSyncFS fs, String folder, String name, int size) {
        fs.uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(List.of(folder),
                List.of(new FileWrapper.FileUploadProperties(name, () -> AsyncReader.build(new byte[size]),
                        0, size, Optional.empty(), Optional.empty(), false, false, x -> {})))));
    }

    /** What the last sync logged */
    private final List<String> logged = Collections.synchronizedList(new ArrayList<>());

    private boolean sync(String link, Path base, Path peergosDir) {
        logged.clear();
        return DirectorySync.syncDirs(List.of(link), List.of(base.toString()), List.of(true), List.of(true), 32, 5,
                true, root -> new NoQuestionMarks(Paths.get(root)), peergosDir, new SyncRunner.StatusHolder(),
                msg -> { DirectorySync.log(msg); logged.add(msg); }, e -> {}, network(), crypto);
    }

    @Test
    public void aFolderSaysWhichFilesItCantStore() throws Exception {
        // the stand-in for a phone's storage is a local folder, and Windows itself refuses a '?' in a name, before
        // the stand-in can, with an error a pass doesn't take for an unstorable name
        Assume.assumeFalse("not on Windows", System.getProperty("os.name", "").toLowerCase().startsWith("windows"));
        UserContext context = PeergosNetworkUtils.ensureSignedUp("un" + Math.abs(random.nextInt() % 1_000_000), "password", network(), crypto);
        context.getUserRoot().join().mkdir("music", context.network, false, context.mirrorBatId(), crypto).join();
        Path remoteRoot = PathUtil.get(context.username, "music");
        context.shareWriteAccessWith(remoteRoot, Collections.emptySet()).join();
        String link = context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(context.signer.publicKeyHash);
        String linkPath = UserContext.fromSecretLinksV2(List.of(link), List.of(() -> Futures.of("")), network(), crypto)
                .join().getEntryPath().join();
        Path base = Files.createTempDirectory("peergos-sync");
        Path peergosDir = Files.createTempDirectory("peergos-dir");
        // sizes differ, so no two have the same contents
        put(DirectorySync.buildRemote(link, network(), crypto), "album", "Who Are You?.mp3", 1000);
        put(DirectorySync.buildRemote(link, network(), crypto), "album", "plain.mp3", 1001);

        String one = "Not synced to this device, as it can't store the name: album/Who Are You?.mp3. " +
                "Rename it in Drive (e.g. without ? or :) to sync it.";
        Assert.assertTrue("a skip is not a pass to retry", sync(link, base, peergosDir));
        Assert.assertTrue(Files.exists(base.resolve("album/plain.mp3")));
        PairStatus pair = new PairStatus(peergosDir, DirectorySync.pairHash(linkPath, base.toString()));
        Assert.assertEquals(Optional.of(one), pair.getError());
        // and the next pass, with nothing changed in Drive, still says so, without a scan of Drive
        Assert.assertTrue(sync(link, base, peergosDir));
        Assert.assertFalse("Drive is scanned again with nothing changed there", logged.contains("Checking files in Drive"));
        pair = new PairStatus(peergosDir, DirectorySync.pairHash(linkPath, base.toString()));
        Assert.assertEquals(Optional.of(one), pair.getError());

        put(DirectorySync.buildRemote(link, network(), crypto), "album", "Why?.mp3", 1002);
        Assert.assertTrue(sync(link, base, peergosDir));
        pair = new PairStatus(peergosDir, DirectorySync.pairHash(linkPath, base.toString()));
        Assert.assertEquals(Optional.of("2 files not synced to this device, as it can't store their names, e.g. " +
                "album/Who Are You?.mp3. Rename them in Drive (e.g. without ? or :) to sync them. The log lists them all."),
                pair.getError());

        // a synced file renamed in Drive to such a name is skipped the same way, and kept here under its old one
        DirectorySync.buildRemote(link, network(), crypto).moveTo(Paths.get("album/plain.mp3"), Paths.get("album/plain?.mp3"));
        for (int pass = 0; pass < 2; pass++) {
            Assert.assertTrue(sync(link, base, peergosDir));
            pair = new PairStatus(peergosDir, DirectorySync.pairHash(linkPath, base.toString()));
            Assert.assertEquals(Optional.of("3 files not synced to this device, as it can't store their names, e.g. " +
                    "album/Who Are You?.mp3. Rename them in Drive (e.g. without ? or :) to sync them. The log lists them all."),
                    pair.getError());
            Assert.assertTrue(Files.exists(base.resolve("album/plain.mp3")));
        }

        // renamed in Drive, they sync, and the folder is up to date again
        DirectorySync.buildRemote(link, network(), crypto).moveTo(Paths.get("album/Who Are You?.mp3"), Paths.get("album/Who Are You.mp3"));
        DirectorySync.buildRemote(link, network(), crypto).moveTo(Paths.get("album/Why?.mp3"), Paths.get("album/Why.mp3"));
        DirectorySync.buildRemote(link, network(), crypto).moveTo(Paths.get("album/plain?.mp3"), Paths.get("album/plain.mp3"));
        Assert.assertTrue(sync(link, base, peergosDir));
        Assert.assertTrue(Files.exists(base.resolve("album/plain.mp3")));
        Assert.assertTrue(Files.exists(base.resolve("album/Who Are You.mp3")));
        Assert.assertTrue(Files.exists(base.resolve("album/Why.mp3")));
        pair = new PairStatus(peergosDir, DirectorySync.pairHash(linkPath, base.toString()));
        Assert.assertEquals(Optional.empty(), pair.getError());
        Assert.assertEquals(SyncStatus.SYNCED, pair.getStatus());
    }

    /** A folder deleted here that holds a file this device can't store stays in Drive, with that file, and what
     *  else was deleted here goes. Drive can't delete a folder with something in it. */
    @Test
    public void aFolderDeletedHereKeepsWhatItCantStore() throws Exception {
        Assume.assumeFalse("not on Windows", System.getProperty("os.name", "").toLowerCase().startsWith("windows"));
        UserContext context = PeergosNetworkUtils.ensureSignedUp("un" + Math.abs(random.nextInt() % 1_000_000), "password", network(), crypto);
        context.getUserRoot().join().mkdir("music", context.network, false, context.mirrorBatId(), crypto).join();
        Path remoteRoot = PathUtil.get(context.username, "music");
        context.shareWriteAccessWith(remoteRoot, Collections.emptySet()).join();
        String link = context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(context.signer.publicKeyHash);
        String linkPath = UserContext.fromSecretLinksV2(List.of(link), List.of(() -> Futures.of("")), network(), crypto)
                .join().getEntryPath().join();
        Path base = Files.createTempDirectory("peergos-sync");
        Path peergosDir = Files.createTempDirectory("peergos-dir");
        put(DirectorySync.buildRemote(link, network(), crypto), "album", "Who Are You?.mp3", 1000);
        put(DirectorySync.buildRemote(link, network(), crypto), "album", "plain.mp3", 1001);
        Assert.assertTrue(sync(link, base, peergosDir));
        Assert.assertTrue(Files.exists(base.resolve("album/plain.mp3")));

        Files.delete(base.resolve("album/plain.mp3"));
        Files.delete(base.resolve("album"));
        String one = "Not synced to this device, as it can't store the name: album/Who Are You?.mp3. " +
                "Rename it in Drive (e.g. without ? or :) to sync it.";
        for (int pass = 0; pass < 2; pass++) {
            Assert.assertTrue(sync(link, base, peergosDir));
            PairStatus pair = new PairStatus(peergosDir, DirectorySync.pairHash(linkPath, base.toString()));
            Assert.assertEquals(Optional.of(one), pair.getError());
        }
        UserContext linkContext = UserContext.fromSecretLinksV2(List.of(link), List.of(() -> Futures.of("")), network(), crypto).join();
        FileWrapper album = linkContext.getByPath(PathUtil.get(linkContext.getEntryPath().join()).resolve("album")).join().get();
        Set<String> inDrive = new HashSet<>();
        for (FileWrapper f : album.getChildren(crypto.hasher, linkContext.network).join())
            inDrive.add(f.getName());
        Assert.assertEquals(Set.of("Who Are You?.mp3"), inDrive);
    }

    /** A file made here where a folder in Drive holds only a file this device can't store is renamed, as where the
     *  folder holds anything, also in a pass that finds Drive unchanged and doesn't scan it */
    @Test
    public void aFolderInDriveHoldingOnlyWhatItCantStoreIsNotEmpty() throws Exception {
        Assume.assumeFalse("not on Windows", System.getProperty("os.name", "").toLowerCase().startsWith("windows"));
        UserContext context = PeergosNetworkUtils.ensureSignedUp("un" + Math.abs(random.nextInt() % 1_000_000), "password", network(), crypto);
        context.getUserRoot().join().mkdir("music", context.network, false, context.mirrorBatId(), crypto).join();
        Path remoteRoot = PathUtil.get(context.username, "music");
        context.shareWriteAccessWith(remoteRoot, Collections.emptySet()).join();
        String link = context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(context.signer.publicKeyHash);
        Path base = Files.createTempDirectory("peergos-sync");
        Path peergosDir = Files.createTempDirectory("peergos-dir");
        put(DirectorySync.buildRemote(link, network(), crypto), "album", "Who Are You?.mp3", 1000);
        Assert.assertTrue(sync(link, base, peergosDir));
        Assert.assertTrue(Files.isDirectory(base.resolve("album")));

        Files.delete(base.resolve("album"));
        Files.write(base.resolve("album"), new byte[1002]);
        Assert.assertTrue(sync(link, base, peergosDir));
        Assert.assertFalse("Drive is scanned again with nothing changed there", logged.contains("Checking files in Drive"));
        Assert.assertTrue(Files.isRegularFile(base.resolve("album[conflict-0]")));
        UserContext linkContext = UserContext.fromSecretLinksV2(List.of(link), List.of(() -> Futures.of("")), network(), crypto).join();
        FileWrapper album = linkContext.getByPath(PathUtil.get(linkContext.getEntryPath().join()).resolve("album")).join().get();
        Set<String> inDrive = new HashSet<>();
        for (FileWrapper f : album.getChildren(crypto.hasher, linkContext.network).join())
            inDrive.add(f.getName());
        Assert.assertEquals(Set.of("Who Are You?.mp3"), inDrive);
    }
}
