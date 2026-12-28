package peergos.server.tests;

import org.junit.*;
import peergos.shared.storage.auth.*;
import peergos.shared.corenode.*;
import peergos.shared.cbor.*;
import peergos.server.corenode.*;
import peergos.shared.crypto.*;
import peergos.server.*;
import peergos.server.routing.*;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.server.tests.util.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.routing.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static peergos.server.tests.UserTests.deleteFiles;

/** A pki node and a server, both running the routing log, over nabu's libp2p http. */
public class RoutingDaemonTests {
    private static final Crypto crypto = Main.initCrypto();

    private static boolean slhdsaBefore;

    @BeforeClass
    public static void slhdsaIdentities() {
        slhdsaBefore = SigningKeyPair.SLHDSA_IDENTITIES;
        SigningKeyPair.SLHDSA_IDENTITIES = true;
    }

    @AfterClass
    public static void restoreIdentities() {
        SigningKeyPair.SLHDSA_IDENTITIES = slhdsaBefore;
    }

    private static JdbcRoutingStore store(Args a) {
        Args withDefault = a.setIfAbsent(RoutingService.ARG_ROUTING_SQL_FILE.name, RoutingService.ARG_ROUTING_SQL_FILE.defaultValue.get());
        return new JdbcRoutingStore(Builder.getDBConnector(withDefault, RoutingService.ARG_ROUTING_SQL_FILE.name), new SqliteCommands());
    }

    private static void waitFor(String what, Callable<Boolean> condition, long millis) throws Exception {
        long end = System.currentTimeMillis() + millis;
        while (! condition.call()) {
            if (System.currentTimeMillis() > end)
                throw new TimeoutException(what);
            Thread.sleep(500);
        }
    }

    private static Args secondServer(Args pkiArgs, PublicKeyHash peergosId, Multihash pkiNodeId) throws Exception {
        int proxyTargetPort = TestPorts.getPort(), ipfsApiPort = TestPorts.getPort(), swarmPort = TestPorts.getTcpAndUdpPort();
        return UserTests.buildArgs()
                .with(Main.PEERGOS_PATH, Files.createTempDirectory("peergos-routing-" + System.nanoTime()).toString())
                .with("useIPFS", "true")
                .with("async-bootstrap", "false")
                .with("port", "" + TestPorts.getPort())
                .with("pki-node-id", pkiNodeId.toString())
                .with("peergos.identity.hash", peergosId.toString())
                .with("ipfs-api-address", Main.getLocalMultiAddress(ipfsApiPort).toString())
                .with("ipfs-gateway-address", "/ip4/127.0.0.1/tcp/" + TestPorts.getPort())
                .with("ipfs-swarm-port", "" + swarmPort)
                .with("proxy-target", Main.getLocalMultiAddress(proxyTargetPort).toString())
                .with(IpfsWrapper.IPFS_BOOTSTRAP_NODES, Main.getLocalBootstrapAddress(pkiArgs.getInt("ipfs-swarm-port"), pkiNodeId).toString())
                .with(RoutingService.ARG_ROUTING_LOG.name, "true")
                .with(RoutingService.ARG_ROUTING_WORK_BITS.name, "16");
    }

    private static Args pkiArgs() {
        return UserTests.buildArgs()
                .with("useIPFS", "true")
                .with("async-bootstrap", "true")
                .with(RoutingService.ARG_ROUTING_LOG.name, "true")
                .with(RoutingService.ARG_ROUTING_WORK_BITS.name, "16")
                .removeArg(IpfsWrapper.IPFS_BOOTSTRAP_NODES);
    }

    private static void stop(List<ServerProcesses> services, List<Args> dirs) {
        for (ServerProcesses s : services) {
            try { s.localApi.stop(); } catch (Exception e) {}
            try { s.p2pApi.stop(); } catch (Exception e) {}
            try { if (s.ipfs != null) s.ipfs.stop(); } catch (Exception e) {}
        }
        for (Args a : dirs)
            deleteFiles(a.fromPeergosDir("", "").toFile());
    }

