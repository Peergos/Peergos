package peergos.shared.storage;

import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.corenode.Proxy;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.hamt.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.io.ipfs.api.*;
import peergos.shared.io.ipfs.bases.Multibase;
import peergos.shared.routing.IdentityKeys;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.io.*;
import java.net.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.*;

public interface ContentAddressedStorage {

    boolean DEBUG_GC = false;
    int MAX_BLOCK_SIZE  = Fragment.MAX_LENGTH_WITH_BAT_PREFIX;
    int MAX_BLOCK_AUTHS = 50;
    /** The most a single bulk/commit request body may be, which is what a server in front of a proxy
     *  will accept. A commit bigger than this is split, so it is also the peak memory one commit
     *  costs the server while it is being applied. */
    int MAX_BULK_COMMIT_SIZE = 2 * 1024 * 1024;
    /** The most blocks a single bulk/commit may name. Bytes alone don't bound the work: the server
     *  hashes every block and checks every link, so a commit of many tiny blocks - deleting a large
     *  folder writes a lot of small champ nodes - would hold a request open far too long. */
    int MAX_BULK_COMMIT_BLOCKS = 1000;
    int MAX_CHAMP_GETS = 20;
    long MAX_CHAMP_LOOKUP_BYTES = 32 * 1024 * 1024;
    /** The slowest upload we keep waiting for, in bytes per second, which is a 64 kbit/s link.
     *  Anything slower than this times out and is retried rather than finishing. */
    int MIN_UPLOAD_BYTES_PER_SECOND = 8_000;

    /** How long to wait for a write of this many bytes to be answered.
     *
     *  Every write needs a timeout, however big: a request whose stream is lost - an http2 proxy
     *  rotating the connection under us drops any request it hadn't started, and the java client
     *  doesn't retry those - is never answered and never fails, so an upload with no timeout stops
     *  there for good. A fixed one can't do it, because the wait covers sending the body: 1MiB on a
     *  slow link takes minutes, and a timeout shorter than that fails the write every time it is
     *  retried. So the body's own transfer time at the slowest rate we support is added to it.
     */
    static int writeTimeoutMillis(int baseMillis, int bodyBytes) {
        return (int) (baseMillis + (long) bodyBytes * 1000 / MIN_UPLOAD_BYTES_PER_SECOND);
    }

    default CompletableFuture<BlockStoreProperties> blockStoreProperties() {
        return Futures.of(BlockStoreProperties.empty());
    }

    CompletableFuture<String> linkHost(PublicKeyHash owner);

    /**
     *  Clear any block caches
     */
    default void clearBlockCache() {}

    /**
     *
     * @return an instance of the same type that doesn't do any cross domain requests
     */
    ContentAddressedStorage directToOrigin();

    Optional<BlockCache> getBlockCache();

    default CompletableFuture<List<PresignedUrl>> authReads(PublicKeyHash owner, List<BlockMirrorCap> blocks) {
        return Futures.errored(new IllegalStateException("Unimplemented call!"));
    }

    default CompletableFuture<List<PresignedUrl>> authWrites(PublicKeyHash owner,
                                                             PublicKeyHash writer,
                                                             List<byte[]> signedHashes,
                                                             List<Integer> blockSizes,
                                                             List<List<BatId>> batIds,
                                                             boolean isRaw,
                                                             TransactionId tid) {
        return Futures.errored(new IllegalStateException("Unimplemented call!"));
    }

    /** Authorise a batch of raw block writes with one signature over the whole list, rather than one
     *  signature per block. The v1 call above is unchanged and still served.
     */
    default CompletableFuture<List<PresignedUrl>> authWrites(PublicKeyHash owner,
                                                             PublicKeyHash writer,
                                                             BlockWriteAuth auth,
                                                             boolean isRaw,
                                                             TransactionId tid) {
        return Futures.errored(new IllegalStateException("Unimplemented call!"));
    }

    /** Write raw blocks that are too big to travel inside a commit.
     *
     *  Takes the signer rather than a signature per block, because authorisation here is per batch:
     *  where the server supports it this costs one signature per call instead of one per block.
     *  The default keeps the old behaviour, so a store that doesn't override it is unaffected.
     */
    /** Write cbor blocks, authorising the batch with one signature rather than one per block.
     *
     *  The default keeps the old behaviour, so a store that doesn't override it is unaffected.
     */
    default CompletableFuture<List<Cid>> putBatch(PublicKeyHash owner,
                                                  SigningPrivateKeyAndPublicHash signer,
                                                  List<byte[]> blocks,
                                                  TransactionId tid,
                                                  Hasher hasher) {
        return Futures.combineAllInOrder(blocks.stream()
                        .map(b -> hasher.sha256(b).thenCompose(h -> signer.secret.signMessage(h, SigningDomain.BLOCK)))
                        .collect(Collectors.toList()))
                .thenCompose(sigs -> put(owner, signer.publicKeyHash, sigs, blocks, tid));
    }

    default CompletableFuture<List<Cid>> putRawBatch(PublicKeyHash owner,
                                                     SigningPrivateKeyAndPublicHash signer,
                                                     List<byte[]> blocks,
                                                     TransactionId tid,
                                                     ProgressConsumer<Long> progress,
                                                     Hasher hasher) {
        return Futures.combineAllInOrder(blocks.stream()
                        .map(b -> hasher.sha256(b).thenCompose(h -> signer.secret.signMessage(h, SigningDomain.BLOCK)))
                        .collect(Collectors.toList()))
                .thenCompose(sigs -> putRaw(owner, signer.publicKeyHash, sigs, blocks, tid, progress));
    }

    /** Write a batch of blocks authorised by a single signature.
     *
     *  Carries the batch rather than the blocks so it can be forwarded to the owner's home server
     *  intact: the blocks have no signature of their own, so they cannot go through the per block
     *  endpoints once the batch signature has been stripped off.
     */
    default CompletableFuture<List<Cid>> putBatch(PublicKeyHash owner,
                                                  PublicKeyHash writer,
                                                  BlockWriteBatch batch,
                                                  boolean isRaw,
                                                  TransactionId tid) {
        return Futures.errored(new IllegalStateException("Unimplemented call!"));
    }

    /** Apply a whole logical write - every block and every pointer update it consists of - in one call.
     *
     *  The server verifies the commit is closed and that every block is reachable from the newly signed
     *  root, which is what authenticates the blocks in place of a signature each. Either all of it is
     *  applied or none of it is.
     *
     * @return the hashes of the blocks written, in the order they appear in the commit
     */
    default CompletableFuture<List<Cid>> bulkCommit(PublicKeyHash owner, BulkCommit commit) {
        return Futures.errored(new IllegalStateException("Unimplemented call!"));
    }

