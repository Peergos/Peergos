package peergos.server.tests;

import org.junit.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.user.fs.transaction.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/** The cleanup of partial uploads keeps a file its folder links, whose transaction stayed open. The folder has 3 chunks
 *  (8 files, 3 to a chunk), and the second can't be read when the cleanup runs. */
public class RvPartialUploadTest extends RvSupport {
    private static int max;

    @BeforeClass
    public static void start() {
        init();
        max = CryptreeNode.getMaxChildLinksPerBlob();
        CryptreeNode.setMaxChildLinkPerBlob(3);
    }

    @AfterClass
    public static void end() {
        CryptreeNode.setMaxChildLinkPerBlob(max);
    }

    private void check(String what, Function<CryptreeNode, byte[]> replacement) {
        UserContext c = signIn("pu" + Math.abs(random.nextInt() % 1_000_000));
        Path home = PathUtil.get(c.username), docs = home.resolve("docs");
        mkdir(c, home, "docs");
        for (int i = 0; i < 8; i++)
            upload(c, docs, "f" + i);
        FileWrapper folder = c.getByPath(docs).join().get();
        Path last = docs.resolve("f7");
        FileWrapper f = c.getByPath(last).join().get();
        WritableAbsoluteCapability cap = f.writableFilePointer();
        FileProperties props = f.getFileProperties();
        // f7 is finished and linked, but its transaction is still open, as after a client from before link and close were one commit
        FileUploadTransaction open = Transaction.buildFileUploadTransaction("/" + last, props.size, props, Optional.empty(),
                props.streamSecret.get(), cap.rBaseKey, SymmetricKey.random(), cap.wBaseKey.get(), f.signingPair(), cap.getLocation(), cap.bat, crypto.hasher).join();
        TransactionService txns = c.getTransactionService();
        c.network.synchronizer.applyComplexUpdate(c.signer.publicKeyHash, txns.getSigner(),
                (s, com) -> txns.open(s, com, open).thenApply(e -> e.a())).join();

        RetrievedCapability second = chunks(c, folder, 10).get(1);
        byte[] original = second.fileAccess.serialize();
        replaceNode(c, folder, second.capability, replacement.apply(second.fileAccess));
        UserContext fresh = signIn(c.username);
        String res = outcome(60, () -> {
            fresh.cleanPartialUploads().join();
            return "finished";
        });
        UserContext again = signIn(c.username);
        // the chunk readable again, as to a client that knows the version
        replaceNode(again, again.getByPath(docs).join().get(), second.capability, original);
        UserContext after = signIn(c.username);
        String f7 = outcome(() -> read(after, last));
        System.out.println("\nRV cleaning partial uploads with " + what + ": " + res + "; afterwards " + linked(after, docs) + ", f7: " + f7);
        Assert.assertEquals("the cleanup deleted a file its folder links", "contents of f7", f7);
    }

    @Test
    public void readableChunks() {
        check("every chunk readable", n -> n.serialize());
    }

    @Test
    public void aSecondChunkOfANewerVersion() {
        check("a second chunk of a newer version", n -> ofNewerVersion(n));
    }

    @Test
    public void aMalformedSecondChunk() {
        check("a malformed second chunk", n -> malformed());
    }
}
