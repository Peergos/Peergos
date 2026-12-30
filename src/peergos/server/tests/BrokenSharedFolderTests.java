package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

/** Someone with write access to a folder holds the signing key of its writing space, so can write any tree there.
 *  Whatever they write, its owner must still be able to list, delete and revoke it.
 */
public class BrokenSharedFolderTests {
    private static Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    private static UserService service;
    private static final Crypto crypto = Main.initCrypto();
    private final Random random = new Random();

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    private UserContext signIn(String username) {
        NetworkAccess network = NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
        return PeergosNetworkUtils.ensureSignedUp(username, "password", network, crypto);
    }

    /** An owner with a/b, holding two files, shared with write access with a writer, and the writer's view of b */
    private Pair<UserContext, UserContext> sharedFolder(String prefix) {
        String suffix = "" + Math.abs(random.nextInt() % 1_000_000);
        UserContext owner = signIn(prefix + "o" + suffix);
        UserContext writer = signIn(prefix + "w" + suffix);
        PeergosNetworkUtils.friendBetweenGroups(List.of(owner), List.of(writer));
        owner.getUserRoot().join().mkdir("a", owner.network, false, owner.mirrorBatId(), crypto).join();
        Path a = PathUtil.get(owner.username, "a");
        mkdir(owner, a, "b");
        mkdir(owner, a, "sibling");
        Path b = a.resolve("b");
        upload(owner, b, "one.txt");
        upload(owner, b, "two.txt");
        owner.shareWriteAccessWith(b, Set.of(writer.username)).join();
        return new Pair<>(owner, signIn(writer.username));
    }

    @Test
    public void aFolderWhoseChunksLoopCanBeListedAndRevoked() {
        Pair<UserContext, UserContext> users = sharedFolder("l");
        UserContext owner = users.left, writer = users.right;
        Path a = PathUtil.get(owner.username, "a"), b = a.resolve("b");
        FileWrapper writersB = writer.getByPath(b).join().get();
        SigningPrivateKeyAndPublicHash oldKey = writersB.signingPair();
        loopBackToItself(writer, writersB);

        UserContext fresh = signIn(owner.username);
        Assert.assertEquals(Set.of("one.txt", "two.txt"), names(fresh, b));
        Assert.assertEquals(Set.of("b", "sibling"), names(fresh, a));
        Assert.assertTrue(fresh.getByPath(b.resolve("two.txt")).join().isPresent());
        Assert.assertTrue(fresh.getByPath(b.resolve("absent")).join().isEmpty());

        fresh.unShareWriteAccessWith(b, Set.of(writer.username)).join();
        UserContext after = signIn(owner.username);
        Assert.assertEquals(Set.of("one.txt", "two.txt"), names(after, b));
        Assert.assertNotEquals(oldKey.publicKeyHash, after.getByPath(b).join().get().writer());
        Threads.sleep(2_000);
        Assert.assertFalse("the revoked key can still move its pointer", movePointer(owner, oldKey));
    }

    @Test
    public void aFolderWhoseChunksLoopCanBeDeleted() {
        Pair<UserContext, UserContext> users = sharedFolder("d");
        UserContext owner = users.left, writer = users.right;
        Path a = PathUtil.get(owner.username, "a"), b = a.resolve("b");
        loopBackToItself(writer, writer.getByPath(b).join().get());

        UserContext fresh = signIn(owner.username);
        FileWrapper folder = fresh.getByPath(b).join().get();
        folder.remove(fresh.getByPath(a).join().get(), b, fresh).join();
        UserContext after = signIn(owner.username);
        Assert.assertEquals(Set.of("sibling"), names(after, a));
        mkdir(after, a, "b");
        Assert.assertTrue(after.getByPath(b).join().isPresent());
    }

