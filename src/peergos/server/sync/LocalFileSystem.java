package peergos.server.sync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import peergos.server.crypto.hash.ScryptJava;
import peergos.server.simulation.FileAsyncReader;
import peergos.shared.crypto.hash.Hasher;
import peergos.shared.crypto.hash.PublicKeyHash;
import peergos.shared.user.fs.*;
import peergos.shared.util.ProgressConsumer;
import peergos.shared.util.ArrayOps;
import peergos.shared.util.Pair;
import peergos.shared.util.PathUtil;
import peergos.shared.util.Triple;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class LocalFileSystem extends StagedFileSystem {

    private static final Logger LOG = LoggerFactory.getLogger(LocalFileSystem.class);
    /** Holds files being downloaded until they are complete, so a part written is never synced, moved or edited as a
     *  file of its own
     */
    public static final String PARTIAL_COPIES_DIR = ".peergos-partial-downloads";
    /** A copy over a file larger than this writes only the parts it changes aside, and copies them into the file once
     *  they are all here, instead of a copy of all of the file
     */
    public static final long MIN_DIFF_STAGED_SIZE = 100 * 1024 * 1024;
    private final Hasher hasher;
    private final long minDiffStagedSize;
    private final Path root, base;
    private final boolean hasBackSlashes;

    public LocalFileSystem(Path root, Hasher hasher) {
        this(root, hasher, MIN_DIFF_STAGED_SIZE);
    }

    public LocalFileSystem(Path root, Hasher hasher, long minDiffStagedSize) {
        this.root = root;
        this.base = root.toAbsolutePath().normalize();
        this.hasher = hasher;
        this.minDiffStagedSize = minDiffStagedSize;
        if (! root.toFile().exists())
            throw new IllegalStateException("Dir does not exist: " + root);
        this.hasBackSlashes = ! root.getFileSystem().getSeparator().equals("/");
    }

    @Override
    public long totalSpace() throws IOException {
        try {
            return Files.getFileStore(root).getTotalSpace();
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    @Override
    public long freeSpace() throws IOException {
        try {
            return Files.getFileStore(root).getUsableSpace();
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    @Override
    public String getRoot() {
        return root.toString();
    }

    @Override
    public Path resolve(String p) {
        return PathUtil.getUntrimmed(p);
    }

    private Path contained(Path p) {
        Path full = base.resolve(p).normalize();
        if (p.isAbsolute() || ! full.startsWith(base))
            throw new IllegalStateException("Refusing a path outside the sync folder: " + p);
        return full;
    }

    /** A symlink in the sync folder can lead anywhere, and the names under it can come from someone else */
    private Path local(Path p) {
        Path full = contained(p);
        if (! full.equals(base) && throughSymlink(full.getParent()))
            throw new IllegalStateException("Refusing a path through a symlink in the sync folder: " + p);
        return full;
    }

    /** Whether full, or any folder above it in the sync folder, is a symlink. The sync folder itself may be one. */
    private boolean throughSymlink(Path full) {
        for (Path f = full; ! f.equals(base); f = f.getParent())
            if (Files.isSymbolicLink(f))
                return true;
        return false;
    }

    private Path local(String p) {
        return local(root.getFileSystem().getPath(p));
    }

    @Override
    public boolean exists(Path p) {
        return contained(p).toFile().exists();
    }

    @Override
    public void checkWritable(Path p) throws UnrepresentableNameException {
        if (throughSymlink(contained(p)))
            throw new UnrepresentableNameException("there is a symlink at or above it in the sync folder");
    }

    @Override
    public boolean isOutOfReach(Path p) {
        Path full = contained(p), f = base;
        try {
            for (Path name : base.relativize(full)) {
                f = f.resolve(name);
                BasicFileAttributes attrs = Files.readAttributes(f, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                // what a symlink within the synced folder leads to is found there
                if (attrs.isSymbolicLink())
                    return ! Files.exists(f) || ! f.toRealPath().startsWith(base.toRealPath());
                if (! attrs.isDirectory())
                    // or it can be read again. Windows and macOS also find a file whose path differs in case only.
                    return f.equals(full) && attrs.isRegularFile() && f.toRealPath().toString().endsWith(p.toString());
            }
            return false;
        } catch (NoSuchFileException e) {
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    @Override
    public void mkdirs(Path p) {
        File f = local(p).toFile();
        if (throughSymlink(f.toPath()))
            throw new IllegalStateException("Refusing to use a symlink as a folder: " + p);
        if (f.exists() && f.isDirectory())
            return;
        if (!f.mkdirs() && ! f.exists())
            throw new IllegalStateException("Couldn't create " + local(p));
    }

    @Override
    public boolean canCreate(Path p) {
        Path full = contained(p);
        if (! full.equals(base) && throughSymlink(full.getParent()))
            return false;
        for (Path dir = full.getParent(); dir != null && ! dir.equals(base); dir = dir.getParent())
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS))
                return Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS);
        return true;
    }

    @Override
    public void delete(Path p) {
        p = local(p);
        try {
            if (Files.isDirectory(p)) {
                List<Path> children;
                try (Stream<Path> stream = Files.list(p)) {
                    children = stream.collect(Collectors.toList());
                }
                // A dir we have synced as empty can still contain files we never sync, like the .DS_Store
                // the Finder creates in any dir it displays. Delete those rather than failing.
                if (! children.isEmpty()) {
                    if (! children.stream().allMatch(c -> DirectorySync.IGNORED_FILENAMES.contains(c.getFileName().toString())))
                        throw new IllegalStateException("Trying to delete non empty directory: " + p);
                    for (Path child : children)
                        Files.delete(child);
                }
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        try {
            Files.delete(p);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public Set<String> bulkDeleteFiles(Path dir, java.util.Map<String, FileState> scanned) {
        Set<String> deleted = new java.util.HashSet<>();
        for (java.util.Map.Entry<String, FileState> e : scanned.entrySet()) {
            Path p = dir.resolve(e.getKey());
            Path full = local(p);
            FileState s = e.getValue();
            if (! Files.exists(full, LinkOption.NOFOLLOW_LINKS)) {
                deleted.add(e.getKey());
                continue;
            }
            // a scan keeps the synced version of a file whose contents haven't changed, whatever its modification time
            if (Files.isRegularFile(full, LinkOption.NOFOLLOW_LINKS) && size(p) == s.size && (getLastModified(p) == s.modificationTime ||
                    hashFile(p, Optional.empty(), s.relPath, null, s.size, s.chunkSize).rootHash.equals(s.hashTree.rootHash))) {
                delete(p);
                deleted.add(e.getKey());
            }
        }
        return deleted;
    }

    @Override
    public void moveTo(Path src, Path target) {
        try {
            Files.createDirectories(local(target).getParent());
            Files.move(local(src), local(target));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public long getLastModified(Path p) {
        return local(p).toFile().lastModified();
    }

    @Override
    public void setModificationTime(Path p, long modificationTime) {
        local(p).toFile().setLastModified(modificationTime);
    }

    @Override
    public void setHash(Path p, HashTree hashTree, long fileSize) {}

    @Override
    public void setHashes(List<Triple<String, FileWrapper, HashTree>> toUpdate) {}

    @Override
    public long size(Path p) {
        return local(p).toFile().length();
    }

    @Override
    public void truncate(Path p, long size) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(local(p).toFile(), "rw")) {
            raf.setLength(size);
        }
    }

    @Override
    public Optional<LocalDateTime> setBytes(Path p,
                                            long fileOffset,
                                            AsyncReader fin,
                                            long size,
                                            Optional<HashTree> hash,
                                            Optional<LocalDateTime> modificationTime,
                                            Optional<Thumbnail> thumbnail,
                                            ResumeUploadProps props,
                                            Supplier<Boolean> isCancelled,
                                            Consumer<String> progress) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(local(p).toFile(), "rw")) {
            raf.seek(fileOffset);
            byte[] buf = new byte[4096];
            long done = 0;
            ProgressConsumer<Long> reporter = SyncFilesystem.perMiB("Downloaded", size, p.toString(), progress);
            while (done < size) {
                // a paused or removed pair must stop here too, not just on upload
                if (isCancelled.get())
                    throw new IllegalStateException("Download cancelled!");
                int read = fin.readIntoArray(buf, 0, (int) Math.min(buf.length, size - done)).join();
                if (read <= 0)
                    throw new EOFException("The source of " + p + " ended " + (size - done) + " bytes early");
                raf.write(buf, 0, read);
                done += read;
                reporter.accept((long) read);
            }
            if (modificationTime.isPresent()) {
                long time = modificationTime.get().toInstant(ZoneOffset.UTC).toEpochMilli();
                if (time >= 0) {
                    local(p).toFile().setLastModified(time);
                    return modificationTime;
                } else
                    return Optional.empty();
            }
            return modificationTime;
        }
    }

    @Override
    public AsyncReader getBytes(Path p, long fileOffset) throws IOException {
        FileAsyncReader reader = new FileAsyncReader(local(p).toFile());
        return reader.seek(fileOffset).join();
    }

    private Path partialCopyPath(Path p) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(p.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return PathUtil.get(PARTIAL_COPIES_DIR, ArrayOps.bytesToHex(hash));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    private Path withSuffix(Path partial, String suffix) {
        return partial.resolveSibling(partial.getFileName() + suffix);
    }

    @Override
    protected Path partialCopy(Path p) throws IOException {
        Path partial = partialCopyPath(p);
        Path full = local(partial);
        if (Files.exists(full))
            return partial;
        Path diff = withSuffix(partial, ".diff");
        if (Files.exists(local(diff)))
            return diff;
        Files.createDirectories(full.getParent());
        if (Files.isRegularFile(local(p)) && Files.size(local(p)) > minDiffStagedSize) {
            // the parts the copy changes are written here at their own offsets, leaving the rest unwritten
            Files.newByteChannel(local(diff), Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    StandardOpenOption.SPARSE)).close();
            return diff;
        }
        Path tmp = full.resolveSibling(full.getFileName() + ".tmp");
        if (Files.isRegularFile(local(p)))
            Files.copy(local(p), tmp, StandardCopyOption.REPLACE_EXISTING);
        else
            Files.write(tmp, new byte[0]);
        Files.move(tmp, full, StandardCopyOption.ATOMIC_MOVE);
        return partial;
    }

    private void moveIntoPlace(Path p) throws IOException {
        Path target = local(p);
        Files.createDirectories(target.getParent());
        Files.move(local(partialCopyPath(p)), target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    protected void completeCopy(Path p, List<Pair<Long, Long>> ranges, long size) throws IOException {
        Path partial = partialCopyPath(p);
        Path diff = local(withSuffix(partial, ".diff"));
        if (! Files.exists(diff)) {
            moveIntoPlace(p);
            return;
        }
        // from here the file is part written, so a stop has to be finished from the parts here, with no network needed
        Path applying = local(withSuffix(partial, ".applying"));
        if (! Files.exists(applying))
            Files.createFile(applying);
        Path target = local(p);
        try (FileChannel from = FileChannel.open(diff, StandardOpenOption.READ);
             FileChannel to = FileChannel.open(target, StandardOpenOption.WRITE)) {
            for (Pair<Long, Long> range : ranges) {
                for (long at = range.left; at < range.right; ) {
                    to.position(at);
                    long copied = from.transferTo(at, range.right - at, to);
                    if (copied <= 0)
                        throw new EOFException("The changes to " + p + " end before " + range.right);
                    at += copied;
                }
            }
            if (to.size() > size)
                to.truncate(size);
            to.force(true);
        }
        target.toFile().setLastModified(Files.getLastModifiedTime(diff).toMillis());
        Files.delete(diff);
        Files.delete(applying);
    }

    @Override
    protected boolean completingCopy(Path p) {
        return Files.exists(local(withSuffix(partialCopyPath(p), ".applying")));
    }

    @Override
    protected void discardCopy(Path p) {
        try {
            Files.deleteIfExists(local(withSuffix(partialCopyPath(p), ".diff")));
            Files.deleteIfExists(local(withSuffix(partialCopyPath(p), ".applying")));
            Files.deleteIfExists(local(partialCopyPath(p)));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void discardCopies() {
        Path dir = local(PARTIAL_COPIES_DIR);
        if (! Files.isDirectory(dir))
            return;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.collect(Collectors.toList()))
                Files.delete(f);
            Files.delete(dir);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void uploadSubtree(Stream<FileWrapper.FolderUploadProperties> directories) {
        byte[] buf = new byte[5*1024*1024];
        directories.forEach(folder -> {
            Path dir = local(folder.path());
            mkdirs(folder.path());
            for (FileWrapper.FileUploadProperties file : folder.files) {
                // written aside and moved into place, as an upload to Peergos is only seen once it is complete
                Path target = dir.resolve(file.filename);
                Path partial = local(partialCopyPath(base.relativize(target))).resolveSibling(
                        partialCopyPath(base.relativize(target)).getFileName() + ".upload");
                try (AsyncReader reader = file.fileData.get()) {
                    long written = 0;
                    Files.createDirectories(partial.getParent());
                    try (FileOutputStream fout = new FileOutputStream(partial.toFile())) {
                        while (written < file.length) {
                            int read = reader.readIntoArray(buf, 0, (int) Math.min(buf.length, file.length - written)).join();
                            if (read <= 0)
                                throw new EOFException("The source of " + file.filename + " ended " + (file.length - written) + " bytes early");
                            fout.write(buf, 0, read);
                            written += read;
                        }
                        // more is a change since the scan, which would be uploaded as part of the new version under
                        // the hash of the old one
                        if (reader.readIntoArray(buf, 0, 1).join() > 0)
                            throw new IOException("The source of " + file.filename + " has grown since it was scanned");
                        fout.flush();
                    }
                    if (file.overwriteExisting)
                        Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    else // an atomic move would replace a file there
                        Files.move(partial, target);
                } catch (IOException e) {
                    try {
                        Files.deleteIfExists(partial);
                    } catch (IOException f) {}
                    throw new RuntimeException(e);
                }
            }
        });
    }

    @Override
    public Optional<Thumbnail> getThumbnail(Path p) {
        Path fullPath = local(p);
        try {
            byte[] start = new byte[MimeTypes.HEADER_BYTES_TO_IDENTIFY_MIME_TYPE];
            int read;
            try (InputStream in = Files.newInputStream(fullPath)) {
                read = in.read(start);
            }
            String mimeType = MimeTypes.calculateMimeType(read > 0 ?
                    Arrays.copyOf(start, read) :
                    start,
                    fullPath.getFileName().toString());
            if (mimeType.startsWith("image/"))
                return ThumbnailGenerator.get().generateThumbnail(Files.readAllBytes(fullPath));
            if (mimeType.startsWith("audio/mpeg")) {
                // cover art comes out in Java, the same way an upload gets it
                Mp3CoverImage cover = Mp3CoverImage.extractCoverArt(Files.readAllBytes(fullPath));
                return cover.imageData == null ?
                        Optional.empty() :
                        ThumbnailGenerator.get().generateThumbnail(cover.imageData);
            }
            // Anything else used to end up here, which handed every file in a synced folder to
            // ffmpeg. It is linked into this process, so one of its assertions failing on a file it
            // can't parse takes the whole server down mid sync rather than losing one thumbnail.
            if (mimeType.startsWith("video/"))
                return ThumbnailGenerator.getVideo().generateVideoThumbnail(fullPath.toFile());
        } catch (Exception e) {}
        return Optional.empty();
    }

    @Override
    public HashTree hashFile(Path p, Optional<FileWrapper> meta, String relPath, SyncState syncedVersions, long size, int chunkSize) {
        return ScryptJava.hashFile(local(p), hasher, size, chunkSize);
    }

    @Override
    public long filesCount() throws IOException {
        AtomicLong count = new AtomicLong(0);
        applyToSubtree(root, f -> count.incrementAndGet(), d -> {});
        return count.get();
    }

    @Override
    public Optional<PublicKeyHash> applyToSubtree(Consumer<FileProps> file, Consumer<FileProps> dir, boolean parallel) throws IOException {
        applyToSubtree(root, file, dir);
        return Optional.empty();
    }

    private void applyToSubtree(Path start, Consumer<FileProps> file, Consumer<FileProps> dir) throws IOException {
        try (Stream<Path> stream = Files.list(start)) {
            stream.forEach(c -> {
                BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(c, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (IOException e) {
                    LOG.warn("Could not read attributes for {}: {}", c, e.getMessage());
                    return;
                }
                if (attrs.isSymbolicLink())
                    return;
                if (start.equals(root) && c.getFileName().toString().equals(PARTIAL_COPIES_DIR))
                    return;
                String relPath = root.relativize(start.resolve(c.getFileName())).normalize().toString();
                String canonicalRelPath = hasBackSlashes ? relPath.replaceAll("\\\\", "/") : relPath;
                FileProps props = new FileProps(canonicalRelPath, attrs.lastModifiedTime().toMillis(), attrs.size(), Optional.empty());
                if (attrs.isRegularFile()) {
                    file.accept(props);
                } else if (attrs.isDirectory()) {
                    dir.accept(props);
                    try {
                        applyToSubtree(start.resolve(c.getFileName()), file, dir);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }
            });
        }
    }
}
