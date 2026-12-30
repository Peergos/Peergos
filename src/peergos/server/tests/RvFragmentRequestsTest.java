package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.shared.*;
import peergos.shared.corenode.CoreNode;
import peergos.shared.corenode.UserPublicKeyLink;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.lang.reflect.InvocationHandler;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.*;

/** Requests a client makes to read one 5 MiB chunk (5 fragments of 1 MiB) through the storage stack that
 *  NetworkAccess.buildToPeergosServer builds: CachingVerifyingStorage over RetryStorage over the server's kind of store */
public class RvFragmentRequestsTest {
    private static final Crypto crypto = Main.initCrypto();
    private static final PublicKeyHash OWNER = new PublicKeyHash(RAMStorage.hashToCid("owner".getBytes(), true));
    private static final int FRAGMENTS = 5;

    /** The requests that reach a server */
    private static class Server extends DelegatingStorage {
        final RAMStorage ram;
        final AtomicInteger getRaw = new AtomicInteger(), chunkReads = new AtomicInteger(), authReads = new AtomicInteger();
        final LocalAppStorage app;

        Server(RAMStorage ram) {
            super(ram);
            this.ram = ram;
            this.app = new LocalAppStorage(ram, crypto.hasher);
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }

        @Override
        public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid h, Optional<BatWithId> bat) {
            getRaw.incrementAndGet();
            return ram.getRaw(owner, h, bat);
        }

        @Override
        public CompletableFuture<ChunkBlocks> readChunkBlocks(PublicKeyHash owner, List<BlockMirrorCap> caps) {
            chunkReads.incrementAndGet();
            return app.readChunkBlocks(owner, caps);
        }

        @Override
        public CompletableFuture<List<PresignedUrl>> authReads(PublicKeyHash owner, List<BlockMirrorCap> caps) {
            authReads.incrementAndGet();
            return Futures.of(caps.stream()
                    .map(c -> new PresignedUrl("https://s3/" + DirectS3BlockStore.hashToKey(c.hash), Collections.emptyMap()))
                    .collect(Collectors.toList()));
        }
    }

    private final RAMStorage ram = new RAMStorage(crypto.hasher);
    private final List<Cid> hashes = new ArrayList<>();
    private final Server server = new Server(ram);

    @Before
    public void chunk() {
        TransactionId tid = ram.startTransaction(OWNER).join();
        List<byte[]> blocks = IntStream.range(0, FRAGMENTS).mapToObj(i -> {
            byte[] b = new byte[1024 * 1024];
            new Random(i).nextBytes(b);
            return b;
        }).collect(Collectors.toList());
        hashes.addAll(ram.putRaw(OWNER, OWNER, List.of(), blocks, tid, x -> {}).join());
    }

    private ContentAddressedStorage client(ContentAddressedStorage toServer) {
        List<Cid> ids = ram.ids().join();
        return new CachingVerifyingStorage(new RetryStorage(toServer, 7), 100 * 1024, 1_000, ids, crypto.hasher);
    }

    @Test
    public void appModeReadsAChunkInOneRequest() {
        ContentAddressedStorage client = client(new ChunkReadStorage(server));
        List<FragmentWithHash> read = client.downloadFragments(OWNER, hashes, List.of(), crypto.hasher, x -> {}, 1.0).join();
        Assert.assertEquals(FRAGMENTS, read.size());
        System.out.println("RV app mode, one chunk: chunk requests " + server.chunkReads + ", single fragment requests " + server.getRaw);
        Assert.assertEquals("requests per fragment to the app's own server", 0, server.getRaw.get());
    }

    @Test
    public void directS3AuthorisesAChunkInOneCall() {
        AtomicInteger direct = new AtomicInteger();
        ContentAddressedStorage client = client(s3(direct, true));
        List<FragmentWithHash> read = client.downloadFragments(OWNER, hashes, List.of(), crypto.hasher, x -> {}, 1.0).join();
        Assert.assertEquals(FRAGMENTS, read.size());
        System.out.println("RV direct S3, one chunk: auth calls " + server.authReads + ", S3 gets " + direct + ", server gets " + server.getRaw);
        Assert.assertEquals("auth calls to the server for one chunk", 1, server.authReads.get());
    }

    /** A friend's file whose home is another server: S3 of our server doesn't hold it */
    @Test
    public void directS3GoesStraightToTheServerForAnotherServersUser() {
        AtomicInteger direct = new AtomicInteger();
        ContentAddressedStorage client = client(s3(direct, false));
        List<FragmentWithHash> read = client.downloadFragments(OWNER, hashes, List.of(), crypto.hasher, x -> {}, 1.0).join();
        Assert.assertEquals(FRAGMENTS, read.size());
        System.out.println("RV direct S3, owner on another server, one chunk: auth calls " + server.authReads + ", failed S3 gets " + direct
                + ", server gets " + server.getRaw);
        Assert.assertEquals("useless auth calls for one chunk", 0, server.authReads.get());
    }

    private DirectS3BlockStore s3(AtomicInteger direct, boolean onOwnersServer) {
        HttpPoster poster = (HttpPoster) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{HttpPoster.class}, (p, m, args) -> {
            if (m.getName().equals("get")) {
                direct.incrementAndGet();
                if (! onOwnersServer)
                    return Futures.errored(new IllegalStateException("404 no such key"));
                String url = (String) args[0];
                Cid h = DirectS3BlockStore.keyToHash(url.substring(url.lastIndexOf("/") + 1));
                return Futures.of(ram.getRaw(OWNER, h, Optional.empty()).join().get());
            }
            if (m.isDefault())
                return InvocationHandler.invokeDefault(p, m, args);
            throw new IllegalStateException("Unexpected call " + m.getName());
        });
        Cid here = ram.ids().join().get(0);
        Multihash home = onOwnersServer ? here : new Multihash(Multihash.Type.sha2_256, new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16,
                17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32});
        CoreNode core = (CoreNode) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{CoreNode.class}, (p, m, args) -> {
            if (m.getName().equals("getUsername"))
                return Futures.of("alice");
            if (m.getName().equals("getChain")) {
                UserPublicKeyLink.Claim claim = new UserPublicKeyLink.Claim("alice", java.time.LocalDate.now().plusDays(30), List.of(home), new byte[0]);
                return Futures.of(List.of(new UserPublicKeyLink(OWNER, claim, Optional.empty())));
            }
            throw new IllegalStateException("Unexpected call " + m.getName());
        });
        BlockStoreProperties props = new BlockStoreProperties(true, false, true, Optional.empty(), Optional.of("https://s3/"));
        return new DirectS3BlockStore(props, poster, server, List.of(here), core, crypto.hasher);
    }
}
