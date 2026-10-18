package peergos.shared.corenode;

import peergos.shared.routing.IdentityKeys;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.login.*;
import peergos.shared.login.mfa.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

/** Oplog is used  during signup to atomically apply a set of operations
 *
 */
public class OpLog implements Cborable, Account, MutablePointers, ContentAddressedStorage, BatCave {
    private static final int SHA256_SIZE = 32;

    @Override
    public IdentityKeys identityKeys() {
        return IdentityKeys.INLINE;
    }
    private static final int ED25519_SIGNATURE_SIZE = 64;

    public final List<Either<PointerWrite, BlockWrite>> operations;
    private final Map<Multihash, byte[]> storage = new HashMap<>();
    public Pair<LoginData, byte[]> loginData;
    public Optional<Pair<BatWithId, byte[]>> mirrorBat;

    public OpLog(List<Either<PointerWrite, BlockWrite>> operations,
                 Pair<LoginData, byte[]> loginData,
                 Optional<Pair<BatWithId, byte[]>> mirrorBat) {
        this.operations = operations;
        this.loginData = loginData;
        this.mirrorBat = mirrorBat;
    }

    @Override
    public synchronized CompletableFuture<Boolean> setPointer(PublicKeyHash owner, PublicKeyHash writer, byte[] writerSignedBtreeRootHash) {
        operations.add(Either.a(new PointerWrite(writer, writerSignedBtreeRootHash)));
        return Futures.of(true);
    }

