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

/** Files that aren't on this device any more, without having been deleted by the user */
public class PeergosSyncMissingLocalFilesTests {
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    private static UserService service;
    private static final Crypto crypto = Main.initCrypto();
    private final Random random = new Random();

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

    private class SyncedFolder {
        final UserContext user = signIn("tru" + Math.abs(random.nextInt() % 1_000_000));
        final Path root = PathUtil.get(user.username, "sync");
        final Path base = Files.createTempDirectory("peergos-sync");
        final LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        final SyncState state = new JdbcTreeState(":memory:");
        final String link;
        final AtomicBoolean stopped = new AtomicBoolean(false);

        SyncedFolder() throws Exception {
            user.getUserRoot().join().mkdir("sync", user.network, false, user.mirrorBatId(), crypto).join();
            link = user.createSecretLink(root.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false).join()
                    .toLinkString(user.signer.publicKeyHash);
        }

        void sync() throws Exception {
            sync("never", () -> {});
        }

        /** One pass, in which something happens as it logs a line that starts with step */
        void sync(String step, Runnable atStep) throws Exception {
            DirectorySync.syncDir(local, DirectorySync.buildRemote(link, user.network, crypto), true, true, null, null, state, 32, 5,
                    Files.createTempDirectory("peergos-sync"), crypto, stopped::get, line -> {
                        DirectorySync.log(line);
                        if (line.startsWith(step))
                            atStep.run();
                    });
        }

        void addFiles(int count) throws Exception {
            for (int i = 0; i < count; i++)
                Files.write(base.resolve("file" + i + ".txt"), ("file " + i).getBytes());
        }

        void deleteFiles(int count) {
            for (int i = 0; i < count; i++)
                base.resolve("file" + i + ".txt").toFile().delete();
        }

        void assertRefused(String step, Runnable atStep) throws Exception {
            try {
                sync(step, atStep);
            } catch (IllegalStateException refused) {
                return;
            }
            Assert.fail("synced a folder that lost its files");
        }

        boolean inDrive(String path) {
            return user.getByPath(root.resolve(path)).join().isPresent();
        }

        FileWrapper get(String path) {
            return user.getByPath(root.resolve(path)).join().get();
        }

        byte[] remote(String path) {
            FileWrapper f = get(path);
            return Serialize.readFully(f.getInputStream(user.network, crypto, x -> {}).join(), f.getSize()).join();
        }

        long remoteFiles() {
            return get("").getChildren(crypto.hasher, user.network).join().size();
        }
    }

    /** For example a disk that isn't mounted */
    @Test
    public void anEmptiedFolderDoesntDeleteWhatIsInDrive() throws Exception {
        SyncedFolder p = new SyncedFolder();
        p.addFiles(13);
        p.sync();
        Assert.assertEquals(13, p.remoteFiles());
        // they go while the pass is under way, and are still gone in the next one
        p.assertRefused("Checking files on this device", () -> p.deleteFiles(13));
        p.assertRefused("never", () -> {});
        Assert.assertEquals("files left in Drive", 13, p.remoteFiles());
        // deleting them in Drive says they weren't missing by accident
        for (int i = 0; i < 13; i++)
            p.get("file" + i + ".txt").remove(p.get(""), p.root.resolve("file" + i + ".txt"), p.user).join();
        p.sync();
        Assert.assertEquals("nothing left to sync", 0, p.state.filesCount());
    }

    @Test
    public void anInterruptedDownloadDoesntFillAnEmptiedFolder() throws Exception {
        SyncedFolder p = new SyncedFolder();
        p.addFiles(13);
        p.sync();
        p.get("").uploadOrReplaceFile("new.txt", AsyncReader.build("new".getBytes()), 3, p.user.network, crypto,
                () -> false, x -> {}).join();
        try {
            p.sync("Sync Local: Copying new.txt", () -> p.stopped.set(true));
            Assert.fail("not stopped");
        } catch (RuntimeException stopped) {}
        p.stopped.set(false);
        Assert.assertEquals(1, p.state.getInProgressCopies().size());
        p.deleteFiles(13);
        p.assertRefused("never", () -> {});
        Assert.assertEquals("files left in Drive", 14, p.remoteFiles());
        // and it is finished once they are back
        p.addFiles(13);
        p.sync();
        Assert.assertEquals("new", Files.readString(p.base.resolve("new.txt")));
        Assert.assertEquals(14, p.remoteFiles());
    }

