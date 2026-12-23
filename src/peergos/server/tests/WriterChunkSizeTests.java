package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.sync.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

/** Clients before v1.35 read every file at the legacy chunk size, and can reach only Ed25519 writing spaces, so a
 *  file made in one gets the legacy size, however its maker hashed it. */
public class WriterChunkSizeTests {
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    private static UserService service;
    private static final Crypto crypto = Main.initCrypto();
    private static boolean hybridBefore;
    private static final Random random = new Random();

    @BeforeClass
    public static void init() {
        hybridBefore = SigningKeyPair.HYBRID_WRITERS;
        service = Main.PKI_INIT.main(args).localApi;
    }

    @After
    public void reset() {
        SigningKeyPair.HYBRID_WRITERS = hybridBefore;
    }

    private NetworkAccess network() {
        return NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    private UserContext user(boolean hybrid) {
        SigningKeyPair.HYBRID_WRITERS = hybrid;
        UserContext user = PeergosNetworkUtils.ensureSignedUp(PeergosNetworkUtils.generateUsername(random), "password",
                network(), crypto);
        user.getUserRoot().join().mkdir("dir", user.network, false, user.mirrorBatId(), crypto).join();
        return user;
    }

    private byte[] random(int size) {
        byte[] data = new byte[size];
        random.nextBytes(data);
        return data;
    }

    private static HashTree tree(byte[] data, int chunkSize) {
        return HashTree.build(AsyncReader.build(data), 0, data.length, chunkSize, crypto.hasher).join();
    }

    private static FileWrapper get(UserContext user, Path path) {
        return user.getByPath(path).join().get();
    }

    /** The file holds data, at chunkSize, with the hash of it at that size */
    private static void assertStored(UserContext user, Path path, byte[] data, int chunkSize) {
        FileWrapper f = get(user, path);
        Assert.assertEquals(chunkSize, f.getFileProperties().chunkSize);
        Assert.assertEquals(Optional.of(tree(data, chunkSize).branch(0)), f.getFileProperties().treeHash);
        Assert.assertArrayEquals(data, Serialize.readFully(f.getInputStream(user.network, crypto, x -> {}).join(), f.getSize()).join());
    }

    /** As the CLI and the browser put a folder: hashed before the destination is known, at a new file's size */
    private static void putFolder(UserContext user, Path into, String name, byte[] data) {
        FileWrapper.FileUploadProperties file = new FileWrapper.FileUploadProperties(name, () -> AsyncReader.build(data),
                0, data.length, Optional.empty(), Optional.of(tree(data, FileProperties.chunkSizeForNewFiles())), false, true, x -> {});
        get(user, into).uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(List.of(), List.of(file))),
                user.mirrorBatId(), user.network, crypto, user.getTransactionService(),
                x -> Futures.of(true), x -> Futures.of(true), () -> true).join();
    }

    @Test
    public void aNewFileTakesItsSizeFromItsWriter() {
        UserContext legacy = user(false);
        Path legacyDir = PathUtil.get(legacy.username, "dir");
        Assert.assertEquals(PublicSigningKey.Type.Ed25519, get(legacy, legacyDir).signingPair().secret.type());
        Assert.assertEquals(Chunk.LEGACY_SIZE, get(legacy, legacyDir).chunkSizeForNewChild());
        byte[] data = random(9 * 1024 * 1024);
        putFolder(legacy, legacyDir, "a", data);
        assertStored(legacy, legacyDir.resolve("a"), data, Chunk.LEGACY_SIZE);

        UserContext hybrid = user(true);
        Path hybridDir = PathUtil.get(hybrid.username, "dir");
        Assert.assertNotEquals(PublicSigningKey.Type.Ed25519, get(hybrid, hybridDir).signingPair().secret.type());
        Assert.assertEquals(FileProperties.chunkSizeForNewFiles(), get(hybrid, hybridDir).chunkSizeForNewChild());
        putFolder(hybrid, hybridDir, "a", data);
        assertStored(hybrid, hybridDir.resolve("a"), data, FileProperties.chunkSizeForNewFiles());
    }

    @Test
    public void aFileCopiedIntoAnEd25519SpaceGetsTheLegacySize() {
        UserContext owner = user(false);
        Path shared = PathUtil.get(owner.username, "dir");
        UserContext writer = user(true);
        PeergosNetworkUtils.friendBetweenGroups(List.of(owner), List.of(writer));
        SigningKeyPair.HYBRID_WRITERS = false;
        owner.shareWriteAccessWith(shared, Set.of(writer.username)).join();
        Assert.assertEquals(Chunk.LEGACY_SIZE, get(writer, shared).chunkSizeForNewChild());

        SigningKeyPair.HYBRID_WRITERS = true;
        byte[] data = random(9 * 1024 * 1024);
        Path own = PathUtil.get(writer.username, "dir");
        putFolder(writer, own, "a", data);
        assertStored(writer, own.resolve("a"), data, FileProperties.chunkSizeForNewFiles());

        get(writer, own.resolve("a")).copyTo(get(writer, shared), writer).join();
        assertStored(owner, shared.resolve("a"), data, Chunk.LEGACY_SIZE);
    }

    @Test
    public void syncIntoAnEd25519SpaceUploadsAtTheLegacySizeOnce() throws Exception {
        UserContext owner = user(false);
        Path remoteRoot = PathUtil.get(owner.username, "dir");
        String link = owner.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(owner.signer.publicKeyHash);
        SigningKeyPair.HYBRID_WRITERS = true;
        Path base = Files.createTempDirectory("peergos-sync");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        PeergosSyncFS remote = DirectorySync.buildRemote(link, owner.network.clear(), crypto);
        SyncState state = new JdbcTreeState(":memory:");
        byte[] data = random(9 * 1024 * 1024);
        Files.write(base.resolve("a"), data);

        sync(local, remote, state);
        assertStored(owner, remoteRoot.resolve("a"), data, Chunk.LEGACY_SIZE);
        Assert.assertEquals(Chunk.LEGACY_SIZE, state.byPath("a").chunkSize);
        MaybeMultihash uploaded = get(owner, remoteRoot.resolve("a")).getPointer().fileAccess.committedHash();

        sync(local, remote, state);
        Assert.assertEquals(uploaded, get(owner, remoteRoot.resolve("a")).getPointer().fileAccess.committedHash());
        Assert.assertArrayEquals(data, Files.readAllBytes(base.resolve("a")));
    }

    private static void sync(LocalFileSystem local, PeergosSyncFS remote, SyncState state) throws Exception {
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);
    }
}
