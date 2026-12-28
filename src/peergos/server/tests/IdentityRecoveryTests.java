package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.*;
import peergos.shared.routing.*;
import peergos.shared.social.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.storage.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

import static peergos.server.tests.UserTests.deleteFiles;

/** Recovering an account with its recovery key alone, after a thief had both its password and identity key, and
 *  moving an identity to a new server in the routing log. */
public class IdentityRecoveryTests {
    private static final Crypto crypto = Main.initCrypto();
    private static Args args;
    private static ServerProcesses server;
    private static int port;

    private static boolean slhdsaBefore;

    @BeforeClass
    public static void init() {
        slhdsaBefore = SigningKeyPair.SLHDSA_IDENTITIES;
        SigningKeyPair.SLHDSA_IDENTITIES = true;
        args = UserTests.buildArgs()
                .with("useIPFS", "true")
                .with("async-bootstrap", "true")
                .with(peergos.server.routing.RoutingService.ARG_ROUTING_LOG.name, "true")
                .with(peergos.server.routing.RoutingService.ARG_ROUTING_RECOVERY.name, "true")
                .with(peergos.server.routing.RoutingService.ARG_ROUTING_WORK_BITS.name, "16")
                .removeArg(IpfsWrapper.IPFS_BOOTSTRAP_NODES);
        server = Main.PKI_INIT.main(args);
        port = args.getInt("port");
    }

    @AfterClass
    public static void cleanup() {
        SigningKeyPair.SLHDSA_IDENTITIES = slhdsaBefore;
        try { server.localApi.stop(); } catch (Exception e) {}
        try { server.p2pApi.stop(); } catch (Exception e) {}
        try { if (server.ipfs != null) server.ipfs.stop(); } catch (Exception e) {}
        deleteFiles(args.fromPeergosDir("", "").toFile());
    }

