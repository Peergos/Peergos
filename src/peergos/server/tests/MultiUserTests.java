package peergos.server.tests;

import org.junit.*;
import peergos.server.storage.*;
import peergos.server.tests.util.*;
import peergos.server.util.Args;
import peergos.shared.crypto.hash.*;
import peergos.shared.fingerprint.*;
import peergos.shared.messaging.*;
import peergos.shared.storage.*;
import peergos.shared.util.TriFunction;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.symmetric.*;
import peergos.server.*;
import peergos.shared.social.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;
import java.util.stream.*;

import static org.junit.Assert.assertTrue;
import static peergos.server.tests.PeergosNetworkUtils.ensureSignedUp;
import static peergos.server.tests.PeergosNetworkUtils.getUserContextsForNode;

public class MultiUserTests {

    private static Args args = UserTests.useMemoryDbs(UserTests.buildArgs())
            .with("enable-gc", "false")
            .with("log-to-console", "true");
    private static UserService service;
    private Random random = new Random();
    private final NetworkAccess network;
    private static final Crypto crypto = Main.initCrypto();
    private final int userCount;

    public MultiUserTests() {
        this.userCount = 2;
        this.network = NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    private List<UserContext> getUserContexts(int size, List<String> passwords) {
        return getUserContextsForNode(network.clear(), random, size, passwords);
    }

    @Test
    public void copyDirFromFriend() {
        PeergosNetworkUtils.copyDirFromFriend(network, random);
    }

    @Test
    public void copyDirToFriend() {
        PeergosNetworkUtils.copyDirToFriend(network, random);
    }

    @Test
    public void copySubDirFromFriend() {
        PeergosNetworkUtils.copySubdirFromFriend(network, random);
    }

    @Test
    public void grantAndRevokeFileReadAccess() throws Exception {
        PeergosNetworkUtils.grantAndRevokeFileReadAccess(network, network, userCount, random, () -> {});
    }

    @Test
    public void sharedwithPermutations() throws Exception {
        PeergosNetworkUtils.sharedwithPermutations(network, random);
    }

    @Test
    public void sharedWriteableAndTruncate() throws Exception {
        PeergosNetworkUtils.sharedWriteableAndTruncate(network, random);
    }

    @Test
    public void renameSharedwithFolder() throws Exception {
        PeergosNetworkUtils.renameSharedwithFolder(network, random);
    }

    @Test
    public void grantAndRevokeFileWriteAccess() throws Exception {
        PeergosNetworkUtils.grantAndRevokeFileWriteAccess(network, network, userCount, random);
    }

    @Test
    public void shareAFileWithDifferentSigner() {
        PeergosNetworkUtils.shareFileWithDifferentSigner(network, network, random);
    }

    @Test
    public void grantAndRevokeDirReadAccess() throws Exception {
        PeergosNetworkUtils.grantAndRevokeDirReadAccess(network, network, 2, random, () -> {});
    }

    @Test
    public void grantAndRevokeDirWriteAccess() throws Exception {
        PeergosNetworkUtils.grantAndRevokeDirWriteAccess(network, network, 2, random);
    }

    @Test
    public void grantAndRevokeNestedDirWriteAccess() {
        PeergosNetworkUtils.grantAndRevokeNestedDirWriteAccess(network, random);
    }

    @Test
    public void grantAndRevokeParentNestedWriteAccess() {
        PeergosNetworkUtils.grantAndRevokeParentNestedWriteAccess(network, random);
    }

    @Test
    public void grantAndRevokeDirWriteAccessWithNestedWriteAccess() {
        PeergosNetworkUtils.grantAndRevokeDirWriteAccessWithNestedWriteAccess(network, random);
    }

    @Test
    public void grantAndRevokeReadAccessToFileInFolder() throws IOException {
        PeergosNetworkUtils.grantAndRevokeReadAccessToFileInFolder(network, random);
    }

    @Test
    public void grantWriteToFileAndDeleteParent() throws IOException {
        PeergosNetworkUtils.grantWriteToFileAndDeleteParent(network, random);
    }

    @Test
    public void grantAndRevokeWriteThenReadAccessToFolder() {
        PeergosNetworkUtils.grantAndRevokeWriteThenReadAccessToFolder(network, random);
    }

    @Test
    public void socialFeed() {
        PeergosNetworkUtils.socialFeed(network, random);
    }

    @Test
    public void socialPostPropagation() {
        PeergosNetworkUtils.socialPostPropagation(network, random);
    }

    @Test
    public void socialFeedBug() {
        PeergosNetworkUtils.socialFeedBug(network, random);
    }

    @Test
    public void socialFeedAndUnfriending() {
        PeergosNetworkUtils.socialFeedAndUnfriending(network, random);
    }

    @Test
    public void socialFeedCommentOnSharedFile() throws Exception {
        PeergosNetworkUtils.socialFeedCommentOnSharedFile(network, network, random);
    }

    @Test
    public void socialFeedCASExceptionOnUpdate() throws Exception {
        PeergosNetworkUtils.socialFeedCASExceptionOnUpdate(network, network, random);
    }

    @Test
    public void socialFeedVariations() {
        PeergosNetworkUtils.socialFeedVariations(network, random);
    }

    @Test
    public void socialFeedVariations2() {
        PeergosNetworkUtils.socialFeedVariations2(network, random);
    }

    @Test
    public void socialFeedFailsInUI() {
        PeergosNetworkUtils.socialFeedFailsInUI(network, random);
    }

    @Test
    public void socialFeedEmpty() {
        PeergosNetworkUtils.socialFeedEmpty(network, random);
    }

    @Test
    public void customGroupSharing() {
        PeergosNetworkUtils.customGroupSharing(network, random);
    }

    @Test
    public void customGroupUnshare() {
        PeergosNetworkUtils.customGroupUnshare(network, random);
    }

    @Test
    public void customGroupMemberRemoval() {
        PeergosNetworkUtils.customGroupMemberRemoval(network, random);
    }

    @Test
    public void customGroupDelete() {
        PeergosNetworkUtils.customGroupDelete(network, random);
    }

    @Test
    public void groupSharing() {
        PeergosNetworkUtils.groupSharing(network, random);
    }

    @Test
    public void email() {
        PeergosNetworkUtils.email(network, random);
    }

    @Test
    public void deleteEmailApp() {
        PeergosNetworkUtils.deleteEmailApp(network, random);
    }

    @Test
    public void chatMultipleInvites() {
        PeergosNetworkUtils.chatMultipleInvites(network, random);
    }

    @Test
    public void chat() {
        PeergosNetworkUtils.chat(network, random);
    }

    @Test
    public void chatInvitedBack() {
        PeergosNetworkUtils.chatInvitedBack(network, random);
    }

    @Test
    public void chatReplyWithAttachment() {
        PeergosNetworkUtils.chatReplyWithAttachment(network, random);
    }

    @Test
    public void chatAttachmentOutsideTheChat() {
        PeergosNetworkUtils.chatAttachmentOutsideTheChat(network, random);
    }

    @Test
    public void concurrentChatMerges() {
        PeergosNetworkUtils.concurrentChatMerges(network, random);
    }

    @Test
    public void chatAppendFromStaleController() {
        PeergosNetworkUtils.chatAppendFromStaleController(network, random);
    }

    @Test
    public void chatGrowsPastAChunkAfterARemoval() {
        PeergosNetworkUtils.chatGrowsPastAChunkAfterARemoval(network, random);
    }

    @Test
    public void chatLeaveAndDelete() {
        PeergosNetworkUtils.memberLeaveAndDeleteChat(network, random);
    }

    @Test
    public void editChatMessage() {
        PeergosNetworkUtils.editChatMessage(network, random);
    }

    @Test
    public void groupSharingToFollowers() {
        PeergosNetworkUtils.groupSharingToFollowers(network, random);
    }

    @Test
    public void publishedAfterUnsharing() {
        PeergosNetworkUtils.publishedAfterUnsharing(network, random);
    }

    @Test
    public void groupReadIndividualWrite() {
        PeergosNetworkUtils.groupReadIndividualWrite(network, random);
    }

    @Test
    public void groupAwareSharingReadAccess() {
        TriFunction<UserContext, Path, Set<String>, CompletableFuture<Snapshot>> shareFunction =
                (u1, dirToShare, usersToAdd) ->
                        u1.shareReadAccessWith(dirToShare, usersToAdd);

        TriFunction<UserContext, Path, Set<String>, CompletableFuture<Snapshot>> unshareFunction =
                (u1, dirToShare, usersToRemove) -> u1.unShareReadAccessWith(dirToShare, usersToRemove);

        TriFunction<UserContext, Path, FileSharedWithState, Integer> resultFunc =
                (u1, dirToShare, fileSharedWithState) -> u1.sharedWith(dirToShare).join().readAccess.size();

        PeergosNetworkUtils.groupAwareSharing(network, random, shareFunction, unshareFunction, resultFunc);
    }

    @Test
    public void groupAwareSharingWriteAccess() {
        TriFunction<UserContext, Path, Set<String>, CompletableFuture<Snapshot>> shareFunction =
                (u1, dirToShare, usersToAdd) ->
                        u1.shareWriteAccessWith(dirToShare, usersToAdd);
        TriFunction<UserContext, Path, Set<String>, CompletableFuture<Snapshot>> unshareFunction =
                (u1, dirToShare, usersToRemove) ->
                        u1.unShareWriteAccessWith(dirToShare, usersToRemove);
        TriFunction<UserContext, Path, FileSharedWithState, Integer> resultFunc =
                (u1, dirToShare, fileSharedWithState) -> u1.sharedWith(dirToShare).join().writeAccess.size();

        PeergosNetworkUtils.groupAwareSharing(network, random, shareFunction, unshareFunction, resultFunc);
    }

    @Test
    public void safeCopyOfFriendsReadAccess() throws Exception {
        TriFunction<UserContext, UserContext, String, CompletableFuture<Snapshot>> readAccessSharingFunction =
                (u1, u2, filename) ->
        u1.shareReadAccessWith(PathUtil.get(u1.username, filename), Collections.singleton(u2.username));
        safeCopyOfFriends(readAccessSharingFunction);
    }

    @Test
    public void safeCopyOfFriendsWriteAccess() throws Exception {
        TriFunction<UserContext, UserContext, String, CompletableFuture<Snapshot>> writeAccessSharingFunction =
                (u1, u2, filename) ->
                        u1.shareWriteAccessWith(PathUtil.get(u1.username, filename), Collections.singleton(u2.username));
        safeCopyOfFriends(writeAccessSharingFunction);
    }

    private void safeCopyOfFriends(TriFunction<UserContext, UserContext, String, CompletableFuture<Snapshot>> sharingFunction) throws Exception {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);
        UserContext u2 = PeergosNetworkUtils.ensureSignedUp(random(), "b", network.clear(), crypto);

        // make u1 friend all users
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), Arrays.asList(u2));

        // upload a file to u1's space
        FileWrapper u1Root = u1.getUserRoot().get();
        String filename = "somefile.txt";
        byte[] data = UserTests.randomData(10*1024*1024);

        FileWrapper uploaded = u1Root.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length,
                u1.network, crypto, () -> false, l -> {}).get();

        // share the file from u1 to each of the others
        FileWrapper u1File = u1.getByPath(u1.username + "/" + filename).get().get();
        sharingFunction.apply(u1, u2, filename).get();

        // check other user can read the file
        FileWrapper sharedFile = u2.getByPath(u1.username + "/" + filename).get().get();
        String dirname = "adir";
        u2.getUserRoot().get().mkdir(dirname, network, false, u2.mirrorBatId(), crypto).get();
        FileWrapper targetDir = u2.getByPath(PathUtil.get(u2.username, dirname).toString()).get().get();

        // copy the friend's file to our own space, this should reupload the file encrypted with a new key
        // this prevents us exposing to the network our social graph by the fact that we pin the same file fragments
        sharedFile.copyTo(targetDir, u2).get();
        FileWrapper copy = u2.getByPath(PathUtil.get(u2.username, dirname, filename).toString()).get().get();

        // check that the copied file has the correct contents
        UserTests.checkFileContents(data, copy, u2);
        Assert.assertTrue("Different base key", ! copy.getPointer().capability.rBaseKey.equals(u1File.getPointer().capability.rBaseKey));
        Assert.assertTrue("Different metadata key", ! UserTests.getMetaKey(copy).equals(UserTests.getMetaKey(u1File)));
        Assert.assertTrue("Different data key", ! UserTests.getDataKey(copy).equals(UserTests.getDataKey(u1File)));
    }

    @Test
    public void revokeReadAccessToWritableFile() {

        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);
        UserContext u2 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);
        UserContext u3 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);
        UserContext u4 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);

        List<UserContext> all = Arrays.asList(u1, u2, u3, u4);

        // make u1 friend all users
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), Arrays.asList(u2, u3, u4));

        u1.getUserRoot().join().mkdir("subdir", u1.network, false, u1.mirrorBatId(), crypto).join();
        byte[] fileData = "file data".getBytes();
        AsyncReader reader = AsyncReader.build(fileData);
        u1.getByPath(PathUtil.get(u1.username, "subdir")).join().get().uploadOrReplaceFile("file.txt",
                reader, fileData.length, u1.network, crypto, () -> false, x -> {}).join();
        Path filePath = PathUtil.get(u1.username, "subdir", "file.txt");
        FileWrapper file = u1.getByPath(filePath).join().get();
        u1.shareWriteAccessWith(filePath, Collections.singleton(u2.username)).join();
        u1.shareWriteAccessWith(filePath, Collections.singleton(u3.username)).join();
        u1.shareReadAccessWith(filePath, Collections.singleton(u4.username)).join();
        u1.unShareReadAccess(filePath, u4.username).join();

        // check u1 can log in
        UserContext freshContext = PeergosNetworkUtils.ensureSignedUp(u1.username, "a", network.clear(), crypto);
        freshContext.getUserRoot().join().mkdir("Adir", network, false, u1.mirrorBatId(), crypto).join();
        UserValidity.checkUserValidity(network, u1.username);
    }
    
    @Test
    public void shareTwoFilesWithSameNameReadAccess() throws Exception {
        TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> readAccessSharingFunction =
                (u1, userContexts, path) ->
                        u1.shareReadAccessWith(path, userContexts.stream().map(u -> u.username).collect(Collectors.toSet()));
        shareTwoFilesWithSameName(readAccessSharingFunction);
    }

    @Test
    public void shareTwoFilesWithSameNameWriteAccess() throws Exception {
        TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> writeAccessSharingFunction =
                (u1, userContexts, path) ->
                        u1.shareWriteAccessWith(path, userContexts.stream().map(u -> u.username).collect(Collectors.toSet()));
        shareTwoFilesWithSameName(writeAccessSharingFunction);
    }

    private void shareTwoFilesWithSameName(TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> sharingFunction) throws Exception {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);

        // send follow requests from each other user to u1
        List<String> shareePasswords = IntStream.range(0, 1)
                .mapToObj(i -> PeergosNetworkUtils.generatePassword())
                .collect(Collectors.toList());
        List<UserContext> userContexts = getUserContexts(1, shareePasswords);

        // make u1 friend all users
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), userContexts);

        // upload a file to u1's space
        FileWrapper u1Root = u1.getUserRoot().get();
        String filename = "somefile.txt";
        byte[] data1 = "Hello Peergos friend!".getBytes();
        AsyncReader file1Reader = new AsyncReader.ArrayBacked(data1);
        FileWrapper uploaded = u1Root.uploadOrReplaceFile(filename, file1Reader, data1.length,
                u1.network, u1.crypto, () -> false, l -> {}).get();

        // upload a different file with the same name in a sub folder
        uploaded.mkdir("subdir", u1.network, false, u1.mirrorBatId(), crypto).get();
        FileWrapper subdir = u1.getByPath("/" + u1.username + "/subdir").get().get();
        byte[] data2 = "Goodbye Peergos friend!".getBytes();
        AsyncReader file2Reader = new AsyncReader.ArrayBacked(data2);
        subdir.uploadOrReplaceFile(filename, file2Reader, data2.length,
                u1.network, u1.crypto, () -> false, l -> {}).get();

        // share the file from "a" to each of the others
        //        sharingFunction.apply(u1, u2, filenameu1.shareReadAccessWith(PathUtil.get(u1.username, filename), userContexts.stream().map(u -> u.username).collect(Collectors.toSet())).get();

        sharingFunction.apply(u1, userContexts, PathUtil.get(u1.username, filename)).get();

        sharingFunction.apply(u1, userContexts, PathUtil.get(u1.username, "subdir", filename)).get();

        // check other users can read the file
        for (UserContext userContext : userContexts) {
            Optional<FileWrapper> sharedFile = userContext.getByPath(u1.username + "/" + filename).get();
            Assert.assertTrue("shared file present", sharedFile.isPresent());

            AsyncReader inputStream = sharedFile.get().getInputStream(userContext.network,
                    userContext.crypto, l -> {}).get();

            byte[] fileContents = Serialize.readFully(inputStream, sharedFile.get().getFileProperties().size).get();
            Assert.assertTrue("shared file contents correct", Arrays.equals(data1, fileContents));
        }

        // check other users can read the file
        for (UserContext userContext : userContexts) {
            String expectedPath = PathUtil.get(u1.username, "subdir", filename).toString();
            Optional<FileWrapper> sharedFile = userContext.getByPath(expectedPath).get();
            Assert.assertTrue("shared file present", sharedFile.isPresent());

            AsyncReader inputStream = sharedFile.get().getInputStream(userContext.network,
                    userContext.crypto, l -> {}).get();

            byte[] fileContents = Serialize.readFully(inputStream, sharedFile.get().getFileProperties().size).get();
            Assert.assertTrue("shared file contents correct", Arrays.equals(data2, fileContents));
        }
    }

    @Test
    public void deleteFileSharedWithWriteAccess() throws Exception {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);

        // send follow requests from each other user to u1
        List<String> shareePasswords = IntStream.range(0, 1)
                .mapToObj(i -> PeergosNetworkUtils.generatePassword())
                .collect(Collectors.toList());
        List<UserContext> userContexts = getUserContexts(1, shareePasswords);

        // make u1 friend all users
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), userContexts);

        // upload a file to u1's space
        FileWrapper u1Root = u1.getUserRoot().get();
        String filename = "somefile.txt";
        byte[] data1 = "Hello Peergos friend!".getBytes();
        AsyncReader file1Reader = new AsyncReader.ArrayBacked(data1);
        String subdirName = "subdir";
        u1Root.mkdir(subdirName, u1.network, false, u1.mirrorBatId(), crypto).get();
        Path subdirPath = PathUtil.get(u1.username, subdirName);
        FileWrapper subdir = u1.getByPath(subdirPath).get().get();
        FileWrapper uploaded = subdir.uploadOrReplaceFile(filename, file1Reader, data1.length,
                u1.network, u1.crypto, () -> false, l -> {}).get();

        Path filePath = PathUtil.get(u1.username, subdirName, filename);
        u1.shareWriteAccessWith(filePath, userContexts.stream().map(u -> u.username).collect(Collectors.toSet())).join();

        // check other users can read the file
        for (UserContext userContext : userContexts) {
            Optional<FileWrapper> sharedFile = userContext.getByPath(filePath).get();
            Assert.assertTrue("shared file present", sharedFile.isPresent());

            AsyncReader inputStream = sharedFile.get().getInputStream(userContext.network,
                    userContext.crypto, l -> {}).get();

            byte[] fileContents = Serialize.readFully(inputStream, sharedFile.get().getFileProperties().size).get();
            Assert.assertTrue("shared file contents correct", Arrays.equals(data1, fileContents));
        }
        //delete file
        FileWrapper theFile = u1.getByPath(filePath).get().get();
        FileWrapper parentFolder = u1.getByPath(subdirPath).get().get();
        FileWrapper metaOnlyParent = theFile.retrieveParent(u1.network).get().get();

        Assert.assertTrue("Following parent link results in read only parent",
                ! metaOnlyParent.isWritable() && ! metaOnlyParent.isReadable());

        Set<PublicKeyHash> keysOwnedByRootSigner = DeletableContentAddressedStorage.getDirectOwnedKeys(theFile.owner(), parentFolder.writer(),
                u1.network.mutable, (h, s) -> ContentAddressedStorage.getWriterData(parentFolder.writer(), h,s, u1.network.dhtClient),
                u1.network.dhtClient, u1.network.hasher).join();
        Assert.assertTrue("New writer key present", keysOwnedByRootSigner.contains(theFile.writer()));

        Set<String> sharedWriteAccessWithBefore = u1.sharedWith(filePath).join().get(SharedWithCache.Access.WRITE);
        Assert.assertTrue("file shared", ! sharedWriteAccessWithBefore.isEmpty());

        theFile.remove(parentFolder, filePath, u1).get();
        Assert.assertTrue("file removed", u1.getByPath(filePath).join().isEmpty());

        Set<String> sharedWriteAccessWithAfter = u1.sharedWith(filePath).join().get(SharedWithCache.Access.WRITE);
        Assert.assertTrue("file shared", sharedWriteAccessWithAfter.isEmpty());

        for (UserContext userContext : userContexts) {
            Optional<FileWrapper> sharedFile = userContext.getByPath(filePath).get();
            Assert.assertTrue("shared file removed", ! sharedFile.isPresent());
        }
        Set<PublicKeyHash> updatedKeysOwnedByRootSigner = DeletableContentAddressedStorage.getDirectOwnedKeys(theFile.owner(),
                parentFolder.writer(), u1.network.mutable,
                (h, s) -> ContentAddressedStorage.getWriterData(theFile.owner(), h,s, u1.network.dhtClient),
                u1.network.dhtClient, u1.network.hasher).join();
        Assert.assertTrue("New writer key not present", ! updatedKeysOwnedByRootSigner.contains(theFile.writer()));
    }

    @Test
    public void deleteFolderSharedWithWriteAccess() throws Exception {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);

        // send follow requests from each other user to u1
        List<String> shareePasswords = IntStream.range(0, 1)
                .mapToObj(i -> PeergosNetworkUtils.generatePassword())
                .collect(Collectors.toList());
        List<UserContext> userContexts = getUserContexts(1, shareePasswords);

        // make u1 friend all users
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), userContexts);

        // upload a file to u1's space in a subdir
        FileWrapper u1Root = u1.getUserRoot().get();
        String filename = "somefile.txt";
        byte[] data1 = "Hello Peergos friend!".getBytes();
        AsyncReader file1Reader = new AsyncReader.ArrayBacked(data1);
        String subdirName = "subdir";
        u1Root.mkdir(subdirName, u1.network, false, u1.mirrorBatId(), crypto).get();
        Path subdirPath = PathUtil.get(u1.username, subdirName);
        FileWrapper subdir = u1.getByPath(subdirPath).get().get();
        FileWrapper uploaded = subdir.uploadOrReplaceFile(filename, file1Reader, data1.length,
                u1.network, u1.crypto, () -> false, l -> {}).get();
        u1.getByPath(subdirPath).get().get().mkdir("another-dir",  u1.network,false, u1.mirrorBatId(), crypto).join();

        Path dirPath = PathUtil.get(u1.username, subdirName);
        u1.shareWriteAccessWith(dirPath, userContexts.stream().map(u -> u.username).collect(Collectors.toSet())).join();

        // check other users can read the file
        for (UserContext userContext : userContexts) {
            Optional<FileWrapper> sharedFile = userContext.getByPath(dirPath.resolve(filename)).get();
            Assert.assertTrue("shared file present", sharedFile.isPresent());

            AsyncReader inputStream = sharedFile.get().getInputStream(userContext.network,
                    userContext.crypto, l -> {}).get();

            byte[] fileContents = Serialize.readFully(inputStream, sharedFile.get().getFileProperties().size).get();
            Assert.assertTrue("shared file contents correct", Arrays.equals(data1, fileContents));
        }
        //delete folder
        FileWrapper theDir = u1.getByPath(dirPath).get().get();
        FileWrapper parentFolder = u1.getUserRoot().join();
        FileWrapper metaOnlyParent = theDir.retrieveParent(u1.network).get().get();

        Assert.assertTrue("Following parent link results in read only parent",
                ! metaOnlyParent.isWritable() && ! metaOnlyParent.isReadable());

        Set<PublicKeyHash> keysOwnedByRootSigner = DeletableContentAddressedStorage.getDirectOwnedKeys(theDir.owner(), parentFolder.writer(),
                u1.network.mutable, (h, s) -> ContentAddressedStorage.getWriterData(parentFolder.writer(), h,s, u1.network.dhtClient),
                u1.network.dhtClient, u1.network.hasher).join();
        Assert.assertTrue("New writer key present", keysOwnedByRootSigner.contains(theDir.writer()));

        Set<String> sharedWriteAccessWithBefore = u1.sharedWith(dirPath).join().get(SharedWithCache.Access.WRITE);
        Assert.assertTrue("file shared", ! sharedWriteAccessWithBefore.isEmpty());
        System.out.println("Start DELETE");
        theDir.remove(parentFolder, dirPath, u1).get();
        Assert.assertTrue("dir removed", u1.getByPath(dirPath).join().isEmpty());

        Set<String> sharedWriteAccessWithAfter = u1.sharedWith(dirPath).join().get(SharedWithCache.Access.WRITE);
        Assert.assertTrue("dir unshared", sharedWriteAccessWithAfter.isEmpty());

        for (UserContext userContext : userContexts) {
            Optional<FileWrapper> sharedDir = userContext.getByPath(dirPath).get();
            Assert.assertTrue("shared dir removed", sharedDir.isEmpty());
        }
        Set<PublicKeyHash> updatedKeysOwnedByRootSigner = DeletableContentAddressedStorage.getDirectOwnedKeys(theDir.owner(),
                parentFolder.writer(), u1.network.mutable,
                (h, s) -> ContentAddressedStorage.getWriterData(theDir.owner(), h,s, u1.network.dhtClient),
                u1.network.dhtClient, u1.network.hasher).join();
        Assert.assertTrue("New writer key not present", ! updatedKeysOwnedByRootSigner.contains(theDir.writer()));
    }

    @Test
    public void renamedFileSharedWith() throws Exception {
        //read access
        TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> readAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareReadAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet()));

        renamedFileSharedWith(readAccessSharingFunction, SharedWithCache.Access.READ);
        //write access
        TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> writeAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareWriteAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet()));
        renamedFileSharedWith(writeAccessSharingFunction, SharedWithCache.Access.WRITE);
    }

    private void renamedFileSharedWith(
            TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> shareFunction,
            SharedWithCache.Access sharedWithAccess)
            throws Exception {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);

        // send follow requests from each other user to u1
        List<String> shareePasswords = IntStream.range(0, 1)
                .mapToObj(i -> PeergosNetworkUtils.generatePassword())
                .collect(Collectors.toList());
        List<UserContext> userContexts = getUserContexts(1, shareePasswords);

        // make u1 friend all users
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), userContexts);

        // upload a file to u1's space
        FileWrapper u1Root = u1.getUserRoot().get();
        String filename = "somefile.txt";
        byte[] data1 = "Hello Peergos friend!".getBytes();
        AsyncReader file1Reader = new AsyncReader.ArrayBacked(data1);
        String subdirName = "subdir";
        u1Root.mkdir(subdirName, u1.network, false, u1.mirrorBatId(), crypto).get();
        Path subdirPath = PathUtil.get(u1.username, subdirName);
        FileWrapper subdir = u1.getByPath(subdirPath).get().get();
        FileWrapper uploaded = subdir.uploadOrReplaceFile(filename, file1Reader, data1.length,
                u1.network, u1.crypto, () -> false, l -> {}).get();

        Path filePath = PathUtil.get(u1.username, subdirName, filename);

        shareFunction.apply(u1, userContexts, filePath).join();

        //rename file
        FileWrapper theFile = u1.getByPath(filePath).get().get();
        FileWrapper parentFolder = u1.getByPath(subdirPath).get().get();

        Set<String> sharedAccessWithBefore = u1.sharedWith(filePath).join().get(sharedWithAccess);
        Assert.assertTrue("file shared", ! sharedAccessWithBefore.isEmpty());

        String newFilename = "newfilename.txt";
        theFile.rename(newFilename, parentFolder, filePath, u1).get();

        filePath = PathUtil.get(u1.username, subdirName, newFilename);

        Set<String> sharedAccessWithAfter = u1.sharedWith(filePath).join().get(sharedWithAccess);
        Assert.assertTrue("file shared", ! sharedAccessWithAfter.isEmpty());
    }

    @Test
    public void renamedDirectorySharedWith() throws Exception {
        //read access
        TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> readAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareReadAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet()));

        renamedDirectorySharedWith(readAccessSharingFunction, SharedWithCache.Access.READ);
        //write access
        TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> writeAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareWriteAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet()));
        renamedDirectorySharedWith(writeAccessSharingFunction, SharedWithCache.Access.WRITE);
    }

    private void renamedDirectorySharedWith(
            TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> shareFunction,
            SharedWithCache.Access sharedWithAccess)
            throws Exception {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);

        // send follow requests from each other user to u1
        List<String> shareePasswords = IntStream.range(0, 1)
                .mapToObj(i -> PeergosNetworkUtils.generatePassword())
                .collect(Collectors.toList());
        List<UserContext> userContexts = getUserContexts(1, shareePasswords);

        // make u1 friend all users
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), userContexts);

        // upload a file to u1's space
        FileWrapper u1Root = u1.getUserRoot().get();
        String subdirName = "subdir";
        u1Root.mkdir(subdirName, u1.network, false, u1.mirrorBatId(), crypto).get();

        Path filePath = PathUtil.get(u1.username, subdirName);

        shareFunction.apply(u1, userContexts, filePath).join();

        //rename directory
        FileWrapper theDir = u1.getByPath(filePath).get().get();
        FileWrapper parentFolder = u1.getUserRoot().get();

        Set<String> sharedAccessWithBefore = u1.sharedWith(filePath).join().get(sharedWithAccess);
        Assert.assertTrue("directory shared", ! sharedAccessWithBefore.isEmpty());

        String newDirectoryName = "newDir";
        theDir.rename(newDirectoryName, parentFolder, filePath, u1).get();

        filePath = PathUtil.get(u1.username, newDirectoryName);

        Set<String> sharedAccessWithAfter = u1.sharedWith(filePath).join().get(sharedWithAccess);
        Assert.assertTrue("directory shared", ! sharedAccessWithAfter.isEmpty());
    }

    @Test
    public void copyToFileSharedWith() throws Exception {
        //read access
        TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> readAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareReadAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet()));

        copyToFileSharedWith(readAccessSharingFunction, SharedWithCache.Access.READ);
        //write access
        TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> writeAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareWriteAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet()));
        copyToFileSharedWith(writeAccessSharingFunction, SharedWithCache.Access.WRITE);
    }

    private void copyToFileSharedWith(
            TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> shareFunction,
            SharedWithCache.Access sharedWithAccess)
            throws Exception {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);

        // send follow requests from each other user to u1
        List<String> shareePasswords = IntStream.range(0, 1)
                .mapToObj(i -> PeergosNetworkUtils.generatePassword())
                .collect(Collectors.toList());
        List<UserContext> userContexts = getUserContexts(1, shareePasswords);

        // make u1 friend all users
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), userContexts);

        // upload a file to u1's space
        String filename = "somefile.txt";
        byte[] data1 = "Hello Peergos friend!".getBytes();
        AsyncReader file1Reader = new AsyncReader.ArrayBacked(data1);
        String subdirName = "subdir";
        String destinationSubdirName = "destdir";
        u1.getUserRoot().get().mkdir(subdirName, u1.network, false, u1.mirrorBatId(), crypto).get();
        u1.getUserRoot().get().mkdir(destinationSubdirName, u1.network, false, u1.mirrorBatId(), crypto).get();
        Path subdirPath = PathUtil.get(u1.username, subdirName);
        FileWrapper subdir = u1.getByPath(subdirPath).get().get();
        FileWrapper uploaded = subdir.uploadOrReplaceFile(filename, file1Reader, data1.length,
                u1.network, u1.crypto, () -> false, l -> {}).get();

        Path filePath = PathUtil.get(u1.username, subdirName, filename);

        shareFunction.apply(u1, userContexts, filePath).join();

        FileWrapper theFile = u1.getByPath(filePath).get().get();
        Set<String> sharedWriteAccessWithBefore = u1.sharedWith(filePath).join().get(sharedWithAccess);
        Assert.assertTrue("file shared", ! sharedWriteAccessWithBefore.isEmpty());

        //copy file
        Path destSubdirPath = PathUtil.get(u1.username, destinationSubdirName);
        FileWrapper destSubdir = u1.getByPath(destSubdirPath).get().get();
        theFile.copyTo(destSubdir, u1);

        //old copy should retain sharedWith entries
        Set<String> sharedWriteAccessWithOriginal = u1.sharedWith(filePath).join().get(sharedWithAccess);
        Assert.assertTrue("file shared", ! sharedWriteAccessWithOriginal.isEmpty());

        filePath = PathUtil.get(u1.username, destinationSubdirName, filename);

        Set<String> sharedWriteAccessWithNewCopy = u1.sharedWith(filePath).join().get(sharedWithAccess);
        Assert.assertTrue("file shared", sharedWriteAccessWithNewCopy.isEmpty());
    }

    @Test
    public void copyToDirectorySharedWith() throws Exception {
        //read access
        TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> readAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareReadAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet()));

        copyToDirectorySharedWith(readAccessSharingFunction, SharedWithCache.Access.READ);
        //write access
        TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> writeAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareWriteAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet()));
        copyToDirectorySharedWith(writeAccessSharingFunction, SharedWithCache.Access.WRITE);
    }

    private void copyToDirectorySharedWith(
            TriFunction<UserContext, List<UserContext>, Path, CompletableFuture<Snapshot>> shareFunction,
            SharedWithCache.Access sharedWithAccess)
            throws Exception {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);

        List<String> shareePasswords = IntStream.range(0, 1)
                .mapToObj(i -> PeergosNetworkUtils.generatePassword())
                .collect(Collectors.toList());
        List<UserContext> userContexts = getUserContexts(1, shareePasswords);

        // make u1 friend all users
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), userContexts);

        // upload a file to u1's space
        String subdirName = "subdir";
        String destinationDirName = "destdir";
        u1.getUserRoot().get().mkdir(subdirName, u1.network, false, u1.mirrorBatId(), crypto).get();
        u1.getUserRoot().get().mkdir(destinationDirName, u1.network, false, u1.mirrorBatId(), crypto).get();

        Path dirPath = PathUtil.get(u1.username, subdirName);

        shareFunction.apply(u1, userContexts, dirPath).join();

        FileWrapper theDir = u1.getByPath(dirPath).get().get();
        Set<String> sharedWriteAccessWithBefore = u1.sharedWith(dirPath).join().get(sharedWithAccess);
        Assert.assertTrue("directory shared", ! sharedWriteAccessWithBefore.isEmpty());

        //copy file
        Path destDirPath = PathUtil.get(u1.username, destinationDirName);
        FileWrapper destDir = u1.getByPath(destDirPath).get().get();
        theDir.copyTo(destDir, u1).join();

        //old copy should retain sharedWith entries
        Set<String> sharedWriteAccessWithOriginal = u1.sharedWith(dirPath).join().get(sharedWithAccess);
        Assert.assertTrue("directory shared", ! sharedWriteAccessWithOriginal.isEmpty());

        dirPath = PathUtil.get(u1.username, destinationDirName, subdirName);

        Set<String> sharedWriteAccessWithNewCopy = u1.sharedWith(dirPath).join().get(sharedWithAccess);
        Assert.assertTrue("directory shared", sharedWriteAccessWithNewCopy.isEmpty());
    }

    @Test
    public void moveToFileSharedWith()
            throws Exception {
        // Secret link
        TriFunction<UserContext, List<UserContext>, Path, Object> linkSharingFunction =
                (u1, u2List, filePath) ->
                        u1.createSecretLink(filePath.toString(), false, Optional.empty(), Optional.empty(), "", false).join();

        moveToFileSharedWith(linkSharingFunction, s -> ! s.links.isEmpty());

        //read access
        TriFunction<UserContext, List<UserContext>, Path, Object> readAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareReadAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet())).join();

        moveToFileSharedWith(readAccessSharingFunction, s -> ! s.readAccess.isEmpty());
        //write access
        TriFunction<UserContext, List<UserContext>, Path, Object> writeAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareWriteAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet())).join();
        moveToFileSharedWith(writeAccessSharingFunction, s -> ! s.writeAccess.isEmpty());
    }

    private void moveToFileSharedWith(TriFunction<UserContext, List<UserContext>, Path, Object> shareFunction,
                                      Predicate<FileSharedWithState> isShared)
            throws Exception {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);

        List<String> shareePasswords = IntStream.range(0, 1)
                .mapToObj(i -> PeergosNetworkUtils.generatePassword())
                .collect(Collectors.toList());
        List<UserContext> userContexts = getUserContexts(1, shareePasswords);
        // make u1 friend all users
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), userContexts);

        // upload a file to u1's space
        String filename = "somefile.txt";
        byte[] data1 = "Hello Peergos friend!".getBytes();
        AsyncReader file1Reader = new AsyncReader.ArrayBacked(data1);
        String subdirName = "subdir";
        String destinationSubdirName = "destdir";
        u1.getUserRoot().get().mkdir(subdirName, u1.network, false, u1.mirrorBatId(), crypto).get();
        u1.getUserRoot().get().mkdir(destinationSubdirName, u1.network, false, u1.mirrorBatId(), crypto).get();
        Path subdirPath = PathUtil.get(u1.username, subdirName);
        FileWrapper subdir = u1.getByPath(subdirPath).get().get();
        FileWrapper uploaded = subdir.uploadOrReplaceFile(filename, file1Reader, data1.length,
                u1.network, u1.crypto, () -> false, l -> {}).join();

        Path filePath = PathUtil.get(u1.username, subdirName, filename);
        shareFunction.apply(u1, userContexts, filePath);

        FileWrapper theFile = u1.getByPath(filePath).get().get();
        Path parentPath = PathUtil.get(u1.username, subdirName);
        FileWrapper theParent = u1.getByPath(parentPath).get().get();
        FileSharedWithState shared = u1.sharedWith(filePath).join();
        Assert.assertTrue("file shared", isShared.test(shared));

        //move file
        Path destSubdirPath = PathUtil.get(u1.username, destinationSubdirName);
        FileWrapper destSubdir = u1.getByPath(destSubdirPath).get().get();

        theFile.moveTo(destSubdir, theParent, filePath, u1, () -> Futures.of(true)).join();

        //old copy sharedWith entries should be removed
        FileSharedWithState oldShared = u1.sharedWith(filePath).join();
        Assert.assertTrue("file shared", !isShared.test(oldShared));

        filePath = PathUtil.get(u1.username, destinationSubdirName, filename);

        //new copy sharedWith entry should not be empty
        FileSharedWithState newShared = u1.sharedWith(filePath).join();
        Assert.assertTrue("file shared", isShared.test(newShared));
    }

    @Test
    public void moveFileToDifferentWriter()
            throws Exception {
        // Secret link
        TriFunction<UserContext, List<UserContext>, Path, Object> linkSharingFunction =
                (u1, u2List, filePath) ->
                        u1.createSecretLink(filePath.toString(), false, Optional.empty(), Optional.empty(), "", false).join();

        moveFileToDifferentWriter(linkSharingFunction, s -> ! s.links.isEmpty());

        //read access
        TriFunction<UserContext, List<UserContext>, Path, Object> readAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareReadAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet())).join();

        moveFileToDifferentWriter(readAccessSharingFunction, s -> ! s.readAccess.isEmpty());
        //write access
        TriFunction<UserContext, List<UserContext>, Path, Object> writeAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareWriteAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet())).join();
        moveFileToDifferentWriter(writeAccessSharingFunction, s -> ! s.writeAccess.isEmpty());
    }

    private void moveFileToDifferentWriter(TriFunction<UserContext, List<UserContext>, Path, Object> shareFunction,
                                      Predicate<FileSharedWithState> isShared)
            throws Exception {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);

        List<String> shareePasswords = IntStream.range(0, 1)
                .mapToObj(i -> PeergosNetworkUtils.generatePassword())
                .collect(Collectors.toList());
        List<UserContext> userContexts = getUserContexts(1, shareePasswords);
        // make u1 friend all users
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), userContexts);

        // upload a file to u1's space
        String filename = "somefile.txt";
        byte[] data1 = "Hello Peergos friend!".getBytes();
        AsyncReader file1Reader = new AsyncReader.ArrayBacked(data1);
        String subdirName = "subdir";
        String destinationSubdirName = "destdir";
        u1.getUserRoot().get().mkdir(subdirName, u1.network, false, u1.mirrorBatId(), crypto).get();
        u1.getUserRoot().get().mkdir(destinationSubdirName, u1.network, false, u1.mirrorBatId(), crypto).get();

        // put new directory in a different writing space
        u1.createSecretLink(PathUtil.get(u1.username, destinationSubdirName).toString(), true, Optional.empty(), Optional.empty(), "", false).join();

        Path subdirPath = PathUtil.get(u1.username, subdirName);
        FileWrapper subdir = u1.getByPath(subdirPath).get().get();
        FileWrapper uploaded = subdir.uploadOrReplaceFile(filename, file1Reader, data1.length,
                u1.network, u1.crypto, () -> false, l -> {}).join();

        Path filePath = PathUtil.get(u1.username, subdirName, filename);
        shareFunction.apply(u1, userContexts, filePath);

        FileWrapper theFile = u1.getByPath(filePath).get().get();
        Path parentPath = PathUtil.get(u1.username, subdirName);
        FileWrapper theParent = u1.getByPath(parentPath).get().get();
        FileSharedWithState shared = u1.sharedWith(filePath).join();
        Assert.assertTrue("file shared", isShared.test(shared));

        //move file
        Path destSubdirPath = PathUtil.get(u1.username, destinationSubdirName);
        FileWrapper destSubdir = u1.getByPath(destSubdirPath).get().get();

        theFile.moveTo(destSubdir, theParent, filePath, u1, () -> Futures.of(true)).join();

        //old copy sharedWith entries should be removed
        FileSharedWithState oldShared = u1.sharedWith(filePath).join();
        Assert.assertTrue("file shared", !isShared.test(oldShared));

        filePath = PathUtil.get(u1.username, destinationSubdirName, filename);

        // kept, as in a move within a writing space
        FileSharedWithState newShared = u1.sharedWith(filePath).join();
        Assert.assertTrue("file shared", isShared.test(newShared));
    }

    @Test
    public void moveToDirectorySharedWith()
            throws Exception {
        // Secret link
        TriFunction<UserContext, List<UserContext>, Path, Object> linkSharingFunction =
                (u1, u2List, filePath) ->
                        u1.createSecretLink(filePath.toString(), false, Optional.empty(), Optional.empty(), "", false).join();

        moveToDirectorySharedWith(linkSharingFunction, s -> ! s.links.isEmpty());

        //read access
        TriFunction<UserContext, List<UserContext>, Path, Object> readAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareReadAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet())).join();

        moveToDirectorySharedWith(readAccessSharingFunction, s -> ! s.readAccess.isEmpty());
        //write access
        TriFunction<UserContext, List<UserContext>, Path, Object> writeAccessSharingFunction =
                (u1, u2List, filePath) ->
                        u1.shareWriteAccessWith(filePath, u2List.stream().map(u -> u.username).collect(Collectors.toSet())).join();
        moveToDirectorySharedWith(writeAccessSharingFunction, s -> ! s.writeAccess.isEmpty());
    }

    private void moveToDirectorySharedWith(TriFunction<UserContext, List<UserContext>, Path, Object> shareFunction,
                                           Predicate<FileSharedWithState> isShared)
            throws Exception {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), "a", network.clear(), crypto);

        // send follow requests from each other user to "a"
        List<String> shareePasswords = IntStream.range(0, 1)
                .mapToObj(i -> PeergosNetworkUtils.generatePassword())
                .collect(Collectors.toList());
        List<UserContext> userContexts = getUserContexts(1, shareePasswords);

        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), userContexts);

        String subdirName = "subdir";
        String destinationSubdirName = "destdir";
        u1.getUserRoot().get().mkdir(subdirName, u1.network, false, u1.mirrorBatId(), crypto).get();
        u1.getUserRoot().get().mkdir(destinationSubdirName, u1.network, false, u1.mirrorBatId(), crypto).get();

        Path dirPath = PathUtil.get(u1.username, subdirName);
        shareFunction.apply(u1, userContexts, dirPath);

        FileWrapper theDir = u1.getByPath(dirPath).get().get();
        Path parentPath = PathUtil.get(u1.username);
        FileWrapper theParent = u1.getByPath(parentPath).get().get();

        //move directory
        Path destSubdirPath = PathUtil.get(u1.username, destinationSubdirName);
        FileWrapper destSubdir = u1.getByPath(destSubdirPath).get().get();

        theDir.moveTo(destSubdir, theParent, dirPath, u1, () -> Futures.of(true)).join();

        //old copy sharedWith entries should be removed
        FileSharedWithState shared = u1.sharedWith(dirPath).join();
        Assert.assertTrue("original directory not shared", ! isShared.test(shared));

        dirPath = PathUtil.get(u1.username, destinationSubdirName, subdirName);

        //new copy sharedWith entry should not be empty
        FileSharedWithState newShare = u1.sharedWith(dirPath).join();
        Assert.assertTrue("new directory shared", isShared.test(newShare));
    }

    @Test
    public void cleanRenamedFilesReadAccess() throws Exception {
        String username = random();
        String password = random();
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);

        List<String> shareePasswords = IntStream.range(0, userCount)
                .mapToObj(i -> PeergosNetworkUtils.generatePassword())
                .collect(Collectors.toList());
        // make u1 friend others
        List<UserContext> friends = getUserContexts(userCount, shareePasswords);

        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), friends);

        // upload a file to u1's space
        FileWrapper u1Root = u1.getUserRoot().get();
        String filename = "somefile.txt";
        File f = File.createTempFile("peergos", "");
        byte[] originalFileContents = "Hello Peergos friend!".getBytes();
        Files.write(f.toPath(), originalFileContents);
        ResetableFileInputStream resetableFileInputStream = new ResetableFileInputStream(f);
        FileWrapper uploaded = u1Root.uploadOrReplaceFile(filename, resetableFileInputStream, f.length(),
                u1.network, u1.crypto, () -> false, l -> {}).get();

        // share the file from "a" to each of the others
        String originalPath = u1.username + "/" + filename;
        FileWrapper u1File = u1.getByPath(originalPath).get().get();
        u1.shareReadAccessWith(PathUtil.get(u1.username, filename), friends.stream().map(u -> u.username).collect(Collectors.toSet())).join();

        // check other users can read the file
        for (UserContext friend : friends) {
            Optional<FileWrapper> sharedFile = friend.getByPath(u1.username + "/" + filename).get();
            Assert.assertTrue("shared file present", sharedFile.isPresent());

            AsyncReader inputStream = sharedFile.get().getInputStream(friend.network,
                    friend.crypto, l -> {}).get();

            byte[] fileContents = Serialize.readFully(inputStream, sharedFile.get().getFileProperties().size).get();
            Assert.assertTrue("shared file contents correct", Arrays.equals(originalFileContents, fileContents));
        }

        UserContext userToUnshareWith = friends.stream().findFirst().get();
        String friendsPathToFile = u1.username + "/" + filename;
        Optional<FileWrapper> priorUnsharedView = userToUnshareWith.getByPath(friendsPathToFile).get();
        AbsoluteCapability priorPointer = priorUnsharedView.get().getPointer().capability;
        CommittedWriterData cwd = network.synchronizer.getValue(priorPointer.owner, priorPointer.writer).join().get(priorPointer.writer);
        CryptreeNode priorFileAccess = network.getMetadata(cwd, priorPointer).get().get();
        SymmetricKey priorMetaKey = priorFileAccess.getParentKey(priorPointer.rBaseKey);

        // unshare with a single user
        u1.unShareReadAccess(PathUtil.get(u1.username, filename), userToUnshareWith.username).join();

        String newname = "newname.txt";
        FileWrapper updatedParent = u1.getByPath(originalPath).get().get()
                .rename(newname, u1.getUserRoot().get(), PathUtil.get(originalPath), u1).get();
        Path newPath = PathUtil.get(u1.username, newname);
        AbsoluteCapability newCap = u1.getByPath(newPath).join().get().getPointer().capability;

        // check still logged in user can't read the new name
        Optional<FileWrapper> unsharedView = userToUnshareWith.getByPath(friendsPathToFile).get();
        String friendsNewPathToFile = u1.username + "/" + newname;
        Optional<FileWrapper> unsharedView2 = userToUnshareWith.getByPath(friendsNewPathToFile).get();
        CommittedWriterData cwd2 = network.synchronizer.getValue(priorPointer.owner, priorPointer.writer).join().get(priorPointer.writer);
        CryptreeNode fileAccess = network.getMetadata(cwd2, priorPointer.withMapKey(newCap.getMapKey(), newCap.bat)).get().get();
        // check we are trying to decrypt the correct thing
        PaddedCipherText priorPropsCipherText = ((CborObject.CborMap) priorFileAccess.toCbor()).getObject("p", PaddedCipherText::fromCbor);
        CborObject.CborMap priorFromParent = priorPropsCipherText.decrypt(priorMetaKey, x -> (CborObject.CborMap)x);
        FileProperties priorProps = FileProperties.fromCbor(priorFromParent.get("s"));
        try {
            // Try decrypting the new metadata with the old key
            PaddedCipherText propsCipherText = ((CborObject.CborMap) fileAccess.toCbor()).getObject("p", PaddedCipherText::fromCbor);
            CborObject.CborMap fromParent = propsCipherText.decrypt(priorMetaKey, x -> (CborObject.CborMap)x);
            FileProperties props = FileProperties.fromCbor(fromParent.get("s"));
            throw new IllegalStateException("We shouldn't be able to decrypt this after a rename! new name = " + props.name);
        } catch (InvalidCipherTextException e) {}
        try {
            FileProperties freshProperties = fileAccess.getProperties(priorPointer.rBaseKey);
            throw new IllegalStateException("We shouldn't be able to decrypt this after a rename!");
        } catch (InvalidCipherTextException e) {}

        Assert.assertTrue("target can't read through original path", ! unsharedView.isPresent());
        Assert.assertTrue("target can't read through new path", ! unsharedView2.isPresent());

        List<UserContext> updatedUserContexts = friends.stream()
                .map(e -> {
                    try {
                        return ensureSignedUp(e.username, shareePasswords.get(friends.indexOf(e)), network.clear(), crypto);
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex.getMessage(), ex);
                    }
                })
                .collect(Collectors.toList());

        List<UserContext> remainingUsers = updatedUserContexts.stream()
                .skip(1)
                .collect(Collectors.toList());

        UserContext u1New = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);

        // check remaining users can still read it
        for (UserContext userContext : remainingUsers) {
            String path = u1.username + "/" + newname;
            Optional<FileWrapper> sharedFile = userContext.getByPath(path).get();
            Assert.assertTrue("path '"+ path +"' is still available", sharedFile.isPresent());
        }

        // test that u1 can still access the original file
        Optional<FileWrapper> fileWithNewBaseKey = u1New.getByPath(u1.username + "/" + newname).get();
        Assert.assertTrue(fileWithNewBaseKey.isPresent());

        // Now modify the file
        byte[] suffix = "Some new data at the end".getBytes();
        AsyncReader suffixStream = new AsyncReader.ArrayBacked(suffix);
        FileWrapper parent = u1New.getByPath(u1New.username).get().get();
        parent.uploadFileSection(newname, suffixStream, false, originalFileContents.length,
                originalFileContents.length + suffix.length, Optional.empty(), true,
                u1New.network, crypto, () -> false, l -> {}, null, Optional.empty(), null, null).get();
        AsyncReader extendedContents = u1New.getByPath(u1.username + "/" + newname).get().get()
                .getInputStream(u1New.network, crypto, l -> {}).get();
        byte[] newFileContents = Serialize.readFully(extendedContents, originalFileContents.length + suffix.length).get();

        Assert.assertTrue(Arrays.equals(newFileContents, ArrayOps.concat(originalFileContents, suffix)));
    }

    private String random() {
        return ArrayOps.bytesToHex(crypto.random.randomBytes(15));
    }

    @Test
    public void shareFolderForWriteAccess() throws Exception {
        PeergosNetworkUtils.shareFolderForWriteAccess(network, network, 2, random);
    }

    @Test
    public void friendDeletesAccount() {
        String username1 = random();
        String password1 = random();
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(username1, password1, network, crypto);
        String username2 = random();
        String password2 = random();
        UserContext u2 = PeergosNetworkUtils.ensureSignedUp(username2, password2, network, crypto);
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(u1), Arrays.asList(u2));
        // Add file bigger than the 1MiB final quota
        u1.getUserRoot().join().uploadOrReplaceFile("afile.bin", AsyncReader.build(new byte[2*1024*1024]),
                2*1024*1024, u1.network, crypto, () -> false, x -> {}).join();
        u1.deleteAccount(password1, UserTests::noMfa).join();

        // Check u2 can still log in
        UserContext u2Refresh = PeergosNetworkUtils.ensureSignedUp(username2, password2, network, crypto);
    }

    @Test
    public void acceptAndReciprocateFollowRequest() throws Exception {
        String username1 = random();
        String password1 = random();
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(username1, password1, network, crypto);
        String username2 = random();
        String password2 = random();
        UserContext u2 = PeergosNetworkUtils.ensureSignedUp(username2, password2, network, crypto);
        u2.sendFollowRequest(u1.username, SymmetricKey.random()).get();
        List<FollowRequestWithCipherText> u1Requests = u1.processFollowRequests().get();
        assertTrue("Receive a follow request", u1Requests.size() > 0);
        u1.sendReplyFollowRequest(u1Requests.get(0), true, true).get();
        List<FollowRequestWithCipherText> u2FollowRequests = u2.processFollowRequests().get();
        Optional<FileWrapper> u1ToU2 = u2.getByPath("/" + u1.username).get();
        assertTrue("Friend root present after accepted follow request", u1ToU2.isPresent());

        Optional<FileWrapper> u2ToU1 = u1.getByPath("/" + u2.username).get();
        assertTrue("Friend root present after accepted follow request", u2ToU1.isPresent());

        Set<FileWrapper> children = u2ToU1.get().getChildren(crypto.hasher, u2.network).get();

        assertTrue("Browse to friend root", children.size() == 1);

        SocialState u1Social = PeergosNetworkUtils.ensureSignedUp(username1, password1, network.clear(), crypto)
                .getSocialState().get();

        Set<String> u1Following = u1Social.followingRoots.stream().map(f -> f.getName())
                .collect(Collectors.toSet());
        assertTrue("Following correct", u1Following.contains(u2.username));
        assertTrue("Followers correct", u1Social.followerRoots.containsKey(username2));

        SocialState u2Social = PeergosNetworkUtils.ensureSignedUp(username2, password2, network.clear(), crypto)
                .getSocialState().get();

        Set<String> u2Following = u2Social
                .followingRoots.stream().map(f -> f.getName())
                .collect(Collectors.toSet());
        assertTrue("Following correct", u2Following.contains(u1.username));
        assertTrue("Followers correct", u2Social.followerRoots.containsKey(username1));
    }

    @Test
    public void followRequestsSentAtOnce() throws Exception {
        // each request adds its target to the same file of pending requests, so sent at once they can lose each other's
        UserContext alice = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        List<UserContext> others = new ArrayList<>();
        for (int i = 0; i < 5; i++)
            others.add(PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto));
        List<CompletableFuture<?>> sends = others.stream()
                .map(u -> CompletableFuture.runAsync(() -> alice.sendInitialFollowRequest(u.username).join()))
                .collect(Collectors.toList());
        for (CompletableFuture<?> send : sends)
            send.get();
        Set<String> pending = alice.getSocialState().get().pendingOutgoing;
        for (UserContext u : others)
            assertTrue("Waiting on " + u.username + ", among " + pending, pending.contains(u.username));
    }

    @Test
    public void concurrentKeystoreUpdates() throws Exception {
        // each lookup of a user not yet in the keystore commits it, so lookups made at once must not clash
        String password = random();
        UserContext alice = PeergosNetworkUtils.ensureSignedUp(random(), password, network, crypto);
        List<UserContext> others = new ArrayList<>();
        for (int i = 0; i < 10; i++)
            others.add(PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto));
        List<CompletableFuture<Optional<PublicKeyHash>>> lookups = others.stream()
                .map(u -> alice.network.coreNode.getPublicKeyHash(u.username))
                .collect(Collectors.toList());
        for (int i = 0; i < others.size(); i++)
            Assert.assertEquals(Optional.of(others.get(i).signer.publicKeyHash), lookups.get(i).get());

        UserContext fresh = PeergosNetworkUtils.ensureSignedUp(alice.username, password, network.clear(), crypto);
        FileWrapper keystore = fresh.getByPath(alice.username + "/" + TofuCoreNode.KEY_STORE_NAME).join().get();
        byte[] raw = Serialize.readFully(keystore, crypto, fresh.network).join();
        TofuKeyStore stored = TofuKeyStore.fromCbor(CborObject.fromByteArray(raw));
        for (UserContext u : others)
            Assert.assertEquals(u.username, Optional.of(u.signer.publicKeyHash), stored.getPublicKey(u.username));
    }

    @Test
    public void keystoreUpdatesFromTwoSessions() throws Exception {
        String password = random();
        UserContext alice = PeergosNetworkUtils.ensureSignedUp(random(), password, network, crypto);
        UserContext otherDevice = PeergosNetworkUtils.ensureSignedUp(alice.username, password, network.clear(), crypto);
        UserContext bob = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        UserContext carol = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);

        Assert.assertEquals(Optional.of(bob.signer.publicKeyHash), alice.network.coreNode.getPublicKeyHash(bob.username).join());
        // this session's keystore predates bob's
        Assert.assertEquals(Optional.of(carol.signer.publicKeyHash), otherDevice.network.coreNode.getPublicKeyHash(carol.username).join());

        UserContext fresh = PeergosNetworkUtils.ensureSignedUp(alice.username, password, network.clear(), crypto);
        FileWrapper keystore = fresh.getByPath(alice.username + "/" + TofuCoreNode.KEY_STORE_NAME).join().get();
        TofuKeyStore stored = TofuKeyStore.fromCbor(CborObject.fromByteArray(Serialize.readFully(keystore, crypto, fresh.network).join()));
        Assert.assertEquals(Optional.of(bob.signer.publicKeyHash), stored.getPublicKey(bob.username));
        Assert.assertEquals(Optional.of(carol.signer.publicKeyHash), stored.getPublicKey(carol.username));
    }

    @Test
    public void inviteOfAUserNotInTheKeystore() throws Exception {
        String password = random();
        UserContext alice = PeergosNetworkUtils.ensureSignedUp(random(), random(), network.clear(), crypto);
        UserContext bob = PeergosNetworkUtils.ensureSignedUp(random(), password, network.clear(), crypto);
        UserContext carol = PeergosNetworkUtils.ensureSignedUp(random(), random(), network.clear(), crypto);
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(alice), Arrays.asList(bob, carol));
        Messenger alices = new Messenger(alice), bobs = new Messenger(bob);
        ChatController chat = alices.createChat().join();
        chat = alices.invite(chat, Arrays.asList(bob.username), Arrays.asList(bob.signer.publicKeyHash)).join();
        ChatController bobsChat = bobs.cloneLocallyAndJoin(bob.getByPath(alice.username + "/.messaging/" + chat.chatUuid + "/shared").join().get()).join();
        alices.invite(chat, Arrays.asList(carol.username), Arrays.asList(carol.signer.publicKeyHash)).join();

        // the merge looks carol up while it holds the lock that saving bob's keystore needs
        ChatController merged = bobs.mergeMessages(bobsChat, alice.username).get(60, TimeUnit.SECONDS);
        assertTrue(merged.getMemberNames().contains(carol.username));

        byte[] data = "still writing".getBytes();
        bob.getUserRoot().join().uploadOrReplaceFile("after.txt", AsyncReader.build(data), data.length, bob.network, crypto, () -> false, x -> {}).get(60, TimeUnit.SECONDS);
        UserContext fresh = PeergosNetworkUtils.ensureSignedUp(bob.username, password, network.clear(), crypto);
        FileWrapper keystore = fresh.getByPath(bob.username + "/" + TofuCoreNode.KEY_STORE_NAME).join().get();
        TofuKeyStore stored = TofuKeyStore.fromCbor(CborObject.fromByteArray(Serialize.readFully(keystore, crypto, fresh.network).join()));
        Assert.assertEquals(Optional.of(carol.signer.publicKeyHash), stored.getPublicKey(carol.username));
    }

    @Test
    public void verifyFriend() {
        String username1 = random();
        String password1 = random();
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(username1, password1, network, crypto);
        String username2 = random();
        String password2 = random();
        UserContext u2 = PeergosNetworkUtils.ensureSignedUp(username2, password2, network, crypto);
        u2.sendFollowRequest(u1.username, SymmetricKey.random()).join();
        List<FollowRequestWithCipherText> u1Requests = u1.processFollowRequests().join();
        assertTrue("Receive a follow request", u1Requests.size() > 0);
        u1.sendReplyFollowRequest(u1Requests.get(0), true, true).join();
        List<FollowRequestWithCipherText> u2FollowRequests = u2.processFollowRequests().join();

        // verify a friend and persist the result
        Pair<List<PublicKeyHash>, FingerPrint> u2FingerPrint = u2.generateFingerPrint(username1).join();
        Pair<List<PublicKeyHash>, FingerPrint> u1FingerPrint = u1.generateFingerPrint(username2).join();

        Assert.assertTrue("Verify fingerprint", u1FingerPrint.right.matches(u2FingerPrint.right));

        u1.addFriendAnnotation(new FriendAnnotation(username2, true, u1FingerPrint.left)).join();

        SocialState u1Social = PeergosNetworkUtils.ensureSignedUp(username1, password1, network.clear(), crypto)
                .getSocialState().join();
        FriendAnnotation annotation = u1Social.friendAnnotations.get(username2);
        Assert.assertTrue("Annotation persisted", annotation != null && annotation.isVerified());
    }

    @Test
    public void acceptButNotReciprocateFollowRequest() throws Exception {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        UserContext u2 = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        u2.sendFollowRequest(u1.username, SymmetricKey.random()).get();
        List<FollowRequestWithCipherText> u1Requests = u1.processFollowRequests().get();
        assertTrue("Receive a follow request", u1Requests.size() > 0);
        u1.sendReplyFollowRequest(u1Requests.get(0), true, false).get();
        List<FollowRequestWithCipherText> u2FollowRequests = u2.processFollowRequests().get();
        Optional<FileWrapper> u1Tou2 = u2.getByPath("/" + u1.username).get();
        Optional<FileWrapper> u2Tou1 = u1.getByPath("/" + u2.username).get();

        assertTrue("Friend root present after accepted follow request", u1Tou2.isPresent());
        assertTrue("Friend root not present after non reciprocated follow request", !u2Tou1.isPresent());

        Set<String> followers = u1.getFollowerNames().join();
        assertTrue(followers.contains(u2.username));

        // Now test them trying to become full friends after u1 unfollowing u2
        u1.unfollow(u2.username).join();
        u1.sendInitialFollowRequest(u2.username).join();
        List<FollowRequestWithCipherText> reqs = u2.processFollowRequests().get();
        u2.sendReplyFollowRequest(reqs.get(0), true, true).join();
        SocialState u1Social = u1.getSocialState().join();
        Assert.assertTrue(u1Social.followerRoots.containsKey(u2.username));
        Assert.assertTrue(u1Social.followingRoots.stream().anyMatch(f -> f.getName().equals(u2.username)));

        SocialState u2Social = u2.getSocialState().join();
        Assert.assertTrue(u2Social.followerRoots.containsKey(u1.username));
        Assert.assertTrue(u2Social.followingRoots.stream().anyMatch(f -> f.getName().equals(u1.username)));
    }

    @Test
    public void acceptThenCompleteFollowRequest() throws Exception {
        UserContext a = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        UserContext b = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        b.sendFollowRequest(a.username, SymmetricKey.random()).get();
        assertTrue(! b.getSocialState().join().getFollowing().contains(a.username));
        assertTrue(! b.getSocialState().join().getFollowers().contains(a.username));

        List<FollowRequestWithCipherText> aRequests = a.processFollowRequests().get();
        assertTrue("Receive a follow request", aRequests.size() > 0);
        a.sendReplyFollowRequest(aRequests.get(0), true, false).get();
        List<FollowRequestWithCipherText> bFollowRequests = b.processFollowRequests().get();
        Optional<FileWrapper> aTob = b.getByPath("/" + a.username).get();
        Optional<FileWrapper> bToa = a.getByPath("/" + b.username).get();

        assertTrue("Friend root present after accepted follow request", aTob.isPresent());
        assertTrue("Friend root not present after non reciprocated follow request", bToa.isEmpty());
        assertTrue(a.getSocialState().join().getFollowers().contains(b.username));
        assertTrue(b.getSocialState().join().getFollowing().contains(a.username));

        // Now test them trying to become full friends
        a.sendInitialFollowRequest(b.username).join();
        List<FollowRequestWithCipherText> reqs = b.processFollowRequests().get();
        b.sendReplyFollowRequest(reqs.get(0), true, true).join();
        SocialState aSocial = a.getSocialState().join();
        Assert.assertTrue(aSocial.followerRoots.containsKey(b.username));
        Assert.assertTrue(aSocial.followingRoots.stream().anyMatch(f -> f.getName().equals(b.username)));

        SocialState bSocial = b.getSocialState().join();
        Assert.assertTrue(bSocial.followerRoots.containsKey(a.username));
        Assert.assertTrue(bSocial.followingRoots.stream().anyMatch(f -> f.getName().equals(a.username)));

        assertTrue(b.getByPath("/" + a.username).join().isPresent());
        assertTrue(a.getByPath("/" + b.username).join().isPresent());
    }

    @Test
    public void denyThenSubsequentFollowRequest() throws Exception {
        UserContext a = PeergosNetworkUtils.ensureSignedUp("a-" + random(), random(), network, crypto);
        UserContext b = PeergosNetworkUtils.ensureSignedUp("b-" + random(), random(), network, crypto);
        UserContext c = PeergosNetworkUtils.ensureSignedUp("c-" + random(), random(), network, crypto);
        b.sendFollowRequest(a.username, SymmetricKey.random()).get();
        assertTrue(! b.getSocialState().join().getFollowing().contains(a.username));
        assertTrue(! b.getSocialState().join().getFollowers().contains(a.username));

        List<FollowRequestWithCipherText> aRequests = a.processFollowRequests().get();
        assertTrue("Receive a follow request", aRequests.size() > 0);
        a.sendReplyFollowRequest(aRequests.get(0), false, false).get();
        List<FollowRequestWithCipherText> bFollowRequests = b.processFollowRequests().get();
        assertTrue(bFollowRequests.isEmpty());
        //b.sendFollowRequest(a.username, SymmetricKey.random()).get();

        b.sendFollowRequest(c.username, SymmetricKey.random()).get();
        SocialState bState = b.getSocialState().join();
        assertTrue(bState.pendingIncoming.size() == 0);
        aRequests = b.processFollowRequests().get();
        bState = b.getSocialState().join();
        assertTrue(bState.pendingIncoming.size() == 0);
    }

    @Test
    public void acceptThenSubsequentFollowRequest() throws Exception {
        UserContext a = PeergosNetworkUtils.ensureSignedUp("a-" + random(), random(), network, crypto);
        UserContext b = PeergosNetworkUtils.ensureSignedUp("b-" + random(), random(), network, crypto);
        b.sendFollowRequest(a.username, SymmetricKey.random()).get();
        assertTrue(! b.getSocialState().join().getFollowing().contains(a.username));
        assertTrue(! b.getSocialState().join().getFollowers().contains(a.username));

        List<FollowRequestWithCipherText> aRequests = a.processFollowRequests().get();
        assertTrue("Receive a follow request", aRequests.size() > 0);
        a.sendReplyFollowRequest(aRequests.get(0), true, false).get();
        List<FollowRequestWithCipherText> bFollowRequests = b.processFollowRequests().join();
        assertTrue(bFollowRequests.isEmpty());
        List<FollowRequestWithCipherText> aFollowRequests = a.processFollowRequests().join();

        b.unfollow(a.username).join();
        b.sendFollowRequest(a.username, SymmetricKey.random()).get();
        SocialState aState = a.getSocialState().join();

        Set<String> followerNames = aState.followerRoots.keySet();
        Set<String> followeeNames = aState.followingRoots.stream().map(f -> f.getFileProperties().name).collect(Collectors.toSet());
        Set<String> friendNames = followerNames.stream().filter(x -> followeeNames.contains(x)).collect(Collectors.toSet());
        assertTrue(friendNames.isEmpty());
    }

    @Test
    public void friendshipRestoration() throws Exception {
        UserContext a = PeergosNetworkUtils.ensureSignedUp("a-" + random(), "password", network, crypto);
        UserContext b = PeergosNetworkUtils.ensureSignedUp("b-" + random(), "password", network, crypto);
        b.sendFollowRequest(a.username, SymmetricKey.random()).get();
        List<FollowRequestWithCipherText> aRequests = a.processFollowRequests().get();
        a.sendReplyFollowRequest(aRequests.get(0), true, true).get();
        b.processFollowRequests().join();
        a.processFollowRequests().join();
        assertTrue(a.getSocialState().join().getFriends().contains(b.username));
        assertTrue(b.getSocialState().join().getFriends().contains(a.username));

        a.unfollow(b.username).join();
        SocialState aState = a.getSocialState().join();
        assertTrue(aState.getFriends().isEmpty());
        assertTrue(aState.getFollowing().isEmpty());
        assertTrue(aState.getFollowers().contains(b.username));

        // unfollow is local only - b still thinks they are friends
        assertTrue(b.getSocialState().join().getFriends().contains(a.username));

        a.followAgain(b.username).join();
        assertTrue(a.getSocialState().join().getFriends().contains(b.username));

        // now remove as follower, then reunite
        a.removeFollower(b.username).join();
        aState = a.getSocialState().join();
        assertTrue(aState.getFriends().isEmpty());
        assertTrue(aState.getFollowing().contains(b.username));
        assertTrue(aState.getFollowers().isEmpty());

        SocialState bState = b.getSocialState().join();
        assertTrue(bState.getFriends().isEmpty());
        assertTrue(bState.getFollowing().isEmpty());
        assertTrue(bState.getFollowers().contains(a.username));

        b.sendInitialFollowRequest(a.username).join();
        aRequests = a.processFollowRequests().get();
        a.sendReplyFollowRequest(aRequests.get(0), true, true).get();
        b.processFollowRequests().join();
        assertTrue(a.getSocialState().join().getFriends().contains(b.username));
        assertTrue(b.getSocialState().join().getFriends().contains(a.username));
    }

    @Test
    public void concurrentMutualFollowRequests() throws Exception {
        UserContext a = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        UserContext b = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        b.sendFollowRequest(a.username, SymmetricKey.random()).get();
        a.sendFollowRequest(b.username, SymmetricKey.random()).get();

        // they should be friends now
        List<FollowRequestWithCipherText> bFollowRequests = b.processFollowRequests().get();
        List<FollowRequestWithCipherText> aFollowRequests = a.processFollowRequests().get();
        Optional<FileWrapper> aTob = b.getByPath("/" + a.username).get();
        Optional<FileWrapper> bToa = a.getByPath("/" + b.username).get();

        assertTrue("Friend root present after accepted follow request", aTob.isPresent());
        assertTrue("Friend root present after accepted follow request", bToa.isPresent());
        assertTrue(a.getSocialState().join().getFriends().contains(b.username));
        assertTrue(b.getSocialState().join().getFriends().contains(a.username));
    }

    @Test
    public void rejectFollowRequest() throws Exception {
        String username1 = random();
        String password1 = random();
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(username1, password1, network, crypto);
        String username2 = random();
        String password2 = random();
        UserContext u2 = PeergosNetworkUtils.ensureSignedUp(username2, password2, network, crypto);
        u2.sendFollowRequest(u1.username, SymmetricKey.random()).join();
        List<FollowRequestWithCipherText> u1Requests = u1.processFollowRequests().get();
        assertTrue("Receive a follow request", u1Requests.size() > 0);
        u1.sendReplyFollowRequest(u1Requests.get(0), false, false).join();
        List<FollowRequestWithCipherText> u2FollowRequests = u2.processFollowRequests().get();
        Optional<FileWrapper> u1Tou2 = u2.getByPath("/" + u1.username).get();
        assertTrue("Friend root not present after rejected follow request", ! u1Tou2.isPresent());

        Optional<FileWrapper> u2Tou1 = u1.getByPath("/" + u2.username).get();
        assertTrue("Friend root not present after non reciprocated follow request", !u2Tou1.isPresent());
    }

    @Test
    public void acceptAndReciprocateFollowRequestThenRemoveFollowRequest() throws Exception {
        String username1 = random();
        String password1 = random();
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(username1, password1, network, crypto);
        String username2 = random();
        String password2 = random();
        UserContext u2 = PeergosNetworkUtils.ensureSignedUp(username2, password2, network, crypto);
        u2.sendFollowRequest(u1.username, SymmetricKey.random()).get();
        List<FollowRequestWithCipherText> u1Requests = u1.processFollowRequests().get();
        assertTrue("Receive a follow request", u1Requests.size() > 0);
        u1.sendReplyFollowRequest(u1Requests.get(0), true, true).get();
        List<FollowRequestWithCipherText> u2FollowRequests = u2.processFollowRequests().get();
        Optional<FileWrapper> u1ToU2 = u2.getByPath("/" + u1.username).get();
        assertTrue("Friend root present after accepted follow request", u1ToU2.isPresent());

        Optional<FileWrapper> u2ToU1 = u1.getByPath("/" + u2.username).get();
        assertTrue("Friend root present after accepted follow request", u2ToU1.isPresent());

        Set<String> u1Following = PeergosNetworkUtils.ensureSignedUp(username1, password1, network.clear(), crypto).getSocialState().get()
                .followingRoots.stream().map(f -> f.getName())
                .collect(Collectors.toSet());
        assertTrue("Following correct", u1Following.contains(u2.username));

        Set<String> u2Following = PeergosNetworkUtils.ensureSignedUp(username2, password2, network.clear(), crypto).getSocialState().get()
                .followingRoots.stream().map(f -> f.getName())
                .collect(Collectors.toSet());
        assertTrue("Following correct", u2Following.contains(u1.username));

        UserContext q = u1;
        UserContext w = u2;

        q.removeFollower(username2).get();

        Optional<FileWrapper> u2ToU1Again = q.getByPath("/" + u2.username).get();
        assertTrue("Friend root present after unfollow request", u2ToU1Again.isPresent());

        w = PeergosNetworkUtils.ensureSignedUp(username2, password2, network, crypto);

        Optional<FileWrapper> u1ToU2Again = w.getByPath("/" + u1.username).get();
        assertTrue("Friend root NOT present after unfollow", !u1ToU2Again.isPresent());
    }

    @Test
    public void reciprocateButNotAcceptFollowRequest() throws Exception {
        String username1 = random();
        String password1 = random();
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(username1, password1, network, crypto);
        String username2 = random();
        String password2 = random();
        UserContext u2 = PeergosNetworkUtils.ensureSignedUp(username2, password2, network, crypto);
        u2.sendFollowRequest(u1.username, SymmetricKey.random()).join();
        List<FollowRequestWithCipherText> u1Requests = u1.processFollowRequests().get();
        assertTrue("Receive a follow request", u1Requests.size() > 0);
        u1.sendReplyFollowRequest(u1Requests.get(0), false, true).join();
        List<FollowRequestWithCipherText> u2FollowRequests = u2.processFollowRequests().get();
        Optional<FileWrapper> u1Tou2 = u2.getByPath("/" + u1.username).get();
        assertTrue("Friend root not present after rejected follow request", ! u1Tou2.isPresent());

        Optional<FileWrapper> u2Tou1 = u1.getByPath("/" + u2.username).get();
        assertTrue("Friend root present after reciprocated follow request", u2Tou1.isPresent());

        // Now test them trying to become full friends after u2 removes u1 as a follower
        u2.removeFollower(u1.username).join();
        Assert.assertTrue(u2.getSocialState().join().pendingIncoming.isEmpty());
        u2.sendInitialFollowRequest(u1.username).join();
        List<FollowRequestWithCipherText> reqs = u1.processFollowRequests().get();
        u1.sendReplyFollowRequest(reqs.get(0), true, true).join();

        SocialState u2Social = u2.getSocialState().join();
        Assert.assertTrue(u2Social.followerRoots.containsKey(u1.username));
        Assert.assertTrue(u2Social.followingRoots.stream().anyMatch(f -> f.getName().equals(u1.username)));

        SocialState u1Social = u1.getSocialState().join();
        Assert.assertTrue(u1Social.followerRoots.containsKey(u2.username));
        Assert.assertTrue(u1Social.followingRoots.stream().anyMatch(f -> f.getName().equals(u2.username)));
    }

    @Test
    public void unfollow() {
        String pw = "pw";
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), pw, network, crypto);
        UserContext u2 = PeergosNetworkUtils.ensureSignedUp(random(), pw, network, crypto);
        u2.sendFollowRequest(u1.username, SymmetricKey.random()).join();
        List<FollowRequestWithCipherText> u1Requests = u1.processFollowRequests().join();
        u1.sendReplyFollowRequest(u1Requests.get(0), true, true).join();
        List<FollowRequestWithCipherText> u2FollowRequests = u2.processFollowRequests().join();

        Set<String> u1Following = u1.getFollowing().join();
        Assert.assertTrue("u1 following u2", u1Following.contains(u2.username));

        u1.unfollow(u2.username).join();

        Set<String> newU1Following = u1.getFollowing().join();
        Assert.assertTrue("u1 no longer following u2", !newU1Following.contains(u2.username));

        Optional<FileWrapper> u2Tou1 = u1.getByPath("/" + u2.username).join();
        assertTrue("u1 can no longer see u2's root", u2Tou1.isEmpty());

        Optional<FileWrapper> u1Tou2 = u2.getByPath("/" + u1.username).join();
        assertTrue("u2 can still see u1's root", u1Tou2.isPresent());

        // now re-follow to become friends again
        u1.sendInitialFollowRequest(u2.username).join();
        u1.followAgain(u2.username).join();
        u2.processFollowRequests().join();

        Optional<FileWrapper> u1Tou2again = u2.getByPath("/" + u1.username).join();
        assertTrue("u2 can still see u1's root", u1Tou2again.isPresent());

        Optional<FileWrapper> u2Tou1again = u1.getByPath("/" + u2.username).join();
        assertTrue("u1 can see u2's root again", u2Tou1again.isPresent());
    }

    @Test
    public void removeFollower() {
        UserContext u1 = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        UserContext u2 = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        u2.sendFollowRequest(u1.username, SymmetricKey.random()).join();
        List<FollowRequestWithCipherText> u1Requests = u1.processFollowRequests().join();
        u1.sendReplyFollowRequest(u1Requests.get(0), true, true).join();
        List<FollowRequestWithCipherText> u2FollowRequests = u2.processFollowRequests().join();

        Set<String> u1Followers = u1.getFollowerNames().join();
        Assert.assertTrue("u1 following u2", u1Followers.contains(u2.username));

        u1.removeFollower(u2.username).join();

        Set<String> newU1Followers = u1.getFollowerNames().join();
        Assert.assertTrue("u1 no longer has u2 as follower", !newU1Followers.contains(u2.username));

        Set<String> u2Following = u2.getFollowing().join();
        Assert.assertTrue("u2 is no longer following u1", !u2Following.contains(u1.username));

        Optional<FileWrapper> u2Tou1 = u1.getByPath("/" + u2.username).join();
        assertTrue("u1 can still see u2's root", u2Tou1.isPresent());

        Optional<FileWrapper> u1Tou2 = u2.getByPath("/" + u1.username).join();
        assertTrue("u2 can no longer see u1's root", u1Tou2.isEmpty());
    }

    @Test
    public void removeFollowerWithWriteAccess() {
        String ownerPassword = random();
        UserContext owner = PeergosNetworkUtils.ensureSignedUp(random(), ownerPassword, network, crypto);
        UserContext removed = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        String keptPassword = random();
        UserContext kept = PeergosNetworkUtils.ensureSignedUp(random(), keptPassword, network, crypto);
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(owner), Arrays.asList(removed, kept));

        Path dir = PathUtil.get(owner.username, "shared-folder");
        Path file = dir.resolve("a.txt");
        owner.getUserRoot().join().mkdir(dir.getFileName().toString(), owner.network, false, owner.mirrorBatId(), crypto).join();
        owner.getByPath(dir).join().get().uploadOrReplaceFile("a.txt", AsyncReader.build(new byte[10]), 10,
                owner.network, crypto, () -> false, x -> {}).join();
        owner.shareReadAccessWith(dir, Set.of(removed.username, kept.username)).join();
        owner.shareWriteAccessWith(file, Set.of(removed.username, kept.username)).join();

        owner.removeFollower(removed.username).join();

        UserContext ownerAgain = PeergosNetworkUtils.ensureSignedUp(owner.username, ownerPassword, network.clear(), crypto);
        SocialState social = ownerAgain.getSocialState().join();
        Assert.assertFalse(social.followerRoots.containsKey(removed.username));
        Set<String> sharingDirs = ownerAgain.getByPath(PathUtil.get(owner.username, UserContext.SHARED_DIR_NAME)).join().get()
                .getChildren(crypto.hasher, ownerAgain.network).join().stream()
                .map(FileWrapper::getName)
                .collect(Collectors.toSet());
        Assert.assertFalse("removal completed", sharingDirs.stream().anyMatch(n -> n.contains(removed.username)));

        Assert.assertTrue(removed.getByPath(dir).join().isEmpty());
        UserContext keptAgain = PeergosNetworkUtils.ensureSignedUp(kept.username, keptPassword, network.clear(), crypto);
        Assert.assertTrue(keptAgain.getByPath(dir).join().isPresent());
        Assert.assertTrue(keptAgain.getByPath(file).join().get().isWritable());
    }

    @Test
    public void interruptedRemovalOfFollowerWithWriteAccessCompletes() {
        UserContext owner = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        UserContext removed = PeergosNetworkUtils.ensureSignedUp(random(), random(), network, crypto);
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(owner), Arrays.asList(removed));

        Path dir = PathUtil.get(owner.username, "shared-folder");
        Path file = dir.resolve("a.txt");
        owner.getUserRoot().join().mkdir(dir.getFileName().toString(), owner.network, false, owner.mirrorBatId(), crypto).join();
        owner.getByPath(dir).join().get().uploadOrReplaceFile("a.txt", AsyncReader.build(new byte[10]), 10,
                owner.network, crypto, () -> false, x -> {}).join();
        owner.shareReadAccessWith(dir, Set.of(removed.username)).join();
        owner.shareWriteAccessWith(file, Set.of(removed.username)).join();

        // as left by an older client, whose removal failed after hiding their sharing dir
        Path sharingPath = PathUtil.get(owner.username, UserContext.SHARED_DIR_NAME);
        FileWrapper sharing = owner.getByPath(sharingPath).join().get();
        sharing.getChild(removed.username, crypto.hasher, owner.network).join().get()
                .rename(".removing-" + removed.username, sharing, sharingPath.resolve(removed.username), owner).join();

        owner.getSocialState().join();
        Set<String> sharingDirs = owner.getByPath(sharingPath).join().get()
                .getChildren(crypto.hasher, owner.network).join().stream()
                .map(FileWrapper::getName)
                .collect(Collectors.toSet());
        Assert.assertFalse("removal completed", sharingDirs.stream().anyMatch(n -> n.contains(removed.username)));
        Assert.assertTrue(removed.getByPath(dir).join().isEmpty());
    }
}
