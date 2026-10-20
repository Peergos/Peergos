package peergos.server.tests;

import org.junit.*;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.Assume;
import peergos.server.*;
import peergos.server.corenode.CorenodeEventPropagator;
import peergos.server.corenode.MirrorCoreNode;
import peergos.server.corenode.JdbcIpnsAndSocial;
import peergos.server.corenode.SignUpFilter;
import peergos.server.routing.RoutedCoreNode;
import com.webauthn4j.data.client.Origin;
import peergos.server.login.JdbcAccount;
import peergos.server.sql.SqliteCommands;
import peergos.server.space.*;
import peergos.server.storage.*;
import peergos.server.tests.util.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.social.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

import static org.junit.Assert.*;
import static peergos.server.tests.UserTests.deleteFiles;
import static peergos.server.tests.UserTests.randomString;
import static peergos.server.tests.PeergosNetworkUtils.ensureSignedUp;
import static peergos.server.tests.PeergosNetworkUtils.generateUsername;
import static peergos.server.tests.PeergosNetworkUtils.*;

@RunWith(Parameterized.class)
public class MultiNodeNetworkTests {
    private static Args args = UserTests.buildArgs()
            .with("useIPFS", "true")
            .with("async-bootstrap", "true")
            .with("allow-external-secret-links", "true")
            .with("enable-gc", "true")
            .with("allow-external-login", "true")
            .removeArg(IpfsWrapper.IPFS_BOOTSTRAP_NODES); // no bootstrapping
    // MNNT_QUIC_ONLY=true: the nodes listen, and bootstrap, on QUIC only
    private static final boolean QUIC_ONLY = "true".equals(System.getenv("MNNT_QUIC_ONLY"));
    private static Random random = new Random(0);
    private static List<NetworkAccess> nodes = new ArrayList<>();
    private static List<ServerProcesses> services = new ArrayList<>();
    private static final List<Args> argsToCleanUp = new ArrayList<>();
    private final Crypto crypto = Main.initCrypto();

    private final int iNode1, iNode2;

//    @Parameterized.Parameters()
    private final String node1Name;

//    @Parameterized.Parameter()
    private final String node2Name;


    public MultiNodeNetworkTests(int iNode1, int iNode2) {
        this.iNode1 = iNode1;
        this.iNode2 = iNode2;
        this.node1Name = iNode1 == 0 ? "PKI-node" : String.format("normal-node %d", iNode1);
        this.node2Name = iNode2 == 0 ? "PKI-node" : String.format("normal-node %d", iNode2);
    }


    @Parameterized.Parameters(name="nodes: {0}, {1} (0 == PKI, > 0 normal)")
    public static Collection<Object[]> parameters() {
        return Arrays.asList(new Object[][] {
                {0, 1}, // PKI, normal-1
                {1, 0}, // normal-2, PKI
                {2, 1}  // normal-1, normal-2
        });
    }

    @AfterClass
    public static void cleanup() {
        try {Thread.sleep(2000);}catch (InterruptedException e) {}
        for (ServerProcesses service : services) {
            try { service.localApi.stop(); } catch (Exception e) {}
            try { if (service.p2pApi != null) service.p2pApi.stop(); } catch (Exception e) {}
            try { if (service.ipfs != null) service.ipfs.stop(); } catch (Exception e) {}
        }
        for (Args toClean : argsToCleanUp) {
            Path peergosDir = toClean.fromPeergosDir("", "");
            System.out.println("Deleting " + peergosDir);
            deleteFiles(peergosDir.toFile());
        }
    }

    private NetworkAccess getNode(int i)  {
        return nodes.get(i);
    }

    private void stopServer(int i)  {
        ServerProcesses server = services.get(i);
        server.localApi.stop();
        server.p2pApi.stop();
        if (server.ipfs != null)
            server.ipfs.stop();
    }

    private void startServer(int i) throws Exception  {
        if (i == 0)
            throw new IllegalStateException("Restarting PKI not yet supported in test");
        Args startArgs = argsToCleanUp.get(i).with(IpfsWrapper.IPFS_BOOTSTRAP_NODES, buildBootstrapList(i));
        ServerProcesses service = Main.PEERGOS.main(startArgs);
        service.localApi.gc.stop();
        services.set(i, service);
        nodes.set(i, buildApi(startArgs));
    }

    private static Args withSwarm(Args a, int swarmPort) {
        return QUIC_ONLY ? a.with("ipfs-swarm-addrs", "/ip4/127.0.0.1/udp/" + swarmPort + "/quic-v1") : a;
    }

    private static String bootstrapAddress(int swarmPort, Multihash nodeId) {
        return QUIC_ONLY ?
                "/ip4/127.0.0.1/udp/" + swarmPort + "/quic-v1/p2p/" + nodeId :
                Main.getLocalBootstrapAddress(swarmPort, nodeId).toString();
    }

    private static String buildBootstrapList(int exclude) {
        StringBuilder res = new StringBuilder();
        for (int i=0; i < 3; i++) {
            if (i != exclude && services.size() > i) {
                res.append(","+bootstrapAddress(
                        argsToCleanUp.get(i).getInt("ipfs-swarm-port"),
                        services.get(i).localApi.storage.id().join().bareMultihash()));
            }
        }
        return res.toString().substring(1);
    }

