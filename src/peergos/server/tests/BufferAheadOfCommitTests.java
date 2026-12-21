package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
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

/** Writing to the local app, a full buffer keeps filling while the commit before it runs, rather than waiting for it */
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

        HeldCommits(ContentAddressedStorage target) {
            super(target);
            this.target = target;
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }

        @Override
        public CompletableFuture<List<Cid>> bulkCommit(PublicKeyHash owner, BulkCommit commit) {
            commits.incrementAndGet();
            return gate.thenCompose(x -> target.bulkCommit(owner, commit));
        }
    }

    private static BufferedNetworkAccess network(ContentAddressedStorage storage, int maxBuffered) {
        BufferedStorage blockBuffer = new BufferedStorage(storage, crypto.hasher);
        MutablePointers unbufferedMutable = service.mutable;
        BufferedPointers mutableBuffer = new BufferedPointers(unbufferedMutable);
        WriteSynchronizer synchronizer = new WriteSynchronizer(mutableBuffer, blockBuffer, crypto.hasher);
        MutableTree tree = new MutableTreeImpl(mutableBuffer, blockBuffer, crypto.hasher, synchronizer);
        return new BufferedNetworkAccess(blockBuffer, mutableBuffer, BUFFER, maxBuffered, service.coreNode, service.account,
                service.social, unbufferedMutable, service.bats, Optional.empty(), tree, synchronizer, service.controller,
                service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    /** How much is buffered once an upload stops making progress behind a held commit */
    private long bufferedWhileACommitIsHeld(int maxBuffered) throws Exception {
        HeldCommits storage = new HeldCommits(service.storage);
        BufferedNetworkAccess network = network(storage, maxBuffered);
        UserContext context = PeergosNetworkUtils.ensureSignedUp(PeergosNetworkUtils.generateUsername(random), "notagoodone", network, crypto);
        byte[] data = new byte[30 * 1024 * 1024];
        random.nextBytes(data);

        storage.gate = new CompletableFuture<>();
        int commitsBefore = storage.commits.get();
        CompletableFuture<FileWrapper> upload = context.getUserRoot().join()
                .uploadOrReplaceFile("file", AsyncReader.build(data), data.length, network, crypto, () -> false, x -> {});
        long buffered = -1;
        for (int stable = 0; stable < 20; stable++) {
            Thread.sleep(100);
            long now = network.bufferedSize();
            if (now != buffered || storage.commits.get() == commitsBefore)
                stable = 0;
            buffered = now;
        }
        Assert.assertFalse("waits for the held commit", upload.isDone());
        storage.gate.complete(true);
        upload.join();

        FileWrapper file = context.getByPath(PathUtil.get(context.username, "file")).join().get();
        PeergosNetworkUtils.checkFileContents(data, file, context);
        return buffered;
    }

    @Test
    public void elsewhereTheNextBufferWaitsForTheCommit() throws Exception {
        Assert.assertTrue(bufferedWhileACommitIsHeld(BUFFER) < 2 * BUFFER);
    }

    @Test
    public void toTheLocalAppTheNextBufferFillsWhileTheCommitRuns() throws Exception {
        Assert.assertTrue(bufferedWhileACommitIsHeld(2 * BUFFER) >= 2 * BUFFER);
    }
}
