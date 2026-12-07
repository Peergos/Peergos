package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.server.tests.util.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.storage.auth.BatWithId;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.user.*;

import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

public class MigrateAuthTests {
    private static final Crypto crypto = Main.initCrypto();
    private static Args normalArgs;
    private static NetworkAccess normal;

    @BeforeClass
    public static void init() throws Exception {
        Args args = UserTests.buildArgs()
                .with("useIPFS", "true")
                .with("async-bootstrap", "true")
                .removeArg(IpfsWrapper.IPFS_BOOTSTRAP_NODES);
        ServerProcesses pki = Main.PKI_INIT.main(args);
        PublicKeyHash peergosId = pki.localApi.coreNode.getPublicKeyHash("peergos").join().get();
        Multihash pkiNodeId = pki.localApi.storage.id().join();
        String bootstrapList = Main.getLocalBootstrapAddress(args.getInt("ipfs-swarm-port"), pkiNodeId).toString();

        int ipfsApiPort = TestPorts.getPort();
        int ipfsGatewayPort = TestPorts.getPort();
        int ipfsSwarmPort = TestPorts.getTcpAndUdpPort();
        int proxyTargetPort = TestPorts.getPort();
        normalArgs = UserTests.buildArgs()
                .with(Main.PEERGOS_PATH, Files.createTempDirectory("peergos-migrate-auth-" + System.nanoTime()).toString())
                .with("useIPFS", "true")
                .with("async-bootstrap", "false")
                .with("port", "" + TestPorts.getPort())
                .with("pki-node-id", pkiNodeId.toString())
                .with("peergos.identity.hash", peergosId.toString())
                .with("ipfs-gateway-address", "/ip4/127.0.0.1/tcp/" + ipfsGatewayPort)
                .with("ipfs-swarm-port", "" + ipfsSwarmPort)
                .with(IpfsWrapper.IPFS_BOOTSTRAP_NODES, bootstrapList)
                .with("proxy-target", Main.getLocalMultiAddress(proxyTargetPort).toString())
                .with("ipfs-api-address", Main.getLocalMultiAddress(ipfsApiPort).toString());
        Main.PEERGOS.main(normalArgs);
        normal = Builder.buildNonCachingJavaNetworkAccess(new URL("http://localhost:" + normalArgs.getInt("port")),
                false, 0, Optional.empty(), Optional.empty(), Optional.empty()).get();
    }

    @Test
    public void snapshotNotReturnedForCurrentChain() throws Exception {
        String username = PeergosNetworkUtils.generateUsername(new Random());
        UserContext.signUp(username, UserTests.randomString(), "", normal, crypto).join();

        HTTPCoreNode core = new HTTPCoreNode(new JavaPoster(new URL("http://localhost:" + normalArgs.getInt("port")), false));
        List<UserPublicKeyLink> chain = core.getChain(username).join();
        Multihash serverId = normal.dhtClient.id().join();
        UserSnapshot leaked;
        try {
            leaked = core.migrateUser(username, chain, serverId, Optional.empty(), LocalDateTime.MIN, 0, false).join();
        } catch (Exception expected) {
            return;
        }
        Assert.fail("Unauthenticated migrateUser returned snapshot: login data present=" + leaked.login.isPresent()
                + ", mirror bats=" + leaked.mirrorBats.size());
    }

    @Test
    public void mirrorOnThisServerStillAuthorised() {
        UserContext user = UserContext.signUp(PeergosNetworkUtils.generateUsername(new Random()), UserTests.randomString(), "", normal, crypto).join();
        Assert.assertTrue(user.mirrorOnThisServer(Optional.empty(), x -> {}).join());
    }

    @Test
    public void timeTokenFromOtherRequestCannotAddMirrorBat() throws Exception {
        String username = PeergosNetworkUtils.generateUsername(new Random());
        String password = UserTests.randomString();
        UserContext user = UserContext.signUp(username, password, "", normal, crypto).join();
        BatWithId original = user.getMirrorBat().join().get();

        // the same kind of token the client sends with getQuota, getUsage and getFollowRequests
        byte[] signedTime = peergos.shared.util.TimeLimitedClient.signNow(user.signer.secret).join();
        peergos.shared.storage.auth.Bat attackerBat = peergos.shared.storage.auth.Bat.random(crypto.random);
        peergos.shared.storage.auth.BatId attackerId = peergos.shared.storage.auth.BatId.sha256(attackerBat, crypto.hasher).join();
        BatWithId injected = new BatWithId(attackerBat, attackerId.id);
        HTTPCoreNode core = new HTTPCoreNode(new JavaPoster(new URL("http://localhost:" + normalArgs.getInt("port")), false));
        try {
            core.startMirror(username, injected, signedTime, ProofOfWork.empty()).join();
        } catch (Exception expected) {}

        UserContext relogin = UserContext.signIn(username, password, UserTests::noMfa, normal.clear(), crypto).join();
        Assert.assertEquals("Mirror bat replaced via replayed time token", original, relogin.getMirrorBat().join().get());
    }
}
