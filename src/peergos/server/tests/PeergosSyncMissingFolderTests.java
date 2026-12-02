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

import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** In the flatpak a synced folder that had gone from this device asked for a restart, as one just added does, which the
 *  sandbox only sees after one. The flatpak messages are checked when FLATPAK_ID is set, the rest everywhere. */
public class PeergosSyncMissingFolderTests {
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    private static UserService service;
    private static final Crypto crypto = Main.initCrypto();
    private static final boolean FLATPAK = System.getenv("FLATPAK_ID") != null;
    private static final String NOT_FLATPAK = "Local dir does not exist! Please remove and recreate the sync.";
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

    private UserContext signIn() {
        return PeergosNetworkUtils.ensureSignedUp("mf" + Math.abs(random.nextInt() % 1_000_000), "password", network(), crypto);
    }

    /** A link to a new folder of the user's, as Add folder makes */
    private String syncedFolder(UserContext context, String name) {
        context.getUserRoot().join().mkdir(name, context.network, false, context.mirrorBatId(), crypto).join();
        Path remoteRoot = PathUtil.get(context.username, name);
        context.shareWriteAccessWith(remoteRoot, Collections.emptySet()).join();
        return context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(context.signer.publicKeyHash);
    }

    private String linkPath(String link) {
        return UserContext.fromSecretLinksV2(List.of(link), List.of(() -> Futures.of("")), network(), crypto)
                .join().getEntryPath().join();
    }

    private boolean sync(List<String> links, List<Path> locals, Path peergosDir, SyncRunner.StatusHolder status, Consumer<String> log) {
        List<Boolean> deletes = Collections.nCopies(links.size(), true);
        return DirectorySync.syncDirs(links, locals.stream().map(Path::toString).toList(), deletes, deletes, 32, 5, true,
                root -> new LocalFileSystem(Paths.get(root), crypto.hasher), peergosDir, status, log, e -> {}, network(), crypto);
    }

    private byte[] randomBytes(int size) {
        byte[] data = new byte[size];
        random.nextBytes(data);
        return data;
    }

    private static void assertMissing(PairStatus pair, Path local) {
        Assert.assertEquals(SyncStatus.ERROR, pair.getStatus());
        if (FLATPAK) {
            Assert.assertTrue(pair.getMessage(), pair.getMessage().startsWith(local + " is missing from this device."));
            Assert.assertFalse(pair.getMessage(), pair.getMessage().startsWith("Restart Peergos to start syncing"));
        } else
            Assert.assertEquals(NOT_FLATPAK, pair.getMessage());
    }

