package peergos.server.tests;

import org.junit.*;
import peergos.server.webdav.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;

/** What a child that can't be loaded looks like to the clients people use: the app and the web page answer pointers from
 *  a cache when the server can't be reached. */
public class RvRealClientTest extends RvSupport {

    @BeforeClass
    public static void start() {
        init();
    }

    /** a/b is shared for writing and this device hasn't opened /a before, so b's pointer isn't in its cache */
    @Test
    public void aLostConnectionInTheApp() {
        UserContext owner = sharedFolder("ap").left;
        Path a = PathUtil.get(owner.username, "a");
        PublicKeyHash bWriter = owner.getByPath(a.resolve("b")).join().get().writer();
        Link link = new Link();
        link.error = () -> new java.net.ConnectException("Connection refused");
        UserContext app = signIn(owner.username, appNetwork(link));
        WebdavFileSystem drive = new WebdavFileSystem(app, MountConfig.disabled(), false);
        link.pointerFails = w -> w.equals(bWriter);
        String res = outcome(() -> names(app, a));
        String inDrive = outcome(() -> new TreeSet<>(List.of(drive.getChildrenNames(null, "/" + a))));
        link.restore();
        System.out.println("\nRV /a listed by the app during a lost connection: " + res + "; in the mounted drive: " + inDrive);
        Assert.assertTrue("hides a child without a word: " + res, res.startsWith("FAILED"));
        Assert.assertTrue("hides a child without a word: " + inDrive, inDrive.startsWith("FAILED"));
    }
}
