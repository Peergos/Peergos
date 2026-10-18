package peergos.server.storage;

import peergos.shared.crypto.asymmetric.SigningDomain;

import peergos.shared.routing.IdentityKeys;
import peergos.server.corenode.IpfsCoreNode;
import peergos.server.corenode.JdbcIpnsAndSocial;
import peergos.server.space.UsageStore;
import peergos.server.storage.auth.*;
import peergos.server.util.Logging;
import peergos.server.util.Threads;
import peergos.shared.MaybeMultihash;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.asymmetric.PublicSigningKey;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.mutable.MutablePointers;
import peergos.shared.mutable.PointerUpdate;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.CommittedWriterData;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.SecureRandom;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.logging.*;
import java.util.stream.*;

/** A local directory implementation of ContentAddressedStorage.
 *
 */
public class FileContentAddressedStorage implements DeletableContentAddressedStorage {

    private volatile IdentityKeys identityKeys = IdentityKeys.INLINE;

    @Override
    public void setIdentityKeys(IdentityKeys keys) {
        this.identityKeys = keys;
    }

    @Override
    public IdentityKeys identityKeys() {
        return identityKeys;
    }
    private static final Logger LOG = Logging.LOG();
    private static final int CID_V1 = 1;
    private final Path root;
    private final TransactionStore transactions;
    private final BlockRequestAuthoriser authoriser;
    private final PartitionStatus partitionStatus;
    private final Hasher hasher;
    private final Cid ourId;
    private final String linkHost;
    private final SecureRandom rnd = new SecureRandom();
    private volatile CoreNode pki;

    public FileContentAddressedStorage(Path root,
                                       Cid ourId,
                                       TransactionStore transactions,
                                       BlockRequestAuthoriser authoriser,
                                       PartitionStatus partitioned,
                                       Hasher hasher) {
        this(root, ourId, transactions, authoriser, partitioned, hasher, "localhost:8000");
    }

    public FileContentAddressedStorage(Path root,
                                       Cid ourId,
                                       TransactionStore transactions,
                                       BlockRequestAuthoriser authoriser,
                                       PartitionStatus partitioned,
                                       Hasher hasher,
                                       String linkHost) {
        this.linkHost = linkHost;
        this.root = root;
        this.ourId = ourId;
        this.transactions = transactions;
        this.authoriser = authoriser;
        this.partitionStatus = partitioned;
        this.hasher = hasher;
        File rootDir = root.toFile();
        if (!rootDir.exists()) {
            final boolean mkdirs = root.toFile().mkdirs();
            if (!mkdirs)
                throw new IllegalStateException("Unable to create directory " + root);
            partitionStatus.complete();
        }
        if (!rootDir.isDirectory())
            throw new IllegalStateException("File store path must be a directory! " + root);
    }

    @Override
    public void setPki(CoreNode pki) {
        this.pki = pki;
    }

    @Override
    public ContentAddressedStorage directToOrigin() {
        return this;
    }

    private boolean userPartitioningComplete() {
        return partitionStatus.isDone();
    }