    private void rotateServerIdentity(int i)  {
        if (i == 0)
            throw new IllegalStateException("Rotating PKI identity not yet supported in test");
        Optional<Path> config = Optional.of(argsToCleanUp.get(i).getPeergosDirChild("config"));
        Args withPrivKey = Args.parse(new String[0], config, false);
        ServerIdentity.ROTATE.main(withPrivKey);
        Args withNewPrivKey = Args.parse(new String[0], config, false);
        String bootstrapList = bootstrapAddress(argsToCleanUp.get(0).getInt("ipfs-swarm-port"), services.get(0).localApi.storage.id().join().bareMultihash());
        for (int n = 1; n < 3; n++)
            if (n != i)
                bootstrapList += "," + bootstrapAddress(argsToCleanUp.get(n).getInt("ipfs-swarm-port"), services.get(n).localApi.storage.id().join().bareMultihash());
        argsToCleanUp.set(i, withSwarm(withNewPrivKey, withNewPrivKey.getInt("ipfs-swarm-port")).with(IpfsWrapper.IPFS_BOOTSTRAP_NODES, bootstrapList));
    }

    private UserService getService(int i)  {
        return services.get(i).localApi;
    }

    /** Restart a node as a mirror of a user, the way an admin would before taking them over.
     *
     *  These are the arguments `mirror init` tells you to give the daemon. The mirroring thread
     *  runs once at startup and then hourly, so it only has to be given time to do the first pass.
     */
    private SigningKeyPair mirrorUserOn(int i, String username, String password, UserContext user) throws Exception {
        WriterData userData = WriterData.fromCbor(UserContext.getWriterDataCbor(getNode(i), username).join().right);
        SigningKeyPair loginKeys = UserUtil.generateUser(username, password, crypto,
                userData.generationAlgorithm.get()).join().getUser();
        BatWithId mirrorBat = user.getMirrorBat().join().get();
        stopServer(i);
        // rotateServerIdentity rebuilds the args from the node's config file on disk, so the
        // mirror arguments have to be added after it or they are discarded
        rotateServerIdentity(i);
        argsToCleanUp.set(i, argsToCleanUp.get(i)
                .with("mirror.username", username)
                .with("mirror.bat", mirrorBat.encode())
                .with("login-keypair", loginKeys.toString()));
        startServer(i);
        awaitFirstMirroringPass(i, username, loginKeys);
        return loginKeys;
    }

    /** Wait until the mirror holds everything the home server does for this user.
     *
     *  The mirror pins a writer's whole tree before it moves that writer's pointer, so the two having
     *  the same pointer means the mirror has everything under it. Reading the mirror's pointer over
     *  the network would be answered by the home server while that is still up, so read the row out
     *  of the mirror's own datastore.
     */
    private void awaitMirrorCaughtUp(int mirror, int home, PublicKeyHash owner) throws Exception {
        JdbcIpnsAndSocial mirrored = Builder.buildRawPointers(argsToCleanUp.get(mirror),
                Builder.getDBConnector(argsToCleanUp.get(mirror), "mutable-pointers-file"));
        for (int attempt = 0; attempt < 300; attempt++) {
            Optional<byte[]> atHome = getService(home).mutable.getPointer(owner, owner).join();
            Optional<byte[]> atMirror = mirrored.getPointer(owner).join();
            if (atHome.isPresent() && atMirror.isPresent() && Arrays.equals(atHome.get(), atMirror.get()))
                return;
            Thread.sleep(1_000);
        }
        throw new IllegalStateException("Mirror didn't catch up with the home server's pointer in time");
    }

    /** Wait for the mirroring pass started at boot, rather than guessing how long it takes.
     *
     *  It walks every owned key and stores the login data only once that is done, so a pass that has
     *  run out of time leaves the pointers mirrored and the login data missing. Asking this node for
     *  the login data over the network would be answered by the home server, which is still up, so
     *  read the row straight out of the mirror's own account table instead.
     */
    private void awaitFirstMirroringPass(int i, String username, SigningKeyPair loginKeys) throws Exception {
        JdbcAccount mirrored = new JdbcAccount(Builder.getDBConnector(argsToCleanUp.get(i), "account-sql-file"),
                new SqliteCommands(), new Origin("https://localhost"), "localhost");
        for (int attempt = 0; attempt < 300; attempt++) {
            try {
                mirrored.getEntryData(username, loginKeys.publicSigningKey).join();
                return;
            } catch (Exception notYet) {
                Thread.sleep(1_000);
            }
        }
        throw new IllegalStateException("Mirroring pass didn't store " + username + "'s login data in time");
    }

    /** What a read did, rather than only whether the test survived it. */
    private static String describe(java.util.function.Supplier<String> read) {
        try {
            return read.get();
        } catch (Throwable t) {
            return "FAILED: " + peergos.shared.util.Exceptions.getRootCause(t);
        }
    }

    /** Give a user quota on a node they did not sign up to, which is what makes it mirror them. */
    private void giveQuota(int i, String username, long bytes) {
        // the args a node was started with are the raw ones, without the defaults the command
        // machinery fills in, so name the quota db the same way Main declares it
        Args nodeArgs = argsToCleanUp.get(i)
                .with("quotas-sql-file", argsToCleanUp.get(i).getArg("quotas-sql-file", "quotas.sql"));
        JdbcQuotas quotas = JdbcQuotas.build(Builder.getDBConnector(nodeArgs, "quotas-sql-file"),
                Builder.getSqlCommands(nodeArgs));
        if (! quotas.setQuota(username, bytes))
            throw new IllegalStateException("Could not give " + username + " quota on node " + i);
    }

