package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.corenode.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** The pki key moves to a hybrid key and the peergos identity to an SLH-DSA one, as the pki-rotate command does */
public class PkiRotationTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("useIPFS", "false")
            .with("pki.secret.key.path", "test.pki.secret.key")
            .with("pki.public.key.path", "test.pki.public.key");
    private static ServerProcesses server;
    private static UserService service;
    private static NetworkAccess network;
    private static final Random random = new Random(71);
    private static boolean before;

    @BeforeClass
    public static void init() {
        before = SigningKeyPair.SLHDSA_IDENTITIES;
        server = Main.PKI_INIT.main(args);
        service = server.localApi;
        network = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    @AfterClass
    public static void reset() {
        SigningKeyPair.SLHDSA_IDENTITIES = before;
    }

    private static UserContext signUp(String username, String password) {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        return ensureSignedUp(username, password, network.clear(), crypto);
    }

    private static PublicSigningKey.Type keyType(PublicKeyHash key) {
        return network.dhtClient.getSigningKey(key, key).join().get().type();
    }

    @Test
    public void thePkiKeyThenThePeergosIdentityAreReplaced() throws Exception {
        IpfsCoreNode pki = server.pki.get();
        String password = args.getArg("peergos.password");
        PublicKeyHash oldIdentity = network.coreNode.getPublicKeyHash("peergos").join().get();
        SigningPrivateKeyAndPublicHash oldPki = PkiRotation.withHash(PkiRotation.currentKey(args, crypto));
        Assert.assertEquals(oldPki.publicKeyHash, pki.signer());
        String username = generateUsername(random), userPassword = generatePassword();
        signUp(username, userPassword);

        SigningKeyPair newPkiPair = PkiRotation.newKey(args, crypto);
        // a rerun finds the same new key
        Assert.assertEquals(newPkiPair.publicSigningKey, PkiRotation.newKey(args, crypto).publicSigningKey);
        PublicKeyHash newPki = PkiRotation.withHash(newPkiPair).publicKeyHash;
        // with no auth key, the legacy upgrade makes an Ed25519 identity, which mustn't pass for done
        NetworkAccess noAuthKeys = network.clear().withAccountCache(a -> (Account) java.lang.reflect.Proxy.newProxyInstance(
                Account.class.getClassLoader(), new Class<?>[]{Account.class}, (proxy, m, margs) -> {
                    if (m.getName().equals("registerAuthKey"))
                        return Futures.errored(new IllegalStateException("refused"));
                    try {
                        return m.invoke(a, margs);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                }));
        try {
            PkiRotation.rotate(pki, newPkiPair, password, UserTests::noMfa, noAuthKeys, crypto, System.out::println);
            Assert.fail("Finished with an identity that isn't SLH-DSA");
        } catch (Exception expected) {
            Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("not SLH-DSA"));
        }
        UserContext peergos = PkiRotation.rotate(pki, newPkiPair, password, UserTests::noMfa, network.clear(), crypto, System.out::println);

        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, keyType(peergos.signer.publicKeyHash));
        Assert.assertNotEquals(oldIdentity, peergos.signer.publicKeyHash);
        Assert.assertEquals(PublicSigningKey.Type.HybridEd25519MLDSA, keyType(newPki));
        Assert.assertEquals(newPki, pki.signer());
        Assert.assertEquals(Optional.of(newPki), peergos.getNamedKey(PkiRotation.PKI_KEY_NAME).join());
        // servers following the chain from the configured identity reach the new one
        List<UserPublicKeyLink> chain = network.coreNode.getChain("peergos").join();
        Assert.assertEquals(peergos.signer.publicKeyHash, PeergosIdentity.current(oldIdentity, chain, network.dhtClient).join());

        // the pki goes on, under its new key
        String later = generateUsername(random);
        signUp(later, generatePassword());
        UserContext.signIn(username, userPassword, UserTests::noMfa, network.clear(), crypto).join();
        UserContext.signIn("peergos", password, UserTests::noMfa, network.clear(), crypto).join();

        // as it would after a restart on the new keyfile
        IpfsCoreNode restarted = pki.withSigner(PkiRotation.withHash(newPkiPair));
        restarted.initialize(false);
        for (String u : List.of(username, later, "peergos"))
            Assert.assertEquals(pki.getChain(u).join(), restarted.getChain(u).join());

        // a restart on the old keyfile after an interruption carries on from the new key's root
        IpfsCoreNode interrupted = pki.withSigner(oldPki);
        interrupted.initialize(false);
        interrupted.moveToKey(PkiRotation.withHash(newPkiPair));
        for (String u : List.of(username, later, "peergos"))
            Assert.assertEquals(pki.getChain(u).join(), interrupted.getChain(u).join());

        // the old pki key is disowned
        PointerUpdate oldRoot = service.mutable.getPointerTarget(oldIdentity, oldPki.publicKeyHash, service.storage).join();
        PointerUpdate newRoot = service.mutable.getPointerTarget(oldIdentity, newPki, service.storage).join();
        PointerUpdate cas = new PointerUpdate(oldRoot.updated, newRoot.updated, PointerUpdate.increment(oldRoot.sequence));
        byte[] signed = oldPki.secret.signMessage(cas.serialize(), SigningDomain.POINTER).join();
        for (PublicKeyHash owner : List.of(oldIdentity, peergos.signer.publicKeyHash)) {
            try {
                service.mutable.setPointer(owner, oldPki.publicKeyHash, signed).join();
                Assert.fail("The old pki key wrote");
            } catch (Exception refused) {
                Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("Key not allowed to write"));
            }
        }

        // running it again changes nothing
        UserContext again = PkiRotation.rotate(pki, newPkiPair, password, UserTests::noMfa, network.clear(), crypto, System.out::println);
        Assert.assertEquals(peergos.signer.publicKeyHash, again.signer.publicKeyHash);
        Assert.assertEquals(newPki, pki.signer());

        PkiRotation.useNewKeyfiles(args);
        Assert.assertEquals(newPkiPair.publicSigningKey, PkiRotation.currentKey(args, crypto).publicSigningKey);
    }

    /** Between an interrupted rotation and its rerun the pki is under its new key already. A server started on the old
     *  keyfile would write under the old key, and the rerun, which carries on from the new one, would drop that.
     */
    @Test
    public void aPkiServerWontStartPartWayThroughARotation() throws Exception {
        IpfsCoreNode pki = server.pki.get();
        String password = args.getArg("peergos.password");
        SigningPrivateKeyAndPublicHash current = PkiRotation.withHash(PkiRotation.currentKey(args, crypto));
        Assert.assertEquals(current.publicKeyHash, pki.signer());

        // the new keyfiles are written before anything moves, and don't stop a server alone
        SigningKeyPair newPkiPair = PkiRotation.newKey(args, crypto);
        SigningPrivateKeyAndPublicHash newPki = PkiRotation.withHash(newPkiPair);
        PkiRotation.requireNotPartRotated(args, pki.withSigner(current));

        // a rotation that stops once the pki has moved, as PkiRotation.rotate does it
        UserContext peergos = UserContext.signIn("peergos", password, UserTests::noMfa, network.clear(), crypto).join();
        IpfsTransaction.call(peergos.signer.publicKeyHash,
                tid -> peergos.network.dhtClient.putSigningKey(peergos.signer.publicKeyHash, peergos.signer,
                        newPkiPair.publicSigningKey, crypto.hasher, tid),
                peergos.network.dhtClient).join();
        PkiRotation.requireNamedKeyInUse(args, pki);
        peergos.addNamedOwnedKeyAndCommit(PkiRotation.PKI_KEY_NAME, newPki).join();
        // stopped here, the peergos identity names a key the pki isn't under yet
        try {
            PkiRotation.requireNamedKeyInUse(args, pki);
            Assert.fail("A pki server started with its named key not moved to");
        } catch (IllegalStateException refused) {
            Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("Run pki-rotate again"));
        }
        pki.moveToKey(newPki);
        PkiRotation.requireNamedKeyInUse(args, pki);

        // the keyfiles are still the old ones, which is what a restart would use
        Assert.assertEquals(current.publicKeyHash, PkiRotation.withHash(PkiRotation.currentKey(args, crypto)).publicKeyHash);
        try {
            PkiRotation.requireNotPartRotated(args, pki.withSigner(current));
            Assert.fail("A pki server started on the old key after the pki had moved to the new one");
        } catch (IllegalStateException refused) {
            Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("Run pki-rotate again"));
        }
        // the server pki-rotate itself starts, to finish the rotation, may
        PkiRotation.rotating = true;
        try {
            PkiRotation.requireNotPartRotated(args, pki.withSigner(current));
        } finally {
            PkiRotation.rotating = false;
        }

        // as may one that is on the new key already
        PkiRotation.requireNotPartRotated(args, pki.withSigner(newPki));

        // and once the rotation has put its keyfiles in place, so does any
        PkiRotation.useNewKeyfiles(args);
        PkiRotation.requireNotPartRotated(args, pki.withSigner(newPki));
    }

    /** The keyfile swap is four renames, and a rerun finishes one that stopped at any of them */
    @Test
    public void aKeyfileSwapStoppedPartWayIsFinished() throws Exception {
        Path dir = Files.createTempDirectory("pki-swap");
        Args a = args.with(Main.PEERGOS_PATH, dir.toString());
        Path secret = a.fromPeergosDir("pki.secret.key.path"), pub = a.fromPeergosDir("pki.public.key.path");
        Path newSecret = suffixed(secret, PkiRotation.NEW_SUFFIX), newPub = suffixed(pub, PkiRotation.NEW_SUFFIX);
        Files.copy(args.fromPeergosDir("pki.secret.key.path"), secret);
        Files.copy(args.fromPeergosDir("pki.public.key.path"), pub);
        PublicSigningKey next = PkiRotation.newKey(a, crypto).publicSigningKey;
        byte[] secretBefore = Files.readAllBytes(secret), pubBefore = Files.readAllBytes(pub);
        byte[] secretAfter = Files.readAllBytes(newSecret), pubAfter = Files.readAllBytes(newPub);

        Assert.assertFalse("new keyfiles alone aren't a swap", PkiRotation.swapStarted(a));

        // stopped after the old secret keyfile was moved aside, after the new one took its place, and after the old
        // public keyfile was moved aside
        for (int i = 0; i < 3; i++) {
            for (Path f : List.of(secret, pub, newSecret, newPub))
                Files.deleteIfExists(f);
            Files.write(secret, secretBefore);
            Files.write(pub, pubBefore);
            Files.write(newSecret, secretAfter);
            Files.write(newPub, pubAfter);
            Files.delete(secret);
            if (i >= 1)
                Files.move(newSecret, secret);
            if (i >= 2)
                Files.delete(pub);
            Assert.assertTrue("state " + i, PkiRotation.swapStarted(a));
            PkiRotation.useNewKeyfiles(a);
            Assert.assertFalse("state " + i, PkiRotation.swapStarted(a));
            Assert.assertEquals("state " + i, next, PkiRotation.currentKey(a, crypto).publicSigningKey);
        }
    }

    private static Path suffixed(Path p, String suffix) {
        return p.resolveSibling(p.getFileName() + suffix);
    }

    /** As for a peergos user that isn't legacy */
    @Test
    public void anIdentityWithANamedKeyIsReplacedGivenItsSigner() {
        String username = generateUsername(random), password = generatePassword();
        UserContext user = signUp(username, password);
        SigningKeyPair namedPair = SigningKeyPair.randomHybrid(crypto.random, crypto.signer, crypto.mldsa);
        SigningPrivateKeyAndPublicHash named = PkiRotation.withHash(namedPair);
        IpfsTransaction.call(user.signer.publicKeyHash, tid -> user.network.dhtClient.putSigningKey(user.signer.publicKeyHash,
                user.signer, namedPair.publicSigningKey, crypto.hasher, tid), user.network.dhtClient).join();
        user.addNamedOwnedKeyAndCommit("x", named).join();

        SigningKeyPair.SLHDSA_IDENTITIES = true;
        try {
            user.rotateIdentityWith(password, UserTests::noMfa, Map.of()).join();
            Assert.fail("Rotated without the named key's signer");
        } catch (Exception expected) {
            Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("no signer for"));
        }
        UserContext rotated = user.rotateIdentityWith(password, UserTests::noMfa, Map.of(named.publicKeyHash, named)).join();
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, keyType(rotated.signer.publicKeyHash));
        Assert.assertEquals(Optional.of(named.publicKeyHash), rotated.getNamedKey("x").join());
        List<UserPublicKeyLink> chain = network.coreNode.getChain(username).join();
        Assert.assertEquals(rotated.signer.publicKeyHash, chain.get(chain.size() - 1).owner);
    }
}
