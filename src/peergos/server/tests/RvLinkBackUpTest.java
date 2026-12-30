package peergos.server.tests;

import org.junit.*;
import org.junit.runners.*;
import peergos.server.util.*;
import peergos.shared.inode.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/** In the shared folder /a/b its writer made a folder x, with a child in it that leads back up to b. What the owner does
 *  with x alone must leave the rest of b as it is. */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class RvLinkBackUpTest extends RvSupport {

    @BeforeClass
    public static void start() {
        init();
    }

    /** /a/b/x/up leads to /a/b, or with deeper /a/b/c/x/up to /a/b */
    private static Pair<UserContext, Path> looped(boolean deeper, BiConsumer<UserContext, Path> first) {
        Pair<UserContext, UserContext> users = sharedFolder("u");
        UserContext writer = users.right;
        Path b = PathUtil.get(users.left.username, "a", "b"), in = deeper ? b.resolve("c") : b, x = in.resolve("x");
        if (deeper)
            mkdir(writer, b, "c");
        mkdir(writer, in, "x");
        upload(writer, x, "inside.txt");
        first.accept(signIn(users.left.username), x);
        writer = signIn(writer.username);
        FileWrapper dir = writer.getByPath(x).join().get();
        WritableAbsoluteCapability up = writer.getByPath(b).join().get().writableFilePointer();
        RetrievedCapability node = dir.getPointer();
        List<NamedRelativeCapability> links = new ArrayList<>(links(writer, dir, node));
        links.add(new NamedRelativeCapability(new PathElement("up"), dir.writableFilePointer().relativise(up), Optional.of(true), Optional.of(""), Optional.empty()));
        rewrite(writer, dir, node, true, links, RelativeCapability.buildSubsequentChunk(crypto.random.randomBytes(32),
                Optional.of(Bat.random(crypto.random)), node.capability.rBaseKey));
        return new Pair<>(signIn(users.left.username), x);
    }

    private static final BiConsumer<UserContext, Path> NOTHING = (owner, x) -> {};

    private static String third;

    /** Someone else may read x, or write it, before the writer of b adds the link */
    private static BiConsumer<UserContext, Path> sharedWithAThird(boolean writing) {
        return (owner, x) -> {
            UserContext t = signIn("third" + random.nextInt(1_000_000));
            third = t.username;
            PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(owner), Arrays.asList(t));
            (writing ? owner.shareWriteAccessWith(x, Set.of(third)) : owner.shareReadAccessWith(x, Set.of(third))).join();
        };
    }

    private static Path b(Path x) {
        return x.subpath(0, 3);
    }

    private static void check(String what, String res, String user, Path x, Path to) {
        UserContext after = signIn(user);
        Path b = b(x);
        String one = outcome(() -> read(after, b.resolve("one.txt")));
        System.out.println("\nRV " + what + ": " + res + "; /a lists " + outcome(() -> names(after, b.getParent()))
                + "; b/one.txt: " + one
                + (to == null || ! res.equals("finished") ? "" : "; at the new place " + outcome(() -> names(after, to))
                + ", b/one.txt there: " + outcome(() -> read(after, to.resolve("b").resolve("one.txt")))));
        Assert.assertEquals("the rest of b is untouched", "contents of one.txt", one);
    }

    private static void move(String what, boolean deeper, boolean shared) {
        Pair<UserContext, Path> at = looped(deeper, shared ? sharedWithAThird(false) : NOTHING);
        UserContext owner = at.left;
        Path x = at.right, target = b(x).resolveSibling("sibling");
        String res = outcome(30, () -> {
            owner.getByPath(x).join().get().moveTo(owner.getByPath(target).join().get(), owner.getByPath(x.getParent()).join().get(), x, owner,
                    () -> Futures.of(false)).join();
            return "finished";
        });
        check(what, res, owner.username, x, target.resolve("x"));
    }

    @Test
    public void a1_moveRevokingAccess() {
        move("moving b/x, which a third can read, to /a/sibling, revoking that", false, true);
    }

    @Test
    public void a2_move() {
        move("moving b/x to /a/sibling", false, false);
    }

    @Test
    public void a3_moveOfADeeperFolder() {
        move("moving b/c/x to /a/sibling", true, false);
    }

    @Test
    public void a4_trash() {
        Pair<UserContext, Path> at = looped(false, NOTHING);
        UserContext owner = at.left;
        Path x = at.right, home = PathUtil.get(owner.username);
        mkdir(owner, home, "bin");
        String res = outcome(30, () -> {
            owner.getByPath(x).join().get().moveToTrash(owner.getByPath(home.resolve("bin")).join().get(),
                    owner.getByPath(x.getParent()).join().get(), x, "x", owner).join();
            return "finished";
        });
        check("moving b/x to the trash", res, owner.username, x, home.resolve("bin").resolve("x"));
    }

    @Test
    public void b1_deleteOne() {
        Pair<UserContext, Path> at = looped(false, NOTHING);
        UserContext owner = at.left;
        Path x = at.right;
        String res = outcome(30, () -> {
            owner.getByPath(x).join().get().remove(owner.getByPath(x.getParent()).join().get(), x, owner).join();
            return "finished";
        });
        check("deleting b/x", res, owner.username, x, null);
    }

    @Test
    public void b2_deleteInBulk() {
        Pair<UserContext, Path> at = looped(false, NOTHING);
        UserContext owner = at.left;
        Path x = at.right;
        String res = outcome(30, () -> {
            FileWrapper parent = owner.getByPath(x.getParent()).join().get();
            FileWrapper.deleteChildren(parent, Arrays.asList(owner.getByPath(x).join().get()), x.getParent(), owner).join();
            return "finished";
        });
        check("deleting b/x with the bulk delete", res, owner.username, x, null);
    }

    @Test
    public void c1_shareForWriting() {
        Pair<UserContext, Path> at = looped(false, NOTHING);
        UserContext owner = at.left;
        Path x = at.right;
        UserContext t = signIn("third" + random.nextInt(1_000_000));
        PeergosNetworkUtils.friendBetweenGroups(Arrays.asList(owner), Arrays.asList(t));
        String res = outcome(30, () -> {
            owner.shareWriteAccessWith(x, Set.of(t.username)).join();
            return "finished";
        });
        check("sharing b/x for writing", res, owner.username, x, null);
    }

    @Test
    public void c2_revokeReading() {
        Pair<UserContext, Path> at = looped(false, sharedWithAThird(false));
        String res = outcome(30, () -> {
            at.left.unShareReadAccessWith(at.right, Set.of(third)).join();
            return "finished";
        });
        check("revoking read access to b/x", res, at.left.username, at.right, null);
    }

    @Test
    public void c3_revokeWriting() {
        Pair<UserContext, Path> at = looped(false, sharedWithAThird(true));
        String res = outcome(30, () -> {
            at.left.unShareWriteAccessWith(at.right, Set.of(third)).join();
            return "finished";
        });
        check("revoking write access to b/x", res, at.left.username, at.right, null);
    }
}
