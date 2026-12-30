package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.webdav.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;

/** A connection that is lost for a moment while a folder with a write-shared child is being listed. Only the shared
 *  child needs a request of its own (its writer's pointer), so only it can fail while its siblings load. */
public class RvPassingErrorTest extends RvSupport {

    @BeforeClass
    public static void start() {
        init();
    }

    private static boolean calledFrom(String method) {
        return StackWalker.getInstance().walk(s -> s.anyMatch(f -> f.getMethodName().equals(method)));
    }

    /** a/b is shared for writing, a/sibling isn't */
    @Test
    public void aListingDuringALostConnectionFailsRatherThanHidingAChild() {
        UserContext owner = sharedFolder("p").left;
        Path a = PathUtil.get(owner.username, "a");
        Link link = new Link();
        UserContext fresh = signIn(owner.username, link);
        FileWrapper dir = fresh.getByPath(a).join().get();
        PublicKeyHash bWriter = owner.getByPath(a.resolve("b")).join().get().writer();
        for (Throwable error : List.of(new java.net.ConnectException("Connection refused"),
                new java.net.SocketTimeoutException("Read timed out"),
                new peergos.shared.storage.RateLimitException())) {
            link.error = () -> error;
            link.pointerFails = w -> w.equals(bWriter);
            String res = outcome(() -> names(dir.getChildren(crypto.hasher, fresh.network).join()));
            link.restore();
            System.out.println("\nRV listing /a during " + error.getClass().getSimpleName() + ": " + res);
            Assert.assertTrue("hides a child without a word: " + res, res.startsWith("FAILED") || res.equals("[b, sibling]"));
        }
        // a pointer read that failed is answered from the writer's lock once more, on master too
        for (int i = 0; i < 3; i++)
            System.out.println("RV listing /a with the connection back, " + (i + 1) + ": " + outcome(() -> names(fresh, a)));
        Assert.assertEquals("[b, sibling]", "" + names(fresh, a));
    }

    /** UserCleanup deletes what its walk of the user's tree didn't reach */
    @Test
    public void aCleanupDuringALostConnectionKeepsASharedFolder() {
        Pair<UserContext, UserContext> users = sharedFolder("c");
        UserContext owner = users.left;
        Path a = PathUtil.get(owner.username, "a"), b = a.resolve("b");
        PublicKeyHash bWriter = owner.getByPath(b).join().get().writer();
        Link link = new Link();
        UserContext fresh = signIn(owner.username, link);
        // lost while the tool walks the tree, back afterwards
        link.pointerFails = w -> w.equals(bWriter) && calledFrom("traverseDescendants");
        String res = outcome(() -> {
            UserCleanup.clearUnreachableChampNodes(fresh);
            return "finished";
        });
        link.restore();
        UserContext after = signIn(owner.username);
        System.out.println("\nRV cleanup: " + res + ", pointer reads that failed: " + link.failures);
        System.out.println("RV afterwards /a lists " + names(after, a) + ", its links are " + linked(after, a)
                + ", b's writer is still owned: " + isOwned(after, bWriter));
        Assert.assertTrue("the shared folder is gone", after.getByPath(b).join().isPresent());
        Assert.assertEquals("contents of one.txt", read(after, b.resolve("one.txt")));
        Assert.assertTrue("its writer is no longer owned, so a GC will remove its blocks", isOwned(after, bWriter));
    }

    /** What the WebDAV COPY, a mounted drive's copy and rclone or rsync from the mount see */
    @Test
    public void theMountedDriveDoesNotHideASharedFolder() throws Exception {
        UserContext owner = sharedFolder("m").left;
        Path a = PathUtil.get(owner.username, "a");
        PublicKeyHash bWriter = owner.getByPath(a.resolve("b")).join().get().writer();
        Link link = new Link();
        UserContext fresh = signIn(owner.username, link);
        WebdavFileSystem fs = new WebdavFileSystem(fresh, MountConfig.disabled(), false);
        link.pointerFails = w -> w.equals(bWriter);
        String res = outcome(() -> new TreeSet<>(List.of(fs.getChildrenNames(null, "/" + a))));
        link.restore();
        System.out.println("\nRV mounted drive's names of /a during a lost connection: " + res);
        Assert.assertTrue("hides a child without a word: " + res, res.startsWith("FAILED"));
    }

    /** The strict listing, which copy, bulk delete and sync use */
    @Test
    public void aCopyDuringALostConnectionFails() {
        UserContext owner = sharedFolder("y").left;
        Path home = PathUtil.get(owner.username), a = home.resolve("a");
        mkdir(owner, home, "target");
        PublicKeyHash bWriter = owner.getByPath(a.resolve("b")).join().get().writer();
        Link link = new Link();
        UserContext fresh = signIn(owner.username, link);
        FileWrapper dir = fresh.getByPath(a).join().get(), target = fresh.getByPath(home.resolve("target")).join().get();
        link.pointerFails = w -> w.equals(bWriter);
        String res = outcome(() -> dir.copyTo(target, fresh).join());
        link.restore();
        System.out.println("\nRV copy of /a during a lost connection: " + res);
        Assert.assertTrue(res, res.startsWith("FAILED"));
    }
}
