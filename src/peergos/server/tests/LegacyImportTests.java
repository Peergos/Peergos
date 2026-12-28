package peergos.server.tests;

import io.libp2p.core.*;
import io.libp2p.core.crypto.*;
import io.libp2p.crypto.keys.*;
import org.junit.*;
import peergos.server.*;
import peergos.server.routing.*;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.resolution.*;
import peergos.shared.routing.*;
import peergos.shared.storage.*;

import java.time.*;
import java.util.*;

public class LegacyImportTests {
    private static final Crypto crypto = Main.initCrypto();
    private static final CuckooCycle WORK = new CuckooCycle(16, 0);
    private static final ContentAddressedStorage KEYS = new RAMStorage(crypto.hasher);
    private static final Cid PKI_ROOT = Cid.buildCidV1(Cid.Codec.DagCbor, Multihash.Type.sha2_256, filled(0));

    private static byte[] filled(int b) {
        byte[] res = new byte[32];
        Arrays.fill(res, (byte) b);
        return res;
    }

    private static SigningKeyPair key() {
        return SigningKeyPair.random(crypto.random, crypto.signer);
    }

    private static SigningKeyPair identityKey() {
        return SigningKeyPair.randomSlhdsa(crypto.random, crypto.slhdsa);
    }

    private static SigningPrivateKeyAndPublicHash signer(SigningKeyPair pair) {
        return new SigningPrivateKeyAndPublicHash(ContentAddressedStorage.hashKey(pair.publicSigningKey), pair.secretSigningKey);
    }

    private static Multihash peerId() {
        return Multihash.decode(PeerId.fromPubKey(Ed25519Kt.generateEd25519KeyPair().getSecond()).getBytes());
    }

    /** Claims name providers as cids, as signup writes them. */
    private static Cid provider(Multihash peerId) {
        return new Cid(1, Cid.Codec.LibP2pKey, peerId.type, peerId.getHash());
    }

    private static List<UserPublicKeyLink> chain(String username, Multihash provider, SigningKeyPair... keys) {
        List<UserPublicKeyLink> res = new ArrayList<>(UserPublicKeyLink.createInitial(signer(keys[0]), username,
                LocalDate.now().plusYears(1), keys.length == 1 ? List.of(provider(provider)) : List.of()).join());
        for (int i = 1; i < keys.length; i++) {
            List<UserPublicKeyLink> step = UserPublicKeyLink.createChain(signer(keys[i - 1]), signer(keys[i]), username,
                    LocalDate.now().plusYears(1), i == keys.length - 1 ? List.of(provider(provider)) : List.of()).join();
            res.set(res.size() - 1, step.get(0));
            res.add(step.get(1));
        }
        return res;
    }

    private static RoutingReplica replica() {
        JdbcRoutingStore store = new JdbcRoutingStore(Builder.buildEphemeralSqlite(), new SqliteCommands());
        return new RoutingReplica(store, new RecordValidator(crypto.hasher, WORK, WORK), WORK, WORK);
    }

    private static byte[] raw(LegacyState state) {
        return state.serialize();
    }

    @Test
    public void validChainsBecomeLegacyIdentities() {
        Multihash provider = peerId();
        SigningKeyPair a = key(), b = key(), c = identityKey();
        LegacyIdentity single = LegacyImportValidate.of("alice", chain("alice", provider, c)).get();
        Assert.assertEquals(List.of(ContentAddressedStorage.hashKey(c.publicSigningKey)), single.owners);
        Assert.assertEquals(List.of(provider), single.providers.stream().map(Multihash::bareMultihash).toList());

        LegacyIdentity migrated = LegacyImportValidate.of("bob", chain("bob", provider, a, b, c)).get();
        Assert.assertEquals(3, migrated.owners.size());
        Assert.assertEquals(c.publicSigningKey, migrated.currentKey);
        Assert.assertEquals("named by the SLH-DSA key it migrated to", ContentAddressedStorage.hashKey(c.publicSigningKey), migrated.identity());

        LegacyIdentity onEd25519 = LegacyImportValidate.of("carol", chain("carol", provider, a, b)).get();
        Assert.assertEquals("an account still on Ed25519 is named by its last key, until it migrates",
                ContentAddressedStorage.hashKey(b.publicSigningKey), onEd25519.identity());
    }

