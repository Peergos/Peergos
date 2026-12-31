package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Writing to the local app, an upload carries on behind a commit that is held up, rather than waiting for it */
public class BufferAheadOfCommitTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.buildArgs();
    private static final int BUFFER = 6 * 1024 * 1024;
    private static UserService service;
    private final Random random = new Random();

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    private static class HeldCommits extends DelegatingStorage {
        private final ContentAddressedStorage target;
        volatile CompletableFuture<Boolean> gate = Futures.of(true);
        final AtomicInteger commits = new AtomicInteger();
        final AtomicLong written = new AtomicLong();

        HeldCommits(ContentAddressedStorage target) {
            super(target);
            this.target = target;
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }

        @Override
        public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                                   PublicKeyHash writer,
                                                   List<byte[]> signatures,
                                                   List<byte[]> blocks,
                                                   TransactionId tid,
                                                   ProgressConsumer<Long> progress) {
            written.addAndGet(blocks.stream().mapToLong(b -> b.length).sum());
            return target.putRaw(owner, writer, signatures, blocks, tid, progress);
        }

        @Override
        public CompletableFuture<List<Cid>> putRawBatch(PublicKeyHash owner,
                                                        SigningPrivateKeyAndPublicHash signer,
                                                        List<byte[]> blocks,
                                                        TransactionId tid,
                                                        ProgressConsumer<Long> progress,
                                                        Hasher hasher) {
            written.addAndGet(blocks.stream().mapToLong(b -> b.length).sum());
            return target.putRawBatch(owner, signer, blocks, tid, progress, hasher);
        }

        @Override
        public CompletableFuture<List<Cid>> bulkCommit(PublicKeyHash owner, BulkCommit commit) {
            commits.incrementAndGet();
            return gate.thenCompose(x -> target.bulkCommit(owner, commit));
        }
    }

    private static BufferedNetworkAccess network(ContentAddressedStorage storage, boolean toLocalApp) {
        return network(storage, service.mutable, BUFFER, toLocalApp);
    }

    private static BufferedNetworkAccess network(ContentAddressedStorage storage,
                                                 MutablePointers unbufferedMutable,
                                                 int bufferSize,
                                                 boolean toLocalApp) {
        BufferedStorage blockBuffer = new BufferedStorage(storage, crypto.hasher);
        BufferedPointers mutableBuffer = new BufferedPointers(unbufferedMutable);
        WriteSynchronizer synchronizer = new WriteSynchronizer(mutableBuffer, blockBuffer, crypto.hasher);
        MutableTree tree = new MutableTreeImpl(mutableBuffer, blockBuffer, crypto.hasher, synchronizer);
        return new BufferedNetworkAccess(blockBuffer, mutableBuffer, bufferSize, toLocalApp, service.coreNode, service.account,
                service.social, unbufferedMutable, service.bats, Optional.empty(), tree, synchronizer, service.controller,
                service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    private static class HeldUpload {
        final HeldCommits storage;
        final UserContext context;
        final byte[] data;
        final CompletableFuture<FileWrapper> upload;
        final int commitsBefore;

        HeldUpload(HeldCommits storage, UserContext context, byte[] data, CompletableFuture<FileWrapper> upload, int commitsBefore) {
            this.storage = storage;
            this.context = context;
            this.data = data;
            this.upload = upload;
            this.commitsBefore = commitsBefore;
        }
    }

    /** An upload whose first commit is held, once it has stopped making progress */
    private HeldUpload heldUpload(boolean toLocalApp, boolean cancelOnceHeld) throws Exception {
        HeldCommits storage = new HeldCommits(service.storage);
        BufferedNetworkAccess network = network(storage, toLocalApp);
        UserContext context = PeergosNetworkUtils.ensureSignedUp(PeergosNetworkUtils.generateUsername(random), "notagoodone", network, crypto);
        byte[] data = new byte[30 * 1024 * 1024];
        random.nextBytes(data);

        storage.gate = new CompletableFuture<>();
        int commitsBefore = storage.commits.get();
        storage.written.set(0);
        CompletableFuture<FileWrapper> upload = context.getUserRoot().join()
                .uploadOrReplaceFile("file", AsyncReader.build(data), data.length, network, crypto,
                        () -> cancelOnceHeld && storage.commits.get() > commitsBefore, x -> {});
        long written = -1;
        for (int stable = 0; stable < 20; stable++) {
            Thread.sleep(100);
            long now = storage.written.get();
            if (now != written || storage.commits.get() == commitsBefore)
                stable = 0;
            written = now;
        }
        Assert.assertFalse("waits for the held commit", upload.isDone());
        Assert.assertEquals("later commits wait for it", commitsBefore + 1, storage.commits.get());
        return new HeldUpload(storage, context, data, upload, commitsBefore);
    }

    private void finish(HeldUpload held) {
        held.storage.gate.complete(true);
        held.upload.join();
        FileWrapper file = held.context.getByPath(PathUtil.get(held.context.username, "file")).join().get();
        PeergosNetworkUtils.checkFileContents(held.data, file, held.context);
    }

    private static void uploadSmallFile(UserContext context) {
        context.getUserRoot().join()
                .uploadOrReplaceFile("small", AsyncReader.build(new byte[1000]), 1000, context.network, crypto, () -> false, x -> {})
                .join();
    }

    @Test
    public void elsewhereTheUploadWaitsForTheCommit() throws Exception {
        HeldUpload held = heldUpload(false, false);
        Assert.assertTrue("wrote " + held.storage.written.get(), held.storage.written.get() < held.data.length);
        finish(held);
    }

    @Test
    public void toTheLocalAppTheUploadCarriesOnBehindAHeldCommit() throws Exception {
        HeldUpload held = heldUpload(true, false);
        Assert.assertTrue(held.storage.written.get() >= held.data.length);
        finish(held);
    }

    @Test
    public void aFailedCommitFailsTheOnesQueuedBehindIt() throws Exception {
        HeldUpload held = heldUpload(true, false);
        held.storage.gate.completeExceptionally(new IllegalStateException("Refused"));
        try {
            held.upload.join();
            Assert.fail("The upload should fail with its commit");
        } catch (CompletionException expected) {}
        Assert.assertEquals("none queued behind it was sent", held.commitsBefore + 1, held.storage.commits.get());

        // nothing is left failing the next write
        held.storage.gate = Futures.of(true);
        uploadSmallFile(held.context);
    }

    @Test
    public void aCommitThatFailsOnceItsUploadIsCancelledFailsNothingElse() throws Exception {
        HeldUpload held = heldUpload(true, true);
        held.storage.gate.completeExceptionally(new IllegalStateException("Refused"));
        try {
            held.upload.join();
            Assert.fail("The upload was cancelled");
        } catch (CompletionException expected) {}

        held.storage.gate = Futures.of(true);
        uploadSmallFile(held.context);
    }

    @Test
    public void aFailedCommitFailsOnlyItsOwnUpdate() throws Exception {
        for (boolean toLocalApp : new boolean[]{false, true}) {
            HeldCommits storage = new HeldCommits(service.storage);
            // a full buffer commits every write in the background
            BufferedNetworkAccess network = network(storage, service.mutable, 1, toLocalApp);
            UserContext context = PeergosNetworkUtils.ensureSignedUp(PeergosNetworkUtils.generateUsername(random), "notagoodone", network, crypto);
            SigningPrivateKeyAndPublicHash identity = context.signer;
            SigningPrivateKeyAndPublicHash home = context.getUserRoot().join().signingPair();
            PublicKeyHash owner = identity.publicKeyHash;

            CompletableFuture<Boolean> refusal = new CompletableFuture<>();
            storage.gate = refusal;
            int commitsBefore = storage.commits.get();
            CompletableFuture<Boolean> otherUpdatesDone = new CompletableFuture<>();
            CompletableFuture<Snapshot> refused = network.synchronizer.applyComplexUpdate(owner, home, (s, c) ->
                    changeRoot(owner, home, s, c).thenCompose(v -> otherUpdatesDone.thenApply(x -> v)));
            while (storage.commits.get() == commitsBefore)
                Thread.sleep(10);
            storage.gate = Futures.of(true);
            refusal.completeExceptionally(new IllegalStateException("Refused"));

            // one that fails by itself, throwing away what it wrote, and one that commits
            assertFailsWith("Its own failure", network.synchronizer.applyComplexUpdate(owner, identity, (s, c) ->
                    Futures.errored(new IllegalStateException("Its own failure"))));
            network.synchronizer.applyComplexUpdate(owner, identity, (s, c) -> changeRoot(owner, identity, s, c)).join();

            otherUpdatesDone.complete(true);
            assertFailsWith("Refused", refused);
        }
    }

    private static CompletableFuture<Snapshot> changeRoot(PublicKeyHash owner,
                                                          SigningPrivateKeyAndPublicHash writer,
                                                          Snapshot s,
                                                          Committer c) {
        WriterData changed = s.get(writer).props.get().withBoxer(Optional.of(writer.publicKeyHash));
        return c.commit(owner, writer, changed, s.get(writer), new TransactionId("1"));
    }

    private static void assertFailsWith(String message, CompletableFuture<?> update) {
        try {
            update.join();
        } catch (CompletionException e) {
            Assert.assertEquals(message, peergos.shared.util.Exceptions.getRootCause(e).getMessage());
            return;
        }
        Assert.fail("Reported as done");
    }

    /** A server without the bulk commit endpoint, one of whose block writes fails once armed */
    private static class LegacyServer extends DelegatingStorage {
        private final ContentAddressedStorage target;
        final AtomicInteger failAfter = new AtomicInteger(Integer.MAX_VALUE);

        LegacyServer(ContentAddressedStorage target) {
            super(target);
            this.target = target;
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }

        @Override
        public CompletableFuture<List<Cid>> bulkCommit(PublicKeyHash owner, BulkCommit commit) {
            return Futures.errored(new IllegalStateException("Cannot bulk commit"));
        }

        @Override
        public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                                   PublicKeyHash writer,
                                                   List<byte[]> signatures,
                                                   List<byte[]> blocks,
                                                   TransactionId tid,
                                                   ProgressConsumer<Long> progress) {
            if (failAfter.getAndDecrement() == 0)
                return Futures.errored(new RateLimitException());
            return target.putRaw(owner, writer, signatures, blocks, tid, progress);
        }
    }

    /** The page's view of the local app's server, which it reaches only through it */
    private static class Page extends DelegatingStorage {
        Page(ContentAddressedStorage target) {
            super(target);
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }
    }

    @Test
    public void anUploadFailsIfABlockTheLocalAppAcknowledgedIsNeverStored() {
        LegacyServer server = new LegacyServer(service.storage);
        LocalAppStorage localApp = new LocalAppStorage(server, crypto.hasher);
        BufferedNetworkAccess network = network(new Page(new RetryStorage(localApp, 3)),
                new RetryMutablePointers(localApp.afterWrites(service.mutable)), BUFFER, true);
        UserContext context = PeergosNetworkUtils.ensureSignedUp(PeergosNetworkUtils.generateUsername(random), "notagoodone", network, crypto);
        byte[] data = new byte[30 * 1024 * 1024];
        random.nextBytes(data);

        server.failAfter.set(3);
        try {
            context.getUserRoot().join()
                    .uploadOrReplaceFile("file", AsyncReader.build(data), data.length, network, crypto, () -> false, x -> {})
                    .join();
            Assert.fail("Reported an upload missing a block");
        } catch (CompletionException expected) {}
        Assert.assertTrue(server.failAfter.get() < 0);

        // nothing is left failing the owner's later writes, in this session or another
        server.failAfter.set(Integer.MAX_VALUE);
        uploadSmallFile(context);
        BufferedNetworkAccess again = network(new Page(new RetryStorage(localApp, 3)),
                new RetryMutablePointers(localApp.afterWrites(service.mutable)), BUFFER, true);
        UserContext fresh = PeergosNetworkUtils.ensureSignedUp(context.username, "notagoodone", again, crypto);
        uploadSmallFile(fresh);
        Optional<FileWrapper> file = fresh.getByPath(PathUtil.get(fresh.username, "file")).join();
        if (file.isPresent())
            PeergosNetworkUtils.checkFileContents(data, file.get(), fresh);
    }
}