    @Test
    public void aSyncedFolderThatHasGoneIsMissingAndNothingIsDeleted() throws Exception {
        UserContext context = signIn();
        String link = syncedFolder(context, "music");
        String newLink = syncedFolder(context, "photos");
        PeergosSyncFS otherDevice = DirectorySync.buildRemote(link, network(), crypto);
        byte[] fromElsewhere = randomBytes(1000);
        otherDevice.uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(List.of("album"),
                List.of(new FileWrapper.FileUploadProperties("remote.mp3", () -> AsyncReader.build(fromElsewhere),
                        0, fromElsewhere.length, Optional.empty(), Optional.empty(), false, false, x -> {})))));
        Path base = Files.createTempDirectory("peergos-sync");
        Path local = base.resolve("music");
        Files.createDirectories(local.resolve("album"));
        Files.write(local.resolve("album/song.mp3"), randomBytes(1000));
        // added, but the sandbox won't show it before a restart
        Path notYetSeen = base.resolve("photos");
        Path peergosDir = Files.createTempDirectory("peergos-dir");
        SyncRunner.StatusHolder status = new SyncRunner.StatusHolder();
        List<String> links = List.of(link, newLink);
        List<Path> locals = List.of(local, notYetSeen);
        String pair = DirectorySync.pairHash(linkPath(link), local.toString());
        String newPair = DirectorySync.pairHash(linkPath(newLink), notYetSeen.toString());

        Assert.assertFalse(sync(links, locals, peergosDir, status, DirectorySync::log));
        Assert.assertEquals(SyncStatus.SYNCED, new PairStatus(peergosDir, pair).getStatus());
        Assert.assertTrue(Files.exists(local.resolve("album/remote.mp3")));
        Assert.assertTrue(DirectorySync.buildRemote(link, network(), crypto).exists(PathUtil.get("album/song.mp3")));
        Assert.assertEquals(SyncStatus.ERROR, new PairStatus(peergosDir, newPair).getStatus());
        Assert.assertEquals(FLATPAK ? "Restart Peergos to start syncing " + notYetSeen : NOT_FLATPAK, new PairStatus(peergosDir, newPair).getMessage());

        Path movedAway = base.resolve("elsewhere");
        Files.move(local, movedAway);
        Assert.assertFalse(sync(links, locals, peergosDir, status, DirectorySync::log));
        assertMissing(new PairStatus(peergosDir, pair), local);
        Assert.assertEquals(FLATPAK ? "Restart Peergos to start syncing " + notYetSeen : NOT_FLATPAK, new PairStatus(peergosDir, newPair).getMessage());
        // nothing is deleted on either side, nor the folder made again here
        PeergosSyncFS remote = DirectorySync.buildRemote(link, network(), crypto);
        Assert.assertTrue(remote.exists(PathUtil.get("album/song.mp3")));
        Assert.assertTrue(remote.exists(PathUtil.get("album/remote.mp3")));
        Assert.assertFalse(Files.exists(local));
        Assert.assertTrue(Files.exists(movedAway.resolve("album/song.mp3")));

        // put back, it picks up where it left off
        Files.move(movedAway, local);
        Assert.assertFalse(sync(links, locals, peergosDir, status, DirectorySync::log));
        Assert.assertEquals(SyncStatus.SYNCED, new PairStatus(peergosDir, pair).getStatus());
        remote = DirectorySync.buildRemote(link, network(), crypto);
        Assert.assertTrue(remote.exists(PathUtil.get("album/song.mp3")));
        Assert.assertTrue(remote.exists(PathUtil.get("album/remote.mp3")));
        Assert.assertTrue(Files.exists(local.resolve("album/song.mp3")));
        Assert.assertTrue(Files.exists(local.resolve("album/remote.mp3")));
    }

    /** A first sync stopped part way has still seen the folder */
    @Test
    public void aFolderWhoseFirstSyncStoppedPartWayIsMissing() throws Exception {
        UserContext context = signIn();
        String link = syncedFolder(context, "videos");
        Path base = Files.createTempDirectory("peergos-sync");
        Path local = base.resolve("videos");
        Files.createDirectories(local);
        // large enough to be sent ahead of the full sync, which the stop then cuts off
        Files.write(local.resolve("big.mp4"), randomBytes(2 * 1024 * 1024));
        Path peergosDir = Files.createTempDirectory("peergos-dir");
        SyncRunner.StatusHolder status = new SyncRunner.StatusHolder();
        Assert.assertFalse(sync(List.of(link), List.of(local), peergosDir, status, m -> {
            DirectorySync.log(m);
            if (m.startsWith("Checking files on this device"))
                status.cancel();
        }));
        try (SyncState state = new JdbcTreeState(DirectorySync.getSyncStateDbPath(peergosDir, linkPath(link), local.toString()).toString())) {
            Assert.assertFalse(state.hasCompletedSync());
            Assert.assertEquals(1, state.filesCount());
        }

        Path movedAway = base.resolve("elsewhere");
        Files.move(local, movedAway);
        Assert.assertFalse(sync(List.of(link), List.of(local), peergosDir, status, DirectorySync::log));
        assertMissing(new PairStatus(peergosDir, DirectorySync.pairHash(linkPath(link), local.toString())), local);
        Assert.assertTrue(DirectorySync.buildRemote(link, network(), crypto).exists(PathUtil.get("big.mp4")));
    }
}
