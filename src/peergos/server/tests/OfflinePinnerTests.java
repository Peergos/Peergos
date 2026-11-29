package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.*;

import static peergos.server.tests.PeergosNetworkUtils.ensureSignedUp;
import static peergos.server.tests.PeergosNetworkUtils.generateUsername;

public class OfflinePinnerTests {
    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.buildArgs().with("useIPFS", "false");
    private static UserService service;
    private static final Random random = new Random(7);

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    private static NetworkAccess network() {
        return NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    private static FileWrapper upload(UserContext context, String name) {
        byte[] data = new byte[10_000];
        random.nextBytes(data);
        context.getUserRoot().join().uploadOrReplaceFile(name, AsyncReader.build(data), 0, data.length,
                context.network, crypto, x -> {}).join();
        return context.getByPath(PathUtil.get(context.username, name)).join().get();
    }

    private static List<OfflinePinner.Group> groups(FileWrapper f, UserContext context) {
        return OfflineCaps.collect(f, "/" + context.username, context).join().stream()
                .map(g -> new OfflinePinner.Group(PublicKeyHash.fromString(g.owner), PublicKeyHash.fromString(g.writer),
                        Arrays.stream(g.caps).map(ChunkMirrorCap::fromString).collect(Collectors.toList())))
                .collect(Collectors.toList());
    }

    private static void await(Supplier<Boolean> condition, String what) throws Exception {
        long end = System.currentTimeMillis() + 30_000;
        while (! condition.get()) {
            if (System.currentTimeMillis() > end)
                throw new AssertionError("Timed out waiting for " + what);
            Thread.sleep(100);
        }
    }

    private static boolean synced(OfflinePinner pinner) {
        List<Map<String, Object>> writers = (List<Map<String, Object>>) pinner.status().get("writers");
        return ! writers.isEmpty() && writers.stream().allMatch(w -> (Boolean) w.get("synced"));
    }

    @Test
    public void dropsThePinOfADeletedFile() throws Exception {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network(), crypto);
        FileWrapper kept = upload(context, "kept.bin");
        FileWrapper deleted = upload(context, "deleted.bin");

        Path dir = Files.createTempDirectory("offline-pins");
        PinnedBlockCache cache = new PinnedBlockCache(new FileBlockCache(dir.resolve("lru"), 100_000_000L),
                new FileBlockCache(dir.resolve("blocks"), Long.MAX_VALUE, false));
        OfflinePinner pinner = new OfflinePinner(cache, dir, new UnauthedCachingStorage(service.storage, cache, crypto.hasher),
                service.mutable, crypto.hasher);
        pinner.start(200);

        PublicKeyHash keptWriter = kept.getPointer().capability.writer;
        byte[] keptKey = kept.getPointer().capability.getMapKey();
        PublicKeyHash deletedWriter = deleted.getPointer().capability.writer;
        byte[] deletedKey = deleted.getPointer().capability.getMapKey();
        pinner.add(keptWriter, keptKey, groups(kept, context));
        pinner.add(deletedWriter, deletedKey, groups(deleted, context));
        // never seen in the champ, as from a stale pointer, so it is kept
        byte[] neverFound = crypto.random.randomBytes(32);
        pinner.add(keptWriter, neverFound, groups(kept, context));
        await(() -> synced(pinner), "the pins to resolve");
        long sizeBefore = (Long) pinner.status().get("size");

        context.getUserRoot().join().getChild(deleted.getName(), crypto.hasher, context.network).join().get()
                .remove(context.getUserRoot().join(), PathUtil.get(context.username, deleted.getName()), context).join();

        await(() -> ! pinner.isPinned(deletedWriter, deletedKey), "the deleted file's pin to be dropped");
        await(() -> synced(pinner), "the pins to resolve again");
        Assert.assertTrue(pinner.isPinned(keptWriter, keptKey));
        Assert.assertTrue(pinner.isPinned(keptWriter, neverFound));
        Assert.assertEquals(2L, ((Number) pinner.status().get("pins")).longValue());
        Assert.assertTrue((Long) pinner.status().get("size") < sizeBefore);
    }
}
