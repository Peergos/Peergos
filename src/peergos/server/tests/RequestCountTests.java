package peergos.server.tests;

import peergos.shared.routing.IdentityRouting;
import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.display.*;
import peergos.shared.mutable.*;
import peergos.shared.social.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

public class RequestCountTests {

    private static final Crypto crypto = Main.initCrypto();
    private static Args args = UserTests.buildArgs();
    private static UserService service;
    private Random random = new Random();
    private final NetworkAccess network;
    private final RequestCountingStorage storageCounter;

    public RequestCountTests() {
        RequestCountingStorage requestCounter = new RequestCountingStorage(service.storage);
        this.storageCounter = requestCounter;
        this.network = network(requestCounter, 20 * 1024 * 1024);
    }

    private static NetworkAccess network(RequestCountingStorage requestCounter, int bufferSize) {
        CachingVerifyingStorage dhtClient = new CachingVerifyingStorage(requestCounter, 50 * 1024, 1_000, service.storage.ids().join(), crypto.hasher);

        BufferedStorage blockBuffer = new BufferedStorage(dhtClient, hasher);
        MutablePointers unbufferedMutable = new CachingPointers(service.mutable, 7_000);
        BufferedPointers mutableBuffer = new BufferedPointers(unbufferedMutable);
        WriteSynchronizer synchronizer = new WriteSynchronizer(mutableBuffer, blockBuffer, hasher);
        MutableTree tree = new MutableTreeImpl(mutableBuffer, blockBuffer, hasher, synchronizer);

        return new BufferedNetworkAccess(blockBuffer, mutableBuffer, bufferSize, service.coreNode, service.account, service.social,
                unbufferedMutable, service.bats, Optional.empty(), tree, synchronizer, service.controller, service.usage,
                service.serverMessages, IdentityRouting.DISABLED, hasher, Arrays.asList("peergos"), false);
    }

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    /** An upload of many small files spans several commits, and each one after the first still knows the champ nodes
     *  the ones before it wrote. */
    @Test
    public void uploadOverSeveralCommitsRequestCount() {
        CryptreeNode.setMaxChildLinkPerBlob(500);
        RequestCountingStorage counter = new RequestCountingStorage(service.storage);
        NetworkAccess smallBuffer = network(counter, 1024 * 1024);
        UserContext context = PeergosNetworkUtils.ensureSignedUp(generateUsername(random), "notagoodone", smallBuffer, crypto);
        int nFiles = 1000;
        List<FileWrapper.FileUploadProperties> files = new ArrayList<>();
        for (int i = 0; i < nFiles; i++) {
            byte[] data = new byte[1024];
            random.nextBytes(data);
            files.add(new FileWrapper.FileUploadProperties("file-" + i, () -> AsyncReader.build(data), 0, data.length,
                    Optional.empty(), Optional.empty(), false, false, x -> {}));
        }
        counter.reset();
        context.getUserRoot().join().uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(List.of("many"), files)),
                context.mirrorBatId(), smallBuffer, crypto, context.getTransactionService(),
                f -> Futures.of(true), f -> Futures.of(true), () -> true).join();
        int requests = counter.requestTotal();
        Assert.assertTrue("uploading " + nFiles + " files over several commits: " + requests, requests <= 20);
        Assert.assertEquals(nFiles, context.getByPath(PathUtil.get(context.username, "many")).join().get()
                .getChildren(crypto.hasher, smallBuffer).join().size());
    }

    @Test
    public void writeGrantRequestCount() {
        CryptreeNode.setMaxChildLinkPerBlob(500);
        String password = "notagoodone";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(generateUsername(random), password, network, crypto);
        int nFiles = 100;
        Path dir = PathUtil.get(context.username, "shared-dir");
        context.getUserRoot().join().mkdir("shared-dir", network, false, context.mirrorBatId(), crypto).join();
        for (int i = 0; i < nFiles; i++) {
            byte[] data = new byte[1024];
            random.nextBytes(data);
            context.getByPath(dir).join().get()
                    .uploadOrReplaceFile("file-" + i, AsyncReader.build(data), data.length, network, crypto,
                            () -> false, x -> {}).join();
        }
        AbsoluteCapability before = context.getByPath(dir).join().get().getPointer().capability;
        PublicKeyHash homeWriter = context.getUserRoot().join().writer();

        storageCounter.reset();
        context.shareWriteAccessWith(dir, Collections.emptySet()).join();
        int requests = storageCounter.requestTotal();
        Assert.assertTrue("granting write access to " + nFiles + " files: " + requests, requests <= 30);

        FileWrapper granted = context.getByPath(dir).join().get();
        Assert.assertNotEquals("moved to its own writing space", homeWriter, granted.writer());
        // granting access compromises no key, so the subtree is re-homed unchanged rather than rotated
        AbsoluteCapability after = granted.getPointer().capability;
        Assert.assertEquals(before.rBaseKey, after.rBaseKey);
        Assert.assertArrayEquals(before.getMapKey(), after.getMapKey());
        Assert.assertEquals(nFiles, granted.getChildren(crypto.hasher, network).join().size());
    }

    @Test
    public void nestedWritingSpaceSurvivesParentGrant() {
        CryptreeNode.setMaxChildLinkPerBlob(500);
        String password = "notagoodone";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(generateUsername(random), password, network, crypto);
        Path folder = PathUtil.get(context.username, "folder");
        Path subdir = folder.resolve("subdir");
        context.getUserRoot().join().mkdir("folder", network, false, context.mirrorBatId(), crypto).join();
        context.getByPath(folder).join().get().mkdir("subdir", network, false, context.mirrorBatId(), crypto).join();
        byte[] data = "nested payload".getBytes();
        context.getByPath(subdir).join().get()
                .uploadOrReplaceFile("deep.txt", AsyncReader.build(data), data.length, network, crypto,
                        () -> false, x -> {}).join();

        context.shareWriteAccessWith(subdir, Collections.emptySet()).join();
        PublicKeyHash nestedWriter = context.getByPath(subdir).join().get().writer();

        // moving the parent into its own writing space must leave the nested one alone
        context.shareWriteAccessWith(folder, Collections.emptySet()).join();
        PublicKeyHash folderWriter = context.getByPath(folder).join().get().writer();

        FileWrapper nested = context.getByPath(subdir).join()
                .orElseThrow(() -> new AssertionError("nested writing space survives the parent grant"));
        Assert.assertEquals("nested writer is untouched", nestedWriter, nested.writer());
        Assert.assertTrue(nested.isWritable());
        Assert.assertEquals(1, nested.getChildren(crypto.hasher, network).join().size());
        Assert.assertEquals("/" + context.username + "/folder/subdir", nested.getPath(network).join());
        Assert.assertTrue("nested writer re-parented onto the new writer",
                isOwnedBy(context, folderWriter, nestedWriter));
        Assert.assertFalse("nested writer no longer owned by home",
                isOwnedBy(context, context.getUserRoot().join().writer(), nestedWriter));
    }

    private boolean isOwnedBy(UserContext context, PublicKeyHash parent, PublicKeyHash child) {
        return UserContext.getWriterData(network, context.signer.publicKeyHash, parent).join()
                .props.get().directOwnedKeys(context.signer.publicKeyHash, network.dhtClient, crypto.hasher)
                .join().contains(child);
    }

    @Test
    public void socialFeedRequestCount() {
        CryptreeNode.setMaxChildLinkPerBlob(10);
        String password = "notagoodone";

        storageCounter.reset();
        UserContext sharer = PeergosNetworkUtils.ensureSignedUp(generateUsername(random), password, network, crypto);
        Assert.assertTrue("signup request count: " + storageCounter.requestTotal(), storageCounter.requestTotal() <= 32);

        storageCounter.reset();
        PeergosNetworkUtils.ensureSignedUp(sharer.username, password, network, crypto);
        Assert.assertTrue("login request count: " + storageCounter.requestTotal(), storageCounter.requestTotal() <= 5);

        List<UserContext> shareeUsers = getUserContextsForNode(network, random, 1, Arrays.asList(password, password));
        UserContext a = shareeUsers.get(0);

        // initialize friend and follower groups
        a.getGroupNameMappings().join();
        // friend sharer with other user
        storageCounter.reset();
        // send initial request
        sharer.sendFollowRequest(a.username, SymmetricKey.random()).join();
        Assert.assertTrue("send initial followrequest: " + storageCounter.requestTotal(), storageCounter.requestTotal() <= 25);

        // make sharer reciprocate all the follow requests
        storageCounter.reset();
        List<FollowRequestWithCipherText> sharerRequests = a.processFollowRequests().join();
        Assert.assertTrue("friending 2 users: " + storageCounter.requestTotal(), storageCounter.requestTotal() <= 3);
        storageCounter.reset();
        for (FollowRequestWithCipherText u1Request : sharerRequests) {
            AbsoluteCapability pointer = u1Request.req.entry.get().pointer;
            Assert.assertTrue("Read only capabilities are shared", ! pointer.wBaseKey.isPresent());
            boolean accept = true;
            boolean reciprocate = true;
            a.sendReplyFollowRequest(u1Request, accept, reciprocate).join();
        }
        Assert.assertTrue("send reply follow request: " + storageCounter.requestTotal(), storageCounter.requestTotal() <= 33);

        // complete the friendship connection
        storageCounter.reset();
        sharer.processFollowRequests().join();
        Assert.assertTrue("friending complete: " + storageCounter.requestTotal(), storageCounter.requestTotal() <= 47);

        // friends are now connected
        // share a file from u1 to u2
        byte[] fileData = new byte[1*1024*1024];
        random.nextBytes(fileData);
        Path file1 = PathUtil.get(sharer.username, "first-file.txt");
        uploadAndShare(fileData, file1, sharer, a.username);

        // check 'a' can see the shared file in their social feed
        storageCounter.reset();
        SocialFeed feed = a.getSocialFeed().join();
        Assert.assertTrue("initialise social feed: " + storageCounter.requestTotal(), storageCounter.requestTotal() <= 38);
        int feedSize = 2;

        storageCounter.reset();
        List<SharedItem> items = feed.getShared(feedSize, feedSize + 1, a.crypto, a.network).join();
        Assert.assertTrue(storageCounter.requestTotal() <= 2);

        storageCounter.reset();
        a.getFiles(items).join();
        Assert.assertTrue(storageCounter.requestTotal() <= 0);

        SocialState social = sharer.getSocialState().join();
        String friends = social.getFriendsGroupUid();
        SocialFeed sharerFeed = sharer.getSocialFeed().join().update().join();
        { // Do an initial post to ensure all directories are created
            List<Text> postBody = Arrays.asList(new Text("Initial post."));
            SocialPost post = SocialPost.createInitialPost(sharer.username, postBody, SocialPost.Resharing.Friends);
            Pair<Path, FileWrapper> p = sharerFeed.createNewPost(post).join();
            sharer.shareReadAccessWith(p.left, Set.of(friends)).join();
        }
        storageCounter.reset();
        {
            List<Text> postBody = Arrays.asList(new Text("G'day, skip!"));
            SocialPost post = SocialPost.createInitialPost(sharer.username, postBody, SocialPost.Resharing.Friends);
            Pair<Path, FileWrapper> p = sharerFeed.createNewPost(post).join();
            sharer.shareReadAccessWith(p.left, Set.of(friends)).join();
        }
        // how many champ nodes miss the cache depends on where the random map keys land, from 5 to 11 seen
        Assert.assertTrue("Adding a post to social feed: " + storageCounter.requestTotal(), storageCounter.requestTotal() <= 12);
        a.getSocialFeed().join().update().join();

        // share more items
        for (int i=0; i < 5; i++) {
            byte[] data = new byte[1*1024*1024];
            random.nextBytes(data);
            Path file = PathUtil.get(sharer.username, random.nextInt() + "first-file.txt");
            uploadAndShare(data, file, sharer, a.username);
        }

        storageCounter.reset();
        SocialFeed feed2 = a.getSocialFeed().join().update().join();
        Assert.assertTrue("load 5 items in social feed: " + storageCounter.requestTotal(), storageCounter.requestTotal() <= 26);

        storageCounter.reset();
        List<SharedItem> items2 = feed2.getShared(feedSize + 1, feedSize + 6, a.crypto, a.network).join();
        Assert.assertTrue(storageCounter.requestTotal() <= 1);
    }

    private static void uploadAndShare(byte[] data, Path file, UserContext sharer, String sharee) {
        String filename = file.getFileName().toString();
        sharer.getByPath(file.getParent()).join().get()
                .uploadOrReplaceFile(filename, AsyncReader.build(data), data.length, sharer.network, crypto, () -> false, l -> {}).join();
        sharer.shareReadAccessWith(file, Set.of(sharee)).join();
    }
}