    /** A light server asks the pki node, as its full node, for an identity there, and hands it its own records. */
    @Test
    public void aLightServerResolvesThroughItsFullNodeAndPublishesThroughIt() throws Exception {
        Args pkiArgs = pkiArgs();
        ServerProcesses pki = Main.PKI_INIT.main(pkiArgs);
        List<ServerProcesses> services = new ArrayList<>(List.of(pki));
        List<Args> dirs = new ArrayList<>(List.of(pkiArgs));
        try {
            PublicKeyHash peergosId = pki.localApi.coreNode.getPublicKeyHash("peergos").join().get();
            Multihash pkiNodeId = pki.localApi.storage.id().get().bareMultihash();
            Args nodeArgs = secondServer(pkiArgs, peergosId, pkiNodeId)
                    .with(RoutingService.ARG_ROUTING_MODE.name, "light")
                    .with(RoutingService.ARG_ROUTING_PEERS.name, pkiNodeId.toString());
            dirs.add(nodeArgs);
            ServerProcesses node = Main.PEERGOS.main(nodeArgs);
            services.add(node);
            Multihash nodeId = node.localApi.storage.id().get().bareMultihash();
            JdbcRoutingStore pkiStore = store(pkiArgs), nodeStore = store(nodeArgs);
            waitFor("the full node takes the light server's records", () -> ! pkiStore.get(Subject.server(nodeId)).isEmpty(), 180_000);

            String suffix = "" + (System.currentTimeMillis() % 100_000);
            UserContext alice = UserContext.signUp("alice" + suffix, "password", "",
                    Builder.buildLocalJavaNetworkAccess(pkiArgs.getInt("port")).join(), crypto).join();
            Assert.assertTrue(alice.commitRecoveryKey("abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident").join());
            PublicKeyHash aliceId = alice.signer.publicKeyHash;
            waitFor("the inception is admitted", () -> pkiStore.get(Subject.identity(aliceId)).stream()
                    .anyMatch(r -> r.record instanceof IdentityInception && ((IdentityInception) r.record).admission.isPresent()), 120_000);
            Assert.assertTrue("a light server holds no full set", nodeStore.get(Subject.identity(aliceId)).isEmpty());

            UserContext bob = UserContext.signUp("bob" + suffix, "password", "",
                    Builder.buildLocalJavaNetworkAccess(nodeArgs.getInt("port")).join(), crypto).join();
            List<SignedRecord> records = bob.network.identityRouting.records(aliceId).join();
            Assert.assertTrue("resolved from the full node", records.stream().anyMatch(r -> r instanceof IdentityInception));
            Assert.assertFalse("and cached", nodeStore.get(Subject.identity(aliceId)).isEmpty());
        } finally {
            stop(services, dirs);
        }
    }

    /** The second server has no routing peers, so it learns of an identity on the first only from a hint; then
     *  that identity logs in through the second server by naming the first.
     */
    @Test
    public void aHintPullsAnIdentityAndANamedServerLogsItIn() throws Exception {
        Args pkiArgs = pkiArgs();
        ServerProcesses pki = Main.PKI_INIT.main(pkiArgs);
        List<ServerProcesses> services = new ArrayList<>(List.of(pki));
        List<Args> dirs = new ArrayList<>(List.of(pkiArgs));
        try {
            PublicKeyHash peergosId = pki.localApi.coreNode.getPublicKeyHash("peergos").join().get();
            Multihash pkiNodeId = pki.localApi.storage.id().get().bareMultihash();
            Args nodeArgs = secondServer(pkiArgs, peergosId, pkiNodeId);
            dirs.add(nodeArgs);
            ServerProcesses node = Main.PEERGOS.main(nodeArgs);
            services.add(node);

            String suffix = "" + (System.currentTimeMillis() % 100_000);
            UserContext alice = UserContext.signUp("alice" + suffix, "password", "",
                    Builder.buildLocalJavaNetworkAccess(pkiArgs.getInt("port")).join(), crypto).join();
            Assert.assertTrue(alice.commitRecoveryKey("abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident").join());
            PublicKeyHash aliceId = alice.signer.publicKeyHash;
            JdbcRoutingStore pkiStore = store(pkiArgs), nodeStore = store(nodeArgs);
            waitFor("the inception is admitted", () -> pkiStore.get(Subject.identity(aliceId)).stream()
                    .anyMatch(r -> r.record instanceof IdentityInception && ((IdentityInception) r.record).admission.isPresent()), 120_000);

            ServerHint hint = alice.serverHint().join();
            Assert.assertEquals(pkiNodeId, hint.peerId);
            UserContext bob = UserContext.signUp("bob" + suffix, "password", "",
                    Builder.buildLocalJavaNetworkAccess(nodeArgs.getInt("port")).join(), crypto).join();
            Assert.assertTrue("not synced: only the hint brings alice", nodeStore.get(Subject.identity(aliceId)).isEmpty());
            bob.addHint(hint, Optional.of(aliceId)).join();
            waitFor("the hinted identity is pulled", () -> ! nodeStore.get(Subject.identity(aliceId)).isEmpty(), 60_000);

            UserContext aliceViaNode = UserContext.signIn("alice" + suffix + "@" + pkiNodeId, "password", UserTests::noMfa,
                    Builder.buildLocalJavaNetworkAccess(nodeArgs.getInt("port")).join(), crypto).join();
            Assert.assertEquals("alice" + suffix, aliceViaNode.username);
            Assert.assertEquals(aliceId, aliceViaNode.signer.publicKeyHash);
            Assert.assertEquals(LoginName.parse("alice" + suffix + "@" + pkiNodeId).toString(), aliceViaNode.loginName);
            Assert.assertTrue(aliceViaNode.network.account.getSecondAuthMethods(aliceViaNode.username, aliceViaNode.signer).join().isEmpty());

            try {
                new ServerHint(pkiNodeId, List.of("/dns4/peergos.net/tcp/4001"));
                Assert.fail("a hint with a DNS name");
            } catch (IllegalStateException expected) {}
        } finally {
            stop(services, dirs);
        }
    }

