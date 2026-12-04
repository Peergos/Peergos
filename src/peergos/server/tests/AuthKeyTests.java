package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.social.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** An identity registers an auth key with its home server once, and time-limited reads are then authed with it */
public class AuthKeyTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("useIPFS", "false");
    private static UserService service;
    private static NetworkAccess network;
    private static Cid server;
    private static final Random random = new Random(43);

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
        network = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
        server = service.storage.id().join();
    }

    private static UserContext signUp() {
        return ensureSignedUp(generateUsername(random), generatePassword(), network.clear(), crypto);
    }

    private static AuthKey register(UserContext user) {
        AuthKey key = AuthKey.random(crypto.random, System.currentTimeMillis() + 3600_000);
        byte[] signed = key.register(user.signer.publicKeyHash, server, user.signer.secret).join();
        Assert.assertTrue(network.account.registerAuthKey(user.username, signed).join());
        return key;
    }

    private static byte[] sign(AuthKey key, UserContext user, String path) {
        return key.sign(user.signer.publicKeyHash, path, crypto.hasher).join();
    }

    private static void assertRefused(String containing, Supplier<?> call) {
        try {
            call.get();
            Assert.fail("Accepted");
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            Assert.assertTrue(msg, containing == null || msg.contains(containing));
        }
    }

    @Test
    public void readsAreAuthorisedByARegisteredKey() {
        UserContext user = signUp();
        PublicKeyHash owner = user.signer.publicKeyHash;
        AuthKey key = register(user);

        Assert.assertTrue(network.spaceUsage.getQuota(owner, sign(key, user, SpaceUsage.QUOTA_PATH)).join() > 0);
        Assert.assertTrue(network.spaceUsage.getUsage(owner, sign(key, user, SpaceUsage.USAGE_PATH), false).join() > 0);
        network.social.getFollowRequests(owner, sign(key, user, SocialNetwork.FOLLOW_REQUESTS_PATH)).join();
        Assert.assertFalse(network.batCave.getUserBats(user.username, sign(key, user, Constants.BATS_URL + "getUserBats")).join().isEmpty());
        network.account.getSecondAuthMethods(user.username, sign(key, user, Constants.LOGIN_URL + "listMfa")).join();
        network.serverMessager.getMessages(user.username, sign(key, user, Constants.SERVER_MESSAGE_URL + "retrieve")).join();

        // an identity's signature is still accepted
        Assert.assertTrue(network.spaceUsage.getQuota(owner, TimeLimitedClient.signNow(user.signer.secret).join()).join() > 0);
    }

    @Test
    public void anAuthIsOnlyValidForItsPathAndOwner() {
        UserContext user = signUp(), other = signUp();
        AuthKey key = register(user);
        assertRefused("Invalid auth key signature",
                () -> network.spaceUsage.getUsage(user.signer.publicKeyHash, sign(key, user, SpaceUsage.QUOTA_PATH), false).join());
        // signed for the other owner, whose keys don't include it
        byte[] forOther = key.sign(other.signer.publicKeyHash, SpaceUsage.QUOTA_PATH, crypto.hasher).join();
        assertRefused(AuthKey.UNKNOWN, () -> network.spaceUsage.getQuota(other.signer.publicKeyHash, forOther).join());
        // an unregistered key
        AuthKey unregistered = AuthKey.random(crypto.random, System.currentTimeMillis() + 3600_000);
        assertRefused(AuthKey.UNKNOWN,
                () -> network.spaceUsage.getQuota(user.signer.publicKeyHash, sign(unregistered, user, SpaceUsage.QUOTA_PATH)).join());
    }

    @Test
    public void aKeyCantAuthoriseWrites() {
        UserContext user = signUp();
        AuthKey key = register(user);
        Bat bat = Bat.random(crypto.random);
        BatId id = BatId.sha256(bat, crypto.hasher).join();
        assertRefused(null, () -> network.batCave.addBat(user.username, id, bat, sign(key, user, Constants.BATS_URL + "addBat")).join());
        assertRefused(null, () -> network.account.deleteSecondFactor(user.username, new byte[16], sign(key, user, Constants.LOGIN_URL + "deleteMfa")).join());
    }

    @Test
    public void registrationsAreChecked() {
        UserContext user = signUp(), other = signUp();
        PublicKeyHash owner = user.signer.publicKeyHash;
        long now = System.currentTimeMillis();

        Function<AuthKey.Registration, byte[]> signed = reg -> user.signer.secret.signMessage(reg.serialize(), SigningDomain.AUTH_KEY).join();
        byte[] id = crypto.random.randomBytes(AuthKey.ID_BYTES), secret = crypto.random.randomBytes(AuthKey.SECRET_BYTES);
        Cid elsewhere = new Cid(1, Cid.Codec.LibP2pKey, Multihash.Type.id, crypto.random.randomBytes(36));

        assertRefused("another server", () -> network.account.registerAuthKey(user.username,
                signed.apply(new AuthKey.Registration(owner, id, secret, elsewhere, now, now + 3600_000))).join());
        assertRefused("Stale", () -> network.account.registerAuthKey(user.username,
                signed.apply(new AuthKey.Registration(owner, id, secret, server, now - 600_000, now + 3600_000))).join());
        assertRefused("expiry", () -> network.account.registerAuthKey(user.username,
                signed.apply(new AuthKey.Registration(owner, id, secret, server, now, now + AuthKey.MAX_LIFETIME_MILLIS + 3600_000))).join());
        assertRefused("another identity", () -> network.account.registerAuthKey(user.username,
                signed.apply(new AuthKey.Registration(other.signer.publicKeyHash, id, secret, server, now, now + 3600_000))).join());
        // someone else's signature
        assertRefused(null, () -> network.account.registerAuthKey(user.username,
                other.signer.secret.signMessage(new AuthKey.Registration(owner, id, secret, server, now, now + 3600_000).serialize(),
                        SigningDomain.AUTH_KEY).join()).join());

        AuthKey unaccepted = new AuthKey(id, secret, now + 3600_000);
        assertRefused(AuthKey.UNKNOWN, () -> network.spaceUsage.getQuota(owner, sign(unaccepted, user, SpaceUsage.QUOTA_PATH)).join());
    }

    @Test
    public void keysExpireAndCanBeRevoked() throws Exception {
        UserContext user = signUp();
        PublicKeyHash owner = user.signer.publicKeyHash;

        AuthKey shortLived = AuthKey.random(crypto.random, System.currentTimeMillis() + 1_500);
        Assert.assertTrue(network.account.registerAuthKey(user.username,
                shortLived.register(owner, server, user.signer.secret).join()).join());
        network.spaceUsage.getQuota(owner, sign(shortLived, user, SpaceUsage.QUOTA_PATH)).join();
        Thread.sleep(2_000);
        assertRefused(AuthKey.UNKNOWN, () -> network.spaceUsage.getQuota(owner, sign(shortLived, user, SpaceUsage.QUOTA_PATH)).join());

        AuthKey a = register(user), b = register(user);
        // a revocation is bound to the key it revokes
        assertRefused(null, () -> network.account.revokeAuthKey(user.username, b.id, sign(a, user, Account.REVOKE_AUTH_KEY_PATH)).join());
        assertRefused(null, () -> network.account.revokeAuthKey(user.username, b.id,
                a.sign(owner, Account.REVOKE_AUTH_KEY_PATH, Account.revokeAuthKeyParams(a.id), crypto.hasher).join()).join());
        network.spaceUsage.getQuota(owner, sign(b, user, SpaceUsage.QUOTA_PATH)).join();
        Assert.assertTrue(network.account.revokeAuthKey(user.username, a.id,
                a.sign(owner, Account.REVOKE_AUTH_KEY_PATH, Account.revokeAuthKeyParams(a.id), crypto.hasher).join()).join());
        assertRefused(AuthKey.UNKNOWN, () -> network.spaceUsage.getQuota(owner, sign(a, user, SpaceUsage.QUOTA_PATH)).join());
        network.spaceUsage.getQuota(owner, sign(b, user, SpaceUsage.QUOTA_PATH)).join();

        // revoking them all takes the identity
        assertRefused(null, () -> network.account.revokeAuthKeys(user.username, sign(b, user, Account.REVOKE_AUTH_KEYS_PATH)).join());
        byte[] fromIdentity = new TimeLimitedClient.SignedRequest(Account.REVOKE_AUTH_KEYS_PATH, System.currentTimeMillis())
                .sign(user.signer.secret).join();
        Assert.assertTrue(network.account.revokeAuthKeys(user.username, fromIdentity).join());
        assertRefused(AuthKey.UNKNOWN, () -> network.spaceUsage.getQuota(owner, sign(b, user, SpaceUsage.QUOTA_PATH)).join());
    }

    @Test
    public void aContextRegistersAKeyAndUsesIt() throws Exception {
        UserContext user = signUp();
        Assert.assertTrue(user.getQuota().join() > 0);
        Assert.assertTrue(user.getSpaceUsage(false).join() > 0);
        user.getFollowRequests().join();
        user.getNewMessages().join();
        user.getSecondAuthMethods().join();
        user.getWriteShareQuotas().join();

        AuthKey key = currentKey(user);
        // the server holds it
        network.spaceUsage.getQuota(user.signer.publicKeyHash, sign(key, user, SpaceUsage.QUOTA_PATH)).join();
        Assert.assertTrue(identityOnlyPaths(user).isEmpty());

        // a revoked key is replaced on its next use
        byte[] fromIdentity = new TimeLimitedClient.SignedRequest(Account.REVOKE_AUTH_KEYS_PATH, System.currentTimeMillis())
                .sign(user.signer.secret).join();
        network.account.revokeAuthKeys(user.username, fromIdentity).join();
        Assert.assertTrue(user.getSpaceUsage(false).join() > 0);
        Assert.assertTrue(user.getSpaceUsage(false).join() > 0);
        AuthKey replacement = currentKey(user);
        Assert.assertFalse(Arrays.equals(key.id, replacement.id));

        user.logout();
        Thread.sleep(500);
        assertRefused(AuthKey.UNKNOWN,
                () -> network.spaceUsage.getQuota(user.signer.publicKeyHash, sign(replacement, user, SpaceUsage.QUOTA_PATH)).join());
    }

    @Test
    public void aPasswordChangeRevokesOurKeyToo() throws Exception {
        String password = generatePassword();
        UserContext user = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        UserContext changed = user.changePassword(password, generatePassword(), UserTests::noMfa).join();

        // each path would otherwise be refused once, as never having taken the revoked key
        Assert.assertTrue(changed.getSpaceUsage(false).join() > 0);
        Assert.assertTrue(changed.getQuota().join() > 0);
        AuthKey key = currentKey(changed);
        network.spaceUsage.getQuota(changed.signer.publicKeyHash, sign(key, changed, SpaceUsage.QUOTA_PATH)).join();
        Assert.assertTrue(identityOnlyPaths(changed).isEmpty());
    }

    private static Object authoriser(UserContext user) throws Exception {
        java.lang.reflect.Field f = UserContext.class.getDeclaredField("authoriser");
        f.setAccessible(true);
        return f.get(user);
    }

    @SuppressWarnings("unchecked")
    private static AuthKey currentKey(UserContext user) throws Exception {
        Object authoriser = authoriser(user);
        java.lang.reflect.Field f = RequestAuthoriser.class.getDeclaredField("key");
        f.setAccessible(true);
        return ((java.util.concurrent.CompletableFuture<Optional<AuthKey>>) f.get(authoriser)).join().get();
    }

    @SuppressWarnings("unchecked")
    private static Set<String> identityOnlyPaths(UserContext user) throws Exception {
        Object authoriser = authoriser(user);
        java.lang.reflect.Field f = RequestAuthoriser.class.getDeclaredField("refusedUntil");
        f.setAccessible(true);
        return ((Map<String, Long>) f.get(authoriser)).keySet();
    }

    /** A stand in for a server's answer to one path, counting how each request was authed */
    private static class Path {
        final String path;
        final List<String> calls = new ArrayList<>();
        final Function<Boolean, CompletableFuture<Boolean>> answer;

        Path(String path, Function<Boolean, CompletableFuture<Boolean>> answer) {
            this.path = path;
            this.answer = answer;
        }

        CompletableFuture<Boolean> call(RequestAuthoriser authoriser) {
            return authoriser.withSignedTime(path, auth -> {
                boolean keyed = AuthKey.RequestAuth.parse(auth).isPresent();
                calls.add(keyed ? "key" : "identity");
                return answer.apply(keyed);
            });
        }
    }

    private static RequestAuthoriser authoriserFor(UserContext user) {
        return new RequestAuthoriser(user.username, user.signer, network.clear(), crypto);
    }

    @Test
    public void aRefusedPreparedKeyIsReplaced() throws Exception {
        UserContext user = signUp();
        RequestAuthoriser authoriser = authoriserFor(user);
        // registered for another server, as one prepared at a signup that its server then didn't take
        Cid elsewhere = new Cid(1, Cid.Codec.LibP2pKey, Multihash.Type.sha2_256, new byte[32]);
        RequestAuthoriser.Prepared prepared = RequestAuthoriser.prepare(user.signer, Futures.of(elsewhere), crypto);
        authoriser.usePrepared(prepared);
        Path quota = new Path(SpaceUsage.QUOTA_PATH, keyed -> Futures.of(true));
        Assert.assertTrue(quota.call(authoriser).join());
        Assert.assertEquals(List.of("key"), quota.calls);

        java.lang.reflect.Field f = RequestAuthoriser.class.getDeclaredField("key");
        f.setAccessible(true);
        AuthKey used = ((CompletableFuture<Optional<AuthKey>>) f.get(authoriser)).join().get();
        Assert.assertFalse(Arrays.equals(prepared.key.id, used.id));
        network.spaceUsage.getQuota(user.signer.publicKeyHash, sign(used, user, SpaceUsage.QUOTA_PATH)).join();
        assertRefused(AuthKey.UNKNOWN,
                () -> network.spaceUsage.getQuota(user.signer.publicKeyHash, sign(prepared.key, user, SpaceUsage.QUOTA_PATH)).join());
    }

    @Test
    public void aPreparedKeyIsRegisteredWithoutAnotherSignature() throws Exception {
        UserContext user = signUp();
        RequestAuthoriser authoriser = authoriserFor(user);
        RequestAuthoriser.Prepared prepared = RequestAuthoriser.prepare(user.signer, Futures.of(server), crypto);
        authoriser.usePrepared(prepared);
        Path quota = new Path(SpaceUsage.QUOTA_PATH, keyed -> Futures.of(true));
        Assert.assertTrue(quota.call(authoriser).join());

        java.lang.reflect.Field f = RequestAuthoriser.class.getDeclaredField("key");
        f.setAccessible(true);
        AuthKey used = ((CompletableFuture<Optional<AuthKey>>) f.get(authoriser)).join().get();
        Assert.assertArrayEquals(prepared.key.id, used.id);
        network.spaceUsage.getQuota(user.signer.publicKeyHash, sign(prepared.key, user, SpaceUsage.QUOTA_PATH)).join();
    }

    @Test
    public void aDroppedConnectionDoesntStopKeysForAPath() {
        RequestAuthoriser authoriser = authoriserFor(signUp());
        boolean[] down = {true};
        Path p = new Path("flaky", keyed -> down[0] ?
                Futures.errored(new java.net.ConnectException("Connection refused")) :
                Futures.of(true));
        assertRefused("Connection refused", () -> p.call(authoriser).join());
        down[0] = false;
        for (int i = 0; i < 4; i++)
            Assert.assertTrue(p.call(authoriser).join());
        // no identity signature for any of it, which for an SLH-DSA identity is slow
        Assert.assertEquals(List.of("key", "key", "key", "key", "key"), p.calls);
    }

    @Test
    public void aServerThatDoesntKnowOurKeysDoesntCostTheHomeOne() {
        RequestAuthoriser authoriser = authoriserFor(signUp());
        Path home = new Path("home", keyed -> Futures.of(true));
        Path other = new Path("other", keyed -> keyed ?
                Futures.errored(new IllegalStateException(AuthKey.UNKNOWN)) :
                Futures.of(true));
        Assert.assertTrue(home.call(authoriser).join());
        for (int i = 0; i < 3; i++)
            Assert.assertTrue(other.call(authoriser).join());
        Assert.assertTrue(home.call(authoriser).join());
        // tried once with the key, which our home still holds and is still used
        Assert.assertEquals(List.of("key", "identity", "identity", "identity"), other.calls);
        Assert.assertEquals(List.of("key", "key"), home.calls);
    }

    @Test
    public void onlyARefusalTheIdentityGetsPastMarksAPath() {
        RequestAuthoriser authoriser = authoriserFor(signUp());
        Path payments = new Path("payments", keyed -> keyed ?
                Futures.errored(new IllegalStateException("Quota and payment properties need an identity signature here")) :
                Futures.of(true));
        Assert.assertTrue(payments.call(authoriser).join());
        Assert.assertTrue(payments.call(authoriser).join());
        Assert.assertEquals(List.of("key", "identity", "identity"), payments.calls);

        // a failure the identity doesn't get past either was no refusal of the key
        boolean[] broken = {true};
        Path failing = new Path("failing", keyed -> broken[0] ?
                Futures.errored(new IllegalStateException("Something else")) :
                Futures.of(true));
        assertRefused("Something else", () -> failing.call(authoriser).join());
        broken[0] = false;
        Assert.assertTrue(failing.call(authoriser).join());
        Assert.assertEquals(List.of("key", "identity", "key"), failing.calls);
    }
}