    @Test
    public void invalidChainsAreSkipped() {
        Multihash provider = peerId();
        SigningKeyPair a = key(), b = identityKey();
        Assert.assertTrue("another username", LegacyImportValidate.of("mallory", chain("alice", provider, b)).isEmpty());
        List<UserPublicKeyLink> spliced = new ArrayList<>(chain("alice", provider, a, b));
        spliced.set(1, chain("alice", provider, identityKey()).get(0));
        Assert.assertTrue("a key change to another key", LegacyImportValidate.of("alice", spliced).isEmpty());
    }

    @Test
    public void eachPinIsImportedOnce() {
        RoutingReplica replica = replica();
        Multihash provider = peerId();
        Map<String, List<UserPublicKeyLink>> chains = Map.of("alice", chain("alice", provider, identityKey()));
        byte[] state = raw(new LegacyState(PKI_ROOT, List.of()));
        byte[] other = raw(new LegacyState(Cid.buildCidV1(Cid.Codec.DagCbor, Multihash.Type.sha2_256, filled(1)), List.of()));
        Cid pinned = LegacyImport.hash(state, crypto);

        assertFails(() -> LegacyImport.run(other, pinned, chains, KEYS, replica, crypto));
        LegacyImport.Result res = LegacyImport.run(state, pinned, chains, KEYS, replica, crypto).get();
        Assert.assertEquals(1, res.identities);
        Assert.assertTrue(LegacyImport.run(state, pinned, chains, KEYS, replica, crypto).isEmpty());
        Assert.assertEquals("a later pin with nothing new changes nothing", 0,
                LegacyImport.run(other, LegacyImport.hash(other, crypto), chains, KEYS, replica, crypto).get().identities);
    }

    private static Cid pin(RoutingReplica replica, int n, Map<String, List<UserPublicKeyLink>> chains) {
        byte[] state = raw(new LegacyState(Cid.buildCidV1(Cid.Codec.DagCbor, Multihash.Type.sha2_256, filled(n)), List.of()));
        Cid hash = LegacyImport.hash(state, crypto);
        LegacyImport.run(state, hash, chains, KEYS, replica, crypto);
        return hash;
    }

    @Test
    public void aLaterPinCarriesAnEd25519AccountsRotationToSlhdsa() {
        RoutingReplica replica = replica();
        Multihash home = peerId();
        SigningKeyPair ed = key(), slh = identityKey(), next = identityKey();
        pin(replica, 1, Map.of("carol", chain("carol", home, ed)));
        Subject edSubject = Subject.identity(ContentAddressedStorage.hashKey(ed.publicSigningKey));
        Assert.assertEquals(ed.publicSigningKey, replica.identity(edSubject).get().currentKey().get());
        IdentityInception commit = IdentityInception.build(slh, List.of(home), next.publicSigningKey, crypto.hasher).join();
        Assert.assertEquals("not before a pin includes the rotation", Outcome.Rejected, replica.add(edSubject, commit));

        SigningKeyPair dave = identityKey();
        pin(replica, 2, Map.of("carol", chain("carol", home, ed, slh), "dave", chain("dave", home, dave)));
        Subject slhSubject = Subject.identity(ContentAddressedStorage.hashKey(slh.publicSigningKey));
        Assert.assertEquals(slhSubject, replica.canonical(edSubject));
        Assert.assertEquals(slh.publicSigningKey, replica.identity(edSubject).get().currentKey().get());
        Assert.assertEquals(2, replica.identity(slhSubject).get().legacy.get().owners.size());
        Assert.assertTrue("a late registration", replica.identity(Subject.identity(ContentAddressedStorage.hashKey(dave.publicSigningKey))).isPresent());
        Assert.assertEquals(Outcome.Added, replica.add(slhSubject, commit));
        Assert.assertEquals(slhSubject, replica.canonical(edSubject));

        RoutingReplica restarted = new RoutingReplica(replica.store(), new RecordValidator(crypto.hasher, WORK, WORK), WORK, WORK);
        Assert.assertEquals(slhSubject, restarted.canonical(edSubject));
        Assert.assertTrue(restarted.identity(edSubject).get().inception().isPresent());
    }