    @BeforeClass
    public static void init() throws Exception {
        long t0 = System.currentTimeMillis();
        System.getProperties().setProperty("io.netty.eventLoopThreads", "1");
        args = withSwarm(args, args.getInt("ipfs-swarm-port"));
        // start pki node
        ServerProcesses pki = Main.PKI_INIT.main(args);
        PublicKeyHash peergosId = pki.localApi.coreNode.getPublicKeyHash("peergos").join().get();
        args = args.setArg("peergos.identity.hash", peergosId.toString());
        NetworkAccess toPki = buildApi(args);
        Multihash pkiNodeId = toPki.dhtClient.id().get();
        nodes.add(toPki);
        services.add(pki);
        pki.localApi.gc.stop();
        argsToCleanUp.add(args);
        int bootstrapSwarmPort = args.getInt("ipfs-swarm-port");
        String bootstrapList = bootstrapAddress(bootstrapSwarmPort, pkiNodeId);
        long t1 = System.currentTimeMillis();
        System.out.println("MNNT starting PKI took " + (t1 - t0)/1000 + "s");

        // create two other nodes that use the first as a PKI-node
        for (int i = 0; i < 2; i++) {
            long n0 = System.currentTimeMillis();
            int ipfsApiPort = TestPorts.getPort();System.out.println("node" + (i+1) + " base port: " + ipfsApiPort);
            int ipfsGatewayPort = TestPorts.getPort();
            int ipfsSwarmPort = TestPorts.getTcpAndUdpPort();
            int peergosPort = TestPorts.getPort();
            int proxyTargetPort = TestPorts.getPort();
            Args normalNode = withSwarm(UserTests.buildArgs(), ipfsSwarmPort)
                    .with(Main.PEERGOS_PATH, Files.createTempDirectory("peergos-mnnt-" + System.nanoTime()).toString())
                    .with("useIPFS", "true")
                    .with("async-bootstrap", "false")
                    .with("enable-gc", "true")
                    .with("port", "" + peergosPort)
                    .with("pki-node-id", pkiNodeId.toString())
                    .with("peergos.identity.hash", peergosId.toString())
                    .with("ipfs-api-address", "/ip4/127.0.0.1/tcp/" + ipfsApiPort)
                    .with("ipfs-gateway-address", "/ip4/127.0.0.1/tcp/" + ipfsGatewayPort)
                    .with("ipfs-swarm-port", "" + ipfsSwarmPort)
                    .with(IpfsWrapper.IPFS_BOOTSTRAP_NODES, bootstrapList)
                    .with("proxy-target", Main.getLocalMultiAddress(proxyTargetPort).toString())
                    .with("ipfs-api-address", Main.getLocalMultiAddress(ipfsApiPort).toString());
            argsToCleanUp.add(normalNode);
            ServerProcesses service = Main.PEERGOS.main(normalNode);
            services.add(service);

            service.localApi.gc.stop();
            Multihash ourId = service.localApi.storage.id().get();
            bootstrapList += "," + bootstrapAddress(ipfsSwarmPort, ourId);

            nodes.add(buildApi(normalNode));
            long n1 = System.currentTimeMillis();
            System.out.println("MNNT::start peer took " + (n1-n0)/1000 + "s");
        }
        long t2 = System.currentTimeMillis();
        System.out.println("MNNT::init took " + (t2-t0)/1000 + "s");
    }

    private static NetworkAccess buildApi(Args args) throws Exception {
        URL local = new URL("http://localhost:" + args.getInt("port"));
        return Builder.buildNonCachingJavaNetworkAccess(local, false, 0, Optional.empty(), Optional.empty(), Optional.empty()).get();
    }

    @Before
    public void gc() {
        for (ServerProcesses service : services) {
            service.localApi.gc.collect(s -> Futures.of(true));
        }
    }

    private void updatePkis() {
        for (ServerProcesses service : services) {
            CoreNode core = service.localApi.coreNode;
            CoreNode target = ((SignUpFilter) ((CorenodeEventPropagator) core).target).target;
            if (target instanceof RoutedCoreNode)
                target = ((RoutedCoreNode) target).pki;
            if (target instanceof MirrorCoreNode)
                ((MirrorCoreNode)target).forceUpdate();
        }
    }

    @Test
    public void signUp() {
        UserContext context = ensureSignedUp(generateUsername(random), randomString(), getNode(iNode1), crypto);
        updatePkis();

        for (NetworkAccess node: nodes) {
            long usage = node.spaceUsage.getUsage(context.signer.publicKeyHash,
                    TimeLimitedClient.signNow(context.signer.secret).join(), false).join();
            byte[] signedTime = TimeLimitedClient.signNow(context.signer.secret).join();
            long quota = node.spaceUsage.getQuota(context.signer.publicKeyHash, signedTime).join();
            Assert.assertTrue(usage >0 && quota > 0);
        }
    }

    @Test
    public void migrateWithZeroPwdChanges() {
        migrate(0);
    }

    @Test
    public void migrateWith1PwdChanges() {
        migrate(1);
    }

