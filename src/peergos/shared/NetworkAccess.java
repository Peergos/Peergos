package peergos.shared;
import java.util.function.*;
import java.util.logging.*;

import jsinterop.annotations.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.SigningDomain;
import peergos.shared.crypto.hash.*;
import peergos.shared.hamt.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.login.*;
import peergos.shared.mutable.*;
import peergos.shared.social.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.storage.controller.*;
import peergos.shared.routing.IdentityKeys;
import peergos.shared.routing.IdentityRouting;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

/**
 *  This class is unprivileged - doesn't have any private keys
 */
public class NetworkAccess {
    private static final Logger LOG = Logger.getLogger(NetworkAccess.class.getName());
    public static void disableLog() {
        LOG.setLevel(Level.OFF);
    }

    public final Hasher hasher;
    public final CoreNode coreNode;
    public final Account account;
    public final SocialNetwork social;
    public final ContentAddressedStorage dhtClient;
    public final BatCave batCave;
    public final Optional<EncryptedBatCache> batCache;
    public final MutablePointers mutable;
    public final MutableTree tree;
    public final WriteSynchronizer synchronizer;
    public final InstanceAdmin instanceAdmin;
    public final SpaceUsage spaceUsage;
    public final ServerMessager serverMessager;
    public final IdentityRouting identityRouting;

    @JsProperty
    public final List<String> usernames;
    public final CryptreeCache cache;
    private final LocalDateTime creationTime;
    private final boolean isJavascript;

    public NetworkAccess(CoreNode coreNode,
                         Account account,
                         SocialNetwork social,
                         ContentAddressedStorage dhtClient,
                         BatCave batCave,
                         Optional<EncryptedBatCache> batCache,
                         MutablePointers mutable,
                         MutableTree tree,
                         WriteSynchronizer synchronizer,
                         InstanceAdmin instanceAdmin,
                         SpaceUsage spaceUsage,
                         ServerMessager serverMessager,
                         IdentityRouting identityRouting,
                         Hasher hasher,
                         List<String> usernames,
                         CryptreeCache cache,
                         boolean isJavascript) {
        this.coreNode = coreNode;
        this.account = account;
        this.social = social;
        this.dhtClient = dhtClient;
        this.batCave = batCave;
        this.batCache = batCache;
        this.mutable = mutable;
        this.tree = tree;
        this.synchronizer = synchronizer;
        this.instanceAdmin = instanceAdmin;
        this.spaceUsage = spaceUsage;
        this.serverMessager = serverMessager;
        this.identityRouting = identityRouting;
        this.hasher = hasher;
        this.usernames = usernames;
        this.cache = cache;
        this.creationTime = LocalDateTime.now();
        this.isJavascript = isJavascript;
    }

    public NetworkAccess(CoreNode coreNode,
                         Account account,
                         SocialNetwork social,
                         ContentAddressedStorage dhtClient,
                         BatCave batCave,
                         Optional<EncryptedBatCache> batCache,
                         MutablePointers mutable,
                         MutableTree tree,
                         WriteSynchronizer synchronizer,
                         InstanceAdmin instanceAdmin,
                         SpaceUsage spaceUsage,
                         ServerMessager serverMessager,
                         IdentityRouting identityRouting,
                         Hasher hasher,
                         List<String> usernames,
                         boolean isJavascript) {
        this(coreNode, account, social, dhtClient, batCave, batCache, mutable, tree, synchronizer, instanceAdmin, spaceUsage, serverMessager, identityRouting,
                hasher, usernames, new CryptreeCache(), isJavascript);
    }

    public boolean isJavascript() {
    	return isJavascript;
    }

    public NetworkAccess withStorage(Function<ContentAddressedStorage, ContentAddressedStorage> modifiedStorage) {
        return new NetworkAccess(coreNode, account, social, modifiedStorage.apply(dhtClient), batCave, batCache, mutable, tree, synchronizer, instanceAdmin,
                spaceUsage, serverMessager, identityRouting, hasher, usernames, cache, isJavascript);
    }

    public NetworkAccess withMutablePointerOfflineCache(Function<MutablePointers, MutablePointers> modifiedPointers) {
        return new NetworkAccess(coreNode, account, social, dhtClient, batCave, batCache, modifiedPointers.apply(mutable),
                tree, synchronizer, instanceAdmin,
                spaceUsage, serverMessager, identityRouting, hasher, usernames, cache, isJavascript);
    }

    public NetworkAccess withBatOfflineCache(Optional<EncryptedBatCache> batCache) {
        return new NetworkAccess(coreNode, account, social, dhtClient, batCave, batCache, mutable,
                tree, synchronizer, instanceAdmin,
                spaceUsage, serverMessager, identityRouting, hasher, usernames, cache, isJavascript);
    }

    public NetworkAccess withAccountCache(Function<Account, Account> wrapper) {
        return new NetworkAccess(coreNode, wrapper.apply(account), social, dhtClient, batCave, batCache, mutable,
                tree, synchronizer, instanceAdmin,
                spaceUsage, serverMessager, identityRouting, hasher, usernames, cache, isJavascript);
    }

    /** For a session logged in as username@peerid, which goes on calling itself that (remove-pki §12.1). */
    public NetworkAccess withLoginName(LoginName name, PublicKeyHash owner) {
        NamedLogin named = new NamedLogin(name);
        return new NetworkAccess(new NamedLogin.Core(coreNode, named, owner), new NamedLogin.Accounts(account, named), social,
                dhtClient, new NamedLogin.Bats(batCave, named), batCache, mutable, tree, synchronizer, instanceAdmin, spaceUsage,
                new NamedLogin.Messages(serverMessager, named), identityRouting, hasher, usernames, cache, isJavascript);
    }

    public NetworkAccess withSocial(Function<SocialNetwork, SocialNetwork> wrapper) {
        return new NetworkAccess(coreNode, account, wrapper.apply(social), dhtClient, batCave, batCache, mutable, tree, synchronizer,
                instanceAdmin, spaceUsage, serverMessager, identityRouting, hasher, usernames, cache, isJavascript);
    }

    public NetworkAccess withCorenode(CoreNode newCore) {
        return new NetworkAccess(newCore, account, social, dhtClient, batCave, batCache, mutable, tree, synchronizer, instanceAdmin,
                spaceUsage, serverMessager, identityRouting, hasher, usernames, cache, isJavascript);
    }

    public NetworkAccess withoutS3BlockStore() {
        ContentAddressedStorage directDht = dhtClient.directToOrigin();
        WriteSynchronizer synchronizer = new WriteSynchronizer(mutable, directDht, hasher);
        MutableTree tree = new MutableTreeImpl(mutable, directDht, hasher, synchronizer);
        return new NetworkAccess(coreNode, account, social, directDht, batCave, batCache, mutable, tree, synchronizer, instanceAdmin,
                spaceUsage, serverMessager, identityRouting, hasher, usernames, isJavascript);
    }

    public static BufferedNetworkAccess nonCommittingForSignup(Account account,
                                                               ContentAddressedStorage dht,
                                                               MutablePointers mutable,
                                                               BatCave bats,
                                                               Hasher hasher) {
        BufferedStorage blockBuffer = new BufferedStorage(dht, hasher);
        MutablePointers unbufferedMutable = mutable;
        BufferedPointers mutableBuffer = new BufferedPointers(unbufferedMutable, false);
        WriteSynchronizer synchronizer = new WriteSynchronizer(mutableBuffer, blockBuffer, hasher);
        MutableTree tree = new MutableTreeImpl(mutableBuffer, blockBuffer, hasher, synchronizer);

        int bufferSize = 1024 * 1024;
        return new BufferedNetworkAccess(blockBuffer, mutableBuffer, bufferSize, null, account,
                null, unbufferedMutable, bats, Optional.empty(), tree, synchronizer, null,
                null, null, IdentityRouting.DISABLED, hasher, Collections.emptyList(), false);
    }

    @JsMethod
    public CompletableFuture<Optional<String>> otherDomain() {
        return dhtClient.blockStoreProperties()
                .thenApply(props -> props.baseAuthedUrl);
    }

    @JsMethod
    public CompletableFuture<Boolean> isUsernameRegistered(String username) {
        if (usernames.contains(username))
            return CompletableFuture.completedFuture(true);
        return coreNode.getChain(username).thenApply(chain -> chain.size() > 0);
    }

    public NetworkAccess clear() {
        MutablePointers mutable = this.mutable.clearCache();
        dhtClient.clearBlockCache();
        WriteSynchronizer synchronizer = new WriteSynchronizer(mutable, dhtClient, hasher);
        MutableTree mutableTree = new MutableTreeImpl(mutable, dhtClient, hasher, synchronizer);
        return new NetworkAccess(coreNode, account, social, dhtClient, batCave, batCache, mutable, mutableTree, synchronizer, instanceAdmin,
                spaceUsage, serverMessager, identityRouting, hasher, usernames, isJavascript);
    }

    public NetworkAccess withMutablePointerCache(int ttl) {
        CachingPointers mutable = new CachingPointers(this.mutable, ttl);
        WriteSynchronizer synchronizer = new WriteSynchronizer(mutable, dhtClient, hasher);
        MutableTree mutableTree = new MutableTreeImpl(mutable, dhtClient, hasher, synchronizer);
        return new NetworkAccess(coreNode, account, social, dhtClient, batCave, batCache, mutable, mutableTree, synchronizer, instanceAdmin,
                spaceUsage, serverMessager, identityRouting, hasher, usernames, isJavascript);
    }