    /** For example a folder from another computer, after the connection to it dropped */
    @Test
    public void whatCantBeReadIsNotDeletedInDrive() throws Exception {
        Assume.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        SyncedFolder p = new SyncedFolder();
        p.addFiles(1);
        Path docs = Files.createDirectory(p.base.resolve("docs"));
        Files.createDirectory(docs.resolve("empty"));
        Files.write(docs.resolve("a.txt"), "a".getBytes());
        p.sync();
        docs.toFile().setExecutable(false);
        // root can still read it
        Assume.assumeFalse(Files.exists(docs.resolve("a.txt")));
        // nor is it where a new file with the same contents was moved from
        Files.write(p.base.resolve("copy.txt"), "a".getBytes());
        p.sync();
        Assert.assertEquals("a", new String(p.remote("docs/a.txt")));
        Assert.assertEquals("a", new String(p.remote("copy.txt")));
        Assert.assertTrue(p.inDrive("docs/empty"));
        // it can be read again once the scan is done
        p.sync("Found", () -> docs.toFile().setExecutable(true));
        Assert.assertEquals("a", new String(p.remote("docs/a.txt")));
        Files.delete(docs.resolve("a.txt"));
        p.sync();
        Assert.assertFalse("a deleted file still is", p.inDrive("docs/a.txt"));
    }

    @Test
    public void aMoveThatLeavesALinkBehindIsSynced() throws Exception {
        SyncedFolder p = new SyncedFolder();
        Path docs = Files.createDirectory(p.base.resolve("docs"));
        Files.write(docs.resolve("a.txt"), "a".getBytes());
        p.sync();
        Files.move(docs, p.base.resolve("archive"));
        Files.createSymbolicLink(docs, p.base.resolve("archive"));
        for (int i = 0; i < 2; i++)
            p.sync();
        Assert.assertEquals("a", new String(p.remote("archive/a.txt")));
        Assert.assertFalse(p.inDrive("docs"));
    }

    @Test
    public void replacedWithALinkIsNotDeletedInDrive() throws Exception {
        SyncedFolder p = new SyncedFolder();
        Files.createDirectories(p.base.resolve("docs/deep"));
        Files.write(p.base.resolve("file.txt"), "file".getBytes());
        Files.write(p.base.resolve("gone.txt"), "gone".getBytes());
        Files.write(p.base.resolve("docs/deep/a.txt"), "a".getBytes());
        p.sync();
        Path elsewhere = Files.createTempDirectory("elsewhere");
        Files.write(elsewhere.resolve("file.txt"), "elsewhere".getBytes());
        Files.move(p.base.resolve("docs"), elsewhere.resolve("docs"));
        Files.createSymbolicLink(p.base.resolve("docs"), elsewhere.resolve("docs"));
        Files.delete(p.base.resolve("file.txt"));
        Files.createSymbolicLink(p.base.resolve("file.txt"), elsewhere.resolve("file.txt"));
        Files.delete(p.base.resolve("gone.txt"));
        for (int i = 0; i < 2; i++) {
            p.sync();
            Assert.assertEquals("file", new String(p.remote("file.txt")));
            Assert.assertEquals("a", new String(p.remote("docs/deep/a.txt")));
            Assert.assertFalse("a deleted file still is", p.inDrive("gone.txt"));
            Assert.assertTrue(Files.isSymbolicLink(p.base.resolve("file.txt")) && Files.isSymbolicLink(p.base.resolve("docs")));
        }
        // and once the links are gone, so are they
        Files.delete(p.base.resolve("file.txt"));
        Files.delete(p.base.resolve("docs"));
        p.sync();
        Assert.assertFalse(p.inDrive("file.txt"));
        Assert.assertFalse(p.inDrive("docs"));
        Assert.assertEquals("elsewhere", Files.readString(elsewhere.resolve("file.txt")));
        Assert.assertEquals("a", Files.readString(elsewhere.resolve("docs/deep/a.txt")));
    }
}