    @Test
    public void aKeyHeadingTwoUsernamesNamesNeither() {
        RoutingReplica replica = replica();
        Multihash home = peerId();
        SigningKeyPair shared = key(), alices = identityKey(), zeds = identityKey(), both = key();
        Subject sharedSubject = Subject.identity(ContentAddressedStorage.hashKey(shared.publicSigningKey));
        Subject alice = Subject.identity(ContentAddressedStorage.hashKey(alices.publicSigningKey));
        Subject zed = Subject.identity(ContentAddressedStorage.hashKey(zeds.publicSigningKey));
        Subject bothSubject = Subject.identity(ContentAddressedStorage.hashKey(both.publicSigningKey));
        pin(replica, 1, Map.of(
                "alice", chain("alice", home, shared, alices),
                "zed", chain("zed", home, shared, zeds),
                "yan", chain("yan", home, both),
                "xia", chain("xia", home, both)));
        Assert.assertEquals("alice", replica.identity(alice).get().legacy.get().username);
        Assert.assertEquals("zed", replica.identity(zed).get().legacy.get().username);
        Assert.assertEquals("the shared key names neither", sharedSubject, replica.canonical(sharedSubject));
        Assert.assertTrue(replica.identity(sharedSubject).isEmpty());
        Assert.assertTrue("a current key two usernames share isn't imported", replica.identity(bothSubject).isEmpty());

        // a key an earlier pin gave one username stays with it
        SigningKeyPair carols = key(), daves = identityKey();
        Subject carol = Subject.identity(ContentAddressedStorage.hashKey(carols.publicSigningKey));
        pin(replica, 2, Map.of("carol", chain("carol", home, carols)));
        pin(replica, 3, Map.of("dave", chain("dave", home, carols, daves)));
        Assert.assertEquals("carol", replica.identity(carol).get().legacy.get().username);
        Assert.assertEquals("dave", replica.identity(Subject.identity(ContentAddressedStorage.hashKey(daves.publicSigningKey)))
                .get().legacy.get().username);
    }

    @Test
    public void aLaterPinChangesNoChainItDoesntExtendAndNoLogThatHasBegun() {
        RoutingReplica replica = replica();
        Multihash home = peerId();
        SigningKeyPair ed = key(), slh = identityKey(), other = identityKey(), next = identityKey();
        SigningKeyPair franksFirst = key(), franksSecond = key();
        pin(replica, 1, Map.of("erin", chain("erin", home, ed, slh), "frank", chain("frank", home, franksFirst, franksSecond)));
        Subject erin = Subject.identity(ContentAddressedStorage.hashKey(slh.publicSigningKey));
        Assert.assertEquals(Outcome.Added, replica.add(erin,
                IdentityInception.build(slh, List.of(home), next.publicSigningKey, crypto.hasher).join()));

        SigningKeyPair franksKey = identityKey();
        Map<String, List<UserPublicKeyLink>> rewritten = Map.of(
                "erin", chain("erin", home, ed, slh, other),
                "frank", chain("frank", home, franksFirst, franksKey));
        pin(replica, 2, rewritten);
        Assert.assertEquals("a log that has begun decides from then on", slh.publicSigningKey,
                replica.identity(erin).get().currentKey().get());
        Assert.assertTrue("a chain that doesn't extend the pinned one isn't taken",
                replica.identity(Subject.identity(ContentAddressedStorage.hashKey(franksKey.publicSigningKey))).isEmpty());
        Assert.assertEquals(franksSecond.publicSigningKey, replica.identity(Subject.identity(
                ContentAddressedStorage.hashKey(franksFirst.publicSigningKey))).get().currentKey().get());
    }

