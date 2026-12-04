package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.net.*;
import java.util.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** Signatures too big for a url, e.g. an SLH-DSA identity's, go in the request body. Forced here for an Ed25519
 *  identity, by sending every auth in the body.
 */
public class AuthInBodyTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("useIPFS", "false");
    private static NetworkAccess http;
    private static final Random random = new Random(47);
    private static int maxUrlAuthBefore;

    @BeforeClass
    public static void init() throws Exception {
        maxUrlAuthBefore = AuthTransport.MAX_URL_AUTH_BYTES;
        Main.PKI_INIT.main(args);
        http = Builder.buildJavaNetworkAccess(new URI("http://localhost:" + args.getArg("port")).toURL(),
                false, Optional.empty(), Optional.empty()).join();
    }

    @After
    public void reset() {
        AuthTransport.MAX_URL_AUTH_BYTES = maxUrlAuthBefore;
    }

    @Test
    public void everyIdentitySignedCallTakesItsAuthInTheBody() {
        AuthTransport.MAX_URL_AUTH_BYTES = 0;
        String username = generateUsername(random), password = generatePassword(), newPassword = generatePassword();
        // setLogin, with a body of its own
        UserContext user = ensureSignedUp(username, password, http.clear(), crypto);

        Assert.assertTrue(user.getQuota().join() > 0);
        Assert.assertTrue(user.getSpaceUsage(false).join() > 0);
        user.getFollowRequests().join();
        user.getNewMessages().join();
        user.getWriteShareQuotas().join();
        Assert.assertFalse(user.isAdmin().join());
        user.getSecondAuthMethods().join();

        // signed by the identity, as the auth key fallback and the writes are
        Assert.assertTrue(http.spaceUsage.getQuota(user.signer.publicKeyHash,
                TimeLimitedClient.signNow(user.signer.secret).join()).join() > 0);
        Assert.assertFalse(http.batCave.getUserBats(username, user.signer).join().isEmpty());
        Bat bat = Bat.random(crypto.random);
        Assert.assertTrue(http.batCave.addBat(username, BatId.sha256(bat, crypto.hasher).join(), bat, user.signer).join());
        http.account.getSecondAuthMethods(username, user.signer).join();
        Assert.assertNotNull(http.account.addTotpFactor(username, user.signer).join());
        user.requestSpace(user.getQuota().join() * 2, false).join();

        // setLogin again, and the identity's revocation of every auth key
        UserContext changed = user.changePassword(password, newPassword, UserTests::noMfa).join();
        UserContext again = UserContext.signIn(username, newPassword, UserTests::noMfa, http.clear(), crypto).join();
        Assert.assertTrue(again.getQuota().join() > 0);

        // and in the url, as before
        AuthTransport.MAX_URL_AUTH_BYTES = maxUrlAuthBefore;
        Assert.assertTrue(http.spaceUsage.getQuota(changed.signer.publicKeyHash,
                TimeLimitedClient.signNow(changed.signer.secret).join()).join() > 0);
    }
}
