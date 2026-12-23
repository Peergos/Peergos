package peergos.server.sync;

import peergos.server.util.Logging;
import peergos.server.util.Threads;
import peergos.shared.crypto.hash.PublicKeyHash;
import peergos.shared.storage.auth.Bat;
import peergos.shared.storage.auth.BatId;
import peergos.shared.user.UserContext;
import peergos.shared.user.fs.*;
import peergos.shared.util.ProgressConsumer;
import peergos.shared.user.fs.cryptree.CryptreeNode;
import peergos.shared.storage.IpfsTransaction;
import peergos.shared.storage.PointerCasException;
import peergos.shared.util.Exceptions;
import peergos.shared.util.Futures;
import peergos.shared.util.Pair;
import peergos.shared.util.PathUtil;
import peergos.shared.util.Triple;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class PeergosSyncFS implements SyncFilesystem {
    private static final Logger LOG = Logging.LOG();
    private static final int MAX_CHAMP_GETS = peergos.shared.storage.ContentAddressedStorage.MAX_CHAMP_GETS;
    private static final int MAX_CONCURRENT_BATCH_FETCHES = 20;
    private static final Executor SUBTREE_TRAVERSER = Threads.newBlockingPool();
    private final UserContext context;
    private final Path root;
    private final Semaphore fetchSemaphore = new Semaphore(MAX_CONCURRENT_BATCH_FETCHES);
    // what the last walk left out because this device can't hold a file of its name
    private final Set<String> unnameable = ConcurrentHashMap.newKeySet();
    private final Map<RootHash, Integer> unnameableHashes = new ConcurrentHashMap<>();

    public PeergosSyncFS(UserContext context, Path root) {
        this.context = context;
        this.root = root;
    }

    @Override
    public long totalSpace() throws IOException {
        throw new IllegalStateException("Unimplemented!");
    }

    @Override
    public long freeSpace() throws IOException {
        throw new IllegalStateException("Unimplemented!");
    }

    @Override
    public String getRoot() {
        return root.toString();
    }

    @Override
    public Path resolve(String p) {
        return PathUtil.getUntrimmed(p);
    }

    @Override
    public boolean exists(Path p) {
        return context.getByPath(root.resolve(p)).join().isPresent();
    }

    @Override
    public boolean canCreate(Path p) {
        for (Path dir = p.getParent(); dir != null; dir = dir.getParent()) {
            Optional<FileWrapper> f = context.getByPath(root.resolve(dir)).join();
            if (f.isPresent())
                return f.get().isDirectory();
        }
        return true;
    }

    @Override
    public void mkdirs(Path p) {
        if (p == null) // base dir
            return;
        Optional<BatId> mirrorBat = context.mirrorBatId();
        if (exists(p))
            return;
        mkdirs(p.getParent());
        FileWrapper parent = context.getByPath(root.resolve(p).getParent()).join().get();
        parent.mkdir(p.getFileName().toString(), context.network, false, mirrorBat, context.crypto).join();
    }

    @Override
    public int chunkSizeForNewFile(String relativePath) {
        // a folder made for it is in its nearest existing ancestor's writing space
        for (Path dir = root.resolve(relativePath).getParent(); dir != null; dir = dir.getParent()) {
            Optional<FileWrapper> f = context.getByPath(dir).join();
            if (f.isPresent())
                return f.get().isDirectory() && f.get().isWritable() ?
                        f.get().chunkSizeForNewChild() :
                        FileProperties.chunkSizeForNewFiles();
        }
        return FileProperties.chunkSizeForNewFiles();
    }

    @Override
    public void delete(Path p) {
        Optional<FileWrapper> parentOpt = context.getByPath(root.resolve(p)).join();
        if (parentOpt.isEmpty())
            return;
        FileWrapper f = parentOpt.get();
        if (f.isDirectory() && f.hasChildren(context.network).join())
            throw new IllegalStateException("Trying to delete non empty directory: " + p);
        FileWrapper parent = context.getByPath(root.resolve(p).getParent()).join().get();
        f.remove(parent, root.resolve(p), context).join();
    }

    @Override
    public Set<String> bulkDeleteFiles(Path dir, Map<String, FileState> scanned) {
        Optional<FileWrapper> parentOpt = context.getByPath(root.resolve(dir)).join();
        if (parentOpt.isEmpty())
            return scanned.keySet();
        FileWrapper parent = parentOpt.get();
        Set<FileWrapper> present = parent.getChildren(scanned.keySet(), context.crypto.hasher, context.network, false).join();
        Set<FileWrapper> kids = present.stream()
                .filter(f -> asScanned(f, scanned.get(f.getName())))
                .collect(Collectors.toSet());
        FileWrapper.deleteChildren(parent, kids, dir, context).join();
        Set<String> gone = new HashSet<>(scanned.keySet());
        present.stream().filter(f -> ! kids.contains(f)).forEach(f -> gone.remove(f.getName()));
        return gone;
    }

    private static boolean asScanned(FileWrapper f, FileState scanned) {
        if (f.isDirectory() || f.getSize() != scanned.size)
            return false;
        Optional<HashBranch> hash = f.getFileProperties().treeHash;
        if (hash.isPresent())
            return hash.get().rootHash.equals(scanned.hashTree.rootHash);
        return f.getFileProperties().modified.toInstant(ZoneOffset.UTC).toEpochMilli() == scanned.modificationTime;
    }

    @Override
    public void moveTo(Path src, Path target) {
        if (Objects.equals(target.getParent(), src.getParent())) { // rename
            Optional<FileWrapper> parentOpt = context.getByPath(root.resolve(src).getParent()).join();
            if (parentOpt.isEmpty())
                throw new IllegalStateException("Couldn't retrieve " + root.resolve(src).getParent());
            FileWrapper parent = parentOpt.get();
            Optional<FileWrapper> srcOpt = context.getByPath(root.resolve(src)).join();
            if (srcOpt.isEmpty())
                throw new IllegalStateException("Couldn't retrieve " + root.resolve(src));
            FileWrapper from = srcOpt.get();
            from.rename(target.getFileName().toString(), parent, root.resolve(src), context).join();
        } else {
            Optional<FileWrapper> newParent = context.getByPath(root.resolve(target).getParent()).join();
            if (newParent.isEmpty()) {
                mkdirs(target.getParent());
                newParent = context.getByPath(root.resolve(target).getParent()).join();
            }
            Optional<FileWrapper> srcOpt = context.getByPath(root.resolve(src)).join();
            if (srcOpt.isEmpty())
                throw new IllegalStateException("Couldn't retrieve " + root.resolve(src));
            FileWrapper from = srcOpt.get();
            Optional<FileWrapper> parentOpt = context.getByPath(root.resolve(src).getParent()).join();
            if (parentOpt.isEmpty())
                throw new IllegalStateException("Couldn't retrieve " + root.resolve(src).getParent());
            FileWrapper parent = parentOpt.get();
            from.moveTo(newParent.get(), parent, root.resolve(src), target.getFileName().toString(), context, () -> Futures.of(true)).join();
        }
    }

    @Override
    public long getLastModified(Path p) {
        Optional<FileWrapper> file = context.getByPath(root.resolve(p)).join();
        if (file.isEmpty())
            throw new IllegalStateException("Couldn't retrieve file modification time for " + root.resolve(p));
        LocalDateTime modified = file.get().getFileProperties().modified;
        return modified.toInstant(ZoneOffset.UTC).toEpochMilli();
    }

    @Override
    public void setModificationTime(Path p, long t) {
        FileWrapper f = context.getByPath(root.resolve(p)).join().get();
        LocalDateTime newModified = LocalDateTime.ofInstant(Instant.ofEpochMilli(t), ZoneOffset.UTC);
        Optional<FileWrapper> parent = context.getByPath(root.resolve(p).getParent()).join();
        f.setProperties(f.getFileProperties().withModified(newModified), context.crypto.hasher, context.network, parent).join();
    }

    @Override
    public void setHash(Path p, HashTree hashTree, long fileSize) {
        FileWrapper f = context.getByPath(root.resolve(p)).join().get();
        Optional<FileWrapper> parent = context.getByPath(root.resolve(p).getParent()).join();
        FileProperties withHash = f.getFileProperties().withHash(Optional.of(hashTree.branch(0)));
        f.setProperties(withHash, context.crypto.hasher, context.network, parent).join();
        int chunkSize = withHash.chunkSize;
        long nBranches = (fileSize + 1024L * chunkSize - 1) / (1024L * chunkSize);
        for (long b = 1; b < nBranches; b++) {
            WritableAbsoluteCapability cap = f.writableFilePointer();
            Pair<byte[], Optional<Bat>> loc = FileProperties.calculateMapKey(withHash.streamSecret.get(),
                    cap.getMapKey(), cap.bat, b * 1024 * chunkSize, chunkSize, context.crypto.hasher).join();
            WritableAbsoluteCapability chunkCap = cap.withMapKey(loc.left, loc.right);
            long chunkIndex = b * 1024;
            context.network.synchronizer.applyComplexUpdate(f.owner(), f.signingPair(),
                    (s, c) -> {
                        CryptreeNode meta = context.network.getMetadata(s.get(f.writer()), chunkCap).join().get();
                        return meta.updateProperties(s, c, chunkCap, Optional.of(f.signingPair()), meta.getProperties(chunkCap.rBaseKey)
                                .withHash(Optional.of(hashTree.branch(chunkIndex))), context.network);
                    }, () -> true).join();
        }
    }

    @Override
    public void setHashes(List<Triple<String, FileWrapper, HashTree>> toUpdate) {
        List<FileWrapper.PropsUpdate> hashUpdates = toUpdate.stream()
                .flatMap(p -> p.middle.getHashUpdates(p.right, context.network, context.crypto.hasher).join().stream())
                .collect(Collectors.toList());
        FileWrapper.bulkSetSameNameProperties(hashUpdates, context.network).join();
    }

    @Override
    public long size(Path p) {
        Optional<FileWrapper> file = context.getByPath(root.resolve(p)).join();
        if (file.isEmpty())
            throw new IllegalStateException("Couldn't retrieve file size for " + p);
        return file.get().getFileProperties().size;
    }

    @Override
    public void truncate(Path p, long size) throws IOException {
        FileWrapper f = context.getByPath(root.resolve(p)).join().get();
        f.truncate(size, context.network, context.crypto).join();
    }

    /** Only makes a new file, written from its start: a file already at p is refused with a FileExistsException, since
     *  copy() is what writes over an existing file */
    @Override
    public Optional<LocalDateTime> setBytes(Path p,
                                            long fileOffset,
                                            AsyncReader data,
                                            long size,
                                            Optional<HashTree> hash,
                                            Optional<LocalDateTime> modificationTime,
                                            Optional<Thumbnail> thumbnail,
                                            ResumeUploadProps props,
                                            Supplier<Boolean> isCancelled,
                                            Consumer<String> progress) throws IOException {
        return write(p, fileOffset, data, size, hash, Optional.empty(), Optional.empty(), modificationTime, thumbnail, props,
                isCancelled, progress);
    }

    private Optional<LocalDateTime> write(Path p,
                                          long fileOffset,
                                          AsyncReader data,
                                          long size,
                                          Optional<HashTree> hash,
                                          Optional<Supplier<CompletableFuture<HashTree>>> readHash,
                                          Optional<Function<Long, CompletableFuture<List<Long>>>> changedChunks,
                                          Optional<LocalDateTime> modificationTime,
                                          Optional<Thumbnail> thumbnail,
                                          ResumeUploadProps props,
                                          Supplier<Boolean> isCancelled,
                                          Consumer<String> progress) throws IOException {
        Optional<FileWrapper> existing = context.getByPath(root.resolve(p)).join();
        String filename = p.getFileName().toString();
        // progress names the path within the synced folder, not just the leaf: several
        // subfolders can hold the same filename, and the log has to say which one
        String relPath = p.toString();
        // a copy over a file is written by overwrite, so one here now was put here since the scan, by someone else, and
        // writing over it would lose it, or leave its end after ours if it is longer
        if (existing.isPresent())
            throw new FileExistsException(relPath);
        if (fileOffset != 0)
            throw new IllegalStateException("A new file is written from its start, not from " + fileOffset + ": " + relPath);
        Optional<FileWrapper> parentOpt = context.getByPath(root.resolve(p).getParent()).join();
        if (parentOpt.isEmpty()) {
            mkdirs(p.getParent());
            parentOpt = context.getByPath(root.resolve(p).getParent()).join();
        }
        FileWrapper parent = parentOpt.get();
        if (uploadedAndMoved(parent, props))
            throw new java.io.FileNotFoundException("An upload of " + relPath + " has completed, and the file been moved since");
        if (readHash.isPresent() && changedChunks.isPresent() && hash.isPresent())
            parent.uploadFileWithReadHash(filename, data, size, hash.get(), readHash.get(), changedChunks.get(), modificationTime, thumbnail,
                    props, context.network, context.crypto, isCancelled,
                    SyncFilesystem.perMiB("Uploaded", size, relPath, progress)).join();
        else
            parent.uploadFileWithHash(filename, data, size, hash, modificationTime, thumbnail,
                    Optional.of(props),
                    context.network, context.crypto, isCancelled,
                    SyncFilesystem.perMiB("Uploaded", size, relPath, progress)).join();
        return modificationTime;
    }

    @Override
    public FileState copy(SyncFilesystem srcFs,
                          List<CopyOp> ops,
                          boolean resuming,
                          SyncState synced,
                          Supplier<Boolean> isCancelled,
                          Consumer<String> progress) throws IOException {
        CopyOp first = ops.get(0);
        boolean sourceUnchanged = SyncFilesystem.unchanged(srcFs, first.source, first.sourceState);
        if (first.targetState == null) {
            // a file of its name there now, someone else's, or this one sent whole by a pass that stopped before recording
            // it, is left to the scan that follows
            if (resuming && srcFs.exists(first.source) && exists(first.target))
                throw new LostWriteRaceException(first.sourceState.relPath, "a file of that name is there now");
            // a new file is only seen once its upload is complete, and an upload resumes from the props it started with,
            // writing again first those of the chunks it wrote that the file has changed in since
            if (resuming && ! (srcFs.exists(first.source) && SyncFilesystem.asScanned(this, first.target, null, synced)))
                throw new ConcurrentChangeException(first.sourceState.relPath + " has changed since it was uploaded in part");
            if (ops.size() != 1)
                throw new IllegalStateException("A new file is copied whole, in one range");
            try {
                return upload(srcFs, first, resuming, isCancelled, progress);
            } catch (RuntimeException e) {
                if (lostWriteRace(e))
                    throw new LostWriteRaceException(first.sourceState.relPath, nameTaken(e) ?
                            "a file of the same name was put there meanwhile" :
                            "its folder changed elsewhere meanwhile");
                throw e;
            }
        }
        // a copy over a file writes into it, in one change
        if (! resuming)
            return overwrite(srcFs, ops, true, isCancelled, progress);
        Optional<FileWrapper> target = context.getByPath(root.resolve(first.target)).join();
        if (target.isEmpty() || target.get().isDirectory())
            throw new ConcurrentChangeException(first.target + " is no longer a file");
        // what has been written into it is the start of this copy, not the state it expects
        if (sourceUnchanged)
            return overwrite(srcFs, ops, false, isCancelled, progress);
        if (! srcFs.exists(first.source))
            throw new ConcurrentChangeException(first.source + " has gone since it was uploaded in part");
        // what has been written is a mix of two versions that neither side made, so put all of the source as it is now
        // in its place
        progress.accept("Sync: redoing an interrupted upload of " + first.sourceState.relPath + ", as it has changed since");
        long size = srcFs.size(first.source);
        int chunkSize = first.sourceState.chunkSize;
        HashTree hash = srcFs.hashFile(first.source, Optional.empty(), first.sourceState.relPath, synced, size, chunkSize);
        FileState now = new FileState(first.sourceState.relPath, srcFs.getLastModified(first.source), size, hash, chunkSize);
        return overwrite(srcFs, List.of(new CopyOp(false, first.source, first.target, now, first.targetState, 0, size,
                ResumeUploadProps.random(context.crypto))), false, isCancelled, progress);
    }

    /** Uploads op's source as a new file, as it is now if resuming, under the hash of what it read, which is what it
     *  returns */
    private FileState upload(SyncFilesystem srcFs,
                             CopyOp op,
                             boolean resuming,
                             Supplier<Boolean> isCancelled,
                             Consumer<String> progress) throws IOException {
        if (isCancelled.get())
            throw new RuntimeException("Sync cancelled before copying " + op.target);
        FileState source = op.sourceState;
        long size = resuming ? srcFs.size(op.source) : source.size;
        long modtime = resuming ? srcFs.getLastModified(op.source) : source.modificationTime;
        int chunkSize = source.chunkSize;
        DirectorySync.log("COPY from " + op.source + " to " + op.target + " range=[0, " + size + "]");
        HashTreeBuilder sent = new HashTreeBuilder(size, chunkSize);
        // a chunk that was uploaded and hasn't changed since isn't read again, and keeps the hash it was uploaded with
        Supplier<CompletableFuture<HashTree>> readHash = () -> SentHashReader.sentHash(sent, source.hashTree, context.crypto.hasher);
        Function<Long, CompletableFuture<List<Long>>> changedChunks = written ->
                changedChunks(srcFs, op.source, source.hashTree, Math.min(written, FileWrapper.getNumberOfChunks(size, chunkSize)), size, chunkSize);
        Optional<LocalDateTime> res;
        AsyncReader from = size == 0 ? AsyncReader.build(new byte[0]) : srcFs.getBytes(op.source, 0);
        try (AsyncReader fin = new SentHashReader(from, 0, sent, size, chunkSize, context.crypto.hasher)) {
            Optional<Thumbnail> thumbnail = srcFs.getThumbnail(op.source);
            LocalDateTime modified = LocalDateTime.ofInstant(Instant.ofEpochMilli(modtime), ZoneOffset.UTC);
            res = write(op.target, 0, fin, size, Optional.of(source.hashTree), Optional.of(readHash), Optional.of(changedChunks),
                    Optional.of(modified), thumbnail, op.props, isCancelled, progress);
        }
        if (isCancelled.get())
            throw new RuntimeException("Sync cancelled before copying " + op.target);
        HashTree hash = readHash.get().join();
        return new FileState(source.relPath, modtime, size, hash, chunkSize).withModtime(res);
    }

    /** Which of the first n chunks of source, now size long, no longer have the hashes in uploaded */
    private CompletableFuture<List<Long>> changedChunks(SyncFilesystem srcFs, Path source, HashTree uploaded, long n, long size, int chunkSize) {
        boolean onlyChunk = FileWrapper.getNumberOfChunks(size, chunkSize) == 1;
        List<Long> changed = new ArrayList<>();
        try (AsyncReader in = srcFs.getBytes(source, 0)) {
            for (long i = 0; i < n; i++) {
                byte[] chunk = new byte[(int) Math.min(chunkSize, size - i * chunkSize)];
                int read = in.readIntoArray(chunk, 0, chunk.length).join();
                if (read != chunk.length)
                    throw new java.io.EOFException(source + " ended part way through chunk " + i);
                byte[] now = HashTree.chunkHash(chunk, i, chunkSize, onlyChunk, context.crypto.hasher).join();
                int list = (int) (i / 1024), at = (int) (i % 1024);
                boolean same = list < uploaded.level1.size() && at < uploaded.level1.get(list).nChunks() &&
                        Arrays.equals(now, Arrays.copyOfRange(uploaded.level1.get(list).chunkHashes, at * 32, (at + 1) * 32));
                if (! same)
                    changed.add(i);
            }
        } catch (IOException e) {
            return Futures.errored(e);
        }
        return Futures.of(changed);
    }

    @Override
    public void discardCopies() {}

    /** Writes ops, which are all over the one file at their target, from srcFs, cuts the file to the source's size and
     *  gives it the hash of what it read, as one change. That fails with a ConcurrentChangeException, and writes nothing more,
     *  if anyone else changes the file while it is written, or, if checkTarget, if it isn't still the ops' target state.
     */
    private FileState overwrite(SyncFilesystem srcFs,
                                List<CopyOp> ops,
                                boolean checkTarget,
                                Supplier<Boolean> isCancelled,
                                Consumer<String> progress) throws IOException {
        CopyOp first = ops.get(0);
        Path p = first.target;
        FileState source = first.sourceState;
        Optional<FileWrapper> existing = context.getByPath(root.resolve(p)).join();
        if (existing.isEmpty() || existing.get().isDirectory())
            throw new ConcurrentChangeException(p + " is no longer a file");
        FileWrapper f = existing.get();
        if (f.isDirty()) {
            FileWrapper ff = f;
            context.network.synchronizer.applyComplexUpdate(f.owner(), f.signingPair(), (v, c) -> ff.clean(v, c, context.network, context.crypto)
                    .thenApply(r -> r.right)).join();
            f = context.getByPath(root.resolve(p)).join().get();
        }
        FileWrapper start = f;
        HashTreeBuilder sent = new HashTreeBuilder(source.size, source.chunkSize);
        AtomicReference<HashTree> sentHash = new AtomicReference<>();
        LocalDateTime modified = LocalDateTime.ofInstant(Instant.ofEpochMilli(source.modificationTime), ZoneOffset.UTC);
        ProgressConsumer<Long> reporter = SyncFilesystem.perMiB("Uploaded",
                ops.stream().mapToLong(op -> op.diffEnd - op.diffStart).sum(), p.toString(), progress);
        ProgressConsumer<Long> monitor = x -> {
            if (isCancelled.get())
                throw new IllegalStateException("Upload cancelled!");
            reporter.accept(x);
        };
        try {
            context.network.synchronizer.applyComplexUpdate(f.owner(), f.signingPair(), (current, committer) ->
                    start.getUpdated(current, context.network).thenCompose(now -> {
                        if (checkTarget && ! hasState(now, first.targetState))
                            return Futures.errored(new LostWriteRaceException(source.relPath, "it changed elsewhere meanwhile"));
                        return Futures.reduceAll(ops, current, (v, op) -> op.diffStart == op.diffEnd ? Futures.of(v) :
                                        start.getUpdated(v, context.network).thenCompose(us -> {
                                            AsyncReader in;
                                            try {
                                                in = new SentHashReader(srcFs.getBytes(op.source, op.diffStart), op.diffStart,
                                                        sent, source.size, source.chunkSize, context.crypto.hasher);
                                            } catch (IOException e) {
                                                return Futures.errored(e);
                                            }
                                            return us.overwriteSection(v, committer, in, op.diffStart, op.diffEnd, Optional.of(modified),
                                                    context.network, context.crypto, monitor)
                                                    .whenComplete((r, t) -> in.close());
                                        }), (a, b) -> b)
                                .thenCompose(written -> start.getUpdated(written, context.network)
                                        .thenCompose(us -> us.getSize() > source.size ?
                                                us.truncate(written, committer, source.size, context.network, context.crypto) :
                                                Futures.of(written)))
                                .thenCompose(cut -> start.getUpdated(cut, context.network)
                                        .thenCompose(us -> SentHashReader.sentHash(sent, source.hashTree, context.crypto.hasher)
                                                .thenCompose(read -> {
                                                    sentHash.set(read);
                                                    return us.getHashUpdates(read, context.network, context.crypto.hasher);
                                                })
                                                .thenCompose(updates -> FileWrapper.bulkSetSameNameProperties(cut, committer, us.owner(),
                                                        withModified(updates, modified), context.network))));
                    })).join();
        } catch (CompletionException e) {
            Throwable cause = Exceptions.getRootCause(e);
            if (cause instanceof ConcurrentChangeException)
                throw (ConcurrentChangeException) cause;
            // a commit that changes what another has since is refused, and the file's own properties are in every one
            if (lostWriteRace(e))
                throw new LostWriteRaceException(source.relPath, "it changed elsewhere meanwhile");
            throw e;
        }
        return new FileState(source.relPath, source.modificationTime, source.size, sentHash.get(), source.chunkSize)
                .withModtime(Optional.of(modified));
    }

    /** Whether a write failed because someone else wrote to the same file or folder first. A new file changes its
     *  folder, so this is also any other file put in that folder meanwhile, or one put there under its name. */
    public static boolean lostWriteRace(Throwable t) {
        Throwable cause = Exceptions.getRootCause(t);
        return cause instanceof PointerCasException || nameTaken(t) ||
                (cause.getMessage() != null && cause.getMessage().toLowerCase().contains("concurrent modification"));
    }

    /** Whether a new file's write failed because a file of its name was put in its folder meanwhile */
    private static boolean nameTaken(Throwable t) {
        Throwable cause = Exceptions.getRootCause(t);
        return cause instanceof FileExistsException ||
                // linking a new file into its folder, once a file of its name is there
                (cause.getMessage() != null && cause.getMessage().startsWith("Name conflict in target directory"));
    }

    /** Whether a file is still as a scan found it, which an edit since, that drops its hash, or replaces it, isn't */
    private static boolean hasState(FileWrapper f, FileState scanned) {
        FileProperties props = f.getFileProperties();
        return props.size == scanned.size && props.treeHash.map(h -> h.rootHash.equals(scanned.hashTree.rootHash)).orElse(false);
    }

    /** The file's own properties are in the first update, of its first chunk */
    private static List<FileWrapper.PropsUpdate> withModified(List<FileWrapper.PropsUpdate> updates, LocalDateTime modified) {
        if (updates.isEmpty())
            return updates;
        List<FileWrapper.PropsUpdate> res = new ArrayList<>(updates);
        FileWrapper.PropsUpdate first = res.get(0);
        res.set(0, new FileWrapper.PropsUpdate(first.cap, first.meta, first.entryWriter, first.newProps.withModified(modified)));
        return res;
    }

    /** Whether an upload with props has completed, and the file it made has been moved or renamed since, which a
     *  resumed upload, finding all of it there, would link into the folder again
     */
    private boolean uploadedAndMoved(FileWrapper parent, ResumeUploadProps props) {
        return uploaded(parent, props).map(f -> linked(parent, f, props)).orElse(false);
    }

    /** The first chunk an upload with props into parent has written, if it has written one */
    private Optional<FileWrapper> uploaded(FileWrapper parent, ResumeUploadProps props) {
        return context.network.getFile(uploadCap(parent, props).readOnly(), context.username).join();
    }

    private static WritableAbsoluteCapability uploadCap(FileWrapper parent, ResumeUploadProps props) {
        return new WritableAbsoluteCapability(parent.owner(), parent.writer(), props.firstChunkMapKey,
                Optional.of(props.firstChunkBat), props.baseKey, props.writeKey);
    }

    /** Whether the file an upload into parent made is in a folder, parent or one it has been moved to since, so is
     *  complete, rather than written in part and in no folder
     */
    private boolean linked(FileWrapper parent, FileWrapper uploaded, ResumeUploadProps props) {
        Location uploadedTo = uploaded.getPointer().getParentCap().getLocation(parent.owner(), parent.writer());
        if (! Arrays.equals(uploadedTo.getMapKey(), parent.writableFilePointer().getMapKey()))
            return true;
        return parent.getChildrenCapabilities(context.crypto.hasher, context.network).join().stream()
                .anyMatch(c -> Arrays.equals(c.cap.getMapKey(), props.firstChunkMapKey));
    }

    @Override
    public void discardCopy(CopyOp op) {
        // an upload over a file writes into it, and anything else is the file, once some folder has it
        if (op.targetState != null)
            return;
        Path dir = op.target.getParent();
        Optional<FileWrapper> parent = context.getByPath(dir == null ? root : root.resolve(dir)).join();
        if (parent.isEmpty() || ! parent.get().isDirectory())
            return;
        FileWrapper folder = parent.get();
        Optional<FileWrapper> uploaded = uploaded(folder, op.props);
        if (uploaded.isEmpty() || linked(folder, uploaded.get(), op.props))
            return;
        FileProperties props = uploaded.get().getFileProperties();
        int nChunks = (int) Math.max(1, (props.size + props.chunkSize - 1) / props.chunkSize);
        WritableAbsoluteCapability cap = uploadCap(folder, op.props);
        context.network.synchronizer.applyComplexUpdate(folder.owner(), folder.signingPair(),
                (s, c) -> IpfsTransaction.call(folder.owner(), tid -> FileWrapper.deleteFileChunks(op.props.streamSecret, nChunks,
                        cap, folder.signingPair(), tid, context.crypto.hasher, context.network, s, c), context.network.dhtClient)).join();
    }

    @Override
    public AsyncReader getBytes(Path p, long fileOffset) throws IOException {
        Optional<FileWrapper> file = context.getByPath(root.resolve(p)).join();
        if (file.isEmpty())
            throw new IllegalStateException("Couldn't retrieve " + root.resolve(p));
        FileWrapper f = file.get();
        AsyncReader reader = f.getInputStream(context.network, context.crypto, x -> {}).join();
        return reader.seek(fileOffset).join();
    }

    @Override
    public void uploadSubtree(Stream<FileWrapper.FolderUploadProperties> directories) {
        FileWrapper base = context.getByPath(root).join().get();
        Optional<BatId> mirrorBat = base.mirrorBatId();
        // these are new files, so a different one there now was put there since the scan, by someone else, and
        // failing the batch leaves both to the next sync, where skipping would record ours as synced over it
        base.uploadSubtree(directories, mirrorBat, context.network, context.crypto, context.getTransactionService(), x -> Futures.of(false),
                f -> Futures.errored(new FileExistsException(f)), () -> true).join();
    }

    @Override
    public Optional<Thumbnail> getThumbnail(Path p) {
        return Optional.empty();
    }

    @Override
    public HashTree hashFile(Path p, Optional<FileWrapper> meta, String relativePath, SyncState syncedVersions, long fileSize, int chunkSize) {
        FileWrapper f = meta.orElseGet(() -> context.getByPath(root.resolve(p)).join().get());
        FileProperties props = f.getFileProperties();
        // the file knows its own scheme; the caller's is only a guess about what it will be
        // compared against, and this side is the authority
        int fileChunkSize = props.chunkSize;
        if (props.treeHash.isPresent()) {
            FileState synced = syncedVersions.byPath(relativePath);
            HashBranch branch = props.treeHash.get();
            if (synced != null && synced.hashTree.rootHash.equals(branch.rootHash))
                return synced.hashTree;
            if (props.size < 1024L * fileChunkSize)
                return new HashTree(branch.rootHash, branch.level1.map(List::of)
                        .orElseThrow(() -> new IllegalStateException("Invalid hash branch")),
                        Collections.emptyList(),
                        Collections.emptyList(), fileChunkSize);
            Optional<HashTree> stored = storedHash(f);
            if (stored.isPresent())
                return stored.get();
        }

        long size = f.getSize();
        AsyncReader reader = f.getInputStream(context.network, context.crypto, x -> {}).join();
        if (Chunk.usesBlake3(fileChunkSize))
            return blake3Tree(reader, size, fileChunkSize);

        byte[] buf = new byte[4 * 1024];
        int chunkOffset = 0;
        List<byte[]> chunkHashes = new ArrayList<>();
        try {
            MessageDigest chunkHash = MessageDigest.getInstance("SHA-256");

            for (long i = 0; i < size; ) {
                int read = reader.readIntoArray(buf, 0, (int) Math.min(buf.length, size - i)).join();
                chunkOffset += read;
                if (chunkOffset >= fileChunkSize) {
                    int thisChunk = read - chunkOffset + fileChunkSize;
                    chunkHash.update(buf, 0, thisChunk);
                    chunkHashes.add(chunkHash.digest());
                    chunkHash = MessageDigest.getInstance("SHA-256");
                    int leftover = read - thisChunk;
                    if (leftover > 0)
                        chunkHash.update(buf, thisChunk, leftover);
                    chunkOffset = leftover;
                } else
                    chunkHash.update(buf, 0, read);
                i += read;
            }
            if (size == 0 || chunkOffset % fileChunkSize != 0)
                chunkHashes.add(chunkHash.digest());

            return HashTree.build(chunkHashes, fileChunkSize, context.crypto.hasher).join();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    /** The rest of a large file's tree is on every 1024th chunk, which saves downloading the file to hash it. */
    private Optional<HashTree> storedHash(FileWrapper f) {
        FileProperties props = f.getFileProperties();
        try {
            Optional<HashTree> stored = f.getHash(context.network, context.crypto.hasher).join();
            if (stored.isEmpty())
                return Optional.empty();
            return HashTree.verified(stored.get(), props.size, props.chunkSize, context.crypto.hasher).join();
        } catch (Exception e) {
            // a chunk without its part of the tree, so hash the file itself
            LOG.log(Level.FINE, e, () -> "Couldn't read the stored hash of " + f.getName());
            return Optional.empty();
        }
    }

    /** A BLAKE3 chunk's value needs the whole chunk, not a running digest, so read it whole. */
    private HashTree blake3Tree(AsyncReader reader, long size, int chunkSize) {
        List<byte[]> chunkHashes = new ArrayList<>();
        boolean onlyChunk = size <= chunkSize;
        long done = 0;
        do {
            int want = (int) Math.min(chunkSize, size - done);
            byte[] chunk = new byte[want];
            for (int read = 0; read < want; )
                read += reader.readIntoArray(chunk, read, want - read).join();
            chunkHashes.add(HashTree.chunkHash(chunk, chunkHashes.size(), chunkSize, onlyChunk, context.crypto.hasher).join());
            done += want;
        } while (done < size);
        return HashTree.build(chunkHashes, chunkSize, context.crypto.hasher).join();
    }

    @Override
    public long filesCount() throws IOException {
        throw new IllegalStateException("Unimplemented file count.");
    }

    @Override
    public Optional<PublicKeyHash> applyToSubtree(Consumer<FileProps> onFile, Consumer<FileProps> onDir, boolean parallel) {
        unnameable.clear();
        unnameableHashes.clear();
        return applyToSubtree(root, onFile, onDir);
    }

    @Override
    public Set<String> unnameable() {
        return Set.copyOf(unnameable);
    }

    @Override
    public Map<RootHash, Integer> unnameableHashes() {
        return Collections.unmodifiableMap(unnameableHashes);
    }

    private static final Pattern WINDOWS_DEVICE_NAME =
            Pattern.compile("(?i)(CON|PRN|AUX|NUL|COM[0-9\u00b9\u00b2\u00b3]|LPT[0-9\u00b9\u00b2\u00b3]|CONIN\\$|CONOUT\\$)");

    /** Whether Windows can't hold a file of this name: one with a character it reserves, or one it would store under
     *  another name, as it drops a trailing . or space, or one that is a device's, as CON or nul.txt is */
    public static boolean windowsCantHold(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || "<>:\"|?*".indexOf(c) >= 0)
                return true;
        }
        if (name.endsWith(".") || name.endsWith(" "))
            return true;
        int dot = name.indexOf('.');
        String base = (dot < 0 ? name : name.substring(0, dot)).replaceAll(" +$", "");
        return WINDOWS_DEVICE_NAME.matcher(base).matches();
    }

    /** The path of name within dir, or none where this device can't hold a file of that name, as Windows can't of
     *  one with ? or : in it. Such a file can't be synced here, so a walk leaves it out, and the sync says so. */
    public static Optional<Path> pathWithin(Path dir, String name) {
        // Java on Windows makes a path of some names Windows can't hold, such as Song. or CON
        if (dir.getFileSystem().getSeparator().equals("\\") && windowsCantHold(name))
            return Optional.empty();
        try {
            Path p = dir.resolve(name);
            // on Windows a name such as C:x is a path of its own, not one within dir
            return dir.equals(p.getParent()) && p.getFileName().toString().equals(name) ? Optional.of(p) : Optional.empty();
        } catch (InvalidPathException e) {
            return Optional.empty();
        }
    }

    protected Optional<Path> childPath(Path dir, String name) {
        return pathWithin(dir, name);
    }

    /** Counts the contents hash of a file left out for its name, or of each file within a folder left out. A child
     *  that can't be retrieved fails the walk, as one missing would read as a file gone from Drive. */
    private void noteUnnameableHashes(FileWrapper f) {
        if (! f.isDirectory()) {
            f.getFileProperties().treeHash.ifPresent(h -> unnameableHashes.merge(h.rootHash, 1, Integer::sum));
            return;
        }
        for (FileWrapper child : f.getChildren(f.version, context.crypto.hasher, context.network, false).join())
            noteUnnameableHashes(child);
    }

    private Optional<PublicKeyHash> applyToSubtree(Path start, Consumer<FileProps> onFile, Consumer<FileProps> onDir) {
        Optional<FileWrapper> baseDir = context.getByPath(start).join();
        if (baseDir.isEmpty())
            throw new IllegalStateException("Couldn't retrieve Peergos base directory!");
        applyToSubtree(start, baseDir.get(), onFile, onDir);
        return Optional.of(baseDir.get().getLinkPointer().capability.writer);
    }

    private void applyToSubtree(Path basePath, FileWrapper base, Consumer<FileProps> onFile, Consumer<FileProps> onDir) {
        Set<NamedAbsoluteCapability> childCaps = base.getChildrenCapabilities(context.crypto.hasher, context.network).join();
        AtomicLong directChildCount = new AtomicLong(0);
        List<Pair<Path, FileWrapper>> subdirs = Collections.synchronizedList(new ArrayList<>());
        List<FileWrapper> leftOut = Collections.synchronizedList(new ArrayList<>());
        Consumer<Set<FileWrapper>> collector = children -> {
            directChildCount.addAndGet(children.size());
            for (FileWrapper child : children) {
                String name = child.getName();
                if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/") || name.contains("\\")) {
                    LOG.warning("Sync: skipped a file whose name can't be a local file name: " + name);
                    continue;
                }
                Optional<Path> pathHere = childPath(basePath, name);
                if (pathHere.isEmpty()) {
                    String dir = root.relativize(basePath).normalize().toString().replaceAll("\\\\", "/");
                    unnameable.add(dir.isEmpty() ? name : dir + "/" + name);
                    leftOut.add(child);
                    continue;
                }
                Path childPath = pathHere.get();
                FileProps childProps = new FileProps(root.relativize(childPath).normalize().toString().replaceAll("\\\\", "/"),
                        child.getFileProperties().modified.toInstant(ZoneOffset.UTC).toEpochMilli(),
                        child.getSize(), Optional.of(child));
                if (!child.isDirectory()) {
                    onFile.accept(childProps);
                } else {
                    onDir.accept(childProps);
                    subdirs.add(new Pair<>(childPath, child));
                }
            }
        };
        // Partition caps into batches of MAX_CHAMP_GETS so each getChildrenFromCaps call
        // makes exactly one network request, and bound concurrency with the semaphore.
        List<NamedAbsoluteCapability> capList = new ArrayList<>(childCaps);
        List<CompletableFuture<Boolean>> futures = new ArrayList<>();
        for (int i = 0; i < capList.size(); i += MAX_CHAMP_GETS) {
            Set<NamedAbsoluteCapability> batch = new HashSet<>(capList.subList(i, Math.min(i + MAX_CHAMP_GETS, capList.size())));
            try {
                fetchSemaphore.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
            futures.add(base.getChildrenFromCaps(batch, collector, context.crypto.hasher, context.network)
                    .whenComplete((r, e) -> fetchSemaphore.release()));
        }
        Futures.combineAllInOrder(futures).join();
        if (directChildCount.get() != childCaps.size())
            throw new IllegalStateException("Couldn't retrieve all " + childCaps.size() + " children for " + basePath);
        // their contents, which a file renamed to such a name keeps, so the sync keeps it here under its old one
        for (FileWrapper f : leftOut)
            noteUnnameableHashes(f);
        List<CompletableFuture<Void>> subdirFutures = new ArrayList<>();
        for (Pair<Path, FileWrapper> subdir : subdirs)
            subdirFutures.add(CompletableFuture.runAsync(
                    () -> applyToSubtree(subdir.left, subdir.right, onFile, onDir), SUBTREE_TRAVERSER));
        Futures.combineAllInOrder(subdirFutures).join();
    }
}