    @Test
    public void anAccountThatCommittedBeforeThePinIncludedItsRotationKeepsItsLog() {
        RoutingReplica replica = replica();
        Multihash home = peerId();
        SigningKeyPair ed = key(), slh = identityKey(), next = identityKey();
        pin(replica, 1, Map.of("gina", chain("gina", home, ed)));
        Subject slhSubject = Subject.identity(ContentAddressedStorage.hashKey(slh.publicSigningKey));
        Assert.assertEquals(Outcome.Added, replica.add(slhSubject,
                IdentityInception.build(slh, List.of(home), next.publicSigningKey, crypto.hasher).join()));

        pin(replica, 2, Map.of("gina", chain("gina", home, ed, slh)));
        Subject edSubject = Subject.identity(ContentAddressedStorage.hashKey(ed.publicSigningKey));
        Assert.assertEquals(slhSubject, replica.canonical(edSubject));
        IdentityLog log = replica.identity(edSubject).get();
        Assert.assertTrue(log.inception().isPresent());
        Assert.assertEquals(slh.publicSigningKey, log.currentKey().get());
    }

    @Test
    public void aLegacyIdentityResolvesByAnyOwnerAndWritesItsFirstCommitment() throws Exception {
        JdbcRoutingStore store = new JdbcRoutingStore(Builder.buildEphemeralSqlite(), new SqliteCommands());
        SigningKeyPair serverKey = key();
        ServerRouting routing = ServerRouting.start(store, serverKey, Optional.empty(), crypto, WORK, WORK, 1, r -> {}, s -> {});
        RoutingReplica replica = routing.replica;
        Multihash oldProvider = peerId();
        SigningKeyPair a = key(), b = identityKey(), next = identityKey();
        Map<String, List<UserPublicKeyLink>> chains = Map.of("bob", chain("bob", oldProvider, a, b));
        byte[] state = raw(new LegacyState(PKI_ROOT, List.of()));
        LegacyImport.run(state, LegacyImport.hash(state, crypto), chains, KEYS, replica, crypto);

        Subject old = Subject.identity(ContentAddressedStorage.hashKey(a.publicSigningKey));
        Subject first = Subject.identity(ContentAddressedStorage.hashKey(b.publicSigningKey));
        Assert.assertEquals(first, replica.canonical(old));
        IdentityLog log = replica.identity(old).get();
        Assert.assertTrue(log.isLegacy());
        Assert.assertEquals(b.publicSigningKey, log.currentKey().get());
        Assert.assertEquals(List.of(oldProvider), log.providers().stream().map(Multihash::bareMultihash).toList());

        IdentityInception byOldKey = IdentityInception.build(a, List.of(routing.peerId), next.publicSigningKey, crypto.hasher).join();
        Assert.assertEquals(Outcome.Rejected, routing.admissions.submit(byOldKey));

        IdentityInception commitment = IdentityInception.build(b, List.of(routing.peerId), next.publicSigningKey, crypto.hasher).join();
        Assert.assertEquals(Outcome.Added, routing.admissions.submit(commitment));
        long end = System.currentTimeMillis() + 10_000;
        while (! replica.isProven(first, false) && System.currentTimeMillis() < end)
            Thread.sleep(20);
        Assert.assertTrue("admitted without proof of work", replica.isProven(first, false));
        IdentityInception held = (IdentityInception) replica.identity(first).get().inception().get().record;
        Assert.assertEquals(0, held.admission.get().proof.length);
        Assert.assertEquals(List.of(routing.peerId), replica.identity(first).get().providers());

        SigningKeyPair fresh = identityKey();
        IdentityInception unproven = IdentityInception.build(fresh, List.of(routing.peerId), identityKey().publicSigningKey, crypto.hasher).join();
        Subject freshSubject = Subject.identity(unproven.identityHash());
        Admission noWork = Admission.build(fresh.publicSigningKey, new byte[0], serverKey.secretSigningKey).join();
        replica.add(freshSubject, unproven.withAdmission(noWork));
        Assert.assertFalse("a new identity still needs proof of work", replica.isProven(freshSubject, false));
        routing.stop();
    }

