package peergos.server.tests;

import org.junit.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;

/** A folder with a node only a newer client can read ("Unknown cryptree version"), changed by this client. Nobody here
 *  is hostile: it is what a version bump looks like to a client that hasn't been updated. Once the user updates, what
 *  this client did must not have cost them the file. */
public class RvNewerVersionTest extends RvSupport {

    @BeforeClass
    public static void start() {
        init();
    }

    private UserContext owner, friend;
    private Path dir, target;

    @Before
    public void folder() {
        String suffix = "" + Math.abs(random.nextInt() % 1_000_000);
        owner = signIn("nvo" + suffix);
        friend = signIn("nvf" + suffix);
        PeergosNetworkUtils.friendBetweenGroups(List.of(owner), List.of(friend));
        Path home = PathUtil.get(owner.username);
        mkdir(owner, home, "d");
        mkdir(owner, home, "target");
        dir = home.resolve("d");
        target = home.resolve("target");
        for (String name : List.of("one", "two", "three"))
            upload(owner, dir, name);
        owner.shareReadAccessWith(dir, Set.of(friend.username)).join();
    }

    /** Do it while /d/two is written in a newer version, then see what an updated client finds */
    private void check(String what, java.util.function.Consumer<UserContext> change) {
        UserContext writer = signIn(owner.username);
        RetrievedCapability two = writer.getByPath(dir.resolve("two")).join().get().getPointer();
        byte[] readable = two.fileAccess.toCbor().serialize();
        replaceNode(writer, writer.getByPath(dir).join().get(), two.capability, ofNewerVersion(two.fileAccess));

        UserContext old = signIn(owner.username);
        String res = outcome(() -> {
            change.accept(old);
            return "done";
        });
        UserContext after = signIn(owner.username);
        boolean moved = after.getByPath(dir).join().isEmpty();
        Path now = moved ? target.resolve("d") : dir;
        System.out.println("\nRV " + what + ": " + res + "; the folder's links are now " + linked(after, now));
        Assert.assertTrue("the link to /d/two is gone, so an updated client can't find it either: " + linked(after, now),
                linked(after, now).contains("two"));
        // the update: the node can be read again, if the folder still leads to where it is
        AbsoluteCapability at = after.getByPath(now).join().get().getChildrenCapabilities(crypto.hasher, after.network).join().stream()
                .filter(c -> c.name.name.equals("two")).findFirst().get().cap;
        Assert.assertTrue("the folder still names /d/two, but it was left behind where nothing reads it",
                after.network.tree.get(writerData(at.owner, at.writer), at.owner, at.writer, at.getMapKey()).join().isPresent());
        replaceNode(after, after.getByPath(now).join().get(), at, readable);
        Assert.assertEquals("contents of two", read(signIn(owner.username), now.resolve("two")));
    }

    @Test
    public void renamingASibling() {
        check("rename of a sibling", c -> c.getByPath(dir.resolve("one")).join().get()
                .rename("uno", c.getByPath(dir).join().get(), dir.resolve("one"), c).join());
    }

    @Test
    public void revokingReadAccess() {
        check("revocation of read access", c -> c.unShareReadAccessWith(dir, Set.of(friend.username)).join());
    }

    @Test
    public void grantingWriteAccess() {
        check("granting write access", c -> c.shareWriteAccessWith(dir, Set.of(friend.username)).join());
    }

    @Test
    public void movingAndRevoking() {
        check("move that revokes access", c -> c.getByPath(dir).join().get().moveTo(c.getByPath(target).join().get(),
                c.getUserRoot().join(), dir, c, () -> Futures.of(false)).join());
    }

    /** The same for a later chunk of the folder itself, which holds further children */
    @Test
    public void revokingReadAccessOfAFolderWithSuchAChunk() {
        int max = CryptreeNode.getMaxChildLinksPerBlob();
        CryptreeNode.setMaxChildLinkPerBlob(3);
        try {
            for (int i = 0; i < 5; i++)
                upload(owner, dir, "f" + i);
            UserContext writer = signIn(owner.username);
            FileWrapper folder = writer.getByPath(dir).join().get();
            RetrievedCapability second = chunks(writer, folder, 10).get(1);
            Set<String> before = names(writer, dir);
            replaceNode(writer, folder, second.capability, ofNewerVersion(second.fileAccess));
            UserContext old = signIn(owner.username);
            String res = outcome(() -> old.unShareReadAccessWith(dir, Set.of(friend.username)).join());
            System.out.println("\nRV revocation with a second chunk of a newer version: " + res + "; before it had " + before);
            UserContext after = signIn(owner.username);
            FileWrapper now = after.getByPath(dir).join().get();
            Assert.assertArrayEquals("the folder was written again without its later chunks, now: " + outcome(() -> linked(after, dir)),
                    folder.getPointer().capability.getMapKey(), now.getPointer().capability.getMapKey());
        } finally {
            CryptreeNode.setMaxChildLinkPerBlob(max);
        }
    }
}