    @Test
    public void aFolderWhoseRootNodeIsGoneCanBeDetached() {
        Pair<UserContext, UserContext> users = sharedFolder("r");
        UserContext owner = users.left, writer = users.right;
        Path a = PathUtil.get(owner.username, "a"), b = a.resolve("b");
        FileWrapper writersB = writer.getByPath(b).join().get();
        PublicKeyHash removedWriter = writersB.writer();
        deleteRootNode(writer, writersB);

        UserContext fresh = signIn(owner.username);
        Assert.assertEquals("the parent still lists", Set.of("sibling"), names(fresh, a));
        Assert.assertTrue(RemoveUnreachableChild.removeUnreachableChild(fresh, a, "b", false));

        UserContext after = signIn(owner.username);
        Assert.assertFalse(isOwnedBy(after, after.getByPath(a).join().get().writer(), removedWriter));
        mkdir(after, a, "b");
        Assert.assertTrue(after.getByPath(b).join().isPresent());
    }

    @Test
    public void aFolderWhoseNestedSpaceWasUnlinkedCanBeRevoked() {
        revokeAfterUnlinking("u", false);
    }

    /** An entry for the nested space proves nothing by itself: the server lets go of the space all the same */
    @Test
    public void aFolderWithAFalseProofForItsNestedSpaceCanBeRevoked() {
        revokeAfterUnlinking("f", true);
    }

    private void revokeAfterUnlinking(String prefix, boolean falseProof) {
        Pair<UserContext, UserContext> users = sharedFolder(prefix);
        UserContext owner = users.left, writer = users.right;
        Path b = PathUtil.get(owner.username, "a", "b"), c = b.resolve("c");
        mkdir(owner, b, "c");
        upload(owner, c, "three.txt");
        owner.shareWriteAccessWith(c, Set.of()).join();
        SigningPrivateKeyAndPublicHash oldB = writer.getByPath(b).join().get().signingPair();
        SigningPrivateKeyAndPublicHash oldC = writer.getByPath(c).join().get().signingPair();
        unlink(writer, owner.signer.publicKeyHash, oldB, oldC.publicKeyHash, falseProof);
        Threads.sleep(2_000);

        signIn(owner.username).unShareWriteAccessWith(b, Set.of(writer.username)).join();
        UserContext after = signIn(owner.username);
        Assert.assertEquals(Set.of("one.txt", "two.txt", "c"), names(after, b));
        upload(after, c, "four.txt");
        Assert.assertEquals(Set.of("three.txt", "four.txt"), names(after, c));
        Assert.assertTrue(signIn(writer.username).getByPath(b).join().isEmpty());
        Threads.sleep(2_000);
        for (SigningPrivateKeyAndPublicHash old : List.of(oldC, oldB))
            Assert.assertFalse("a revoked key can still move its pointer", movePointer(owner, old));
    }

    /** Nobody misbehaves here: anyone with write access may delete and rename what is in a folder */
    @Test
    public void aFolderWhoseSharedItemsWereDeletedOrRenamedCanBeRevoked() {
        Pair<UserContext, UserContext> users = sharedFolder("g");
        UserContext owner = users.left, writer = users.right;
        Path b = PathUtil.get(owner.username, "a", "b");
        for (String name : List.of("deleted", "renamed", "folder", "replaced")) {
            mkdir(owner, b, name);
            upload(owner, b.resolve(name), "x.txt");
        }
        upload(owner, b, "read.txt");
        owner.shareReadAccessWith(b.resolve("read.txt"), Set.of(writer.username)).join();
        owner.shareWriteAccessWith(b.resolve("folder"), Set.of(writer.username)).join();
        owner.shareWriteAccessWith(b.resolve("replaced"), Set.of(writer.username)).join();
        link(owner, b.resolve("renamed"));
        link(owner, b.resolve("deleted").resolve("x.txt"));
        LinkProperties several = link(owner, b.resolve("one.txt"), b.resolve("two.txt"));

        UserContext member = signIn(writer.username);
        for (String name : List.of("deleted", "folder", "replaced", "read.txt", "one.txt"))
            member.getByPath(b.resolve(name)).join().get()
                    .remove(member.getByPath(b).join().get(), b.resolve(name), member).join();
        member.getByPath(b.resolve("renamed")).join().get()
                .rename("other", member.getByPath(b).join().get(), b.resolve("renamed"), member).join();
        mkdir(member, b, "replaced");

        signIn(owner.username).unShareWriteAccessWith(b, Set.of(writer.username)).join();
        Assert.assertTrue(signIn(writer.username).getByPath(b).join().isEmpty());
        UserContext after = signIn(owner.username);
        Assert.assertEquals(Set.of("two.txt", "other", "replaced"), names(after, b));
        UserContext guest = UserContext.fromSecretLinkV2(several.toLinkString(owner.signer.publicKeyHash),
                () -> Futures.of(""), after.network.clear(), crypto).join();
        Assert.assertTrue("a link keeps the items that are left", guest.getByPath(b.resolve("two.txt")).join().isPresent());
        after.deleteSecretLink(several.label, b.resolve("two.txt"), false).join();
    }

