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
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/** A file this device can't store under its name was skipped while its folder read as up to date */
public class PeergosSyncUnstorableNameTests {
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    private static UserService service;
    private static final Crypto crypto = Main.initCrypto();
    private final Random random = new Random();
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().startsWith("windows");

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

    /** Renames in Drive through the link, as another device would. A link's context keeps no paths of what it
     *  shares, so this makes no path of either name, as Java on Windows can't of one with ? or : in it. */
    private void renameInDrive(String link, String folder, String from, String to) {
        UserContext linkContext = UserContext.fromSecretLinksV2(List.of(link), List.of(() -> Futures.of("")), network(), crypto).join();
        Path dir = PathUtil.get(linkContext.getEntryPath().join()).resolve(folder);
        FileWrapper parent = linkContext.getByPath(dir).join().get();
        FileWrapper file = parent.getChild(from, crypto.hasher, linkContext.network).join().get();
        file.rename(to, parent, PeergosSyncFS.pathWithin(dir, from).orElse(dir), linkContext).join();
    }

    /** Drive as Windows sees it: there, as it is; elsewhere, with the names Windows can't hold left out */
    private PeergosSyncFS seenFromWindows(String link) {
        UserContext linkContext = UserContext.fromSecretLinksV2(List.of(link), List.of(() -> Futures.of("")), network(), crypto).join();
        Path root = PathUtil.get(linkContext.getEntryPath().join());
        if (WINDOWS)
            return new PeergosSyncFS(linkContext, root);
        return new PeergosSyncFS(linkContext, root) {
            @Override
            protected Optional<Path> childPath(Path dir, String name) {
                return PeergosSyncFS.windowsCantHold(name) ? Optional.empty() : super.childPath(dir, name);
            }
        };
    }

    private boolean passSeenFromWindows(String link, LocalFileSystem local, PublicKeyHash owner, SyncState state,
                                        Path peergosDir, Set<String> unstorable) throws IOException {
        return passSeenFromWindows(link, local, true, owner, state, peergosDir, unstorable);
    }

    private boolean passSeenFromWindows(String link, LocalFileSystem local, boolean syncRemoteDeletes, PublicKeyHash owner,
                                        SyncState state, Path peergosDir, Set<String> unstorable) throws IOException {
        return DirectorySync.syncDir(local, seenFromWindows(link), true, syncRemoteDeletes, owner, network(), state, 32, 5,
                peergosDir, crypto, () -> false, DirectorySync::log, unstorable);
    }

    private String musicLink(UserContext context) {
        context.getUserRoot().join().mkdir("music", context.network, false, context.mirrorBatId(), crypto).join();
        Path remoteRoot = PathUtil.get(context.username, "music");
        context.shareWriteAccessWith(remoteRoot, Collections.emptySet()).join();
        return context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(context.signer.publicKeyHash);
    }

