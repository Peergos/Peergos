package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

/** A file claiming a chunk size no client uses must not break its folder: list, rename, move and delete still work,
 *  only its data is refused. */
public class UnsupportedChunkSizeTests {
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    private static UserService service;
    private static final Crypto crypto = Main.initCrypto();
    private final Random random = new Random(42);

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    private NetworkAccess network() {
        return NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    private UserContext user() {
        UserContext user = PeergosNetworkUtils.ensureSignedUp(PeergosNetworkUtils.generateUsername(random), "password",
                network(), crypto);
        user.getUserRoot().join().mkdir("dir", user.network, false, user.mirrorBatId(), crypto).join();
        return user;
    }

    private static Path dirPath(UserContext user) {
        return PathUtil.get(user.username, "dir");
    }

    private static FileWrapper dir(UserContext user) {
        return user.getByPath(dirPath(user)).join().get();
    }

    private void plant(UserContext user, String name, int chunkSize) {
        byte[] data = new byte[6 * 1024 * 1024];
        random.nextBytes(data);
        dir(user).uploadOrReplaceFile(name, AsyncReader.build(data), data.length, user.network, crypto, () -> false, x -> {}).join();
        FileWrapper file = user.getByPath(dirPath(user).resolve(name)).join().get();
        file.setProperties(file.getFileProperties().withChunkSize(chunkSize), crypto.hasher, user.network, Optional.of(dir(user))).join();
    }

    private static Set<String> names(UserContext user) {
        return dir(user).getChildren(crypto.hasher, user.network).join().stream()
                .map(FileWrapper::getName)
                .collect(Collectors.toSet());
    }

    private static AbsoluteCapability secondChunk(FileWrapper f) {
        AbsoluteCapability cap = f.getPointer().capability;
        Pair<byte[], Optional<Bat>> label = FileProperties.calculateMapKey(f.getFileProperties().streamSecret.get(),
                cap.getMapKey(), cap.bat, Chunk.LEGACY_SIZE, Chunk.LEGACY_SIZE, crypto.hasher).join();
        return cap.withMapKey(label.left, label.right);
    }

    private static boolean present(UserContext user, AbsoluteCapability cap) {
        Snapshot s = user.network.synchronizer.getValue(cap.owner, cap.writer).join();
        return user.network.getMetadata(s.get(cap.writer), cap).join().isPresent();
    }

    @Test
    public void folderWithUnsupportedChunkSizeStaysUsable() {
        for (int chunkSize : new int[] {1 << 23, 0}) {
            UserContext user = user();
            plant(user, "bad", chunkSize);
            dir(user).uploadOrReplaceFile("good", AsyncReader.build(new byte[] {1, 2, 3}), 3, user.network, crypto, () -> false, x -> {}).join();

            Assert.assertEquals(Set.of("bad", "good"), names(user));

            FileWrapper bad = user.getByPath(dirPath(user).resolve("bad")).join().get();
            Assert.assertFalse(bad.getFileProperties().hasSupportedChunkSize());
            try {
                bad.getInputStream(user.network, crypto, x -> {}).join();
                Assert.fail("Read a file with an unsupported chunk size");
            } catch (Exception expected) {}

            bad.rename("renamed", dir(user), dirPath(user).resolve("bad"), user).join();
            Assert.assertEquals(Set.of("renamed", "good"), names(user));
            FileWrapper renamed = user.getByPath(dirPath(user).resolve("renamed")).join().get();
            Assert.assertFalse(renamed.getFileProperties().hasSupportedChunkSize());

            user.getUserRoot().join().mkdir("other", user.network, false, user.mirrorBatId(), crypto).join();
            FileWrapper other = user.getByPath(PathUtil.get(user.username, "other")).join().get();
            renamed.moveTo(other, dir(user), dirPath(user).resolve("renamed"), user, () -> Futures.of(true)).join();
            Assert.assertEquals(Set.of("good"), names(user));
            FileWrapper moved = user.getByPath(PathUtil.get(user.username, "other", "renamed")).join().get();

            AbsoluteCapability second = secondChunk(moved);
            Assert.assertTrue(present(user, second));
            moved.remove(user.getByPath(PathUtil.get(user.username, "other")).join().get(),
                    PathUtil.get(user.username, "other", "renamed"), user).join();
            Assert.assertTrue(user.getByPath(PathUtil.get(user.username, "other", "renamed")).join().isEmpty());
            Assert.assertFalse(present(user, second));

            plant(user, "bad2", chunkSize);
            AbsoluteCapability second2 = secondChunk(user.getByPath(dirPath(user).resolve("bad2")).join().get());
            dir(user).remove(user.getUserRoot().join(), dirPath(user), user).join();
            Assert.assertTrue(user.getByPath(dirPath(user)).join().isEmpty());
            Assert.assertFalse(present(user, second2));
        }
    }
}