    /** What the owner has renamed is still shared, so taking someone else off must not end that share or link */
    @Test
    public void whatTheOwnerHasRenamedStaysShared() {
        Pair<UserContext, UserContext> users = sharedFolder("n");
        UserContext owner = users.left, writer = users.right;
        UserContext reader = signIn("nr" + Math.abs(random.nextInt() % 1_000_000));
        PeergosNetworkUtils.friendBetweenGroups(List.of(owner), List.of(reader));
        Path b = PathUtil.get(owner.username, "a", "b"), sibling = b.resolveSibling("sibling");
        mkdir(owner, b, "before");
        upload(owner, b.resolve("before"), "shared.txt");
        upload(owner, sibling, "linked.txt");
        owner.shareReadAccessWith(b.resolve("before").resolve("shared.txt"), Set.of(reader.username)).join();
        LinkProperties several = link(owner, b.resolve("before").resolve("shared.txt"), b.resolve("one.txt"), sibling.resolve("linked.txt"));
        rename(owner, b.resolve("before"), "after");
        rename(owner, sibling, "beside");

        signIn(owner.username).unShareWriteAccessWith(b, Set.of(writer.username)).join();
        UserContext after = signIn(owner.username);
        Path shared = b.resolve("after").resolve("shared.txt"), linked = b.resolveSibling("beside").resolve("linked.txt");
        Assert.assertTrue(signIn(reader.username).getByPath(shared).join().isPresent());
        UserContext guest = UserContext.fromSecretLinkV2(several.toLinkString(owner.signer.publicKeyHash),
                () -> Futures.of(""), after.network.clear(), crypto).join();
        for (Path item : List.of(shared, b.resolve("one.txt"), linked))
            Assert.assertTrue(item + " is still in the link", guest.getByPath(item).join().isPresent());
        after.unShareReadAccessWith(shared, Set.of(reader.username)).join();
        Assert.assertTrue(signIn(reader.username).getByPath(shared).join().isEmpty());
    }

    private static void rename(UserContext owner, Path item, String name) {
        owner.getByPath(item).join().get().rename(name, owner.getByPath(item.getParent()).join().get(), item, owner).join();
    }

    private static LinkProperties link(UserContext owner, Path... items) {
        return owner.createSecretLink(Stream.of(items).map(Path::toString).collect(Collectors.toList()), List.of(),
                Optional.empty(), Optional.empty(), "", false).join();
    }

