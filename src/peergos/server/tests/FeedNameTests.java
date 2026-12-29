package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.shared.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.display.*;
import peergos.shared.social.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** One friend's name can be the start of another's, e.g. anna and anna2 */
public class FeedNameTests {

    private static Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    private static UserService service;
    private static final Crypto crypto = Main.initCrypto();
    private final Random random = new Random();
    private final NetworkAccess network;

    public FeedNameTests() {
        this.network = NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher,
                Arrays.asList("peergos"), false);
    }

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    private static Path post(UserContext u, String text) {
        SocialPost post = SocialPost.createInitialPost(u.username, Arrays.asList(new Text(text)), SocialPost.Resharing.Followers);
        Path path = u.getSocialFeed().join().createNewPost(post).join().left;
        String followers = u.getSocialState().join().getFollowersGroupUid();
        u.shareReadAccessWith(path, Set.of(followers)).join();
        return path;
    }

    private static List<SharedItem> posts(UserContext u) {
        SocialFeed feed = u.getSocialFeed().join().update().join();
        return feed.getShared(0, feed.getFeedSize(), u.crypto, u.network).join().stream()
                .filter(i -> i.path.contains("/.posts/"))
                .collect(Collectors.toList());
    }

    @Test
    public void groupsOfSimilarNames() {
        Map<String, EntryPoint> groups = new HashMap<>();
        for (String name : Arrays.asList("anna", "anna-b", "anna2"))
            groups.put("/" + name + "/shared/.uid", new EntryPoint(null, name));
        groups.put("anna/shared/.older", new EntryPoint(null, "anna"));
        FriendsGroups all = new FriendsGroups(groups);
        Assert.assertEquals(Set.of("anna"), all.getFriends("anna").stream().map(e -> e.ownerName).collect(Collectors.toSet()));
        Assert.assertEquals(Set.of("anna-b"), all.getFriends("anna-b").stream().map(e -> e.ownerName).collect(Collectors.toSet()));
        Assert.assertTrue(all.getFriends("ann").isEmpty());
    }

    @Test
    public void postsKeepTheirAuthor() {
        String password = "notagoodone", name = "n" + generateUsername(random).substring(0, 8).replace("-", "x");
        UserContext person = ensureSignedUp(name, password, network, crypto);
        UserContext similar = ensureSignedUp(name + "-b", password, network, crypto);
        UserContext reader = ensureSignedUp("r" + name, password, network, crypto);
        friendBetweenGroups(Arrays.asList(reader), Arrays.asList(person, similar));
        post(person, "from the person");
        post(similar, "from the similar name");
        Assert.assertEquals(2, posts(reader).size());
        // a new session takes the groups from the file kept in our home folder
        for (int i = 0; i < 2; i++) {
            post(similar, "more " + i);
            post(person, "more " + i);
            UserContext again = PeergosNetworkUtils.ensureSignedUp("r" + name, password, network, crypto);
            List<SharedItem> items = posts(again);
            Assert.assertEquals("each post once", 4 + 2 * i, items.size());
            for (SharedItem item : items) {
                Assert.assertEquals(item.path, item.owner, item.sharer);
                Assert.assertTrue(item.path.startsWith("/" + item.owner + "/"));
            }
        }
    }

    @Test
    public void commentOnAPostOfASimilarName() {
        String password = "notagoodone", name = "c" + generateUsername(random).substring(0, 8).replace("-", "x");
        UserContext person = ensureSignedUp(name, password, network, crypto);
        UserContext similar = ensureSignedUp(name + "-b", password, network, crypto);
        UserContext other = ensureSignedUp("o" + name, password, network, crypto);
        friendBetweenGroups(Arrays.asList(person), Arrays.asList(similar, other));
        friendBetweenGroups(Arrays.asList(other), Arrays.asList(similar));
        Path path = post(similar, "from the similar name");
        Assert.assertEquals(1, posts(person).size());
        SharedItem seen = posts(other).get(0);
        FileWrapper file = other.getByPath(path.toString()).join().get();
        SocialPost original = Serialize.parse(file, SocialPost::fromCbor, network, crypto).join();
        FileRef parent = new FileRef(path.toString(), seen.cap, original.contentHash(crypto.hasher).join());
        SocialPost comment = SocialPost.createComment(parent, SocialPost.Resharing.Followers, other.username, Arrays.asList(new Text("a comment")));
        Path commentPath = other.getSocialFeed().join().createNewPost(comment).join().left;
        other.shareReadAccessWith(commentPath, Set.of(other.getSocialState().join().getFollowersGroupUid())).join();
        // it is not the person's own post, which they can't write to
        Assert.assertEquals(2, posts(person).size());
    }
}
