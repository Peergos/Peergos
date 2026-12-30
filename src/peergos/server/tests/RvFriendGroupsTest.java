package peergos.server.tests;

import org.junit.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;

/** The owner's client keeps its groups in line with the folders in /owner/shared, one per friend, each time it asks for
 *  the social state (which the app does when it starts). What if one of those folders can't be read just then? The
 *  friend is in the built in groups and in a custom one, "family", which has a file shared with it. */
public class RvFriendGroupsTest extends RvSupport {
    private UserContext owner, friend;
    private String friends, family;
    private Path file, sharing;

    @BeforeClass
    public static void start() {
        init();
    }

    @Before
    public void groups() {
        String suffix = "" + Math.abs(random.nextInt() % 1_000_000);
        owner = signIn("fgo" + suffix);
        friend = signIn("fgf" + suffix);
        PeergosNetworkUtils.friendBetweenGroups(List.of(owner), List.of(friend));
        owner.getSocialState().join();
        friends = owner.getGroupUid(SocialState.FRIENDS_GROUP_NAME).join().get();
        family = owner.createGroup("family", Set.of(friend.username)).join();
        Path home = PathUtil.get(owner.username);
        upload(owner, home, "holiday.txt");
        file = home.resolve("holiday.txt");
        sharing = PathUtil.get(owner.username, UserContext.SHARED_DIR_NAME, friend.username);
        owner.shareReadAccessWith(file, Set.of(family)).join();
        Assert.assertEquals("contents of holiday.txt", read(signIn(friend.username), file));
    }

    private String state() {
        UserContext o = signIn(owner.username);
        return "in friends: " + o.getGroupMembers(friends).join().contains(friend.username)
                + ", in family: " + o.getGroupMembers(family).join().contains(friend.username)
                + ", the friend reads the file: " + outcome(() -> read(signIn(friend.username), file));
    }

    private void check(String what, UserContext client, Runnable recover) {
        String res = outcome(60, () -> {
            client.getSocialState().join();
            return "finished";
        });
        recover.run();
        String after = state();
        String next = outcome(60, () -> {
            signIn(owner.username).getSocialState().join();
            return "finished";
        });
        String later = state();
        System.out.println("\nRV getSocialState with the friend's folder " + what + ": " + res + "; " + after
                + "\nRV   the next getSocialState, with everything readable again: " + next + "; " + later);
        Assert.assertTrue("the friend was thrown out of a group", after.startsWith("in friends: true, in family: true"));
        Assert.assertTrue("the friend is still out of a group", later.endsWith("contents of holiday.txt"));
    }

    @Test
    public void ofANewerVersion() {
        UserContext writer = signIn(owner.username);
        FileWrapper dir = writer.getByPath(sharing).join().get();
        RetrievedCapability node = dir.getPointer();
        byte[] readable = node.fileAccess.toCbor().serialize();
        replaceNode(writer, dir, node.capability, ofNewerVersion(node.fileAccess));
        check("of a newer version", signIn(owner.username), () -> replaceNode(signIn(owner.username), dir, node.capability, readable));
    }

    @Test
    public void missingForAMoment() {
        Cid node = (Cid) owner.getByPath(sharing).join().get().getPointer().fileAccess.committedHash().get();
        Link link = new Link();
        UserContext client = signIn(owner.username, link);
        link.blockMissing = c -> c.equals(node);
        check("missing for a moment", client, link::restore);
    }

    @Test
    public void behindALostConnection() {
        Cid node = (Cid) owner.getByPath(sharing).join().get().getPointer().fileAccess.committedHash().get();
        Link link = new Link();
        UserContext client = signIn(owner.username, link);
        link.blockFails = c -> c.equals(node);
        check("behind a lost connection", client, link::restore);
    }
}
