package peergos.server.corenode;
import java.time.*;
import java.util.logging.*;

import peergos.server.storage.*;
import peergos.server.util.*;

import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.hamt.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

public class IpfsCoreNode implements CoreNode {
	private static final Logger LOG = Logging.LOG();
    public static void disableLog() {
        LOG.setLevel(Level.OFF);
    }
	public static final int MAX_FREE_IDENTITY_CHANGES = 10;

    private final PublicKeyHash peergosIdentity;
    private final DeletableContentAddressedStorage ipfs;
    private final Hasher hasher;
    private final Crypto crypto;
    private final MutablePointers mutable;
    private final Account account;
    private final BatCave batCave;
    private volatile SigningPrivateKeyAndPublicHash signer;
    private final int maxSignupsPerDay;
    private volatile boolean requireRotationApprovals;

    private final Map<String, List<UserPublicKeyLink>> chains = new ConcurrentHashMap<>();
    private final Map<PublicKeyHash, String> reverseLookup = new ConcurrentHashMap<>();
    private final List<String> usernames = new ArrayList<>();
    private final DifficultyGenerator difficultyGenerator;
    private final Map<String, PublicKeyHash> reservedUsernames = new ConcurrentHashMap<>();
    private final Cid ourId;

    private MaybeMultihash currentRoot;
    private Optional<Long> currentSequence;

    public IpfsCoreNode(SigningPrivateKeyAndPublicHash pkiSigner,
                        int maxSignupsPerDay,
                        DeletableContentAddressedStorage ipfs,
                        Crypto crypto,
                        MutablePointers mutable,
                        Account account,
                        BatCave batCave,
                        PublicKeyHash peergosIdentity) {
        this.currentRoot = MaybeMultihash.empty();
        this.currentSequence = Optional.empty();
        this.ipfs = ipfs;
        this.ourId = ipfs.id().join();
        this.hasher = crypto.hasher;
        this.crypto = crypto;
        this.mutable = mutable;
        this.account = account;
        this.batCave = batCave;
        this.peergosIdentity = peergosIdentity;
        this.signer = pkiSigner;
        this.maxSignupsPerDay = maxSignupsPerDay;
        this.difficultyGenerator = new DifficultyGenerator(System.currentTimeMillis(), maxSignupsPerDay);
        reverseLookup.put(peergosIdentity, "peergos");
    }

    @Override
    public void initialize(boolean mirrorUsers) {
        PointerUpdate currentPkiPointer = mutable.getPointerTarget(peergosIdentity, signer.publicKeyHash, ipfs).join();
        Optional<Long> currentPkiSequence = currentPkiPointer.sequence;
        MaybeMultihash currentPkiRoot = currentPkiPointer.updated;
        LOG.info("Initializing PKI from root " + currentPkiRoot);
        update(currentPkiRoot, currentPkiSequence);
        if (! currentPkiRoot.isPresent()) {
            CommittedWriterData committed = IpfsTransaction.call(peergosIdentity,
                    tid -> WriterData.createEmpty(peergosIdentity, signer, ipfs, hasher, tid).join()
                            .commit(peergosIdentity, signer, MaybeMultihash.empty(), Optional.of(1L), mutable, ipfs, hasher, tid)
                            .thenApply(version -> version.get(signer)), ipfs).join();
            currentPkiRoot = committed.hash;
            currentPkiSequence = committed.sequence;
            update(currentPkiRoot, currentPkiSequence);
        }
    }
    public PublicKeyHash signer() {
        return signer.publicKeyHash;
    }

    /** The key the current peergos identity names as this one, which mirrors take as the pki's key. Our chains must be
     *  loaded, to follow the peergos chain to its current identity.
     */
    public Optional<PublicKeyHash> namedKey(String name) {
        PublicKeyHash identity = PeergosIdentity.current(peergosIdentity, getChain(PeergosIdentity.USERNAME).join(), ipfs).join();
        PointerUpdate pointer = mutable.getPointerTarget(identity, identity, ipfs).join();
        if (! pointer.updated.isPresent())
            return Optional.empty();
        WriterData wd = WriterData.getWriterData(identity, (Cid) pointer.updated.get(), pointer.sequence, ipfs).join().props.get();
        return Optional.ofNullable(wd.namedOwnedKeys.get(name)).map(p -> p.ownedKey);
    }

    /** Whether the pki has been moved to this key already, by a rotation that was interrupted. This takes the key
     *  itself, so it reads nothing from the block store, which can't find a hybrid key until the server has its pki.
     */
    public boolean hasMovedTo(PublicSigningKey pkiKey) {
        Optional<byte[]> pointer = mutable.getPointer(peergosIdentity, ContentAddressedStorage.hashKey(pkiKey)).join();
        return pointer.isPresent() && PointerUpdate.fromCbor(CborObject.fromByteArray(
                pkiKey.unsignMessage(pointer.get(), SigningDomain.POINTER).join())).updated.isPresent();
    }

