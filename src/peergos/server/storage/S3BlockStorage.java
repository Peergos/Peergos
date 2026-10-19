package peergos.server.storage;

import peergos.shared.routing.IdentityKeys;
import com.webauthn4j.data.client.Origin;
import io.netty.handler.ssl.SslClosedEngineException;
import io.prometheus.client.Histogram;
import io.prometheus.client.Counter;
import peergos.server.*;
import peergos.server.corenode.*;
import peergos.server.login.AccountWithStorage;
import peergos.server.login.JdbcAccount;
import peergos.server.space.*;
import peergos.server.sql.*;
import peergos.server.storage.admin.QuotaAdmin;
import peergos.server.storage.auth.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.io.ipfs.bases.Base64;
import peergos.shared.mutable.HttpMutablePointers;
import peergos.shared.mutable.MutablePointers;
import peergos.shared.mutable.MutablePointersProxy;
import peergos.shared.mutable.PointerUpdate;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.Account;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.*;

public class S3BlockStorage implements DeletableContentAddressedStorage {

    private volatile IdentityKeys identityKeys = IdentityKeys.INLINE;

    @Override
    public void setIdentityKeys(IdentityKeys keys) {
        this.identityKeys = keys;
    }

    @Override
    public IdentityKeys identityKeys() {
        return identityKeys;
    }

    private static final Logger LOG = Logger.getGlobal();
    private static final int LIST_PARALLELISM = 64;
    private static final List<String> KEY_FIRST_CHARS;
    static {
        List<String> chars = new ArrayList<>(62);
        for (char c = '0'; c <= '9'; c++) chars.add(String.valueOf(c));
        for (char c = 'A'; c <= 'Z'; c++) chars.add(String.valueOf(c));
        for (char c = 'a'; c <= 'z'; c++) chars.add(String.valueOf(c));
        KEY_FIRST_CHARS = Collections.unmodifiableList(chars);
    }
    private static final List<String> RETRY_S3_CODES = List.of("RequestError","RequestTimeout","Throttling"
            ,"ThrottlingException","RequestLimitExceeded","RequestThrottled","InternalError","ExpiredToken","ExpiredTokenException","SlowDown");
    
    private static final Histogram CborReadTimerLog = Histogram.build()
            .labelNames("filesize")
            .name("cbor_block_read_seconds")
            .help("Time to read a cbor block from immutable storage")
            .exponentialBuckets(0.01, 2, 16)
            .register();
    private static final Histogram RawReadTimerLog = Histogram.build()
            .labelNames("filesize")
            .name("raw_block_read_seconds")
            .help("Time to read a raw block from immutable storage")
            .exponentialBuckets(0.01, 2, 16)
            .register();
    private static final Histogram HeadTimerLog = Histogram.build()
            .labelNames("filesize")
            .name("block_head_seconds")
            .help("Time to get a blocks size from immutable storage")
            .exponentialBuckets(0.01, 2, 16)
            .register();
    private static final Histogram writeTimerLog = Histogram.build()
            .labelNames("filesize")
            .name("s3_block_write_seconds")
            .help("Time to write a block to immutable storage")
            .exponentialBuckets(0.01, 2, 16)
            .register();
    private static final Counter blockHeads = Counter.build()
            .name("s3_block_heads")
            .help("Number of block heads to S3")
            .register();
    private static final Counter blockSize = Counter.build()
            .name("s3_block_size_heads")
            .help("Number of block size head requests to S3")
            .register();
    private static final Counter blockGets = Counter.build()
            .name("s3_block_gets")
            .help("Number of block gets to S3")
            .register();
    private static final Counter blockGetAuths = Counter.build()
            .name("s3_block_get_auths")
            .help("Number of authed block gets to S3")
            .register();
    private static final Counter failedBlockGets = Counter.build()
            .name("s3_block_get_failures")
            .help("Number of failed block gets to S3")
            .register();
    private static final Counter blockPuts = Counter.build()
            .name("s3_block_puts")
            .help("Number of block puts to S3")
            .register();
    private static final Counter blockPutAuths = Counter.build()
            .name("s3_block_put_auths")
            .help("Number of authed block puts to S3")
            .register();
    private static final Histogram blockPutBytes = Histogram.build()
            .labelNames("size")
            .name("s3_block_put_bytes")
            .help("Number of bytes written to S3")
            .exponentialBuckets(0.01, 2, 16)
            .register();
    private static final Counter nonLocalGets = Counter.build()
            .name("p2p_block_gets")
            .help("Number of block gets which fell back to p2p retrieval")
            .register();

    private static final Counter getRateLimited = Counter.build()
            .name("s3_get_rate_limited")
            .help("Number of times we get a http 429 rate limit response during a block get")
            .register();

    private static final Counter rateLimited = Counter.build()
            .name("s3_rate_limited")
            .help("Number of times we get a http 429 rate limit response")
            .register();

    private final Cid id;
    private final List<Cid> ids;
    private final List<Multihash> peerIds;
    private final String region, bucket, folder, host;
    private final List<String> signingHosts, signingFolders;
    private final boolean useHttps;
    private final String accessKeyId, secretKey;
    private final Optional<String> storageClass;
    private final boolean noReads;
    private final BlockStoreProperties props;
    private final String linkHost;
    private final TransactionStore transactions;
    private final BlockRequestAuthoriser authoriser;
    private final BlockMetadataStore blockMetadata;
    private final UsageStore usage;
    private final BlockCache cborCache;
    private final BlockBuffer blockBuffer;
    private final Hasher hasher;
    private final DeletableContentAddressedStorage ipnsHandler;
    private final ContentAddressedStorageProxy p2pHttpFallback;
    private final Optional<S3CborMirror> cborMirror;

    private final LinkedBlockingQueue<Pair<PublicKeyHash, Cid>> blocksToFlush = new LinkedBlockingQueue<>();
    private final ConcurrentHashMap<PublicKeyHash, SlidingWindowCounter> userReadReqRateLimits = new ConcurrentHashMap();
    private final ConcurrentHashMap<PublicKeyHash, SlidingWindowCounter> userReadSizeRateLimits = new ConcurrentHashMap();
    private final SlidingWindowCounter globalReadReqCount;
    private final SlidingWindowCounter globalReadBandwidth;
    private final long maxUserBandwidthPerMinute, maxUserReadRequestsPerMinute;
    private final boolean isVersioned;
    private final Path peergosDir;
    private final PartitionStatus partitionStatus;
    private final boolean partitionComplete;
    private final JdbcBatCave bats;
    private CoreNode pki;
    private static final int MIRROR_PARALLELISM = 30;
    private final Semaphore mirrorSemaphore = new Semaphore(MIRROR_PARALLELISM);
    private final Semaphore mirrorTreeSemaphore = new Semaphore(MIRROR_PARALLELISM);
    private static final int CHAMP_READ_PARALLELISM = 200;
    private final Semaphore champReadSemaphore = new Semaphore(CHAMP_READ_PARALLELISM);
    private final ExecutorService champReadPool = Threads.newBlockingPool();

    public S3BlockStorage(S3Config config,
                          List<Cid> ids,
                          BlockStoreProperties props,
                          String linkHost,
                          TransactionStore transactions,
                          BlockRequestAuthoriser authoriser,
                          JdbcBatCave bats,
                          BlockMetadataStore blockMetadata,
                          UsageStore usage,
                          BlockCache cborCache,
                          BlockBuffer blockBuffer,
                          long maxReadBandwidthPerSecond,
                          long maxReadReqsPerSecond,
                          long maxUserBandwidthPerSecond,
                          long maxUserReadRequestsPerSecond,
                          boolean isVersioned,
                          Path peergosDir,
                          PartitionStatus partitioned,
                          Hasher hasher,
                          DeletableContentAddressedStorage ipnsHandler,
                          ContentAddressedStorageProxy p2pHttpFallback) {
        this(config, ids, props, linkHost, transactions, authoriser, bats, blockMetadata, usage, cborCache, blockBuffer,
                maxReadBandwidthPerSecond, maxReadReqsPerSecond, maxUserBandwidthPerSecond, maxUserReadRequestsPerSecond,
                isVersioned, peergosDir, partitioned, hasher, ipnsHandler, p2pHttpFallback, Optional.empty(), false);
    }

    /**
     * @param cborMirror A second bucket that every cbor block is also written to, and read from first
     * @param backfillCborMirror Copy every existing cbor block into the mirror, in the background
     */
    public S3BlockStorage(S3Config config,
                          List<Cid> ids,
                          BlockStoreProperties props,
                          String linkHost,
                          TransactionStore transactions,
                          BlockRequestAuthoriser authoriser,
                          JdbcBatCave bats,
                          BlockMetadataStore blockMetadata,
                          UsageStore usage,
                          BlockCache cborCache,
                          BlockBuffer blockBuffer,
                          long maxReadBandwidthPerSecond,
                          long maxReadReqsPerSecond,
                          long maxUserBandwidthPerSecond,
                          long maxUserReadRequestsPerSecond,
                          boolean isVersioned,
                          Path peergosDir,
                          PartitionStatus partitioned,
                          Hasher hasher,
                          DeletableContentAddressedStorage ipnsHandler,
                          ContentAddressedStorageProxy p2pHttpFallback,
                          Optional<S3CborMirror> cborMirror,
                          boolean backfillCborMirror) {
        this.ids = ids;
        this.peerIds = ids.stream()
                .map(Cid::bareMultihash)
                .collect(Collectors.toList());
        this.id = ids.get(ids.size() - 1);
        this.region = config.region;
        this.bucket = config.bucket;
        this.host = config.getHost();
        this.useHttps = config.useHttps();
        this.folder = config.folder();
        this.signingHosts = config.signingHosts();
        this.signingFolders = config.signingFolders();
        this.storageClass = config.storageClass;
        this.noReads = storageClass.isPresent() && storageClass.get().equals("GLACIER");
        this.accessKeyId = config.accessKey;
        this.secretKey = config.secretKey;
        LOG.info("Using S3 Block Storage at " + config.regionEndpoint + ", bucket " + config.bucket
                + ", path: " + config.path + ", peerids: "+peerIds);
        this.props = props;
        this.linkHost = linkHost;
        this.transactions = transactions;
        this.authoriser = authoriser;
        this.bats = bats;
        this.blockMetadata = blockMetadata;
        this.usage = usage;
        this.cborCache = cborCache;
        this.blockBuffer = blockBuffer;
        this.hasher = hasher;
        this.ipnsHandler = ipnsHandler;
        this.p2pHttpFallback = p2pHttpFallback;
        globalReadReqCount = new SlidingWindowCounter(60*60, 60*60 * maxReadReqsPerSecond);
        globalReadBandwidth = new SlidingWindowCounter(60*60, 60*60 * maxReadBandwidthPerSecond);
        this.maxUserBandwidthPerMinute = 60 * maxUserBandwidthPerSecond;
        this.maxUserReadRequestsPerMinute = 60 * maxUserReadRequestsPerSecond;
        this.isVersioned = isVersioned;
        this.peergosDir = peergosDir;
        this.partitionStatus = partitioned;
        this.partitionComplete = partitionStatus.isDone();
        this.cborMirror = cborMirror;
        cborMirror.ifPresent(m -> m.startRetries(this::hashToKey));
        if (backfillCborMirror) {
            if (cborMirror.isEmpty())
                throw new IllegalStateException("Cannot backfill a cbor mirror that isn't configured!");
            Thread backfill = new Thread(() -> {
                try {
                    backfillCborMirror();
                } catch (Exception e) {
                    LOG.log(Level.SEVERE, "S3 cbor mirror backfill failed: " + e.getMessage(), e);
                }
            }, "S3-cbor-mirror-backfill");
            backfill.setDaemon(true);
            backfill.start();
        }
        startFlusherThread();
        new Thread(() -> blockBuffer.applyToAll((o, c) -> blocksToFlush.add(new Pair<>(o, c)))).start();
        if (props.directWrites) {
            Thread uploader = new Thread(this::writeS3UploaderPage, "S3-uploader-page");
            uploader.setDaemon(true);
            uploader.start();
        }
    }

    private volatile boolean s3UploaderWritten = false;