    @Test
    public void aLoginCanNameTheServerItsUsernameBelongsTo() throws Exception {
        String username = "named" + (System.currentTimeMillis() % 100_000);
        NetworkAccess net = Builder.buildLocalJavaNetworkAccess(port).join();
        UserContext user = UserContext.signUp(username, "password", "", net, crypto).join();
        Cid server = net.dhtClient.id().join();

        UserContext named = UserContext.signIn(username + "@" + server, "password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        Assert.assertEquals(username, named.username);
        Assert.assertEquals(user.signer.publicKeyHash, named.signer.publicKeyHash);
        Assert.assertEquals(username + "@" + server, LoginName.parse(named.getMigrationId().join()).toString());

        Cid elsewhere = Cid.decodePeerId(ServerKeys.peerId(SigningKeyPair.random(crypto.random, crypto.signer).publicSigningKey).toString());
        Assert.assertTrue("a server that can't be reached knows no one", failed(() -> UserContext.signIn(username + "@" + elsewhere,
                "password", UserTests::noMfa, Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join()));
        Assert.assertTrue(failed(() -> LoginName.parse(username + "@not-a-peerid")));
        Assert.assertTrue(failed(() -> LoginName.parse("Not Valid@" + server)));
    }

    @Test
    public void aMoveNamesTheNewServerOnlyWhenSignedByTheCurrentKey() throws Exception {
        String username = "move" + (System.currentTimeMillis() % 100_000);
        UserContext user = UserContext.signUp(username, "password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        PublicKeyHash identity = user.signer.publicKeyHash;
        Assert.assertFalse("nothing to move before the identity commits", user.publishMove().join());

        Assert.assertTrue(user.commitRecoveryKey("abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident").join());
        IdentityRouting routing = user.network.identityRouting;
        IdentityRouting.Status status = routing.status(identity).join();
        Assert.assertTrue("the inception names the admitting server", status.listed);
        Assert.assertFalse(user.checkRoutingLog().join());
        Multihash here = status.server.get();
        Assert.assertTrue(user.publishMove().join());
        Assert.assertTrue("a later move supersedes it", user.publishMove().join());
        List<IdentityMove> moves = routing.records(identity).join().stream()
                .filter(r -> r instanceof IdentityMove)
                .map(r -> (IdentityMove) r)
                .collect(Collectors.toList());
        Assert.assertEquals(1, moves.size());
        Assert.assertEquals(List.of(here), moves.get(0).providers);

        PublicSigningKey current = user.network.dhtClient.getSigningKey(identity, identity).join().get();
        SigningKeyPair owner = new SigningKeyPair(current, user.signer.secret);
        long counter = moves.get(0).counter + 1;
        Multihash elsewhere = ServerKeys.peerId(SigningKeyPair.random(crypto.random, crypto.signer).publicSigningKey);
        Assert.assertTrue("a move here names only this server", failed(() -> routing.move(identity,
                IdentityMove.build(owner, List.of(elsewhere), counter).join()).join()));
        SigningKeyPair stranger = SigningKeyPair.randomSlhdsa(crypto.random, crypto.slhdsa);
        Assert.assertTrue("only the current key moves the identity", failed(() -> routing.move(identity,
                IdentityMove.build(stranger, List.of(here), counter).join()).join()));
    }

    @Test
    public void theRecoveryKeyAloneTakesBackAnAccountAThiefHolds() throws Exception {
        String username = "recover" + (System.currentTimeMillis() % 100_000);
        String password = "first-password", recoveryKey = "abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident";
        UserContext user = UserContext.signUp(username, password, "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        byte[] data = "only the owner should control this".getBytes();
        user.getUserRoot().join().uploadOrReplaceFile("secret.txt", AsyncReader.build(data), data.length,
                user.network, crypto, () -> false, l -> {}).join();

        Assert.assertTrue("this server's network has opened recovery", UserContext.isRecoveryOpen(user.network).join());
        Assert.assertEquals("unset", user.recoveryKeyStatus().join());
        Assert.assertTrue(user.commitRecoveryKey(recoveryKey).join());
        Assert.assertEquals("set", user.recoveryKeyStatus().join());
        Assert.assertTrue("an identity that never rotated has nothing to send for its key",
                user.network.identityRouting.rotations(user.signer.publicKeyHash).join().isEmpty());

        UserContext thief = UserContext.signIn(username, password, UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        thief = thief.changePassword(password, "thiefs-password", UserTests::noMfa).join();
        CommittedWriterData earlier = WriterData.getWriterData(thief.signer.publicKeyHash, thief.signer.publicKeyHash,
                thief.network.mutable, thief.network.dhtClient).join();

        String newRecoveryKey = "zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist";
        UserContext recovered = UserContext.recoverAccount(username, recoveryKey, "new-password", newRecoveryKey,
                false, Builder.buildLocalJavaNetworkAccess(port).join(), crypto, s -> {}).join();
        Assert.assertNotEquals(thief.signer.secret, recovered.signer.secret);
        Assert.assertEquals(thief.signer.publicKeyHash, recovered.signer.publicKeyHash);
        UserTests.checkFileContents(data, recovered.getByPath(PathUtil.get(username, "secret.txt")).join().get(), recovered);
        Assert.assertEquals("set", recovered.recoveryKeyStatus().join());
        List<SignedRecord> rotations = recovered.network.identityRouting.rotations(recovered.signer.publicKeyHash).join();
        Assert.assertTrue(rotations.stream().anyMatch(r -> r instanceof IdentityRotation));
        Assert.assertTrue(rotations.stream().allMatch(r -> r instanceof IdentityInception || r instanceof IdentityRotation));

        Assert.assertTrue("the thief's password no longer logs in", failed(() -> UserContext.signIn(username, "thiefs-password",
                UserTests::noMfa, Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join()));
        Assert.assertTrue("the used recovery key no longer recovers", failed(() -> UserContext.recoverAccount(username, recoveryKey,
                "x", "cabin-cable-cactus-cage-cake-call-calm-camera-camp-canal-cancel-candy", false,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto, s -> {}).join()));

        UserContext again = UserContext.signIn(username, "new-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        UserTests.checkFileContents(data, again.getByPath(PathUtil.get(username, "secret.txt")).join().get(), again);

        // last, since pointing the owner at an earlier WriterData changes how its password logs in
        NetworkAccess net = Builder.buildLocalJavaNetworkAccess(port).join();
        PublicKeyHash owner = recovered.signer.publicKeyHash;
        CommittedWriterData current = WriterData.getWriterData(owner, owner, net.mutable, net.dhtClient).join();
        PointerUpdate cas = new PointerUpdate(current.hash, earlier.hash, PointerUpdate.increment(current.sequence));
        byte[] byThief = thief.signer.secret.signMessage(cas.serialize(), SigningDomain.POINTER).join();
        // an invalid SLH-DSA signature is an error rather than a refusal
        Assert.assertTrue("the old identity key no longer signs for the identity",
                failed(() -> {
                    if (! net.mutable.setPointer(owner, owner, byThief).join())
                        throw new IllegalStateException("refused");
                }));
        byte[] byOwner = recovered.signer.secret.signMessage(cas.serialize(), SigningDomain.POINTER).join();
        Assert.assertTrue("the same update signed by the new key is taken", net.mutable.setPointer(owner, owner, byOwner).join());
    }

    @Test
    public void aRecoveryKeyRecoversAgainPastACopyThatDoesntOpenAndAfterAWrite() throws Exception {
        String username = "twice" + (System.currentTimeMillis() % 100_000);
        String keyA = "abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident";
        String keyB = "zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist";
        String keyC = "cabin-cable-cactus-cage-cake-call-calm-camera-camp-canal-cancel-candy";
        UserContext user = UserContext.signUp(username, "first-password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        byte[] data = "before".getBytes();
        user.getUserRoot().join().uploadOrReplaceFile("a.txt", AsyncReader.build(data), data.length,
                user.network, crypto, () -> false, l -> {}).join();
        Assert.assertTrue(user.commitRecoveryKey(keyA).join());
        PublicKeyHash owner = user.signer.publicKeyHash;

        // a thief with the password adds a copy the owner's recovery keypair can't open
        RecoveryCopy junk = RecoveryCopy.build(new UserStaticData.EntryPoints(1, List.of(), Optional.empty(),
                        Optional.of(BoxingKeyPair.randomHybrid(crypto).join())),
                BoxingKeyPair.randomHybrid(crypto).join().publicBoxingKey, crypto).join();
        Assert.assertTrue(user.network.identityRouting.addRecoveryCopy(owner,
                user.signer.secret.signMessage(junk.serialize(), SigningDomain.RECOVERY_COPY).join()).join());

        UserContext first = UserContext.recoverAccount(username, keyA, "second-password", keyB, false,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto, s -> {}).join();
        byte[] more = "between".getBytes();
        first.getUserRoot().join().uploadOrReplaceFile("b.txt", AsyncReader.build(more), more.length,
                first.network, crypto, () -> false, l -> {}).join();

        // the copies made for key A stay on the server and don't open with key B's keypair
        UserContext second = UserContext.recoverAccount(username, keyB, "third-password", keyC, false,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto, s -> {}).join();
        Assert.assertEquals(owner, second.signer.publicKeyHash);
        UserTests.checkFileContents(data, second.getByPath(PathUtil.get(username, "a.txt")).join().get(), second);
        UserTests.checkFileContents(more, second.getByPath(PathUtil.get(username, "b.txt")).join().get(), second);

        UserContext again = UserContext.signIn(username, "third-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        UserTests.checkFileContents(more, again.getByPath(PathUtil.get(username, "b.txt")).join().get(), again);
    }

    /** Fails the first call of one method once armed, once, on a network otherwise as given. */
    private static NetworkAccess failing(NetworkAccess base, String method, java.util.concurrent.atomic.AtomicBoolean armed) {
        java.util.function.BiFunction<Class<?>, Object, Object> wrap = (iface, target) -> java.lang.reflect.Proxy.newProxyInstance(
                iface.getClassLoader(), new Class[]{iface}, (proxy, m, a) -> {
                    if (m.getName().equals(method) && armed.compareAndSet(true, false))
                        return Futures.errored(new RuntimeException("injected failure of " + method));
                    try {
                        return m.invoke(target, a);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        ContentAddressedStorage blocks = (ContentAddressedStorage) wrap.apply(ContentAddressedStorage.class, ((BufferedStorage) base.dhtClient).target());
        return NetworkAccess.buildBuffered(blocks, base.batCave, base.coreNode, (Account) wrap.apply(Account.class, base.account),
                base.mutable, 0, base.social, base.instanceAdmin, base.spaceUsage, base.serverMessager,
                (IdentityRouting) wrap.apply(IdentityRouting.class, base.identityRouting),
                base.hasher, base.usernames, false, false);
    }

    @Test
    public void aFullRecoveryThatCantReplaceEveryKeyChangesNothingAndCanBeRunAgain() throws Exception {
        String username = "refused" + (System.currentTimeMillis() % 100_000);
        String key = "abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident";
        UserContext user = UserContext.signUp(username, "first-password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        byte[] data = "keep me".getBytes();
        user.getUserRoot().join().uploadOrReplaceFile("a.txt", AsyncReader.build(data), data.length,
                user.network, crypto, () -> false, l -> {}).join();
        Assert.assertTrue(user.commitRecoveryKey(key).join());
        PublicKeyHash home = user.getUserRoot().join().writer();

        // the commit that writes the home's new tree is refused, as when the drive is near its quota
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        NetworkAccess net = failing(Builder.buildLocalJavaNetworkAccess(port).join(), "bulkCommit", armed);
        Assert.assertTrue(failed(() -> UserContext.recoverAccount(username, key, "new-password",
                "zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist", true, net, crypto, s -> {
                    if (s.startsWith("Replacing every key"))
                        armed.set(true);
                }).join()));
        Assert.assertFalse("the rotation's commit was the one refused", armed.get());

        UserContext after = UserContext.signIn(username, "new-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        Assert.assertEquals("the home is the one from before", home, after.getUserRoot().join().writer());
        UserTests.checkFileContents(data, after.getByPath(PathUtil.get(username, "a.txt")).join().get(), after);
        PublicKeyHash owner = after.signer.publicKeyHash;
        Set<PublicKeyHash> owned = WriterData.getWriterData(owner, owner, after.network.mutable, after.network.dhtClient).join()
                .props.get().directOwnedKeys(owner, after.network.dhtClient, crypto.hasher).join();
        Assert.assertTrue("the home keeps its writer", owned.contains(home));

        UserContext finished = after.rotateAllKeys("new-password", s -> {}).join();
        Assert.assertNotEquals(home, finished.getUserRoot().join().writer());
        UserTests.checkFileContents(data, finished.getByPath(PathUtil.get(username, "a.txt")).join().get(), finished);
    }

    @Test
    public void aFullRecoveryStoppedBeforeItsCopyIsStoredFinishesPastAThiefsCopies() throws Exception {
        String username = "copies" + (System.currentTimeMillis() % 100_000);
        String key = "abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident";
        String newKey = "zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist";
        UserContext user = UserContext.signUp(username, "first-password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        byte[] data = "keep me".getBytes();
        user.getUserRoot().join().uploadOrReplaceFile("a.txt", AsyncReader.build(data), data.length,
                user.network, crypto, () -> false, l -> {}).join();
        Assert.assertTrue(user.commitRecoveryKey(key).join());
        PublicKeyHash owner = user.signer.publicKeyHash;
        PublicKeyHash oldHome = user.getUserRoot().join().writer();

        // a thief with the password uses up the day's copies
        PublicBoxingKey recoveryPub = user.network.identityRouting.status(owner).join().recoveryKey.get();
        byte[] junk = user.signer.secret.signMessage(RecoveryCopy.build(new UserStaticData.EntryPoints(1, List.of(), Optional.empty(),
                Optional.of(BoxingKeyPair.randomHybrid(crypto).join())), recoveryPub, crypto).join().serialize(), SigningDomain.RECOVERY_COPY).join();
        while (! failed(() -> user.network.identityRouting.addRecoveryCopy(owner, junk).join()));

        // the copy naming the new home is refused once
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        NetworkAccess net = failing(Builder.buildLocalJavaNetworkAccess(port).join(), "addRecoveryCopy", armed);
        Assert.assertTrue(failed(() -> UserContext.recoverAccount(username, key, "new-password", newKey, true, net, crypto, s -> {
                    if (s.startsWith("Replacing every key"))
                        armed.set(true);
                }).join()));
        Assert.assertFalse(armed.get());

        UserContext after = UserContext.signIn(username, "new-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        Assert.assertEquals(UserContext.SECURE_CLEANUP, after.securingStage());
        UserContext resumed = after.continueSecuringAccount("new-password", s -> {}).join();
        Assert.assertEquals(UserContext.SECURE_CONTACTS, resumed.securingStage());
        PublicKeyHash newHome = resumed.getUserRoot().join().writer();
        Assert.assertNotEquals(oldHome, newHome);
        Set<PublicKeyHash> owned = WriterData.getWriterData(owner, owner, resumed.network.mutable, resumed.network.dhtClient).join()
                .props.get().directOwnedKeys(owner, resumed.network.dhtClient, crypto.hasher).join();
        Assert.assertEquals("the old home's writer is taken away on resuming", Set.of(newHome), owned);

        // the new recovery key finds the new home
        UserContext again = UserContext.recoverAccount(username, newKey, "third-password",
                "cabin-cable-cactus-cage-cake-call-calm-camera-camp-canal-cancel-candy", false,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto, s -> {}).join();
        Assert.assertEquals(newHome, again.getUserRoot().join().writer());
        UserTests.checkFileContents(data, again.getByPath(PathUtil.get(username, "a.txt")).join().get(), again);
    }

    @Test
    public void aRecoveryStoppedAfterTheRotationFinishesWhenRunAgain() throws Exception {
        String username = "stopped" + (System.currentTimeMillis() % 100_000);
        String key = "abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident";
        String newKey = "zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist";
        UserContext user = UserContext.signUp(username, "first-password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        byte[] data = "keep me".getBytes();
        user.getUserRoot().join().uploadOrReplaceFile("a.txt", AsyncReader.build(data), data.length,
                user.network, crypto, () -> false, l -> {}).join();
        Assert.assertTrue(user.commitRecoveryKey(key).join());

        NetworkAccess net = failing(Builder.buildLocalJavaNetworkAccess(port).join(), "setLoginData", new java.util.concurrent.atomic.AtomicBoolean(true));
        Assert.assertTrue(failed(() -> UserContext.recoverAccount(username, key, "new-password", newKey, false, net, crypto, s -> {}).join()));

        // pressed again with the same fields
        UserContext recovered = UserContext.recoverAccount(username, key, "new-password", newKey, false,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto, s -> {}).join();
        UserTests.checkFileContents(data, recovered.getByPath(PathUtil.get(username, "a.txt")).join().get(), recovered);
        UserContext again = UserContext.signIn(username, "new-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        UserTests.checkFileContents(data, again.getByPath(PathUtil.get(username, "a.txt")).join().get(), again);
    }

    @Test
    public void aFullRecoveryReachesAFriendWhoMovedToANewIdentity() throws Exception {
        String suffix = "" + (System.currentTimeMillis() % 100_000);
        String name = "moved" + suffix, friendName = "movedf" + suffix;
        String key = "abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident";
        boolean hybridBefore = SigningKeyPair.HYBRID_WRITERS;
        try {
            // made the old way, as every existing account was
            SigningKeyPair.SLHDSA_IDENTITIES = false;
            SigningKeyPair.HYBRID_WRITERS = false;
            UserContext user = UserContext.signUp(name, "first-password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
            UserContext friend = UserContext.signUp(friendName, "friend-password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
            PeergosNetworkUtils.friendBetweenGroups(List.of(user), List.of(friend));
            byte[] data = "shared with a friend".getBytes();
            user.getUserRoot().join().uploadOrReplaceFile("a.txt", AsyncReader.build(data), data.length,
                    user.network, crypto, () -> false, l -> {}).join();
            Path shared = PathUtil.get(name, "a.txt");
            user.shareReadAccessWith(shared, Set.of(friendName)).join();

            // both move to new identities at their next sign ins, the owner first, so it saw the friend's first one
            SigningKeyPair.SLHDSA_IDENTITIES = true;
            SigningKeyPair.HYBRID_WRITERS = true;
            UserContext upgraded = null;
            for (int i = 0; i < 3; i++)
                upgraded = UserContext.signIn(name, "first-password", UserTests::noMfa, Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
            for (int i = 0; i < 2; i++)
                UserContext.signIn(friendName, "friend-password", UserTests::noMfa, Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
            Assert.assertFalse(upgraded.signer.publicKeyHash.isEd25519());
            Assert.assertTrue(upgraded.commitRecoveryKey(key).join());

            UserContext recovered = UserContext.recoverAccount(name, key, "new-password",
                    "zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist", true,
                    Builder.buildLocalJavaNetworkAccess(port).join(), crypto, s -> {}).join();
            recovered.finishSecuringAccount("new-password", List.of(), s -> {}).join();

            UserContext f = UserContext.signIn(friendName, "friend-password", UserTests::noMfa, Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
            f.processFollowRequests().join();
            UserContext friendLater = UserContext.signIn(friendName, "friend-password", UserTests::noMfa,
                    Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
            Optional<FileWrapper> seen = friendLater.getByPath(shared).orTimeout(60, TimeUnit.SECONDS).join();
            Assert.assertTrue("the friend takes our new sharing directory", seen.isPresent());
            UserTests.checkFileContents(data, seen.get(), friendLater);
        } finally {
            SigningKeyPair.SLHDSA_IDENTITIES = true;
            SigningKeyPair.HYBRID_WRITERS = hybridBefore;
        }
    }

    @Test
    public void aFullRecoveryKeepsOnlyThePeergosAccountsPkiKeyOfItsNamedKeys() {
        PublicKeyHash pki = ContentAddressedStorage.hashKey(SigningKeyPair.random(crypto.random, crypto.signer).publicSigningKey);
        Assert.assertTrue(UserContext.keepsNamedKey("peergos", "pki", pki, Set.of()));
        Assert.assertFalse("anyone else's is a thief's to have added", UserContext.keepsNamedKey("alice", "pki", pki, Set.of()));
        Assert.assertFalse(UserContext.keepsNamedKey("peergos", "x", pki, Set.of()));
        Assert.assertTrue(UserContext.keepsNamedKey("alice", "x", pki, Set.of(pki)));
    }

    @Test
    public void friendLinksVerifyAgainstTheNewKeyAfterRecovery() throws Exception {
        String username = "relink" + (System.currentTimeMillis() % 100_000);
        String recoveryKey = "abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident";
        UserContext user = UserContext.signUp(username, "password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        Assert.assertTrue(user.commitRecoveryKey(recoveryKey).join());
        FriendLink link = user.createFriendLink("", Optional.empty(), 0).join();

        FriendLinkBundle.Signed before = user.network.social.getFriendLinkBundle(link.identity, link.linkId).join().get();
        UserContext recovered = UserContext.recoverAccount(username, recoveryKey, "new-password", "zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist",
                false, Builder.buildLocalJavaNetworkAccess(port).join(), crypto, s -> {}).join();
        FriendLinkBundle.Signed after = recovered.network.social.getFriendLinkBundle(link.identity, link.linkId).join().get();
        PublicSigningKey current = recovered.network.dhtClient.getSigningKey(link.identity, link.identity).join().get();
        Assert.assertFalse(before.isSignedBy(current).join());
        Assert.assertTrue("recovery signs the bundle again with the new key", after.isSignedBy(current).join());
        Assert.assertTrue("signing again with nothing changed is harmless", recovered.resignFriendLinks().join());
        UserContext bob = UserContext.signUp("relinkb" + (System.currentTimeMillis() % 100_000), "password", "",
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        FriendLinkBundle bundle = bob.fetchFriendLink(link.toLink()).join();
        Assert.assertEquals(user.signer.publicKeyHash, bundle.identity);
        Assert.assertTrue(bob.sendFollowRequestToLink(link.toLink()).join());
    }

    @Test
    public void aContactWhoCouldntBeToldOurNewKeysIsToldAtTheNextLogin() throws Exception {
        String suffix = "" + (System.currentTimeMillis() % 100_000);
        String username = "untold" + suffix, password = "first-password";
        String recoveryKey = "abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident";
        UserContext user = UserContext.signUp(username, password, "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        UserContext friend = UserContext.signUp("unreached" + suffix, "friend-password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        PeergosNetworkUtils.friendBetweenGroups(List.of(user), List.of(friend));
        Assert.assertTrue(user.commitRecoveryKey(recoveryKey).join());

        PublicKeyHash unreached = friend.signer.publicKeyHash;
        java.util.concurrent.atomic.AtomicBoolean down = new java.util.concurrent.atomic.AtomicBoolean(true);
        NetworkAccess base = Builder.buildLocalJavaNetworkAccess(port).join();
        SocialNetwork social = (SocialNetwork) java.lang.reflect.Proxy.newProxyInstance(SocialNetwork.class.getClassLoader(),
                new Class[]{SocialNetwork.class}, (proxy, m, a) -> {
                    if (m.getName().equals("sendFollowRequest") && a[0].equals(unreached) && down.get())
                        return Futures.errored(new RuntimeException("their server is down"));
                    try {
                        return m.invoke(base.social, a);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        NetworkAccess net = NetworkAccess.buildBuffered(((BufferedStorage) base.dhtClient).target(), base.batCave, base.coreNode,
                base.account, base.mutable, 0, social, base.instanceAdmin, base.spaceUsage, base.serverMessager,
                base.identityRouting, base.hasher, base.usernames, false, false);
        UserContext recovered = UserContext.recoverAccount(username, recoveryKey, "new-password",
                "zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist", true, net, crypto, s -> {}).join();
        recovered = recovered.finishSecuringAccount("new-password", List.of(), s -> {}).join();
        Assert.assertEquals(Set.of(friend.username), recovered.getFriendLinkStore().join().untold);

        down.set(false);
        UserContext again = UserContext.signIn(username, "new-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        again.offerBackChannels().join();
        Assert.assertTrue("told at the next login", again.getFriendLinkStore().join().untold.isEmpty());
        UserContext friendAgain = UserContext.signIn(friend.username, "friend-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        friendAgain.processFollowRequests().join();
        Assert.assertEquals("the friend's way back to us is our reply link's new keypair",
                again.getFriendLinkStore().join().replyLinkFor(unreached).get().boxer.publicBoxingKey,
                friendAgain.getFriendLinkStore().join().backChannel(again.signer.publicKeyHash).get().boxer);
    }

    @Test
    public void aRecoveryAfterAStolenPasswordLocksTheThiefOutAndKeepsFriendsShares() throws Exception {
        String suffix = "" + (System.currentTimeMillis() % 100_000);
        String username = "stolen" + suffix, password = "first-password";
        String recoveryKey = "abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident";
        UserContext user = UserContext.signUp(username, password, "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        UserContext friend = UserContext.signUp("friend" + suffix, "friend-password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        PeergosNetworkUtils.friendBetweenGroups(List.of(user), List.of(friend));
        UserContext follower = UserContext.signUp("follower" + suffix, "follower-password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        follower.sendInitialFollowRequest(username).join();
        for (FollowRequestWithCipherText req : user.processFollowRequests().join())
            user.sendReplyFollowRequest(req, true, false).join();
        follower.processFollowRequests().join();
        user.getUserRoot().join().mkdir("docs", user.network, false, user.mirrorBatId(), crypto).join();
        byte[] data = "shared with a friend".getBytes();
        user.getByPath(PathUtil.get(username, "docs")).join().get().uploadOrReplaceFile("a.txt", AsyncReader.build(data), data.length,
                user.network, crypto, () -> false, l -> {}).join();
        Path shared = PathUtil.get(username, "docs", "a.txt");
        user.shareReadAccessWith(shared, Set.of(friend.username, follower.username)).join();
        FriendLink link = user.createFriendLink("anyone", Optional.empty(), 0).join();
        PublicBoxingKey oldLinkKey = friend.fetchFriendLink(link.toLink()).join().boxer;
        LinkProperties ownersLink = user.createSecretLink(shared.toString(), false, Optional.empty(), "", "", false).join();
        Assert.assertTrue(user.commitRecoveryKey(recoveryKey).join());

        UserContext thief = UserContext.signIn(username, password, UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        FileWrapper thiefsHome = thief.getUserRoot().join();
        // links and shares a thief makes for themselves, which a recovery mustn't make again for them
        String thiefsLink = thief.createSecretLink(PathUtil.get(username, "docs").toString(), false, Optional.empty(), "", "", false)
                .join().toLinkString(thief.signer.publicKeyHash);
        String copiedLink = ownersLink.toLinkString(thief.signer.publicKeyHash);
        UserContext mallory = UserContext.signUp("mallory" + suffix, "mallory-password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        PeergosNetworkUtils.friendBetweenGroups(List.of(thief), List.of(mallory));
        thief.shareReadAccessWith(PathUtil.get(username, "docs"), Set.of(mallory.username)).join();

        // the thief gives the identity a writer of their own, and plants a recovery copy naming a folder inside the
        // home as a root, and a root in their own space
        PublicKeyHash owner = thief.signer.publicKeyHash;
        SigningPrivateKeyAndPublicHash thiefsWriter = thief.network.synchronizer.applyComplexComputation(owner, thief.signer,
                (v, c) -> CryptreeNode.initAndAuthoriseSigner(owner, thief.signer, SigningKeyPair.randomWriter(crypto), thief.network, v, c))
                .join().right;
        UserContext thiefsOwn = UserContext.signUp("thiefsown" + suffix, "thief-password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        List<EntryPoint> plantedEntries = List.of(
                new EntryPoint(thief.getByPath(PathUtil.get(username, "docs")).join().get().writableFilePointer(), username),
                new EntryPoint(thiefsOwn.getUserRoot().join().writableFilePointer(), thiefsOwn.username));
        UserStaticData.EntryPoints plantedLogin = new UserStaticData.EntryPoints(2, plantedEntries, Optional.empty(),
                Optional.of(BoxingKeyPair.randomHybrid(crypto).join()));
        PublicBoxingKey recoveryPub = thief.network.identityRouting.status(owner).join().recoveryKey.get();
        RecoveryCopy plantedCopy = RecoveryCopy.build(plantedLogin, recoveryPub, crypto).join();
        Assert.assertTrue(thief.network.identityRouting.addRecoveryCopy(owner,
                thief.signer.secret.signMessage(plantedCopy.serialize(), SigningDomain.RECOVERY_COPY).join()).join());

        UserContext recovered = UserContext.recoverAccount(username, recoveryKey, "new-password",
                "zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist", true,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto, s -> {}).join();
        Assert.assertNotEquals(thiefsHome.writer(), recovered.getUserRoot().join().writer());
        UserTests.checkFileContents(data, recovered.getByPath(shared).join().get(), recovered);
        CommittedWriterData identityData = WriterData.getWriterData(owner, owner, recovered.network.mutable, recovered.network.dhtClient).join();
        Set<PublicKeyHash> owned = identityData.props.get().directOwnedKeys(owner, recovered.network.dhtClient, crypto.hasher).join();
        Assert.assertFalse("the thief's writer is taken away", owned.contains(thiefsWriter.publicKeyHash));
        Assert.assertEquals("only the new home's writer is the identity's", Set.of(recovered.getUserRoot().join().writer()), owned);
        Assert.assertTrue("a root in the thief's space isn't restored", recovered.getByPath(PathUtil.get(thiefsOwn.username)).join().isEmpty());

        Assert.assertEquals("the owner chooses which contacts to keep before anything is sent", UserContext.SECURE_CONTACTS, recovered.securingStage());
        List<String> contacts = recovered.recoveryContacts().join();
        Assert.assertTrue(contacts.containsAll(List.of(friend.username, follower.username, mallory.username)));
        recovered = recovered.finishSecuringAccount("new-password", List.of(mallory.username), s -> {}).join();
        Assert.assertEquals(0, recovered.securingStage());
        byte[] after = "written after the recovery".getBytes();
        recovered.getByPath(PathUtil.get(username, "docs")).join().get().uploadOrReplaceFile("after.txt", AsyncReader.build(after),
                after.length, recovered.network, crypto, () -> false, l -> {}).join();
        for (String old : List.of(thiefsLink, copiedLink))
            Assert.assertTrue("a link from before opens nothing", failed(() -> {
                UserContext viewer = UserContext.fromSecretLinkV2(old, () -> Futures.of(""), Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
                if (viewer.getByPath(PathUtil.get(username, "docs", "after.txt")).join().isEmpty()
                        && viewer.getByPath(shared).join().isEmpty())
                    throw new IllegalStateException("nothing there");
            }));
        List<SecretLinkSummary> links = recovered.getAllSecretLinks().join();
        Assert.assertTrue("the owner's link is made again, with a new address", links.stream()
                .anyMatch(l -> l.paths()[0].equals(shared.toString()) && l.props.label != ownersLink.label));
        SecretLinkSummary renewed = links.stream().filter(l -> l.paths()[0].equals(shared.toString())).findFirst().get();
        UserContext viewer = UserContext.fromSecretLinkV2(renewed.props.toLinkString(owner), () -> Futures.of(""),
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        UserTests.checkFileContents(data, viewer.getByPath(shared).join().get(), viewer);
        UserContext malloryAgain = UserContext.signIn(mallory.username, "mallory-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        malloryAgain.processFollowRequests().join();
        Assert.assertTrue("a contact the owner removed reads nothing new",
                malloryAgain.getByPath(PathUtil.get(username, "docs", "after.txt")).join().isEmpty());

        byte[] planted = "the thief's".getBytes();
        boolean wrote = ! failed(() -> thiefsHome.uploadOrReplaceFile("planted.txt", AsyncReader.build(planted), planted.length,
                thief.network, crypto, () -> false, l -> {}).join());
        UserContext again = UserContext.signIn(username, "new-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        Assert.assertFalse("the thief can't write to the home", wrote);
        Assert.assertTrue(again.getByPath(PathUtil.get(username, "planted.txt")).join().isEmpty());

        UserContext friendAgain = UserContext.signIn(friend.username, "friend-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        Assert.assertTrue("not a request to answer", friendAgain.processFollowRequests().join().isEmpty());
        Assert.assertTrue(again.processFollowRequests().join().isEmpty());
        Assert.assertTrue("still friends", again.getSocialState().join().getFriends().contains(friend.username));
        Assert.assertEquals("the friend's way back to us is our reply link's new keypair",
                again.getFriendLinkStore().join().replyLinkFor(friend.signer.publicKeyHash).get().boxer.publicBoxingKey,
                friendAgain.getFriendLinkStore().join().backChannel(again.signer.publicKeyHash).get().boxer);

        Assert.assertNotEquals("the link's keypair is new", oldLinkKey, friendAgain.fetchFriendLink(link.toLink()).join().boxer);
        UserContext newcomer = UserContext.signUp("newcomer" + suffix, "newcomer-password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        Assert.assertTrue(newcomer.sendFollowRequestToLink(link.toLink()).join());
        Assert.assertEquals("a request to the link reads with its new key", 1, again.processFollowRequests().join().size());

        UserContext friendLater = UserContext.signIn(friend.username, "friend-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        Optional<FileWrapper> seen = friendLater.getByPath(shared).join();
        Assert.assertTrue("the friend takes our new sharing directory", seen.isPresent());
        UserTests.checkFileContents(data, seen.get(), friendLater);

        UserContext followerAgain = UserContext.signIn(follower.username, "follower-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        Assert.assertTrue("nothing for a follower to answer", followerAgain.processFollowRequests().join().isEmpty());
        UserContext followerLater = UserContext.signIn(follower.username, "follower-password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        Optional<FileWrapper> followerSees = followerLater.getByPath(shared).join();
        Assert.assertTrue("a follower who isn't a friend takes our new sharing directory too", followerSees.isPresent());
        UserTests.checkFileContents(data, followerSees.get(), followerLater);
    }

    @Test
    public void aRetriedCommitIsTakenAndADifferentKeyIsRefused() throws Exception {
        String username = "retry" + (System.currentTimeMillis() % 100_000);
        String recoveryKey = "abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident";
        UserContext user = UserContext.signUp(username, "password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        Assert.assertTrue("a key of 7 words is too short", failed(() -> user.commitRecoveryKey("abandon-ability-able-about-above-absent-absorb").join()));
        Assert.assertTrue(user.commitRecoveryKey(recoveryKey).join());
        Assert.assertTrue("a retry signs a new record for the same keys", user.commitRecoveryKey(recoveryKey).join());
        Assert.assertTrue(failed(() -> user.commitRecoveryKey("zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist").join()));
        UserContext.recoverAccount(username, recoveryKey, "new-password", "zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist",
                false, Builder.buildLocalJavaNetworkAccess(port).join(), crypto, s -> {}).join();
    }

    @Test
    public void aCommitWithoutTheIdentitysSignatureStoresNothing() throws Exception {
        String username = "forged" + (System.currentTimeMillis() % 100_000);
        NetworkAccess net = Builder.buildLocalJavaNetworkAccess(port).join();
        UserContext user = UserContext.signUp(username, "password", "", net, crypto).join();
        PublicKeyHash identity = user.signer.publicKeyHash;
        PublicSigningKey pub = net.dhtClient.getSigningKey(identity, identity).join().get();
        Multihash home = net.identityRouting.status(identity).join().server.get();
        Random r = new Random(5);
        BoxingKeyPair any = BoxingKeyPair.randomCurve25519(crypto.random, crypto.boxer);
        RecoveryCopy junk = RecoveryCopy.build(new UserStaticData.EntryPoints(1, List.of(), Optional.empty(), Optional.empty()),
                any.publicBoxingKey, crypto).join();
        for (int i = 0; i < 25; i++) {
            byte[] next = new byte[32], sig = new byte[peergos.shared.crypto.asymmetric.slhdsa.Slhdsa.SIGNATURE_BYTES];
            r.nextBytes(next);
            r.nextBytes(sig);
            IdentityInception forged = new IdentityInception(pub, List.of(home), next, sig, Optional.empty());
            Assert.assertTrue(failed(() -> net.identityRouting.commit(forged,
                    RecoveryCopy.WrappedKey.wrap(any, SymmetricKey.random()), junk).join()));
        }

        String recoveryKey = "abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident";
        Assert.assertTrue(user.commitRecoveryKey(recoveryKey).join());
        RecoveryKey derived = RecoveryKey.derive(recoveryKey, identity, crypto).join();
        byte[] request = derived.nextIdentity.secretSigningKey.signMessage(
                new IdentityRouting.RecoveryRequest(identity, System.currentTimeMillis()).serialize(), SigningDomain.RECOVERY_REQUEST).join();
        IdentityRouting.RecoveryData data = net.identityRouting.recoveryData(identity, derived.nextIdentity.publicSigningKey, request).join();
        Assert.assertEquals("only the owner's copy", 1, data.copies.size());
        RecoveryCopy own = RecoveryCopy.build(new UserStaticData.EntryPoints(1, List.of(), Optional.empty(), Optional.empty()),
                data.wrapped.publicKey, crypto).join();
        Assert.assertTrue(net.identityRouting.addRecoveryCopy(identity,
                user.signer.secret.signMessage(own.serialize(), SigningDomain.RECOVERY_COPY).join()).join());
    }

    @Test
    public void concurrentCommitsOfDifferentKeysLeaveOneThatRecovers() throws Exception {
        String username = "race" + (System.currentTimeMillis() % 100_000);
        UserContext a = UserContext.signUp(username, "password", "", Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        UserContext b = UserContext.signIn(username, "password", UserTests::noMfa,
                Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
        List<String> keys = List.of("abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident", "zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist");
        List<CompletableFuture<Boolean>> commits = List.of(a.commitRecoveryKey(keys.get(0)), b.commitRecoveryKey(keys.get(1)));
        List<String> won = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            int j = i;
            if (! failed(() -> commits.get(j).join()))
                won.add(keys.get(i));
        }
        Assert.assertEquals(1, won.size());
        String lost = keys.stream().filter(k -> ! won.contains(k)).findFirst().get();
        Assert.assertTrue(failed(() -> UserContext.recoverAccount(username, lost, "x", won.get(0),
                false, Builder.buildLocalJavaNetworkAccess(port).join(), crypto, s -> {}).join()));
        UserContext.recoverAccount(username, won.get(0), "new-password", lost,
                false, Builder.buildLocalJavaNetworkAccess(port).join(), crypto, s -> {}).join();
    }

    private static String failure(Runnable r) {
        try {
            r.run();
            return null;
        } catch (Exception e) {
            Throwable t = e;
            while (t.getCause() != null)
                t = t.getCause();
            return t.getMessage() == null ? t.toString() : t.getMessage();
        }
    }

    private static boolean failed(Runnable r) {
        try {
            r.run();
            return false;
        } catch (Exception e) {
            return true;
        }
    }
}