    /** Write under a new pki key from now on, as its rotation does. The key takes our current root, unless it has
     *  one already from a rotation that was interrupted, which then has every write since.
     */
    public synchronized void moveToKey(SigningPrivateKeyAndPublicHash newSigner) {
        if (newSigner.publicKeyHash.equals(signer.publicKeyHash))
            return;
        PointerUpdate existing = mutable.getPointerTarget(peergosIdentity, newSigner.publicKeyHash, ipfs).join();
        if (existing.updated.isPresent()) {
            signer = newSigner;
            update(existing.updated, existing.sequence);
            return;
        }
        try {
            CommittedWriterData current = WriterData.getWriterData(peergosIdentity, (Cid) currentRoot.get(), currentSequence, ipfs).get();
            WriterData moved = current.props.get().withController(newSigner.publicKeyHash);
            CommittedWriterData committed = IpfsTransaction.call(peergosIdentity,
                    tid -> moved.commit(peergosIdentity, newSigner, MaybeMultihash.empty(), Optional.empty(), mutable, ipfs, hasher, tid)
                            .thenApply(v -> v.get(newSigner)), ipfs).join();
            signer = newSigner;
            currentRoot = committed.hash;
            currentSequence = committed.sequence;
        } catch (InterruptedException | ExecutionException e) {
            throw new RuntimeException(e);
        }
    }

    /** As we would start on another pki key, e.g. after its rotation */
    public DeletableContentAddressedStorage storage() {
        return ipfs;
    }

    public IpfsCoreNode withSigner(SigningPrivateKeyAndPublicHash pkiSigner) {
        IpfsCoreNode res = new IpfsCoreNode(pkiSigner, maxSignupsPerDay, ipfs, crypto, mutable, account, batCave, peergosIdentity);
        res.requireRotationApprovals(requireRotationApprovals);
        return res;
    }

    /** Ed25519 alone no longer proves who holds an account, so a rotation away from it needs its home server's
     *  approval, given after the user's login there. Off until servers can give one.
     */
    public void requireRotationApprovals(boolean require) {
        this.requireRotationApprovals = require;
    }

    private boolean isApprovedIfItMustBe(String username, List<UserPublicKeyLink> existing, List<UserPublicKeyLink> merged, String token) {
        return ! requireRotationApprovals || isApproved(username, existing, merged, token, crypto.signer, this::serverMoved);
    }

    /** Whether the server with peer id from has moved to peer id to, by the moves its own keys signed. */
    private boolean serverMoved(Multihash from, Multihash to) {
        Multihash at = from;
        for (int i = 0; i < 10; i++) {
            try {
                Multihash signer = at;
                peergos.shared.resolution.ResolutionRecord r = ipfs.getIpnsEntry(signer)
                        .thenCompose(e -> e.getValue(signer, crypto))
                        .get(30, java.util.concurrent.TimeUnit.SECONDS);
                if (! r.moved || r.host.isEmpty())
                    return false;
                if (r.host.get().equals(to))
                    return true;
                at = r.host.get();
            } catch (Exception e) {
                return false;
            }
        }
        return false;
    }

    public static byte[] chainHash(List<UserPublicKeyLink> chain) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256")
                    .digest(new CborObject.CborList(chain).serialize());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    private static Set<Multihash> providers(UserPublicKeyLink link) {
        return link.claim.storageProviders.stream().map(Multihash::bareMultihash).collect(Collectors.toSet());
    }

    /** Whether a chain update leaves an Ed25519 account where it was, or its home server approved the change. That
     *  covers a change of the claim's servers too, since the claim names who approves: else the Ed25519 key alone,
     *  which may be forged, could name its own server and have it approve. A server that moved its peer id signed
     *  that move with its old key, which stands in for its approval of the claim following it.
     */
    public static boolean isApproved(String username,
                                     List<UserPublicKeyLink> existing,
                                     List<UserPublicKeyLink> merged,
                                     String token,
                                     peergos.shared.crypto.asymmetric.curve25519.Ed25519 signer,
                                     java.util.function.BiPredicate<Multihash, Multihash> serverMoved) {
        if (existing.isEmpty())
            return true;
        UserPublicKeyLink last = existing.get(existing.size() - 1);
        UserPublicKeyLink next = merged.get(merged.size() - 1);
        if (! isEd25519(last.owner))
            return true;
        boolean sameOwner = next.owner.equals(last.owner);
        Set<Multihash> from = providers(last), to = providers(next);
        if (sameOwner && from.equals(to))
            return true;
        if (sameOwner && to.size() == 1 && from.stream().anyMatch(f -> serverMoved.test(f, to.iterator().next())))
            return true;
        Optional<RotationApproval> approval = RotationApproval.fromToken(token);
        if (approval.isEmpty())
            return false;
        long now = System.currentTimeMillis();
        byte[] chain = chainHash(existing);
        return last.claim.storageProviders.stream()
                .flatMap(p -> peergos.server.routing.ServerSigningKeys.fromPeerId(p.bareMultihash(), signer).stream())
                .anyMatch(server -> approval.get().approves(username, next.owner, chain, now, server).join());
    }

