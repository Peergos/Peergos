package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.webdav.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/** What a child that can't be loaded looks like to the clients people use: the app and the web page answer pointers from
 *  a cache when the server can't be reached, and what fails on the server comes back over HTTP. */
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

    private interface Damage {
        void to(UserContext writer, FileWrapper b);
    }

    private static String timed(Supplier<Object> f) {
        long t0 = System.currentTimeMillis();
        String res = outcome(f);
        return res + " after " + (System.currentTimeMillis() - t0) / 1000 + " s";
    }

    /** Damage b, and give back what looks at /a over HTTP and in process */
    private static Supplier<String> overHttp(String what, Damage damage) {
        Pair<UserContext, UserContext> users = sharedFolder("ht");
        UserContext owner = users.left, writer = users.right;
        Path a = PathUtil.get(owner.username, "a");
        String done = outcome(() -> {
            damage.to(writer, writer.getByPath(a.resolve("b")).join().get());
            return "done";
        });
        UserContext http = signIn(owner.username, httpNetwork());
        FileWrapper dir = http.getByPath(a).join().get();
        String inProcess = timed(() -> names(signIn(owner.username), a));
        return () -> "\nRV over HTTP, " + what + " (" + done + "): the owner lists /a: "
                + timed(() -> names(dir.getChildren(crypto.hasher, http.network).join())) + ", in process: " + inProcess;
    }

    private static void anotherBat(UserContext w, FileWrapper b) {
        CborObject.CborMap node = (CborObject.CborMap) b.getPointer().fileAccess.toCbor();
        node.put("bats", new CborObject.CborList(List.of(Bat.random(crypto.random).calculateId(crypto.hasher).join())));
        replaceNode(w, b, b.getPointer().capability, node.serialize());
    }

    private static void noTree(UserContext w, FileWrapper b) {
        SigningPrivateKeyAndPublicHash signer = b.signingPair();
        PublicKeyHash owner = b.owner();
        w.network.synchronizer.applyComplexUpdate(owner, signer, (s, c) -> IpfsTransaction.call(owner,
                tid -> w.network.dhtClient.put(owner, signer, malformed(), crypto.hasher, tid)
                        .thenCompose(h -> c.commit(owner, signer, s.get(signer).props.get().withChamp(h), s.get(signer), tid)),
                w.network.dhtClient)).join();
    }

    private static void neverUploaded(UserContext w, FileWrapper b) {
        SigningPrivateKeyAndPublicHash signer = b.signingPair();
        AbsoluteCapability at = b.getPointer().capability;
        Cid never = crypto.hasher.hash(Bat.random(crypto.random).serialize(), false).join();
        MaybeMultihash existing = w.network.tree.get(writerData(at.owner, at.writer), at.owner, at.writer, at.getMapKey()).join();
        w.network.synchronizer.applyComplexUpdate(at.owner, signer, (s, c) -> IpfsTransaction.call(at.owner,
                tid -> w.network.tree.put(s.get(signer).props.get(), at.owner, signer, at.getMapKey(), existing, never, tid)
                        .thenCompose(wd -> c.commit(at.owner, signer, wd, s.get(signer), tid)), w.network.dhtClient)).join();
    }

    /** Side by side, as the client waits for minutes before it gives up on an error of the server */
    @Test
    public void whatOnlyTheServerNotices() {
        Map<String, Damage> kinds = new LinkedHashMap<>();
        kinds.put("nothing wrong", (w, b) -> {});
        kinds.put("a node with a BAT the owner doesn't have", RvRealClientTest::anotherBat);
        kinds.put("a writing space whose tree isn't one", RvRealClientTest::noTree);
        kinds.put("a node that was never uploaded", RvRealClientTest::neverUploaded);
        Map<String, Supplier<String>> looks = new LinkedHashMap<>();
        kinds.forEach((what, damage) -> looks.put(what, overHttp(what, damage)));
        List<String> res = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (Map.Entry<String, Supplier<String>> k : looks.entrySet()) {
            Thread t = new Thread(() -> {
                String line = outcome(() -> k.getValue().get());
                synchronized (res) {
                    res.add(line);
                }
            });
            threads.add(t);
            t.start();
        }
        threads.forEach(t -> {
            try {
                t.join();
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        });
        res.forEach(System.out::println);
    }
}
