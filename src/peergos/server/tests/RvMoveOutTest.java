package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.webdav.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;

/** Moving a folder out of the mounted drive, which a file manager, mv or rclone do by listing and copying it and then
 *  deleting it. The connection is lost for a moment while they list. */
public class RvMoveOutTest extends RvSupport {

    @BeforeClass
    public static void start() {
        init();
    }

    private static void copyOut(WebdavFileSystem drive, String dir, Set<String> copied) {
        for (String name : drive.getChildrenNames(null, dir)) {
            String child = dir + "/" + name;
            copied.add(child.substring(child.indexOf("/a")));
            if (drive.getStoredObject(null, child).isFolder())
                copyOut(drive, child, copied);
        }
    }

    /** As rm -r does: whatever is there now, then the folder itself */
    private static void remove(WebdavFileSystem drive, String dir) {
        for (String name : drive.getChildrenNames(null, dir)) {
            String child = dir + "/" + name;
            if (drive.getStoredObject(null, child).isFolder())
                remove(drive, child);
            else
                drive.removeObject(null, child);
        }
        drive.removeObject(null, dir);
    }

    @Test
    public void aFolderMovedOutOfTheDriveIsDeletedOnlyOnceAllOfItIsCopied() {
        UserContext owner = sharedFolder("v").left;
        Path a = PathUtil.get(owner.username, "a"), b = a.resolve("b");
        PublicKeyHash bWriter = owner.getByPath(b).join().get().writer();
        Link link = new Link();
        WebdavFileSystem drive = new WebdavFileSystem(signIn(owner.username, link), MountConfig.disabled(), false);
        Set<String> copied = new TreeSet<>();
        link.pointerFails = w -> w.equals(bWriter);
        String res = outcome(() -> {
            copyOut(drive, "/" + a, copied);
            link.restore();
            // everything it was told of is copied, so the source goes
            remove(drive, "/" + a);
            return "copied without an error, source deleted";
        });
        link.restore();
        UserContext after = signIn(owner.username);
        boolean there = after.getByPath(b).join().isPresent();
        System.out.println("\nRV moving /a out of the drive during a lost connection: " + res + "; copied: " + copied
                + "; /a/b is still in Peergos: " + there + ", its writer is owned: " + isOwned(after, bWriter));
        Assert.assertTrue("the shared folder is neither copied nor there any more", there || copied.contains("/a/b/one.txt"));
    }
}