    public static CoreNode buildProxyingCorenode(HttpPoster poster, Multihash pkiServerNodeId) {
        return new HTTPCoreNode(poster, pkiServerNodeId);
    }

    public static CoreNode buildDirectCorenode(HttpPoster poster) {
        return new HTTPCoreNode(poster);
    }

    public static ContentAddressedStorage buildLocalDht(HttpPoster apiPoster, boolean isPeergosServer, Hasher hasher) {
        return new ContentAddressedStorage.HTTP(apiPoster, isPeergosServer, hasher);
    }

    public static CompletableFuture<ContentAddressedStorage> buildDirectS3Blockstore(ContentAddressedStorage localDht,
                                                                                     CoreNode core,
                                                                                     HttpPoster direct,
                                                                                     boolean isPeergosServer,
                                                                                     Hasher hasher) {
        if (! isPeergosServer)
            return Futures.of(localDht);
        return localDht.blockStoreProperties()
                .exceptionally(t -> BlockStoreProperties.empty())
                .thenCompose(bp -> bp.useDirectBlockStore() ?
                        localDht.ids().thenApply(ids -> new DirectS3BlockStore(bp, direct, localDht, ids, core, hasher)) :
                        Futures.of(bp.chunkReads ? new ChunkReadStorage(localDht) : localDht));
    }

    @JsMethod
    public static CompletableFuture<NetworkAccess> buildJS(boolean isPublic,
                                                           int cacheSizeKiB,
                                                           boolean allowOfflineLogin) {
        JavaScriptPoster relative = new JavaScriptPoster(true, isPublic);
        ScryptJS hasher = new ScryptJS();
        boolean isPeergosServer = true; // we used to support using web ui through an ipfs gateway directly
        ContentAddressedStorage localDht = buildLocalDht(relative, isPeergosServer, hasher);
        OnlineState onlineState = new OnlineState(() -> localDht.id()
                .thenApply(x -> true)
                .exceptionally(t -> false), true);
        return buildViaPeergosInstance(relative, relative, localDht, 7_000, hasher, true, new JSDeviceTokenStore())
                .thenApply(net -> net.withStorage(s ->
                        new UnauthedCachingStorage(s, new JSBlockCache(cacheSizeKiB/1024), hasher))
                        .withMutablePointerOfflineCache(m -> new OfflinePointerCache(m,
                                new JSPointerCache(2000, net.dhtClient),
                                onlineState)))
                .thenApply(net -> ! allowOfflineLogin ?
                        net :
                        net.withBatOfflineCache(Optional.of(new JSBatCache()))
                                .withAccountCache(a -> new OfflineAccountStore(net.account, new JSAccountCache(), onlineState))
                                .withCorenode(new OfflineCorenode(net.coreNode, new JSPkiCache(), onlineState)));
    }

    private static CompletableFuture<Boolean> isPeergosServer(HttpPoster poster) {
        CoreNode direct = buildDirectCorenode(poster);
        CompletableFuture<Boolean> res = new CompletableFuture<>();
        direct.getChain("peergos")
                .thenApply(x -> res.complete(true))
                .exceptionally(t -> res.complete(false));
        return res;
    }

    public static CompletableFuture<NetworkAccess> build(List<String> usernames,
                                                         CoreNode core,
                                                         HttpPoster apiPoster,
                                                         HttpPoster p2pPoster,
                                                         ContentAddressedStorage localDht,
                                                         int mutableCacheTime,
                                                         Hasher hasher,
                                                         boolean isJavascript,
                                                         DeviceTokenStore deviceTokens) {
        return buildDirectS3Blockstore(localDht, core, apiPoster, true, hasher)
                .thenCompose(dht -> build(core, dht, apiPoster, p2pPoster, mutableCacheTime, hasher, usernames, true, isJavascript, deviceTokens));
    }

    public static CompletableFuture<NetworkAccess> buildViaPeergosInstance(HttpPoster apiPoster,
                                                                            HttpPoster p2pPoster,
                                                                            ContentAddressedStorage localDht,
                                                                            int mutableCacheTime,
                                                                            Hasher hasher,
                                                                            boolean isJavascript,
                                                                            DeviceTokenStore deviceTokens) {
        CoreNode direct = buildDirectCorenode(apiPoster);
        return direct.getUsernames("")
                .exceptionally(t -> Collections.emptyList())
                .thenCompose(usernames -> build(usernames, direct, apiPoster, p2pPoster, localDht,
                        mutableCacheTime, hasher, isJavascript, deviceTokens));
    }

    public static CompletableFuture<NetworkAccess> buildViaGateway(HttpPoster apiPoster,
                                                                   HttpPoster p2pPoster,
                                                                   Multihash pkiServerNodeId,
                                                                   int mutableCacheTime,
                                                                   Hasher hasher,
                                                                   boolean isJavascript,
                                                                   DeviceTokenStore deviceTokens) {
        // We are not on a Peergos server, hopefully an IPFS gateway
        ContentAddressedStorage localIpfs = buildLocalDht(apiPoster, false, hasher);
        CoreNode core = buildProxyingCorenode(p2pPoster, pkiServerNodeId);
        return core.getUsernames("").thenCompose(usernames ->
                        build(core, localIpfs, apiPoster, p2pPoster, mutableCacheTime, hasher,
                                usernames, false, isJavascript, deviceTokens));
    }

    private static CompletableFuture<NetworkAccess> build(CoreNode core,
                                                          ContentAddressedStorage localDht,
                                                          HttpPoster apiPoster,
                                                          HttpPoster p2pPoster,
                                                          int mutableCacheTime,
                                                          Hasher hasher,
                                                          List<String> usernames,
                                                          boolean isPeergosServer,
                                                          boolean isJavascript,
                                                          DeviceTokenStore deviceTokens) {
        return (isPeergosServer ? localDht.ids() : Futures.of(Collections.singletonList(Proxy.ZERO)))
                .thenApply(nodeIds -> {
                    if (isPeergosServer)
                        return buildToPeergosServer(nodeIds, core, localDht, apiPoster, p2pPoster, mutableCacheTime, hasher, usernames, isJavascript, deviceTokens);
                    ContentAddressedStorageProxy proxingDht = new ContentAddressedStorageProxy.HTTP(p2pPoster);
                    ContentAddressedStorage storage = new ContentAddressedStorage.Proxying(withIdentityKeys(localDht, apiPoster, hasher),
                            proxingDht, nodeIds, core, true, true, n -> true);
                    ContentAddressedStorage p2pDht = new CachingVerifyingStorage(new RetryStorage(storage, 7),
                            100 * 1024, 1_000, nodeIds, hasher);
                    MutablePointersProxy httpMutable = new HttpMutablePointers(apiPoster, p2pPoster);
                    Account account = new HttpAccount(apiPoster, p2pPoster, Optional.of(deviceTokens));
                    MutablePointers p2pMutable = new ProxyingMutablePointers(nodeIds, core, httpMutable, httpMutable, owner -> false);

                    SocialNetworkProxy httpSocial = new HttpSocialNetwork(apiPoster, p2pPoster);
                    SocialNetwork p2pSocial = new ProxyingSocialNetwork(nodeIds, core, httpSocial, httpSocial);
                    SpaceUsageProxy httpUsage = new HttpSpaceUsage(apiPoster, p2pPoster);
                    SpaceUsage p2pUsage = new ProxyingSpaceUsage(nodeIds, core, httpUsage, httpUsage);
                    ServerMessager serverMessager = new ServerMessager.HTTP(apiPoster);
                    BatCave batCave = new HttpBatCave(apiPoster, p2pPoster);
                    RetryMutablePointers retryMutable = new RetryMutablePointers(p2pMutable);
                    return buildBuffered(p2pDht, batCave, core, account, retryMutable, mutableCacheTime, p2pSocial,
                            new HttpInstanceAdmin(apiPoster), p2pUsage, serverMessager, IdentityRouting.ifRunning(new IdentityRouting.HTTP(apiPoster)), hasher, usernames, isJavascript, false);
                });
    }

    /** Identities' current keys come from the records the home server holds, checked here. */
    private static ContentAddressedStorage withIdentityKeys(ContentAddressedStorage base, HttpPoster apiPoster, Hasher hasher) {
        return new IdentityKeyedStorage(base, new IdentityKeys.Verifying(IdentityRouting.ifRunning(new IdentityRouting.HTTP(apiPoster)), hasher));
    }

