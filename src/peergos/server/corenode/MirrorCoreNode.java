package peergos.server.corenode;

import peergos.server.*;
import peergos.server.login.*;
import peergos.server.space.*;
import peergos.server.storage.*;
import peergos.server.storage.admin.QuotaAdmin;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.hamt.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.mutable.*;
import peergos.shared.resolution.*;
import peergos.shared.social.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.*;
import java.util.function.*;
import java.util.logging.*;
import java.util.stream.*;

public class MirrorCoreNode implements CoreNode {
    public static final int MAX_SNAPSHOTS = 10;
    private static final Logger LOG = Logging.LOG();

    private final CoreNode writeTarget;
    private final JdbcAccount rawAccount;
    private final BatCave batCave;
    private final Account account;
    private final MutablePointersProxy p2pMutable;
    private final DeletableContentAddressedStorage ipfs;
    private final JdbcIpnsAndSocial rawPointers;
    private final MutablePointers localPointers;
    private final TransactionStore transactions;
    private final JdbcIpnsAndSocial localSocial;
    private final UsageStore usageStore;
    private final QuotaAdmin quotas;
    private final LinkRetrievalCounter linkCounts;
    private final PublicKeyHash pkiOwnerIdentity;
    private final Cid ourNodeId;
    private final Multihash pkiPeerId;
    private final Optional<BatWithId> instanceBat;
    private final Hasher hasher;
    private final Crypto crypto;
    private final ExecutorService mirrorPool = Threads.newPool(1, "Mirror-");
    private final List<String> unlistedUsernames;
    // A MutablePointers that routes each read to the owner's home server (or locally), rather than
    // defaulting every read to the pki node like the raw p2pMutable proxy does.
    private final MutablePointers routingPointers;
    private final boolean mirrorPki;
    public static final long LAZY_PKI_REFRESH_MILLIS = 60_000;
    // only without a mirror
    private final LazyPki lazyPki;
    private volatile PublicKeyHash lazyPkiKey;

    private volatile CorenodeState state;
    private final Path statePath;
    private volatile boolean running = true, initialized = false;
    private final ReentrantLock updating = new ReentrantLock();

