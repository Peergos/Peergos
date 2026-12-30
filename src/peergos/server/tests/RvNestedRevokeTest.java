package peergos.server.tests;

import org.junit.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/** a/b is write shared, and so is a/b/nested inside it. What happens to nested when b is revoked, moved, renamed or
 *  deleted, or its sibling changed, while nested can't be loaded for a moment? */
public class RvNestedRevokeTest extends RvSupport {

    @BeforeClass
    public static void start() {
        init();
    }

    private void check(String what, BiFunction<UserContext, Path, Object> op, Path[] places) {
        for (String fault : List.of("its pointer can't be read", "its root's block can't be read", "its root's block is missing for a moment")) {
            Pair<UserContext, UserContext> users = sharedFolder("n");
            Path a = PathUtil.get(users.left.username, "a"), b = a.resolve("b"), nested = b.resolve("nested");
            mkdir(users.left, b, "nested");
            upload(users.left, nested, "inside.txt");
            users.left.shareWriteAccessWith(nested, Set.of(users.right.username)).join();

            Link link = new Link();
            UserContext owner = signIn(users.left.username, link);
            FileWrapper n = signIn(users.left.username).getByPath(nested).join().get();
            PublicKeyHash writer = n.writer();
            Cid root = (Cid) n.getPointer().fileAccess.committedHash().get();
            Predicate<PublicKeyHash> pointerFails = w -> w.equals(writer);
            // sign in and find b before the fault starts
            owner.getByPath(b).join().get();
            if (fault.startsWith("its pointer"))
                link.pointerFails = pointerFails;
            else if (fault.contains("can't"))
                link.blockFails = c -> c.equals(root);
            else
                link.blockMissing = c -> c.equals(root);
            String res = outcome(60, () -> op.apply(owner, b));
            link.restore();
            UserContext after = signIn(users.left.username);
            String found = "nowhere";
            for (Path p : places) {
                Path at = a.resolve(p);
                if (after.getByPath(at).join().isPresent()) {
                    Set<String> links = linked(after, at);
                    String inside = links.contains("nested") ? outcome(() -> read(after, at.resolve("nested").resolve("inside.txt"))) : "nested IS GONE";
                    found = p + " has " + links + ", " + inside;
                }
            }
            System.out.println("\nRV " + what + " while " + fault + ": " + res + "; afterwards " + found + ", nested's old writer is owned: " + isOwned(after, writer));
        }
    }

    @Test
    public void revoke() {
        check("revoking write access to b", (o, b) -> {
            o.unShareWriteAccessWith(b, o.sharedWith(b).join().writeAccess).join();
            return "finished";
        }, new Path[]{PathUtil.get("b")});
    }

    @Test
    public void moveRevoking() {
        check("moving b, revoking access", (o, b) -> {
            o.getByPath(b).join().get().moveTo(o.getByPath(b.getParent().resolve("sibling")).join().get(),
                    o.getByPath(b.getParent()).join().get(), b, o, () -> Futures.of(false)).join();
            return "finished";
        }, new Path[]{PathUtil.get("b"), PathUtil.get("sibling", "b")});
    }

    @Test
    public void renameAFileBesideIt() {
        check("renaming a file beside nested", (o, b) -> {
            o.getByPath(b.resolve("one.txt")).join().get().rename("uno.txt", o.getByPath(b).join().get(), b.resolve("one.txt"), o).join();
            return "finished";
        }, new Path[]{PathUtil.get("b")});
    }
}
