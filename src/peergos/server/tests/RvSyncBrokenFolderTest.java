package peergos.server.tests;

import org.junit.*;
import peergos.server.sync.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

/** A synced folder of 3 chunks (8 files, 3 to a chunk), whose second chunk can no longer be read. The files are all
 *  still on the server, and in the local folder. */
public class RvSyncBrokenFolderTest extends RvSupport {
    private static int max;
    // the connection the sync uses
    private static final Link connection = new Link();

    @BeforeClass
    public static void start() {
        init();
        max = CryptreeNode.getMaxChildLinksPerBlob();
        CryptreeNode.setMaxChildLinkPerBlob(3);
    }

    @After
    public void restore() {
        connection.restore();
    }

    @AfterClass
    public static void end() {
        CryptreeNode.setMaxChildLinkPerBlob(max);
    }

    private static Set<String> local(Path dir) throws Exception {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private void check(String what, java.util.function.BiConsumer<UserContext, Path> breakIt) throws Exception {
        UserContext context = signIn("sy" + Math.abs(random.nextInt() % 1_000_000));
        mkdir(context, PathUtil.get(context.username), "docs");
        Path remote = PathUtil.get(context.username, "docs");
        context.shareWriteAccessWith(remote, Collections.emptySet()).join();
        for (int i = 0; i < 8; i++)
            upload(context, remote, "f" + i);
        String link = context.createSecretLink(remote.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(context.signer.publicKeyHash);
        Path base = Files.createTempDirectory("rv-sync"), local = base.resolve("docs"), peergosDir = base.resolve("state");
        Files.createDirectories(local);
        Files.createDirectories(peergosDir);
        sync(link, local, peergosDir);
        Assert.assertEquals("the first sync brings everything", 8, local(local).size());

        breakIt.accept(signIn(context.username), remote);
        String res = outcome(60, () -> {
            for (int i = 0; i < 3; i++)
                sync(link, local, peergosDir);
            return "finished";
        });
        Set<String> left = local(local);
        System.out.println("\nRV sync with " + what + ": " + res + "; local files left: " + left);
        Assert.assertTrue("the sync deleted local files that were never deleted remotely",
                left.containsAll(Set.of("f0", "f1", "f2", "f3", "f4", "f5", "f6", "f7")));
    }

    private static void sync(String link, Path local, Path peergosDir) {
        DirectorySync.syncDirs(List.of(link), List.of(local.toString()), List.of(true), List.of(true), 32, 5, true,
                root -> new LocalFileSystem(Paths.get(root), crypto.hasher), peergosDir, new SyncRunner.StatusHolder(),
                m -> System.out.println("SYNC " + m), e -> {
                    if (e != null)
                        System.out.println("SYNC ERROR " + peergos.shared.util.Exceptions.getRootCause(e));
                },
                network(connection), crypto);
    }

    private static void second(UserContext c, Path dir, java.util.function.Function<CryptreeNode, byte[]> replacement) {
        FileWrapper folder = c.getByPath(dir).join().get();
        RetrievedCapability chunk = chunks(c, folder, 10).get(1);
        replaceNode(c, folder, chunk.capability, replacement.apply(chunk.fileAccess));
    }

    @Test
    public void aSecondChunkOfANewerVersion() throws Exception {
        check("a second chunk of a newer version", (c, dir) -> second(c, dir, n -> ofNewerVersion(n)));
    }

    @Test
    public void aMalformedSecondChunk() throws Exception {
        check("a malformed second chunk", (c, dir) -> second(c, dir, n -> malformed()));
    }

    @Test
    public void aFirstChunkThatLoops() throws Exception {
        check("a first chunk that links to itself", (c, dir) -> {
            FileWrapper folder = c.getByPath(dir).join().get();
            RetrievedCapability first = folder.getPointer();
            rewrite(c, folder, first, true, links(c, folder, first), pointerTo(first));
        });
    }

    @Test
    public void aSecondChunkWhoseBlockIsMissingForAMoment() throws Exception {
        check("a new file, and a second chunk whose block the server doesn't have just now", (c, dir) -> {
            upload(c, dir, "f8");
            peergos.shared.io.ipfs.Multihash node = chunks(c, c.getByPath(dir).join().get(), 10).get(1).fileAccess.committedHash().get();
            connection.blockMissing = h -> h.equals(node);
        });
    }

    @Test
    public void aSecondChunkThatIsGone() throws Exception {
        check("a second chunk that is gone", (c, dir) -> {
            FileWrapper folder = c.getByPath(dir).join().get();
            deleteChunk(c, folder, chunks(c, folder, 10).get(1));
        });
    }
}
