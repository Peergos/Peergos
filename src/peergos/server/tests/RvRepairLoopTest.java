package peergos.server.tests;

import org.junit.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/** Which of the owner's actions make a folder whose first chunk links to itself changeable again. The chunk is full, so
 *  a new file needs the next one. */
public class RvRepairLoopTest extends RvSupport {
    private static int max;

    @BeforeClass
    public static void start() {
        init();
        max = CryptreeNode.getMaxChildLinksPerBlob();
        CryptreeNode.setMaxChildLinkPerBlob(2);
    }

    @AfterClass
    public static void end() {
        CryptreeNode.setMaxChildLinkPerBlob(max);
    }

    private static void check(String what, Function<Path, Path> resultOf, BiFunction<UserContext, Path, Object> repair) {
        Pair<UserContext, UserContext> users = sharedFolder("rl");
        UserContext writer = users.right;
        Path b = PathUtil.get(users.left.username, "a", "b");
        FileWrapper dir = writer.getByPath(b).join().get();
        rewrite(writer, dir, dir.getPointer(), true, links(writer, dir, dir.getPointer()), pointerTo(dir.getPointer()));

        UserContext owner = signIn(users.left.username);
        String before = outcome(30, () -> {
            upload(owner, b, "three.txt");
            return "uploaded";
        });
        String res = outcome(60, () -> repair.apply(signIn(owner.username), b));
        Path at = resultOf.apply(b);
        String after = outcome(30, () -> {
            upload(signIn(owner.username), at, "three.txt");
            return "uploaded, now lists " + names(signIn(owner.username), at);
        });
        System.out.println("\nRV upload into the looped folder: " + before + "\nRV after " + what + " (" + res + "): " + after);
    }

    private static Object move(UserContext o, Path b, boolean keep) {
        o.getByPath(b).join().get().moveTo(o.getByPath(b.resolveSibling("sibling")).join().get(), o.getByPath(b.getParent()).join().get(),
                b, o, () -> Futures.of(keep)).join();
        return "moved";
    }

    @Test
    public void revokingWriteAccess() {
        check("revoking write access", b -> b, (o, b) -> {
            o.unShareWriteAccessWith(b, o.sharedWith(b).join().writeAccess).join();
            return "revoked";
        });
    }

    @Test
    public void aMoveThatRevokesAccess() {
        check("a move that revokes access", b -> b.resolveSibling("sibling").resolve("b"), (o, b) -> move(o, b, false));
    }

    @Test
    public void aMoveThatKeepsAccess() {
        check("a move that keeps access", b -> b.resolveSibling("sibling").resolve("b"), (o, b) -> move(o, b, true));
    }

    @Test
    public void copying() {
        check("copying it", b -> b.resolveSibling("sibling").resolve("b"), (o, b) -> {
            o.getByPath(b).join().get().copyTo(o.getByPath(b.resolveSibling("sibling")).join().get(), o).join();
            return "copied";
        });
    }
}
