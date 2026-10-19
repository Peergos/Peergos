package peergos.server.tests.linux;

import org.junit.*;
import peergos.server.*;
import peergos.server.corenode.*;
import peergos.server.space.*;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.server.storage.auth.*;
import peergos.server.tests.*;
import peergos.server.tests.util.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.hamt.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

/** A bulk champ lookup waits for S3 about as long as its deepest lookup does, not for every block in turn */
public class S3ChampLookupTests {
    private static final Crypto crypto = Main.initCrypto();
    private static final Hasher hasher = crypto.hasher;
    private static final String BUCKET = "champlookupbucket";
    private static final String ACCESS_KEY = "champlookupaccesskey";
    private static final String SECRET_KEY = "champlookupsecretkey";
    private static final int LATENCY_MILLIS = 200;
    private static final int SHARED_PREFIX_BYTES = 3;

    private final Random random = new Random(42);
    private LocalS3Server server;
    private S3BlockStorage s3;
    private SigningPrivateKeyAndPublicHash writer;
    private PublicKeyHash owner;
    private final RAMStorage ram = new RAMStorage(hasher);
    private final List<ChunkMirrorCap> caps = new ArrayList<>();
    private final List<Cid> values = new ArrayList<>();
    private Cid root;

    private static Supplier<Connection> db() throws Exception {
        Connection conn = new Sqlite.UncloseableConnection(Sqlite.build(":memory:"));
        return () -> conn;
    }

    @Before
    public void start() throws Exception {
        int port = TestPorts.getPort();
        Path dir = Files.createTempDirectory("s3-champ-lookup");
        server = new LocalS3Server(dir, BUCKET, ACCESS_KEY, SECRET_KEY, port);
        server.start();
        SqlSupplier cmds = new SqliteCommands();
        Cid ourId = Cid.buildCidV1(Cid.Codec.LibP2pKey, Multihash.Type.sha2_256, new byte[32]);
        JdbcUsageStore usage = new JdbcUsageStore(db(), cmds);
        s3 = new S3BlockStorage(LocalS3Server.getConfig(BUCKET, ACCESS_KEY, SECRET_KEY, port), List.of(ourId),
                BlockStoreProperties.empty(), "localhost:8000",
                JdbcTransactionStore.build(db(), cmds),
                (b, d, s, a) -> Futures.of(true), new JdbcBatCave(db(), cmds),
                new JdbcBlockMetadataStore(db(), cmds),
                usage,
                new FileBlockCache(dir.resolve("cache"), 1024 * 1024 * 1024),
                new FileBlockBuffer(Files.createTempDirectory("s3-champ-lookup-buffer"), usage),
                Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE,
                false, dir, PartitionStatus.DONE, hasher,
                new RAMStorage(hasher), null);

        SigningKeyPair keys = SigningKeyPair.random(crypto.random, crypto.signer);
        owner = ContentAddressedStorage.hashKey(keys.publicSigningKey);
        writer = new SigningPrivateKeyAndPublicHash(owner, keys.secretSigningKey);
        RamPki pki = new RamPki() {
            @Override
            public CompletableFuture<List<Multihash>> getStorageProviders(PublicKeyHash o) {
                return Futures.of(List.of(ourId));
            }

            @Override
            public CompletableFuture<String> getUsername(PublicKeyHash o) {
                return Futures.of("alice");
            }
        };
        s3.setPki(pki);
        buildDeepChamp();
        server.setReadLatency(LATENCY_MILLIS);
    }

    @After
    public void stop() {
        server.stop();
    }

    /** Keys sharing a prefix share a path of one node per 3 bits of it */
    private void buildDeepChamp() {
        TransactionId tid = ram.startTransaction(owner).join();
        ChampWrapper<CborObject.CborMerkleLink> champ = ChampWrapper.create(owner, writer, x -> Futures.of(x.data),
                tid, ram, hasher, c -> (CborObject.CborMerkleLink) c).join();
        byte[] prefix = new byte[SHARED_PREFIX_BYTES];
        for (int i = 0; i < ContentAddressedStorage.MAX_CHAMP_GETS; i++) {
            byte[] mapKey = new byte[32];
            random.nextBytes(mapKey);
            System.arraycopy(prefix, 0, mapKey, 0, prefix.length);
            byte[] data = new byte[1000];
            random.nextBytes(data);
            Cid value = ram.put(owner, writer, new CborObject.CborByteArray(data).serialize(), hasher, tid).join();
            root = (Cid) champ.put(owner, writer, mapKey, Optional.empty(), new CborObject.CborMerkleLink(value), Optional.empty(), tid).join();
            champ = ChampWrapper.create(owner, root, Optional.empty(), x -> Futures.of(x.data), ram, hasher,
                    c -> (CborObject.CborMerkleLink) c).join();
            caps.add(new ChunkMirrorCap(mapKey, Optional.empty()));
            values.add(value);
        }
        for (byte[] block : ram.getChampLookup(owner, root, caps, Optional.empty()).join())
            s3.put(owner, hasher.hash(block, false).join(), block, false);
    }

    private static Set<ByteArrayWrapper> distinct(Collection<byte[]> blocks) {
        return blocks.stream().map(ByteArrayWrapper::new).collect(Collectors.toSet());
    }

    @Test
    public void aBulkLookupWaitsForItsDeepestPathOnly() throws Exception {
        Set<ByteArrayWrapper> expected = distinct(ram.getChampLookup(owner, root, caps, Optional.empty()).join());
        long before = server.reads();
        long t0 = System.nanoTime();
        List<byte[]> found = s3.getChampLookup(owner, root, caps, Optional.empty()).get(60, TimeUnit.SECONDS);
        long millis = (System.nanoTime() - t0) / 1_000_000;
        long reads = server.reads() - before;

        Assert.assertEquals(expected, distinct(found));
        // a HEAD for the root, then each block once
        Assert.assertTrue(reads + " reads of " + expected.size() + " blocks", reads <= expected.size() + 1);
        int sharedNodes = SHARED_PREFIX_BYTES * 8 / 3;
        Assert.assertTrue("deep", expected.size() > sharedNodes + caps.size());
        // below the shared nodes there are a few more levels, then the values
        long levels = sharedNodes + 8;
        Assert.assertTrue(millis + "ms for " + reads + " reads", millis < levels * LATENCY_MILLIS);
        Assert.assertTrue(reads > levels * 3 / 2);
    }

    @Test
    public void aFailedReadFailsTheLookupsWaitingForIt() throws Exception {
        Cid shared = firstChildOfRoot();
        server.refuseRequestsFor(DirectS3BlockStore.hashToKey(shared));
        try {
            s3.getChampLookup(owner, root, caps, Optional.empty()).get(60, TimeUnit.SECONDS);
            Assert.fail("read a refused block");
        } catch (ExecutionException e) {
            Assert.assertTrue(e.toString(), e.toString().contains("Missing block " + shared));
        }
        server.serveRequestsFor(DirectS3BlockStore.hashToKey(shared));
        Assert.assertFalse(s3.getChampLookup(owner, root, caps, Optional.empty()).get(60, TimeUnit.SECONDS).isEmpty());
    }

    private Cid firstChildOfRoot() {
        return (Cid) ram.get(owner, root, Optional.empty()).join().get().links().get(0);
    }
}
