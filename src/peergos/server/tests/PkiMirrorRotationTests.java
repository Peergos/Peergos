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
import peergos.shared.io.ipfs.*;
import peergos.shared.user.*;

import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** A server configured with the peergos identity it started with goes on mirroring the pki after both are rotated */
public class PkiMirrorRotationTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Random random = new Random(83);
    private static Args pkiArgs;
    private static ServerProcesses pkiServer;
    private static NetworkAccess pki, mirror;
    private static boolean before;

    @BeforeClass
    public static void init() throws Exception {
        before = SigningKeyPair.SLHDSA_IDENTITIES;
        pkiArgs = UserTests.buildArgs()
                .with("useIPFS", "true")
                .with("async-bootstrap", "true")
                .with("pki.secret.key.path", "test.pki.secret.key")
                .with("pki.public.key.path", "test.pki.public.key")
                .removeArg(IpfsWrapper.IPFS_BOOTSTRAP_NODES);
        pkiServer = Main.PKI_INIT.main(pkiArgs);
        UserService service = pkiServer.localApi;
        pki = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
        PublicKeyHash peergosId = service.coreNode.getPublicKeyHash("peergos").join().get();
        Multihash pkiNodeId = service.storage.id().join();
        String bootstrapList = Main.getLocalBootstrapAddress(pkiArgs.getInt("ipfs-swarm-port"), pkiNodeId).toString();

        Args mirrorArgs = UserTests.buildArgs()
                .with(Main.PEERGOS_PATH, Files.createTempDirectory("peergos-pki-mirror-" + System.nanoTime()).toString())
                .with("useIPFS", "true")
                .with("async-bootstrap", "false")
                .with("port", "" + TestPorts.getPort())
                .with("pki-node-id", pkiNodeId.toString())
                .with("peergos.identity.hash", peergosId.toString())
                .with("ipfs-gateway-address", "/ip4/127.0.0.1/tcp/" + TestPorts.getPort())
                .with("ipfs-swarm-port", "" + TestPorts.getTcpAndUdpPort())
                .with(IpfsWrapper.IPFS_BOOTSTRAP_NODES, bootstrapList)
                .with("proxy-target", Main.getLocalMultiAddress(TestPorts.getPort()).toString())
                .with("ipfs-api-address", Main.getLocalMultiAddress(TestPorts.getPort()).toString());
        Main.PEERGOS.main(mirrorArgs);
        mirror = Builder.buildNonCachingJavaNetworkAccess(new URL("http://localhost:" + mirrorArgs.getInt("port")),
                false, 0, Optional.empty(), Optional.empty(), Optional.empty()).get();
    }

    @AfterClass
    public static void reset() {
        SigningKeyPair.SLHDSA_IDENTITIES = before;
    }

    private static void rotate() {
        PkiRotation.rotate(pkiServer.pki.get(), PkiRotation.newKey(pkiArgs, crypto), pkiArgs.getArg("peergos.password"),
                UserTests::noMfa, pki.clear(), crypto, System.out::println);
        PkiRotation.useNewKeyfiles(pkiArgs);
    }

    /** A chain update through the mirror makes it read the pki again */
    private static void renewThroughMirror(UserContext user) {
        List<UserPublicKeyLink> chain = mirror.coreNode.getChain(user.username).join();
        List<UserPublicKeyLink> renewed = UserPublicKeyLink.createInitial(user.signer, user.username,
                LocalDate.now().plusMonths(3).plusDays(random.nextInt(20)), chain.get(chain.size() - 1).claim.storageProviders).join();
        Assert.assertTrue(UserContext.updateChainWithRetry(user.username, renewed, "", crypto.hasher, mirror, x -> {}).join());
    }

    @Test
    public void aMirrorFollowsTheRotatedPki() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        UserContext onMirror = ensureSignedUp(generateUsername(random), generatePassword(), mirror, crypto);

        rotate();
        // and the pki key again, which only the new peergos identity names
        rotate();
        PublicKeyHash newPeergos = pki.coreNode.getChain("peergos").join().stream().reduce((a, b) -> b).get().owner;

        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String onPki = generateUsername(random);
        ensureSignedUp(onPki, generatePassword(), pki.clear(), crypto);

        // the first read finds the peergos chain through the configured identity, the next follows it
        renewThroughMirror(onMirror);
        renewThroughMirror(onMirror);
        List<UserPublicKeyLink> peergosChain = mirror.coreNode.getChain("peergos").join();
        Assert.assertEquals(newPeergos, peergosChain.get(peergosChain.size() - 1).owner);
        Assert.assertFalse("The mirror missed a signup made under the newest pki key",
                mirror.coreNode.getChain(onPki).join().isEmpty());
    }
}