    private static boolean isEd25519(PublicKeyHash owner) {
        try {
            return owner.isIdentity() &&
                    PublicSigningKey.fromCbor(CborObject.fromByteArray(owner.getHash())).type() == PublicSigningKey.Type.Ed25519;
        } catch (Exception e) {
            return false;
        }
    }

    public static CompletableFuture<byte[]> keyHash(ByteArrayWrapper username) {
        return Futures.of(Blake2b.Digest.newInstance().digest(username.data));
    }

    /** Update the existing mappings based on the diff between the current champ and the champ with the supplied root.
     *
     * @param newRoot The root of the new champ
     */
    private synchronized void update(MaybeMultihash newRoot, Optional<Long> newSequence) {
        updateAllMappings(Arrays.asList(ipfs.id().join()), peergosIdentity, currentRoot, newRoot,
                ourId, hasher, ipfs, chains, reverseLookup, usernames);
        this.currentRoot = newRoot;
        this.currentSequence = newSequence;
    }

    public static CompletableFuture<CommittedWriterData> getWriterData(List<Multihash> peerIds,
                                                                       PublicKeyHash owner,
                                                                       Cid hash,
                                                                       Optional<Long> sequence,
                                                                       Cid ourId,
                                                                       Hasher hasher,
                                                                       DeletableContentAddressedStorage dht) {
        return dht.get(peerIds, owner, hash, Optional.empty(), ourId, hasher, true)
                .thenApply(cborOpt -> {
                    if (! cborOpt.isPresent())
                        throw new IllegalStateException("Couldn't retrieve WriterData! " + hash);
                    return new CommittedWriterData(MaybeMultihash.of(hash), WriterData.fromCbor(cborOpt.get()), sequence);
                });
    }

    public static MaybeMultihash getTreeRoot(List<Multihash> peerIds,
                                             PublicKeyHash owner,
                                             MaybeMultihash pointerTarget,
                                             Cid ourId,
                                             Hasher hasher,
                                             DeletableContentAddressedStorage ipfs) {
        if (! pointerTarget.isPresent())
            return MaybeMultihash.empty();
        CommittedWriterData current = getWriterData(peerIds, owner, (Cid)pointerTarget.get(), Optional.empty(), ourId, hasher, ipfs).join();
        return current.props.get().tree.map(MaybeMultihash::of).orElseGet(MaybeMultihash::empty);

    }

