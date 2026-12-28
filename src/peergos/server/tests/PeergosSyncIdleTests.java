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

/** A pass with nothing changed on either side compared every file, a query at a time, so a large folder kept a core
 *  busy between passes. */
public class PeergosSyncIdleTests {
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    private static final String IDLE = "No changes on either side";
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

    private class SyncedFolder {
        final UserContext context = PeergosNetworkUtils.ensureSignedUp("idle" + Math.abs(random.nextInt() % 1_000_000),
                "password", network(), crypto);
        final Path remoteRoot = PathUtil.get(context.username, "sync");
        final NetworkAccess syncNetwork = network();
        final Path base = Files.createTempDirectory("peergos-sync");
        final LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        // kept in a file, as the app keeps it, which a pass copies
        final SyncState state = new JdbcTreeState(Files.createTempFile("peergos-sync", ".sqlite").toString());
        final String link;

        SyncedFolder() throws Exception {
            context.getUserRoot().join().mkdir("sync", context.network, false, context.mirrorBatId(), crypto).join();
            link = context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                    .join().toLinkString(context.signer.publicKeyHash);
        }

        /** @return whether the pass found nothing to do */
        boolean sync(boolean syncLocalDeletes) throws Exception {
            List<String> log = new ArrayList<>();
            PeergosSyncFS remote = DirectorySync.buildRemote(link, syncNetwork, crypto);
            Assert.assertTrue(DirectorySync.syncDir(local, remote, syncLocalDeletes, true, context.signer.publicKeyHash,
                    syncNetwork, state, 32, 5, Files.createTempDirectory("peergos-sync"), crypto, () -> false, m -> {
                        DirectorySync.log(m);
                        log.add(m);
                    }));
            return log.contains(IDLE);
        }

        boolean sync() throws Exception {
            return sync(true);
        }

        /** The first passes save the versions their own writes left */
        void settle(boolean syncLocalDeletes) throws Exception {
            for (int i = 0; i < 3; i++)
                if (sync(syncLocalDeletes))
                    return;
            Assert.fail("Never settled into an idle pass");
        }

        Optional<FileWrapper> remote(String relPath) {
            return context.getByPath(remoteRoot.resolve(relPath)).join();
        }
    }

    private SyncedFolder populated() throws Exception {
        SyncedFolder p = new SyncedFolder();
        Files.createDirectories(p.base.resolve("dir/sub"));
        Files.createDirectories(p.base.resolve("empty"));
        for (String name : List.of("a", "b", "dir/c", "dir/sub/d"))
            Files.write(p.base.resolve(name), ("contents of " + name).getBytes());
        return p;
    }

    @Test
    public void unchangedPassesStayIdle() throws Exception {
        SyncedFolder p = populated();
        p.settle(true);
        Assert.assertTrue(p.sync());
        Assert.assertTrue(p.remote("dir/sub/d").isPresent());
        Assert.assertTrue(p.remote("empty").isPresent());
    }

    /** A name that is never synced has no synced version to match, and one such file kept every pass a full one */
    @Test
    public void ignoredFilesStayIdle() throws Exception {
        SyncedFolder p = populated();
        for (String name : List.of(".DS_Store", "dir/.DS_Store"))
            Files.write(p.base.resolve(name), "finder".getBytes());
        p.settle(true);
        Assert.assertTrue(p.sync());
        Assert.assertTrue(p.remote(".DS_Store").isEmpty());
        Assert.assertTrue(p.remote("dir/.DS_Store").isEmpty());
        // they don't stand in for a synced file that has gone
        Files.delete(p.base.resolve("a"));
        Assert.assertFalse(p.sync());
        Assert.assertTrue(p.remote("a").isEmpty());
        p.settle(true);
    }

    /** One that Drive holds too, as a version from before the name was ignored left it, has a synced version */
    @Test
    public void syncedIgnoredFilesStayIdle() throws Exception {
        SyncedFolder p = populated();
        p.settle(true);
        byte[] finder = "finder".getBytes();
        Files.write(p.base.resolve(".DS_Store"), finder);
        p.context.getByPath(p.remoteRoot).join().get().uploadOrReplaceFile(".DS_Store", AsyncReader.build(finder), 0,
                finder.length, p.context.network, crypto, x -> {}).join();
        // the same bytes at the same time on both sides are recorded as synced, whatever the name
        PeergosSyncFS drive = DirectorySync.buildRemote(p.link, p.syncNetwork, crypto);
        p.local.setModificationTime(p.local.resolve(".DS_Store"), drive.getLastModified(drive.resolve(".DS_Store")));
        p.settle(true);
        Assert.assertNotNull(p.state.byPath(".DS_Store"));
        Files.write(p.base.resolve(".DS_Store"), "rewritten".getBytes());
        Assert.assertTrue(p.sync());
        Files.delete(p.base.resolve(".DS_Store"));
        Assert.assertTrue(p.sync());
        Assert.assertEquals(finder.length, p.remote(".DS_Store").get().getSize());
        Files.delete(p.base.resolve("a"));
        Assert.assertFalse(p.sync());
        Assert.assertTrue(p.remote("a").isEmpty());
    }

    @Test
    public void localEditIsSynced() throws Exception {
        SyncedFolder p = populated();
        p.settle(true);
        byte[] edited = "edited here".getBytes();
        Files.write(p.base.resolve("dir/c"), edited);
        Assert.assertFalse(p.sync());
        Assert.assertEquals(edited.length, p.remote("dir/c").get().getSize());
        p.settle(true);
    }

    @Test
    public void localAddAndDeleteAreSynced() throws Exception {
        SyncedFolder p = populated();
        p.settle(true);
        Files.write(p.base.resolve("dir/new"), "new".getBytes());
        Files.delete(p.base.resolve("a"));
        Assert.assertFalse(p.sync());
        Assert.assertTrue(p.remote("dir/new").isPresent());
        Assert.assertTrue(p.remote("a").isEmpty());
        p.settle(true);
    }

    @Test
    public void newLocalFolderIsSynced() throws Exception {
        SyncedFolder p = populated();
        p.settle(true);
        Files.createDirectories(p.base.resolve("dir/newdir"));
        Assert.assertFalse(p.sync());
        Assert.assertTrue(p.remote("dir/newdir").isPresent());
    }

    @Test
    public void remoteEditIsSynced() throws Exception {
        SyncedFolder p = populated();
        p.settle(true);
        byte[] edited = "edited in drive".getBytes();
        p.remote("dir").get().uploadOrReplaceFile("c", AsyncReader.build(edited), 0, edited.length,
                p.context.network, crypto, x -> {}).join();
        Assert.assertFalse(p.sync());
        Assert.assertArrayEquals(edited, Files.readAllBytes(p.base.resolve("dir/c")));
        p.settle(true);
    }

    @Test
    public void unsyncedLocalDeleteStaysIdle() throws Exception {
        SyncedFolder p = populated();
        p.settle(false);
        Files.delete(p.base.resolve("dir/c"));
        Assert.assertFalse(p.sync(false));
        Assert.assertTrue(p.state.hasLocalDelete("dir/c"));
        Assert.assertTrue(p.sync(false));
        Assert.assertTrue(p.remote("dir/c").isPresent());
        Assert.assertFalse(Files.exists(p.base.resolve("dir/c")));
        Assert.assertTrue(p.state.hasLocalDelete("dir/c"));
        // syncing deletes from now on deletes it in Drive, rather than staying idle
        Assert.assertFalse(p.sync(true));
        Assert.assertTrue(p.remote("dir/c").isEmpty());
    }
}
