package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.stream.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** Replacing a file too big to commit at once: whenever it stops, the file is all old or all new. */
public class ReplaceLargeFileTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.buildArgs().with("useIPFS", "false");
    private static final int MiB = 1024 * 1024;
    // past the 20 MiB the network buffers before it commits
    private static final int OLD_SIZE = 47 * MiB + 13, NEW_SIZE = 52 * MiB + 7;
    private static final long RESIDUE_TOLERANCE = 200_000;
    private static final Random random = new Random(31);
    private static UserService service;

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    private static NetworkAccess network() {
        return NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    @Test
    public void stoppedPartWayKeepsTheOldFile() throws Exception {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network(), crypto);
        byte[] old = randomData(OLD_SIZE), replacement = randomData(NEW_SIZE);
        upload(context, home(context), "big", AsyncReader.build(old), old.length, x -> {}, () -> false);
        long withOld = usageWhen(context, u -> u >= OLD_SIZE);

        // 45 of 52 MiB: two commits' worth is stored by then
        stopped(() -> upload(context, home(context), "big", new UserTests.ThrowingStream(replacement, 45 * MiB), NEW_SIZE, x -> {}, () -> false));
        UserContext fresh = signIn(context);
        checkFileContents(old, file(fresh, home(fresh).resolve("big")), fresh);
        Assert.assertEquals(1, openTransactions(fresh));
        long grew = usageWhen(fresh, u -> u - withOld > 10 * MiB) - withOld;
        Assert.assertTrue("Some of the new contents should be stored, so that this tests something: " + grew, grew > 10 * MiB);

        // what it stored goes, and the file stays, when failed uploads are cleaned up
        fresh.cleanPartialUploads().join();
        fresh = signIn(context);
        checkFileContents(old, file(fresh, home(fresh).resolve("big")), fresh);
        Assert.assertEquals(0, openTransactions(fresh));
        long left = usageWhen(fresh, u -> u - withOld < RESIDUE_TOLERANCE) - withOld;
        Assert.assertTrue("What was stored should be freed, not " + left + " left", left < RESIDUE_TOLERANCE);
    }

    @Test
    public void replacedAgainFreesWhatTheFirstTryStored() throws Exception {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network(), crypto);
        long before = context.getSpaceUsage(false).join();
        byte[] old = randomData(OLD_SIZE), replacement = randomData(NEW_SIZE);
        upload(context, home(context), "big", AsyncReader.build(old), old.length, x -> {}, () -> false);
        stopped(() -> upload(context, home(context), "big", new UserTests.ThrowingStream(replacement, 45 * MiB), NEW_SIZE, x -> {}, () -> false));

        UserContext fresh = signIn(context);
        upload(fresh, home(fresh), "big", AsyncReader.build(replacement), NEW_SIZE, x -> {}, () -> false);
        UserContext again = signIn(context);
        checkFileContents(replacement, file(again, home(again).resolve("big")), again);
        Assert.assertEquals(0, openTransactions(again));
        long used = usageWhen(again, u -> u - before < NEW_SIZE + RESIDUE_TOLERANCE) - before;
        Assert.assertTrue("Only the new contents should count: " + used, used >= NEW_SIZE && used < NEW_SIZE + RESIDUE_TOLERANCE);
    }

    @Test
    public void cancelledKeepsTheOldFile() throws Exception {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network(), crypto);
        byte[] old = randomData(OLD_SIZE), replacement = randomData(NEW_SIZE);
        upload(context, home(context), "big", AsyncReader.build(old), old.length, x -> {}, () -> false);
        long withOld = usageWhen(context, u -> u >= OLD_SIZE);
        AtomicLong progress = new AtomicLong(0);
        stopped(() -> upload(context, home(context), "big", AsyncReader.build(replacement), NEW_SIZE,
                progress::addAndGet, () -> progress.get() > 45 * MiB));

        UserContext fresh = signIn(context);
        checkFileContents(old, file(fresh, home(fresh).resolve("big")), fresh);
        Assert.assertEquals(0, openTransactions(fresh));
        long left = usageWhen(fresh, u -> u - withOld < RESIDUE_TOLERANCE) - withOld;
        Assert.assertTrue("What was stored should be freed, not " + left + " left", left < RESIDUE_TOLERANCE);
    }

    @Test
    public void replacedKeepsTheFilesLinksAndPlace() throws Exception {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network(), crypto);
        long before = context.getSpaceUsage(false).join();
        // longer, shorter, a whole number of chunks, from one chunk, and from nothing
        int[][] sizes = {{OLD_SIZE, NEW_SIZE}, {NEW_SIZE, 25 * MiB + 3}, {30 * MiB, 40 * MiB}, {1000, 22 * MiB + 1}, {0, 21 * MiB}};
        for (int[] size : sizes) {
            String name = "big" + size[0];
            Path path = home(context).resolve(name);
            byte[] old = randomData(size[0]), replacement = randomData(size[1]);
            upload(context, home(context), name, AsyncReader.build(old), old.length, x -> {}, () -> false);
            FileWrapper first = file(context, path);
            AtomicLong progress = new AtomicLong(0);
            upload(context, home(context), name, AsyncReader.build(replacement), replacement.length, progress::addAndGet, () -> false);

            UserContext fresh = signIn(context);
            FileWrapper now = file(fresh, path);
            checkFileContents(replacement, now, fresh);
            Assert.assertEquals("The file's capability, which its links hold, should stay",
                    first.writableFilePointer(), now.writableFilePointer());
            Assert.assertEquals(first.getFileProperties().created, now.getFileProperties().created);
            Assert.assertEquals(replacement.length, now.getSize());
            Assert.assertEquals("The hash should be that of the new contents", HashTree.build(AsyncReader.build(replacement), 0,
                    replacement.length, now.getFileProperties().dataChunkSize(), crypto.hasher).join().rootHash,
                    now.getFileProperties().treeHash.get().rootHash);
            Assert.assertEquals("Progress should reach the end once", replacement.length + FileWrapper.THUMBNAIL_PROGRESS_OFFSET, progress.get());
            Assert.assertEquals(0, openTransactions(fresh));

            // and it can be written to as before
            byte[] part = randomData(3 * MiB);
            now.overwriteSectionJS(AsyncReader.build(part), 0, 2 * MiB, 0, 5 * MiB, Optional.empty(), fresh.network, crypto, x -> {}).join();
            System.arraycopy(part, 0, replacement, 2 * MiB, part.length);
            checkFileContents(replacement, file(fresh, path), fresh);
            file(fresh, path).remove(fresh.getByPath(home(fresh)).join().get(), path, fresh).join();
        }
        long left = usageWhen(context, u -> u - before < RESIDUE_TOLERANCE) - before;
        Assert.assertTrue("Every chunk, old and new, should go with the file, not " + left + " left", left < RESIDUE_TOLERANCE);
    }

    @Test
    public void cleanUpInAnotherSessionKeepsTheOldFile() throws Exception {
        cleanUpInAnotherSession();
    }

    @Test
    public void cleanUpInAnotherSessionKeepsTheOldFileInTrees() throws Exception {
        DirTree.setNewDirsAreTrees(true);
        try {
            cleanUpInAnotherSession();
        } finally {
            DirTree.setNewDirsAreTrees(false);
        }
    }

    private static void cleanUpInAnotherSession() throws Exception {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network(), crypto);
        Path folder = home(context);
        byte[] old = randomData(OLD_SIZE), replacement = randomData(NEW_SIZE);
        upload(context, folder, "big", AsyncReader.build(old), old.length, x -> {}, () -> false);
        UserContext other = signIn(context);
        AtomicLong progress = new AtomicLong(0);
        AtomicBoolean cleaned = new AtomicBoolean(false);
        stopped(() -> upload(context, folder, "big", AsyncReader.build(replacement), NEW_SIZE, n -> {
            if (progress.addAndGet(n) > 45 * MiB && cleaned.compareAndSet(false, true)) {
                Assert.assertEquals(1, openTransactions(other));
                other.cleanPartialUploads().join();
                Assert.assertEquals(0, openTransactions(other));
            }
        }, () -> false));
        Assert.assertTrue(cleaned.get());
        UserContext fresh = signIn(context);
        checkFileContents(old, file(fresh, folder.resolve("big")), fresh);
    }

    @Test
    public void cleanUpInTheSameSessionKeepsTheNewFile() throws Exception {
        UserContext sharer = ensureSignedUp(generateUsername(random), "password", network(), crypto);
        UserContext sharee = ensureSignedUp(generateUsername(random), "password", network(), crypto);
        Path folder = shareFolder(sharer, sharee);
        // in our home, and written over in place in our folder that has another writer, and in another user's
        cleanUpInTheSameSession(sharer, home(sharer));
        cleanUpInTheSameSession(sharer, folder);
        cleanUpInTheSameSession(sharee, folder);
    }

    /** The clean up starts part way through the replace, and then waits for it, holding what it read before. */
    private static void cleanUpInTheSameSession(UserContext context, Path folder) throws Exception {
        byte[] old = randomData(OLD_SIZE), replacement = randomData(NEW_SIZE);
        upload(context, folder, "big", AsyncReader.build(old), old.length, x -> {}, () -> false);
        AtomicLong progress = new AtomicLong(0);
        AtomicReference<CompletableFuture<Snapshot>> cleanUp = new AtomicReference<>();
        upload(context, folder, "big", AsyncReader.build(replacement), NEW_SIZE, n -> {
            if (progress.addAndGet(n) > 45 * MiB && cleanUp.get() == null)
                cleanUp.set(context.cleanPartialUploads());
        }, () -> false);
        cleanUp.get().exceptionally(t -> null).join();
        UserContext fresh = signIn(context);
        checkFileContents(replacement, file(fresh, folder.resolve("big")), fresh);
    }

    private static Path shareFolder(UserContext sharer, UserContext sharee) {
        friendBetweenGroups(Arrays.asList(sharer), Arrays.asList(sharee));
        sharer.getUserRoot().join().mkdir("together", sharer.network, false, sharer.mirrorBatId(), crypto).join();
        Path folder = home(sharer).resolve("together");
        sharer.shareWriteAccessWith(folder, Collections.singleton(sharee.username)).join();
        return folder;
    }

    private static Path home(UserContext context) {
        return PathUtil.get(context.username);
    }

    private static UserContext signIn(UserContext context) {
        return UserContext.signIn(context.username, "password", UserTests::noMfa, network(), crypto).join();
    }

    private static FileWrapper file(UserContext context, Path path) {
        return context.getByPath(path).join().get();
    }

    private static void upload(UserContext context, Path folder, String name, AsyncReader data, int size,
                               ProgressConsumer<Long> monitor, Supplier<Boolean> isCancelled) {
        FileWrapper.FileUploadProperties file = new FileWrapper.FileUploadProperties(name, () -> data, 0, size,
                Optional.empty(), Optional.empty(), false, false, monitor);
        context.getByPath(folder).join().get().uploadSubtree(
                Stream.of(new FileWrapper.FolderUploadProperties(Collections.emptyList(), Arrays.asList(file))),
                context.mirrorBatId(), context.network, crypto, context.getTransactionService(),
                f -> Futures.of(false), f -> Futures.of(true), () -> true, isCancelled).join();
    }

    private static void stopped(Runnable upload) {
        try {
            upload.run();
        } catch (CompletionException expected) {
            return;
        }
        Assert.fail("The upload should have stopped part way");
    }

    private static int openTransactions(UserContext context) {
        return context.getByPath(PathUtil.get(context.username, UserContext.TRANSACTIONS_DIR_NAME)).join().get()
                .getChildren(crypto.hasher, context.network).join().size();
    }

    /** The space used once it is as expected, or after 30 s: it is counted from a queue. */
    private static long usageWhen(UserContext context, LongPredicate expected) throws InterruptedException {
        long usage = context.getSpaceUsage(false).join();
        for (int i = 0; i < 60 && ! expected.test(usage); i++) {
            Thread.sleep(500);
            usage = context.getSpaceUsage(false).join();
        }
        return usage;
    }

    private static byte[] randomData(int length) {
        byte[] data = new byte[length];
        random.nextBytes(data);
        return data;
    }
}