    @Test
    public void aLaterPinExtendsAServersRotations() {
        RoutingReplica replica = replica();
        Multihash a = peerId(), b = peerId(), c = peerId();
        byte[] first = raw(new LegacyState(PKI_ROOT, List.of(new LegacyState.ServerRotation(a, b, Optional.empty()))));
        LegacyImport.run(first, LegacyImport.hash(first, crypto), Map.of(), KEYS, replica, crypto);
        Assert.assertEquals(List.of(a, b), replica.server(Subject.server(a)).get().legacy.get().peerIds);

        byte[] later = raw(new LegacyState(Cid.buildCidV1(Cid.Codec.DagCbor, Multihash.Type.sha2_256, filled(2)), List.of(
                new LegacyState.ServerRotation(a, b, Optional.empty()), new LegacyState.ServerRotation(b, c, Optional.empty()))));
        LegacyImport.run(later, LegacyImport.hash(later, crypto), Map.of(), KEYS, replica, crypto);
        Assert.assertEquals(List.of(a, b, c), replica.server(Subject.server(a)).get().legacy.get().peerIds);
        Assert.assertEquals(Subject.server(a), replica.canonical(Subject.server(c)));
    }

    @Test
    public void serverRotationsAreFollowedAndPinned() {
        Multihash a = peerId(), b = peerId(), c = peerId(), d = peerId(), e = peerId(), f = peerId();
        PrivKey gPriv = Ed25519Kt.generateEd25519KeyPair().getFirst();
        Multihash g = Multihash.decode(PeerId.fromPubKey(gPriv.publicKey()).getBytes()), h = peerId(), lie = peerId();
        IpnsEntry gRecord = entry(ServerIdentity.generateSignedIpnsRecord(gPriv, Optional.of(h), true, 2));
        LegacyState state = new LegacyState(PKI_ROOT, List.of(
                new LegacyState.ServerRotation(b, c, Optional.empty()),
                new LegacyState.ServerRotation(a, b, Optional.empty()),
                new LegacyState.ServerRotation(d, e, Optional.empty()),
                new LegacyState.ServerRotation(d, f, Optional.empty()),
                new LegacyState.ServerRotation(g, lie, Optional.of(gRecord))));
        List<LegacyServer> servers = LegacyImport.servers(state, crypto);
        Assert.assertEquals(1, servers.size());
        Assert.assertEquals(List.of(a, b, c), servers.get(0).peerIds);

        RoutingReplica replica = replica();
        byte[] raw = raw(state);
        LegacyImport.run(raw, LegacyImport.hash(raw, crypto), Map.of(), KEYS, replica, crypto);
        Assert.assertEquals(Subject.server(a), replica.canonical(Subject.server(c)));
        Assert.assertTrue(replica.server(Subject.server(b)).get().legacy.isPresent());
    }

