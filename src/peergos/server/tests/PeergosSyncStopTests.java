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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** A pass stopped between two of its steps returned as one that had finished, so the folder was marked synced */
public class PeergosSyncStopTests {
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

    private UserContext signIn() {
        return PeergosNetworkUtils.ensureSignedUp("ss" + Math.abs(random.nextInt() % 1_000_000), "password", network(), crypto);
    }

    /** A link to a new synced folder of the user's */
    private String syncedFolder(UserContext context) {
        context.getUserRoot().join().mkdir("music", context.network, false, context.mirrorBatId(), crypto).join();
        Path remoteRoot = PathUtil.get(context.username, "music");
        context.shareWriteAccessWith(remoteRoot, Collections.emptySet()).join();
        return context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(context.signer.publicKeyHash);
    }

    private static void put(PeergosSyncFS fs, String folder, String name, int size) {
        fs.uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(List.of(folder),
                List.of(new FileWrapper.FileUploadProperties(name, () -> AsyncReader.build(new byte[size]),
                        0, size, Optional.empty(), Optional.empty(), false, false, x -> {})))));
    }

    /** A stop throws to say so, rather than fail some other way */
    private static void assertStopped(RuntimeException e) {
        Assert.assertTrue(e.toString(), e.getMessage() != null && e.getMessage().startsWith("Sync cancelled"));
    }

    @Test
    public void passStoppedBetweenStepsIsNotSynced() throws Exception {
        UserContext context = signIn();
        String link = syncedFolder(context);
        String linkPath = UserContext.fromSecretLinksV2(List.of(link), List.of(() -> Futures.of("")), network(), crypto)
                .join().getEntryPath().join();
        Path base = Files.createTempDirectory("peergos-sync");
        Path peergosDir = Files.createTempDirectory("peergos-dir");
        SyncRunner.StatusHolder status = new SyncRunner.StatusHolder();
        String why = "Stopped for the test";
        Consumer<String> stopAfterTheScans = m -> {
            DirectorySync.log(m);
            if (m.startsWith("Found ") && m.contains(" remote files"))
                status.cancel(why);
        };

        Assert.assertTrue(DirectorySync.syncDirs(List.of(link), List.of(base.toString()), List.of(true), List.of(true), 32, 5,
                true, root -> new LocalFileSystem(Paths.get(root), crypto.hasher), peergosDir, status, DirectorySync::log,
                e -> {}, network(), crypto));
        put(DirectorySync.buildRemote(link, network(), crypto), "album", "song.mp3", 1000);

        boolean clean = DirectorySync.syncDirs(List.of(link), List.of(base.toString()), List.of(true), List.of(true), 32, 5,
                true, root -> new LocalFileSystem(Paths.get(root), crypto.hasher), peergosDir, status, stopAfterTheScans,
                e -> {}, network(), crypto);
        Assert.assertFalse(clean);
        Assert.assertFalse(Files.exists(base.resolve("album/song.mp3")));
        // a stop with a reason shows it
        PairStatus pair = new PairStatus(peergosDir, DirectorySync.pairHash(linkPath, base.toString()));
        Assert.assertEquals(SyncStatus.ERROR, pair.getStatus());
        Assert.assertEquals(Optional.of(why), pair.getError());

        // and syncDir itself throws, rather than return as if it had finished, here from a state of its own
        SyncState state = new JdbcTreeState(":memory:");
        NetworkAccess network = network();
        DirectorySync.syncDir(new LocalFileSystem(base, crypto.hasher), DirectorySync.buildRemote(link, network, crypto), true, true,
                context.signer.publicKeyHash, network, state, 32, 5, Files.createTempDirectory("peergos-sync"), crypto, () -> false,
                DirectorySync::log);
        put(DirectorySync.buildRemote(link, network(), crypto), "album", "more.mp3", 1000);
        AtomicBoolean stop = new AtomicBoolean(false);
        NetworkAccess network2 = network();
        try {
            DirectorySync.syncDir(new LocalFileSystem(base, crypto.hasher), DirectorySync.buildRemote(link, network2, crypto),
                    true, true, context.signer.publicKeyHash, network2, state, 32, 5, Files.createTempDirectory("peergos-sync"), crypto,
                    stop::get, m -> {
                        DirectorySync.log(m);
                        if (m.startsWith("Found ") && m.contains(" remote files"))
                            stop.set(true);
                    });
            Assert.fail("a stopped pass returned");
        } catch (RuntimeException e) {
            assertStopped(e);
        }
        Assert.assertFalse(Files.exists(base.resolve("album/more.mp3")));
    }

    /** The same with the stop landing during the downloads, as a file moved in Drive is moved here too */
    @Test
    public void passStoppedDuringTheDownloadsThrows() throws Exception {
        UserContext context = signIn();
        String link = syncedFolder(context);
        PeergosSyncFS otherDevice = DirectorySync.buildRemote(link, network(), crypto);
        put(otherDevice, "a", "x.mp3", 1000);
        Path base = Files.createTempDirectory("peergos-sync");
        SyncState state = new JdbcTreeState(":memory:");
        NetworkAccess network = network();
        DirectorySync.syncDir(new LocalFileSystem(base, crypto.hasher), DirectorySync.buildRemote(link, network, crypto), true, true,
                context.signer.publicKeyHash, network, state, 32, 5, Files.createTempDirectory("peergos-sync"), crypto, () -> false,
                DirectorySync::log);
        otherDevice.moveTo(PathUtil.get("a/x.mp3"), PathUtil.get("a/y.mp3"));
        put(otherDevice, "b", "z.mp3", 2000);
        AtomicBoolean stop = new AtomicBoolean(false);
        NetworkAccess network2 = network();
        try {
            DirectorySync.syncDir(new LocalFileSystem(base, crypto.hasher), DirectorySync.buildRemote(link, network2, crypto),
                    true, true, context.signer.publicKeyHash, network2, state, 32, 5, Files.createTempDirectory("peergos-sync"), crypto,
                    stop::get, m -> {
                        DirectorySync.log(m);
                        if (m.startsWith("Sync Local: Moving"))
                            stop.set(true);
                    });
            Assert.fail("a stopped pass returned");
        } catch (RuntimeException e) {
            assertStopped(e);
        }
        Assert.assertTrue(Files.exists(base.resolve("a/y.mp3")));
        Assert.assertFalse(Files.exists(base.resolve("b/z.mp3")));
    }

    /** The same with the stop landing once a batch of new small files is sent, before the check after it */
    @Test
    public void passStoppedOnceASmallFileBatchIsSentThrows() throws Exception {
        UserContext context = signIn();
        String link = syncedFolder(context);
        put(DirectorySync.buildRemote(link, network(), crypto), "b", "z.mp3", 2000);
        Path base = Files.createTempDirectory("peergos-sync");
        Files.createDirectories(base.resolve("a"));
        SyncState state = new JdbcTreeState(":memory:");
        NetworkAccess network = network();
        DirectorySync.syncDir(new LocalFileSystem(base, crypto.hasher), DirectorySync.buildRemote(link, network, crypto), true, true,
                context.signer.publicKeyHash, network, state, 32, 5, Files.createTempDirectory("peergos-sync"), crypto, () -> false,
                DirectorySync::log);
        Files.write(base.resolve("a/s.mp3"), new byte[1000]);
        put(DirectorySync.buildRemote(link, network(), crypto), "b", "y.mp3", 3000);
        AtomicBoolean stop = new AtomicBoolean(false);
        NetworkAccess network2 = network();
        UserContext linked = UserContext.fromSecretLinksV2(List.of(link), List.of(() -> Futures.of("")), network2, crypto).join();
        PeergosSyncFS stopsOnceSent = new PeergosSyncFS(linked, PathUtil.get(linked.getEntryPath().join())) {
            @Override
            public void uploadSubtree(Stream<FileWrapper.FolderUploadProperties> directories) {
                super.uploadSubtree(directories);
                stop.set(true);
            }
        };
        try {
            DirectorySync.syncDir(new LocalFileSystem(base, crypto.hasher), stopsOnceSent, true, true, context.signer.publicKeyHash,
                    network2, state, 32, 5, Files.createTempDirectory("peergos-sync"), crypto, stop::get, DirectorySync::log);
            Assert.fail("a stopped pass returned");
        } catch (RuntimeException e) {
            assertStopped(e);
        }
        Assert.assertTrue(stop.get());
        Assert.assertFalse(Files.exists(base.resolve("b/y.mp3")));
    }
}
