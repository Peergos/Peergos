package peergos.server.tests;

import org.junit.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/** What the owner can still do with /a while the root node of the write shared folder /a/b in it can't be used, and what
 *  deleting /a leaves of b's writing space */
public class RvHiddenChildTest extends RvSupport {

    @BeforeClass
    public static void start() {
        init();
    }

    private void each(String fault, BiConsumer<UserContext, FileWrapper> breakIt) {
        Map<String, BiFunction<UserContext, Path, Object>> ops = new LinkedHashMap<>();
        ops.put("list /a", (o, a) -> names(o, a));
        ops.put("make a folder b in /a", (o, a) -> {
            mkdir(o, a, "b");
            return "made; /a links " + linked(o, a);
        });
        ops.put("upload a file b into /a", (o, a) -> {
            upload(o, a, "b");
            return "uploaded; /a links " + linked(o, a);
        });
        ops.put("rename /a/sibling", (o, a) -> {
            o.getByPath(a.resolve("sibling")).join().get().rename("s2", o.getByPath(a).join().get(), a.resolve("sibling"), o).join();
            return "renamed; /a links " + linked(o, a);
        });
        ops.put("copy /a", (o, a) -> {
            mkdir(o, a.getParent(), "t");
            o.getByPath(a).join().get().copyTo(o.getByPath(a.resolveSibling("t")).join().get(), o).join();
            return "copied; the copy links " + linked(o, a.resolveSibling("t").resolve("a"));
        });
        ops.put("delete /a", (o, a) -> {
            o.getByPath(a).join().get().remove(o.getByPath(a.getParent()).join().get(), a, o).join();
            return "deleted; home links " + linked(o, a.getParent());
        });
        for (Map.Entry<String, BiFunction<UserContext, Path, Object>> op : ops.entrySet()) {
            Pair<UserContext, UserContext> users = sharedFolder("h");
            Path a = PathUtil.get(users.left.username, "a"), b = a.resolve("b");
            FileWrapper folder = users.right.getByPath(b).join().get();
            PublicKeyHash writer = folder.writer();
            breakIt.accept(users.right, folder);
            UserContext owner = signIn(users.left.username);
            String res = outcome(60, () -> op.getValue().apply(owner, a));
            System.out.println("\nRV " + fault + ", " + op.getKey() + ": " + res + "; b's writer is owned: " + isOwned(owner, writer));
        }
    }

    @Test
    public void malformedRoot() {
        each("b's root malformed", (w, b) -> replaceNode(w, b, b.getPointer().capability, malformed()));
    }

    @Test
    public void rootOfANewerVersion() {
        each("b's root of a newer version", (w, b) -> replaceNode(w, b, b.getPointer().capability, ofNewerVersion(b.getPointer().fileAccess)));
    }

    @Test
    public void rootGone() {
        each("b's root gone", (w, b) -> deleteChunk(w, b, b.getPointer()));
    }
}
