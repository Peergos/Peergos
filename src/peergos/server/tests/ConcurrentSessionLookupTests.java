package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.display.*;
import peergos.shared.social.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

public class ConcurrentSessionLookupTests {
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

    private Path sharedFolder(UserContext owner, String name, String friend) {
        owner.getUserRoot().join().mkdir(name, owner.network, false, owner.mirrorBatId(), crypto).join();
        Path dir = PathUtil.get(owner.username, name);
        byte[] data = new byte[100];
        random.nextBytes(data);
        owner.getByPath(dir).join().get()
                .uploadOrReplaceFile("file", AsyncReader.build(data), data.length, owner.network, crypto, () -> false, x -> {})
                .join();
        owner.shareReadAccessWith(dir, Set.of(friend)).join();
        return dir;
    }

    /** One user signed in twice, as on two devices: each keeps a cache of what's been shared with them, and the other
     *  updating it first used to make a lookup fail as a concurrent modification and report the file as missing.
     */
    @Test
    public void lookupAfterAnotherSessionUpdatedTheShareCache() {
        String suffix = "" + Math.abs(random.nextInt() % 1_000_000);
        UserContext owner = signIn("co" + suffix);
        UserContext first = signIn("cf" + suffix);
        PeergosNetworkUtils.friendBetweenGroups(List.of(owner), List.of(first));
        Path dir = sharedFolder(owner, "one", first.username);
        Assert.assertTrue(first.getByPath(dir.resolve("file")).join().isPresent());

        UserContext second = signIn(first.username);
        Path other = sharedFolder(owner, "two", first.username);
        Assert.assertTrue(second.getByPath(other.resolve("file")).join().isPresent());

        Assert.assertTrue("a file shared earlier is still found",
                first.getByPath(dir.resolve("file")).join().isPresent());
        Assert.assertTrue("a folder shared earlier still lists its contents",
                ! first.getByPath(dir).join().get().getChildren(crypto.hasher, first.network).join().isEmpty());
    }

    private static AtomicBoolean duringNextCommit(UserContext user, Supplier<CompletableFuture<?>> otherWrite) {
        AtomicBoolean written = new AtomicBoolean();
        user.network.synchronizer.setCommitObserver((w, s) -> {
            if (written.compareAndSet(false, true))
                otherWrite.get().join();
        });
        return written;
    }

    /** Anything the other device writes just then fails the commit that records a new share. It used to count as
     *  recorded all the same, and so to stay missing until its owner shared something else.
     */
    @Test
    public void lookupOfANewShareWhilstAnotherSessionWrites() {
        String suffix = "" + Math.abs(random.nextInt() % 1_000_000);
        UserContext owner = signIn("no" + suffix);
        UserContext first = signIn("nf" + suffix);
        PeergosNetworkUtils.friendBetweenGroups(List.of(owner), List.of(first));
        UserContext second = signIn(first.username);
        Path dir = sharedFolder(owner, "one", first.username);

        AtomicBoolean written = duringNextCommit(first, () -> second.getUserRoot()
                .thenCompose(home -> home.mkdir("mine", second.network, false, second.mirrorBatId(), crypto)));
        Assert.assertTrue("the new share is found", first.getByPath(dir.resolve("file")).join().isPresent());
        Assert.assertTrue("the other session wrote meanwhile", written.get());
    }

    /** What a new friend shares first is recorded by whichever device looks at it first. The others didn't notice, so it
     *  was missing there.
     */
    @Test
    public void firstShareOfANewFriendFoundByAnotherSessionFirst() {
        String suffix = "" + Math.abs(random.nextInt() % 1_000_000);
        UserContext owner = signIn("so" + suffix);
        UserContext first = signIn("sf" + suffix);
        PeergosNetworkUtils.friendBetweenGroups(List.of(owner), List.of(first));
        UserContext second = signIn(first.username);
        Path dir = sharedFolder(owner, "one", first.username);
        owner.shareWriteAccessWith(dir, Set.of(first.username)).join();

        for (UserContext session : List.of(second, first))
            Assert.assertEquals("the folder opens and lists its file", 1,
                    session.getByPath(dir).join().get().getChildren(crypto.hasher, session.network).join().size());
    }

    private static CompletableFuture<?> post(UserContext user, SocialFeed feed, String text) {
        return feed.createNewPost(SocialPost.createInitialPost(user.username, List.of(new Text(text)), SocialPost.Resharing.Friends));
    }

    /** The news feed is open on one device whilst another adds to it. The first one's next update used to wait for
     *  itself for ever, and so did everything written after it.
     */
    @Test
    public void newsFeedChangedByAnotherSession() throws Exception {
        String suffix = "" + Math.abs(random.nextInt() % 1_000_000);
        UserContext friend = signIn("fo" + suffix);
        UserContext first = signIn("ff" + suffix);
        PeergosNetworkUtils.friendBetweenGroups(List.of(friend), List.of(first));
        SocialFeed feed = first.getSocialFeed().join().update().join();
        int before = feed.getFeedSize();
        UserContext second = signIn(first.username);

        post(second, second.getSocialFeed().join(), "one").join();
        post(first, feed, "two").get(60, TimeUnit.SECONDS);
        sharedFolder(friend, "photos", first.username);
        Assert.assertEquals("two posts and a share", before + 3, second.getSocialFeed().join().update().join().getFeedSize());
        sharedFolder(friend, "recipes", first.username);
        Assert.assertEquals("and another share", before + 4, feed.update().get(60, TimeUnit.SECONDS).getFeedSize());
    }

    /** An update that fails has stored nothing, so what was there before must still be what the feed shows */
    @Test
    public void newsFeedAfterAFailedUpdate() throws Exception {
        String suffix = "" + Math.abs(random.nextInt() % 1_000_000);
        UserContext friend = signIn("uo" + suffix);
        UserContext first = signIn("uf" + suffix);
        PeergosNetworkUtils.friendBetweenGroups(List.of(friend), List.of(first));
        SocialFeed feed = first.getSocialFeed().join().update().join();
        int before = feed.getFeedSize();
        UserContext second = signIn(first.username);
        SocialFeed secondFeed = second.getSocialFeed().join();
        sharedFolder(friend, "photos", first.username);

        duringNextCommit(first, () -> post(second, secondFeed, "one"));
        try {
            feed.update().get(60, TimeUnit.SECONDS);
            Assert.fail("the other session's post should have failed this update");
        } catch (ExecutionException expected) {}
        Assert.assertEquals(before, feed.getFeedSize());
        Assert.assertEquals(before, feed.getShared(0, before, crypto, first.network).get(60, TimeUnit.SECONDS).size());
        Assert.assertEquals("the post and the share", before + 2, feed.update().get(60, TimeUnit.SECONDS).getFeedSize());
    }
}
