package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.sync.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.io.RandomAccessFile;
import java.nio.file.*;
import java.util.stream.*;
import java.util.*;
import java.util.function.Function;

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

    private static void sync(LocalFileSystem local, PeergosSyncFS remote, SyncState state) throws Exception {
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);
    }


    private class Pair2 {
        final UserContext user = signIn("tru" + Math.abs(random.nextInt() % 1_000_000));
        final Path root = PathUtil.get(user.username, "sync");
        final Path base = Files.createTempDirectory("peergos-sync");
        final LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        final SyncState state = new JdbcTreeState(":memory:");
        final String link;

        Pair2() throws Exception {
            user.getUserRoot().join().mkdir("sync", user.network, false, user.mirrorBatId(), crypto).join();
            link = user.createSecretLink(root.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false).join()
                    .toLinkString(user.signer.publicKeyHash);
        }

        void sync() throws Exception {
            PeergosSyncMissingLocalFilesTests.sync(local, DirectorySync.buildRemote(link, user.network, crypto), state);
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
        Pair2 p = new Pair2();
        for (int i = 0; i < 13; i++)
            Files.write(p.base.resolve("file" + i + ".txt"), ("file " + i).getBytes());
        p.sync();
        Assert.assertEquals(13, p.remoteFiles());
        for (int i = 0; i < 13; i++)
            Files.delete(p.base.resolve("file" + i + ".txt"));
        try {
            p.sync();
        } catch (IllegalStateException refused) {}
        Assert.assertEquals("files left in Drive", 13, p.remoteFiles());
    }

    @Test
    public void replacedWithALinkIsNotDeletedInDrive() throws Exception {
        Pair2 p = new Pair2();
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
            Assert.assertTrue("a deleted file still is", p.user.getByPath(p.root.resolve("gone.txt")).join().isEmpty());
            Assert.assertTrue(Files.isSymbolicLink(p.base.resolve("file.txt")) && Files.isSymbolicLink(p.base.resolve("docs")));
        }
        // and once the links are gone, so are they
        Files.delete(p.base.resolve("file.txt"));
        Files.delete(p.base.resolve("docs"));
        p.sync();
        Assert.assertTrue(p.user.getByPath(p.root.resolve("file.txt")).join().isEmpty());
        Assert.assertTrue(p.user.getByPath(p.root.resolve("docs")).join().isEmpty());
        Assert.assertEquals("elsewhere", Files.readString(elsewhere.resolve("file.txt")));
        Assert.assertEquals("a", Files.readString(elsewhere.resolve("docs/deep/a.txt")));
    }
}