    public MirrorCoreNode(CoreNode writeTarget,
                          JdbcAccount rawAccount,
                          BatCave batCave,
                          Account account,
                          MutablePointersProxy p2pMutable,
                          DeletableContentAddressedStorage ipfs,
                          JdbcIpnsAndSocial rawPointers,
                          MutablePointers localPointers,
                          TransactionStore transactions,
                          JdbcIpnsAndSocial localSocial,
                          UsageStore usageStore,
                          QuotaAdmin quotas,
                          LinkRetrievalCounter linkCounts,
                          Multihash pkiPeerId,
                          PublicKeyHash pkiOwnerIdentity,
                          Path statePath,
                          Optional<BatWithId> instanceBat,
                          List<String> unlistedUsernames,
                          boolean mirrorPki,
                          Crypto crypto) {
        this.writeTarget = writeTarget;
        this.rawAccount = rawAccount;
        this.batCave = batCave;
        this.account = account;
        this.p2pMutable = p2pMutable;
        this.ipfs = ipfs;
        this.rawPointers = rawPointers;
        this.localPointers = localPointers;
        this.transactions = transactions;
        this.localSocial = localSocial;
        this.usageStore = usageStore;
        this.quotas = quotas;
        this.linkCounts = linkCounts;
        this.pkiPeerId = pkiPeerId;
        this.pkiOwnerIdentity = pkiOwnerIdentity;
        this.statePath = statePath;
        this.ourNodeId = ipfs.id().join();
        this.instanceBat = instanceBat;
        this.unlistedUsernames = unlistedUsernames;
        this.mirrorPki = mirrorPki;
        this.hasher = crypto.hasher;
        this.crypto = crypto;
        this.routingPointers = new ProxyingMutablePointers(List.of(ourNodeId), this, localPointers, p2pMutable, owner -> false);
        ContentAddressedStorage pkiBlocks = new DelegatingDeletableStorage(ipfs) {
            @Override
            public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid hash, Optional<BatWithId> bat) {
                return ipfs.get(List.of(pkiPeerId), owner, hash, Optional.empty(), ourNodeId, hasher, true);
            }
        };
        this.lazyPki = mirrorPki ? null : new LazyPki(pkiOwnerIdentity, this::fetchPkiTree, pkiBlocks, ipfs, writeTarget,
                this::localOwner, hasher, LAZY_PKI_REFRESH_MILLIS);
        CorenodeState loaded = null;
        // a state file left by an earlier mirroring run would never be updated
        if (mirrorPki) {
            try {
                loaded = load(statePath, pkiOwnerIdentity);
            } catch (IOException e) {
                Logging.LOG().info("No previous pki state file present");
            }
        }
        this.state = loaded != null ? loaded :
                CorenodeState.buildEmpty(pkiOwnerIdentity, pkiOwnerIdentity, MaybeMultihash.empty(), MaybeMultihash.empty());
        this.state.reverseLookup.put(pkiOwnerIdentity, "peergos");
    }

    @Override
    public void initialize(boolean mirrorUsers) {
        if (! mirrorPki) {
            usageStore.addUserIfAbsent("peergos");
            usageStore.addWriter("peergos", pkiOwnerIdentity);
            initialized = true;
            if (mirrorUsers)
                mirrorPool.submit(() -> mirrorExternalUsers());
            return;
        }
        try {
            // first mirror pki blocks locally
            if (state.usernames.isEmpty()) {
                long t1 = System.currentTimeMillis();
                usageStore.addUserIfAbsent("peergos");
                usageStore.addWriter("peergos", pkiOwnerIdentity);
                CorenodeRoots remote = getPkiState().left;
                List<Multihash> pkiStorageProviders = List.of(pkiPeerId);
                TransactionId tid = transactions.startTransaction(pkiOwnerIdentity);
                try {
                    MaybeMultihash currentTree = IpfsCoreNode.getTreeRoot(pkiStorageProviders, pkiOwnerIdentity, remote.pkiKeyTarget, ourNodeId, hasher, ipfs);
                    usageStore.addWriter("peergos", remote.pkiKey);
                    ipfs.mirror("peergos", pkiOwnerIdentity, remote.pkiKey, pkiStorageProviders, Optional.empty(), currentTree.toOptional().map(m -> (Cid)m),
                            Optional.empty(), ipfs.id().join(), (x, y, z) -> {}, tid, hasher).join();
                } finally {
                    transactions.closeTransaction(pkiOwnerIdentity, tid);
                }
                long t2 = System.currentTimeMillis();
                System.out.println("PKI MIRROR TOOK " + (t2-t1)/1000);
            }
            boolean changed = update();
            if (changed)
                saveState();
            initialized = true;
            if (mirrorUsers)
                mirrorPool.submit(() -> mirrorExternalUsers());
        } catch (Throwable t) {
            Logging.LOG().log(Level.SEVERE, "Couldn't update mirror pki state: " + t.getMessage(), t);
        }
    }

    private void mirrorExternalUsers() {
        while (true) {
            try {
                List<String> localQuotaUsernames = quotas.getLocalUsernames();
                List<Multihash> ourPeerIds = ipfs.ids().join()
                        .stream()
                        .map(Cid::bareMultihash)
                        .toList();
                List<String> externalUsersToMirror = localQuotaUsernames.stream()
                        .filter(n -> {
                            List<UserPublicKeyLink> chain = getChain(n).join();
                            if (chain.isEmpty())
                                return false;
                            List<Multihash> homes = chain.get(chain.size() - 1).claim.storageProviders;
                            if (homes.isEmpty())
                                return false;
                            return !ourPeerIds.contains(homes.get(0).bareMultihash());
                        }).toList();
                for (String username : externalUsersToMirror) {
                    long quota = quotas.getQuota(username);
                    if (quota <= 1024*1024)
                        continue;
                    List<BatWithId> localMirrorBats = batCave.getUserBats(username, new byte[0]).join();
                    if (localMirrorBats.isEmpty())
                        continue;
                    LOG.info("Mirroring " + username + " data locally..");
                    try {
                        long t0 = System.currentTimeMillis();
                        PublicKeyHash owner = getPublicKeyHash(username).join().get();
                        Map<PublicKeyHash, byte[]> pointers = Mirror.mirrorUser(username, Optional.empty(),
                                Optional.of(localMirrorBats.get(localMirrorBats.size() - 1)), this, routingPointers,
                                null, ipfs, rawPointers, rawAccount, transactions, linkCounts, usageStore, hasher);
                        SpaceCheckingKeyFilter.processCorenodeEvent(username, owner, pointers.keySet(), usageStore, quotas, ipfs, routingPointers, hasher);
                        long t1 = System.currentTimeMillis();
                        LOG.info("Finished mirroring " + username + " data in " + (t1 - t0) / 1_000 + "s");
                    } catch (Exception e) {
                        LOG.log(Level.WARNING, "Error mirroring user " + username, e);
                    }
                }
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Error mirroring users", e);
            } finally {
                Threads.sleep(60_000);
            }
        }
    }

    private static class CorenodeRoots {
        final PublicKeyHash pkiOwnerIdentity, pkiKey;
        final MaybeMultihash pkiOwnerTarget, pkiKeyTarget;

        public CorenodeRoots(PublicKeyHash pkiOwnerIdentity, PublicKeyHash pkiKey, MaybeMultihash pkiOwnerTarget, MaybeMultihash pkiKeyTarget) {
            this.pkiOwnerIdentity = pkiOwnerIdentity;
            this.pkiKey = pkiKey;
            this.pkiOwnerTarget = pkiOwnerTarget;
            this.pkiKeyTarget = pkiKeyTarget;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            CorenodeRoots that = (CorenodeRoots) o;
            return pkiOwnerIdentity.equals(that.pkiOwnerIdentity) && pkiKey.equals(that.pkiKey) && pkiOwnerTarget.equals(that.pkiOwnerTarget) && pkiKeyTarget.equals(that.pkiKeyTarget);
        }

        @Override
        public int hashCode() {
            return Objects.hash(pkiOwnerIdentity, pkiKey, pkiOwnerTarget, pkiKeyTarget);
        }
    }

    private static class CorenodeState implements Cborable {
        private final CorenodeRoots roots;

        private final Map<String, List<UserPublicKeyLink>> chains;
        private final Map<PublicKeyHash, String> reverseLookup;
        private final List<String> usernames;

        public CorenodeState(CorenodeRoots roots,
                             Map<String, List<UserPublicKeyLink>> chains,
                             Map<PublicKeyHash, String> reverseLookup,
                             List<String> usernames) {
            this.roots = roots;
            this.chains = chains;
            this.reverseLookup = reverseLookup;
            this.usernames = usernames;
        }

        public static CorenodeState buildEmpty(PublicKeyHash pkiOwnerIdentity,
                                               PublicKeyHash pkiKey,
                                               MaybeMultihash pkiOwnerTarget,
                                               MaybeMultihash pkiKeyTarget) {
            return new CorenodeState(new CorenodeRoots(pkiOwnerIdentity, pkiKey, pkiOwnerTarget, pkiKeyTarget), new HashMap<>(),
                    new HashMap<>(), new ArrayList<>());
        }

        public void load(CorenodeState other) {
            chains.putAll(other.chains);
            reverseLookup.putAll(other.reverseLookup);
            usernames.clear();
            usernames.addAll(other.usernames);
        }

        @Override
        public CborObject toCbor() {
            Map<String, Cborable> res = new TreeMap<>();
            res.put("peergosKey", roots.pkiOwnerIdentity);
            res.put("peergosTarget", roots.pkiOwnerTarget);
            res.put("pkiKey", roots.pkiKey);
            res.put("pkiTarget", roots.pkiKeyTarget);

            TreeMap<String, Cborable> chainsMap = chains.entrySet()
                .stream()
                .collect(Collectors.toMap(
                    e -> e.getKey(),
                    e -> new CborObject.CborList(e.getValue()),
                    (a,b) -> a,
                    TreeMap::new
                ));
            res.put("chains", CborObject.CborMap.build(chainsMap));
            TreeMap<CborObject, Cborable> reverseMap = reverseLookup.entrySet()
                .stream()
                .collect(Collectors.toMap(
                    e -> e.getKey().toCbor(),
                    e -> new CborObject.CborString(e.getValue()),
                    (a,b) -> a,
                    TreeMap::new
                ));
            res.put("reverse", new CborObject.CborList(reverseMap));
            res.put("usernames", new CborObject.CborList(usernames.stream()
                    .map(CborObject.CborString::new)
                    .collect(Collectors.toList())));

            return CborObject.CborMap.build(res);
        }

        public static CorenodeState fromCbor(CborObject cbor) {
            CborObject.CborMap map = (CborObject.CborMap) cbor;
            PublicKeyHash peergosKey = map.get("peergosKey", PublicKeyHash::fromCbor);
            PublicKeyHash pkiKey = map.get("pkiKey", PublicKeyHash::fromCbor);
            MaybeMultihash peergosTarget = map.get("peergosTarget", MaybeMultihash::fromCbor);
            MaybeMultihash pkiTarget = map.get("pkiTarget", MaybeMultihash::fromCbor);

            Function<Cborable, String> fromString = e -> ((CborObject.CborString) e).value;
            Function<? super Cborable, List<UserPublicKeyLink>> chainParser =
                    c -> ((CborObject.CborList) c).map(UserPublicKeyLink::fromCbor);
            Map<String, List<UserPublicKeyLink>> chains = ((CborObject.CborMap)map.get("chains"))
                    .toMap(fromString, chainParser);

            Map<PublicKeyHash, String> reverse = ((CborObject.CborList)map.get("reverse"))
                    .getMap(PublicKeyHash::fromCbor, fromString);

            List<String> usernames = map.getList("usernames", fromString);
            return new CorenodeState(new CorenodeRoots(peergosKey, pkiKey, peergosTarget, pkiTarget), chains, reverse, usernames);
        }
    }

    public void start() {
        if (! mirrorPki)
            return;
        running = true;
        new Thread(() -> {
            while (running) {
                try {
                    Thread.sleep(60_000);
                    boolean changed = update();
                    if (changed)
                        saveState();
                } catch (Throwable t) {
                    Logging.LOG().log(Level.SEVERE, t.getMessage(), t);
                }
            }
        }, "Mirroring PKI node").start();
    }

    private synchronized void saveState() {
        byte[] serialized = state.toCbor().serialize();
        Logging.LOG().info("Writing "+ serialized.length +" bytes to "+ statePath);
        try {
            Files.write(
                    statePath,
                    serialized,
                    StandardOpenOption.CREATE);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static CorenodeState load(Path statePath, PublicKeyHash pkiNodeIdentity) throws IOException {
        boolean exists = Files.exists(statePath);
        Logging.LOG().info("Reading state from " + statePath + " which exists ? " + exists);
        byte[] data = Files.readAllBytes(statePath);
        CborObject object = CborObject.fromByteArray(data);
        return CorenodeState.fromCbor(object);
    }

    /** The peergos identity the chain we hold names after the configured one */
    private PublicKeyHash currentPeergosIdentity() {
        try {
            List<UserPublicKeyLink> peergosChain = mirrorPki ?
                    state.chains.getOrDefault(PeergosIdentity.USERNAME, Collections.emptyList()) :
                    lazyPki.getChainWithoutRefresh(PeergosIdentity.USERNAME);
            return PeergosIdentity.current(pkiOwnerIdentity, peergosChain, ipfs)
                    .orTimeout(30, TimeUnit.SECONDS).join();
        } catch (Exception e) {
            Logging.LOG().log(Level.WARNING, "Couldn't follow the peergos chain: " + e.getMessage(), e);
            return pkiOwnerIdentity;
        }
    }

    private Pair<CorenodeRoots, byte[]> getPkiState() {
        PublicKeyHash peergos = currentPeergosIdentity();
        byte[] pkiIdPointer = p2pMutable.getPointer(pkiPeerId, peergos, peergos)
                .orTimeout(30, TimeUnit.SECONDS).join().get();
        PointerUpdate fresh = MutablePointers.parsePointerTarget(pkiIdPointer, peergos, peergos, ipfs).join();
        MaybeMultihash newPeergosRoot = fresh.updated;

        CommittedWriterData currentPeergosWd = IpfsCoreNode.getWriterData(List.of(pkiPeerId), peergos,
                (Cid)newPeergosRoot.get(), fresh.sequence, ourNodeId, hasher, ipfs)
                .orTimeout(30, TimeUnit.SECONDS).join();
        PublicKeyHash pkiKey = currentPeergosWd.props.get().namedOwnedKeys.get("pki").ownedKey;
        if (pkiKey == null)
            throw new IllegalStateException("No pki key on owner: " + peergos);

        byte[] newPointer = p2pMutable.getPointer(pkiPeerId, pkiOwnerIdentity, pkiKey)
                .orTimeout(30, TimeUnit.SECONDS).join().get();
        PointerUpdate pkiUpdateCas = MutablePointers.parsePointerTarget(newPointer, pkiOwnerIdentity, pkiKey, ipfs).join();
        MaybeMultihash currentPkiRoot = pkiUpdateCas.updated;
        return new Pair<>(new CorenodeRoots(pkiOwnerIdentity, pkiKey, newPeergosRoot, currentPkiRoot), newPointer);
    }

    private MaybeMultihash fetchPkiTree() {
        CorenodeRoots roots = getPkiState().left;
        if (! roots.pkiKey.equals(lazyPkiKey)) {
            usageStore.addWriter("peergos", roots.pkiKey);
            lazyPkiKey = roots.pkiKey;
        }
        return IpfsCoreNode.getTreeRoot(List.of(pkiPeerId), pkiOwnerIdentity, roots.pkiKeyTarget, ourNodeId, hasher, ipfs);
    }

    private Optional<String> localOwner(PublicKeyHash key) {
        try {
            return Optional.ofNullable(usageStore.getOwner(key));
        } catch (Exception notLocal) {
            return Optional.empty();
        }
    }

    /** Update our mirror of the pki, unless another update is already in flight
     *
     * @return whether there was a change
     */
    public boolean update() {
        if (! mirrorPki)
            return false;
        if (! updating.tryLock())
            return false;
        try {
            return updateMirror();
        } finally {
            updating.unlock();
        }
    }

    /** Update our mirror of the pki, waiting for any in flight update to complete first
     *
     * @return whether there was a change
     */
    public boolean forceUpdate() {
        if (! mirrorPki)
            return false;
        updating.lock();
        try {
            return updateMirror();
        } finally {
            updating.unlock();
        }
    }

    private boolean updateMirror() {
        try {
            Pair<CorenodeRoots, byte[]> remoteState = getPkiState();
            CorenodeRoots remote = remoteState.left;
            CorenodeState current = state;
            if (remote.pkiOwnerIdentity.equals(current.roots.pkiOwnerIdentity) &&
                    remote.pkiOwnerTarget.equals(current.roots.pkiOwnerTarget) &&
                    remote.pkiKey.equals(current.roots.pkiKey) &&
                    remote.pkiKeyTarget.equals(current.roots.pkiKeyTarget)) {
                return false;
            }

            Logging.LOG().info("Updating pki mirror state... Please wait. This could take a minute or two");
            CorenodeState updated = CorenodeState.buildEmpty(pkiOwnerIdentity, remote.pkiKey, remote.pkiOwnerTarget, remote.pkiKeyTarget);
            updated.load(current);

            // first retrieve all new blocks to be local
            TransactionId tid = transactions.startTransaction(pkiOwnerIdentity);
            List<Multihash> pkiStorageProviders = List.of(pkiPeerId);
            MaybeMultihash currentTree = IpfsCoreNode.getTreeRoot(pkiStorageProviders, pkiOwnerIdentity,
                    current.roots.pkiKeyTarget, ourNodeId, hasher, ipfs);
            MaybeMultihash updatedTree = IpfsCoreNode.getTreeRoot(pkiStorageProviders, pkiOwnerIdentity,
                    remote.pkiKeyTarget, ourNodeId, hasher, ipfs);

            // explicitly get other direct blocks, in theory need recursive mirror, but this is complete here
            if (updatedTree.isPresent()) {
                CommittedWriterData currentWd = IpfsCoreNode.getWriterData(pkiStorageProviders,
                        pkiOwnerIdentity, (Cid) remote.pkiKeyTarget.get(), Optional.empty(), ourNodeId, hasher, ipfs)
                        .orTimeout(30, TimeUnit.SECONDS).join();
                List<Multihash> toAdd = currentWd.props.get().toCbor().links().stream()
                        .filter(h -> updatedTree.map(m -> !m.equals(h)).orElse(true))
                        .collect(Collectors.toList());
                for (Multihash m : toAdd) {
                    ipfs.get(pkiStorageProviders, pkiOwnerIdentity, (Cid) m, Optional.empty(), ourNodeId, hasher, true)
                            .orTimeout(30, TimeUnit.SECONDS).join();
                }
            }

            Consumer<Triple<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>, Optional<CborObject.CborMerkleLink>>> consumer =
                    t -> {
                        Optional<CborObject.CborMerkleLink> newVal = t.right;
                        if (newVal.isPresent()) {
                            transactions.addBlock(newVal.get().target, tid, pkiOwnerIdentity);
                            ipfs.get(pkiStorageProviders, pkiOwnerIdentity, (Cid) newVal.get().target, Optional.empty(), ourNodeId, hasher, true)
                                    .orTimeout(30, TimeUnit.SECONDS).join();
                        }
                    };
            IpfsCoreNode.applyToDiff(pkiStorageProviders, ourNodeId, pkiOwnerIdentity, currentTree, updatedTree, 0, IpfsCoreNode::keyHash,
                    Collections.emptyList(), Collections.emptyList(),
                    consumer, ChampWrapper.BIT_WIDTH, ipfs, hasher, c -> (CborObject.CborMerkleLink)c)
                    .orTimeout(2, TimeUnit.MINUTES).join();

            // now update the mappings
            IpfsCoreNode.updateAllMappings(pkiStorageProviders, pkiOwnerIdentity, current.roots.pkiKeyTarget,
                    remote.pkiKeyTarget, ourNodeId, hasher, ipfs, updated.chains, updated.reverseLookup, updated.usernames);
            updated.usernames.removeAll(unlistedUsernames);

            // 'pin' the new pki version
            Optional<byte[]> existingPointer = rawPointers.getPointer(remote.pkiKey)
                    .orTimeout(30, TimeUnit.SECONDS).join();
            rawPointers.setPointer(remote.pkiKey, existingPointer, remoteState.right)
                    .orTimeout(30, TimeUnit.SECONDS).join();
            transactions.closeTransaction(pkiOwnerIdentity, tid);
            // Preserve any entries added to state concurrently by signup() that may have been
            // missed if they were put into current.chains during or after the putAll in load().
            current.chains.forEach(updated.chains::putIfAbsent);
            current.reverseLookup.forEach(updated.reverseLookup::putIfAbsent);
            for (String u : current.usernames) {
                if (! updated.chains.containsKey(u))
                    updated.usernames.add(u);
            }
            state = updated;
            Logging.LOG().info("... finished updating pki mirror state.");
            return true;
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    @Override
    public CompletableFuture<Optional<RequiredDifficulty>> signup(String username,
                                                                  UserPublicKeyLink chain,
                                                                  OpLog setupOperations,
                                                                  ProofOfWork proof,
                                                                  String token) {
        if (! chain.claim.storageProviders.get(0).bareMultihash().equals(ourNodeId.bareMultihash()))
            throw new IllegalStateException("Trying to signup to wrong host! " + chain.claim.storageProviders.get(0));
        if (! getChain(username).join().isEmpty())
            throw new IllegalStateException("User already exists!");
        Optional<RequiredDifficulty> pkiResult = writeTarget.updateChain(username, Arrays.asList(chain), proof, token).join();
        if (pkiResult.isPresent()) { // signup rejected
            LOG.info("Rejecting signup: required " + pkiResult.get());
            AggregatedMetrics.PKI_RATE_LIMITED.inc();
            return Futures.of(pkiResult);
        }

        if (! mirrorPki)
            lazyPki.markStale();
        usageStore.addUserIfAbsent(username);
        usageStore.addWriter(username, chain.owner);
        state.usernames.add(username);
        state.reverseLookup.put(chain.owner, username);
        state.chains.put(username, List.of(chain));
        IpfsCoreNode.applyOpLog(username, chain.owner, setupOperations, ipfs, localPointers, account, batCave);
        return Futures.of(Optional.empty());
    }

    @Override
    public CompletableFuture<Either<PaymentProperties, RequiredDifficulty>> startPaidSignup(String username,
                                                                                            UserPublicKeyLink chain,
                                                                                            ProofOfWork proof) {
        if (! chain.claim.storageProviders.get(0).bareMultihash().equals(ourNodeId.bareMultihash()))
            throw new IllegalStateException("Trying to signup to wrong host! " + chain.claim.storageProviders.get(0));
        return writeTarget.startPaidSignup(username, chain, proof);
    }

    @Override
    public CompletableFuture<PaymentProperties> completePaidSignup(String username,
                                                                   UserPublicKeyLink chain,
                                                                   OpLog setupOperations,
                                                                   byte[] signedSpaceRequest,
                                                                   ProofOfWork proof) {
        if (! getChain(username).join().isEmpty())
            throw new IllegalStateException("User already exists!");
        usageStore.addUserIfAbsent(username);
        usageStore.addWriter(username, chain.owner);
        // storage files the setup blocks under the owner's username, before the pki has the user
        state.reverseLookup.putIfAbsent(chain.owner, username);
        long t0 = System.currentTimeMillis(), t1;
        try {
            IpfsCoreNode.applyOpLog(username, chain.owner, setupOperations, ipfs, localPointers, account, batCave);
            t1 = System.currentTimeMillis();
            writeTarget.completePaidSignup(username, chain, OpLog.empty(), new byte[0], proof).join();
        } catch (RuntimeException e) {
            state.reverseLookup.remove(chain.owner, username);
            throw e;
        }
        long t2 = System.currentTimeMillis();
        LOG.info("Complete Paid signup timing - oplog: " + (t1-t0) + "ms, pki confirmation: " + (t2-t1) + "ms");
        if (! mirrorPki)
            lazyPki.markStale();
        state.usernames.add(username);
        state.reverseLookup.put(chain.owner, username);
        state.chains.put(username, List.of(chain));
        new Thread(() -> {
            try {
                update();
            } catch (Throwable t) {
                LOG.log(Level.WARNING, "Failed to update local PKI during completePaidSignup", t);
            }
        }).start();
        return Futures.of(new PaymentProperties(0));
    }

    @Override
    public CompletableFuture<Boolean> startMirror(String username, BatWithId mirrorBat, byte[] auth, ProofOfWork proof) {
        // verify auth
        PublicKeyHash identityHash = getPublicKeyHash(username).join().get();
        TimeLimited.isAllowed(Constants.CORE_URL + "startMirror", CoreNode.startMirrorParams(mirrorBat.id()), auth, 10*60, ipfs, identityHash);

        // double check mirror bat and add to db
        if (! BatId.sha256(mirrorBat.bat, hasher).join().equals(mirrorBat.id()))
            throw new IllegalStateException("Invalid BAT id for BAT");
        List<BatWithId> localMirrorBats = batCave.getUserBats(username, new byte[0]).join();
        if (! localMirrorBats.contains(mirrorBat))
            batCave.addBat(username, mirrorBat.id(), mirrorBat.bat, new byte[0]);

        return Futures.of(true);
    }

    @Override
    public CompletableFuture<Either<PaymentProperties, RequiredDifficulty>> startPaidMirror(String username, byte[] auth, ProofOfWork proof) {
        // verify auth
        PublicKeyHash identityHash = getPublicKeyHash(username).join().get();
        TimeLimited.isAllowed(Constants.CORE_URL + "startPaidMirror", auth, 10*60, ipfs, identityHash);
        return Futures.of(Either.a(new PaymentProperties(0)));
    }

    @Override
    public CompletableFuture<PaymentProperties> completePaidMirror(String username, BatWithId mirrorBat, byte[] signedSpaceRequest, ProofOfWork proof) {
        // double check mirror bat and add to db
        if (! BatId.sha256(mirrorBat.bat, hasher).join().equals(mirrorBat.id()))
            throw new IllegalStateException("Invalid BAT id for BAT");
        List<BatWithId> localMirrorBats = batCave.getUserBats(username, new byte[0]).join();
        if (! localMirrorBats.contains(mirrorBat))
            batCave.addBat(username, mirrorBat.id(), mirrorBat.bat, new byte[0]);
        return Futures.of(new PaymentProperties(0));
    }

    @Override
    public CompletableFuture<List<UserPublicKeyLink>> getChain(String username) {
        if (! mirrorPki)
            return Futures.asyncExceptionally(() -> {
                List<UserPublicKeyLink> chain = lazyPki.getChain(username);
                // a signup here is in our state before the next read of the pki root
                if (chain.isEmpty())
                    return Futures.of(state.chains.getOrDefault(username, chain));
                return Futures.of(chain);
            }, Futures::errored);
        List<UserPublicKeyLink> chain = state.chains.get(username);
        if (chain != null)
            return CompletableFuture.completedFuture(chain);
        if (! initialized)
            return writeTarget.getChain(username);

        return Futures.of(Collections.emptyList());
    }

    @Override
    public CompletableFuture<Optional<RequiredDifficulty>> updateChain(String username,
                                                                       List<UserPublicKeyLink> chain,
                                                                       ProofOfWork proof,
                                                                       String token) {
        return writeTarget.updateChain(username, chain, proof, token)
                .thenApply(x -> {
                    if (x.isEmpty()) {
                        if (mirrorPki) // wait for an update in flight, which may have read the pki before this change
                            this.forceUpdate();
                        else
                            lazyPki.markStale();
                    }
                    return x;
                });
    }

    private UserSnapshot update(UserSnapshot in) {
        return new UserSnapshot(in.username,
                in.owner,
                in.pointerState.entrySet().stream()
                        .flatMap(e -> rawPointers.getPointer(e.getKey()).join()
                                .map(v -> new Pair<>(e.getKey(), v))
                                .stream())
                        .collect(Collectors.toMap(p -> p.left, p -> p.right)),
                in.pendingFollowReqs,
                in.mirrorBats,
                in.login,
                in.linkCounts,
                in.writerQuotas);
    }

    public static CompletableFuture<Map<PublicKeyHash, byte[]>> getUserSnapshotRecursive(List<Multihash> peerIds,
                                                                                         PublicKeyHash owner,
                                                                                         PublicKeyHash writer,
                                                                                         Map<PublicKeyHash, byte[]> alreadyDone,
                                                                                         MutablePointers mutable,
                                                                                         Cid ourId,
                                                                                         DeletableContentAddressedStorage ipfs,
                                                                                         Hasher hasher) {
        return DeletableContentAddressedStorage.getDirectOwnedKeys(owner, writer, mutable,
                        (h, s) -> DeletableContentAddressedStorage.getWriterData(peerIds, owner, h, s, false, ourId, hasher, ipfs), ipfs, hasher)
                .thenCompose(directOwned -> {
                    Set<PublicKeyHash> newKeys = directOwned.stream().
                            filter(h -> ! alreadyDone.containsKey(h))
                            .collect(Collectors.toSet());
                    Map<PublicKeyHash, byte[]> done = new HashMap<>(alreadyDone);
                    return mutable.getPointer(owner, writer).thenCompose(val -> {
                        if (val.isPresent())
                            done.put(writer, val.get());
                        BiFunction<Map<PublicKeyHash, byte[]>, PublicKeyHash,
                                CompletableFuture<Map<PublicKeyHash, byte[]>>> composer =
                                (a, w) -> getUserSnapshotRecursive(peerIds, owner, w, a, mutable, ourId, ipfs, hasher)
                                        .thenApply(ws ->
                                                Stream.concat(
                                                                ws.entrySet().stream().filter(e -> ! a.containsKey(e.getKey())),
                                                                a.entrySet().stream())
                                                        .collect(Collectors.toMap(e -> e.getKey(), e -> e.getValue())));
                        return Futures.reduceAll(newKeys, done,
                                composer,
                                (a, b) -> Stream.concat(
                                                a.entrySet().stream().filter(e -> ! b.containsKey(e.getKey())),
                                                b.entrySet().stream())
                                        .collect(Collectors.toMap(e -> e.getKey(), e -> e.getValue())));
                    });
                });
    }

    public static CompletableFuture<Map<PublicKeyHash, byte[]>> getUserSnapshot(PublicKeyHash owner,
                                                                                List<Multihash> peerIds,
                                                                                MutablePointers mutable,
                                                                                Cid ourId,
                                                                                DeletableContentAddressedStorage dht,
                                                                                Hasher hasher) {
        return getUserSnapshotRecursive(peerIds, owner, owner, Collections.emptyMap(), mutable, ourId, dht, hasher);
    }

    private boolean isHome(String username, Set<Multihash> ourIds) {
        List<UserPublicKeyLink> chain = getChain(username).join();
        return ! chain.isEmpty() &&
                chain.get(chain.size() - 1).claim.storageProviders.stream()
                        .map(Multihash::bareMultihash)
                        .anyMatch(ourIds::contains);
    }

    @Override
    public CompletableFuture<List<UserSnapshot>> getSnapshots(String prefix, BatWithId suppliedBat, LocalDateTime latestLinkCountUpdate) {
        if (instanceBat.isEmpty())
            throw new IllegalStateException("This server does not have an instance bat.");
        // defend against timing attacks checking bat
        byte[] salt = crypto.random.randomBytes(8);
        byte[] supplied = hasher.sha256(ArrayOps.concat(suppliedBat.serialize(), salt)).join();
        byte[] expected = hasher.sha256(ArrayOps.concat(instanceBat.get().serialize(), salt)).join();
        if (! Arrays.equals(supplied, expected))
            throw new IllegalStateException("Unauthorized!");
        List<String> localUsernames = quotas.getLocalUsernames().stream().sorted().toList();
        LOG.info("GetSnapshots("+prefix+") got " + localUsernames.size() + " local usernames.");
        Set<Multihash> ourIds = ipfs.ids().join().stream().map(Cid::bareMultihash).collect(Collectors.toSet());
        return Futures.of(localUsernames.stream()
                .filter(n -> n.compareTo(prefix) > 0 && isHome(n, ourIds))
                .limit(MAX_SNAPSHOTS)
                .parallel()
                .map(n -> {
                    List<UserPublicKeyLink> chain = getChain(n).join();
                    PublicKeyHash owner = chain.get(chain.size() - 1).owner;
                    return getUserSnapshot(owner, List.of(ourNodeId), localPointers, ourNodeId, ipfs, hasher)
                    .thenApply(pointers -> new UserSnapshot(n, owner, pointers,
                            localSocial.getAndParseFollowRequests(owner),
                            batCave.getUserBats(n, new byte[0]).join(),
                            rawAccount.getLoginData(n), linkCounts.getUpdatedCounts(n, latestLinkCountUpdate),
                            usageStore.getSignedWriterQuotas(n)));
                })
                .map(CompletableFuture::join)
                .toList());
    }

    @Override
    public CompletableFuture<UserSnapshot> migrateUser(String username,
                                                       List<UserPublicKeyLink> newChain,
                                                       Multihash currentStorageId,
                                                       Optional<BatWithId> mirrorBat,
                                                       LocalDateTime latestLinkCountUpdate,
                                                       long currentUsage,
                                                       boolean commitToPki) {
        // check chain validity before proceeding further
        List<UserPublicKeyLink> existingChain = getChain(username).join();
        UserPublicKeyLink currentLast = existingChain.get(existingChain.size() - 1);
        UserPublicKeyLink newLast = newChain.get(newChain.size() - 1);
        if (currentLast.claim.expiry.isAfter(newLast.claim.expiry))
            throw new IllegalStateException("Migration claim has earlier expiry than current one!");
        // only the user can sign a new claim, the current one is public
        if (newLast.equals(currentLast))
            throw new IllegalStateException("Migration requires a new claim!");
        if (! currentStorageId.bareMultihash().equals(currentLast.claim.storageProviders.get(0).bareMultihash()))
            throw new IllegalStateException("Incorrect current storage server for migration!");
        UserPublicKeyLink.merge(username, existingChain, newChain, ipfs).join();
        Multihash migrationTargetNode = newLast.claim.storageProviders.get(0);
        PublicKeyHash owner = newLast.owner;

        if (currentStorageId.equals(ourNodeId)) {
            // a user is migrating away from this server
            ProofOfWork work = ProofOfWork.empty();
            LinkCounts updated = linkCounts.getUpdatedCounts(username, latestLinkCountUpdate);
            UserSnapshot snapshot = getUserSnapshot(owner, currentLast.claim.storageProviders, routingPointers, ourNodeId, ipfs, hasher)
                    .thenApply(pointers -> new UserSnapshot(username,
                            currentLast.owner,
                            pointers,
                            localSocial.getAndParseFollowRequests(owner),
                            batCave.getUserBats(username, new byte[0]).join(),
                            rawAccount.getLoginData(username), updated,
                            usageStore.getSignedWriterQuotas(username))).join();
            if (commitToPki)
                updateChain(username, newChain, work, "").join();
            // from this point on new writes are proxied to the new storage server if we committed to the PKI
            return Futures.of(update(snapshot));
        }

        if (migrationTargetNode.equals(ourNodeId)) {
            long quota = quotas.getQuota(username);
            if (quota < currentUsage)
                throw new IllegalStateException("Not enough space quota on this server to migrate here!");
            // We are copying data to this node
            // Make sure we have the mirror bat stored in out batStore first
            if (mirrorBat.isPresent()) {
                BatWithId bat = mirrorBat.get();
                // double check it
                if (! BatId.sha256(bat.bat, hasher).join().equals(bat.id()))
                    throw new IllegalStateException("Invalid BAT id for BAT");
                List<BatWithId> localMirrorBats = batCave.getUserBats(username, new byte[0]).join();
                if (! localMirrorBats.contains(bat))
                    batCave.addBat(username, bat.id(), bat.bat, new byte[0]);
            }
            List<Multihash> storageProviders = getStorageProviders(owner);
            // Mirror all the data locally
            Mirror.mirrorUser(username, Optional.empty(), mirrorBat, this, routingPointers, null,
                    ipfs, rawPointers, rawAccount, transactions, linkCounts, usageStore, hasher);
            Map<PublicKeyHash, byte[]> mirrored = Mirror.mirrorUser(username, Optional.empty(), mirrorBat,
                    this, routingPointers, null, ipfs, rawPointers, rawAccount, transactions, linkCounts,
                    usageStore, hasher);

            // Proxy call to their current storage server
            LocalDateTime localLatestLinkCountTime = linkCounts.getLatestModificationTime(username).orElse(LocalDateTime.MIN);
            UserSnapshot res = writeTarget.migrateUser(username, newChain, currentStorageId, mirrorBat,
                    localLatestLinkCountTime, currentUsage, false).join();
            // make sure login data, link counts, pending follow reqs are present locally before updating PKI via remote server
            commitUpdate(res, username, storageProviders, owner, mirrorBat, mirrored);
            mirrored = res.pointerState;

            // now tell remote node to commit to the PKI
            res = writeTarget.migrateUser(username, newChain, currentStorageId, mirrorBat,
                    localLatestLinkCountTime, currentUsage, true).join();

            // pick up the new pki data locally
            if (mirrorPki)
                update();
            else
                lazyPki.markStale();

            // commit any new diff
            commitUpdate(res, username, storageProviders, owner, mirrorBat, mirrored);

            // Make sure usage is updated
            List<Multihash> us = List.of(ourNodeId.bareMultihash());
            Set<PublicKeyHash> allUserKeys = DeletableContentAddressedStorage.getOwnedKeysRecursive(owner, owner, routingPointers,
                    (h, s) -> DeletableContentAddressedStorage.getWriterData(us, owner, h, s, true, ourNodeId, hasher, ipfs), ipfs, hasher).join();
            SpaceCheckingKeyFilter.processCorenodeEvent(username, owner, allUserKeys, usageStore, quotas, ipfs, routingPointers, hasher);
            importWriterQuotas(res.writerQuotas, username, owner, allUserKeys);
            return Futures.of(res);
        } else // Proxy call to their target storage server
            return writeTarget.migrateUser(username, newChain, migrationTargetNode, mirrorBat, latestLinkCountUpdate, currentUsage, commitToPki);
    }

    private void importWriterQuotas(List<byte[]> signedQuotas,
                                    String username,
                                    PublicKeyHash owner,
                                    Set<PublicKeyHash> allUserKeys) {
        for (byte[] signed : signedQuotas) {
            try {
                WriterQuotaRequest req = WriterQuotas.verify(signed, owner, username, usageStore, ipfs);
                if (! allUserKeys.contains(req.writer))
                    continue;
                usageStore.setWriterQuota(username, req.writer, req.bytes, req.utcMillis, signed);
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Dropping invalid writer quota of " + username, e);
            }
        }
    }

    private void commitUpdate(UserSnapshot res,
                              String username,
                              List<Multihash> storageProviders,
                              PublicKeyHash owner,
                              Optional<BatWithId> mirrorBat,
                              Map<PublicKeyHash, byte[]> mirrored) {
        List<BatWithId> localMirrorBats = batCave.getUserBats(username, new byte[0]).join();
        res.mirrorBats.forEach(b -> {
            if (! localMirrorBats.contains(b))
                batCave.addBat(username, b.id(), b.bat, new byte[0]);
        });
        res.login.ifPresent(rawAccount::setLoginData);

        // commit diff since our mirror above
        for (Map.Entry<PublicKeyHash, byte[]> e : res.pointerState.entrySet()) {
            byte[] existingVal = mirrored.get(e.getKey());
            if (! Arrays.equals(existingVal, e.getValue())) {
                Mirror.mirrorMerkleTree(username, owner, e.getKey(), storageProviders, e.getValue(), mirrorBat,
                        ipfs, rawPointers, transactions, usageStore, hasher);
            }
        }

        // Copy pending follow requests to local server
        List<byte[]> existing = localSocial.getRawFollowRequests(owner);
        for (BlindFollowRequest req : res.pendingFollowReqs) {
            // write directly to local social database to avoid being redirected to user's current node
            if (existing.stream().noneMatch(b -> Arrays.equals(b, req.serialize())))
                localSocial.addFollowRequest(owner, req.serialize()).join();
        }

        // update local link counts
        linkCounts.setCounts(username, res.linkCounts);
    }

    @Override
    public CompletableFuture<String> getUsername(PublicKeyHash key) {
        String username = state.reverseLookup.get(key);
        if (username != null)
            return CompletableFuture.completedFuture(username);
        if (! mirrorPki)
            return Futures.asyncExceptionally(() -> Futures.of(lazyPki.getUsername(key)), Futures::errored);
        if (! initialized)
            return writeTarget.getUsername(key);
        return lookupMissingOwner(key);
    }

    private static final long MISSING_OWNER_RETRY_MILLIS = 30_000;
    private final LRUCache<PublicKeyHash, Long> recentlyMissingOwners = new LRUCache<>(10_000);

    /** A user who just signed up through another server is in the pki before our next mirror update */
    private CompletableFuture<String> lookupMissingOwner(PublicKeyHash key) {
        long now = System.currentTimeMillis();
        synchronized (recentlyMissingOwners) {
            Long missedAt = recentlyMissingOwners.get(key);
            if (missedAt != null && now - missedAt < MISSING_OWNER_RETRY_MILLIS)
                return Futures.errored(new IllegalStateException("Unknown identity key: " + key));
        }
        return Futures.asyncExceptionally(() -> writeTarget.getUsername(key)
                        .thenCompose(username -> writeTarget.getChain(username)
                                .thenApply(chain -> {
                                    UserPublicKeyLink last = chain.isEmpty() ? null : chain.get(chain.size() - 1);
                                    if (last == null || ! last.owner.equals(key) || ! last.claim.username.equals(username))
                                        throw new IllegalStateException("Unknown identity key: " + key);
                                    CorenodeState current = state;
                                    // a chain we hold that doesn't name this key yet is stale: the user rotated
                                    // through another instance since our last mirror update
                                    current.chains.merge(username, chain, (held, fetched) -> fetched.size() > held.size() ? fetched : held);
                                    current.reverseLookup.putIfAbsent(key, username);
                                    if (! current.usernames.contains(username))
                                        current.usernames.add(username);
                                    return username;
                                })),
                t -> {
                    synchronized (recentlyMissingOwners) {
                        recentlyMissingOwners.put(key, now);
                    }
                    return Futures.errored(new IllegalStateException("Unknown identity key: " + key));
                });
    }

    @Override
    public CompletableFuture<List<String>> getUsernames(String prefix) {
        if (! mirrorPki)
            return Futures.of(Stream.of(usageStore.getAllOwners().stream().map(p -> p.left),
                            lazyPki.getCachedUsernames().stream(),
                            state.usernames.stream())
                    .flatMap(x -> x)
                    .distinct()
                    .sorted()
                    .toList());
        if (! state.usernames.isEmpty())
            return CompletableFuture.completedFuture(state.usernames);
        if (! initialized)
            return writeTarget.getUsernames(prefix);
        return CompletableFuture.completedFuture(state.usernames);
    }

    @Override
    public List<Multihash> getStorageProviders(PublicKeyHash owner) {
        String username = getUsername(owner).join();
        List<UserPublicKeyLink> chain = getChain(username).join();
        if (chain.isEmpty())
            return Collections.emptyList();
        List<Multihash> fromPki = chain.get(chain.size() - 1).claim.storageProviders;
        List<Multihash> withIdRotations = fromPki.stream()
                .map(h -> rotatedServers.getOrDefault(h.bareMultihash(), h))
                .collect(Collectors.toList());
        return withIdRotations;
    }

    private final LRUCache<Multihash, Multihash> rotatedServers = new LRUCache<>(100);

    @Override
    public CompletableFuture<Optional<Multihash>> getNextServerId(Multihash serverId) {
        return ipfs.getIpnsEntry(serverId)
                .thenApply(e -> {
                    ResolutionRecord value = e.getValue(serverId, crypto).join();
                    if (value.moved)
                        value.host.ifPresent(newHost -> rotatedServers.put(serverId, new Cid(1, Cid.Codec.LibP2pKey, newHost.type, newHost.getHash())));
                    return value.host;
                });
    }

    @Override
    public void close() {
        running = false;
    }
}