    public static NetworkAccess buildToPeergosServer(List<Cid> nodeIds,
                                                     CoreNode core,
                                                     ContentAddressedStorage localDht,
                                                     HttpPoster apiPoster,
                                                     HttpPoster p2pPoster,
                                                     int mutableCacheTime,
                                                     Hasher hasher,
                                                     List<String> usernames,
                                                     boolean isJavascript,
                                                     DeviceTokenStore deviceTokens) {
        ContentAddressedStorage p2pDht = new CachingVerifyingStorage(new RetryStorage(withIdentityKeys(localDht, apiPoster, hasher), 7),
                100 * 1024, 1_000, nodeIds, hasher);
        MutablePointersProxy httpMutable = new HttpMutablePointers(apiPoster, p2pPoster);
        Account account = new HttpAccount(apiPoster, p2pPoster, Optional.of(deviceTokens));

        SocialNetworkProxy httpSocial = new HttpSocialNetwork(apiPoster, p2pPoster);
        SpaceUsageProxy httpUsage = new HttpSpaceUsage(apiPoster, p2pPoster);
        ServerMessager serverMessager = new ServerMessager.HTTP(apiPoster);
        BatCave batCave = new HttpBatCave(apiPoster, p2pPoster);
        RetryMutablePointers retryMutable = new RetryMutablePointers(httpMutable);
        return buildBuffered(p2pDht, batCave, core, account, retryMutable, mutableCacheTime, httpSocial,
                new HttpInstanceAdmin(apiPoster), httpUsage, serverMessager, IdentityRouting.ifRunning(new IdentityRouting.HTTP(apiPoster)), hasher, usernames, isJavascript,
                localDht instanceof ChunkReadStorage);
    }

    public static NetworkAccess buildBuffered(ContentAddressedStorage dht,
                                               BatCave batCave,
                                               CoreNode coreNode,
                                               Account account,
                                               MutablePointers mutable,
                                               int mutableCacheTime,
                                               SocialNetwork social,
                                               InstanceAdmin instanceAdmin,
                                               SpaceUsage usage,
                                               ServerMessager serverMessager,
                                               Hasher hasher,
                                               List<String> usernames,
                                               boolean isJavascript) {
        return buildBuffered(dht, batCave, coreNode, account, mutable, mutableCacheTime, social, instanceAdmin, usage,
                serverMessager, IdentityRouting.DISABLED, hasher, usernames, isJavascript, false);
    }

    public static NetworkAccess buildBuffered(ContentAddressedStorage dht,
                                              BatCave batCave,
                                              CoreNode coreNode,
                                              Account account,
                                              MutablePointers mutable,
                                              int mutableCacheTime,
                                              SocialNetwork social,
                                              InstanceAdmin instanceAdmin,
                                              SpaceUsage usage,
                                              ServerMessager serverMessager,
                                              IdentityRouting identityRouting,
                                              Hasher hasher,
                                              List<String> usernames,
                                              boolean isJavascript,
                                              boolean toLocalApp) {
        BufferedStorage blockBuffer = new BufferedStorage(dht, hasher);
        MutablePointers unbufferedMutable = mutableCacheTime > 0 ? new CachingPointers(mutable, mutableCacheTime) : mutable;
        BufferedPointers mutableBuffer = new BufferedPointers(unbufferedMutable);
        WriteSynchronizer synchronizer = new WriteSynchronizer(mutableBuffer, blockBuffer, hasher);
        MutableTree tree = new MutableTreeImpl(mutableBuffer, blockBuffer, hasher, synchronizer);

        int bufferSize = 20 * 1024 * 1024;
        return new BufferedNetworkAccess(blockBuffer, mutableBuffer, bufferSize, toLocalApp, coreNode, account,
                social, unbufferedMutable, batCave, Optional.empty(), tree, synchronizer, instanceAdmin, usage, serverMessager, identityRouting, hasher, usernames, isJavascript);
    }

    public static CompletableFuture<NetworkAccess> buildPublicNetworkAccess(Hasher hasher,
                                                                            CoreNode core,
                                                                            MutablePointers mutable,
                                                                            ContentAddressedStorage storage) {
        WriteSynchronizer synchronizer = new WriteSynchronizer(mutable, storage, hasher);
        MutableTree mutableTree = new MutableTreeImpl(mutable, storage, null, synchronizer);
        return CompletableFuture.completedFuture(new NetworkAccess(core, null, null, storage, null, Optional.empty(), mutable, mutableTree,
                synchronizer, null, null, null, IdentityRouting.DISABLED, hasher, Collections.emptyList(), false));
    }

    public boolean isFull() {
        return false;
    }

    public NetworkAccess disableCommits() {
        return this;
    }

    public NetworkAccess enableCommits() {
        return this;
    }

    public Committer buildCommitter(Committer com, PublicKeyHash owner, Supplier<Set<PublicKeyHash>> updateWriters, Supplier<Boolean> commitWatcher) {
        return (o, w, updated, e, tid) -> Futures.asyncExceptionally(() -> com.commit(o, w, updated, e, tid),
                t -> {
                    Throwable cause = Exceptions.getRootCause(t);
                    if (cause instanceof PointerCasException) {
                        PointerCasException cas = (PointerCasException) cause;
                        MaybeMultihash actualExisting = cas.existing;
                        if (! actualExisting.isPresent()) // the writer has been removed, which leaves nothing to merge with
                            return Futures.errored(t);
                        return WriterData.getWriterData(owner, (Cid) e.hash.get(), Optional.empty(), dhtClient)
                                .thenCompose(original -> WriterData.getWriterData(owner, (Cid) actualExisting.get(), Optional.empty(), dhtClient)
                                                .thenCompose(remote -> mergeWriterData(owner, w, original,
                                                        new CommittedWriterData(MaybeMultihash.empty(), updated.get(), e.sequence),
                                                        remote, tid, dhtClient)))
                                .thenCompose(newWD -> {
                                    // 1. write the new writer data for the merged champs
                                    // 2. commit the new pointer
                                    Optional<Long> seq = cas.sequence;
                                    return dhtClient.put(owner, w, newWD.serialize(), hasher, tid)
                                            .thenCompose(mergedRoot -> mutable.setPointer(owner, w,
                                                            new PointerUpdate(actualExisting, MaybeMultihash.of(mergedRoot), seq.map(s -> s + 1)))
                                                    .thenApply(x -> new Snapshot(w.publicKeyHash, new CommittedWriterData(MaybeMultihash.of(mergedRoot), newWD, seq.map(s -> s + 1)))));
                                });
                    }
                    return Futures.errored(t);
                });
    }

    /** Our changes since original, made on remote. If both changed the same chunks, they must all be directory tree
     *  nodes, and no child name changed on both sides. */
    protected CompletableFuture<WriterData> mergeWriterData(PublicKeyHash owner,
                                                            SigningPrivateKeyAndPublicHash w,
                                                            CommittedWriterData original,
                                                            CommittedWriterData updated,
                                                            CommittedWriterData remote,
                                                            TransactionId tid,
                                                            ContentAddressedStorage storage) {
        return Futures.asyncExceptionally(() -> ChampUtil.merge(owner, w,
                                MaybeMultihash.of(original.props.get().tree.get()),
                                MaybeMultihash.of(updated.props.get().tree.get()),
                                MaybeMultihash.of(remote.props.get().tree.get()),
                                Optional.empty(), tid, ChampWrapper.BIT_WIDTH,
                                ChampWrapper.MAX_HASH_COLLISIONS_PER_LEVEL, x -> Futures.of(x.data),
                                c -> (CborObject.CborMerkleLink) c, storage, hasher)
                        .thenApply(p -> remote.props.get().withChamp(p.right)),
                t -> Exceptions.getRootCause(t) instanceof ChampUtil.ConcurrentModification ?
                        DirTreeMerge.merge(owner, w, original, updated, remote, tid, this) :
                        Futures.errored(t));
    }

    public CompletableFuture<Boolean> commit(PublicKeyHash owner) {
        return commit(owner, () -> true);
    }

    public CompletableFuture<Boolean> commit(PublicKeyHash owner, Supplier<Boolean> commitWatcher) {
        return Futures.of(true);
    }

    public CompletableFuture<Boolean> commit(PublicKeyHash owner, Supplier<Boolean> commitWatcher, Set<PublicKeyHash> writers) {
        return Futures.of(true);
    }

    public CompletableFuture<Optional<RetrievedCapability>> retrieveMetadata(AbsoluteCapability cap, Snapshot version) {
        return retrieveAllMetadata(Collections.singletonList(cap), version)
                .thenApply(p -> p.left.isEmpty() ? Optional.empty() : Optional.of(p.left.get(0)));
    }

    public CompletableFuture<Optional<Cid>> getLastCommittedRoot(PublicKeyHash writer, CommittedWriterData base) {
        return Futures.of(Optional.empty());
    }

    /**
     *
     * @param links
     * @param current
     * @return The retrieved capabilities and the list of absent ones
     */
    public CompletableFuture<Pair<List<RetrievedCapability>, List<AbsoluteCapability>>> retrieveAllMetadata(
            List<AbsoluteCapability> links,
            Snapshot current) {
        Map<PublicKeyHash, List<AbsoluteCapability>> grouped = links.stream().collect(Collectors.groupingBy(link -> link.writer));
        return Futures.combineAllInOrder(grouped.values().stream()
                        .map(byWriter -> retrieveAllMetadataSingleWriter(byWriter, current))
                        .collect(Collectors.toList()))
                .thenApply(res -> new Pair<>(
                        res.stream().flatMap(p -> p.left.stream()).collect(Collectors.toList()),
                        res.stream().flatMap(p -> p.right.stream()).collect(Collectors.toList())));
    }