    @Override
    public void partitionByUser(UsageStore usage,
                                JdbcIpnsAndSocial mutable,
                                PublicKeyHash pkiKey) {
        if (userPartitioningComplete()) {
            LOG.info("Blockstore already partitioned.");
            return;
        }
        new Thread(() -> {
            LOG.info("Partitioning blockstore by user. Please wait...");
            System.out.println("Partitioning blockstore by user. Please wait...");
            List<Triple<Multihash, String, PublicKeyHash>> allTargets = usage.getAllTargets();
            for (Triple<Multihash, String, PublicKeyHash> target : allTargets) {
                moveSubtreeToOwner(target.right, (Cid) target.left, List.of(ourId));
            }
            Map<PublicKeyHash, byte[]> allPointers = mutable.getAllEntries();
            PublicKeyHash pkiOwner = pki.getPublicKeyHash("peergos").join().get();

            allPointers.forEach((writerHash, rawPointer) -> {
                PublicKeyHash owner = writerHash.equals(pkiKey) ? pkiOwner : usage.getOwnerKey(writerHash);
                PublicSigningKey writer = getSigningKey(null, writerHash).join().get();
                byte[] bothHashes = writer.unsignMessage(rawPointer, SigningDomain.POINTER).join();
                PointerUpdate cas = PointerUpdate.fromCbor(CborObject.fromByteArray(bothHashes));
                MaybeMultihash updated = cas.updated;

                if (updated.isPresent())
                    moveSubtreeToOwner(owner, (Cid) updated.get(), List.of(ourId));
            });

            LOG.info("Partitioning blockstore completed.");
            System.out.println("Partitioning blockstore completed.");
            partitionStatus.complete();
        }).start();
    }

    private void moveSubtreeToOwner(PublicKeyHash owner, Cid root, List<Multihash> ourIds) {
        moveLegacyBlockToOwner(owner, root);
        List<Cid> links;
        try {
            links = getLinks(owner, root, ourIds).join();
        } catch (BlockAbsentException absent) {
            // A legacy store being partitioned can be missing blocks, and nothing below one we don't
            // have can be walked. S3BlockStorage.moveSubtreeToOwner tolerates this the same way.
            LOG.info("Skipping absent block while partitioning: " + root);
            return;
        }
        for (Cid link : links) {
            moveSubtreeToOwner(owner, link, ourIds);
        }
    }

    private void moveLegacyBlockToOwner(PublicKeyHash owner, Cid block) {
        if (block.isIdentity())
            return;
        Path oldPath = root.resolve(getLegacyFilePath(block));
        File oldFile = oldPath.toFile();
        if (oldFile.exists()) {
            Path newPath = root.resolve(getFilePath(owner, block));
            newPath.getParent().toFile().mkdirs();
            try {
                Files.move(oldPath, newPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }

    @Override
    public CompletableFuture<Cid> id() {
        return CompletableFuture.completedFuture(ourId);
    }

    @Override
    public CompletableFuture<List<Cid>> ids() {
        return CompletableFuture.completedFuture(List.of(ourId));
    }

    @Override
    public CompletableFuture<String> linkHost(PublicKeyHash owner) {
        return Futures.of(linkHost);
    }

    @Override
    public CompletableFuture<TransactionId> startTransaction(PublicKeyHash owner) {
        return CompletableFuture.completedFuture(transactions.startTransaction(owner));
    }

    @Override
    public CompletableFuture<Boolean> closeTransaction(PublicKeyHash owner, TransactionId tid) {
        transactions.closeTransaction(owner, tid);
        return CompletableFuture.completedFuture(true);
    }

    @Override
    public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner, Cid root, List<ChunkMirrorCap> caps, Optional<Cid> committedRoot) {
        if (! hasBlock(owner, root))
            return Futures.errored(new IllegalStateException("Champ root not present locally: " + root));
        return getChampLookup(owner, root, caps, committedRoot, hasher);
    }

    @Override
    public List<Cid> getOpenTransactionBlocks(PublicKeyHash owner) {
        return transactions.getOpenTransactionBlocks(owner);
    }

    @Override
    public void addToTransaction(PublicKeyHash owner, List<Cid> blocks, TransactionId tid) {
        transactions.addBlocks(new ArrayList<>(blocks), tid, owner);
    }

    @Override
    public void clearOldTransactions(PublicKeyHash owner, long cutoffMillis) {
        transactions.clearOldTransactions(owner, cutoffMillis);
    }

    @Override
    public Set<Cid> startDeleting(String batch, Set<PublicKeyHash> owners, List<Cid> blocks) {
        return transactions.startDeleting(batch, owners, blocks);
    }

    @Override
    public void finishDeleting(String batch) {
        transactions.finishDeleting(batch);
    }

    @Override
    public void markCollecting(PublicKeyHash owner, String gc) {
        transactions.markCollecting(owner, gc);
    }

    @Override
    public void finishCollecting(PublicKeyHash owner, String gc) {
        transactions.finishCollecting(owner, gc);
    }

    @Override
    public CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                            PublicKeyHash writer,
                                            List<byte[]> signedHashes,
                                            List<byte[]> blocks,
                                            TransactionId tid) {
        return put(owner, writer, signedHashes, blocks, false, tid);
    }

    @Override
    public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                               PublicKeyHash writer,
                                               List<byte[]> signatures,
                                               List<byte[]> blocks,
                                               TransactionId tid,
                                               ProgressConsumer<Long> progressConsumer) {
        return put(owner, writer, signatures, blocks, true, tid);
    }

