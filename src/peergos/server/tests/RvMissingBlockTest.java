package peergos.server.tests;

import org.junit.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/** A folder d with the files one, two and three, changed while the server says that it doesn't have the block of
 *  two's node. It does again right afterwards. The change must fail, or leave the file where it is. */
public class RvMissingBlockTest extends RvSupport {

    @BeforeClass
    public static void start() {
        init();
    }

    private UserContext owner, friend;
    private Path dir, target;

    @Before
    public void folder() {
        String suffix = "" + Math.abs(random.nextInt() % 1_000_000);
        owner = signIn("mbo" + suffix);
        friend = signIn("mbf" + suffix);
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

    private void check(String what, Consumer<UserContext> change) {
        Cid node = (Cid) signIn(owner.username).getByPath(dir.resolve("two")).join().get().getPointer().fileAccess.committedHash().get();
        Link link = new Link();
        UserContext client = signIn(owner.username, link);
        link.blockMissing = c -> c.equals(node);
        String res = outcome(60, () -> {
            change.accept(client);
            return "finished";
        });
        link.restore();
        UserContext after = signIn(owner.username);
        Path now = after.getByPath(dir).join().isEmpty() ? target.resolve("d") : dir;
        System.out.println("\nRV " + what + ": " + res + "; missing " + link.missing.get() + " times; the folder's links are now "
                + linked(after, now) + "; two: " + outcome(() -> read(after, now.resolve("two"))));
        Assert.assertTrue("the link to /d/two is gone", linked(after, now).contains("two"));
        Assert.assertEquals("contents of two", read(after, now.resolve("two")));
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
    public void grantingWriteAccessToASibling() {
        check("granting write access to a sibling", c -> c.shareWriteAccessWith(dir.resolve("one"), Set.of(friend.username)).join());
    }

    @Test
    public void movingAndRevoking() {
        check("move that revokes access", c -> c.getByPath(dir).join().get().moveTo(c.getByPath(target).join().get(),
                c.getUserRoot().join(), dir, c, () -> Futures.of(false)).join());
    }

    @Test
    public void uploading() {
        check("upload of another file", c -> upload(c, dir, "four"));
    }

    @Test
    public void deletingASibling() {
        check("delete of a sibling", c -> c.getByPath(dir.resolve("one")).join().get()
                .remove(c.getByPath(dir).join().get(), dir.resolve("one"), c).join());
    }
}