    /** Those of these chunks, which weren't found, that are stored after all. A chunk also isn't found when the server
     *  doesn't have its block. This fails then, for a caller that would drop what the chunk holds if it were gone. A
     *  malformed one is left out. */
    public CompletableFuture<List<RetrievedCapability>> readAgain(List<AbsoluteCapability> notFound, Snapshot version) {
        return Futures.combineAllInOrder(notFound.stream()
                .map(cap -> version.withWriter(cap.owner, cap.writer, this).thenCompose(v -> ! hasTree(v, cap.writer) ?
                        Futures.of(Optional.<RetrievedCapability>empty()) :
                        tree.get(v.get(cap.writer).props.get(), cap.owner, cap.writer, cap.getMapKey())
                                .thenCompose(hash -> ! hash.isPresent() ?
                                        Futures.of(Optional.<RetrievedCapability>empty()) :
                                        calculateBat(cap, hasher)
                                                .thenCompose(bat -> dhtClient.get(cap.owner, (Cid) hash.get(), bat))
                                                .thenApply(block -> {
                                                    if (block.isEmpty())
                                                        throw new IllegalStateException("Couldn't read a file or folder, as the server doesn't have block " + hash);
                                                    return parseNode(block.get(), cap, hash.get())
                                                            .map(node -> new RetrievedCapability(cap, node));
                                                }))))
                .collect(Collectors.toList()))
                .thenApply(found -> found.stream().flatMap(Optional::stream).collect(Collectors.toList()));
    }

    /** Those of the given caps, which have the same writer, that are in its tree, without following it to a successor */
    public CompletableFuture<List<RetrievedCapability>> retrieveMetadataInWriter(List<AbsoluteCapability> links, Snapshot current) {
        if (links.isEmpty() || ! hasTree(current, links.get(0).writer))
            return Futures.of(Collections.emptyList());
        return retrieveAllMetadataSingleWriter(links, current, 0).thenApply(p -> p.left);
    }

    public CompletableFuture<Pair<List<RetrievedCapability>, List<AbsoluteCapability>>> retrieveAllMetadataSingleWriter(
            List<AbsoluteCapability> links,
            Snapshot current) {
        return retrieveAllMetadataSingleWriter(links, current, MAX_SUCCESSORS);
    }

    private CompletableFuture<Pair<List<RetrievedCapability>, List<AbsoluteCapability>>> retrieveAllMetadataSingleWriter(
            List<AbsoluteCapability> links,
            Snapshot current,
            int successors) {
        if (links.isEmpty())
            return Futures.of(new Pair<>(Collections.emptyList(), Collections.emptyList()));
        PublicKeyHash owner = links.get(0).owner;
        // All links should have same owner and writer
        PublicKeyHash writer = links.get(0).writer;
        return current.withWriter(owner, writer, this)
                .thenCompose(v -> {
                    List<RetrievedCapability> fromCache = new ArrayList<>();
                    List<AbsoluteCapability> remaining = new ArrayList<>();
                    for (AbsoluteCapability link : links) {
                        Pair<Multihash, ByteArrayWrapper> cacheKey = new Pair<>(v.get(writer).props.get().tree.get(), new ByteArrayWrapper(link.getMapKey()));
                        Optional<CryptreeNode> cached = cache.get(cacheKey, link.rBaseKey);
                        if (cached != null && cached.isPresent())
                            fromCache.add(new RetrievedCapability(link, cached.get()));
                        else
                            remaining.add(link);
                    }

                    if (remaining.isEmpty())
                        return Futures.of(new Pair<>(fromCache, Collections.emptyList()));

                    return Futures.combineAllInOrder(remaining.stream()
                                    .filter(link -> link.writer.equals(writer))
                                    .map(link -> link.bat.map(b -> b.calculateId(hasher)
                                                    .thenApply(id -> Optional.of(new BatWithId(b, id.id))))
                                            .orElse(Futures.of(Optional.empty()))
                                            .thenApply(bid -> new ChunkMirrorCap(link.getMapKey(), bid))).collect(Collectors.toList()))
                            .thenCompose(caps -> {
                                if (caps.size() != remaining.size())
                                    throw new IllegalStateException("All caps must have same writer in bulk champ get!");
                                OfflineCaps.record(owner, writer, caps);

                                List<List<ChunkMirrorCap>> grouped = new ArrayList<>();
                                int groupSize = ContentAddressedStorage.MAX_CHAMP_GETS;
                                for (int i = 0; i < caps.size(); i += groupSize)
                                    grouped.add(caps.subList(i, Math.min(i + groupSize, caps.size())));
                                return getLastCommittedRoot(writer, v.get(writer))
                                        .thenCompose(committedRoot -> Futures.combineAllInOrder(grouped.stream().map(group ->
                                                Futures.asyncExceptionally(
                                                        () -> dhtClient.getChampLookup(owner, (Cid) v.get(writer).props.get().tree.get(), group, committedRoot),
                                                        t -> dhtClient.getChampLookup(owner, (Cid) v.get(writer).props.get().tree.get(), group, committedRoot, hasher)
                                                )).collect(Collectors.toList()))
                                                .thenApply(all -> all.stream().flatMap(List::stream).collect(Collectors.toList()))
                                                .thenCompose(blocks -> LocalRamStorage.build(hasher, blocks))
                                                .thenCompose(fromBlocks -> {
                                                    // The bulk lookup already fetched every CHAMP path and value
                                                    // block, so resolve against those rather than looking each
                                                    // cap up again. dhtClient (BufferedStorage) covers any
                                                    // buffered nodes it couldn't return.
                                                    ContentAddressedStorage combined = preferring(fromBlocks, dhtClient);
                                                    List<CompletableFuture<Either<RetrievedCapability, AbsoluteCapability>>> all = IntStream.range(0, remaining.size())
                                                            .mapToObj(i -> current.withWriter(remaining.get(i).owner, remaining.get(i).writer, this)
                                                                    .thenCompose(version -> resolveMetadata(version.get(remaining.get(i).writer), remaining.get(i),
                                                                            caps.get(i).bat, committedRoot, combined, dhtClient, hasher, cache)
                                                                            .thenApply(copt -> copt.isPresent() ?
                                                                                    Either.<RetrievedCapability, AbsoluteCapability>a(new RetrievedCapability(remaining.get(i), copt.get())) :
                                                                                    Either.<RetrievedCapability, AbsoluteCapability>b(remaining.get(i)))))
                                                            .collect(Collectors.toList());

                                                    return Futures.combineAll(all)
                                                            .thenApply(res -> new Pair<>(
                                                                    Stream.concat(res.stream()
                                                                                            .filter(Either::isA)
                                                                                            .map(e -> e.a()),
                                                                                    fromCache.stream())
                                                                            .collect(Collectors.toList()),
                                                                    res.stream()
                                                                            .filter(Either::isB)
                                                                            .map(e -> e.b())
                                                                            .collect(Collectors.toList())));
                                                }));
                            }).thenCompose(res -> {
                                Optional<PublicKeyHash> next = successor(v.get(writer), successors);
                                if (res.right.isEmpty() || next.isEmpty())
                                    return Futures.of(res);
                                return current.withWriter(owner, next.get(), this).thenCompose(withNext -> ! hasTree(withNext, next.get()) ?
                                        Futures.of(res) :
                                        retrieveAllMetadataSingleWriter(res.right.stream()
                                                .map(c -> c.withWriter(next.get()))
                                                .collect(Collectors.toList()), withNext, successors - 1)
                                                .thenApply(moved -> new Pair<>(
                                                        Stream.concat(res.left.stream(), moved.left.stream()).collect(Collectors.toList()),
                                                        // as they were asked for
                                                        moved.right.stream().map(c -> c.withWriter(writer)).collect(Collectors.toList()))));
                            });
                });
    }

    /** How many moves of a writing space a cap is followed through. A limit, as a writer's key holder could name any
     *  writer its successor, including one that leads back to it
     */
    private static final int MAX_SUCCESSORS = 3;

    /** Where a writer's writing space has moved to, if it has. A move keeps each node's map key, BAT and keys, so a cap
     *  that misses under the old writer is good under the new one. Only the old writer's key can sign this, which
     *  could as well put anything in the old writer's own tree.
     */
    private static Optional<PublicKeyHash> successor(CommittedWriterData writer, int remaining) {
        return remaining <= 0 ? Optional.empty() : writer.props.flatMap(wd -> wd.successor);
    }

    /** Whether there is anything to look in under a writer: a successor that was never written to, or is gone, isn't
     *  followed, and what was looked for stays missing rather than the lookup failing
     */
    private static boolean hasTree(Snapshot version, PublicKeyHash writer) {
        return version.contains(writer) && version.get(writer).props.flatMap(wd -> wd.tree).isPresent();
    }

    public CompletableFuture<Set<FileWrapper>> retrieveAll(List<EntryPoint> entries) {
        return Futures.reduceAll(entries, Collections.emptySet(),
                (set, entry) -> retrieveEntryPoint(entry)
                        .thenApply(opt ->
                                opt.map(f -> Stream.concat(set.stream(), Stream.of(f)).collect(Collectors.toSet()))
                                        .orElse(set)),
                (a, b) -> Stream.concat(a.stream(), b.stream()).collect(Collectors.toSet()));
    }

    public CompletableFuture<Optional<FileWrapper>> retrieveEntryPoint(EntryPoint e) {
        return synchronizer.readOnlyValue(e.pointer.owner, e.pointer.writer)
                .thenCompose(version -> getFile(version, e.pointer, Optional.empty(), e.ownerName))
                .exceptionally(t -> {
                    LOG.log(Level.SEVERE, t.getMessage(), t);
                    return Optional.empty();
                });
    }

