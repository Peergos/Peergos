package peergos.server.tests;

import peergos.shared.crypto.asymmetric.SigningDomain;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;

import static peergos.server.tests.PeergosNetworkUtils.ensureSignedUp;
import static peergos.server.tests.PeergosNetworkUtils.generateUsername;

/** The repair for a drive that already has a writing space with no pointer, which no amount of
 *  fixing the code that emptied it can undo. The state is built here the way it arises: the
 *  pointer is set to empty while the parent still links to a capability naming that writer.
 */
public class RemoveUnreachableChildTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.buildArgs().with("useIPFS", "false");
    private static UserService service;
    private static NetworkAccess network;
    private static final Random random = new Random(91);

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
        network = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    @Test
    public void detachesAChildWhoseWritingSpaceHasNoPointer() {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network, crypto);
        String username = context.username;
        Path a = PathUtil.get(username, "a");
        Path b = a.resolve("b");

        mkdir(context, PathUtil.get(username), "a");
        mkdir(context, a, "b");
        mkdir(context, a, "sibling");
        context.shareWriteAccessWith(b, new HashSet<>()).join();
        uploadFile(context, b, "file.txt");

        PublicKeyHash dead = context.getByPath(b).join().get().writer();
        emptyPointer(context, context.getByPath(b).join().get().signingPair());

        // the parent still lists, without it, but its link to the dead writer stays until removed
        Assert.assertEquals(Set.of("sibling"), listedNames(context, a));
        Assert.assertTrue(linkedNames(context, a).contains("b"));

        Assert.assertTrue(RemoveUnreachableChild.removeUnreachableChild(context, a, "b", false));

        // the parent opens again, keeps its other children, and has dropped the dead owned key
        Assert.assertFalse(listingFails(context, a));
        Assert.assertTrue(context.getByPath(a.resolve("sibling")).join().isPresent());
        Assert.assertTrue(context.getByPath(b).join().isEmpty());
        Assert.assertFalse(isOwnedBy(context, context.getByPath(a).join().get().writer(), dead));

        // and the drive stays usable afterwards
        mkdir(context, a, "b");
        Assert.assertTrue(context.getByPath(b).join().isPresent());
    }

    @Test
    public void refusesToDetachAHealthyChild() {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network, crypto);
        String username = context.username;
        Path a = PathUtil.get(username, "a");
        Path b = a.resolve("b");

        mkdir(context, PathUtil.get(username), "a");
        mkdir(context, a, "b");
        context.shareWriteAccessWith(b, new HashSet<>()).join();

        try {
            RemoveUnreachableChild.removeUnreachableChild(context, a, "b", false);
            Assert.fail("removed a child that was perfectly reachable");
        } catch (IllegalStateException e) {
            Assert.assertTrue(e.getMessage(), e.getMessage().contains("still has a pointer"));
        }
        Assert.assertTrue(context.getByPath(b).join().isPresent());
    }

    @Test
    public void detachesAChildInTheSameWritingSpaceWhoseMetadataIsGone() {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network, crypto);
        String username = context.username;
        Path a = PathUtil.get(username, "a");

        mkdir(context, PathUtil.get(username), "a");
        uploadFile(context, a, "X.mscz_saving");
        uploadFile(context, a, "sibling.txt");
        deleteDataKeepingLink(context, a, "X.mscz_saving");
        Assert.assertTrue(linkedNames(context, a).contains("X.mscz_saving"));
        Assert.assertTrue(context.getByPath(a.resolve("X.mscz_saving")).join().isEmpty());

        Assert.assertTrue(RemoveUnreachableChild.removeUnreachableChild(context, a, "X.mscz_saving", false));

        Assert.assertFalse(linkedNames(context, a).contains("X.mscz_saving"));
        Assert.assertTrue(context.getByPath(a.resolve("sibling.txt")).join().isPresent());
        uploadFile(context, a, "X.mscz_saving");
        Assert.assertTrue(context.getByPath(a.resolve("X.mscz_saving")).join().isPresent());
    }

    @Test
    public void refusesToDetachAHealthyChildInTheSameWritingSpace() {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network, crypto);
        String username = context.username;
        Path a = PathUtil.get(username, "a");

        mkdir(context, PathUtil.get(username), "a");
        uploadFile(context, a, "file.txt");

        try {
            RemoveUnreachableChild.removeUnreachableChild(context, a, "file.txt", false);
            Assert.fail("removed a child that was perfectly reachable");
        } catch (IllegalStateException e) {
            Assert.assertTrue(e.getMessage(), e.getMessage().contains("metadata is present"));
        }
        Assert.assertTrue(context.getByPath(a.resolve("file.txt")).join().isPresent());
    }

    @Test
    public void dryRunChangesNothing() {
        UserContext context = ensureSignedUp(generateUsername(random), "password", network, crypto);
        String username = context.username;
        Path a = PathUtil.get(username, "a");
        Path b = a.resolve("b");

        mkdir(context, PathUtil.get(username), "a");
        mkdir(context, a, "b");
        context.shareWriteAccessWith(b, new HashSet<>()).join();
        emptyPointer(context, context.getByPath(b).join().get().signingPair());

        Assert.assertTrue(RemoveUnreachableChild.removeUnreachableChild(context, a, "b", true));
        Assert.assertTrue("a dry run repaired the drive", linkedNames(context, a).contains("b"));
    }

    /** Set a writing space's pointer to empty, which is what an interrupted revocation leaves. */
    private static void emptyPointer(UserContext context, SigningPrivateKeyAndPublicHash signer) {
        PublicKeyHash owner = context.signer.publicKeyHash;
        NetworkAccess network = context.network;
        PointerUpdate current = network.mutable
                .getPointerTarget(owner, signer.publicKeyHash, network.dhtClient).join();
        PointerUpdate cas = new PointerUpdate(current.updated, MaybeMultihash.empty(),
                PointerUpdate.increment(current.sequence));
        byte[] signed = signer.secret.signMessage(cas.serialize(), SigningDomain.POINTER).join();
        Assert.assertTrue(network.mutable.setPointer(owner, signer.publicKeyHash, signed).join());
        network.synchronizer.clear();
    }

    /** Delete a file's data but leave its parent's link to it, which is what a half applied delete leaves. */
    private static void deleteDataKeepingLink(UserContext context, Path parent, String name) {
        FileWrapper file = context.getByPath(parent.resolve(name)).join().get();
        FileWrapper dir = context.getByPath(parent).join().get();
        context.network.synchronizer.applyComplexUpdate(file.owner(), dir.signingPair(),
                (v, c) -> IpfsTransaction.call(file.owner(),
                        tid -> FileWrapper.deleteAllChunks(file.writableFilePointer(), dir.signingPair(), tid,
                                crypto.hasher, context.network, v, c), context.network.dhtClient)).join();
    }

    private static Set<String> linkedNames(UserContext context, Path dir) {
        FileWrapper folder = context.getByPath(dir).join().get();
        return folder.getChildrenCapabilities(crypto.hasher, context.network).join().stream()
                .map(c -> c.name.name)
                .collect(java.util.stream.Collectors.toSet());
    }

    private static Set<String> listedNames(UserContext context, Path dir) {
        return context.getByPath(dir).join().get().getChildren(crypto.hasher, context.network).join().stream()
                .map(FileWrapper::getName)
                .collect(java.util.stream.Collectors.toSet());
    }

    private static boolean listingFails(UserContext context, Path dir) {
        try {
            context.getByPath(dir).join().get().getChildren(crypto.hasher, context.network).join();
            return false;
        } catch (Exception e) {
            return peergos.shared.util.Exceptions.getRootCause(e).getMessage().contains("not present in snapshot");
        }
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

    private static void uploadFile(UserContext context, Path parent, String name) {
        byte[] data = "Some text".getBytes();
        context.getByPath(parent).join().get()
                .uploadOrReplaceFile(name, AsyncReader.build(data), data.length, context.network, crypto,
                        () -> false, x -> {}).join();
    }
}
