package peergos.server.tests;

import org.junit.*;
import peergos.shared.user.fs.cryptree.*;

/** The restricted caps tests with every directory a tree of small nodes once it changes. */
public class RestrictedCapsTreeTests extends RestrictedCapsTests {

    @Before
    public void trees() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        DirTree.setNewDirsAreTrees(true);
    }

    @After
    public void chunks() {
        CryptreeNode.setMaxChildLinkPerBlob(500);
        DirTree.setBase(DirTree.DEFAULT_BASE);
        DirTree.setNewDirsAreTrees(false);
    }
}
