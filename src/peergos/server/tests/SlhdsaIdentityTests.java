package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** A new account with an SLH-DSA identity, which signs everything the account itself signs */
public class SlhdsaIdentityTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("useIPFS", "false");
    private static UserService service;
    private static NetworkAccess local, http;
    private static final Random random = new Random(53);
    private static boolean before;

    @BeforeClass
    public static void init() throws Exception {
        before = SigningKeyPair.SLHDSA_IDENTITIES;
        service = Main.PKI_INIT.main(args).localApi;
        local = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
        http = Builder.buildJavaNetworkAccess(new URI("http://localhost:" + args.getArg("port")).toURL(),
                false, Optional.empty(), Optional.empty()).join();
    }

    @AfterClass
    public static void reset() {
        SigningKeyPair.SLHDSA_IDENTITIES = before;
    }

    @Test
    public void anAccountWorks() throws Exception {
        anAccountWorks(local);
    }

    /** Over http, where every signature has to fit its request */
    @Test
    public void anAccountWorksOverHttp() throws Exception {
        anAccountWorks(http);
    }

    @Test
    public void anOversizedSignupIsRefused() throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URI("http://localhost:" + args.getArg("port") + "/" + Constants.CORE_URL + "signup")
                .toURL().openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        try (OutputStream out = conn.getOutputStream()) {
            DataOutputStream dout = new DataOutputStream(out);
            dout.writeInt(4);
            dout.write("huge".getBytes());
            // a chain within its own 4 MiB cap
            dout.writeInt(1024 * 1024);
            dout.write(new byte[1024 * 1024]);
        }
        try {
            Assert.assertNotEquals(200, conn.getResponseCode());
        } catch (IOException refused) {
            // the server stopped reading once over the cap, while the body was still being sent
            Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("Error writing to server"));
        }
    }

    private static UserContext signUp(String username, String password, NetworkAccess network, boolean slh) {
        SigningKeyPair.SLHDSA_IDENTITIES = slh;
        try {
            return ensureSignedUp(username, password, network.clear(), crypto);
        } finally {
            SigningKeyPair.SLHDSA_IDENTITIES = before;
        }
    }

    private void anAccountWorks(NetworkAccess network) throws Exception {
        String username = generateUsername(random), password = generatePassword();
        UserContext user = signUp(username, password, network, true);
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f,
                network.dhtClient.getSigningKey(user.signer.publicKeyHash, user.signer.publicKeyHash).join().get().type());

        byte[] data = new byte[3000];
        random.nextBytes(data);
        user.getUserRoot().join().uploadOrReplaceFile("a.bin", AsyncReader.build(data), data.length, user.network,
                crypto, () -> false, x -> {}).join();
        Path file = PathUtil.get(username, "a.bin");

        // the time-limited reads
        Assert.assertTrue(user.getQuota().join() > 0);
        Assert.assertTrue(user.getSpaceUsage(false).join() > 0);
        user.getFollowRequests().join();
        user.getNewMessages().join();
        user.getSecondAuthMethods().join();
        user.getWriteShareQuotas().join();

        // a second factor, signed by the identity
        Assert.assertNotNull(user.network.account.addTotpFactor(username, user.signer).join());

        // logging in again, which reads the identity back
        UserContext again = UserContext.signIn(username, password, UserTests::noMfa, network.clear(), crypto).join();
        Assert.assertEquals(user.signer.publicKeyHash, again.signer.publicKeyHash);
        Assert.assertArrayEquals(data, read(again, file));

        // sharing with a friend, who has an Ed25519 identity
        String friendPassword = generatePassword();
        UserContext friend = signUp(generateUsername(random), friendPassword, network, false);
        friendBetweenGroups(List.of(again), List.of(friend));
        again.shareReadAccessWith(file, Set.of(friend.username)).join();
        UserContext friendAgain = UserContext.signIn(friend.username, friendPassword, UserTests::noMfa, network.clear(), crypto).join();
        Assert.assertArrayEquals(data, read(friendAgain, file));

        // a secret link
        String link = again.createSecretLink("/" + file, false, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(again.signer.publicKeyHash);
        UserContext viewer = UserContext.fromSecretLinkV2(link, () -> Futures.of(""), network.clear(), crypto).join();
        Assert.assertArrayEquals(data, read(viewer, file));

        // a new password
        String newPassword = generatePassword();
        again.changePassword(password, newPassword, UserTests::noMfa).join();
        UserContext afterChange = UserContext.signIn(username, newPassword, UserTests::noMfa, network.clear(), crypto).join();
        Assert.assertEquals(user.signer.publicKeyHash, afterChange.signer.publicKeyHash);
        Assert.assertArrayEquals(data, read(afterChange, file));
        Assert.assertTrue(afterChange.getQuota().join() > 0);
    }

    private static byte[] read(UserContext context, Path path) {
        FileWrapper f = context.getByPath(path).join().get();
        AsyncReader in = f.getInputStream(context.network, crypto, x -> {}).join();
        return Serialize.readFully(in, f.getFileProperties().size).join();
    }
}
