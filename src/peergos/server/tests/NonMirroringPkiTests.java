package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.crypto.asymmetric.curve25519.*;
import peergos.server.crypto.random.*;
import peergos.server.storage.*;
import peergos.server.tests.util.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** Servers run with -mirror-pki false still host their own signups, and the pki stores only their chains */
public class NonMirroringPkiTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Random random = new Random(41);
    private static final long PLAN = 200L * 1024 * 1024 * 1024;
    private static Args pkiArgs, freeArgs, paidArgs;
    private static UserService pki, free, paidService;
    private static NetworkAccess pkiNetwork, freeNetwork, paid;
    private static PaidSignupTests.PaymentServer payments;

    @BeforeClass
    public static void init() throws Exception {
        payments = new PaidSignupTests.PaymentServer();
        pkiArgs = UserTests.buildArgs()
                .with("useIPFS", "true")
                .with("async-bootstrap", "true")
                // keeps the signup difficulty at zero, so a direct paid signup needs no proof of work
                .with("max-daily-signups", "100000000")
                .removeArg(IpfsWrapper.IPFS_BOOTSTRAP_NODES);
        pki = Main.PKI_INIT.main(pkiArgs).localApi;
        PublicKeyHash peergosId = pki.coreNode.getPublicKeyHash("peergos").join().get();
        Multihash pkiNodeId = pki.storage.id().join();
        String bootstrapList = Main.getLocalBootstrapAddress(pkiArgs.getInt("ipfs-swarm-port"), pkiNodeId).toString();

        freeArgs = nonMirroring(pkiNodeId, peergosId, bootstrapList);
        free = Main.PEERGOS.main(freeArgs).localApi;
        freeNetwork = Builder.buildLocalJavaNetworkAccess(freeArgs.getInt("port")).join();

        paidArgs = nonMirroring(pkiNodeId, peergosId, bootstrapList)
                .with("quota-admin-address", "/ip4/127.0.0.1/tcp/" + payments.port())
                .with("max-daily-paid-signups", "1000");
        paidService = Main.PEERGOS.main(paidArgs).localApi;
        paid = Builder.buildNonCachingJavaNetworkAccess(new URL("http://localhost:" + paidArgs.getInt("port")),
                false, 0, Optional.empty(), Optional.empty(), Optional.empty()).get();
        payments.dht = paid.dhtClient;

        pkiNetwork = Builder.buildLocalJavaNetworkAccess(pkiArgs.getInt("port")).join();
    }

    private static Args nonMirroring(Multihash pkiNodeId, PublicKeyHash peergosId, String bootstrapList) throws Exception {
        return UserTests.buildArgs()
                .with(Main.PEERGOS_PATH, Files.createTempDirectory("peergos-nomirror-" + System.nanoTime()).toString())
                .with("useIPFS", "true")
                .with("async-bootstrap", "false")
                .with("mirror-pki", "false")
                .with("port", "" + TestPorts.getPort())
                .with("pki-node-id", pkiNodeId.toString())
                .with("peergos.identity.hash", peergosId.toString())
                .with("ipfs-gateway-address", "/ip4/127.0.0.1/tcp/" + TestPorts.getPort())
                .with("ipfs-swarm-port", "" + TestPorts.getTcpAndUdpPort())
                .with(IpfsWrapper.IPFS_BOOTSTRAP_NODES, bootstrapList)
                .with("proxy-target", Main.getLocalMultiAddress(TestPorts.getPort()).toString())
                .with("ipfs-api-address", Main.getLocalMultiAddress(TestPorts.getPort()).toString());
    }

    @AfterClass
    public static void reset() {
        payments.close();
    }

    private static Optional<byte[]> storedPointer(Args server, PublicKeyHash owner) {
        // the servers' own default, which the args given to main don't carry
        Args withDb = server.with("mutable-pointers-file", "mutable.sql");
        return Builder.buildRawPointers(withDb, Builder.getDBConnector(withDb, "mutable-pointers-file"))
                .getPointer(owner).join();
    }

    private static void assertHostedOn(UserService home, Args homeArgs, String username, PublicKeyHash owner) {
        List<UserPublicKeyLink> chain = pki.coreNode.getChain(username).join();
        Assert.assertFalse("pki has no chain for " + username, chain.isEmpty());
        Multihash host = chain.get(chain.size() - 1).claim.storageProviders.get(0);
        Assert.assertEquals(home.storage.id().join().bareMultihash(), host.bareMultihash());
        Assert.assertTrue("home server doesn't hold the user's root pointer", storedPointer(homeArgs, owner).isPresent());
        Assert.assertTrue("pki holds the user's root pointer", storedPointer(pkiArgs, owner).isEmpty());
    }

    @Test
    public void noMirrorState() {
        Assert.assertFalse(Files.exists(freeArgs.fromPeergosDir("pki-mirror-state-path", "pki-state.cbor")));
    }

    @Test
    public void freeSignup() {
        String username = generateUsername(random), password = generatePassword();
        UserContext user = UserContext.signUp(username, password, "", freeNetwork, crypto).join();
        assertHostedOn(free, freeArgs, username, user.signer.publicKeyHash);

        UserContext again = UserContext.signIn(username, password, UserTests::noMfa, freeNetwork.clear(), crypto).join();
        Assert.assertEquals(user.signer.publicKeyHash, again.signer.publicKeyHash);
        again.getUserRoot().join();
    }

    @Test
    public void paidSignup() {
        String username = generateUsername(random), password = generatePassword();
        UserContext user = UserContext.signUp(username, password, "", Optional.empty(), id -> {},
                Optional.of(props -> {
                    payments.cards.add(username);
                    return Futures.of(new Plan(PLAN, false));
                }), paid.clear(), crypto, x -> {}).join();
        assertHostedOn(paidService, paidArgs, username, user.signer.publicKeyHash);

        UserContext again = UserContext.signIn(username, password, UserTests::noMfa, paid.clear(), crypto).join();
        Assert.assertEquals(user.signer.publicKeyHash, again.signer.publicKeyHash);
        again.getUserRoot().join();
    }

    @Test
    public void findsUsersOfOtherServers() {
        String username = generateUsername(random);
        UserContext user = UserContext.signUp(username, generatePassword(), "", pkiNetwork, crypto).join();
        Assert.assertEquals(Optional.of(user.signer.publicKeyHash), free.coreNode.getPublicKeyHash(username).join());
        Assert.assertEquals(username, free.coreNode.getUsername(user.signer.publicKeyHash).join());
    }

    private static SigningPrivateKeyAndPublicHash newIdentity() {
        SigningKeyPair keys = SigningKeyPair.random(new SafeRandomJava(), new Ed25519Java());
        return new SigningPrivateKeyAndPublicHash(ContentAddressedStorage.hashKey(keys.publicSigningKey), keys.secretSigningKey);
    }

    private static UserPublicKeyLink hostedOnFree(SigningPrivateKeyAndPublicHash signer, String username) {
        return UserPublicKeyLink.createInitial(signer, username, LocalDate.now().plusMonths(2),
                List.of(free.storage.id().join())).join().get(0);
    }

    @Test
    public void pkiRefusesSetupOperationsForAnotherHost() {
        String username = generateUsername(random);
        UserPublicKeyLink chain = hostedOnFree(newIdentity(), username);
        Assert.assertTrue(pki.coreNode.startPaidSignup(username, chain, ProofOfWork.empty()).join().isA());

        Bat bat = Bat.random(crypto.random);
        BatWithId withId = new BatWithId(bat, BatId.sha256(bat, crypto.hasher).join().id);
        OpLog setup = new OpLog(Collections.emptyList(), null, Optional.of(new Pair<>(withId, new byte[0])));
        try {
            pki.coreNode.completePaidSignup(username, chain, setup, new byte[0], ProofOfWork.empty()).join();
            Assert.fail("pki accepted setup operations it would drop");
        } catch (CompletionException expected) {}
        Assert.assertTrue(pki.coreNode.getChain(username).join().isEmpty());

        // what a home server sends once it has applied the operations itself
        pki.coreNode.completePaidSignup(username, chain, OpLog.empty(), new byte[0], ProofOfWork.empty()).join();
        Assert.assertEquals(List.of(chain), pki.coreNode.getChain(username).join());
    }
}