    @Test
    public void aFolderOfManyChunksIsNotTakenForALoop() {
        int originalMaxLinks = CryptreeNode.getMaxChildLinksPerBlob();
        CryptreeNode.setMaxChildLinkPerBlob(3);
        try {
            Pair<UserContext, UserContext> users = sharedFolder("m");
            UserContext owner = users.left, writer = users.right;
            Path b = PathUtil.get(owner.username, "a", "b");
            Set<String> expected = new HashSet<>(Set.of("one.txt", "two.txt"));
            for (int i = 0; i < 9; i++) {
                upload(owner, b, "f" + i);
                expected.add("f" + i);
            }
            Assert.assertEquals(expected, names(owner, b));
            Assert.assertTrue(owner.getByPath(b.resolve("f8")).join().isPresent());

            // in a later chunk, so the rename and the delete walk along the chunks to find it
            FileWrapper folder = owner.getByPath(b).join().get();
            owner.getByPath(b.resolve("f7")).join().get().rename("g7", folder, b.resolve("f7"), owner).join();
            folder = owner.getByPath(b).join().get();
            owner.getByPath(b.resolve("f8")).join().get().remove(folder, b.resolve("f8"), owner).join();
            expected.remove("f7");
            expected.add("g7");
            expected.remove("f8");
            Assert.assertEquals(expected, names(signIn(owner.username), b));

            owner.unShareWriteAccessWith(b, Set.of(writer.username)).join();
            UserContext after = signIn(owner.username);
            Assert.assertEquals(expected, names(after, b));

            Path a = b.getParent();
            after.getByPath(b).join().get().remove(after.getByPath(a).join().get(), b, after).join();
            Assert.assertEquals(Set.of("sibling"), names(signIn(owner.username), a));
        } finally {
            CryptreeNode.setMaxChildLinkPerBlob(originalMaxLinks);
        }
    }

    @Test
    public void aChangedFragmentIsRefused() {
        RAMStorage ram = new RAMStorage(crypto.hasher);
        PublicKeyHash owner = new PublicKeyHash(new Cid(1, Cid.Codec.DagCbor, Multihash.Type.id, new byte[0]));
        byte[] data = new byte[1024];
        random.nextBytes(data);
        Cid hash = new Cid(1, Cid.Codec.Raw, Multihash.Type.sha2_256, crypto.hasher.sha256(data).join());
        byte[] changed = Arrays.copyOf(data, data.length);
        changed[0] ^= 1;
        ContentAddressedStorage tampering = new DelegatingStorage(ram) {
            @Override
            public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash o, Cid h, Optional<BatWithId> bat) {
                return Futures.of(Optional.of(changed));
            }

            @Override
            public CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash o, List<Cid> hashes,
                                                                               List<BatWithId> bats, Hasher h,
                                                                               ProgressConsumer<Long> monitor,
                                                                               double spaceIncreaseFactor) {
                return NetworkAccess.downloadFragments(o, hashes, bats, this, h, monitor, spaceIncreaseFactor);
            }