    public void migrate(int nPasswordChanges) {
        if (iNode1 == 0 || iNode2 == 0)
            return; // Don't test migration to/from pki node
        String username = generateUsername(random);
        String password = randomString();
        NetworkAccess node1 = getNode(iNode1);
        Multihash originalNodeId = node1.dhtClient.id().join();
        NetworkAccess node2 = getNode(iNode2);
        Multihash newStorageNodeId = node2.dhtClient.id().join();

        UserContext user = ensureSignedUp(username, password, node1, crypto);
        updatePkis();
        for (int i=0; i < nPasswordChanges; i++) {
            String newPassword = randomString();
            user = ensureSignedUp(username, password, node2, crypto).changePassword(password, newPassword, UserTests::noMfa).join();
            password = newPassword;
        }
        // make sure we have some raw fragments
        String filename = "somedata.bin";
        user.getUserRoot().join().uploadOrReplaceFile(filename, AsyncReader.build(new byte[10*1024*1024]),
                10*1024*1024, user.network, crypto, () -> false, x -> {}).join();

        // check retrieval of cryptree node or data both fail without bat
        FileWrapper file = user.getByPath("/" + username + "/" + filename).join().get();
        WritableAbsoluteCapability cap = file.writableFilePointer();
        WritableAbsoluteCapability badCap = cap.withMapKey(cap.getMapKey(), Optional.empty());
        Assert.assertTrue(node1.clear().getFile(badCap, username).join().isEmpty());

        Multihash fragment = file.getPointer().fileAccess.toCbor().links().get(0);
        CompletableFuture<Optional<byte[]>> raw = node1.clear().dhtClient.getRaw(user.signer.publicKeyHash, (Cid) fragment, Optional.empty());
        try {
            raw.join();
        } catch (Exception e) {
            // unauthorized
        }
        Assert.assertTrue(raw.isCompletedExceptionally());

        UserContext friend = ensureSignedUp(generateUsername(random), password, node1, crypto);
        friend.sendInitialFollowRequest(username).join();

        // migrate to node2
        List<UserPublicKeyLink> existing = user.network.coreNode.getChain(username).join();
        List<UserPublicKeyLink> newChain = peergos.shared.user.Migrate.buildMigrationChain(existing, newStorageNodeId, user.signer.secret).join();
        UserContext userViaNewServer = ensureSignedUp(username, password, node2, crypto);

        List<BatWithId> bats = node1.batCave.getUserBats(username, userViaNewServer.signer).join();
        List<BatWithId> batsViaNewNode = node2.batCave.getUserBats(username, userViaNewServer.signer).join();
        Assert.assertTrue(bats.equals(batsViaNewNode));
        Optional<BatWithId> mirrorBat = Optional.of(bats.get(bats.size() - 1));
        long usageVia1 = user.getSpaceUsage(false).join();
        userViaNewServer.network.coreNode.migrateUser(username, newChain, originalNodeId, mirrorBat, LocalDateTime.now(), usageVia1, true).join();

        List<UserPublicKeyLink> chain = userViaNewServer.network.coreNode.getChain(username).join();
        Multihash storageNode = chain.get(chain.size() - 1).claim.storageProviders.stream().findFirst().get();
        Assert.assertTrue(storageNode.equals(newStorageNodeId));

        // test a fresh login on the new storage node
        UserContext postMigration = ensureSignedUp(username, password, node2.clear(), crypto);
        long usageVia2 = postMigration.getSpaceUsage(false).join();
        // Note we currently don't remove the old pointer after changing password,
        // so there is a 5kib reduction after migration per password change
        Assert.assertTrue("Usage after migrate: " + usageVia2 + ", usage before: " + usageVia1,
                usageVia2 == usageVia1 || (nPasswordChanges > 0 && usageVia2 < usageVia1));

        // check pending followRequest was transferred
        List<FollowRequestWithCipherText> followRequests = postMigration.processFollowRequests().join();
        Assert.assertTrue(followRequests.size() == 1);

        // check bats were transferred
        List<BatWithId> postBats = postMigration.network.batCave.getUserBats(username, postMigration.signer).join();
        Assert.assertTrue("mirror bats transferred", postBats.equals(bats));

        // check a reverse migration can't be triggered by anyone else
        try {
            node1.coreNode.migrateUser(username, existing, newStorageNodeId, mirrorBat, LocalDateTime.now(), usageVia2, true).join();
            throw new RuntimeException("Shouldn't get here!");
        } catch (CompletionException e) {
            if (! e.getCause().getMessage().startsWith("Migration claim has earlier expiry than current one"))
                throw new RuntimeException(e.getCause());
        }

        try { // check a direct update call with old chain also fails
            ProofOfWork work = crypto.hasher.generateProofOfWork(ProofOfWork.DEFAULT_DIFFICULTY,
                    new CborObject.CborList(existing).serialize()).join();
            node1.coreNode.updateChain(username, existing, work, "").join();
            throw new RuntimeException("Shouldn't get here!");
        } catch (CompletionException e) {
            if (! e.getCause().getMessage().startsWith("New claim chain expiry before existing"))
                throw new RuntimeException(e.getCause());
        }
    }