    public static <V extends Cborable> CompletableFuture<Boolean> applyToDiff(
            List<Multihash> storageProviders,
            Cid ourId,
            PublicKeyHash owner,
            MaybeMultihash original,
            MaybeMultihash updated,
            int depth,
            Function<ByteArrayWrapper, CompletableFuture<byte[]>> hasher,
            List<Champ.KeyElement<V>> higherLeftMappings,
            List<Champ.KeyElement<V>> higherRightMappings,
            Consumer<Triple<ByteArrayWrapper, Optional<V>, Optional<V>>> consumer,
            int bitWidth,
            DeletableContentAddressedStorage storage,
            Hasher cryptoHash,
            Function<Cborable, V> fromCbor) {

        if (updated.equals(original))
            return CompletableFuture.completedFuture(true);
        return original.map(h -> storage.get(storageProviders, owner, (Cid)h, Optional.empty(), ourId, cryptoHash, true)).orElseGet(() -> CompletableFuture.completedFuture(Optional.empty()))
                .thenApply(rawOpt -> rawOpt.map(y -> Champ.fromCbor(y, fromCbor)))
                .thenCompose(left -> updated.map(h -> storage.get(storageProviders, owner, (Cid)h, Optional.empty(), ourId, cryptoHash, true)).orElseGet(() -> CompletableFuture.completedFuture(Optional.empty()))
                        .thenApply(rawOpt -> rawOpt.map(y -> Champ.fromCbor(y, fromCbor)))
                        .thenCompose(right -> Champ.hashAndMaskKeys(higherLeftMappings, depth, bitWidth, hasher)
                                .thenCompose(leftHigherMappingsByBit -> Champ.hashAndMaskKeys(higherRightMappings, depth, bitWidth, hasher)
                                        .thenCompose(rightHigherMappingsByBit -> {

                                            int leftMax = left.map(c -> Math.max(c.dataMap.length(), c.nodeMap.length())).orElse(0);
                                            int rightMax = right.map(c -> Math.max(c.dataMap.length(), c.nodeMap.length())).orElse(0);
                                            int maxBit = Math.max(leftMax, rightMax);
                                            int leftDataIndex = 0, rightDataIndex = 0, leftNodeCount = 0, rightNodeCount = 0;

                                            List<CompletableFuture<Boolean>> deeperLayers = new ArrayList<>();

                                            for (int i = 0; i < maxBit; i++) {
                                                // either the payload is present OR higher mappings are non empty OR the champ is absent
                                                Optional<Champ.HashPrefixPayload<V>> leftPayload = Champ.getElement(i, leftDataIndex, leftNodeCount, left);
                                                Optional<Champ.HashPrefixPayload<V>> rightPayload = Champ.getElement(i, rightDataIndex, rightNodeCount, right);

                                                List<Champ.KeyElement<V>> leftHigherMappings = leftHigherMappingsByBit.getOrDefault(i, Collections.emptyList());
                                                List<Champ.KeyElement<V>> leftMappings = leftPayload
                                                        .filter(p -> !p.isShard())
                                                        .map(p -> Arrays.asList(p.mappings))
                                                        .orElse(leftHigherMappings);
                                                List<Champ.KeyElement<V>> rightHigherMappings = rightHigherMappingsByBit.getOrDefault(i, Collections.emptyList());
                                                List<Champ.KeyElement<V>> rightMappings = rightPayload
                                                        .filter(p -> !p.isShard())
                                                        .map(p -> Arrays.asList(p.mappings))
                                                        .orElse(rightHigherMappings);

                                                Optional<MaybeMultihash> leftShard = leftPayload
                                                        .filter(p -> p.isShard())
                                                        .map(p -> p.link);

                                                Optional<MaybeMultihash> rightShard = rightPayload
                                                        .filter(p -> p.isShard())
                                                        .map(p -> p.link);

                                                if (leftShard.isPresent() || rightShard.isPresent()) {
                                                    deeperLayers.add(applyToDiff(storageProviders,
                                                            ourId,
                                                            owner,
                                                            leftShard.orElse(MaybeMultihash.empty()),
                                                            rightShard.orElse(MaybeMultihash.empty()), depth + 1, hasher,
                                                            leftMappings, rightMappings, consumer, bitWidth, storage, cryptoHash, fromCbor));
                                                } else {
                                                    Map<ByteArrayWrapper, Optional<V>> leftMap = leftMappings.stream()
                                                            .collect(Collectors.toMap(e -> e.key, e -> e.valueHash));
                                                    Map<ByteArrayWrapper, Optional<V>> rightMap = rightMappings.stream()
                                                            .collect(Collectors.toMap(e -> e.key, e -> e.valueHash));

                                                    HashSet<ByteArrayWrapper> both = new HashSet<>(leftMap.keySet());
                                                    both.retainAll(rightMap.keySet());

                                                    for (Map.Entry<ByteArrayWrapper, Optional<V>> entry : leftMap.entrySet()) {
                                                        if (! both.contains(entry.getKey()))
                                                            consumer.accept(new Triple<>(entry.getKey(), entry.getValue(), Optional.empty()));
                                                        else if (! entry.getValue().equals(rightMap.get(entry.getKey())))
                                                            consumer.accept(new Triple<>(entry.getKey(), entry.getValue(), rightMap.get(entry.getKey())));
                                                    }
                                                    for (Map.Entry<ByteArrayWrapper, Optional<V>> entry : rightMap.entrySet()) {
                                                        if (! both.contains(entry.getKey()))
                                                            consumer.accept(new Triple<>(entry.getKey(), Optional.empty(), entry.getValue()));
                                                    }
                                                }

                                                if (leftPayload.isPresent()) {
                                                    if (leftPayload.get().isShard())
                                                        leftNodeCount++;
                                                    else
                                                        leftDataIndex++;
                                                }
                                                if (rightPayload.isPresent()) {
                                                    if (rightPayload.get().isShard())
                                                        rightNodeCount++;
                                                    else
                                                        rightDataIndex++;
                                                }
                                            }

                                            return Futures.combineAll(deeperLayers).thenApply(x -> true);
                                        })))
                );
    }

    public static void updateAllMappings(List<Multihash> peerIds,
                                         PublicKeyHash owner,
                                         MaybeMultihash currentChampRoot,
                                         MaybeMultihash newChampRoot,
                                         Cid ourId,
                                         Hasher hasher,
                                         DeletableContentAddressedStorage ipfs,
                                         Map<String, List<UserPublicKeyLink>> chains,
                                         Map<PublicKeyHash, String> reverseLookup,
                                         List<String> usernames) {
        updateAllMappings(peerIds, owner, currentChampRoot, newChampRoot, ourId, hasher, ipfs, chains, reverseLookup, usernames, 2, false);
    }

    /** A chain that couldn't be read, as opposed to one that was read and is invalid. */
    public static class UnreadableChain extends RuntimeException {
        public UnreadableChain(String msg) {
            super(msg);
        }
    }