    private static Set<String> names(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).collect(java.util.stream.Collectors.toSet());
        }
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
        // the stand-in for a phone's storage is a local folder; on Windows the walk of Drive leaves the names out
        // before it, and the folder says the same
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
        renameInDrive(link, "album", "plain.mp3", "plain?.mp3");
        for (int pass = 0; pass < 2; pass++) {
            Assert.assertTrue(sync(link, base, peergosDir));
            pair = new PairStatus(peergosDir, DirectorySync.pairHash(linkPath, base.toString()));
            Assert.assertEquals(Optional.of("3 files not synced to this device, as it can't store their names, e.g. " +
                    "album/Who Are You?.mp3. Rename them in Drive (e.g. without ? or :) to sync them. The log lists them all."),
                    pair.getError());
            Assert.assertTrue(Files.exists(base.resolve("album/plain.mp3")));
        }

        // renamed in Drive, they sync, and the folder is up to date again
        renameInDrive(link, "album", "Who Are You?.mp3", "Who Are You.mp3");
        renameInDrive(link, "album", "Why?.mp3", "Why.mp3");
        renameInDrive(link, "album", "plain?.mp3", "plain.mp3");
        Assert.assertTrue(sync(link, base, peergosDir));
        Assert.assertTrue(Files.exists(base.resolve("album/plain.mp3")));
        Assert.assertTrue(Files.exists(base.resolve("album/Who Are You.mp3")));
        Assert.assertTrue(Files.exists(base.resolve("album/Why.mp3")));
        pair = new PairStatus(peergosDir, DirectorySync.pairHash(linkPath, base.toString()));
        Assert.assertEquals(Optional.empty(), pair.getError());
        Assert.assertEquals(SyncStatus.SYNCED, pair.getStatus());
    }

    /** The check is this device's own: Windows can't hold a name with ? or : in it, nor one it would store under
     *  another name, as Song. or x  (a trailing space), nor a device's, as CON; no file system here holds a NUL */
    @Test
    public void theCheckIsThisDevicesOwn() {
        Path dir = Paths.get("music", "album");
        List<String> windowsCant = List.of("a?b", "C:x", "a:b", "a*b", "a|b", "a\"b", "<a>", "a\u0001b", "a\nb",
                "Song.", "x ", "CON", "nul.txt", "Com1.mp3", "lpt9", "COM\u00b9", "aux .txt", "CONOUT$");
        List<String> anyCan = List.of("plain.mp3", "Who Are You.mp3", "Concert.mp3", "console", "CON-cert.txt", "COM10",
                ".hidden", "a b", "a.b.c", "\u00e9t\u00e9.txt");
        for (String name : windowsCant) {
            Assert.assertTrue(name, PeergosSyncFS.windowsCantHold(name));
            Assert.assertEquals(name, WINDOWS ? Optional.empty() : Optional.of(dir.resolve(name)), PeergosSyncFS.pathWithin(dir, name));
        }
        for (String name : anyCan) {
            Assert.assertFalse(name, PeergosSyncFS.windowsCantHold(name));
            Assert.assertEquals(name, Optional.of(dir.resolve(name)), PeergosSyncFS.pathWithin(dir, name));
        }
        Assert.assertEquals(Optional.empty(), PeergosSyncFS.pathWithin(dir, "a\u0000b"));
        Assert.assertEquals("a\\u000ab \\u202egpj.exe", DirectorySync.printable("a\nb \u202egpj.exe"));
    }

    /** Windows can't even make a path of a name with ? or : in it, so one such file in Drive failed its whole folder
     *  every pass. The walk of Drive leaves it out and the folder says so, and a file renamed in Drive to such a name
     *  is kept here under its old one, as it is where the name can't be stored. */
    @Test
    public void aNameThisDeviceCantMakeAPathOfIsLeftOutAndSaid() throws Exception {
        UserContext context = PeergosNetworkUtils.ensureSignedUp("uw" + Math.abs(random.nextInt() % 1_000_000), "password", network(), crypto);
        String link = musicLink(context);
        Path base = Files.createTempDirectory("peergos-sync");
        Path peergosDir = Files.createTempDirectory("peergos-dir");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(":memory:");
        PublicKeyHash owner = context.signer.publicKeyHash;
        PeergosSyncFS drive = DirectorySync.buildRemote(link, network(), crypto);
        // sizes differ, so no two have the same contents, but for the twins, which do
        put(drive, "album", "plain.mp3", 1001);
        put(drive, "album", "kept.mp3", 1004);
        put(drive, "album", "gone.mp3", 1005);
        put(drive, "album", "empty.txt", 0);
        put(drive, "album", "twin1.mp3", 1006);
        put(drive, "album", "twin2.mp3", 1006);
        Set<String> unstorable = ConcurrentHashMap.newKeySet();
        Assert.assertTrue(passSeenFromWindows(link, local, owner, state, peergosDir, unstorable));
        Assert.assertEquals(Set.of(), unstorable);
        Assert.assertEquals(Set.of("plain.mp3", "kept.mp3", "gone.mp3", "empty.txt", "twin1.mp3", "twin2.mp3"),
                names(base.resolve("album")));

        // in Drive: a file and a folder named so, a synced file renamed so, and one deleted
        put(drive, "album", "Who Are You?.mp3", 1000);
        put(drive, "Live: 2020", "song.mp3", 1003);
        renameInDrive(link, "album", "kept.mp3", "kept?.mp3");
        drive.delete(PathUtil.get("album/gone.mp3"));
        // an empty file deleted, while one named so is put: any empty file's contents are the same
        drive.delete(PathUtil.get("album/empty.txt"));
        put(drive, "album", "blank?.txt", 0);
        // of twins, one renamed so and the other deleted: which went where can't be told, so both go, as before
        renameInDrive(link, "album", "twin1.mp3", "twin1?.mp3");
        drive.delete(PathUtil.get("album/twin2.mp3"));
        // and the next pass, with nothing changed in Drive, the same
        for (int i = 0; i < 2; i++) {
            unstorable.clear();
            Assert.assertTrue("a skip is not a pass to retry", passSeenFromWindows(link, local, owner, state, peergosDir, unstorable));
            Assert.assertEquals(Set.of("album/Who Are You?.mp3", "Live: 2020", "album/kept?.mp3", "album/blank?.txt",
                    "album/twin1?.mp3"), unstorable);
            Assert.assertEquals(Set.of("album"), names(base));
            Assert.assertEquals("kept under its old name, and the deleted ones deleted", Set.of("plain.mp3", "kept.mp3"),
                    names(base.resolve("album")));
        }
    }

    /** Where deletes in Drive aren't synced here, a file renamed in Drive to such a name is the ignored delete it
     *  always was: kept here, and noted as deleted in Drive */
    @Test
    public void withDeletesInDriveNotSyncedARenameToSuchANameIsAnIgnoredDelete() throws Exception {
        UserContext context = PeergosNetworkUtils.ensureSignedUp("ud" + Math.abs(random.nextInt() % 1_000_000), "password", network(), crypto);
        String link = musicLink(context);
        Path base = Files.createTempDirectory("peergos-sync");
        Path peergosDir = Files.createTempDirectory("peergos-dir");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(":memory:");
        PublicKeyHash owner = context.signer.publicKeyHash;
        put(DirectorySync.buildRemote(link, network(), crypto), "album", "kept.mp3", 1004);
        Set<String> unstorable = ConcurrentHashMap.newKeySet();
        Assert.assertTrue(passSeenFromWindows(link, local, false, owner, state, peergosDir, unstorable));
        Assert.assertEquals(Set.of("kept.mp3"), names(base.resolve("album")));

        renameInDrive(link, "album", "kept.mp3", "kept?.mp3");
        Assert.assertTrue(passSeenFromWindows(link, local, false, owner, state, peergosDir, unstorable));
        Assert.assertEquals(Set.of("album/kept?.mp3"), unstorable);
        Assert.assertEquals(Set.of("kept.mp3"), names(base.resolve("album")));
        Assert.assertTrue(state.hasRemoteDelete("album/kept.mp3"));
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

    /** As above, where the walk of Drive left the file out: a folder that holds it isn't deleted from Drive, even one
     *  whose name is said written otherwise, as this one's is */
    @Test
    public void aFolderDeletedHereKeepsWhatTheWalkLeftOut() throws Exception {
        UserContext context = PeergosNetworkUtils.ensureSignedUp("uf" + Math.abs(random.nextInt() % 1_000_000), "password", network(), crypto);
        String link = musicLink(context);
        Path base = Files.createTempDirectory("peergos-sync");
        Path peergosDir = Files.createTempDirectory("peergos-dir");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(":memory:");
        PublicKeyHash owner = context.signer.publicKeyHash;
        String folder = "live\u202e";
        PeergosSyncFS drive = DirectorySync.buildRemote(link, network(), crypto);
        put(drive, folder, "Who Are You?.mp3", 1000);
        put(drive, folder, "plain.mp3", 1001);
        Set<String> unstorable = ConcurrentHashMap.newKeySet();
        Assert.assertTrue(passSeenFromWindows(link, local, owner, state, peergosDir, unstorable));
        Assert.assertEquals(Set.of("plain.mp3"), names(base.resolve(folder)));

        Files.delete(base.resolve(folder).resolve("plain.mp3"));
        Files.delete(base.resolve(folder));
        for (int pass = 0; pass < 2; pass++) {
            unstorable.clear();
            Assert.assertTrue(passSeenFromWindows(link, local, owner, state, peergosDir, unstorable));
            Assert.assertEquals(Set.of(folder + "/Who Are You?.mp3"), unstorable);
        }
        Assert.assertEquals(Set.of("Who Are You?.mp3"), namesInDrive(link, folder));
    }

    /** A file here named as a folder in Drive that holds only a file this device can't store is renamed, as where the
     *  folder holds anything, rather than the folder being deleted from Drive */
    @Test
    public void aFolderInDriveHoldingOnlyWhatTheWalkLeftOutIsNotEmpty() throws Exception {
        UserContext context = PeergosNetworkUtils.ensureSignedUp("ue" + Math.abs(random.nextInt() % 1_000_000), "password", network(), crypto);
        String link = musicLink(context);
        Path base = Files.createTempDirectory("peergos-sync");
        Path peergosDir = Files.createTempDirectory("peergos-dir");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(":memory:");
        PublicKeyHash owner = context.signer.publicKeyHash;
        put(DirectorySync.buildRemote(link, network(), crypto), "album", "Who Are You?.mp3", 1000);
        Files.write(base.resolve("album"), new byte[1002]);
        Set<String> unstorable = ConcurrentHashMap.newKeySet();
        Assert.assertTrue(passSeenFromWindows(link, local, owner, state, peergosDir, unstorable));
        Assert.assertEquals(Set.of("album/Who Are You?.mp3"), unstorable);
        Assert.assertEquals(Set.of("album", "album[conflict-0]"), names(base));
        Assert.assertTrue(Files.isDirectory(base.resolve("album")));
        Assert.assertEquals(Set.of("Who Are You?.mp3"), namesInDrive(link, "album"));
    }

    private Set<String> namesInDrive(String link, String folder) {
        UserContext linkContext = UserContext.fromSecretLinksV2(List.of(link), List.of(() -> Futures.of("")), network(), crypto).join();
        FileWrapper dir = linkContext.getByPath(PathUtil.get(linkContext.getEntryPath().join()).resolve(folder)).join().get();
        Set<String> res = new HashSet<>();
        for (FileWrapper f : dir.getChildren(crypto.hasher, linkContext.network).join())
            res.add(f.getName());
        return res;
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