    @Test
    public void migrateThenReadRawFragments() {
        if (iNode1 == 0 || iNode2 == 0)
            return; // Don't test migration to/from pki node
        String username = generateUsername(random);
        String password = randomString();
        NetworkAccess node1 = getNode(iNode1);
        Multihash originalNodeId = node1.dhtClient.id().join();
        NetworkAccess node2 = getNode(iNode2);
        Multihash newStorageNodeId = node2.dhtClient.id().join();
        UserContext user = ensureSignedUp(username, password, node1, crypto);
        updatePkis();

        byte[] data = new byte[2 * 1024 * 1024];
        random.nextBytes(data);
        user.getUserRoot().join().uploadOrReplaceFile("data.bin", AsyncReader.build(data), data.length,
                user.network, crypto, () -> false, x -> {}).join();

        List<UserPublicKeyLink> existing = user.network.coreNode.getChain(username).join();
        List<UserPublicKeyLink> newChain = peergos.shared.user.Migrate.buildMigrationChain(existing, newStorageNodeId, user.signer.secret).join();
        UserContext userViaNewServer = ensureSignedUp(username, password, node2, crypto);
        List<BatWithId> bats = node1.batCave.getUserBats(username, userViaNewServer.signer).join();
        Optional<BatWithId> mirrorBat = Optional.of(bats.get(bats.size() - 1));
        long usage = user.getSpaceUsage(false).join();
        userViaNewServer.network.coreNode.migrateUser(username, newChain, originalNodeId, mirrorBat, LocalDateTime.now(), usage, true).join();

        UserContext postMigration = ensureSignedUp(username, password, node2.clear(), crypto);
        FileWrapper file = postMigration.getByPath(PathUtil.get(username, "data.bin")).join().get();
        byte[] read = Serialize.readFully(file.getInputStream(postMigration.network, crypto, x -> {}).join(), data.length).join();
        Assert.assertArrayEquals(data, read);
    }

    @Test
    public void largeP2pWrites() {
        if (iNode1 == 0 || iNode2 == 0)
            return; // Don't test to/from pki node
        String username = generateUsername(random);
        String password = randomString();
        NetworkAccess node1 = getNode(iNode1);
        NetworkAccess node2 = getNode(iNode2);
        UserContext user = ensureSignedUp(username, password, node1, crypto);
        updatePkis();

        UserContext viaProxy = ensureSignedUp(username, password, node2, crypto);

        byte[] data = new byte[2 * 1024 * 1024];

        for (int i=0; i < 100; i++) {
            FileWrapper home = viaProxy.getUserRoot().join();
            home.uploadFileJS(i + "", AsyncReader.build(data), 0, data.length, false, home.mirrorBatId(), node2, crypto, x -> {}, viaProxy.getTransactionService(), f -> Futures.of(true)).join();
        }
    }

    @Test
    public void invalidMigrate() {
        if (iNode1 == 0 || iNode2 == 0)
            return; // Don't test migration to/from pki node
        String username = generateUsername(random);
        String password = randomString();
        NetworkAccess node1 = getNode(iNode1);
        Multihash originalNodeId = node1.dhtClient.id().join();
        UserContext user = ensureSignedUp(username, password, node1, crypto);
        String evilusername = randomUsername("evil", new Random());
        UserContext evil = ensureSignedUp(evilusername, password, node1, crypto);
        updatePkis();

        // try to migrate with an invalid claim chain
        UserService node2 = getService(iNode2);
        List<UserPublicKeyLink> existing = user.network.coreNode.getChain(username).join();
        Multihash newStorageNodeId = node2.storage.id().join();

        List<UserPublicKeyLink> evilChain = evil.network.coreNode.getChain(evilusername).join();
        UserPublicKeyLink evilLast = evilChain.get(0);
        UserPublicKeyLink.Claim newClaim = UserPublicKeyLink.Claim.build(username, evil.signer.secret,
                LocalDate.now().plusMonths(2), Arrays.asList(newStorageNodeId)).join();
        UserPublicKeyLink evilUpdate = evilLast.withClaim(newClaim);
        List<UserPublicKeyLink> newChain = Arrays.asList(evilUpdate);
        UserContext userViaNewServer = ensureSignedUp(username, password, getNode(iNode2), crypto);
        List<BatWithId> bats = user.network.batCave.getUserBats(username, userViaNewServer.signer).join();
        Optional<BatWithId> mirrorBat = Optional.of(bats.get(bats.size() - 1));
        try {
            userViaNewServer.network.coreNode.migrateUser(username, newChain, originalNodeId, mirrorBat, LocalDateTime.now(), 1_000_000, true).join();
            throw new RuntimeException("Shouldn't get here!");
        } catch (CompletionException e) {}

        List<UserPublicKeyLink> chain = userViaNewServer.network.coreNode.getChain(username).join();
        Multihash storageNode = chain.get(chain.size() - 1).claim.storageProviders.stream().findFirst().get();
        Assert.assertTrue(storageNode.equals(originalNodeId));
    }