    /** Put the page browsers write blocks through in the bucket, replacing an older one */
    private void writeS3UploaderPage() {
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                byte[] existing = null;
                try {
                    existing = getObject(S3Uploader.KEY);
                } catch (Exception missing) {}
                if (! Arrays.equals(existing, S3Uploader.PAGE)) {
                    Map<String, String> extraHeaders = new LinkedHashMap<>();
                    extraHeaders.put("Content-Type", "text/html; charset=utf-8");
                    String sha256 = ArrayOps.bytesToHex(java.security.MessageDigest.getInstance("SHA-256").digest(S3Uploader.PAGE));
                    PresignedUrl put = S3Request.preSignPut(folder + S3Uploader.KEY, S3Uploader.PAGE.length, sha256,
                            Optional.empty(), false, S3AdminRequests.asAwsDate(ZonedDateTime.now()), host, extraHeaders,
                            region, accessKeyId, secretKey, useHttps, hasher).join();
                    HttpUtil.putWithVersion(put, S3Uploader.PAGE);
                    LOG.info("Wrote the S3 uploader page");
                }
                s3UploaderWritten = true;
                return;
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Couldn't write the S3 uploader page, so every browser write to S3 needs a CORS preflight: " + e.getMessage(), e);
                try {
                    Thread.sleep(10_000L << attempt);
                } catch (InterruptedException i) {
                    return;
                }
            }
        }
    }

    private boolean userPartitioningComplete() {
        return partitionStatus.isDone();
    }

    @Override
    public void partitionByUser(UsageStore usage,
                                JdbcIpnsAndSocial mutable,
                                PublicKeyHash pkiKey) {
        partitionByUser(mutable, pkiKey);
    }

    public void partitionByUser(JdbcIpnsAndSocial mutable,
                                PublicKeyHash pkiKey) {
        if (userPartitioningComplete()) {
            LOG.info("S3 blockstore already partitioned");
            return;
        }
        LOG.info("Partitioning S3 blockstore...");
        new Thread(() -> {
            ForkJoinPool partitionPool = new ForkJoinPool(30);
            while (true) {
                try {
                    Path legacyBlockListFile = peergosDir.resolve("legacy-versions.sqlite");
                    if (legacyBlockListFile.toFile().exists())
                        Files.delete(legacyBlockListFile);
                    Path partitionedBlockListFile = peergosDir.resolve("partitioned-versions.sqlite");
                    if (partitionedBlockListFile.toFile().exists())
                        Files.delete(partitionedBlockListFile);
                    SqliteBlockList legacyBlocklist = SqliteBlockList.createBlockListDb(legacyBlockListFile);
                    SqliteBlockList partitionedBlocklist = SqliteBlockList.createBlockListDb(partitionedBlockListFile);
                    // This will only list legacy block versions
                    LOG.info("Listing legacy blocks");
                    getAllBlockHashVersions(null, vs -> legacyBlocklist.addBlocks(vs.stream()
                            .map(v -> new UserBlockVersion(null, v.cid, v.version, v.isLatest))
                            .collect(Collectors.toList())));
                    LOG.info(legacyBlocklist.size() + " legacy blocks remaining");
                    LOG.info("Listing partitioned blocks");
                    applyToAllVersionsParallel("", Optional.empty(), vs -> partitionedBlocklist.addBlocks(vs.stream()
                            .filter(v -> v.username != null)
                            .collect(Collectors.toList())), x -> {});
                    LOG.info(partitionedBlocklist.size() + " partitioned blocks.");
                    List<Triple<Multihash, String, PublicKeyHash>> allTargets = usage.getAllTargets()
                            .stream()
                            .sorted(Comparator.comparing(a -> a.middle))
                            .collect(Collectors.toList());
                    Set<Multihash> doneRoots = new HashSet<>();
                    for (Triple<Multihash, String, PublicKeyHash> target : allTargets) {
                        LOG.info("Partitioning user " + target.middle);
                        moveSubtreeToOwner(target.right, target.middle, (Cid) target.left, List.of(id), legacyBlocklist, partitionedBlocklist, partitionPool);
                        doneRoots.add(target.left);
                    }
                    Map<PublicKeyHash, byte[]> allPointers = mutable.getAllEntries();
                    PublicKeyHash pkiOwner = pki.getPublicKeyHash("peergos").join().get();

                    LOG.info("Partitioning blocks from remaining pointers..");
                    allPointers.forEach((writerHash, rawPointer) -> {
                        PublicSigningKey writer = getSigningKey(null, writerHash).join().get();
                        byte[] bothHashes = writer.unsignMessage(rawPointer, SigningDomain.POINTER).join();
                        PointerUpdate cas = PointerUpdate.fromCbor(CborObject.fromByteArray(bothHashes));
                        MaybeMultihash updated = cas.updated;
                        if (updated.isPresent() && doneRoots.contains(updated.get()))
                            return;
                        PublicKeyHash owner;
                        try {
                            owner = writerHash.equals(pkiKey) ? pkiOwner : usage.getOwnerKey(writerHash);
                        } catch (Exception e) {
                            LOG.warning("Couldn't partition key with unknown owner: " + writerHash);
                            return;
                        }
                        String username = pki.getUsername(owner).join();

                        if (updated.isPresent())
                            moveSubtreeToOwner(owner, username, (Cid) updated.get(), List.of(id), legacyBlocklist, partitionedBlocklist, partitionPool);
                    });
                    LOG.info("S3 blockstore partitioning complete");
                    partitionStatus.complete();
                    return;
                } catch (Exception e) {
                    LOG.log(Level.SEVERE, e, e::getMessage);
                    Threads.sleep(120 * 60_000);
                }
            }
        }).start();
    }

    private void moveSubtreeToOwner(PublicKeyHash owner,
                                    String username,
                                    Cid root,
                                    List<Multihash> ourIds,
                                    SqliteBlockList reachability,
                                    SqliteBlockList partitionedBlocklist,
                                    ForkJoinPool pool) {
        while (pool.getQueuedSubmissionCount() > 100)
            try {Thread.sleep(100);} catch (InterruptedException e) {}
        pool.submit(() -> moveLegacyBlockToOwner(owner, username, root, reachability, partitionedBlocklist));
        try {
            List<Cid> links = getLinks(owner, root, ourIds).join();
            for (Cid link : links) {
                moveSubtreeToOwner(owner, username, link, ourIds, reachability, partitionedBlocklist, pool);
            }
        } catch (Exception e) {
            LOG.log(Level.SEVERE, e, () -> "Error getting links for " + root);
        }
    }

    private void moveLegacyBlockToOwner(PublicKeyHash owner,
                                        String username,
                                        Cid block,
                                        SqliteBlockList legacyBlockList,
                                        SqliteBlockList partitionedBlocklist) {
        if (block.isIdentity())
            return;
        // Unfortunately we have to copy, then delete, then update metadata
        // Check if the copy target already exists first
        boolean alreadyMoved = partitionedBlocklist.hasBlock(username, block);
        boolean legacyPresent = legacyBlockList.hasBlock(null, block);
        String newVersion;
        try {
            if (alreadyMoved) {
                List<String> versions = partitionedBlocklist.getVersions(username, block);
                newVersion = versions.get(versions.size() - 1);
            } else if (legacyPresent) {
                newVersion = copyObject(legacyHashToKey(block), hashToKey(owner, block), hasher);
            } else {
                if (block.equals(Cid.decode("zdpuAy36qRsvJq5Rdqt8YMMjrDfnAw2ETyVqakwaMXupLqR7X"))) {
                    // Ask for a war story
                    byte[] emptyChampRootBlock = {(byte) 0x83, 0x40, 0x40, (byte) 0x80};
                    put(owner, block, emptyChampRootBlock, false);
                    return;
                }

                // check if it is a new block written since the listing
                boolean newlyWrittenBlock = getWithBackoff(() -> hasBlockWithoutBackoff(owner, block, false), 1000);
                if (newlyWrittenBlock)
                    return;
                throw new IllegalStateException("User " + username + " missing block: " + legacyHashToKey(block));
            }
            if (legacyPresent) {
                if (isVersioned) {
                    List<String> versions = legacyBlockList.getVersions(null, block);
                    for (String version : versions) {
                        LOG.info("S3 delete version of s3://" + bucket + "/" + legacyHashToKey(block));
                        delete(null, new BlockVersion(block, version, true));
                    }
                } else {
                    delete(null, block);
                }
            }

            if (! blockMetadata.getAll(owner, List.of(block)).isEmpty()) {
                if (isVersioned)
                    blockMetadata.setVersion(owner, block, newVersion);
            } else // from the bytes, as another owner's row may hold bats of its writer's choosing
                getBlockMetadata(owner, block, peerIds, Optional.empty()).join();
        } catch (Exception e) {
            String msg = e.getMessage();
            // tolerate missing blocks
            if (msg == null || (!msg.contains("NoSuchKey") && !msg.contains("missing block")))
                throw new RuntimeException(e);
            LOG.log(Level.SEVERE, e, e::getMessage);
            LOG.info("S3 partition missing block (user " + username + ") " + block);
        }
    }

    private String copyObject(String sourceKey,
                              String destKey,
                              Hasher h) {
        return getWithBackoff(() -> copyObjectWithoutBackoff(sourceKey, destKey, h));
    }

    private String copyObjectWithoutBackoff(String sourceKey,
                                            String destKey,
                                            Hasher h) {
        PresignedUrl copyUrl = S3Request.preSignCopy(bucket, sourceKey, destKey, S3AdminRequests.asAwsDate(ZonedDateTime.now()), host,
                storageClass, Collections.emptyMap(), region, accessKeyId, secretKey, true, h).join();
        try {
            LOG.info("Copying s3://" + bucket + "/" + sourceKey + " to s3://" + bucket + "/" + destKey);
            Pair<byte[], String> reply = HttpUtil.putWithVersion(copyUrl, new byte[0]);
            String res = new String(reply.left);
            if (! res.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"") ||
                    ! res.contains("<CopyObjectResult") ||
                    ! res.contains("<LastModified>") ||
                    ! res.contains("<ETag>"))
                throw new IllegalStateException(res);
            return reply.right;
        } catch (IOException e) {
            throw new RuntimeException(e);
        } catch (Exception e) {
            boolean rateLimited = isRateLimitedException(e)
                    || isCausedBy(e, RateLimitException.class, SocketTimeoutException.class,
                    SSLException.class, SslClosedEngineException.class,
                    SocketException.class)
                    || isRateLimitedException(e);
            if (rateLimited) {
                throw new RateLimitException();
            }
            throw new RuntimeException(e);
        }
    }

    static boolean isCausedBy(Throwable t, Class<?>... types) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> queue = new ArrayDeque<>();
        queue.add(t);
        while (!queue.isEmpty()) {
            Throwable current = queue.poll();
            if (!visited.add(current))
                continue;
            for (Class<?> type : types)
                if (type.isInstance(current))
                    return true;
            if (current.getCause() != null)
                queue.add(current.getCause());
            queue.addAll(Arrays.asList(current.getSuppressed()));
        }
        return false;
    }

    @Override
    public void setPki(CoreNode pki) {
        this.pki = pki;
        this.blockBuffer.setPki(pki);
        updateMetadataStoreIfEmpty();
    }

    private void startFlusherThread() {
        Thread flusher = new Thread(() -> {
            while (true) {
                try {
                    Pair<PublicKeyHash, Cid> p = blocksToFlush.peek();
                    if (p == null) {
                        Thread.sleep(1_000);
                        continue;
                    }
                    PublicKeyHash owner = p.left;
                    Cid h = p.right;
                    flushConcurrencyLimit.acquireUninterruptibly();
                    flusherPool.submit(() -> getWithBackoff(() -> {
                        try {
                            Optional<byte[]> block = blockBuffer.get(owner, h).join();
                            if (block.isPresent()) {
                                Pair<Cid, BlockMetadata> res = getWithBackoff(() -> put(owner, h, block.get(), true), 1_000);
                                blockBuffer.delete(owner, h);
                            } else {
                                // Block not in buffer: already flushed, nothing to do
                                LOG.info("Block " + h + " not found in buffer during flush, skipping");
                            }
                            return true;
                        } catch (Exception e) {
                            LOG.info("Error flushing block " + h + " " + e.getMessage());
                            try { Thread.sleep(5_000); } catch (InterruptedException ignored) {}
                            blocksToFlush.add(new Pair<>(owner, h));
                            throw new RuntimeException(e);
                        } finally {
                            flushConcurrencyLimit.release();
                        }
                    }));
                    blocksToFlush.poll();
                } catch (Exception e) {
                    LOG.log(Level.INFO, e.getMessage(), e);
                }
            }
        });
        flusher.setDaemon(true);
        flusher.start();
    }

    @Override
    public ContentAddressedStorage directToOrigin() {
        return this;
    }

    private static String legacyHashToKey(Multihash hash) {
        return DirectS3BlockStore.hashToKey(hash);
    }

    private String hashToKey(PublicKeyHash owner, Multihash hash) {
        if (owner == null)
            return legacyHashToKey(hash);
        return ownerToPrefix(owner) + DirectS3BlockStore.hashToKey(hash);
    }

    private Pair<String, Cid> keyToHash(String key) {
        String userAndKey = key.substring(folder.length());
        if (userAndKey.contains("/")) {
            int slash = userAndKey.indexOf("/");
            return new Pair<>(userAndKey.substring(0, slash), DirectS3BlockStore.keyToHash(userAndKey.substring(slash + 1)));
        }
        return new Pair<>(null, DirectS3BlockStore.keyToHash(userAndKey));
    }

    private Pair<PublicKeyHash, Cid> keyToOwnerAndHash(Optional<PublicKeyHash> owner, String key) {
        String path = key.substring(folder.length());
        if (path.contains("/")) {
            int slash = path.indexOf("/");
            Cid hash = DirectS3BlockStore.keyToHash(path.substring(slash + 1));
            if (owner.isPresent())
                return new Pair<>(owner.get(), hash);
            String username = path.substring(0, slash);
            PublicKeyHash parsedOwner = pki.getPublicKeyHash(username).join().get();
            return new Pair<>(parsedOwner, hash);
        }
        // legacy path without owner
        return new Pair<>(null, DirectS3BlockStore.keyToHash(path));
    }

    private final LRUCache<PublicKeyHash, String> ownerToUser = new LRUCache<>(1000);

    private String ownerToPrefix(PublicKeyHash owner) {
        // legacy data all starts with AFK or AFY, usernames start with a lowercase letter
        // We want to be able to efficiently list all legacy blocks
        // Achieve this by listing from B which is after A and before lowercase
        if (owner == null)
            return "";
        String cached = ownerToUser.get(owner);
        if (cached != null)
            return cached + "/";
        String username = null;
        try {
            username = usage.getOwner(owner);
        } catch (Exception e) {
            // owner key not registered as a writer on this server, fall back to the PKI below
        }
        if (username == null) {
            try {
                username = pki.getUsername(owner).join();
            } catch (Exception e) {
                // key not in PKI
            }
        }
        if (username == null || username.isEmpty())
            return "";
        ownerToUser.put(owner, username);
        return username + "/";
    }

    @Override
    public CompletableFuture<BlockStoreProperties> blockStoreProperties() {
        if (! s3UploaderWritten)
            return Futures.of(props);
        // the page outlives its url once it's loaded, so a week, the longest s3 allows, covers any session
        return S3Request.preSignGet(folder + S3Uploader.KEY, Optional.of(7 * 24 * 3600), Optional.empty(),
                        S3AdminRequests.asAwsDate(ZonedDateTime.now()), host, region, Optional.empty(), accessKeyId,
                        secretKey, useHttps, hasher)
                .thenApply(url -> props.withS3Uploader(url.base));
    }

    @Override
    public CompletableFuture<String> linkHost(PublicKeyHash owner) {
        return Futures.of(linkHost);
    }

    private void enforceGlobalRequestRateLimit() {
        if (! globalReadReqCount.allowRequest(1))
            throw new MajorRateLimitException("Rate Limit: Server S3 request limit exceeded. Please try again later");
    }

    private void enforceGlobalBandwidthLimit(long readSize) {
        if (! globalReadBandwidth.allowRequest(readSize))
            throw new MajorRateLimitException("Rate Limit: Server bandwidth limit exceeded. Please try again later");
    }

    private void enforceUserRequestRateLimits(PublicKeyHash owner, long readRequests) {
        if (owner == null) // GC until we move to user partitioned blockstores
            return;
        if (! userReadReqRateLimits.computeIfAbsent(owner, o -> new SlidingWindowCounter(60, maxUserReadRequestsPerMinute))
                .allowRequest(readRequests)) {
            LOG.info("User read request rate limit hit: " + owner);
            throw new MajorRateLimitException("Rate Limit: User request limit exceeded. Please try again later.");
        }
    }

    private void enforceUserBandwidthRateLimits(PublicKeyHash owner, long readSize) {
        if (owner == null) // GC until we move to user partitioned blockstores
            return;
        if (! userReadSizeRateLimits.computeIfAbsent(owner, o -> new SlidingWindowCounter(60, maxUserBandwidthPerMinute))
                .allowRequest(readSize)) {
            LOG.info("User bandwidth rate limit hit: " + owner);
            throw new MajorRateLimitException("Rate Limit: User bandwidth limit exceeded. Please try again later.");
        }
    }

    /** Which of the hosts to sign a block's url for: by its hash, so a block is always fetched from the same one */
    private int signingHost(Cid block) {
        byte[] hash = block.getHash();
        return (hash[hash.length - 1] & 0xff) % signingHosts.size();
    }

    @Override
    public CompletableFuture<List<PresignedUrl>> authReads(PublicKeyHash owner, List<BlockMirrorCap> blocks) {
        if (noReads)
            throw new IllegalStateException("Reads from Glacier are disabled!");
        if (blocks.size() > MAX_BLOCK_AUTHS)
            throw new IllegalStateException("Too many reads to auth!");
        List<PresignedUrl> res = new ArrayList<>();

        if (! blocks.stream().allMatch(c -> c.hash.isRaw()))
            return Futures.errored(new IllegalStateException("Can only auth read for raw blocks, not cbor!"));

        // bulk-fetch all metadata in a single query, then verify BATs concurrently.
        // The bats in a block's metadata come from whoever wrote it, so this lookup is scoped to the
        // owner being read for: a row written under another owner must not be able to authorise here.
        if (partitionComplete && owner == null)
            return Futures.errored(new IllegalStateException("A read has to name the owner of its blocks"));
        List<Cid> hashes = blocks.stream().map(b -> b.hash).collect(Collectors.toList());
        Map<Cid, BlockMetadata> allMeta = blockMetadata.getAll(owner, hashes);
        List<CompletableFuture<BlockMetadata>> auths = blocks.stream()
                .map(b -> {
                    BlockMetadata meta = allMeta.get(b.hash);
                    // a miss reads the owner's own block for its bats
                    CompletableFuture<BlockMetadata> metaFuture = meta != null ?
                            Futures.of(meta) :
                            getBlockMetadata(owner, b.hash, peerIds, Optional.empty());
                    return metaFuture.thenCompose(m -> {
                        CompletableFuture<String> authFuture = b.bat
                                .map(bat -> bat.bat.generateAuth(b.hash, id, 300, S3Request.currentDatetime(), bat.id, hasher)
                                        .thenApply(BlockAuth::encode))
                                .orElseGet(() -> Futures.of(""));
                        return authFuture.thenCompose(auth ->
                                authoriser.allowRead(b.hash, m.batids, id, auth)
                                        .thenApply(allowed -> {
                                            if (!allowed)
                                                throw new IllegalStateException("Unauthorised!");
                                            return m;
                                        }));
                    });
                })
                .collect(Collectors.toList());

        for (BlockMirrorCap block : blocks) {
            // before partitioning, a block without a row for this owner is still at its legacy key
            String s3Key = hashToKey(partitionComplete || allMeta.containsKey(block.hash) ?
                    owner :
                    null, block.hash);
            int h = signingHost(block.hash);
            res.add(S3Request.preSignGet(signingFolders.get(h) + s3Key, Optional.of(600), Optional.empty(), S3AdminRequests.asAwsDate(ZonedDateTime.now()), signingHosts.get(h), region, storageClass, accessKeyId, secretKey, useHttps, hasher).join());
        }
        long byteCount = 0;
        long reqCount = 0;
        for (CompletableFuture<BlockMetadata> fut : auths) {
            BlockMetadata m = fut.join();// Any invalids BATs will cause this to throw
            byteCount += m.size;
            reqCount++;
        }
        Optional<BatId> mirrorBat = auths.stream()
                .flatMap(f -> f.join().batids.stream().filter(b -> !b.isInline()))
                .findFirst();
        if (mirrorBat.isPresent()) {
            String username = bats.getOwner(mirrorBat.get());
            PublicKeyHash verifiedOwner = usage.getOwnerKey(username);
            // check rate limits
            enforceGlobalRequestRateLimit();
            enforceGlobalBandwidthLimit(byteCount);
            enforceUserRequestRateLimits(verifiedOwner, reqCount);
            enforceUserBandwidthRateLimits(verifiedOwner, byteCount);
        }
        for (int i=0; i < blocks.size(); i++)
            blockGetAuths.inc();
        return Futures.of(res);
    }

    @Override
    public CompletableFuture<List<PresignedUrl>> authWrites(PublicKeyHash owner,
                                                            PublicKeyHash writerHash,
                                                            List<byte[]> signedHashes,
                                                            List<Integer> blockSizes,
                                                            List<List<BatId>> batIds,
                                                            boolean isRaw,
                                                            TransactionId tid) {
        try {
            if (signedHashes.size() > MAX_BLOCK_AUTHS)
                throw new IllegalStateException("Too many writes to auth!");
            if (blockSizes.size() != signedHashes.size())
                throw new IllegalStateException("Number of sizes doesn't match number of signed hashes!");
            if (blockSizes.size() != batIds.size())
                throw new IllegalStateException("Number of sizes doesn't match number of bats!");
            PublicSigningKey writer = getSigningKey(owner, writerHash).get().get();
            List<Pair<Cid, BlockMetadata>> blockProps = new ArrayList<>();
            for (int i=0; i < signedHashes.size(); i++) {
                Cid.Codec codec = isRaw ? Cid.Codec.Raw : Cid.Codec.DagCbor;
                if (! isRaw)
                    throw new IllegalStateException("Only raw blocks can be pre-authed for writes");
                Cid cid = new Cid(1, codec, Multihash.Type.sha2_256, writer.unsignMessage(signedHashes.get(i), SigningDomain.BLOCK).join());
                blockProps.add(new Pair<>(cid, new BlockMetadata(blockSizes.get(i), Collections.emptyList(), batIds.get(i))));
            }
            return Futures.of(preSignPuts(owner, blockProps, isRaw, tid));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** The v2 auth call: one signature over the ordered hashes, instead of one signature per block.
     *
     *  The hashes are sent explicitly here because the signature is no longer carrying them, so they
     *  have to be checked against what the writer actually signed before any url is issued.
     */
    @Override
    public CompletableFuture<List<PresignedUrl>> authWrites(PublicKeyHash owner,
                                                            PublicKeyHash writerHash,
                                                            BlockWriteAuth auth,
                                                            boolean isRaw,
                                                            TransactionId tid) {
        try {
            if (auth.hashes.size() > MAX_BLOCK_AUTHS)
                throw new IllegalStateException("Too many writes to auth!");
            if (! isRaw)
                throw new IllegalStateException("Only raw blocks can be pre-authed for writes");
            PublicSigningKey writer = getSigningKey(owner, writerHash).get().get();
            byte[] expected = BlockWriteAuth.payload(owner, auth.hashes, hasher).join();
            byte[] signed = writer.unsignMessage(auth.signature, SigningDomain.BLOCK_WRITE_AUTH).join();
            if (! Arrays.equals(signed, expected))
                throw new IllegalStateException("Invalid signature for block write auth!");
            List<Pair<Cid, BlockMetadata>> blockProps = new ArrayList<>();
            for (int i = 0; i < auth.hashes.size(); i++)
                blockProps.add(new Pair<>(auth.hashes.get(i),
                        new BlockMetadata(auth.sizes.get(i).intValue(), Collections.emptyList(), auth.batIds.get(i))));
            return Futures.of(preSignPuts(owner, blockProps, isRaw, tid));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private List<PresignedUrl> preSignPuts(PublicKeyHash owner,
                                           List<Pair<Cid, BlockMetadata>> blockProps,
                                           boolean isRaw,
                                           TransactionId tid) {
        List<PresignedUrl> res = new ArrayList<>();
        for (Pair<Cid, BlockMetadata> props : blockProps) {
            if (props.left.type != Multihash.Type.sha2_256)
                throw new IllegalStateException("Can only pre-auth writes of sha256 hashed blocks!");
            transactions.addBlock(props.left, tid, owner);
            String s3Key = hashToKey(owner, props.left);
            String contentSha256 = ArrayOps.bytesToHex(props.left.getHash());
            Map<String, String> extraHeaders = new LinkedHashMap<>();
            extraHeaders.put("Content-Type", "application/octet-stream");
            int h = signingHost(props.left);
            res.add(S3Request.preSignPut(signingFolders.get(h) + s3Key, props.right.size, contentSha256, storageClass, false,
                    S3AdminRequests.asAwsDate(ZonedDateTime.now()), signingHosts.get(h), extraHeaders, region, accessKeyId, secretKey, useHttps, hasher).join());
            blockPutAuths.inc();
            if (isRaw)
                blockMetadata.put(owner, props.left, null, props.right);
        }
        return res;
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid object, Optional<BatWithId> bat) {
        return pki.getStorageProviders(owner)
                .thenCompose(ids -> getRaw(ids, owner, object, bat, id, hasher, true))
                .thenApply(opt -> opt.map(CborObject::fromByteArray));
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, String auth, boolean persistBlock) {
        if (hash.isRaw())
            throw new IllegalStateException("Need to call getRaw if cid is not cbor!");
        return getRaw(peerIds, owner, hash, auth, persistBlock).thenApply(opt -> opt.map(CborObject::fromByteArray));
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(List<Multihash> peerIds,
                                                       PublicKeyHash owner,
                                                       Cid hash,
                                                       Optional<BatWithId> bat,
                                                       Cid ourId,
                                                       Hasher h,
                                                       boolean persistBlock) {
        return getRaw(peerIds, owner, hash, bat, ourId, h, persistBlock).thenApply(opt -> opt.map(CborObject::fromByteArray));
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid object, Optional<BatWithId> bat) {
        return pki.getStorageProviders(owner).thenCompose(ids -> getRaw(ids, owner, object, bat, id, hasher, true));
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, Optional<BatWithId> bat, Cid ourId, Hasher h, boolean persistBlock) {
        return getRaw(peerIds, owner, hash, bat, ourId, h, true, persistBlock);
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, Optional<BatWithId> bat, Cid ourId, Hasher h, boolean doAuth, boolean persistBlock) {
        if (hash.isIdentity())
            return Futures.of(Optional.of(hash.getHash()));
        if (noReads) {
            if (peerIds.stream().anyMatch(p -> ids.stream().anyMatch(us -> us.bareMultihash().equals(p.bareMultihash()))))
                throw new IllegalStateException("Reads from Glacier are disabled!");
            return p2pHttpFallback.getRaw(peerIds.get(0), owner, hash, bat).thenApply(res -> {
                if (res.isPresent() && persistBlock) {
                    if (hash.isRaw())
                        putRaw(owner, owner, new byte[0], res.get(), new TransactionId(""), x -> {});
                    else
                        put(owner, owner, new byte[0], res.get(), new TransactionId(""));
                }
                return res;
            });
        }
        return getRaw(peerIds, owner, hash, Optional.empty(), doAuth, bat, persistBlock)
                .thenApply(p -> p.map(v -> v.left));
    }

    public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, List<Multihash> peerIds, Cid hash, Optional<BatWithId> bat, Cid ourId, Hasher h, boolean persistBlock) {
        if (hash.isIdentity())
            return Futures.of(Optional.of(hash.getHash()));
        if (noReads) {
            if (peerIds.stream().anyMatch(p -> ids.stream().anyMatch(us -> us.bareMultihash().equals(p.bareMultihash()))))
                throw new IllegalStateException("Reads from Glacier are disabled!");
            return p2pHttpFallback.getRaw(peerIds.get(0), owner, hash, bat);
        }
        return getRaw(peerIds, owner, hash, Optional.empty(), true, bat, persistBlock)
                .thenApply(p -> p.map(v -> v.left));
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds,
                                                      PublicKeyHash owner,
                                                      Cid hash,
                                                      String auth,
                                                      boolean doAuth,
                                                      boolean persistBlock) {
        throw new IllegalStateException("Unimplemented!");
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(List<Multihash> peerIds, PublicKeyHash owner, Cid hash, String auth, boolean persistBlock) {
        throw new IllegalStateException("Unimplemented!");
    }

    /** Get raw block data and version
     *
     * @param hash
     * @param range
     * @param enforceAuth
     * @param bat
     * @return
     */
    private CompletableFuture<Optional<Pair<byte[], String>>> getRaw(List<Multihash> peerIds,
                                                                     PublicKeyHash owner,
                                                                     Cid hash,
                                                                     Optional<Pair<Integer, Integer>> range,
                                                                     boolean enforceAuth,
                                                                     Optional<BatWithId> bat,
                                                                     boolean persistP2pBlock) {
        if (hash.isIdentity())
            return Futures.of(Optional.of(new Pair<>(hash.getHash(), null)));
        if (noReads) {
            return p2pHttpFallback.getRaw(peerIds.get(0), owner, hash, bat).thenApply(res -> {
                if (res.isPresent() && persistP2pBlock) {
                    if (hash.isRaw())
                        putRaw(owner, owner, new byte[0], res.get(), new TransactionId(""), x -> {});
                    else
                        put(owner, owner, new byte[0], res.get(), new TransactionId(""));
                }
                if (res.isPresent() && enforceAuth && ! authoriser.allowRead(hash, res.get(), id, generateAuth(hash, bat, id, hasher)).join())
                    throw new IllegalStateException("Unauthorised!");
                return res.map(b -> new Pair<>(range.map(r -> Arrays.copyOfRange(b, r.left, r.right)).orElse(b), null));
            });
        }
        if (! hash.isRaw()) {
            Optional<byte[]> cached = cborCache.get(hash).join();
            if (cached.isPresent()) {
                if (enforceAuth && ! authoriser.allowRead(hash, cached.get(), id, generateAuth(hash, bat, id, hasher)).join())
                    throw new IllegalStateException("Unauthorised!");
                return Futures.of(Optional.of(new Pair<>(cached.get(), null)));
            }
        }
        return getStored(peerIds, owner, hash, range, enforceAuth, bat, persistP2pBlock);
    }

    /** From the block buffer or S3, not the cbor cache: a gc doesn't clear the cache, so it can hold a deleted block */
    private CompletableFuture<Optional<Pair<byte[], String>>> getStored(List<Multihash> peerIds,
                                                                        PublicKeyHash owner,
                                                                        Cid hash,
                                                                        Optional<Pair<Integer, Integer>> range,
                                                                        boolean enforceAuth,
                                                                        Optional<BatWithId> bat,
                                                                        boolean persistP2pBlock) {
        Optional<byte[]> buffered = blockBuffer.get(owner, hash).join();
        if (buffered.isPresent()) {
            if (enforceAuth && ! authoriser.allowRead(hash, buffered.get(), id, generateAuth(hash, bat, id, hasher)).join())
                    throw new IllegalStateException("Unauthorised!");
                return Futures.of(Optional.of(new Pair<>(buffered.get(), null)));
        }
        return getWithBackoff(() -> getRawWithoutBackoff(peerIds, owner, hash, range, enforceAuth, bat, persistP2pBlock, false))
                .thenApply(res -> {
                    if (hash.isRaw())
                        return res;
                    if (res.isPresent())
                        cborCache.put(hash, res.get().left);
                    return res;
                });
    }

    /** Copy every cbor block that the mirror doesn't already have into it. Blocks written during the
     *  backfill are already written to both stores.
     */
    public void backfillCborMirror() {
        S3CborMirror mirror = cborMirror.get();
        LOG.info("Backfilling " + mirror + " from " + this);
        long t0 = System.currentTimeMillis();
        AtomicLong checked = new AtomicLong(0), copied = new AtomicLong(0), failed = new AtomicLong(0);
        Semaphore inFlight = new Semaphore(MIRROR_PARALLELISM);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            applyToAllVersionsParallel("", Optional.empty(), versions -> {
                for (UserBlockVersion v : versions) {
                    if (! v.isLatest || v.cid.isRaw())
                        continue;
                    String key = (v.username == null ? "" : v.username + "/") + DirectS3BlockStore.hashToKey(v.cid);
                    inFlight.acquireUninterruptibly();
                    pool.submit(() -> {
                        try {
                            if (! S3CborMirror.withBackoff(() -> mirror.has(key))) {
                                byte[] block = S3CborMirror.withBackoff(() -> getObject(key));
                                S3CborMirror.withBackoff(() -> {mirror.put(key, v.cid, block); return true;});
                                copied.incrementAndGet();
                            }
                        } catch (Exception e) {
                            failed.incrementAndGet();
                            LOG.log(Level.WARNING, "Couldn't backfill S3 cbor mirror with " + key, e);
                        } finally {
                            inFlight.release();
                            long done = checked.incrementAndGet();
                            if (done % 10_000 == 0)
                                LOG.info("S3 cbor mirror backfill: checked " + String.format("%,d", done)
                                        + " cbor blocks, copied " + String.format("%,d", copied.get()));
                        }
                    });
                }
            }, x -> {});
        }
        LOG.info("S3 cbor mirror backfill finished in " + (System.currentTimeMillis() - t0) / 1000 + "s: checked "
                + String.format("%,d", checked.get()) + " cbor blocks, copied " + String.format("%,d", copied.get())
                + (failed.get() > 0 ? ", " + String.format("%,d", failed.get()) + " FAILED, re-run the backfill" : ""));
    }

    private byte[] getObject(String key) {
        PresignedUrl getUrl = S3Request.preSignGet(folder + key, Optional.of(600), Optional.empty(),
                S3AdminRequests.asAwsDate(ZonedDateTime.now()), host, region, storageClass, accessKeyId, secretKey, useHttps, hasher).join();
        try {
            return HttpUtil.getWithVersion(getUrl).left;
        } catch (Exception e) {
            if (S3CborMirror.isRateLimited(e))
                throw new RateLimitException();
            throw new RuntimeException(e);
        }
    }

    public static Throwable getRootCause(Throwable t) {
        Throwable cause = t.getCause();
        if (t instanceof CompletionException)
            return getRootCause(cause);
        if (t instanceof ExecutionException)
            return getRootCause(cause);
        if (t instanceof RuntimeException && cause != null && cause != t)
            return getRootCause(cause);
        return t;
    }

    private CompletableFuture<Optional<Pair<byte[], String>>> getRawWithoutBackoff(List<Multihash> peerIds,
                                                                                   PublicKeyHash owner,
                                                                                   Cid hash,
                                                                                   Optional<Pair<Integer, Integer>> range,
                                                                                   boolean enforceAuth,
                                                                                   Optional<BatWithId> bat,
                                                                                   boolean persistP2pBlock,
                                                                                   boolean useLegacyPath) {
        enforceGlobalRequestRateLimit();
        enforceUserRequestRateLimits(owner, 1);

        String key = useLegacyPath ? legacyHashToKey(hash) : hashToKey(owner, hash);
        // The mirror can't give us the main store's version, so a versioned store only uses it once the version is recorded
        boolean useCborMirror = cborMirror.isPresent() && ! hash.isRaw() && ! useLegacyPath
                && (! isVersioned || ! blockMetadata.getAll(owner, List.of(hash)).isEmpty());
        if (useCborMirror) {
            Optional<byte[]> mirrored = cborMirror.get().get(key, range);
            if (mirrored.isPresent()) {
                byte[] block = mirrored.get();
                enforceUserBandwidthRateLimits(owner, block.length);
                enforceGlobalBandwidthLimit(block.length);
                if (enforceAuth && ! authoriser.allowRead(hash, block, id, generateAuth(hash, bat, id, hasher)).join())
                    throw new IllegalStateException("Unauthorised!");
                if (range.isEmpty() && ! isVersioned)
                    blockMetadata.put(owner, hash, null, block);
                return Futures.of(Optional.of(new Pair<>(block, null)));
            }
        }

        String path = folder + key;
        PresignedUrl getUrl = S3Request.preSignGet(path, Optional.of(600), range,
                S3AdminRequests.asAwsDate(ZonedDateTime.now()), host, region, storageClass, accessKeyId, secretKey, useHttps, hasher).join();
        Histogram.Timer readTimer = hash.isRaw() ?
                RawReadTimerLog.labels("read").startTimer() :
                CborReadTimerLog.labels("read").startTimer();
        try {
            Pair<byte[], String> blockAndVersion = HttpUtil.getWithVersion(getUrl);
            blockGets.inc();
            enforceUserBandwidthRateLimits(owner, blockAndVersion.left.length);
            enforceGlobalBandwidthLimit(blockAndVersion.left.length);
            // validate auth, unless this is an internal query
            if (enforceAuth && ! authoriser.allowRead(hash, blockAndVersion.left, id, generateAuth(hash, bat, id, hasher)).join())
                throw new IllegalStateException("Unauthorised!");
            if (range.isEmpty())
                blockMetadata.put(owner, hash, blockAndVersion.right, blockAndVersion.left);
            if (useCborMirror && range.isEmpty())
                cborMirror.get().repair(owner, hash, key, blockAndVersion.left);
            return Futures.of(Optional.of(blockAndVersion));
        } catch (Exception e) {
            String msg = e.getMessage();
            Throwable cause = getRootCause(e);
            boolean rateLimited = cause instanceof RateLimitException
                    || cause instanceof SocketTimeoutException
                    || cause instanceof SSLException
                    || cause instanceof SocketException
                    || isRateLimitedException(e);
            if (rateLimited) {
                getRateLimited.inc();
                S3BlockStorage.rateLimited.inc();
                LOG.info("S3 rate limited reading " + path + " for " + owner + ": " + cause
                        + Arrays.stream(cause.getSuppressed()).map(s -> " " + s.getMessage()).collect(Collectors.joining()));
                throw new RateLimitException();
            }

            boolean notFound = cause instanceof FileNotFoundException || (msg != null && msg.contains("<Code>NoSuchKey</Code>"));
            if (! notFound) {
                LOG.warning("S3 error reading " + path);
                LOG.log(Level.WARNING, msg, e);
            } else {
                if (! useLegacyPath)
                    return getRawWithoutBackoff(peerIds, owner, hash, range, enforceAuth, bat, persistP2pBlock, true);
            }
            failedBlockGets.inc();

            if (peerIds.stream().map(Multihash::bareMultihash).anyMatch(this.peerIds::contains)) {
                // This is the owner's home server, we should have the block!
                // Absence and failure have to be distinguishable here: a user can publish a pointer to a
                // block they never uploaded, so a 404 must not be reported as a failed read, or garbage
                // collection can be stopped at will. Every other error is a failed read, and reporting
                // one as absence would let the gc collect a subtree it simply could not walk.
                // Both messages keep their original wording, and neither wraps a cause, because callers
                // match on the message and on the root cause. The exception type is what now separates
                // a block we do not have from one we could not read; the cause is logged above instead.
                if (! notFound) {
                    LOG.log(Level.SEVERE, cause, cause::getMessage);
                    throw new IllegalStateException("Missing block " + hash);
                }
                LOG.log(Level.SEVERE, "Missing block for " + owner + " - " + hash);
                throw new BlockAbsentException("Missing block " + hash);
            }

            nonLocalGets.inc();
            return p2pHttpFallback.getRaw(peerIds.get(0), owner, hash, bat)
                    .thenApply(res -> {
                        if (res.isPresent() && persistP2pBlock) {
                            if (hash.isRaw())
                                putRaw(owner, owner, new byte[0], res.get(), new TransactionId(""), x -> {});
                            else
                                put(owner, owner, new byte[0], res.get(), new TransactionId(""));
                        }
                        return res;
                    })
                    .thenApply(dopt -> dopt.map(b -> new Pair<>(b, null)));
        } finally {
            readTimer.observeDuration();
        }
    }

    @Override
    public boolean hasBlock(PublicKeyHash owner, Cid hash) {
        if (blockBuffer.hasBlock(owner, hash))
            return true;
        // not from the cbor cache, which a gc doesn't clear
        if (owner != null && blockMetadata.unrecorded(owner, List.of(hash)).isEmpty())
            return true;
        return getWithBackoff(() -> hasBlockWithoutBackoff(owner, hash, false));
    }

    public boolean hasBlockWithoutBackoff(PublicKeyHash owner, Cid hash, boolean useLegacyPath) {
        try {
            String key;
            try {
                key = (useLegacyPath ? legacyHashToKey(hash) : hashToKey(owner, hash));
            } catch (Exception e) {
                return false;
            }
            PresignedUrl headUrl = S3Request.preSignHead(folder + key, Optional.of(60),
                    S3AdminRequests.asAwsDate(ZonedDateTime.now()), host, region, storageClass, accessKeyId, secretKey, useHttps, hasher).join();
            Map<String, List<String>> headRes = HttpUtil.head(headUrl);
            blockHeads.inc();
            return true;
        } catch (FileNotFoundException e) {
            if (! useLegacyPath && ! userPartitioningComplete())
                return hasBlockWithoutBackoff(owner, hash, true);
            return false;
        } catch (Exception e) {
            Throwable cause = getRootCause(e);
            String msg = cause.getMessage();
            if (msg == null && ! (cause instanceof FileNotFoundException)) {
                LOG.info("Error checking for " + hash + ": " + e);
                return false;
            }
            boolean rateLimited = isRateLimitedException(cause);
            if (rateLimited) {
                S3BlockStorage.rateLimited.inc();
                throw new RateLimitException();
            }
            boolean notFound = cause instanceof FileNotFoundException || msg.contains("<Code>NoSuchKey</Code>");
            if (! notFound) {
                LOG.warning("S3 error reading " + hash);
                LOG.log(Level.WARNING, msg, e);
            }
            return false;
        }
    }

    public static boolean isRateLimitedException(Throwable e) {
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        if (msg.contains("Connection reset"))
            return true;
        int startIndex = msg.indexOf("<Code>");
        int endIndex = msg.indexOf("</Code>");
        if (startIndex >=0 && endIndex >=0 && startIndex < endIndex) {
            String code = msg.substring(startIndex + 6, endIndex).trim();
            return RETRY_S3_CODES.contains(code);
        } else {
            return e instanceof ConnectException;
        }
    }

    private BlockMetadata checkAndAddBlock(PublicKeyHash owner, Cid expected, byte[] raw) {
        Cid res = hasher.hash(raw, expected.isRaw()).join();
        if (! res.equals(expected))
            throw new IllegalStateException("Received block with incorrect hash!");
        return getWithBackoff(() -> put(owner, expected, raw, false)).right;
    }

    private List<BlockMetadata> bulkGetBlocks(List<Multihash> peers,
                                              String username,
                                              PublicKeyHash owner,
                                              List<Cid> hashes,
                                              Optional<BatWithId> mirrorBat,
                                              TransactionId tid,
                                              AtomicLong skippedCount,
                                              AtomicLong retrievalCount,
                                              AtomicLong retrievalSize) {
        // Before the presence check, so gc can't delete a block we've decided to reuse
        transactions.addBlocks(new ArrayList<>(hashes), tid, owner);
        Set<Cid> unrecorded = new HashSet<>(blockMetadata.unrecorded(owner, hashes));
        Map<Cid, BlockMetadata> present = blockMetadata.getAll(owner, hashes.stream().filter(h -> ! unrecorded.contains(h)).toList());
        long original = skippedCount.get();
        if (original/100 != (original + present.size())/100) {
            long skipped = (original + present.size())/100 * 100;
            LOG.info("User " + username + ": skipped " + String.format("%,d", skipped) + " blocks already present.");
        }
        skippedCount.addAndGet(present.size());

        List<Cid> missing = hashes.stream().filter(h -> !present.containsKey(h)).toList();
        ConcurrentHashMap<Cid, BlockMetadata> fetched = new ConcurrentHashMap<>();
        AtomicReference<Throwable> firstError = new AtomicReference<>();

        List<Thread> threads = missing.stream().map(c -> Thread.ofVirtual().start(() -> {
            try {
                mirrorSemaphore.acquire();
                try {
                    long count = retrievalCount.incrementAndGet();
                    if (count % 100 == 0 || count == 1)
                        LOG.info("User " + username + ": retrieved " + String.format("%,d", count) + " blocks, of total size " + String.format("%,d", retrievalSize.get()) + (count == 1 ? " " + c : ""));
                    Optional<byte[]> bo = RetryStorage.runWithRetry(10, () ->
                            p2pHttpFallback.getRaw(peers.get(0), owner, c, mirrorBat)).join();
                    if (bo.isEmpty())
                        throw new IllegalStateException("Block not available from remote: " + c);
                    byte[] b = bo.get();
                    retrievalSize.addAndGet(b.length);
                    BlockMetadata meta = RetryStorage.runWithRetry(5,
                            () -> Futures.of(checkAndAddBlock(owner, c, b))).join();
                    fetched.put(c, meta);
                } finally {
                    mirrorSemaphore.release();
                }
            } catch (Throwable t) {
                LOG.log(Level.SEVERE, "Couldn't retrieve " + c + " (" + hashToKey(owner, c) + ")", t);
                firstError.compareAndSet(null, new RuntimeException("Couldn't mirror block " + c
                        + " (" + hashToKey(owner, c) + ") for owner " + owner, t));
            }
        })).toList();

        for (Thread t : threads) {
            try { t.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }

        if (firstError.get() != null)
            throw new RuntimeException("Mirror block fetch failed", firstError.get());

        return Stream.concat(present.values().stream(), missing.stream().map(fetched::get))
                .toList();
    }

    @Override
    public CompletableFuture<List<Cid>> mirror(String username,
                                               PublicKeyHash owner,
                                               PublicKeyHash writer,
                                               List<Multihash> peerIds,
                                               Optional<Cid> existing,
                                               Optional<Cid> updated,
                                               Optional<BatWithId> mirrorBat,
                                               Cid ourNodeId,
                                               NewBlocksProcessor newBlockProcessor,
                                               TransactionId tid,
                                               Hasher hasher) {
        if (updated.isEmpty())
            return Futures.of(Collections.emptyList());
        Cid newRoot = updated.get();
        if (existing.equals(updated))
            return Futures.of(Collections.singletonList(newRoot));

        // This call will not verify the auth as we might not have the mirror bat present locally
        transactions.addBlock(newRoot, tid, owner);
        boolean hasBlock = hasBlock(owner, newRoot);
        if (! hasBlock) {
            Optional<byte[]> newBlock = getRaw(peerIds, owner, newRoot, mirrorBat, ourNodeId, hasher, false, true).join();
            if (newBlock.isEmpty())
                throw new IllegalStateException("Couldn't retrieve block: " + newRoot);
            getWithBackoff(() -> put(owner, newRoot, newBlock.get(), false));
            usage.addPendingUsage(username, writer, newBlock.get().length);
        }
        if (newRoot.isRaw())
            return Futures.of(Collections.singletonList(newRoot));
        BlockMetadata meta = getBlockMetadata(owner, newRoot).join();

        List<Cid> newLinks = meta.links
                .stream()
                .filter(h -> !h.isIdentity())
                .collect(Collectors.toList());
        List<Cid> existingLinks = existing.map(c -> getLinks(owner, c, peerIds).join().stream()
                        .filter(h -> !h.isIdentity())
                        .collect(Collectors.toList()))
                .orElse(Collections.emptyList());

        AtomicLong skippedBlockCount = new AtomicLong(0);
        AtomicLong blockCount = new AtomicLong(0);
        AtomicLong totalSize = new AtomicLong(0);
        bulkMirror(owner, writer, peerIds, existingLinks, newLinks, mirrorBat, ourNodeId,
                (p, o, h, m) -> bulkGetBlocks(p, username, o, h, m, tid, skippedBlockCount, blockCount, totalSize),
                (w, bs, size) -> usage.addPendingUsage(username, writer, size));
        if (blockCount.get() > 0) {
            LOG.info("Mirrored " + String.format("%,d", blockCount.get()) + " blocks, taking " +
                    String.format("%,d", totalSize.get()) + " bytes");
        }
        return Futures.of(newLinks);
    }

    private void bulkMirror(PublicKeyHash owner,
                            PublicKeyHash writer,
                            List<Multihash> peerIds,
                            List<Cid> existing,
                            List<Cid> updated,
                            Optional<BatWithId> mirrorBat,
                            Cid ourNodeId,
                            P2pBlockGet retriever,
                            NewBlocksProcessor newBlockProcessor) {
        if (updated.isEmpty())
            return;
        Set<Cid> common = new HashSet<>(existing);
        common.retainAll(updated);

        List<Cid> removed = existing.stream()
                .filter(x -> !common.contains(x))
                .filter(c -> !c.isIdentity())
                .collect(Collectors.toList());
        List<Cid> added = updated.stream()
                .filter(x -> !common.contains(x))
                .filter(c -> !c.isIdentity())
                .collect(Collectors.toList());

        List<BlockMetadata> addedLinks = retriever.bulkGet(peerIds, owner, added, mirrorBat);
        newBlockProcessor.process(writer, added, addedLinks.stream().mapToInt(p -> p.size).sum());

        List<Thread> childThreads = new ArrayList<>();
        AtomicReference<Throwable> firstError = new AtomicReference<>();

        if (removed.isEmpty()) {
            List<Cid> allCbor = addedLinks.stream()
                    .map(p -> p.links)
                    .flatMap(Collection::stream)
                    .filter(c -> !c.isIdentity() && !c.isRaw())
                    .collect(Collectors.toList());
            for (int i = 0; i < allCbor.size();) {
                int end = Math.min(allCbor.size(), i + 100);
                List<Cid> batch = allCbor.subList(i, end);
                if (mirrorTreeSemaphore.tryAcquire()) {
                    childThreads.add(Thread.ofVirtual().start(() -> {
                        try {
                            bulkMirror(owner, writer, peerIds, Collections.emptyList(),
                                    batch, mirrorBat, ourNodeId, retriever, newBlockProcessor);
                        } catch (Throwable t) {
                            firstError.compareAndSet(null, t);
                        } finally {
                            mirrorTreeSemaphore.release();
                        }
                    }));
                } else {
                    try {
                        bulkMirror(owner, writer, peerIds, Collections.emptyList(),
                                batch, mirrorBat, ourNodeId, retriever, newBlockProcessor);
                    } catch (Throwable t) {
                        firstError.compareAndSet(null, t);
                    }
                }
                i = end;
            }
            List<Cid> allRaw = addedLinks.stream()
                    .map(p -> p.links)
                    .flatMap(Collection::stream)
                    .filter(c -> !c.isIdentity() && c.isRaw())
                    .collect(Collectors.toList());
            for (int i = 0; i < allRaw.size(); i++) {
                List<Cid> single = allRaw.subList(i, i + 1);
                if (mirrorTreeSemaphore.tryAcquire()) {
                    childThreads.add(Thread.ofVirtual().start(() -> {
                        try {
                            bulkMirror(owner, writer, peerIds, Collections.emptyList(),
                                    single, mirrorBat, ourNodeId, retriever, newBlockProcessor);
                        } catch (Throwable t) {
                            firstError.compareAndSet(null, t);
                        } finally {
                            mirrorTreeSemaphore.release();
                        }
                    }));
                } else {
                    try {
                        bulkMirror(owner, writer, peerIds, Collections.emptyList(),
                                single, mirrorBat, ourNodeId, retriever, newBlockProcessor);
                    } catch (Throwable t) {
                        firstError.compareAndSet(null, t);
                    }
                }
            }
        } else {
            for (int i = 0; i < added.size(); i++) {
                List<Cid> newLinks = addedLinks.get(i).links;
                List<Cid> existingLinks = i >= removed.size() ?
                        Collections.emptyList() :
                        getLinks(owner, removed.get(i), peerIds, mirrorBat).join().stream()
                                .filter(c -> !c.isIdentity())
                                .collect(Collectors.toList());
                if (mirrorTreeSemaphore.tryAcquire()) {
                    childThreads.add(Thread.ofVirtual().start(() -> {
                        try {
                            bulkMirror(owner, writer, peerIds, existingLinks, newLinks,
                                    mirrorBat, ourNodeId, retriever, newBlockProcessor);
                        } catch (Throwable t) {
                            firstError.compareAndSet(null, t);
                        } finally {
                            mirrorTreeSemaphore.release();
                        }
                    }));
                } else {
                    try {
                        bulkMirror(owner, writer, peerIds, existingLinks, newLinks,
                                mirrorBat, ourNodeId, retriever, newBlockProcessor);
                    } catch (Throwable t) {
                        firstError.compareAndSet(null, t);
                    }
                }
            }
        }

        for (Thread t : childThreads) {
            try { t.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (firstError.get() != null)
            throw new RuntimeException("Mirror subtree failed under " + updated.get(0)
                    + (updated.size() > 1 ? " (+ " + (updated.size() - 1) + " siblings)" : ""), firstError.get());
    }

    @Override
    public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner, Cid root, List<ChunkMirrorCap> caps, Optional<Cid> committedRoot) {
        if (noReads)
            throw new IllegalStateException("Reads from Glacier are disabled!");
        if (! hasBlock(owner, root))
            return Futures.errored(new IllegalStateException("Champ root not present locally: " + root + " for owner: " + owner));
        return new ParallelReads().getChampLookup(owner, root, caps, committedRoot, hasher);
    }

    /** Reads which don't block the caller, so the lookups in a bulk champ get wait for S3 at the same time. Lookups
     *  waiting for the same block all continue on the thread that read it, so it is the reads that have to be async.
     */
    private class ParallelReads extends DelegatingStorage {
        ParallelReads() {
            super(S3BlockStorage.this);
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }

        @Override
        public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
            return CompletableFuture.supplyAsync(() -> {
                if (cborCache.hasBlock(hash))
                    return S3BlockStorage.this.get(owner, hash, bat).join();
                champReadSemaphore.acquireUninterruptibly();
                try {
                    return S3BlockStorage.this.get(owner, hash, bat).join();
                } finally {
                    champReadSemaphore.release();
                }
            }, champReadPool);
        }
    }

    @Override
    public Optional<BlockMetadataStore> getBlockMetadataStore() {
        return Optional.of(blockMetadata);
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

    private void collectGarbage(JdbcIpnsAndSocial pointers,
                                UsageStore usage,
                                CoreNode core,
                                BlockMetadataStore metadata,
                                boolean listFromBlockstore) {
        GarbageCollector.collect(this, pointers, usage, core, Paths.get(""),
                x -> Futures.of(true), metadata, this::confirmDeleteBlocks, this::confirmDeleteUser, listFromBlockstore);
    }

    private CompletableFuture<Boolean> confirmDeleteBlocks(long cborCount, long rawCount, long total, String username) {
        if (cborCount == 0 && rawCount == 0) {
            System.out.println("0 blocks to delete");
            return Futures.of(true);
        }
        if ((cborCount + rawCount)*100/total < 20) {
            System.out.println("Deleting " + cborCount + " cbor blocks and " + rawCount + " raw blocks out of " + total + ", " + ((cborCount + rawCount) * 100 / total) + "%");
            return Futures.of(true);
        }
        if (cborCount + rawCount < 50) {
            System.out.println("Deleting " + cborCount + " cbor blocks and " + rawCount + " raw blocks out of " + total + ", " + ((cborCount + rawCount) * 100 / total) + "%");
            return Futures.of(true);
        }
        System.out.println("Delete " + cborCount + " cbor blocks and " + rawCount + " raw blocks out of " + total + ", " + ((cborCount + rawCount) * 100 / total) + "% for " +username + " (Y/N)");
        String confirm = System.console().readLine();
        if (confirm.equals("Y"))
            return Futures.of(true);
        return Futures.of(false);
    }

    private CompletableFuture<Boolean> confirmDeleteUser(String username) {
        System.out.println("Delete " + username + " pointers. (Y/N)");
        String confirm = System.console().readLine();
        if (confirm.equals("Y"))
            return Futures.of(true);
        return Futures.of(false);
    }

    private static <V> V getWithBackoff(Supplier<V> req) {
        return getWithBackoff(req, 100);
    }

    private static <V> V getWithBackoff(Supplier<V> req, long initialSleep) {
        long sleep = initialSleep;
        for (int i=0; i < 4; i++) {
            try {
                return req.get();
            } catch (RateLimitException e) {
                try {
                    Thread.sleep(sleep);
                } catch (InterruptedException f) {}
                sleep *= 2;
            }
        }
        throw new RateLimitException();
    }

    @Override
    public CompletableFuture<Optional<Integer>> getSize(PublicKeyHash owner, Multihash hash) {
        Optional<BlockMetadata> meta = blockMetadata.get(owner, (Cid) hash);
        if (meta.isPresent())
            return Futures.of(Optional.of(meta.get().size));
        Optional<byte[]> buffered = blockBuffer.get(owner, (Cid) hash).join();
        if (buffered.isPresent())
            return Futures.of(Optional.of(buffered.get().length));
        return getBlockMetadata(owner, (Cid)hash)
                .thenApply(m -> Optional.of(m.size));
    }

    private static final int MISSING_CHECK_PARALLELISM = 30;

    @Override
    public CompletableFuture<Set<Cid>> getMissing(PublicKeyHash owner, Collection<Cid> blocks) {
        List<Cid> unrecorded = blockMetadata.unrecorded(owner, blocks.stream().distinct().toList());
        Set<Cid> missing = ConcurrentHashMap.newKeySet();
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        Semaphore parallelism = new Semaphore(MISSING_CHECK_PARALLELISM);
        List<Thread> threads = unrecorded.stream().map(c -> Thread.ofVirtual().start(() -> {
            try {
                parallelism.acquire();
                try {
                    // these have no metadata row, and a cached one can be of a block a gc has deleted
                    if ((noReads ? getSize(owner, c) : getSizeOnly(owner, c)).join().isEmpty())
                        missing.add(c);
                } finally {
                    parallelism.release();
                }
            } catch (Throwable t) {
                Throwable cause = t instanceof CompletionException && t.getCause() != null ? t.getCause() : t;
                if (cause instanceof BlockAbsentException)
                    missing.add(c);
                else
                    firstError.compareAndSet(null, cause);
            }
        })).toList();
        for (Thread t : threads) {
            try { t.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (firstError.get() != null)
            return Futures.errored(firstError.get());
        return Futures.of(missing);
    }

    private CompletableFuture<Optional<Integer>> getSizeOnly(PublicKeyHash owner, Multihash hash) {
        Optional<byte[]> buffered = blockBuffer.get(owner, (Cid) hash).join();
        if (buffered.isPresent())
            return Futures.of(Optional.of(buffered.get().length));
        return getWithBackoff(() -> getSizeWithoutRetry(owner, hash));
    }

    @Override
    public CompletableFuture<IpnsEntry> getIpnsEntry(Multihash signer) {
        return ipnsHandler.getIpnsEntry(signer);
    }

    private CompletableFuture<Optional<Integer>> getSizeWithoutRetry(PublicKeyHash owner, Multihash hash) {
        if (noReads)
            throw new IllegalStateException("Reads from Glacier are disabled!");
        if (hash.isIdentity()) // Identity hashes are not actually stored explicitly
            return Futures.of(Optional.of(0));
        Histogram.Timer readTimer = HeadTimerLog.labels("size").startTimer();
        try {
            PresignedUrl headUrl = S3Request.preSignHead(folder + hashToKey(owner, hash), Optional.of(60),
                    S3AdminRequests.asAwsDate(ZonedDateTime.now()), host, region, storageClass, accessKeyId, secretKey, useHttps, hasher).join();
            Map<String, List<String>> headRes = HttpUtil.head(headUrl);
            blockHeads.inc();
            blockSize.inc();
            // header names are case insensitive, and not every server sends this one as S3 does
            String length = headRes.entrySet().stream()
                    .filter(e -> "Content-Length".equalsIgnoreCase(e.getKey()))
                    .findFirst()
                    .map(e -> e.getValue().get(0))
                    .orElseThrow(() -> new IllegalStateException("No Content-Length for " + hash));
            long size = Long.parseLong(length);
            return Futures.of(Optional.of((int)size));
        } catch (FileNotFoundException f) {
            LOG.warning("S3 404 error reading " + hash);
            return Futures.of(Optional.empty());
        } catch (IOException e) {
            String msg = e.getMessage();
            boolean rateLimited = isRateLimitedException(e);
            if (rateLimited) {
                S3BlockStorage.rateLimited.inc();
                throw new RateLimitException();
            }
            boolean notFound = msg.contains("<Code>NoSuchKey</Code>");
            if (! notFound) {
                LOG.warning("S3 error reading " + hash);
                LOG.log(Level.WARNING, msg, e);
            }
            return Futures.of(Optional.empty());
        } finally {
            readTimer.observeDuration();
        }
    }

    public boolean contains(PublicKeyHash owner, Multihash hash) {
        try {
            PresignedUrl headUrl = S3Request.preSignHead(folder + hashToKey(owner, hash), Optional.of(60),
                    S3AdminRequests.asAwsDate(ZonedDateTime.now()), host, region, storageClass, accessKeyId, secretKey, useHttps, hasher).join();
            Map<String, List<String>> headRes = HttpUtil.head(headUrl);
            blockHeads.inc();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public CompletableFuture<Cid> id() {
        return Futures.of(id);
    }

    @Override
    public CompletableFuture<List<Cid>> ids() {
        return Futures.of(ids);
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
    public CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                            PublicKeyHash writer,
                                            List<byte[]> signedHashes,
                                            List<byte[]> blocks,
                                            TransactionId tid) {
        return put(owner, blocks, false, tid);
    }

    @Override
    public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                               PublicKeyHash writer,
                                               List<byte[]> signedHashes,
                                               List<byte[]> blocks,
                                               TransactionId tid,
                                               ProgressConsumer<Long> progressConsumer) {
        return put(owner, blocks, true, tid);
    }

    private final ExecutorService flusherPool = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore flushConcurrencyLimit = new Semaphore(32);
    // several commits' worth: at one commit's worth, the next commit is refused while the last one flushes
    private static final int MAX_BLOCKS_TO_FLUSH = 5 * ContentAddressedStorage.MAX_BULK_COMMIT_BLOCKS;
    // the backlog usually drains in well under the client's retry backoff, and a bulk commit can wait
    // here twice, which must stay well inside a gateway's timeout
    private static final long MAX_FLUSH_WAIT_MILLIS = 10_000;

    @Override
    public void awaitWriteCapacity() {
        long deadline = System.currentTimeMillis() + MAX_FLUSH_WAIT_MILLIS;
        while (blocksToFlush.size() > MAX_BLOCKS_TO_FLUSH) {
            if (System.currentTimeMillis() > deadline)
                throw new RateLimitException();
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new RateLimitException();
            }
        }
    }

    private CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                             List<byte[]> blocks,
                                             boolean isRaw,
                                             TransactionId tid) {
        awaitWriteCapacity();
        return Futures.of(blocks.stream()
                .parallel()
                .map(b -> getWithBackoff(() -> b.length > DirectS3BlockStore.MAX_SMALL_BLOCK_SIZE ?
                        put(b, isRaw, tid, owner, true) : // This should only happen from p2p requests that can't use DirectS3Blockstore
                        putToBuffer(b, isRaw, tid, owner).join()))
                .collect(Collectors.toList()));
    }

    private CompletableFuture<Cid> putToBuffer(byte[] data, boolean isRaw, TransactionId tid, PublicKeyHash owner) {
        if (data.length > DirectS3BlockStore.MAX_SMALL_BLOCK_SIZE)
            throw new IllegalStateException("Block too big for block buffer!");
        Multihash hash = new Multihash(Multihash.Type.sha2_256, Hash.sha256(data));
        Cid h = new Cid(1, isRaw ? Cid.Codec.Raw : Cid.Codec.DagCbor, hash.type, hash.getHash());
        if (! isRaw)
            cborCache.put(h, data);
        transactions.addBlock(h, tid, owner);
        return blockBuffer.put(owner, h, data).thenApply(x -> {
            blocksToFlush.add(new Pair<>(owner, h));
            return h;
        });
    }

    /** Must be atomic relative to reads of the same key
     *
     * @param data
     */
    public Cid put(byte[] data, boolean isRaw, TransactionId tid, PublicKeyHash owner, boolean cacheCbor) {
        Multihash hash = new Multihash(Multihash.Type.sha2_256, Hash.sha256(data));
        Cid cid = new Cid(1, isRaw ? Cid.Codec.Raw : Cid.Codec.DagCbor, hash.type, hash.getHash());
        transactions.addBlock(cid, tid, owner);
        return put(owner, cid, data, cacheCbor).left;
    }

    public Pair<Cid, BlockMetadata> put(PublicKeyHash owner, Cid cid, byte[] data, boolean cacheCbor) {
        Histogram.Timer writeTimer = writeTimerLog.labels("write").startTimer();
        String key = hashToKey(owner, cid);
        try {
            String s3Key = folder + key;
            Map<String, String> extraHeaders = new TreeMap<>();
            extraHeaders.put("Content-Type", "application/octet-stream");
            boolean hashContent = true;
            String contentHash = hashContent ? ArrayOps.bytesToHex(cid.getHash()) : "UNSIGNED-PAYLOAD";
            PresignedUrl putUrl = S3Request.preSignPut(s3Key, data.length, contentHash, storageClass, false,
                    S3AdminRequests.asAwsDate(ZonedDateTime.now()), host, extraHeaders, region, accessKeyId, secretKey, useHttps, hasher).join();
            String version = HttpUtil.putWithVersion(putUrl, data).right;
            if (cborMirror.isPresent() && ! cid.isRaw())
                cborMirror.get().putBestEffort(owner, cid, key, data);
            BlockMetadata meta = blockMetadata.put(owner, cid, version, data);
            blockPuts.inc();
            blockPutBytes.labels("size").observe(data.length);
            if (cacheCbor && ! cid.isRaw())
                cborCache.put(cid, data);
            return new Pair<>(cid, meta);
        } catch (IOException e) {
            boolean rateLimited = isRateLimitedException(e)
                    || isCausedBy(e, RateLimitException.class, SocketTimeoutException.class,
                    SSLException.class, SslClosedEngineException.class,
                    SocketException.class);
            if (rateLimited) {
                S3BlockStorage.rateLimited.inc();
                throw new RateLimitException();
            }
            LOG.log(Level.SEVERE, e.getMessage(), e);
            throw new RuntimeException(e.getMessage(), e);
        } finally {
            writeTimer.observeDuration();
        }
    }

    @Override
    public List<BlockMetadata> bulkGetLinks(List<Multihash> peerIds,
                                            PublicKeyHash owner,
                                            Cid ourId,
                                            List<Cid> blocks,
                                            Optional<BatWithId> mirrorBat,
                                            Hasher h) {
        List<Optional<byte[]>> rawOpts = blocks.stream()
                .parallel()
                .map(b -> RetryStorage.runWithRetry(2, () -> p2pHttpFallback.getRaw(peerIds.get(0), owner, b, mirrorBat)).join())
                .toList();
        if (rawOpts.size() != blocks.size())
            throw new IllegalStateException("Incorrect number of blocks returned!");
        List<byte[]> raw = rawOpts.stream().map(Optional::get).toList();
        List<Pair<Cid, byte[]>> hashed = new ArrayList<>();
        for (int i=0; i < blocks.size(); i++) {
            Cid c = blocks.get(i);
            byte[] bytes = raw.get(i);
            Cid res = h.hash(bytes, c.isRaw()).join();
            if (! res.equals(c))
                throw new IllegalStateException("Received block with incorrect hash!");
            hashed.add(new Pair<>(c, bytes));
        }
        return hashed.stream().map(p -> put(owner, p.left, p.right, false).right).toList();
    }

    @Override
    public CompletableFuture<List<Cid>> getLinks(PublicKeyHash owner, Cid root, List<Multihash> peerids) {
        return getLinks(owner, root, peerids, Optional.empty());
    }

    public CompletableFuture<List<Cid>> getLinks(PublicKeyHash owner,
                                                 Cid root,
                                                 List<Multihash> peerids,
                                                 Optional<BatWithId> bat) {
        if (root.isRaw())
            return CompletableFuture.completedFuture(Collections.emptyList());
        Optional<BlockMetadata> meta = blockMetadata.get(owner, root);
        if (meta.isPresent())
            return Futures.of(meta.get().links);
        return getBlockMetadata(owner, root, peerids, bat)
                .thenApply(res -> res.links);
    }

    @Override
    public CompletableFuture<BlockMetadata> getBlockMetadata(PublicKeyHash owner, Cid h) {
        return getBlockMetadata(owner, h, peerIds, Optional.empty());
    }

    public CompletableFuture<BlockMetadata> getBlockMetadata(PublicKeyHash owner,
                                                             Cid h,
                                                             List<Multihash> peerIds,
                                                             Optional<BatWithId> bat) {
        if (h.isIdentity())
            return Futures.of(new BlockMetadata(0, CborObject.getLinks(h, h.getHash()), Bat.getBlockBats(h, h.getHash())));
        Optional<BlockMetadata> cached = blockMetadata.get(owner, h);
        if (cached.isPresent())
            return Futures.of(cached.get());
        Optional<Pair<Integer, Integer>> range = h.isRaw() ?
                Optional.of(new Pair<>(0, Bat.MAX_RAW_BLOCK_PREFIX_SIZE - 1)) :
                Optional.empty();
        Optional<Pair<byte[], String>> data = (noReads ?
                getRaw(peerIds, owner, h, range, false, bat, false) :
                getStored(peerIds, owner, h, range, false, bat, false)).join();
        if (data.isEmpty())
            throw new BlockAbsentException(h);
        byte[] bloc = data.get().left;
        String version = data.get().right;
        if (h.isRaw()) {
            // we should avoid this by populating the metadata store, as it means two S3 calls, a ranged GET and a HEAD
            int size = getSizeOnly(owner, h).join().get();
            BlockMetadata meta = new BlockMetadata(size, Collections.emptyList(), Bat.getRawBlockBats(bloc));
            blockMetadata.put(owner, h, version, meta);
            return Futures.of(meta);
        }
        return Futures.of(blockMetadata.put(owner, h, version, bloc));
    }

    public void updateMetadataStoreIfEmpty() {
        if (! blockMetadata.isEmpty())
            return;
        LOG.info("Updating block metadata store from S3. Listing blocks...");
        List<Pair<PublicKeyHash, Cid>> all = getAllBlockHashes(true).collect(Collectors.toList());
        LOG.info("Updating block metadata store from S3. Updating db with " + all.size() + " blocks...");

        int updateParallelism = 10;
        ForkJoinPool pool = new ForkJoinPool(updateParallelism);
        int batchSize = all.size() / updateParallelism;
        AtomicLong progress = new AtomicLong(0);
        int tenth = batchSize/10;

        List<ForkJoinTask<Optional<BlockMetadata>>> futures = IntStream.range(0, updateParallelism)
                .mapToObj(b -> pool.submit(() -> IntStream.range(b * batchSize, (b + 1) * batchSize)
                        .mapToObj(i -> {
                            BlockMetadata res = getBlockMetadata(all.get(i).left, all.get(i).right).join();
                            if (i % (batchSize / 10) == 0) {
                                long updatedProgress = progress.addAndGet(tenth);
                                if (updatedProgress * 10 / all.size() > (updatedProgress - tenth) * 10 / all.size())
                                    LOG.info("Populating block metadata: " + updatedProgress * 100 / all.size() + "% done");
                            }
                            return res;
                        })
                        .reduce((x, y) -> y)))
                .collect(Collectors.toList());
        futures.stream()
                .map(ForkJoinTask::join)
                .collect(Collectors.toList());
        LOG.info("Finished updating block metadata store from S3.");
    }

    @Override
    public Stream<Pair<PublicKeyHash, Cid>> getAllBlockHashes(boolean useBlockstore) {
        // todo make this actually streaming
        return getFiles(Optional.empty(), Long.MAX_VALUE).stream();
    }

    @Override
    public Stream<Pair<PublicKeyHash, Cid>> getAllBlockHashes(PublicKeyHash owner, boolean useBlockstore) {
        // todo make this actually streaming
        return getFiles(Optional.of(owner), Long.MAX_VALUE).stream();
    }

    @Override
    public void getAllBlockHashVersions(PublicKeyHash owner, Consumer<List<BlockVersion>> res) {
        getFileVersions(owner, res);
    }

    @Override
    public void getAllRawBlockVersions(PublicKeyHash owner, Consumer<List<BlockVersion>> res) {
        applyToAllVersionsParallel(ownerToPrefix(owner) + "AFK", Optional.empty(),
                vs -> res.accept(vs.stream().map(v -> new BlockVersion(v.cid, v.version, v.isLatest))
                        .collect(Collectors.toList())),
                vs -> res.accept(vs.stream().map(v -> new BlockVersion(v.cid, v.version, v.isLatest))
                        .collect(Collectors.toList())));
    }

    private void getFileVersions(PublicKeyHash owner, Consumer<List<BlockVersion>> res) {
        applyToAllVersionsParallel(ownerToPrefix(owner) + (owner == null ? "A" : ""), Optional.empty(),
                vs -> res.accept(vs.stream().map(v -> new BlockVersion(v.cid, v.version, v.isLatest))
                        .collect(Collectors.toList())),
                vs -> res.accept(vs.stream().map(v -> new BlockVersion(v.cid, v.version, v.isLatest))
                        .collect(Collectors.toList())));
    }

    private List<Pair<PublicKeyHash, Cid>> getFiles(Optional<PublicKeyHash> owner, long maxReturned) {
        List<Pair<PublicKeyHash, Cid>> results = new ArrayList<>();
        applyToAll(owner.map(this::ownerToPrefix), obj -> {
            try {
                results.add(keyToOwnerAndHash(owner, obj.key));
            } catch (Exception e) {
                LOG.warning("Couldn't parse S3 key to Cid: " + obj.key);
            }
        }, maxReturned);
        return results;
    }

    private void applyToAll(Optional<String> prefix, Consumer<S3AdminRequests.ObjectMetadata> processor, long maxObjects) {
        try {
            Optional<String> continuationToken = Optional.empty();
            S3AdminRequests.ListObjectsReply result;
            long processedObjects = 0;
            do {
                result = S3AdminRequests.listObjects(folder + prefix.orElse(""), 1_000, continuationToken,
                        ZonedDateTime.now(), host, region, storageClass, accessKeyId, secretKey, url -> {
                            try {
                                return HttpUtil.get(url);
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }
                        }, S3AdminRequests.builder::get, useHttps, hasher);

                for (S3AdminRequests.ObjectMetadata objectSummary : result.objects) {
                    if (objectSummary.key.endsWith("/")) {
                        LOG.fine(" - " + objectSummary.key + "  " + "(directory)");
                        continue;
                    }
                    processor.accept(objectSummary);
                    processedObjects++;
                    if (processedObjects >= maxObjects)
                        return;
                }
                LOG.log(Level.FINE, "Next Continuation Token : " + result.continuationToken);
                continuationToken = result.continuationToken;
            } while (result.isTruncated);

        } catch (Exception e) {
            LOG.log(Level.SEVERE, e.getMessage(), e);
        }
    }

    private void applyToAllVersions(String prefix,
                                    Optional<String> startKey,
                                    Consumer<List<UserBlockVersion>> processor,
                                    Consumer<List<UserBlockVersion>> deleteProcessor) {
        Optional<String> keyMarker = startKey;
        Optional<String> versionIdMarker = Optional.empty();
        S3AdminRequests.ListObjectVersionsReply result = null;
        int sleep = 100;
        do {
            try {
                result = S3AdminRequests.listObjectVersions(folder + prefix, 1_000, keyMarker, versionIdMarker,
                        ZonedDateTime.now(), host, region, storageClass, accessKeyId, secretKey, url -> getWithBackoff(() -> {
                            try {
                                return HttpUtil.get(url);
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }
                        }), S3AdminRequests.builder::get, useHttps, hasher);

                List<UserBlockVersion> versions = result.versions.stream()
                        .filter(omv -> !omv.key.endsWith("/"))
                        .map(omv -> {
                            Pair<String, Cid> userBlock = keyToHash(omv.key);
                            return new UserBlockVersion(userBlock.left, userBlock.right, omv.version, omv.isLatest);
                        })
                        .collect(Collectors.toList());
                processor.accept(versions);

                List<UserBlockVersion> deletes = result.deletes.stream()
                        .filter(dm -> !dm.key.endsWith("/"))
                        .map(dm -> {
                            Pair<String, Cid> userBlock = keyToHash(dm.key);
                            return new UserBlockVersion(userBlock.left, userBlock.right, dm.version, dm.isLatest);
                        })
                        .collect(Collectors.toList());
                deleteProcessor.accept(deletes);
                LOG.log(Level.FINE, "Next key marker : " + result.nextKeyMarker);
                LOG.log(Level.FINE, "Next version id marker : " + result.nextVersionIdMarker);
                keyMarker = result.nextKeyMarker;
                versionIdMarker = result.nextVersionIdMarker;
                sleep = Math.max(100, sleep / 2);
            } catch (Exception e) {
                Throwable cause = getRootCause(e);
                boolean rateLimited = cause instanceof RateLimitException
                        || cause instanceof SocketTimeoutException
                        || cause instanceof SSLException
                        || cause instanceof SocketException
                        || isRateLimitedException(e);
                if (rateLimited) {
                    Threads.sleep(sleep);
                    sleep *= 2;
                } else {
                    LOG.log(Level.SEVERE, e.getMessage(), e);
                }
            }
        } while (result == null || result.isTruncated);
    }

    public interface S3VersionLister {
        S3AdminRequests.ListObjectVersionsReply list(Optional<String> keyMarker, Optional<String> versionIdMarker);
    }

    /** Compute the initial (keyMarker, endKey) ranges that together cover exactly the keys starting with
     *  folder+prefix, with no leakage beyond the prefix. Each range is seeded at a different first character
     *  so workers can list in parallel without overlap.
     */
    public static List<Pair<Optional<String>, Optional<String>>> computeInitialRanges(String folder, String prefix, String minFirst) {
        // The first key that sorts after everything starting with (folder+prefix).
        // For an empty prefix, there is no upper bound (list the whole bucket).
        String fullPrefix = folder + prefix;
        Optional<String> prefixEndKey = prefix.isEmpty() ? Optional.empty() :
                Optional.of(fullPrefix.substring(0, fullPrefix.length() - 1) +
                        (char)(fullPrefix.charAt(fullPrefix.length() - 1) + 1));

        List<String> bounds = KEY_FIRST_CHARS.stream()
                .filter(c -> minFirst.isEmpty() || c.compareTo(minFirst) >= 0)
                .map(c -> folder + prefix + c)
                .collect(Collectors.toList());
        List<Pair<Optional<String>, Optional<String>>> ranges = new ArrayList<>(bounds.size());
        for (int i = 0; i < bounds.size(); i++) {
            Optional<String> end = (i + 1 < bounds.size()) ? Optional.of(bounds.get(i + 1)) : prefixEndKey;
            ranges.add(new Pair<>(Optional.of(bounds.get(i)), end));
        }
        return ranges;
    }

    private void applyToAllVersionsParallel(String prefix,
                                            Optional<String> startKey,
                                            Consumer<List<UserBlockVersion>> processor,
                                            Consumer<List<UserBlockVersion>> deleteProcessor) {
        applyToAllVersionsParallel(prefix, startKey, processor, deleteProcessor,
                (keyMarker, versionIdMarker) -> S3AdminRequests.listObjectVersions(folder, 1_000, keyMarker, versionIdMarker,
                        ZonedDateTime.now(), host, region, storageClass, accessKeyId, secretKey, url -> getWithBackoff(() -> {
                            try {
                                return HttpUtil.get(url);
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }
                        }), S3AdminRequests.builder::get, useHttps, hasher));
    }

    void applyToAllVersionsParallel(String prefix,
                                    Optional<String> startKey,
                                    Consumer<List<UserBlockVersion>> processor,
                                    Consumer<List<UserBlockVersion>> deleteProcessor,
                                    S3VersionLister lister) {
        String minFirst = startKey.map(k -> k.isEmpty() ? "" : k.substring(0, 1)).orElse("");

        // Work queue: each entry is (keyMarker, versionIdMarker, endKey) using full S3 keys.
        // endKey is exclusive and enforced client-side; Optional.empty() means scan to end of folder.
        LinkedBlockingQueue<Triple<Optional<String>, Optional<String>, Optional<String>>> workQueue = new LinkedBlockingQueue<>();

        List<Pair<Optional<String>, Optional<String>>> ranges = computeInitialRanges(folder, prefix, minFirst);
        for (Pair<Optional<String>, Optional<String>> range : ranges)
            workQueue.add(new Triple<>(range.left, Optional.empty(), range.right));

        AtomicInteger inFlight = new AtomicInteger(workQueue.size());
        CompletableFuture<Void> done = new CompletableFuture<>();

        ForkJoinPool pool = Threads.newFJPool(LIST_PARALLELISM, "S3-List-");
        try {
            for (int i = 0; i < LIST_PARALLELISM; i++)
                pool.execute(() -> listWorker(workQueue, inFlight, done, processor, deleteProcessor, lister));
            done.join();
        } finally {
            pool.shutdown();
        }
    }

    /** Returns a key strictly between start and end, or empty if no such key can be constructed. */
    private static Optional<String> lexMidpoint(Optional<String> start, Optional<String> end) {
        String a = start.orElse("");
        if (end.isEmpty()) {
            return Optional.of(a + KEY_FIRST_CHARS.get(KEY_FIRST_CHARS.size() / 2));
        }
        String b = end.get();
        if (a.compareTo(b) >= 0) return Optional.empty();
        int i = 0;
        while (i < a.length() && i < b.length() && a.charAt(i) == b.charAt(i))
            i++;
        if (i < b.length()) {
            char ce = b.charAt(i);
            char cs = (i < a.length()) ? a.charAt(i) : (char)(ce - 1);
            if (ce > cs + 1)
                return Optional.of(a.substring(0, i) + (char)((cs + ce) / 2));
        }
        // Characters are adjacent or a is a prefix of b: append a middle character to a
        String candidate = a + KEY_FIRST_CHARS.get(KEY_FIRST_CHARS.size() / 2);
        return (candidate.compareTo(b) < 0) ? Optional.of(candidate) : Optional.empty();
    }

    private void listWorker(
            LinkedBlockingQueue<Triple<Optional<String>, Optional<String>, Optional<String>>> workQueue,
            AtomicInteger inFlight,
            CompletableFuture<Void> done,
            Consumer<List<UserBlockVersion>> processor,
            Consumer<List<UserBlockVersion>> deleteProcessor,
            S3VersionLister lister) {
        while (!done.isDone()) {
            Triple<Optional<String>, Optional<String>, Optional<String>> task;
            try {
                task = workQueue.poll(100, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (task == null) {
                if (inFlight.get() == 0) break;
                continue;
            }
            Optional<String> keyMarker = task.left;
            Optional<String> versionIdMarker = task.middle;
            Optional<String> endKey = task.right;

            S3AdminRequests.ListObjectVersionsReply result = null;
            try {
                int sleep = 100;
                while (result == null) {
                    try {
                        result = lister.list(keyMarker, versionIdMarker);
                    } catch (Exception e) {
                        Throwable cause = getRootCause(e);
                        boolean rateLimited = cause instanceof RateLimitException
                                || cause instanceof SocketTimeoutException
                                || cause instanceof SSLException
                                || cause instanceof SocketException
                                || isRateLimitedException(e);
                        if (rateLimited) {
                            Threads.sleep(sleep);
                            sleep *= 2;
                        } else {
                            done.completeExceptionally(e);
                            return;
                        }
                    }
                }

                final Optional<String> finalEndKey = endKey;
                boolean rangeHasMore = result.isTruncated
                        && result.nextKeyMarker.isPresent()
                        && (endKey.isEmpty() || result.nextKeyMarker.get().compareTo(endKey.get()) < 0);

                if (rangeHasMore) {
                    Optional<String> nextKey = result.nextKeyMarker;
                    Optional<String> nextVid = result.nextVersionIdMarker;
                    Optional<String> continuationEnd = endKey;

                    // When the queue is empty, workers may be idle: split the remaining range
                    // at a lexicographic midpoint and donate the far half to the queue
                    if (workQueue.isEmpty()) {
                        Optional<String> mid = lexMidpoint(nextKey, endKey);
                        if (mid.isPresent()) {
                            inFlight.incrementAndGet();
                            workQueue.add(new Triple<>(mid, Optional.empty(), endKey));
                            continuationEnd = mid;
                        }
                    }

                    // Enqueue continuation BEFORE processing data so another worker can immediately
                    // start the next S3 request, overlapping with this worker's data processing
                    inFlight.incrementAndGet();
                    workQueue.add(new Triple<>(nextKey, nextVid, continuationEnd));
                }

                List<UserBlockVersion> versions = result.versions.stream()
                        .filter(omv -> !omv.key.endsWith("/"))
                        .filter(omv -> finalEndKey.isEmpty() || omv.key.compareTo(finalEndKey.get()) < 0)
                        .map(omv -> {
                            Pair<String, Cid> userBlock = keyToHash(omv.key);
                            return new UserBlockVersion(userBlock.left, userBlock.right, omv.version, omv.isLatest);
                        })
                        .collect(Collectors.toList());
                processor.accept(versions);
                List<UserBlockVersion> deletes = result.deletes.stream()
                        .filter(dm -> !dm.key.endsWith("/"))
                        .filter(dm -> finalEndKey.isEmpty() || dm.key.compareTo(finalEndKey.get()) < 0)
                        .map(dm -> {
                            Pair<String, Cid> userBlock = keyToHash(dm.key);
                            return new UserBlockVersion(userBlock.left, userBlock.right, dm.version, dm.isLatest);
                        })
                        .collect(Collectors.toList());
                deleteProcessor.accept(deletes);
                LOG.log(Level.FINE, "Next key marker: " + result.nextKeyMarker);
            } catch (Exception e) {
                if (!done.isDone()) done.completeExceptionally(e);
                return;
            } finally {
                if (inFlight.decrementAndGet() == 0)
                    done.complete(null);
            }
        }
    }

    @Override
    public void delete(PublicKeyHash owner, Cid hash) {
        delete(owner, new BlockVersion(hash, null, true));
    }

    @Override
    public void delete(PublicKeyHash owner, BlockVersion version) {
        try {
            PresignedUrl delUrl = S3AdminRequests.preSignDelete(folder + hashToKey(owner, version.cid), Optional.ofNullable(version.version),
                    S3AdminRequests.asAwsDate(ZonedDateTime.now()), host, region, storageClass, accessKeyId, secretKey, useHttps, hasher).join();
            HttpUtil.delete(delUrl);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        if (! version.cid.isRaw())
            deleteFromCborMirror(List.of(hashToKey(owner, version.cid)));
    }

    /** A block left behind in the mirror is never wrong, as it is content addressed, so failures are only logged. */
    private void deleteFromCborMirror(List<String> keys) {
        if (cborMirror.isEmpty() || keys.isEmpty())
            return;
        try {
            cborMirror.get().bulkDelete(keys);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Couldn't delete " + keys.size() + " blocks from S3 cbor mirror", e);
        }
    }

    private static AtomicBoolean hasBulkDeleteError = new AtomicBoolean(false);

    @Override
    public void bulkDelete(PublicKeyHash owner, List<BlockVersion> versions) {
        List<Pair<String, String>> keyVersions = versions.stream()
                .map(v -> new Pair<>(folder + hashToKey(owner, v.cid), v.version))
                .collect(Collectors.toList());
        try {
            S3AdminRequests.bulkDelete(keyVersions, ZonedDateTime.now(), host, region, storageClass, accessKeyId, secretKey,
                    b -> ArrayOps.bytesToHex(Hash.sha256(b)),
                    b -> Base64.encodeBase64String(Hash.sha256(b)),
                    (url, body) -> {
                        try {
                            return HttpUtil.post(url, body);
                        } catch (IOException e) {
                            boolean rateLimited = isRateLimitedException(e);
                            if (rateLimited) {
                                S3BlockStorage.rateLimited.inc();
                                throw new RateLimitException();
                            }
                            throw new RuntimeException(e);
                        }
                    }, S3AdminRequests.builder::get, useHttps, hasher);
        } catch (Exception e) {
            // fallback to doing deletes with parallel single calls
            // This is necessary because B2 doesn't implement the bulk delete call!!
            if (! hasBulkDeleteError.get())
                System.out.println("Falling back to parallel individual block deletes... (B2 doesn't implement bulk delete)" + e.getMessage());
            hasBulkDeleteError.set(true);
            // waited for, as the gc lifts its deletion marks when this returns
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                for (BlockVersion version : versions)
                    executor.submit(() -> delete(owner, version));
            }
            return;
        }
        deleteFromCborMirror(versions.stream()
                .filter(v -> ! v.cid.isRaw())
                .map(v -> hashToKey(owner, v.cid))
                .distinct()
                .toList());
    }

    @Override
    public Optional<BlockCache> getBlockCache() {
        return Optional.of(cborCache);
    }

    @Override
    public CompletableFuture<EncryptedCapability> getSecretLink(SecretLink link) {
        throw new IllegalStateException("Shouldn't get here.");
    }

    @Override
    public CompletableFuture<LinkCounts> getLinkCounts(String owner, LocalDateTime after, BatWithId mirrorBat) {
        throw new IllegalStateException("Shouldn't get here.");
    }

    public static void main(String[] args) throws Exception {
        Args a = Args.parse(args);
        Logging.init(a.with("log-to-console", "true"));
        Crypto crypto = Main.initCrypto();
        Hasher hasher = crypto.hasher;
        S3Config config = S3Config.build(a, Optional.empty());
        boolean versioned = a.getBoolean("s3.versioned-bucket");
        boolean usePostgres = a.getBoolean("use-postgres", false);
        SqlSupplier sqlCommands = usePostgres ?
                new PostgresCommands() :
                new SqliteCommands();
        Supplier<Connection> database = Main.getDBConnector(a, "mutable-pointers-file");
        Supplier<Connection> transactionsDb = Main.getDBConnector(a, "transactions-sql-file");
        TransactionStore transactions = JdbcTransactionStore.build(transactionsDb, sqlCommands);
        BlockRequestAuthoriser authoriser = (c, b, s, auth) -> Futures.of(true);
        BlockMetadataStore meta = Builder.buildBlockMetadata(a);
        Supplier<Connection> usageDb = Main.getDBConnector(a, "space-usage-sql-file");
        UsageStore usage = new JdbcUsageStore(usageDb, sqlCommands);
        Supplier<Connection> statusDb = Main.getDBConnector(a, "partition-status-file");
        PartitionStatus partitioned = new JdbcPartitionStatus(statusDb, sqlCommands);
        JavaPoster p2pHttpProxy = Builder.buildP2pHttpProxy(a);
        ContentAddressedStorageProxy p2pHttpFallback = new ContentAddressedStorageProxy.HTTP(p2pHttpProxy);
        p2pHttpFallback = Builder.buildP2PBlockRetrieverForS3(a, usage, hasher, p2pHttpFallback);
        S3BlockStorage s3 = new S3BlockStorage(config, List.of(Cid.decode(a.getArg("ipfs.id"))),
                BlockStoreProperties.empty(), "localhost:8000", transactions, authoriser, null, meta, usage,
                new RamBlockCache(1024, 100),
                new FileBlockBuffer(a.fromPeergosDir("s3-block-buffer-dir", "block-buffer"), usage),
                Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE,
                versioned, a.getPeergosDir(), partitioned, hasher,
                new RAMStorage(hasher), p2pHttpFallback, Builder.buildCborMirror(a, usage, hasher), false);
        JdbcIpnsAndSocial rawPointers = new JdbcIpnsAndSocial(database, sqlCommands);

        MutablePointers localPointers = UserRepository.build(s3, rawPointers, hasher);
        Multihash pkiServerNodeId = Builder.getPkiServerId(a);
        MutablePointersProxy proxingMutable = new HttpMutablePointers(p2pHttpProxy, pkiServerNodeId);
        LinkRetrievalCounter linkCounts = new JdbcLinkRetrievalcounter(Main.getDBConnector(a, "link-counts-sql-file", database), sqlCommands);
        JdbcIpnsAndSocial rawSocial = new JdbcIpnsAndSocial(Builder.getDBConnector(a, "social-sql-file", database), sqlCommands);
        String listeningHost = a.getArg(Main.LISTEN_HOST.name, "localhost");
        int webPort = a.getInt("port");
        Optional<String> tlsHostname = a.hasArg("tls.keyfile.password") ? Optional.of(listeningHost) : Optional.empty();
        Optional<String> publicHostname = tlsHostname.isPresent() ? tlsHostname : a.getOptionalArg("public-domain");
        Origin origin = new Origin(publicHostname.map(host -> (Main.isLanIP(host) ? "http://" : "https://") + host).orElse("http://localhost:" + webPort));
        String rpId = publicHostname.orElse("localhost");
        JdbcAccount rawAccount = new JdbcAccount(Builder.getDBConnector(a, "account-sql-file", database), sqlCommands, origin, rpId);
        Account account = new AccountWithStorage(s3, localPointers, rawAccount);
        boolean isPki = false;
        InetSocketAddress userAPIAddress = new InetSocketAddress(listeningHost, webPort);
        boolean localhostApi = userAPIAddress.getHostName().equals("localhost");
        QuotaAdmin userQuotas = Main.buildSpaceQuotas(a, s3,
                Main.getDBConnector(a, "space-requests-sql-file", database),
                Main.getDBConnector(a, "quotas-sql-file", database), isPki, localhostApi);
        JdbcBatCave batStore = new JdbcBatCave(Main.getDBConnector(a, "bat-store", database), sqlCommands);

        CoreNode core = Builder.buildCorenode(a, s3, transactions, rawPointers, localPointers, proxingMutable,
                rawSocial, usage, userQuotas, rawAccount, batStore, account, linkCounts, crypto);

        s3.setPki(core);
        if (a.hasArg("integrity-check")) {
            if (a.hasArg("username"))
                GarbageCollector.checkUserIntegrity(a.getArg("username"), s3, meta, rawPointers, usage, core, a.getBoolean("fix-metadata", false), hasher);
            else
                GarbageCollector.checkIntegrity(s3, meta, rawPointers, usage, core, a.getBoolean("fix-metadata", false), hasher);
            return;
        }
        System.out.println("Performing GC on S3 block store...");
        s3.collectGarbage(rawPointers, usage, core, meta, versioned);
    }

    @Override
    public String toString() {
        return "S3BlockStore[" + bucket + ":" + folder + "]";
    }
}
