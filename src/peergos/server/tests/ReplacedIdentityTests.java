package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.social.*;
import peergos.shared.storage.*;
import peergos.shared.storage.controller.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.function.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** Once an identity is replaced, as an Ed25519 one by an SLH-DSA one, its key may be anyone's after Ed25519 is broken,
 *  so nothing keyed by an identity takes it any more: admin calls, quota and usage, follow requests or block writes.
 */
public class ReplacedIdentityTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Random random = new Random(89);
    private static final String admin = generateUsername(random);
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("useIPFS", "false")
            .with("admin-usernames", "peergos," + admin);
    private static NetworkAccess network;
    private static UserService service;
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

    private static UserContext signIn(String username, String password, boolean slh) {
        SigningKeyPair.SLHDSA_IDENTITIES = slh;
        return UserContext.signIn(username, password, UserTests::noMfa, network.clear(), crypto).join();
    }

    private static void refused(String what, Supplier<?> call) {
        try {
            call.get();
            Assert.fail(what + " took a replaced identity");
        } catch (RuntimeException e) {
            Throwable root = peergos.shared.util.Exceptions.getRootCause(e);
            String message = String.valueOf(root.getMessage());
            Assert.assertTrue(what + ": " + message, message.contains("current identity") || message.contains("replaced identity"));
        }
    }

    private static byte[] signed(SigningPrivateKeyAndPublicHash identity, String path, SortedMap<String, String> params) {
        return TimeLimitedClient.SignedRequest.now(path, params).sign(identity.secret).join();
    }

    private static Cid write(SigningPrivateKeyAndPublicHash identity) {
        byte[] block = new byte[100];
        random.nextBytes(block);
        return IpfsTransaction.call(identity.publicKeyHash,
                tid -> service.storage.put(identity.publicKeyHash, identity, new peergos.shared.cbor.CborObject.CborByteArray(block).serialize(),
                        crypto.hasher, tid), service.storage).join();
    }

    private static void requests(SigningPrivateKeyAndPublicHash identity) {
        PublicKeyHash id = identity.publicKeyHash;
        Multihash instance = service.storage.id().join();
        service.controller.createSignupTokens(id, instance,
                signed(identity, Constants.ADMIN_URL + HttpInstanceAdmin.TOKENS, InstanceAdmin.signupTokensParams(1)), 1).join();
        service.controller.listSignupTokens(id, signed(identity, Constants.ADMIN_URL + HttpInstanceAdmin.LIST_TOKENS, new TreeMap<>())).join();
        if (! service.controller.isAdmin(id, signed(identity, Constants.ADMIN_URL + HttpInstanceAdmin.IS_ADMIN, new TreeMap<>())).join())
            throw new IllegalStateException("Not an admin");
        service.controller.getPendingSpaceRequests(id, instance, TimeLimitedClient.signNow(identity.secret).join()).join();
        service.usage.getQuota(id, TimeLimitedClient.signNow(identity.secret).join()).join();
        service.usage.getUsage(id, TimeLimitedClient.signNow(identity.secret).join(), false).join();
        service.usage.getPaymentProperties(id, false, TimeLimitedClient.signNow(identity.secret).join()).join();
        service.usage.getWriterQuotas(id, signed(identity, SpaceUsage.writerQuotasPath(), new TreeMap<>())).join();
        service.social.getFollowRequests(id, TimeLimitedClient.signNow(identity.secret).join()).join();
        write(identity);
    }

    @Test
    public void aReplacedIdentityIsRefusedWhatItsKeyOnceDid() {
        String password = generatePassword();
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        UserContext old = ensureSignedUp(admin, password, network.clear(), crypto);
        // everything works for the identity the chain names
        requests(old.signer);

        UserContext rotated = signIn(admin, password, true);
        Assert.assertNotEquals(old.signer.publicKeyHash, rotated.signer.publicKeyHash);
        requests(rotated.signer);

        SigningPrivateKeyAndPublicHash replaced = old.signer;
        PublicKeyHash id = replaced.publicKeyHash;
        Multihash instance = service.storage.id().join();
        refused("createSignupTokens", () -> service.controller.createSignupTokens(id, instance,
                signed(replaced, Constants.ADMIN_URL + HttpInstanceAdmin.TOKENS, InstanceAdmin.signupTokensParams(2)), 2).join());
        refused("listSignupTokens", () -> service.controller.listSignupTokens(id,
                signed(replaced, Constants.ADMIN_URL + HttpInstanceAdmin.LIST_TOKENS, new TreeMap<>())).join());
        refused("isAdmin", () -> service.controller.isAdmin(id,
                signed(replaced, Constants.ADMIN_URL + HttpInstanceAdmin.IS_ADMIN, new TreeMap<>())).join());
        refused("getPendingSpaceRequests", () -> service.controller.getPendingSpaceRequests(id, instance,
                TimeLimitedClient.signNow(replaced.secret).join()).join());
        refused("getQuota", () -> service.usage.getQuota(id, TimeLimitedClient.signNow(replaced.secret).join()).join());
        refused("getUsage", () -> service.usage.getUsage(id, TimeLimitedClient.signNow(replaced.secret).join(), false).join());
        refused("getPaymentProperties", () -> service.usage.getPaymentProperties(id, false, TimeLimitedClient.signNow(replaced.secret).join()).join());
        refused("getWriterQuotas", () -> service.usage.getWriterQuotas(id, signed(replaced, SpaceUsage.writerQuotasPath(), new TreeMap<>())).join());
        refused("getWriterUsage", () -> service.usage.getWriterUsage(id, id, signed(replaced, SpaceUsage.writerUsagePath(id, id), new TreeMap<>())).join());
        refused("getFollowRequests", () -> service.social.getFollowRequests(id, TimeLimitedClient.signNow(replaced.secret).join()).join());
        refused("removeFollowRequest", () -> service.social.removeFollowRequest(id,
                replaced.secret.signMessage(new byte[32], SigningDomain.FOLLOW_REQUEST_REMOVAL).join()).join());
        refused("a block write", () -> write(replaced));
    }
}
