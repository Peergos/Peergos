package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.login.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** An account with an Ed25519 identity replaces it with an SLH-DSA one at login */
public class IdentityRotationTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("useIPFS", "false");
    private static NetworkAccess network;
    private static UserService service;
    private static final Random random = new Random(59);
    private static boolean before;

    @BeforeClass
    public static void init() {
        before = SigningKeyPair.SLHDSA_IDENTITIES;
        service = Main.PKI_INIT.main(args).localApi;
        network = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    @After
    public void reset() {
        SigningKeyPair.SLHDSA_IDENTITIES = before;
    }

    private static UserContext signIn(String username, String password, boolean slh) {
        SigningKeyPair.SLHDSA_IDENTITIES = slh;
        return UserContext.signIn(username, password, UserTests::noMfa, network.clear(), crypto).join();
    }

    private static PublicSigningKey.Type identityType(UserContext user) {
        return network.dhtClient.getSigningKey(user.signer.publicKeyHash, user.signer.publicKeyHash).join().get().type();
    }

    private static PublicKeyHash chainTail(String username) {
        List<UserPublicKeyLink> chain = network.coreNode.getChain(username).join();
        return chain.get(chain.size() - 1).owner;
    }

    @Test
    public void anEd25519IdentityIsReplacedAtLogin() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        Assert.assertEquals(PublicSigningKey.Type.Ed25519, identityType(user));
        byte[] data = upload(user, "a.bin");
        Path file = PathUtil.get(username, "a.bin");

        String friendPassword = generatePassword();
        UserContext friend = ensureSignedUp(generateUsername(random), friendPassword, network.clear(), crypto);
        friendBetweenGroups(List.of(user), List.of(friend));
        user.shareReadAccessWith(file, Set.of(friend.username)).join();
        String link = user.createSecretLink("/" + file, false, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(user.signer.publicKeyHash);

        UserContext rotated = signIn(username, password, true);
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, identityType(rotated));
        Assert.assertEquals(rotated.signer.publicKeyHash, chainTail(username));
        Assert.assertFalse(rotated.needsIdentityRotation());
        assertWorks(rotated, file, data);

        // what was shared before still reaches its readers
        UserContext friendAgain = signIn(friend.username, friendPassword, true);
        Assert.assertArrayEquals(data, read(friendAgain, file));
        UserContext viewer = UserContext.fromSecretLinkV2(link, () -> Futures.of(""), network.clear(), crypto).join();
        Assert.assertArrayEquals(data, read(viewer, file));

        // and the account goes on as any other
        String newPassword = generatePassword();
        rotated.changePassword(password, newPassword, UserTests::noMfa).join();
        UserContext afterChange = signIn(username, newPassword, true);
        Assert.assertEquals(rotated.signer.publicKeyHash, afterChange.signer.publicKeyHash);
        assertWorks(afterChange, file, data);
        byte[] later = upload(afterChange, "b.bin");
        Path laterFile = PathUtil.get(username, "b.bin");

        // shares and links made after the rotation
        afterChange.shareReadAccessWith(laterFile, Set.of(friend.username)).join();
        Assert.assertArrayEquals(later, read(signIn(friend.username, friendPassword, true), laterFile));
        String laterLink = afterChange.createSecretLink("/" + laterFile, false, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(afterChange.signer.publicKeyHash);
        Assert.assertArrayEquals(later, read(UserContext.fromSecretLinkV2(laterLink, () -> Futures.of(""), network.clear(), crypto).join(), laterFile));
    }

    /** With hybrid writers too, the identity moves first, so the writers' move sends our shares again under it */
    @Test
    public void theHybridWriterMoveFollowsTheNewIdentity() {
        boolean hybridBefore = SigningKeyPair.HYBRID_WRITERS;
        try {
            SigningKeyPair.HYBRID_WRITERS = false;
            SigningKeyPair.SLHDSA_IDENTITIES = false;
            String username = generateUsername(random), password = generatePassword();
            UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
            byte[] data = upload(user, "a.bin");
            Path file = PathUtil.get(username, "a.bin");
            String friendPassword = generatePassword();
            UserContext friend = ensureSignedUp(generateUsername(random), friendPassword, network.clear(), crypto);
            friendBetweenGroups(List.of(user), List.of(friend));
            user.shareReadAccessWith(file, Set.of(friend.username)).join();
            Assert.assertTrue(user.getUserRoot().join().writer().isEd25519());

            SigningKeyPair.HYBRID_WRITERS = true;
            UserContext moved = signIn(username, password, true);
            Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, identityType(moved));
            Assert.assertFalse(moved.getUserRoot().join().writer().isEd25519());
            Assert.assertEquals(moved.signer.publicKeyHash, moved.getUserRoot().join().getPointer().capability.owner);
            assertWorks(moved, file, data);

            FileWrapper shared = signIn(friend.username, friendPassword, true).getByPath(file).join().get();
            Assert.assertEquals(moved.signer.publicKeyHash, shared.getPointer().capability.owner);
            Assert.assertFalse(shared.writer().isEd25519());
        } finally {
            SigningKeyPair.HYBRID_WRITERS = hybridBefore;
        }
    }

    /** Once Ed25519 is broken anyone can sign as the old identity, so its pointer is frozen */
    @Test
    public void aSupersededIdentitysPointerIsFrozen() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        SigningPrivateKeyAndPublicHash old = user.signer;
        Assert.assertTrue("an identity can write its pointer", rewrite(old));

        UserContext rotated = signIn(username, password, true);
        Assert.assertNotEquals(old.publicKeyHash, rotated.signer.publicKeyHash);
        Assert.assertFalse("a superseded identity can't", rewrite(old));
        Assert.assertTrue("its successor can", rewrite(rotated.signer));
    }

    /** Write an identity's pointer, at its WriterData with a new login salt, then back */
    private static boolean rewrite(SigningPrivateKeyAndPublicHash identity) {
        PublicKeyHash key = identity.publicKeyHash;
        try {
            PointerUpdate current = service.mutable.getPointerTarget(key, key, service.storage).join();
            WriterData changed = WriterData.getWriterData(key, key, service.mutable, service.storage).join().props.get()
                    .withAlgorithm(SecretGenerationAlgorithm.getDefault(crypto.random));
            Cid target = IpfsTransaction.call(key, tid -> service.storage.put(key, identity, changed.serialize(), crypto.hasher, tid),
                    service.storage).join();
            PointerUpdate next = new PointerUpdate(current.updated, MaybeMultihash.of(target), PointerUpdate.increment(current.sequence));
            PointerUpdate back = new PointerUpdate(next.updated, current.updated, PointerUpdate.increment(next.sequence));
            return set(identity, next) && set(identity, back);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean set(SigningPrivateKeyAndPublicHash identity, PointerUpdate update) {
        byte[] signed = identity.secret.signMessage(update.serialize(), SigningDomain.POINTER).join();
        return service.mutable.setPointer(identity.publicKeyHash, identity.publicKeyHash, signed).join();
    }

    /** Stopped once our entry points hold the new identity, before anything else: the next login, even by a client
     *  that wouldn't start a rotation, uses the old identity the chain still names, and finishes */
    @Test
    public void aRotationStoppedPartWayIsFinished() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        byte[] data = upload(user, "a.bin");
        PublicKeyHash old = user.signer.publicKeyHash;

        SigningKeyPair next = SigningKeyPair.randomSlhdsa(crypto.random, crypto.slhdsa);
        SecretGenerationAlgorithm algorithm = WriterData.getWriterData(old, old, network.mutable, network.dhtClient)
                .join().props.get().generationAlgorithm.get();
        UserWithRoot credentials = UserUtil.generateUser(username, password, crypto, algorithm).join();
        PublicSigningKey loginPub = credentials.getUser().publicSigningKey;
        UserStaticData.EntryPoints entries = network.account.getLoginData(username, loginPub,
                        TimeLimitedClient.signNow(credentials.getUser().secretSigningKey).join(),
                        Optional.empty(), Optional.empty(), false, false, false)
                .join().resp.a().getData(credentials.getRoot());
        Assert.assertTrue(network.account.setLoginData(new LoginData(username,
                new UserStaticData(entries.rotatingTo(next), credentials.getRoot()), loginPub, Optional.empty()), user.signer, false).join());

        UserContext finished = signIn(username, password, false);
        PublicKeyHash nextHash = ContentAddressedStorage.hashKey(next.publicSigningKey);
        Assert.assertEquals(nextHash, finished.signer.publicKeyHash);
        Assert.assertEquals(nextHash, chainTail(username));
        Assert.assertFalse(finished.needsIdentityRotation());
        assertWorks(finished, PathUtil.get(username, "a.bin"), data);
    }

    private static void assertWorks(UserContext user, Path file, byte[] data) {
        Assert.assertArrayEquals(data, read(user, file));
        Assert.assertTrue(user.getQuota().join() > 0);
        Assert.assertTrue(user.getSpaceUsage(false).join() > 0);
        user.getFollowRequests().join();
        user.getSecondAuthMethods().join();
    }

    private static byte[] upload(UserContext user, String name) {
        byte[] data = new byte[2000];
        random.nextBytes(data);
        user.getUserRoot().join().uploadOrReplaceFile(name, AsyncReader.build(data), data.length, user.network,
                crypto, () -> false, x -> {}).join();
        return data;
    }

    private static byte[] read(UserContext context, Path path) {
        FileWrapper f = context.getByPath(path).join().get();
        AsyncReader in = f.getInputStream(context.network, crypto, x -> {}).join();
        return Serialize.readFully(in, f.getFileProperties().size).join();
    }
}
