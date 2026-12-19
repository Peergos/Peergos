package peergos.server.tests;

import org.junit.*;
import org.junit.runner.*;
import org.junit.runners.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;
import peergos.shared.user.*;

import java.net.*;
import java.util.*;
import java.util.function.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** An admin's answer to a space request is signed over the user's own signature, so over http it can carry two
 *  SLH-DSA signatures.
 */
@RunWith(Parameterized.class)
public class AdminSpaceRequestTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs())
            .with("useIPFS", "false")
            .with("admin-usernames", "peergos,adminslh,admined");
    private static final boolean slhBefore = SigningKeyPair.SLHDSA_IDENTITIES;
    // shared, as every sign up makes the next one's proof of work harder
    private static final Map<String, UserContext> accounts = new HashMap<>();
    private static NetworkAccess http;

    private final boolean adminSlh, userSlh;
    private UserContext admin, user;

    public AdminSpaceRequestTests(boolean adminSlh, boolean userSlh) {
        this.adminSlh = adminSlh;
        this.userSlh = userSlh;
    }

    @Parameterized.Parameters(name = "admin slhdsa {0}, user slhdsa {1}")
    public static Collection<Object[]> parameters() {
        return Arrays.asList(new Object[][] {{true, true}, {true, false}, {false, true}, {false, false}});
    }

    @BeforeClass
    public static void init() throws Exception {
        Main.PKI_INIT.main(args);
        http = Builder.buildJavaNetworkAccess(new URI("http://localhost:" + args.getArg("port")).toURL(),
                false, Optional.empty(), Optional.empty()).join();
    }

    @Before
    public void signUp() {
        admin = signIn(adminSlh ? "adminslh" : "admined", "adminpassword", adminSlh);
        user = signIn(userSlh ? "userslh" : "usered", "password", userSlh);
    }

    @After
    public void reset() {
        SigningKeyPair.SLHDSA_IDENTITIES = slhBefore;
    }

    private static UserContext signIn(String username, String password, boolean slh) {
        SigningKeyPair.SLHDSA_IDENTITIES = slh;
        UserContext res = accounts.computeIfAbsent(username, u -> ensureSignedUp(u, password, http.clear(), crypto));
        Assert.assertEquals(slh, ! res.signer.publicKeyHash.isEd25519());
        return res;
    }

    private Optional<DecodedSpaceRequest> pending() {
        // the server takes each signed time once, at millisecond resolution
        try { Thread.sleep(2); } catch (InterruptedException e) { throw new RuntimeException(e); }
        return admin.getAndDecodePendingSpaceRequests().join().stream()
                .filter(r -> r.getUsername().equals(user.username))
                .findFirst();
    }

    private static void refused(Supplier<?> call) {
        try {
            call.get();
        } catch (RuntimeException e) {
            return;
        }
        Assert.fail("Should have been refused");
    }

    @Test
    public void approve() {
        long quota = user.getQuota().join();
        user.requestSpace(quota * 2, false).join();
        Assert.assertTrue(admin.approveSpaceRequest(pending().get()).join());
        Assert.assertEquals(quota * 2, (long) user.getQuota().join());
        Assert.assertTrue(pending().isEmpty());
    }

    @Test
    public void reject() {
        long quota = user.getQuota().join();
        user.requestSpace(quota * 2, false).join();
        DecodedSpaceRequest first = pending().get();
        Assert.assertTrue(admin.rejectSpaceRequest(first).join());
        Assert.assertEquals(quota, (long) user.getQuota().join());
        Assert.assertTrue(pending().isEmpty());

        // the user can ask again, and rejecting the old request leaves the new one
        user.requestSpace(quota * 3, false).join();
        Assert.assertTrue(admin.rejectSpaceRequest(first).join());
        Assert.assertTrue(pending().isPresent());
    }

    @Test
    public void onlyAnAdminCanReject() {
        user.requestSpace(user.getQuota().join() * 2, false).join();
        DecodedSpaceRequest req = pending().get();
        refused(() -> user.rejectSpaceRequest(req).join());
        Multihash instance = http.dhtClient.id().join();
        byte[] forged = user.signer.secret.signMessage(req.source.toRejection().serialize(), SigningDomain.SPACE_REQUEST_REJECTION).join();
        refused(() -> http.instanceAdmin.rejectSpaceRequest(admin.signer.publicKeyHash, instance, forged).join());
        Assert.assertTrue(pending().isPresent());
    }

    @Test
    public void aRejectionIsNotAnApproval() {
        long quota = user.getQuota().join();
        user.requestSpace(quota * 2, false).join();
        DecodedSpaceRequest req = pending().get();
        Multihash instance = http.dhtClient.id().join();
        byte[] rejection = admin.signer.secret.signMessage(req.source.toRejection().serialize(), SigningDomain.SPACE_REQUEST_REJECTION).join();
        refused(() -> http.instanceAdmin.approveSpaceRequest(admin.signer.publicKeyHash, instance, rejection).join());
        byte[] approval = admin.signer.secret.signMessage(req.source.serialize(), SigningDomain.SPACE_REQUEST_APPROVAL).join();
        refused(() -> http.instanceAdmin.rejectSpaceRequest(admin.signer.publicKeyHash, instance, approval).join());
        Assert.assertEquals(quota, (long) user.getQuota().join());
        Assert.assertTrue(pending().isPresent());
    }
}