    @Test
    public void aRotatedLegacyServerWritesItsInceptionForItsCurrentKey() {
        RoutingReplica replica = replica();
        Multihash old = peerId();
        SigningKeyPair current = key();
        Multihash currentId = ServerKeys.peerId(current.publicSigningKey);
        byte[] raw = raw(new LegacyState(PKI_ROOT, List.of(new LegacyState.ServerRotation(old, currentId, Optional.empty()))));
        LegacyImport.run(raw, LegacyImport.hash(raw, crypto), Map.of(), KEYS, replica, crypto);

        ServerInception inception = ServerInception.build(current, key().publicSigningKey, crypto.hasher).join();
        Assert.assertEquals(Outcome.Added, replica.add(Subject.server(currentId), inception));
        ServerLog log = replica.server(Subject.server(old)).get();
        Assert.assertEquals(current.publicSigningKey, log.currentKey().get());

        SigningKeyPair impostor = key();
        RoutingReplica fresh = replica();
        LegacyImport.run(raw, LegacyImport.hash(raw, crypto), Map.of(), KEYS, fresh, crypto);
        Assert.assertEquals(Outcome.Rejected, fresh.add(Subject.server(old),
                ServerInception.build(impostor, key().publicSigningKey, crypto.hasher).join()));
    }

    @Test
    public void aServerThatRotatedByIpnsWritesItsInceptionUnderItsFirstPeerId() {
        JdbcRoutingStore store = new JdbcRoutingStore(Builder.buildEphemeralSqlite(), new SqliteCommands());
        Multihash old = peerId();
        SigningKeyPair current = key();
        Multihash currentId = ServerKeys.peerId(current.publicSigningKey);
        byte[] raw = raw(new LegacyState(PKI_ROOT, List.of(new LegacyState.ServerRotation(old, currentId, Optional.empty()))));
        ServerRouting routing = ServerRouting.start(store, current, Optional.empty(), crypto, WORK, WORK, 1,
                r -> LegacyImport.run(raw, LegacyImport.hash(raw, crypto), Map.of(), KEYS, r, crypto), s -> {});
        Assert.assertTrue(routing.replica.log(Subject.server(old)).inception().isPresent());
        Assert.assertEquals(1, store.count(Subject.SERVER));
        Assert.assertEquals(Subject.server(old), store.states(Subject.SERVER, peergos.server.routing.Reconciliation.Range.ALL, peergos.server.routing.Reconciliation.Cursor.START, 10).get(0).subject);
        routing.stop();
    }

    @Test
    public void exportFollowsRotationsOfProviders() {
        PrivKey aPriv = Ed25519Kt.generateEd25519KeyPair().getFirst();
        Multihash a = Multihash.decode(PeerId.fromPubKey(aPriv.publicKey()).getBytes()), b = peerId();
        Map<String, List<UserPublicKeyLink>> chains = Map.of("alice", chain("alice", a, key()));
        IpnsEntry record = entry(ServerIdentity.generateSignedIpnsRecord(aPriv, Optional.of(b), true, 2));
        LegacyState state = LegacyExport.build(PKI_ROOT, chains, p -> p.equals(a) ? Optional.of(record) : Optional.empty());
        Assert.assertEquals(1, state.servers.size());
        Assert.assertEquals(b, state.servers.get(0).to);
        LegacyState parsed = LegacyState.fromCbor(CborObject.fromByteArray(state.serialize()));
        Assert.assertEquals(List.of(new LegacyServer(List.of(a, b)).peerIds), LegacyImport.servers(parsed, crypto).stream().map(s -> s.peerIds).toList());
    }

    private static void assertFails(Runnable r) {
        try {
            r.run();
        } catch (IllegalStateException e) {
            return;
        }
        Assert.fail("expected a failure");
    }

    private static IpnsEntry entry(byte[] signedRecord) {
        try {
            org.peergos.protocol.ipns.pb.Ipns.IpnsEntry e = org.peergos.protocol.ipns.pb.Ipns.IpnsEntry.parseFrom(signedRecord);
            return new IpnsEntry(e.getSignatureV2().toByteArray(), e.getData().toByteArray());
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private static class LegacyImportValidate {
        static Optional<LegacyIdentity> of(String username, List<UserPublicKeyLink> chain) {
            return LegacyImport.validate(username, chain, KEYS);
        }
    }
}