    public static CompletableFuture<RetrievedEntryPoint> retrieveEntryPoint(EntryPoint e, NetworkAccess network) {
        return network.retrieveEntryPoint(e)
                .thenCompose(fileOpt -> {
                    if (! fileOpt.isPresent())
                        throw new IllegalStateException("Couldn't retrieve entry point");
                    return fileOpt.get().getPath(network)
                            .thenApply(path -> new RetrievedEntryPoint(e, path, fileOpt.get()));
                });
    }

    public static CompletableFuture<RetrievedEntryPoint> getLatestEntryPoint(EntryPoint e, NetworkAccess network) {
        return Futures.asyncExceptionally(() -> retrieveEntryPoint(e, network),
                ex -> getUptodateEntryPoint(e, network)
                        .thenCompose(updated -> retrieveEntryPoint(updated, network)));
    }

    private static CompletableFuture<EntryPoint> getUptodateEntryPoint(EntryPoint e, NetworkAccess network) {
        // User might have changed their identity key, check for an update
        return network.coreNode.updateUser(e.ownerName)
                .thenCompose(x -> network.coreNode.getPublicKeyHash(e.ownerName))
                .thenApply(currentIdOpt -> {
                    if (!currentIdOpt.isPresent() || currentIdOpt.get().equals(e.pointer.owner))
                        throw new IllegalStateException("Couldn't retrieve entry point for user " + e.ownerName);
                    return new EntryPoint(e.pointer.withOwner(currentIdOpt.get()), e.ownerName);
                });
    }

    public CompletableFuture<EncryptedCapability> getSecretLink(SecretLink link) {
        return dhtClient.getSecretLink(link);
    }

    @JsMethod
    public CompletableFuture<Optional<FileWrapper>> getFile(AbsoluteCapability cap, String owner) {
        return synchronizer.readOnlyValue(cap.owner, cap.writer)
                .thenCompose(version -> getFile(version, cap, Optional.empty(), owner))
                .exceptionally(t -> {
                    LOG.log(Level.SEVERE, t.getMessage(), t);
                    return Optional.empty();
                });
    }

    public CompletableFuture<Optional<FileWrapper>> getFile(EntryPoint e, Snapshot version) {
        if (version.contains(e.pointer.writer))
            return getFile(version, e.pointer, Optional.empty(), e.ownerName);
        return retrieveEntryPoint(e);
    }

    public CompletableFuture<Optional<FileWrapper>> getFile(Snapshot version,
                                                            AbsoluteCapability cap,
                                                            Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                            String ownerName) {
        return getFile(version, cap, entryWriter, ownerName, MAX_SUCCESSORS);
    }

    private CompletableFuture<Optional<FileWrapper>> getFile(Snapshot version,
                                                             AbsoluteCapability cap,
                                                             Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                             String ownerName,
                                                             int successors) {
        return version.withWriter(cap.owner, cap.writer, this)
                .thenCompose(v -> getMetadata(v.get(cap.writer), cap)
                .thenCompose(faOpt -> {
                    if (! faOpt.isPresent()) {
                        Optional<PublicKeyHash> next = successor(v.get(cap.writer), successors);
                        // a signer the caller brought is the old writer's, which can't write where the space now is
                        if (next.isEmpty() || entryWriter.isPresent())
                            return Futures.of(Optional.empty());
                        return v.withWriter(cap.owner, next.get(), this).thenCompose(withNext -> ! hasTree(withNext, next.get()) ?
                                Futures.of(Optional.empty()) :
                                getFile(withNext, cap.withWriter(next.get()), entryWriter, ownerName, successors - 1));
                    }
                    CryptreeNode fa = faOpt.get();
                    RetrievedCapability rc = new RetrievedCapability(cap, fa);
                    try {
                        FileProperties props = rc.getProperties();
                        if (!props.isLink)
                            return Futures.of(Optional.of(new FileWrapper(Optional.empty(),
                                    rc,
                                    Optional.empty(),
                                    cap.wBaseKey.map(wBase -> fa.getSigner(cap.rBaseKey, wBase, entryWriter)), ownerName, v)));
                        return getFileFromLink(cap.owner, rc, entryWriter, ownerName, this, v)
                                .thenApply(f -> Optional.of(f));
                    } catch (InvalidCipherTextException e) {
                        LOG.info("Couldn't decrypt file from friend: " + ownerName);
                        return Futures.of(Optional.empty());
                    }
                }));
    }

    public static CompletableFuture<FileWrapper> getFileFromLink(PublicKeyHash owner,
                                                                 RetrievedCapability link,
                                                                 Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                                 String ownername,
                                                                 NetworkAccess network,
                                                                 Snapshot version) {
        return getFileFromLink(owner, link, entryWriter, ownername, network, version, CryptreeNode.startWalk(link.capability));
    }

    private static CompletableFuture<FileWrapper> getFileFromLink(PublicKeyHash owner,
                                                                  RetrievedCapability link,
                                                                  Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                                  String ownername,
                                                                  NetworkAccess network,
                                                                  Snapshot version,
                                                                  Set<Location> followed) {
        // the link is formatted as a directory cryptree node and the target is the solitary child
        return link.fileAccess.getDirectChildrenCapabilities(link.capability, version, network)
                .thenCompose(children -> {
                    if (children.size() != 1)
                        throw new IllegalStateException("Link cryptree nodes must have exactly one child link!");
                    AbsoluteCapability cap = children.stream().findFirst().get().cap;
                    if (! CryptreeNode.firstVisit(followed, cap))
                        throw new IllegalStateException("A link that leads back to itself");
                    Set<PublicKeyHash> childWriters = Collections.singleton(cap.writer);
                    return version.withWriters(owner, childWriters, network)
                            .thenCompose(fullVersion -> network.ensureHasPointer(cap, fullVersion))
                            .thenCompose(fullVersion -> network.retrieveAllMetadata(Collections.singletonList(cap), fullVersion)
                                    .thenCompose(p -> p.left.isEmpty() ? // try again once
                                            network.retrieveAllMetadata(Collections.singletonList(cap), fullVersion) :
                                            Futures.of(p))
                                    .thenApply(p -> p.left)
                                    .thenCompose(rcs -> {
                                        if (rcs.isEmpty())
                                            throw new IllegalStateException("Unable to retrieve " + link.getProperties().name + " (dangling reference)");
                                        RetrievedCapability rc = rcs.get(0);
                                        FileProperties props = rc.getProperties();
                                        if (!props.isLink)
                                            return Futures.of(new FileWrapper(rc, Optional.of(link), entryWriter, ownername, fullVersion));
                                        // We have a link chain! Be sure to use the name from the first link,
                                        // and remaining properties from the final target, whose writer only the
                                        // inner version holds
                                        return getFileFromLink(owner, rc, entryWriter, ownername, network, fullVersion, followed)
                                                .thenApply(f -> new FileWrapper(f.getPointer(), Optional.of(link), entryWriter, ownername, f.version));
                                    }));
                });
    }


    public CompletableFuture<Optional<CryptreeNode>> getMetadata(CommittedWriterData base, AbsoluteCapability cap) {
        return getMetadata(base, cap, Optional.empty());
    }

    public CompletableFuture<Optional<CryptreeNode>> getMetadata(CommittedWriterData base, AbsoluteCapability cap, Optional<Cid> committedRoot) {
        return getMetadata(base, cap, committedRoot, dhtClient, hasher, cache);
    }

    public static CompletableFuture<Optional<CryptreeNode>> getMetadata(CommittedWriterData base,
                                                                        AbsoluteCapability cap,
                                                                        Optional<Cid> committedRoot,
                                                                        ContentAddressedStorage dhtClient,
                                                                        Hasher hasher,
                                                                        CryptreeCache cache) {
        if (base.props.isEmpty() || base.props.get().tree.isEmpty())
            return Futures.of(Optional.empty());
        Multihash root = base.props.get().tree.get();
        Pair<Multihash, ByteArrayWrapper> cacheKey = new Pair<>(root, new ByteArrayWrapper(cap.getMapKey()));
        Optional<CryptreeNode> cached = cache.get(cacheKey, cap.rBaseKey);
        if (cached != null)
            return Futures.of(cached);
        return calculateBat(cap, hasher)
                .thenCompose(bat -> {
                    List<ChunkMirrorCap> lookup = Arrays.asList(new ChunkMirrorCap(cap.getMapKey(), bat));
                    OfflineCaps.record(cap.owner, cap.writer, lookup);
                    return Futures.asyncExceptionally(
                            () -> dhtClient.getChampLookup(cap.owner, (Cid) root, lookup, committedRoot),
                            t -> dhtClient.getChampLookup(cap.owner, (Cid) root, lookup, committedRoot, hasher)
                    ).thenCompose(blocks -> LocalRamStorage.build(hasher, blocks))
                        .thenCompose(bstore -> resolveMetadata(base, cap, bat, committedRoot,
                                preferring(bstore, dhtClient), dhtClient, hasher, cache));
                });
    }

    /** The pointer of a broken writing space can be empty, but having none is also what a cache answers that can't reach
     *  the server */
    private CompletableFuture<Snapshot> ensureHasPointer(AbsoluteCapability cap, Snapshot version) {
        if (version.contains(cap.writer))
            return Futures.of(version);
        return mutable.getPointer(cap.owner, cap.writer).thenApply(pointer -> {
            if (pointer.isEmpty())
                throw new RuntimeException("Couldn't find the pointer of writer " + cap.writer);
            return version;
        });
    }

