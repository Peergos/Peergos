package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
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
        return network(service.storage);
    }

    private static NetworkAccess network(ContentAddressedStorage storage) {
        return NetworkAccess.buildBuffered(storage, service.bats, service.coreNode, service.account,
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
        return groups(OfflineCaps.collect(f, "/" + context.username, context).join());
    }

    private static List<OfflinePinner.Group> groups(List<OfflineCaps> caps) {
        return caps.stream()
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

    /** The caches and pinner as the Android app makes them at each start */
    private static OfflinePinner startApp(Path dir) {
        PinnedBlockCache cache = new PinnedBlockCache(new FileBlockCache(dir.resolve("lru"), 100_000_000L),
                new FileBlockCache(dir.resolve("blocks"), Long.MAX_VALUE, false));
        return new OfflinePinner(cache, dir, new UnauthedCachingStorage(service.storage, cache, crypto.hasher),
                service.mutable, crypto.hasher);
    }

    @Test
    public void startsAfterACrashLeftItsFilesEmpty() throws Exception {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network(), crypto);
        FileWrapper kept = upload(context, "kept.bin");
        PublicKeyHash writer = kept.getPointer().capability.writer;
        byte[] key = kept.getPointer().capability.getMapKey();
        Path dir = Files.createTempDirectory("offline-pins");

        OfflinePinner first = startApp(dir);
        first.add(writer, key, groups(kept, context));
        await(() -> synced(first), "the pin to resolve");
        OfflinePinner second = startApp(dir);
        Assert.assertTrue("a pin is kept over a restart", second.isPinned(writer, key));
        await(() -> synced(second), "the pin to resolve again");

        // as a crash soon after they were written left them, before they were synced
        Files.write(dir.resolve("lru/config.json"), new byte[0]);
        Files.write(dir.resolve("blocks/config.json"), new byte[0]);
        Files.write(dir.resolve("pins.cbor"), new byte[0]);
        OfflinePinner third = startApp(dir);
        Assert.assertFalse("an empty pin file has no pins", third.isPinned(writer, key));
        Assert.assertEquals(100_000_000L, new FileBlockCache(dir.resolve("lru"), 100_000_000L).getMaxSize());
        Assert.assertEquals(Long.MAX_VALUE, new FileBlockCache(dir.resolve("blocks"), Long.MAX_VALUE, false).getMaxSize());

        third.add(writer, key, groups(kept, context));
        await(() -> synced(third), "the pin to resolve after the crash");
        Assert.assertTrue("pins are kept again", startApp(dir).isPinned(writer, key));
    }

    private static List<Path> blockFiles(Path dir) {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(f -> f.toString().endsWith(".data")).collect(Collectors.toList());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static boolean whole(Path block) {
        try {
            String name = block.getFileName().toString();
            byte[] data = Files.exists(block) ? Files.readAllBytes(block) : new byte[0];
            return data.length > 0 && Arrays.equals(crypto.hasher.sha256(data).join(),
                    DirectS3BlockStore.keyToHash(name.substring(0, name.length() - ".data".length())).getHash());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    public void fetchesAgainBlocksACrashLeftEmpty() throws Exception {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network(), crypto);
        FileWrapper kept = upload(context, "kept.bin");
        Path dir = Files.createTempDirectory("offline-pins");
        OfflinePinner first = startApp(dir);
        first.add(kept.getPointer().capability.writer, kept.getPointer().capability.getMapKey(), groups(kept, context));
        await(() -> synced(first), "the pin to resolve");
        List<Path> pinned = blockFiles(dir.resolve("blocks"));
        Assert.assertFalse(pinned.isEmpty());

        // as a crash soon after they were written left them, before they were synced, the cached copies too, and one lost
        for (Path block : blockFiles(dir))
            Files.write(block, new byte[0]);
        Files.delete(pinned.get(0));
        startApp(dir).start(200);
        await(() -> pinned.stream().allMatch(OfflinePinnerTests::whole), "the empty blocks to be fetched again");
    }

    private static Set<Cid> fragments(FileWrapper f) {
        return f.getPointer().fileAccess.toCbor().links().stream().map(h -> (Cid) h).collect(Collectors.toSet());
    }

    private static void overwrite(UserContext context, String name) {
        byte[] data = new byte[10_000];
        random.nextBytes(data);
        context.getByPath(PathUtil.get(context.username, name)).join().get()
                .overwriteFile(AsyncReader.build(data), data.length, context.network, crypto, x -> {}).join();
    }

    private static void awaitKept(OfflinePinner pinner, FileBlockCache kept, UserContext context, String what) throws Exception {
        Set<Cid> read = fragments(context.getByPath(PathUtil.get(context.username, "read.bin")).join().get());
        read.addAll(fragments(context.getUserRoot().join()));
        Set<Cid> listed = fragments(context.getByPath(PathUtil.get(context.username, "listed.bin")).join().get());
        Assert.assertFalse(read.isEmpty() || listed.isEmpty());
        await(() -> synced(pinner) && read.stream().allMatch(kept::hasBlock), what + " to be kept");
        Assert.assertTrue("a file the sign in only listed is not kept", listed.stream().noneMatch(kept::hasBlock));
    }

    /** As the file with the keys of our contacts is: every sign in reads it, and it is written again later */
    @Test
    public void keepsLaterVersionsOfWhatASignInRead() throws Exception {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network(), crypto);
        upload(context, "read.bin");
        upload(context, "listed.bin");
        Path dir = Files.createTempDirectory("offline-pins");
        FileBlockCache kept = new FileBlockCache(dir.resolve("blocks"), Long.MAX_VALUE, false);

        OfflineCaps.startRecording();
        UserContext signedIn = UserContext.signIn(context.username, "password", mfa -> null, network(), crypto).join();
        signedIn.getUserRoot().join().getChildren(crypto.hasher, signedIn.network).join();
        Serialize.readFully(signedIn.getByPath(PathUtil.get(context.username, "read.bin")).join().get(),
                crypto, signedIn.network).join();
        OfflineLogin login = OfflineCaps.stopRecording(signedIn);

        OfflinePinner first = startApp(dir);
        first.setLogin(PublicKeyHash.fromString(login.owner), groups(Arrays.asList(login.groups)),
                Arrays.stream(login.fragments).map(Cid::decode).collect(Collectors.toSet()));
        awaitKept(first, kept, context, "what the sign in read");

        overwrite(context, "read.bin");
        overwrite(context, "listed.bin");
        for (int i = 0; i < 40; i++)
            upload(context, "more" + i + ".bin");
        Assert.assertFalse("the home folder lists enough to have fragments", fragments(context.getUserRoot().join()).isEmpty());
        OfflinePinner second = startApp(dir);
        awaitKept(second, kept, context, "a later version");

        FileWrapper chosen = upload(context, "chosen.bin");
        overwrite(context, "read.bin");
        second.add(chosen.getPointer().capability.writer, chosen.getPointer().capability.getMapKey(), groups(chosen, context));
        awaitKept(second, kept, context, "a version as recent as the user's choice of another file");
    }

    /** The pins are only refreshed every few minutes, so an app closed soon after a change has nothing else to go on */
    @Test
    public void signsInFromWhatWeWrote() throws Exception {
        BlockCache cache = new FileBlockCache(Files.createTempDirectory("offline-lru"), 100_000_000L);
        UserContext context = ensureSignedUp(generateUsername(random), "password",
                network(new UnauthedCachingStorage(service.storage, cache, crypto.hasher)), crypto);
        upload(context, "new.bin");

        ContentAddressedStorage unreachable = new DelegatingStorage(service.storage) {
            @Override
            public ContentAddressedStorage directToOrigin() {
                return this;
            }

            @Override
            public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
                return Futures.errored(new ConnectException());
            }

            @Override
            public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner, Cid root, List<ChunkMirrorCap> caps, Optional<Cid> committedRoot) {
                return Futures.errored(new ConnectException());
            }

            @Override
            public CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash owner, List<Cid> hashes, List<BatWithId> bats,
                                                                               Hasher h, ProgressConsumer<Long> monitor, double spaceIncreaseFactor) {
                return Futures.errored(new ConnectException());
            }
        };
        NetworkAccess offline = network(new UnauthedCachingStorage(unreachable, cache, crypto.hasher));
        await(() -> {
            try {
                FileWrapper file = UserContext.signIn(context.username, "password", mfa -> null, offline, crypto).join()
                        .getByPath(PathUtil.get(context.username, "new.bin")).join().get();
                return Serialize.readFully(file, crypto, offline).join().length == file.getSize();
            } catch (Exception e) {
                return false;
            }
        }, "an offline sign in to read the new file");
    }
}