    /** Take over a user whose home server is unreachable, from our mirror of their data.
     *
     *  The chain assertion reads from the pki node rather than either mirror, so a stale mirror
     *  cannot make this pass or fail for the wrong reason.
     */
    @Test
    public void forceMigrateFromUnreachableHome() throws Exception {
        if (iNode1 == 0 || iNode2 == 0)
            return; // Don't test migration to/from pki node
        String username = generateUsername(random);
        String password = randomString();
        NetworkAccess node1 = getNode(iNode1);

        UserContext user = ensureSignedUp(username, password, node1, crypto);
        String filename = "somedata.bin";
        byte[] data = new byte[1024 * 1024];
        new Random(42).nextBytes(data);
        user.getUserRoot().join().uploadOrReplaceFile(filename, AsyncReader.build(data),
                data.length, user.network, crypto, () -> false, x -> {}).join();
        updatePkis();

        // A forced migration reads the user out of the target's mirror, so the target has to be a
        // real mirror of them: given them quota, and running the daemon's mirror thread for them.
        // Quota goes first so a negative answer never lands in the weMirror cache.
        giveQuota(iNode2, username, 1024L * 1024 * 1024);
        SigningKeyPair loginKeys = mirrorUserOn(iNode2, username, password, user);
        NetworkAccess node2 = getNode(iNode2);
        Multihash newStorageNodeId = node2.dhtClient.id().join();

        // it refuses to migrate a user to the server they are already on
        Assert.assertFalse(peergos.server.Migrate.migrateFromMirror(username, () -> password, () -> true, node1, crypto));

        // signing in above can move the user on, and the mirror thread runs on its own schedule, so
        // let it catch up before the home server it is copying from goes away
        awaitMirrorCaughtUp(iNode2, iNode1, user.signer.publicKeyHash);
        stopServer(iNode1);
        try {
            // What a forced migration needs from the mirror, asserted separately so that a failure
            // here is not reported as the migration failing. Both are answered by this node's own
            // copy: the home server they would otherwise be proxied to is down.
            PublicKeyHash owner = user.signer.publicKeyHash;
            String pointerRead = describe(() -> node2.mutable.getPointer(owner, owner).join()
                    .map(p -> p.length + " bytes").orElse("no pointer"));
            String loginRead = describe(() -> node2.account.getLoginData(username, loginKeys.publicSigningKey,
                    TimeLimitedClient.signNow(loginKeys.secretSigningKey).join(), Optional.empty(),
                    Optional.empty(), false, false, true).join().resp.isA() ? "login data present" : "2fa required");
            System.out.println("  from the mirror, pointer: " + pointerRead);
            System.out.println("  from the mirror, login:   " + loginRead);
            Assert.assertTrue("pointer served from the mirror: " + pointerRead, pointerRead.endsWith(" bytes"));
            Assert.assertEquals("login data present", loginRead);

            // saying no at the warning leaves the user where they are
            Assert.assertFalse(peergos.server.Migrate.migrateFromMirror(username, () -> password, () -> false, node2, crypto));
            List<UserPublicKeyLink> declined = getNode(0).coreNode.getChain(username).join();
            Assert.assertNotEquals(newStorageNodeId,
                    declined.get(declined.size() - 1).claim.storageProviders.stream().findFirst().get());

            Assert.assertTrue(peergos.server.Migrate.migrateFromMirror(username, () -> password, () -> true, node2, crypto));

            List<UserPublicKeyLink> chain = getNode(0).coreNode.getChain(username).join();
            Multihash storageNode = chain.get(chain.size() - 1).claim.storageProviders.stream().findFirst().get();
            Assert.assertEquals(newStorageNodeId, storageNode);

            // a fresh login on the new home server, with the old one still down
            UserContext postMigration = ensureSignedUp(username, password, node2.clear(), crypto);
            FileWrapper migrated = postMigration.getByPath("/" + username + "/" + filename).join().get();
            Assert.assertEquals(data.length, migrated.getSize());
        } finally {
            // Restarting only works through an identity rotation, and a failure here must not
            // replace whatever the test was actually asserting.
            try {
                rotateServerIdentity(iNode1);
                startServer(iNode1);
            } catch (Throwable t) {
                System.err.println("Could not restart node " + iNode1 + " after the migration test");
                t.printStackTrace();
            }
        }
    }

    /** Blocks fetched from another node are held under the never-closed tid "", which gc only clears once
     *  it is a day old, so stand in for that day passing.
     */
    public static void expireTransactions(Args node, PublicKeyHash owner) {
        Args withDb = node.with("transactions-sql-file", node.getArg("transactions-sql-file", "transactions.sql"));
        JdbcTransactionStore.build(Builder.getDBConnector(withDb, "transactions-sql-file"), new SqliteCommands())
                .clearOldTransactions(owner, System.currentTimeMillis() + 1);
    }

    private long mirroredBlockCount(int i, String username) throws Exception {
        Path userBlocks = Builder.blockstorePath(argsToCleanUp.get(i)).resolve(username);
        if (! userBlocks.toFile().exists())
            return 0;
        try (Stream<Path> files = Files.walk(userBlocks)) {
            return files.filter(p -> p.toString().endsWith(".data")).count();
        }
    }

