package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.sync.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** A small local file where Peergos has a folder went into a bulk upload, which tried to overwrite the folder,
 *  failed the whole batch with "Cannot get input stream for a directory!", and did so again on every sync.
 */
public class PeergosSyncClashTests {
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    private static UserService service;
    private static final Crypto crypto = Main.initCrypto();
    private final Random random = new Random();

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    private UserContext signIn(String username) {
        NetworkAccess network = NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
        return PeergosNetworkUtils.ensureSignedUp(username, "password", network, crypto);
    }

    private PeergosSyncFS syncedFolder(UserContext context, Path remoteRoot) {
        context.getUserRoot().join().mkdir(remoteRoot.getFileName().toString(), context.network, false, context.mirrorBatId(), crypto).join();
        LinkProperties link = context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false).join();
        return DirectorySync.buildRemote(link.toLinkString(context.signer.publicKeyHash), context.network, crypto);
    }

    @Test
    public void smallLocalFileWhereRemoteHasEmptyFolder() throws Exception {
        UserContext context = signIn("sc" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        PeergosSyncFS remote = syncedFolder(context, remoteRoot);
        remote.mkdirs(PathUtil.get("backups", "files"));

        Path base = Files.createTempDirectory("peergos-sync");
        byte[] data = new byte[1024];
        random.nextBytes(data);
        Files.createDirectories(base.resolve("backups"));
        Files.write(base.resolve("backups/files"), data);
        Files.write(base.resolve("backups/main"), data);
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(":memory:");
        for (int i = 0; i < 2; i++)
            DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                    Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

        for (String name : List.of("files", "main")) {
            FileWrapper f = context.getByPath(remoteRoot.resolve("backups").resolve(name)).join().get();
            Assert.assertFalse(name, f.isDirectory());
            Assert.assertEquals(name, data.length, f.getSize());
        }
        Assert.assertTrue(Files.isRegularFile(base.resolve("backups/files")));
    }

    @Test
    public void uploadOverFolderNamesIt() {
        UserContext context = signIn("su" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        PeergosSyncFS remote = syncedFolder(context, remoteRoot);
        remote.mkdirs(PathUtil.get("backups", "files"));

        byte[] data = new byte[1024];
        FileWrapper.FileUploadProperties file = new FileWrapper.FileUploadProperties("files", () -> AsyncReader.build(data),
                0, data.length, Optional.empty(), Optional.empty(), false, true, x -> {});
        try {
            remote.uploadSubtree(java.util.stream.Stream.of(new FileWrapper.FolderUploadProperties(List.of("backups"), List.of(file))));
            Assert.fail("Uploaded a file over a folder");
        } catch (CompletionException e) {
            Assert.assertTrue(e.getMessage(), e.getMessage().contains("Cannot replace folder") && e.getMessage().contains("files"));
        }
        Assert.assertTrue(context.getByPath(remoteRoot.resolve("backups/files")).join().get().isDirectory());
    }

    /** A file deleted here was deleted in Peergos in bulk, as the sync saw it, even after it had been replaced by a folder */
    @Test
    public void folderReplacesAFileWhoseDeleteSyncs() throws Exception {
        UserContext context = signIn("sb" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        PeergosSyncFS remote = syncedFolder(context, remoteRoot);
        Path base = Files.createTempDirectory("peergos-sync");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(":memory:");
        Files.write(base.resolve("f"), "original".getBytes());
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

        Files.delete(base.resolve("f"));
        byte[] inFolder = "in the folder".getBytes();
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, m -> {
                    if (m.contains("remote files in")) {
                        FileWrapper dir = context.getByPath(remoteRoot).join().get();
                        context.getByPath(remoteRoot.resolve("f")).join().get().remove(dir, remoteRoot.resolve("f"), context).join();
                        context.getByPath(remoteRoot).join().get().mkdir("f", context.network, false, context.mirrorBatId(), crypto).join();
                        context.getByPath(remoteRoot.resolve("f")).join().get().uploadOrReplaceFile("g", AsyncReader.build(inFolder), 0,
                                inFolder.length, context.network, crypto, x -> {}).join();
                    }
                });
        Assert.assertEquals(inFolder.length, context.getByPath(remoteRoot.resolve("f/g")).join().get().getSize());
    }

    /** With nothing changed in Peergos, a sync took what it had synced for what is there, including a file whose delete
     *  it doesn't sync, so it forgot the delete, and a new file there later replaced the one kept here
     */
    @Test
    public void fileAddedWhereAnUnsyncedDeleteWas() throws Exception {
        UserContext context = signIn("sd" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        context.getUserRoot().join().mkdir("sync", context.network, false, context.mirrorBatId(), crypto).join();
        String link = context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(context.signer.publicKeyHash);
        // the sync client has a network of its own, and builds the remote afresh for every pass, as the app does
        NetworkAccess syncNetwork = NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
        Path base = Files.createTempDirectory("peergos-sync");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        // kept in a file, as the app keeps it, which a pass with nothing changed in Peergos copies
        SyncState state = new JdbcTreeState(Files.createTempFile("peergos-sync", ".sqlite").toString());
        Files.write(base.resolve("f"), "kept here".getBytes());
        // a version is only recorded for a folder with files in it
        Files.write(base.resolve("g"), "stays".getBytes());
        Runnable sync = () -> {
            try {
                PeergosSyncFS remote = DirectorySync.buildRemote(link, syncNetwork, crypto);
                DirectorySync.syncDir(local, remote, true, false, context.signer.publicKeyHash, syncNetwork, state, 32, 5,
                        Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        sync.run();
        FileWrapper synced = context.getByPath(remoteRoot.resolve("f")).join().get();
        synced.remove(context.getByPath(remoteRoot).join().get(), remoteRoot.resolve("f"), context).join();
        // a pass that changes Drive itself saves the version it leaves, which the next pass finds unchanged
        Files.createDirectories(base.resolve("d"));
        sync.run();
        sync.run();

        byte[] other = "a different file".getBytes();
        context.getByPath(remoteRoot).join().get().uploadOrReplaceFile("f", AsyncReader.build(other), 0, other.length,
                context.network, crypto, x -> {}).join();
        sync.run();
        Set<String> contents = new HashSet<>();
        try (java.util.stream.Stream<Path> files = Files.list(base)) {
            for (Path p : files.filter(Files::isRegularFile).collect(java.util.stream.Collectors.toList()))
                contents.add(new String(Files.readAllBytes(p)));
        }
        Assert.assertEquals(Set.of("kept here", "a different file", "stays"), contents);
    }

    /** A file deleted here and changed in Peergos, after a delete there that isn't synced, was copied back but its delete
     *  kept, so a pass with nothing changed in Peergos took the file for gone there, and never synced its delete here
     */
    @Test
    public void localDeleteOfAFileCopiedBackOverAnUnsyncedDelete() throws Exception {
        UserContext context = signIn("sb" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        context.getUserRoot().join().mkdir("sync", context.network, false, context.mirrorBatId(), crypto).join();
        String link = context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(context.signer.publicKeyHash);
        NetworkAccess syncNetwork = NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
        Path base = Files.createTempDirectory("peergos-sync");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        // kept in a file, as the app keeps it, which a pass with nothing changed in Peergos copies
        SyncState state = new JdbcTreeState(Files.createTempFile("peergos-sync", ".sqlite").toString());
        Files.write(base.resolve("f"), "original".getBytes());
        Files.write(base.resolve("g"), "stays".getBytes());
        Runnable sync = () -> {
            try {
                PeergosSyncFS remote = DirectorySync.buildRemote(link, syncNetwork, crypto);
                DirectorySync.syncDir(local, remote, true, false, context.signer.publicKeyHash, syncNetwork, state, 32, 5,
                        Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        sync.run();
        FileWrapper synced = context.getByPath(remoteRoot.resolve("f")).join().get();
        synced.remove(context.getByPath(remoteRoot).join().get(), remoteRoot.resolve("f"), context).join();
        sync.run();

        byte[] other = "a different file".getBytes();
        context.getByPath(remoteRoot).join().get().uploadOrReplaceFile("f", AsyncReader.build(other), 0, other.length,
                context.network, crypto, x -> {}).join();
        Files.delete(base.resolve("f"));
        // a pass that changes Drive itself saves the version it leaves, which the next pass finds unchanged
        Files.createDirectories(base.resolve("d"));
        sync.run();
        Assert.assertArrayEquals(other, Files.readAllBytes(base.resolve("f")));
        sync.run();

        Files.delete(base.resolve("f"));
        sync.run();
        sync.run();
        Assert.assertTrue(context.getByPath(remoteRoot.resolve("f")).join().isEmpty());
    }

    /** A delete in Peergos that isn't synced was remembered after the file was deleted here too, and then after a new
     *  file there was copied here, so a pass with nothing changed in Peergos took the new file for gone there, and never
     *  synced its delete here
     */
    @Test
    public void localDeleteOfANewFileWhereAnUnsyncedDeleteWas() throws Exception {
        UserContext context = signIn("sn" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        context.getUserRoot().join().mkdir("sync", context.network, false, context.mirrorBatId(), crypto).join();
        String link = context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(context.signer.publicKeyHash);
        NetworkAccess syncNetwork = NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
        Path base = Files.createTempDirectory("peergos-sync");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(Files.createTempFile("peergos-sync", ".sqlite").toString());
        Files.write(base.resolve("f"), "original".getBytes());
        Files.write(base.resolve("g"), "stays".getBytes());
        Runnable sync = () -> {
            try {
                PeergosSyncFS remote = DirectorySync.buildRemote(link, syncNetwork, crypto);
                DirectorySync.syncDir(local, remote, true, false, context.signer.publicKeyHash, syncNetwork, state, 32, 5,
                        Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        sync.run();
        FileWrapper synced = context.getByPath(remoteRoot.resolve("f")).join().get();
        synced.remove(context.getByPath(remoteRoot).join().get(), remoteRoot.resolve("f"), context).join();
        sync.run();
        Files.delete(base.resolve("f"));
        sync.run();

        byte[] other = "a new file".getBytes();
        context.getByPath(remoteRoot).join().get().uploadOrReplaceFile("f", AsyncReader.build(other), 0, other.length,
                context.network, crypto, x -> {}).join();
        // a pass that changes Drive itself saves the version it leaves, which the next pass finds unchanged
        Files.createDirectories(base.resolve("d"));
        sync.run();
        Assert.assertArrayEquals(other, Files.readAllBytes(base.resolve("f")));
        sync.run();

        Files.delete(base.resolve("f"));
        sync.run();
        sync.run();
        Assert.assertTrue(context.getByPath(remoteRoot.resolve("f")).join().isEmpty());
    }

    /** An upload to Peergos is written to the file itself, so finishing it was taken for a change made meanwhile */
    @Test
    public void largeFileUploads() throws Exception {
        UserContext context = signIn("sl" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        PeergosSyncFS remote = syncedFolder(context, remoteRoot);
        Path base = Files.createTempDirectory("peergos-sync");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(":memory:");
        byte[] data = new byte[2 * 1024 * 1024];
        random.nextBytes(data);
        Files.write(base.resolve("big"), data);
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);
        Assert.assertEquals(data.length, context.getByPath(remoteRoot.resolve("big")).join().get().getSize());

        byte[] edit = new byte[3 * 1024 * 1024];
        random.nextBytes(edit);
        Files.write(base.resolve("big"), edit);
        Files.setLastModifiedTime(base.resolve("big"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);
        Assert.assertEquals(edit.length, context.getByPath(remoteRoot.resolve("big")).join().get().getSize());
    }

    /** An upload over a file in Peergos is written into the file itself, so one stopped before the file was cut to its
     *  new size left it changed, and the next sync abandoned it as an edit made meanwhile, keeping the mix of both
     */
    @Test
    public void uploadOverALongerFileStoppedBeforeTheTruncate() throws Exception {
        uploadOverALongerFileStoppedBeforeTheTruncate(false, false, false);
    }

    /** Nor can it be left to the sync once the file it was copying from has been changed again, as its target is a
     *  mix of the two that neither side wrote
     */
    @Test
    public void fileEditedAfterAnUploadOverItStoppedBeforeTheTruncate() throws Exception {
        uploadOverALongerFileStoppedBeforeTheTruncate(true, false, false);
    }

    /** Nor can it be finished once its folder in Peergos has been replaced by a file, which failed every sync after */
    @Test
    public void folderReplacedByAFileAfterAnUploadInItStoppedBeforeTheTruncate() throws Exception {
        uploadOverALongerFileStoppedBeforeTheTruncate(false, true, false);
    }

    /** Or once the file itself has been replaced by a folder */
    @Test
    public void fileReplacedByAFolderAfterAnUploadOverItStoppedBeforeTheTruncate() throws Exception {
        uploadOverALongerFileStoppedBeforeTheTruncate(false, false, true);
    }

    private void uploadOverALongerFileStoppedBeforeTheTruncate(boolean editedSince, boolean folderReplaced, boolean replacedByAFolder) throws Exception {
        UserContext context = signIn("su" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        PeergosSyncFS remote = syncedFolder(context, remoteRoot);
        Path base = Files.createTempDirectory("peergos-sync");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(":memory:");
        String relPath = folderReplaced ? "d/f" : "f";
        Path rel = Paths.get(relPath);
        byte[] original = new byte[1552];
        random.nextBytes(original);
        Files.createDirectories(base.resolve(rel).getParent());
        Files.write(base.resolve(rel), original);
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

        byte[] shorter = new byte[202];
        random.nextBytes(shorter);
        Files.write(base.resolve(rel), shorter);
        Files.setLastModifiedTime(base.resolve(rel), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() / 1000 * 1000 + 5_000));
        FileState synced = state.byPath(relPath);
        HashTree hash = local.hashFile(rel, Optional.empty(), relPath, state, shorter.length, synced.chunkSize);
        FileState source = new FileState(relPath, local.getLastModified(rel), shorter.length, hash, synced.chunkSize);
        List<CopyOp> ops = source.diffRanges(synced).stream()
                .map(d -> new CopyOp(false, local.resolve(relPath), remote.resolve(relPath), source, synced, d.left, d.right,
                        ResumeUploadProps.random(crypto)))
                .collect(java.util.stream.Collectors.toList());
        state.startCopies(ops);
        // the sync stops once the new contents are written, before the file is cut to their size
        java.time.LocalDateTime modified = java.time.LocalDateTime.ofInstant(
                java.time.Instant.ofEpochSecond(source.modificationTime / 1000), java.time.ZoneOffset.UTC);
        for (CopyOp op : ops)
            try (AsyncReader in = local.getBytes(op.source, op.diffStart)) {
                context.getByPath(remoteRoot.resolve(rel)).join().get().overwriteSectionJS(in, (int) (op.diffStart >>> 32),
                        (int) op.diffStart, (int) (op.diffEnd >>> 32), (int) op.diffEnd, Optional.of(modified), context.network, crypto, x -> {}).join();
            }
        if (editedSince) {
            shorter = new byte[300];
            random.nextBytes(shorter);
            Files.write(base.resolve(rel), shorter);
            Files.setLastModifiedTime(base.resolve(rel), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() / 1000 * 1000 + 10_000));
        }
        if (folderReplaced) {
            Path folder = remoteRoot.resolve("d");
            context.getByPath(folder).join().get().remove(context.getByPath(remoteRoot).join().get(), folder, context).join();
            byte[] file = "a file".getBytes();
            context.getByPath(remoteRoot).join().get().uploadOrReplaceFile("d", AsyncReader.build(file), 0, file.length,
                    context.network, crypto, x -> {}).join();
        }
        if (replacedByAFolder) {
            Path file = remoteRoot.resolve(rel);
            context.getByPath(file).join().get().remove(context.getByPath(remoteRoot).join().get(), file, context).join();
            context.getByPath(remoteRoot).join().get().mkdir(relPath, context.network, false, context.mirrorBatId(), crypto).join();
            byte[] inFolder = "a file".getBytes();
            context.getByPath(file).join().get().uploadOrReplaceFile("g", AsyncReader.build(inFolder), 0, inFolder.length,
                    context.network, crypto, x -> {}).join();
        }
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);
        if (folderReplaced || replacedByAFolder) {
            Set<String> contents = new HashSet<>();
            try (java.util.stream.Stream<Path> files = Files.walk(base)) {
                for (Path p : files.filter(Files::isRegularFile).collect(java.util.stream.Collectors.toList()))
                    contents.add(new String(Files.readAllBytes(p)));
            }
            Assert.assertTrue(contents.containsAll(Set.of(new String(shorter), "a file")));
            return;
        }

        try (java.util.stream.Stream<Path> files = Files.list(base)) {
            Assert.assertEquals(List.of(base.resolve(rel)), files.collect(java.util.stream.Collectors.toList()));
        }
        Assert.assertArrayEquals(shorter, Files.readAllBytes(base.resolve(rel)));
        byte[] uploaded = new byte[shorter.length];
        Assert.assertEquals(shorter.length, context.getByPath(remoteRoot.resolve(rel)).join().get().getSize());
        try (AsyncReader in = remote.getBytes(rel, 0)) {
            for (int done = 0; done < uploaded.length; )
                done += in.readIntoArray(uploaded, done, uploaded.length - done).join();
        }
        Assert.assertArrayEquals(shorter, uploaded);
    }

    /** An upload of a new file to Peergos that completed before the sync stopped, and was moved there before the next
     *  sync, was resumed with the same properties, which found all of it uploaded and linked the moved file into the
     *  folder it was uploaded to as well, under a name that couldn't be read. Neither side has a record of it, so the
     *  next sync reconciles the two names as a move, in whichever direction it meets first.
     */
    @Test
    public void completedUploadMovedInPeergosBeforeItsCopyFinished() throws Exception {
        for (String movedTo : List.of("d/moved", "renamed")) {
            UserContext context = signIn("sm" + Math.abs(random.nextInt() % 1_000_000));
            Path remoteRoot = PathUtil.get(context.username, "sync");
            PeergosSyncFS remote = syncedFolder(context, remoteRoot);
            Path base = Files.createTempDirectory("peergos-sync");
            LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
            SyncState state = new JdbcTreeState(":memory:");
            Files.createDirectories(base.resolve("d"));
            Files.write(base.resolve("d/keep"), "keep".getBytes());
            DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                    Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

            byte[] data = new byte[3000];
            random.nextBytes(data);
            Files.write(base.resolve("f"), data);
            Path rel = Paths.get("f");
            int chunkSize = remote.chunkSizeForNewFile("f");
            HashTree hash = local.hashFile(rel, Optional.empty(), "f", state, data.length, chunkSize);
            FileState source = new FileState("f", local.getLastModified(rel), data.length, hash, chunkSize);
            List<CopyOp> ops = source.diffRanges(null).stream()
                    .map(d -> new CopyOp(false, local.resolve("f"), remote.resolve("f"), source, null, d.left, d.right,
                            ResumeUploadProps.random(crypto)))
                    .collect(java.util.stream.Collectors.toList());
            state.startCopies(ops);
            java.time.LocalDateTime modified = java.time.LocalDateTime.ofInstant(
                    java.time.Instant.ofEpochSecond(source.modificationTime / 1000), java.time.ZoneOffset.UTC);
            // the upload completes, and the sync stops before it records that
            for (CopyOp op : ops)
                try (AsyncReader in = local.getBytes(op.source, op.diffStart)) {
                    remote.setBytes(op.target, op.diffStart, in, op.diffEnd - op.diffStart, Optional.of(hash), Optional.of(modified),
                            Optional.empty(), op.props, () -> false, x -> {});
                }
            remote.moveTo(Paths.get("f"), Paths.get(movedTo));
            DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                    Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

            Set<String> remoteNames = new TreeSet<>();
            for (Path dir : List.of(remoteRoot, remoteRoot.resolve("d")))
                for (FileWrapper child : context.getByPath(dir).join().get().getChildren(crypto.hasher, context.network).join()) {
                    String name = remoteRoot.relativize(dir.resolve(child.getName())).toString().replace(dir.getFileSystem().getSeparator(), "/");
                    Assert.assertTrue(movedTo + ": " + name, remoteNames.add(name));
                    Assert.assertTrue(movedTo + ": " + name, context.getByPath(dir.resolve(child.getName())).join().isPresent());
                }
            // one copy, at the same name on both sides
            String kept = remoteNames.contains("f") ? "f" : movedTo;
            String gone = kept.equals("f") ? movedTo : "f";
            Assert.assertEquals(movedTo, new TreeSet<>(Set.of("d", "d/keep", kept)), remoteNames);
            Assert.assertArrayEquals(movedTo, data, Files.readAllBytes(base.resolve(kept)));
            Assert.assertFalse(movedTo, Files.exists(base.resolve(gone)));
        }
    }

    /** An edit in Peergos removes the file's hash, which the scan took for not knowing it, so an edit at the same size
     *  within the second the file was synced in was taken for no change, and never copied
     */
    @Test
    public void editInPeergosThatRemovesTheHashWithinTheSecondOfTheSync() throws Exception {
        UserContext context = signIn("sc" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        PeergosSyncFS remote = syncedFolder(context, remoteRoot);
        Path base = Files.createTempDirectory("peergos-sync");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(":memory:");
        byte[] data = new byte[Chunk.DEFAULT_SIZE + 1024 * 1024];
        random.nextBytes(data);
        Files.write(base.resolve("big"), data);
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

        byte[] edit = new byte[100];
        random.nextBytes(edit);
        int at = Chunk.DEFAULT_SIZE + 1000;
        FileWrapper synced = context.getByPath(remoteRoot.resolve("big")).join().get();
        // within the second it was synced in, the worst case
        synced.overwriteSectionJS(AsyncReader.build(edit), 0, at, 0, at + edit.length, Optional.of(synced.getFileProperties().modified),
                context.network, crypto, x -> {}).join();
        System.arraycopy(edit, 0, data, at, edit.length);
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);
        Assert.assertArrayEquals(data, Files.readAllBytes(base.resolve("big")));
    }

    /** An upload over a file in Peergos wrote into it whatever had happened to it since the scan, so an edit made there
     *  after the scan, or while the upload was being written, was lost or left mixed with the upload
     */
    @Test
    public void editInPeergosWhileAnUploadOverItSyncs() throws Exception {
        for (boolean duringTheWrite : List.of(false, true)) {
            UserContext context = signIn("sw" + Math.abs(random.nextInt() % 1_000_000));
            Path remoteRoot = PathUtil.get(context.username, "sync");
            context.getUserRoot().join().mkdir("sync", context.network, false, context.mirrorBatId(), crypto).join();
            String link = context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                    .join().toLinkString(context.signer.publicKeyHash);
            // the sync client has a network of its own, so the edit in Peergos is another writer's
            NetworkAccess syncNetwork = NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                    service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                    service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
            Path base = Files.createTempDirectory("peergos-sync");
            LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
            SyncState state = new JdbcTreeState(":memory:");
            Files.write(base.resolve("f"), "original contents".getBytes());
            DirectorySync.syncDir(local, DirectorySync.buildRemote(link, syncNetwork, crypto), true, true, null, null, state, 32, 5,
                    Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

            Files.write(base.resolve("f"), "edited here".getBytes());
            Files.setLastModifiedTime(base.resolve("f"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000));
            byte[] theirs = "edited in Peergos".getBytes();
            AtomicBoolean writing = new AtomicBoolean(), edited = new AtomicBoolean();
            Runnable edit = () -> {
                if (! edited.getAndSet(true))
                    context.getByPath(remoteRoot).join().get().uploadOrReplaceFile("f", AsyncReader.build(theirs), 0, theirs.length,
                            context.network, crypto, x -> {}).join();
            };
            try {
                DirectorySync.syncDir(local, DirectorySync.buildRemote(link, syncNetwork, crypto), true, true, null, null, state, 32, 5,
                        Files.createTempDirectory("peergos-sync"), crypto, () -> {
                            if (duringTheWrite && writing.get())
                                edit.run();
                            return false;
                        }, m -> {
                            if (! duringTheWrite && m.contains("remote files in"))
                                edit.run();
                            if (m.contains("Copying changes to f"))
                                writing.set(true);
                        });
            } catch (Exception e) {
                // a sync that finds the file changed while it was being synced leaves it to the next
            }
            Assert.assertTrue("during the write " + duringTheWrite, edited.get());
            DirectorySync.syncDir(local, DirectorySync.buildRemote(link, syncNetwork, crypto), true, true, null, null, state, 32, 5,
                    Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

            Set<String> here = new HashSet<>(), there = new HashSet<>();
            try (java.util.stream.Stream<Path> files = Files.list(base)) {
                for (Path p : files.filter(Files::isRegularFile).collect(java.util.stream.Collectors.toList()))
                    here.add(new String(Files.readAllBytes(p)));
            }
            for (FileWrapper child : context.getByPath(remoteRoot).join().get().getChildren(crypto.hasher, context.network).join()) {
                byte[] data = new byte[(int) child.getSize()];
                try (AsyncReader in = child.getInputStream(context.network, crypto, x -> {}).join()) {
                    for (int done = 0; done < data.length; )
                        done += in.readIntoArray(data, done, data.length - done).join();
                }
                there.add(new String(data));
            }
            Set<String> expected = Set.of("edited here", "edited in Peergos");
            Assert.assertEquals("during the write " + duringTheWrite, expected, here);
            Assert.assertEquals("during the write " + duringTheWrite, expected, there);
        }
    }

    /** An upload of a new file to Peergos that stopped part way, after more than a buffer's worth had been committed,
     *  and was then abandoned as its source had changed, left the chunks it had written, in no folder, using the space
     *  they took for good
     */
    @Test
    public void abandonedUploadToPeergosLeavesNothingBehind() throws Exception {
        UserContext context = signIn("sa" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        PeergosSyncFS remote = syncedFolder(context, remoteRoot);
        Path base = Files.createTempDirectory("peergos-sync");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(":memory:");
        Files.write(base.resolve("keep"), "keep".getBytes());
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

        int chunkSize = FileProperties.chunkSizeForNewFiles();
        // the sync's network commits once it has buffered 20 MiB, so a stop before then leaves nothing
        byte[] data = new byte[8 * chunkSize];
        random.nextBytes(data);
        Files.write(base.resolve("big"), data);
        Path rel = Paths.get("big");
        HashTree hash = local.hashFile(rel, Optional.empty(), "big", state, data.length, chunkSize);
        FileState source = new FileState("big", local.getLastModified(rel), data.length, hash, chunkSize);
        List<CopyOp> ops = source.diffRanges(null).stream()
                .map(d -> new CopyOp(false, local.resolve("big"), remote.resolve("big"), source, null, d.left, d.right,
                        ResumeUploadProps.random(crypto)))
                .collect(java.util.stream.Collectors.toList());
        Assert.assertEquals(1, ops.size());
        AtomicBoolean sixChunksUp = new AtomicBoolean();
        try {
            DirectorySync.copyFileDiffAndTruncate(local, remote, ops, state, sixChunksUp::get, m -> {
                if (m.startsWith("Uploaded ") && Long.parseLong(m.split(" ")[1]) * 1024 * 1024 >= 6L * chunkSize)
                    sixChunksUp.set(true);
            });
            Assert.fail("The upload was not interrupted");
        } catch (RuntimeException expected) {}
        ResumeUploadProps props = ops.get(0).props;
        FileWrapper folder = context.getByPath(remoteRoot).join().get();
        WritableAbsoluteCapability first = new WritableAbsoluteCapability(folder.owner(), folder.writer(), props.firstChunkMapKey,
                Optional.of(props.firstChunkBat), props.baseKey, props.writeKey);
        Pair<byte[], Optional<Bat>> secondLabel = FileProperties.calculateMapKey(props.streamSecret, props.firstChunkMapKey,
                Optional.of(props.firstChunkBat), chunkSize, chunkSize, crypto.hasher).join();
        AbsoluteCapability second = first.withMapKey(secondLabel.left, secondLabel.right);
        java.util.function.Function<AbsoluteCapability, Boolean> present = cap -> context.network.getMetadata(
                context.network.synchronizer.getValue(folder.owner(), folder.writer()).join().get(folder.writer()), cap).join().isPresent();
        Assert.assertTrue(present.apply(first) && present.apply(second));

        // an edit is resumed, so only the file going gives the upload up
        Files.delete(base.resolve("big"));
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);
        Assert.assertFalse(present.apply(first));
        Assert.assertFalse(present.apply(second));
        Assert.assertTrue(context.getByPath(remoteRoot.resolve("big")).join().isEmpty());
    }

    /** An upload into a folder that had been replaced in Peergos by a file found the file at the folder's path, and
     *  added the upload to it as if it were a folder, leaving a file that could no longer be read
     */
    @Test
    public void uploadIntoAFolderReplacedByAFile() throws Exception {
        UserContext context = signIn("sf" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        PeergosSyncFS remote = syncedFolder(context, remoteRoot);
        byte[] file = "a file where the folder was".getBytes();
        context.getByPath(remoteRoot).join().get().uploadOrReplaceFile("d", AsyncReader.build(file), 0, file.length,
                context.network, crypto, x -> {}).join();

        byte[] upload = "uploaded into the folder".getBytes();
        try {
            remote.setBytes(Paths.get("d/f"), 0, AsyncReader.build(upload), upload.length, Optional.empty(), Optional.empty(),
                    Optional.empty(), ResumeUploadProps.random(crypto), () -> false, x -> {});
        } catch (Exception expected) {}
        FileWrapper d = context.getByPath(remoteRoot.resolve("d")).join().get();
        Assert.assertFalse(d.isDirectory());
        byte[] read = new byte[file.length];
        try (AsyncReader in = d.getInputStream(context.network, crypto, x -> {}).join()) {
            for (int done = 0; done < read.length; )
                done += in.readIntoArray(read, done, read.length - done).join();
        }
        Assert.assertArrayEquals(file, read);
    }

    /** The bulk upload of new small files replaced a file put at the same path in Peergos after the scan, as if
     *  it were an older version of the upload, so the file added there was lost
     */
    @Test
    public void fileAddedInPeergosWhileANewFileThereUploads() throws Exception {
        UserContext context = signIn("sn" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        context.getUserRoot().join().mkdir("sync", context.network, false, context.mirrorBatId(), crypto).join();
        String link = context.createSecretLink(remoteRoot.toString(), true, Optional.empty(), Optional.<Integer>empty(), "", false)
                .join().toLinkString(context.signer.publicKeyHash);
        NetworkAccess syncNetwork = NetworkAccess.buildBuffered(new CachingStorage(service.storage, 1_000, 50 * 1024),
                service.bats, service.coreNode, service.account, service.mutable, 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
        Path base = Files.createTempDirectory("peergos-sync");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(":memory:");
        Files.write(base.resolve("keep"), "keep".getBytes());
        DirectorySync.syncDir(local, DirectorySync.buildRemote(link, syncNetwork, crypto), true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

        Files.write(base.resolve("f"), "new here".getBytes());
        byte[] theirs = "new in Peergos".getBytes();
        try {
            DirectorySync.syncDir(local, DirectorySync.buildRemote(link, syncNetwork, crypto), true, true, null, null, state, 32, 5,
                    Files.createTempDirectory("peergos-sync"), crypto, () -> false, m -> {
                        if (m.contains("remote files in"))
                            context.getByPath(remoteRoot).join().get().uploadOrReplaceFile("f", AsyncReader.build(theirs), 0,
                                    theirs.length, context.network, crypto, x -> {}).join();
                    });
        } catch (Exception e) {
            // a sync that finds a file where it was about to put one leaves both to the next
        }
        DirectorySync.syncDir(local, DirectorySync.buildRemote(link, syncNetwork, crypto), true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

        Set<String> here = new HashSet<>();
        try (java.util.stream.Stream<Path> files = Files.list(base)) {
            for (Path p : files.filter(Files::isRegularFile).collect(java.util.stream.Collectors.toList()))
                here.add(new String(Files.readAllBytes(p)));
        }
        Assert.assertEquals(Set.of("keep", "new here", "new in Peergos"), here);
    }

    /** The remote scan took a file with the size and modification time it was synced with as unchanged, but Peergos
     *  keeps modification times to the second, so an edit within one second of the last was missed and overwritten.
     */
    @Test
    public void remoteEditWithTheSameSizeAndModificationTime() throws Exception {
        UserContext context = signIn("se" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        PeergosSyncFS remote = syncedFolder(context, remoteRoot);
        Path base = Files.createTempDirectory("peergos-sync");
        LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
        SyncState state = new JdbcTreeState(":memory:");
        Files.write(base.resolve("f"), "original".getBytes());
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

        Path remoteFile = remoteRoot.resolve("f");
        FileWrapper synced = context.getByPath(remoteFile).join().get();
        java.time.LocalDateTime modified = synced.getFileProperties().modified;
        byte[] remoteEdit = "remote e".getBytes();
        context.getByPath(remoteRoot).join().get().uploadOrReplaceFile("f", AsyncReader.build(remoteEdit), 0, remoteEdit.length,
                context.network, crypto, x -> {}).join();
        FileWrapper edited = context.getByPath(remoteFile).join().get();
        edited.setProperties(edited.getFileProperties().withModified(modified), crypto.hasher, context.network,
                context.getByPath(remoteRoot).join()).join();
        Files.write(base.resolve("f"), "local ed".getBytes());
        // only the remote edit is meant to be within the second, as the local side has no hash to go on
        Files.setLastModifiedTime(base.resolve("f"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                Files.createTempDirectory("peergos-sync"), crypto, () -> false, DirectorySync::log);

        Set<String> contents = new HashSet<>();
        try (java.util.stream.Stream<Path> files = Files.list(base)) {
            for (Path p : files.collect(java.util.stream.Collectors.toList()))
                contents.add(new String(Files.readAllBytes(p)));
        }
        Assert.assertEquals(Set.of("remote e", "local ed"), contents);
    }

    /** A new file here, where a file of the same name was put in Peergos since the scan, was written over that one, and
     *  left its end in place where it was longer */
    @Test
    public void newFileDoesNotOverwriteOneOfTheSameNamePutThereMeanwhile() throws Exception {
        UserContext context = signIn("sn" + Math.abs(random.nextInt() % 1_000_000));
        Path remoteRoot = PathUtil.get(context.username, "sync");
        PeergosSyncFS remote = syncedFolder(context, remoteRoot);
        remote.mkdirs(PathUtil.get("album"));
        Path tmp = Files.createTempDirectory("peergos-sync");
        try {
            Path base = Files.createDirectories(tmp.resolve("local"));
            Files.createDirectories(base.resolve("album"));
            LocalFileSystem local = new LocalFileSystem(base, crypto.hasher);
            SyncState state = new JdbcTreeState(":memory:");
            DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                    Files.createDirectories(tmp.resolve("state1")), crypto, () -> false, DirectorySync::log);
            byte[] ours = new byte[6 * 1024 * 1024], theirs = new byte[7 * 1024 * 1024];
            random.nextBytes(ours);
            random.nextBytes(theirs);
            Files.write(base.resolve("album/song.mp3"), ours);
            List<String> log = Collections.synchronizedList(new ArrayList<>());
            // the clash leaves the file to the next pass
            Assert.assertFalse(DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                    Files.createDirectories(tmp.resolve("state2")), crypto, () -> false, m -> {
                        DirectorySync.log(m);
                        log.add(m);
                        // put there after the scan, before this one is
                        if (m.startsWith("Sync Remote: Copying album/song.mp3"))
                            remote.uploadSubtree(java.util.stream.Stream.of(new FileWrapper.FolderUploadProperties(List.of("album"),
                                    List.of(new FileWrapper.FileUploadProperties("song.mp3", () -> AsyncReader.build(theirs),
                                            0, theirs.length, Optional.empty(), Optional.empty(), false, false, x -> {})))));
                    }));
            Assert.assertTrue(log.stream().noneMatch(m -> m.startsWith("Uploaded ") && m.contains("album/song.mp3")));
            Assert.assertArrayEquals(theirs, read(remote, "album/song.mp3"));
            log.clear();
            DirectorySync.syncDir(local, remote, true, true, null, null, state, 32, 5,
                    Files.createDirectories(tmp.resolve("state3")), crypto, () -> false, m -> {
                        DirectorySync.log(m);
                        log.add(m);
                    });
            // the copy kept from the pass it lost is given up, saying why
            Assert.assertTrue(log.toString(),
                    log.contains("Sync: abandoning an interrupted upload of album/song.mp3, as a file of that name is there now"));
            Assert.assertEquals(List.of(), state.getInProgressCopies());
            for (String path : List.of("album/song.mp3", "album/song[conflict-0].mp3")) {
                byte[] expected = path.contains("conflict") ? ours : theirs;
                Assert.assertArrayEquals(path, expected, Files.readAllBytes(base.resolve(path)));
                Assert.assertArrayEquals(path, expected, read(remote, path));
            }
        } finally {
            UserTests.deleteFiles(tmp.toFile());
        }
    }

    private static byte[] read(PeergosSyncFS fs, String path) throws java.io.IOException {
        Path p = PathUtil.get(path);
        byte[] res = new byte[(int) fs.size(p)];
        try (AsyncReader in = fs.getBytes(p, 0)) {
            for (int read = 0; read < res.length; )
                read += in.readIntoArray(res, read, res.length - read).join();
        }
        return res;
    }
}
