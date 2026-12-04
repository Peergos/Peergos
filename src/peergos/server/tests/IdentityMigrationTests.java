package peergos.server.tests;

import com.eatthepath.otp.*;
import com.webauthn4j.data.client.*;
import org.junit.*;
import peergos.server.*;
import peergos.server.login.*;
import peergos.server.routing.*;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.server.storage.admin.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.login.*;
import peergos.shared.login.mfa.*;
import peergos.shared.routing.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import javax.crypto.spec.*;
import java.sql.*;
import java.time.*;
import java.util.*;

/** An account still on an Ed25519 identity when the PKI ends migrates to SLH-DSA in the routing log, admitted only
 *  by its own server after its login and second factor check there.
 */
public class IdentityMigrationTests {
    private static final Crypto crypto = Main.initCrypto();
    private static final CuckooCycle WORK = new CuckooCycle(16, 0);
    private static final ContentAddressedStorage KEYS = new RAMStorage(crypto.hasher);
    private static final Cid PKI_ROOT = Cid.buildCidV1(Cid.Codec.DagCbor, Multihash.Type.sha2_256, new byte[32]);
    private static final String USERNAME = "alice";

    private static SigningKeyPair ed25519() {
        return SigningKeyPair.random(crypto.random, crypto.signer);
    }

    private static SigningKeyPair slhdsa() {
        return SigningKeyPair.randomSlhdsa(crypto.random, crypto.slhdsa);
    }

    /** A server whose routing log imported a PKI naming it as alice's, and which hosts her login. */
    private static class Home {
        final ServerRouting routing;
        final JdbcAccount account;
        final HostedIdentityRouting hosted;
        final SigningKeyPair login = ed25519();
        final Subject alice;

        Home(SigningKeyPair aliceKey, Optional<Multihash> provider) throws Exception {
            JdbcRoutingStore store = new JdbcRoutingStore(Builder.buildEphemeralSqlite(), new SqliteCommands());
            routing = ServerRouting.start(store, ed25519(), Optional.empty(), crypto, WORK, WORK, 1, r -> {}, s -> {});
            Multihash home = provider.orElse(routing.peerId);
            SigningPrivateKeyAndPublicHash owner = new SigningPrivateKeyAndPublicHash(
                    ContentAddressedStorage.hashKey(aliceKey.publicSigningKey), aliceKey.secretSigningKey);
            List<UserPublicKeyLink> chain = UserPublicKeyLink.createInitial(owner, USERNAME, LocalDate.now().plusYears(1),
                    List.of(new Cid(1, Cid.Codec.LibP2pKey, home.type, home.getHash()))).join();
            byte[] state = new LegacyState(PKI_ROOT, List.of()).serialize();
            LegacyImport.run(state, LegacyImport.hash(state, crypto), Map.of(USERNAME, chain), KEYS, routing.replica, crypto);
            alice = Subject.identity(owner.publicKeyHash);

            Connection conn = new Sqlite.UncloseableConnection(Sqlite.build(":memory:"));
            account = new JdbcAccount(() -> conn, new SqliteCommands(), new Origin("https://localhost"), "localhost");
            UserStaticData entry = new UserStaticData(Collections.emptyList(), SymmetricKey.random(), Optional.of(aliceKey), Optional.empty());
            account.setLoginData(new LoginData(USERNAME, entry, login.publicSigningKey, Optional.empty())).join();
            QuotaAdmin hostsAlice = (QuotaAdmin) java.lang.reflect.Proxy.newProxyInstance(QuotaAdmin.class.getClassLoader(),
                    new Class[]{QuotaAdmin.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getQuota") && args.length == 1 && USERNAME.equals(args[0]))
                            return 1L << 30;
                        throw new UnsupportedOperationException(method.getName());
                    });
            hosted = new HostedIdentityRouting(null, hostsAlice, account, null, List.of(), m -> null);
            hosted.start(routing, RoutingLookup.full(routing.replica), p -> null, Optional.empty());
        }

        IdentityRouting.Migration migration(IdentityInception inception, SigningKeyPair loginKey) {
            byte[] auth = TimeLimitedClient.signNow(loginKey.secretSigningKey).join();
            BoxingKeyPair recovery = BoxingKeyPair.randomHybrid(crypto).join();
            RecoveryCopy copy = RecoveryCopy.build(new UserStaticData.EntryPoints(1, List.of(), Optional.empty(), Optional.empty()),
                    recovery.publicBoxingKey, crypto).join();
            return new IdentityRouting.Migration(inception, RecoveryCopy.WrappedKey.wrap(recovery, SymmetricKey.random()), copy,
                    USERNAME, loginKey.publicSigningKey, auth, Optional.empty());
        }

        Optional<IdentityInception> held() {
            return routing.replica.identity(alice).flatMap(IdentityLog::inception).map(v -> v.record);
        }
    }

    private static IdentityInception migration(SigningKeyPair to, SigningKeyPair from, Multihash admitter) {
        return IdentityInception.migration(to, from, List.of(admitter), slhdsa().publicSigningKey, crypto.hasher).join();
    }

