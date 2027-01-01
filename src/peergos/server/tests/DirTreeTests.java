package peergos.server.tests;

import org.junit.*;
import peergos.shared.gtree.*;
import peergos.shared.cbor.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

public class DirTreeTests {
    private static final Crypto crypto = Main.initCrypto();
    private static NetworkAccess network;
    private static int port;

    @BeforeClass
    public static void init() throws Exception {
        Args args = UserTests.buildArgs().with("useIPFS", "false");
        Main.PKI_INIT.main(args);
        port = args.getInt("port");
        network = Builder.buildLocalJavaNetworkAccess(port).get();
    }

    @After
    public void reset() {
        CryptreeNode.setMaxChildLinkPerBlob(500);
        DirTree.setBase(DirTree.DEFAULT_BASE);
        DirTree.setNewDirsAreTrees(false);
    }

    private static UserContext newUser() {
        return PeergosNetworkUtils.ensureSignedUp("t" + (System.nanoTime() % 1_000_000_000L), "password", network, crypto);
    }

    private static void upload(UserContext user, String dir, Collection<String> names) {
        List<FileWrapper.FileUploadProperties> files = names.stream()
                .map(n -> new FileWrapper.FileUploadProperties(n, () -> AsyncReader.build(new byte[0]), 0, 0,
                        Optional.empty(), Optional.empty(), false, false, x -> {}))
                .collect(Collectors.toList());
        user.getUserRoot().join().uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(List.of(dir.split("/")), files)),
                user.mirrorBatId(), user.network, crypto, user.getTransactionService(),
                f -> Futures.of(true), f -> Futures.of(true), () -> true).join();
    }

    private static FileWrapper dir(UserContext user, String dir) {
        return user.getByPath(PathUtil.get(user.username, dir)).join().get();
    }

    private static void check(UserContext user, String dirName, Set<String> expected, Random r) {
        FileWrapper dir = dir(user, dirName);
        Assert.assertTrue(dir.getPointer().fileAccess.isDirTree(dir.getPointer().capability, user.network).join());
        int size = DirTree.load(dir.getPointer().fileAccess, dir.getPointer().capability, dir.version, network)
                .thenCompose(DirTree::verify).join();
        Assert.assertEquals(expected.size(), size);
        Set<String> listed = dir.getChildren(crypto.hasher, network).join().stream()
                .map(FileWrapper::getName)
                .collect(Collectors.toSet());
        Assert.assertEquals(expected, listed);
        List<String> names = new ArrayList<>(expected);
        for (int i = 0; i < Math.min(20, names.size()); i++) {
            String name = names.get(r.nextInt(names.size()));
            Optional<FileWrapper> child = dir.getChild(name, crypto.hasher, network).join();
            Assert.assertTrue(name, child.isPresent());
            Assert.assertEquals(name, child.get().getName());
        }
        Assert.assertTrue(dir.getChild("absent", crypto.hasher, network).join().isEmpty());
        Set<String> some = names.stream().limit(7).collect(Collectors.toSet());
        Set<String> asked = new HashSet<>(some);
        asked.add("absent");
        Assert.assertEquals(some, dir.getChildren(asked, crypto.hasher, network, false).join().stream()
                .map(FileWrapper::getName)
                .collect(Collectors.toSet()));
    }

    @Test
    public void manyChildrenInSmallNodes() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("t", network, false, user.mirrorBatId(), crypto).join();
        Random r = new Random(7);
        List<String> names = IntStream.range(0, 300).mapToObj(i -> "f" + i).collect(Collectors.toList());
        Collections.shuffle(names, r);
        Set<String> expected = new TreeSet<>();
        for (int start = 0; start < names.size(); start += 60) {
            List<String> batch = names.subList(start, start + 60);
            upload(user, "t", batch);
            expected.addAll(batch);
            check(user, "t", expected, r);
        }

        Path dirPath = PathUtil.get(user.username, "t");
        for (int i = 0; i < 15; i++) {
            String from = names.get(i);
            String to = "renamed" + i;
            FileWrapper f = user.getByPath(dirPath.resolve(from)).join().get();
            f.rename(to, dir(user, "t"), dirPath.resolve(from), user).join();
            expected.remove(from);
            expected.add(to);
        }
        check(user, "t", expected, r);

        List<String> toDelete = new ArrayList<>(expected);
        Collections.shuffle(toDelete, r);
        for (String name : toDelete.subList(0, 250)) {
            FileWrapper f = user.getByPath(dirPath.resolve(name)).join().get();
            f.remove(dir(user, "t"), dirPath.resolve(name), user).join();
            expected.remove(name);
        }
        check(user, "t", expected, r);

        for (String name : new ArrayList<>(expected)) {
            FileWrapper f = user.getByPath(dirPath.resolve(name)).join().get();
            f.remove(dir(user, "t"), dirPath.resolve(name), user).join();
            expected.remove(name);
        }
        check(user, "t", expected, r);

        // freed nodes are reused
        List<String> again = IntStream.range(0, 100).mapToObj(i -> "g" + i).collect(Collectors.toList());
        upload(user, "t", again);
        expected.addAll(again);
        check(user, "t", expected, r);

        // a single upload, then a subfolder, through the ordinary paths
        dir(user, "t").uploadOrReplaceFile("single", AsyncReader.build(new byte[10]), 0, 10, network, crypto, x -> {}).join();
        expected.add("single");
        dir(user, "t").mkdir("sub", network, false, user.mirrorBatId(), crypto).join();
        expected.add("sub");
        check(user, "t", expected, r);

        // deleting the whole directory removes every node
        dir(user, "t").remove(user.getUserRoot().join(), dirPath, user).join();
        Assert.assertTrue(user.getByPath(dirPath).join().isEmpty());
    }

    @Test
    public void rotatingKeysKeepsTheTree() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("r", network, false, user.mirrorBatId(), crypto).join();
        Random r = new Random(5);
        Set<String> expected = new TreeSet<>(), nested = new TreeSet<>();
        List<String> names = IntStream.range(0, 50).mapToObj(i -> "k" + i).collect(Collectors.toList());
        upload(user, "r", names);
        expected.addAll(names);
        Path path = PathUtil.get(user.username, "r");
        // leave freed nodes on the free list
        for (String name : names.subList(0, 20)) {
            user.getByPath(path.resolve(name)).join().get().remove(dir(user, "r"), path.resolve(name), user).join();
            expected.remove(name);
        }
        dir(user, "r").mkdir("sub", network, false, user.mirrorBatId(), crypto).join();
        expected.add("sub");
        List<String> subNames = IntStream.range(0, 20).mapToObj(i -> "s" + i).collect(Collectors.toList());
        upload(user, "r/sub", subNames);
        nested.addAll(subNames);

        AbsoluteCapability before = dir(user, "r").getPointer().capability;
        user.unShareReadAccessWith(path, Collections.emptySet()).join();
        Assert.assertNotEquals(before.getLocation(), dir(user, "r").getPointer().capability.getLocation());
        check(user, "r", expected, r);
        check(user, "r/sub", nested, r);

        List<String> more = IntStream.range(0, 30).mapToObj(i -> "n" + i).collect(Collectors.toList());
        upload(user, "r", more);
        expected.addAll(more);
        check(user, "r", expected, r);
    }

    private static List<AbsoluteCapability> laterChunks(FileWrapper dir) {
        List<AbsoluteCapability> res = new ArrayList<>();
        CryptreeNode chunk = dir.getPointer().fileAccess;
        AbsoluteCapability cap = dir.getPointer().capability;
        while (true) {
            Optional<RetrievedCapability> next = chunk.getNextChunk(dir.version, cap, network, Optional.empty(), crypto.hasher).join();
            if (next.isEmpty())
                return res;
            cap = next.get().capability;
            chunk = next.get().fileAccess;
            res.add(cap);
        }
    }

    private static void assertGone(UserContext user, String dirName, List<AbsoluteCapability> chunks) {
        FileWrapper dir = dir(user, dirName);
        for (AbsoluteCapability chunk : chunks)
            Assert.assertTrue(network.getMetadata(dir.version.get(chunk.writer), chunk).join().isEmpty());
    }

    @Test
    public void chunkedDirsBecomeTreesWhenModified() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("u", network, false, user.mirrorBatId(), crypto).join();
        user.getUserRoot().join().mkdir("v", network, false, user.mirrorBatId(), crypto).join();
        Random r = new Random(11);
        List<String> names = IntStream.range(0, 30).mapToObj(i -> "c" + i).collect(Collectors.toList());
        upload(user, "u", names);
        upload(user, "v", names);
        Assert.assertFalse(dir(user, "u").getPointer().fileAccess.isDirTree(dir(user, "u").getPointer().capability, user.network).join());
        List<AbsoluteCapability> oldU = laterChunks(dir(user, "u"));
        List<AbsoluteCapability> oldV = laterChunks(dir(user, "v"));
        Assert.assertTrue(oldU.size() > 3);

        DirTree.setNewDirsAreTrees(true);
        upload(user, "u", List.of("added"));
        Set<String> u = new TreeSet<>(names);
        u.add("added");
        check(user, "u", u, r);
        assertGone(user, "u", oldU);

        Path v = PathUtil.get(user.username, "v");
        user.getByPath(v.resolve("c3")).join().get().remove(dir(user, "v"), v.resolve("c3"), user).join();
        Set<String> vNames = new TreeSet<>(names);
        vNames.remove("c3");
        check(user, "v", vNames, r);
        assertGone(user, "v", oldV);
    }

    private static UserContext signIn(String username) {
        return PeergosNetworkUtils.ensureSignedUp(username, "password", Builder.buildLocalJavaNetworkAccess(port).join(), crypto);
    }

    private static Set<String> names(UserContext user, String dir) {
        return dir(user, dir).getChildren(crypto.hasher, user.network).join().stream()
                .map(FileWrapper::getName)
                .collect(Collectors.toSet());
    }

    /** A device without trees appends a chunk to a directory whose last chunk is full, while another converts it from
     *  the state before. The conversion must conflict, not drop the new chunk. */
    @Test
    public void conversionConflictsWithAConcurrentAppend() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        UserContext a = newUser();
        a.getUserRoot().join().mkdir("d", network, false, a.mirrorBatId(), crypto).join();
        List<String> names = IntStream.range(0, 8).mapToObj(i -> "f" + i).collect(Collectors.toList());
        upload(a, "d", names);
        UserContext b = signIn(a.username);
        FileWrapper staleDir = dir(a, "d");

        upload(b, "d", List.of("fromB"));
        DirTree.setNewDirsAreTrees(true);
        try {
            staleDir.uploadOrReplaceFile("fromA", AsyncReader.build(new byte[10]), 0, 10, a.network, crypto, x -> {}).join();
            Assert.fail("The conversion should conflict with the append");
        } catch (Exception expected) {}

        Set<String> expected = new TreeSet<>(names);
        expected.add("fromB");
        Assert.assertEquals(expected, names(signIn(a.username), "d"));

        UserContext retry = signIn(a.username);
        dir(retry, "d").uploadOrReplaceFile("fromA", AsyncReader.build(new byte[10]), 0, 10, retry.network, crypto, x -> {}).join();
        expected.add("fromA");
        check(signIn(a.username), "d", expected, new Random(1));
    }

    @Test
    public void moveIntoAndOutOfTree() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("a", network, false, user.mirrorBatId(), crypto).join();
        user.getUserRoot().join().mkdir("b", network, false, user.mirrorBatId(), crypto).join();
        Random r = new Random(3);
        Set<String> a = new TreeSet<>(), b = new TreeSet<>();
        List<String> names = IntStream.range(0, 40).mapToObj(i -> "m" + i).collect(Collectors.toList());
        upload(user, "a", names);
        a.addAll(names);
        Path aPath = PathUtil.get(user.username, "a");
        for (String name : names.subList(0, 20)) {
            FileWrapper f = user.getByPath(aPath.resolve(name)).join().get();
            f.moveTo(dir(user, "b"), dir(user, "a"), aPath.resolve(name), user, () -> Futures.of(true)).join();
            a.remove(name);
            b.add(name);
        }
        check(user, "a", a, r);
        check(user, "b", b, r);
    }

    private static void uploadVia(FileWrapper staleDir, UserContext user, String name) {
        staleDir.uploadOrReplaceFile(name, AsyncReader.build(new byte[10]), 0, 10, user.network, crypto, x -> {}).join();
    }

    private static void delete(UserContext user, String dir, String name) {
        Path path = PathUtil.get(user.username, dir, name);
        user.getByPath(path).join().get().remove(dir(user, dir), path, user).join();
    }

    /** Device a adds to a directory while holding a version from before device b changed it. */
    private static Pair<UserContext, FileWrapper> staleDevice(List<String> initial, int perBlob) {
        CryptreeNode.setMaxChildLinkPerBlob(perBlob);
        DirTree.setNewDirsAreTrees(true);
        UserContext a = newUser();
        a.getUserRoot().join().mkdir("d", network, false, a.mirrorBatId(), crypto).join();
        upload(a, "d", initial);
        return new Pair<>(a, dir(a, "d"));
    }

    @Test
    public void concurrentAddsToOneLeafMerge() {
        List<String> initial = List.of("f0", "f1", "f2");
        Pair<UserContext, FileWrapper> a = staleDevice(initial, 500);
        UserContext b = signIn(a.left.username);
        upload(b, "d", List.of("fromB"));
        uploadVia(a.right, a.left, "fromA");

        Set<String> expected = new TreeSet<>(initial);
        expected.addAll(List.of("fromA", "fromB"));
        check(signIn(a.left.username), "d", expected, new Random(1));
    }

    @Test
    public void concurrentSplitsMerge() {
        List<String> initial = IntStream.range(0, 12).mapToObj(i -> "f" + (i * 10)).collect(Collectors.toList());
        Pair<UserContext, FileWrapper> a = staleDevice(initial, 4);
        UserContext b = signIn(a.left.username);
        List<String> fromB = IntStream.range(0, 12).mapToObj(i -> "f" + (i * 10 + 3)).collect(Collectors.toList());
        upload(b, "d", fromB);
        List<String> fromA = IntStream.range(0, 6).mapToObj(i -> "f" + (i * 20 + 7)).collect(Collectors.toList());
        for (String name : fromA)
            uploadVia(a.right, a.left, name);

        Set<String> expected = new TreeSet<>(initial);
        expected.addAll(fromB);
        expected.addAll(fromA);
        check(signIn(a.left.username), "d", expected, new Random(2));
    }

    @Test
    public void concurrentAddAndDeleteMerge() {
        List<String> initial = IntStream.range(0, 10).mapToObj(i -> "f" + i).collect(Collectors.toList());
        Pair<UserContext, FileWrapper> a = staleDevice(initial, 4);
        UserContext b = signIn(a.left.username);
        for (String name : List.of("f1", "f2", "f3", "f4"))
            delete(b, "d", name);
        uploadVia(a.right, a.left, "f25");

        Set<String> expected = new TreeSet<>(initial);
        expected.removeAll(List.of("f1", "f2", "f3", "f4"));
        expected.add("f25");
        check(signIn(a.left.username), "d", expected, new Random(3));
    }

    @Test
    public void concurrentAddsOfOneNameConflict() {
        List<String> initial = List.of("f0", "f1", "f2");
        Pair<UserContext, FileWrapper> a = staleDevice(initial, 500);
        UserContext b = signIn(a.left.username);
        upload(b, "d", List.of("same"));
        try {
            uploadVia(a.right, a.left, "same");
            Assert.fail("Adding a name both devices added should conflict");
        } catch (Exception expected) {}

        Set<String> expected = new TreeSet<>(initial);
        expected.add("same");
        UserContext reader = signIn(a.left.username);
        check(reader, "d", expected, new Random(4));
        Assert.assertEquals(0, dir(reader, "d").getChild("same", crypto.hasher, network).join().get().getSize());
    }

    /** What the first commit of a rename left in older accounts: the child's own name differs from its link's. */
    @Test
    public void childWhoseLinkNameDiffersFromItsOwn() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("m", network, false, user.mirrorBatId(), crypto).join();
        List<String> names = IntStream.range(0, 12).mapToObj(i -> "k" + i).collect(Collectors.toList());
        upload(user, "m", names);
        Path path = PathUtil.get(user.username, "m");
        FileWrapper child = user.getByPath(path.resolve("k3")).join().get();
        user.network.synchronizer.applyComplexUpdate(child.owner(), child.signingPair(),
                (s, c) -> child.getPointer().fileAccess.updateProperties(s, c, child.writableFilePointer(),
                        Optional.of(child.signingPair()), child.getFileProperties().withName("zz"), user.network)).join();

        user.unShareReadAccessWith(path, Collections.emptySet()).join();
        UserContext reader = signIn(user.username);
        FileWrapper dir = dir(reader, "m");
        Assert.assertEquals(names.size(), (int) DirTree.load(dir.getPointer().fileAccess, dir.getPointer().capability, dir.version, network)
                .thenCompose(DirTree::verify).join());
        Assert.assertEquals("zz", dir.getChild("k3", crypto.hasher, network).join().get().getName());

        // revoking access to the child itself updates its link, found by location
        AbsoluteCapability before = reader.getByPath(path.resolve("k3")).join().get().getPointer().capability;
        reader.unShareReadAccessWith(path.resolve("k3"), Collections.emptySet()).join();
        UserContext again = signIn(user.username);
        FileWrapper moved = again.getByPath(path.resolve("k3")).join().get();
        Assert.assertNotEquals(before.getLocation(), moved.getPointer().capability.getLocation());
        Assert.assertEquals(names.size(), names(again, "m").size());
    }

    /** Half a surrogate pair is written as '?', which sorts elsewhere, so such a name is refused. */
    @Test
    public void nameWithHalfASurrogatePairIsRefused() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("h", network, false, user.mirrorBatId(), crypto).join();
        List<String> names = IntStream.range(0, 6).mapToObj(i -> "m" + i).collect(Collectors.toList());
        upload(user, "h", names);
        String half = String.valueOf((char) 0xD83D);
        try {
            upload(user, "h", List.of(half + "s"));
            Assert.fail("A name with half a surrogate pair should be refused");
        } catch (Exception expected) {}
        Path path = PathUtil.get(user.username, "h");
        FileWrapper child = user.getByPath(path.resolve("m2")).join().get();
        try {
            child.rename("r" + half, dir(user, "h"), path.resolve("m2"), user).join();
            Assert.fail("A rename to a name with half a surrogate pair should be refused");
        } catch (Exception expected) {}
        upload(user, "h", List.of("a" + new String(Character.toChars(0x1F600))));
        Set<String> expected = new TreeSet<>(names);
        expected.add("a" + new String(Character.toChars(0x1F600)));
        check(signIn(user.username), "h", expected, new Random(6));
    }

    /** The chunk a conversion writes at the old chain's end goes when the directory is deleted or rotated. */
    @Test
    public void conversionLeavesNoChunkBehind() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        UserContext user = newUser();
        List<String> names = IntStream.range(0, 30).mapToObj(i -> "c" + i).collect(Collectors.toList());
        for (String d : List.of("x", "y")) {
            user.getUserRoot().join().mkdir(d, network, false, user.mirrorBatId(), crypto).join();
            upload(user, d, names);
        }
        DirTree.setNewDirsAreTrees(true);
        Map<String, AbsoluteCapability> blockers = new HashMap<>();
        for (String d : List.of("x", "y")) {
            upload(user, d, List.of("added"));
            FileWrapper dir = dir(user, d);
            Pair<byte[], Optional<Bat>> b = DirTree.blocker(dir.getPointer().fileAccess, dir.getPointer().capability, network).join().get();
            AbsoluteCapability cap = dir.getPointer().capability.withMapKey(b.left, b.right);
            Assert.assertTrue(present(user, cap));
            blockers.put(d, cap);
        }

        Path x = PathUtil.get(user.username, "x");
        dir(user, "x").remove(user.getUserRoot().join(), x, user).join();
        Assert.assertFalse(present(user, blockers.get("x")));

        user.unShareReadAccessWith(PathUtil.get(user.username, "y"), Collections.emptySet()).join();
        Assert.assertFalse(present(user, blockers.get("y")));
        FileWrapper y = dir(user, "y");
        Assert.assertTrue(DirTree.blocker(y.getPointer().fileAccess, y.getPointer().capability, network).join().isEmpty());
        Set<String> expected = new TreeSet<>(names);
        expected.add("added");
        check(user, "y", expected, new Random(8));
    }

    private static boolean present(UserContext user, AbsoluteCapability cap) {
        Snapshot version = user.getUserRoot().join().version;
        return network.getMetadata(version.get(cap.writer), cap).join().isPresent();
    }

    /** As for chunks, the count stops at what one chunk holds. */
    @Test
    public void childCount() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("n", network, false, user.mirrorBatId(), crypto).join();
        Assert.assertEquals(0, (int) dir(user, "n").getDirectChildrenCount(network).join());
        upload(user, "n", List.of("a", "b", "c"));
        Assert.assertEquals(3, (int) dir(user, "n").getDirectChildrenCount(network).join());
        upload(user, "n", IntStream.range(0, 20).mapToObj(i -> "m" + i).collect(Collectors.toList()));
        Assert.assertEquals(4, (int) dir(user, "n").getDirectChildrenCount(network).join());
    }

    /** A link to a child that no longer exists doesn't stop a rename onto its name, as in chunks. */
    @Test
    public void renameOntoADanglingLink() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("g", network, false, user.mirrorBatId(), crypto).join();
        List<String> names = IntStream.range(0, 10).mapToObj(i -> "k" + i).collect(Collectors.toList());
        upload(user, "g", names);
        Path path = PathUtil.get(user.username, "g");
        FileWrapper gone = user.getByPath(path.resolve("k7")).join().get();
        FileWrapper parent = dir(user, "g");
        user.network.synchronizer.applyComplexUpdate(gone.owner(), parent.signingPair(),
                (v, c) -> IpfsTransaction.call(gone.owner(),
                        tid -> FileWrapper.deleteAllChunks(gone.writableFilePointer(), parent.signingPair(), tid,
                                crypto.hasher, user.network, v, c), user.network.dhtClient)).join();

        try {
            user.getByPath(path.resolve("k1")).join().get().rename("k2", dir(user, "g"), path.resolve("k1"), user).join();
            Assert.fail("A rename onto a name in use should fail");
        } catch (Exception expected) {}
        user.getByPath(path.resolve("k1")).join().get().rename("k7", dir(user, "g"), path.resolve("k1"), user).join();
        Set<String> expected = new TreeSet<>(names);
        expected.remove("k1");
        check(signIn(user.username), "g", expected, new Random(9));
    }

    private static DirTree tree(UserContext user, String dirName) {
        FileWrapper dir = dir(user, dirName);
        return DirTree.load(dir.getPointer().fileAccess, dir.getPointer().capability, dir.version, network).join();
    }

    /** Deletes shrink a tree by themselves, as its shape depends only on its names, and freed ids are reused. */
    @Test
    public void deletesGiveNodesBack() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("s", network, false, user.mirrorBatId(), crypto).join();
        List<String> names = IntStream.range(0, 200).mapToObj(i -> String.format("f%03d", i)).collect(Collectors.toList());
        upload(user, "s", names);
        DirTree full = tree(user, "s");
        Random r = new Random(10);
        Set<String> expected = new TreeSet<>(names);
        Path path = PathUtil.get(user.username, "s");
        for (int i = 0; i < 200; i += 2) {
            String name = names.get(i);
            user.getByPath(path.resolve(name)).join().get().remove(dir(user, "s"), path.resolve(name), user).join();
            expected.remove(name);
        }
        DirTree half = tree(user, "s");
        Assert.assertTrue(full.nodesInUse() + " nodes before, " + half.nodesInUse() + " after",
                half.nodesInUse() < full.nodesInUse() * 9 / 10);
        check(signIn(user.username), "s", expected, r);

        for (String name : new ArrayList<>(expected)) {
            user.getByPath(path.resolve(name)).join().get().remove(dir(user, "s"), path.resolve(name), user).join();
            expected.remove(name);
        }
        Assert.assertEquals(1, tree(user, "s").nodesInUse());
        check(signIn(user.username), "s", expected, r);
        upload(user, "s", names);
        DirTree again = tree(user, "s");
        Assert.assertEquals(full.nodesInUse(), again.nodesInUse());
        Assert.assertEquals(full.allocated(), again.allocated());
        check(signIn(user.username), "s", new TreeSet<>(names), r);
    }

    /** Deletes elsewhere that join and free nodes still merge with an add. */
    @Test
    public void manyDeletesMerge() {
        List<String> initial = IntStream.range(0, 40).mapToObj(i -> String.format("f%02d", i)).collect(Collectors.toList());
        Pair<UserContext, FileWrapper> a = staleDevice(initial, 4);
        int before = tree(a.left, "d").nodesInUse();
        UserContext b = signIn(a.left.username);
        Set<String> expected = new TreeSet<>(initial);
        DirTree t = tree(b, "d");
        // deleting a name above level 0 joins the nodes either side of it
        List<String> toDelete = IntStream.range(0, 40)
                .filter(i -> i % 2 == 0 || t.level(initial.get(i)) > 0)
                .mapToObj(initial::get)
                .collect(Collectors.toList());
        Assert.assertTrue(toDelete.stream().anyMatch(n -> t.level(n) > 0));
        for (String name : toDelete) {
            delete(b, "d", name);
            expected.remove(name);
        }
        Assert.assertTrue(tree(b, "d").nodesInUse() < before);
        uploadVia(a.right, a.left, "g");
        expected.add("g");
        check(signIn(a.left.username), "d", expected, new Random(12));
    }

    /** A node bigger than a commit call carries, in several fragments. */
    @Test
    public void nodeBiggerThanACommit() {
        // so few names are above level 0 that the tree is one node
        CryptreeNode.setMaxChildLinkPerBlob(1 << 30);
        DirTree.setBase(1 << 30);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("big", network, false, user.mirrorBatId(), crypto).join();
        String longName = "\u4E2D".repeat(250);
        List<String> names = IntStream.range(0, 3000).mapToObj(i -> String.format("%s%04d", longName, i)).collect(Collectors.toList());
        upload(user, "big", names);
        DirTree t = tree(user, "big");
        Assert.assertEquals(1, t.nodesInUse());
        FileWrapper dir = dir(user, "big");
        int fragments = ((CborObject.CborList) ((CborObject.CborMap) ((CborObject.CborMap) dir.getPointer().fileAccess.toCbor())
                .get("d")).get("f")).value.size();
        Assert.assertTrue(fragments + " fragments", fragments > 2);
        uploadVia(dir, user, "g");
        Set<String> expected = new TreeSet<>(names);
        expected.add("g");
        check(signIn(user.username), "big", expected, new Random(13));
    }

    /** The one of two changed names that a merge replays first */
    private static String firstInMerge(String a, String b) {
        Map<String, Integer> changes = new HashMap<>();
        changes.put(a, 1);
        changes.put(b, 1);
        return changes.keySet().iterator().next();
    }

    /** A merged rename whose new name splits a node, replayed before the old name's remove frees it, keeps the chain whole. */
    @Test
    public void mergedRenameThatSplitsAndFrees() {
        String old = "photo9 (draft).jpg";
        List<String> initial = new ArrayList<>(IntStream.range(0, 9).mapToObj(i -> "photo" + i + ".jpg").collect(Collectors.toList()));
        initial.add(old);
        Pair<UserContext, FileWrapper> a = staleDevice(initial, 500);
        DirTree t = tree(a.left, "d");
        String renamed = null;
        for (int i = 0; renamed == null; i++) {
            String name = "photo9 (" + i + ").jpg";
            if (t.level(name) >= 1 && firstInMerge(name, old).equals(name) && firstInMerge(old, name).equals(name))
                renamed = name;
        }
        FileWrapper staleChild = a.right.getChild(old, crypto.hasher, network).join().get();
        upload(signIn(a.left.username), "d", List.of("photo5 copy.jpg"));
        staleChild.rename(renamed, a.right, PathUtil.get(a.left.username, "d", old), a.left).join();

        Set<String> expected = new TreeSet<>(initial);
        expected.remove(old);
        expected.addAll(List.of(renamed, "photo5 copy.jpg"));
        UserContext fresh = signIn(a.left.username);
        check(fresh, "d", expected, new Random(14));
        fresh.unShareReadAccessWith(PathUtil.get(a.left.username, "d"), Collections.emptySet()).join();
        check(signIn(a.left.username), "d", expected, new Random(15));
    }

    /** A rotation points a link to a child that no longer exists at the new parent too, so the node can still be read. */
    @Test
    public void rotationWithADanglingLink() {
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("p", network, false, user.mirrorBatId(), crypto).join();
        List<String> names = List.of("gone", "one", "two", "three");
        upload(user, "p", names);
        Path path = PathUtil.get(user.username, "p");
        FileWrapper gone = user.getByPath(path.resolve("gone")).join().get();
        FileWrapper parent = dir(user, "p");
        user.network.synchronizer.applyComplexUpdate(gone.owner(), parent.signingPair(),
                (v, c) -> IpfsTransaction.call(gone.owner(),
                        tid -> FileWrapper.deleteAllChunks(gone.writableFilePointer(), parent.signingPair(), tid,
                                crypto.hasher, user.network, v, c), user.network.dhtClient)).join();

        user.unShareReadAccessWith(path, Collections.emptySet()).join();
        Set<String> expected = new TreeSet<>(List.of("one", "two", "three"));
        Assert.assertEquals(expected, names(signIn(user.username), "p"));
        UserContext again = signIn(user.username);
        again.unShareReadAccessWith(path, Collections.emptySet()).join();
        Assert.assertEquals(expected, names(signIn(user.username), "p"));
        UserContext last = signIn(user.username);
        last.getByPath(path).join().get().remove(last.getUserRoot().join(), path, last).join();
        Assert.assertTrue(signIn(user.username).getByPath(path).join().isEmpty());
    }

    /** Converting a folder writes more new nodes than one champ lookup may ask for. */
    @Test
    public void conversionOfManyNodesDoesNotStall() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("m", network, false, user.mirrorBatId(), crypto).join();
        List<String> names = IntStream.range(0, 300).mapToObj(i -> String.format("m%03d", i)).collect(Collectors.toList());
        upload(user, "m", names);
        DirTree.setNewDirsAreTrees(true);
        long start = System.currentTimeMillis();
        uploadVia(dir(user, "m"), user, "converts");
        long took = System.currentTimeMillis() - start;
        Assert.assertTrue(tree(user, "m").nodesInUse() > 2 * ContentAddressedStorage.MAX_CHAMP_GETS);
        Assert.assertTrue("conversion took " + took + " ms", took < 30_000);
        Set<String> expected = new TreeSet<>(names);
        expected.add("converts");
        check(signIn(user.username), "m", expected, new Random(16));
    }

    /** The server can't tell a file from a directory, or a tree's root from a chunked directory, by stored size. */
    @Test
    public void nodesLookAlikeAtRest() {
        UserContext user = newUser();
        user.getUserRoot().join().uploadOrReplaceFile("small.txt", AsyncReader.build(new byte[10]), 0, 10,
                network, crypto, x -> {}).join();
        DirTree.setNewDirsAreTrees(false);
        user.getUserRoot().join().mkdir("chunked", network, false, user.mirrorBatId(), crypto).join();
        DirTree.setNewDirsAreTrees(true);
        user.getUserRoot().join().mkdir("tree", network, false, user.mirrorBatId(), crypto).join();
        for (int i = 0; i < 3; i++)
            dir(user, "tree").uploadOrReplaceFile("f" + i, AsyncReader.build(new byte[1]), 0, 1, network, crypto, x -> {}).join();
        Assert.assertTrue(dir(user, "tree").getPointer().fileAccess.isDirTree(dir(user, "tree").getPointer().capability, network).join());
        int file = dir(user, "small.txt").getPointer().fileAccess.serialize().length;
        Assert.assertEquals(file, dir(user, "chunked").getPointer().fileAccess.serialize().length);
        Assert.assertEquals(file, dir(user, "tree").getPointer().fileAccess.serialize().length);
    }

    /** A field this version doesn't know survives a read and a rewrite of the node. */
    @Test
    public void unknownNodeFieldsAreKept() {
        DirTree.NodeData plain = DirTree.NodeData.emptyRoot(256, new byte[32], new byte[32], Optional.empty());
        CborObject.CborMap plainCbor = (CborObject.CborMap) plain.toCbor();
        SortedMap<String, Cborable> state = new TreeMap<>();
        for (String key : plainCbor.keySet())
            state.put(key, plainCbor.get(key));
        state.put("zz", new CborObject.CborString("from a later version"));
        DirTree.NodeData read = DirTree.NodeData.fromCbor(CborObject.CborMap.build(state));
        Assert.assertEquals(Set.of("zz"), read.unknown.keySet());
        DirTree.NodeData rewritten = DirTree.NodeData.fromNode(read.toNode(DirTree.ROOT), read.allocated, read.free, read.base,
                read.levelKey, read.secret, read.blocker, read.unknown);
        Assert.assertEquals(new CborObject.CborString("from a later version"),
                ((CborObject.CborMap) rewritten.toCbor()).get("zz"));
        Assert.assertEquals(read.toCbor(), DirTree.NodeData.fromCbor(rewritten.toCbor()).toCbor());
    }

    /** A server that has lost the block of a tree node mustn't make a change drop the children below it. */
    @Test
    public void lostNodeBlockLosesNoChildren() throws Exception {
        DirTree.setBase(4);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        Set<String> names = IntStream.range(0, 60).mapToObj(i -> String.format("f%03d", i)).collect(Collectors.toSet());
        upload(user, "d", names);
        FileWrapper dir = dir(user, "d");
        WritableAbsoluteCapability cap = dir.writableFilePointer();
        DirTree.NodeData root = dir.getPointer().fileAccess.getLinkedData(cap.owner, dir.getPointer().fileAccess.restrictedKey(cap.rBaseKey), CryptreeNode.ChildrenLinks::fromCbor,
                crypto.hasher, user.network, x -> {}).join().tree.get();
        java.lang.reflect.Method locationOf = DirTree.class.getDeclaredMethod("locationOf", byte[].class, int.class, boolean.class, Hasher.class);
        locationOf.setAccessible(true);
        Snapshot version = dir.version;
        CommittedWriterData wd = version.get(cap.writer);
        Set<Cid> nodeBlocks = new HashSet<>();
        for (int id = 1; id < root.allocated.get(); id++) {
            Pair<byte[], Optional<Bat>> loc = ((CompletableFuture<Pair<byte[], Optional<Bat>>>) locationOf.invoke(null,
                    root.secret.get(), id, cap.bat.isPresent(), crypto.hasher)).join();
            MaybeMultihash h = user.network.tree.get(wd.props.get(), cap.owner, cap.writer, loc.left).join();
            if (h.isPresent())
                nodeBlocks.add((Cid) h.get());
        }
        Assert.assertTrue(nodeBlocks.size() > 3);

        for (Cid lost : nodeBlocks) {
            DirTree.clearNodeCache();
            UserContext hidden = PeergosNetworkUtils.ensureSignedUp(user.username, "password",
                    network.withStorage(s -> new Hiding(s, lost)), crypto);
            // a free node isn't reached, so the listing is whole then
            try {
                Set<String> listed = dir(hidden, "d").getChildren(crypto.hasher, hidden.network).join().stream()
                        .map(FileWrapper::getName)
                        .collect(Collectors.toSet());
                Assert.assertTrue(listed.containsAll(names));
            } catch (CompletionException refused) {}
            for (String name : List.of("f000", "f015", "f030", "f045", "f059x")) {
                try {
                    dir(hidden, "d").uploadOrReplaceFile(name, AsyncReader.build(new byte[1]), 0, 1, hidden.network, crypto, x -> {}).join();
                } catch (Exception refused) {}
            }
        }
        DirTree.clearNodeCache();
        UserContext fresh = PeergosNetworkUtils.ensureSignedUp(user.username, "password", network, crypto);
        Set<String> listed = dir(fresh, "d").getChildren(crypto.hasher, fresh.network).join().stream()
                .map(FileWrapper::getName)
                .collect(Collectors.toSet());
        Assert.assertTrue(listed.containsAll(names));
    }

    /** Answers that it doesn't have one block. */
    private static class Hiding extends DelegatingStorage {
        private final ContentAddressedStorage target;
        private final Cid lost;

        Hiding(ContentAddressedStorage target, Cid lost) {
            super(target);
            this.target = target;
            this.lost = lost;
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }

        @Override
        public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner, Cid root, List<ChunkMirrorCap> caps, Optional<Cid> committedRoot) {
            return target.getChampLookup(owner, root, caps, committedRoot).thenApply(blocks -> blocks.stream()
                    .filter(b -> ! crypto.hasher.hash(b, false).join().equals(lost))
                    .collect(Collectors.toList()));
        }

        @Override
        public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
            return hash.equals(lost) ? Futures.of(Optional.empty()) : target.getRaw(owner, hash, bat);
        }

        @Override
        public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
            return hash.equals(lost) ? Futures.of(Optional.empty()) : target.get(owner, hash, bat);
        }
    }

    /** The same for a field of an entry, as every entry of a node is written again when one of them changes. */
    @Test
    public void unknownEntryFieldsAreKept() {
        RelativeCapability cap = new RelativeCapability(Optional.empty(), new byte[32], Optional.empty(), SymmetricKey.random(), Optional.empty());
        NamedRelativeCapability plain = new NamedRelativeCapability("a", cap, Optional.of(false), Optional.empty(), Optional.empty());
        CborObject.CborMap cbor = (CborObject.CborMap) plain.toCbor();
        cbor.put("zz", new CborObject.CborString("from a later version"));
        Assert.assertEquals(cbor, NamedRelativeCapability.fromCbor(cbor).toCbor());
    }

    private static void rewriteRoot(UserContext user, FileWrapper dir, UnaryOperator<DirTree.NodeData> change) {
        WritableAbsoluteCapability cap = dir.writableFilePointer();
        CryptreeNode node = dir.getPointer().fileAccess;
        DirTree.NodeData root = node.getLinkedData(cap.owner, node.restrictedKey(cap.rBaseKey), CryptreeNode.ChildrenLinks::fromCbor,
                crypto.hasher, user.network, x -> {}).join().tree.get();
        SigningPrivateKeyAndPublicHash signer = dir.signingPair();
        CryptreeNode.DirAndChildren changed = node.withChildren(cap, new CryptreeNode.ChildrenLinks(change.apply(root)),
                user.network, crypto.random, crypto.hasher).join();
        user.network.synchronizer.applyComplexUpdate(cap.owner, signer, (v, c) -> IpfsTransaction.call(cap.owner,
                tid -> changed.commit(v, c, cap, signer, user.network, tid), user.network.dhtClient)).join();
    }

    private static DirTree.NodeData withRoot(DirTree.NodeData r, int level, List<NamedRelativeCapability> entries,
                                             List<Integer> children, Optional<Integer> allocated, List<Integer> free,
                                             Optional<Integer> base, Optional<byte[]> levelKey) {
        return new DirTree.NodeData(level, entries, children, allocated, free, base, levelKey, r.secret, r.blocker);
    }

    private static <T> T within(int seconds, Supplier<T> action) {
        try {
            return CompletableFuture.supplyAsync(action).get(seconds, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** A writer can store a tree no correct client makes. Its owner can still list it, find its children, revoke access
     *  to it, add to it, which makes it anew, and delete it. */
    @Test
    public void malformedRoots() {
        Map<String, UnaryOperator<DirTree.NodeData>> cases = new LinkedHashMap<>();
        cases.put("own child", r -> withRoot(r, r.level, r.entries, r.children.stream().map(c -> 0).collect(Collectors.toList()), r.allocated, r.free, r.base, r.levelKey));
        cases.put("size 5 with 1 node", r -> withRoot(r, r.level, r.entries, r.children, Optional.of(5), r.free, r.base, r.levelKey));
        cases.put("size 300,000", r -> withRoot(r, r.level, r.entries, r.children, Optional.of(300_000), r.free, r.base, r.levelKey));
        cases.put("negative size", r -> withRoot(r, r.level, r.entries, r.children, Optional.of(-5), r.free, r.base, r.levelKey));
        cases.put("no level key", r -> withRoot(r, r.level, r.entries, r.children, r.allocated, r.free, r.base, Optional.empty()));
        cases.put("two entries with one name", r -> withRoot(r, r.level, List.of(r.entries.get(0),
                new NamedRelativeCapability(r.entries.get(0).name, r.entries.get(1).cap, r.entries.get(1).isDir, r.entries.get(1).mimetype, r.entries.get(1).created)),
                r.children, r.allocated, r.free, r.base, r.levelKey));
        cases.put("entries out of order", r -> withRoot(r, r.level, List.of(r.entries.get(1), r.entries.get(0)), r.children, r.allocated, r.free, r.base, r.levelKey));
        cases.put("level 1000", r -> withRoot(r, 1000, r.entries, r.children, r.allocated, r.free, r.base, r.levelKey));
        cases.put("level -1", r -> withRoot(r, -1, r.entries, r.children, r.allocated, r.free, r.base, r.levelKey));
        cases.put("a child that doesn't exist", r -> withRoot(r, r.level, r.entries, r.children.stream().map(c -> 7).collect(Collectors.toList()), r.allocated, r.free, r.base, r.levelKey));
        cases.put("base 3", r -> withRoot(r, r.level, r.entries, r.children, r.allocated, r.free, Optional.of(3), r.levelKey));
        cases.put("the root free", r -> withRoot(r, r.level, r.entries, r.children, r.allocated, List.of(0), r.base, r.levelKey));
        cases.put("free ids that don't exist", r -> withRoot(r, r.level, r.entries, r.children, r.allocated, List.of(-7, 9, 9), r.base, r.levelKey));
        // both names in the root, which the cases change
        DirTree.setBase(1 << 30);
        DirTree.setNewDirsAreTrees(true);
        UserContext owner = newUser();
        Path parent = PathUtil.get(owner.username);
        int i = 0;
        for (Map.Entry<String, UnaryOperator<DirTree.NodeData>> c : cases.entrySet()) {
            String name = "bad" + i++;
            Path path = parent.resolve(name);
            owner.getUserRoot().join().mkdir(name, network, false, owner.mirrorBatId(), crypto).join();
            upload(owner, name, List.of("one", "two"));
            rewriteRoot(owner, dir(owner, name), c.getValue());
            Set<String> before = c.getKey().equals("two entries with one name") ? Set.of("one") : Set.of("one", "two");

            UserContext u = signIn(owner.username);
            Assert.assertEquals(c.getKey(), before, within(30, () -> names(u, name)));
            Assert.assertTrue(c.getKey(), within(30, () -> u.getByPath(path.resolve("one")).join()).isPresent());
            Assert.assertTrue(c.getKey(), within(30, () -> u.getByPath(path.resolve("absent")).join()).isEmpty());
            Assert.assertNotNull(c.getKey(), within(30, () -> u.getUserRoot().join().getChildren(crypto.hasher, u.network).join()));

            within(60, () -> signIn(owner.username).unShareReadAccessWith(path, Collections.emptySet()).join());
            Assert.assertEquals(c.getKey(), before, within(30, () -> names(signIn(owner.username), name)));

            within(60, () -> {
                UserContext w = signIn(owner.username);
                upload(w, name, List.of("a", "z"));
                return true;
            });
            Set<String> after = new TreeSet<>(before);
            after.addAll(List.of("a", "z"));
            UserContext v = signIn(owner.username);
            Assert.assertEquals(c.getKey(), after, names(v, name));
            for (String n : after)
                Assert.assertTrue(c.getKey() + " " + n, v.getByPath(path.resolve(n)).join().isPresent());

            within(60, () -> {
                UserContext d = signIn(owner.username);
                d.getByPath(path).join().get().remove(d.getUserRoot().join(), path, d).join();
                return true;
            });
            Assert.assertTrue(c.getKey(), signIn(owner.username).getByPath(path).join().isEmpty());
        }
    }

    /** A root that counts fewer nodes than the tree has would have a write overwrite a node in use: it is made anew. */
    @Test
    public void rootThatUndercountsItsNodes() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("u", network, false, user.mirrorBatId(), crypto).join();
        List<String> names = IntStream.range(0, 60).mapToObj(i -> String.format("u%02d", i)).collect(Collectors.toList());
        upload(user, "u", names);
        Assert.assertTrue(tree(user, "u").nodesInUse() > 3);
        rewriteRoot(user, dir(user, "u"), r -> withRoot(r, r.level, r.entries, r.children, Optional.of(2), List.of(), r.base, r.levelKey));
        List<String> more = IntStream.range(0, 60).mapToObj(i -> String.format("v%02d", i)).collect(Collectors.toList());
        upload(signIn(user.username), "u", more);
        Set<String> expected = new TreeSet<>(names);
        expected.addAll(more);
        check(signIn(user.username), "u", expected, new Random(17));
    }

    /** A root at a level below its children's still leads to them, and a revoke keeps them. */
    @Test
    public void rootBelowItsChildren() {
        DirTree.setBase(2);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("low", network, false, user.mirrorBatId(), crypto).join();
        List<String> names = IntStream.range(0, 30).mapToObj(i -> String.format("l%02d", i)).collect(Collectors.toList());
        upload(user, "low", names);
        rewriteRoot(user, dir(user, "low"), r -> {
            Assert.assertTrue(r.children.stream().anyMatch(c -> c != GTree.NONE));
            return withRoot(r, 0, r.entries, r.children, r.allocated, r.free, r.base, r.levelKey);
        });
        Assert.assertEquals(new TreeSet<>(names), new TreeSet<>(names(signIn(user.username), "low")));
        Assert.assertEquals(30, dir(signIn(user.username), "low").getChildrenCapabilities(crypto.hasher, network).join().size());
        signIn(user.username).unShareReadAccessWith(PathUtil.get(user.username, "low"), Collections.emptySet()).join();
        check(signIn(user.username), "low", new TreeSet<>(names), new Random(19));
    }

    /** The children below a node that can't be read aren't shown, but a caller that takes what isn't listed as gone, like
     *  a sync, gets a failure rather than a short list. */
    @Test
    public void unreadableNodeFailsACompleteListing() {
        DirTree.setBase(2);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("n", network, false, user.mirrorBatId(), crypto).join();
        List<String> names = IntStream.range(0, 30).mapToObj(i -> String.format("n%02d", i)).collect(Collectors.toList());
        upload(user, "n", names);
        Assert.assertEquals(30, dir(user, "n").getChildrenCapabilities(crypto.hasher, user.network).join().size());
        rewriteRoot(user, dir(user, "n"), r -> withRoot(r, r.level, r.entries,
                r.children.stream().map(c -> c == GTree.NONE ? c : 1000 + c).collect(Collectors.toList()), r.allocated, r.free, r.base, r.levelKey));
        UserContext again = signIn(user.username);
        Assert.assertTrue(names(again, "n").size() < 30);
        try {
            dir(again, "n").getChildrenCapabilities(crypto.hasher, again.network).join();
            Assert.fail("A short list was taken for all there is");
        } catch (CompletionException e) {
            Assert.assertTrue(e.getMessage(), e.getMessage().contains("there may be more in it"));
        }
    }

    /** With another level key in the root, names are at other levels than theirs: the tree is made anew. */
    @Test
    public void rootWithAnotherLevelKey() {
        CryptreeNode.setMaxChildLinkPerBlob(4);
        DirTree.setNewDirsAreTrees(true);
        UserContext user = newUser();
        user.getUserRoot().join().mkdir("k", network, false, user.mirrorBatId(), crypto).join();
        List<String> names = IntStream.range(0, 30).mapToObj(i -> String.format("k%02d", i)).collect(Collectors.toList());
        upload(user, "k", names);
        rewriteRoot(user, dir(user, "k"), r -> withRoot(r, r.level, r.entries, r.children, r.allocated, r.free, r.base, Optional.of(new byte[32])));
        UserContext again = signIn(user.username);
        for (String name : names)
            again.unShareReadAccessWith(PathUtil.get(user.username, "k", name), Collections.emptySet()).join();
        check(signIn(user.username), "k", new TreeSet<>(names), new Random(18));
    }
}
