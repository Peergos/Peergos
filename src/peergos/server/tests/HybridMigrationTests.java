package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.SymmetricKey;
import peergos.shared.display.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.*;
import peergos.shared.social.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.app.GrantInfo;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** An account made with Ed25519 writers moving each writing space to a hybrid writer when its owner logs in */
public class HybridMigrationTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.buildArgs().with("useIPFS", "false");
    private static UserService service;
    private static NetworkAccess network;
    private static final Random random = new Random(17);

    private static boolean hybridBefore;

    @BeforeClass
    public static void init() {
        hybridBefore = SigningKeyPair.HYBRID_WRITERS;
        service = Main.PKI_INIT.main(args).localApi;
        network = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    @After
    public void reset() {
        SigningKeyPair.HYBRID_WRITERS = hybridBefore;
    }

    private static NetworkAccess device() {
        return NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    private static UserContext login(String username, String password) {
        return ensureSignedUp(username, password, network.clear(), crypto);
    }

    private static byte[] read(UserContext context, Path path) {
        FileWrapper file = context.getByPath(path).join()
                .orElseThrow(() -> new AssertionError(context.username + " can't see " + path));
        AsyncReader in = file.getInputStream(context.network, crypto, x -> {}).join();
        return Serialize.readFully(in, file.getFileProperties().size).join();
    }

    private static byte[] readFile(UserContext context, FileWrapper file) {
        AsyncReader in = file.getInputStream(context.network, crypto, x -> {}).join();
        return Serialize.readFully(in, file.getFileProperties().size).join();
    }

    private static byte[] upload(UserContext context, Path dir, String name, int size) {
        byte[] data = new byte[size];
        random.nextBytes(data);
        context.getByPath(dir).join().get()
                .uploadOrReplaceFile(name, AsyncReader.build(data), data.length, context.network, crypto, () -> false, x -> {}).join();
        return data;
    }

    private static void mkdir(UserContext context, Path parent, String name) {
        context.getByPath(parent).join().get().mkdir(name, context.network, false, context.mirrorBatId(), crypto).join();
    }

    private static PublicKeyHash writer(UserContext context, Path path) {
        return context.getByPath(path).join().get().writer();
    }

    private static void assertHybrid(UserContext context, PublicKeyHash writer) {
        Assert.assertFalse(writer + " is still an Ed25519 writer", writer.isIdentity());
        PublicSigningKey key = service.storage.getSigningKey(context.signer.publicKeyHash, writer).join().get();
        Assert.assertEquals(PublicSigningKey.Type.HybridEd25519MLDSA, key.type());
    }

    private static void assertAllHybrid(UserContext context, FileWrapper f, Path path) {
        Assert.assertFalse(path + " is still under an Ed25519 writer", f.writer().isIdentity());
        if (f.isDirectory())
            for (FileWrapper child : f.getChildren(crypto.hasher, context.network).join())
                assertAllHybrid(context, child, path.resolve(child.getName()));
    }

    /** Every writer holding a file or directory in this subtree */
    private static Set<PublicKeyHash> writersUnder(UserContext context, FileWrapper dir) {
        Set<PublicKeyHash> res = new HashSet<>();
        res.add(dir.writer());
        if (dir.isDirectory())
            for (FileWrapper child : dir.getChildren(crypto.hasher, context.network).join())
                res.addAll(writersUnder(context, child));
        return res;
    }

    /** An old writer keeps only a link, at its space's root, to where the space now is */
    private static void assertRetired(UserContext context, WritableAbsoluteCapability oldRoot, PublicKeyHash newWriter) {
        FileWrapper viaOld = context.network.getFile(oldRoot, context.username).join()
                .orElseThrow(() -> new AssertionError("An old cap to a moved space doesn't resolve"));
        Assert.assertTrue(viaOld.isLink());
        Assert.assertEquals(newWriter, viaOld.writer());
        CommittedWriterData old = WriterData.getWriterData(context.signer.publicKeyHash, oldRoot.writer, service.mutable, service.storage).join();
        Set<ByteArrayWrapper> keys = new HashSet<>();
        peergos.shared.hamt.ChampWrapper.create(context.signer.publicKeyHash, (Cid) old.props.get().tree.get(), Optional.empty(),
                        b -> Futures.of(b.data), service.storage, crypto.hasher, c -> (CborObject.CborMerkleLink) c).join()
                .applyToAllMappings(context.signer.publicKeyHash, p -> {
                    keys.add(p.left);
                    return Futures.of(true);
                }).join();
        // a link to the space's root, and for the home one to each sharing folder
        boolean isHome = oldRoot.getMapKey().length > 0 && context.getUserRoot().join().getPointer().capability.getMapKey().length > 0 &&
                Arrays.equals(oldRoot.getMapKey(), context.getUserRoot().join().getPointer().capability.getMapKey());
        int links = 1 + (isHome ? context.getSharingFolder().join().getChildren(crypto.hasher, context.network).join().size() : 0);
        Assert.assertTrue("The old writer holds more than links: " + keys.size(), keys.size() <= links);
    }

    /** Everything an old account has: files big and small, nested writing spaces two deep with a quota, a friend
     *  with a read share and a writable folder, another write sharee, read only and writable secret links, and a
     *  published file
     */
    private static class OldAccount {
        final String password = generatePassword(), friendPassword = generatePassword(), writerPassword = generatePassword();
        final UserContext owner, friend, writer;
        final Path home, docs, team, inner, pub, collab, linked;
        final Map<Path, byte[]> files = new HashMap<>();
        final LinkProperties link, writableLink;
        // made before the move: to a file in a nested writing space, and to a file that is a writing space itself
        final FileRef toNestedFile, toWritableFile;
        final PublicKeyHash oldRoot, oldTeam, oldInner;
        final WritableAbsoluteCapability oldRootCap, oldTeamCap;
        // a session from before the move, holding the old caps
        final FileWrapper staleHome, staleTeam;

        OldAccount() {
            SigningKeyPair.HYBRID_WRITERS = false;
            owner = login(generateUsername(random), password);
            friend = login(generateUsername(random), friendPassword);
            writer = login(generateUsername(random), writerPassword);
            friendBetweenGroups(Arrays.asList(owner), Arrays.asList(friend, writer));
            home = PathUtil.get(owner.username);
            docs = home.resolve("docs");
            team = home.resolve("team");
            inner = team.resolve("inner");
            pub = home.resolve("pub");
            collab = home.resolve("collab");
            linked = home.resolve("linked");
            files.put(home.resolve("small.bin"), upload(owner, home, "small.bin", 2000));
            files.put(home.resolve("big.bin"), upload(owner, home, "big.bin", 6 * 1024 * 1024));
            mkdir(owner, home, "docs");
            mkdir(owner, docs, "deep");
            files.put(docs.resolve("doc.bin"), upload(owner, docs, "doc.bin", 1000));
            files.put(docs.resolve("deep").resolve("deep.bin"), upload(owner, docs.resolve("deep"), "deep.bin", 3000));
            owner.shareReadAccessWith(docs.resolve("doc.bin"), Collections.singleton(friend.username)).join();

            mkdir(owner, home, "team");
            mkdir(owner, team, "inner");
            owner.shareWriteAccessWith(team, Collections.singleton(writer.username)).join();
            owner.shareWriteAccessWith(inner, Collections.singleton(writer.username)).join();
            owner.setWriteShareQuota(team, Optional.of(10L * 1024 * 1024)).join();
            files.put(team.resolve("t.bin"), upload(owner, team, "t.bin", 1500));
            files.put(inner.resolve("i.bin"), upload(owner, inner, "i.bin", 1500));
            UserContext writerNow = login(writer.username, writerPassword);
            files.put(team.resolve("from-writer.bin"), upload(writerNow, team, "from-writer.bin", 1200));

            mkdir(owner, home, "collab");
            owner.shareWriteAccessWith(collab, Collections.singleton(friend.username)).join();
            files.put(collab.resolve("c.bin"), upload(owner, collab, "c.bin", 1100));
            UserContext friendNow = login(friend.username, friendPassword);
            files.put(collab.resolve("from-friend.bin"), upload(friendNow, collab, "from-friend.bin", 1300));
            Assert.assertArrayEquals(files.get(docs.resolve("doc.bin")), read(friendNow, docs.resolve("doc.bin")));

            files.put(home.resolve("wfile.bin"), upload(owner, home, "wfile.bin", 1400));
            owner.shareWriteAccessWith(home.resolve("wfile.bin"), Collections.singleton(writer.username)).join();
            UserContext writerAgain = login(writer.username, writerPassword);
            byte[] rewritten = new byte[1600];
            random.nextBytes(rewritten);
            writerAgain.getByPath(home.resolve("wfile.bin")).join().get()
                    .overwriteFile(AsyncReader.build(rewritten), rewritten.length, writerAgain.network, crypto, x -> {}).join();
            files.put(home.resolve("wfile.bin"), rewritten);
            toNestedFile = ref(owner, team.resolve("t.bin"));
            toWritableFile = ref(owner, home.resolve("wfile.bin"));

            link = owner.createSecretLink(home.resolve("small.bin").toString(), false, Optional.empty(), Optional.empty(), "", false).join();
            mkdir(owner, home, "linked");
            files.put(linked.resolve("l.bin"), upload(owner, linked, "l.bin", 900));
            writableLink = owner.createSecretLink(linked.toString(), true, Optional.empty(), Optional.empty(), "", false).join();
            files.put(linked.resolve("via-link.bin"), upload(fromLink(writableLink), linked, "via-link.bin", 700));
            mkdir(owner, home, "pub");
            files.put(pub.resolve("page.html"), upload(owner, pub, "page.html", 500));
            owner.makePublic(owner.getByPath(pub.resolve("page.html")).join().get()).join();

            oldRoot = writer(owner, home);
            oldTeam = writer(owner, team);
            oldInner = writer(owner, inner);
            oldRootCap = owner.getUserRoot().join().writableFilePointer();
            oldTeamCap = owner.getByPath(team).join().get().writableFilePointer();
            staleHome = owner.getUserRoot().join();
            staleTeam = owner.getByPath(team).join().get();
            Assert.assertTrue(oldRoot.isIdentity());
            Assert.assertTrue(oldTeam.isIdentity());
            Assert.assertTrue(oldInner.isIdentity());
            Assert.assertNotEquals(oldRoot, oldTeam);
            Assert.assertNotEquals(oldTeam, oldInner);
        }

        static FileRef ref(UserContext context, Path path) {
            FileWrapper file = context.getByPath(path).join().get();
            return new FileRef(path.toString(), file.getPointer().capability.readOnly(), file.getContentHash(context.network, crypto).join());
        }

        UserContext fromLink(LinkProperties props) {
            return UserContext.fromSecretLinkV2(props.toLinkString(owner.signer.publicKeyHash),
                    () -> Futures.of(""), network.clear(), crypto).join();
        }

        void assertAllReadable(UserContext context) {
            for (Map.Entry<Path, byte[]> e : files.entrySet())
                Assert.assertArrayEquals(e.getKey().toString(), e.getValue(), read(context, e.getKey()));
        }

        void assertMigrated() {
            SigningKeyPair.HYBRID_WRITERS = true;
            UserContext after = login(owner.username, password);
            assertAllHybrid(after, after.getUserRoot().join(), home);
            PublicKeyHash newTeam = writer(after, team);
            PublicKeyHash newInner = writer(after, inner);
            Assert.assertNotEquals(writer(after, home), newTeam);
            Assert.assertNotEquals(newTeam, newInner);
            assertAllReadable(after);

            // nothing moves twice
            UserContext again = login(owner.username, password);
            Assert.assertEquals(writer(after, home), writer(again, home));
            Assert.assertEquals(newTeam, writer(again, team));

            // the old writers keep only links to where their spaces are now
            assertRetired(again, oldRootCap, writer(again, home));
            assertRetired(again, oldTeamCap, newTeam);

            // the cap on the moved writing space carries over
            Assert.assertTrue(again.getWriteShareQuotas().join().stream()
                    .anyMatch(q -> q.writer.equals(newTeam) && q.quota.equals(Optional.of(10L * 1024 * 1024))));
            Assert.assertTrue(again.getWriteShareQuotas().join().stream().noneMatch(q -> q.writer.equals(oldTeam)));

            // the friend's entry point is to the old writer, which links it to the moved folder
            UserContext friendNow = login(friend.username, friendPassword);
            Assert.assertArrayEquals(files.get(docs.resolve("doc.bin")), read(friendNow, docs.resolve("doc.bin")));
            Assert.assertTrue(friendNow.getByPath(home).join().isPresent());

            // the write sharee is sent the new cap and can carry on writing
            UserContext writerNow = login(writer.username, writerPassword);
            Assert.assertEquals(newTeam, writer(writerNow, team));
            byte[] later = upload(writerNow, team, "later.bin", 1000);
            Assert.assertArrayEquals(later, read(login(owner.username, password), team.resolve("later.bin")));
            byte[] innerLater = upload(writerNow, inner, "inner-later.bin", 1000);
            Assert.assertArrayEquals(innerLater, read(login(owner.username, password), inner.resolve("inner-later.bin")));

            // the friend still has their writable folder, now under its new writer
            Assert.assertEquals(writer(after, collab), writer(friendNow, collab));
            assertHybrid(after, writer(friendNow, collab));
            Assert.assertArrayEquals(files.get(collab.resolve("c.bin")), read(friendNow, collab.resolve("c.bin")));
            Assert.assertArrayEquals(files.get(collab.resolve("from-friend.bin")), read(friendNow, collab.resolve("from-friend.bin")));
            byte[] friendLater = upload(friendNow, collab, "friend-later.bin", 800);
            Assert.assertArrayEquals(friendLater, read(login(owner.username, password), collab.resolve("friend-later.bin")));

            // the secret links still open, and the writable one still writes
            Assert.assertArrayEquals(files.get(home.resolve("small.bin")), read(fromLink(link), home.resolve("small.bin")));
            UserContext viaWritable = fromLink(writableLink);
            Assert.assertArrayEquals(files.get(linked.resolve("l.bin")), read(viaWritable, linked.resolve("l.bin")));
            Assert.assertArrayEquals(files.get(linked.resolve("via-link.bin")), read(viaWritable, linked.resolve("via-link.bin")));
            Assert.assertTrue(viaWritable.getByPath(linked).join().get().isWritable());
            byte[] linkLater = upload(viaWritable, linked, "link-later.bin", 600);
            Assert.assertArrayEquals(linkLater, read(login(owner.username, password), linked.resolve("link-later.bin")));

            // a file that is its own writing space moved too, and its sharee still writes it
            Assert.assertNotEquals(writer(after, home), writer(after, home.resolve("wfile.bin")));
            FileWrapper writable = writerNow.getByPath(home.resolve("wfile.bin")).join().get();
            Assert.assertEquals(writer(after, home.resolve("wfile.bin")), writable.writer());
            byte[] rewrittenLater = new byte[1700];
            random.nextBytes(rewrittenLater);
            writable.overwriteFile(AsyncReader.build(rewrittenLater), rewrittenLater.length, writerNow.network, crypto, x -> {}).join();
            Assert.assertArrayEquals(rewrittenLater, read(login(owner.username, password), home.resolve("wfile.bin")));
            files.put(home.resolve("wfile.bin"), rewrittenLater);

            // refs made before the move find the files where they now are, not a copy left under an old writer
            UserContext ownerNow = login(owner.username, password);
            FileWrapper viaOldCap = ownerNow.network.getFile(toNestedFile.cap, owner.username).join().get();
            Assert.assertEquals(newTeam, viaOldCap.writer());
            Assert.assertArrayEquals(files.get(team.resolve("t.bin")), readFile(ownerNow, viaOldCap));
            Assert.assertArrayEquals(files.get(team.resolve("t.bin")), readFile(ownerNow, ownerNow.getFile(toNestedFile).join().get()));
            // a cap to a space's root still resolves, through the link its old writer holds
            Assert.assertArrayEquals(rewrittenLater, readFile(ownerNow, ownerNow.network.getFile(toWritableFile.cap, owner.username).join().get()));
            Assert.assertArrayEquals(rewrittenLater, readFile(ownerNow, ownerNow.getFile(toWritableFile).join().get()));

            // the published file still opens
            FileWrapper page = UserContext.getPublicFile(pub.resolve("page.html"), network.clear(), crypto).join().get();
            Assert.assertTrue(page.writer().equals(writer(again, pub)));

            // nothing still in use is collected
            service.gc.collect(x -> Futures.of(true));
            assertAllReadable(login(owner.username, password));
            UserContext friendAfterGc = login(friend.username, friendPassword);
            Assert.assertArrayEquals(files.get(docs.resolve("doc.bin")), read(friendAfterGc, docs.resolve("doc.bin")));
            Assert.assertArrayEquals(friendLater, read(friendAfterGc, collab.resolve("friend-later.bin")));
            Assert.assertArrayEquals(linkLater, read(fromLink(writableLink), linked.resolve("link-later.bin")));
            Assert.assertArrayEquals(files.get(home.resolve("small.bin")), read(fromLink(link), home.resolve("small.bin")));
        }
    }

    /** The least an account needs for a move to take each of its steps: a file with a read share, and a nested
     *  writing space that a friend writes to
     */
    private static class SmallAccount {
        final String password = generatePassword(), friendPassword = generatePassword();
        final UserContext owner, friend;
        final Path home, team;
        final Map<Path, byte[]> files = new HashMap<>();
        final PublicKeyHash oldTeam;

        SmallAccount() {
            SigningKeyPair.HYBRID_WRITERS = false;
            owner = login(generateUsername(random), password);
            friend = login(generateUsername(random), friendPassword);
            friendBetweenGroups(Arrays.asList(owner), Arrays.asList(friend));
            home = PathUtil.get(owner.username);
            team = home.resolve("team");
            files.put(home.resolve("small.bin"), upload(owner, home, "small.bin", 2000));
            owner.shareReadAccessWith(home.resolve("small.bin"), Collections.singleton(friend.username)).join();
            mkdir(owner, home, "team");
            owner.shareWriteAccessWith(team, Collections.singleton(friend.username)).join();
            files.put(team.resolve("t.bin"), upload(owner, team, "t.bin", 1500));
            oldTeam = writer(owner, team);
            Assert.assertTrue(oldTeam.isIdentity());
        }

        void assertAllReadable(UserContext context) {
            for (Map.Entry<Path, byte[]> file : files.entrySet())
                Assert.assertArrayEquals(file.getValue(), read(context, file.getKey()));
        }

        /** The next login with hybrid writers on finishes the move, with nothing lost to the owner or the friend */
        void assertMigrated() {
            SigningKeyPair.HYBRID_WRITERS = true;
            UserContext after = login(owner.username, password);
            Assert.assertFalse(after.hasEd25519Home().join());
            Assert.assertFalse(after.isMovingToHybridWriters().join());
            assertAllHybrid(after, after.getUserRoot().join(), home);
            Assert.assertNotEquals(writer(after, home), writer(after, team));
            assertAllReadable(after);
            UserContext friendNow = login(friend.username, friendPassword);
            assertAllReadable(friendNow);
            files.put(team.resolve("later.bin"), upload(friendNow, team, "later.bin", 800));
            assertAllReadable(login(owner.username, password));
        }
    }

    @Test
    public void oldAccountMovesToHybridWritersOnLogin() {
        OldAccount old = new OldAccount();
        old.assertMigrated();
    }

    /** A home from before BATs has none, and neither do the caps to it, so the link left in its place mustn't need one */
    @Test
    public void aHomeWithoutABatMovesToAHybridWriter() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String username = generateUsername(random), password = "password";
        UserContext made = login(username, password);
        Path home = PathUtil.get(username);
        byte[] data = upload(made, home, "old.bin", 1000);
        WritableAbsoluteCapability cap = made.getUserRoot().join().writableFilePointer();
        WritableAbsoluteCapability withoutBat = cap.withMapKey(cap.getMapKey(), Optional.empty());
        removeBats(made, made.getUserRoot().join());
        replaceHomeCap(username, password, withoutBat);

        UserContext old = login(username, password);
        Assert.assertTrue(old.getUserRoot().join().writableFilePointer().bat.isEmpty());
        Assert.assertTrue("the account has a mirror BAT", old.mirrorBatId().isPresent());

        SigningKeyPair.HYBRID_WRITERS = true;
        Assert.assertTrue(old.switchHomeToHybridWriter(x -> {}).join());
        // a fresh login, part way through the move, reads the link with the old cap
        for (int i = 0; i < 2; i++) {
            UserContext moved = login(username, password);
            assertHybrid(moved, moved.getUserRoot().join().writer());
            Assert.assertArrayEquals(data, read(moved, home.resolve("old.bin")));
        }
        FileWrapper viaOldCap = network.clear().getFile(withoutBat, username).join().get();
        Assert.assertTrue(viaOldCap.isLink());
    }

    /** A friend from before BATs holds an entry point without one to their sharing folder, which nothing re-sends */
    @Test
    public void aFriendsCapWithoutABatSurvivesTheMove() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String username = generateUsername(random), password = "password";
        UserContext owner = login(username, password);
        UserContext friend = login(generateUsername(random), password);
        friendBetweenGroups(Arrays.asList(owner), Arrays.asList(friend));
        owner = login(username, password);
        FileWrapper sharing = owner.getByPath(PathUtil.get(username, "shared", friend.username)).join().get();
        AbsoluteCapability cap = sharing.writableFilePointer().readOnly();
        AbsoluteCapability withoutBat = cap.withMapKey(cap.getMapKey(), Optional.empty());
        removeBats(owner, sharing);
        Assert.assertTrue(network.clear().getFile(withoutBat, username).join().isPresent());

        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext moved = login(username, password);
        assertHybrid(moved, moved.getUserRoot().join().writer());
        Assert.assertTrue(network.clear().getFile(withoutBat, username).join().get().isLink());
    }

    /** The peergos user, whose identity owns the pki key, isn't migrated by a login */
    @Test
    public void anIdentityWithANamedKeyKeepsItsHome() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String username = generateUsername(random), password = "password";
        UserContext made = login(username, password);
        SigningKeyPair pki = SigningKeyPair.random(crypto.random, crypto.signer);
        made.addNamedOwnedKeyAndCommit("pki", new SigningPrivateKeyAndPublicHash(
                ContentAddressedStorage.hashKey(pki.publicSigningKey), pki.secretSigningKey)).join();
        PublicKeyHash home = made.getUserRoot().join().writer();

        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext again = login(username, password);
        Assert.assertEquals(home, again.getUserRoot().join().writer());
        Assert.assertFalse(again.isMovingToHybridWriters().join());
    }

    private static void removeBats(UserContext context, FileWrapper dir) {
        CborObject.CborMap node = (CborObject.CborMap) dir.getPointer().fileAccess.toCbor();
        node.put("bats", new CborObject.CborList(Collections.emptyList()));
        WritableAbsoluteCapability cap = dir.writableFilePointer();
        PublicKeyHash owner = context.signer.publicKeyHash;
        context.network.synchronizer.applyComplexUpdate(owner, dir.signingPair(), (s, c) -> {
            Cid current = (Cid) dir.getPointer().fileAccess.committedHash().get();
            CryptreeNode without = CryptreeNode.fromCbor(node, cap.rBaseKey, current);
            return IpfsTransaction.call(owner, tid -> context.network.uploadChunk(s, c, without, owner, cap.getMapKey(), dir.signingPair(), tid),
                    context.network.dhtClient);
        }).join();
    }

    private static void replaceHomeCap(String username, String password, WritableAbsoluteCapability cap) {
        UserContext context = login(username, password);
        Pair<SymmetricKey, UserStaticData> login = stayLoggedIn(username, password);
        UserStaticData.EntryPoints entries = login.right.getData(login.left)
                .replaceEntryPoint(e -> e.ownerName.equals(username) && Arrays.equals(e.pointer.getMapKey(), cap.getMapKey()), new EntryPoint(cap, username));
        SecretGenerationAlgorithm alg = context.getKeyGenAlgorithm().join();
        PublicSigningKey loginPub = UserUtil.generateUser(username, password, crypto, alg).join().getUser().publicSigningKey;
        Assert.assertTrue(context.network.account.setLoginData(new LoginData(username, new UserStaticData(entries, login.left), loginPub,
                Optional.empty()), context.signer, false).join());
    }

    /** A login that stops once the home has moved leaves the account working through the old home's link, and the
     *  next login finishes
     */
    @Test
    public void aMoveStoppedAfterTheHomeMovedIsFinished() {
        OldAccount old = new OldAccount();
        SigningKeyPair.HYBRID_WRITERS = true;
        Assert.assertTrue(old.owner.switchHomeToHybridWriter(x -> {}).join());
        Assert.assertTrue(old.owner.isMovingToHybridWriters().join());
        Assert.assertFalse(old.owner.getUserRoot().join().writer().isIdentity());
        Assert.assertEquals(old.oldTeam, writer(old.owner, old.team));
        old.assertAllReadable(old.owner);
        old.assertMigrated();
    }

    /** A login that stops before replacing the entry point, with the nested spaces moved and the shares sent again,
     *  is finished by the next
     */
    @Test
    public void aMoveStoppedBeforeTheEntryPointIsFinished() {
        OldAccount old = new OldAccount();
        SigningKeyPair.HYBRID_WRITERS = true;
        old.owner.switchHomeToHybridWriter(x -> {}).join();
        try {
            old.owner.finishMoveToHybridWriters("not the password", UserTests::noMfa, x -> {}).join();
            Assert.fail("Replaced the entry point with the wrong password");
        } catch (Exception expected) {}
        Assert.assertTrue(old.owner.isMovingToHybridWriters().join());
        Assert.assertFalse(writer(old.owner, old.team).isIdentity());
        old.assertAllReadable(old.owner);
        old.assertMigrated();
    }

    /** A share that can't be sent again, here to someone with no sharing folder, doesn't stop the others */
    @Test
    public void aShareThatCantBeSentAgainIsSkipped() {
        OldAccount old = new OldAccount();
        UserContext owner = login(old.owner.username, old.password);
        owner.network.synchronizer.applyComplexUpdate(owner.signer.publicKeyHash, owner.getUserRoot().join().signingPair(),
                (s, c) -> owner.sharedWithCache.addSharedWith(SharedWithCache.Access.READ, old.home.resolve("small.bin"),
                        Collections.singleton("nosuchfriend"), s, c, owner.network)).join();
        old.assertMigrated();
    }

    /** A session from before the move can't write into a space that has moved: its update is from the old writer's
     *  version, which is gone, and merging onto the link left there conflicts
     */
    @Test
    public void staleSessionsCantWriteToMovedSpaces() {
        OldAccount old = new OldAccount();
        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext after = login(old.owner.username, old.password);
        Assert.assertFalse(after.isMovingToHybridWriters().join());
        for (FileWrapper stale : Arrays.asList(old.staleHome, old.staleTeam)) {
            byte[] data = new byte[1000];
            random.nextBytes(data);
            try {
                stale.uploadOrReplaceFile("stale.bin", AsyncReader.build(data), data.length, old.owner.network, crypto, () -> false, x -> {}).join();
                Assert.fail("A stale session wrote to a moved space");
            } catch (Exception expected) {}
        }
        UserContext now = login(old.owner.username, old.password);
        Assert.assertTrue(now.getByPath(old.home.resolve("stale.bin")).join().isEmpty());
        Assert.assertTrue(now.getByPath(old.team.resolve("stale.bin")).join().isEmpty());
        assertRetired(now, old.oldRootCap, writer(now, old.home));
        assertRetired(now, old.oldTeamCap, writer(now, old.team));
        old.assertAllReadable(now);
    }

    /** Another device, logged in before the move, keeps writing while it runs. Each write either lands in the
     *  moved account or fails, never succeeds and is lost.
     */
    @Test
    public void writesDuringTheMoveAreKeptOrRefused() throws Exception {
        OldAccount old = new OldAccount();
        UserContext other = ensureSignedUp(old.owner.username, old.password, device(), crypto);
        SigningKeyPair.HYBRID_WRITERS = true;
        java.util.concurrent.atomic.AtomicBoolean moving = new java.util.concurrent.atomic.AtomicBoolean(true);
        Map<Path, byte[]> written = new java.util.concurrent.ConcurrentHashMap<>();
        java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CompletableFuture<Void> writes = java.util.concurrent.CompletableFuture.runAsync(() -> {
            for (int i = 0; moving.get() || i < 3; i++) {
                for (Path dir : Arrays.asList(old.home, old.team, old.docs)) {
                    byte[] data = new byte[500 + i];
                    random.nextBytes(data);
                    String name = "during-" + i + ".bin";
                    try {
                        other.getByPath(dir).join().get().uploadOrReplaceFile(name, AsyncReader.build(data), data.length,
                                other.network, crypto, () -> false, x -> {}).join();
                        written.put(dir.resolve(name), data);
                    } catch (Exception e) {
                        refused.incrementAndGet();
                    }
                }
            }
        });
        // a move that keeps losing to concurrent writes is put off, which is safe, so it may take more than one login
        ensureSignedUp(old.owner.username, old.password, device(), crypto);
        moving.set(false);
        writes.get(10, java.util.concurrent.TimeUnit.MINUTES);
        Assert.assertFalse("Nothing was written during the move", written.isEmpty());
        UserContext now = login(old.owner.username, old.password);
        Assert.assertFalse(now.isMovingToHybridWriters().join());
        Assert.assertFalse(now.getUserRoot().join().writer().isIdentity());
        Assert.assertFalse(writer(now, old.team).isIdentity());
        for (Map.Entry<Path, byte[]> e : written.entrySet())
            Assert.assertArrayEquals(e.getKey() + " was written, then lost", e.getValue(), read(now, e.getKey()));
        old.assertAllReadable(now);
    }

    /** A write to the old home after the move has read it, but before the move commits, makes the move start again
     *  from the version with the write, rather than lose it
     */
    @Test
    public void aWriteBetweenTheSnapshotAndTheCommitIsKept() {
        OldAccount old = new OldAccount();
        UserContext other = ensureSignedUp(old.owner.username, old.password, device(), crypto);
        SigningKeyPair.HYBRID_WRITERS = true;
        int[] movesOfTheHome = new int[1];
        NetworkAccess moving = device((call, a) -> {
            if (call.equals("bulkCommit") && ((BulkCommit) a[1]).writers.stream().anyMatch(w -> w.writer.equals(old.oldRoot)))
                movesOfTheHome[0]++;
            return null;
        }, WORKS, WORKS);
        byte[] data = new byte[777];
        random.nextBytes(data);
        java.util.concurrent.atomic.AtomicInteger toNewWriters = new java.util.concurrent.atomic.AtomicInteger();
        moving.synchronizer.setCommitObserver((w, seq) -> {
            // the first commit to a new writer creates it. The second gives it the old one's champ, once the move
            // has read the old one
            if (! w.isIdentity() && toNewWriters.incrementAndGet() == 2)
                other.getByPath(old.home).join().get().uploadOrReplaceFile("between.bin", AsyncReader.build(data), data.length,
                        other.network, crypto, () -> false, x -> {}).join();
        });
        ensureSignedUp(old.owner.username, old.password, moving, crypto);
        Assert.assertTrue("The move of the home wasn't tried again", movesOfTheHome[0] > 1);
        UserContext now = login(old.owner.username, old.password);
        Assert.assertFalse(now.getUserRoot().join().writer().isIdentity());
        Assert.assertArrayEquals(data, read(now, old.home.resolve("between.bin")));
        old.assertAllReadable(now);
    }

    /** Two devices logging in at once both move the account. Each space moves once, as the second commit to an old
     *  writer finds it has moved and follows its link
     */
    @Test
    public void twoDevicesMoveAtOnce() throws Exception {
        OldAccount old = new OldAccount();
        SigningKeyPair.HYBRID_WRITERS = true;
        // separate devices don't share a write buffer, as contexts from one NetworkAccess do
        java.util.concurrent.CompletableFuture<UserContext> a = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> ensureSignedUp(old.owner.username, old.password, device(), crypto));
        java.util.concurrent.CompletableFuture<UserContext> b = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> ensureSignedUp(old.owner.username, old.password, device(), crypto));
        UserContext first = a.get(10, java.util.concurrent.TimeUnit.MINUTES), second = b.get(10, java.util.concurrent.TimeUnit.MINUTES);
        Assert.assertEquals(writer(first, old.home), writer(second, old.home));
        Assert.assertEquals(writer(first, old.team), writer(second, old.team));
        old.assertMigrated();
    }

    private static SocialPost post(UserContext context, FileRef ref) {
        FileWrapper file = context.getFile(ref).join()
                .orElseThrow(() -> new AssertionError(context.username + " can't open " + ref.path));
        return Serialize.parse(file, SocialPost::fromCbor, context.network, crypto).join();
    }

    private static FileRef shared(UserContext context, String sharer) {
        SocialFeed feed = context.getSocialFeed().join().update().join();
        Pair<SharedItem, FileWrapper> item = feed.getSharedFiles(0, 1000).join().stream()
                .filter(p -> p.left.sharer.equals(sharer) && ! p.right.isDirectory())
                .reduce((a, b) -> b)
                .orElseThrow(() -> new AssertionError(context.username + " has nothing from " + sharer));
        return new FileRef(item.left.path, item.left.cap, item.right.getContentHash(context.network, crypto).join());
    }

    /** Posts refer to each other by cap, which names the old writers once both sides have moved, so they are
     *  found where the old writers say their spaces now are
     */
    @Test
    public void postsAndCommentsStillResolve() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String ownerPassword = generatePassword(), friendPassword = generatePassword();
        UserContext owner = login(generateUsername(random), ownerPassword);
        UserContext friend = login(generateUsername(random), friendPassword);
        friendBetweenGroups(Arrays.asList(owner), Arrays.asList(friend));

        SocialPost post = SocialPost.createInitialPost(owner.username, Arrays.asList(new Text("a post")), SocialPost.Resharing.Friends);
        Pair<Path, FileWrapper> posted = owner.getSocialFeed().join().update().join().createNewPost(post).join();
        owner.shareReadAccessWith(posted.left, Set.of(friend.username)).join();

        FileRef toPost = shared(friend, owner.username);
        SocialPost comment = SocialPost.createComment(toPost, SocialPost.Resharing.Friends, friend.username,
                Arrays.asList(new Text("a comment")));
        Pair<Path, FileWrapper> commented = friend.getSocialFeed().join().update().join().createNewPost(comment).join();
        friend.shareReadAccessWith(commented.left, Set.of(owner.username)).join();
        FileRef toComment = shared(owner, friend.username);
        Assert.assertEquals("a comment", ((Text) post(owner, toComment).body.get(0)).content);

        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext ownerAfter = login(owner.username, ownerPassword);
        UserContext friendAfter = login(friend.username, friendPassword);
        assertHybrid(ownerAfter, ownerAfter.getUserRoot().join().writer());
        assertHybrid(friendAfter, friendAfter.getUserRoot().join().writer());
        ownerAfter = login(owner.username, ownerPassword);

        // the comment's reference to the post, and the post owner's to the comment
        Assert.assertEquals(ownerAfter.getUserRoot().join().writer(),
                friendAfter.network.getFile(toPost.cap, owner.username).join().get().writer());
        SocialPost parent = post(friendAfter, post(friendAfter, toComment).parent.get());
        Assert.assertEquals("a post", ((Text) parent.body.get(0)).content);
        Assert.assertEquals("a post", ((Text) post(friendAfter, toPost).body.get(0)).content);
        Assert.assertEquals(friendAfter.getUserRoot().join().writer(),
                ownerAfter.network.getFile(toComment.cap, friend.username).join().get().writer());
        Assert.assertEquals("a comment", ((Text) post(ownerAfter, toComment).body.get(0)).content);
    }

    /** An account with no friends, shares or nested writing spaces */
    /** Writing spaces nested four deep, with plain directories between them, and a file that is its own writing
     *  space at the bottom, all move, including those held in a directory's later chunks
     */
    @Test
    public void deeplyNestedWritingSpacesMove() {
        int chunkSize = CryptreeNode.getMaxChildLinksPerBlob();
        CryptreeNode.setMaxChildLinkPerBlob(2);
        try {
            moveDeeplyNestedWritingSpaces();
        } finally {
            CryptreeNode.setMaxChildLinkPerBlob(chunkSize);
        }
    }

    private void moveDeeplyNestedWritingSpaces() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String password = generatePassword(), sharePassword = generatePassword();
        UserContext owner = login(generateUsername(random), password);
        UserContext sharee = login(generateUsername(random), sharePassword);
        friendBetweenGroups(Arrays.asList(owner), Arrays.asList(sharee));
        Path home = PathUtil.get(owner.username);
        mkdir(owner, home, "plain");
        mkdir(owner, home.resolve("plain"), "x");
        mkdir(owner, home.resolve("plain").resolve("x"), "y");
        Path s1 = home.resolve("plain").resolve("x").resolve("y").resolve("s1");
        // ahead of the spaces, so their caps are in later chunks
        Map<Path, byte[]> fillers = new HashMap<>();
        for (int i = 0; i < 5; i++)
            fillers.put(s1.getParent().resolve("pad" + i), upload(owner, s1.getParent(), "pad" + i, 100));
        mkdir(owner, s1.getParent(), "s1");
        mkdir(owner, s1, "mid");
        Path s2 = s1.resolve("mid").resolve("s2");
        mkdir(owner, s2.getParent(), "s2");
        Path s3 = s2.resolve("s3");
        mkdir(owner, s2, "s3");
        Path s4 = s3.resolve("s4");
        for (int i = 0; i < 5; i++)
            fillers.put(s3.resolve("pad" + i), upload(owner, s3, "pad" + i, 100));
        mkdir(owner, s3, "s4");
        Map<Path, byte[]> files = new HashMap<>(fillers);
        for (Path dir : Arrays.asList(s1, s2, s3, s4))
            files.put(dir.resolve("f.bin"), upload(owner, dir, "f.bin", 1200));
        Path fileSpace = s4.resolve("own.bin");
        files.put(fileSpace, upload(owner, s4, "own.bin", 900));
        List<Path> spaces = Arrays.asList(s1, s2, s3, s4, fileSpace);
        for (Path space : spaces)
            owner.shareWriteAccessWith(space, Collections.singleton(sharee.username)).join();

        UserContext before = login(owner.username, password);
        Set<PublicKeyHash> oldWriters = new HashSet<>();
        oldWriters.add(writer(before, home));
        for (Path space : spaces) {
            Assert.assertTrue(writer(before, space).isIdentity());
            oldWriters.add(writer(before, space));
        }
        Assert.assertEquals(spaces.size() + 1, oldWriters.size());

        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext after = login(owner.username, password);
        assertAllHybrid(after, after.getUserRoot().join(), home);
        Set<PublicKeyHash> newWriters = new HashSet<>();
        newWriters.add(writer(after, home));
        for (Path space : spaces) {
            assertHybrid(after, writer(after, space));
            newWriters.add(writer(after, space));
        }
        Assert.assertEquals(spaces.size() + 1, newWriters.size());
        for (Map.Entry<Path, byte[]> e : files.entrySet())
            Assert.assertArrayEquals(e.getKey().toString(), e.getValue(), read(after, e.getKey()));

        // the sharee still writes at the bottom
        UserContext shareeNow = login(sharee.username, sharePassword);
        Assert.assertEquals(writer(after, s4), writer(shareeNow, s4));
        byte[] later = upload(shareeNow, s4, "later.bin", 700);
        byte[] rewritten = new byte[1000];
        random.nextBytes(rewritten);
        shareeNow.getByPath(fileSpace).join().get()
                .overwriteFile(AsyncReader.build(rewritten), rewritten.length, shareeNow.network, crypto, x -> {}).join();
        UserContext again = login(owner.username, password);
        Assert.assertArrayEquals(later, read(again, s4.resolve("later.bin")));
        Assert.assertArrayEquals(rewritten, read(again, fileSpace));
        Assert.assertFalse(again.isMovingToHybridWriters().join());
    }

    @Test
    public void loneAccountMoves() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String password = generatePassword();
        UserContext owner = login(generateUsername(random), password);
        Path home = PathUtil.get(owner.username);
        byte[] data = upload(owner, home, "only.bin", 4000);
        WritableAbsoluteCapability oldRootCap = owner.getUserRoot().join().writableFilePointer();

        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext after = login(owner.username, password);
        assertHybrid(after, writer(after, home));
        Assert.assertArrayEquals(data, read(after, home.resolve("only.bin")));
        byte[] more = upload(after, home, "more.bin", 4000);
        service.gc.collect(x -> Futures.of(true));
        UserContext again = login(owner.username, password);
        Assert.assertArrayEquals(data, read(again, home.resolve("only.bin")));
        Assert.assertArrayEquals(more, read(again, home.resolve("more.bin")));
        assertRetired(again, oldRootCap, writer(again, home));
    }

    private static final BiFunction<String, Object[], String> WORKS = (call, a) -> null;

    /** A device whose calls to the server fail when these say so: each is given a call's name and arguments, and
     *  answers the error to fail it with, or null
     */
    private static NetworkAccess device(BiFunction<String, Object[], String> storage,
                                        BiFunction<String, Object[], String> pointers,
                                        BiFunction<String, Object[], String> account) {
        return NetworkAccess.buildBuffered(failing(ContentAddressedStorage.class, service.storage, storage), service.bats,
                service.coreNode, failing(Account.class, service.account, account),
                failing(MutablePointers.class, service.mutable, pointers), 0, service.social, service.controller,
                service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    @SuppressWarnings("unchecked")
    private static <T> T failing(Class<T> type, T target, BiFunction<String, Object[], String> error) {
        return (T) java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, a) -> {
            String failure = CompletableFuture.class.isAssignableFrom(method.getReturnType()) ?
                    error.apply(method.getName(), a == null ? new Object[0] : a) :
                    null;
            if (failure != null)
                return Futures.errored(new IllegalStateException(failure));
            try {
                Object res = method.invoke(target, a);
                return res == target ? proxy : res;
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    /** A device whose reads of a writer's pointer fail */
    private static NetworkAccess unreadable(PublicKeyHash writer) {
        return device(WORKS,
                (call, a) -> call.startsWith("getPointer") && Arrays.asList(a).contains(writer) ? "Read failed" : null,
                WORKS);
    }

    /** A device whose reads of a writer's pointer can't reach the server, through the cache that pointers are read
     *  through in the browser and the desktop and Android apps, which holds nothing for it
     */
    private static NetworkAccess unreachable(PublicKeyHash writer) {
        PointerCache nothing = new PointerCache() {
            public CompletableFuture<Boolean> put(PublicKeyHash owner, PublicKeyHash w, byte[] update) { return Futures.of(true); }
            public CompletableFuture<Optional<byte[]>> get(PublicKeyHash owner, PublicKeyHash w) { return Futures.of(Optional.empty()); }
        };
        // online throughout, so that only that writer's reads are answered from the cache
        OnlineState online = new OnlineState(() -> Futures.of(true)) {
            @Override
            public boolean isOnline() {
                return true;
            }
        };
        MutablePointers pointers = failing(MutablePointers.class, service.mutable, (call, a) ->
                call.equals("getPointer") && Arrays.asList(a).contains(writer) ? "java.net.ConnectException: Connection refused" : null);
        return NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                new OfflinePointerCache(pointers, nothing, online), 0, service.social, service.controller,
                service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    /** A server from before bulk commits takes a move as one pointer update after another. A client that dies
     *  between them, here after the first, which authorises a nested space's new writer, leaves nothing that the
     *  next login can't reach and finish
     */
    @Test
    public void aMoveCutShortWithoutBulkCommitsIsFinished() {
        OldAccount old = new OldAccount();
        SigningKeyPair.HYBRID_WRITERS = true;
        old.owner.switchHomeToHybridWriter(x -> {}).join();
        boolean[] dead = new boolean[1];
        NetworkAccess dying = device(
                (call, a) -> call.equals("bulkCommit") ? "Unimplemented call!" : dead[0] ? "The client has died" : null,
                (call, a) -> {
                    if (dead[0])
                        return "The client has died";
                    dead[0] = call.equals("setPointers");
                    return null;
                },
                WORKS);
        try {
            ensureSignedUp(old.owner.username, old.password, dying, crypto);
        } catch (Exception e) {}
        Assert.assertTrue(dead[0]);
        old.assertMigrated();
    }

    /** A move that keeps failing, here with every commit to team's old writer refused, leaves none of the new writers
     *  made for it behind
     */
    @Test
    public void aMoveThatFailsLeavesNoWriters() {
        SmallAccount old = new SmallAccount();
        SigningKeyPair.HYBRID_WRITERS = true;
        old.owner.switchHomeToHybridWriter(x -> {}).join();
        int[] refused = new int[1];
        NetworkAccess refusing = device((call, a) -> {
            if (! call.equals("bulkCommit") || ((BulkCommit) a[1]).writers.stream().noneMatch(w -> w.writer.equals(old.oldTeam)))
                return null;
            refused[0]++;
            return "Refused";
        }, WORKS, WORKS);
        UserContext stopped = ensureSignedUp(old.owner.username, old.password, refusing, crypto);
        Assert.assertTrue(refused[0] > 1);
        Assert.assertTrue(stopped.isMovingToHybridWriters().join());
        PublicKeyHash owner = stopped.signer.publicKeyHash;
        for (PublicKeyHash made : writerData(owner, writer(stopped, old.home)).directOwnedKeys(owner, service.storage, crypto.hasher).join())
            Assert.assertTrue("A new writer was left with nothing in it", writerData(owner, made).tree.isPresent());
        old.assertMigrated();
    }

    private static WriterData writerData(PublicKeyHash owner, PublicKeyHash writer) {
        return WriterData.getWriterData(owner, writer, service.mutable, service.storage).join().props.get();
    }

    /** A client with hybrid writers off, which may not be able to make hybrid keys, leaves a move that has started
     *  for one with them on to finish
     */
    @Test
    public void aLoginWithHybridWritersOffLeavesAMoveAlone() {
        SmallAccount old = new SmallAccount();
        SigningKeyPair.HYBRID_WRITERS = true;
        old.owner.switchHomeToHybridWriter(x -> {}).join();
        SigningKeyPair.HYBRID_WRITERS = false;
        UserContext off = login(old.owner.username, old.password);
        Assert.assertTrue(off.isMovingToHybridWriters().join());
        Assert.assertEquals(old.oldTeam, writer(off, old.team));
        old.assertAllReadable(off);
        old.assertMigrated();
    }

    /** A login that can't read a nested writing space stops there, rather than finishing without it, and the next
     *  login finishes
     */
    @Test
    public void aMoveThatCantReadASpaceIsFinishedLater() {
        aMoveThatCantReadASpaceIsFinishedLater(HybridMigrationTests::unreadable);
    }

    /** The same when the read can't reach the server and a cache answers it with nothing, as the browser and the
     *  desktop and Android apps do for a writer they haven't read before
     */
    @Test
    public void aMoveThatCantReachASpaceIsFinishedLater() {
        aMoveThatCantReadASpaceIsFinishedLater(HybridMigrationTests::unreachable);
    }

    private void aMoveThatCantReadASpaceIsFinishedLater(Function<PublicKeyHash, NetworkAccess> device) {
        SmallAccount old = new SmallAccount();
        SigningKeyPair.HYBRID_WRITERS = true;
        old.owner.switchHomeToHybridWriter(x -> {}).join();
        UserContext stopped = ensureSignedUp(old.owner.username, old.password, device.apply(old.oldTeam), crypto);
        Assert.assertTrue(stopped.isMovingToHybridWriters().join());
        old.assertMigrated();
    }

    /** Records of a write share of a file that is no longer a writing space, and of a link that has been deleted,
     *  are passed over: the move finishes, and doesn't make the link again
     */
    @Test
    public void staleShareAndLinkRecordsDontStopAMove() {
        OldAccount old = new OldAccount();
        Path replaced = old.home.resolve("replaced.bin"), unlinked = old.home.resolve("unlinked.bin");
        upload(old.owner, old.home, "replaced.bin", 800);
        old.owner.shareWriteAccessWith(replaced, Collections.singleton(old.writer.username)).join();
        old.files.put(unlinked, upload(old.owner, old.home, "unlinked.bin", 800));
        LinkProperties deleted = old.owner.createSecretLink(unlinked.toString(), false, Optional.empty(), Optional.empty(), "", false).join();
        old.owner.deleteSecretLink(deleted.label, unlinked, false).join();

        // behind the back of the records of what is shared
        UserContext owner = login(old.owner.username, old.password);
        FileWrapper home = owner.getUserRoot().join();
        home.removeChild(home.getChild("replaced.bin", crypto.hasher, owner.network).join().get(), owner.network, crypto.random, crypto.hasher).join();
        old.files.put(replaced, upload(login(old.owner.username, old.password), old.home, "replaced.bin", 900));
        UserContext recording = login(old.owner.username, old.password);
        recording.network.synchronizer.applyComplexUpdate(recording.signer.publicKeyHash, recording.getUserRoot().join().signingPair(),
                (s, c) -> recording.sharedWithCache.addSecretLink(unlinked, deleted, s, c, recording.network)).join();
        UserContext before = login(old.owner.username, old.password);
        Assert.assertTrue(before.sharedWith(replaced).join().writeAccess.contains(old.writer.username));
        Assert.assertEquals(writer(before, old.home), writer(before, replaced));
        Assert.assertFalse(before.sharedWith(unlinked).join().links.isEmpty());

        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext after = login(old.owner.username, old.password);
        Assert.assertFalse(after.hasEd25519Home().join());
        Assert.assertFalse(after.isMovingToHybridWriters().join());
        boolean opens;
        try {
            old.fromLink(deleted);
            opens = true;
        } catch (Exception e) {
            opens = false;
        }
        Assert.assertFalse("The move made a deleted link again", opens);
        old.assertMigrated();
    }

    /** The spaces a move takes are found from what is shared, but a folder whose write share was revoked is no longer
     *  listed there and is still a writing space of its own, which moves with the home all the same, as does the rest
     *  when the record of a share leads nowhere
     */
    @Test
    public void aRevokedShareAndAShareThatIsGoneDontStopTheMove() {
        SmallAccount old = new SmallAccount();
        Path revoked = old.home.resolve("revoked"), gone = old.home.resolve("gone");
        mkdir(old.owner, old.home, "revoked");
        byte[] data = upload(old.owner, revoked, "r.bin", 900);
        old.owner.shareWriteAccessWith(revoked, Collections.singleton(old.friend.username)).join();
        old.owner.unShareWriteAccess(revoked, old.friend.username).join();
        mkdir(old.owner, old.home, "gone");
        old.owner.shareWriteAccessWith(gone, Collections.singleton(old.friend.username)).join();
        // behind the back of the records of what is shared
        UserContext owner = login(old.owner.username, old.password);
        FileWrapper home = owner.getUserRoot().join();
        home.removeChild(home.getChild("gone", crypto.hasher, owner.network).join().get(), owner.network, crypto.random, crypto.hasher).join();
        UserContext before = login(old.owner.username, old.password);
        PublicKeyHash id = before.signer.publicKeyHash, space = writer(before, revoked);
        Assert.assertTrue(before.sharedWith(revoked).join().writeAccess.isEmpty());
        Assert.assertTrue(before.sharedWith(gone).join().writeAccess.contains(old.friend.username));
        Assert.assertTrue(space.isIdentity());
        Assert.assertTrue(owned(id, writer(before, old.home)).contains(space));

        old.assertMigrated();
        UserContext after = login(old.owner.username, old.password);
        PublicKeyHash moved = writer(after, revoked);
        Assert.assertNotEquals(space, moved);
        Assert.assertNotEquals(writer(after, old.home), moved);
        Assert.assertTrue(owned(id, writer(after, old.home)).contains(moved));
        Assert.assertArrayEquals(data, read(after, revoked.resolve("r.bin")));
    }

    /** A home whose writer owns a key with no writing space, so that nothing short of the whole tree is searched for
     *  it, and a file whose write share was revoked, which is still a writing space of its own, in a large folder
     */
    private static class LargeAccount {
        final String password = generatePassword();
        final UserContext owner;
        final Path home, dir, revoked, ordinary;
        final Map<Path, byte[]> files = new HashMap<>();
        final PublicKeyHash homeWriter, space, unused;

        LargeAccount() {
            SigningKeyPair.HYBRID_WRITERS = false;
            int linksPerChunk = CryptreeNode.getMaxChildLinksPerBlob();
            CryptreeNode.setMaxChildLinkPerBlob(10);
            try {
                owner = login(generateUsername(random), password);
                UserContext friend = login(generateUsername(random), generatePassword());
                friendBetweenGroups(Arrays.asList(owner), Arrays.asList(friend));
                home = PathUtil.get(owner.username);
                mkdir(owner, home, "a");
                dir = home.resolve("a").resolve("b");
                mkdir(owner, home.resolve("a"), "b");
                for (int i = 0; i < 45; i++)
                    files.put(dir.resolve(i + ".bin"), upload(owner, dir, i + ".bin", 100));
                revoked = dir.resolve("44.bin");
                ordinary = dir.resolve("43.bin");
                owner.shareWriteAccessWith(revoked, Collections.singleton(friend.username)).join();
                owner.unShareWriteAccess(revoked, friend.username).join();
                PublicKeyHash id = owner.signer.publicKeyHash;
                SigningPrivateKeyAndPublicHash homeSigner = owner.getUserRoot().join().signingPair();
                homeWriter = homeSigner.publicKeyHash;
                AtomicReference<PublicKeyHash> made = new AtomicReference<>();
                owner.network.synchronizer.applyComplexUpdate(id, homeSigner, (s, c) -> CryptreeNode.initAndAuthoriseSigner(id, homeSigner,
                        SigningKeyPair.random(crypto.random, crypto.signer), owner.network, s, c).thenApply(p -> {
                            made.set(p.right.publicKeyHash);
                            return p.left;
                        })).join();
                unused = made.get();
                space = writer(owner, revoked);
                Assert.assertNotEquals(homeWriter, space);
                Assert.assertTrue(owned(id, homeWriter).containsAll(Set.of(space, unused)));
            } finally {
                CryptreeNode.setMaxChildLinkPerBlob(linksPerChunk);
            }
        }

        void assertMigrated() {
            SigningKeyPair.HYBRID_WRITERS = true;
            UserContext after = login(owner.username, password);
            Assert.assertFalse(after.isMovingToHybridWriters().join());
            assertAllHybrid(after, after.getUserRoot().join(), home);
            Assert.assertNotEquals(writer(after, home), writer(after, revoked));
            Assert.assertNotEquals(space, writer(after, revoked));
            for (Map.Entry<Path, byte[]> file : files.entrySet())
                Assert.assertArrayEquals(file.getValue(), read(after, file.getKey()));
        }
    }

    /** Searching for the spaces in a home looks its nodes up in bulk, not one request each */
    @Test
    public void theSearchForNestedSpacesIsInBulk() {
        LargeAccount old = new LargeAccount();
        AtomicInteger requests = new AtomicInteger(), lookups = new AtomicInteger();
        FileWrapper.MovedSubtree found = search(old.owner, requests, lookups);
        Assert.assertEquals(List.of(old.space), found.nestedWritingSpaces.stream().map(c -> c.writer).collect(java.util.stream.Collectors.toList()));
        Assert.assertEquals(1, found.nestedHolders.size());
        Assert.assertEquals(old.homeWriter, found.nestedHolders.get(0).writer);
        Assert.assertTrue("Looked up " + lookups, lookups.get() > old.files.size());
        Assert.assertTrue(requests + " requests for " + lookups + " lookups", requests.get() < lookups.get() / 2);
        old.assertMigrated();
    }

    /** Narrow folders far apart in a large one are searched together, not one after the other */
    @Test
    public void narrowFoldersAreSearchedTogether() {
        SigningKeyPair.HYBRID_WRITERS = false;
        UserContext owner = login(generateUsername(random), generatePassword());
        Path home = PathUtil.get(owner.username), large = home.resolve("large");
        mkdir(owner, home, "large");
        int folders = 3, depth = 15;
        for (int i = 0; i < folders; i++) {
            // as many files before each as are looked up at once
            for (int f = 0; f < 80; f++)
                upload(owner, large, i + "-" + f, 10);
            Path parent = large;
            for (int d = 0; d < depth; d++) {
                mkdir(owner, parent, "narrow" + i);
                parent = parent.resolve("narrow" + i);
            }
        }
        AtomicInteger requests = new AtomicInteger(), lookups = new AtomicInteger();
        Assert.assertTrue(search(owner, requests, lookups).nestedWritingSpaces.isEmpty());
        Assert.assertTrue("Looked up " + lookups, lookups.get() > folders * (80 + depth));
        Assert.assertTrue(requests + " requests for " + lookups + " lookups", requests.get() < folders * depth);
    }

    private static FileWrapper.MovedSubtree search(UserContext owner, AtomicInteger requests, AtomicInteger lookups) {
        NetworkAccess counting = device((call, a) -> {
            if (call.equals("getChampLookup")) {
                requests.incrementAndGet();
                lookups.addAndGet(((List<?>) a[2]).size());
            }
            return null;
        }, WORKS, WORKS);
        AbsoluteCapability home = owner.getUserRoot().join().getPointer().capability;
        Snapshot version = new Snapshot(new HashMap<>()).withWriter(home.owner, home.writer, counting).join();
        return FileWrapper.findNestedWritingSpaces(home, counting, new FileWrapper.MovedSubtree(), version).join();
    }

    /** A login that moves an account searches its home for writing spaces once, and moves them all */
    @Test
    public void aMoveSearchesTheHomeOnce() {
        LargeAccount old = new LargeAccount();
        Assert.assertEquals(1, timesSearched(old, () -> {}));
        old.assertMigrated();
    }

    /** Unless the home is written to between its move and that of the spaces in it */
    @Test
    public void aHomeWrittenToSinceItMovedIsSearchedAgain() {
        LargeAccount old = new LargeAccount();
        PublicKeyHash id = old.owner.signer.publicKeyHash;
        AtomicBoolean made = new AtomicBoolean(false);
        int searches = timesSearched(old, () -> {
            if (made.get() || writerData(id, old.homeWriter).successor.isEmpty())
                return;
            made.set(true);
            SigningKeyPair.HYBRID_WRITERS = false;
            try {
                mkdir(ensureSignedUp(old.owner.username, old.password, device(), crypto), old.home, "late");
            } finally {
                SigningKeyPair.HYBRID_WRITERS = true;
            }
        });
        Assert.assertTrue(made.get());
        Assert.assertEquals(2, searches);
        old.assertMigrated();
    }

    /** How many times a login that moves the account looks up a file that nothing but a search of the home reads */
    private static int timesSearched(LargeAccount old, Runnable onRead) {
        byte[] file = old.owner.getByPath(old.ordinary).join().get().getPointer().capability.getMapKey();
        AtomicInteger searches = new AtomicInteger();
        NetworkAccess counting = device((call, a) -> {
            if (call.equals("getChampLookup") && ((List<ChunkMirrorCap>) a[2]).stream().anyMatch(c -> Arrays.equals(c.mapKey, file)))
                searches.incrementAndGet();
            onRead.run();
            return null;
        }, WORKS, WORKS);
        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext moved = ensureSignedUp(old.owner.username, old.password, counting, crypto);
        Assert.assertFalse(moved.isMovingToHybridWriters().join());
        return searches.get();
    }

    /** A search that can't read part of the home, here an ordinary file, stops the move, as it can't tell that there is
     *  no writing space there
     */
    @Test
    public void aSearchThatCantReadAFileStopsTheMove() {
        LargeAccount old = new LargeAccount();
        RetrievedCapability file = old.owner.getByPath(old.ordinary).join().get().getPointer();
        byte[] unreadable = file.capability.getMapKey();
        Multihash block = file.fileAccess.committedHash().get();
        AtomicInteger refused = new AtomicInteger();
        NetworkAccess refusing = device((call, a) -> {
            // a lookup that fails is tried again block by block
            if (! (call.equals("getChampLookup") ?
                    ((List<ChunkMirrorCap>) a[2]).stream().anyMatch(c -> Arrays.equals(c.mapKey, unreadable)) :
                    call.startsWith("get") && Arrays.asList(a).contains(block)))
                return null;
            refused.incrementAndGet();
            return "Read failed";
        }, WORKS, WORKS);
        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext stopped = ensureSignedUp(old.owner.username, old.password, refusing, crypto);
        Assert.assertTrue(refused.get() > 0);
        Assert.assertEquals(old.homeWriter, stopped.getUserRoot().join().writer());
        old.assertMigrated();
    }

    /** A move that sent the shares again, and then failed, sends none of them twice when the next login tries again */
    @Test
    public void aMoveTriedAgainSendsNoCapTwice() {
        SmallAccount old = new SmallAccount();
        SigningKeyPair.HYBRID_WRITERS = true;
        old.owner.switchHomeToHybridWriter(x -> {}).join();
        Map<String, Long> before = capStores(old.owner);
        BiFunction<String, Object[], String> noEntryPoint = (call, a) -> call.equals("setLoginData") ? "Refused" : null;
        UserContext first = ensureSignedUp(old.owner.username, old.password, device(WORKS, WORKS, noEntryPoint), crypto);
        Assert.assertTrue(first.isMovingToHybridWriters().join());
        Map<String, Long> sent = capStores(first);
        Assert.assertNotEquals(before, sent);
        UserContext second = ensureSignedUp(old.owner.username, old.password, device(WORKS, WORKS, noEntryPoint), crypto);
        Assert.assertTrue(second.isMovingToHybridWriters().join());
        Assert.assertEquals(sent, capStores(second));
        old.assertMigrated();
    }

    /** The size of each store of caps that the owner shares things through */
    private static Map<String, Long> capStores(UserContext owner) {
        Map<String, Long> res = new TreeMap<>();
        for (FileWrapper sharing : owner.getSharingFolder().join().getChildren(crypto.hasher, owner.network).join())
            if (sharing.isDirectory())
                for (FileWrapper store : sharing.getChildren(crypto.hasher, owner.network).join())
                    if (! store.isDirectory())
                        res.put(sharing.getName() + "/" + store.getName(), store.getSize());
        return res;
    }

    /** An account whose home alone has moved, the rest of the move not yet run, so nothing has been sent again: what
     *  others hold are caps under the home's old writer
     */
    private static class MovedHome {
        final String password = generatePassword(), friendPassword = generatePassword();
        final UserContext owner, friend;
        final Path home, docs, file;
        final byte[] data;
        final PublicKeyHash oldWriter;
        final String v1Link;
        final GrantInfo grant;
        final Pair<SymmetricKey, UserStaticData> friendSession;

        MovedHome() {
            SigningKeyPair.HYBRID_WRITERS = false;
            UserContext before = login(generateUsername(random), password);
            UserContext friendBefore = login(generateUsername(random), friendPassword);
            friendBetweenGroups(Arrays.asList(before), Arrays.asList(friendBefore));
            home = PathUtil.get(before.username);
            docs = home.resolve("docs");
            mkdir(before, home, "docs");
            mkdir(before, docs, "sub");
            file = docs.resolve("sub").resolve("deep.bin");
            data = upload(before, file.getParent(), "deep.bin", 2000);
            before.shareReadAccessWith(file, Collections.singleton(friendBefore.username)).join();
            v1Link = before.getByPath(file).join().get().toLink();
            grant = App.init(before, "notes").join()
                    .addGrant(before.getByPath(docs).join().get(), "/" + before.username + "/docs", false, true).join();
            friendSession = stayLoggedIn(friendBefore.username, friendPassword);
            oldWriter = writer(before, home);

            SigningKeyPair.HYBRID_WRITERS = true;
            Assert.assertTrue(before.switchHomeToHybridWriter(x -> {}).join());
            // off, so that logging in doesn't finish the move
            SigningKeyPair.HYBRID_WRITERS = false;
            owner = login(before.username, password);
            friend = login(friendBefore.username, friendPassword);
            Assert.assertTrue(owner.isMovingToHybridWriters().join());
        }
    }

    /** What a browser keeps to stay logged in */
    private static Pair<SymmetricKey, UserStaticData> stayLoggedIn(String username, String password) {
        NetworkAccess device = device();
        WriterData wd = WriterData.fromCbor(UserContext.getWriterDataCbor(device, username).join().right);
        UserWithRoot keys = UserUtil.generateUser(username, password, crypto, wd.generationAlgorithm.get()).join();
        byte[] auth = TimeLimitedClient.signNow(keys.getUser().secretSigningKey).join();
        return new Pair<>(keys.getRoot(), device.account.getLoginData(username, keys.getUser().publicSigningKey, auth,
                Optional.empty(), Optional.empty(), false, false, false).join().resp.a());
    }

    @Test
    public void onlyARetiredWriterNamesASuccessor() {
        MovedHome moved = new MovedHome();
        PublicKeyHash owner = moved.owner.signer.publicKeyHash, newWriter = writer(moved.owner, moved.home);
        WriterData retired = WriterData.getWriterData(owner, moved.oldWriter, service.mutable, service.storage).join().props.get();
        Assert.assertEquals(Optional.of(newWriter), retired.successor);
        Assert.assertEquals(retired, WriterData.fromCbor(CborObject.fromByteArray(retired.serialize())));
        // changes to the writer's data keep it
        Assert.assertEquals(retired.successor, retired.withChamp(retired.tree.get()).withPublicRoot(retired.tree.get()).successor);
        for (PublicKeyHash other : Arrays.asList(newWriter, owner)) {
            WriterData wd = WriterData.getWriterData(owner, other, service.mutable, service.storage).join().props.get();
            Assert.assertTrue(wd.successor.isEmpty());
            Assert.assertFalse(((CborObject.CborMap) wd.toCbor()).containsKey("next"));
        }
    }

    @Test
    public void aFriendReadsANestedFileOnceOnlyTheHomeHasMoved() {
        MovedHome moved = new MovedHome();
        Assert.assertArrayEquals(moved.data, read(moved.friend, moved.file));
        Assert.assertEquals("/" + moved.file.toString().replace('\\', '/'),
                moved.friend.getByPath(moved.file).join().get().getPath(moved.friend.network).join());
    }

    @Test
    public void aSessionThatStayedLoggedInReadsOnceOnlyTheHomeHasMoved() {
        MovedHome moved = new MovedHome();
        UserContext restored = UserContext.restoreContext(moved.friend.username, moved.friendSession.left,
                moved.friendSession.right, device(), crypto, x -> {}).join();
        Assert.assertArrayEquals(moved.data, read(restored, moved.file));
    }

    @Test
    public void aCapInALinkOpensOnceOnlyTheHomeHasMoved() {
        MovedHome moved = new MovedHome();
        UserContext viaLink = UserContext.fromSecretLink(moved.v1Link, device(), crypto).join();
        Assert.assertArrayEquals(moved.data, read(viaLink, moved.file));
    }

    @Test
    public void anAppsFolderGrantReadsOnceOnlyTheHomeHasMoved() {
        MovedHome moved = new MovedHome();
        App app = App.init(moved.owner, "notes").join();
        Assert.assertArrayEquals(moved.data, app.readGranted(moved.grant.grantId, "sub/deep.bin").join());
        Assert.assertFalse(app.isGrantStale(moved.grant.grantId));
    }

    /** Writing spaces of a new account, each a folder in its home shared for writing */
    private static List<FileWrapper> writingSpaces(UserContext owner, String... names) {
        UserContext friend = login(generateUsername(random), generatePassword());
        friendBetweenGroups(Arrays.asList(owner), Arrays.asList(friend));
        Path home = PathUtil.get(owner.username);
        List<FileWrapper> res = new ArrayList<>();
        for (String name : names) {
            mkdir(owner, home, name);
            owner.shareWriteAccessWith(home.resolve(name), Collections.singleton(friend.username)).join();
            res.add(owner.getByPath(home.resolve(name)).join().get());
        }
        return res;
    }

    /** Name a successor in a writer's data, as the holder of its key can */
    private static void nameSuccessor(UserContext context, FileWrapper space, PublicKeyHash next) {
        PublicKeyHash id = context.signer.publicKeyHash;
        SigningPrivateKeyAndPublicHash writer = space.signingPair();
        context.network.synchronizer.applyComplexUpdate(id, writer, (s, c) -> IpfsTransaction.call(id,
                tid -> c.commit(id, writer, withSuccessor(s.get(writer).props.get(), Optional.of(next)), s.get(writer), tid),
                context.network.dhtClient)).join();
    }

    private static WriterData withSuccessor(WriterData wd, Optional<PublicKeyHash> next) {
        return new WriterData(wd.controller, wd.generationAlgorithm, wd.publicData, wd.followRequestReceiver, wd.ownedKeys,
                wd.namedOwnedKeys, wd.staticData, wd.tree, wd.secretLinks, next);
    }

    /** A cap under a writer whose space has moved twice is followed to where the space now is */
    @Test
    public void aCapIsFollowedThroughTwoMoves() {
        SigningKeyPair.HYBRID_WRITERS = false;
        UserContext owner = login(generateUsername(random), generatePassword());
        List<FileWrapper> spaces = writingSpaces(owner, "first", "second", "third");
        Path file = PathUtil.get(owner.username, "third", "f.bin");
        byte[] data = upload(owner, file.getParent(), "f.bin", 500);
        nameSuccessor(owner, spaces.get(0), spaces.get(1).writer());
        nameSuccessor(owner, spaces.get(1), spaces.get(2).writer());
        AbsoluteCapability viaFirst = owner.getByPath(file).join().get().getPointer().capability.readOnly()
                .withWriter(spaces.get(0).writer());

        NetworkAccess device = device();
        FileWrapper found = device.getFile(viaFirst, owner.username).join().get();
        Assert.assertEquals(spaces.get(2).writer(), found.writer());
        Assert.assertArrayEquals(data, readFile(owner, found));
        Snapshot version = device.synchronizer.readOnlyValue(viaFirst.owner, viaFirst.writer).join();
        Pair<List<RetrievedCapability>, List<AbsoluteCapability>> listed =
                device.retrieveAllMetadata(Collections.singletonList(viaFirst), version).join();
        Assert.assertTrue(listed.right.isEmpty());
        Assert.assertEquals(spaces.get(2).writer(), listed.left.get(0).capability.writer);
    }

    /** A writer's key holder can name any successor, even one that leads back. What is there is still found, and a
     *  lookup of what isn't ends
     */
    @Test
    public void aLoopOfSuccessorsEnds() throws Exception {
        SigningKeyPair.HYBRID_WRITERS = false;
        UserContext owner = login(generateUsername(random), generatePassword());
        List<FileWrapper> spaces = writingSpaces(owner, "first", "second");
        Path file = PathUtil.get(owner.username, "second", "f.bin");
        byte[] data = upload(owner, file.getParent(), "f.bin", 500);
        nameSuccessor(owner, spaces.get(0), spaces.get(1).writer());
        nameSuccessor(owner, spaces.get(1), spaces.get(0).writer());
        AbsoluteCapability viaFirst = owner.getByPath(file).join().get().getPointer().capability.readOnly()
                .withWriter(spaces.get(0).writer());
        AbsoluteCapability missing = viaFirst.withMapKey(crypto.random.randomBytes(32), Optional.of(Bat.random(crypto.random)));

        NetworkAccess device = device();
        Assert.assertArrayEquals(data, readFile(owner, device.getFile(viaFirst, owner.username).join().get()));
        Assert.assertTrue(device.getFile(missing, owner.username).get(60, TimeUnit.SECONDS).isEmpty());
        Snapshot version = device.synchronizer.readOnlyValue(missing.owner, missing.writer).join();
        Assert.assertEquals(Collections.singletonList(missing),
                device.retrieveAllMetadata(Collections.singletonList(missing), version).get(60, TimeUnit.SECONDS).right);
    }

    /** A successor with no pointer, which a writer's key holder can also name, leaves what is missing missing, and
     *  doesn't fail the lookup of what is there
     */
    @Test
    public void aSuccessorThatWasNeverWrittenIsntFollowed() throws Exception {
        SigningKeyPair.HYBRID_WRITERS = false;
        UserContext owner = login(generateUsername(random), generatePassword());
        List<FileWrapper> spaces = writingSpaces(owner, "first");
        Path file = PathUtil.get(owner.username, "first", "f.bin");
        upload(owner, file.getParent(), "f.bin", 500);
        nameSuccessor(owner, spaces.get(0),
                ContentAddressedStorage.hashKey(SigningKeyPair.random(crypto.random, crypto.signer).publicSigningKey));
        AbsoluteCapability present = owner.getByPath(file).join().get().getPointer().capability.readOnly();
        AbsoluteCapability missing = present.withMapKey(crypto.random.randomBytes(32), Optional.of(Bat.random(crypto.random)));

        NetworkAccess device = device();
        Snapshot version = device.synchronizer.readOnlyValue(missing.owner, missing.writer).join();
        Pair<List<RetrievedCapability>, List<AbsoluteCapability>> listed =
                device.retrieveAllMetadata(Arrays.asList(present, missing), version).get(60, TimeUnit.SECONDS);
        Assert.assertEquals(1, listed.left.size());
        Assert.assertEquals(Collections.singletonList(missing), listed.right);
        Assert.assertTrue(device.getFile(version, missing, Optional.empty(), owner.username).get(60, TimeUnit.SECONDS).isEmpty());
    }

    /** A session that hasn't moved its home write shares a folder with hybrid writers on, which gets a hybrid writer
     *  inside the Ed25519 home. It goes with the home when that moves: its root names the home's new writer as its
     *  parent's, and that writer owns it, so that revoking the share takes its key away
     */
    @Test
    public void aHybridSpaceInAnOldHomeFollowsTheHome() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String password = generatePassword(), friendPassword = generatePassword();
        UserContext owner = login(generateUsername(random), password);
        UserContext friend = login(generateUsername(random), friendPassword);
        friendBetweenGroups(Arrays.asList(owner), Arrays.asList(friend));
        Path home = PathUtil.get(owner.username), docs = home.resolve("docs"), shared = docs.resolve("shared");
        mkdir(owner, home, "docs");
        mkdir(owner, docs, "shared");
        byte[] data = upload(owner, shared, "f.bin", 1000);
        SigningKeyPair.HYBRID_WRITERS = true;
        owner.shareWriteAccessWith(shared, Collections.singleton(friend.username)).join();
        PublicKeyHash id = owner.signer.publicKeyHash, oldHome = writer(owner, home), space = writer(owner, shared);
        Assert.assertFalse(space.isIdentity());
        Assert.assertTrue(oldHome.isIdentity());
        Assert.assertTrue(owned(id, oldHome).contains(space));

        UserContext after = login(owner.username, password);
        Assert.assertFalse(after.isMovingToHybridWriters().join());
        Assert.assertEquals(space, writer(after, shared));
        RetrievedCapability root = after.getByPath(shared).join().get().getPointer();
        Assert.assertEquals(Optional.of(writer(after, docs)),
                root.fileAccess.getParentCapability(root.capability.rBaseKey).get().writer);
        Assert.assertTrue(owned(id, writer(after, home)).contains(space));
        Assert.assertFalse(owned(id, oldHome).contains(space));
        SigningKeyPair.HYBRID_WRITERS = false;
        UserContext friendAfter = login(friend.username, friendPassword);
        Assert.assertArrayEquals(data, read(friendAfter, shared.resolve("f.bin")));
        byte[] written = upload(friendAfter, shared, "from-friend.bin", 1000);
        Assert.assertArrayEquals(written, read(login(owner.username, password), shared.resolve("from-friend.bin")));

        SigningPrivateKeyAndPublicHash friendsKey = friendAfter.getByPath(shared).join().get().signingPair();
        Assert.assertEquals(space, friendsKey.publicKeyHash);
        SigningKeyPair.HYBRID_WRITERS = true;
        login(owner.username, password).unShareWriteAccess(shared, friend.username).join();
        UserContext revoked = login(owner.username, password);
        Assert.assertNotEquals(space, writer(revoked, shared));
        Assert.assertArrayEquals(written, read(revoked, shared.resolve("from-friend.bin")));
        Assert.assertFalse(owned(id, writer(revoked, home)).contains(space));
        Assert.assertTrue("A write with the revoked key was accepted", comesToBeRefused(id, friendsKey));
    }

    /** Whether the server takes a commit to a writer signed with its key */
    private static boolean writes(PublicKeyHash owner, SigningPrivateKeyAndPublicHash key) {
        return writes(owner, key, wd -> wd.withAlgorithm(SecretGenerationAlgorithm.getDefault(crypto.random)));
    }

    private static boolean writes(PublicKeyHash owner, SigningPrivateKeyAndPublicHash key, Function<WriterData, WriterData> change) {
        try {
            NetworkAccess device = device();
            device.synchronizer.applyComplexUpdate(owner, key, (s, c) -> IpfsTransaction.call(owner, tid -> {
                CommittedWriterData current = s.get(key);
                return c.commit(owner, key, change.apply(current.props.orElseGet(() -> writerData(owner, owner))), current, tid);
            }, device.dhtClient)).join();
            return true;
        } catch (Exception refused) {
            return false;
        }
    }

    /** Whether the server comes to refuse commits to a writer signed with its key, which it does a little after the
     *  commit that takes the key away
     */
    private static boolean comesToBeRefused(PublicKeyHash owner, SigningPrivateKeyAndPublicHash key) {
        for (int i = 0; i < 30; i++) {
            if (! writes(owner, key))
                return true;
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return false;
    }

    /** The same, with the folder shared from another device once the login that moves the home has read it: the
     *  move finds the space at the version it is built from
     */
    @Test
    public void aHybridSpaceMadeWhileTheHomeMovesFollowsIt() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String password = generatePassword(), friendPassword = generatePassword();
        UserContext owner = login(generateUsername(random), password);
        UserContext friend = login(generateUsername(random), friendPassword);
        friendBetweenGroups(Arrays.asList(owner), Arrays.asList(friend));
        Path home = PathUtil.get(owner.username), shared = home.resolve("shared-late");
        mkdir(owner, home, "shared-late");
        UserContext other = ensureSignedUp(owner.username, password, device(), crypto);
        PublicKeyHash id = owner.signer.publicKeyHash, oldHome = writer(owner, home);

        SigningKeyPair.HYBRID_WRITERS = true;
        NetworkAccess moving = device();
        AtomicBoolean made = new AtomicBoolean(false);
        moving.synchronizer.setCommitObserver((w, seq) -> {
            // the creation of the home's new writer, before the move reads the old one
            if (! w.isIdentity() && made.compareAndSet(false, true))
                other.shareWriteAccessWith(shared, Collections.singleton(friend.username)).join();
        });
        ensureSignedUp(owner.username, password, moving, crypto);
        Assert.assertTrue(made.get());
        UserContext after = login(owner.username, password);
        PublicKeyHash space = writer(after, shared);
        Assert.assertFalse(space.isIdentity());
        Assert.assertTrue(owned(id, writer(after, home)).contains(space));
        Assert.assertFalse(owned(id, oldHome).contains(space));

        SigningPrivateKeyAndPublicHash friendsKey = login(friend.username, friendPassword).getByPath(shared).join().get().signingPair();
        Assert.assertEquals(space, friendsKey.publicKeyHash);
        Assert.assertTrue(writes(id, friendsKey));
        login(owner.username, password).unShareWriteAccess(shared, friend.username).join();
        Assert.assertNotEquals(space, writer(login(owner.username, password), shared));
        Assert.assertTrue("A write with the revoked key was accepted", comesToBeRefused(id, friendsKey));
    }

    private static Set<PublicKeyHash> owned(PublicKeyHash owner, PublicKeyHash writer) {
        return writerData(owner, writer).directOwnedKeys(owner, service.storage, crypto.hasher).join();
    }

    /** Someone a folder is shared with for writing can write its root, here with a link to its signer that the
     *  folder's write key doesn't open. The home moves all the same, leaving that folder where it is
     */
    @Test
    public void aNestedSpaceWithABrokenRootDoesntStopTheHomeMoving() {
        SmallAccount old = new SmallAccount();
        PublicKeyHash id = old.owner.signer.publicKeyHash;
        UserContext friend = login(old.friend.username, old.friendPassword);
        FileWrapper team = friend.getByPath(old.team).join().get();
        WritableAbsoluteCapability cap = team.writableFilePointer();
        SigningPrivateKeyAndPublicHash key = team.signingPair();
        CryptreeNode broken = team.getPointer().fileAccess.withWriterLink(cap.rBaseKey,
                SymmetricLinkToSigner.fromPair(SymmetricKey.random(), key));
        friend.network.synchronizer.applyComplexUpdate(id, key, (s, c) -> IpfsTransaction.call(id,
                tid -> friend.network.uploadChunk(s, c, broken, id, cap.getMapKey(), key, tid), friend.network.dhtClient)).join();

        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext after = login(old.owner.username, old.password);
        Assert.assertFalse(after.hasEd25519Home().join());
        Assert.assertFalse(writer(after, old.home).isIdentity());
        Assert.assertArrayEquals(old.files.get(old.home.resolve("small.bin")), read(after, old.home.resolve("small.bin")));
    }

    /** The same for folders whose writer holds what isn't valid: roots that aren't cryptree nodes, a root the
     *  server refuses for the folder's access token, and trees that aren't champs. Each stays under the home's old
     *  writer, and the home moves, taking the folder that is valid with it
     */
    @Test
    public void nestedSpacesThatArentValidDontStopTheHomeMoving() {
        SmallAccount old = new SmallAccount();
        PublicKeyHash id = old.owner.signer.publicKeyHash, oldHome = writer(old.owner, old.home);
        List<String> names = Arrays.asList("not-a-node", "a-list", "other-bat", "not-a-champ", "short-champ");
        for (String name : names) {
            mkdir(old.owner, old.home, name);
            old.owner.shareWriteAccessWith(old.home.resolve(name), Collections.singleton(old.friend.username)).join();
        }
        UserContext friend = login(old.friend.username, old.friendPassword);
        byte[] garbage = CborObject.CborMap.build(Collections.singletonMap("x", new CborObject.CborLong(1))).serialize();
        // neither a cryptree node nor a champ, which has three parts
        byte[] list = new CborObject.CborList(Collections.singletonList(new CborObject.CborByteArray(new byte[0]))).serialize();
        Set<PublicKeyHash> invalid = new HashSet<>();
        for (String name : names) {
            FileWrapper root = friend.getByPath(old.home.resolve(name)).join().get();
            WritableAbsoluteCapability cap = root.writableFilePointer();
            SigningPrivateKeyAndPublicHash key = root.signingPair();
            invalid.add(key.publicKeyHash);
            CborObject.CborMap otherBat = (CborObject.CborMap) root.getPointer().fileAccess.toCbor();
            otherBat.put("bats", new CborObject.CborList(Collections.singletonList(
                    Bat.random(crypto.random).calculateId(crypto.hasher).join().toCbor())));
            friend.network.synchronizer.applyComplexUpdate(id, key, (s, c) -> IpfsTransaction.call(id, tid -> {
                WriterData wd = s.get(key).props.get();
                byte[] block = name.equals("other-bat") ? otherBat.serialize() : name.startsWith("not-a") ? garbage : list;
                return friend.network.dhtClient.put(id, key, block, crypto.hasher, tid)
                        .thenCompose(h -> name.endsWith("champ") ?
                                Futures.of(wd.withChamp(h)) :
                                friend.network.tree.put(wd, id, key, cap.getMapKey(), root.getPointer().fileAccess.committedHash(), h, tid))
                        .thenCompose(updated -> c.commit(id, key, updated, s.get(key), tid));
            }, friend.network.dhtClient)).join();
        }

        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext after = login(old.owner.username, old.password);
        Assert.assertFalse(after.hasEd25519Home().join());
        PublicKeyHash newHome = writer(after, old.home), newTeam = writer(after, old.team);
        // the second step reaches the valid folder through the shared with cache, without the others, so moves it
        // too, but the move isn't finished while they are left
        Assert.assertNotEquals(old.oldTeam, newTeam);
        Assert.assertTrue(owned(id, newHome).contains(newTeam));
        Assert.assertTrue(owned(id, newTeam).contains(old.oldTeam));
        Assert.assertTrue(after.isMovingToHybridWriters().join());
        Assert.assertTrue(Collections.disjoint(owned(id, newHome), invalid));
        Assert.assertTrue(owned(id, oldHome).containsAll(invalid));
        Assert.assertArrayEquals(old.files.get(old.home.resolve("small.bin")), read(after, old.home.resolve("small.bin")));
        Assert.assertArrayEquals(old.files.get(old.team.resolve("t.bin")), read(after, old.team.resolve("t.bin")));
    }

    /** A read that fails, here of the pointer of a hybrid space shared inside an Ed25519 one, in every attempt of a
     *  login, fails the move of the space around it rather than leaving the nested one under the retired writer, as
     *  it doesn't move again: the next login moves them together, so that revoking the share takes the key away
     */
    @Test
    public void aNestedSpaceThatCantBeReadMovesWithItsHolderLater() {
        aNestedSpaceThatCantBeReadMovesWithItsHolderLater(HybridMigrationTests::unreadable);
    }

    /** The same when the read can't reach the server and a cache answers it with nothing */
    @Test
    public void aNestedSpaceThatCantBeReachedMovesWithItsHolderLater() {
        aNestedSpaceThatCantBeReadMovesWithItsHolderLater(HybridMigrationTests::unreachable);
    }

    private void aNestedSpaceThatCantBeReadMovesWithItsHolderLater(Function<PublicKeyHash, NetworkAccess> device) {
        SigningKeyPair.HYBRID_WRITERS = false;
        String password = generatePassword(), friendPassword = generatePassword();
        UserContext owner = login(generateUsername(random), password);
        UserContext friend = login(generateUsername(random), friendPassword);
        friendBetweenGroups(Arrays.asList(owner), Arrays.asList(friend));
        Path home = PathUtil.get(owner.username), team = home.resolve("team"), inner = team.resolve("inner");
        mkdir(owner, home, "team");
        mkdir(owner, team, "inner");
        owner.shareWriteAccessWith(team, Collections.singleton(friend.username)).join();
        SigningKeyPair.HYBRID_WRITERS = true;
        owner.shareWriteAccessWith(inner, Collections.singleton(friend.username)).join();
        byte[] data = upload(owner, inner, "i.bin", 1000);
        PublicKeyHash id = owner.signer.publicKeyHash, oldTeam = writer(owner, team), space = writer(owner, inner);
        Assert.assertTrue(oldTeam.isIdentity());
        Assert.assertTrue(owned(id, oldTeam).contains(space));
        SigningPrivateKeyAndPublicHash friendsKey = login(friend.username, friendPassword).getByPath(inner).join().get().signingPair();
        Assert.assertEquals(space, friendsKey.publicKeyHash);

        UserContext stopped = ensureSignedUp(owner.username, password, device.apply(space), crypto);
        Assert.assertTrue(stopped.isMovingToHybridWriters().join());
        Assert.assertEquals(oldTeam, writer(stopped, team));

        UserContext after = login(owner.username, password);
        Assert.assertFalse(after.isMovingToHybridWriters().join());
        PublicKeyHash newTeam = writer(after, team);
        Assert.assertNotEquals(oldTeam, newTeam);
        Assert.assertTrue(owned(id, newTeam).contains(space));
        Assert.assertFalse(owned(id, oldTeam).contains(space));
        Assert.assertArrayEquals(data, read(after, inner.resolve("i.bin")));
        Assert.assertTrue(writes(id, friendsKey));
        after.unShareWriteAccess(inner, friend.username).join();
        Assert.assertTrue("A write with the revoked key was accepted", comesToBeRefused(id, friendsKey));
    }

    /** An account that has moved, with the key that a friend holds to the writer its shared folder left behind */
    private static class MovedAccount {
        final SmallAccount old = new SmallAccount();
        final PublicKeyHash id = old.owner.signer.publicKeyHash, oldHome = writer(old.owner, old.home), newHome, newTeam;
        final SigningPrivateKeyAndPublicHash retiredKey =
                login(old.friend.username, old.friendPassword).getByPath(old.team).join().get().signingPair();
        final FileRef toTeamFile = OldAccount.ref(old.owner, old.team.resolve("t.bin"));
        final UserContext owner;

        MovedAccount() {
            Assert.assertEquals(old.oldTeam, retiredKey.publicKeyHash);
            old.assertMigrated();
            owner = login(old.owner.username, old.password);
            newHome = writer(owner, old.home);
            newTeam = writer(owner, old.team);
            Assert.assertEquals(Optional.of(newTeam), writerData(id, old.oldTeam).successor);
            // the writer the folder left behind is owned by the one it moved to, so goes wherever that one does
            Assert.assertTrue(owned(id, newHome).contains(newTeam));
            Assert.assertFalse(owned(id, newHome).contains(old.oldTeam));
            Assert.assertTrue(owned(id, newTeam).contains(old.oldTeam));
            Assert.assertTrue(owned(id, oldHome).isEmpty());
            Assert.assertTrue(writes(id, retiredKey));
        }
    }

    /** Someone a folder was shared with for writing holds the key of the writer it had before it moved, which stays
     *  to lead old caps to it. Revoking their access takes that writer away with the one the folder moved to, so
     *  they can write neither it nor the successor it names, and the owner and the other sharees carry on
     */
    @Test
    public void revokingAWriteShareTakesAwayTheRetiredWriter() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String otherPassword = generatePassword();
        UserContext other = login(generateUsername(random), otherPassword);
        MovedAccount moved = new MovedAccount();
        SmallAccount old = moved.old;
        friendBetweenGroups(Arrays.asList(moved.owner), Arrays.asList(other));
        moved.owner.shareWriteAccessWith(old.team, Collections.singleton(other.username)).join();

        login(old.owner.username, old.password).unShareWriteAccess(old.team, old.friend.username).join();
        UserContext revoked = login(old.owner.username, old.password);
        Assert.assertNotEquals(moved.newTeam, writer(revoked, old.team));
        Assert.assertTrue("A write to the retired writer with the revoked key was accepted", comesToBeRefused(moved.id, moved.retiredKey));
        Assert.assertFalse("The revoked key renamed the retired writer's successor",
                writes(moved.id, moved.retiredKey, wd -> withSuccessor(wd, Optional.of(moved.id))));
        Set<PublicKeyHash> left = owned(moved.id, moved.newHome);
        Assert.assertFalse(left.contains(old.oldTeam) || left.contains(moved.newTeam));
        old.assertAllReadable(revoked);
        UserContext otherNow = login(other.username, otherPassword);
        Assert.assertArrayEquals(old.files.get(old.team.resolve("t.bin")), read(otherNow, old.team.resolve("t.bin")));
        byte[] written = upload(otherNow, old.team, "from-other.bin", 700);
        Assert.assertArrayEquals(written, read(login(old.owner.username, old.password), old.team.resolve("from-other.bin")));
        Assert.assertTrue(login(old.friend.username, old.friendPassword).getByPath(old.team).join().isEmpty());
    }

    /** The successor a writer names is written with its own key, which those it is shared with hold, so it doesn't
     *  decide what a revoke takes away. One who clears it before being revoked loses the retired writer all the
     *  same, and one who points another writer's at the revoked folder doesn't have the owner take that writer away
     */
    @Test
    public void aSuccessorDoesntDecideWhatARevokeTakesAway() {
        MovedAccount moved = new MovedAccount();
        SmallAccount old = moved.old;
        // a folder shared by a session with hybrid writers off: an Ed25519 writer under the hybrid home
        SigningKeyPair.HYBRID_WRITERS = false;
        Path legacy = old.home.resolve("legacy");
        mkdir(moved.owner, old.home, "legacy");
        moved.owner.shareWriteAccessWith(legacy, Collections.singleton(old.friend.username)).join();
        SigningPrivateKeyAndPublicHash legacyKey = login(old.friend.username, old.friendPassword).getByPath(legacy).join().get().signingPair();
        Assert.assertTrue(legacyKey.publicKeyHash.isIdentity());
        Assert.assertTrue(writes(moved.id, legacyKey, wd -> withSuccessor(wd, Optional.of(moved.newTeam))));
        Assert.assertTrue(writes(moved.id, moved.retiredKey, wd -> withSuccessor(wd, Optional.empty())));

        SigningKeyPair.HYBRID_WRITERS = true;
        login(old.owner.username, old.password).unShareWriteAccess(old.team, old.friend.username).join();
        Assert.assertTrue("The revoked key still writes the retired writer", comesToBeRefused(moved.id, moved.retiredKey));
        UserContext after = login(old.owner.username, old.password);
        Assert.assertTrue(owned(moved.id, writer(after, old.home)).contains(legacyKey.publicKeyHash));
        Assert.assertTrue(writes(moved.id, legacyKey));
        byte[] written = upload(after, legacy, "still-ours.bin", 600);
        Assert.assertArrayEquals(written, read(login(old.friend.username, old.friendPassword), legacy.resolve("still-ours.bin")));
    }

    /** Moving a moved folder into another writing space, keeping who it is shared with, keeps its retired writer,
     *  which goes with the writer the folder moved to
     */
    @Test
    public void movingAMovedFolderKeepsItsRetiredWriter() {
        MovedAccount moved = new MovedAccount();
        SmallAccount old = moved.old;
        Path target = old.home.resolve("target");
        mkdir(moved.owner, old.home, "target");
        moved.owner.shareWriteAccessWith(target, Collections.singleton(old.friend.username)).join();
        UserContext owner = login(old.owner.username, old.password);
        owner.getByPath(old.team).join().get().moveTo(owner.getByPath(target).join().get(),
                owner.getByPath(old.home).join().get(), old.team, "team", owner, () -> Futures.of(true)).join();

        UserContext after = login(old.owner.username, old.password);
        Assert.assertEquals(moved.newTeam, writer(after, target.resolve("team")));
        Assert.assertTrue(owned(moved.id, writer(after, target)).contains(moved.newTeam));
        Assert.assertTrue(owned(moved.id, moved.newTeam).contains(old.oldTeam));
        Assert.assertFalse(owned(moved.id, writer(after, old.home)).contains(old.oldTeam));
        Assert.assertTrue(writes(moved.id, moved.retiredKey));
        Path there = target.resolve("team").resolve("t.bin");
        Assert.assertArrayEquals(old.files.get(old.team.resolve("t.bin")), read(after, there));
        Assert.assertArrayEquals(old.files.get(old.team.resolve("t.bin")), read(login(old.friend.username, old.friendPassword), there));
        Assert.assertArrayEquals(old.files.get(old.team.resolve("t.bin")),
                readFile(after, after.network.getFile(moved.toTeamFile.cap, old.owner.username).join().get()));
    }

    /** So does deleting it */
    @Test
    public void deletingAMovedFolderTakesAwayItsRetiredWriter() {
        MovedAccount moved = new MovedAccount();
        SmallAccount old = moved.old;
        UserContext owner = login(old.owner.username, old.password);
        owner.getByPath(old.team).join().get().remove(owner.getByPath(old.home).join().get(), old.team, owner).join();

        Assert.assertTrue("The retired writer of a deleted folder is still written", comesToBeRefused(moved.id, moved.retiredKey));
        UserContext after = login(old.owner.username, old.password);
        Assert.assertTrue(after.getByPath(old.team).join().isEmpty());
        Set<PublicKeyHash> left = owned(moved.id, writer(after, old.home));
        Assert.assertFalse(left.contains(old.oldTeam) || left.contains(moved.newTeam));
    }

    /** Sharing for writing the folder that holds a moved writing space gives the folder a writer of its own, which
     *  the space goes under, and the writer the space left behind goes with it: caps to the space from before the move
     *  still read
     */
    @Test
    public void aRetiredWriterStaysWithItsSpaceWhenItsHolderBecomesASpace() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String password = generatePassword(), friendPassword = generatePassword();
        UserContext owner = login(generateUsername(random), password);
        UserContext friend = login(generateUsername(random), friendPassword);
        friendBetweenGroups(Arrays.asList(owner), Arrays.asList(friend));
        Path home = PathUtil.get(owner.username), outer = home.resolve("outer"), inner = outer.resolve("inner");
        mkdir(owner, home, "outer");
        mkdir(owner, outer, "inner");
        owner.shareWriteAccessWith(inner, Collections.singleton(friend.username)).join();
        byte[] data = upload(owner, inner, "i.bin", 1000);
        FileRef toInnerFile = OldAccount.ref(owner, inner.resolve("i.bin"));
        PublicKeyHash id = owner.signer.publicKeyHash, oldInner = writer(owner, inner);

        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext moved = login(owner.username, password);
        PublicKeyHash newInner = writer(moved, inner);
        Assert.assertNotEquals(oldInner, newInner);
        Assert.assertTrue(owned(id, newInner).contains(oldInner));

        moved.shareWriteAccessWith(outer, Collections.singleton(friend.username)).join();
        UserContext after = login(owner.username, password);
        PublicKeyHash outerWriter = writer(after, outer);
        Assert.assertNotEquals(writer(after, home), outerWriter);
        Assert.assertEquals(newInner, writer(after, inner));
        Assert.assertTrue(owned(id, outerWriter).contains(newInner));
        Assert.assertTrue(owned(id, newInner).contains(oldInner));
        service.gc.collect(x -> Futures.of(true));
        Assert.assertArrayEquals(data, readFile(after, after.network.getFile(toInnerFile.cap, owner.username).join().get()));
    }

    /** A legacy account's password change gives it a new identity, which takes over each key the old one owns, and
     *  only the home's key is at hand. After the move to hybrid writers the identity owns only the home's new writer,
     *  which owns the one it left behind, so the change works
     */
    @Test
    public void aLegacyAccountChangesItsPasswordOnceItsHomeHasMoved() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String username = generateUsername(random), password = generatePassword(), newPassword = generatePassword();
        UserContext legacy = UserContext.signUpGeneral(username, password, "", Optional.empty(), id -> {}, Optional.empty(),
                java.time.LocalDate.now().plusMonths(2), network.clear(), crypto, SecretGenerationAlgorithm.getLegacy(crypto.random), x -> {}).join();
        Path home = PathUtil.get(username);
        byte[] data = upload(legacy, home, "a.bin", 1500);
        PublicKeyHash oldHome = writer(legacy, home);

        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext moved = login(username, password);
        Assert.assertFalse(moved.hasEd25519Home().join());
        Assert.assertFalse(moved.isMovingToHybridWriters().join());
        PublicKeyHash id = moved.signer.publicKeyHash, newHome = writer(moved, home);
        Assert.assertTrue(owned(id, id).contains(newHome));
        Assert.assertFalse(owned(id, id).contains(oldHome));
        Assert.assertTrue(owned(id, newHome).contains(oldHome));

        moved.changePassword(password, newPassword, UserTests::noMfa).join();
        UserContext after = login(username, newPassword);
        Assert.assertNotEquals(id, after.signer.publicKeyHash);
        Assert.assertArrayEquals(data, read(after, home.resolve("a.bin")));
        Assert.assertFalse(after.isMovingToHybridWriters().join());
    }

    /** A write grant holds a cap under the old writer, whose signer no longer writes the folder: it writes with the
     *  signer of the space the folder is in now
     */
    @Test
    public void anAppsWriteGrantWritesAfterTheMove() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String password = generatePassword();
        UserContext owner = login(generateUsername(random), password);
        Path notes = PathUtil.get(owner.username).resolve("notes");
        mkdir(owner, notes.getParent(), "notes");
        GrantInfo grant = App.init(owner, "notes").join()
                .addGrant(owner.getByPath(notes).join().get(), "/" + owner.username + "/notes", true, true).join();

        SigningKeyPair.HYBRID_WRITERS = true;
        UserContext after = login(owner.username, password);
        Assert.assertFalse(after.isMovingToHybridWriters().join());
        byte[] data = "written after the move".getBytes();
        Assert.assertTrue(App.init(after, "notes").join().writeGranted(grant.grantId, "a.txt", data).join());
        Assert.assertArrayEquals(data, read(login(owner.username, password), notes.resolve("a.txt")));
    }

    /** A read that fails while finding where a write grant's folder has moved to leaves the grant stale, as a read
     *  of the folder itself that fails does
     */
    @Test
    public void anAppsWriteGrantThatCantBeFollowedIsStale() {
        SigningKeyPair.HYBRID_WRITERS = false;
        String password = generatePassword();
        UserContext owner = login(generateUsername(random), password);
        Path notes = PathUtil.get(owner.username).resolve("notes");
        mkdir(owner, notes.getParent(), "notes");
        PublicKeyHash oldHome = writer(owner, notes.getParent());
        GrantInfo grant = App.init(owner, "notes").join()
                .addGrant(owner.getByPath(notes).join().get(), "/" + owner.username + "/notes", true, true).join();

        SigningKeyPair.HYBRID_WRITERS = true;
        Assert.assertFalse(login(owner.username, password).isMovingToHybridWriters().join());
        NetworkAccess unreadable = device(WORKS,
                (call, a) -> call.startsWith("getPointer") && Arrays.asList(a).contains(oldHome) ? "Read failed" : null,
                WORKS);
        App app = App.init(ensureSignedUp(owner.username, password, unreadable, crypto), "notes").join();
        try {
            app.writeGranted(grant.grantId, "a.txt", "written".getBytes()).join();
            Assert.fail("A write through a grant whose folder couldn't be read");
        } catch (CompletionException expected) {}
        Assert.assertTrue(app.isGrantStale(grant.grantId));
    }
}