    @Override
    public synchronized CompletableFuture<Boolean> setPointers(PublicKeyHash owner, List<SignedPointerUpdate> updates) {
        updates.forEach(u -> operations.add(Either.a(new PointerWrite(u.writer, u.signed))));
        return Futures.of(true);
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getPointer(PublicKeyHash owner, PublicKeyHash writer) {
        for (int i= operations.size() - 1; i>=0; i--) {
            Either<PointerWrite, BlockWrite> op = operations.get(i);
            if (op.isA() && op.a().writer.equals(writer))
                return Futures.of(Optional.of(op.a().writerSignedChampRootCas));
        }
        throw new IllegalStateException("Unknown writer: " + writer);
    }

    @Override
    public MutablePointers clearCache() {
        return this;
    }

    @Override
    public synchronized CompletableFuture<Boolean> setLoginData(LoginData login, byte[] auth, boolean forceLocal) {
        loginData = new Pair<>(login, auth);
        return Futures.of(true);
    }

    @Override
    public synchronized CompletableFuture<LoginResponse> getLoginData(String username,
                                                                      PublicSigningKey authorisedReader,
                                                                      byte[] auth,
                                                                      Optional<MultiFactorAuthResponse> mfa,
                                                                      Optional<String> deviceToken,
                                                                      boolean cacheMfaLoginData,
                                                                      boolean forceProxy,
                                                                      boolean forceNoCache) {
        if (loginData == null)
            throw new IllegalStateException("No login data present!");
        if (! loginData.left.username.equals(username))
            throw new IllegalStateException("No login data present for " + username);
        if (! loginData.left.authorisedReader.equals(authorisedReader))
            throw new IllegalStateException("You are not authorised to login as " + username);
        return Futures.of(new LoginResponse(Either.a(loginData.left.entryPoints)));
    }

    @Override
    public CompletableFuture<List<MultiFactorAuthMethod>> getSecondAuthMethods(String username, byte[] auth) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<Boolean> enableTotpFactor(String username, byte[] credentialId, String code, byte[] auth) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<byte[]> registerSecurityKeyStart(String username, byte[] auth) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<Boolean> registerSecurityKeyComplete(String username, String keyName, MultiFactorAuthResponse resp, byte[] auth) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<Boolean> deleteSecondFactor(String username, byte[] credentialId, byte[] auth) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<TotpKey> addTotpFactor(String username, byte[] auth) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<TotpKey> addMountFactor(String username, String name, byte[] auth) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<Boolean> enableMountFactor(String username, byte[] credentialId, String code, byte[] auth) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<BackupCodes> generateBackupCodes(String username, byte[] auth) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public Optional<Bat> getBat(BatId id) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<List<BatWithId>> getUserBats(String username, byte[] auth) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<Boolean> addBat(String username, BatId id, Bat bat, byte[] auth) {
        if (mirrorBat.isPresent())
            throw new IllegalStateException("Only 1 mirror BAT allowed in OpLog!");
        mirrorBat = Optional.of(new Pair<>(new BatWithId(bat, id.id), auth));
        return Futures.of(true);
    }

    @Override
    public ContentAddressedStorage directToOrigin() {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<Cid> id() {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<List<Cid>> ids() {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<String> linkHost(PublicKeyHash owner) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<TransactionId> startTransaction(PublicKeyHash owner) {
        return Futures.of(new TransactionId("1"));
    }

    @Override
    public CompletableFuture<Boolean> closeTransaction(PublicKeyHash owner, TransactionId tid) {
        return Futures.of(true);
    }

    @Override
    public CompletableFuture<List<Cid>> put(PublicKeyHash owner,
                                                  PublicKeyHash writer,
                                                  List<byte[]> signedHashes,
                                                  List<byte[]> blocks,
                                                  TransactionId tid) {
        return Futures.combineAllInOrder(IntStream.range(0, blocks.size())
                .mapToObj(i -> put(writer, signedHashes.get(i), blocks.get(i), false))
                .collect(Collectors.toList()));
    }

    @Override
    public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
        return Futures.of(Optional.ofNullable(storage.get(hash)).map(CborObject::fromByteArray));
    }

    @Override
    public CompletableFuture<List<Cid>> putRaw(PublicKeyHash owner,
                                                     PublicKeyHash writer,
                                                     List<byte[]> signedHashes,
                                                     List<byte[]> blocks,
                                                     TransactionId tid,
                                                     ProgressConsumer<Long> progressCounter) {
        return Futures.combineAllInOrder(IntStream.range(0, blocks.size())
                .mapToObj(i -> put(writer, signedHashes.get(i), blocks.get(i), true))
                .collect(Collectors.toList()));
    }

    private CompletableFuture<Cid> put(PublicKeyHash writer, byte[] signedHash, byte[] block, boolean isRaw) {
        // a signed hash is signature || hash, whatever the signature scheme
        byte[] hash = Arrays.copyOfRange(signedHash, signedHash.length - SHA256_SIZE, signedHash.length);
        return Futures.of(record(writer, new Cid(1, isRaw ? Cid.Codec.Raw : Cid.Codec.DagCbor, Multihash.Type.sha2_256, hash),
                signedHash, block, isRaw));
    }

    private synchronized Cid record(PublicKeyHash writer, Cid h, byte[] signature, byte[] block, boolean isRaw) {
        if (! storage.containsKey(h)) {
            storage.put(h, block);
            operations.add(Either.b(new BlockWrite(writer, signature, block, isRaw, Optional.empty())));
        }
        return h;
    }

    // The server stores signup's blocks under their own hashes without checking a signature, and the signed chain and
    // pointers are what authorise the account, so a block signature here would only add an SLH-DSA identity 17 KB.
    private Cid putUnsigned(PublicKeyHash writer, byte[] block, boolean isRaw) {
        Sha256 sha256 = new Sha256();
        sha256.update(block);
        return record(writer, new Cid(1, isRaw ? Cid.Codec.Raw : Cid.Codec.DagCbor, Multihash.Type.sha2_256, sha256.digest()),
                new byte[0], block, isRaw);
    }

    private List<Cid> putUnsigned(PublicKeyHash writer, List<byte[]> blocks, boolean isRaw) {
        return blocks.stream()
                .map(b -> putUnsigned(writer, b, isRaw))
                .collect(Collectors.toList());
    }

    @Override
    public CompletableFuture<List<Cid>> putBatch(PublicKeyHash owner,
                                                 SigningPrivateKeyAndPublicHash signer,
                                                 List<byte[]> blocks,
                                                 TransactionId tid,
                                                 Hasher hasher) {
        return Futures.of(putUnsigned(signer.publicKeyHash, blocks, false));
    }

    @Override
    public CompletableFuture<List<Cid>> putRawBatch(PublicKeyHash owner,
                                                    SigningPrivateKeyAndPublicHash signer,
                                                    List<byte[]> blocks,
                                                    TransactionId tid,
                                                    ProgressConsumer<Long> progress,
                                                    Hasher hasher) {
        return Futures.of(putUnsigned(signer.publicKeyHash, blocks, true));
    }

    /** Each writer's blocks then its pointer, as a brand new writer's blocks need its parent's pointer first */
    @Override
    public synchronized CompletableFuture<List<Cid>> bulkCommit(PublicKeyHash owner, BulkCommit commit) {
        List<Cid> written = new ArrayList<>();
        for (WriterCommit w : commit.writers) {
            written.addAll(putUnsigned(w.writer, w.cborBlocks, false));
            written.addAll(putUnsigned(w.writer, w.rawBlocks, true));
            w.pointer.ifPresent(p -> operations.add(Either.a(new PointerWrite(p.writer, p.signed))));
        }
        return Futures.of(written);
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
        return Futures.of(Optional.ofNullable(storage.get(hash)));
    }

    @Override
    public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner, Cid root, List<ChunkMirrorCap> caps, Optional<Cid> committedRoot) {
        return Futures.of(new ArrayList<>(storage.values()));
    }

    @Override
    public CompletableFuture<EncryptedCapability> getSecretLink(SecretLink link) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<LinkCounts> getLinkCounts(String owner, LocalDateTime after, BatWithId mirrorBat) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<Optional<Integer>> getSize(PublicKeyHash owner, Multihash block) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<IpnsEntry> getIpnsEntry(Multihash signer) {
        throw new IllegalStateException("Unimplemented!");
    }

    public static final class BlockWrite implements Cborable {
        public final PublicKeyHash writer;
        public final byte[] signature, block;
        public final boolean isRaw;
        public final Optional<ProgressConsumer<Long>> progressMonitor;

        public BlockWrite(PublicKeyHash writer, byte[] signature, byte[] block, boolean isRaw, Optional<ProgressConsumer<Long>> progressMonitor) {
            if (block.length == 0)
                throw new IllegalArgumentException("Empty byte array in block write!");
            this.writer = writer;
            this.signature = signature;
            this.block = block;
            this.isRaw = isRaw;
            this.progressMonitor = progressMonitor;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("w", writer);
            state.put("s", new CborObject.CborByteArray(signature));
            state.put("b", new CborObject.CborByteArray(block));
            state.put("r", new CborObject.CborBoolean(isRaw));
            return CborObject.CborMap.build(state);
        }

        public static BlockWrite fromCbor(Cborable cbor) {
            if (! (cbor instanceof CborObject.CborMap))
                throw new IllegalStateException("Invalid cbor!");
            CborObject.CborMap m = (CborObject.CborMap) cbor;

            PublicKeyHash writer = m.get("w", PublicKeyHash::fromCbor);
            byte[] signature = m.getByteArray("s");
            byte[] block = m.getByteArray("b");
            boolean isRaw = m.getBoolean("r");
            return new BlockWrite(writer, signature, block, isRaw, Optional.empty());
        }

        @Override
        public String toString() {
            return "BlockWrite{block[" + block.length +
                    "], " + (isRaw ? "raw" : "cbor") +
                    '}';
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            BlockWrite that = (BlockWrite) o;
            return isRaw == that.isRaw && Objects.equals(writer, that.writer) && Objects.deepEquals(signature, that.signature) && Objects.deepEquals(block, that.block) && Objects.equals(progressMonitor, that.progressMonitor);
        }

        @Override
        public int hashCode() {
            return Objects.hash(writer, Arrays.hashCode(signature), Arrays.hashCode(block), isRaw, progressMonitor);
        }
    }

    public static final class PointerWrite implements Cborable {
        public final PublicKeyHash writer;
        public final byte[] writerSignedChampRootCas;

        public PointerWrite(PublicKeyHash writer, byte[] writerSignedChampRootCas) {
            this.writer = writer;
            this.writerSignedChampRootCas = writerSignedChampRootCas;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("w", writer);
            state.put("s", new CborObject.CborByteArray(writerSignedChampRootCas));
            return CborObject.CborMap.build(state);
        }

        public static PointerWrite fromCbor(Cborable cbor) {
            if (! (cbor instanceof CborObject.CborMap))
                throw new IllegalStateException("Invalid cbor!");
            CborObject.CborMap m = (CborObject.CborMap) cbor;
            PublicKeyHash writer = m.get("w", PublicKeyHash::fromCbor);
            byte[] signedUpdate = m.getByteArray("s");
            return new PointerWrite(writer, signedUpdate);
        }

        @Override
        public String toString() {
            return writer.toString();
        }
    }

    private static Either<PointerWrite, BlockWrite> parseOperation(Cborable cbor) {
        if (! (cbor instanceof CborObject.CborMap))
            throw new IllegalStateException("Invalid cbor for OpLog!");
        CborObject.CborMap m = (CborObject.CborMap) cbor;
        if (m.containsKey("r"))
            return Either.b(BlockWrite.fromCbor(cbor));
        return Either.a(PointerWrite.fromCbor(cbor));
    }

    @Override
    public CborObject toCbor() {
        SortedMap<String, Cborable> state = new TreeMap<>();
        state.put("ops", new CborObject.CborList(operations.stream()
                .map(e -> e.map(PointerWrite::toCbor, BlockWrite::toCbor))
                .collect(Collectors.toList())));
        if (loginData != null) {
            state.put("login", loginData.left);
            state.put("loginAuth", new CborObject.CborByteArray(loginData.right));
        }
        mirrorBat.ifPresent(t -> {
            state.put("b", t.left);
            state.put("a", new CborObject.CborByteArray(t.right));
        });
        return CborObject.CborMap.build(state);
    }

    public static OpLog fromCbor(Cborable cbor) {
        if (! (cbor instanceof CborObject.CborMap))
            throw new IllegalStateException("Invalid cbor for OpLog!");
        CborObject.CborMap m = (CborObject.CborMap) cbor;
        List<Either<PointerWrite, BlockWrite>> ops = m.getList("ops", OpLog::parseOperation);
        Optional<Pair<BatWithId, byte[]>> mirrorBat;
        if (m.containsKey("b")) {
            mirrorBat = Optional.of(new Pair<>(m.get("b", BatWithId::fromCbor), m.getByteArray("a")));
        } else
            mirrorBat = Optional.empty();

        if (m.containsKey("login")) {
            LoginData login = m.get("login", LoginData::fromCbor);
            byte[] loginAuth = m.getByteArray("loginAuth");
            return new OpLog(ops, new Pair<>(login, loginAuth), mirrorBat);
        }
        return new OpLog(ops, null, mirrorBat);
    }

    public static OpLog empty() {
        return new OpLog(Collections.emptyList(), null, Optional.empty());
    }

    @Override
    public Optional<BlockCache> getBlockCache() {
        return Optional.empty();
    }
}