    @Test
    public void serversExchangeTheirRecordsAndImportThePkisState() throws Exception {
        Path legacy = Files.createTempFile("legacy-state", ".cbor");
        Args pkiArgs = UserTests.buildArgs()
                .with("useIPFS", "true")
                .with("async-bootstrap", "true")
                .with(RoutingService.ARG_ROUTING_LOG.name, "true")
                .with(RoutingService.ARG_ROUTING_WORK_BITS.name, "16")
                .removeArg(IpfsWrapper.IPFS_BOOTSTRAP_NODES);
        ServerProcesses pki = Main.PKI_INIT.main(pkiArgs);
        List<ServerProcesses> services = new ArrayList<>(List.of(pki));
        List<Args> dirs = new ArrayList<>(List.of(pkiArgs));
        try {
            PublicKeyHash peergosId = pki.localApi.coreNode.getPublicKeyHash("peergos").join().get();
            Multihash pkiNodeId = pki.localApi.storage.id().get().bareMultihash();
            PublicKeyHash pkiKey = ContentAddressedStorage.hashKey(PublicSigningKey.fromByteArray(
                    Files.readAllBytes(pkiArgs.fromPeergosDir("pki.public.key.path", "test.pki.public.key"))));
            Cid writerData = (Cid) pki.localApi.mutable.getPointerTarget(peergosId, pkiKey, pki.localApi.storage).join().updated.get();
            byte[] state = new LegacyState(writerData, List.of()).serialize();
            Files.write(legacy, state);
            Cid pinned = LegacyImport.hash(state, crypto);
            // as the pki node's export keeps it; the other server has only the pin, and fetches the state by it
            RoutingService.keepLegacyState(pkiArgs, state, crypto);

            int proxyTargetPort = TestPorts.getPort(), ipfsApiPort = TestPorts.getPort(), swarmPort = TestPorts.getTcpAndUdpPort();
            Args nodeArgs = UserTests.buildArgs()
                    .with(Main.PEERGOS_PATH, Files.createTempDirectory("peergos-routing-" + System.nanoTime()).toString())
                    .with("useIPFS", "true")
                    .with("async-bootstrap", "false")
                    .with("port", "" + TestPorts.getPort())
                    .with("pki-node-id", pkiNodeId.toString())
                    .with("peergos.identity.hash", peergosId.toString())
                    .with("ipfs-api-address", Main.getLocalMultiAddress(ipfsApiPort).toString())
                    .with("ipfs-gateway-address", "/ip4/127.0.0.1/tcp/" + TestPorts.getPort())
                    .with("ipfs-swarm-port", "" + swarmPort)
                    .with("proxy-target", Main.getLocalMultiAddress(proxyTargetPort).toString())
                    .with(IpfsWrapper.IPFS_BOOTSTRAP_NODES, Main.getLocalBootstrapAddress(pkiArgs.getInt("ipfs-swarm-port"), pkiNodeId).toString())
                    .with(RoutingService.ARG_ROUTING_LOG.name, "true")
                    .with(RoutingService.ARG_ROUTING_WORK_BITS.name, "16")
                    // no routing peers: it syncs with the pki node
                    .with(RoutingService.ARG_ROUTING_LEGACY_STATE_HASH.name, pinned.toString());
            dirs.add(nodeArgs);
            ServerProcesses node = Main.PEERGOS.main(nodeArgs);
            services.add(node);
            Multihash nodeId = node.localApi.storage.id().get().bareMultihash();

            JdbcRoutingStore nodeStore = store(nodeArgs), pkiStore = store(pkiArgs);
            waitFor("the peergos user is imported as legacy", () -> nodeStore.getLegacy(Subject.identity(peergosId)).isPresent(), 180_000);
            Assert.assertArrayEquals("and the server keeps the state to serve", state, RoutingService.legacyState(nodeArgs, pinned, crypto).get());
            Assert.assertTrue("and its garbage collection keeps the pin's PKI tree", RoutingService.keptPkiRoots(nodeArgs)
                    .contains(LegacyState.fromCbor(CborObject.fromByteArray(state)).pki));
            Assert.assertArrayEquals("it remembers the pin's root, to read only what changes by the next",
                    writerData.toBytes(), nodeStore.getMeta(LegacyImport.ROOT_META_KEY).get());

            String later = "later" + (System.currentTimeMillis() % 100_000);
            UserContext.signUp(later, "password", "", Builder.buildLocalJavaNetworkAccess(pkiArgs.getInt("port")).join(), crypto).join();
            Cid laterData = (Cid) pki.localApi.mutable.getPointerTarget(peergosId, pkiKey, pki.localApi.storage).join().updated.get();
            Assert.assertEquals("a later pin reads only the chains that changed", Set.of(later),
                    LegacyImport.chains(new LegacyState(laterData, List.of()), Optional.of(writerData), peergosId, List.of(),
                            pki.pki.get().storage(), crypto).keySet());
            Assert.assertTrue(LegacyImport.chains(new LegacyState(laterData, List.of()), Optional.empty(), peergosId, List.of(),
                    pki.pki.get().storage(), crypto).keySet().containsAll(Set.of(later, "peergos")));
            // a chain that can't be read fails the walk, rather than being left out of the pin
            DeletableContentAddressedStorage missingOne = new DelegatingDeletableStorage(pki.pki.get().storage()) {
                @Override
                public CompletableFuture<Optional<CborObject>> get(List<Multihash> peerIds, PublicKeyHash owner, Cid hash,
                                                                   Optional<BatWithId> bat, Cid ourId, Hasher h, boolean persistBlock) {
                    return super.get(peerIds, owner, hash, bat, ourId, h, persistBlock).thenApply(res -> {
                        boolean laterChain;
                        try {
                            laterChain = res.isPresent() && res.get() instanceof CborObject.CborList
                                    && ((CborObject.CborList) res.get()).value.stream()
                                    .anyMatch(l -> UserPublicKeyLink.fromCbor(l).claim.username.equals(later));
                        } catch (RuntimeException notAChain) {
                            laterChain = false;
                        }
                        return laterChain ? Optional.<CborObject>empty() : res;
                    });
                }
            };
            try {
                LegacyImport.chains(new LegacyState(laterData, List.of()), Optional.of(writerData), peergosId, List.of(), missingOne, crypto);
                Assert.fail("a pin with a chain left out");
            } catch (IpfsCoreNode.UnreadableChain expected) {}
            waitFor("the server learns the pki's records", () -> ! nodeStore.get(Subject.server(pkiNodeId)).isEmpty(), 60_000);
            waitFor("the pki learns the server's records", () -> ! pkiStore.get(Subject.server(nodeId)).isEmpty(), 180_000);
            NetworkAccess nodeNet = Builder.buildLocalJavaNetworkAccess(nodeArgs.getInt("port")).join();
            waitFor("the server syncs, so answers for an identity hosted elsewhere", () -> {
                try {
                    nodeNet.identityRouting.records(peergosId).join();
                    return true;
                } catch (Exception notYet) {
                    return false;
                }
            }, 180_000);
        } finally {
            for (ServerProcesses s : services) {
                try { s.localApi.stop(); } catch (Exception e) {}
                try { s.p2pApi.stop(); } catch (Exception e) {}
                try { if (s.ipfs != null) s.ipfs.stop(); } catch (Exception e) {}
            }
            for (Args a : dirs)
                deleteFiles(a.fromPeergosDir("", "").toFile());
            Files.deleteIfExists(legacy);
        }
    }
}