    default CompletableFuture<Cid> put(PublicKeyHash owner,
                                       SigningPrivateKeyAndPublicHash writer,
                                       byte[] block,
                                       Hasher hasher,
                                       TransactionId tid) {
        return putBatch(owner, writer, Collections.singletonList(block), tid, hasher)
                .thenApply(hashes -> hashes.get(0));
    }

    default CompletableFuture<Cid> put(PublicKeyHash owner,
                                       PublicKeyHash writer,
                                       byte[] signature,
                                       byte[] block,
                                       TransactionId tid) {
        return put(owner, writer, Collections.singletonList(signature), Collections.singletonList(block), tid)
                .thenApply(hashes -> hashes.get(0));
    }

    default CompletableFuture<Cid> putRaw(PublicKeyHash owner,
                                          PublicKeyHash writer,
                                          byte[] signature,
                                          byte[] block,
                                          TransactionId tid,
                                          ProgressConsumer<Long> progressConsumer) {
        return putRaw(owner, writer, Collections.singletonList(signature), Collections.singletonList(block), tid, progressConsumer)
                .thenApply(hashes -> hashes.get(0));
    }

    /**
     *
     * @return The identity (hash of the public key) of this server
     */
    CompletableFuture<Cid> id();

    /**
     *
     * @return All previous and current identities (hash of the public key) of this server
     */
    CompletableFuture<List<Cid>> ids();

    /**
     *
     * @param owner
     * @return A new transaction id that can be used to group writes together and protect them from being garbage
     * collected before they have been pinned.
     */
    CompletableFuture<TransactionId> startTransaction(PublicKeyHash owner);

    /**
     * Release all associated objects from this transaction to allow them to be garbage collected if they haven't been
     * pinned.
     * @param owner
     * @param tid
     * @return
     */
    CompletableFuture<Boolean> closeTransaction(PublicKeyHash owner, TransactionId tid);