    private CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                             PublicKeyHash writer,
                                             List<byte[]> signatures,
                                             List<byte[]> blocks,
                                             boolean isRaw,
                                             TransactionId tid) {
        String username = owner != null && pki != null ? pki.getUsername(owner).join() : null;
        Cid.Codec codec = isRaw ? Cid.Codec.Raw : Cid.Codec.DagCbor;
        List<Cid> cids = blocks.stream()
                .map(b -> new Cid(CID_V1, codec, Multihash.Type.sha2_256, RAMStorage.hash(b)))
                .toList();
        // Limit batch size to 1000 for fairness across concurrent requests
        for (int i=0; i < cids.size(); i += 1000)
            transactions.addBlocks(new ArrayList<>(cids.subList(i, Math.min(i + 1000, cids.size()))), tid, owner);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {

            List<CompletableFuture<Void>> futures = IntStream.range(0, blocks.size())
                    .mapToObj(i -> CompletableFuture.runAsync(
                            () -> writeBlock(blocks.get(i), cids.get(i), username),
                            executor
                    ))
                    .toList();

            return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                    .thenApply(v -> cids);
        }
    }

    private Path getFilePath(PublicKeyHash owner, Cid h) {
        String key = DirectS3BlockStore.hashToKey(h);
        if (owner == null) { // legacy block lookup
            return PathUtil.get("")
                .resolve(key.substring(key.length() - 3, key.length() - 1))
                .resolve(key + ".data");
        }

        Path path = PathUtil.get("")
                .resolve(pki.getUsername(owner).join())
                .resolve(key.substring(key.length() - 3, key.length() - 1))
                .resolve(key + ".data");
        return path;
    }

    private Path getFilePath(String username, Cid h) {
        String key = DirectS3BlockStore.hashToKey(h);
        if (username == null) { // legacy block lookup
            return PathUtil.get("")
                .resolve(key.substring(key.length() - 3, key.length() - 1))
                .resolve(key + ".data");
        }
        return PathUtil.get("")
                .resolve(username)
                .resolve(key.substring(key.length() - 3, key.length() - 1))
                .resolve(key + ".data");
    }

    private static Path getLegacyFilePath(Cid h) {
        String key = DirectS3BlockStore.hashToKey(h);

        Path path = PathUtil.get("")
                .resolve(key.substring(key.length() - 3, key.length() - 1))
                .resolve(key + ".data");
        return path;
    }

    /**
     * Remove all files stored as part of this FileContentAddressedStorage.
     */
    public void remove() {
        root.toFile().delete();
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, String auth, boolean persistBlock) {
        if (hash.codec == Cid.Codec.Raw)
            throw new IllegalStateException("Need to call getRaw if cid is not cbor!");
        return getRaw(Collections.emptyList(), owner, hash, auth, persistBlock).thenApply(opt -> opt.map(CborObject::fromByteArray));
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
        return get(Collections.emptyList(), owner, hash, bat, id().join(), hasher, false);
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds,
                                                      PublicKeyHash owner,
                                                      Cid hash,
                                                      Optional<BatWithId> bat,
                                                      Cid ourId,
                                                      Hasher h,
                                                      boolean doAuth,
                                                      boolean persistBlock) {
        if (hash.isIdentity())
            return Futures.of(Optional.of(hash.getHash()));
        Path path = getFilePath(owner, hash);
        File file = root.resolve(path).toFile();
        if (! file.exists()) {
            if (userPartitioningComplete())
                return CompletableFuture.completedFuture(Optional.empty());
            file = root.resolve(getLegacyFilePath(hash)).toFile();
            if (! file.exists())
                return CompletableFuture.completedFuture(Optional.empty());
        }
        try (DataInputStream din = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
            byte[] block = Serialize.readFully(din);

            String auth = bat.isEmpty() ? "" :
                    bat.get().bat.generateAuth(hash, ourId, 300, S3Request.currentDatetime(), bat.get().id, h)
                    .thenApply(BlockAuth::encode).join();
            if (doAuth && ! authoriser.allowRead(hash, block, id().join(), auth).join())
                return Futures.errored(new IllegalStateException("Unauthorised!"));
            return CompletableFuture.completedFuture(Optional.of(block));
        } catch (IOException e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
        try {
            if (hash.isIdentity())
                return Futures.of(Optional.of(hash.getHash()));
            Path path = getFilePath(owner, hash);
            File file = root.resolve(path).toFile();
            if (! file.exists()){
                boolean isPartitioned = userPartitioningComplete();
                if (isPartitioned)
                    return CompletableFuture.completedFuture(Optional.empty());
                file = root.resolve(getLegacyFilePath(hash)).toFile();
                if (! file.exists())
                    return CompletableFuture.completedFuture(Optional.empty());
            }
            try (DataInputStream din = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
                byte[] block = Serialize.readFully(din);

                String auth = bat.isEmpty() ? "" :
                        bat.get().bat.generateAuth(hash, ourId, 300, S3Request.currentDatetime(), bat.get().id, hasher)
                                .thenApply(BlockAuth::encode).join();
                if (! authoriser.allowRead(hash, block, id().join(), auth).join())
                    return Futures.errored(new IllegalStateException("Unauthorised!"));
                return CompletableFuture.completedFuture(Optional.of(block));
            }
        } catch (IOException e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, String auth, boolean persistBlock) {
        return getRaw(peerIds, owner, hash, auth, true, persistBlock);
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, String auth, boolean doAuth, boolean persistBlock) {
        try {
            if (hash.isIdentity())
                return Futures.of(Optional.of(hash.getHash()));
            Path path = getFilePath(owner, hash);
            File file = root.resolve(path).toFile();
            if (! file.exists()) {
                boolean isPartitioned = userPartitioningComplete();
                if (isPartitioned)
                    return CompletableFuture.completedFuture(Optional.empty());
                file = root.resolve(getLegacyFilePath(hash)).toFile();
                if (! file.exists())
                    return CompletableFuture.completedFuture(Optional.empty());
            }
            try (DataInputStream din = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
                byte[] block = Serialize.readFully(din);
                if (doAuth && ! authoriser.allowRead(hash, block, id().join(), auth).join())
                    return Futures.errored(new IllegalStateException("Unauthorised!"));
                return CompletableFuture.completedFuture(Optional.of(block));
            }
        } catch (IOException e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    @Override
    public boolean hasBlock(PublicKeyHash owner, Cid hash) {
        Path path = getFilePath(owner, hash);
        File file = root.resolve(path).toFile();
        boolean isPartitioned = userPartitioningComplete();
        boolean exists = file.exists();
        if (isPartitioned) {
            return exists;
        }
        if (exists)
            return true;
        Path legacyFilePath = getLegacyFilePath(hash);
        File legacyFile = root.resolve(legacyFilePath).toFile();
        return legacyFile.exists();
    }

    @Override
    public CompletableFuture<BlockMetadata> getBlockMetadata(PublicKeyHash owner, Cid block) {
        // our own accounting, which has no BAT: refused, it would skip a revocation after an identity change
        return getRaw(Arrays.asList(id().join()), owner, block, Optional.empty(), ourId, hasher, false, true)
                .thenApply(rawOpt -> BlockMetadataStore.extractMetadata(block, rawOpt.get()));
    }

    @Override
    public CompletableFuture<List<Cid>> getLinks(PublicKeyHash owner, Cid root, List<Multihash> peerids) {
        if (root.codec == Cid.Codec.Raw)
            return CompletableFuture.completedFuture(Collections.emptyList());
        return getRaw(peerids, owner, root, Optional.empty(), ourId, hasher, false, false)
                .thenApply(opt -> opt.map(CborObject::fromByteArray))
                .thenApply(opt -> opt
                        .map(cbor -> cbor.links().stream().map(c -> (Cid) c).collect(Collectors.toList()))
                        // A block that isn't here is not a leaf. Returning empty would let the gc
                        // treat its whole subtree as unreachable; absence is signalled instead, which
                        // the gc handles distinctly from a failed read. S3BlockStorage does the same.
                        .orElseThrow(() -> new BlockAbsentException(root))
                );
    }

    private void writeBlock(byte[] data, Cid cid, String username) {
        try {
            Path filePath = getFilePath(username, cid);
            Path target = root.resolve(filePath);
            Path parent = target.getParent();
            File parentDir = parent.toFile();

            if (! parentDir.exists())
                Files.createDirectories(parent);

            for (Path someParent = parent; !someParent.equals(root); someParent = someParent.getParent()) {
                File someParentFile = someParent.toFile();
                if (! someParentFile.canWrite()) {
                    final boolean b = someParentFile.setWritable(true, false);
                    if (!b)
                        throw new IllegalStateException("Could not make " + someParent.toString() + ", ancestor of " + parentDir.toString() + " writable");
                }
            }
            Path tmp = parent.resolve(target.getFileName() + "-" + rnd.nextInt(Integer.MAX_VALUE) + ".tmp");
            Files.write(tmp, data, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AccessDeniedException e) {
                // Windows doesn't replace a file that is open: another call is reading or storing this same block
                boolean stored = Arrays.equals(data, Files.readAllBytes(target));
                tmp.toFile().delete();
                if (! stored)
                    throw e;
            }
        } catch (IOException e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    protected List<Pair<PublicKeyHash, Cid>> getFiles(Optional<PublicKeyHash> owner) {
        List<Pair<PublicKeyHash, Cid>> existing = new ArrayList<>();
        Path base = owner.map(o -> root.resolve(pki.getUsername(o).join())).orElse(root);
        if (! base.toFile().exists())
            return existing;
        getFilesRecursive(base, (o, c) -> existing.add(new Pair<>(o, c)), root);
        return existing;
    }

    @Override
    public CompletableFuture<Optional<Integer>> getSize(PublicKeyHash owner, Multihash h) {
        Path path = getFilePath(owner, (Cid)h);
        File file = root.resolve(path).toFile();
        return CompletableFuture.completedFuture(file.exists() ? Optional.of((int) file.length()) : Optional.empty());
    }

    @Override
    public CompletableFuture<IpnsEntry> getIpnsEntry(Multihash signer) {
        throw new IllegalStateException("Unimplemented!");
    }

    @Override
    public Stream<Pair<PublicKeyHash, Cid>> getAllBlockHashes(boolean useBlockstore) {
        return getFiles(Optional.empty()).stream();
    }

    @Override
    public Stream<Pair<PublicKeyHash, Cid>> getAllBlockHashes(PublicKeyHash owner, boolean useBlockstore) {
        return getFiles(Optional.of(owner)).stream();
    }

    @Override
    public void getAllBlockHashVersions(PublicKeyHash owner, Consumer<List<BlockVersion>> res) {
        res.accept(getAllBlockHashes(owner, false)
                .map(p -> new BlockVersion(p.right, null, true))
                .collect(Collectors.toList()));
    }

    @Override
    public void delete(PublicKeyHash owner, Cid h) {
        Path path = getFilePath(owner, h);
        File file = root.resolve(path).toFile();
        if (file.exists())
            file.delete();
    }

    public void applyToAll(BiConsumer<PublicKeyHash, Cid> processor) {
        getFilesRecursive(root, processor, root);
    }

    public static void getFilesRecursive(Path path, BiConsumer<PublicKeyHash, Cid> accumulator, Path root) {
        File pathFile = path.toFile();
        if (pathFile.isFile()) {
            if (pathFile.getName().endsWith(".data")) {
                String name = pathFile.getName();
                Path fromRoot = path.relativize(root);
                int nameCount = fromRoot.getNameCount();
                PublicKeyHash owner = nameCount > 2 ?
                        PublicKeyHash.fromString(fromRoot.getName(0).toString()) :
                        null;
                accumulator.accept(owner, DirectS3BlockStore.keyToHash(name.substring(0, name.length() - 5)));
            }
            return;
        }
        else if (!  pathFile.isDirectory())
            throw new IllegalStateException("Specified path "+ path +" is not a file or directory");

        String[] filenames = pathFile.list();
        if (filenames == null)
            throw new IllegalStateException("Couldn't retrieve children of directory: " + path);
        for (String filename : filenames) {
            Path child = path.resolve(filename);
            if (child.toFile().isDirectory()) {
                getFilesRecursive(child, accumulator, root);
            } else if (filename.endsWith(".data")) {
                try {
                    String name = child.toFile().getName();
                    Path fromRoot = path.relativize(root);
                    int nameCount = fromRoot.getNameCount();
                    PublicKeyHash owner = nameCount > 2 ?
                            PublicKeyHash.fromString(fromRoot.getName(0).toString()) :
                            null;
                    accumulator.accept(owner, DirectS3BlockStore.keyToHash(name.substring(0, name.length() - 5)));
                } catch (IllegalStateException e) {
                    // ignore files who's name isn't a valid multihash
                    LOG.info("Ignoring file "+ child +" since name is not of form $cid.data");
                }
            }
        }
    }

    public void migrateToOwnerPartitionedStore() {

    }

    @Override
    public CompletableFuture<EncryptedCapability> getSecretLink(SecretLink link) {
        throw new IllegalStateException("Shouldn't get here.");
    }

    @Override
    public CompletableFuture<LinkCounts> getLinkCounts(String owner, LocalDateTime after, BatWithId mirrorBat) {
        throw new IllegalStateException("Shouldn't get here.");
    }

    @Override
    public Optional<BlockCache> getBlockCache() {
        return Optional.empty();
    }

    @Override
    public String toString() {
        return "FileContentAddressedStorage " + root;
    }

    public static void main(String[] a) throws Exception {
        // run this within the .peergos dir
        Path root = Paths.get(".ipfs/blocks");
        Path targetDir = Paths.get("protobuf-blocks");
        if (! targetDir.toFile().mkdir())
            throw new IllegalStateException("Couldn't create target dir!");
        moveProtobufBlocks(root, targetDir);
    }
    public static void moveProtobufBlocks(Path root, Path targetDir) {
        getFilesRecursive(root,
                (Owner, cid) -> {
                    if (cid.codec == Cid.Codec.DagProtobuf) {
                        // move block
                        String filename = DirectS3BlockStore.hashToKey(cid) + ".data";
                        Path path = getLegacyFilePath(cid);
                        try {
                            Files.move(root.resolve(path), targetDir.resolve(filename), StandardCopyOption.REPLACE_EXISTING);
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    }
                },
                root);
    }
}