    /** Whether a writing space names a node for this, which may be malformed or not be there just now */
    public CompletableFuture<Boolean> namesNode(Snapshot version, AbsoluteCapability cap) {
        return version.withWriter(cap.owner, cap.writer, this).thenCompose(v -> {
            Optional<WriterData> space = v.get(cap.writer).props;
            if (space.isEmpty() || space.get().tree.isEmpty())
                return Futures.of(false);
            return tree.get(space.get(), cap.owner, cap.writer, cap.getMapKey()).thenApply(MaybeMultihash::isPresent);
        });
    }

    public static CompletableFuture<Optional<BatWithId>> calculateBat(AbsoluteCapability cap, Hasher hasher) {
        return cap.bat.map(b -> b.calculateId(hasher).thenApply(id -> Optional.of(new BatWithId(b, id.id))))
                .orElse(Futures.of(Optional.empty()));
    }

    /** Prefer blocks already fetched, falling back for any buffered intermediate CHAMP nodes
     *  that a getChampLookup didn't return.
     */
    private static ContentAddressedStorage preferring(ContentAddressedStorage prefetched,
                                                      ContentAddressedStorage fallback) {
        return new DelegatingStorage(fallback) {
            @Override
            public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash o, Cid hash, Optional<BatWithId> b) {
                return prefetched.getRaw(o, hash, b)
                        .thenCompose(opt -> opt.isPresent() ? Futures.of(opt) : fallback.getRaw(o, hash, b));
            }
            @Override
            public ContentAddressedStorage directToOrigin() { return fallback.directToOrigin(); }
            @Override
            public CompletableFuture<Optional<CborObject>> get(PublicKeyHash o, Cid hash, Optional<BatWithId> b) {
                return getRaw(o, hash, b).thenApply(opt -> opt.map(CborObject::fromByteArray));
            }
        };
    }

    /** Resolve a capability against a storage that already holds the CHAMP path and value blocks,
     *  without looking them up again.
     */
    public static CompletableFuture<Optional<CryptreeNode>> resolveMetadata(CommittedWriterData base,
                                                                            AbsoluteCapability cap,
                                                                            Optional<BatWithId> bat,
                                                                            Optional<Cid> committedRoot,
                                                                            ContentAddressedStorage champStorage,
                                                                            ContentAddressedStorage fallback,
                                                                            Hasher hasher,
                                                                            CryptreeCache cache) {
        if (base.props.isEmpty() || base.props.get().tree.isEmpty())
            return Futures.of(Optional.empty());
        Multihash root = base.props.get().tree.get();
        Pair<Multihash, ByteArrayWrapper> cacheKey = new Pair<>(root, new ByteArrayWrapper(cap.getMapKey()));
        Optional<CryptreeNode> cached = cache.get(cacheKey, cap.rBaseKey);
        if (cached != null)
            return Futures.of(cached);
        return Futures.asyncExceptionally(
                        () -> ChampWrapper.create(cap.owner, (Cid) root, Optional.empty(), x -> Futures.of(x.data), champStorage, hasher, c -> (CborObject.CborMerkleLink) c),
                        t -> fallback.getChampRoot(committedRoot, (Cid) root, cap.owner, fallback)
                                .thenCompose(champRoot -> ChampWrapper.create(cap.owner, champRoot, Optional.empty(), x -> Futures.of(x.data), champStorage, hasher, c -> (CborObject.CborMerkleLink) c))
                )
                .thenCompose(tree -> tree.get(cap.getMapKey()))
                .thenApply(c -> c.map(x -> x.target))
                .thenCompose(btreeValue -> {
                    if (btreeValue.isPresent()) {
                        return champStorage.get(cap.owner, (Cid) btreeValue.get(), bat)
                                .thenApply(value -> value.flatMap(cbor -> parseNode(cbor, cap, btreeValue.get())))
                                .thenApply(res -> {
                                    if (res.isPresent())
                                        cache.putParsed(cacheKey, cap.rBaseKey, res.get());
                                    return res;
                                });
                    }
                    cache.putAbsent(cacheKey);
                    return CompletableFuture.completedFuture(Optional.empty());
                });
    }

    /** A node its writer wrote malformed is treated as absent, as one that is missing is. One of a version we don't
     *  know isn't, as a newer client may have written it. */
    private static Optional<CryptreeNode> parseNode(CborObject cbor, AbsoluteCapability cap, Multihash hash) {
        try {
            return Optional.of(CryptreeNode.fromCbor(cbor, cap.rBaseKey, hash));
        } catch (CryptreeNode.UnknownVersionException e) {
            throw e;
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Ignoring a malformed node", e);
            return Optional.empty();
        }
    }

    private CompletableFuture<List<Cid>> bulkUploadFragments(List<Fragment> fragments,
                                                             PublicKeyHash owner,
                                                             PublicKeyHash writer,
                                                             List<byte[]> signatures,
                                                             TransactionId tid,
                                                             ProgressConsumer<Long> progressCounter) {
        return dhtClient.putRaw(owner, writer, signatures, fragments
                .stream()
                .map(f -> f.data)
                .collect(Collectors.toList()), tid, progressCounter);
    }

    public CompletableFuture<List<Cid>> uploadFragments(List<Fragment> fragments,
                                                        PublicKeyHash owner,
                                                        SigningPrivateKeyAndPublicHash writer,
                                                        ProgressConsumer<Long> progressCounter,
                                                        TransactionId tid) {
        if (fragments.isEmpty())
            return CompletableFuture.completedFuture(Collections.emptyList());

        return Futures.combineAllInOrder(fragments.stream()
                .map(f -> hasher.sha256(f.data))
                .collect(Collectors.toList()))
                .thenCompose(hashes -> Futures.combineAllInOrder(hashes.stream()
                        .map(h -> writer.secret.signMessage(h, SigningDomain.BLOCK))
                        .collect(Collectors.toList()))
                        .thenCompose(signedHashes -> bulkUploadFragments(
                                fragments,
                                owner,
                                writer.publicKeyHash,
                                signedHashes,
                                tid,
                                progressCounter
                        )));
    }

    public CompletableFuture<Snapshot> uploadChunk(Snapshot current,
                                                   Committer committer,
                                                   CryptreeNode metadata,
                                                   PublicKeyHash owner,
                                                   byte[] mapKey,
                                                   SigningPrivateKeyAndPublicHash writer,
                                                   TransactionId tid) {
        if (! current.versions.containsKey(writer.publicKeyHash))
            throw new IllegalStateException("Trying to commit to incorrect writer!");
        try {
            LOG.info("Uploading chunk: " + (metadata.isDirectory() ? "dir" : "file")
                    + " at " + ArrayOps.bytesToHex(mapKey)
                    + " with " + metadata.toCbor().links().size() + " fragments");
            byte[] metaBlob = metadata.serialize();
            CommittedWriterData version = current.get(writer);
            return (metadata.committedHash().isPresent() ?
                    Futures.of(true) :
                    prefetchChampPaths(owner, writer.publicKeyHash, version, Collections.singletonList(mapKey)))
                    .thenCompose(x -> dhtClient.put(owner, writer, metaBlob, hasher, tid))
                    .thenCompose(blobHash -> tree.put(version.props.get(), owner, writer, mapKey,
                            metadata.committedHash(), blobHash, tid)
                            .thenCompose(wd -> committer.commit(owner, writer, wd, version, tid)
                                    .thenApply(s -> {
                                        cache.update(version.props.get().tree, new Pair<>(wd.tree.get(), new ByteArrayWrapper(mapKey)), Optional.of(metadata.withHash(blobHash)));
                                        return s;
                                    })))
                    .thenApply(committed -> current.withVersion(writer.publicKeyHash, committed.get(writer)));
        } catch (Exception e) {
            LOG.severe(e.getMessage());
            throw new RuntimeException(e);
        }
    }

    /** Upload a chunk to mapKey over whatever is there. A moved subtree's map keys are its own, so anything there
     *  was left by an earlier attempt at the same move, which flushed part of its writes and then failed.
     */
    public CompletableFuture<Snapshot> uploadChunkOverwriting(Snapshot current,
                                                              Committer committer,
                                                              CryptreeNode metadata,
                                                              PublicKeyHash owner,
                                                              byte[] mapKey,
                                                              SigningPrivateKeyAndPublicHash writer,
                                                              TransactionId tid) {
        return getIfTreePresent(current.get(writer).props.get(), owner, writer.publicKeyHash, mapKey)
                .thenCompose(existing -> uploadChunk(current, committer,
                        existing.isPresent() ? metadata.withHash(existing.get()) : metadata,
                        owner, mapKey, writer, tid));
    }

    /** Write these chunks and remove those map keys in one commit, so a reader sees all of the change or none of it.
     *  A chunk without a committed hash goes over whatever is at its map key.
     */
    public CompletableFuture<Snapshot> uploadChunks(Snapshot current,
                                                    Committer committer,
                                                    PublicKeyHash owner,
                                                    SigningPrivateKeyAndPublicHash writer,
                                                    List<Pair<byte[], CryptreeNode>> chunks,
                                                    List<byte[]> toRemove,
                                                    TransactionId tid) {
        if (! current.versions.containsKey(writer.publicKeyHash))
            throw new IllegalStateException("Trying to commit to incorrect writer!");
        CommittedWriterData version = current.get(writer);
        CompletableFuture<WriterData> res = prefetchChampPaths(owner, writer.publicKeyHash, version, chunks.stream()
                .filter(c -> ! c.right.committedHash().isPresent())
                .map(c -> c.left)
                .collect(Collectors.toList()))
                .thenApply(x -> version.props.get());
        for (Pair<byte[], CryptreeNode> chunk : chunks)
            res = res.thenCompose(wd -> dhtClient.put(owner, writer, chunk.right.serialize(), hasher, tid)
                    .thenCompose(blobHash -> (chunk.right.committedHash().isPresent() ?
                            Futures.of(chunk.right.committedHash()) :
                            getIfTreePresent(wd, owner, writer.publicKeyHash, chunk.left))
                            .thenCompose(existing -> tree.put(wd, owner, writer, chunk.left, existing, blobHash, tid))));
        for (byte[] mapKey : toRemove)
            res = res.thenCompose(wd -> getIfTreePresent(wd, owner, writer.publicKeyHash, mapKey)
                    .thenCompose(existing -> existing.isPresent() ?
                            tree.remove(wd, owner, writer, mapKey, existing, tid) :
                            Futures.of(wd)));
        return res.thenCompose(wd -> committer.commit(owner, writer, wd, version, tid))
                .thenApply(committed -> current.withVersion(writer.publicKeyHash, committed.get(writer)));
    }

    /** Fetch in one call the champ nodes on the paths to those keys whose nodes aren't held locally, rather than a
     *  level at a time while writing to them. */
    private CompletableFuture<Boolean> prefetchChampPaths(PublicKeyHash owner,
                                                          PublicKeyHash writer,
                                                          CommittedWriterData version,
                                                          List<byte[]> mapKeys) {
        if (mapKeys.isEmpty() || version.props.isEmpty() || version.props.get().tree.isEmpty())
            return Futures.of(true);
        Cid root = (Cid) version.props.get().tree.get();
        BlockCache local = new BlockCache() {
            @Override
            public CompletableFuture<Boolean> put(Cid hash, byte[] data) {
                return Futures.of(true);
            }

            @Override
            public CompletableFuture<Optional<byte[]>> get(Cid hash) {
                return Futures.of(dhtClient.getLocal(hash));
            }

            @Override
            public boolean hasBlock(Cid hash) {
                return dhtClient.getLocal(hash).isPresent();
            }

            @Override
            public CompletableFuture<Boolean> clear() {
                throw new IllegalStateException("Unimplemented!");
            }

            @Override
            public long getMaxSize() {
                return 0;
            }

            @Override
            public void setMaxSize(long maxSizeBytes) {}
        };
        ContentAddressedStorage localOnly = new LocalOnlyStorage(local,
                () -> Futures.errored(new IllegalStateException("Block not held locally")), hasher);
        return Futures.combineAllInOrder(mapKeys.stream()
                        .map(key -> Futures.asyncExceptionally(
                                () -> ChampWrapper.create(owner, root, Optional.empty(), x -> Futures.of(x.data), localOnly, hasher,
                                                c -> (CborObject.CborMerkleLink) c)
                                        .thenCompose(t -> t.get(key))
                                        .thenApply(x -> Optional.<byte[]>empty()),
                                t -> Futures.of(Optional.of(key))))
                        .collect(Collectors.toList()))
                .thenCompose(missing -> {
                    List<ChunkMirrorCap> caps = missing.stream()
                            .filter(Optional::isPresent)
                            .map(key -> new ChunkMirrorCap(key.get(), Optional.empty()))
                            .collect(Collectors.toList());
                    if (caps.isEmpty())
                        return Futures.of(true);
                    List<List<ChunkMirrorCap>> groups = new ArrayList<>();
                    for (int i = 0; i < caps.size(); i += ContentAddressedStorage.MAX_CHAMP_GETS)
                        groups.add(caps.subList(i, Math.min(i + ContentAddressedStorage.MAX_CHAMP_GETS, caps.size())));
                    return getLastCommittedRoot(writer, version)
                            .thenCompose(committed -> Futures.combineAllInOrder(groups.stream()
                                    .map(g -> dhtClient.getChampLookup(owner, root, g, committed))
                                    .collect(Collectors.toList())))
                            .thenApply(x -> true);
                })
                .exceptionally(t -> true);
    }

    private CompletableFuture<MaybeMultihash> getIfTreePresent(WriterData wd, PublicKeyHash owner, PublicKeyHash writer, byte[] mapKey) {
        return wd.tree.isPresent() ? tree.get(wd, owner, writer, mapKey) : Futures.of(MaybeMultihash.empty());
    }

    /** Put an existing chunk under mapKey in writer's champ, over whatever an interrupted earlier attempt at the
     *  same move left there.
     */
    public CompletableFuture<Snapshot> addPreexistingChunk(CryptreeNode metadata,
                                                           PublicKeyHash owner,
                                                           byte[] mapKey,
                                                           SigningPrivateKeyAndPublicHash writer,
                                                           TransactionId tid,
                                                           Snapshot current,
                                                           Committer committer) {
        CommittedWriterData version = current.get(writer);
        Multihash value = metadata.committedHash().get();
        return getIfTreePresent(version.props.get(), owner, writer.publicKeyHash, mapKey)
                .thenCompose(existing -> existing.isPresent() && existing.get().equals(value) ?
                        Futures.of(current) :
                        tree.put(version.props.get(), owner, writer, mapKey, existing, value, tid)
                                .thenCompose(wd -> committer.commit(owner, writer, wd, version, tid))
                                .thenApply(committed -> current.withVersion(writer.publicKeyHash, committed.get(writer))));
    }

    public CompletableFuture<Snapshot> deleteChunk(Snapshot current,
                                                   Committer committer,
                                                   CryptreeNode metadata,
                                                   PublicKeyHash owner,
                                                   byte[] mapKey,
                                                   SigningPrivateKeyAndPublicHash writer,
                                                   TransactionId tid) {
        CommittedWriterData version = current.get(writer);
        return tree.remove(version.props.get(), owner, writer, mapKey, metadata.committedHash(), tid)
                .thenCompose(wd -> committer.commit(owner, writer, wd, version, tid))
                .thenApply(committed -> current.withVersion(writer.publicKeyHash, committed.get(writer)));
    }

    public CompletableFuture<Snapshot> deleteChunkIfPresent(Snapshot current,
                                                            Committer committer,
                                                            PublicKeyHash owner,
                                                            SigningPrivateKeyAndPublicHash writer,
                                                            byte[] mapKey,
                                                            TransactionId tid) {
        CommittedWriterData version = current.get(writer);
        return tree.get(version.props.get(), owner, writer.publicKeyHash, mapKey)
                .thenCompose(valueHash ->
                        ! valueHash.isPresent() ? CompletableFuture.completedFuture(current) :
                                tree.remove(version.props.get(), owner, writer, mapKey, valueHash, tid)
                                        .thenCompose(wd -> committer.commit(owner, writer, wd, version, tid)))
                .thenApply(committed -> current.withVersion(writer.publicKeyHash, committed.get(writer)));
    }

    public CompletableFuture<Snapshot> deleteAllChunksIfPresent(Snapshot current,
                                                                Committer committer,
                                                                PublicKeyHash owner,
                                                                SigningPrivateKeyAndPublicHash writer,
                                                                List<Pair<byte[], Optional<Bat>>> mapKeysAndBats,
                                                                TransactionId tid) {
        return deleteAllChunksIfPresent(current, committer, owner, writer, mapKeysAndBats, Collections.emptyMap(), tid);
    }

    /**
     * Delete all chunks identified by mapKeysAndBats from the writer's CHAMP.
     *
     * knownValues maps a chunk's map-key to its pre-known existing CHAMP value (the block CID stored
     * under that key).  When every key in the call has a known value the entire getChampLookup round-trip
     * is skipped, saving one batch of network calls per 50 keys.  Callers that already hold the
     * FileWrapper (and therefore its committedHash) should populate this map for the first chunk of
     * each file; subsequent chunks of multi-chunk files can be omitted and will be looked up normally.
     */
    public CompletableFuture<Snapshot> deleteAllChunksIfPresent(Snapshot current,
                                                                Committer committer,
                                                                PublicKeyHash owner,
                                                                SigningPrivateKeyAndPublicHash writer,
                                                                List<Pair<byte[], Optional<Bat>>> mapKeysAndBats,
                                                                Map<ByteArrayWrapper, MaybeMultihash> knownValues,
                                                                TransactionId tid) {
        if (mapKeysAndBats.isEmpty())
            return Futures.of(current);
        CommittedWriterData version = current.get(writer);
        if (version.props.isEmpty() || version.props.get().tree.isEmpty())
            return Futures.of(current);
        Cid root = (Cid) version.props.get().tree.get();

        // Keys whose existing CHAMP value is not already known and must be fetched remotely.
        List<Pair<byte[], Optional<Bat>>> unknownKeys = mapKeysAndBats.stream()
                .filter(p -> !knownValues.containsKey(new ByteArrayWrapper(p.left)))
                .collect(Collectors.toList());

        CompletableFuture<Map<ByteArrayWrapper, MaybeMultihash>> resolvedValues;
        if (unknownKeys.isEmpty()) {
            // All values are pre-known — skip getChampLookup entirely.
            resolvedValues = Futures.of(knownValues);
        } else {
            resolvedValues = Futures.combineAllInOrder(unknownKeys.stream()
                            .map(p -> p.right.map(b -> b.calculateId(hasher)
                                            .thenApply(id -> Optional.of(new BatWithId(b, id.id))))
                                    .orElse(Futures.of(Optional.<BatWithId>empty()))
                                    .thenApply(bid -> new ChunkMirrorCap(p.left, bid)))
                            .collect(Collectors.toList()))
                    .thenCompose(caps -> {
                        List<List<ChunkMirrorCap>> grouped = new ArrayList<>();
                        for (int i = 0; i < caps.size(); i += ContentAddressedStorage.MAX_CHAMP_GETS)
                            grouped.add(caps.subList(i, Math.min(i + ContentAddressedStorage.MAX_CHAMP_GETS, caps.size())));
                        // Pass the committed WriterData CID as committedRoot so BufferedStorage can resolve
                        // the committed CHAMP root when the current root is still in the write buffer.
                        return getLastCommittedRoot(writer.publicKeyHash, version)
                                .thenCompose(committedWdHash -> Futures.combineAllInOrder(grouped.stream()
                                        .map(group -> Futures.asyncExceptionally(
                                                () -> dhtClient.getChampLookup(owner, root, group, committedWdHash),
                                                t -> dhtClient.getChampLookup(owner, root, group, committedWdHash, hasher)))
                                        .collect(Collectors.toList())))
                                .thenApply(all -> all.stream().flatMap(List::stream).collect(Collectors.toList()))
                                .thenCompose(blocks -> LocalRamStorage.build(hasher, blocks))
                                .thenCompose(bstore -> {
                                    ContentAddressedStorage combined = new DelegatingStorage(dhtClient) {
                                        @Override
                                        public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash o, Cid hash, Optional<BatWithId> bat) {
                                            return bstore.getRaw(o, hash, bat)
                                                    .thenCompose(opt -> opt.isPresent() ? Futures.of(opt) : dhtClient.getRaw(o, hash, bat));
                                        }
                                        @Override
                                        public ContentAddressedStorage directToOrigin() {
                                            return dhtClient.directToOrigin();
                                        }
                                        @Override
                                        public CompletableFuture<Optional<CborObject>> get(PublicKeyHash o, Cid hash, Optional<BatWithId> bat) {
                                            return getRaw(o, hash, bat).thenApply(opt -> opt.map(CborObject::fromByteArray));
                                        }
                                    };
                                    return ChampWrapper.create(owner, root, Optional.empty(),
                                            x -> Futures.of(x.data), combined, hasher, c -> (CborObject.CborMerkleLink) c);
                                })
                                .thenCompose(champ -> Futures.combineAllInOrder(unknownKeys.stream()
                                        .map(p -> champ.get(p.left)
                                                .thenApply(opt -> new Pair<>(new ByteArrayWrapper(p.left),
                                                        opt.map(x -> MaybeMultihash.of(x.target)).orElse(MaybeMultihash.empty()))))
                                        .collect(Collectors.toList())))
                                .thenApply(lookedUp -> {
                                    Map<ByteArrayWrapper, MaybeMultihash> combined2 = new HashMap<>(knownValues);
                                    lookedUp.forEach(p -> combined2.put(p.left, p.right));
                                    return combined2;
                                });
                    });
        }

        return resolvedValues.thenCompose(allValues -> {
            List<Pair<byte[], MaybeMultihash>> keysAndValues = mapKeysAndBats.stream()
                    .map(p -> new Pair<>(p.left, allValues.getOrDefault(new ByteArrayWrapper(p.left), MaybeMultihash.empty())))
                    .filter(p -> p.right.isPresent())
                    .collect(Collectors.toList());
            if (keysAndValues.isEmpty())
                return Futures.of(current);
            return tree.removeAll(version.props.get(), owner, writer, keysAndValues, tid)
                    .thenCompose(wd -> committer.commit(owner, writer, wd, version, tid))
                    .thenApply(committed -> current.withVersion(writer.publicKeyHash, committed.get(writer)));
        });
    }

    public CompletableFuture<List<Boolean>> chunksArePresent(Snapshot current,
                                                             PublicKeyHash owner,
                                                             PublicKeyHash writer,
                                                             List<Pair<byte[], Optional<Bat>>> mapKeysAndBats) {
        CommittedWriterData base = current.get(writer);
        if (base.props.isEmpty() || base.props.get().tree.isEmpty())
            return Futures.of(mapKeysAndBats.stream().map(k -> false).collect(Collectors.toList()));
        Cid root = (Cid) base.props.get().tree.get();
        return Futures.combineAllInOrder(mapKeysAndBats.stream()
                        .map(p -> p.right.map(b -> b.calculateId(hasher)
                                        .thenApply(id -> Optional.of(new BatWithId(b, id.id))))
                                .orElse(Futures.of(Optional.<BatWithId>empty()))
                                .thenApply(bid -> new ChunkMirrorCap(p.left, bid)))
                        .collect(Collectors.toList()))
                .thenCompose(caps -> getLastCommittedRoot(writer, base)
                        .thenCompose(committedRoot -> Futures.asyncExceptionally(
                                () -> dhtClient.getChampLookup(owner, root, caps, committedRoot),
                                t -> dhtClient.getChampLookup(owner, root, caps, committedRoot, hasher)))
                        .thenCompose(blocks -> LocalRamStorage.build(hasher, blocks))
                        .thenCompose(bstore -> {
                            ContentAddressedStorage combined = new DelegatingStorage(dhtClient) {
                                @Override
                                public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash o, Cid hash, Optional<BatWithId> bat) {
                                    return bstore.getRaw(o, hash, bat)
                                            .thenCompose(opt -> opt.isPresent() ? Futures.of(opt) : dhtClient.getRaw(o, hash, bat));
                                }
                                @Override
                                public ContentAddressedStorage directToOrigin() {
                                    return dhtClient.directToOrigin();
                                }
                                @Override
                                public CompletableFuture<Optional<CborObject>> get(PublicKeyHash o, Cid hash, Optional<BatWithId> bat) {
                                    return getRaw(o, hash, bat).thenApply(opt -> opt.map(CborObject::fromByteArray));
                                }
                            };
                            return ChampWrapper.create(owner, root, Optional.empty(),
                                    x -> Futures.of(x.data), combined, hasher, c -> (CborObject.CborMerkleLink) c);
                        })
                        .thenCompose(champ -> Futures.combineAllInOrder(mapKeysAndBats.stream()
                                .map(p -> champ.get(p.left).thenApply(Optional::isPresent))
                                .collect(Collectors.toList()))));
    }

    public static CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash owner,
                                                                              List<Cid> hashes,
                                                                              List<BatWithId> bats,
                                                                              ContentAddressedStorage dhtClient,
                                                                              Hasher hasher,
                                                                              ProgressConsumer<Long> monitor,
                                                                              double spaceIncreaseFactor) {
        return downloadFragments(owner, hashes, bats, dhtClient, hasher, monitor, spaceIncreaseFactor, 1);
    }

    private static CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash owner,
                                                                               List<Cid> hashes,
                                                                               List<BatWithId> bats,
                                                                               ContentAddressedStorage dhtClient,
                                                                               Hasher hasher,
                                                                               ProgressConsumer<Long> monitor,
                                                                               double spaceIncreaseFactor,
                                                                               int retriesLeft) {

        List<CompletableFuture<Optional<FragmentWithHash>>> futures = IntStream.range(0, hashes.size()).mapToObj(i -> i)
                .parallel()
                .map(i -> {
                    Cid h = hashes.get(i);
                    return (h.isIdentity() ?
                            CompletableFuture.completedFuture(Optional.of(h.getHash())) :
                            h.codec == Cid.Codec.Raw ?
                                    dhtClient.getRaw(owner, h, i < bats.size() ? Optional.of(bats.get(i)) : Optional.empty()) :
                                    dhtClient.get(owner, h, i < bats.size() ? Optional.of(bats.get(i)) : Optional.empty())
                                            .thenApply(cborOpt -> cborOpt.map(cbor -> ((CborObject.CborByteArray) cbor).value))) // for backwards compatibility
                            .thenApply(dataOpt -> {
                                Optional<byte[]> bytes = dataOpt;
                                bytes.ifPresent(arr -> monitor.accept((long) (arr.length / spaceIncreaseFactor)));
                                return bytes.map(data -> new FragmentWithHash(new Fragment(data), h.isIdentity() ? Optional.empty() : Optional.of(h)));
                            });
                }).collect(Collectors.toList());

        return Futures.combineAllInOrder(futures)
                .thenCompose(optList -> {
                    if (optList.stream().anyMatch(Optional::isEmpty)) {
                        if (retriesLeft > 0)
                            return downloadFragments(owner, hashes, bats, dhtClient, hasher, monitor, spaceIncreaseFactor, retriesLeft - 1);
                        throw new IllegalStateException("Couldn't retrieve blocks! " + hashes);
                    }
                    return Futures.of(optList.stream()
                            .filter(Optional::isPresent)
                            .map(Optional::get)
                            .collect(Collectors.toList()));
                });
    }
}