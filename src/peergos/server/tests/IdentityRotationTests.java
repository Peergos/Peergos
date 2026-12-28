package peergos.server.tests;

import org.junit.*;
import java.time.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.login.*;
import peergos.shared.mutable.*;
import peergos.shared.social.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** An account with an Ed25519 identity replaces it with an SLH-DSA one at login */
public class IdentityRotationTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("useIPFS", "false");
    private static NetworkAccess network;
    private static UserService service;
    private static ServerProcesses processes;
    private static final Random random = new Random(59);
    private static boolean before;

    @BeforeClass
    public static void init() {
        before = SigningKeyPair.SLHDSA_IDENTITIES;
        processes = Main.PKI_INIT.main(args);
        service = processes.localApi;
        network = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    @After
    public void reset() {
        SigningKeyPair.SLHDSA_IDENTITIES = before;
    }

    private static UserContext signIn(String username, String password, boolean slh) {
        SigningKeyPair.SLHDSA_IDENTITIES = slh;
        return UserContext.signIn(username, password, UserTests::noMfa, network.clear(), crypto).join();
    }

    private static PublicSigningKey.Type identityType(UserContext user) {
        return network.dhtClient.getSigningKey(user.signer.publicKeyHash, user.signer.publicKeyHash).join().get().type();
    }

    private static PublicKeyHash chainTail(String username) {
        List<UserPublicKeyLink> chain = network.coreNode.getChain(username).join();
        return chain.get(chain.size() - 1).owner;
    }

    @Test
    public void aRotationThePkiRefusesForWantOfAnApprovalSaysSo() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        Assert.assertEquals("", user.identityUpgradeProblem());
        // this network has no routing endpoint, so no approval
        processes.pki.get().requireRotationApprovals(true);
        try {
            UserContext refused = signIn(username, password, true);
            Assert.assertEquals(PublicSigningKey.Type.Ed25519, identityType(refused));
            Assert.assertTrue(refused.identityUpgradeProblem().contains("until your server is updated"));
        } finally {
            processes.pki.get().requireRotationApprovals(false);
        }
        UserContext rotated = signIn(username, password, true);
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, identityType(rotated));
        Assert.assertEquals("", rotated.identityUpgradeProblem());
    }

    @Test
    public void anEd25519IdentityIsReplacedAtLogin() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        Assert.assertEquals(PublicSigningKey.Type.Ed25519, identityType(user));
        byte[] data = upload(user, "a.bin");
        Path file = PathUtil.get(username, "a.bin");

        String friendPassword = generatePassword();
        UserContext friend = ensureSignedUp(generateUsername(random), friendPassword, network.clear(), crypto);
        friendBetweenGroups(List.of(user), List.of(friend));
        user.shareReadAccessWith(file, Set.of(friend.username)).join();
        String link = user.createSecretLink("/" + file, false, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(user.signer.publicKeyHash);

        UserContext rotated = signIn(username, password, true);
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, identityType(rotated));
        Assert.assertEquals(rotated.signer.publicKeyHash, chainTail(username));
        Assert.assertFalse(rotated.needsIdentityRotation());
        assertWorks(rotated, file, data);

        // what was shared before still reaches its readers
        UserContext friendAgain = signIn(friend.username, friendPassword, true);
        Assert.assertArrayEquals(data, read(friendAgain, file));
        UserContext viewer = UserContext.fromSecretLinkV2(link, () -> Futures.of(""), network.clear(), crypto).join();
        Assert.assertArrayEquals(data, read(viewer, file));

        // and the account goes on as any other
        String newPassword = generatePassword();
        rotated.changePassword(password, newPassword, UserTests::noMfa).join();
        UserContext afterChange = signIn(username, newPassword, true);
        Assert.assertEquals(rotated.signer.publicKeyHash, afterChange.signer.publicKeyHash);
        assertWorks(afterChange, file, data);
        byte[] later = upload(afterChange, "b.bin");
        Path laterFile = PathUtil.get(username, "b.bin");

        // shares and links made after the rotation
        afterChange.shareReadAccessWith(laterFile, Set.of(friend.username)).join();
        Assert.assertArrayEquals(later, read(signIn(friend.username, friendPassword, true), laterFile));
        String laterLink = afterChange.createSecretLink("/" + laterFile, false, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(afterChange.signer.publicKeyHash);
        Assert.assertArrayEquals(later, read(UserContext.fromSecretLinkV2(laterLink, () -> Futures.of(""), network.clear(), crypto).join(), laterFile));
    }

    @Test
    public void aFriendLinkFromBeforeTheRotationStillWorks() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        FriendLink link = user.createFriendLink("from before", Optional.empty(), 0).join();

        UserContext rotated = signIn(username, password, true);
        Assert.assertNotEquals(user.signer.publicKeyHash, rotated.signer.publicKeyHash);

        UserContext contact = ensureSignedUp(generateUsername(random), generatePassword(), network.clear(), crypto);
        FriendLinkBundle bundle = contact.fetchFriendLink(link.toLink()).join();
        Assert.assertEquals("the link leads to the new identity", rotated.signer.publicKeyHash, bundle.identity);
        Assert.assertTrue(contact.sendFollowRequestToLink(link.toLink()).join());
        Assert.assertEquals(1, rotated.processFollowRequests().join().size());
    }

    /** GC protects an open write recorded under the new identity, though it reaches the old one through the usage
     *  store: it looks under every identity the user has had */
    @Test
    public void gcProtectsAnOpenWriteUnderTheNewIdentity() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        PublicKeyHash oldId = ensureSignedUp(username, password, network.clear(), crypto).signer.publicKeyHash;
        SigningPrivateKeyAndPublicHash newId = signIn(username, password, true).signer;
        Assert.assertNotEquals(oldId, newId.publicKeyHash);
        PublicKeyHash owner = newId.publicKeyHash;

        TransactionId open = service.storage.startTransaction(owner).join();
        Cid inFlight = service.storage.putRawBatch(owner, newId, List.of(crypto.random.randomBytes(1000)), open, x -> {}, crypto.hasher)
                .join().get(0);

        service.gc.collect(x -> Futures.of(true));

        Assert.assertTrue("an open write's block is kept", present(owner, inFlight));
        service.storage.closeTransaction(owner, open).join();
    }

    private static boolean present(PublicKeyHash owner, Cid block) {
        try {
            return service.storage.getRaw(owner, block, Optional.empty()).join().isPresent();
        } catch (Exception absent) {
            return false;
        }
    }

    /** With hybrid writers too, the identity moves first, so the writers' move sends our shares again under it */
    @Test
    public void theHybridWriterMoveFollowsTheNewIdentity() {
        boolean hybridBefore = SigningKeyPair.HYBRID_WRITERS;
        try {
            SigningKeyPair.HYBRID_WRITERS = false;
            SigningKeyPair.SLHDSA_IDENTITIES = false;
            String username = generateUsername(random), password = generatePassword();
            UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
            byte[] data = upload(user, "a.bin");
            Path file = PathUtil.get(username, "a.bin");
            String friendPassword = generatePassword();
            UserContext friend = ensureSignedUp(generateUsername(random), friendPassword, network.clear(), crypto);
            friendBetweenGroups(List.of(user), List.of(friend));
            user.shareReadAccessWith(file, Set.of(friend.username)).join();
            Assert.assertTrue(user.getUserRoot().join().writer().isEd25519());

            SigningKeyPair.HYBRID_WRITERS = true;
            UserContext moved = signIn(username, password, true);
            Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, identityType(moved));
            Assert.assertFalse(moved.getUserRoot().join().writer().isEd25519());
            Assert.assertEquals(moved.signer.publicKeyHash, moved.getUserRoot().join().getPointer().capability.owner);
            assertWorks(moved, file, data);

            FileWrapper shared = signIn(friend.username, friendPassword, true).getByPath(file).join().get();
            Assert.assertEquals(moved.signer.publicKeyHash, shared.getPointer().capability.owner);
            Assert.assertFalse(shared.writer().isEd25519());
        } finally {
            SigningKeyPair.HYBRID_WRITERS = hybridBefore;
        }
    }

    /** Once Ed25519 is broken anyone can sign as the old identity, so its pointer is frozen */
    @Test
    public void aSupersededIdentitysPointerIsFrozen() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        SigningPrivateKeyAndPublicHash old = user.signer;
        Assert.assertTrue("an identity can write its pointer", rewrite(old));

        UserContext rotated = signIn(username, password, true);
        Assert.assertNotEquals(old.publicKeyHash, rotated.signer.publicKeyHash);
        Assert.assertFalse("a superseded identity can't", rewrite(old));
        Assert.assertTrue("its successor can", rewrite(rotated.signer));
    }

    /** Write an identity's pointer, at its WriterData with a new login salt, then back */
    private static boolean rewrite(SigningPrivateKeyAndPublicHash identity) {
        PublicKeyHash key = identity.publicKeyHash;
        try {
            PointerUpdate current = service.mutable.getPointerTarget(key, key, service.storage).join();
            WriterData changed = WriterData.getWriterData(key, key, service.mutable, service.storage).join().props.get()
                    .withAlgorithm(SecretGenerationAlgorithm.getDefault(crypto.random));
            Cid target = IpfsTransaction.call(key, tid -> service.storage.put(key, identity, changed.serialize(), crypto.hasher, tid),
                    service.storage).join();
            PointerUpdate next = new PointerUpdate(current.updated, MaybeMultihash.of(target), PointerUpdate.increment(current.sequence));
            PointerUpdate back = new PointerUpdate(next.updated, current.updated, PointerUpdate.increment(next.sequence));
            return set(identity, next) && set(identity, back);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean set(SigningPrivateKeyAndPublicHash identity, PointerUpdate update) {
        byte[] signed = identity.secret.signMessage(update.serialize(), SigningDomain.POINTER).join();
        return service.mutable.setPointer(identity.publicKeyHash, identity.publicKeyHash, signed).join();
    }

    /** Stopped once our entry points hold the new identity, before anything else: the next login, even by a client
     *  that wouldn't start a rotation, uses the old identity the chain still names, and finishes */
    @Test
    public void aRotationStoppedPartWayIsFinished() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        byte[] data = upload(user, "a.bin");
        PublicKeyHash old = user.signer.publicKeyHash;

        SigningKeyPair next = SigningKeyPair.randomSlhdsa(crypto.random, crypto.slhdsa);
        SecretGenerationAlgorithm algorithm = WriterData.getWriterData(old, old, network.mutable, network.dhtClient)
                .join().props.get().generationAlgorithm.get();
        UserWithRoot credentials = UserUtil.generateUser(username, password, crypto, algorithm).join();
        PublicSigningKey loginPub = credentials.getUser().publicSigningKey;
        UserStaticData.EntryPoints entries = network.account.getLoginData(username, loginPub,
                        TimeLimitedClient.signNow(credentials.getUser().secretSigningKey).join(),
                        Optional.empty(), Optional.empty(), false, false, false)
                .join().resp.a().getData(credentials.getRoot());
        Assert.assertTrue(network.account.setLoginData(new LoginData(username,
                new UserStaticData(entries.rotatingTo(next), credentials.getRoot()), loginPub, Optional.empty()), user.signer, false).join());

        UserContext finished = signIn(username, password, false);
        PublicKeyHash nextHash = ContentAddressedStorage.hashKey(next.publicSigningKey);
        Assert.assertEquals(nextHash, finished.signer.publicKeyHash);
        Assert.assertEquals(nextHash, chainTail(username));
        Assert.assertFalse(finished.needsIdentityRotation());
        assertWorks(finished, PathUtil.get(username, "a.bin"), data);
    }

    /** Stopped once the old identity owns the new one and the new one has its WriterData, before the chain names it:
     *  the next login redoes those commits, which change nothing now, and finishes */
    @Test
    public void aRotationStoppedBeforeTheChainUpdateIsFinished() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        byte[] data = upload(user, "a.bin");
        PublicKeyHash old = user.signer.publicKeyHash;

        CoreNode refusing = (CoreNode) java.lang.reflect.Proxy.newProxyInstance(CoreNode.class.getClassLoader(), new Class[]{CoreNode.class},
                (proxy, m, a) -> {
                    if (m.getName().equals("updateChain"))
                        return Futures.errored(new IllegalStateException("Stopped"));
                    try {
                        return m.invoke(service.coreNode, a);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        NetworkAccess stopping = NetworkAccess.buildBuffered(service.storage, service.bats, refusing, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
        SigningKeyPair.SLHDSA_IDENTITIES = true;
        UserContext stopped = UserContext.signIn(username, password, UserTests::noMfa, stopping, crypto).join();
        Assert.assertEquals(old, stopped.signer.publicKeyHash);
        Assert.assertEquals(old, chainTail(username));
        Assert.assertTrue(entryPoints(username, password, old).previousIdentity.isPresent());

        UserContext finished = signIn(username, password, true);
        Assert.assertNotEquals(old, finished.signer.publicKeyHash);
        Assert.assertEquals(finished.signer.publicKeyHash, chainTail(username));
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, identityType(finished));
        Assert.assertFalse(finished.needsIdentityRotation());
        assertWorks(finished, PathUtil.get(username, "a.bin"), data);
    }

    /** Stopped once the chain names the new identity, before our entry points drop the old one: the next login signs
     *  as the new identity, and finishes */
    @Test
    public void aRotationStoppedAfterTheChainUpdateIsFinished() throws Exception {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        byte[] data = upload(user, "a.bin");
        PublicKeyHash old = user.signer.publicKeyHash;

        // the entry points can't be written by the new identity, which is the last step
        Account refusing = (Account) java.lang.reflect.Proxy.newProxyInstance(Account.class.getClassLoader(), new Class[]{Account.class},
                (proxy, m, a) -> {
                    if (m.getName().equals("setLoginData") && a[1] instanceof SigningPrivateKeyAndPublicHash
                            && ! ((SigningPrivateKeyAndPublicHash) a[1]).publicKeyHash.isEd25519())
                        return Futures.errored(new IllegalStateException("Stopped"));
                    try {
                        return m.invoke(service.account, a);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        NetworkAccess stopping = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, refusing,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
        SigningKeyPair.SLHDSA_IDENTITIES = true;
        UserContext stopped = UserContext.signIn(username, password, UserTests::noMfa, stopping, crypto).join();
        Assert.assertEquals("the stopped login goes on as the old identity", old, stopped.signer.publicKeyHash);
        PublicKeyHash next = chainTail(username);
        Assert.assertNotEquals(old, next);
        Assert.assertTrue(entryPoints(username, password, next).previousIdentity.isPresent());

        UserContext finished = signIn(username, password, false);
        Assert.assertEquals(next, finished.signer.publicKeyHash);
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, identityType(finished));
        Assert.assertFalse(finished.needsIdentityRotation());
        Assert.assertFalse(entryPoints(username, password, next).previousIdentity.isPresent());
        assertWorks(finished, PathUtil.get(username, "a.bin"), data);
    }

    /** An identity that owns more than its home's writer, as the peergos user owns the pki key, which every server
     *  finds through that identity, is left as it is: nothing is written for a rotation it couldn't finish */
    @Test
    public void anIdentityWithANamedKeyIsLeftAlone() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        SigningKeyPair pki = SigningKeyPair.random(crypto.random, crypto.signer);
        user.addNamedOwnedKeyAndCommit("pki", new SigningPrivateKeyAndPublicHash(
                ContentAddressedStorage.hashKey(pki.publicSigningKey), pki.secretSigningKey)).join();
        byte[] data = upload(user, "a.bin");

        UserContext again = signIn(username, password, true);
        Assert.assertEquals(user.signer.publicKeyHash, again.signer.publicKeyHash);
        Assert.assertEquals(user.signer.publicKeyHash, chainTail(username));
        Assert.assertFalse(entryPoints(username, password, user.signer.publicKeyHash).previousIdentity.isPresent());
        assertWorks(again, PathUtil.get(username, "a.bin"), data);
    }

    /** A legacy account's password change gives it a new identity, which is SLH-DSA */
    @Test
    public void aLegacyAccountsNewIdentityIsSlhdsa() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword(), newPassword = generatePassword();
        UserContext legacy = UserContext.signUpGeneral(username, password, "", Optional.empty(), id -> {},
                Optional.empty(), java.time.LocalDate.now().plusMonths(2), network.clear(), crypto,
                SecretGenerationAlgorithm.getLegacy(crypto.random), x -> {}).join();
        legacy = signIn(username, password, true);
        Assert.assertFalse("a legacy account isn't rotated at login", legacy.needsIdentityRotation());
        byte[] data = upload(legacy, "a.bin");

        SigningKeyPair.SLHDSA_IDENTITIES = true;
        legacy.changePassword(password, newPassword, UserTests::noMfa).join();
        UserContext upgraded = signIn(username, newPassword, true);
        Assert.assertNotEquals(legacy.signer.publicKeyHash, upgraded.signer.publicKeyHash);
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, identityType(upgraded));
        Assert.assertEquals(upgraded.signer.publicKeyHash, chainTail(username));
        Assert.assertFalse(upgraded.needsIdentityRotation());
        assertWorks(upgraded, PathUtil.get(username, "a.bin"), data);
        upload(upgraded, "b.bin");
    }

    /** A legacy password change stopped before its chain update leaves a new identity owned by the old one whose
     *  secret key is lost. The next change drops it, rather than failing to prove it owned by its own new identity. */
    @Test
    public void aLegacyPasswordChangeStoppedBeforeTheChainUpdateDoesntBlockTheNext() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword(), newPassword = generatePassword();
        UserContext.signUpGeneral(username, password, "", Optional.empty(), id -> {},
                Optional.empty(), java.time.LocalDate.now().plusMonths(2), network.clear(), crypto,
                SecretGenerationAlgorithm.getLegacy(crypto.random), x -> {}).join();
        byte[] data = upload(signIn(username, password, true), "a.bin");

        CoreNode refusing = (CoreNode) java.lang.reflect.Proxy.newProxyInstance(CoreNode.class.getClassLoader(), new Class[]{CoreNode.class},
                (proxy, m, a) -> {
                    if (m.getName().equals("updateChain"))
                        return Futures.errored(new IllegalStateException("Stopped"));
                    try {
                        return m.invoke(service.coreNode, a);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        NetworkAccess stopping = NetworkAccess.buildBuffered(service.storage, service.bats, refusing, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
        SigningKeyPair.SLHDSA_IDENTITIES = true;
        UserContext stopped = UserContext.signIn(username, password, UserTests::noMfa, stopping, crypto).join();
        try {
            stopped.changePassword(password, generatePassword(), UserTests::noMfa).join();
            Assert.fail("The password change wasn't stopped");
        } catch (Exception expected) {}

        UserContext again = signIn(username, password, true);
        again.changePassword(password, newPassword, UserTests::noMfa).join();
        UserContext changed = signIn(username, newPassword, true);
        Assert.assertEquals(changed.signer.publicKeyHash, chainTail(username));
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, identityType(changed));
        assertWorks(changed, PathUtil.get(username, "a.bin"), data);
    }

    /** Whoever still holds the old Ed25519 key can't take the username back once the chain names the new one */
    @Test
    public void aForgedKeyChangeFromTheOldIdentityIsRejected() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        SigningPrivateKeyAndPublicHash oldId = user.signer;
        UserContext rotated = signIn(username, password, true);
        PublicKeyHash newId = rotated.signer.publicKeyHash;
        Assert.assertEquals(newId, chainTail(username));
        List<UserPublicKeyLink> before = network.coreNode.getChain(username).join();
        List<Multihash> storage = before.get(before.size() - 1).claim.storageProviders;

        SigningKeyPair attackerPair = SigningKeyPair.random(crypto.random, crypto.signer);
        SigningPrivateKeyAndPublicHash attacker = new SigningPrivateKeyAndPublicHash(
                ContentAddressedStorage.hashKey(attackerPair.publicSigningKey), attackerPair.secretSigningKey);
        // the old key handing the username to another key, as if it were still the tail
        List<UserPublicKeyLink> keyChange = UserPublicKeyLink.createChain(oldId, attacker, username,
                LocalDate.now().plusMonths(2), storage).join();
        // and the old key's claim renewed, as if the rotation never happened
        List<UserPublicKeyLink> renewal = UserPublicKeyLink.createInitial(oldId, username,
                LocalDate.now().plusMonths(3), storage).join();
        List<UserPublicKeyLink> appended = new ArrayList<>(before.subList(0, before.size() - 1));
        appended.addAll(keyChange);

        for (List<UserPublicKeyLink> forged : List.of(keyChange, renewal, appended)) {
            try {
                UserContext.updateChainWithRetry(username, forged, "", crypto.hasher, network, x -> {}).join();
                Assert.fail("Accepted a forged chain");
            } catch (CompletionException e) {
                String reason = peergos.shared.util.Exceptions.getRootCause(e).getMessage();
                Assert.assertTrue(reason, reason.contains("Different keys in merge chains intersection")
                        || reason.contains("Invalid key change attempt"));
            }
            Assert.assertEquals(newId, chainTail(username));
        }
        Assert.assertEquals(before, network.coreNode.getChain(username).join());
        Assert.assertEquals(Optional.of(newId), network.coreNode.getPublicKeyHash(username).join());
        try {
            Assert.assertNotEquals(username, network.coreNode.getUsername(attacker.publicKeyHash).join());
        } catch (Exception unknown) {}
        signIn(username, password, true);
    }

    /** A home server older than auth keys can't take an SLH-DSA identity's signatures, which go in request bodies */
    @Test
    public void anIdentityIsOnlyReplacedOnceItsHomeServerCanTakeIt() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, network.clear(), crypto);
        byte[] data = upload(user, "a.bin");

        SigningKeyPair.SLHDSA_IDENTITIES = true;
        UserContext onOld = UserContext.signIn(username, password, UserTests::noMfa, withAccount(noAuthKeys()), crypto).join();
        Assert.assertEquals(user.signer.publicKeyHash, onOld.signer.publicKeyHash);
        Assert.assertEquals(user.signer.publicKeyHash, chainTail(username));
        Assert.assertFalse(entryPoints(username, password, user.signer.publicKeyHash).previousIdentity.isPresent());

        UserContext updated = signIn(username, password, true);
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, identityType(updated));
        assertWorks(updated, PathUtil.get(username, "a.bin"), data);
    }

    @Test
    public void aLegacyAccountKeepsEd25519OnAnOldHomeServer() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword(), newPassword = generatePassword();
        UserContext.signUpGeneral(username, password, "", Optional.empty(), id -> {}, Optional.empty(),
                java.time.LocalDate.now().plusMonths(2), network.clear(), crypto,
                SecretGenerationAlgorithm.getLegacy(crypto.random), x -> {}).join();
        SigningKeyPair.SLHDSA_IDENTITIES = true;
        UserContext legacy = UserContext.signIn(username, password, UserTests::noMfa, withAccount(noAuthKeys()), crypto).join();
        legacy.changePassword(password, newPassword, UserTests::noMfa).join();
        // still on the old server, so not replaced at this login either
        UserContext upgraded = UserContext.signIn(username, newPassword, UserTests::noMfa, withAccount(noAuthKeys()), crypto).join();
        Assert.assertNotEquals(legacy.signer.publicKeyHash, upgraded.signer.publicKeyHash);
        Assert.assertEquals(upgraded.signer.publicKeyHash, chainTail(username));
        Assert.assertEquals(PublicSigningKey.Type.Ed25519, identityType(upgraded));
    }

    /** A server older than SLH-DSA identities refuses their signup as too big, before storing anything */
    @Test
    public void aSignupOnAnOldServerFallsBackToEd25519() {
        CoreNode old = proxy(CoreNode.class, service.coreNode, (m, a) -> m.getName().equals("signup")
                && ! ((UserPublicKeyLink) a[1]).owner.isEd25519() ?
                Optional.of(Futures.errored(new IllegalStateException("byte array of size 82083 too big."))) :
                Optional.empty());
        NetworkAccess onOld = NetworkAccess.buildBuffered(service.storage, service.bats, old, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
        SigningKeyPair.SLHDSA_IDENTITIES = true;
        String username = generateUsername(random), password = generatePassword();
        UserContext user = ensureSignedUp(username, password, onOld, crypto);
        Assert.assertEquals(PublicSigningKey.Type.Ed25519, identityType(user));
        Assert.assertEquals(user.signer.publicKeyHash, chainTail(username));
        upload(user, "a.bin");
    }

    private static Account noAuthKeys() {
        return proxy(Account.class, service.account, (m, a) -> m.getName().equals("registerAuthKey") ?
                Optional.of(Futures.errored(new IllegalStateException("Unimplemented"))) :
                Optional.empty());
    }

    private static NetworkAccess withAccount(Account account) {
        return NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    private static NetworkAccess withCore(CoreNode core) {
        return NetworkAccess.buildBuffered(service.storage, service.bats, core, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    private static byte[] algorithm(PublicKeyHash identity) {
        return WriterData.getWriterData(identity, identity, network.mutable, network.dhtClient)
                .join().props.get().generationAlgorithm.get().serialize();
    }

    private static void assertLoginRefused(String username, String password) {
        try {
            signIn(username, password, true);
            Assert.fail("Logged in with a password that was changed");
        } catch (Exception expected) {}
    }

    /** A session open since before the upgrade changes our password while another device replaces our identity, after
     *  the new identity copied the old one's data and before the chain names it */
    @Test
    public void aPasswordChangeFromAnOpenSessionDuringARotationIsKept() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword(), newPassword = generatePassword();
        UserContext open = ensureSignedUp(username, password, network.clear(), crypto);
        byte[] data = upload(open, "a.bin");
        PublicKeyHash old = open.signer.publicKeyHash;

        java.util.concurrent.atomic.AtomicBoolean changed = new java.util.concurrent.atomic.AtomicBoolean();
        CoreNode changing = proxy(CoreNode.class, service.coreNode, (m, a) -> {
            if (m.getName().equals("updateChain") && changed.compareAndSet(false, true))
                open.changePassword(password, newPassword, UserTests::noMfa).join();
            return Optional.empty();
        });
        SigningKeyPair.SLHDSA_IDENTITIES = true;
        UserContext.signIn(username, password, UserTests::noMfa, withCore(changing), crypto).join();
        Assert.assertTrue(changed.get());
        PublicKeyHash rotated = chainTail(username);
        Assert.assertNotEquals(old, rotated);
        // the rotating session gave the new identity the changed password's login algorithm
        Assert.assertArrayEquals(algorithm(old), algorithm(rotated));

        UserContext after = signIn(username, newPassword, true);
        Assert.assertEquals(rotated, after.signer.publicKeyHash);
        Assert.assertFalse(after.needsIdentityRotation());
        assertWorks(after, PathUtil.get(username, "a.bin"), data);
        assertLoginRefused(username, password);
    }

    /** The same, with the rotating device stopped just after its chain update, which leaves the new identity with the
     *  login algorithm of neither password: a login finds the changed password's in the previous identity's data */
    @Test
    public void anAccountLeftWithTheOldLoginAlgorithmLogsIn() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword(), newPassword = generatePassword();
        UserContext open = ensureSignedUp(username, password, network.clear(), crypto);
        byte[] data = upload(open, "a.bin");
        PublicKeyHash old = open.signer.publicKeyHash;

        java.util.concurrent.atomic.AtomicBoolean changed = new java.util.concurrent.atomic.AtomicBoolean();
        CoreNode stopping = proxy(CoreNode.class, service.coreNode, (m, a) -> {
            if (! m.getName().equals("updateChain") || ! changed.compareAndSet(false, true))
                return Optional.empty();
            open.changePassword(password, newPassword, UserTests::noMfa).join();
            try {
                ((CompletableFuture<?>) m.invoke(service.coreNode, a)).join();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return Optional.of(Futures.errored(new IllegalStateException("Stopped after the chain update")));
        });
        SigningKeyPair.SLHDSA_IDENTITIES = true;
        UserContext.signIn(username, password, UserTests::noMfa, withCore(stopping), crypto).join();
        PublicKeyHash rotated = chainTail(username);
        Assert.assertNotEquals(old, rotated);
        Assert.assertFalse(Arrays.equals(algorithm(old), algorithm(rotated)));

        UserContext after = signIn(username, newPassword, true);
        Assert.assertEquals(rotated, after.signer.publicKeyHash);
        Assert.assertFalse(after.needsIdentityRotation());
        Assert.assertArrayEquals(algorithm(old), algorithm(rotated));
        assertWorks(after, PathUtil.get(username, "a.bin"), data);
        // and from now on without looking at the previous identity
        assertWorks(signIn(username, newPassword, true), PathUtil.get(username, "a.bin"), data);
        assertLoginRefused(username, password);
    }

    /** Another device upgrading an old boxing key read our entry points before this one stored the identity it is
     *  replacing ours with, and writes after: its write is refused, rather than erasing the new identity */
    @Test
    public void aBoxingKeyUpgradeDoesntEraseARotatingIdentity() throws Exception {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        byte[] data = upload(ensureSignedUp(username, password, network.clear(), crypto), "a.bin");
        PublicKeyHash old = chainTail(username);

        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<Boolean> boxerWritten = new java.util.concurrent.atomic.AtomicReference<>();
        Account holding = proxy(Account.class, service.account, (m, a) -> {
            if (! m.getName().equals("setLoginData") || ! armed.compareAndSet(true, false))
                return Optional.empty();
            // the other device stores its new identity first, and writes ours once it has
            java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
            Account rotating = proxy(Account.class, service.account, (m2, a2) -> {
                if (! m2.getName().equals("setLoginData") || writes.incrementAndGet() != 2)
                    return Optional.empty();
                try {
                    Object stored = ((CompletableFuture<?>) m2.invoke(service.account, a2)).join();
                    boxerWritten.set((Boolean) ((CompletableFuture<?>) m.invoke(service.account, a)).join());
                    return Optional.of(Futures.of(stored));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            SigningKeyPair.SLHDSA_IDENTITIES = true;
            UserContext.signIn(username, password, UserTests::noMfa, withAccount(rotating), crypto).join();
            return Optional.of(Futures.of(boxerWritten.get()));
        });
        UserContext upgrading = UserContext.signIn(username, password, UserTests::noMfa, withAccount(holding), crypto).join();
        java.lang.reflect.Field boxer = UserContext.class.getDeclaredField("boxer");
        boxer.setAccessible(true);
        boxer.set(upgrading, BoxingKeyPair.randomCurve25519(crypto.random, crypto.boxer));
        armed.set(true);
        Assert.assertFalse(upgrading.ensurePostQuantum(password, UserTests::noMfa, x -> {}).join());
        Assert.assertEquals(Boolean.FALSE, boxerWritten.get());

        UserContext after = signIn(username, password, true);
        Assert.assertNotEquals(old, after.signer.publicKeyHash);
        Assert.assertEquals(after.signer.publicKeyHash, chainTail(username));
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, identityType(after));
        assertWorks(after, PathUtil.get(username, "a.bin"), data);
    }

    /** An older client's login write, which isn't conditional, lands just after we stored our new identity: we stop
     *  before our chain names it, and the next login replaces our identity with another */
    @Test
    public void anUnconditionalLoginWriteStopsARotationBeforeItsChainUpdate() {
        SigningKeyPair.SLHDSA_IDENTITIES = false;
        String username = generateUsername(random), password = generatePassword();
        UserContext older = ensureSignedUp(username, password, network.clear(), crypto);
        byte[] data = upload(older, "a.bin");
        PublicKeyHash old = older.signer.publicKeyHash;
        SecretGenerationAlgorithm algorithm = WriterData.getWriterData(old, old, network.mutable, network.dhtClient)
                .join().props.get().generationAlgorithm.get();
        UserWithRoot credentials = UserUtil.generateUser(username, password, crypto, algorithm).join();
        UserStaticData read = network.account.getLoginData(username, credentials.getUser().publicSigningKey,
                        TimeLimitedClient.signNow(credentials.getUser().secretSigningKey).join(),
                        Optional.empty(), Optional.empty(), false, false, false).join().resp.a();

        java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
        Account overwriting = proxy(Account.class, service.account, (m, a) -> {
            if (! m.getName().equals("setLoginData") || writes.incrementAndGet() != 2)
                return Optional.empty();
            try {
                Object stored = ((CompletableFuture<?>) m.invoke(service.account, a)).join();
                Assert.assertTrue(service.account.setLoginData(new LoginData(username, read,
                        credentials.getUser().publicSigningKey, Optional.empty()), older.signer, false).join());
                return Optional.of(Futures.of(stored));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        SigningKeyPair.SLHDSA_IDENTITIES = true;
        UserContext.signIn(username, password, UserTests::noMfa, withAccount(overwriting), crypto).join();
        Assert.assertEquals(old, chainTail(username));

        UserContext after = signIn(username, password, true);
        Assert.assertNotEquals(old, after.signer.publicKeyHash);
        Assert.assertEquals(after.signer.publicKeyHash, chainTail(username));
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, identityType(after));
        Assert.assertFalse(after.needsIdentityRotation());
        assertWorks(after, PathUtil.get(username, "a.bin"), data);
    }

    /** The target, except for the calls the override answers */
    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T target, java.util.function.BiFunction<java.lang.reflect.Method, Object[], Optional<Object>> override) {
        return (T) java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class[]{type}, (p, m, a) -> {
            Optional<Object> answer = override.apply(m, a);
            if (answer.isPresent())
                return answer.get();
            try {
                return m.invoke(target, a);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    private static UserStaticData.EntryPoints entryPoints(String username, String password, PublicKeyHash identity) {
        SecretGenerationAlgorithm algorithm = WriterData.getWriterData(identity, identity, network.mutable, network.dhtClient)
                .join().props.get().generationAlgorithm.get();
        UserWithRoot credentials = UserUtil.generateUser(username, password, crypto, algorithm).join();
        return network.account.getLoginData(username, credentials.getUser().publicSigningKey,
                        TimeLimitedClient.signNow(credentials.getUser().secretSigningKey).join(),
                        Optional.empty(), Optional.empty(), false, false, false)
                .join().resp.a().getData(credentials.getRoot());
    }

    private static void assertWorks(UserContext user, Path file, byte[] data) {
        Assert.assertArrayEquals(data, read(user, file));
        Assert.assertTrue(user.getQuota().join() > 0);
        Assert.assertTrue(user.getSpaceUsage(false).join() > 0);
        user.getFollowRequests().join();
        user.getSecondAuthMethods().join();
    }

    private static byte[] upload(UserContext user, String name) {
        byte[] data = new byte[2000];
        random.nextBytes(data);
        user.getUserRoot().join().uploadOrReplaceFile(name, AsyncReader.build(data), data.length, user.network,
                crypto, () -> false, x -> {}).join();
        return data;
    }

    private static byte[] read(UserContext context, Path path) {
        FileWrapper f = context.getByPath(path).join().get();
        AsyncReader in = f.getInputStream(context.network, crypto, x -> {}).join();
        return Serialize.readFully(in, f.getFileProperties().size).join();
    }
}