            @Override
            public ContentAddressedStorage directToOrigin() {
                return this;
            }
        };
        for (ContentAddressedStorage verifying : List.of(
                new HashVerifyingStorage(tampering, crypto.hasher),
                new CachingVerifyingStorage(tampering, 100 * 1024, 100, List.of(hash), crypto.hasher))) {
            String refusal;
            try {
                verifying.downloadFragments(owner, List.of(hash), List.of(), crypto.hasher, x -> {}, 1.0).join();
                refusal = "";
            } catch (Exception e) {
                refusal = peergos.shared.util.Exceptions.getRootCause(e).getMessage();
            }
            Assert.assertTrue(verifying.getClass().getSimpleName() + " accepted a fragment that doesn't match its hash",
                    refusal.contains("Incorrect hash"));
        }
    }

    /** Rewrite a folder's first chunk with its next chunk link pointing back at itself */
    private static void loopBackToItself(UserContext writer, FileWrapper dir) {
        NetworkAccess network = writer.network;
        WritableAbsoluteCapability cap = dir.writableFilePointer();
        CryptreeNode node = dir.getPointer().fileAccess;
        SymmetricKey parentKey = node.getParentKey(cap.rBaseKey);
        List<NamedRelativeCapability> links = node.getDirectChildrenCapabilities(cap, dir.version, network).join().stream()
                .map(n -> new NamedRelativeCapability(n.name, cap.relativise(n.cap), n.isDir, n.mimetype, n.created))
                .collect(Collectors.toList());
        RelativeCapability self = RelativeCapability.buildSubsequentChunk(cap.getMapKey(), cap.bat, cap.rBaseKey);
        SigningPrivateKeyAndPublicHash signer = dir.signingPair();
        CryptreeNode.DirAndChildren looped = CryptreeNode.createDir(node.committedHash(), cap.rBaseKey, cap.wBaseKey.get(),
                Optional.of(signer), node.getProperties(parentKey), node.getParentCapability(cap.rBaseKey), parentKey, self,
                new CryptreeNode.ChildrenLinks(links), cap.bat, node.mirrorBatId(), crypto.random, crypto.hasher).join();
        network.synchronizer.applyComplexUpdate(cap.owner, signer, (v, c) -> IpfsTransaction.call(cap.owner,
                tid -> looped.commit(v, c, cap, signer, network, tid), network.dhtClient)).join();
    }

    private static void deleteRootNode(UserContext writer, FileWrapper dir) {
        NetworkAccess network = writer.network;
        WritableAbsoluteCapability cap = dir.writableFilePointer();
        SigningPrivateKeyAndPublicHash signer = dir.signingPair();
        network.synchronizer.applyComplexUpdate(cap.owner, signer, (v, c) -> IpfsTransaction.call(cap.owner,
                tid -> network.deleteChunk(v, c, dir.getPointer().fileAccess, cap.owner, cap.getMapKey(), signer, tid),
                network.dhtClient)).join();
    }

    /** Take a nested space out of the keys a folder owns, or leave an entry there that proves nothing */
    private static void unlink(UserContext writer, PublicKeyHash owner, SigningPrivateKeyAndPublicHash folder,
                               PublicKeyHash nested, boolean falseProof) {
        NetworkAccess network = writer.network;
        network.synchronizer.applyComplexUpdate(owner, folder, (v, c) -> CryptreeNode.deAuthoriseSigner(owner, folder, nested, network, v, c)
                .thenCompose(s -> ! falseProof ? Futures.of(s) : IpfsTransaction.call(owner,
                        tid -> s.get(folder).props.get().addOwnedKeyAndCommit(owner, folder, new OwnerProof(nested, new byte[96]),
                                s.get(folder).hash, s.get(folder).sequence, network, c, tid), network.dhtClient))).join();
    }

    private static boolean movePointer(UserContext owner, SigningPrivateKeyAndPublicHash key) {
        PublicKeyHash ownerKey = owner.signer.publicKeyHash;
        PointerUpdate current = service.mutable.getPointerTarget(ownerKey, key.publicKeyHash, service.storage).join();
        PointerUpdate move = new PointerUpdate(current.updated, MaybeMultihash.empty(), current.sequence.map(s -> s + 1));
        try {
            return service.mutable.setPointer(ownerKey, key, move).join();
        } catch (Exception refused) {
            return false;
        }
    }

    private static Set<String> names(UserContext context, Path dir) {
        return context.getByPath(dir).join().get().getChildren(crypto.hasher, context.network).join().stream()
                .map(FileWrapper::getName)
                .collect(Collectors.toSet());
    }

    private static boolean isOwnedBy(UserContext context, PublicKeyHash parent, PublicKeyHash child) {
        return UserContext.getWriterData(context.network, context.signer.publicKeyHash, parent).join()
                .props.get()
                .directOwnedKeys(context.signer.publicKeyHash, context.network.dhtClient, crypto.hasher).join()
                .contains(child);
    }

    private static void mkdir(UserContext context, Path parent, String name) {
        FileWrapper dir = context.getByPath(parent).join().get();
        dir.mkdir(name, context.network, false, dir.mirrorBatId(), crypto).join();
    }

    private static void upload(UserContext context, Path parent, String name) {
        byte[] data = ("contents of " + name).getBytes();
        context.getByPath(parent).join().get()
                .uploadOrReplaceFile(name, AsyncReader.build(data), data.length, context.network, crypto,
                        () -> false, x -> {}).join();
    }
}
