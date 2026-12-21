package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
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
        BufferedStorage blockBuffer = new BufferedStorage(storage, crypto.hasher);
        MutablePointers unbufferedMutable = service.mutable;
        BufferedPointers mutableBuffer = new BufferedPointers(unbufferedMutable);
        WriteSynchronizer synchronizer = new WriteSynchronizer(mutableBuffer, blockBuffer, crypto.hasher);
        MutableTree tree = new MutableTreeImpl(mutableBuffer, blockBuffer, crypto.hasher, synchronizer);
        return new BufferedNetworkAccess(blockBuffer, mutableBuffer, BUFFER, toLocalApp, service.coreNode, service.account,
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
    private HeldUpload heldUpload(boolean toLocalApp) throws Exception {
        HeldCommits storage = new HeldCommits(service.storage);
        BufferedNetworkAccess network = network(storage, toLocalApp);
        UserContext context = PeergosNetworkUtils.ensureSignedUp(PeergosNetworkUtils.generateUsername(random), "notagoodone", network, crypto);
        byte[] data = new byte[30 * 1024 * 1024];
        random.nextBytes(data);

        storage.gate = new CompletableFuture<>();
        int commitsBefore = storage.commits.get();
        storage.written.set(0);
        CompletableFuture<FileWrapper> upload = context.getUserRoot().join()
                .uploadOrReplaceFile("file", AsyncReader.build(data), data.length, network, crypto, () -> false, x -> {});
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

    @Test
    public void elsewhereTheUploadWaitsForTheCommit() throws Exception {
        HeldUpload held = heldUpload(false);
        Assert.assertTrue("wrote " + held.storage.written.get(), held.storage.written.get() < held.data.length);
        finish(held);
    }

    @Test
    public void toTheLocalAppTheUploadCarriesOnBehindAHeldCommit() throws Exception {
        HeldUpload held = heldUpload(true);
        Assert.assertTrue(held.storage.written.get() >= held.data.length);
        finish(held);
    }

    @Test
    public void aFailedCommitFailsTheOnesQueuedBehindIt() throws Exception {
        HeldUpload held = heldUpload(true);
        held.storage.gate.completeExceptionally(new IllegalStateException("Refused"));
        try {
            held.upload.join();
            Assert.fail("The upload should fail with its commit");
        } catch (CompletionException expected) {}
        Assert.assertEquals("none queued behind it was sent", held.commitsBefore + 1, held.storage.commits.get());
    }
}