    @Test
    public void mirrorDropsDeletedAccount() throws Exception {
        if (iNode1 == 0 || iNode2 == 0)
            return;
        String username = generateUsername(random);
        String password = randomString();
        UserContext user = ensureSignedUp(username, password, getNode(iNode1), crypto);
        byte[] data = new byte[1024 * 1024];
        new Random(43).nextBytes(data);
        user.getUserRoot().join().uploadOrReplaceFile("somedata.bin", AsyncReader.build(data),
                data.length, user.network, crypto, () -> false, x -> {}).join();
        updatePkis();

        giveQuota(iNode2, username, 1024L * 1024 * 1024);
        mirrorUserOn(iNode2, username, password, user);
        PublicKeyHash owner = user.signer.publicKeyHash;
        awaitMirrorCaughtUp(iNode2, iNode1, owner);
        long before = mirroredBlockCount(iNode2, username);
        Assert.assertTrue("mirror holds the user's blocks", before > 0);

        // as a gc on the mirror leaves if it runs before the user's first pointer arrives, which its first one can
        Path snapshot = argsToCleanUp.get(iNode2).getPeergosDir().resolve("pointer-snapshots").resolve(username + ".cbor");
        Files.createDirectories(snapshot.getParent());
        Files.write(snapshot, new CborObject.CborList(Collections.emptyList()).serialize());

        user.deleteAccount(password, UserTests::noMfa).join();
        awaitMirrorCaughtUp(iNode2, iNode1, owner);
        expireTransactions(argsToCleanUp.get(iNode2), owner);
        expireTransactions(argsToCleanUp.get(iNode1), owner);
        getService(iNode2).gc.collect(s -> Futures.of(true));
        getService(iNode1).gc.collect(s -> Futures.of(true));

        Assert.assertEquals("home still holds blocks of a deleted account", 0, mirroredBlockCount(iNode1, username));
        Assert.assertEquals("mirror still holds blocks of a deleted account", 0, mirroredBlockCount(iNode2, username));
    }

    /** An unknown user is refused rather than migrated. */
    @Test
    public void forceMigrateUnknownUser() {
        if (iNode1 == 0 || iNode2 == 0)
            return;
        Assert.assertFalse(peergos.server.Migrate.migrateFromMirror(generateUsername(random), () -> randomString(),
                () -> true, getNode(iNode2), crypto));
    }

    private static void assertUploadOverQuotaRejected(UserContext user, Path dir, int size) {
        try {
            user.getByPath(dir).join().get().uploadOrReplaceFile("big.bin", AsyncReader.build(new byte[size]), size,
                    user.network, user.crypto, () -> false, x -> {}).join();
            Assert.fail("Writer quota wasn't enforced");
        } catch (CompletionException e) {
            String message = peergos.shared.util.Exceptions.getRootCause(e).getMessage();
            Assert.assertTrue(message, message != null && message.contains("Storage quota reached"));
        }
    }

    @Test
    public void writerQuotaViaOtherNode() {
        UserContext owner = ensureSignedUp(generateUsername(random), randomString(), getNode(iNode2), crypto);
        UserContext sharee = ensureSignedUp(generateUsername(random), randomString(), getNode(iNode1), crypto);
        updatePkis();
        PeergosNetworkUtils.friendBetweenGroups(List.of(owner), List.of(sharee));
        owner.getUserRoot().join().mkdir("team", owner.network, false, owner.mirrorBatId(), crypto).join();
        Path dir = PathUtil.get(owner.username, "team");
        owner.shareWriteAccessWith(dir, Set.of(sharee.username)).join();
        owner.setWriteShareQuota(dir, Optional.of(1024L * 1024)).join();

        assertUploadOverQuotaRejected(sharee, dir, 3 * 1024 * 1024);
        peergos.shared.storage.WriterUsageInfo space = sharee.getWriteUsageInfo(sharee.getByPath(dir).join().get()).join();
        Assert.assertTrue(space.available.isPresent());
    }

    @Test
    public void migrateWithWriterQuota() {
        if (iNode1 == 0 || iNode2 == 0)
            return; // Don't test migration to/from pki node
        String username = generateUsername(random);
        String password = randomString();
        NetworkAccess node1 = getNode(iNode1);
        Multihash originalNodeId = node1.dhtClient.id().join();
        NetworkAccess node2 = getNode(iNode2);
        Multihash newStorageNodeId = node2.dhtClient.id().join();

        UserContext user = ensureSignedUp(username, password, node1, crypto);
        UserContext sharee = ensureSignedUp(generateUsername(random), randomString(), node1, crypto);
        updatePkis();
        PeergosNetworkUtils.friendBetweenGroups(List.of(user), List.of(sharee));
        user.getUserRoot().join().mkdir("team", user.network, false, user.mirrorBatId(), crypto).join();
        Path dir = PathUtil.get(username, "team");
        user.shareWriteAccessWith(dir, Set.of(sharee.username)).join();
        long quota = 1024L * 1024;
        user.setWriteShareQuota(dir, Optional.of(quota)).join();

        List<UserPublicKeyLink> existing = user.network.coreNode.getChain(username).join();
        List<UserPublicKeyLink> newChain = peergos.shared.user.Migrate.buildMigrationChain(existing, newStorageNodeId, user.signer.secret).join();
        UserContext userViaNewServer = ensureSignedUp(username, password, node2, crypto);
        List<BatWithId> bats = node1.batCave.getUserBats(username, userViaNewServer.signer).join();
        Optional<BatWithId> mirrorBat = Optional.of(bats.get(bats.size() - 1));
        long usage = user.getSpaceUsage(false).join();
        userViaNewServer.network.coreNode.migrateUser(username, newChain, originalNodeId, mirrorBat, LocalDateTime.now(), usage, true).join();

        UserContext postMigration = ensureSignedUp(username, password, node2.clear(), crypto);
        Assert.assertEquals(Optional.of(quota), postMigration.getWriteShareQuota(dir).join().quota);
        assertUploadOverQuotaRejected(sharee, dir, 3 * 1024 * 1024);
    }

