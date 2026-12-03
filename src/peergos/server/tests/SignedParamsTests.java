package peergos.server.tests;

import com.eatthepath.otp.*;
import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.login.mfa.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import javax.crypto.spec.*;
import java.time.*;
import java.util.*;
import java.util.function.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** A signed request binds the parameters that say what it does, e.g. which second factor to delete */
public class SignedParamsTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("useIPFS", "false");
    private static UserService service;
    private static NetworkAccess network;
    private static final Random random = new Random(61);
    private static boolean before;

    @BeforeClass
    public static void init() {
        before = SigningKeyPair.SLHDSA_IDENTITIES;
        service = Main.PKI_INIT.main(args).localApi;
        network = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    @AfterClass
    public static void reset() {
        SigningKeyPair.SLHDSA_IDENTITIES = before;
    }

    private static UserContext signUp(boolean slh) {
        SigningKeyPair.SLHDSA_IDENTITIES = slh;
        try {
            return ensureSignedUp(generateUsername(random), generatePassword(), network.clear(), crypto);
        } finally {
            SigningKeyPair.SLHDSA_IDENTITIES = before;
        }
    }

    private static void assertRefused(Supplier<?> call) {
        try {
            call.get();
            Assert.fail("Accepted");
        } catch (Exception expected) {}
    }

    private static byte[] sign(UserContext user, String path, SortedMap<String, String> params) {
        return TimeLimitedClient.SignedRequest.now(path, params).sign(user.signer.secret).join();
    }

    private static List<byte[]> factors(UserContext user) {
        return user.network.account.getSecondAuthMethods(user.username, user.signer).join().stream()
                .map(m -> m.credentialId)
                .toList();
    }

    /** Enabling is signed with its code, so this checks binding too */
    private static byte[] addTotp(UserContext user) throws Exception {
        TotpKey key = network.account.addTotpFactor(user.username, user.signer).join();
        String code = new TimeBasedOneTimePasswordGenerator(Duration.ofSeconds(30L), 6, TotpKey.ALGORITHM)
                .generateOneTimePasswordString(new SecretKeySpec(key.key, TotpKey.ALGORITHM), Instant.now());
        Assert.assertTrue(network.account.enableTotpFactor(user.username, key.credentialId, code, user.signer).join());
        return key.credentialId;
    }

    @Test
    public void aDeletionIsBoundToItsFactor() throws Exception {
        for (boolean slh : List.of(false, true)) {
            UserContext user = signUp(slh);
            byte[] factor = addTotp(user);
            String path = Constants.LOGIN_URL + "deleteMfa";

            byte[] forOther = sign(user, path, Account.deleteMfaParams(crypto.random.randomBytes(factor.length)));
            assertRefused(() -> network.account.deleteSecondFactor(user.username, factor, forOther).join());
            Assert.assertEquals(1, factors(user).size());
            network.account.deleteSecondFactor(user.username, factor, sign(user, path, Account.deleteMfaParams(factor))).join();
            Assert.assertEquals(0, factors(user).size());
        }
    }

    /** As clients from before signed params send */
    @Test
    public void aRequestWithoutParamsIsOnlyAcceptedFromEd25519() throws Exception {
        String path = Constants.LOGIN_URL + "deleteMfa";
        UserContext ed = signUp(false);
        byte[] edFactor = addTotp(ed);
        network.account.deleteSecondFactor(ed.username, edFactor, sign(ed, path, new TreeMap<>())).join();
        Assert.assertEquals(0, factors(ed).size());

        UserContext slh = signUp(true);
        byte[] slhFactor = addTotp(slh);
        assertRefused(() -> network.account.deleteSecondFactor(slh.username, slhFactor, sign(slh, path, new TreeMap<>())).join());
        Assert.assertEquals(1, factors(slh).size());
    }

    @Test
    public void aBatMustMatchItsId() {
        UserContext user = signUp(false);
        Bat bat = Bat.random(crypto.random), other = Bat.random(crypto.random);
        BatId id = BatId.sha256(bat, crypto.hasher).join(), otherId = BatId.sha256(other, crypto.hasher).join();
        assertRefused(() -> network.batCave.addBat(user.username, id, other, user.signer).join());
        byte[] forId = sign(user, Constants.BATS_URL + "addBat", BatCave.addBatParams(id));
        assertRefused(() -> network.batCave.addBat(user.username, otherId, other, forId).join());
        Assert.assertTrue(network.batCave.addBat(user.username, id, bat, forId).join());
    }
}
