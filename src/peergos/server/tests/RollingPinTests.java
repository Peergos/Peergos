package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.routing.*;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.server.storage.admin.*;
import peergos.shared.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.routing.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** An account still on Ed25519 at one pin rotates to SLH-DSA in the PKI, and commits once a later pin has it. */
public class RollingPinTests {
    private static final Crypto crypto = Main.initCrypto();
    private static final CuckooCycle WORK = new CuckooCycle(16, 0);
    private static final ContentAddressedStorage KEYS = new RAMStorage(crypto.hasher);
    private static final String USERNAME = "alice";

    private static SigningKeyPair ed25519() {
        return SigningKeyPair.random(crypto.random, crypto.signer);
    }

    private static SigningKeyPair slhdsa() {
        return SigningKeyPair.randomSlhdsa(crypto.random, crypto.slhdsa);
    }

    private static SigningPrivateKeyAndPublicHash signer(SigningKeyPair pair) {
        return new SigningPrivateKeyAndPublicHash(ContentAddressedStorage.hashKey(pair.publicSigningKey), pair.secretSigningKey);
    }

    private static List<UserPublicKeyLink> chain(Multihash home, SigningKeyPair first, Optional<SigningKeyPair> rotatedTo) {
        List<Multihash> providers = List.of(new Cid(1, Cid.Codec.LibP2pKey, home.type, home.getHash()));
        List<UserPublicKeyLink> res = new ArrayList<>(UserPublicKeyLink.createInitial(signer(first), USERNAME,
                LocalDate.now().plusYears(1), rotatedTo.isPresent() ? List.of() : providers).join());
        if (rotatedTo.isPresent()) {
            List<UserPublicKeyLink> step = UserPublicKeyLink.createChain(signer(first), signer(rotatedTo.get()), USERNAME,
                    LocalDate.now().plusYears(1), providers).join();
            res.set(0, step.get(0));
            res.add(step.get(1));
        }
        return res;
    }

    private static void pin(RoutingReplica replica, int n, List<UserPublicKeyLink> chain) {
        byte[] seed = new byte[32];
        seed[0] = (byte) n;
        byte[] state = new LegacyState(Cid.buildCidV1(Cid.Codec.DagCbor, Multihash.Type.sha2_256, seed), List.of()).serialize();
        LegacyImport.run(state, LegacyImport.hash(state, crypto), Map.of(USERNAME, chain), KEYS, replica, crypto);
    }

    /** The PKI as the home server sees it: alice's chain, ending in her current key. */
    private static CoreNode pki(List<UserPublicKeyLink> chain) {
        PublicKeyHash current = chain.get(chain.size() - 1).owner;
        return (CoreNode) java.lang.reflect.Proxy.newProxyInstance(CoreNode.class.getClassLoader(), new Class[]{CoreNode.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getChain" -> CompletableFuture.completedFuture(chain);
                    case "getUsername" -> CompletableFuture.completedFuture(USERNAME);
                    case "getPublicKeyHash" -> CompletableFuture.completedFuture(Optional.of(current));
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static QuotaAdmin hostsAlice() {
        return (QuotaAdmin) java.lang.reflect.Proxy.newProxyInstance(QuotaAdmin.class.getClassLoader(), new Class[]{QuotaAdmin.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getQuota"))
                        return 1L << 30;
                    throw new UnsupportedOperationException(method.getName());
                });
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
    public void aRotationInThePkiCommitsOnceALaterPinHasIt() throws Exception {
        JdbcRoutingStore store = new JdbcRoutingStore(Builder.buildEphemeralSqlite(), new SqliteCommands());
        ServerRouting routing = ServerRouting.start(store, ed25519(), Optional.empty(), crypto, WORK, WORK, 1, r -> {}, s -> {});
        try {
            SigningKeyPair ed = ed25519(), slh = slhdsa();
            pin(routing.replica, 1, chain(routing.peerId, ed, Optional.empty()));
            List<UserPublicKeyLink> rotated = chain(routing.peerId, ed, Optional.of(slh));
            HostedIdentityRouting hosted = new HostedIdentityRouting(pki(rotated), hostsAlice(), null, null, List.of(), m -> null, Optional.empty());
            hosted.start(routing, RoutingLookup.full(routing.replica), p -> null, Optional.empty());

            BoxingKeyPair recovery = BoxingKeyPair.randomHybrid(crypto).join();
            RecoveryCopy copy = RecoveryCopy.build(new UserStaticData.EntryPoints(1, List.of(), Optional.empty(), Optional.empty()),
                    recovery.publicBoxingKey, crypto).join();
            RecoveryCopy.WrappedKey wrapped = RecoveryCopy.WrappedKey.wrap(recovery, SymmetricKey.random());
            IdentityInception inception = IdentityInception.build(slh, List.of(routing.peerId), slhdsa().publicSigningKey, crypto.hasher).join();
            PublicKeyHash slhHash = ContentAddressedStorage.hashKey(slh.publicSigningKey);

            Assert.assertTrue("not while the pin has the account on Ed25519",
                    failed(() -> hosted.commit(inception, wrapped, copy).join()));
            IdentityRouting.Status waiting = hosted.status(slhHash).join();
            Assert.assertFalse(waiting.committed);
            Assert.assertTrue(waiting.waitingForPin);
            Assert.assertTrue(IdentityRouting.Status.fromCbor(waiting.toCbor()).waitingForPin);

            pin(routing.replica, 2, rotated);
            Assert.assertFalse(hosted.status(slhHash).join().waitingForPin);
            Assert.assertTrue(hosted.commit(inception, wrapped, copy).join());
            Subject alice = routing.replica.canonical(Subject.identity(slhHash));
            Assert.assertEquals(alice, routing.replica.canonical(Subject.identity(ContentAddressedStorage.hashKey(ed.publicSigningKey))));
            long end = System.currentTimeMillis() + 10_000;
            while (! routing.replica.isProven(alice, false) && System.currentTimeMillis() < end)
                Thread.sleep(20);
            Assert.assertTrue("admitted with no work, as a legacy identity is", routing.replica.isProven(alice, false));
            Assert.assertTrue(hosted.status(slhHash).join().recoveryKey.isPresent());
        } finally {
            routing.stop();
        }
    }
}