    private static boolean failed(Runnable r) {
        try {
            r.run();
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    @Test
    public void aLegacyIdentityMigratesOnlyWithItsLogin() throws Exception {
        SigningKeyPair aliceKey = ed25519(), next = slhdsa();
        Home home = new Home(aliceKey, Optional.empty());
        try {
            Assert.assertTrue("an account still on Ed25519 is imported", home.routing.replica.identity(home.alice).get().isLegacy());
            IdentityInception inception = migration(next, aliceKey, home.routing.peerId);

            Assert.assertTrue("not without the password's login key", failed(() ->
                    home.hosted.migrate(home.migration(inception, ed25519())).join()));
            Assert.assertTrue(home.held().isEmpty());
            Assert.assertTrue("a commit can't migrate", failed(() -> home.hosted.commit(inception,
                    home.migration(inception, home.login).wrapped, home.migration(inception, home.login).copy).join()));

            Assert.assertEquals(Optional.empty(), home.hosted.migrate(home.migration(inception, home.login)).join());
            Assert.assertEquals(next.publicSigningKey, home.held().get().identity);
            PublicKeyHash nextHash = ContentAddressedStorage.hashKey(next.publicSigningKey);
            Assert.assertEquals("the new key names the legacy identity", home.alice, home.routing.replica.canonical(Subject.identity(nextHash)));
            Assert.assertTrue("admitted with no work, as a legacy identity is", home.routing.replica.isProven(home.alice, false));
            Assert.assertEquals(Optional.of(next.publicSigningKey),
                    IdentityKeys.rotated(nextHash, home.routing.replica.identity(home.alice).get()).or(() -> home.held().map(i -> i.identity)));
            Assert.assertTrue("the recovery key is found by either key",
                    home.hosted.status(nextHash).join().recoveryKey.isPresent()
                            && home.hosted.status((PublicKeyHash) home.alice.id).join().recoveryKey.isPresent());

            Assert.assertEquals("again is nothing new", Optional.empty(), home.hosted.migrate(home.migration(inception, home.login)).join());
            Assert.assertTrue("only once", failed(() -> home.hosted.migrate(home.migration(
                    migration(slhdsa(), aliceKey, home.routing.peerId), home.login)).join()));
        } finally {
            home.routing.stop();
        }
    }

    @Test
    public void aSecondFactorIsAskedForFirst() throws Exception {
        SigningKeyPair aliceKey = ed25519(), next = slhdsa();
        Home home = new Home(aliceKey, Optional.empty());
        try {
            TimeBasedOneTimePasswordGenerator totp = new TimeBasedOneTimePasswordGenerator(Duration.ofSeconds(30L), 6, TotpKey.ALGORITHM);
            TotpKey factor = home.account.addTotpFactor(USERNAME).join();
            home.account.enableTotpFactor(USERNAME, factor.credentialId, code(totp, factor)).join();

            IdentityRouting.Migration m = home.migration(migration(next, aliceKey, home.routing.peerId), home.login);
            Assert.assertTrue("asked for the second factor", home.hosted.migrate(m).join().isPresent());
            Assert.assertTrue("and nothing taken", home.held().isEmpty());

            IdentityRouting.Migration answered = m.withAuth(TimeLimitedClient.signNow(home.login.secretSigningKey).join(),
                    new MultiFactorAuthResponse(factor.credentialId, Either.a(code(totp, factor))));
            Assert.assertEquals(Optional.empty(), home.hosted.migrate(answered).join());
            Assert.assertEquals(next.publicSigningKey, home.held().get().identity);
        } finally {
            home.routing.stop();
        }
    }

    private static String code(TimeBasedOneTimePasswordGenerator totp, TotpKey key) throws Exception {
        return totp.generateOneTimePasswordString(new SecretKeySpec(key.key, TotpKey.ALGORITHM), Instant.now());
    }

    @Test
    public void onlyItsOwnServersAdmissionMigratesAnIdentity() throws Exception {
        SigningKeyPair aliceKey = ed25519();
        Home elsewhere = new Home(aliceKey, Optional.of(ServerKeys.peerId(ed25519().publicSigningKey)));
        try {
            Assert.assertTrue("another server won't migrate someone it isn't home to", failed(() ->
                    elsewhere.hosted.migrate(elsewhere.migration(migration(slhdsa(), aliceKey, elsewhere.routing.peerId), elsewhere.login)).join()));
            Assert.assertEquals("nor does its admission take", Outcome.Rejected,
                    elsewhere.routing.admissions.submit(migration(slhdsa(), aliceKey, elsewhere.routing.peerId)));
            Assert.assertTrue(elsewhere.held().isEmpty());
        } finally {
            elsewhere.routing.stop();
        }

        Home home = new Home(aliceKey, Optional.empty());
        try {
            IdentityInception unadmitted = migration(slhdsa(), aliceKey, home.routing.peerId);
            Assert.assertEquals("not without an admission", Outcome.Rejected, home.routing.replica.add(home.alice, unadmitted));
            SigningKeyPair stranger = ed25519();
            Assert.assertEquals("not from another legacy key", Outcome.Rejected,
                    home.routing.admissions.submit(migration(slhdsa(), stranger, home.routing.peerId)));
            Assert.assertTrue(home.held().isEmpty());
            Assert.assertEquals(Outcome.Added, home.routing.admissions.submit(migration(slhdsa(), aliceKey, home.routing.peerId)));
            Assert.assertTrue(home.held().isPresent());
        } finally {
            home.routing.stop();
        }
    }
}