    public static void updateAllMappings(List<Multihash> peerIds,
                                         PublicKeyHash owner,
                                         MaybeMultihash currentChampRoot,
                                         MaybeMultihash newChampRoot,
                                         Cid ourId,
                                         Hasher hasher,
                                         DeletableContentAddressedStorage ipfs,
                                         Map<String, List<UserPublicKeyLink>> chains,
                                         Map<PublicKeyHash, String> reverseLookup,
                                         List<String> usernames,
                                         int timeoutMinutes,
                                         boolean strict) {
        try {
            MaybeMultihash currentTree = getTreeRoot(peerIds, owner, currentChampRoot, ourId, hasher, ipfs);
            MaybeMultihash updatedTree = getTreeRoot(peerIds, owner, newChampRoot, ourId, hasher, ipfs);
            LOG.info("Updating pki to new tree root " + updatedTree);
            Consumer<Triple<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>, Optional<CborObject.CborMerkleLink>>> consumer =
                    t -> updateMapping(peerIds, owner, t.left, t.middle, t.right, ipfs, chains, reverseLookup, usernames, ourId, hasher, strict);
            Function<Cborable, CborObject.CborMerkleLink> fromCbor = c -> (CborObject.CborMerkleLink)c;
            IpfsCoreNode.applyToDiff(peerIds, ourId, owner, currentTree, updatedTree, 0, IpfsCoreNode::keyHash,
                    Collections.emptyList(), Collections.emptyList(),
                    consumer, ChampWrapper.BIT_WIDTH, ipfs, hasher, fromCbor)
                    .orTimeout(timeoutMinutes, TimeUnit.MINUTES).join();
        } catch (Exception e) {
            for (Throwable c = e; c != null; c = c.getCause())
                if (c instanceof UnreadableChain)
                    throw (UnreadableChain) c;
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    public static void updateMapping(List<Multihash> peerIds,
                                     PublicKeyHash owner,
                                     ByteArrayWrapper key,
                                     Optional<CborObject.CborMerkleLink> oldValue,
                                     Optional<CborObject.CborMerkleLink> newValue,
                                     DeletableContentAddressedStorage ipfs,
                                     Map<String, List<UserPublicKeyLink>> chains,
                                     Map<PublicKeyHash, String> reverseLookup,
                                     List<String> usernames,
                                     Cid ourId,
                                     Hasher hasher) {
        updateMapping(peerIds, owner, key, oldValue, newValue, ipfs, chains, reverseLookup, usernames, ourId, hasher, false);
    }

    /** @param strict whether a chain that can't be read stops the walk, rather than being left out */
    public static void updateMapping(List<Multihash> peerIds,
                                     PublicKeyHash owner,
                                     ByteArrayWrapper key,
                                     Optional<CborObject.CborMerkleLink> oldValue,
                                     Optional<CborObject.CborMerkleLink> newValue,
                                     DeletableContentAddressedStorage ipfs,
                                     Map<String, List<UserPublicKeyLink>> chains,
                                     Map<PublicKeyHash, String> reverseLookup,
                                     List<String> usernames,
                                     Cid ourId,
                                     Hasher hasher,
                                     boolean strict) {
        if (newValue.isEmpty())
            return;
        try {
            Optional<CborObject> cborOpt;
            try {
                cborOpt = ipfs.get(peerIds, owner, (Cid)newValue.get().target, Optional.empty(), ourId, hasher, true)
                        .orTimeout(30, TimeUnit.SECONDS).join();
            } catch (RuntimeException e) {
                if (strict)
                    throw new UnreadableChain("Couldn't read the claim chain " + newValue.get().target + ": " + e.getMessage());
                throw e;
            }
            if (!cborOpt.isPresent()) {
                if (strict)
                    throw new UnreadableChain("Couldn't read the claim chain " + newValue.get().target);
                LOG.severe("Couldn't retrieve new claim chain from " + newValue);
                return;
            }

            List<UserPublicKeyLink> updatedChain = ((CborObject.CborList) cborOpt.get()).value.stream()
                    .map(UserPublicKeyLink::fromCbor)
                    .collect(Collectors.toList());

            String username = new String(key.data);

            if (oldValue.isPresent() && ! strict) {
                Optional<CborObject> existingCborOpt = ipfs.get(peerIds, owner, (Cid)oldValue.get().target, Optional.empty(), ourId, hasher, true)
                        .orTimeout(30, TimeUnit.SECONDS).join();
                if (!existingCborOpt.isPresent()) {
                    LOG.severe("Couldn't retrieve existing claim chain from " + newValue);
                    return;
                }
                List<UserPublicKeyLink> existingChain = ((CborObject.CborList) existingCborOpt.get()).value.stream()
                        .map(UserPublicKeyLink::fromCbor)
                        .collect(Collectors.toList());
                // Check legality
                UserPublicKeyLink.merge(username, existingChain, updatedChain, ipfs).orTimeout(30, TimeUnit.SECONDS).join();
            }

            for (UserPublicKeyLink link : updatedChain) {
                reverseLookup.put(link.owner, username);
            }
            chains.put(username, updatedChain);
            if (! oldValue.isPresent()) {
                // This is a new user
                usernames.add(username);
            }
        } catch (UnreadableChain e) {
            throw e;
        } catch (Exception e) {
            LOG.log(Level.WARNING, e.getMessage(), e);
        }
    }

    /** Replay a series of block writes and pointer updates that form a signup
     *
     * @param owner
     * @param ops
     * @param ipfs
     * @param mutable
     */
    public static void applyOpLog(String username,
                                  PublicKeyHash owner,
                                  OpLog ops,
                                  ContentAddressedStorage ipfs,
                                  MutablePointers mutable,
                                  Account account,
                                  BatCave batCave) {
        TransactionId tid = ipfs.startTransaction(owner).join();
        for (int i=0; i < ops.operations.size(); i++) {
            Either<OpLog.PointerWrite, OpLog.BlockWrite> op = ops.operations.get(i);
            if (op.isA()) {
                OpLog.PointerWrite pointerUpdate = op.a();
                mutable.setPointer(owner, pointerUpdate.writer, pointerUpdate.writerSignedChampRootCas).join();
            } else {
                OpLog.BlockWrite block = op.b();
                // Group blocks of same type to do a parallel write (these should all be cbor, not raw)
                List<byte[]> signatures = new ArrayList<>();
                List<byte[]> blocks = new ArrayList<>();
                signatures.add(block.signature);
                blocks.add(block.block);
                while (i+1 < ops.operations.size() && ops.operations.get(i + 1).isB() && ops.operations.get(i + 1).b().isRaw == block.isRaw) {
                    signatures.add(ops.operations.get(i + 1).b().signature);
                    blocks.add(ops.operations.get(i + 1).b().block);
                    i++;
                }
                if (block.isRaw)
                    ipfs.putRaw(owner, block.writer, signatures, blocks, tid, x -> {}).join();
                else
                    ipfs.put(owner, block.writer, signatures, blocks, tid).join();
            }
        }
        if (ops.loginData != null) {
            if (! ops.loginData.left.username.equals(username))
                throw new IllegalStateException("Invalid signup data!");
            account.setLoginData(ops.loginData.left, ops.loginData.right, false).join();
        }
        if (ops.mirrorBat.isPresent()) {
            Pair<BatWithId, byte[]> p = ops.mirrorBat.get();
            batCave.addBat(username, p.left.id(), p.left.bat, p.right);
        }
        ipfs.closeTransaction(owner, tid).join();
    }

    @Override
    public CompletableFuture<Optional<RequiredDifficulty>> signup(String username,
                                                                  UserPublicKeyLink chain,
                                                                  OpLog setupOperations,
                                                                  ProofOfWork proof,
                                                                  String token) {
        if (chains.containsKey(username))
            return Futures.errored(new IllegalStateException("User already exists!"));
        Multihash host = chain.claim.storageProviders.get(0).bareMultihash();
        if (ipfs.ids().join().stream().noneMatch(id -> id.bareMultihash().equals(host)))
            return Futures.errored(new IllegalStateException("Trying to signup to wrong host! " + host));
        Optional<RequiredDifficulty> pkiResult = updateChain(username, Arrays.asList(chain), proof, token).join();
        if (pkiResult.isPresent())
            return Futures.of(pkiResult);

        applyOpLog(username, chain.owner, setupOperations, ipfs, mutable, account, batCave);

        return Futures.of(Optional.empty());
    }

    @Override
    public CompletableFuture<Either<PaymentProperties, RequiredDifficulty>> startPaidSignup(String username,
                                                                                            UserPublicKeyLink chain,
                                                                                            ProofOfWork proof) {
        if (chains.containsKey(username))
            return Futures.errored(new IllegalStateException("User already exists!"));
        if (! chain.claim.username.equals(username))
            return Futures.errored(new IllegalStateException("Username different from that in claim!"));
        // a repeat changes nothing, so isn't rate limited: counting it let one proof be replayed to raise the
        // difficulty for everyone
        if (chain.owner.equals(reservedUsernames.get(username)))
            return Futures.of(Either.a(new PaymentProperties(0)));
        // reserve the username after checking proof of work is sufficient
        Optional<RequiredDifficulty> retry = checkProofOfWork(proof, Arrays.asList(chain));
        if (retry.isPresent())
            return Futures.of(Either.b(retry.get()));

        PublicKeyHash identity = reservedUsernames.putIfAbsent(username, chain.owner);
        if (identity != null && ! identity.equals(chain.owner))
            return Futures.errored(new IllegalStateException("Username already reserved!"));
        if (identity == null)
            difficultyGenerator.addEvent();
        return Futures.of(Either.a(new PaymentProperties(0)));
    }

    @Override
    public CompletableFuture<PaymentProperties> completePaidSignup(String username,
                                                                   UserPublicKeyLink chain,
                                                                   OpLog setupOperations,
                                                                   byte[] signedSpaceRequest,
                                                                   ProofOfWork proof) {
        if (chains.containsKey(username))
            return Futures.errored(new IllegalStateException("User already exists!"));
        if (! reservedUsernames.containsKey(username))
            return Futures.errored(new IllegalStateException("Username not reserved!"));
        if (! chain.claim.username.equals(username))
            return Futures.errored(new IllegalStateException("Username different from that in claim!"));
        if (! reservedUsernames.get(username).equals(chain.owner))
            return Futures.errored(new IllegalStateException("Username is reserved by a different key pair!"));
        // the user's home server applies the setup operations; claiming the name here would leave it with nothing
        Multihash host = chain.claim.storageProviders.get(0).bareMultihash();
        boolean hostedHere = ipfs.ids().join().stream().anyMatch(id -> id.bareMultihash().equals(host));
        if (! hostedHere && ! isEmpty(setupOperations))
            return Futures.errored(new IllegalStateException("Setup operations must go to the user's home server " + host));

        updateChain(username, List.of(chain), proof, "", false).join();
        return Futures.of(new PaymentProperties(0));
    }

    private static boolean isEmpty(OpLog ops) {
        return ops.operations.isEmpty() && ops.loginData == null && ops.mirrorBat.isEmpty();
    }

    @Override
    public CompletableFuture<Boolean> startMirror(String username, BatWithId mirrorBat, byte[] auth, ProofOfWork proof) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<Either<PaymentProperties, RequiredDifficulty>> startPaidMirror(String username, byte[] auth, ProofOfWork proof) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<PaymentProperties> completePaidMirror(String username, BatWithId mirrorBat, byte[] signedSpaceRequest, ProofOfWork proof) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<List<UserSnapshot>> getSnapshots(String prefix, BatWithId instanceBat, LocalDateTime lastLinkCountsUpdate) {
        throw new IllegalStateException("Unimplemented!");
    }

    /** The caller counts the event only once the request has changed something, so a proof replayed with a request
     *  that fails, or changes nothing, can't raise the difficulty for everyone.
     */
    private Optional<RequiredDifficulty> checkProofOfWork(ProofOfWork proof, List<UserPublicKeyLink> updatedChain) {
        byte[] hash = hasher.sha256(ArrayOps.concat(proof.prefix, new CborObject.CborList(updatedChain).serialize())).join();
        difficultyGenerator.updateTime(System.currentTimeMillis());
        int requiredDifficulty = difficultyGenerator.currentDifficulty();
        if (! ProofOfWork.satisfiesDifficulty(requiredDifficulty, hash)) {
            LOG.log(Level.INFO, "Rejected request with insufficient proof of work for difficulty: " +
                    requiredDifficulty + " and username " + updatedChain.get(updatedChain.size() - 1).claim.username);
            return Optional.of(new RequiredDifficulty(requiredDifficulty));
        }
        return Optional.empty();
    }

    /** Update a user's public key chain, keeping the in memory mappings correct and committing the new pki root
     *
     * @param username
     * @param updatedChain
     * @return
     */
    @Override
    public CompletableFuture<Optional<RequiredDifficulty>> updateChain(String username,
                                                                       List<UserPublicKeyLink> updatedChain,
                                                                       ProofOfWork proof,
                                                                       String token) {
        // Checked before taking the lock, so validating a long chain can't stall lookups
        checkNewLinkCount(chains.getOrDefault(username, Collections.emptyList()), updatedChain);
        return updateChain(username, updatedChain, proof, token, true);
    }

    private static void checkNewLinkCount(List<UserPublicKeyLink> existing, List<UserPublicKeyLink> updated) {
        if (updated.size() > existing.size() + 1)
            throw new IllegalStateException("A claim chain update can add at most one link!");
    }

    synchronized CompletableFuture<Optional<RequiredDifficulty>> updateChain(String username,
                                                                             List<UserPublicKeyLink> updatedChain,
                                                                             ProofOfWork proof,
                                                                             String token,
                                                                             boolean rateLimit) {
        if (! UsernameValidator.isValidUsername(username))
            throw new IllegalStateException("Invalid username");

        try {
            CommittedWriterData current = WriterData.getWriterData(peergosIdentity, (Cid)currentRoot.get(), currentSequence, ipfs).get();
            MaybeMultihash currentTree = current.props.get().tree.map(MaybeMultihash::of).orElseGet(MaybeMultihash::empty);

            ChampWrapper<CborObject.CborMerkleLink> champ = currentTree.isPresent() ?
                    ChampWrapper.create(peergosIdentity, (Cid)currentTree.get(), Optional.empty(), IpfsCoreNode::keyHash, ipfs, hasher, c -> (CborObject.CborMerkleLink)c).get() :
                    IpfsTransaction.call(peergosIdentity,
                            tid -> ChampWrapper.create(peergosIdentity, signer, IpfsCoreNode::keyHash, tid, ipfs, hasher, c -> (CborObject.CborMerkleLink)c),
                            ipfs).get();
            Optional<CborObject.CborMerkleLink> existing = champ.get(username.getBytes()).get();
            Optional<CborObject> cborOpt = existing.isPresent() ?
                    ipfs.get(peergosIdentity, (Cid) existing.get().target, Optional.empty()).get() :
                    Optional.empty();
            if (! cborOpt.isPresent() && existing.isPresent()) {
                LOG.severe("Couldn't retrieve existing claim chain from " + existing + " for " + username);
                return Futures.of(Optional.empty());
            }
            List<UserPublicKeyLink> existingChain = cborOpt.map(cbor -> ((CborObject.CborList) cbor).value.stream()
                    .map(UserPublicKeyLink::fromCbor)
                    .collect(Collectors.toList()))
                    .orElse(Collections.emptyList());
            checkNewLinkCount(existingChain, updatedChain);

            // Check proof of work is sufficient, unless it is an identity change
            boolean rateLimited = rateLimit && (existingChain.isEmpty() || existingChain.size() > MAX_FREE_IDENTITY_CHANGES);
            if (rateLimited) {
                Optional<RequiredDifficulty> retry = checkProofOfWork(proof, updatedChain);
                if (retry.isPresent())
                    return Futures.of(retry);
            }

            List<UserPublicKeyLink> mergedChain = UserPublicKeyLink.merge(username, existingChain, updatedChain, ipfs).get();
            if (mergedChain.equals(existingChain))
                return Futures.of(Optional.empty());
            // one key heading two usernames would leave the routing log unable to say whose it is
            Set<PublicKeyHash> had = existingChain.stream().map(l -> l.owner).collect(Collectors.toSet());
            for (UserPublicKeyLink link : mergedChain) {
                String other = reverseLookup.get(link.owner);
                if (! had.contains(link.owner) && other != null && ! other.equals(username))
                    throw new IllegalStateException("That key already belongs to another username");
            }
            if (! isApprovedIfItMustBe(username, existingChain, mergedChain, token))
                throw new IllegalStateException("A rotation away from an Ed25519 identity needs the approval of its home server");
            CborObject.CborList mergedChainCbor = new CborObject.CborList(mergedChain.stream()
                    .map(Cborable::toCbor)
                    .collect(Collectors.toList()));
            Multihash mergedChainHash = IpfsTransaction.call(peergosIdentity,
                    tid -> ipfs.put(peergosIdentity, signer, mergedChainCbor.toByteArray(), hasher, tid),
                    ipfs).get();
            synchronized (this) {
                return IpfsTransaction.call(peergosIdentity,
                        tid -> champ.put(peergosIdentity, signer, username.getBytes(), existing, new CborObject.CborMerkleLink(mergedChainHash), Optional.empty(), tid)
                                .thenCompose(newPkiRoot -> current.props.get().withChamp(newPkiRoot)
                                        .commit(peergosIdentity, signer, currentRoot, currentSequence, mutable, ipfs, hasher, tid)),
                        ipfs
                ).thenApply(committed -> {
                    if (existingChain.isEmpty())
                        usernames.add(username);
                    PublicKeyHash owner = updatedChain.get(updatedChain.size() - 1).owner;
                    reverseLookup.put(owner, username);
                    chains.put(username, mergedChain);
                    currentRoot = committed.get(signer).hash;
                    currentSequence = committed.get(signer).sequence;
                    if (rateLimited)
                        difficultyGenerator.addEvent();
                    return Optional.empty();
                });
            }
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    @Override
    public synchronized CompletableFuture<List<UserPublicKeyLink>> getChain(String username) {
        return CompletableFuture.completedFuture(chains.getOrDefault(username, Collections.emptyList()));
    }

    @Override
    public synchronized CompletableFuture<String> getUsername(PublicKeyHash key) {
        return CompletableFuture.completedFuture(Optional.ofNullable(reverseLookup.get(key))
                .orElseThrow(() -> new IllegalStateException("Unknown identity key: " + key)));
    }

    @Override
    public CompletableFuture<List<String>> getUsernames(String prefix) {
        synchronized (this) {
            return CompletableFuture.completedFuture(new ArrayList<>(usernames));
        }
    }

    @Override
    public CompletableFuture<Optional<Multihash>> getNextServerId(Multihash serverId) {
        return ipfs.getIpnsEntry(serverId)
                .thenApply(e -> e.getValue(serverId, crypto).join().host);
    }

    @Override
    public CompletableFuture<UserSnapshot> migrateUser(String username,
                                                       List<UserPublicKeyLink> newChain,
                                                       Multihash currentStorageId,
                                                       Optional<BatWithId> mirrorBat,
                                                       LocalDateTime latestLinkCountUpdate,
                                                       long currentUsage,
                                                       boolean commitToPki) {
        throw new IllegalStateException("Migration from pki node unimplemented!");
    }

    @Override
    public void close() throws IOException {}
}
