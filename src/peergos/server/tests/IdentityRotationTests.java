package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.login.*;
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
    private static final Random random = new Random(59);
    private static boolean before;

    @BeforeClass
    public static void init() {
        before = SigningKeyPair.SLHDSA_IDENTITIES;
        UserService service = Main.PKI_INIT.main(args).localApi;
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