    @Test
    public void internodeFriends() throws Exception {
        String username1 = generateUsername(random);
        String password1 = randomString();
        UserContext u1 = ensureSignedUp(username1, password1, getNode(iNode2), crypto);
        String username2 = generateUsername(random);
        String password2 = randomString();
        UserContext u2 = ensureSignedUp(username2, password2, getNode(iNode1), crypto);
        updatePkis();

        u2.sendFollowRequest(username1, SymmetricKey.random()).get();
        List<FollowRequestWithCipherText> u1Requests = u1.processFollowRequests().get();
        assertTrue("Receive a follow request", u1Requests.size() > 0);
        u1.sendReplyFollowRequest(u1Requests.get(0), true, true).get();
        List<FollowRequestWithCipherText> u2FollowRequests = u2.processFollowRequests().get();
        Optional<FileWrapper> u1ToU2 = u2.getByPath("/" + u1.username).get();
        assertTrue("Friend root present after accepted follow request", u1ToU2.isPresent());

        Optional<FileWrapper> u2ToU1 = u1.getByPath("/" + u2.username).get();
        assertTrue("Friend root present after accepted follow request", u2ToU1.isPresent());

        Set<String> u1Following = ensureSignedUp(username1, password1, getNode(iNode2).clear(), crypto).getSocialState().get()
                .followingRoots.stream().map(f -> f.getName())
                .collect(Collectors.toSet());
        assertTrue("Following correct", u1Following.contains(u2.username));

        Set<String> u2Following = ensureSignedUp(username2, password2, getNode(iNode1).clear(), crypto).getSocialState().get()
                .followingRoots.stream().map(f -> f.getName())
                .collect(Collectors.toSet());
        assertTrue("Following correct", u2Following.contains(u1.username));
    }

    @Test
    public void writeViaUnrelatedNode() throws Exception {
        String username1 = generateUsername(random);
        String password1 = randomString();
        UserContext u1 = ensureSignedUp(username1, password1, getNode(iNode2), crypto);
        updatePkis();

        byte[] data = "G'day mate!".getBytes();
        String filename = "hey.txt";
        FileWrapper root = u1.getUserRoot().get();
        FileWrapper upload = root.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length,
                getNode(iNode1), crypto, () -> false, x -> {}).get();
        Thread.sleep(10_000); // make sure pointer cache is invalidated
        Optional<FileWrapper> file = u1.getByPath("/" + username1 + "/" + filename).get();
        Assert.assertTrue(file.isPresent());
    }

    @Test
    public void grantAndRevokeFileReadAccess() throws Exception {
        int shareeCount = 2;
        PeergosNetworkUtils.grantAndRevokeFileReadAccess(getNode(iNode1), getNode(iNode2), shareeCount, random, this::updatePkis);
    }

    @Test
    public void grantAndRevokeDirReadAccess() throws Exception {
        int shareeCount = 2;
        PeergosNetworkUtils.grantAndRevokeDirReadAccess(getNode(iNode1), getNode(iNode2), shareeCount, random, this::updatePkis);
    }

    @Test
    public void publicLinkToFile() throws Exception {
        PeergosNetworkUtils.publicLinkToFile(random, getNode(iNode1), getNode(iNode2), this::updatePkis);
    }

    @Ignore
    @Test
    public void serverIdentityRotation() throws Exception {
        if (iNode1 == 0 || iNode2 == 0)
            return; // Don't test migration to/from pki node

        String password = randomString();
        String username = generateUsername(random);
        UserContext context = ensureSignedUp(username, password, getNode(iNode1), crypto);
        byte[] fileData = new byte[6*1024*1024];
        new Random(28).nextBytes(fileData);
        String filename = "somefile.bin";
        context.getUserRoot().join().uploadOrReplaceFile(filename, AsyncReader.build(fileData),
                fileData.length, context.network, crypto,  () -> false, x -> {}).join();
        FileWrapper file = context.getByPath(PathUtil.get(context.username + "/" + filename)).join().get();
        AbsoluteCapability cap = file.getPointer().capability.readOnly();

        context.getUserRoot().join().uploadOrReplaceFile(filename+"2", AsyncReader.build(fileData),
                fileData.length, context.network, crypto,  () -> false, x -> {}).join();
        FileWrapper file2 = context.getByPath(PathUtil.get(context.username + "/" + filename + "2")).join().get();
        AbsoluteCapability cap2 = file2.getPointer().capability.readOnly();

        Multihash originalHost = context.network.coreNode.getHomeServer(context.username).join().get();

        // rotate server identity, and check file cap works from other server
        stopServer(iNode1);
        rotateServerIdentity(iNode1);
        startServer(iNode1);
        Thread.sleep(60_000); // wait one DNS cycle

        // login through other server
        ensureSignedUp(username, password, getNode(iNode2), crypto);

        FileWrapper fromOtherServer = getNode(iNode2).getFile(cap, context.username).join().get();

        // update owner host and check cap still works from other server
        context = ensureSignedUp(username, password, getNode(iNode1), crypto);
        context.ensureCurrentHost().join();
        Multihash updatedHost = context.network.coreNode.getHomeServer(context.username).join().get();
        Assert.assertTrue(! updatedHost.equals(originalHost));

        // login again through other server
        ensureSignedUp(username, password, getNode(iNode2), crypto);
        FileWrapper afterRotation = getNode(iNode2).getFile(cap2, context.username).join().get();
    }
}
