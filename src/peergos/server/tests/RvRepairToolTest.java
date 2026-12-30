package peergos.server.tests;

import org.junit.*;
import peergos.server.util.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;

/** RemoveUnreachableChild on a shared folder a/b that isn't lost: its node is only unreadable from here, now */
public class RvRepairToolTest extends RvSupport {

    @BeforeClass
    public static void start() {
        init();
    }

    private void check(String what, UserContext owner, UserContext user, Runnable recover) {
        Path a = PathUtil.get(owner.username, "a"), b = a.resolve("b");
        PublicKeyHash bWriter = owner.getByPath(b).join().get().writer();
        String res = outcome(() -> RemoveUnreachableChild.removeUnreachableChild(user, a, "b", false) ? "DETACHED" : "no");
        recover.run();
        UserContext after = signIn(owner.username);
        System.out.println("\nRV RemoveUnreachableChild on " + what + ": " + res + "; afterwards a links to " + linked(after, a)
                + ", b's writer is owned: " + isOwned(after, bWriter));
        Assert.assertTrue("a healthy folder was detached, and a GC will remove its blocks", linked(after, a).contains("b") && isOwned(after, bWriter));
        Assert.assertEquals("contents of one.txt", read(after, b.resolve("one.txt")));
    }

    /** The pointer and champ say the node is there, its block doesn't arrive: a server that hasn't got it yet, or answers
     *  with nothing */
    @Test
    public void aBlockMissingForAMoment() {
        UserContext owner = sharedFolder("rm").left;
        Path b = PathUtil.get(owner.username, "a", "b");
        Cid node = (Cid) owner.getByPath(b).join().get().getPointer().fileAccess.committedHash().get();
        Link link = new Link();
        UserContext user = signIn(owner.username, link);
        link.blockMissing = c -> c.equals(node);
        check("a folder whose node's block is missing for a moment", owner, user, link::restore);
    }

    /** Written by a client newer than the tool */
    @Test
    public void aNodeOfANewerVersion() {
        UserContext owner = sharedFolder("rv").left;
        Path b = PathUtil.get(owner.username, "a", "b");
        FileWrapper folder = owner.getByPath(b).join().get();
        RetrievedCapability node = folder.getPointer();
        byte[] readable = node.fileAccess.toCbor().serialize();
        replaceNode(owner, folder, node.capability, ofNewerVersion(node.fileAccess));
        UserContext user = signIn(owner.username);
        Path a = b.getParent();
        String res = outcome(() -> RemoveUnreachableChild.removeUnreachableChild(user, a, "b", false) ? "DETACHED" : "no");
        UserContext after = signIn(owner.username);
        System.out.println("\nRV RemoveUnreachableChild on a folder of a newer version: " + res + "; afterwards a links to " + linked(after, a)
                + ", b's writer is owned: " + isOwned(after, folder.writer()));
        Assert.assertTrue("a folder a newer client can open was detached", linked(after, a).contains("b") && isOwned(after, folder.writer()));
        replaceNode(after, folder, node.capability, readable);
        Assert.assertEquals("contents of one.txt", read(signIn(owner.username), b.resolve("one.txt")));
    }
}