    /**
     *
     * @param owner The owner of these blocks of data
     * @param writer The public signing key authorizing these writes, which must be owned by the owner key
     * @param signedHashes The signatures of the sha256 of each block being written (by the writer)
     * @param blocks The blocks to write
     * @param tid The transaction to group these writes under
     * @return
     */
    CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                     PublicKeyHash writer,
                                     List<byte[]> signedHashes,
                                     List<byte[]> blocks,
                                     TransactionId tid);


    /**
     * @param owner
     * @param hash
     * @return The data with the requested hash, deserialized into cbor, or Optional.empty() if no object can be found
     */
    CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat);

    /**
     * Write a block of data that is just raw bytes, not ipld structured cbor
     * @param owner
     * @param writer
     * @param signedHashes
     * @param blocks
     * @param tid
     * @param progressCounter
     * @return
     */
    CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                        PublicKeyHash writer,
                                        List<byte[]> signedHashes,
                                        List<byte[]> blocks,
                                        TransactionId tid,
                                        ProgressConsumer<Long> progressCounter);

    /**
     * Get a block of data that is not in ipld cbor format, just raw bytes
     *
     * @param owner
     * @param hash
     * @return
     */
    CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat);

    CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner,
                                                   Cid root,
                                                   List<ChunkMirrorCap> caps,
                                                   Optional<Cid> committedRoot);

    /** The block, if this or a layer below holds it without a network call */
    default Optional<byte[]> getLocal(Cid hash) {
        return Optional.empty();
    }

    default CompletableFuture<Cid> getChampRoot(Optional<Cid> committedRoot,
                                                Cid root,
                                                PublicKeyHash owner,
                                                ContentAddressedStorage target) {
        return committedRoot.isPresent() ?
                target.get(owner, committedRoot.get(), Optional.empty())
                        .thenApply(ropt -> ropt.map(WriterData::fromCbor)
                                .flatMap(wd -> wd.tree.map(t -> (Cid)t))
                                .orElse(root)) :
                Futures.of(root);
    }

    default CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner,
                                                           Cid root,
                                                           List<ChunkMirrorCap> caps,
                                                           Optional<Cid> committedRoot,
                                                           Hasher hasher) {
        // Cache must hold all path nodes for every cap: depth * caps + value blocks.
        // With BIT_WIDTH=3 (branching=8) and up to MAX_CHAMP_GETS caps, depth can reach ~10,
        // so caps.size() * 16 gives a safe upper bound with room to spare.
        CachingStorage cache = new CachingStorage(this, Math.max(100, caps.size() * 16), 1024 * 1024, MAX_CHAMP_LOOKUP_BYTES);
        return Futures.combineAll(caps.stream().map(cap -> Futures.asyncExceptionally(
                                () -> ChampWrapper.create(owner, root, Optional.empty(), x -> Futures.of(x.data), cache, hasher, c -> (CborObject.CborMerkleLink) c),
                                t -> getChampRoot(committedRoot, root, owner, cache)
                                        .thenCompose(champRoot -> ChampWrapper.create(owner, champRoot, Optional.empty(), x -> Futures.of(x.data), cache, hasher, c -> (CborObject.CborMerkleLink) c))
                        )
                        .thenCompose(tree -> tree.get(cap.mapKey))
                        .thenApply(c -> c.map(x -> x.target).map(MaybeMultihash::of).orElse(MaybeMultihash.empty()))
                        .thenCompose(btreeValue -> {
                            if (btreeValue.isPresent())
                                return cache.get(owner, (Cid) btreeValue.get(), cap.bat);
                            return Futures.of(Optional.empty());
                        })).collect(Collectors.toList()))
                .thenApply(x -> new ArrayList<>(cache.getCached()));
    }

    /**
     * Get the size in bytes of the object with the requested hash
     * @param block The hash of the object
     * @return The size in bytes, or Optional.empty() if it cannot be found.
     */
    CompletableFuture<Optional<Integer>> getSize(PublicKeyHash owner, Multihash block);

    CompletableFuture<IpnsEntry> getIpnsEntry(Multihash signer);

    CompletableFuture<EncryptedCapability> getSecretLink(SecretLink link);

    CompletableFuture<LinkCounts> getLinkCounts(String owner, LocalDateTime after, BatWithId mirrorBat);

    default CompletableFuture<Cid> hashToCid(byte[] input, boolean isRaw, Hasher hasher) {
        return hasher.sha256(input)
                .thenApply(hash -> buildCid(hash, isRaw));
    }

    default Cid buildCid(byte[] sha256, boolean isRaw) {
        return new Cid(Cid.V1, isRaw ? Cid.Codec.Raw : Cid.Codec.DagCbor, Multihash.Type.sha2_256, sha256);
    }

    default CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash owner,
                                                                        List<Cid> hashes,
                                                                        List<BatWithId> bats,
                                                                        Hasher h,
                                                                        ProgressConsumer<Long> monitor,
                                                                        double spaceIncreaseFactor) {
        return NetworkAccess.downloadFragments(owner, hashes, bats, this, h, monitor, spaceIncreaseFactor);
    }

    /** Start or rejoin reading a chunk's blocks, returning them all if they arrive soon, and otherwise how many bytes have */
    default CompletableFuture<ChunkBlocks> readChunkBlocks(PublicKeyHash owner, List<BlockMirrorCap> caps) {
        return Futures.errored(new IllegalStateException("Unimplemented call!"));
    }

    default CompletableFuture<PublicKeyHash> putSigningKey(byte[] signature,
                                                           PublicKeyHash owner,
                                                           PublicSigningKey newKey,
                                                           TransactionId tid) {
        return putSigningKey(signature, owner, owner, newKey, tid);
    }

    default CompletableFuture<PublicKeyHash> putSigningKey(byte[] signature,
                                                           PublicKeyHash owner,
                                                           PublicKeyHash writer,
                                                           PublicSigningKey newKey,
                                                           TransactionId tid) {
        return CompletableFuture.completedFuture(hashKey(newKey));
    }

    /** Store a new signing key, authorised by an existing writer of the owner, and return its hash.
     *  Keys that are inlined in their hash need no block.
     */
    default CompletableFuture<PublicKeyHash> putSigningKey(PublicKeyHash owner,
                                                           SigningPrivateKeyAndPublicHash parent,
                                                           PublicSigningKey newKey,
                                                           Hasher hasher,
                                                           TransactionId tid) {
        PublicKeyHash hash = hashKey(newKey);
        if (hash.isIdentity())
            return Futures.of(hash);
        return put(owner, parent, newKey.serialize(), hasher, tid)
                .thenApply(cid -> {
                    if (! cid.equals(hash.target))
                        throw new IllegalStateException("Stored signing key under " + cid + " but its hash is " + hash);
                    return hash;
                });
    }

    /** Ed25519 and SLH-DSA keys are small enough to inline; any other key is referred to by the sha256 of its block. */
    static PublicKeyHash hashKey(PublicSigningKey key) {
        byte[] raw = key.serialize();
        if (key.type() == PublicSigningKey.Type.Ed25519 || key.type() == PublicSigningKey.Type.SlhdsaSha2_128f)
            return new PublicKeyHash(new Cid(1, Cid.Codec.DagCbor, Multihash.Type.id, raw));
        Sha256 sha256 = new Sha256();
        sha256.update(raw);
        return new PublicKeyHash(new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, sha256.digest()));
    }

    default CompletableFuture<PublicKeyHash> putBoxingKey(PublicKeyHash owner,
                                                          byte[] signature,
                                                          PublicBoxingKey key,
                                                          TransactionId tid) {
        byte[] rawKey = key.toCbor().toByteArray();
        if (rawKey.length <= Multihash.MAX_IDENTITY_HASH_SIZE)
            return Futures.of(new PublicKeyHash(Cid.buildCidV1(Cid.Codec.DagCbor, Multihash.Type.id, rawKey)));
        return put(owner, owner, signature, rawKey, tid)
                .thenApply(PublicKeyHash::new);
    }

    /** Where the current key of an identity that rotated comes from. Every storage that wraps another passes its
     *  target's on, so a wrapper can never fall back to the key in the hash after a rotation.
     */
    IdentityKeys identityKeys();

    default CompletableFuture<Optional<PublicSigningKey>> getSigningKey(PublicKeyHash owner, PublicKeyHash hash) {
        if (hash.equals(owner) && hash.isIdentity())
            return identityKeys().rotated(hash)
                    .thenCompose(rotated -> rotated.isPresent() ?
                            Futures.of(rotated) :
                            getInlineSigningKey(owner, hash));
        return getInlineSigningKey(owner, hash);
    }

    /** The key a hash names, which is not an identity's current key once it has rotated. */
    default CompletableFuture<Optional<PublicSigningKey>> getInlineSigningKey(PublicKeyHash owner, PublicKeyHash hash) {
        if (hash.isIdentity())
            return Futures.of(Optional.of(PublicSigningKey.fromCbor(CborObject.fromByteArray(hash.getHash()))));
        Optional<PublicSigningKey> cached = SigningKeyCache.get(hash);
        if (cached.isPresent())
            return Futures.of(cached);
        return get(owner, hash.target, Optional.empty())
                .thenApply(opt -> Optional.ofNullable(opt).orElse(Optional.empty()).map(PublicSigningKey::fromCbor))
                .thenApply(keyOpt -> {
                    // legacy Ed25519 keys in blocks aren't necessarily canonical cbor, so only check other types
                    if (keyOpt.isPresent() && keyOpt.get().type() != PublicSigningKey.Type.Ed25519) {
                        if (! hashKey(keyOpt.get()).equals(hash))
                            throw new IllegalStateException("Signing key doesn't match its hash " + hash);
                        SigningKeyCache.put(hash, keyOpt.get());
                    }
                    return keyOpt;
                });
    }

    default CompletableFuture<Optional<PublicBoxingKey>> getBoxingKey(PublicKeyHash owner, PublicKeyHash hash) {
        return (hash.isIdentity() ?
                CompletableFuture.completedFuture(Optional.of(CborObject.fromByteArray(hash.getHash()))) :
                get(owner, hash.target, Optional.empty()))
                .thenApply(opt -> Optional.ofNullable(opt).orElse(Optional.empty()).map(PublicBoxingKey::fromCbor));
    }

    class HTTP implements ContentAddressedStorage {

        private final HttpPoster poster;

        @Override
        public IdentityKeys identityKeys() {
            return IdentityKeys.INLINE;
        }
        public static final String apiPrefix = "api/v0/";
        public static final String ID = "id";
        public static final String IDS = "ids";
        public static final String LINK_HOST = "link-host";
        public static final String BLOCKSTORE_PROPERTIES = "blockstore/props";
        public static final String AUTH_READS = "blockstore/auth-reads";
        public static final String AUTH_WRITES = "blockstore/auth";
        public static final String AUTH_WRITES_V2 = "blockstore/auth/v2";
        public static final String TRANSACTION_START = "transaction/start";
        public static final String TRANSACTION_CLOSE = "transaction/close";
        public static final String CHAMP_GET = "champ/get";
        public static final String CHAMP_GET_BULK = "champ/get/bulk";
        public static final String LINK_GET = "link/get";
        public static final String LINK_COUNTS = "link/counts";
        public static final String BLOCK_PUT = "block/put";
        public static final String BLOCK_PUT_BULK = "block/put/bulk";
        public static final String BLOCK_PUT_BULK_V2 = "block/put/bulk/v2";
        public static final String BULK_COMMIT = "bulk/commit";
        public static final String BLOCK_GET = "block/get";
        public static final String CHUNK_GET = "chunk/get";
        public static final String BLOCK_RM = "block/rm";
        public static final String BLOCK_RM_BULK = "block/rm/bulk";
        public static final String BLOOM_ADD = "bloom/add";
        public static final String BLOCK_PRESENT = "block/has";
        public static final String BLOCK_STAT = "block/stat";
        public static final String BLOCK_STAT_BULK = "block/stat/bulk";
        public static final String REFS_LOCAL = "refs/local";
        public static final String IPNS_GET = "ipns/get";

        private final boolean isPeergosServer;
        private final Hasher hasher;
        private final Random r = new Random();
        private volatile boolean batchSignedPutSupported = true;

        public HTTP(HttpPoster poster, boolean isPeergosServer, Hasher hasher) {
            this.poster = poster;
            this.isPeergosServer = isPeergosServer;
            this.hasher = hasher;
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }

        private static Cid getObjectHash(Object rawJson) {
            Map json = (Map)rawJson;
            String hash = (String)json.get("Hash");
            if (hash == null) {
                Object val = json.get("Key");
                if (val instanceof  String)
                    hash = (String) val;
                else if (val instanceof Map)
                    hash = (String) ((Map)val).get("/");
                else
                    throw new IllegalStateException("Couldn't parse hash from response!");
            }
            return Cid.decode(hash);
        }

        private static String encode(String component) {
            try {
                return URLEncoder.encode(component, "UTF-8");
            } catch (UnsupportedEncodingException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public CompletableFuture<Cid> id() {
            return poster.get(apiPrefix + ID)
                    .thenApply(raw -> Cid.decodePeerId((String)((Map)JSONParser.parse(new String(raw))).get("ID")));
        }

        @Override
        public CompletableFuture<List<Cid>> ids() {
            return poster.get(apiPrefix + IDS)
                    .thenApply(raw -> ((List<String>)((Map)JSONParser.parse(new String(raw))).get("IDS"))
                            .stream()
                            .map(Cid::decodePeerId)
                            .collect(Collectors.toList()));
        }

        @Override
        public CompletableFuture<String> linkHost(PublicKeyHash owner) {
            if (! isPeergosServer)
                return Futures.of("localhost");
            return poster.get(apiPrefix + LINK_HOST + "?owner=" + encode(owner.toString()))
                    .thenApply(raw -> new String(raw));
        }

        @Override
        public CompletableFuture<BlockStoreProperties> blockStoreProperties() {
            if (! isPeergosServer)
                return Futures.of(BlockStoreProperties.empty());
            return poster.get(apiPrefix + BLOCKSTORE_PROPERTIES)
                    .thenApply(raw -> BlockStoreProperties.fromCbor(CborObject.fromByteArray(raw)));
        }

        @Override
        public CompletableFuture<ChunkBlocks> readChunkBlocks(PublicKeyHash owner, List<BlockMirrorCap> caps) {
            return poster.postUnzip(apiPrefix + CHUNK_GET + "?owner=" + encode(owner.toString()), new CborObject.CborList(caps).serialize(), 60_000)
                    .thenApply(raw -> ChunkBlocks.fromCbor(CborObject.fromByteArray(raw)));
        }

        @Override
        public CompletableFuture<List<PresignedUrl>> authReads(PublicKeyHash owner, List<BlockMirrorCap> blocks) {
            if (! isPeergosServer)
                return Futures.errored(new IllegalStateException("Cannot auth reads when not talking to a Peergos server!"));
            return poster.postUnzip(apiPrefix + AUTH_READS + "?owner=" + encode(owner.toString()), new CborObject.CborList(blocks).serialize())
                    .thenApply(raw -> ((CborObject.CborList)CborObject.fromByteArray(raw)).value
                            .stream()
                            .map(PresignedUrl::fromCbor)
                            .collect(Collectors.toList()));
        }

        @Override
        public CompletableFuture<List<PresignedUrl>> authWrites(PublicKeyHash owner,
                                                                PublicKeyHash writer,
                                                                List<byte[]> signedHashes,
                                                                List<Integer> blockSizes,
                                                                List<List<BatId>> batIds,
                                                                boolean isRaw,
                                                                TransactionId tid) {
            if (! isPeergosServer)
                return Futures.errored(new IllegalStateException("Cannot auth writes when not talking to a Peergos server!"));
            List<Long> sizes = blockSizes.stream()
                    .map(Integer::longValue)
                    .collect(Collectors.toList());
            WriteAuthRequest req = new WriteAuthRequest(signedHashes, sizes, batIds);
            return poster.postUnzip(apiPrefix + AUTH_WRITES + "?owner=" + encode(owner.toString())
                    + "&writer=" + encode(writer.toString())
                    + "&transaction=" + encode(tid.toString())
                    + "&raw=" + isRaw, req.serialize(), 60_000)
                    .thenApply(raw -> ((CborObject.CborList)CborObject.fromByteArray(raw)).value
                            .stream()
                            .map(PresignedUrl::fromCbor)
                            .collect(Collectors.toList()));
        }

        @Override
        public CompletableFuture<List<PresignedUrl>> authWrites(PublicKeyHash owner,
                                                                PublicKeyHash writer,
                                                                BlockWriteAuth auth,
                                                                boolean isRaw,
                                                                TransactionId tid) {
            if (! isPeergosServer)
                return Futures.errored(new IllegalStateException("Cannot auth writes when not talking to a Peergos server!"));
            return poster.postUnzip(apiPrefix + AUTH_WRITES_V2 + "?owner=" + encode(owner.toString())
                            + "&writer=" + encode(writer.toString())
                            + "&transaction=" + encode(tid.toString())
                            + "&raw=" + isRaw, auth.serialize(), 60_000)
                    .thenApply(raw -> ((CborObject.CborList) CborObject.fromByteArray(raw)).value
                            .stream()
                            .map(PresignedUrl::fromCbor)
                            .collect(Collectors.toList()));
        }

        @Override
        public CompletableFuture<TransactionId> startTransaction(PublicKeyHash owner) {
            if (! isPeergosServer)
                return CompletableFuture.completedFuture(new TransactionId(Long.toString(r.nextInt(Integer.MAX_VALUE))));
            return poster.get(apiPrefix + TRANSACTION_START + "?owner=" + encode(owner.toString()))
                    .thenApply(raw -> new TransactionId(new String(raw)));
        }

        @Override
        public CompletableFuture<Boolean> closeTransaction(PublicKeyHash owner, TransactionId tid) {
            if (! isPeergosServer)
                return CompletableFuture.completedFuture(true);
            return poster.get(apiPrefix + TRANSACTION_CLOSE + "?arg=" + tid.toString() + "&owner=" + encode(owner.toString()))
                    .thenApply(raw -> new String(raw).equals("1"));
        }

        @Override
        public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner, Cid root, List<ChunkMirrorCap> caps, Optional<Cid> committedRoot) {
            if (! isPeergosServer) {
                return getChampLookup(owner, root, caps, committedRoot, hasher);
            }
            if (caps.isEmpty())
                return Futures.of(Collections.emptyList());
            // Base64, not base58: the caps run to a few KB, and base58 encodes in time
            // quadratic in the length (tens of ms per request in the browser). The server
            // decodes any multibase prefix. Url-encoded for the + and / of the alphabet.
            CborObject.CborList capsCbor = new CborObject.CborList(caps.stream()
                    .map(ChunkMirrorCap::toCbor)
                    .collect(Collectors.toList()));
            return poster.get(apiPrefix + CHAMP_GET_BULK + "?arg=" + root.toString()
                            + "&owner=" + encode(owner.toString())
                            + "&caps=" + encode(Multibase.encode(Multibase.Base.Base64, capsCbor.serialize())))
                    .thenApply(CborObject::fromByteArray)
                    .thenApply(c -> (CborObject.CborList)c)
                    .thenApply(res -> res.map(c -> ((CborObject.CborByteArray)c).value));
        }

        @Override
        public CompletableFuture<EncryptedCapability> getSecretLink(SecretLink link) {
            return poster.get(apiPrefix + LINK_GET
                    + "?label=" + link.labelString()
                    + "&owner=" + encode(link.owner.toString())
            ).thenApply(CborObject::fromByteArray)
                    .thenApply(EncryptedCapability::fromCbor);
        }

        @Override
        public CompletableFuture<LinkCounts> getLinkCounts(String owner, LocalDateTime after, BatWithId mirrorBat) {
            return poster.get(apiPrefix + LINK_COUNTS
                    + "?after=" + after.toEpochSecond(ZoneOffset.UTC)
                    + "&bat=" + mirrorBat.encode()
                    + "&owner=" + owner
            ).thenApply(CborObject::fromByteArray)
                    .thenApply(LinkCounts::fromCbor);
        }

        @Override
        public CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                                PublicKeyHash writer,
                                                List<byte[]> signedHashes,
                                                List<byte[]> blocks,
                                                TransactionId tid) {
            return bulkPut(owner, writer, signedHashes, blocks, "dag-cbor", tid, x -> {});
        }

        @Override
        public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                                   PublicKeyHash writer,
                                                   List<byte[]> signatures,
                                                   List<byte[]> blocks,
                                                   TransactionId tid,
                                                   ProgressConsumer<Long> progressConsumer) {
            return bulkPut(owner, writer, signatures, blocks, "raw", tid, progressConsumer)
                    .thenApply(hashes -> {
                        if (DEBUG_GC)
                            System.out.println("Added blocks: " + hashes);
                        return hashes;
                    });
        }

        @Override
        public CompletableFuture<List<Cid>> putBatch(PublicKeyHash owner,
                                                     SigningPrivateKeyAndPublicHash signer,
                                                     List<byte[]> blocks,
                                                     TransactionId tid,
                                                     Hasher hasher) {
            if (! isPeergosServer || ! batchSignedPutSupported)
                return ContentAddressedStorage.super.putBatch(owner, signer, blocks, tid, hasher);
            return batchSignedPut(owner, signer, blocks, false, tid, null, hasher,
                    () -> ContentAddressedStorage.super.putBatch(owner, signer, blocks, tid, hasher));
        }

        /** Post the batch with one signature over the whole list, falling back to a signature per
         *  block against a server that predates the call. */
        @Override
        public CompletableFuture<List<Cid>> putRawBatch(PublicKeyHash owner,
                                                        SigningPrivateKeyAndPublicHash signer,
                                                        List<byte[]> blocks,
                                                        TransactionId tid,
                                                        ProgressConsumer<Long> progress,
                                                        Hasher hasher) {
            if (! isPeergosServer || ! batchSignedPutSupported)
                return ContentAddressedStorage.super.putRawBatch(owner, signer, blocks, tid, progress, hasher);
            return batchSignedPut(owner, signer, blocks, true, tid, progress, hasher,
                    () -> ContentAddressedStorage.super.putRawBatch(owner, signer, blocks, tid, progress, hasher));
        }

        private CompletableFuture<List<Cid>> batchSignedPut(PublicKeyHash owner,
                                                            SigningPrivateKeyAndPublicHash signer,
                                                            List<byte[]> blocks,
                                                            boolean isRaw,
                                                            TransactionId tid,
                                                            ProgressConsumer<Long> progress,
                                                            Hasher hasher,
                                                            Supplier<CompletableFuture<List<Cid>>> perBlockSigned) {
            List<CompletableFuture<List<Cid>>> futures = groupBySize(blocks).stream()
                    .map(group -> Futures.combineAllInOrder(group.stream()
                                    .map(b -> hasher.hash(b, isRaw))
                                    .collect(Collectors.toList()))
                            .thenCompose(hashes -> BlockWriteAuth.payload(owner, hashes, hasher)
                                    .thenCompose(payload -> signer.secret.signMessage(payload, SigningDomain.BLOCK_WRITE_AUTH)))
                            .thenCompose(sig -> putBatch(owner, signer.publicKeyHash,
                                    new BlockWriteBatch(group, (byte[]) sig), isRaw ? "raw" : "dag-cbor", tid))
                            .thenApply(cids -> {
                                if (progress != null)
                                    group.forEach(b -> progress.accept((long) b.length));
                                return cids;
                            }))
                    .collect(Collectors.toList());
            return Futures.asyncExceptionally(
                    () -> Futures.combineAllInOrder(futures)
                            .thenApply(gs -> gs.stream().flatMap(List::stream).collect(Collectors.toList())),
                    t -> {
                        if (! Exceptions.isUnimplemented(t))
                            return Futures.errored(t);
                        batchSignedPutSupported = false;
                        return perBlockSigned.get();
                    });
        }

        private static List<List<byte[]>> groupBySize(List<byte[]> blocks) {
            List<List<byte[]>> grouped = new ArrayList<>();
            int used = 0;
            for (byte[] block : blocks) {
                if (grouped.isEmpty() || used + block.length > MAX_BLOCK_SIZE) {
                    grouped.add(new ArrayList<>());
                    used = 0;
                }
                grouped.get(grouped.size() - 1).add(block);
                used += block.length;
            }
            return grouped;
        }

        @Override
        public CompletableFuture<List<Cid>> putBatch(PublicKeyHash owner,
                                                     PublicKeyHash writer,
                                                     BlockWriteBatch batch,
                                                     boolean isRaw,
                                                     TransactionId tid) {
            return putBatch(owner, writer, batch, isRaw ? "raw" : "dag-cbor", tid);
        }

        private CompletableFuture<List<Cid>> putBatch(PublicKeyHash owner,
                                                      PublicKeyHash writer,
                                                      BlockWriteBatch batch,
                                                      String format,
                                                      TransactionId tid) {
            byte[] body = batch.serialize();
            return Futures.asyncExceptionally(() -> poster.post(apiPrefix + BLOCK_PUT_BULK_V2 + "?format=" + format
                                            + "&owner=" + encode(owner.toString())
                                            + "&transaction=" + encode(tid.toString())
                                            + "&writer=" + encode(writer.toString()),
                                    body, false, writeTimeoutMillis(30_000, body.length))
                            .thenApply(bytes -> ((CborObject.CborList) CborObject.fromByteArray(bytes))
                                    .map(c -> (Cid) ((CborObject.CborMerkleLink) c).target)),
                    t -> {
                        String msg = t.getMessage();
                        if (msg != null && msg.contains("Storage+quota+reached"))
                            return Futures.errored(new StorageQuotaExceededException(msg));
                        return Futures.errored(t);
                    });
        }

        private CompletableFuture<List<Cid>> bulkPut(PublicKeyHash owner,
                                                     PublicKeyHash writer,
                                                     List<byte[]> signatures,
                                                     List<byte[]> blocks,
                                                     String format,
                                                     TransactionId tid,
                                                     ProgressConsumer<Long> progressConsumer) {
            if (isPeergosServer && signatures.stream().anyMatch(s -> s == null || s.length == 0))
                throw new IllegalStateException("Empty signature in block write!");
            List<List<byte[]>> grouped = new ArrayList<>();
            grouped.add(new ArrayList<>());
            List<List<byte[]>> groupedSignatures = new ArrayList<>();
            groupedSignatures.add(new ArrayList<>());
            int totalSizeInGroup = 0;
            for (int i=0; i < blocks.size(); i++) {
                if (totalSizeInGroup + blocks.get(i).length > MAX_BLOCK_SIZE) {
                    grouped.add(new ArrayList<>());
                    groupedSignatures.add(new ArrayList<>());
                    totalSizeInGroup = 0;
                }
                totalSizeInGroup += blocks.get(i).length;
                grouped.get(grouped.size() - 1).add(blocks.get(i));
                groupedSignatures.get(groupedSignatures.size() - 1).add(signatures.get(i));
            }

            List<Integer> sizes = grouped.stream()
                    .map(frags -> frags.stream().mapToInt(f -> f.length).sum())
                    .collect(Collectors.toList());
            List<CompletableFuture<List<Cid>>> futures = IntStream.range(0, grouped.size())
                    .parallel()
                    .mapToObj(i -> put(
                            owner,
                            writer,
                            groupedSignatures.get(i),
                            grouped.get(i),
                            format,
                            tid
                    ).thenApply(hash -> {
                        if (progressConsumer != null)
                            progressConsumer.accept((long) sizes.get(i));
                        return hash;
                    })).collect(Collectors.toList());
            return Futures.combineAllInOrder(futures)
                    .thenApply(groups -> groups.stream()
                            .flatMap(g -> g.stream()).collect(Collectors.toList()));
        }

        private CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                                 PublicKeyHash writer,
                                                 List<byte[]> signatures,
                                                 List<byte[]> blocks,
                                                 String format,
                                                 TransactionId tid) {
            for (byte[] block : blocks) {
                if (block.length > MAX_BLOCK_SIZE)
                    throw new IllegalStateException("Invalid block size: " + block.length
                            + ", blocks must be smaller than 1MiB!");
            }
            int totalSize = blocks.stream().mapToInt(b -> b.length).sum();
            if (totalSize > MAX_BLOCK_SIZE)
                throw new IllegalStateException("Can't write group of blocks with total size bigger than " + MAX_BLOCK_SIZE);
            byte[] body = new BlockWriteGroup(blocks, signatures).serialize();
            int timeoutMillis = writeTimeoutMillis(30_000, body.length);
            return Futures.asyncExceptionally(() -> poster.post(apiPrefix + BLOCK_PUT_BULK + "?format=" + format
                                    + "&owner=" + encode(owner.toString())
                                    + "&transaction=" + encode(tid.toString())
                                    + "&writer=" + encode(writer.toString()),
                            body, false, timeoutMillis)
                    .thenApply(bytes -> JSONParser.parseStream(new String(bytes))
                            .stream()
                            .map(json -> getObjectHash(json))
                            .collect(Collectors.toList()))
                    .thenApply(hashes -> {
                        if (DEBUG_GC)
                            System.out.println("Added blocks: " + hashes);
                        if (hashes.size() != blocks.size())
                            throw new IllegalStateException("Incorrect number of hashes returned from bulk write: " + hashes.size() + " != " + blocks.size());
                        return hashes;
                    }),
                    t -> {
                        String msg = t.getMessage();
                        if (msg.contains("Storage+quota+reached"))
                            return Futures.errored(new StorageQuotaExceededException(msg));
                        return Futures.errored(t);
                    });
        }

        @Override
        public CompletableFuture<List<Cid>> bulkCommit(PublicKeyHash owner, BulkCommit commit) {
            if (! isPeergosServer)
                return Futures.errored(new IllegalStateException("Cannot bulk commit when not talking to a Peergos server!"));
            byte[] body = commit.serialize();
            if (body.length > MAX_BULK_COMMIT_SIZE)
                throw new IllegalStateException("Bulk commit too big: " + body.length);
            return Futures.asyncExceptionally(() -> poster.post(apiPrefix + BULK_COMMIT
                                    + "?owner=" + encode(owner.toString()),
                            body, false, writeTimeoutMillis(60_000, body.length))
                            .thenApply(raw -> ((CborObject.CborList) CborObject.fromByteArray(raw))
                                    .map(c -> (Cid) ((CborObject.CborMerkleLink) c).target)),
                    t -> {
                        String msg = t.getMessage();
                        if (msg != null && msg.contains("Storage+quota+reached"))
                            return Futures.errored(new StorageQuotaExceededException(msg));
                        return Futures.errored(t);
                    });
        }

        @Override
        public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
            if (hash.isIdentity())
                return CompletableFuture.completedFuture(Optional.of(CborObject.fromByteArray(hash.getHash())));
            if (isPeergosServer)
                return poster.get(apiPrefix + BLOCK_GET + "?arg="
                                + hash
                                + "&owner=" + encode(owner.toString())
                                + bat.map(b -> "&bat=" + b.encode()).orElse(""))
                        .thenApply(raw -> raw.length == 0 ? Optional.empty() : Optional.of(CborObject.fromByteArray(raw)));

            return id()
                    .thenCompose(ourId -> bat.map(b -> b.bat.generateAuth(hash, ourId, 300, S3Request.currentDatetime(), bat.get().id, hasher)
                            .thenApply(BlockAuth::encode)).orElse(Futures.of("")))
                    .thenCompose(auth -> poster.get(apiPrefix + BLOCK_GET + "?arg=" + hash
                                    + "&owner=" + encode(owner.toString())
                                    + "&auth=" + auth)
                            .thenApply(raw -> raw.length == 0 ? Optional.empty() : Optional.of(CborObject.fromByteArray(raw))));
        }

        @Override
        public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
            if (hash.isIdentity())
                return CompletableFuture.completedFuture(Optional.of(hash.getHash()));
            if (isPeergosServer)
                return poster.get(apiPrefix + BLOCK_GET + "?arg=" + hash
                                + "&owner=" + encode(owner.toString())
                                + bat.map(b -> "&bat=" + b.encode()).orElse(""))
                        .thenApply(raw -> raw.length == 0 ? Optional.empty() : Optional.of(raw));

            return id()
                    .thenCompose(ourId -> bat.map(b -> b.bat.generateAuth(hash, ourId, 300, S3Request.currentDatetime(), bat.get().id, hasher)
                            .thenApply(BlockAuth::encode)).orElse(Futures.of("")))
                    .thenCompose(auth -> poster.get(apiPrefix + BLOCK_GET + "?arg=" + hash
                            + "&owner=" + encode(owner.toString())
                            + "&auth=" + auth))
                    .thenApply(raw -> raw.length == 0 ? Optional.empty() : Optional.of(raw));
        }

        @Override
        public CompletableFuture<Optional<Integer>> getSize(PublicKeyHash owner, Multihash block) {
            if (block.type == Multihash.Type.id)
                return Futures.of(Optional.of(block.getHash().length));
            return poster.get(apiPrefix + BLOCK_STAT + "?arg=" + block.toString() + "&auth=letmein")
                    .thenApply(raw -> Optional.of((Integer)((Map)JSONParser.parse(new String(raw))).get("Size")));
        }

        @Override
        public CompletableFuture<IpnsEntry> getIpnsEntry(Multihash signer) {
            return poster.get(apiPrefix + IPNS_GET + "?arg=" + signer.toBase58())
                    .thenApply(raw -> IpnsEntry.fromJson(JSONParser.parse(new String(raw))));
        }

        @Override
        public Optional<BlockCache> getBlockCache() {
            return Optional.empty();
        }
    }

    class Proxying implements ContentAddressedStorage {
        private final ContentAddressedStorage local;

        @Override
        public IdentityKeys identityKeys() {
            return local.identityKeys();
        }
        private final ContentAddressedStorageProxy p2p;
        private final List<Cid> ourNodeIds;
        private final CoreNode core;
        private final boolean allowNonLocalLinks, allowNonlocalP2p;
        private final Function<PublicKeyHash, Boolean> isLocal;

        public Proxying(ContentAddressedStorage local,
                        ContentAddressedStorageProxy p2p,
                        List<Cid> ourNodeIds,
                        CoreNode core,
                        boolean allowNonLocalLinks,
                        boolean allowNonlocalP2p,
                        Function<PublicKeyHash, Boolean> isLocal) {
            this.local = local;
            this.p2p = p2p;
            this.ourNodeIds = ourNodeIds;
            this.core = core;
            this.allowNonLocalLinks = allowNonLocalLinks;
            this.allowNonlocalP2p = allowNonlocalP2p;
            this.isLocal = isLocal;
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return new Proxying(local.directToOrigin(), p2p, ourNodeIds, core, allowNonLocalLinks, allowNonlocalP2p, isLocal);
        }

        /** Whether we hold a mirror of this user's data, which we only do for users we have given quota.
         *
         *  This is asked of every owner whose home server isn't us, including keys the pki has never
         *  seen, so an unknown owner is one we have nothing for rather than an error.
         */
        private boolean weMirror(PublicKeyHash owner) {
            try {
                return isLocal.apply(owner);
            } catch (Exception e) {
                return false;
            }
        }

        @Override
        public CompletableFuture<Cid> id() {
            return local.id();
        }

        @Override
        public CompletableFuture<List<Cid>> ids() {
            return local.ids();
        }

        @Override
        public CompletableFuture<BlockStoreProperties> blockStoreProperties() {
            return local.blockStoreProperties();
        }

        @Override
        public CompletableFuture<String> linkHost(PublicKeyHash owner) {
            if (! allowNonlocalP2p)
                return local.linkHost(owner);

            return Proxy.redirectCall(core,
                    ourNodeIds,
                    owner,
                    () -> local.linkHost(owner),
                    target -> p2p.linkHost(target, owner));
        }

        @Override
        public CompletableFuture<List<PresignedUrl>> authReads(PublicKeyHash owner, List<BlockMirrorCap> blocks) {
            return local.authReads(owner, blocks);
        }

        @Override
        public CompletableFuture<List<PresignedUrl>> authWrites(PublicKeyHash owner,
                                                                PublicKeyHash writer,
                                                                List<byte[]> signedHashes,
                                                                List<Integer> blockSizes,
                                                                List<List<BatId>> batIds,
                                                                boolean isRaw,
                                                                TransactionId tid) {
            return local.authWrites(owner, writer, signedHashes, blockSizes, batIds, isRaw, tid);
        }

        @Override
        public CompletableFuture<List<PresignedUrl>> authWrites(PublicKeyHash owner,
                                                                PublicKeyHash writer,
                                                                BlockWriteAuth auth,
                                                                boolean isRaw,
                                                                TransactionId tid) {
            return local.authWrites(owner, writer, auth, isRaw, tid);
        }

        @Override
        public CompletableFuture<TransactionId> startTransaction(PublicKeyHash owner) {
            if (! allowNonlocalP2p)
                return local.startTransaction(owner);

            return Proxy.redirectCall(core,
                    ourNodeIds,
                    owner,
                    () -> local.startTransaction(owner),
                    target -> p2p.startTransaction(target, owner));
        }

        @Override
        public CompletableFuture<Boolean> closeTransaction(PublicKeyHash owner, TransactionId tid) {
            if (! allowNonlocalP2p)
                return local.closeTransaction(owner, tid);

            return Proxy.redirectCall(core,
                    ourNodeIds,
                    owner,
                    () -> local.closeTransaction(owner, tid),
                    target -> p2p.closeTransaction(target, owner, tid));
        }

        @Override
        public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner, Cid root, List<ChunkMirrorCap> caps, Optional<Cid> committedRoot) {
            if (! allowNonlocalP2p)
                return local.getChampLookup(owner, root, caps, committedRoot);

            return Proxy.redirectRead(core,
                    ourNodeIds,
                    owner,
                    () -> local.getChampLookup(owner, root, caps, committedRoot),
                    target -> p2p.getChampLookup(target, owner, root, caps),
                    this::weMirror,
                    res -> ! res.isEmpty());
        }

        @Override
        public CompletableFuture<EncryptedCapability> getSecretLink(SecretLink link) {
            PublicKeyHash owner = link.owner;
            if (! allowNonLocalLinks && ! isLocal.apply(owner))
                throw new IllegalStateException("Please use the link owner's server");
            if (! allowNonlocalP2p)
                return local.getSecretLink(link);
            return Proxy.redirectCall(core,
                    ourNodeIds,
                    link.owner,
                    () -> local.getSecretLink(link),
                    target -> p2p.getSecretLink(target, link));
        }

        @Override
        public CompletableFuture<LinkCounts> getLinkCounts(String owner, LocalDateTime after, BatWithId mirrorBat) {
            if (! allowNonlocalP2p)
                return local.getLinkCounts(owner, after, mirrorBat);
            return core.getPublicKeyHash(owner)
                    .thenCompose(id -> Proxy.redirectCall(core,
                            ourNodeIds,
                            id.get(),
                            () -> local.getLinkCounts(owner, after, mirrorBat),
                            target -> p2p.getLinkCounts(target, owner, after, mirrorBat)));
        }

        @Override
        public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid object, Optional<BatWithId> bat) {
            if (! allowNonlocalP2p)
                return local.get(owner, object, bat);

            return Proxy.redirectRead(core,
                    ourNodeIds,
                    owner,
                    () -> local.get(owner, object, bat),
                    target -> p2p.get(target, owner, object, bat),
                    this::weMirror,
                    Optional::isPresent);
        }

        @Override
        public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid object, Optional<BatWithId> bat) {
            if (! allowNonlocalP2p)
                return local.getRaw(owner, object, bat);

            return Proxy.redirectRead(core,
                    ourNodeIds,
                    owner,
                    () -> local.getRaw(owner, object, bat),
                    target -> p2p.getRaw(target, owner, object, bat),
                    this::weMirror,
                    Optional::isPresent);
        }

        @Override
        public CompletableFuture<Optional<Integer>> getSize(PublicKeyHash owner, Multihash block) {
            return local.getSize(owner, block);
        }

        @Override
        public CompletableFuture<IpnsEntry> getIpnsEntry(Multihash signer) {
            return local.getIpnsEntry(signer);
        }

        @Override
        public CompletableFuture<List<Cid>> putBatch(PublicKeyHash owner,
                                                     PublicKeyHash writer,
                                                     BlockWriteBatch batch,
                                                     boolean isRaw,
                                                     TransactionId tid) {
            if (! allowNonlocalP2p && ! isLocal.apply(owner))
                throw new IllegalStateException("Write blocks to user's server");

            return Proxy.redirectCall(core,
                    ourNodeIds,
                    owner,
                    () -> local.putBatch(owner, writer, batch, isRaw, tid),
                    target -> p2p.putBatch(target, owner, writer, batch, isRaw, tid));
        }

        @Override
        public CompletableFuture<List<Cid>> bulkCommit(PublicKeyHash owner, BulkCommit commit) {
            if (! allowNonlocalP2p && ! isLocal.apply(owner))
                throw new IllegalStateException("Write blocks to user's server");

            return Proxy.redirectCall(core,
                    ourNodeIds,
                    owner,
                    () -> local.bulkCommit(owner, commit),
                    target -> p2p.bulkCommit(target, owner, commit));
        }

        @Override
        public CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                                PublicKeyHash writer,
                                                List<byte[]> signedHashes,
                                                List<byte[]> blocks,
                                                TransactionId tid) {
            if (! allowNonlocalP2p && ! isLocal.apply(owner))
                throw new IllegalStateException("Write blocks to user's server");

            return Proxy.redirectCall(core,
                    ourNodeIds,
                    owner,
                    () -> local.put(owner, writer, signedHashes, blocks, tid),
                    target -> p2p.put(target, owner, writer, signedHashes, blocks, tid));
        }

        @Override
        public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                                   PublicKeyHash writer,
                                                   List<byte[]> signatures,
                                                   List<byte[]> blocks,
                                                   TransactionId tid,
                                                   ProgressConsumer<Long> progressConsumer) {
            if (! allowNonlocalP2p && ! isLocal.apply(owner))
                throw new IllegalStateException("Write blocks to user's server");

            return Proxy.redirectCall(core,
                    ourNodeIds,
                    owner,
                    () -> local.putRaw(owner, writer, signatures, blocks, tid, progressConsumer),
                    target -> p2p.putRaw(target, owner, writer, signatures, blocks, tid, progressConsumer));
        }

        @Override
        public Optional<BlockCache> getBlockCache() {
            return Optional.empty();
        }
    }

    static CompletableFuture<CommittedWriterData> getWriterData(PublicKeyHash owner,
                                                                Cid hash,
                                                                Optional<Long> sequence,
                                                                ContentAddressedStorage dht) {
        return dht.get(owner, hash, Optional.empty())
                .thenApply(cborOpt -> {
                    if (! cborOpt.isPresent())
                        throw new IllegalStateException("Couldn't retrieve WriterData from dht! " + hash);
                    return new CommittedWriterData(MaybeMultihash.of(hash), WriterData.fromCbor(cborOpt.get()), sequence);
                });
    }
}
