package peergos.shared.user;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.logging.*;

import peergos.shared.crypto.asymmetric.mlkem.HybridCurve25519MLKEMPublicKey;
import peergos.shared.fingerprint.*;
import peergos.shared.inode.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.login.mfa.*;
import peergos.shared.resolution.*;
import peergos.shared.routing.Bounds;
import peergos.shared.routing.IdentityInception;
import peergos.shared.routing.IdentityKeys;
import peergos.shared.routing.IdentityRotation;
import peergos.shared.routing.IdentityMove;
import peergos.shared.routing.IdentityRouting;
import peergos.shared.routing.RecoveryCopy;
import peergos.shared.routing.RecoveryKey;
import peergos.shared.routing.ServerHint;
import peergos.shared.storage.auth.*;
import peergos.shared.storage.controller.InstanceAdmin;
import peergos.shared.storage.controller.HttpInstanceAdmin;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.user.fs.transaction.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.mutable.*;
import peergos.shared.social.*;
import peergos.shared.storage.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.stream.*;

import jsinterop.annotations.*;

/**
 * The UserContext class represents a logged in user, or a retrieved secret link and the resulting view of the global
 * filesystem.
 */
public class UserContext {
    private static final Logger LOG = Logger.getGlobal();

    public static final String SHARED_DIR_NAME = "shared";
    public static final String POSTS_DIR_NAME = ".posts";
    public static final String GROUPS_FILENAME = ".groups.cbor"; // no clash possible with usernames possible because of dot
    public static final String FEED_DIR_NAME = ".feed";
    public static final String TRANSACTIONS_DIR_NAME = ".transactions";
    public static final String FRIEND_ANNOTATIONS_FILE_NAME = ".annotations";

    public static final String ENTRY_POINTS_FROM_FRIENDS_FILENAME = ".from-friends.cborstream";
    public static final String ENTRY_POINTS_FROM_FRIENDS_GROUPS_FILENAME = ".groups-from-friends.cborstream";
    public static final String SOCIAL_STATE_FILENAME = ".social-state.cbor";
    public static final String FRIEND_LINKS_FILENAME = ".friend-links.cbor";
    public static final String FRIEND_LINK_UNAVAILABLE = "This friend link is no longer available";
    private static final String REMOVING_FOLLOWER_PREFIX = ".removing-";
    // historical name: it has always held who we have unfollowed
    public static final String UNFOLLOWED_USERNAMES_FILE = ".blocked-usernames.txt";
    public static final String BLOCKED_USERS_FILE = ".blocked-users.cbor";

    @JsProperty
    public final String username;
    /** What the session calls itself to the server: username@peerid if logged in by that name, else username. */
    @JsProperty
    public final String loginName;
    public final SigningPrivateKeyAndPublicHash signer;
    private final RequestAuthoriser authoriser;
    private final BoxingKeyPair boxer;
    @JsProperty
    private final SymmetricKey rootKey;
    // set at login, from our entry points
    private Optional<SigningKeyPair> previousIdentity = Optional.empty();
    private boolean identityRotationFailed = false;
    private Optional<String> identityUpgradeProblem = Optional.empty();
    private boolean legacyAccount;
    /** Absent for a secret link or a legacy account. */
    private final Optional<UserStaticData.EntryPoints> entryPoints;

    private final WriteSynchronizer writeSynchronizer;
    private final TransactionService transactions;
    private final IncomingCapCache capCache;
    private final Optional<BatWithId> mirrorBat;
    public SharedWithCache sharedWithCache;
    // when we last checked whether each friend we can't see has removed us, as it waits on their server
    private final Map<String, Long> lastUnfollowCheck = new HashMap<>();

    // The root of the global filesystem as viewed by this context
    @JsProperty
    public TrieNode entrie; // ba dum che!
    /**
     * Where a secret link should land its recipient: the first item in the link, in the order the
     * owner put them in.
     *
     * The trie cannot say which that is - it mounts every member at its own real path, and a
     * listing of those is ordered by name. The payload is what carries the owner's order, so it
     * has to be remembered while it is in hand.
     */
    public Optional<String> linkEntryPath = Optional.empty();

    // Contact external world
    @JsProperty
    public final NetworkAccess network;

    // In process only
    @JsProperty
    public final Crypto crypto;

    public UserContext(String username,
                       SigningPrivateKeyAndPublicHash signer,
                       BoxingKeyPair boxer,
                       SymmetricKey rootKey,
                       Optional<UserStaticData.EntryPoints> entryPoints,
                       NetworkAccess network,
                       Crypto crypto,
                       CommittedWriterData userData,
                       TrieNode entrie,
                       TransactionService transactions,
                       IncomingCapCache capCache,
                       SharedWithCache sharedWithCache,
                       Optional<BatWithId> mirrorBat) {
        this(username, username, signer, boxer, rootKey, entryPoints, network, crypto, userData, entrie, transactions,
                capCache, sharedWithCache, mirrorBat);
    }

    public UserContext(String username,
                       String loginName,
                       SigningPrivateKeyAndPublicHash signer,
                       BoxingKeyPair boxer,
                       SymmetricKey rootKey,
                       Optional<UserStaticData.EntryPoints> entryPoints,
                       NetworkAccess network,
                       Crypto crypto,
                       CommittedWriterData userData,
                       TrieNode entrie,
                       TransactionService transactions,
                       IncomingCapCache capCache,
                       SharedWithCache sharedWithCache,
                       Optional<BatWithId> mirrorBat) {
        this(username, loginName, signer, boxer, rootKey, entryPoints, network, crypto, userData, entrie, transactions,
                capCache, sharedWithCache, mirrorBat, signer == null ? null : new RequestAuthoriser(username, signer, network, crypto));
    }

    private UserContext(String username,
                        String loginName,
                        SigningPrivateKeyAndPublicHash signer,
                        BoxingKeyPair boxer,
                        SymmetricKey rootKey,
                        Optional<UserStaticData.EntryPoints> entryPoints,
                        NetworkAccess network,
                        Crypto crypto,
                        CommittedWriterData userData,
                        TrieNode entrie,
                        TransactionService transactions,
                        IncomingCapCache capCache,
                        SharedWithCache sharedWithCache,
                        Optional<BatWithId> mirrorBat,
                        RequestAuthoriser authoriser) {
        this.username = username;
        this.loginName = loginName;
        this.signer = signer;
        this.authoriser = authoriser;
        this.boxer = boxer;
        this.rootKey = rootKey;
        this.entryPoints = entryPoints;
        this.network = network;
        this.crypto = crypto;
        this.entrie = entrie;
        this.writeSynchronizer = network.synchronizer;
        if (signer != null) {
            writeSynchronizer.put(signer.publicKeyHash, signer.publicKeyHash, userData);
        }
        this.transactions = transactions;
        this.capCache = capCache;
        this.sharedWithCache = sharedWithCache;
        this.mirrorBat = mirrorBat;
    }

    private static CompletableFuture<TransactionService> buildTransactionService(TrieNode root,
                                                                                 String username,
                                                                                 NetworkAccess network,
                                                                                 Crypto crypto) {
        return root.getByPath(username, crypto.hasher, network)
                .thenApply(Optional::get)
                .thenCompose(home -> home.getChild(TRANSACTIONS_DIR_NAME, crypto.hasher, network))
                .thenApply(Optional::get)
                .thenApply(txnDir -> new TransactionServiceImpl(network, crypto, txnDir));
    }

    private static CompletableFuture<IncomingCapCache> buildCapCache(TrieNode root,
                                                                     String username,
                                                                     Optional<BatId> mirrorBatId,
                                                                     NetworkAccess network,
                                                                     Crypto crypto) {
        return root.getByPath(username, crypto.hasher, network)
                .thenApply(Optional::get)
                .thenCompose(home -> home.getOrMkdirs(PathUtil.get(CapabilityStore.CAPABILITY_CACHE_DIR), network, true, mirrorBatId, crypto))
                .thenCompose(cacheRoot -> IncomingCapCache.build(cacheRoot, mirrorBatId, crypto, network));
    }

    @JsMethod
    public TransactionService getTransactionService() {
        return transactions;
    }

    /** Of the files at these paths and of these sizes, about to be uploaded, how many bytes an upload of
     *  them that was interrupted has already stored. Uploading the same file to the same place again
     *  resumes it (FileWrapper.uploadFilePart), so a check for free space can count them as free. Matched
     *  on path and size alone, as the file's hash is not known yet: a different file of the same name
     *  and size starts again, and needs all of its size. What is stored counts against the folder owner's
     *  space, so this is for a check of the user's own.
     */
    @JsMethod
    public CompletableFuture<Long> getStoredOfInterruptedUploads(String[] paths, double[] sizes) {
        Map<String, Long> wanted = new HashMap<>();
        for (int i = 0; i < paths.length; i++)
            wanted.put(paths[i].startsWith("/") ? paths[i].substring(1) : paths[i], (long) sizes[i]);
        return network.synchronizer.readOnlyValue(transactions.getOwner(), transactions.getSigner().publicKeyHash)
                .thenCompose(transactions::getOpenTransactions)
                .thenCompose(open -> Futures.reduceAll(open.stream()
                                .filter(t -> t instanceof FileUploadTransaction)
                                .map(t -> (FileUploadTransaction) t)
                                .filter(t -> ! t.isLegacy() && wanted.containsKey(t.getPath()) && wanted.get(t.getPath()) == t.size()),
                        0L,
                        (total, t) -> getByPath(t.getPath().substring(0, t.getPath().lastIndexOf("/")))
                                .thenCompose(dir -> dir.isPresent() && dir.get().writer().equals(t.writer()) ?
                                        dir.get().storedOfUpload(t, network, crypto) :
                                        Futures.of(0L))
                                .thenApply(stored -> total + stored),
                        (a, b) -> b));
    }

    public static CompletableFuture<UserContext> signIn(String username,
                                                        String password,
                                                        Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                        NetworkAccess network,
                                                        Crypto crypto) {
        return signIn(username, password, mfa, false, false, network, crypto, t -> {});
    }

    @JsMethod
    public static CompletableFuture<UserContext> signIn(String username,
                                                        String password,
                                                        Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                        boolean cacheMfaLoginData,
                                                        boolean forceProxy,
                                                        NetworkAccess network,
                                                        Crypto crypto,
                                                        Consumer<String> progressCallback) {
        LoginName name = LoginName.parse(username);
        return Futures.asyncExceptionally(() -> getWriterDataCbor(network, name),
                e ->  {
                    if (e.getMessage().contains("hash not present") || e.getMessage().contains("No pointer present for writer"))
                        return Futures.errored(new IllegalStateException("User has been deleted. Did you mean a different username?"));
                    else if (e.getMessage().contains("No public-key for user"))
                        return Futures.errored(new IllegalStateException("Unknown username. Did you enter it correctly?"));
                    else
                        return Futures.errored(e);
                }).thenCompose(pair -> {
            SecretGenerationAlgorithm algorithm = WriterData.fromCbor(pair.right).generationAlgorithm
                    .orElseThrow(() -> new IllegalStateException("No login algorithm specified in user data!"));
            progressCallback.accept("Generating keys");
            return Futures.asyncExceptionally(() -> UserUtil.generateUser(name.username, password, crypto, algorithm)
                    .thenCompose(userWithRoot -> {
                        progressCallback.accept("Logging in");
                        return login(name, userWithRoot, mfa, cacheMfaLoginData, forceProxy, pair, network, crypto, progressCallback, Optional.empty());
                    }),
                    t -> loginWithPreviousAlgorithm(name, password, algorithm, mfa, cacheMfaLoginData, forceProxy, pair,
                            network, crypto, progressCallback, t));
                }).thenCompose(ctx -> ctx.refreshOwnChain().thenApply(x -> ctx))
                .thenCompose(ctx -> ctx.isPostQuantum() ? Futures.of(ctx) : ctx.ensurePostQuantum(password, mfa, progressCallback)
                        .thenCompose(updated -> updated ?
                                signIn(username, password, mfa, false, forceProxy, network, crypto, t -> {}):
                                Futures.of(ctx)))
                // an SLH-DSA identity before the hybrid writers, so their move re-roots our caps at it
                .thenCompose(ctx -> ! ctx.needsIdentityRotation() ? Futures.of(ctx) :
                        Futures.asyncExceptionally(() -> ctx.rotateIdentity(password, mfa, progressCallback), t -> {
                                    LOG.log(Level.WARNING, "Couldn't replace our identity, which the next login retries", t);
                                    ctx.identityRotationFailed = true;
                                    if (needsServerApproval(t))
                                        ctx.identityUpgradeProblem = Optional.of("Your account can't move to post-quantum keys " +
                                                "until your server is updated. Your files are safe, and it will try again at your next sign-in.");
                                    return Futures.of(false);
                                })
                                .thenCompose(rotated -> rotated ?
                                        signIn(username, password, mfa, false, forceProxy, network, crypto, t -> {}) :
                                        Futures.of(ctx)))
                // moving to hybrid writers: the home first, then the rest from a fresh login, which reaches the
                // new home through the link the old one holds until our entry point names it
                // not from an identity whose replacement stopped part way: the chain may name the new one already, whose
                // WriterData wouldn't get what we wrote under the old one
                .thenCompose(ctx -> ctx.identityRotationFailed ? Futures.of(ctx) : ctx.startsHybridWriterMove().thenCompose(legacy -> legacy ?
                        Futures.asyncExceptionally(() -> ctx.switchHomeToHybridWriter(progressCallback), t -> {
                                    LOG.log(Level.WARNING, "Couldn't move our home to a hybrid writer", t);
                                    return Futures.of(false);
                                })
                                // silent, so the upgrade message stays up until the login finishes
                                .thenCompose(switched -> switched ?
                                        signIn(username, password, mfa, false, forceProxy, network, crypto, t -> {}) :
                                        Futures.of(ctx)) :
                        ctx.isMovingToHybridWriters().thenCompose(moving -> ! moving ?
                                Futures.of(ctx) :
                                Futures.asyncExceptionally(() -> ctx.finishMoveToHybridWriters(password, mfa, progressCallback), t -> {
                                            LOG.log(Level.WARNING, "Couldn't finish moving to hybrid writers, which the next login retries", t);
                                            return Futures.of(false);
                                        })
                                        .thenCompose(finished -> finished ?
                                                signIn(username, password, mfa, false, forceProxy, network, crypto, t -> {}) :
                                                Futures.of(ctx)))))
                .thenCompose(ctx -> ctx.restoreDroppedFriendLinks()
                        .exceptionally(t -> {
                            LOG.log(Level.WARNING, "Couldn't restore our friend links", t);
                            return false;
                        })
                        .thenApply(x -> ctx))
                .thenApply(ctx -> {
                    // in the background, as rotating the keys of a large folder is slow
                    ctx.deleteExpiredSecretLinks().exceptionally(t -> {
                        LOG.log(Level.WARNING, "Couldn't delete expired secret links", t);
                        return 0;
                    });
                    return ctx;
                })
                .exceptionally(Futures::logAndThrow);
    }

    /** A password changed from a session signing as our previous identity, while another device replaced it, put
     *  its new login algorithm in the previous identity's data, which the replacement had already copied. Log in with
     *  that one, and give it to our identity, whose login algorithm then matches our login data again.
     */
    private static CompletableFuture<UserContext> loginWithPreviousAlgorithm(LoginName name,
                                                                             String password,
                                                                             SecretGenerationAlgorithm tried,
                                                                             Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                                             boolean cacheMfaLoginData,
                                                                             boolean forceProxy,
                                                                             Pair<PointerUpdate, CborObject> pair,
                                                                             NetworkAccess network,
                                                                             Crypto crypto,
                                                                             Consumer<String> progressCallback,
                                                                             Throwable failure) {
        String message = Exceptions.getRootCause(failure).getMessage();
        if (message == null || ! message.contains("Incorrect"))
            return Futures.errored(failure);
        return Futures.asyncExceptionally(() -> network.coreNode.getChain(name.username).thenCompose(chain -> {
                    if (chain.size() < 2)
                        return Futures.errored(failure);
                    PublicKeyHash previous = chain.get(chain.size() - 2).owner;
                    return getWriterDataCbor(network.dhtClient, network.mutable, previous, previous).thenCompose(prev -> {
                        Optional<SecretGenerationAlgorithm> algorithm = WriterData.fromCbor(prev.right).generationAlgorithm;
                        if (algorithm.isEmpty() || sameAlgorithm(algorithm.get(), tried))
                            return Futures.errored(failure);
                        return UserUtil.generateUser(name.username, password, crypto, algorithm.get())
                                .thenCompose(userWithRoot -> login(name, userWithRoot, mfa, cacheMfaLoginData, forceProxy, pair,
                                        network, crypto, progressCallback, Optional.empty()))
                                .thenCompose(ctx -> ctx.takeAlgorithm(algorithm.get()).thenApply(x -> ctx));
                    });
                }),
                t -> Futures.errored(failure));
    }

    private static boolean sameAlgorithm(SecretGenerationAlgorithm a, SecretGenerationAlgorithm b) {
        return Arrays.equals(a.serialize(), b.serialize());
    }

    private CompletableFuture<Boolean> takeAlgorithm(SecretGenerationAlgorithm algorithm) {
        LOG.info("Taking the login algorithm of the previous identity of " + username);
        return writeSynchronizer.applyUpdate(signer.publicKeyHash, signer, (wd, tid) -> Futures.of(wd.withAlgorithm(algorithm)))
                .thenApply(v -> true);
    }

    /** Our chain as we pinned it is from before an identity change that stopped after its chain update, when it
     *  doesn't name the identity we sign as: take the server's, which is checked against ours.
     */
    private CompletableFuture<Boolean> refreshOwnChain() {
        return Futures.asyncExceptionally(() -> network.coreNode.getChain(username)
                        .thenCompose(chain -> chain.isEmpty() || chain.get(chain.size() - 1).owner.equals(signer.publicKeyHash) ?
                                Futures.of(true) :
                                network.coreNode.updateUser(username)),
                t -> {
                    LOG.log(Level.WARNING, "Couldn't refresh our own chain", t);
                    return Futures.of(false);
                });
    }

    public static CompletableFuture<UserContext> signIn(String username,
                                                        UserWithRoot userWithRoot,
                                                        Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                        NetworkAccess network,
                                                        Crypto crypto,
                                                        Consumer<String> progressCallback) {
        return signIn(username, userWithRoot, mfa, network, crypto, progressCallback, Optional.empty());
    }

    private static CompletableFuture<UserContext> signIn(String username,
                                                         UserWithRoot userWithRoot,
                                                         Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                         NetworkAccess network,
                                                         Crypto crypto,
                                                         Consumer<String> progressCallback,
                                                         Optional<RequestAuthoriser.Prepared> authKey) {
        progressCallback.accept("Logging in");
        LoginName name = LoginName.parse(username);
        return getWriterDataCbor(network, name)
                .thenCompose(pair -> login(name, userWithRoot, mfa, false, false, pair, network, crypto, progressCallback, authKey))
                .exceptionally(Futures::logAndThrow);
    }

    @JsMethod
    public static CompletableFuture<UserContext> restoreContext(String username,
                                                                SymmetricKey loginRoot,
                                                                UserStaticData entryData,
                                                                NetworkAccess network,
                                                                Crypto crypto,
                                                                Consumer<String> progressCallback) {
        progressCallback.accept("Logging in");
        return getWriterDataCbor(network, LoginName.parse(username))
                .thenCompose(pair -> {
                    WriterData userData = WriterData.fromCbor(pair.right);
                    boolean legacyAccount = userData.staticData.isPresent();
                    if (legacyAccount)
                        throw new IllegalStateException("Legacy accounts can't stay logged in. Please change your password to upgrade your account.");

                    UserStaticData.EntryPoints staticData = entryData.getData(loginRoot);
                    SigningPrivateKeyAndPublicHash signer =
                            new SigningPrivateKeyAndPublicHash(userData.controller, identitySecret(staticData, userData.controller));
                    BoxingKeyPair boxer = staticData.boxer.orElseThrow(() -> new IllegalStateException("No social keypair present in login data!"));
                    return login(username, userData, staticData, signer, boxer, loginRoot, pair, network, crypto, progressCallback, Optional.empty());
                })
                .exceptionally(Futures::logAndThrow);
    }

    /** The salt the user's password is hashed with, or "" if none is recorded. A password change replaces it, so a
     *  sign-in kept with another is from an old password. */
    @JsMethod
    public static CompletableFuture<String> getLoginSalt(String loginName, NetworkAccess network) {
        return getWriterDataCbor(network, LoginName.parse(loginName).username)
                .thenApply(pair -> WriterData.fromCbor(pair.right).generationAlgorithm
                        .map(SecretGenerationAlgorithm::getExtraSalt)
                        .orElse(""));
    }

    /** Our identity's secret: the one the chain names, which is the previous identity part way through replacing it */
    private static SecretSigningKey identitySecret(UserStaticData.EntryPoints entries, PublicKeyHash controller) {
        return entries.previousIdentity
                .filter(p -> ContentAddressedStorage.hashKey(p.publicSigningKey).equals(controller))
                .orElse(entries.identity.get())
                .secretSigningKey;
    }

    private static CompletableFuture<Pair<UserStaticData, UserStaticData.EntryPoints>> getLoginData(String username,
                                                                                                    PublicSigningKey loginPub,
                                                                                                    SecretSigningKey loginSecret,
                                                                                                    SymmetricKey loginRoot,
                                                                                                    Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                                                                    boolean cacheMfaLoginData,
                                                                                                    boolean forceProxy,
                                                                                                    NetworkAccess network) {
        return TimeLimitedClient.signNow(loginSecret)
                .thenCompose(signedTime -> network.account.getLoginData(username, loginPub, signedTime, Optional.empty(), Optional.empty(), cacheMfaLoginData, forceProxy, false))
                .thenApply(login -> login.resp)
                .thenCompose(res -> {
                    if (res.isA())
                        return Futures.of(res.a());
                    MultiFactorAuthRequest authReq = res.b();
                    return mfa.apply(authReq)
                            .thenCompose(authResp -> TimeLimitedClient.signNow(loginSecret)
                                    .thenCompose(signedTime -> network.account.getLoginData(username, loginPub, signedTime, Optional.of(authResp), Optional.empty(), cacheMfaLoginData, forceProxy, false)))
                            .thenApply(login -> login.resp)
                            .thenApply(login -> {
                                if (login.isB())
                                    throw new IllegalStateException("Server rejected second factor auth");
                                return login.a();
                            });
                }).thenCompose(entryData -> {
                    try {
                        return Futures.of(new Pair<>(entryData, entryData.getData(loginRoot)));
                    } catch (Exception e) {
                        // try to get entry data avoiding the cache
                        return TimeLimitedClient.signNow(loginSecret)
                                .thenCompose(signedTime -> network.account.getLoginData(username, loginPub,
                                        signedTime, Optional.empty(), Optional.empty(), cacheMfaLoginData, forceProxy, true))
                                .thenApply(login -> login.resp)
                                .thenApply(entryData2 -> {
                                    try {
                                        return new Pair<>(entryData2.a(), entryData2.a().getData(loginRoot));
                                    } catch (Exception f) {
                                        throw new IllegalStateException("Incorrect username or password");
                                    }
                                });
                    }
                });
    }

    /** The login data is asked for by the name as given, so a username@peerid reaches the server it names. */
    private static CompletableFuture<UserContext> login(LoginName name,
                                                        UserWithRoot generatedCredentials,
                                                        Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                        boolean cacheMfaLoginData,
                                                        boolean forceProxy,
                                                        Pair<PointerUpdate, CborObject> pair,
                                                        NetworkAccess network,
                                                        Crypto crypto,
                                                        Consumer<String> progressCallback,
                                                        Optional<RequestAuthoriser.Prepared> authKey) {
        try {
            WriterData userData = WriterData.fromCbor(pair.right);
            boolean legacyAccount = userData.staticData.isPresent();
            SymmetricKey loginRoot = generatedCredentials.getRoot();
            PublicSigningKey loginPub = generatedCredentials.getUser().publicSigningKey;
            SecretSigningKey loginSecret = generatedCredentials.getUser().secretSigningKey;
            return (legacyAccount ?
                    Futures.of(userData.staticData.get().getData(loginRoot)) :
                    getLoginData(name.toString(), loginPub, loginSecret, loginRoot, mfa, cacheMfaLoginData, forceProxy, network)
                            .thenApply(p -> p.right)).thenCompose(staticData -> {

                // Use generated signer for legacy logins, or get from UserStaticData for newer logins
                SigningPrivateKeyAndPublicHash signer =
                        new SigningPrivateKeyAndPublicHash(userData.controller,
                                legacyAccount ? loginSecret : identitySecret(staticData, userData.controller));
                BoxingKeyPair boxer = staticData.boxer.orElse(generatedCredentials.getBoxingPair());
                return login(name.toString(), userData, staticData, signer, boxer, loginRoot, pair, network, crypto, progressCallback, authKey);
            });
        } catch (Throwable t) {
            throw new IllegalStateException("Incorrect password");
        }
    }

    private static CompletableFuture<UserContext> login(String loginName,
                                                        WriterData userData,
                                                        UserStaticData.EntryPoints staticData,
                                                        SigningPrivateKeyAndPublicHash signer,
                                                        BoxingKeyPair boxer,
                                                        SymmetricKey login,
                                                        Pair<PointerUpdate, CborObject> pair,
                                                        NetworkAccess anyName,
                                                        Crypto crypto,
                                                        Consumer<String> progressCallback,
                                                        Optional<RequestAuthoriser.Prepared> authKey) {
        try {
            LoginName name = LoginName.parse(loginName);
            String username = name.username;
            NetworkAccess network = name.server.isPresent() ? anyName.withLoginName(name, signer.publicKeyHash) : anyName;
            // registered first, so the mirror bat costs no identity signature, which for an SLH-DSA identity is slow
            RequestAuthoriser authoriser = new RequestAuthoriser(username, signer, network, crypto);
            authKey.ifPresent(authoriser::usePrepared);
            // begun now, so that the key's identity signature overlaps the reads below rather than following them
            authoriser.homeAcceptsAuthKeys();
            return createOurFileTreeOnly(username, staticData, userData, network)
                    .thenCompose(root -> TofuCoreNode.load(username, root, network, crypto)
                            .thenCompose(tofuCorenode -> {
                                return buildTransactionService(root, username, network, crypto)
                                        .thenCompose(transactions -> getMirrorBat(username, authoriser, login, network)
                                                .thenCompose(mirrorBatId -> buildCapCache(root, username, mirrorBatId.map(BatWithId::id), network, crypto)
                                                        .thenCompose(capCache -> SharedWithCache.initOrBuild(root, username, network, crypto)
                                                                .thenCompose(sharedWith -> {
                                                                    UserContext result = new UserContext(username,
                                                                            name.toString(),
                                                                            signer,
                                                                            boxer,
                                                                            login,
                                                                            userData.staticData.isPresent() ? Optional.empty() : Optional.of(staticData),
                                                                            network.withCorenode(name.server.isPresent() ?
                                                                                    new NamedLogin.Core(tofuCorenode, new NamedLogin(name), signer.publicKeyHash) :
                                                                                    tofuCorenode),
                                                                            crypto,
                                                                            new CommittedWriterData(pair.left.updated, userData, pair.left.sequence),
                                                                            root,
                                                                            transactions,
                                                                            capCache,
                                                                            sharedWith,
                                                                            mirrorBatId,
                                                                            authoriser);
                                                                    result.previousIdentity = staticData.previousIdentity;
                                                                    result.legacyAccount = userData.staticData.isPresent();

                                                                    return result.init(progressCallback)
                                                                            .exceptionally(Futures::logAndThrow);
                                                                }))));
                            }));
        } catch (Throwable t) {
            throw new IllegalStateException("Incorrect password");
        }
    }

    @JsMethod
    public static CompletableFuture<UserContext> signUp(String username,
                                                        String password,
                                                        String token,
                                                        Optional<String> existingIdentity,
                                                        Consumer<String> identityStorer,
                                                        Optional<Function<PaymentProperties, CompletableFuture<Plan>>> addCard,
                                                        NetworkAccess network,
                                                        Crypto crypto,
                                                        Consumer<String> progressCallback) {
        // set claim expiry to two months from now
        LocalDate expiry = LocalDate.now().plusMonths(2);
        SecretGenerationAlgorithm algorithm = SecretGenerationAlgorithm.getDefault(crypto.random);
        Optional<SigningKeyPair> existingKeyPair = existingIdentity.map(ArrayOps::hexToBytes)
                .map(CborObject::fromByteArray)
                .map(SigningKeyPair::fromCbor);
        return signUpGeneral(username, password, token, existingKeyPair, identityStorer,
                addCard.map(f -> (p, i) -> f.apply(p).thenCompose(s -> signSpaceRequest(username, i, s.desiredQuota, s.annual))),
                expiry, network, crypto, algorithm, progressCallback);
    }

    /** Ensure we have signed the current peerid for our home server, verifying any key rotations
     *
     * @return whether we updated anything
     */
    @JsMethod
    public CompletableFuture<Boolean> ensureCurrentHost() {
        return network.coreNode.getChain(username)
                .thenCompose(chain -> network.dhtClient.ids()
                        .thenCompose(ids -> {
                            Multihash pkiCurrent = chain.get(chain.size() - 1).claim.storageProviders.get(0).bareMultihash();
                            List<Multihash> peerIds = ids.stream().map(c -> c.bareMultihash()).collect(Collectors.toList());
                            boolean onHome = peerIds.contains(pkiCurrent) || pkiCurrent.equals(Proxy.ZERO);
                            Multihash latest = peerIds.get(peerIds.size() - 1);
                            if (! onHome || latest.equals(pkiCurrent))
                                return Futures.of(false);
                            if (pkiCurrent.equals(Proxy.ZERO))
                                return updateHostInPki(username, signer, LocalDate.now().plusMonths(2), latest, crypto.hasher, network);
                            // Need to check peerid chain and update our pki entry
                            return getAndVerifyServerIdChain(pkiCurrent, latest)
                                    .thenCompose(x -> updateHostInPki(username, signer, LocalDate.now().plusMonths(2), latest, crypto.hasher, network));
                        }));
    }

    @JsMethod
    public boolean isPostQuantum() {
        return boxer.publicBoxingKey instanceof HybridCurve25519MLKEMPublicKey;
    }

    /**
     *
     * @return if we changed our boxing key
     */
    @JsMethod
    public CompletableFuture<Boolean> ensurePostQuantum(String password,
                                                        Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                        Consumer<String> progressCallback) {
        if (boxer.publicBoxingKey instanceof HybridCurve25519MLKEMPublicKey)
            return Futures.of(false);
        progressCallback.accept("Upgrading account to post-quantum encryption..");
        return getFollowRequests().thenCompose(followReqs -> {
            if (! followReqs.isEmpty())
                return Futures.of(false);
            return Futures.asyncExceptionally(() -> BoxingKeyPair.randomHybrid(crypto)
                            .thenCompose(newBoxer -> replaceBoxer(password, mfa, newBoxer))
                            .thenApply(x -> true),
                    t -> {
                        if (! LOGIN_DATA_CHANGED.equals(Exceptions.getRootCause(t).getMessage()))
                            return Futures.errored(t);
                        LOG.info("Not upgrading our boxing key this login, as our login data changed meanwhile");
                        return Futures.of(false);
                    });
        });
    }

    /** Our social keypair, in our login data, with its public key in our WriterData and the recovery copy */
    private CompletableFuture<Boolean> replaceBoxer(String password,
                                                    Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                    BoxingKeyPair newBoxer) {
        return WriterData.getWriterData(this.signer.publicKeyHash, this.signer.publicKeyHash, network.mutable, network.dhtClient).thenCompose(cwd -> {
            SecretGenerationAlgorithm algorithm = cwd.props.flatMap(wd -> wd.generationAlgorithm)
                    .orElseThrow(() -> new IllegalStateException("No login algorithm specified in user data!"));
            return UserUtil.generateUser(username, password, crypto, algorithm)
                    .thenCompose(generatedCredentials -> {
                        WriterData userData = cwd.props.get();
                        boolean legacyAccount = userData.staticData.isPresent();
                        SymmetricKey loginRoot = generatedCredentials.getRoot();
                        PublicSigningKey loginPub = generatedCredentials.getUser().publicSigningKey;
                        SecretSigningKey loginSecret = generatedCredentials.getUser().secretSigningKey;
                        return (legacyAccount ?
                                Futures.of(new Pair<>(userData.staticData.get(), userData.staticData.get())) :
                                getLoginData(username, loginPub, loginSecret, loginRoot, mfa, false, false, network))
                                .thenCompose(entryData -> writeSynchronizer.applyComplexUpdate(signer.publicKeyHash, signer,
                                                (s, c) -> IpfsTransaction.call(signer.publicKeyHash,
                                                        tid -> updateBoxerAndCommit(s, username, newBoxer, entryData.left,
                                                                loginPub, signer, loginRoot, c, crypto, network, tid), network.dhtClient))
                                        .thenCompose(x -> legacyAccount ?
                                                Futures.of(false) :
                                                writeRecoveryCopy(entryData.left.getData(loginRoot).withBoxer(newBoxer), signer, network, crypto)));
                    });
        });
    }

    /** The file a social post refers to. Its cap still resolves once the file's writing space has moved to a hybrid
     *  writer, through the successor the old writer names, but not once the file has moved elsewhere, where its path
     *  may still find it.
     */
    @JsMethod
    public CompletableFuture<Optional<FileWrapper>> getFile(peergos.shared.display.FileRef ref) {
        String path = ref.path.startsWith("/") ? ref.path.substring(1) : ref.path;
        String owner = path.split("/")[0];
        return network.getFile(ref.cap, owner)
                .thenCompose(byCap -> byCap.isPresent() ? Futures.of(byCap) : getByPath(ref.path));
    }

    public static final String UPGRADING_MESSAGE = "Upgrading to post-quantum signatures, please wait.";

    /** Whether our home directory's writer still has an Ed25519 key, so our writing spaces need moving to hybrid writers */
    public CompletableFuture<Boolean> hasEd25519Home() {
        if (! SigningKeyPair.HYBRID_WRITERS)
            return Futures.of(false);
        return getUserRoot().thenApply(root -> root.writer().isEd25519());
    }

    /** A writing space nested in another, and the directory or link in the other holding its cap */
    private static class NestedSpace {
        final AbsoluteCapability cap, holder;
        final SigningPrivateKeyAndPublicHash holderSigner;

        NestedSpace(AbsoluteCapability cap, AbsoluteCapability holder, SigningPrivateKeyAndPublicHash holderSigner) {
            this.cap = cap;
            this.holder = holder;
            this.holderSigner = holderSigner;
        }
    }

    /** Whether to start moving to hybrid writers: only once our home server is new enough to take an SLH-DSA
     *  identity, as for a rotation, so that one comes first and our new writers name the new identity. A move already
     *  started is finished regardless. Nor for an identity with named keys, as the peergos user's has the pki key,
     *  whose identity a login doesn't replace either.
     */
    private CompletableFuture<Boolean> startsHybridWriterMove() {
        return hasEd25519Home().thenCompose(ed25519 -> {
            if (! ed25519)
                return Futures.of(false);
            return WriterData.getWriterData(signer.publicKeyHash, signer.publicKeyHash, network.mutable, network.dhtClient).thenCompose(cwd -> {
                if (! cwd.props.get().namedOwnedKeys.isEmpty()) {
                    LOG.info("Not moving " + username + " to hybrid writers, as its identity owns named keys");
                    return Futures.of(false);
                }
                return authoriser.homeAcceptsAuthKeys().thenApply(newEnough -> {
                    if (! newEnough)
                        LOG.info("Not moving " + username + " to hybrid writers, as our home server can't take an SLH-DSA identity's signatures");
                    return newEnough;
                });
            });
        });
    }

    /** Move our home directory's writing space to a new hybrid writer: the first step of moving to hybrid writers, so
     *  a CRQC can't forge our pointers. The next login finishes with finishMoveToHybridWriters.
     */
    public CompletableFuture<Boolean> switchHomeToHybridWriter(Consumer<String> progressCallback) {
        progressCallback.accept(UPGRADING_MESSAGE);
        return getUserRoot().thenCompose(home -> getSharingFolder()
                .thenCompose(sharing -> sharing.getChildren(crypto.hasher, network))
                // friends hold entry points to their sharing folders, which nothing re-sends
                .thenApply(children -> children.stream()
                        .filter(d -> d.isDirectory() && ! d.isLink() && d.writer().equals(home.writer()))
                        .map(FileWrapper::writableFilePointer)
                        .collect(Collectors.toList()))
                // the spaces in it that its writer owns go with it, so are looked for before the move, if there are
                // any, until each has been found
                .thenCompose(sharingDirs -> home.version.withWriter(signer.publicKeyHash, home.writer(), network)
                        .thenCompose(v -> v.get(home.writer()).props.get().directOwnedKeys(signer.publicKeyHash, network.dhtClient, crypto.hasher)
                                .thenCompose(owned -> owned.isEmpty() ?
                                        Futures.of(new Walk(Optional.empty(), new FileWrapper.MovedSubtree(), true)) :
                                        sharedSpaces(v).thenCompose(shared ->
                                                nestedSpaces(home.getPointer().capability, v, owned, shared, true))))
                        .thenCompose(walk -> switchSpace(home, signer, Optional.empty(), sharingDirs,
                                new AtomicReference<>(walk), Collections.emptyMap()))))
                .thenApply(x -> true);
    }

    /** Whether our identity is to be replaced by an SLH-DSA one, or the replacement has started. A legacy account's
     *  password change gives it a new identity instead.
     */
    public boolean needsIdentityRotation() {
        if (legacyAccount)
            return false;
        return previousIdentity.isPresent() || (SigningKeyPair.SLHDSA_IDENTITIES && signer.publicKeyHash.isEd25519());
    }

    /** Replace our Ed25519 identity with an SLH-DSA one. Our entry points hold both until the chain names the new one,
     *  which needs both, so each step can be redone by the next login. The chain update is the last write the old
     *  identity signs.
     *
     * @return whether the chain now names the new identity, so we need to log in again
     */
    public CompletableFuture<Boolean> rotateIdentity(String password,
                                                     Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                     Consumer<String> progressCallback) {
        // one started is finished, as its home took the first step
        if (previousIdentity.isPresent())
            return rotateIdentityChecked(password, mfa, progressCallback);
        return authoriser.homeAcceptsAuthKeys().thenCompose(newEnough -> {
            if (! newEnough) {
                LOG.info("Not replacing the identity of " + username + ", as our home server can't take an SLH-DSA identity's signatures");
                return Futures.of(false);
            }
            return canMoveOwnedKeys().thenCompose(can -> {
                if (! can) {
                    LOG.info("Not replacing the identity of " + username + ", which owns keys other than its home's writer");
                    return Futures.of(false);
                }
                return rotateIdentityChecked(password, mfa, progressCallback);
            });
        });
    }

    /** Whether our identity owns only our home's writer, which is all a rotation can give the new identity. One that
     *  owns more, as the peergos user owns the pki key, which every server finds through its identity, mustn't start
     *  one it can't finish.
     */
    /** Replace our identity with an SLH-DSA one although it owns keys besides our home's writer, given their
     *  signers, as the peergos user owns the pki key. A legacy account gets the new identity its password change
     *  would give it, with the same password.
     *
     * @return a context for the new identity
     */
    public CompletableFuture<UserContext> rotateIdentityWith(String password,
                                                             Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                             Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> ownedSigners) {
        if (! SigningKeyPair.SLHDSA_IDENTITIES)
            throw new IllegalStateException("SLH-DSA identities aren't enabled");
        CompletableFuture<Boolean> covered = previousIdentity.isPresent() ?
                Futures.of(true) : // checked before it started
                uncoveredOwnedKeys(ownedSigners).thenApply(missing -> {
                    if (! missing.isEmpty())
                        throw new IllegalStateException("Our identity owns keys we have no signer for: " + missing);
                    return true;
                });
        return covered.thenCompose(x -> legacyAccount ?
                        getKeyGenAlgorithm().thenCompose(alg -> changePassword(password, password, alg,
                                SecretGenerationAlgorithm.withNewSalt(alg, crypto.random).withoutBoxerOrIdentity(),
                                LocalDate.now().plusMonths(2), mfa, ownedSigners)) :
                        rotateIdentityChecked(password, mfa, p -> {}, ownedSigners)
                                .thenCompose(done -> {
                                    if (! done)
                                        throw new IllegalStateException("Our home server can't make a login write conditional");
                                    return signIn(username, password, mfa, network, crypto);
                                }));
    }

    private CompletableFuture<Set<PublicKeyHash>> uncoveredOwnedKeys(Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> ownedSigners) {
        PublicKeyHash identity = signer.publicKeyHash;
        return WriterData.getWriterData(identity, identity, network.mutable, network.dhtClient)
                .thenCompose(cwd -> getUserRoot().thenCompose(home -> {
                    WriterData wd = cwd.props.get();
                    return wd.directOwnedKeys(identity, network.dhtClient, crypto.hasher).thenCompose(direct -> {
                        Set<PublicKeyHash> missing = new HashSet<>(direct);
                        wd.namedOwnedKeys.values().forEach(p -> missing.add(p.ownedKey));
                        missing.remove(home.writer());
                        missing.removeAll(ownedSigners.keySet());
                        if (missing.isEmpty() || ! legacyAccount)
                            return Futures.of(missing);
                        // a password change leaves these behind
                        return abandonedIdentities(wd, missing).thenApply(abandoned -> {
                            missing.removeAll(abandoned);
                            return missing;
                        });
                    });
                }));
    }

    /** Those of the keys our identity owns that are new identities a password change made for a legacy account and
     *  never got to, as it was interrupted: their secret keys are lost. One has no writer data yet, or an identity's,
     *  which names a login algorithm. It owns nothing our identity doesn't, so the next change leaves it behind.
     */
    private CompletableFuture<Set<PublicKeyHash>> abandonedIdentities(WriterData wd, Set<PublicKeyHash> unknown) {
        return abandonedIdentities(wd, unknown, false);
    }

    /** @param stored whether only an identity whose data was stored counts, as a replacement of ours stores it before
     *               it can be dropped, unlike a legacy password change */
    private CompletableFuture<Set<PublicKeyHash>> abandonedIdentities(WriterData wd, Set<PublicKeyHash> unknown, boolean stored) {
        Set<PublicKeyHash> named = wd.namedOwnedKeys.values().stream().map(p -> p.ownedKey).collect(Collectors.toSet());
        return network.coreNode.getChain(username).thenCompose(chain -> {
            Set<PublicKeyHash> inChain = chain.stream().map(link -> link.owner).collect(Collectors.toSet());
            List<PublicKeyHash> candidates = unknown.stream()
                    .filter(k -> ! named.contains(k) && ! inChain.contains(k))
                    .collect(Collectors.toList());
            return abandonedIdentities(candidates, stored);
        });
    }

    private CompletableFuture<Set<PublicKeyHash>> abandonedIdentities(List<PublicKeyHash> candidates, boolean stored) {
        PublicKeyHash identity = signer.publicKeyHash;
        return Futures.combineAllInOrder(candidates.stream()
                        .map(k -> getWriterDataIfPresent(network.dhtClient, network.mutable, identity, k)
                                .thenApply(cwd -> cwd.flatMap(c -> c.props).map(props -> props.generationAlgorithm.isPresent()).orElse(! stored)))
                        .collect(Collectors.toList()))
                .thenApply(abandoned -> IntStream.range(0, candidates.size())
                        .filter(abandoned::get)
                        .mapToObj(candidates::get)
                        .collect(Collectors.toSet()));
    }

    private CompletableFuture<Boolean> canMoveOwnedKeys() {
        PublicKeyHash identity = signer.publicKeyHash;
        return WriterData.getWriterData(identity, identity, network.mutable, network.dhtClient)
                .thenCompose(cwd -> getUserRoot().thenCompose(home -> {
                    WriterData wd = cwd.props.get();
                    if (! wd.namedOwnedKeys.isEmpty())
                        return Futures.of(false);
                    // an identity a replacement stored and then dropped, as it found our entry points changed, is left
                    // behind
                    return wd.directOwnedKeys(identity, network.dhtClient, crypto.hasher).thenCompose(owned -> {
                        Set<PublicKeyHash> others = owned.stream()
                                .filter(k -> ! k.equals(home.writer()))
                                .collect(Collectors.toSet());
                        if (others.isEmpty())
                            return Futures.of(true);
                        return abandonedIdentities(wd, others, true).thenApply(abandoned -> abandoned.containsAll(others));
                    });
                }));
    }

    /** Why this sign-in couldn't move the account to post-quantum keys, when the user can do something about it. */
    @JsMethod
    public String identityUpgradeProblem() {
        return identityUpgradeProblem.orElse("");
    }

    private static boolean needsServerApproval(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause())
            if (c.getMessage() != null && c.getMessage().replace("+", " ").contains("needs the approval of its home server"))
                return true;
        return false;
    }

    private CompletableFuture<Boolean> rotateIdentityChecked(String password,
                                                             Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                             Consumer<String> progressCallback) {
        return rotateIdentityChecked(password, mfa, progressCallback, Collections.emptyMap());
    }

    private CompletableFuture<Boolean> rotateIdentityChecked(String password,
                                                             Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                             Consumer<String> progressCallback,
                                                             Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> ownedSigners) {
        progressCallback.accept(UPGRADING_MESSAGE);
        CompletableFuture<SecretGenerationAlgorithm> begun = WriterData.getWriterData(signer.publicKeyHash, signer.publicKeyHash, network.mutable, network.dhtClient)
                .thenApply(cwd -> cwd.props.flatMap(wd -> wd.generationAlgorithm)
                        .orElseThrow(() -> new IllegalStateException("No login algorithm specified in user data!")));
        return begun.thenCompose(algorithm -> UserUtil.generateUser(username, password, crypto, algorithm))
                .thenCompose(credentials -> {
                    SymmetricKey loginRoot = credentials.getRoot();
                    PublicSigningKey loginPub = credentials.getUser().publicSigningKey;
                    SecretSigningKey loginSecret = credentials.getUser().secretSigningKey;
                    return getLoginData(username, loginPub, loginSecret, loginRoot, mfa, false, false, network)
                            .thenCompose(login -> startRotation(login, loginRoot, loginPub, loginSecret, mfa))
                            .thenCompose(started -> {
                                if (started.isEmpty())
                                    return Futures.of(false);
                                UserStaticData stored = started.get().left;
                                UserStaticData.EntryPoints entries = started.get().right;
                                SigningPrivateKeyAndPublicHash oldId = withHash(entries.previousIdentity.get());
                                SigningPrivateKeyAndPublicHash newId = withHash(entries.identity.get());
                                return network.coreNode.getChain(username).thenCompose(chain -> {
                                    UserPublicKeyLink tail = chain.get(chain.size() - 1);
                                    if (tail.owner.equals(newId.publicKeyHash))
                                        return finishRotation(stored, entries, loginRoot, loginPub, loginSecret, newId, mfa);
                                    if (! tail.owner.equals(oldId.publicKeyHash))
                                        throw new IllegalStateException("Our chain names neither our identity nor the one replacing it");
                                    return registerIdentity(oldId, newId, ownedSigners)
                                            .thenCompose(x -> requireStillRotatingTo(newId, loginRoot, loginPub, loginSecret, mfa))
                                            .thenCompose(x -> UserPublicKeyLink.createChain(oldId, newId, username,
                                                    LocalDate.now().plusMonths(2), tail.claim.storageProviders))
                                            .thenCompose(claimChain -> rotationApproval(newId.publicKeyHash, new SigningKeyPair(loginPub, loginSecret), mfa)
                                                    .thenCompose(approval -> updateChainWithRetry(username, claimChain, approval, crypto.hasher, network, x -> {})))
                                            .thenCompose(updated -> {
                                                if (! updated)
                                                    throw new IllegalStateException("Couldn't register our new identity");
                                                return begun.thenCompose(algorithm -> keepPasswordChange(oldId, newId, algorithm))
                                                        .thenCompose(x -> finishRotation(stored, entries, loginRoot, loginPub, loginSecret, newId, mfa));
                                            });
                                });
                            });
                });
    }

    /** Our entry points must still hold the identity we are about to put in our chain. Another device's login write
     *  that didn't make itself conditional on what it read, as an older client's doesn't, may have replaced them since
     *  we stored it, and a chain naming a key that only our memory holds would lock us out.
     */
    private CompletableFuture<Boolean> requireStillRotatingTo(SigningPrivateKeyAndPublicHash newId,
                                                              SymmetricKey loginRoot,
                                                              PublicSigningKey loginPub,
                                                              SecretSigningKey loginSecret,
                                                              Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa) {
        return getLoginData(username, loginPub, loginSecret, loginRoot, mfa, false, false, network).thenApply(login -> {
            UserStaticData.EntryPoints entries = login.right;
            if (entries.previousIdentity.isEmpty() || entries.identity.isEmpty()
                    || ! ContentAddressedStorage.hashKey(entries.identity.get().publicSigningKey).equals(newId.publicKeyHash))
                throw new IllegalStateException("Our entry points changed as we replaced our identity");
            return true;
        });
    }

    /** A session signing as our old identity can change our password until our chain names the new one. That puts the
     *  new login algorithm in the old identity's data, after we copied it to the new one's: copy it again, or a login
     *  would derive its key with the algorithm we began with, which matches neither password.
     */
    private CompletableFuture<Boolean> keepPasswordChange(SigningPrivateKeyAndPublicHash oldId,
                                                          SigningPrivateKeyAndPublicHash newId,
                                                          SecretGenerationAlgorithm begun) {
        return WriterData.getWriterData(oldId.publicKeyHash, oldId.publicKeyHash, network.mutable, network.dhtClient).thenCompose(old -> {
            Optional<SecretGenerationAlgorithm> now = old.props.flatMap(wd -> wd.generationAlgorithm);
            if (now.isEmpty() || sameAlgorithm(now.get(), begun))
                return Futures.of(true);
            LOG.info("Our password changed as we replaced our identity, so our new identity takes its login algorithm");
            return writeSynchronizer.applyUpdate(newId.publicKeyHash, newId, (wd, tid) -> Futures.of(
                            wd.generationAlgorithm.isPresent() && sameAlgorithm(wd.generationAlgorithm.get(), now.get()) ?
                                    wd :
                                    wd.withAlgorithm(now.get())))
                    .thenApply(v -> true);
        });
    }

    /** Store a new identity beside ours, or take the one another device stored first. Two devices starting at once
     *  would otherwise each store their own, and one could put a key in our chain that the other's write erased.
     *
     * @return empty if our home server can't make the write conditional, so we mustn't start
     */
    private CompletableFuture<Optional<Pair<UserStaticData, UserStaticData.EntryPoints>>> startRotation(Pair<UserStaticData, UserStaticData.EntryPoints> login,
                                                                                  SymmetricKey loginRoot,
                                                                                  PublicSigningKey loginPub,
                                                                                  SecretSigningKey loginSecret,
                                                                                  Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa) {
        UserStaticData.EntryPoints current = login.right;
        if (current.previousIdentity.isPresent())
            return Futures.of(Optional.of(login));
        return homeChecksLoginWrites(login.left, loginPub).thenCompose(checks -> {
            if (! checks) {
                LOG.info("Not replacing the identity of " + username + ", as our home server can't make a login write conditional");
                return Futures.of(Optional.empty());
            }
            UserStaticData.EntryPoints started = current.rotatingTo(SigningKeyPair.randomSlhdsa(crypto.random, crypto.slhdsa));
            LoginData write = new LoginData(username, new UserStaticData(started, loginRoot), loginPub, Optional.empty(), Optional.of(login.left));
            return network.account.setLoginData(write, signer, false).thenCompose(set -> set ?
                    Futures.of(Optional.of(new Pair<>(write.entryPoints, started))) :
                    getLoginData(username, loginPub, loginSecret, loginRoot, mfa, false, false, network).thenApply(again -> {
                        if (again.right.previousIdentity.isEmpty())
                            throw new IllegalStateException("Our entry points changed as we started replacing our identity");
                        return Optional.of(again);
                    }));
        });
    }

    /** Drop the previous identity from our entry points, if they are still the ones we began from. A device that
     *  stalled here would otherwise put them back over a password change made since on another, with the old
     *  password's login key, and neither password would log in.
     */
    private CompletableFuture<Boolean> finishRotation(UserStaticData stored,
                                                      UserStaticData.EntryPoints entries,
                                                      SymmetricKey loginRoot,
                                                      PublicSigningKey loginPub,
                                                      SecretSigningKey loginSecret,
                                                      SigningPrivateKeyAndPublicHash newId,
                                                      Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa) {
        LoginData write = new LoginData(username, new UserStaticData(entries.rotated(), loginRoot), loginPub, Optional.empty(), Optional.of(stored));
        return network.account.setLoginData(write, newId, false).thenCompose(set -> set ?
                Futures.of(true) :
                // another device finished it, or the password changed and our login key is no longer the reader
                getLoginData(username, loginPub, loginSecret, loginRoot, mfa, false, false, network).thenApply(again -> {
                    if (again.right.previousIdentity.isPresent() || again.right.identity.isEmpty()
                            || ! again.right.identity.get().publicSigningKey.equals(entries.identity.get().publicSigningKey))
                        throw new IllegalStateException("Our entry points changed as we replaced our identity");
                    return true;
                }));
    }

    /** Whether our home server refuses a login write whose condition doesn't hold. An older one ignores the condition
     *  and rewrites the entry points it holds.
     */
    private CompletableFuture<Boolean> homeChecksLoginWrites(UserStaticData stored, PublicSigningKey loginPub) {
        UserStaticData never = new UserStaticData(Collections.emptyList(), SymmetricKey.random(), Optional.empty(), Optional.empty());
        LoginData probe = new LoginData(username, stored, loginPub, Optional.empty(), Optional.of(never));
        return network.account.setLoginData(probe, signer, false).thenApply(written -> ! written);
    }

    private static SigningPrivateKeyAndPublicHash withHash(SigningKeyPair pair) {
        return new SigningPrivateKeyAndPublicHash(ContentAddressedStorage.hashKey(pair.publicSigningKey), pair.secretSigningKey);
    }

    private CompletableFuture<Boolean> setEntryPoints(UserStaticData.EntryPoints entries,
                                                      SymmetricKey loginRoot,
                                                      PublicSigningKey loginPub,
                                                      SigningPrivateKeyAndPublicHash identity) {
        return network.account.setLoginData(new LoginData(username, new UserStaticData(entries, loginRoot), loginPub, Optional.empty()), identity, false)
                .thenApply(set -> {
                    if (! set)
                        throw new IllegalStateException("Couldn't store our entry points");
                    return true;
                });
    }

    /** Give the new identity the old one's WriterData, with the keys the old one owns proved again as the new one's.
     *  The new identity is owned by the old until the chain names it, so the server takes its writes as ours.
     */
    private CompletableFuture<Snapshot> registerIdentity(SigningPrivateKeyAndPublicHash oldId,
                                                         SigningPrivateKeyAndPublicHash newId,
                                                         Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> ownedSigners) {
        PublicKeyHash oldHash = oldId.publicKeyHash, newHash = newId.publicKeyHash;
        // links handed out name the old identity, whose contacts find the new one through our chain
        return friendLinkBundlesSignedBy(newId).thenCompose(linkBundles -> getUserRoot().thenCompose(home -> {
            Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> signers = new HashMap<>(ownedSigners);
            signers.put(home.writer(), home.signingPair());
            Function<PublicKeyHash, CompletableFuture<OwnerProof>> reprove = owned -> {
                SigningPrivateKeyAndPublicHash ownedSigner = signers.get(owned);
                if (ownedSigner == null)
                    return Futures.errored(new IllegalStateException("Can't give our new identity the key " + owned));
                return OwnerProof.build(ownedSigner, newHash);
            };
            // What the new identity has as we begin: nothing, or the copy an earlier try of ours made. Another
            // device may finish this rotation while we are part way, and go on to use the new identity, whose
            // data is then no longer ours to replace with a copy of the old one's.
            return getWriterDataIfPresent(network.dhtClient, network.mutable, oldHash, newHash).thenCompose(atStart -> {
                Optional<byte[]> seen = atStart.flatMap(c -> c.props).map(WriterData::serialize);
                if (atStart.isEmpty())
                    writeSynchronizer.putEmpty(oldHash, newHash);
                return OwnerProof.build(newId, oldHash)
                        .thenCompose(proof -> writeSynchronizer.applyUpdate(oldHash, oldId, (wd, tid) -> wd.directOwnedKeys(oldHash, network.dhtClient, crypto.hasher)
                                .thenCompose(owned -> owned.contains(newHash) ?
                                        Futures.of(wd) :
                                        wd.addOwnedKey(oldHash, oldId, proof, network.dhtClient, crypto.hasher))))
                        .thenCompose(v -> {
                            WriterData old = v.get(oldHash).props.get();
                            return old.directOwnedKeys(oldHash, network.dhtClient, crypto.hasher)
                                    .thenCompose(owned -> abandonedIdentities(old, owned.stream()
                                            .filter(k -> ! k.equals(newHash) && ! signers.containsKey(k))
                                            .collect(Collectors.toSet()), true))
                                    .thenCompose(abandoned -> Futures.reduceAll(old.namedOwnedKeys.entrySet(), new TreeMap<String, OwnerProof>(),
                                            (acc, e) -> reprove.apply(e.getValue().ownedKey).thenApply(p -> {
                                                acc.put(e.getKey(), p);
                                                return acc;
                                            }),
                                            (a, b) -> b)
                                    .thenCompose(named -> writeSynchronizer.applyUpdate(oldHash, newId, (current, tid) -> {
                                        // an identity's data names its login algorithm, which the empty one we began from doesn't
                                        boolean asWeBegan = seen.isPresent() ?
                                                Arrays.equals(current.serialize(), seen.get()) :
                                                current.generationAlgorithm.isEmpty();
                                        if (! asWeBegan)
                                            return Futures.of(current);
                                        return OwnedKeyChamp.createEmpty(oldHash, newId, network.dhtClient, crypto.hasher, tid)
                                                .thenCompose(ownedRoot -> {
                                                    WriterData base = new WriterData(newHash, old.generationAlgorithm, old.publicData,
                                                            old.followRequestReceiver, Optional.of(ownedRoot), named, Optional.empty(),
                                                            old.tree, old.secretLinks, Optional.empty(), Optional.empty());
                                                    return Futures.reduceAll(linkBundles, base,
                                                                    (wd, bundle) -> wd.putFriendLink(oldHash, newId, bundle, mirrorBat, tid, network.dhtClient, crypto.hasher),
                                                                    (a, b) -> b)
                                                            .thenCompose(withLinks -> old.getOwnedKeyChamp(oldHash, network.dhtClient, crypto.hasher)
                                                                    .thenApply(champ -> new Pair<>(withLinks, champ)))
                                                            .thenCompose(start -> start.right.applyToAllMappings(oldHash, start.left,
                                                                    (nwd, p) -> p.left.equals(newHash) || abandoned.contains(p.left) ?
                                                                            Futures.of(nwd) :
                                                                            reprove.apply(p.left).thenCompose(proof ->
                                                                                    nwd.addOwnedKey(oldHash, newId, proof, network.dhtClient, crypto.hasher)),
                                                                    network.dhtClient));
                                                });
                                    })));
                        });
            });
        }));
    }

    /** Whether our home has moved to a hybrid writer, but the move isn't finished: we reach it through the link its
     *  old writer holds
     */
    public CompletableFuture<Boolean> isMovingToHybridWriters() {
        Optional<EntryPoint> entry = homeEntryPoint();
        if (entry.isEmpty() || ! entry.get().pointer.writer.isEd25519())
            return Futures.of(false);
        return getUserRoot().thenApply(home -> ! home.writer().isEd25519());
    }

    private Optional<EntryPoint> homeEntryPoint() {
        TrieNode home = entrie.getChildNode(username);
        return home == null ? Optional.empty() : home.getValue();
    }

    /** Move each writing space nested in our home to a new hybrid writer, send shares and links again and republish
     *  with the new caps, then point our entry point at the new home. Each step can be redone, and the entry point
     *  goes last, so a login that stops part way is finished by the next.
     */
    public CompletableFuture<Boolean> finishMoveToHybridWriters(String password,
                                                               Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                               Consumer<String> progressCallback) {
        // Not every client can make hybrid keys, so one with hybrid writers off can't be made to finish with them.
        // With its own it would move the nested spaces to Ed25519 writers, which nothing moves again
        if (! SigningKeyPair.HYBRID_WRITERS) {
            LOG.info("Leaving the move to hybrid writers half done, for a client with hybrid writers on to finish");
            return Futures.of(false);
        }
        progressCallback.accept(UPGRADING_MESSAGE);
        PublicKeyHash owner = signer.publicKeyHash;
        Map<String, Optional<Set<AbsoluteCapability>>> sent = new HashMap<>();
        List<String> unsent = new ArrayList<>();
        return getUserRoot().thenCompose(home -> getWriterQuotas(owner)
                .thenCompose(quotas -> sharedSpaces(home.version)
                        .thenCompose(shared -> switchNestedSpaces(home, quotas, shared)))
                .thenCompose(x -> writeSynchronizer.applyComplexUpdate(owner, home.signingPair(),
                        (s, c) -> sharedWithCache.getAllShares(username, s)
                                .thenCompose(shares -> Futures.reduceAll(shares.entrySet(), s,
                                                (v, e) -> reshareAfterMove(e.getKey(), e.getValue(), sent, unsent, v, c),
                                                (a, b) -> b)
                                        .thenCompose(s2 -> Futures.reduceAll(linksByLabel(shares).values(), s2,
                                                (v, link) -> orNote(unsent, "secret link to " + link.left, v,
                                                        () -> linkAgain(link.left, link.right, v, c)),
                                                (a, b) -> b)))))
                .thenCompose(x -> republish())
                // the entry point is what ends the move, so with anything unsent it stays for the next login to retry
                .thenCompose(x -> ! unsent.isEmpty() ?
                        Futures.errored(new IllegalStateException("Couldn't send again the " + String.join(", the ", unsent))) :
                        replaceHomeEntryPoint(password, mfa,
                                (WritableAbsoluteCapability) homeEntryPoint().get().pointer, home.writableFilePointer())));
    }

    /** Switch the Ed25519 writing spaces nested in a space to hybrid writers, top down, including those nested in
     *  spaces that are hybrid already
     */
    private CompletableFuture<Boolean> switchNestedSpaces(FileWrapper space,
                                                         Map<PublicKeyHash, Long> quotas,
                                                         Map<PublicKeyHash, FileWrapper.MovedSubtree> shared) {
        return nestedSpaces(space.getPointer().capability, space.version, shared)
                .thenCompose(walk -> switchNestedSpaces(space, walk.found, quotas, shared));
    }

    private CompletableFuture<Boolean> switchNestedSpaces(FileWrapper space,
                                                         FileWrapper.MovedSubtree found,
                                                         Map<PublicKeyHash, Long> quotas,
                                                         Map<PublicKeyHash, FileWrapper.MovedSubtree> shared) {
        return Futures.reduceAll(IntStream.range(0, found.nestedWritingSpaces.size())
                        .mapToObj(i -> new NestedSpace(found.nestedWritingSpaces.get(i), found.nestedHolders.get(i), space.signingPair()))
                        .collect(Collectors.toList()), true,
                (b, n) -> getSpace(n.cap).thenCompose(nested -> {
                    if (nested.isEmpty() || ! nested.get().isWritable())
                        return Futures.of(b);
                    if (! n.cap.writer.isEd25519())
                        return switchNestedSpaces(nested.get(), quotas, shared);
                    // found once, before it moves, as the move takes along the spaces in it that its writer owns, and
                    // the spaces in it are then moved from what was found
                    return Futures.asyncExceptionally(() -> nestedSpaces(n.cap, nested.get().version, shared).thenApply(Optional::of),
                            t -> leftIfInvalid(n.cap.writer, t, Optional.<Walk>empty())).thenCompose(walk -> {
                        if (walk.isEmpty())
                            return Futures.of(b);
                        AtomicReference<Walk> walked = new AtomicReference<>(walk.get());
                        return switchSpace(nested.get(), n.holderSigner, Optional.of(n), Collections.emptyList(), walked, quotas)
                                .thenCompose(this::getSpace)
                                .thenCompose(moved -> switchNestedSpaces(moved.orElseThrow(() ->
                                        new IllegalStateException("Couldn't read a writing space after moving it")), walked.get().found, quotas, shared));
                    });
                }),
                (a, b) -> a && b);
    }

    /** The writing spaces nested in a space, as the shared ones in it, or a walk of its tree, found them. A walk for
     *  only those its writer owns stops once it has found them all, so may not find every space in it.
     */
    private static class Walk {
        final Optional<Multihash> tree;
        final FileWrapper.MovedSubtree found;
        final boolean onlyOwned;

        Walk(Optional<Multihash> tree, FileWrapper.MovedSubtree found, boolean onlyOwned) {
            this.tree = tree;
            this.found = found;
            this.onlyOwned = onlyOwned;
        }
    }

    /** A walk of a space's tree, which, given the writers its writer owns, stops once it has found a writable cap to
     *  a space of each, as moving the space needs
     */
    private CompletableFuture<Walk> walk(AbsoluteCapability space, Snapshot at, Optional<Set<PublicKeyHash>> owned) {
        return at.withWriter(space.owner, space.writer, network)
                .thenCompose(v -> FileWrapper.findNestedWritingSpaces(space, network, new FileWrapper.MovedSubtree(),
                                found -> owned.isPresent() && hasEach(found, owned.get()), v)
                        .thenApply(found -> new Walk(v.get(space.writer).props.flatMap(wd -> wd.tree), found, owned.isPresent())));
    }

    /** Whether a writable cap to a space of each of the given writers has been found */
    private static boolean hasEach(FileWrapper.MovedSubtree found, Set<PublicKeyHash> writers) {
        return found.nestedWritingSpaces.stream()
                .filter(n -> n.wBaseKey.isPresent())
                .map(n -> n.writer)
                .collect(Collectors.toSet())
                .containsAll(writers);
    }

    /** The writing spaces nested in a space, for moving it, which needs one of each writer its writer owns: those
     *  shared from it, if they include them all, as sharing for writing is what makes a nested space, or else a walk
     *  of its tree, e.g. once a write share has been revoked, which leaves the folder a space of its own, owned by the
     *  same writer, but no longer shared.
     */
    private CompletableFuture<Walk> nestedSpaces(AbsoluteCapability space,
                                                 Snapshot at,
                                                 Set<PublicKeyHash> owned,
                                                 Map<PublicKeyHash, FileWrapper.MovedSubtree> shared,
                                                 boolean onlyOwned) {
        FileWrapper.MovedSubtree inSpace = shared.getOrDefault(space.writer, new FileWrapper.MovedSubtree());
        if (! hasEach(inSpace, owned))
            return walk(space, at, onlyOwned ? Optional.of(owned) : Optional.empty());
        return at.withWriter(space.owner, space.writer, network)
                .thenApply(v -> new Walk(v.get(space.writer).props.flatMap(wd -> wd.tree), inSpace, onlyOwned));
    }

    /** The same in the second step of the move, where a walk is in full, as the move goes on to each space found */
    private CompletableFuture<Walk> nestedSpaces(AbsoluteCapability space,
                                                 Snapshot at,
                                                 Map<PublicKeyHash, FileWrapper.MovedSubtree> shared) {
        return at.withWriter(space.owner, space.writer, network)
                .thenCompose(v -> v.get(space.writer).props.get().directOwnedKeys(space.owner, network.dhtClient, crypto.hasher)
                        .thenCompose(owned -> withoutRetired(space, owned, shared))
                        .thenCompose(owned -> nestedSpaces(space, v, owned, shared, false)));
    }

    /** The writers a space's writer owns, less those it took over when their spaces moved to it, which have no space
     *  of their own to find. Each of those names the space's writer as its successor, so only the writers the shared
     *  ones don't account for are read.
     */
    private CompletableFuture<Set<PublicKeyHash>> withoutRetired(AbsoluteCapability space,
                                                                 Set<PublicKeyHash> owned,
                                                                 Map<PublicKeyHash, FileWrapper.MovedSubtree> shared) {
        Set<PublicKeyHash> listed = shared.getOrDefault(space.writer, new FileWrapper.MovedSubtree()).nestedWritingSpaces.stream()
                .filter(n -> n.wBaseKey.isPresent())
                .map(n -> n.writer)
                .collect(Collectors.toSet());
        return Futures.reduceAll(owned.stream().filter(w -> ! listed.contains(w)).collect(Collectors.toList()),
                new HashSet<>(owned),
                (left, w) -> getWriterDataIfPresent(network.dhtClient, network.mutable, space.owner, w)
                        .thenApply(wd -> {
                            if (wd.flatMap(d -> d.props).flatMap(d -> d.successor).equals(Optional.of(space.writer)))
                                left.remove(w);
                            return left;
                        })
                        // one that can't be read is kept, so the space is walked, rather than this space judged by it
                        .exceptionally(t -> left),
                (a, b) -> b);
    }

    /** The writing spaces nested in ours that are shared for writing or through a writable link, by the writer of
     *  the space whose directory, or link, holds each, as the shared with cache lists them. One whose record can't be
     *  read, or whose path no longer leads to a writing space of its own, is left out.
     */
    private CompletableFuture<Map<PublicKeyHash, FileWrapper.MovedSubtree>> sharedSpaces(Snapshot at) {
        Map<PublicKeyHash, FileWrapper.MovedSubtree> res = new HashMap<>();
        return Futures.asyncExceptionally(() -> sharedWithCache.getAllShares(username, at).thenApply(UserContext::writeSharedOrLinkedPaths),
                        t -> Futures.of(Collections.<Path>emptyList()))
                .thenCompose(paths -> Futures.reduceAll(paths, res,
                        (acc, path) -> Futures.asyncExceptionally(() -> getByPath(path.getParent().toString(), at)
                                        .thenCompose(dir -> dir.isEmpty() ?
                                                Futures.of(acc) :
                                                dir.get().getChild(path.getFileName().toString(), crypto.hasher, network)
                                                        .thenApply(file -> {
                                                            file.ifPresent(f -> addIfNested(acc, dir.get(), f));
                                                            return acc;
                                                        })),
                                t -> Futures.of(acc)),
                        (a, b) -> b));
    }

    /** Note a file as nested in the space holding it, if it is a writing space of its own */
    private static void addIfNested(Map<PublicKeyHash, FileWrapper.MovedSubtree> spaces, FileWrapper dir, FileWrapper file) {
        AbsoluteCapability cap = file.getPointer().capability;
        AbsoluteCapability holder = file.isLink() ? file.getLinkPointer().capability : dir.getPointer().capability;
        if (cap.writer.equals(holder.writer))
            return;
        FileWrapper.MovedSubtree in = spaces.computeIfAbsent(holder.writer, w -> new FileWrapper.MovedSubtree());
        if (in.nestedWritingSpaces.stream().noneMatch(n -> n.writer.equals(cap.writer))) {
            in.nestedWritingSpaces.add(cap);
            in.nestedHolders.add(holder);
        }
    }

    /** A writing space found in its holder, by its cap. Unlike NetworkAccess.getFile, a read that fails is an
     *  error, and so is a pointer that isn't there, which a cache answering for a server it couldn't reach can
     *  return: either way the space is left for the next login to move, whose walk doesn't find one deleted since.
     *  Empty if its root isn't there or doesn't decrypt.
     */
    private CompletableFuture<Optional<FileWrapper>> getSpace(AbsoluteCapability cap) {
        return network.synchronizer.readOnlyValue(cap.owner, cap.writer)
                .thenCompose(version -> ! version.contains(cap.writer) ?
                        Futures.<Optional<FileWrapper>>errored(new IllegalStateException("Couldn't read the pointer of the writing space of " + cap.writer)) :
                        network.getFile(version, cap, Optional.empty(), username));
    }

    /** Move a writing space to a new hybrid writer in one atomic commit to the writers involved: the new writer is
     *  owned by the given one and takes the old writer's champ, the space's root is rewritten with its new signer
     *  link, its holder points at it, and the old writer's champ is replaced by a link to it in place of its root
     *  (and of any of the given directories in it), and the spaces the old writer owned become the new one's.
     *  Old caps to the space still lead to it. The old writer's updates follow from the version the new writer was
     *  built from, so a concurrent write to it makes the commit fail and the move is tried again, rather than losing
     *  the write. A space that has moved already is left alone.
     *
     * @return the new cap of the space
     */
    private CompletableFuture<WritableAbsoluteCapability> switchSpace(FileWrapper space,
                                                                      SigningPrivateKeyAndPublicHash parent,
                                                                      Optional<NestedSpace> from,
                                                                      List<WritableAbsoluteCapability> alsoLinked,
                                                                      AtomicReference<Walk> walked,
                                                                      Map<PublicKeyHash, Long> quotas) {
        PublicKeyHash owner = signer.publicKeyHash;
        // The new writer is created in a commit of its own first, once for all the attempts. A server without bulk
        // commits takes its owner's update before the writer exists, which mustn't yet point the holder at it
        return writeSynchronizer.applyComplexComputation(owner, parent,
                        (s, c) -> CryptreeNode.initAndAuthoriseSigner(owner, parent, SigningKeyPair.randomWriter(crypto), network, s, c)
                                .thenApply(p -> new Pair<>(new Snapshot(parent.publicKeyHash, p.left.get(parent.publicKeyHash)),
                                        new Pair<>(p.right, p.left.get(p.right)))))
                .thenCompose(made -> {
                    SigningPrivateKeyAndPublicHash newSigner = made.right.left;
                    CommittedWriterData empty = made.right.right;
                    return Futures.asyncExceptionally(
                            () -> switchSpace(space, parent, newSigner, empty, from, alsoLinked, walked, 5)
                                    .thenCompose(newCap -> newCap.writer.equals(newSigner.publicKeyHash) ?
                                            Futures.of(newCap) :
                                            removeUnusedWriter(parent, newSigner, empty, 3).thenApply(x -> newCap)),
                            t -> removeUnusedWriter(parent, newSigner, empty, 3).thenCompose(x -> Futures.errored(t)));
                })
                // once the move has landed, so that a failure here doesn't take the writer now in use for an unused one
                .thenCompose(newCap -> {
                    PublicKeyHash old = space.writer();
                    return ! quotas.containsKey(old) ?
                            Futures.of(newCap) :
                            network.spaceUsage.setWriterQuota(signer, newCap.writer, Optional.of(quotas.get(old)))
                                    .thenCompose(x -> network.spaceUsage.setWriterQuota(signer, old, Optional.empty())
                                            .exceptionally(t -> false))
                                    .thenApply(x -> newCap);
                });
    }

    /** Take back a new writer that no move used, as far as we can, so that moves that fail don't each leave one behind.
     *  Its pointer goes in the same commit, from the empty version it was created at, so that a writer whose move
     *  did land, unknown to us, is left as it is. Tried again if it fails, as its owner may be being written to.
     */
    private CompletableFuture<Boolean> removeUnusedWriter(SigningPrivateKeyAndPublicHash parent,
                                                          SigningPrivateKeyAndPublicHash unused,
                                                          CommittedWriterData empty,
                                                          int attempts) {
        PublicKeyHash owner = signer.publicKeyHash;
        return Futures.asyncExceptionally(
                () -> writeSynchronizer.applyComplexUpdate(owner, parent,
                                (s, c) -> IpfsTransaction.call(owner,
                                                tid -> c.commit(owner, unused, Optional.<WriterData>empty(), empty, tid), network.dhtClient)
                                        .thenCompose(x -> CryptreeNode.deAuthoriseSigner(owner, parent, unused.publicKeyHash, network, s, c)))
                        .thenApply(x -> true),
                t -> {
                    if (attempts > 1)
                        return removeUnusedWriter(parent, unused, empty, attempts - 1);
                    LOG.log(Level.INFO, "Couldn't remove the unused new writer " + unused.publicKeyHash, t);
                    return Futures.of(false);
                });
    }

    private CompletableFuture<WritableAbsoluteCapability> switchSpace(FileWrapper space,
                                                                      SigningPrivateKeyAndPublicHash parent,
                                                                      SigningPrivateKeyAndPublicHash newSigner,
                                                                      CommittedWriterData empty,
                                                                      Optional<NestedSpace> from,
                                                                      List<WritableAbsoluteCapability> alsoLinked,
                                                                      AtomicReference<Walk> walked,
                                                                      int attempts) {
        PublicKeyHash owner = signer.publicKeyHash;
        WritableAbsoluteCapability oldCap = space.writableFilePointer();
        SigningPrivateKeyAndPublicHash oldSigner = space.signingPair();
        // everything in one bulk commit, so none of it can land without the rest
        Optional<BufferedNetworkAccess> buffered = network instanceof BufferedNetworkAccess ?
                Optional.of((BufferedNetworkAccess) network) :
                Optional.empty();
        buffered.ifPresent(BufferedNetworkAccess::disableCommits);
        CompletableFuture<WritableAbsoluteCapability> switched = writeSynchronizer.applyComplexComputation(owner, parent,
                (s, c) -> s.withWriter(owner, oldCap.writer, network).thenCompose(v0 -> {
                    CommittedWriterData oldVersion = v0.get(oldCap.writer);
                    return network.getMetadata(oldVersion, oldCap).thenCompose(rootOpt -> {
                        CryptreeNode root = rootOpt.orElseThrow(() -> new IllegalStateException("Writing space root is missing"));
                        if (root.getProperties(root.getParentKey(oldCap.rBaseKey)).isLink)
                            return root.getDirectChildrenCapabilities(oldCap, v0, network)
                                    .thenApply(children -> new Pair<>(new Snapshot(parent.publicKeyHash, v0.get(parent.publicKeyHash)),
                                            (WritableAbsoluteCapability) children.iterator().next().cap));
                        return ownedSpaces(oldCap, oldSigner, walked, v0).thenCompose(nested -> IpfsTransaction.call(owner, tid -> {
                                    WritableAbsoluteCapability newCap = oldCap.withSigner(newSigner.publicKeyHash);
                                    // the cryptree is a content addressed champ, and nodes in one writing space name
                                    // their children without a writer, so the new writer takes the old one's as it is
                                    CryptreeNode newRoot = root.withWriterLink(oldCap.rBaseKey,
                                            SymmetricLinkToSigner.fromPair(oldCap.wBaseKey.get(), newSigner));
                                    if (from.isPresent())
                                        newRoot = newRoot.withParentLink(root.getParentKey(oldCap.rBaseKey),
                                                root.getParentCapability(oldCap.rBaseKey).get()
                                                        .withWritingKey(Optional.of(from.get().holderSigner.publicKeyHash)));
                                    CryptreeNode rewritten = newRoot;
                                    return c.commit(owner, newSigner, empty.props.get().withChamp(oldVersion.props.get().tree.get()), empty, tid)
                                            .thenApply(v0::mergeAndOverwriteWith)
                                            .thenCompose(v -> network.uploadChunk(v, c, rewritten, owner, oldCap.getMapKey(), newSigner, tid))
                                            .thenCompose(v -> from.isPresent() ?
                                                    pointHolderAt(from.get(), newCap, space.getFileProperties(), v, c) :
                                                    Futures.of(v))
                                            .thenCompose(v -> ownByItsSuccessor(parent, oldSigner, newSigner, v, c, tid))
                                            // while we hold the old signer, which is what can disown them
                                            .thenCompose(v -> reparentNestedWritingSpaces(nested, owner, oldSigner, newSigner, tid, v, c))
                                            // the old writer last, from the version the new one took
                                            .thenCompose(v -> retireInPlace(oldSigner, v.get(oldSigner), oldCap, newCap,
                                                    from.map(f -> f.holderSigner.publicKeyHash), alsoLinked, v, c, tid))
                                            // later steps change the other writers, so the lock keeps only its own
                                            .thenApply(v -> new Pair<>(new Snapshot(parent.publicKeyHash, v.get(parent.publicKeyHash)), newCap));
                                }, network.dhtClient));
                    });
                }))
                .thenApply(p -> p.right);
        return Futures.<WritableAbsoluteCapability>asyncExceptionally(() -> switched.thenApply(r -> {
                            buffered.ifPresent(BufferedNetworkAccess::enableCommits);
                            return r;
                        }),
                        t -> {
                            buffered.ifPresent(BufferedNetworkAccess::enableCommits);
                            if (attempts <= 1)
                                return Futures.errored(t);
                            // the old writer moved under us, so start again from where it is now
                            LOG.log(Level.INFO, "Retrying the move of " + oldCap.writer + " to a hybrid writer", t);
                            return switchSpace(space, parent, newSigner, empty, from, alsoLinked, walked, attempts - 1);
                        });
    }

    /** The writing spaces directly inside a space whose writer owns them. They go with the space to its new writer:
     *  a revoke takes a key away from the writer its holder is under, and would leave it owned, and so still able to
     *  write, under the old one, whose signer nothing holds once it is retired. They are found before the move,
     *  outside the old writer's commit, and by a walk at the version the move is built from only if that version's
     *  tree differs and its writer owns one not found, e.g. one made since.
     *  A read that couldn't fetch a space fails the move, to be tried again, as a space left behind stays there.
     */
    private CompletableFuture<List<AbsoluteCapability>> ownedSpaces(WritableAbsoluteCapability space,
                                                                   SigningPrivateKeyAndPublicHash spaceSigner,
                                                                   AtomicReference<Walk> walked,
                                                                   Snapshot at) {
        PublicKeyHash owner = space.owner;
        WriterData current = at.get(spaceSigner).props.get();
        return current.directOwnedKeys(owner, network.dhtClient, crypto.hasher).thenCompose(owned -> {
            if (owned.isEmpty())
                return Futures.of(Collections.<AbsoluteCapability>emptyList());
            Walk last = walked.get();
            boolean stale = ! last.tree.equals(current.tree) && ! last.found.nestedWritingSpaces.stream()
                    .map(n -> n.writer)
                    .collect(Collectors.toSet())
                    .containsAll(owned);
            return (stale ? walk(space, at, last.onlyOwned ? Optional.of(owned) : Optional.empty()).thenApply(w -> {
                        walked.set(w);
                        return w;
                    }) : Futures.of(last))
                    .thenCompose(walk -> Futures.reduceAll(walk.found.nestedWritingSpaces.stream()
                                    .filter(n -> owned.contains(n.writer) && n.wBaseKey.isPresent())
                                    .collect(Collectors.toList()), new ArrayList<AbsoluteCapability>(),
                            (res, n) -> movesWithItsHolder(n, spaceSigner, at).thenApply(moves -> {
                                if (moves)
                                    res.add(n);
                                else
                                    LOG.warning("Leaving the writing space of " + n.writer + " under the old writer of the one it is in");
                                return res;
                            }),
                            (x, y) -> y));
        });
    }

    /** Whether a nested writing space's root has what re-owning it needs: a link to its parent, and its own signer.
     *  With no signer in its root it would be rewritten under ours. Those who can write the space can write its root
     *  without these, or write one that isn't valid at all, which leaves it where it is rather than stopping the
     *  space around it moving, as does deleting its root. As the space is linked in the tree and owned, a pointer that
     *  isn't there is a read that failed, e.g. one a cache answered for a server it couldn't reach, so it fails the
     *  move.
     */
    private CompletableFuture<Boolean> movesWithItsHolder(AbsoluteCapability cap, SigningPrivateKeyAndPublicHash holder, Snapshot at) {
        return Futures.asyncExceptionally(() -> at.withWriter(cap.owner, cap.writer, network)
                        .thenCompose(v -> ! v.contains(cap.writer) ?
                                Futures.<Optional<CryptreeNode>>errored(new IllegalStateException("Couldn't read the pointer of the writing space of " + cap.writer)) :
                                network.getMetadata(v.get(cap.writer), cap))
                        .thenApply(root -> {
                            if (root.isEmpty())
                                return false;
                            try {
                                return root.get().getParentCapability(cap.rBaseKey).isPresent() &&
                                        root.get().getSigner(cap.rBaseKey, cap.wBaseKey.get(), Optional.of(holder)).publicKeyHash.equals(cap.writer);
                            } catch (RuntimeException broken) {
                                return false;
                            }
                        }),
                t -> leftIfInvalid(cap.writer, t, false));
    }

    /** What a failed read of a writing space nested in one that is moving comes to. If what was fetched isn't valid,
     *  the space is left where it is, and the move goes on without it: the server holds a block of it but refuses
     *  it for the space's access token, or a block isn't the CHAMP or cryptree node it should be. Otherwise the
     *  read fails the move, to be tried again at the next login, so that no space is left behind for good by an
     *  error that passes, such as a server that can't be reached or is busy.
     */
    private static <T> CompletableFuture<T> leftIfInvalid(PublicKeyHash writer, Throwable t, T left) {
        Throwable cause = Exceptions.getRootCause(t);
        String message = Optional.ofNullable(cause.getMessage()).orElse("");
        // thrown in parsing what was fetched, or the server's refusal, which each client words a little differently.
        // An unknown cryptree version isn't: a newer client may have written it, and can move it
        boolean invalid = cause instanceof NullPointerException || cause instanceof ClassCastException
                || cause instanceof IndexOutOfBoundsException || message.startsWith("Invalid cbor")
                || message.startsWith("Incorrect cbor") || message.contains("Unauthorised");
        if (! invalid)
            return Futures.errored(t);
        LOG.warning("Leaving the writing space of " + writer + " where it is, as what was read of it isn't valid");
        return Futures.of(left);
    }

    /** Hand the writer a space left behind from the space's holder to the writer the space moved to. It then goes
     *  wherever that writer is moved, and is taken away with it, as by a revoke of write access: those the space was
     *  shared with hold its key, and with it could go on writing what old caps to the space lead to. For the home, the
     *  identity keeps owning only the home's writer, which is the one key a legacy account's password change re-owns.
     */
    private CompletableFuture<Snapshot> ownByItsSuccessor(SigningPrivateKeyAndPublicHash parent,
                                                         SigningPrivateKeyAndPublicHash retired,
                                                         SigningPrivateKeyAndPublicHash successor,
                                                         Snapshot in,
                                                         Committer c,
                                                         TransactionId tid) {
        PublicKeyHash owner = signer.publicKeyHash;
        CommittedWriterData current = in.get(successor);
        return OwnerProof.build(retired, successor.publicKeyHash)
                .thenCompose(proof -> current.props.get().addOwnedKeyAndCommit(owner, successor, proof,
                        current.hash, current.sequence, network, c, tid))
                .thenApply(in::mergeAndOverwriteWith)
                .thenCompose(v -> CryptreeNode.deAuthoriseSigner(owner, parent, retired.publicKeyHash, network, v, c));
    }

    /** Replace an old writer's champ with links, under its old keys, to where its space's root, and the given
     *  directories in it, now are. Everything else it owns stays, as it was.
     */
    private CompletableFuture<Snapshot> retireInPlace(SigningPrivateKeyAndPublicHash oldSigner,
                                                      CommittedWriterData oldVersion,
                                                      WritableAbsoluteCapability oldRoot,
                                                      WritableAbsoluteCapability newRoot,
                                                      Optional<PublicKeyHash> rootParentWriter,
                                                      List<WritableAbsoluteCapability> alsoLinked,
                                                      Snapshot in,
                                                      Committer c,
                                                      TransactionId tid) {
        PublicKeyHash owner = signer.publicKeyHash;
        return Futures.combineAllInOrder(alsoLinked.stream()
                        .map(cap -> network.getMetadata(oldVersion, cap).thenCompose(node -> linkInPlaceOf(node.get(), cap,
                                cap.withSigner(newRoot.writer), Optional.of(newRoot.writer))))
                        .collect(Collectors.toList()))
                .thenCompose(others -> network.getMetadata(oldVersion, oldRoot)
                        .thenCompose(root -> linkInPlaceOf(root.get(), oldRoot, newRoot, rootParentWriter))
                        .thenCompose(rootLink -> {
                            WriterData was = oldVersion.props.get();
                            // the first link written creates a new champ. Caps to anything else in the space miss
                            // here, and are looked for under the successor
                            WriterData withoutTree = new WriterData(was.controller, was.generationAlgorithm, was.publicData,
                                    was.followRequestReceiver, was.ownedKeys, was.namedOwnedKeys, was.staticData,
                                    Optional.empty(), was.secretLinks, Optional.of(newRoot.writer), was.friendLinks);
                            return c.commit(owner, oldSigner, withoutTree, oldVersion, tid)
                                    .thenApply(in::mergeAndOverwriteWith)
                                    .thenCompose(v -> rootLink.commit(v, c, oldRoot, oldSigner, network, tid))
                                    .thenCompose(v -> Futures.reduceAll(IntStream.range(0, others.size()).boxed().collect(Collectors.toList()), v,
                                            (v2, i) -> others.get(i).commit(v2, c, alsoLinked.get(i), oldSigner, network, tid),
                                            (x, y) -> y));
                        }));
    }

    /** A link node in place of an old one, at its location and with its keys and name, to where it now is. It holds the
     *  write key, so old write caps still write there.
     */
    private CompletableFuture<CryptreeNode.DirAndChildren> linkInPlaceOf(CryptreeNode old,
                                                                         WritableAbsoluteCapability oldCap,
                                                                         WritableAbsoluteCapability target,
                                                                         Optional<PublicKeyHash> parentWriter) {
        FileProperties props = old.getProperties(old.getParentKey(oldCap.rBaseKey));
        // a link is a directory, which needs a parent key of its own, unlike a file
        SymmetricKey parentKey = SymmetricKey.random();
        Optional<RelativeCapability> toParent = old.getParentCapability(oldCap.rBaseKey)
                .map(p -> parentWriter.isPresent() ? p.withWritingKey(parentWriter) : p);
        RelativeCapability toTarget = new RelativeCapability(Optional.of(target.writer), target.getMapKey(), target.bat,
                target.rBaseKey, Optional.of(SymmetricLink.fromPair(oldCap.wBaseKey.get(), target.wBaseKey.get())));
        RelativeCapability nextChunk = RelativeCapability.buildSubsequentChunk(
                crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH), Optional.of(Bat.random(crypto.random)), oldCap.rBaseKey);
        return CryptreeNode.createDir(MaybeMultihash.empty(), oldCap.rBaseKey, oldCap.wBaseKey.get(), Optional.empty(),
                props.asLink(), toParent, parentKey, nextChunk,
                new CryptreeNode.ChildrenLinks(Collections.singletonList(new NamedRelativeCapability(new PathElement(props.name), toTarget,
                        Optional.of(props.isDirectory), Optional.of(props.mimeType), Optional.of(props.created)))),
                // caps to a node from before BATs have none to read this with
                old.bats.isEmpty() ? Optional.empty() : oldCap.bat, mirrorBatId(), crypto.random, crypto.hasher);
    }

    /** Point the holder of a nested space, in its own space's new writer, at the nested space's new cap */
    private CompletableFuture<Snapshot> pointHolderAt(NestedSpace from,
                                                      WritableAbsoluteCapability newCap,
                                                      FileProperties props,
                                                      Snapshot v,
                                                      Committer c) {
        if (! (from.holder instanceof WritableAbsoluteCapability))
            return Futures.errored(new IllegalStateException("Nested writing space held by a read only cap"));
        WritableAbsoluteCapability holder = ((WritableAbsoluteCapability) from.holder).withSigner(from.holderSigner.publicKeyHash);
        return v.withWriter(signer.publicKeyHash, holder.writer, network)
                .thenCompose(withHolder -> network.getMetadata(withHolder.get(holder.writer), holder)
                        .thenCompose(node -> node.orElseThrow(() -> new IllegalStateException("Moved holder of a nested writing space is missing"))
                                .updateChildLink(withHolder, c, holder, from.holderSigner, from.cap,
                                        new NamedAbsoluteCapability(props.name, newCap, Optional.of(props.isDirectory),
                                                Optional.of(props.mimeType), Optional.of(props.created)),
                                        network, crypto.random, crypto.hasher)));
    }

    /** Send a directory's shares again. Each step's snapshot is merged in, as some return only the writers they
     *  touched. One that fails is noted in unsent and doesn't stop the others.
     */
    private CompletableFuture<Snapshot> reshareAfterMove(Path dir,
                                                         SharedWithState state,
                                                         Map<String, Optional<Set<AbsoluteCapability>>> sent,
                                                         List<String> unsent,
                                                         Snapshot in,
                                                         Committer c) {
        return Futures.<Snapshot, Map.Entry<String, Set<String>>>reduceAll(state.readShares().entrySet(), in,
                        (s, e) -> orNote(unsent, "read share of " + dir.resolve(e.getKey()), s,
                                () -> shareAgain(dir.resolve(e.getKey()), e.getValue(), false, sent, s, c)),
                        (a, b) -> b)
                .thenCompose(s2 -> Futures.<Snapshot, Map.Entry<String, Set<String>>>reduceAll(state.writeShares().entrySet(), s2,
                        (s, e) -> orNote(unsent, "write share of " + dir.resolve(e.getKey()), s,
                                () -> shareAgain(dir.resolve(e.getKey()), e.getValue(), true, sent, s, c)),
                        (a, b) -> b));
    }

    private static CompletableFuture<Snapshot> orNote(List<String> unsent, String what, Snapshot in, Supplier<CompletableFuture<Snapshot>> step) {
        return Futures.asyncExceptionally(() -> step.get().thenApply(in::mergeAndOverwriteWith), t -> {
            LOG.log(Level.WARNING, "Couldn't send the " + what + " again after moving to hybrid writers", t);
            unsent.add(what);
            return Futures.of(in);
        });
    }

    /** Send a file's cap again to those it is shared with. Left out, as they can never be sent again: a file that
     *  can't be shared again, and anyone whose sharing folder is gone, e.g. a former friend. Those who have the cap
     *  already, from a move that stopped later on, aren't sent it twice.
     */
    private CompletableFuture<Snapshot> shareAgain(Path path,
                                                   Set<String> with,
                                                   boolean writable,
                                                   Map<String, Optional<Set<AbsoluteCapability>>> sent,
                                                   Snapshot s,
                                                   Committer c) {
        return canSendAgain(path.toString(), writable, s).thenCompose(file -> {
            if (file.isEmpty()) {
                LOG.fine("Not sharing " + path + " again after moving to hybrid writers");
                return Futures.of(s);
            }
            AbsoluteCapability cap = writable ? file.get().writableFilePointer() : file.get().getPointer().capability.readOnly();
            return Futures.reduceAll(with, new HashSet<String>(),
                            (to, name) -> sentTo(name, writable, sent, s).thenApply(caps -> {
                                // added now, as the snapshot we read the store at won't show what we add to it
                                if (caps.isPresent() && caps.get().add(cap))
                                    to.add(name);
                                return to;
                            }),
                            (a, b) -> b)
                    .thenCompose(to -> writable ?
                            sendWriteCapToAll(path, to, s, c) :
                            shareReadAccessWith(path, to, s, c));
        });
    }

    /** The caps in the store we share things with someone through, read once in a move, or empty if their sharing
     *  folder is gone
     */
    private CompletableFuture<Optional<Set<AbsoluteCapability>>> sentTo(String name,
                                                                        boolean writable,
                                                                        Map<String, Optional<Set<AbsoluteCapability>>> sent,
                                                                        Snapshot s) {
        String store = name + (writable ? "/w" : "/r");
        if (sent.containsKey(store))
            return Futures.of(sent.get(store));
        return getAfterRetry("/" + username + "/shared/" + name, s)
                .thenCompose(sharing -> sharing.isEmpty() ?
                        Futures.of(Optional.<Set<AbsoluteCapability>>empty()) :
                        CapabilityStore.getSharedCaps(sharing.get(), writable, network, crypto).thenApply(Optional::of))
                .thenApply(caps -> {
                    sent.put(store, caps);
                    return caps;
                });
    }

    /** Point a link at the new caps of its files, from its current value, which an earlier move that stopped before
     *  its commit point may have changed. Left out, as they can never be sent again: a link that has been deleted,
     *  whose label a stale record still names, and one with a file that can't be shared again or isn't ours.
     */
    private CompletableFuture<Snapshot> linkAgain(String path, LinkProperties link, Snapshot s, Committer c) {
        List<Pair<String, Boolean>> files = link.members.isEmpty() ?
                Collections.singletonList(new Pair<>(path, link.isLinkWritable)) :
                link.members.stream().map(m -> new Pair<>(m.path, m.writable)).collect(Collectors.toList());
        return Futures.reduceAll(files, true,
                        (all, f) -> canSendAgain(f.left, f.right, s)
                                .thenApply(file -> all && file.filter(x -> x.owner().equals(signer.publicKeyHash)).isPresent()),
                        (a, b) -> a && b)
                .thenCompose(all -> {
                    if (all)
                        return updateSecretLinkAgain(path, link, s, c);
                    LOG.fine("Not sending the secret link to " + path + " again after moving to hybrid writers");
                    return Futures.of(s);
                });
    }

    /** A file whose share or link can be sent again, or empty if it never can: it is gone, or it was shared for
     *  writing and is no longer a writing space of its own
     */
    private CompletableFuture<Optional<FileWrapper>> canSendAgain(String path, boolean writable, Snapshot s) {
        return getAfterRetry(path, s).thenApply(file -> file.filter(f -> ! writable ||
                f.getPointer().getParentCap().writer.filter(parent -> ! parent.equals(f.writer())).isPresent()));
    }

    /** By path, read a second time if the first finds nothing: a read can come back empty, rather than failing, when
     *  a block it wanted isn't there. Empty twice is taken to mean it is gone, which it may still not be.
     */
    private CompletableFuture<Optional<FileWrapper>> getAfterRetry(String path, Snapshot s) {
        return getByPath(path, s).thenCompose(file -> file.isPresent() ? Futures.of(file) : getByPath(path, s));
    }

    /** Publish each published file again, with its cap under its new writer */
    private CompletableFuture<Boolean> republish() {
        PublicKeyHash owner = signer.publicKeyHash;
        return writeSynchronizer.applyComplexUpdate(owner, signer, (s, c) -> IpfsTransaction.call(owner, tid -> {
            CommittedWriterData current = s.get(signer);
            WriterData wd = current.props.get();
            if (wd.publicData.isEmpty())
                return Futures.of(s);
            return network.dhtClient.get(owner, (Cid) wd.publicData.get(), Optional.empty())
                    .thenCompose(rootCbor -> InodeFileSystem.build(owner, rootCbor.get(), crypto.hasher, network.dhtClient))
                    .thenCompose(pubCaps -> allPublished(pubCaps, "")
                            // every one, as a move that stopped part way may have published caps that are now gone
                            .thenCompose(published -> Futures.reduceAll(published, pubCaps,
                                    (fs, p) -> getAfterRetry(p.left, s).thenCompose(file -> {
                                        if (file.isEmpty())
                                            return Futures.of(fs);
                                        AbsoluteCapability now = file.get().getPointer().capability.readOnly();
                                        return now.equals(p.right.cap.get()) ?
                                                Futures.of(fs) :
                                                fs.addCap(owner, signer, p.left, now, p.right.link, tid);
                                    }),
                                    (a, b) -> b))
                            .thenCompose(updated -> updated == pubCaps ?
                                    Futures.of(s) :
                                    network.dhtClient.put(owner, signer, updated.serialize(), crypto.hasher, tid)
                                            .thenCompose(newRoot -> c.commit(owner, signer, wd.withPublicRoot(newRoot), current, tid))));
        }, network.dhtClient)).thenApply(x -> true);
    }

    private static CompletableFuture<List<Pair<String, InodeCap>>> allPublished(InodeFileSystem pubCaps, String dir) {
        return pubCaps.listDirectory(dir)
                .thenCompose(children -> Futures.combineAllInOrder(children.stream()
                                .map(child -> {
                                    String path = dir + "/" + child.inode.name.name;
                                    return allPublished(pubCaps, path).thenApply(below -> {
                                        List<Pair<String, InodeCap>> res = new ArrayList<>();
                                        if (child.cap.isPresent())
                                            res.add(new Pair<>(path, child));
                                        res.addAll(below);
                                        return res;
                                    });
                                })
                                .collect(Collectors.toList()))
                        .thenApply(lists -> lists.stream().flatMap(List::stream).collect(Collectors.toList())));
    }

    private CompletableFuture<Boolean> replaceHomeEntryPoint(String password,
                                                             Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                             WritableAbsoluteCapability oldRoot,
                                                             WritableAbsoluteCapability newRoot) {
        EntryPoint updated = new EntryPoint(newRoot, username);
        Predicate<EntryPoint> isHome = e -> e.ownerName.equals(username) && e.pointer.writer.equals(oldRoot.writer) &&
                Arrays.equals(e.pointer.getMapKey(), oldRoot.getMapKey());
        return updateLoginEntries(password, mfa, entries -> entries.replaceEntryPoint(isHome, updated));
    }

    private CompletableFuture<Boolean> updateLoginEntries(String password,
                                                          Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                          Function<UserStaticData.EntryPoints, UserStaticData.EntryPoints> change) {
        PublicKeyHash owner = signer.publicKeyHash;
        return WriterData.getWriterData(owner, owner, network.mutable, network.dhtClient).thenCompose(cwd -> {
            SecretGenerationAlgorithm algorithm = cwd.props.flatMap(wd -> wd.generationAlgorithm)
                    .orElseThrow(() -> new IllegalStateException("No login algorithm specified in user data!"));
            return UserUtil.generateUser(username, password, crypto, algorithm).thenCompose(credentials -> {
                SymmetricKey loginRoot = credentials.getRoot();
                if (cwd.props.get().staticData.isPresent()) // legacy account
                    return writeSynchronizer.applyComplexUpdate(owner, signer, (s, c) -> IpfsTransaction.call(owner, tid -> {
                        CommittedWriterData current = s.get(signer);
                        WriterData wd = current.props.get();
                        UserStaticData entries = new UserStaticData(change.apply(wd.staticData.get().getData(loginRoot)), loginRoot);
                        return c.commit(owner, signer, wd.withStaticData(Optional.of(entries)), current, tid);
                    }, network.dhtClient)).thenApply(x -> true);
                PublicSigningKey loginPub = credentials.getUser().publicSigningKey;
                return getLoginData(username, loginPub, credentials.getUser().secretSigningKey, loginRoot, mfa, false, false, network)
                        .thenCompose(login -> network.account.setLoginData(new LoginData(username,
                                new UserStaticData(change.apply(login.right), loginRoot), loginPub, Optional.empty()), signer, false))
                        .thenApply(set -> {
                            if (! set)
                                throw new IllegalStateException("Couldn't store the new home entry point for " + username);
                            return true;
                        });
            });
        });
    }

    public CompletableFuture<Boolean> getAndVerifyServerIdChain(Multihash from, Multihash to) {
        return network.dhtClient.getIpnsEntry(from)
                .thenCompose(res -> validateResolutionRecord(res, from))
                .thenCompose(record -> {
                    if (record.host.isEmpty() || ! record.moved)
                        return Futures.errored(new IllegalStateException("Invalid server id update!"));
                    if (record.host.get().equals(to))
                        return Futures.of(true);
                    return getAndVerifyServerIdChain(record.host.get(), to);
                });
    }

    public CompletableFuture<ResolutionRecord> validateResolutionRecord(IpnsEntry signedRecord, Multihash signer) {
        return signedRecord.getValue(signer, crypto);
    }

    @JsMethod
    public CompletableFuture<String> getVersion() {
        return network.instanceAdmin.getVersionInfo()
                .thenApply(InstanceAdmin.VersionInfo::toString);
    }

    /** The latest release published under /peergos/releases if it is newer than this server, otherwise null.
     */
    @JsMethod
    public CompletableFuture<Version> newerRelease() {
        return network.instanceAdmin.getVersionInfo()
                .thenCompose(current -> getPublicFile(PathUtil.get("peergos", "releases"))
                        .thenCompose(releases -> releases.isPresent() ?
                                releases.get().getChildren(crypto.hasher, network) :
                                Futures.of(Collections.<FileWrapper>emptySet()))
                        .thenApply(children -> children.stream()
                                .filter(FileWrapper::isDirectory)
                                .flatMap(f -> parseReleaseDirName(f.getName()).stream())
                                .max(Comparator.naturalOrder())
                                .filter(latest -> current.version.isBefore(latest))
                                .orElse(null)))
                .exceptionally(e -> null);
    }

    private static Optional<Version> parseReleaseDirName(String name) {
        try {
            return name.startsWith("v") ? Optional.of(Version.parse(name.substring(1))) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static CompletableFuture<byte[]> signSpaceRequest(String username, SigningPrivateKeyAndPublicHash identity, long desiredQuota, boolean annual) {
        SpaceUsage.SpaceRequest req = new SpaceUsage.SpaceRequest(username, desiredQuota, annual, System.currentTimeMillis(), Optional.empty());
        return identity.secret.signMessage(req.serialize(), SigningDomain.SPACE_REQUEST);
    }

    public static CompletableFuture<UserContext> signUp(String username,
                                                        String password,
                                                        String token,
                                                        NetworkAccess network,
                                                        Crypto crypto) {
        // set claim expiry to two months from now
        LocalDate expiry = LocalDate.now().plusMonths(2);
        SecretGenerationAlgorithm algorithm = SecretGenerationAlgorithm.getDefault(crypto.random);
        return signUpGeneral(username, password, token, Optional.empty(), id -> {}, Optional.empty(), expiry,
                network, crypto, algorithm, t -> {});
    }

    public static CompletableFuture<UserContext> signUpGeneral(String username,
                                                               String password,
                                                               String token,
                                                               Optional<SigningKeyPair> existingIdentity,
                                                               Consumer<String> tmpIdentityStore,
                                                               Optional<BiFunction<PaymentProperties, SigningPrivateKeyAndPublicHash, CompletableFuture<byte[]>>> addCard,
                                                               LocalDate expiry,
                                                               NetworkAccess initialNetwork,
                                                               Crypto crypto,
                                                               SecretGenerationAlgorithm algorithm,
                                                               Consumer<String> progressCallback) {
        if (existingIdentity.isPresent() || ! SigningKeyPair.SLHDSA_IDENTITIES)
            return signUpOnce(username, password, token, existingIdentity, tmpIdentityStore, addCard, expiry, initialNetwork,
                    crypto, algorithm, progressCallback);
        // A server older than SLH-DSA identities refuses their signup as too big, as it reads the request, so before
        // anything is stored. The account starts with an Ed25519 identity there, which a later login replaces once
        // its server can take an SLH-DSA one's signatures.
        return Futures.asyncExceptionally(
                () -> signUpOnce(username, password, token, Optional.of(SigningKeyPair.randomSlhdsa(crypto.random, crypto.slhdsa)),
                        tmpIdentityStore, addCard, expiry, initialNetwork, crypto, algorithm, progressCallback),
                t -> {
                    String message = Exceptions.getRootCause(t).getMessage();
                    if (message == null || ! message.contains("too big"))
                        return Futures.errored(t);
                    LOG.info("Signing up with an Ed25519 identity, as our server refused an SLH-DSA one's signup");
                    return signUpOnce(username, password, token, Optional.of(SigningKeyPair.random(crypto.random, crypto.signer)),
                            tmpIdentityStore, addCard, expiry, initialNetwork, crypto, algorithm, progressCallback);
                });
    }

    private static CompletableFuture<UserContext> signUpOnce(String username,
                                                             String password,
                                                             String token,
                                                             Optional<SigningKeyPair> existingIdentity,
                                                             Consumer<String> tmpIdentityStore,
                                                             Optional<BiFunction<PaymentProperties, SigningPrivateKeyAndPublicHash, CompletableFuture<byte[]>>> addCard,
                                                             LocalDate expiry,
                                                             NetworkAccess initialNetwork,
                                                             Crypto crypto,
                                                             SecretGenerationAlgorithm algorithm,
                                                             Consumer<String> progressCallback) {
        // Using a local OpLog that doesn't commit anything allows us to group all the updates into a single atomic call
        OpLog opLog = new OpLog(new ArrayList<>(), null, Optional.empty());
        BufferedNetworkAccess network = NetworkAccess.nonCommittingForSignup(opLog, opLog, opLog, opLog, crypto.hasher);
        network.synchronizer.setFlusher((o, writers, v, w) -> Futures.of(v)); // disable final commit
        progressCallback.accept("Generating keys");
        return initialNetwork.coreNode.getChain(username)
                .thenApply(existing -> {
                    if (existing.size() > 0)
                        throw new IllegalStateException("User already exists!");
                    return true;
                })
                .thenCompose(x -> UserUtil.generateUser(username, password, crypto, algorithm))
                .thenCompose(userWithRoot -> {
                    PublicSigningKey loginPublicKey = userWithRoot.getUser().publicSigningKey;

                    boolean isLegacy = username.equals("peergos") || algorithm.generateBoxerAndIdentity();
                    SigningKeyPair identityPair = isLegacy ?
                            userWithRoot.getUser() :
                            existingIdentity.orElseGet(() -> SigningKeyPair.randomIdentity(crypto));
                    if (addCard.isPresent())
                        tmpIdentityStore.accept(ArrayOps.bytesToHex(identityPair.serialize()));
                    PublicKeyHash identityHash = ContentAddressedStorage.hashKey(identityPair.publicSigningKey);
                    SigningPrivateKeyAndPublicHash identity = new SigningPrivateKeyAndPublicHash(identityHash, identityPair.secretSigningKey);

                    Optional<BoxingKeyPair> boxer = isLegacy ? Optional.empty() : Optional.of(userWithRoot.getBoxingPair());
                    Optional<SigningKeyPair> loginDataIdentity = isLegacy ? Optional.empty() : Optional.of(identityPair);
                    UserStaticData entryData = new UserStaticData(Collections.emptyList(), userWithRoot.getRoot(), loginDataIdentity, boxer);
                    progressCallback.accept("Registering username");
                    Bat mirror = Bat.random(crypto.random);
                    PublicBoxingKey publicBoxingKey = userWithRoot.getBoxingPair().publicBoxingKey;
                    // An SLH-DSA signature takes a quarter of a second in a browser. The filesystem needs none of the
                    // mirror bat's, the username claim's, or that of the auth key the login after uses, so they're made
                    // while it's built, and the pointer's as it's committed.
                    CompletableFuture<Cid> serverF = initialNetwork.dhtClient.id();
                    CompletableFuture<BatId> batIdF = BatId.sha256(mirror, crypto.hasher);
                    CompletableFuture<byte[]> batAuthF = batIdF.thenCompose(batid ->
                            TimeLimitedClient.SignedRequest.now(Constants.BATS_URL + "addBat", BatCave.addBatParams(batid)).sign(identity.secret));
                    CompletableFuture<List<UserPublicKeyLink>> chainF = serverF
                            .thenCompose(id -> UserPublicKeyLink.createInitial(identity, username, expiry, Arrays.asList(id)));
                    RequestAuthoriser.Prepared authKey = RequestAuthoriser.prepare(identity, serverF, crypto);
                    byte[] rawBoxer = publicBoxingKey.serialize();
                    return batIdF
                            .thenCompose(batid -> IpfsTransaction.call(identityHash, tid ->
                                    // the server takes a signup's blocks unchecked, so the keys' go unsigned
                                    network.dhtClient.putSigningKey(new byte[0], identityHash, identityPair.publicSigningKey, tid)
                                            .thenCompose(returnedIdentityHash -> rawBoxer.length <= Multihash.MAX_IDENTITY_HASH_SIZE ?
                                                    Futures.of(new PublicKeyHash(Cid.buildCidV1(Cid.Codec.DagCbor, Multihash.Type.id, rawBoxer))) :
                                                    network.dhtClient.put(identityHash, identity, rawBoxer, crypto.hasher, tid).thenApply(PublicKeyHash::new))
                                            .thenCompose(boxerHash -> {
                                progressCallback.accept("Creating filesystem");
                                return WriterData.createIdentity(identityHash,
                                        identity,
                                        Optional.of(new PublicKeyHash(boxerHash)),
                                        isLegacy ? Optional.of(entryData) : Optional.empty(),
                                        algorithm,
                                        network.dhtClient, network.hasher, tid).thenCompose(newUserData -> {

                                    CommittedWriterData notCommitted = new CommittedWriterData(MaybeMultihash.empty(), newUserData, Optional.empty());
                                    network.synchronizer.put(identity.publicKeyHash, identity.publicKeyHash, notCommitted);
                                    return network.synchronizer.applyComplexUpdate(identityHash, identity,
                                            (s, committer) -> committer.commit(identityHash, identity, newUserData, notCommitted, tid));
                                });
                            }), network.dhtClient)
                                    .thenCompose(snapshot -> {
                                        LOG.info("Creating user's root directory");
                                        long t1 = System.currentTimeMillis();
                                        return createEntryDirectory(identity, username, entryData, loginPublicKey, userWithRoot.getRoot(), Optional.of(batid), network, crypto)
                                                .thenCompose(globalRoot -> {
                                                    LOG.info("Creating root directory took " + (System.currentTimeMillis() - t1) + " mS");
                                                    return createSpecialDirectory(globalRoot, username, SHARED_DIR_NAME, Optional.of(batid), network, crypto);
                                                })
                                                .thenCompose(globalRoot -> createSpecialDirectory(globalRoot, username,
                                                        TRANSACTIONS_DIR_NAME, Optional.of(batid), network, crypto))
                                                .thenCompose(globalRoot -> createSpecialDirectory(globalRoot, username,
                                                        CapabilityStore.CAPABILITY_CACHE_DIR, Optional.of(batid), network, crypto))
                                                .thenCompose(x -> network.commit(identityHash))
                                                .thenCompose(c -> batAuthF.thenCompose(auth -> opLog.addBat(username, batid, mirror, auth)))
                                                .thenCompose(b -> chainF)
                                                .thenCompose(chain -> completeSignup(username, chain, identity, token, addCard, progressCallback, opLog, initialNetwork, crypto))
                                                .thenCompose(y -> signIn(username, userWithRoot, mfa -> null, initialNetwork, crypto, progressCallback, Optional.of(authKey)));
                                    }));
                }).exceptionally(Futures::logAndThrow);
    }

    private static CompletableFuture<Boolean> completeSignup(String username,
                                                             List<UserPublicKeyLink> chain,
                                                             SigningPrivateKeyAndPublicHash identity,
                                                             String token,
                                                             Optional<BiFunction<PaymentProperties, SigningPrivateKeyAndPublicHash, CompletableFuture<byte[]>>> addCard,
                                                             Consumer<String> progressCallback,
                                                             OpLog opLog,
                                                             NetworkAccess initialNetwork,
                                                             Crypto crypto) {
        return signupWithRetry(chain.get(0), addCard.isPresent() ?
                        proof -> initialNetwork.coreNode.startPaidSignup(username, chain.get(0), proof)
                                .thenCompose(toPayOrRetry -> toPayOrRetry.isB() ?
                                        Futures.of(Optional.of(toPayOrRetry.b())) :
                                        addCard.get().apply(toPayOrRetry.a(), identity)
                                                .thenCompose(signedSpaceReq -> initialNetwork.coreNode.completePaidSignup(username, chain.get(0), opLog, signedSpaceReq, proof)
                                                        .thenCompose(paid -> paid.error.isPresent() ?
                                                                Futures.<Optional<RequiredDifficulty>>errored(new RuntimeException(paid.error.get())) :
                                                                retryUntilSignedUp(initialNetwork, username,
                                                                        () -> initialNetwork.coreNode.completePaidSignup(username, chain.get(0), opLog, signedSpaceReq, proof), 1_000, 5).thenApply(z -> Optional.<RequiredDifficulty>empty())))) :
                        proof -> initialNetwork.coreNode.signup(username, chain.get(0), opLog, proof, token),
                crypto.hasher, progressCallback);
    }

    private static CompletableFuture<Boolean> startMirror(String username,
                                                          Function<ProofOfWork, CompletableFuture<Optional<RequiredDifficulty>>> startMirror,
                                                          Hasher hasher,
                                                          Consumer<String> progressCallback) {
        byte[] data = username.getBytes(StandardCharsets.UTF_8);
        return time(() -> hasher.generateProofOfWork(ProofOfWork.MIN_DIFFICULTY, data), "Proof of work")
                .thenCompose(startMirror)
                .thenCompose(diff -> {
                    if (diff.isPresent()) {
                        progressCallback.accept("The server is currently under load, retrying...");
                        return time(() -> hasher.generateProofOfWork(diff.get().requiredDifficulty, data), "Proof of work")
                                .thenCompose(startMirror)
                                .thenApply(d -> {
                                    if (d.isPresent())
                                        throw new IllegalStateException("Server is under load please try again later");
                                    return true;
                                });
                    }
                    return Futures.of(true);
                });
    }

    @JsMethod
    public CompletableFuture<Boolean> mirrorLoginData(
            String password,
            Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
            Consumer<String> progressCallback) {
        return Futures.asyncExceptionally(() -> getWriterDataCbor(network, username),
                e ->  {
                    if (e.getMessage().contains("hash not present") || e.getMessage().contains("No pointer present for writer"))
                        return Futures.errored(new IllegalStateException("User has been deleted. Did you mean a different username?"));
                    else if (e.getMessage().contains("No public-key for user"))
                        return Futures.errored(new IllegalStateException("Unknown username. Did you enter it correctly?"));
                    else
                        return Futures.errored(e);
                }).thenCompose(pair -> {
            SecretGenerationAlgorithm algorithm = WriterData.fromCbor(pair.right).generationAlgorithm
                    .orElseThrow(() -> new IllegalStateException("No login algorithm specified in user data!"));
            progressCallback.accept("Generating keys");
            return UserUtil.generateUser(username, password, crypto, algorithm)
                    .thenCompose(generatedCredentials -> {
                        progressCallback.accept("Retrieving login data");
                        WriterData userData = WriterData.fromCbor(pair.right);
                        boolean legacyAccount = userData.staticData.isPresent();
                        if (legacyAccount)
                            throw new IllegalStateException("Legacy accounts do not have login data, change your password to upgrade your account.");
                        PublicSigningKey loginPub = generatedCredentials.getUser().publicSigningKey;
                        SecretSigningKey loginSecret = generatedCredentials.getUser().secretSigningKey;
                        SymmetricKey loginRoot = generatedCredentials.getRoot();
                        return getLoginData(username, loginPub, loginSecret, loginRoot, mfa, false, false, network)
                                .thenCompose(p -> network.account.setLoginData(
                                        new LoginData(username, p.left, loginPub, Optional.empty()), signer, true));
                    });
        });
    }

    @JsMethod
    public CompletableFuture<Boolean> mirrorOnThisServer(
            Optional<Function<PaymentProperties, CompletableFuture<Plan>>> addCard,
            Consumer<String> progressCallback) {
        BatWithId mirrorBat = this.mirrorBat.orElseThrow(() -> new IllegalStateException("You need a mirror bat!"));
        return startMirror(username,
                addCard.isPresent() ?
                        proof -> new TimeLimitedClient.SignedRequest(Constants.CORE_URL + "startPaidMirror", System.currentTimeMillis()).sign(signer.secret)
                                .thenCompose(signedTime -> network.coreNode.startPaidMirror(username, signedTime, proof))
                                .thenCompose(toPayOrRetry -> toPayOrRetry.isB() ?
                                        Futures.of(Optional.of(toPayOrRetry.b())) :
                                        addCard.get().apply(toPayOrRetry.a())
                                                .thenCompose(s -> signSpaceRequest(username, signer, s.desiredQuota, s.annual))
                                                .thenCompose(signedSpaceReq -> network.coreNode.completePaidMirror(username, mirrorBat, signedSpaceReq, proof)
                                                        .thenCompose(paid -> paid.error.isPresent() ?
                                                                Futures.<Optional<RequiredDifficulty>>errored(new RuntimeException(paid.error.get())) :
                                                                retryUntilPositiveQuota(network, signer,
                                                                        () -> network.coreNode.completePaidMirror(username, mirrorBat, signedSpaceReq, proof), 1_000, 5)
                                                                        .thenApply(z -> Optional.<RequiredDifficulty>empty())))) :
                        proof -> TimeLimitedClient.SignedRequest.now(Constants.CORE_URL + "startMirror", CoreNode.startMirrorParams(mirrorBat.id())).sign(signer.secret)
                                .thenCompose(signedTime -> network.coreNode.startMirror(username, mirrorBat, signedTime, proof))
                                .thenApply(x -> Optional.<RequiredDifficulty>empty()),
                crypto.hasher, progressCallback);
    }

    @JsMethod
    public CompletableFuture<String> getMigrationId() {
        return network.coreNode.getHomeServer(username)
                .thenApply(home -> username + "@" + home.orElseThrow(() -> new IllegalStateException("No home server!")));
    }

    @JsMethod
    public CompletableFuture<Boolean> isHome() {
        return network.coreNode.getHomeServer(username)
                .thenCompose(home -> network.dhtClient.ids()
                        .thenApply(thisServersIds -> thisServersIds.stream()
                                .anyMatch(c -> c.bareMultihash().equals(home.get().bareMultihash()))));
    }

    @JsMethod
    public CompletableFuture<UserSnapshot> migrateToThisServer(String password,
                                                               Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa) {
        return signIn(username, password, mfa, network, crypto)
                .thenCompose(x -> network.coreNode.getChain(username))
                .thenCompose(existing -> getSpaceUsage(false).thenCompose(usage ->
                        network.dhtClient.id().thenCompose(thisServer -> {
                            Multihash originalNodeId = existing.get(existing.size() - 1)
                                    .claim.storageProviders.stream().findFirst().get();
                            Cid newStorageNodeId = thisServer;
                            return Migrate.buildMigrationChain(existing, newStorageNodeId, signer.secret)
                                    .thenCompose(newChain -> network.coreNode.migrateUser(username, newChain, originalNodeId, mirrorBat, LocalDateTime.now(ZoneOffset.UTC), usage, true))
                                    .thenCompose(snapshot -> publishMove().thenApply(x -> snapshot));
                        })));
    }

    /** Quota can't be asked for until the pki has the user, which a paid signup only gets once the card is charged */
    private static CompletableFuture<Boolean> retryUntilSignedUp(NetworkAccess network,
                                                                 String username,
                                                                 Supplier<CompletableFuture<PaymentProperties>> retry,
                                                                 long sleepMillis,
                                                                 int attemptsLeft) {
        return network.coreNode.getChain(username)
                .thenCompose(chain -> {
                    if (! chain.isEmpty())
                        return Futures.of(true);
                    if (attemptsLeft <= 0)
                        return Futures.errored(new IllegalStateException("Unable to complete paid signup. Did you add your payment card?"));
                    try {Thread.sleep(sleepMillis);} catch (InterruptedException e) {}
                    // a completion that lands between our check and the retry is refused as an existing user
                    return Futures.asyncExceptionally(retry::get,
                                    t -> network.coreNode.getChain(username)
                                            .thenCompose(c -> c.isEmpty() ? Futures.errored(t) : Futures.of(new PaymentProperties(0))))
                            .thenCompose(paid -> paid.error.isPresent() ?
                                    Futures.<Boolean>errored(new RuntimeException(paid.error.get())) :
                                    retryUntilSignedUp(network, username, retry, sleepMillis * 2, attemptsLeft - 1));
                });
    }

    /** Where to reach this user's server, for a link to carry. */
    public CompletableFuture<ServerHint> serverHint() {
        return network.identityRouting.hint();
    }

    /** Has this user's server dial a server from a link's hint, and pull its records and those of the identity the
     *  link is for, when the routing log doesn't hold them yet.
     */
    public CompletableFuture<List<String>> addHint(ServerHint hint, Optional<PublicKeyHash> identity) {
        return TimeLimitedClient.signNow(signer.secret)
                .thenCompose(signedTime -> network.identityRouting.addHint(signer.publicKeyHash, signedTime, hint, identity));
    }

    /** Names the server this context talks to as the identity's provider in the routing log, once it hosts the
     *  user. Before the identity commits there is nothing in the log to move.
     */
    public CompletableFuture<Boolean> publishMove() {
        return publishMove(signer, network);
    }

    public static CompletableFuture<Boolean> publishMove(SigningPrivateKeyAndPublicHash signer, NetworkAccess network) {
        PublicKeyHash identity = signer.publicKeyHash;
        return network.identityRouting.status(identity).thenCompose(status -> {
            if (! status.running || ! status.committed || status.server.isEmpty())
                return Futures.of(false);
            return network.identityRouting.records(identity)
                    .thenApply(records -> records.stream()
                            .filter(r -> r instanceof IdentityMove)
                            .mapToLong(r -> ((IdentityMove) r).counter + 1)
                            .max()
                            .orElse(0))
                    .thenCompose(next -> network.dhtClient.getSigningKey(identity, identity)
                            .thenCompose(pub -> IdentityMove.build(new SigningKeyPair(pub.get(), signer.secret),
                                    Collections.singletonList(status.server.get()), Math.max(System.currentTimeMillis(), next))))
                    .thenCompose(move -> network.identityRouting.move(identity, move));
        }).exceptionally(t -> {
            LOG.log(Level.WARNING, "Couldn't move the identity in the routing log: " + t.getMessage(), t);
            return false;
        });
    }

    private static CompletableFuture<Boolean> retryUntilPositiveQuota(NetworkAccess network,
                                                                          SigningPrivateKeyAndPublicHash identity,
                                                                          Supplier<CompletableFuture<PaymentProperties>> retry,
                                                                          long sleepMillis,
                                                                          int attemptsLeft) {
        return TimeLimitedClient.signNow(identity.secret)
                .thenCompose(signedTime -> network.spaceUsage.getQuota(identity.publicKeyHash, signedTime))
                .thenCompose(quota -> {
                    if (quota > 0)
                        return Futures.of(true);
                    if (attemptsLeft <= 0)
                        return Futures.errored(new IllegalStateException("Unable to complete paid signup. Did you add your payment card?"));
                    try {Thread.sleep(sleepMillis);} catch (InterruptedException e) {}
                    return retry.get()
                            .thenCompose(b -> retryUntilPositiveQuota(network, identity, retry, sleepMillis * 2, attemptsLeft - 1));
                });
    }

    @JsMethod
    public CompletableFuture<Boolean> ensureUsernameClaimRenewed() {
        return getUsernameClaimExpiry()
                .thenCompose(expiry -> expiry.isBefore(LocalDate.now().plusMonths(1)) ?
                        renewUsernameClaim(LocalDate.now().plusMonths(2)) :
                        CompletableFuture.completedFuture(true));
    }

    private static CompletableFuture<TrieNode> createSpecialDirectory(TrieNode globalRoot,
                                                                      String username,
                                                                      String dirName,
                                                                      Optional<BatId> mirrorBatId,
                                                                      NetworkAccess network,
                                                                      Crypto crypto) {
        return globalRoot.getByPath(username, crypto.hasher, network)
                .thenCompose(root -> root.get().mkdir(dirName, network, true, mirrorBatId, crypto))
                .thenApply(x -> globalRoot);
    }

    @JsType
    public static class EncryptedURL {
        public static final int PAD_TO_SIZE = 50;
        public final String base64Nonce, base64Ciphertext;

        public EncryptedURL(String base64Nonce, String base64Ciphertext) {
            this.base64Nonce = base64Nonce;
            this.base64Ciphertext = base64Ciphertext;
        }
    }

    @JsMethod
    public EncryptedURL encryptURL(String url) {
        // pad url to avoid leaking length
        while (url.length() % EncryptedURL.PAD_TO_SIZE != 0)
            url = url + " ";
        byte[] nonce = rootKey.createNonce();
        byte[] cipherText = rootKey.encrypt(url.getBytes(), nonce);
        Base64.Encoder encoder = Base64.getEncoder();
        return new EncryptedURL(encoder.encodeToString(nonce), encoder.encodeToString(cipherText));
    }

    @JsMethod
    public String decryptURL(String cipherTextBase64, String nonceBase64) {
        Base64.Decoder decoder = Base64.getDecoder();
        byte[] nonce = decoder.decode(nonceBase64);
        byte[] ciphertext = decoder.decode(cipherTextBase64);
        return new String(rootKey.decrypt(ciphertext, nonce)).trim();
    }

    /**
     * @return "verified", "unverified", or "changed" if the friend's identity is no longer the one that was verified
     */
    @JsMethod
    public CompletableFuture<String> verificationStatus(String friendName, FriendAnnotation annotation) {
        if (annotation == null || ! annotation.isVerified())
            return Futures.of("unverified");
        return network.coreNode.getPublicKeyHash(friendName)
                .thenApply(id -> id.isPresent() && annotation.isVerifiedFor(id.get()) ? "verified" : "changed");
    }

    /**
     *
     * @param friendName
     * @return a pair of the friends keys used to generate the fingerprint, and the resulting fingerprint
     */
    @JsMethod
    public CompletableFuture<Pair<List<PublicKeyHash>, FingerPrint>> generateFingerPrint(String friendName) {
        return getPublicKeyHashes(username)
                .thenCompose(ourKeys -> getPublicKeyHashes(friendName)
                        .thenApply(friendKeysPair -> {
                            PublicKeyHash friendId = friendKeysPair.left;
                            PublicKeyHash friendBox = friendKeysPair.right;
                            List<PublicKeyHash> friendKeys = Arrays.asList(friendId, friendBox);
                            return new Pair<>(friendKeys, FingerPrint.generate(
                                    username,
                                    Arrays.asList(ourKeys.left, ourKeys.right),
                                    friendName,
                                    friendKeys,
                                    crypto.hasher));
                        }));
    }

    @JsMethod
    public boolean isSecretLink() {
        return username == null;
    }

    public static CompletableFuture<UserContext> fromSecretLinksV2(List<String> linkStrings,
                                                                   List<Supplier<CompletableFuture<String>>> userPasswords,
                                                                   NetworkAccess network,
                                                                   Crypto crypto) {
        List<SecretLink> links = linkStrings.stream().map(SecretLink::fromLink).collect(Collectors.toList());
        return Futures.combineAllInOrder(IntStream.range(0, links.size()).mapToObj(i -> network.getSecretLink(links.get(i))
                        .thenCompose(retrieved -> (retrieved.hasUserPassword ? userPasswords.get(i).get() : Futures.of(""))
                                .thenCompose(upass -> retrieved.decryptFromPassword(links.get(i).labelString(), links.get(i).linkPassword + upass, crypto)))
        ).collect(Collectors.toList()))
                .thenCompose(caps -> fromSecretLinks(caps.stream().flatMap(List::stream).collect(Collectors.toList()), network, crypto));
    }

    @JsMethod
    public static CompletableFuture<UserContext> fromSecretLinkV2(String linkString,
                                                                  Supplier<CompletableFuture<String>> userPassword,
                                                                  NetworkAccess network,
                                                                  Crypto crypto) {
        SecretLink link = SecretLink.fromLink(linkString);
        return network.getSecretLink(link)
                .thenCompose(retrieved -> (retrieved.hasUserPassword ? userPassword.get() : Futures.of(""))
                        .thenCompose(upass -> retrieved.decryptFromPassword(link.labelString(), link.linkPassword + upass, crypto)))
                .thenCompose(caps -> fromSecretLinks(caps, network, crypto));
    }

    @JsMethod
    public static CompletableFuture<UserContext> fromSecretLink(String link, NetworkAccess network, Crypto crypto) {
        AbsoluteCapability cap;
        try {
            cap = AbsoluteCapability.fromLink(link);
        } catch (Exception e) { //link was invalid
            CompletableFuture<UserContext> invalidLink = new CompletableFuture<>();
            invalidLink.completeExceptionally(e);
            return invalidLink;
        }
        return fromSecretLink(cap, network, crypto);
    }

    private static CompletableFuture<UserContext> fromSecretLink(AbsoluteCapability cap, NetworkAccess network, Crypto crypto) {
        WriterData empty = new WriterData(cap.owner,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Collections.emptyMap(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
        CommittedWriterData userData = new CommittedWriterData(MaybeMultihash.empty(), empty, Optional.empty());
        UserContext context = new UserContext(null, null, null, null, Optional.empty(), network,
                crypto, userData, TrieNodeImpl.empty(), null, null,
                new SharedWithCache(null, null, network, crypto), Optional.empty());
        return buildTrieFromCap(cap, context.entrie, network, crypto)
                .thenApply(trieNode -> {
                    context.entrie = trieNode;
                    return context;
                });
    }

    private static CompletableFuture<UserContext> fromSecretLinks(List<AbsoluteCapability> caps,
                                                                  NetworkAccess network,
                                                                  Crypto crypto) {
        WriterData empty = new WriterData(caps.get(0).owner,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Collections.emptyMap(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
        CommittedWriterData userData = new CommittedWriterData(MaybeMultihash.empty(), empty, Optional.empty());
        UserContext context = new UserContext(null, null, null, null, Optional.empty(), network,
                crypto, userData, TrieNodeImpl.empty(), null, null,
                new SharedWithCache(null, null, network, crypto), Optional.empty());
        return buildTrieFromCaps(caps, context.entrie, network)
                .thenApply(built -> {
                    context.entrie = built.left;
                    context.linkEntryPath = built.right.stream().findFirst().map(UserContext::landingPath);
                    return context;
                });
    }

    private static CompletableFuture<TrieNode> buildTrieFromCap(AbsoluteCapability cap,
                                                                TrieNode currentRoot,
                                                                NetworkAccess network,
                                                                Crypto crypto) {
        EntryPoint entry = new EntryPoint(cap, "");
        return Futures.asyncExceptionally(
                () -> NetworkAccess.retrieveEntryPoint(entry, network)
                        .thenCompose(r -> entry.isValid(r.getPath(), network).thenApply(valid -> {
                            if (! valid)
                                throw new IllegalStateException("Invalid link!");
                            return currentRoot.put(r.getPath(), entry);
                        })),
                t -> NetworkAccess.retrieveEntryPoint(entry, network)
                        .thenCompose(r -> entry.isValid(r.getPath(), network).thenApply(valid -> {
                            if (! valid)
                                throw new IllegalStateException("Invalid link!");
                            return currentRoot.put(r.getPath(), entry);
                        })));
    }

    /**
     * Where a link lands: the member itself when it is a directory, and its parent when it is a
     * file, so the file can be listed and opened rather than navigated into.
     */
    private static String landingPath(RetrievedEntryPoint first) {
        String path = first.getPath();
        if (first.file.isDirectory())
            return path;
        int lastSlash = path.lastIndexOf('/');
        return lastSlash <= 0 ? path : path.substring(0, lastSlash);
    }

    /** The mounted trie, and each member in the order the caps were given. */
    private static CompletableFuture<Pair<TrieNode, List<RetrievedEntryPoint>>> buildTrieFromCaps(List<AbsoluteCapability> caps,
                                                                                                  TrieNode currentRoot,
                                                                                                  NetworkAccess network) {
        List<CompletableFuture<RetrievedEntryPoint>> retrieved = caps.stream()
                .map(cap -> NetworkAccess.retrieveEntryPoint(new EntryPoint(cap, ""), network))
                .collect(Collectors.toList());
        return Futures.reduceAll(retrieved, new Pair<>(currentRoot, (List<RetrievedEntryPoint>) new ArrayList<RetrievedEntryPoint>()),
                (acc, f) -> f.thenCompose(r -> r.entry.isValid(r.getPath(), network)
                        .thenApply(valid -> {
                            if (! valid)
                                throw new IllegalStateException("Invalid link!");
                            List<RetrievedEntryPoint> members = new ArrayList<>(acc.right);
                            members.add(r);
                            return new Pair<>(acc.left.put(r.getPath(), r.entry), members);
                        })),
                (a, b) -> b);
    }

    /**
     * Every secret link this user has, once each.
     *
     * A link is recorded under each path it contains, so the same link appears under several
     * files; they are deduplicated by label here, keeping whichever record knows its members.
     */
    @JsMethod
    public CompletableFuture<List<SecretLinkSummary>> getAllSecretLinks() {
        return getUserRoot()
                .thenCompose(home -> sharedWithCache.getAllShares(username, home.version))
                .thenApply(shares -> {
                    Map<Long, SecretLinkSummary> byLabel = new LinkedHashMap<>();
                    for (Map.Entry<Path, SharedWithState> dir : shares.entrySet()) {
                        for (Map.Entry<String, Set<LinkProperties>> file : dir.getValue().links().entrySet()) {
                            String path = dir.getKey().resolve(file.getKey()).toString();
                            for (LinkProperties props : file.getValue()) {
                                SecretLinkSummary existing = byLabel.get(props.label);
                                // a record that knows its members describes the whole link; one
                                // that does not only knows the file it was found under
                                if (existing == null || (existing.props.members.isEmpty() && ! props.members.isEmpty()))
                                    byLabel.put(props.label, new SecretLinkSummary(props, path));
                            }
                        }
                    }
                    return new ArrayList<>(byLabel.values());
                });
    }

    /**
     * What a link actually contains, with each member's path as it is right now.
     *
     * The payload is the source of truth for membership: it holds capabilities, which point at a
     * map key rather than a path, so they survive their file being renamed or moved while the
     * paths recorded alongside the link do not. Reading membership from here rather than from
     * those recorded strings is what stops a rename breaking every later edit of the link.
     */
    @JsMethod
    public CompletableFuture<List<LinkMember>> getSecretLinkMembers(LinkProperties props) {
        SecretLink link = props.toLink(signer.publicKeyHash);
        return network.getSecretLink(link)
                .thenCompose(retrieved -> retrieved.decryptFromPassword(link.labelString(),
                        props.linkPassword + props.userPassword, crypto))
                .thenCompose(caps -> Futures.combineAllInOrder(caps.stream()
                        .map(cap -> NetworkAccess.retrieveEntryPoint(new EntryPoint(cap, username), network)
                                .thenApply(r -> new LinkMember(r.getPath(), cap.isWritable())))
                        .collect(Collectors.toList())));
    }

    /**
     * Append one file or folder to a link that already exists.
     *
     * The link string does not change, so whoever already holds it gets this item too - which is
     * the point, and the thing to say out loud in the UI before doing it.
     */
    @JsMethod
    public CompletableFuture<LinkProperties> addToSecretLink(SecretLinkSummary link, String path, boolean writable) {
        if (path == null || path.isEmpty())
            return Futures.errored(new IllegalStateException("No file given to add to this link."));
        List<String> paths = new ArrayList<>(Arrays.asList(link.paths()));
        if (paths.contains(path))
            return Futures.errored(new IllegalStateException(path + " is already in this link."));
        List<String> writablePaths = link.props.members.isEmpty() ?
                (link.props.isLinkWritable ? new ArrayList<>(paths) : new ArrayList<>()) :
                link.props.members.stream().filter(m -> m.writable).map(m -> m.path).collect(Collectors.toList());
        paths.add(path);
        if (writable)
            writablePaths.add(path);
        return setSecretLinkMembers(paths, writablePaths, link.props);
    }

    @JsMethod
    public String getLinkString(LinkProperties props) {
        return props.toLinkString(signer.publicKeyHash);
    }

    @JsMethod
    public CompletableFuture<String> getLinkHost() {
        return network.dhtClient.linkHost(signer.publicKeyHash);
    }

    /** A link can hold this many items. See the note on the byte ceiling below. */
    public static final int MAX_LINK_MEMBERS = 100;

    @JsMethod
    public CompletableFuture<LinkProperties> createSecretLink(String filePath,
                                                              boolean isWritable,
                                                              Optional<LocalDateTime> expiry,
                                                              String maxRetrievals,
                                                              String userPassword,
                                                              boolean open) {
        return createSecretLink(Collections.singletonList(filePath),
                isWritable ? Collections.singletonList(filePath) : Collections.emptyList(),
                expiry, maxRetrievals.isEmpty() ? Optional.empty() : Optional.of(Integer.parseInt(maxRetrievals)),
                userPassword, open);
    }

    /**
     * Create a link over several files and directories, each read-only or writable.
     *
     * @param paths         the members, in the order they should be listed
     * @param writablePaths those of {@code paths} that should be writable; the rest are read-only
     */
    @JsMethod
    public CompletableFuture<LinkProperties> createSecretLinkTo(List<String> paths,
                                                                List<String> writablePaths,
                                                                Optional<LocalDateTime> expiry,
                                                                String maxRetrievals,
                                                                String userPassword,
                                                                boolean open) {
        return createSecretLink(paths, writablePaths, expiry,
                maxRetrievals.isEmpty() ? Optional.empty() : Optional.of(Integer.parseInt(maxRetrievals)),
                userPassword, open);
    }

    public CompletableFuture<LinkProperties> createSecretLink(String filePath,
                                                              boolean isWritable,
                                                              Optional<LocalDateTime> expiry,
                                                              Optional<Integer> maxRetrievals,
                                                              String userPassword,
                                                              boolean open) {
        return createSecretLink(Collections.singletonList(filePath),
                isWritable ? Collections.singletonList(filePath) : Collections.emptyList(),
                expiry, maxRetrievals, userPassword, open);
    }

    public CompletableFuture<LinkProperties> createSecretLink(List<String> paths,
                                                              List<String> writablePaths,
                                                              Optional<LocalDateTime> expiry,
                                                              Optional<Integer> maxRetrievals,
                                                              String userPassword,
                                                              boolean open) {
        SecretLink res = SecretLink.create(signer.publicKeyHash, crypto.random);
        LinkProperties props = LinkProperties.build(res.label, res.linkPassword, userPassword, maxRetrievals,
                expiry, open, Optional.empty(), Collections.emptyList());
        return setSecretLinkMembers(paths, writablePaths, props);
    }

    @JsMethod
    public CompletableFuture<LinkProperties> updateSecretLink(String filePath,
                                                              LinkProperties props) {
        // the members this link already has are what it keeps, unless the caller says otherwise
        List<String> paths = props.members.isEmpty() ?
                Collections.singletonList(filePath) :
                props.members.stream().map(m -> m.path).collect(Collectors.toList());
        List<String> writable = props.members.isEmpty() ?
                (props.isLinkWritable ? Collections.singletonList(filePath) : Collections.emptyList()) :
                props.members.stream().filter(m -> m.writable).map(m -> m.path).collect(Collectors.toList());
        return setSecretLinkMembers(paths, writable, props);
    }

    /**
     * Rewrite a link's membership: the label and password do not change, so the link string and
     * its QR code stay exactly as they were and anyone already holding it gets the new members.
     *
     * Writable members are the asymmetric case. A read-only member costs nothing - the capability
     * is already in hand - but a writable one has first to be moved into its own writing space,
     * which rewrites keys and can fail. All of that preparation happens before the payload is
     * touched, so a failure part way through leaves the link exactly as it was rather than
     * partially grown.
     */
    @JsMethod
    public CompletableFuture<LinkProperties> setSecretLinkMembers(List<String> paths,
                                                                  List<String> writablePaths,
                                                                  LinkProperties props) {
        if (paths.isEmpty())
            return Futures.errored(new IllegalStateException("A secret link must contain at least one item!"));
        if (paths.size() > MAX_LINK_MEMBERS)
            return Futures.errored(new IllegalStateException("A secret link can hold at most "
                    + MAX_LINK_MEMBERS + " items, not " + paths.size() + ". Share a folder instead."));
        Set<String> writable = new HashSet<>(writablePaths);
        List<String> needWritingSpace = paths.stream().filter(writable::contains).collect(Collectors.toList());
        Map<PublicKeyHash, PublicKeyHash> rotatedSigners = new HashMap<>();
        if (needWritingSpace.isEmpty())
            return getWriterQuotas(signer.publicKeyHash).thenCompose(quotas -> writeSynchronizer.applyComplexComputation(signer.publicKeyHash, signer,
                            (v, c) -> updateSecretLinkAndRevoke(paths, writable, props, rotatedSigners, v, c))
                    .thenCompose(p -> carryOverWriterQuotas(quotas, rotatedSigners).thenApply(x -> p.right)));
        // an interrupted authorisation leaves an owned writer with no pointer, so clear any before
        // adding another. Once for the batch, not once per member.
        return removeOrphanedWriters()
                .exceptionally(t -> {
                    LOG.log(Level.WARNING, "Couldn't remove orphaned writers: " + t.getMessage(), t);
                    return 0;
                })
                .thenCompose(removed -> Futures.reduceAll(needWritingSpace, (Snapshot) null,
                        (s, path) -> splitIntoOwnWritingSpace(PathUtil.get(path), s), (a, b) -> b))
                .thenCompose(afterSplits -> getWriterQuotas(signer.publicKeyHash)
                        .thenCompose(quotas -> commitMembers(paths, writable, props, rotatedSigners, afterSplits)
                                .thenCompose(x -> carryOverWriterQuotas(quotas, rotatedSigners).thenApply(b -> x.right))));
    }

    /**
     * Write the new membership.
     *
     * Splitting a member into its own writing space commits before this runs. Merging the snapshot
     * those splits returned - as the single file version used to - saves a read but pins a view that
     * anything else writing in the meantime makes stale, and the commit then fails its compare and
     * swap. Reading under the write lock instead gives a current identity key, but only that one.
     */
    private CompletableFuture<Pair<Snapshot, LinkProperties>> commitMembers(List<String> paths,
                                                                            Set<String> writable,
                                                                            LinkProperties props,
                                                                            Map<PublicKeyHash, PublicKeyHash> rotatedSigners,
                                                                            Snapshot afterSplits) {
        Set<PublicKeyHash> split = afterSplits == null ?
                Collections.emptySet() :
                afterSplits.versions.keySet();
        return writeSynchronizer.applyComplexComputation(signer.publicKeyHash, signer,
                (v, c) -> updateSecretLinkAndRevoke(paths, writable, props, rotatedSigners, readAfresh(v, split), c));
    }

    /**
     * Write the new membership and, in the same update, rotate the keys of whatever the link no
     * longer gives: a removed member, one made read only, or every member when the password changes.
     */
    private CompletableFuture<Pair<Snapshot, LinkProperties>> updateSecretLinkAndRevoke(List<String> paths,
                                                                                        Set<String> writable,
                                                                                        LinkProperties props,
                                                                                        Map<PublicKeyHash, PublicKeyHash> rotatedSigners,
                                                                                        Snapshot v,
                                                                                        Committer c) {
        Set<String> candidates = new LinkedHashSet<>(paths);
        props.members.forEach(m -> candidates.add(m.path));
        return recordedLink(props.label, candidates, v)
                .thenCompose(old -> (old.isEmpty() ?
                        Futures.of(Collections.<LinkMember>emptyList()) :
                        linkMembers(old.get(), v))
                        .thenCompose(oldMembers -> {
                            boolean passwordChanged = old.isPresent() && ! old.get().userPassword.equals(props.userPassword);
                            List<LinkMember> lost = oldMembers.stream()
                                    .filter(m -> passwordChanged || ! paths.contains(m.path) || (m.writable && ! writable.contains(m.path)))
                                    .collect(Collectors.toList());
                            // or sending the link again after a rotation would bring a removed member back
                            Set<String> removed = new LinkedHashSet<>();
                            oldMembers.forEach(m -> removed.add(m.path));
                            old.ifPresent(o -> o.members.forEach(m -> removed.add(m.path)));
                            removed.removeAll(paths);
                            return Futures.reduceAll(removed, v,
                                            (s, path) -> sharedWithCache.removeSecretLink(PathUtil.get(path), props.label, s, c, network),
                                            (a, b) -> b)
                                    .thenApply(s -> new Pair<>(s, lost));
                        }))
                .thenCompose(cleared -> updateSecretLink(paths, writable, props, cleared.left, c)
                        .thenApply(p -> new Pair<>(p, cleared.right)))
                .thenCompose(pl -> {
                    Pair<Snapshot, LinkProperties> p = pl.left;
                    List<LinkMember> lost = pl.right;
                    return lost.isEmpty() ?
                            Futures.of(p) :
                            revokeLinkAccess(lost, rotatedSigners, p.left, c)
                                    // rotating sends this link again, which replaces the value we wrote
                                    .thenCompose(s -> currentLinkHash(props.label, s)
                                            .thenApply(h -> new Pair<>(s, p.right.withExisting(h))));
                })
                .thenApply(p -> new Pair<>(identityOnly(p.left), p.right));
    }

    /** What an update locked on our identity key hands back becomes that lock's state. Keeping another
     *  writer's version there (e.g. the home writer, which holds the link records) pins it, so the next
     *  identity-locked update after that writer moves on fails its compare and swap.
     */
    private Snapshot identityOnly(Snapshot s) {
        return new Snapshot(signer.publicKeyHash, s.get(signer.publicKeyHash));
    }

    private CompletableFuture<Optional<Multihash>> currentLinkHash(long label, Snapshot in) {
        PublicKeyHash id = signer.publicKeyHash;
        return in.withWriter(id, id, network)
                .thenCompose(v -> v.get(id).props.get().secretLinks.isEmpty() ?
                        Futures.of(Optional.<Multihash>empty()) :
                        v.get(id).props.get().getSecretLinkChamp(id, mirrorBat, network.dhtClient, crypto.hasher)
                                .thenCompose(champ -> champ.getValueHash(label)));
    }

    /** The write lock is on our identity key, so the state it hands back can still pin another
     *  writer at the version it had before a split moved a member into its own writing space.
     *  Dropping those lets the path resolution below retrieve them as they are now.
     */
    private Snapshot readAfresh(Snapshot v, Set<PublicKeyHash> split) {
        Snapshot res = v;
        for (PublicKeyHash w : split) {
            if (! w.equals(signer.publicKeyHash))
                res = res.remove(w);
        }
        return res;
    }

    private CompletableFuture<Snapshot> splitIntoOwnWritingSpace(Path toFile, Snapshot soFar) {
        return getByPath(toFile.getParent())
                .thenCompose(parent -> parent.get().getChild(toFile.getFileName().toString(), crypto.hasher, network)
                        .thenCompose(fopt -> shareWriteAccessWith(toFile, Collections.emptySet())))
                .thenApply(s -> soFar == null ? s : soFar.mergeAndOverwriteWith(s));
    }

    private CompletableFuture<Pair<Snapshot, LinkProperties>> updateSecretLink(List<String> paths,
                                                                               Set<String> writablePaths,
                                                                               LinkProperties props,
                                                                               Snapshot v1,
                                                                               Committer c) {
        // put encrypted secret link in champ on identity, champ root must have mirror bat to make it private
        PublicKeyHash id = signer.publicKeyHash;
        return Futures.combineAllInOrder(paths.stream()
                        .map(path -> capabilityForLink(path, writablePaths.contains(path), v1))
                        .collect(Collectors.toList()))
                .thenCompose(members -> {
                    List<AbsoluteCapability> caps = members.stream().map(m -> m.left).collect(Collectors.toList());
                    SecretLink res = new SecretLink(id, props.label, props.linkPassword);
                    String fullPassword = props.linkPassword + props.userPassword;
                    LinkProperties withMembers = props.withMembers(members.stream().map(m -> m.right).collect(Collectors.toList()));
                    return EncryptedCapability.createFromPassword(caps, res.labelString(), fullPassword, !props.userPassword.isEmpty(), crypto)
                            .thenApply(payload -> new SecretLinkTarget(payload, props.expiry, props.maxRetrievals))
                            .thenApply(UserContext::checkLinkFitsInABlock)
                            .thenCompose(value -> IpfsTransaction.call(id,
                                    tid -> v1.withWriter(id, id, network).thenCompose(v2 -> v2.get(id).props.get().addLink(signer, props.label, value,
                                                    props.existing.map(CborObject.CborMerkleLink::new), mirrorBat, tid, network.dhtClient, network.hasher)
                                            .thenCompose(p -> c.commit(id, signer, p.left, v2.get(id), tid)
                                                    // the champ is what resolves the link and the cache is owner side display,
                                                    // so commit the champ first: a crash between them under-reports membership
                                                    // rather than losing the link
                                                    .thenCompose(v3 -> recordLinkForEveryMember(withMembers.withExisting(Optional.of(p.right)),
                                                                    v2.mergeAndOverwriteWith(v3), c)
                                                            .thenApply(v4 -> new Pair<>(v4,
                                                                    withMembers.withExisting(Optional.of(p.right))))))), network.dhtClient));
                });
    }

    /** Re-sign one link of one file, keeping whatever membership it already has. */
    private CompletableFuture<Snapshot> updateSecretLink(String filePath, LinkProperties props, Snapshot v, Committer c) {
        List<String> paths = props.members.isEmpty() ?
                Collections.singletonList(filePath) :
                props.members.stream().map(m -> m.path).collect(Collectors.toList());
        Set<String> writable = props.members.isEmpty() ?
                (props.isLinkWritable ? new HashSet<>(paths) : Collections.emptySet()) :
                props.members.stream().filter(m -> m.writable).map(m -> m.path).collect(Collectors.toSet());
        return updateSecretLink(paths, writable, props, v, c).thenApply(x -> x.left);
    }

    /** The capability a member contributes to a link, and what the owner records about it. */
    private CompletableFuture<Pair<AbsoluteCapability, LinkMember>> capabilityForLink(String path,
                                                                                      boolean writable,
                                                                                      Snapshot v1) {
        return getByPath(path, v1)
                .thenApply(opt -> opt.orElseThrow(() -> new IllegalStateException("Couldn't retrieve " + path)))
                .thenApply(file -> {
                    boolean differentWriter = file.getPointer().getParentCap().writer
                            .map(parentWriter -> ! parentWriter.equals(file.writer())).orElse(false);
                    if (writable && ! differentWriter)
                        throw new IllegalStateException("To generate a writable secret link, the target must already be in a different writing space!");
                    AbsoluteCapability cap = writable ?
                            file.getLinkPointer().capability :
                            file.getPointer().capability.readOnly();
                    // A link carries one owner, and expiry, retrieval limits and revocation are all
                    // enforced against that owner's record. Someone else's file would resolve, since
                    // capabilities are self contained, but the wrong party would control it.
                    if (! cap.owner.equals(signer.publicKeyHash))
                        throw new IllegalStateException("A secret link can only contain your own files. "
                                + path + " belongs to someone else - ask them for a link to it.");
                    return new Pair<>(cap, LinkMember.build(path, cap));
                });
    }

    /**
     * The serialized link has to fit in one block, and a member is not a fixed size - a writable
     * capability with a BAT is 76 bytes larger than a bare read-only one. The count limit is what
     * the UI can explain; this is what actually protects the block.
     */
    private static SecretLinkTarget checkLinkFitsInABlock(SecretLinkTarget target) {
        int size = target.serialize().length;
        if (size > ContentAddressedStorage.MAX_BLOCK_SIZE)
            throw new IllegalStateException("This link is too large at " + size + " bytes (limit "
                    + ContentAddressedStorage.MAX_BLOCK_SIZE + "). Remove some items, or share a folder instead.");
        return target;
    }

    private CompletableFuture<Snapshot> recordLinkForEveryMember(LinkProperties props, Snapshot v, Committer c) {
        return Futures.reduceAll(props.members, v,
                (s, m) -> sharedWithCache.addSecretLink(PathUtil.get(m.path), props, s, c, network),
                (a, b) -> b);
    }
    @JsMethod
    public CompletableFuture<Snapshot> deleteSecretLink(long label, Path toFile, boolean isWritable) {
        return deleteSecretLinkFrom(label, Collections.singletonList(toFile.toString()));
    }

    /**
     * Delete a link, clear it from every path it contained, and rotate the keys of its members.
     *
     * Deleting the champ entry only stops new visitors: anyone who opened the link holds its
     * capabilities, so they are only revoked by rotating keys. The records go first, or the
     * rotation would send this link again. It is all one update, so a failure leaves the link as it was.
     */
    @JsMethod
    public CompletableFuture<Snapshot> deleteSecretLinkFrom(long label, List<String> memberPaths) {
        PublicKeyHash id = signer.publicKeyHash;
        Map<PublicKeyHash, PublicKeyHash> rotatedSigners = new HashMap<>();
        return getWriterQuotas(id).thenCompose(quotas -> writeSynchronizer.applyComplexUpdate(id, signer,
                        (v, c) -> recordedLink(label, memberPaths, v)
                                .thenCompose(recorded -> (recorded.isPresent() ?
                                        linkMembers(recorded.get(), v) :
                                        Futures.of(Collections.<LinkMember>emptyList()))
                                        .thenCompose(members -> {
                                            Set<String> recordedPaths = new LinkedHashSet<>(memberPaths);
                                            recorded.ifPresent(r -> r.members.forEach(m -> recordedPaths.add(m.path)));
                                            return forgetSecretLink(label, new ArrayList<>(recordedPaths), v, c)
                                                    .thenCompose(s -> revokeLinkAccess(members, rotatedSigners, s, c));
                                        }))
                                .thenApply(this::identityOnly))
                .thenCompose(res -> carryOverWriterQuotas(quotas, rotatedSigners).thenApply(x -> res)));
    }

    /** Delete a link without rotating anything, for a link that never handed out a capability */
    private CompletableFuture<Snapshot> forgetSecretLink(long label, List<String> memberPaths) {
        return writeSynchronizer.applyComplexUpdate(signer.publicKeyHash, signer,
                (v, c) -> forgetSecretLink(label, memberPaths, v, c).thenApply(this::identityOnly));
    }

    private CompletableFuture<Snapshot> forgetSecretLink(long label, List<String> memberPaths, Snapshot v, Committer c) {
        return deleteSecretLink(label, PathUtil.get(memberPaths.get(0)), v, c)
                .thenCompose(s -> Futures.reduceAll(memberPaths, s,
                        (snapshot, path) -> sharedWithCache.removeSecretLink(PathUtil.get(path), label, snapshot, c, network),
                        (x, y) -> y));
    }

    /** Delete every link that has expired, rotating the keys of what it held */
    @JsMethod
    public CompletableFuture<Integer> deleteExpiredSecretLinks() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        return getAllSecretLinks()
                .thenCompose(links -> Futures.reduceAll(links.stream()
                                .filter(l -> l.props.expiry.isPresent() && l.props.expiry.get().isBefore(now))
                                .collect(Collectors.toList()), 0,
                        // one that can't be deleted mustn't keep the others open
                        (n, l) -> Futures.asyncExceptionally(
                                () -> deleteSecretLinkFrom(l.props.label, Arrays.asList(l.paths())).thenApply(x -> n + 1),
                                t -> {
                                    LOG.log(Level.WARNING, "Couldn't delete an expired secret link", t);
                                    return Futures.of(n);
                                }),
                        (a, b) -> b));
    }

    /** The owner's record of a link, preferring one that knows its members */
    private CompletableFuture<Optional<LinkProperties>> recordedLink(long label, Collection<String> paths, Snapshot v) {
        return getUserRoot().thenCompose(home -> Futures.reduceAll(paths, Optional.<LinkProperties>empty(),
                (found, path) -> found.isPresent() && ! found.get().members.isEmpty() ?
                        Futures.of(found) :
                        sharedWithCache.getSharedWith(PathUtil.get(path), home.version.mergeAndOverwriteWith(v))
                                .thenApply(state -> {
                                    Optional<LinkProperties> here = state.links.stream()
                                            .filter(l -> l.label == label)
                                            .findFirst();
                                    return here.isPresent() && (found.isEmpty() || ! here.get().members.isEmpty()) ? here : found;
                                }),
                (a, b) -> b));
    }

    /** What a link holds now, read from the champ rather than the server so an expired link can still be read */
    private CompletableFuture<List<LinkMember>> linkMembers(LinkProperties props, Snapshot in) {
        PublicKeyHash id = signer.publicKeyHash;
        SecretLink link = props.toLink(id);
        return in.withWriter(id, id, network)
                .thenCompose(v -> v.get(id).props.get().secretLinks.isEmpty() ?
                        Futures.of(Optional.<SecretLinkTarget>empty()) :
                        v.get(id).props.get().getSecretLinkChamp(id, mirrorBat, network.dhtClient, crypto.hasher)
                                .thenCompose(champ -> champ.get(id, props.label)))
                .thenCompose(target -> target.isEmpty() ?
                        Futures.of(Collections.<AbsoluteCapability>emptyList()) :
                        target.get().decrypt(link.labelString(), props.linkPassword + props.userPassword, crypto))
                .thenCompose(caps -> Futures.combineAllInOrder(caps.stream()
                        .map(cap -> NetworkAccess.retrieveEntryPoint(new EntryPoint(cap, username), network)
                                .thenApply(r -> Optional.of(new LinkMember(r.getPath(), cap.isWritable())))
                                // a member that has since been deleted has no keys left to rotate
                                .exceptionally(t -> Optional.empty()))
                        .collect(Collectors.toList())))
                .thenApply(members -> members.stream().flatMap(Optional::stream).collect(Collectors.toList()));
    }

    /**
     * Rotate the keys of members a link no longer gives, then send every other share and link of
     * them again. Writable members get a new signer too. A read only member that is public anyway
     * is left alone, and anything published at or below a rotated path is published with its new cap.
     */
    private CompletableFuture<Snapshot> revokeLinkAccess(List<LinkMember> lost,
                                                         Map<PublicKeyHash, PublicKeyHash> rotatedSigners,
                                                         Snapshot in,
                                                         Committer c) {
        Map<String, Boolean> byPath = new LinkedHashMap<>();
        for (LinkMember m : lost)
            byPath.merge(m.path, m.writable, (a, b) -> a || b);
        // what lies in a folder that gets new keys here gets its own with it
        byPath.entrySet().removeIf(e -> byPath.entrySet().stream()
                .anyMatch(o -> (o.getValue() || ! e.getValue()) && e.getKey().startsWith(o.getKey() + "/")));
        return Futures.reduceAll(byPath.entrySet(), in,
                (s, e) -> rotateForLink(PathUtil.get(e.getKey()), e.getValue(), rotatedSigners, s, c),
                (a, b) -> b);
    }

    private CompletableFuture<Snapshot> rotateForLink(Path path,
                                                      boolean writable,
                                                      Map<PublicKeyHash, PublicKeyHash> rotatedSigners,
                                                      Snapshot s,
                                                      Committer c) {
        return (writable ? Futures.of(false) : isPublic(path, s)).thenCompose(isPublic -> isPublic ?
                Futures.of(s) :
                getByPath(path.toString(), s).thenCompose(fileOpt -> fileOpt.isEmpty() ?
                        Futures.of(s) :
                        getByPath(path.getParent().toString(), s)
                                // the parent can be in a writing space that s hasn't got to yet
                                .thenCompose(parent -> s.withWriter(parent.get().owner(), parent.get().writer(), network)
                                        .thenCompose(v -> rotateAllKeys(fileOpt.get(), parent.get(), writable, rotatedSigners, v, c)))
                                .thenCompose(s2 -> reSendAllSharesAndLinksRecursive(path, s2, c))
                                .thenCompose(s3 -> updatePublishedCaps(path, s3, c))));
    }

    private CompletableFuture<Optional<InodeFileSystem>> publicCaps(Snapshot in) {
        PublicKeyHash id = signer.publicKeyHash;
        return in.withWriter(id, id, network).thenCompose(v -> {
            Optional<Multihash> publicData = v.get(id).props.get().publicData;
            if (publicData.isEmpty())
                return Futures.of(Optional.<InodeFileSystem>empty());
            return network.dhtClient.get(id, (Cid) publicData.get(), Optional.empty())
                    .thenCompose(rootCbor -> InodeFileSystem.build(id, rootCbor.get(), crypto.hasher, network.dhtClient))
                    .thenApply(Optional::of);
        });
    }

    /** Whether this path or an ancestor is published */
    private CompletableFuture<Boolean> isPublic(Path path, Snapshot s) {
        return publicCaps(s).thenCompose(pubCaps -> pubCaps.isEmpty() ?
                Futures.of(false) :
                pubCaps.get().getByPath(path.toString())
                        .thenApply(res -> res.isPresent() && res.get().left.cap.isPresent()));
    }

    /** Publish anything published at or below this path again, with the caps its keys have now */
    private CompletableFuture<Snapshot> updatePublishedCaps(Path path, Snapshot in, Committer c) {
        PublicKeyHash id = signer.publicKeyHash;
        return publicCaps(in).thenCompose(pubCapsOpt -> {
            if (pubCapsOpt.isEmpty())
                return Futures.of(in);
            InodeFileSystem pubCaps = pubCapsOpt.get();
            return publishedAt(pubCaps, path)
                    .thenCompose(at -> publishedBelow(pubCaps, path.toString())
                            .thenApply(below -> {
                                List<String> res = new ArrayList<>();
                                if (at.isPresent() && at.get().cap.isPresent())
                                    res.add(path.toString());
                                res.addAll(below);
                                return res;
                            }))
                    .thenCompose(published -> published.isEmpty() ?
                            Futures.of(in) :
                            in.withWriter(id, id, network).thenCompose(v -> IpfsTransaction.call(id,
                                    tid -> Futures.reduceAll(published, pubCaps,
                                                    (caps, p) -> pubCaps.getByPath(p)
                                                            .thenCompose(existing -> getByPath(p, v)
                                                                    .thenCompose(f -> f.isEmpty() ?
                                                                            Futures.of(caps) :
                                                                            caps.addCap(id, signer, p, f.get().getPointer().capability.readOnly(),
                                                                                    existing.flatMap(e -> e.left.link), tid))),
                                                    (a, b) -> b)
                                            .thenCompose(updated -> network.dhtClient.put(id, signer, updated.serialize(), crypto.hasher, tid))
                                            .thenCompose(newRoot -> c.commit(id, signer, v.get(id).props.get().withPublicRoot(newRoot), v.get(id), tid))
                                            .thenApply(v::mergeAndOverwriteWith), network.dhtClient)));
        });
    }

    public CompletableFuture<Snapshot> deleteSecretLink(long label, Path toFile, Snapshot in, Committer c) {
        PublicKeyHash id = signer.publicKeyHash;
        return in.withWriter(id, id, network).thenCompose(v -> IpfsTransaction.call(id,
                tid -> {
                    WriterData intial = v.get(id).props.get();
                    return intial.removeLink(signer, label, mirrorBat, tid, network.dhtClient, network.hasher)
                            .thenCompose(wd -> wd.equals(intial) ? Futures.of(v) : c.commit(id, signer, wd, v.get(id), tid))
                            .thenApply(res -> v.mergeAndOverwriteWith(res));
                }, network.dhtClient));
    }

    public static CompletableFuture<AbsoluteCapability> getPublicCapability(Path originalPath, NetworkAccess network) {
        return getPublished(originalPath, network).thenApply(p -> p.right.cap.get());
    }

    /** The link the closest published ancestor of this path is published through. */
    public static CompletableFuture<SecretLink> getPublishedLink(Path originalPath, NetworkAccess network) {
        return getPublished(originalPath, network).thenApply(p -> {
            if (p.right.link.isEmpty())
                throw new IllegalStateException(originalPath.getName(0) + " published this before public links existed,"
                        + " and has to publish it again");
            return p.right.link.get().toLink(p.left);
        });
    }

    /** The owner, and the closest published ancestor of this path. */
    private static CompletableFuture<Pair<PublicKeyHash, InodeCap>> getPublished(Path originalPath, NetworkAccess network) {
        String ownerName = originalPath.getName(0).toString();

        return network.coreNode.getPublicKeyHash(ownerName).thenCompose(ownerOpt -> {
            if (!ownerOpt.isPresent())
                throw new IllegalStateException("Owner doesn't exist for path " + originalPath);
            return getPublished(ownerOpt.get(), originalPath, network);
        });
    }

    private static CompletableFuture<Pair<PublicKeyHash, InodeCap>> getPublished(PublicKeyHash owner, Path originalPath, NetworkAccess network) {
        String ownerName = originalPath.getName(0).toString();
        return WriterData.getWriterData(owner, owner, network.mutable, network.dhtClient).thenCompose(userData -> {
            Optional<Multihash> publicData = userData.props.get().publicData;
            if (! publicData.isPresent())
                throw new IllegalStateException("User " + ownerName + " has not made any files public.");

            return network.dhtClient.get(owner, (Cid)publicData.get(), Optional.empty())
                    .thenCompose(rootCbor -> InodeFileSystem.build(owner, rootCbor.get(), network.hasher, network.dhtClient))
                    .thenCompose(publicCaps -> publicCaps.getByPath(originalPath.toString()))
                    .thenApply(resOpt -> {
                        if (resOpt.isEmpty() || resOpt.get().left.cap.isEmpty())
                            throw new IllegalStateException("User " + ownerName + " has not published a file at " + originalPath);
                        return new Pair<>(owner, resOpt.get().left);
                    });
        });
    }

    /** The file published at this path.
     *
     *  getPublicCapability stops at the closest published ancestor, so the capability it hands back
     *  is often for a directory above this path. Resolving the rest of the path through that
     *  capability is what separates the file that was asked for from the ancestor holding it.
     */
    public static CompletableFuture<Optional<FileWrapper>> getPublicFile(Path file,
                                                                         NetworkAccess network,
                                                                         Crypto crypto) {
        FileProperties.ensureValidParsedPath(file);
        return getPublicCapability(file, network)
                .thenCompose(cap -> buildTrieFromCap(cap, TrieNodeImpl.empty(), network, crypto)
                        .thenCompose(t -> t.getByPath(file.toString(), crypto.hasher, network)));
    }

    /** The file this owner published at this path, with the owner given rather than looked up by name. */
    public static CompletableFuture<Optional<FileWrapper>> getPublicFile(PublicKeyHash owner,
                                                                         Path file,
                                                                         NetworkAccess network,
                                                                         Crypto crypto) {
        FileProperties.ensureValidParsedPath(file);
        return getPublished(owner, file, network)
                .thenCompose(p -> buildTrieFromCap(p.right.cap.get(), TrieNodeImpl.empty(), network, crypto)
                        .thenCompose(t -> t.getByPath(file.toString(), crypto.hasher, network)));
    }

    @JsMethod
    public CompletableFuture<Optional<FileWrapper>> getPublicFile(Path file) {
        return getPublicFile(file, network, crypto)
                .exceptionally(e -> Optional.empty());
    }

    @JsMethod
    public CompletableFuture<String> getEntryPath() {
        if (username != null)
            return CompletableFuture.completedFuture("/");
        // a link with several items lands on the first of them, which the trie cannot tell us:
        // every member is mounted at its own path and a listing of those is ordered by name
        if (linkEntryPath.isPresent())
            return CompletableFuture.completedFuture(linkEntryPath.get());

        CompletableFuture<Optional<FileWrapper>> dir = getByPath("/");
        return dir.thenCompose(opt -> getLinkPath(opt.get()))
                .thenApply(path -> path.substring(1)); // strip off extra slash at root
    }

    private CompletableFuture<String> getLinkPath(FileWrapper file) {
        if (!file.isDirectory())
            return CompletableFuture.completedFuture("");
        return file.getChildren(crypto.hasher, network)
                .thenCompose(children -> {
                    if (children.size() != 1)
                        return CompletableFuture.completedFuture(file.getName());
                    FileWrapper child = children.stream().findAny().get();
                    if (child.isReadable()) // case where a directory was shared with exactly one direct child
                        return CompletableFuture.completedFuture(file.getName() + (child.isDirectory() ?
                                "/" + child.getName() : ""));
                    return getLinkPath(child)
                            .thenApply(p -> file.getName() + (p.length() > 0 ? "/" + p : ""));
                });
    }

    private CompletableFuture<UserContext> init(Consumer<String> progressCallback) {
        progressCallback.accept("Retrieving Friends");
        return writeSynchronizer.getValue(signer.publicKeyHash, signer.publicKeyHash)
                .thenCompose(wd -> time(() -> createFileTree(entrie, username, network, crypto), "Creating filetree")
                        .thenApply(root -> {
                            this.entrie = root;
                            return this;
                        })
                );
    }

    private static CompletableFuture<Optional<BatWithId>> getMirrorBat(String username,
                                                                       RequestAuthoriser authoriser,
                                                                       SymmetricKey loginRoot,
                                                                       NetworkAccess network) {
        return Futures.asyncExceptionally(
                        () -> authoriser.withSignedRequest(Constants.BATS_URL + "getUserBats", auth -> network.batCave.getUserBats(username, auth))
                                .thenApply(bats -> {
                                    if (!bats.isEmpty() && network.batCache.isPresent())
                                        network.batCache.get().setUserBats(username, bats, loginRoot);
                                    return bats;
                                }),
                        t -> {
                            if (network.batCache.isPresent() &&
                            (t.toString().contains("ConnectException") || t.toString().contains("RateLimitException")
                                    || t.toString().contains("TooManyRequestsException")))
                                return network.batCache.get().getUserBats(username, loginRoot);
                            return Futures.errored(t);
                        })
                .thenApply(bats -> bats.isEmpty() ?
                        Optional.empty() :
                        Optional.of(bats.get(bats.size() - 1)));
    }

    public CompletableFuture<Optional<BatWithId>> getMirrorBat() {
        return getMirrorBat(username, authoriser, rootKey, network);
    }

    @JsMethod
    public CompletableFuture<Optional<BatId>> ensureMirrorId() {
        Optional<BatId> mirrorBatId = mirrorBatId();
        if (mirrorBatId.isPresent())
            return Futures.of(mirrorBatId);
        return getMirrorBat()
                .thenCompose(current -> {
                    if (current.isPresent())
                        return Futures.of(current.map(BatWithId::id));
                    // generate a mirror bat
                    Bat mirror = Bat.random(crypto.random);
                    return BatId.sha256(mirror, crypto.hasher)
                            .thenCompose(id -> network.batCave.addBat(username, id, mirror, signer)
                                    .thenApply(b -> Optional.of(id)));
                });
    }

    public Optional<BatId> mirrorBatId() {
        return mirrorBat.map(BatWithId::id);
    }

    public CompletableFuture<FileWrapper> getSharingFolder() {
        return getByPath("/" + username + "/shared").thenApply(opt -> opt.get());
    }

    /**
     *
     * @return The pending storage requests on the server we are talking to if we are an admin
     */
    @JsMethod
    public CompletableFuture<List<DecodedSpaceRequest>> getAndDecodePendingSpaceRequests() {
        return getPendingSpaceRequests().thenCompose(this::decodeSpaceRequests);
    }

    /**
     *
     * @return The pending storage requests on the server we are talking to if we are an admin
     */
    @JsMethod
    public CompletableFuture<List<SpaceUsage.LabelledSignedSpaceRequest>> getPendingSpaceRequests() {
        return authoriser.withSignedTime(Constants.ADMIN_URL + HttpInstanceAdmin.PENDING,
                signedTime -> network.dhtClient.id()
                        .thenCompose(id -> network.instanceAdmin.getPendingSpaceRequests(signer.publicKeyHash, id, signedTime)));
    }

    /**
     *
     * @return the signup tokens nobody has used yet, if we are an admin
     */
    @JsMethod
    public CompletableFuture<List<String>> listSignupTokens() {
        return authoriser.withSignedRequest(Constants.ADMIN_URL + HttpInstanceAdmin.LIST_TOKENS,
                signedRequest -> network.instanceAdmin.listSignupTokens(signer.publicKeyHash, signedRequest));
    }

    /**
     *
     * @param token an unused signup token to withdraw, if we are an admin
     * @return whether there was such a token
     */
    @JsMethod
    public CompletableFuture<Boolean> revokeSignupToken(String token) {
        return new TimeLimitedClient.SignedRequest(Constants.ADMIN_URL + HttpInstanceAdmin.REVOKE_TOKEN + "/" + token, System.currentTimeMillis())
                .sign(signer.secret)
                .thenCompose(signedRequest -> network.instanceAdmin.revokeSignupToken(signer.publicKeyHash, token, signedRequest));
    }

    /**
     *
     * @return whether we are an admin on the server we are connected to
     */
    @JsMethod
    public CompletableFuture<Boolean> isAdmin() {
        return authoriser.withSignedRequest(Constants.ADMIN_URL + HttpInstanceAdmin.IS_ADMIN,
                signedRequest -> network.instanceAdmin.isAdmin(signer.publicKeyHash, signedRequest));
    }

    /**
     *
     * @param count how many single use signup tokens to create, if we are an admin
     * @return the new tokens, each of which lets one new user sign up
     */
    @JsMethod
    public CompletableFuture<List<String>> createSignupTokens(int count) {
        return TimeLimitedClient.SignedRequest.now(Constants.ADMIN_URL + HttpInstanceAdmin.TOKENS, InstanceAdmin.signupTokensParams(count))
                .sign(signer.secret)
                .thenCompose(signedRequest -> network.dhtClient.id()
                        .thenCompose(id -> network.instanceAdmin.createSignupTokens(signer.publicKeyHash, id, signedRequest, count)));
    }

    /**
     *
     * @param in raw space requests
     * @return raw space requests paired with their decoded request
     */
    @JsMethod
    public CompletableFuture<List<DecodedSpaceRequest>> decodeSpaceRequests(List<QuotaControl.LabelledSignedSpaceRequest> in) {
        return DecodedSpaceRequest.decodeSpaceRequests(in, network.coreNode, network.dhtClient);
    }

    /**
     *
     * @param req
     * @return true when completed successfully
     */
    @JsMethod
    public CompletableFuture<Boolean> approveSpaceRequest(DecodedSpaceRequest req) {
        return signer.secret.signMessage(req.source.serialize(), SigningDomain.SPACE_REQUEST_APPROVAL)
                .thenCompose(adminSignedRequest -> network.dhtClient.id()
                        .thenCompose(instanceId -> network.instanceAdmin
                                .approveSpaceRequest(signer.publicKeyHash, instanceId, adminSignedRequest)));
    }

    /**
     *
     * @param req
     * @return true when completed successfully
     */
    @JsMethod
    public CompletableFuture<Boolean> rejectSpaceRequest(DecodedSpaceRequest req) {
        return signer.secret.signMessage(req.source.toRejection().serialize(), SigningDomain.SPACE_REQUEST_REJECTION)
                .thenCompose(signedRejection -> network.dhtClient.id()
                        .thenCompose(instanceId -> network.instanceAdmin
                                .rejectSpaceRequest(signer.publicKeyHash, instanceId, signedRejection)));
    }

    @JsMethod
    public CompletableFuture<PaymentProperties> getPaymentProperties(boolean newClientSecret) {
        return authoriser.withSignedTime(SpaceUsage.PAYMENT_PROPERTIES_PATH,
                signedTime -> network.spaceUsage.getPaymentProperties(signer.publicKeyHash, newClientSecret, signedTime));
    }

    /**
     *
     * @return The maximum amount of space this user is allowed to use in bytes
     */
    @JsMethod
    public CompletableFuture<Long> getQuota() {
        return authoriser.withSignedTime(SpaceUsage.QUOTA_PATH,
                signedTime -> network.spaceUsage.getQuota(signer.publicKeyHash, signedTime));
    }

    /**
     *
     * @return The total amount of space used by this account in bytes
     */
    @JsMethod
    public CompletableFuture<Long> getSpaceUsage(boolean localUsage) {
        return authoriser.withSignedTime(SpaceUsage.USAGE_PATH,
                signedTime -> network.spaceUsage.getUsage(signer.publicKeyHash, signedTime, localUsage));
    }

    /**
     *
     * @return true when completed successfully
     */
    @JsMethod
    public CompletableFuture<PaymentProperties> requestSpace(long requestedQuota, boolean annual) {
        return network.spaceUsage.requestQuota(username, signer, requestedQuota, annual);
    }

    @JsMethod
    public CompletableFuture<Boolean> isRegistered() {
        LOG.info("isRegistered");
        return network.coreNode.getUsername(signer.publicKeyHash).thenApply(registeredUsername -> {
            LOG.info("got username \"" + registeredUsername + "\"");
            return this.username.equals(registeredUsername);
        });
    }

    @JsMethod
    public CompletableFuture<Boolean> isAvailable() {
        return network.coreNode.getPublicKeyHash(username)
                .thenApply(publicKey -> !publicKey.isPresent());
    }

    public CompletableFuture<LocalDate> getUsernameClaimExpiry() {
        return network.coreNode.getChain(username)
                .thenApply(chain -> chain.get(chain.size() - 1).claim.expiry);
    }

    public CompletableFuture<Boolean> usernameIsExpired() {
        return network.coreNode.getChain(username)
                .thenApply(chain -> UserPublicKeyLink.isExpiredClaim(chain.get(chain.size() - 1)));
    }

    public CompletableFuture<Boolean> renewUsernameClaim(LocalDate expiry) {
        return renewUsernameClaim(username, signer, expiry, crypto.hasher, network);
    }

    private static CompletableFuture<Boolean> signupWithRetry(UserPublicKeyLink chain,
                                                              Function<ProofOfWork, CompletableFuture<Optional<RequiredDifficulty>>> signup,
                                                              Hasher hasher,
                                                              Consumer<String> progressCallback) {
        byte[] data = new CborObject.CborList(Arrays.asList(chain)).serialize();
        return time(() -> hasher.generateProofOfWork(ProofOfWork.MIN_DIFFICULTY, data), "Proof of work")
                .thenCompose(signup)
                .thenCompose(diff -> {
                    if (diff.isPresent()) {
                        progressCallback.accept("The server is currently under load, retrying...");
                        return time(() -> hasher.generateProofOfWork(diff.get().requiredDifficulty, data), "Proof of work")
                                .thenCompose(signup)
                                .thenApply(d -> {
                                    if (d.isPresent())
                                        throw new IllegalStateException("Server is under load please try again later");
                                    return true;
                                });
                    }
                    return Futures.of(true);
                });
    }

    /** Our home server's approval, for the PKI, of our rotation to a new identity, after our login checks there. A
     *  server that can't give one gives none, which a PKI that doesn't ask for one doesn't need.
     */
    private CompletableFuture<String> rotationApproval(PublicKeyHash newOwner,
                                                       SigningKeyPair login,
                                                       Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa) {
        return TimeLimitedClient.signNow(login.secretSigningKey)
                .thenCompose(auth -> rotationApproval(new IdentityRouting.ApprovalRequest(username, newOwner,
                        login.publicSigningKey, auth, Optional.empty()), login, mfa))
                .exceptionally(t -> {
                    LOG.info("Our server gave no approval of our rotation: " + t.getMessage());
                    return "";
                });
    }

    private CompletableFuture<String> rotationApproval(IdentityRouting.ApprovalRequest req,
                                                       SigningKeyPair login,
                                                       Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa) {
        return network.identityRouting.approveRotation(req).thenCompose(approval -> {
            if (approval.token.isPresent())
                return Futures.of(approval.token.get());
            if (req.mfa.isPresent())
                throw new IllegalStateException("Server rejected second factor auth");
            return mfa.apply(approval.secondFactor.get())
                    .thenCompose(resp -> TimeLimitedClient.signNow(login.secretSigningKey)
                            .thenCompose(auth -> rotationApproval(req.withAuth(auth, resp), login, mfa)));
        });
    }

    public static CompletableFuture<Boolean> updateChainWithRetry(String username,
                                                                   List<UserPublicKeyLink> claimChain,
                                                                   String token,
                                                                   Hasher hasher,
                                                                   NetworkAccess network,
                                                                   Consumer<String> progressCallback) {
        byte[] data = new CborObject.CborList(claimChain).serialize();
        return time(() -> hasher.generateProofOfWork(ProofOfWork.MIN_DIFFICULTY, data), "Proof of work")
                .thenCompose(proof -> network.coreNode.updateChain(username, claimChain, proof, token))
                .thenCompose(diff -> {
                    if (diff.isPresent()) {
                        progressCallback.accept("The server is currently under load, retrying...");
                        return time(() -> hasher.generateProofOfWork(diff.get().requiredDifficulty, data), "Proof of work")
                                .thenCompose(proof -> network.coreNode.updateChain(username, claimChain, proof, token))
                                .thenApply(d -> {
                                    if (d.isPresent())
                                        throw new IllegalStateException("Server is under load please try again later");
                                    return true;
                                });
                    }
                    return Futures.of(true);
                });
    }

    public static CompletableFuture<Boolean> updateHostInPki(String username,
                                                             SigningPrivateKeyAndPublicHash signer,
                                                             LocalDate expiry,
                                                             Multihash newHost,
                                                             Hasher hasher,
                                                             NetworkAccess network) {
        LOG.info("updating host for username: " + username + " to " + newHost);
        return network.coreNode.getChain(username).thenCompose(existing -> {
            List<Multihash> storage = Arrays.asList(new Cid(1, Cid.Codec.LibP2pKey, newHost.type, newHost.getHash()));
            return UserPublicKeyLink.Claim.build(username, signer.secret, expiry, storage).thenCompose(newClaim -> {
                List<UserPublicKeyLink> updated = new ArrayList<>(existing.subList(0, existing.size() - 1));
                updated.add(new UserPublicKeyLink(signer.publicKeyHash, newClaim, Optional.empty()));
                return updateChainWithRetry(username, updated, "", hasher, network, x -> {
                });
            });
        });
    }

    public static CompletableFuture<Boolean> renewUsernameClaim(String username,
                                                                SigningPrivateKeyAndPublicHash signer,
                                                                LocalDate expiry,
                                                                Hasher hasher,
                                                                NetworkAccess network) {
        LOG.info("renewing username: " + username + " with expiry " + expiry);
        return network.coreNode.getChain(username).thenCompose(existing -> {
            UserPublicKeyLink last = existing.get(existing.size() - 1);
            List<Multihash> storage = last.claim.storageProviders;
            return UserPublicKeyLink.Claim.build(username, signer.secret, expiry, storage).thenCompose(newClaim -> {
                List<UserPublicKeyLink> updated = new ArrayList<>(existing.subList(0, existing.size() - 1));
                updated.add(new UserPublicKeyLink(signer.publicKeyHash, newClaim, Optional.empty()));
                return updateChainWithRetry(username, updated, "", hasher, network, x -> {
                });
            });
        });
    }

    public CompletableFuture<SecretGenerationAlgorithm> getKeyGenAlgorithm() {
        return getWriterData(network, signer.publicKeyHash, signer.publicKeyHash)
                .thenApply(wd -> wd.props.get().generationAlgorithm
                        .orElseThrow(() -> new IllegalStateException("No login algorithm specified in user data!")));
    }

    public CompletableFuture<Optional<PublicKeyHash>> getNamedKey(String name) {
        return getWriterData(network, signer.publicKeyHash, signer.publicKeyHash)
                .thenApply(wd -> wd.props.get().namedOwnedKeys.get(name))
                .thenApply(res -> Optional.ofNullable(res).map(p -> p.ownedKey));
    }

    @JsMethod
    public CompletableFuture<UserContext> changePassword(String oldPassword,
                                                         String newPassword,
                                                         Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa) {
        return getKeyGenAlgorithm().thenCompose(alg -> {
            if (oldPassword.equals(newPassword))
                throw new IllegalStateException("You must change to a different password.");
            // Use a new salt, and if this is a legacy account with generated boxer, remove it from generation and use
            // a new generated identity independent of the password
            SecretGenerationAlgorithm newAlgorithm = SecretGenerationAlgorithm.withNewSalt(alg, crypto.random).withoutBoxerOrIdentity();
            // set claim expiry to two months from now
            return changePassword(oldPassword, newPassword, alg, newAlgorithm, LocalDate.now().plusMonths(2), mfa)
                    .thenCompose(UserContext::revokeOtherSessions);
        });
    }

    /** Auth keys of other sessions stop working; this one registers a new key when it next needs one */
    private static CompletableFuture<UserContext> revokeOtherSessions(UserContext context) {
        return Futures.asyncExceptionally(
                () -> new TimeLimitedClient.SignedRequest(Account.REVOKE_AUTH_KEYS_PATH, System.currentTimeMillis())
                        .sign(context.signer.secret)
                        .thenCompose(signed -> context.network.account.revokeAuthKeys(context.username, signed))
                        .thenApply(done -> {
                            context.authoriser.revoked();
                            return context;
                        }),
                t -> {
                    LOG.log(Level.INFO, "Couldn't revoke auth keys: " + t.getMessage());
                    return Futures.of(context);
                });
    }

    public CompletableFuture<UserContext> changePassword(String oldPassword,
                                                         String newPassword,
                                                         SecretGenerationAlgorithm existingAlgorithm,
                                                         SecretGenerationAlgorithm newAlgorithm,
                                                         LocalDate expiry,
                                                         Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa) {
        return changePassword(oldPassword, newPassword, existingAlgorithm, newAlgorithm, expiry, mfa, Collections.emptyMap());
    }

    /**
     * @param ownedSigners the keys besides our home's writer that a legacy account's new identity is to own
     */
    private CompletableFuture<UserContext> changePassword(String oldPassword,
                                                          String newPassword,
                                                          SecretGenerationAlgorithm existingAlgorithm,
                                                          SecretGenerationAlgorithm newAlgorithm,
                                                          LocalDate expiry,
                                                          Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                          Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> ownedSigners) {
        LOG.info("Changing password and setting expiry to: " + expiry);
        // the peergos user is legacy whatever its algorithm
        boolean isLegacy = legacyAccount || existingAlgorithm.generateBoxerAndIdentity();
        if (! isLegacy && newAlgorithm.generateBoxerAndIdentity())
            throw new IllegalStateException("Cannot migrate from an upgraded style account to a legacy style account!");

        return UserUtil.generateUser(username, oldPassword, crypto, existingAlgorithm)
                .thenCompose(existingLogin -> {
                    SecretSigningKey existingLoginSecret = existingLogin.getUser().secretSigningKey;
                    if (isLegacy && !existingLoginSecret.equals(this.signer.secret))
                        throw new IllegalArgumentException("Incorrect existing password during change password attempt!");

                    return UserUtil.generateUser(username, newPassword, crypto, newAlgorithm)
                            .thenCompose(updatedLogin -> {
                                PublicSigningKey newLoginPublicKey = updatedLogin.getUser().publicSigningKey;
                                PublicKeyHash existingOwner = ContentAddressedStorage.hashKey(existingLogin.getUser().publicSigningKey);
                                if (! isLegacy) {
                                    // identity doesn't change here, just need to update the secret UserStaticData
                                    return getLoginData(username, existingLogin.getUser().publicSigningKey, existingLoginSecret,
                                            existingLogin.getRoot(), mfa, false, false, network)
                                            .thenApply(p -> p.right).thenCompose(entry -> {
                                        UserStaticData updatedEntry = new UserStaticData(entry, updatedLogin.getRoot());
                                        // need to commit new login algorithm too in the same call
                                        return WriterData.getWriterData(signer.publicKeyHash, signer.publicKeyHash, network.mutable, network.dhtClient).thenCompose(cwd -> {
                                            WriterData newIdBlock = cwd.props.get().withAlgorithm(newAlgorithm);
                                            byte[] rawBlock = newIdBlock.serialize();
                                            return crypto.hasher.sha256(rawBlock).thenCompose(blockHash -> {
                                                return signer.secret.signMessage(blockHash, SigningDomain.BLOCK)
                                                        .thenCompose(signed -> {
                                                            OpLog.BlockWrite blockWrite = new OpLog.BlockWrite(signer.publicKeyHash, signed, rawBlock, false, Optional.empty());
                                                            MaybeMultihash newHash = MaybeMultihash.of(new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, blockHash));
                                                            PointerUpdate pointerCas = new PointerUpdate(cwd.hash, newHash, PointerUpdate.increment(cwd.sequence));
                                                            return signer.secret.signMessage(pointerCas.serialize(), SigningDomain.POINTER)
                                                                    .thenCompose(signedCas -> {
                                                                        OpLog.PointerWrite pointerWrite = new OpLog.PointerWrite(signer.publicKeyHash, signedCas);
                                                                        LoginData updatedLoginData = new LoginData(username, updatedEntry, newLoginPublicKey, Optional.of(new Pair<>(blockWrite, pointerWrite)));
                                                                        return network.account.setLoginData(updatedLoginData, signer, false)
                                                                                .thenCompose(b -> {
                                                                                    if (! b)
                                                                                        throw new IllegalStateException("Couldn't change password! Your old password is still active.");
                                                                                    return UserContext.login(username, newIdBlock, entry,
                                                                                        signer, entry.boxer.get(), updatedLogin.getRoot(), new Pair<>(pointerCas, newIdBlock.toCbor()), network.clear(), crypto, p -> {}, Optional.empty());
                                                                                });
                                                                    });
                                                        });
                                            });
                                        });
                                    });
                                }
                                // upgrading a legacy account to new style
                                BoxingKeyPair newBoxingKeypair = newAlgorithm.generateBoxerAndIdentity() ? updatedLogin.getBoxingPair() : boxer;
                                return legacyUpgradeIdentity().thenCompose(newIdentityPair -> existingLoginSecret.signMessage(newIdentityPair.publicSigningKey.serialize(), SigningDomain.SIGNING_KEY)
                                        .thenCompose(signed -> IpfsTransaction.call(existingOwner,
                                                tid -> network.dhtClient.putSigningKey(
                                                        signed,
                                                        existingOwner,
                                                        newIdentityPair.publicSigningKey,
                                                        tid),
                                                network.dhtClient
                                        )).thenCompose(newIdentityHash -> {
                                            SigningPrivateKeyAndPublicHash newIdentity =
                                                    new SigningPrivateKeyAndPublicHash(newIdentityHash, newIdentityPair.secretSigningKey);
                                            Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> ownedKeys = new HashMap<>(ownedSigners);
                                            return getUserRoot().thenCompose(homeDir -> {
                                                // If we ever implement plausibly deniable dual (N) login this will need to include all the other keys
                                                ownedKeys.put(homeDir.writer(), homeDir.signingPair());

                                                // auth new key by adding to existing writer data first
                                                return OwnerProof.build(newIdentity, signer.publicKeyHash).thenCompose(proof -> {
                                                    return writeSynchronizer.applyUpdate(signer.publicKeyHash, signer, (wd, tid) ->
                                                                    // new identities that earlier changes, interrupted, never got to
                                                                    wd.directOwnedKeys(signer.publicKeyHash, network.dhtClient, network.hasher)
                                                                            .thenCompose(direct -> abandonedIdentities(wd, direct.stream()
                                                                                    .filter(k -> ! ownedKeys.containsKey(k))
                                                                                    .collect(Collectors.toSet())))
                                                                            .thenCompose(abandoned -> Futures.reduceAll(abandoned, wd,
                                                                                    (w, k) -> w.removeOwnedKey(signer.publicKeyHash, signer, k, network.dhtClient, network.hasher),
                                                                                    (a, b) -> b))
                                                                            .thenCompose(cleaned -> cleaned.addOwnedKey(signer.publicKeyHash, signer, proof, network.dhtClient, network.hasher)))
                                                            .thenCompose(version -> version.get(signer).props.get().changeKeys(username,
                                                                    signer,
                                                                    newIdentity,
                                                                    newIdentityPair,
                                                                    newLoginPublicKey,
                                                                    newBoxingKeypair,
                                                                    existingLogin.getRoot(),
                                                                    updatedLogin.getRoot(),
                                                                    newAlgorithm,
                                                                    ownedKeys,
                                                                    network)).thenCompose(writerData -> {
                                                                return network.coreNode.getChain(username).thenCompose(existing -> {
                                                                    List<Multihash> storage = existing.get(existing.size() - 1).claim.storageProviders;
                                                                    return UserPublicKeyLink.createChain(signer, newIdentity, username, expiry, storage).thenCompose(claimChain ->
                                                                                    rotationApproval(newIdentity.publicKeyHash, updatedLogin.getUser(), mfa)
                                                                                            .thenCompose(approval -> updateChainWithRetry(username, claimChain, approval, crypto.hasher, network, x -> {
                                                                                            })))
                                                                            .thenCompose(updatedChain -> {
                                                                                if (!updatedChain)
                                                                                    throw new IllegalStateException("Couldn't register new public keys during password change!");

                                                                                return UserContext.signIn(username, newPassword, mfas -> null, network, crypto);
                                                                            });
                                                                });
                                                            });
                                                });
                                            });
                                        }));
                            });
                });
    }

    /** A legacy account's new identity: SLH-DSA if we make those and our home server can take its signatures */
    private CompletableFuture<SigningKeyPair> legacyUpgradeIdentity() {
        if (! SigningKeyPair.SLHDSA_IDENTITIES)
            return Futures.of(SigningKeyPair.random(crypto.random, crypto.signer));
        return authoriser.homeAcceptsAuthKeys()
                .thenApply(newEnough -> newEnough ?
                        SigningKeyPair.randomSlhdsa(crypto.random, crypto.slhdsa) :
                        SigningKeyPair.random(crypto.random, crypto.signer));
    }

    private static CompletableFuture<TrieNode> createEntryDirectory(SigningPrivateKeyAndPublicHash owner,
                                                                    String directoryName,
                                                                    UserStaticData current,
                                                                    PublicSigningKey loginPublic,
                                                                    SymmetricKey userRootKey,
                                                                    Optional<BatId> mirrorBatId,
                                                                    NetworkAccess network,
                                                                    Crypto crypto) {
        long t1 = System.currentTimeMillis();
        SigningKeyPair writer = SigningKeyPair.randomWriter(crypto);
        LOG.info("Random User generation took " + (System.currentTimeMillis() - t1) + " mS");
        // Steps (All in 1 transaction):
        // 1. Add signing key authorised by owner
        // 2. Commit authorisation for writer to owner WriterData
        // 3. Add empty WriterData for writer
        // 4. Add root directory writer's WriterData
        // 5. Add entry point to root dir to owner WriterData's UserStaticData (legacy account) or LoginData

        byte[] rootMapKey = crypto.random.randomBytes(32); // root will be stored under this label
        Optional<Bat> rootBat = Optional.of(Bat.random(crypto.random));
        SymmetricKey rootRKey = SymmetricKey.random();
        SymmetricKey rootWKey = SymmetricKey.random();
        LOG.info("Random keys generation took " + (System.currentTimeMillis() - t1) + " mS");

        PublicKeyHash preHash = ContentAddressedStorage.hashKey(writer.publicSigningKey);
        SigningPrivateKeyAndPublicHash writerPair =
                new SigningPrivateKeyAndPublicHash(preHash, writer.secretSigningKey);
        WritableAbsoluteCapability rootPointer =
                new WritableAbsoluteCapability(owner.publicKeyHash, preHash, rootMapKey, rootBat, rootRKey, rootWKey);
        EntryPoint entry = new EntryPoint(rootPointer, directoryName);
        return IpfsTransaction.call(owner.publicKeyHash, tid -> network.dhtClient.putSigningKey(
                owner.publicKeyHash,
                owner,
                writer.publicSigningKey,
                network.hasher,
                tid).thenCompose(writerHash -> {

            // and authorise the writer key
            return network.synchronizer.applyComplexUpdate(owner.publicKeyHash, owner,
                    (s, committer) -> OwnerProof.build(writerPair, owner.publicKeyHash)
                            .thenCompose(proof -> s.get(owner.publicKeyHash).props.get().addOwnedKeyAndCommit(owner.publicKeyHash, owner,
                                    proof,
                                    s.get(owner.publicKeyHash).hash, s.get(owner.publicKeyHash).sequence, network, committer, tid))
                            .thenCompose(s2 -> {
                                long t2 = System.currentTimeMillis();
                                RelativeCapability nextChunk =
                                        RelativeCapability.buildSubsequentChunk(crypto.random.randomBytes(32), Optional.of(Bat.random(crypto.random)), rootRKey);
                                LocalDateTime timestamp = LocalDateTime.now();
                                return CryptreeNode.createEmptyDir(MaybeMultihash.empty(), rootRKey, rootWKey, Optional.of(writerPair),
                                                new FileProperties(directoryName, true, false, "", 0, timestamp, timestamp,
                                                        false, Optional.empty(), Optional.empty(), Optional.empty()),
                                                Optional.empty(), SymmetricKey.random(), nextChunk, rootBat, mirrorBatId, crypto.random, crypto.hasher)
                                        .thenCompose(root -> {
                                            LOG.info("Uploading entry point directory");
                                            return WriterData.createEmpty(owner.publicKeyHash, writerPair,
                                                            network.dhtClient, network.hasher, tid)
                                                    .thenCompose(empty -> committer.commit(owner.publicKeyHash, writerPair, empty, new CommittedWriterData(MaybeMultihash.empty(), empty, Optional.empty()), tid))
                                                    .thenCompose(s3 -> root.commit(s3, committer, rootPointer, Optional.of(writerPair), network, tid)
                                                            .thenApply(finalSnapshot -> {
                                                                long t3 = System.currentTimeMillis();
                                                                LOG.info("Uploading root dir metadata took " + (t3 - t2) + " mS");
                                                                return finalSnapshot;
                                                            }))
                                                    .thenCompose(x -> addRootEntryPointAndCommit(x.merge(s2), entry, current, loginPublic, owner, userRootKey, committer, network, tid));
                                        });
                            }));
        }), network.dhtClient).thenApply(s -> TrieNodeImpl.empty().put("/" + directoryName, entry));
    }

    public CompletableFuture<PublicSigningKey> getSigningKey(PublicKeyHash owner) {
        return network.dhtClient.get(owner, owner, Optional.empty()).thenApply(cborOpt -> cborOpt.map(PublicSigningKey::fromCbor).get());
    }

    public CompletableFuture<PublicBoxingKey> getBoxingKey(PublicKeyHash owner, PublicKeyHash keyhash) {
        return network.dhtClient.get(owner, keyhash, Optional.empty()).thenApply(cborOpt -> cborOpt.map(PublicBoxingKey::fromCbor).get());
    }

    /**
     *
     * @param username
     * @return A pair containing the identity key hash and the boxing key hash of the user
     */
    public CompletableFuture<Pair<PublicKeyHash, PublicKeyHash>> getPublicKeyHashes(String username) {
        return network.coreNode.getPublicKeyHash(username)
                .thenCompose(signerOpt -> {
                    if (! signerOpt.isPresent())
                        throw new IllegalStateException("Couldn't retrieve identity key for " + username);
                    return getSigningKey(signerOpt.get())
                            .thenCompose(signer2 -> getWriterData(network, signerOpt.get(), signerOpt.get())
                                    .thenApply(wd -> new Pair<>(signerOpt.get(), wd.props.get().followRequestReceiver.get())));
                });
    }

    @JsMethod
    public CompletableFuture<Optional<Pair<PublicKeyHash, PublicBoxingKey>>> getPublicKeys(String username) {
        return network.coreNode.getPublicKeyHash(username)
                .thenCompose(signerOpt ->
                        signerOpt.map(signer -> getSigningKey(signer)
                                .thenCompose(signer2 -> getWriterData(network, signerOpt.get(), signerOpt.get())
                                        .thenCompose(wd -> getBoxingKey(signer, wd.props.get().followRequestReceiver.get())
                                                .thenApply(boxer -> Optional.of(new Pair<>(signerOpt.get(), boxer))))))
                                .orElse(CompletableFuture.completedFuture(Optional.empty())));
    }

    public CompletableFuture<CommittedWriterData> addNamedOwnedKeyAndCommit(String keyName,
                                                                            SigningPrivateKeyAndPublicHash owned) {
        return OwnerProof.build(owned, signer.publicKeyHash).thenCompose(proof -> writeSynchronizer.applyUpdate(signer.publicKeyHash, signer,
                        (wd, tid) -> CompletableFuture.completedFuture(wd.addNamedKey(keyName, proof)))
                .thenApply(v -> v.get(signer)));
    }

    @JsMethod
    public CompletableFuture<Boolean> deleteAccount(String password,
                                                    Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa) {
        return signIn(username, password, mfa, network, crypto)
                .thenCompose(user -> {
                    // set mutable pointer of root dir writer and owner to EMPTY
                    SigningPrivateKeyAndPublicHash identity = user.signer;
                    PublicKeyHash owner = identity.publicKeyHash;
                    return user.getUserRoot().thenCompose(root -> {
                        SigningPrivateKeyAndPublicHash pair = root.signingPair();
                        CommittedWriterData current = root.getVersionRoot();
                        PointerUpdate cas = new PointerUpdate(current.hash, MaybeMultihash.empty(), PointerUpdate.increment(current.sequence));
                        return pair.secret.signMessage(cas.serialize(), SigningDomain.POINTER)
                                .thenCompose(signed -> network.mutable.setPointer(this.signer.publicKeyHash, pair.publicKeyHash, signed));
                    }).thenCompose(x -> network.spaceUsage.requestQuota(username, identity, 1_000_000, false))
                            .thenCompose(x -> network.mutable.getPointerTarget(owner, owner, network.dhtClient)
                                    .thenCompose(current -> {
                                        PointerUpdate cas = new PointerUpdate(current.updated, MaybeMultihash.empty(), PointerUpdate.increment(current.sequence));
                                        return identity.secret.signMessage(cas.serialize(), SigningDomain.POINTER)
                                                .thenCompose(signed -> network.mutable.setPointer(owner, owner, signed));
                                    })
                            );
                });
    }

    public CompletableFuture<Snapshot> unPublishFile(Path path) {
        // this rotates the keys of everything under path, which invalidates the capability of
        // anything published in its own right below it, so those have to be published again
        return publishedBelow(path).thenCompose(below -> getByPath(path)
                .thenCompose(opt -> {
                    if (opt.isEmpty())
                        // deleted or moved since it was published: there are no keys to rotate,
                        // but the public capability still has to go or it can never be removed
                        return removePublicCap(path.toString())
                                .thenCompose(x -> writeSynchronizer.getValue(signer.publicKeyHash, signer.publicKeyHash));
                    FileWrapper toUnshare = opt.get();
                    return sharedWith(path).thenCompose(sharedWithState -> getByPath(path.getParent())
                            .thenCompose(parentOpt -> {
                                FileWrapper parent = parentOpt.get();
                                return removePublicCap(path.toString())
                                        .thenCompose(x -> network.synchronizer.applyComplexUpdate(signer.publicKeyHash,
                                                parent.signingPair(),
                                                (s, c) -> rotateAllKeys(toUnshare, parent, false, s, c)
                                                        .thenCompose(markedDirty ->
                                                                sharedWithCache.removeSharedWith(SharedWithCache.Access.READ, path, sharedWithState.readAccess, markedDirty, c, network)
                                                                        .thenCompose(s2 ->
                                                                                sharedWithCache.removeSharedWith(SharedWithCache.Access.WRITE, path, sharedWithState.writeAccess, s2, c, network))
                                                        )
                                        ));
                            }));
                })
                .thenCompose(snapshot -> Futures.reduceAll(below, snapshot,
                        (s, republish) -> getByPath(republish)
                                .thenCompose(fopt -> fopt.isEmpty() ?
                                        Futures.of(s) :
                                        makePublic(fopt.get()).thenApply(x -> s)),
                        (a, b) -> b)));
    }

    /** The paths at or below this one that have been published in their own right. */
    public CompletableFuture<List<String>> publishedAtOrBelow(Path path) {
        return publishedAt(path).thenCompose(at -> publishedBelow(path).thenApply(below -> {
            List<String> published = new ArrayList<>(below);
            if (at.flatMap(i -> i.cap).isPresent())
                published.add(path.toString());
            return published;
        }));
    }

    /** Takes back the public capabilities to these paths, whether or not anything is still there. */
    public CompletableFuture<Boolean> removePublicCaps(List<String> paths) {
        return Futures.reduceAll(paths, true, (x, p) -> removePublicCap(p).thenApply(r -> x), (a, b) -> b);
    }

    /** The paths strictly below this one that have been published in their own right. */
    private CompletableFuture<List<String>> publishedBelow(Path path) {
        return writeSynchronizer.getValue(signer.publicKeyHash, signer.publicKeyHash)
                .thenCompose(s -> {
                    Optional<Multihash> publicData = s.get(signer).props.get().publicData;
                    if (publicData.isEmpty())
                        return Futures.of(Collections.<String>emptyList());
                    return network.dhtClient.get(signer.publicKeyHash, (Cid) publicData.get(), Optional.empty())
                            .thenCompose(rootCbor -> InodeFileSystem.build(signer.publicKeyHash, rootCbor.get(), crypto.hasher, network.dhtClient))
                            .thenCompose(pubCaps -> publishedBelow(pubCaps, path.toString()));
                });
    }

    private static CompletableFuture<List<String>> publishedBelow(InodeFileSystem pubCaps, String path) {
        return pubCaps.listDirectory(path)
                .thenCompose(children -> Futures.reduceAll(children, Collections.<String>emptyList(),
                        (found, child) -> {
                            String childPath = path + "/" + child.inode.name.name;
                            return publishedBelow(pubCaps, childPath).thenApply(deeper -> {
                                List<String> res = new ArrayList<>(found);
                                if (child.cap.isPresent())
                                    res.add(childPath);
                                res.addAll(deeper);
                                return res;
                            });
                        },
                        (a, b) -> b));
    }

    private CompletableFuture<CommittedWriterData> removePublicCap(String path) {
        return writeSynchronizer.applyComplexUpdate(signer.publicKeyHash, signer,
                (s, c) -> IpfsTransaction.<Pair<Snapshot, Optional<PublishedLink>>>call(signer.publicKeyHash, tid -> {
                    CommittedWriterData current = s.get(signer);
                    WriterData wd = current.props.get();
                    Optional<Multihash> publicData = wd.publicData;
                    if (publicData.isEmpty())
                        return Futures.of(new Pair<>(s, Optional.<PublishedLink>empty()));
                    return network.dhtClient.get(signer.publicKeyHash, (Cid) publicData.get(), Optional.empty())
                            .thenCompose(rootCbor -> InodeFileSystem.build(signer.publicKeyHash, rootCbor.get(), crypto.hasher, network.dhtClient))
                            .thenCompose(pubCaps -> publishedAt(pubCaps, PathUtil.get(path))
                                    .thenCompose(removed -> pubCaps.removeCap(signer.publicKeyHash, signer, path, tid)
                                            .thenCompose(updated -> network.dhtClient.put(signer.publicKeyHash, signer, updated.serialize(), crypto.hasher, tid))
                                            // nothing was published there, and committing an unchanged root is a noop pointer update
                                            .thenCompose(newRoot -> publicData.get().equals(newRoot) ?
                                                    Futures.of(s) :
                                                    c.commit(signer.publicKeyHash, signer, wd.withPublicRoot(newRoot), current, tid))
                                            .thenApply(res -> new Pair<>(res, removed.<PublishedLink>flatMap(r -> r.link)))));
                }, network.dhtClient)
                        .thenCompose(p -> dropPublishedLink(p.right, PathUtil.get(path), p.left, c))
                        .thenApply(this::identityOnly))
                .thenApply(v -> v.get(signer));
    }

    /** Publishing is through a read only secret link, which is what the public file handler redirects to. */
    public CompletableFuture<CommittedWriterData> makePublic(FileWrapper file) {
        if (! file.getOwnerName().equals(username))
            return Futures.errored(new IllegalStateException("Only the owner of a file can make it public!"));
        if (file.isUserRoot())
            return Futures.errored(new IllegalStateException("You cannot publish your home directory!"));
        ensureAllowedToShare(file, username, false);
        AbsoluteCapability cap = file.getPointer().capability.readOnly();
        return file.getPath(network).thenCompose(path -> publishedAt(PathUtil.get(path))
                .thenCompose(existing -> {
                    // the profile republishes on every change, which mustn't mint a new link each time
                    if (existing.isPresent() && existing.get().cap.equals(Optional.of(cap)) && existing.get().link.isPresent())
                        return writeSynchronizer.getValue(signer.publicKeyHash, signer.publicKeyHash)
                                .thenApply(s -> s.get(signer));
                    return createSecretLink(path, false, Optional.empty(), Optional.empty(), "", false)
                            .thenCompose(props -> {
                                PublishedLink link = new PublishedLink(props.label, props.linkPassword);
                                return Futures.asyncExceptionally(() -> publish(path, cap, link),
                                        // a link nothing publishes would linger as a share of its own
                                        t -> forgetSecretLink(link.label, Collections.singletonList(path))
                                                .thenApply(x -> true)
                                                .exceptionally(e -> false)
                                                .thenCompose(x -> Futures.<CommittedWriterData>errored(t)));
                            });
                }));
    }

    private CompletableFuture<CommittedWriterData> publish(String path, AbsoluteCapability cap, PublishedLink link) {
        return writeSynchronizer.applyComplexUpdate(signer.publicKeyHash, signer,
                (s, c) -> IpfsTransaction.<Pair<Snapshot, Optional<PublishedLink>>>call(signer.publicKeyHash, tid -> {
                    CommittedWriterData current = s.get(signer);
                    WriterData wd = current.props.get();
                    Optional<Multihash> publicData = wd.publicData;
                    CompletableFuture<InodeFileSystem> publicCaps = publicData.isPresent() ?
                            network.dhtClient.get(signer.publicKeyHash, (Cid) publicData.get(), Optional.empty())
                                    .thenCompose(rootCbor -> InodeFileSystem.build(signer.publicKeyHash, rootCbor.get(), crypto.hasher, network.dhtClient)) :
                            InodeFileSystem.createEmpty(signer.publicKeyHash, signer, network.dhtClient, crypto.hasher, tid);
                    return publicCaps.thenCompose(pubCaps -> publishedAt(pubCaps, PathUtil.get(path))
                            .thenCompose(previous -> pubCaps.addCap(signer.publicKeyHash, signer, path, cap, Optional.of(link), tid)
                                    .thenCompose(updated -> network.dhtClient.put(signer.publicKeyHash, signer, updated.serialize(), crypto.hasher, tid))
                                    .thenCompose(newRoot -> c.commit(signer.publicKeyHash, signer, wd.withPublicRoot(newRoot), current, tid))
                                    .thenApply(res -> new Pair<>(res, previous.<PublishedLink>flatMap(p -> p.link)))));
                }, network.dhtClient)
                        .thenCompose(p -> dropPublishedLink(p.right, PathUtil.get(path), p.left, c))
                        .thenApply(this::identityOnly))
                .thenApply(v -> v.get(signer));
    }

    /** A link replaced or unpublished would otherwise keep opening the file, and keep showing as a share. */
    private CompletableFuture<Snapshot> dropPublishedLink(Optional<PublishedLink> link, Path path, Snapshot s, Committer c) {
        if (link.isEmpty())
            return Futures.of(s);
        long label = link.get().label;
        return deleteSecretLink(label, path, s, c)
                .thenCompose(s2 -> sharedWithCache.removeSecretLink(path, label, s2, c, network));
    }

    /** What is published at exactly this path, where getByPath stops at the closest published ancestor. */
    private CompletableFuture<Optional<InodeCap>> publishedAt(Path path) {
        return writeSynchronizer.getValue(signer.publicKeyHash, signer.publicKeyHash)
                .thenCompose(s -> {
                    Optional<Multihash> publicData = s.get(signer).props.get().publicData;
                    if (publicData.isEmpty())
                        return Futures.of(Optional.<InodeCap>empty());
                    return network.dhtClient.get(signer.publicKeyHash, (Cid) publicData.get(), Optional.empty())
                            .thenCompose(rootCbor -> InodeFileSystem.build(signer.publicKeyHash, rootCbor.get(), crypto.hasher, network.dhtClient))
                            .thenCompose(pubCaps -> publishedAt(pubCaps, path));
                });
    }

    private static CompletableFuture<Optional<InodeCap>> publishedAt(InodeFileSystem pubCaps, Path path) {
        String name = path.getFileName().toString();
        return pubCaps.listDirectory(path.getParent().toString())
                .thenApply(children -> children.stream()
                        .filter(child -> child.inode.name.name.equals(name))
                        .findFirst());
    }

    private static void ensureAllowedToShare(FileWrapper file, String ourname, boolean isWrite) {
        if (file.isUserRoot())
            throw new IllegalStateException("You cannot share your home directory public!");
        if (isWrite && ! file.getOwnerName().equals(ourname))
            throw new IllegalStateException("Only the owner of a file can grant write access!");
    }

    @JsMethod
    public CompletableFuture<Set<FileWrapper>> getFriendRoots() {
        return getChildren("/").thenApply(c -> c.stream()
                .filter(f -> ! f.getName().equals(username))
                .collect(Collectors.toSet()));
    }

    @JsMethod
    public CompletableFuture<Set<String>> getFollowing() {
        return getFriendRoots()
                .thenApply(set -> set.stream()
                        .map(FileWrapper::getOwnerName)
                        .collect(Collectors.toSet()));
    }

    @JsMethod
    public CompletableFuture<Set<String>> getFollowerNames() {
        return getFollowerRoots(true).thenApply(Map::keySet);
    }

    public CompletableFuture<Map<String, FileWrapper>> getFollowerRoots(boolean filterPending) {
        return (filterPending ?
                getPendingOutgoingFollowRequests()
                        .thenApply(p -> p.pendingOutgoingFollowRequests)
                : Futures.of(Collections.<String>emptySet()))
                .thenCompose(pendingOutgoing -> getFollowerRoots(pendingOutgoing));
    }

    private CompletableFuture<Map<String, FileWrapper>> getFollowerRoots(Set<String> pendingOutgoing) {
        return getSharingFolder()
                .thenCompose(sharing -> sharing.getChildren(crypto.hasher, network))
                .thenApply(children -> children.stream()
                        .filter(c -> ! c.getName().startsWith(".") &&
                                ! c.getName().startsWith(GROUPS_FILENAME) &&
                                ! pendingOutgoing.contains(c.getName()))
                        .collect(Collectors.toMap(e -> e.getFileProperties().name, e -> e)));
    }

    /** The introduction the sharer passed on with this item of someone else's, to ask its owner to be friends, or
     *  null if there is none (remove-pki §9). */
    @JsMethod
    public CompletableFuture<String> getIntroduction(SharedItem item) {
        PublicKeyHash owner = item.cap.owner;
        if (owner.equals(signer.publicKeyHash) || item.sharer.equals(username) || item.owner.equals(item.sharer))
            return Futures.of(null);
        return getFollowingNodes()
                .thenCompose(nodes -> nodes.stream()
                        .filter(n -> n.ownerName.equals(item.sharer))
                        .findFirst()
                        .map(n -> n.getIntroductions(network))
                        .orElse(Futures.of(Collections.emptyMap())))
                .thenApply(intros -> Optional.ofNullable(intros.get(owner)).map(FriendLink::toLink).orElse(null))
                .exceptionally(t -> null);
    }

    public CompletableFuture<Set<FriendSourcedTrieNode>> getFollowingNodes() {
        return Futures.of(entrie.getChildNodes()
                .stream()
                .filter(n -> n instanceof FriendSourcedTrieNode)
                .map(n -> (FriendSourcedTrieNode)n)
                .filter(n -> ! n.ownerName.equals(username))
                .collect(Collectors.toSet()));
    }

    public CompletableFuture<Map<String, FriendAnnotation>> getFriendAnnotations() {
        return getUserRoot()
                .thenCompose(home -> home.hasChild(FRIEND_ANNOTATIONS_FILE_NAME, crypto.hasher, network)
                        .thenCompose(exists ->  {
                            if (! exists)
                                return CompletableFuture.completedFuture(Collections.emptyMap());
                            Map<String, FriendAnnotation> res = new TreeMap<>();
                            return home.getChild(FRIEND_ANNOTATIONS_FILE_NAME, crypto.hasher, network)
                                    .thenCompose(fileOpt ->
                                            fileOpt.get().getInputStream(network, crypto, x -> {})
                                    .thenCompose(reader -> reader.parseStream(FriendAnnotation::fromCbor,
                                            anno -> res.put(anno.getUsername(), anno),
                                            fileOpt.get().getSize())))
                                    .thenApply(x -> res);
                        }));
    }

    @JsMethod
    public CompletableFuture<Boolean> addFriendAnnotation(FriendAnnotation annotation) {
        return getFriendAnnotations().thenCompose(existing -> {
            Map<String, FriendAnnotation> updated = new TreeMap<>(existing);
            updated.put(annotation.getUsername(), annotation);
            List<FriendAnnotation> values = updated.values()
                    .stream()
                    .collect(Collectors.toList());
            ByteArrayOutputStream serialized = new ByteArrayOutputStream();
            for (FriendAnnotation value : values) {
                try {
                    serialized.write(value.serialize());
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
            return getUserRoot().thenCompose(home -> home.uploadFileSection(
                            FRIEND_ANNOTATIONS_FILE_NAME,
                            AsyncReader.build(serialized.toByteArray()),
                            true,
                            0,
                            serialized.size(),
                            Optional.empty(),
                            true,
                            network,
                            crypto,
                            () -> false,
                            x -> {},
                            crypto.random.randomBytes(32),
                            Optional.empty(),
                            Optional.of(Bat.random(crypto.random)),
                            mirrorBatId()))
                    .thenApply(x -> true);
        });
    }

    public CompletableFuture<Groups> getGroupNameMappings() {
        return FileUtils.getOrCreateObject(this,
                PathUtil.get(username, SHARED_DIR_NAME, GROUPS_FILENAME),
                () -> Groups.generate(crypto.random),
                this::initialiseGroups,
                Cborable.parser(Groups::fromCbor));
    }

    private CompletableFuture<Boolean> setGroupNameMappings(Groups updated) {
        byte[] raw = updated.serialize();
        return getByPath(PathUtil.get(username, SHARED_DIR_NAME, GROUPS_FILENAME))
                .thenCompose(file -> file.get().overwriteFile(AsyncReader.build(raw), raw.length, network, crypto, x -> {}))
                .thenApply(x -> true);
    }

    private Path groupDir(String groupUid) {
        return PathUtil.get(username, SHARED_DIR_NAME, groupUid);
    }

    private static CompletableFuture<String> validGroupName(String name) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty())
            return Futures.errored(new IllegalArgumentException("A group needs a name"));
        if (Groups.isBuiltInName(trimmed))
            return Futures.errored(new IllegalArgumentException("'" + trimmed + "' is reserved for a built-in group"));
        return Futures.of(trimmed);
    }

    private CompletableFuture<Boolean> ensureFollowers(Set<String> usernames) {
        return getFollowerNames().thenApply(followers -> {
            Set<String> unknown = new TreeSet<>(usernames);
            unknown.removeAll(followers);
            if (! unknown.isEmpty())
                throw new IllegalArgumentException("Only followers can be added to a group, not: " + unknown);
            return true;
        });
    }

    /** Create a sharing group. The directory and its share are the group, the name is only our label for it,
     *  so the name is written last: a failure before then leaves an unnamed, invisible directory.
     *
     * @return the new group's uid
     */
    @JsMethod
    public CompletableFuture<String> createGroup(String name, Set<String> members) {
        String uid = Groups.generateUid(crypto.random);
        return validGroupName(name).thenCompose(groupName -> ensureFollowers(members)
                .thenCompose(x -> getGroupNameMappings())
                .thenCompose(groups -> getUserRoot()
                        .thenCompose(home -> home.getOrMkdirs(PathUtil.get(SHARED_DIR_NAME, uid), network, true, mirrorBatId(), crypto))
                        .thenCompose(x -> shareReadAccessWith(groupDir(uid), members))
                        .thenCompose(x -> setGroupNameMappings(groups.withGroup(uid, groupName)))))
                .thenApply(x -> uid);
    }

    /** Only changes our label for the group, nothing is shared or rotated.
     */
    @JsMethod
    public CompletableFuture<Boolean> renameGroup(String groupUid, String newName) {
        return validGroupName(newName).thenCompose(groupName -> getGroupNameMappings().thenCompose(groups -> {
            if (! groups.uidToGroupName.containsKey(groupUid))
                throw new IllegalArgumentException("Unknown group " + groupUid);
            if (groups.isBuiltIn(groupUid))
                throw new IllegalArgumentException("Built-in groups cannot be renamed");
            return setGroupNameMappings(groups.withGroup(groupUid, groupName));
        }));
    }

    /** The members of a group are whoever its directory is shared with.
     */
    @JsMethod
    public CompletableFuture<Set<String>> getGroupMembers(String groupUid) {
        return sharedWith(groupDir(groupUid))
                .thenApply(state -> new TreeSet<>(state.readAccess));
    }

    @JsMethod
    public CompletableFuture<Boolean> addGroupMembers(String groupUid, Set<String> members) {
        return getGroupNameMappings().thenCompose(groups -> {
            if (groups.isBuiltIn(groupUid))
                throw new IllegalArgumentException("Membership of built-in groups is managed automatically");
            return ensureFollowers(members);
        }).thenCompose(x -> shareReadAccessWith(groupDir(groupUid), members))
                .thenApply(x -> true);
    }

    /** Remove a member from a group. This always rotates the keys of the group directory, so they cannot see
     *  anything shared with the group from now on. Things shared with the group before which they have already
     *  retrieved stay readable to them unless revokeShared is set, which also rotates the keys of every one of
     *  those, in proportion to everything ever shared with the group.
     */
    @JsMethod
    public CompletableFuture<Boolean> removeGroupMember(String groupUid, String member, boolean revokeShared) {
        return getGroupNameMappings().thenCompose(groups -> {
            if (groups.isBuiltIn(groupUid))
                throw new IllegalArgumentException("Membership of built-in groups is managed automatically");
            return revokeShared ?
                    removeFromGroup(groupUid, member) :
                    unShareReadAccess(groupDir(groupUid), member);
        });
    }

    /** Delete a custom group. Without revokeShared, members keep access to what was shared with the group before,
     *  but nothing new reaches them through it. With revokeShared, everything shared with the group is unshared from it
     *  first, rotating the keys of each.
     */
    @JsMethod
    public CompletableFuture<Boolean> deleteGroup(String groupUid, boolean revokeShared, ProgressConsumer<Long> progress) {
        return getGroupNameMappings().thenCompose(groups -> {
            if (! groups.uidToGroupName.containsKey(groupUid))
                throw new IllegalArgumentException("Unknown group " + groupUid);
            if (groups.isBuiltIn(groupUid))
                throw new IllegalArgumentException("Built-in groups cannot be deleted");
            return (revokeShared ? revokeAllSharedWithGroup(groupUid, progress) : Futures.of(true))
                    .thenCompose(x -> setGroupNameMappings(groups.withoutGroup(groupUid)))
                    .thenCompose(x -> forgetGroupInSharedWith(groupUid))
                    .thenCompose(x -> getSharingFolder())
                    .thenCompose(sharing -> getByPath(groupDir(groupUid))
                            .thenCompose(dir -> dir.isPresent() ?
                                    dir.get().remove(sharing, groupDir(groupUid), this).thenApply(y -> true) :
                                    Futures.of(true)));
        });
    }

    private CompletableFuture<Set<Path>> getAllPathsSharedWith(String name) {
        return getUserRoot()
                .thenCompose(home -> sharedWithCache.getAllShares(username, home.version))
                .thenApply(all -> {
                    Set<Path> res = new TreeSet<>();
                    for (Map.Entry<Path, SharedWithState> e : all.entrySet()) {
                        for (Map.Entry<String, Set<String>> r : e.getValue().readShares().entrySet())
                            if (r.getValue().contains(name))
                                res.add(e.getKey().resolve(r.getKey()));
                        for (Map.Entry<String, Set<String>> w : e.getValue().writeShares().entrySet())
                            if (w.getValue().contains(name))
                                res.add(e.getKey().resolve(w.getKey()));
                    }
                    return res;
                });
    }

    /** The number of files and folders shared with a group, which is how much work revoking them all is.
     */
    @JsMethod
    public CompletableFuture<Integer> countSharedWithGroup(String groupUid) {
        return getAllPathsSharedWith(groupUid).thenApply(Set::size);
    }

    private CompletableFuture<Boolean> revokeAllSharedWithGroup(String groupUid, ProgressConsumer<Long> progress) {
        Set<String> group = Collections.singleton(groupUid);
        return getAllPathsSharedWith(groupUid)
                .thenCompose(paths -> Futures.reduceAll(paths, true,
                        (b, path) -> Futures.asyncExceptionally(() -> sharedWith(path)
                                .thenCompose(state -> state.writeAccess.contains(groupUid) ?
                                        unShareWriteAccessWithExactly(path, group).thenApply(x -> true) :
                                        Futures.of(true))
                                .thenCompose(x -> sharedWith(path))
                                .thenCompose(state -> state.readAccess.contains(groupUid) ?
                                        getUserRoot().thenCompose(home -> network.synchronizer.applyComplexUpdate(signer.publicKeyHash, home.signingPair(),
                                                (s, c) -> unShareReadAccessWith(path, group, s, c))).thenApply(x -> true) :
                                        Futures.of(true)),
                                // a member can have deleted or renamed it, as in unlessGone
                                t -> getUserRoot().thenCompose(home -> isGone(path, false, home.version))
                                        .thenCompose(gone -> gone ? Futures.of(true) : Futures.errored(t)))
                                .thenApply(x -> {
                                    progress.accept(1L);
                                    return true;
                                }),
                        (a, b) -> a && b));
    }

    /* Anything still recording the group would be re-sent to its directory, which is about to go, whenever it is
       next re-keyed.
     */
    private CompletableFuture<Boolean> forgetGroupInSharedWith(String groupUid) {
        Set<String> group = Collections.singleton(groupUid);
        return getAllPathsSharedWith(groupUid)
                .thenCompose(paths -> getUserRoot()
                        .thenCompose(home -> network.synchronizer.applyComplexUpdate(signer.publicKeyHash, home.signingPair(),
                                (s, c) -> Futures.reduceAll(paths, s,
                                        (v, path) -> sharedWithCache.removeSharedWith(SharedWithCache.Access.READ, path, group, v, c, network)
                                                .thenCompose(v2 -> sharedWithCache.removeSharedWith(SharedWithCache.Access.WRITE, path, group, v2, c, network)),
                                        (a, b) -> b))))
                .thenApply(x -> true);
    }

    private CompletableFuture<Set<String>> getFriendNames() {
        return getFriendRoots()
                .thenApply(dirs -> dirs.stream()
                        .map(FileWrapper::getName)
                        .collect(Collectors.toSet()));
    }

    private CompletableFuture<Boolean> initialiseGroups(Groups g) {
        return getFollowerNames().thenCompose(followers -> getFriendNames()
                .thenCompose(friends -> {
                    return Futures.reduceAll(g.uidToGroupName.entrySet(), true,
                            (b, e) -> getUserRoot()
                                    .thenCompose(home -> home.getOrMkdirs(PathUtil.get(SHARED_DIR_NAME, e.getKey()), network, true, mirrorBatId(), crypto))
                                    .thenCompose(x -> getUserRoot()
                                            .thenCompose(home -> network.synchronizer.applyComplexUpdate(signer.publicKeyHash, home.signingPair(),
                                                    (s, c) -> shareReadAccessWith(PathUtil.get(username, SHARED_DIR_NAME, e.getKey()),
                                                            e.getValue().equals(SocialState.FOLLOWERS_GROUP_NAME) ? followers : friends, s, c))))
                                    .thenApply(x -> true),
                            (a, b) -> a && b);
                }));
    }

    private CompletableFuture<PendingSocialState> getPendingOutgoingFollowRequests() {
        return getUserRoot()
                .thenCompose(home -> home.hasChild(SOCIAL_STATE_FILENAME, crypto.hasher, network)
                        .thenCompose(exists ->  {
                            if (! exists)
                                return CompletableFuture.completedFuture(PendingSocialState.empty());
                            return home.getChild(SOCIAL_STATE_FILENAME, crypto.hasher, network)
                                    .thenCompose(fileOpt ->
                                            fileOpt.get().getInputStream(network, crypto, x -> {})
                                                    .thenCompose(reader -> Serialize.parse(reader, fileOpt.get().getSize(),
                                                            PendingSocialState::fromCbor)));
                        }));
    }

    private CompletableFuture<Boolean> removeFromPendingOutgoing(String usernameToRemove) {
        return changePendingSocialState(current -> current.withoutPending(usernameToRemove));
    }

    // Each change to the pending social state reads the file, changes it and writes it back, so two at once lose
    // one: a follow request sent while a reply is taken in would put back the name the reply removes, and with the
    // reply gone nothing would answer that request again. So they are made one after another.
    private CompletableFuture<Boolean> pendingSocialStateChanges = Futures.of(true);

    private synchronized CompletableFuture<Boolean> changePendingSocialState(Function<PendingSocialState, PendingSocialState> change) {
        CompletableFuture<Boolean> next = pendingSocialStateChanges
                .exceptionally(t -> true)
                .thenCompose(x -> getUserRoot())
                .thenCompose(home -> home.getChild(SOCIAL_STATE_FILENAME, crypto.hasher, network)
                        .thenCompose(fileOpt -> {
                            if (fileOpt.isEmpty()) {
                                PendingSocialState updated = change.apply(PendingSocialState.empty());
                                if (updated.pendingOutgoingFollowRequests.isEmpty())
                                    return Futures.of(true);
                                byte[] raw = updated.serialize();
                                return home.uploadFileSection(SOCIAL_STATE_FILENAME, AsyncReader.build(raw), true, 0, raw.length,
                                                Optional.empty(), true, network, crypto, () -> false, y -> {},
                                                crypto.random.randomBytes(32), Optional.empty(), Optional.of(Bat.random(crypto.random)),
                                                mirrorBatId())
                                        .thenApply(y -> true);
                            }
                            FileWrapper file = fileOpt.get();
                            return file.getInputStream(network, crypto, y -> {})
                                    .thenCompose(reader -> Serialize.parse(reader, file.getSize(), PendingSocialState::fromCbor))
                                    .thenCompose(current -> {
                                        byte[] raw = change.apply(current).serialize();
                                        return file.overwriteFile(AsyncReader.build(raw), raw.length, network, crypto, y -> {})
                                                .thenApply(y -> true);
                                    });
                        }));
        pendingSocialStateChanges = next;
        return next;
    }

    @JsMethod
    public CompletableFuture<FriendLink> createFriendLink(String label, Optional<LocalDateTime> expiry, int maxUses) {
        return createFriendLink(FriendLinkStore.Kind.LINK, label, expiry, maxUses > 0 ? Optional.of(maxUses) : Optional.empty(), Optional.empty())
                .thenCompose(e -> friendLink(e.linkId));
    }

    private CompletableFuture<FriendLinkStore.Entry> createFriendLink(FriendLinkStore.Kind kind,
                                                                     String label,
                                                                     Optional<LocalDateTime> expiry,
                                                                     Optional<Integer> maxUses,
                                                                     Optional<PublicKeyHash> peer) {
        byte[] linkId = crypto.random.randomBytes(FriendLinkBundle.LINK_ID_BYTES);
        return BoxingKeyPair.randomHybrid(crypto).thenCompose(boxer -> {
            FriendLinkStore.Entry e = new FriendLinkStore.Entry(linkId, boxer, kind, label,
                    LocalDateTime.now(ZoneOffset.UTC), expiry, maxUses, 0, peer, Collections.emptyList());
            // keep the keypair before publishing, so a request sent the moment the link is live can be read
            return changeFriendLinkStore(store -> store.with(e))
                    .thenCompose(x -> publishFriendLink(e))
                    .thenApply(x -> e);
        });
    }

    private CompletableFuture<Snapshot> publishFriendLink(FriendLinkStore.Entry e) {
        FriendLinkBundle bundle = new FriendLinkBundle(signer.publicKeyHash, e.linkId, e.boxer.publicBoxingKey, e.expiry, username);
        return bundle.sign(signer.secret)
                .thenCompose(signed -> changeWriterData(
                        (wd, tid) -> wd.putFriendLink(signer, signed, mirrorBat, tid, network.dhtClient, network.hasher)));
    }

    /** Changes this user's WriterData, committing only if it changed, since a buffered commit of the same data fails. */
    private CompletableFuture<Snapshot> changeWriterData(BiFunction<WriterData, TransactionId, CompletableFuture<WriterData>> change) {
        PublicKeyHash id = signer.publicKeyHash;
        return writeSynchronizer.applyComplexUpdate(id, signer, (in, c) -> in.withWriter(id, id, network)
                .thenCompose(v -> IpfsTransaction.call(id, tid -> {
                    WriterData initial = v.get(id).props.get();
                    return change.apply(initial, tid)
                            .thenCompose(wd -> wd.equals(initial) ? Futures.of(v) : c.commit(id, signer, wd, v.get(id), tid))
                            .thenApply(res -> v.mergeAndOverwriteWith(res));
                }, network.dhtClient)));
    }

    /** After a rotation every bundle is signed by a key that no longer verifies, so sign each again with the current
     *  key, into a new champ holding only the links this user keeps: any bundle a thief added is gone. */
    public CompletableFuture<Boolean> resignFriendLinks() {
        return friendLinkBundlesSignedBy(signer)
                .thenCompose(bundles -> changeWriterData(
                        (wd, tid) -> Futures.reduceAll(bundles, wd.withFriendLinks(Optional.empty()),
                                (current, bundle) -> current.putFriendLink(signer, bundle, mirrorBat, tid, network.dhtClient, network.hasher),
                                (a, b) -> b)))
                .thenApply(x -> true);
    }

    /** A client that predates friend links drops their champ from our WriterData when it writes it, as at a password
     *  change, but leaves the store in our home, from which they are signed again.
     *
     * @return whether any were restored
     */
    private CompletableFuture<Boolean> restoreDroppedFriendLinks() {
        if (signer == null || entryPoints.isEmpty())
            return Futures.of(false);
        return WriterData.getWriterData(signer.publicKeyHash, signer.publicKeyHash, network.mutable, network.dhtClient)
                .thenCompose(cwd -> cwd.props.get().friendLinks.isPresent() ?
                        Futures.of(false) :
                        getFriendLinkStore().thenCompose(store -> liveLinks(store).findAny().isEmpty() ?
                                Futures.of(false) :
                                resignFriendLinks()));
    }

    private static Stream<FriendLinkStore.Entry> liveLinks(FriendLinkStore store) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        return store.links.values().stream()
                .filter(e -> ! (e.kind == FriendLinkStore.Kind.LINK && e.isUsedUp()))
                .filter(e -> e.expiry.isEmpty() || ! e.expiry.get().isBefore(now));
    }

    private CompletableFuture<List<FriendLinkBundle.Signed>> friendLinkBundlesSignedBy(SigningPrivateKeyAndPublicHash identity) {
        return getFriendLinkStore().thenCompose(store -> Futures.combineAllInOrder(liveLinks(store)
                .map(e -> new FriendLinkBundle(identity.publicKeyHash, e.linkId, e.boxer.publicBoxingKey, e.expiry, username)
                        .sign(identity.secret))
                .collect(Collectors.toList())));
    }

    /** The link to hand out, with a hint of where this user's server is, for a server whose log doesn't hold us yet. */
    public CompletableFuture<FriendLink> friendLink(byte[] linkId) {
        return serverHint()
                .thenApply(Optional::of)
                .exceptionally(t -> Optional.empty())
                .thenApply(hint -> new FriendLink(signer.publicKeyHash, linkId, hint));
    }

    @JsMethod
    public CompletableFuture<String> getFriendLinkString(FriendLinkStore.Entry e) {
        return friendLink(e.linkId).thenApply(FriendLink::toLink);
    }

    @JsMethod
    public CompletableFuture<List<FriendLinkStore.Entry>> getFriendLinks() {
        return getFriendLinkStore().thenApply(store -> store.ofKind(FriendLinkStore.Kind.LINK));
    }

    /** Stops the server serving the link or accepting requests to it, then forgets its keypair. */
    @JsMethod
    public CompletableFuture<Boolean> revokeFriendLink(FriendLinkStore.Entry e) {
        return revokeFriendLink(e.linkId);
    }

    private CompletableFuture<Boolean> revokeFriendLink(byte[] linkId) {
        return changeWriterData((wd, tid) -> wd.removeFriendLink(signer, linkId, mirrorBat, tid, network.dhtClient, network.hasher))
                .thenCompose(x -> changeFriendLinkStore(store -> store.without(linkId)))
                .thenApply(x -> true);
    }

    /** The bundle a friend link names, verified before anything of it is shown: signed by the identity's current key,
     *  for this link id, and not expired (remove-pki §8). The hint is only tried when the bundle can't be had without it.
     */
    @JsMethod
    public CompletableFuture<FriendLinkBundle> fetchFriendLink(String link) {
        FriendLink given = FriendLink.fromLink(link);
        if (given.identity.equals(signer.publicKeyHash))
            return Futures.errored(new IllegalStateException("This is your own friend link"));
        return currentIdentityOf(given.identity)
                .thenCompose(current -> current.equals(signer.publicKeyHash) ?
                        Futures.errored(new IllegalStateException("This is your own friend link")) :
                        fetchFriendLink(new FriendLink(current, given.linkId, given.hint)));
    }

    /** A link made before its owner's identity rotated names the old identity, and their chain names the current one. */
    private CompletableFuture<PublicKeyHash> currentIdentityOf(PublicKeyHash identity) {
        return Futures.asyncExceptionally(() -> network.coreNode.getUsername(identity)
                        .thenCompose(name -> network.coreNode.getChain(name))
                        .thenApply(chain -> chain.stream().anyMatch(l -> l.owner.equals(identity)) ?
                                chain.get(chain.size() - 1).owner :
                                identity),
                t -> Futures.of(identity));
    }

    private CompletableFuture<FriendLinkBundle> fetchFriendLink(FriendLink parsed) {
        return Futures.asyncExceptionally(
                () -> network.social.getFriendLinkBundle(parsed.identity, parsed.linkId)
                        .thenApply(res -> res.orElseThrow(() -> new IllegalStateException(FRIEND_LINK_UNAVAILABLE))),
                t -> parsed.hint.isEmpty() ?
                        Futures.errored(t) :
                        addHint(parsed.hint.get(), Optional.of(parsed.identity))
                                .exceptionally(e -> Collections.emptyList())
                                .thenCompose(x -> network.social.getFriendLinkBundle(parsed.identity, parsed.linkId))
                                .thenApply(res -> res.orElseThrow(() -> new IllegalStateException(FRIEND_LINK_UNAVAILABLE))))
                .thenCompose(signed -> verifyFriendLinkBundle(parsed, signed, network));
    }

    public static CompletableFuture<FriendLinkBundle> verifyFriendLinkBundle(FriendLink link,
                                                                             FriendLinkBundle.Signed signed,
                                                                             NetworkAccess network) {
        FriendLinkBundle bundle = signed.bundle;
        if (! bundle.identity.equals(link.identity) || ! Arrays.equals(bundle.linkId, link.linkId))
            return Futures.errored(new IllegalStateException("The friend link's bundle is for a different link"));
        if (bundle.isExpired(LocalDateTime.now(ZoneOffset.UTC)))
            return Futures.errored(new IllegalStateException(FRIEND_LINK_UNAVAILABLE));
        return network.dhtClient.getSigningKey(link.identity, link.identity)
                .thenCompose(key -> key.isEmpty() ?
                        Futures.of(false) :
                        signed.isSignedBy(key.get()))
                .thenApply(valid -> {
                    if (! valid)
                        throw new IllegalStateException("The friend link's bundle isn't signed by its identity's current key");
                    return bundle;
                });
    }

    public CompletableFuture<FriendLinkStore> getFriendLinkStore() {
        return getUserRoot()
                .thenCompose(home -> home.getChild(FRIEND_LINKS_FILENAME, crypto.hasher, network))
                .thenCompose(fileOpt -> fileOpt.isEmpty() ?
                        Futures.of(FriendLinkStore.empty()) :
                        fileOpt.get().getInputStream(network, crypto, x -> {})
                                .thenCompose(reader -> Serialize.parse(reader, fileOpt.get().getSize(), FriendLinkStore::fromCbor)));
    }

    // read, change and write back, one after another, so concurrent changes don't lose each other
    private CompletableFuture<FriendLinkStore> friendLinkChanges = Futures.of(FriendLinkStore.empty());

    private synchronized CompletableFuture<FriendLinkStore> changeFriendLinkStore(Function<FriendLinkStore, FriendLinkStore> change) {
        CompletableFuture<FriendLinkStore> next = friendLinkChanges
                .exceptionally(t -> null)
                .thenCompose(x -> getUserRoot())
                .thenCompose(home -> home.getChild(FRIEND_LINKS_FILENAME, crypto.hasher, network)
                        .thenCompose(fileOpt -> {
                            if (fileOpt.isEmpty()) {
                                FriendLinkStore updated = change.apply(FriendLinkStore.empty());
                                byte[] raw = updated.serialize();
                                return home.uploadFileSection(FRIEND_LINKS_FILENAME, AsyncReader.build(raw), true, 0, raw.length,
                                                Optional.empty(), true, network, crypto, () -> false, y -> {},
                                                crypto.random.randomBytes(32), Optional.empty(), Optional.of(Bat.random(crypto.random)),
                                                mirrorBatId())
                                        .thenApply(y -> updated);
                            }
                            FileWrapper file = fileOpt.get();
                            return file.getInputStream(network, crypto, y -> {})
                                    .thenCompose(reader -> Serialize.parse(reader, file.getSize(), FriendLinkStore::fromCbor))
                                    .thenCompose(current -> {
                                        FriendLinkStore updated = change.apply(current);
                                        byte[] raw = updated.serialize();
                                        return file.overwriteFile(AsyncReader.build(raw), raw.length, network, crypto, y -> {})
                                                .thenApply(y -> updated);
                                    });
                        }));
        friendLinkChanges = next;
        return next;
    }

    @JsMethod
    public CompletableFuture<SocialState> getSocialState() {
        // retrieving friend roots waits on each friend's server, so only do it once
        return processFollowRequests()
                .thenCompose(pendingIncoming -> completeBlocks()
                        .exceptionally(t -> {
                            LOG.log(Level.WARNING, "Couldn't complete blocks", t);
                            return false;
                        }).thenApply(x -> pendingIncoming))
                .thenCompose(pendingIncoming -> getFriendRoots().thenCompose(followingRoots -> reconcileGroups(followingRoots.stream()
                                .map(FileWrapper::getOwnerName)
                                .collect(Collectors.toSet()))
                        .exceptionally(t -> {
                            LOG.log(Level.WARNING, "Couldn't reconcile social groups", t);
                            return false;
                        })
                        .thenCompose(x -> getPendingOutgoingFollowRequests())
                        .thenCompose(pendingOutgoing -> getFollowerRoots(pendingOutgoing.pendingOutgoingFollowRequests)
                                .thenCompose(followerRoots -> getBlocked().thenCompose(
                                        blocked -> getUnfollowed().thenCompose(unfollowed -> getFriendAnnotations().thenCompose(
                                                annotations -> getGroupNameMappings().thenApply(
                                                        groups -> new SocialState(pendingIncoming,
                                                                pendingOutgoing.pendingOutgoingFollowRequests,
                                                                followerRoots.keySet(), followerRoots, followingRoots,
                                                                blocked, unfollowed, annotations, groups.uidToGroupName)))))))));
    }

    @JsMethod
    public CompletableFuture<Boolean> sendInitialFollowRequest(String targetUsername) {
        if (username.equals(targetUsername)) {
            return CompletableFuture.completedFuture(false);
        }
        return sendFollowRequest(targetUsername, SymmetricKey.random());
    }

    @JsMethod
    public CompletableFuture<Boolean> sendInitialFollowRequests(String[] targetUsernames) {
        Set<String> usernames = new HashSet<>(Arrays.asList(targetUsernames));
        return Futures.reduceAll(usernames,
                true,
                (b, targetUsername) -> sendFollowRequest(targetUsername, SymmetricKey.random()),
                (a, b) -> a);
    }

    @JsMethod
    public CompletableFuture<Boolean> sendReplyFollowRequest(FollowRequestWithCipherText initialRequestAndRaw, boolean accept, boolean reciprocate) {
        String theirUsername = initialRequestAndRaw.req.entry.get().ownerName;
        // they may have a sharing dir already, e.g. from an earlier attempt to accept this request which failed part way
        return (accept ? Futures.of(true) : revokeFollower(theirUsername))
                .thenCompose(x -> replyToFollowRequest(initialRequestAndRaw, accept, reciprocate));
    }

    private CompletableFuture<Boolean> replyToFollowRequest(FollowRequestWithCipherText initialRequestAndRaw, boolean accept, boolean reciprocate) {
        FollowRequest initialRequest = initialRequestAndRaw.req;
        String theirUsername = initialRequest.entry.get().ownerName;
        // if accept, create directory to share with them, note in entry points (they follow us)
        if (!accept && !reciprocate) {
            // send a null entry and absent key (full rejection)
            // write a null entry point and tell them we're not reciprocating with an absent key
            EntryPoint entry = new EntryPoint(AbsoluteCapability.createNull(), username);
            FollowRequest reply = new FollowRequest(Optional.of(entry), Optional.empty());

            return channelFor(initialRequestAndRaw).thenCompose(channel -> {
                return rememberBackChannel(initialRequest)
                        .thenCompose(x -> sendOn(channel, reply))
                        .thenCompose(b ->
                                // remove pending follow request from them
                                signer.secret.signMessage(initialRequestAndRaw.cipher.serialize(), SigningDomain.FOLLOW_REQUEST_REMOVAL)
                                        .thenCompose(signed -> network.social.removeFollowRequest(signer.publicKeyHash, signed))
                        );
            });
        }

        return CompletableFuture.completedFuture(true).thenCompose(b -> {
            if (accept) {
                return getSharingFolder().thenCompose(sharing -> sharing.getChild(theirUsername, crypto.hasher, network)
                        .thenCompose(existingOpt -> {
                            if (existingOpt.isPresent())
                                return Futures.of(existingOpt);
                            return sharing.getChild(theirUsername, crypto.hasher, network)
                                    .thenCompose(existingFriendDir -> {
                                        if (existingFriendDir.isEmpty())
                                            return sharing.mkdir(theirUsername, network, initialRequest.key.get(), Optional.of(Bat.random(crypto.random)), true, mirrorBatId(), crypto)
                                                    .thenCompose(updatedSharing -> updatedSharing.getChild(theirUsername, crypto.hasher, network));
                                        // If we already have a sharing dir for them, don't rotate the keys
                                        return Futures.of(existingFriendDir);
                                    });
                        }).thenCompose(friendRootOpt -> {
                            FileWrapper friendRoot = friendRootOpt.get();
                            // add a note to our entry point store so we know who we sent the read access to
                            EntryPoint entry = new EntryPoint(friendRoot.getPointer().capability.readOnly(),
                                    username);
                            // add them to our followers group
                            return getGroupUid(SocialState.FOLLOWERS_GROUP_NAME)
                                    .thenCompose(followersUidOpt -> shareReadAccessWith(PathUtil.get(username,
                                            SHARED_DIR_NAME, followersUidOpt.get()), Collections.singleton(theirUsername)))
                                    .thenApply(x -> entry);
                        }));
            } else {
                EntryPoint entry = new EntryPoint(AbsoluteCapability.createNull(), username);
                return CompletableFuture.completedFuture(entry);
            }
        }).thenCompose(entry -> {

            Optional<SymmetricKey> baseKey;
            if (!reciprocate) {
                baseKey = Optional.empty(); // tell them we're not reciprocating
            } else {
                // if reciprocate, add entry point to their shared directory (we follow them) and then
                baseKey = Optional.of(initialRequest.entry.get().pointer.rBaseKey); // tell them we are reciprocating
            }
            FollowRequest reply = new FollowRequest(Optional.of(entry), baseKey);

            return (accept && reciprocate ?
                    getGroupUid(SocialState.FRIENDS_GROUP_NAME)
                            .thenCompose(friendsUidOpt -> shareReadAccessWith(PathUtil.get(username,
                                    SHARED_DIR_NAME, friendsUidOpt.get()), Collections.singleton(theirUsername))): // put them in our friends group
                    Futures.of(null))
                    .thenCompose(x -> rememberBackChannel(initialRequest))
                    .thenCompose(x -> channelFor(initialRequestAndRaw))
                    .thenCompose(channel -> sendOn(channel, reply));
        }).thenCompose(b -> {
            if (reciprocate)
                // following them back undoes having unfollowed them, otherwise we still wouldn't see them
                return removeFromUnfollowed(theirUsername)
                        .thenCompose(x -> addExternalEntryPoint(initialRequest.entry.get()))
                        .thenCompose(x -> retrieveAndAddEntryPointToTrie(entrie, initialRequest.entry.get()));
            return CompletableFuture.completedFuture(entrie);
        }).thenCompose(trie -> {
            // remove original request
            entrie = trie;
            return signer.secret.signMessage(initialRequestAndRaw.cipher.serialize(), SigningDomain.FOLLOW_REQUEST_REMOVAL)
                    .thenCompose(signed -> network.social.removeFollowRequest(signer.publicKeyHash, signed));
        });
    }

    /** Answer a request from an existing mutual friend. They already have everything an accept would give them, so
     *  only send the reply, which also means nothing accumulates if it has to be retried.
     */
    /** A friend whose keys all rotated, after a recovery, sends us their new sharing directory for us, as the one we
     *  hold no longer resolves. It must be owned by their identity, as any entry point from a friend.
     */
    /** Only in place of a directory that no longer opens, and, unless they are asking us again, from a message
     *  signed by their identity, which isValidLinked checked: anyone holding one of their folders could otherwise
     *  pass it off as their sharing dir.
     */
    private CompletableFuture<Boolean> adoptSharingDir(FollowRequest req, boolean asking) {
        EntryPoint theirs = req.entry.get();
        if (req.linked.isEmpty() && ! asking)
            return Futures.of(false);
        TrieNode held = entrie.getChildNode(theirs.ownerName);
        if (! (held instanceof FriendSourcedTrieNode))
            return adopt(theirs);
        EntryPoint current = ((FriendSourcedTrieNode) held).sharedDir();
        if (current.equals(theirs))
            return Futures.of(true);
        return NetworkAccess.getLatestEntryPoint(current, network)
                .thenApply(r -> true)
                .exceptionally(t -> false)
                .thenCompose(opens -> opens ? Futures.of(false) : adopt(theirs));
    }

    private CompletableFuture<Boolean> adopt(EntryPoint theirs) {
        return addExternalEntryPoint(theirs)
                .thenCompose(x -> retrieveAndAddEntryPointToTrie(entrie, theirs))
                .thenApply(root -> {
                    entrie = root;
                    return true;
                });
    }

    private CompletableFuture<Boolean> reaffirmFollowRequest(FollowRequestWithCipherText request, FileWrapper ourDirForThem) {
        EntryPoint theirs = request.req.entry.get();
        EntryPoint ours = new EntryPoint(ourDirForThem.getPointer().capability.readOnly(), username);
        FollowRequest reply = new FollowRequest(Optional.of(ours), Optional.of(theirs.pointer.rBaseKey));
        return rememberBackChannel(request.req)
                .thenCompose(x -> channelFor(request))
                .thenCompose(channel -> sendOn(channel, reply))
                .thenCompose(b -> signer.secret.signMessage(request.cipher.serialize(), SigningDomain.FOLLOW_REQUEST_REMOVAL))
                .thenCompose(signed -> network.social.removeFollowRequest(signer.publicKeyHash, signed));
    }

    /**
     * Send details to allow friend to follow us, and optionally let us follow them
     * create a tmp keypair whose public key we can prepend to the request without leaking information
     *
     * @param targetIdentity
     * @param targetBoxer
     * @param req
     * @return
     */
    private CompletableFuture<Boolean> blindAndSendFollowRequest(PublicKeyHash targetIdentity, PublicBoxingKey targetBoxer, FollowRequest req) {
        return BlindFollowRequest.build(targetBoxer, req, crypto)
                .thenCompose(blindRequest -> network.social.sendFollowRequest(targetIdentity, blindRequest.serialize()));
    }

    /** Where to send a request or reply: a contact's friend link or back-channel, or, until the PKI is retired, their
     *  legacy followRequestReceiver (remove-pki §8). */
    private static class Channel {
        final PublicKeyHash identity;
        final String name;
        final PublicBoxingKey boxer;
        final Optional<byte[]> linkId;

        Channel(PublicKeyHash identity, String name, PublicBoxingKey boxer, Optional<byte[]> linkId) {
            this.identity = identity;
            this.name = name;
            this.boxer = boxer;
            this.linkId = linkId;
        }
    }

    /** To their current identity: the one first seen for them is followed along their chain, which an identity
     *  rotation extends, so what we send reaches where they read.
     */
    private CompletableFuture<Channel> channelTo(String targetUsername) {
        return network.coreNode.getPublicKeyHash(targetUsername).thenCompose(pinned -> Futures.asyncExceptionally(
                        () -> network.coreNode.updateUser(targetUsername),
                        t -> Futures.of(false))
                .thenCompose(x -> network.coreNode.getPublicKeyHash(targetUsername))
                .thenCompose(id -> {
            if (id.isEmpty())
                return Futures.errored(new Exception("User " + targetUsername + " does not exist!"));
            return getFriendLinkStore().thenCompose(store -> (store.backChannel(id.get()).isPresent() ?
                            store.backChannel(id.get()) :
                            pinned.flatMap(store::backChannel))
                    .map(bc -> Futures.of(new Channel(id.get(), targetUsername, bc.boxer, Optional.of(bc.linkId))))
                    .orElseGet(() -> getPublicKeys(targetUsername).thenApply(keys -> {
                        if (keys.isEmpty())
                            throw new IllegalStateException("User " + targetUsername + " does not exist!");
                        return new Channel(keys.get().left, targetUsername, keys.get().right, Optional.empty());
                    })));
        }));
    }

    /** A request to a link names the link to answer on; a legacy one is answered on the sender's legacy receiver. */
    private CompletableFuture<Channel> channelFor(FollowRequestWithCipherText request) {
        String theirName = request.req.entry.get().ownerName;
        return request.req.linked
                .map(h -> Futures.of(new Channel(h.from, theirName, h.replyBoxer, Optional.of(h.replyLink))))
                .orElseGet(() -> channelTo(theirName));
    }

    private CompletableFuture<Boolean> sendOn(Channel channel, FollowRequest req) {
        if (channel.linkId.isEmpty())
            return blindAndSendFollowRequest(channel.identity, channel.boxer, req);
        return sendSigned(channel, req);
    }

    /** Signs a request, naming our reply link for them, and sends it on the channel. */
    private CompletableFuture<Boolean> sendSigned(Channel channel, FollowRequest req) {
        // a full rejection gives them nothing of ours to pass on
        boolean rejection = ! req.backChannelOnly && req.key.isEmpty() && req.entry.map(e -> e.pointer.isNull()).orElse(true);
        return replyLinkFor(channel.identity, channel.name)
                .thenCompose(ours -> (rejection ? Futures.of(Optional.<FriendLink>empty()) : introductionFor(channel.identity, channel.name))
                        .thenCompose(intro -> req.sign(new FollowRequest.Linked(channel.identity, channel.linkId,
                                signer.publicKeyHash, ours.boxer.publicBoxingKey, ours.linkId, username, intro), signer.secret)))
                .thenCompose(signed -> BlindFollowRequest.build(channel.boxer, signed, channel.linkId, crypto))
                .thenCompose(blind -> network.social.sendFollowRequest(channel.identity, blind.serialize()))
                .thenCompose(sent -> ! sent || rejection ? Futures.of(sent) : getFriendLinkStore()
                        .thenCompose(store -> store.offered.contains(channel.identity) ?
                                Futures.of(store) :
                                changeFriendLinkStore(s -> s.withOffered(channel.identity)))
                        .thenApply(x -> true));
    }

    /** Gives each contact we have never sent anything signed a reply link of ours, and our introduction unless they
     *  are turned off, over their back-channel if they gave us one, or else their legacy receiver, so everything after
     *  goes over friend links. One that doesn't arrive, as to a server that predates friend links, is made again next
     *  time. Until the PKI is retired.
     *
     * @return how many contacts were offered one
     */
    @JsMethod
    public CompletableFuture<Integer> offerBackChannels() {
        return tellUntoldContacts()
                .exceptionally(t -> {
                    LOG.log(Level.WARNING, "Couldn't tell contacts our new keys", t);
                    return 0;
                })
                .thenCompose(x -> currentContacts()).thenCompose(contacts -> getFriendLinkStore().thenCompose(store ->
                    Futures.reduceAll(contacts, 0,
                            (n, name) -> network.coreNode.getPublicKeyHash(name)
                                    .thenCompose(id -> id.isEmpty() || (store.offered.contains(id.get()) &&
                                            store.replyLinkFor(id.get()).isPresent() &&
                                            (store.introductionsOff || store.introductionFor(id.get()).isPresent())) ?
                                            Futures.of(n) :
                                            channelTo(name)
                                                    .thenCompose(channel -> sendSigned(channel, FollowRequest.backChannelOffer(username)))
                                                    .thenApply(sent -> sent ? n + 1 : n))
                                    .exceptionally(t -> n),
                            (a, b) -> b)));
    }

    /** A request that reached them but whose response was lost is harmless to resend, whereas rolling back
     *  our pending state for it would leave their reply unrecognised. */
    private CompletableFuture<Boolean> sendOn(Channel channel, FollowRequest req, int attempts) {
        return Futures.asyncExceptionally(() -> sendOn(channel, req),
                t -> attempts <= 1 ?
                        Futures.errored(t) :
                        sendOn(channel, req, attempts - 1));
    }

    /** Our reply link for a contact, made the first time we send them anything on a link. It is where their requests
     *  and replies to us arrive from then on. */
    private CompletableFuture<FriendLinkStore.Entry> replyLinkFor(PublicKeyHash contact, String label) {
        return getFriendLinkStore().thenCompose(store -> store.replyLinkFor(contact)
                .map(Futures::of)
                .orElseGet(() -> createFriendLink(FriendLinkStore.Kind.REPLY, label, Optional.empty(), Optional.empty(), Optional.of(contact))));
    }

    private CompletableFuture<Boolean> rememberBackChannel(FollowRequest req) {
        if (req.linked.isEmpty())
            return Futures.of(true);
        FollowRequest.Linked h = req.linked.get();
        Optional<FriendLink> intro = h.introduction.filter(i -> i.identity.equals(h.from));
        return changeFriendLinkStore(store -> {
            FriendLinkStore updated = store.withBackChannel(h.from, new FriendLinkStore.BackChannel(h.replyLink, h.replyBoxer));
            return intro.map(i -> updated.withIntroductionFrom(h.from, i)).orElse(updated);
        }).thenApply(x -> true);
    }

    /** Our introduction for a contact to pass on, made the first time we send them anything signed, unless the user
     *  has turned introductions off (remove-pki §9). */
    private CompletableFuture<Optional<FriendLink>> introductionFor(PublicKeyHash contact, String contactName) {
        return getFriendLinkStore().thenCompose(store -> {
            if (store.introductionsOff)
                return Futures.of(Optional.<FriendLink>empty());
            return store.introductionFor(contact)
                    .map(Futures::of)
                    .orElseGet(() -> createFriendLink(FriendLinkStore.Kind.INTRODUCTION, contactName, Optional.empty(),
                            Optional.empty(), Optional.of(contact)))
                    .thenCompose(e -> friendLink(e.linkId))
                    .thenApply(Optional::of);
        });
    }

    @JsMethod
    public CompletableFuture<Boolean> getIntroductionsEnabled() {
        return getFriendLinkStore().thenApply(store -> ! store.introductionsOff);
    }

    /** Turning introductions off revokes every one given out; turning them back on gives each contact a new one. */
    @JsMethod
    public CompletableFuture<Boolean> setIntroductionsEnabled(boolean enabled) {
        if (enabled)
            return changeFriendLinkStore(store -> store.withIntroductionsOff(false))
                    .thenCompose(x -> offerBackChannels())
                    .thenApply(x -> true);
        return changeFriendLinkStore(store -> store.withIntroductionsOff(true))
                .thenCompose(store -> Futures.reduceAll(store.ofKind(FriendLinkStore.Kind.INTRODUCTION), true,
                        (b, e) -> revokeFriendLink(e.linkId),
                        (a, b) -> a && b));
    }

    /** Ask the owner of a friend link to be friends. The link's bundle is verified first, and the request is signed and
     *  sent to the link, carrying our reply link (remove-pki §8). */
    @JsMethod
    public CompletableFuture<Boolean> sendFollowRequestToLink(String link) {
        return fetchFriendLink(link)
                .thenCompose(bundle -> usernameOf(bundle.identity)
                        .thenCompose(name -> name.equals(username) ?
                                Futures.<Boolean>errored(new IllegalStateException("This is your own friend link")) :
                                sendFollowRequest(name, SymmetricKey.random(),
                                        Optional.of(new Channel(bundle.identity, name, bundle.boxer, Optional.of(bundle.linkId))))));
    }

    /** Sharing directories are still named by username until petnames replace them, so take an identity's username
     *  from the PKI, and only if it names that identity back. */
    private CompletableFuture<String> usernameOf(PublicKeyHash identity) {
        return network.coreNode.getUsername(identity)
                .thenCompose(name -> network.coreNode.getPublicKeyHash(name)
                        .thenApply(id -> {
                            if (! id.equals(Optional.of(identity)))
                                throw new IllegalStateException("No username for " + identity);
                            return name;
                        }));
    }

    public CompletableFuture<Boolean> sendFollowRequest(String targetUsername, SymmetricKey requestedKey) {
        return sendFollowRequest(targetUsername, requestedKey, Optional.empty());
    }

    private CompletableFuture<Boolean> sendFollowRequest(String targetUsername, SymmetricKey requestedKey, Optional<Channel> givenChannel) {
        return getSharingFolder().thenCompose(sharing -> {
            // following someone who doesn't follow us, e.g. after they removed us, is when a request asks them to
            // follow back
            return getFollowing().thenCompose(following -> getFollowerNames().thenCompose(followers -> {
                if (following.contains(targetUsername) && followers.contains(targetUsername)) {
                    return Futures.errored(new Exception("You are already friends with " + targetUsername));
                }
                // asking to follow someone we have unfollowed means we want to follow them again, but a block has to be
                // undone explicitly
                return getBlocked().thenCompose(blocked -> blocked.contains(targetUsername) ?
                                Futures.<Boolean>errored(new Exception("User " + targetUsername + " is blocked, unblock them first")) :
                                getUnfollowed().thenCompose(unfollowed -> unfollowed.contains(targetUsername) ?
                                        followAgain(targetUsername) :
                                        Futures.of(true)))
                        .thenCompose(x -> givenChannel.map(Futures::of).orElseGet(() -> channelTo(targetUsername))).thenCompose(channel -> {
                    // Record the pending request before sending it, otherwise their reply can't be recognised.
                    // If anything fails, roll back what this call added so the UI lets the user try again.
                    return sharing.hasChild(targetUsername, crypto.hasher, network)
                            .thenCompose(dirExisted -> getPendingOutgoingFollowRequests().thenCompose(pending -> {
                                boolean wasPending = pending.pendingOutgoingFollowRequests.contains(targetUsername);
                                return Futures.<Boolean>asyncExceptionally(
                                        () -> sharing.getOrMkdirs(PathUtil.get(targetUsername), network, true, mirrorBatId(), crypto)
                                                .<Boolean>thenCompose(friendRoot -> {
                                                    EntryPoint entry = new EntryPoint(friendRoot.getPointer().capability.readOnly(), username);
                                                    FollowRequest followReq = new FollowRequest(Optional.of(entry), Optional.ofNullable(requestedKey));
                                                    return changePendingSocialState(current -> current.withPending(targetUsername))
                                                            .<Boolean>thenCompose(x -> sendOn(channel, followReq, 3));
                                                }),
                                        // an earlier request to them may still be answered, so leave its state alone
                                        t -> (wasPending ? Futures.of(true) : rollbackFollowRequest(targetUsername, ! dirExisted))
                                                .exceptionally(rollbackError -> false)
                                                .<Boolean>thenCompose(x -> Futures.errored(t)));
                            }));
                });
            }));
        });
    }

    /** Pending is cleared before the dir is removed, so a failure in between leaves them looking like a follower
     *  until the request is resent, rather than pending with no dir. */
    private CompletableFuture<Boolean> rollbackFollowRequest(String targetUsername, boolean removeDir) {
        return removeFromPendingOutgoing(targetUsername)
                .thenCompose(x -> ! removeDir ?
                        Futures.of(true) :
                        getSharingFolder().thenCompose(sharing -> sharing.getChild(targetUsername, crypto.hasher, network)
                                .thenCompose(dir -> dir.isEmpty() ?
                                        Futures.of(true) :
                                        dir.get().remove(sharing, PathUtil.get(username, SHARED_DIR_NAME, targetUsername), this)
                                                .thenApply(y -> true))));
    }

    @JsMethod
    public CompletableFuture<SocialFeed> getSocialFeed() {
        return getByPath(PathUtil.get(username, FEED_DIR_NAME))
                .thenCompose(feedDirOpt -> {
                    if (feedDirOpt.isEmpty())
                        return SocialFeed.create(this);
                    return SocialFeed.load(feedDirOpt.get(), this);
                });
    }

    public CompletableFuture<Boolean> unShareReadAccess(Path path, String readerToRemove) {
        return unShareReadAccessWith(path, Collections.singleton(readerToRemove)).thenApply(x -> true);
    }

    public CompletableFuture<Boolean> unShareWriteAccess(Path path, String writerToRemove) {
        return unShareWriteAccessWith(path, Collections.singleton(writerToRemove)).thenApply(x -> true);
    }

    private CompletableFuture<Snapshot> rotateAllKeys(FileWrapper file,
                                                      FileWrapper parent,
                                                      boolean rotateSigners,
                                                      Snapshot initial,
                                                      Committer c) {
        return rotateAllKeys(file, parent, rotateSigners, new HashMap<>(), initial, c);
    }

    /**
     * @param rotatedSigners collects the new signer for each old one, when rotating signers
     */
    private CompletableFuture<Snapshot> rotateAllKeys(FileWrapper file,
                                                      FileWrapper parent,
                                                      boolean rotateSigners,
                                                      Map<PublicKeyHash, PublicKeyHash> rotatedSigners,
                                                      Snapshot initial,
                                                      Committer c) {
        // 1) rotate all the symmetric keys and optionally signers
        // 2) if parent signer is different, add a link node pointing to the new child
        // 2) update parent pointer to new child/link
        // 3) delete old subtree
        PublicKeyHash owner = parent.owner();
        SigningPrivateKeyAndPublicHash parentSigner = parent.signingPair();
        AbsoluteCapability parentCap = parent.getPointer().capability;
        AbsoluteCapability originalCap = file.getPointer().capability;
        // A file in a writing space of its own is reached through a link in its parent's, whether or not this rotation
        // replaces its signer. Rotating one without the link pointed it at its parent as if they shared a writer.
        boolean ownWritingSpace = rotateSigners || ! file.writer().equals(parent.writer());
        return (rotateSigners ?
                CryptreeNode.initAndAuthoriseSigner(
                        owner,
                        parentSigner,
                        SigningKeyPair.randomWriter(crypto), network, initial, c) :
                Futures.of(new Pair<>(initial, file.signingPair())))
                .thenCompose(p -> {
                    if (rotateSigners)
                        rotatedSigners.put(file.writer(), p.right.publicKeyHash);
                    Optional<RelativeCapability> newParentLink = Optional.of(
                            ownWritingSpace ?
                                    new RelativeCapability(
                                            Optional.of(parent.writer()),
                                            crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH),
                                            Optional.of(Bat.random(crypto.random)),
                                            SymmetricKey.random(),
                                            Optional.empty()):
                                    new RelativeCapability(
                                            Optional.empty(),
                                            parent.getPointer().capability.getMapKey(),
                                            parent.getPointer().capability.bat,
                                            parent.getParentKey(),
                                            Optional.empty())
                    );
                    return file.getPointer().fileAccess.rotateAllKeys(
                            true,
                            new CryptreeNode.CapAndSigner((WritableAbsoluteCapability)
                                    originalCap, file.signingPair()),
                            new CryptreeNode.CapAndSigner(new WritableAbsoluteCapability(
                                    owner,
                                    p.right.publicKeyHash,
                                    crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH),
                                    Optional.of(Bat.random(crypto.random)),
                                    SymmetricKey.random(),
                                    SymmetricKey.random()),
                                    p.right),
                            new CryptreeNode.CapAndSigner((WritableAbsoluteCapability) parentCap, parent.signingPair()),
                            new CryptreeNode.CapAndSigner((WritableAbsoluteCapability) parentCap, parent.signingPair()),
                            newParentLink,
                            Optional.empty(),
                            mirrorBatId(),
                            rotateSigners,
                            rotatedSigners,
                            network,
                            crypto,
                            p.left,
                            c)
                            .thenCompose(rotated -> {
                                // add a link in same writing space as parent to restrict rename access
                                if (ownWritingSpace) {
                                    SymmetricKey linkRBase = SymmetricKey.random();
                                    SymmetricKey linkParent = newParentLink.get().rBaseKey;
                                    SymmetricKey linkWBase = SymmetricKey.random();
                                    byte[] linkMapKey = newParentLink.get().getMapKey();
                                    Optional<Bat> linkBat = newParentLink.get().bat;
                                    WritableAbsoluteCapability linkCap = new WritableAbsoluteCapability(owner,
                                            parentCap.writer, linkMapKey, linkBat, linkRBase, linkWBase);
                                    return CryptreeNode.createAndCommitLink(parent, rotated.right,
                                            file.getFileProperties(), linkCap, linkParent,
                                            mirrorBatId(), crypto, network, rotated.left, c)
                                            .thenApply(newSnapshot -> new Pair<>(newSnapshot, linkCap));
                                } else
                                    return Futures.of(rotated);
                            });
                }).thenCompose(rotated ->
                                parent.getPointer().fileAccess.updateChildLink(
                                        rotated.left, c, (WritableAbsoluteCapability) parentCap,
                                        parentSigner, file.isLink() ? file.getLinkPointer().capability : originalCap,
                                        new NamedAbsoluteCapability(file.getName(), rotated.right,
                                                Optional.of(file.getFileProperties().isDirectory),
                                                Optional.of(file.getFileProperties().mimeType),
                                                Optional.of(file.getFileProperties().created)),
                                        network, crypto.random, crypto.hasher)
                                        .thenCompose(s -> IpfsTransaction.call(owner,
                                                tid -> FileWrapper.deleteAllChunks(
                                                        file.writableFilePointer(),
                                                        file.signingPair(),
                                                        rotateSigners,
                                                        tid, crypto.hasher, network, s, c), network.dhtClient))
                                        .thenCompose(s -> rotateSigners ?
                                                CryptreeNode.deAuthoriseSigner(owner, parentSigner, file.writer(),
                                                        network, s, c) :
                                                Futures.of(s)));
    }

    /**
     * Remove read access to a file for the supplied readers.
     * The readers can include the inbuilt friend groupUid and followers groupUid
     * If the friend group is supplied - in addition to removing read access for the friend group,
     * all individual friends that currently have read access will lose read access
     * If the followers group is supplied - in addition to removing read access for the follower group AND friend
     * group all individual users that currently have read access will lose read access
     *
     * @param path - The path to the file/dir to revoke access to
     * @param initialReadersToRemove - The usernames or groupUids to revoke read access to
     * @return The resulting snapshot of the filesystem after rotating keys
     */
    @JsMethod
    public CompletableFuture<Snapshot> unShareReadAccessWith(Path path, Set<String> initialReadersToRemove) {
        //does list of readers include groups?
        boolean hasGroups = initialReadersToRemove.stream().anyMatch(i -> i.startsWith("."));
        return (hasGroups ?
                getSocialState().thenCompose(social -> sharedWith(path)
                        .thenCompose(fileSharingState ->
                                gatherAllUsernamesToUnshare(social, fileSharingState.readAccess, initialReadersToRemove)
                        )) :
                Futures.of(initialReadersToRemove))
                .thenCompose(users -> getUserRoot()
                        .thenCompose(home -> network.synchronizer.applyComplexUpdate(signer.publicKeyHash, home.signingPair(),
                                (s, c) -> unShareReadAccessWith(path, users, s, c))));
    }

    public CompletableFuture<Snapshot> unShareReadAccessWith(Path path,
                                                             Set<String> readersToRemove,
                                                             Snapshot s,
                                                             Committer c) {
        String pathString = path.toString();
        String absolutePathString = pathString.startsWith("/") ? pathString : "/" + pathString;
        return getByPath(absolutePathString, s).thenCompose(opt -> {
            FileWrapper toUnshare = opt.orElseThrow(() -> new IllegalStateException("Specified un-shareWith path " + absolutePathString + " does not exist"));
            // now change to new base keys, clean some keys and mark others as dirty
            return getByPath(path.getParent().toString(), s)
                    .thenCompose(parent -> rotateAllKeys(toUnshare, parent.get(), false, toUnshare.version, c)
                            .thenCompose(markedDirty -> {
                                return sharedWithCache.removeSharedWith(SharedWithCache.Access.READ, path, readersToRemove, markedDirty, c, network)
                                        .thenCompose(s2 -> reSendAllSharesAndLinksRecursive(path, s2, c));
                            }));
        });
    }

    /**
     * Remove write access to a file for the supplied writers.
     * The readers can include the inbuilt friend groupUid and followers groupUid
     * If the friend group is supplied - in addition to removing write access for the friend group,
     * all individual friends that currently have write access will lose write access
     * If the followers group is supplied - in addition to removing write access for the follower group AND friend
     * group all individual users that currently have write access will lose write access
     *
     * @param path - The path to the file/dir to revoke access to
     * @param initialWritersToRemove - The usernames or groupUids to revoke write access to
     * @return
     */
    @JsMethod
    public CompletableFuture<Snapshot> unShareWriteAccessWith(Path path, Set<String> initialWritersToRemove) {
        //does list of readers include groups?
        boolean hasGroups = initialWritersToRemove.stream().anyMatch(i -> i.startsWith("."));
        return (hasGroups ?
                getSocialState().thenCompose(social -> sharedWith(path)
                        .thenCompose(fileSharingState ->
                            gatherAllUsernamesToUnshare(social, fileSharingState.writeAccess, initialWritersToRemove)
                        )) :
                Futures.of(initialWritersToRemove))
                .thenCompose(writersToRemove -> unShareWriteAccessWithExactly(path, writersToRemove));
    }

    private CompletableFuture<Snapshot> unShareWriteAccessWithExactly(Path path, Set<String> writersToRemove) {
        // 1. Authorise new writer pair as an owned key to parent's writer
        // 2. Rotate all keys (except data keys which are marked as dirty)
        // 3. Update link from parent to point to new rotated child
        // 4. Delete old file and subtree
        // 5. Remove old writer from parent owned keys
        String pathString = path.toString();
        String absolutePathString = pathString.startsWith("/") ? pathString : "/" + pathString;
        return getByPath(absolutePathString).thenCompose(opt -> {
            FileWrapper toUnshare = opt.orElseThrow(() -> new IllegalStateException("Specified un-shareWith path " + absolutePathString + " does not exist"));
            return getByPath(path.getParent().toString())
                    .thenCompose(parentOpt -> {
                        FileWrapper parent = parentOpt.get();
                        Map<PublicKeyHash, PublicKeyHash> rotatedSigners = new HashMap<>();
                        return getWriterQuotas(toUnshare.owner()).thenCompose(quotas ->
                                network.synchronizer.applyComplexUpdate(signer.publicKeyHash,
                                parent.signingPair(), (s, c) -> rotateAllKeys(toUnshare, parent, true, rotatedSigners, s, c)
                                .thenCompose(s2 ->
                                        sharedWithCache.removeSharedWith(SharedWithCache.Access.WRITE,
                                                path, writersToRemove, s2, c, network))
                                        .thenCompose(s3 -> reSendAllSharesAndLinksRecursive(path, s3, c)))
                                .thenCompose(res -> carryOverWriterQuotas(quotas, rotatedSigners)
                                        .thenApply(x -> res)));
                    });
        });
    }

    /** The caps on our writing spaces, empty if we don't own them */
    private CompletableFuture<Map<PublicKeyHash, Long>> getWriterQuotas(PublicKeyHash owner) {
        if (! owner.equals(signer.publicKeyHash))
            return Futures.of(Collections.emptyMap());
        return getWriteShareQuotas()
                .thenApply(infos -> infos.stream()
                        .filter(i -> i.quota.isPresent())
                        .collect(Collectors.toMap(i -> i.writer, i -> i.quota.get())));
    }

    /** A capped writing space whose signer has been rotated keeps its cap.
     *  The old signer is only de-authorised, not emptied, so the server can't tell it has gone and its cap is removed here.
     */
    private CompletableFuture<Boolean> carryOverWriterQuotas(Map<PublicKeyHash, Long> quotas,
                                                             Map<PublicKeyHash, PublicKeyHash> rotatedSigners) {
        return Futures.reduceAll(rotatedSigners.entrySet(), true,
                (b, e) -> quotas.containsKey(e.getKey()) ?
                        network.spaceUsage.setWriterQuota(signer, e.getValue(), Optional.of(quotas.get(e.getKey())))
                                .thenCompose(set -> network.spaceUsage.setWriterQuota(signer, e.getKey(), Optional.empty())
                                        .exceptionally(t -> {
                                            LOG.log(Level.WARNING, "Couldn't remove the cap of rotated signer " + e.getKey(), t);
                                            return false;
                                        })
                                        .thenApply(removed -> set)) :
                        Futures.of(b),
                (a, b) -> a && b);
    }

    /** The root of a writing space which has been shared with write access */
    private CompletableFuture<FileWrapper> getWriteShareRoot(Path path) {
        return getByPath(path.getParent())
                .thenCompose(parentOpt -> parentOpt
                        .map(parent -> parent.getChild(path.getFileName().toString(), crypto.hasher, network)
                                .thenApply(fileOpt -> {
                                    FileWrapper file = fileOpt.orElseThrow(() -> new IllegalStateException("Unable to read " + path));
                                    if (! file.owner().equals(signer.publicKeyHash))
                                        throw new IllegalStateException("Only the owner can limit the space of a shared folder");
                                    if (file.writer().equals(parent.writer()))
                                        throw new IllegalStateException("Share with write access first");
                                    return file;
                                }))
                        .orElseGet(() -> Futures.errored(new IllegalStateException("Unable to read " + path.getParent()))));
    }

    /** Limit the space that a folder shared with write access, and everything in it, can use
     *
     * @param bytes the new limit, or empty to remove it
     */
    public CompletableFuture<Boolean> setWriteShareQuota(Path path, Optional<Long> bytes) {
        return getWriteShareRoot(path)
                .thenCompose(file -> network.spaceUsage.setWriterQuota(signer, file.writer(), bytes));
    }

    @JsMethod
    public CompletableFuture<Boolean> setWriteShareQuota(Path path, double bytes) {
        return setWriteShareQuota(path, Optional.of((long) bytes));
    }

    @JsMethod
    public CompletableFuture<Boolean> removeWriteShareQuota(Path path) {
        return setWriteShareQuota(path, Optional.empty());
    }

    /**
     * @return the limit on, and usage of, a folder we have shared with write access
     */
    @JsMethod
    public CompletableFuture<WriterUsageInfo> getWriteShareQuota(Path path) {
        return getWriteShareRoot(path)
                .thenCompose(file -> authoriser.withSignedRequest(SpaceUsage.writerUsagePath(signer.publicKeyHash, file.writer()),
                        signedRequest -> network.spaceUsage.getWriterUsage(signer.publicKeyHash, file.writer(), signedRequest)));
    }

    /**
     * @return every writing space of ours with a limit on its space
     */
    @JsMethod
    public CompletableFuture<List<MultiFactorAuthMethod>> getSecondAuthMethods() {
        return authoriser.withSignedRequest(Constants.LOGIN_URL + "listMfa",
                signedRequest -> network.account.getSecondAuthMethods(username, signedRequest));
    }

    @JsMethod
    public CompletableFuture<List<WriterUsageInfo>> getWriteShareQuotas() {
        return authoriser.withSignedRequest(SpaceUsage.writerQuotasPath(),
                signedRequest -> network.spaceUsage.getWriterQuotas(signer.publicKeyHash, signedRequest));
    }

    /** For someone we have shared a folder with, with write access.
     *
     * @return how much space is left in a writable folder, if its owner has limited it
     */
    @JsMethod
    public CompletableFuture<WriterUsageInfo> getWriteUsageInfo(FileWrapper file) {
        if (! file.isWritable())
            return Futures.errored(new IllegalStateException("Not writable: " + file.getName()));
        return network.spaceUsage.getWriterUsage(file.owner(), file.writer(), file.signingPair().secret);
    }

    @JsMethod
    public CompletableFuture<FileSharedWithState> sharedWith(Path p) {
        return getUserRoot().thenCompose(home -> sharedWithCache.getSharedWith(p, home.version));
    }

    @JsMethod
    public CompletableFuture<SharedWithState> getDirectorySharingState(Path dir) {
        // The global root and home folders cannot be shared
        if (dir.getNameCount() == 0 || username == null)
            return Futures.of(SharedWithState.empty());
        return getUserRoot().thenCompose(home -> sharedWithCache.getDirSharingState(dir, home.version));
    }

    @JsMethod
    public CompletableFuture<Boolean> processShared(BiConsumer<String, SharedWithState> processor) {
        return getUserRoot().thenCompose(home -> sharedWithCache.processShared(processor, username, home.version));
    }

    @JsMethod
    public CompletableFuture<Snapshot> shareReadAccessWithFriends(Path path) {
        return getSocialState()
                .thenApply(s -> s.getFriendsGroupUid())
                .thenCompose(friendsGroupUid -> getByPath(path.toString())
                        .thenCompose(file -> getUserRoot()
                                .thenCompose(home -> network.synchronizer.applyComplexUpdate(signer.publicKeyHash, home.signingPair(),
                                        (s, c) -> shareReadAccessWith(file.orElseThrow(() ->
                                new IllegalStateException("Could not find path " + path)), path, Collections.singleton(friendsGroupUid), s, c)))));
    }

    @JsMethod
    public CompletableFuture<Snapshot> shareReadAccessWithFollowers(Path path) {
        return getSocialState()
                .thenApply(s -> s.getFollowersGroupUid())
                .thenCompose(followersGroupUid -> getByPath(path.toString())
                        .thenCompose(file -> getUserRoot()
                                .thenCompose(home -> network.synchronizer.applyComplexUpdate(signer.publicKeyHash, home.signingPair(),
                                        (s, c) -> shareReadAccessWith(file.orElseThrow(() ->
                                                new IllegalStateException("Could not find path " + path.toString())),
                                                path, Collections.singleton(followersGroupUid),s , c)))));
    }

    /*
        Taking into account currently shared users/groups and users/groups selected for unsharing, build a list that is group aware:
        unsharing a group also unshares its members who were shared with individually.
        Followers contain friends, so unsharing followers also unshares the friends group. Custom groups can overlap without
        either containing the other, so no such rule applies to them.
     */
    private CompletableFuture<Set<String>> gatherAllUsernamesToUnshare(SocialState social,
                                                                       Set<String> currentSharedWithUsernames,
                                                                       Set<String> usernamesToUnshare) {
        String friendGroupUid = social.getFriendsGroupUid();
        String followersGroupUid = social.getFollowersGroupUid();

        Set<String> usersToUnshare = new HashSet<>(usernamesToUnshare);
        if (usernamesToUnshare.contains(followersGroupUid) && currentSharedWithUsernames.contains(friendGroupUid))
            usersToUnshare.add(friendGroupUid);
        List<String> groups = usernamesToUnshare.stream()
                .filter(n -> n.startsWith("."))
                .collect(Collectors.toList());
        return Futures.reduceAll(groups, usersToUnshare,
                (res, groupUid) -> getGroupMembersForUnshare(social, groupUid)
                        .thenApply(members -> {
                            HashSet<String> toAdd = new HashSet<>(currentSharedWithUsernames);
                            toAdd.retainAll(members);
                            res.addAll(toAdd);
                            return res;
                        }),
                (a, b) -> b);
    }

    private CompletableFuture<Set<String>> getGroupMembersForUnshare(SocialState social, String groupUid) {
        if (groupUid.equals(social.getFriendsGroupUid()))
            return Futures.of(social.getFriends());
        if (groupUid.equals(social.getFollowersGroupUid()))
            return Futures.of(social.getFollowers());
        return getGroupMembers(groupUid);
    }

    @JsMethod
    public CompletableFuture<Snapshot> shareReadAccessWith(Path path, Set<String> readersToAdd) {
        return getUserRoot()
                .thenCompose(home -> network.synchronizer.applyComplexUpdate(signer.publicKeyHash, home.signingPair(),
                        (s, c) -> shareReadAccessWith(path, readersToAdd, s, c)));
    }

    public CompletableFuture<Snapshot> shareReadAccessWith(Path path, Set<String> readersToAdd, Snapshot s, Committer c) {
        if (readersToAdd.isEmpty())
            return Futures.of(s);

        return getByPath(path.toString(), s)
                .thenCompose(file -> shareReadAccessWith(file.orElseThrow(() ->
                        new IllegalStateException("Could not find path " + path)), path, readersToAdd, s, c));
    }

    public CompletableFuture<Snapshot> reSendAllSharesAndLinksRecursive(Path start, Snapshot in, Committer c) {
        return reSendAllSharesRecursive(start, true, in, c);
    }

    private CompletableFuture<Snapshot> reSendAllSharesRecursive(Path start, boolean andLinks, Snapshot in, Committer c) {
        return (start.getParent() == null ? sharedWithCache.getAllShares(username, in) : sharedWithCache.getAllDescendantShares(start, in))
                .thenCompose(toReshare -> (toReshare.isEmpty() ?
                        Futures.of(Collections.<String>emptySet()) :
                        sharingDirNames(in))
                        .thenCompose(recipients -> Futures.reduceAll(toReshare.entrySet(),
                        in,
                        (s, e) -> reshare(e.getKey(), e.getValue(), recipients, s, c),
                        (a, b) -> b))
                        .thenCompose(s2 -> ! andLinks ? Futures.of(s2) : Futures.reduceAll(linksByLabel(toReshare).values(), s2,
                                (s, link) -> updateSecretLinkAgain(link.left, link.right, s, c),
                                (a, b) -> b)));
    }

    /** Each secret link is made again with a new label and password, so the old text opens nothing, and the old one
     *  is forgotten: after a full rotation what it held is unreachable, so nothing needs revoking.
     */
    private CompletableFuture<Boolean> renewSecretLinks() {
        return getAllSecretLinks().thenCompose(links -> {
            Map<Long, SecretLinkSummary> byLabel = new LinkedHashMap<>();
            for (SecretLinkSummary l : links)
                if (! byLabel.containsKey(l.props.label) || (byLabel.get(l.props.label).props.members.isEmpty() && ! l.props.members.isEmpty()))
                    byLabel.put(l.props.label, l);
            return Futures.reduceAll(byLabel.values(), true, (b, l) -> {
                LinkProperties props = l.props;
                List<String> paths = props.members.isEmpty() ?
                        Arrays.asList(l.paths()) :
                        props.members.stream().map(m -> m.path).collect(Collectors.toList());
                List<String> writable = props.members.isEmpty() ?
                        (props.isLinkWritable ? paths : Collections.emptyList()) :
                        props.members.stream().filter(m -> m.writable).map(m -> m.path).collect(Collectors.toList());
                return forgetSecretLink(props.label, paths)
                        .thenCompose(x -> createSecretLink(paths, writable, props.expiry, props.maxRetrievals, props.userPassword, props.open))
                        .thenApply(x -> true)
                        .exceptionally(t -> {
                            LOG.log(Level.WARNING, "Couldn't make the secret link to " + paths + " again", t);
                            return false;
                        });
            }, (a, c) -> a && c);
        });
    }

    private CompletableFuture<Set<String>> sharingDirNames(Snapshot s) {
        return getByPath(PathUtil.get(username, SHARED_DIR_NAME).toString(), s)
                .thenCompose(sharing -> sharing.get().getChildren(s, crypto.hasher, network, true))
                .thenApply(children -> children.stream()
                        .map(FileWrapper::getName)
                        .collect(Collectors.toSet()));
    }

    /** A follower part way through removal has no sharing dir left, but can still be recorded on items shared
     *  with them until their caps are revoked, so they are skipped rather than failing the removal.
     */
    private CompletableFuture<Snapshot> reshare(Path start,
                                                SharedWithState file,
                                                Set<String> recipients,
                                                Snapshot in,
                                                Committer c) {
        Function<Set<String>, Set<String>> reachable = users -> users.stream()
                .filter(recipients::contains)
                .collect(Collectors.toSet());
        return Futures.reduceAll(file.readShares().entrySet(), in,
                        (s, e) -> unlessGone(start.resolve(e.getKey()), false, s,
                                p -> shareReadAccessWith(p, reachable.apply(e.getValue()), s, c)),
                        (a, b) -> b)
                .thenCompose(s2 -> Futures.reduceAll(file.writeShares().entrySet(),
                        s2,
                        (s, e) -> unlessGone(start.resolve(e.getKey()), true, s,
                                p -> sendWriteCapToAll(p, reachable.apply(e.getValue()), s, c)),
                        (a, b) -> b));
    }

    /** Anyone who can write to a folder can delete or rename an item in it that the owner has shared, and the owner's
     *  record of the share stays. What is gone needs no share, and what was renamed loses it. Neither may stop a revocation.
     */
    private CompletableFuture<Snapshot> unlessGone(Path item,
                                                   boolean writable,
                                                   Snapshot in,
                                                   Function<Path, CompletableFuture<Snapshot>> send) {
        return Futures.asyncExceptionally(() -> send.apply(item),
                t -> isGone(item, writable, in).thenCompose(gone -> gone ? Futures.of(in) : Futures.errored(t)));
    }

    /** Whether an item's folder no longer names it, or names a new one, which isn't the writing space of its own that
     *  was shared for writing. An item that is still named, but can't be read, isn't gone, unless the key change has
     *  just left it out */
    private CompletableFuture<Boolean> isGone(Path item, boolean writable, Snapshot in) {
        Path folder = item.getParent();
        return folder == null ?
                Futures.of(false) :
                getByPath(folder.toString(), in).thenCompose(opt -> opt.isEmpty() ?
                        isGone(folder, false, in) :
                        opt.get().getChildrenCapabilities(crypto.hasher, network)
                                .thenCompose(children -> children.stream()
                                        .noneMatch(c -> c.name.name.equals(item.getFileName().toString())) ?
                                        Futures.of(true) :
                                        ! writable ? Futures.of(false) :
                                        getByPath(item.toString(), in).thenApply(file ->
                                                file.filter(f -> f.writer().equals(opt.get().writer())).isPresent())));
    }

    /** A link is recorded under each of its members, but is sent once, from a record that knows its members */
    private static Map<Long, Pair<String, LinkProperties>> linksByLabel(Map<Path, SharedWithState> shares) {
        Map<Long, Pair<String, LinkProperties>> res = new LinkedHashMap<>();
        for (Map.Entry<Path, SharedWithState> dir : shares.entrySet())
            for (Map.Entry<String, Set<LinkProperties>> file : dir.getValue().links().entrySet())
                for (LinkProperties props : file.getValue()) {
                    Pair<String, LinkProperties> existing = res.get(props.label);
                    if (existing == null || (existing.right.members.isEmpty() && ! props.members.isEmpty()))
                        res.put(props.label, new Pair<>(dir.getKey().resolve(file.getKey()).toString(), props));
                }
        return res;
    }

    /** A record's champ hash goes stale whenever the link is written, so update from the current value */
    private CompletableFuture<Snapshot> updateSecretLinkAgain(String path, LinkProperties props, Snapshot in, Committer c) {
        return currentLinkHash(props.label, in)
                .thenCompose(current -> current.isEmpty() ?
                        Futures.of(in) :
                        Futures.asyncExceptionally(() -> updateSecretLink(path, props.withExisting(current), in, c),
                                t -> updateLinkWithoutGoneItems(path, props.withExisting(current), t, in, c)));
    }

    /** As unlessGone, but a link can hold several items: whoever has it keeps those that are left */
    private CompletableFuture<Snapshot> updateLinkWithoutGoneItems(String path, LinkProperties props, Throwable failure,
                                                                   Snapshot in, Committer c) {
        List<LinkMember> items = props.members.isEmpty() ?
                Collections.singletonList(new LinkMember(path, props.isLinkWritable)) :
                props.members;
        return Futures.combineAllInOrder(items.stream()
                        .map(m -> isGone(PathUtil.getUntrimmed(m.path), m.writable, in))
                        .collect(Collectors.toList()))
                .thenCompose(gone -> {
                    if (! gone.contains(true))
                        return Futures.errored(failure);
                    List<LinkMember> left = new ArrayList<>(), lost = new ArrayList<>();
                    for (int i = 0; i < items.size(); i++)
                        (gone.get(i) ? lost : left).add(items.get(i));
                    return linkMembers(props, in).thenCompose(found -> {
                        // one renamed outside of what got new keys is still in the link, under its new path
                        found.stream()
                                .filter(f -> left.stream().noneMatch(m -> PathUtil.get(m.path).equals(PathUtil.get(f.path))))
                                .forEach(left::add);
                        // as deleting the last item of a link oneself does
                        return left.isEmpty() ?
                                forgetSecretLink(props.label, lost.stream().map(m -> m.path).collect(Collectors.toList()), in, c) :
                                Futures.reduceAll(lost, in,
                                                (s, m) -> sharedWithCache.removeSecretLink(PathUtil.get(m.path), props.label, s, c, network),
                                                (a, b) -> b)
                                        .thenCompose(s -> updateSecretLink(path, props.withMembers(left), s, c));
                    });
                });
    }

    private CompletableFuture<Snapshot> shareReadAccessWith(FileWrapper file,
                                                            Path p,
                                                            Set<String> readersToAdd,
                                                            Snapshot in,
                                                            Committer c) {
        ensureAllowedToShare(file, username, false);
        // resharing someone else's file passes on their introduction with it, if they gave us one (remove-pki §9)
        PublicKeyHash owner = file.owner();
        CompletableFuture<Optional<FriendLink>> introduction = owner.equals(signer.publicKeyHash) ?
                Futures.of(Optional.empty()) :
                getFriendLinkStore()
                        .thenApply(store -> Optional.ofNullable(store.introductions.get(owner)))
                        .exceptionally(t -> Optional.empty());
        return introduction.thenCompose(intro -> {
            BiFunction<FileWrapper, FileWrapper, CompletableFuture<Snapshot>> sharingFunction = (sharedDir, fileWrapper) ->
                    CapabilityStore.addReadOnlySharingLinkTo(sharedDir, fileWrapper.getPointer().capability,
                                    c, network, crypto)
                            .thenCompose(s2 -> intro.isEmpty() ?
                                    Futures.of(s2) :
                                    CapabilityStore.addIntroductionTo(sharedDir, intro.get(), s2, c, network, crypto));
            return Futures.reduceAll(readersToAdd,
                    in,
                    (s, username) -> shareAccessWith(file, username, sharingFunction, s),
                    (a, b) -> a.mergeAndOverwriteWith(b));
        }).thenCompose(result -> updatedSharedWithCache(file, p, readersToAdd, SharedWithCache.Access.READ, result, c));
    }

    @JsMethod
    public CompletableFuture<Snapshot> shareWriteAccessWith(Path fileToShare,
                                                            Set<String> writersToAdd) {
        return getByPath(fileToShare.getParent())
                .thenCompose(parentOpt -> ! parentOpt.isPresent() ?
                                Futures.errored(new IllegalStateException("Unable to read " + fileToShare.getParent())) :
                parentOpt.get().getChild(fileToShare.getFileName().toString(), crypto.hasher, network)
                        .thenCompose(fileOpt -> ! fileOpt.isPresent() ?
                                Futures.errored(new IllegalStateException("Unable to read " + fileToShare)) :
                                shareWriteAccessWith(fileOpt.get(), fileToShare, parentOpt.get(), writersToAdd)));
    }

    private CompletableFuture<Snapshot> shareWriteAccessWith(FileWrapper file,
                                                             Path pathToFile,
                                                             FileWrapper parent,
                                                             Set<String> writersToAdd) {
        // There are 2 situations:
        // a) file already has a different signing key than parent,
        //    in which case, just share a write cap
        //
        // b) file needs to be moved to a different signing key (along with its subtree)
        // 1) move the subtree to a new signing key, keeping all its keys and blocks
        // 2) update parent pointer
        // 3) delete old subtree
        // 4) then reshare all sub sharees
        ensureAllowedToShare(file, username, true);
        SigningPrivateKeyAndPublicHash currentSigner = file.signingPair();
        boolean changeSigner = currentSigner.publicKeyHash.equals(parent.signingPair().publicKeyHash);

        if (! changeSigner) {
            return network.synchronizer.applyComplexUpdate(signer.publicKeyHash,
                    parent.signingPair(), (s, c) -> sharedWithCache.addSharedWith(SharedWithCache.Access.WRITE, pathToFile, writersToAdd, s, c, network)
                    .thenCompose(s2 -> sendWriteCapToAll(pathToFile, writersToAdd, s2, c)));
        }

        return network.synchronizer.applyComplexUpdate(signer.publicKeyHash,
                file.signingPair(), (s, c) -> moveToNewWritingSpace(file, parent, s, c)
                        .thenCompose(s2 -> sharedWithCache
                                .addSharedWith(SharedWithCache.Access.WRITE, pathToFile, writersToAdd, s2, c, network)
                                .thenCompose(s3 -> reSendAllSharesAndLinksRecursive(pathToFile, s3, c))
                        ));
    }

    /** Move a file/dir and its subtree into a new writing space, without rotating any keys.
     *
     *  Granting write access doesn't compromise any existing key, so the subtree's cryptree nodes
     *  are re-homed under a new signing key unchanged, rather than being re-encrypted and rewritten.
     *  Only the subtree root is rewritten, to hold the new signer link and to point at the link node
     *  which is created in the parent's writing space to restrict rename access.
     *
     *  Revoking access is different, and still requires rotateAllKeys.
     */
    private CompletableFuture<Snapshot> moveToNewWritingSpace(FileWrapper file,
                                                              FileWrapper parent,
                                                              Snapshot initial,
                                                              Committer c) {
        PublicKeyHash owner = parent.owner();
        SigningPrivateKeyAndPublicHash parentSigner = parent.signingPair();
        WritableAbsoluteCapability parentCap = parent.writableFilePointer();
        WritableAbsoluteCapability originalCap = file.writableFilePointer();
        SigningPrivateKeyAndPublicHash originalSigner = file.signingPair();
        AbsoluteCapability originalChildLink = file.isLink() ?
                file.getLinkPointer().capability :
                file.getPointer().capability;
        FileProperties props = file.getFileProperties();

        byte[] linkMapKey = crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH);
        Optional<Bat> linkBat = Optional.of(Bat.random(crypto.random));
        SymmetricKey linkParentKey = SymmetricKey.random();
        WritableAbsoluteCapability linkCap = new WritableAbsoluteCapability(owner, parentCap.writer,
                linkMapKey, linkBat, SymmetricKey.random(), SymmetricKey.random());
        RelativeCapability newParentLink = new RelativeCapability(Optional.of(parentCap.writer),
                linkMapKey, linkBat, linkParentKey, Optional.empty());

        return CryptreeNode.initAndAuthoriseSigner(owner, parentSigner,
                        SigningKeyPair.randomWriter(crypto), network, initial, c)
                .thenCompose(p -> {
                    SigningPrivateKeyAndPublicHash newSigner = p.right;
                    WritableAbsoluteCapability newCap = originalCap.withSigner(newSigner.publicKeyHash);
                    SymmetricLinkToSigner signerLink = SymmetricLinkToSigner
                            .fromPair(originalCap.wBaseKey.get(), newSigner);
                    CryptreeNode newRoot = file.getPointer().fileAccess
                            .withWriterLink(originalCap.rBaseKey, signerLink)
                            .withParentLink(file.getParentKey(), newParentLink);
                    FileWrapper.MovedSubtree moved = new FileWrapper.MovedSubtree(parentCap);
                    return IpfsTransaction.call(owner, tid -> network.uploadChunk(p.left, c, newRoot, owner,
                                            originalCap.getMapKey(), newSigner, tid)
                                    .thenCompose(v -> FileWrapper.copyAllChunks(false, originalCap, newSigner,
                                            tid, crypto.hasher, network, moved, v, c))
                                    .thenCompose(v -> reparentNestedWritingSpaces(moved.nestedWritingSpaces, owner,
                                            originalSigner, newSigner, tid, v, c))
                                    .thenCompose(v -> CryptreeNode.createAndCommitLink(parent, newCap, props, linkCap,
                                            linkParentKey, mirrorBatId(), crypto, network, v, c))
                                    .thenCompose(v -> parent.getPointer().fileAccess.updateChildLink(v, c, parentCap,
                                            parentSigner, originalChildLink,
                                            new NamedAbsoluteCapability(file.getName(), linkCap,
                                                    Optional.of(props.isDirectory),
                                                    Optional.of(props.mimeType),
                                                    Optional.of(props.created)),
                                            network, crypto.random, crypto.hasher))
                                    .thenCompose(v -> network.deleteAllChunksIfPresent(v, c, owner, originalSigner,
                                            moved.moved, moved.movedValues, tid)), network.dhtClient);
                });
    }

    /** A writing space nested inside the moved subtree keeps all its blocks and its signing key.
     *  Only its link to its parent, and which key owns it, change.
     */
    public CompletableFuture<Snapshot> reparentNestedWritingSpaces(List<AbsoluteCapability> nested,
                                                                    PublicKeyHash owner,
                                                                    SigningPrivateKeyAndPublicHash oldParent,
                                                                    SigningPrivateKeyAndPublicHash newParent,
                                                                    TransactionId tid,
                                                                    Snapshot initial,
                                                                    Committer c) {
        return Futures.reduceAll(nested, initial,
                (v, cap) -> v.withWriter(owner, cap.writer, network)
                        .thenCompose(withChild -> network.getMetadata(withChild.get(cap.writer), cap)
                                .thenCompose(mOpt -> {
                                    if (mOpt.isEmpty())
                                        return Futures.of(withChild);
                                    CryptreeNode child = mOpt.get();
                                    SigningPrivateKeyAndPublicHash childSigner = child.getSigner(cap.rBaseKey,
                                            cap.wBaseKey.get(), Optional.of(oldParent));
                                    RelativeCapability toParent = child.getParentCapability(cap.rBaseKey)
                                            .orElseThrow(() -> new IllegalStateException("Nested writing space with no parent link!"))
                                            .withWritingKey(Optional.of(newParent.publicKeyHash));
                                    CryptreeNode updated = child.withParentLink(child.getParentKey(cap.rBaseKey), toParent);
                                    return network.uploadChunk(withChild, c, updated, owner, cap.getMapKey(), childSigner, tid)
                                            .thenCompose(v2 -> ownsKey(owner, v2.get(newParent).props.get(), childSigner.publicKeyHash)
                                                    // an interrupted earlier attempt at the same move may have added it
                                                    .thenCompose(alreadyOwned -> alreadyOwned ? Futures.of(v2) :
                                                            OwnerProof.build(childSigner, newParent.publicKeyHash)
                                                                    .thenCompose(proof -> v2.get(newParent).props.get()
                                                                            .addOwnedKeyAndCommit(owner, newParent, proof,
                                                                                    v2.get(newParent).hash, v2.get(newParent).sequence,
                                                                                    network, c, tid)
                                                                            .thenApply(v2::mergeAndOverwriteWith))))
                                            .thenCompose(v3 -> CryptreeNode.deAuthoriseSigner(owner, oldParent,
                                                    childSigner.publicKeyHash, network, v3, c));
                                })),
                (a, b) -> b);
    }

    private CompletableFuture<Boolean> ownsKey(PublicKeyHash owner, WriterData wd, PublicKeyHash key) {
        if (wd.ownedKeys.isEmpty())
            return Futures.of(false);
        return wd.getOwnedKeyChamp(owner, network.dhtClient, network.hasher)
                .thenCompose(champ -> champ.contains(key));
    }

    public CompletableFuture<Snapshot> sendWriteCapToAll(Path toFile, Set<String> writersToAdd, Snapshot s, Committer c) {
        if (writersToAdd.isEmpty())
            return Futures.of(s);

        return getByPath(toFile.getParent().toString(), s)
                .thenCompose(parent -> getByPath(toFile.toString(), s)
                        .thenCompose(fileOpt -> fileOpt.map(file -> sendWriteCapToAll(file, parent.get(), toFile, writersToAdd, s, c))
                                .orElseGet(() -> Futures.errored(
                                        new IllegalStateException("Couldn't retrieve file at " + toFile)))));
    }

    public CompletableFuture<Snapshot> sendWriteCapToAll(FileWrapper file,
                                                         FileWrapper parent,
                                                         Path pathToFile,
                                                         Set<String> writersToAdd,
                                                         Snapshot in,
                                                         Committer c) {
        if (parent.writer().equals(file.writer()))
            return Futures.errored(
                    new IllegalStateException("A file must have different writer than its parent to grant write access!"));
        BiFunction<FileWrapper, FileWrapper, CompletableFuture<Snapshot>> sharingFunction =
                (sharedDir, fileToShare) -> CapabilityStore.addEditSharingLinkTo(sharedDir,
                        file.writableFilePointer(), c, network, crypto);
        return Futures.reduceAll(writersToAdd,
                in,
                (s, username) -> shareAccessWith(file, username, sharingFunction, s),
                (a, b) -> a.mergeAndOverwriteWith(b))
                .thenCompose(result -> updatedSharedWithCache(file, pathToFile, writersToAdd, SharedWithCache.Access.WRITE, result, c));
    }

    private CompletableFuture<Snapshot> updatedSharedWithCache(FileWrapper file,
                                                               Path pathToFile,
                                                               Set<String> usersToAdd,
                                                               SharedWithCache.Access access,
                                                               Snapshot s,
                                                               Committer c) {
        return sharedWithCache.addSharedWith(access, pathToFile, usersToAdd, s, c, network);
    }

    public CompletableFuture<Snapshot> shareAccessWith(FileWrapper file,
                                                       String usernameToGrantAccess,
                                                       BiFunction<FileWrapper, FileWrapper, CompletableFuture<Snapshot>> sharingFunction,
                                                       Snapshot s) {
        return getByPath("/" + username + "/shared/" + usernameToGrantAccess, s)
                .thenCompose(shared -> {
                    if (!shared.isPresent())
                        return Futures.errored(new IllegalStateException("Unknown recipient for sharing: " + usernameToGrantAccess));
                    FileWrapper sharedDir = shared.get();
                    return sharingFunction.apply(sharedDir, file);
                });
    }

    private static CompletableFuture<Snapshot> addRootEntryPointAndCommit(Snapshot version,
                                                                          EntryPoint entry,
                                                                          UserStaticData current,
                                                                          PublicSigningKey loginPublic,
                                                                          SigningPrivateKeyAndPublicHash owner,
                                                                          SymmetricKey rootKey,
                                                                          Committer c,
                                                                          NetworkAccess network,
                                                                          TransactionId tid) {
        CommittedWriterData cwd = version.get(owner.publicKeyHash);
        WriterData wd = cwd.props.get();
        if (wd.staticData.isEmpty()) {
            UserStaticData updated = new UserStaticData(current.getData(rootKey).addEntryPoint(entry), rootKey);
            return network.account.setLoginData(new LoginData(entry.ownerName, updated, loginPublic, Optional.empty()), owner, false)
                    .thenApply(b -> {
                        if (! b)
                            throw new IllegalStateException("Couldn't store new entry point for " + entry.ownerName);
                        return version;
                    });
        } else {
            // legacy account
            Optional<UserStaticData> updated = wd.staticData.map(sd -> new UserStaticData(sd.getData(rootKey).addEntryPoint(entry), rootKey));
            return c.commit(owner.publicKeyHash, owner, wd.withStaticData(updated), cwd, tid);
        }
    }

    private static final String LOGIN_DATA_CHANGED = "Our login data changed since we read it";

    private static CompletableFuture<Snapshot> updateBoxerAndCommit(Snapshot version,
                                                                    String username,
                                                                    BoxingKeyPair newBoxer,
                                                                    UserStaticData current,
                                                                    PublicSigningKey loginPublic,
                                                                    SigningPrivateKeyAndPublicHash owner,
                                                                    SymmetricKey rootKey,
                                                                    Committer c,
                                                                    Crypto crypto,
                                                                    NetworkAccess network,
                                                                    TransactionId tid) {
        CommittedWriterData cwd = version.get(owner.publicKeyHash);
        WriterData wd = cwd.props.get();
        if (wd.staticData.isEmpty()) {
            UserStaticData updated = new UserStaticData(current.getData(rootKey).withBoxer(newBoxer), rootKey);
            // only over the entry points we read, which another device may have changed since, e.g. to store the
            // identity it is replacing ours with
            return network.account.setLoginData(new LoginData(username, updated, loginPublic, Optional.empty(), Optional.of(current)), owner, false)
                    .thenCompose(x -> {
                        if (! x)
                            throw new IllegalStateException(LOGIN_DATA_CHANGED);
                        return crypto.hasher.sha256(newBoxer.publicBoxingKey.serialize())
                            .thenCompose(boxerHash -> owner.secret.signMessage(boxerHash, SigningDomain.BOXING_KEY)
                                    .thenCompose(signedBoxerHash -> network.dhtClient.putBoxingKey(owner.publicKeyHash, signedBoxerHash, newBoxer.publicBoxingKey, tid)
                                            .thenCompose(kh -> c.commit(owner.publicKeyHash, owner, wd.withBoxer(Optional.of(kh)), cwd, tid))));
                    })
                    .thenApply(b -> version);
        } else {
            // legacy account
            Optional<UserStaticData> updated = wd.staticData.map(sd -> new UserStaticData(sd.getData(rootKey).withBoxer(newBoxer), rootKey));
            return crypto.hasher.sha256(newBoxer.publicBoxingKey.serialize())
                    .thenCompose(boxerHash -> owner.secret.signMessage(boxerHash, SigningDomain.BOXING_KEY)
                            .thenCompose(signedBoxerHash -> network.dhtClient.putBoxingKey(owner.publicKeyHash, signedBoxerHash, newBoxer.publicBoxingKey, tid)
                                    .thenCompose(kh -> c.commit(owner.publicKeyHash, owner,
                                            wd.withStaticData(updated).withBoxer(Optional.of(kh)), cwd, tid))));
        }
    }

    private synchronized CompletableFuture<FileWrapper> addExternalEntryPoint(EntryPoint entry) {
        boolean isOurs = username.equals(entry.ownerName);
        if (isOurs)
            throw new IllegalStateException("Cannot add an entry point to your own filesystem!");
        String filename = ENTRY_POINTS_FROM_FRIENDS_FILENAME;
        // verify owner before adding
        return entry.isValid("/" + entry.ownerName, network)
                .thenCompose(valid -> valid ?
                        getByPath(PathUtil.get(username, filename)) :
                        Futures.errored(new IllegalStateException("Incorrect claimed owner for entry point")))
                .thenCompose(existing -> {
                    long offset = existing.map(f -> f.getSize()).orElse(0L);
                    byte[] data = entry.serialize();
                    AsyncReader reader = AsyncReader.build(data);
                    Optional<SymmetricKey> base = existing.map(f -> f.getPointer().capability.rBaseKey);
                    return getUserRoot().thenCompose(home ->
                            home.uploadFileSection(filename, reader, true, offset,
                                    offset + data.length, base, true, network, crypto, () -> false, x -> {},
                                    crypto.random.randomBytes(32), Optional.empty(), Optional.of(Bat.random(crypto.random)), mirrorBatId()));
                });
    }

    public CompletableFuture<List<BlindFollowRequest>> getFollowRequests() {
        return authoriser.withSignedTime(SocialNetwork.FOLLOW_REQUESTS_PATH,
                auth -> network.social.getFollowRequests(signer.publicKeyHash, auth)).thenApply(reqs -> {
                    CborObject cbor = CborObject.fromByteArray(reqs);
                    if (!(cbor instanceof CborObject.CborList))
                        throw new IllegalStateException("Invalid cbor for list of follow requests: " + cbor);
                    return ((CborObject.CborList) cbor).value.stream()
                            .map(c -> BlindFollowRequest.parse(c.serialize()))
                            .filter(Optional::isPresent)
                            .map(Optional::get)
                            .collect(Collectors.toList());
                });
    }

    /**
     * Process any responses to our follow requests.
     *
     * @return initial follow requests
     */
    /** Anyone can send us a follow request, so only accept one whose sender and capability are present. */
    private boolean isWellFormed(FollowRequest req) {
        if (req.entry.isEmpty())
            return false;
        EntryPoint entry = req.entry.get();
        return entry.pointer != null && entry.ownerName != null && ! entry.ownerName.equals(username);
    }

    public CompletableFuture<List<FollowRequestWithCipherText>> processFollowRequests() {
        return getFollowRequests().thenCompose(this::processFollowRequests);
    }

    // Split into short methods, as the GWT compiler's time and memory multiply with each level of lambda nesting
    private CompletableFuture<List<FollowRequestWithCipherText>> processFollowRequests(List<BlindFollowRequest> all) {
        return getSharingFolder()
                .thenCompose(sharing -> getFollowerRoots(false))
                .thenCompose(followerRoots -> getPendingOutgoingFollowRequests()
                        .thenCompose(pendingOut -> getBlocked()
                                .thenCompose(blocked -> processFollowRequests(all, followerRoots, pendingOut.pendingOutgoingFollowRequests, blocked))));
    }

    private CompletableFuture<List<FollowRequestWithCipherText>> processFollowRequests(List<BlindFollowRequest> all,
                                                                                       Map<String, FileWrapper> followerRoots,
                                                                                       Set<String> pendingOut,
                                                                                       Set<String> blocked) {
        return getFriendLinkStore()
                .thenCompose(links -> openFollowRequests(all, links)
                        .thenCompose(opened -> countLinkUses(opened, links))
                        .thenCompose(opened -> takeBackChannels(opened, links, followerRoots.keySet(), pendingOut)))
                .thenCompose(withDecrypted -> followingIfNeeded(withDecrypted, pendingOut)
                        .thenCompose(following -> handleFollowRequests(withDecrypted, followerRoots, pendingOut, blocked, following)));
    }

    private CompletableFuture<List<FollowRequestWithCipherText>> openFollowRequests(List<BlindFollowRequest> all, FriendLinkStore links) {
        return Futures.combineAllInOrder(all.stream()
                        .map(b -> openFollowRequest(b, links))
                        .collect(Collectors.toList()))
                .thenApply(opts -> opts.stream().flatMap(Optional::stream).collect(Collectors.toList()));
    }

    /** Those we follow, with those whose entry point no longer resolves, as after all their keys rotated */
    private CompletableFuture<Set<String>> getFollowingOrHeld() {
        return getFollowing().thenCompose(following -> getUserRoot()
                .thenCompose(this::getFriendsEntryPoints)
                .thenApply(held -> Stream.concat(following.stream(), held.stream().map(e -> e.ownerName))
                        .collect(Collectors.toSet())));
    }

    // only needed for requests which aren't replies
    private CompletableFuture<Set<String>> followingIfNeeded(List<FollowRequestWithCipherText> requests, Set<String> pendingOut) {
        if (requests.stream().allMatch(p -> pendingOut.contains(p.req.entry.get().ownerName)))
            return Futures.of(Collections.emptySet());
        return getFollowingOrHeld();
    }

    private CompletableFuture<List<FollowRequestWithCipherText>> handleFollowRequests(List<FollowRequestWithCipherText> withDecrypted,
                                                                                      Map<String, FileWrapper> followerRoots,
                                                                                      Set<String> pendingOut,
                                                                                      Set<String> blocked,
                                                                                      Set<String> following) {
        // Classify by message content where possible rather than by our local state alone, because a
        // failure part way through sending or replying leaves that state half updated.
        Map<String, FollowRequestWithCipherText> latestReplies = new LinkedHashMap<>();
        Map<String, FollowRequestWithCipherText> initial = new LinkedHashMap<>();
        List<FollowRequestWithCipherText> toDiscard = new ArrayList<>();
        List<FollowRequestWithCipherText> toReaffirm = new ArrayList<>();
        List<FollowRequestWithCipherText> toAdopt = new ArrayList<>();
        List<FollowRequestWithCipherText> toReject = new ArrayList<>();
        for (FollowRequestWithCipherText p : withDecrypted) {
            String from = p.req.entry.get().ownerName;
            if (blocked.contains(from)) {
                // Deny a request, like any other, so they aren't left waiting. A reply to an
                // earlier request of ours has nothing to answer.
                boolean isRequest = p.req.key.isPresent() && ! p.req.entry.get().pointer.isNull();
                (isRequest ? toReject : toDiscard).add(p);
                continue;
            }
            if (pendingOut.contains(from)) {
                // they may have replied more than once, e.g. rejecting after an accept failed part way
                FollowRequestWithCipherText earlier = latestReplies.put(from, p);
                if (earlier != null)
                    toDiscard.add(earlier);
                continue;
            }
            // an initial request always has a key and an entry point, so this is an unauthenticated
            // reply to a request we are no longer waiting on
            boolean replyShaped = p.req.key.isEmpty() || p.req.entry.get().pointer.isNull();
            // or the new sharing directory of someone we follow, whose keys all rotated after a recovery
            if (replyShaped && ! p.req.entry.get().pointer.isNull() && following.contains(from) && p.req.linked.isPresent()) {
                toAdopt.add(p);
                continue;
            }
            if (replyShaped) {
                toDiscard.add(p);
                continue;
            }
            // They are waiting on a reply, e.g. after unfollowing and asking again. Accepting grants
            // nothing they don't already have.
            if (followerRoots.containsKey(from) && following.contains(from)) {
                toReaffirm.add(p);
                continue;
            }
            // A request from someone we already have a sharing dir for is still surfaced, so that a reply
            // which failed part way can be completed. Only the latest from each sender is kept.
            FollowRequestWithCipherText previous = initial.put(from, p);
            if (previous != null)
                toDiscard.add(previous);
        }

        BiFunction<TrieNode, FollowRequestWithCipherText, CompletableFuture<TrieNode>> addToStatic = (root, p) -> {
            FollowRequest freq = p.req;
            if (! Arrays.equals(freq.entry.get().pointer.rBaseKey.serialize(), SymmetricKey.createNull().serialize())) {
                CompletableFuture<TrieNode> updatedRoot = freq.entry.get().ownerName.equals(username) ?
                        CompletableFuture.completedFuture(root) : // ignore responses claiming to be owned by us
                        addExternalEntryPoint(freq.entry.get())
                                .thenCompose(x -> removeFromPendingOutgoing(freq.entry.get().ownerName))
                                // their dir may already be gone, e.g. if they removed us again
                                .thenCompose(x -> retrieveAndAddEntryPointToTrie(root, freq.entry.get())
                                        .exceptionally(t -> root));
                return updatedRoot.thenCompose(newRoot -> {
                    entrie = newRoot;
                    // clear their response follow req too
                    return signer.secret.signMessage(p.cipher.serialize(), SigningDomain.FOLLOW_REQUEST_REMOVAL)
                            .thenCompose(signed -> network.social.removeFollowRequest(signer.publicKeyHash, signed))
                            .thenApply(b -> newRoot);
                });
            }
            return signer.secret.signMessage(p.cipher.serialize(), SigningDomain.FOLLOW_REQUEST_REMOVAL)
                    .thenCompose(signed -> network.social.removeFollowRequest(signer.publicKeyHash, signed))
                    .thenApply(b -> root);
        };

        BiFunction<TrieNode, FollowRequestWithCipherText, CompletableFuture<TrieNode>> mozart = (trie, p) -> {
            FollowRequest freq = p.req;
            // delete our folder if they didn't reciprocate
            String theirName = freq.entry.get().ownerName;
            Optional<byte[]> keyFromResponse = freq.key.map(Cborable::serialize);
            if (keyFromResponse.isEmpty()) {
                // They didn't reciprocate (follow us). They may already have been a follower, using
                // the same dir, so revoke them fully rather than only removing the dir.
                return revokeFollower(theirName).thenCompose(x -> removeFromPendingOutgoing(freq.entry.get().ownerName))
                        .thenCompose(b -> addToStatic.apply(trie, p));
            } else if (freq.entry.get().pointer.isNull()) {
                // They reciprocated, but didn't accept (they follow us, but we can't follow them)
                // and finally remove the follow request
                // add them to followers group
                return getGroupUid(SocialState.FOLLOWERS_GROUP_NAME)
                        .thenCompose(followersUidOpt -> shareReadAccessWith(PathUtil.get(username,
                                SHARED_DIR_NAME, followersUidOpt.get()), Collections.singleton(theirName)))
                        .thenCompose(x -> signer.secret.signMessage(p.cipher.serialize(), SigningDomain.FOLLOW_REQUEST_REMOVAL)
                                .thenCompose(signed -> network.social.removeFollowRequest(signer.publicKeyHash, signed)))
                        .thenApply(x -> trie);
            } else {
                // they accepted and reciprocated
                // add new entry point to tree root
                EntryPoint entry = freq.entry.get();
                if (entry.ownerName.equals(username))
                    throw new IllegalStateException("Received a follow request claiming to be owned by us!");
                // add them to followers and friends group
                return getGroupUid(SocialState.FOLLOWERS_GROUP_NAME)
                        .thenCompose(followersUidOpt -> shareReadAccessWith(PathUtil.get(username,
                                SHARED_DIR_NAME, followersUidOpt.get()), Collections.singleton(theirName)))
                        .thenCompose(x -> getGroupUid(SocialState.FRIENDS_GROUP_NAME)
                                .thenCompose(friendsUidOpt -> shareReadAccessWith(PathUtil.get(username,
                                        SHARED_DIR_NAME, friendsUidOpt.get()), Collections.singleton(theirName))))
                        .thenCompose(x -> addToStatic.apply(trie, p.withEntryPoint(entry)))
                        .exceptionally(t -> trie);
            }
        };
        return Futures.reduceAll(toDiscard, true,
                        (b, p) -> signer.secret.signMessage(p.cipher.serialize(), SigningDomain.FOLLOW_REQUEST_REMOVAL)
                                .thenCompose(signed -> network.social.removeFollowRequest(signer.publicKeyHash, signed))
                                .exceptionally(t -> false),
                        (a, b) -> a)
                .thenCompose(x -> Futures.reduceAll(toReject, true,
                        (b, p) -> replyToFollowRequest(p, false, false).exceptionally(t -> false),
                        (a, b) -> a))
                .thenCompose(x -> Futures.reduceAll(toAdopt, true,
                        (b, p) -> adoptSharingDir(p.req, false)
                                .exceptionally(t -> {
                                    LOG.log(Level.WARNING, "Couldn't take the sharing directory " + p.req.entry.get().ownerName + " sent", t);
                                    return false;
                                })
                                .thenCompose(y -> discardFollowRequest(p.cipher))
                                .exceptionally(t -> false),
                        (a, b) -> a))
                .thenCompose(x -> Futures.reduceAll(toReaffirm, true,
                        (b, p) -> adoptSharingDir(p.req, true)
                                .exceptionally(t -> {
                                    LOG.log(Level.WARNING, "Couldn't take the sharing directory " + p.req.entry.get().ownerName + " sent", t);
                                    return false;
                                })
                                .thenCompose(y -> reaffirmFollowRequest(p, followerRoots.get(p.req.entry.get().ownerName)))
                                .exceptionally(t -> {
                                    LOG.log(Level.WARNING, "Couldn't reaffirm the request from " + p.req.entry.get().ownerName, t);
                                    return false;
                                }),
                        (a, b) -> a))
                .thenCompose(x -> Futures.reduceAll(latestReplies.values(), true,
                        (b, p) -> rememberBackChannel(p.req).exceptionally(t -> false),
                        (a, b) -> a))
                .thenCompose(x -> Futures.reduceAll(latestReplies.values(), entrie,
                        (trie, p) -> Futures.asyncExceptionally(() -> mozart.apply(trie, p), t -> {
                            LOG.log(Level.WARNING, "Couldn't process follow reply from " + p.req.entry.get().ownerName, t);
                            return Futures.of(trie);
                        }),
                        (a, b) -> a))
                .thenApply(newRoot -> {
                    entrie = newRoot;
                    return new ArrayList<>(initial.values());
                });
    }

    /** Decrypts a request with the keypair of the link it was sent to, or the legacy receiver's if it names none. One
     *  sent to a link must be signed by its sender, for us and that link, and from the identity owning what it shares,
     *  or it is dropped (remove-pki §8). */
    private CompletableFuture<Optional<FollowRequestWithCipherText>> openFollowRequest(BlindFollowRequest b, FriendLinkStore links) {
        if (b.linkId.isEmpty())
            return openFollowRequest(b, boxer.secretBoxingKey, Optional.empty(),
                    decrypted -> decrypted.linked.isEmpty() ?
                            Futures.of(isWellFormed(decrypted)) :
                            isValidLinked(decrypted, Optional.empty(), Optional.empty()));
        Optional<FriendLinkStore.Entry> link = links.get(b.linkId.get());
        if (link.isEmpty())
            return discardFollowRequest(b).thenApply(x -> Optional.empty());
        Optional<String> introducedBy = link.get().kind == FriendLinkStore.Kind.INTRODUCTION ?
                Optional.of(link.get().label) :
                Optional.empty();
        return openFollowRequest(b, link.get().boxer.secretBoxingKey, introducedBy, decrypted -> isValidLinked(decrypted, b.linkId, link));
    }

    /** A request that can't be decrypted, or isn't valid, is removed from the server. One whose checks couldn't be
     *  made, as when a lookup fails, is left there for the next time: it may be a friend's.
     */
    private CompletableFuture<Optional<FollowRequestWithCipherText>> openFollowRequest(BlindFollowRequest b,
                                                                                       SecretBoxingKey key,
                                                                                       Optional<String> introducedBy,
                                                                                       Function<FollowRequest, CompletableFuture<Boolean>> isValid) {
        return Futures.of(b.followRequest) // a malformed one may throw before there is a future
                .thenCompose(r -> r.decrypt(key, b.dummySource, FollowRequest::fromCbor))
                .thenApply(Optional::of)
                .exceptionally(t -> Optional.empty())
                .thenCompose(decrypted -> decrypted.isEmpty() ?
                        discardFollowRequest(b).thenApply(x -> Optional.<FollowRequestWithCipherText>empty()) :
                        Futures.asyncExceptionally(
                                () -> isValid.apply(decrypted.get()).thenCompose(valid -> valid ?
                                        Futures.of(Optional.of(new FollowRequestWithCipherText(decrypted.get(), b, introducedBy))) :
                                        discardFollowRequest(b).thenApply(x -> Optional.<FollowRequestWithCipherText>empty())),
                                t -> {
                                    LOG.log(Level.WARNING, "Couldn't check a follow request, leaving it for later: " + t.getMessage(), t);
                                    return Futures.of(Optional.<FollowRequestWithCipherText>empty());
                                }));
    }

    private CompletableFuture<Boolean> isValidLinked(FollowRequest req, Optional<byte[]> linkId, Optional<FriendLinkStore.Entry> link) {
        if (req.linked.isEmpty() || ! isWellFormed(req))
            return Futures.of(false);
        FollowRequest.Linked h = req.linked.get();
        if (! h.target.equals(signer.publicKeyHash) || h.targetLink.isPresent() != linkId.isPresent())
            return Futures.of(false);
        if (linkId.isPresent() && ! Arrays.equals(h.targetLink.get(), linkId.get()))
            return Futures.of(false);
        // over the legacy receiver only an offer, or a contact's new sharing dir, comes signed
        boolean newSharingDir = req.key.isEmpty() && ! req.entry.get().pointer.isNull();
        if (linkId.isEmpty() && ! req.backChannelOnly && ! newSharingDir)
            return Futures.of(false);
        if (link.map(e -> e.kind == FriendLinkStore.Kind.REPLY && ! e.peer.equals(Optional.of(h.from))).orElse(false))
            return Futures.of(false);
        EntryPoint entry = req.entry.get();
        if (! entry.pointer.isNull() && ! entry.pointer.owner.equals(h.from))
            return Futures.of(false);
        return network.dhtClient.getSigningKey(h.from, h.from)
                .thenCompose(key -> key.isEmpty() ? Futures.of(false) : req.isSignedBy(key.get()))
                .thenCompose(signed -> ! signed ?
                        Futures.of(false) :
                        network.coreNode.getPublicKeyHash(entry.ownerName).thenCompose(id -> id.equals(Optional.of(h.from)) ?
                                Futures.of(true) :
                                // they may have moved to a new identity since we first saw them
                                network.coreNode.updateUser(entry.ownerName)
                                        .thenCompose(x -> network.coreNode.getPublicKeyHash(entry.ownerName))
                                        .thenApply(now -> now.equals(Optional.of(h.from)))));
    }

    /** Keeps the back-channel from anything signed by a contact, or sent on the reply link we made for its sender, and
     *  takes offers out, since they ask for nothing. A stranger's request is only remembered once it is answered. */
    private CompletableFuture<List<FollowRequestWithCipherText>> takeBackChannels(List<FollowRequestWithCipherText> opened,
                                                                                  FriendLinkStore links,
                                                                                  Set<String> followers,
                                                                                  Set<String> pendingOut) {
        if (opened.stream().noneMatch(p -> p.req.linked.isPresent()))
            return Futures.of(opened);
        return getFollowingOrHeld().thenCompose(following -> {
            List<FollowRequestWithCipherText> keep = new ArrayList<>();
            List<FollowRequestWithCipherText> offers = new ArrayList<>();
            List<FollowRequest> toRemember = new ArrayList<>();
            for (FollowRequestWithCipherText p : opened) {
                if (p.req.linked.isEmpty()) {
                    keep.add(p);
                    continue;
                }
                String from = p.req.entry.get().ownerName;
                boolean onReplyLink = p.cipher.linkId.flatMap(links::get)
                        .map(e -> e.kind == FriendLinkStore.Kind.REPLY)
                        .orElse(false);
                if (onReplyLink || followers.contains(from) || following.contains(from) || pendingOut.contains(from))
                    toRemember.add(p.req);
                (p.req.backChannelOnly ? offers : keep).add(p);
            }
            return Futures.reduceAll(toRemember, true, (b, r) -> rememberBackChannel(r).exceptionally(t -> false), (a, b) -> a)
                    .thenCompose(x -> Futures.reduceAll(offers, true, (b, p) -> discardFollowRequest(p.cipher), (a, b) -> a))
                    .thenApply(x -> keep);
        });
    }

    private CompletableFuture<Boolean> discardFollowRequest(BlindFollowRequest b) {
        return signer.secret.signMessage(b.serialize(), SigningDomain.FOLLOW_REQUEST_REMOVAL)
                .thenCompose(signed -> network.social.removeFollowRequest(signer.publicKeyHash, signed))
                .exceptionally(t -> false);
    }

    /** Each new request to a link the user made counts as a use. Uses are counted here, since the server can't tell
     *  who sent a blind request. A request beyond a link's uses is dropped, and a used up link is taken off the server,
     *  keeping its keypair for the requests still waiting. */
    private CompletableFuture<List<FollowRequestWithCipherText>> countLinkUses(List<FollowRequestWithCipherText> opened, FriendLinkStore links) {
        List<FollowRequestWithCipherText> toLinks = opened.stream()
                .filter(p -> p.cipher.linkId.isPresent())
                .filter(p -> links.get(p.cipher.linkId.get()).map(e -> e.kind != FriendLinkStore.Kind.REPLY).orElse(false))
                .collect(Collectors.toList());
        if (toLinks.isEmpty())
            return Futures.of(opened);
        return Futures.combineAllInOrder(toLinks.stream()
                        .map(p -> crypto.hasher.sha256(p.cipher.serialize()).thenApply(h -> new Pair<>(p, h)))
                        .collect(Collectors.toList()))
                .thenCompose(hashed -> {
                    Map<ByteArrayWrapper, FriendLinkStore.Entry> current = new HashMap<>(links.links);
                    List<Pair<byte[], byte[]>> newUses = new ArrayList<>();
                    Set<FollowRequestWithCipherText> dropped = new HashSet<>();
                    for (Pair<FollowRequestWithCipherText, byte[]> p : hashed) {
                        ByteArrayWrapper id = new ByteArrayWrapper(p.left.cipher.linkId.get());
                        FriendLinkStore.Entry link = current.get(id);
                        if (link.hasSeen(p.right))
                            continue;
                        if (link.isUsedUp()) {
                            dropped.add(p.left);
                            continue;
                        }
                        current.put(id, link.use(p.right));
                        newUses.add(new Pair<>(id.data, p.right));
                    }
                    // wrapped to compare, since a byte array can't be hashed in the browser
                    List<byte[]> nowUsedUp = newUses.stream()
                            .map(u -> new ByteArrayWrapper(u.left))
                            .distinct()
                            .filter(id -> current.get(id).isUsedUp())
                            .map(id -> id.data)
                            .collect(Collectors.toList());
                    return (newUses.isEmpty() ?
                            Futures.of(links) :
                            changeFriendLinkStore(store -> {
                                FriendLinkStore updated = store;
                                for (Pair<byte[], byte[]> use : newUses) {
                                    Optional<FriendLinkStore.Entry> e = updated.get(use.left);
                                    if (e.isPresent() && ! e.get().hasSeen(use.right))
                                        updated = updated.with(e.get().use(use.right));
                                }
                                return updated;
                            }))
                            .thenCompose(x -> Futures.reduceAll(nowUsedUp, true,
                                    (b, id) -> changeWriterData((wd, tid) -> wd.removeFriendLink(signer, id, mirrorBat, tid, network.dhtClient, network.hasher))
                                            .thenApply(y -> true),
                                    (a, b) -> a))
                            .thenCompose(x -> Futures.reduceAll(dropped, true, (b, p) -> discardFollowRequest(p.cipher), (a, b) -> a))
                            .thenApply(x -> opened.stream()
                                    .filter(p -> ! dropped.contains(p))
                                    .collect(Collectors.toList()));
                });
    }

    /** Anything owned or shared by someone we have blocked is hidden. */
    private CompletableFuture<List<SharedItem>> withoutBlocked(List<SharedItem> items) {
        // e.g. our own new post, which shouldn't cost a lookup
        if (items.stream().allMatch(s -> s.owner.equals(username) && s.sharer.equals(username)))
            return Futures.of(items);
        return getBlocked().thenApply(blocked -> items.stream()
                .filter(s -> ! blocked.contains(s.owner) && ! blocked.contains(s.sharer))
                .collect(Collectors.toList()));
    }

    @JsMethod
    public CompletableFuture<List<Pair<SharedItem, FileWrapper>>> getFiles(List<SharedItem> allPointers) {
        return withoutBlocked(allPointers).thenCompose(pointers -> Futures.combineAllInOrder(pointers.stream()
                .map(s -> Futures.asyncExceptionally(() -> network.getFile(s.cap, s.owner)
                                .thenCompose(fopt -> fopt.map(f -> Futures.of(Optional.of(f)))
                                        .orElseGet(() -> getByPath(s.path))),
                        t -> getByPath(s.path))
                        .thenApply(opt -> opt.map(f -> new Pair<>(s, f))))
                .collect(Collectors.toList()))
                .thenApply(res -> res.stream()
                        .flatMap(Optional::stream)
                        .collect(Collectors.toList())));
    }

    public CompletableFuture<List<Pair<SharedItem, FileWrapper>>> getFiles(List<SharedItem> allPointers, Snapshot v) {
        return withoutBlocked(allPointers).thenCompose(pointers -> Futures.combineAllInOrder(pointers.stream()
                .map(s -> Futures.asyncExceptionally(() -> network.getFile(v, s.cap, Optional.empty(), s.owner)
                                .thenCompose(fopt -> fopt.map(f -> Futures.of(Optional.of(f)))
                                        .orElseGet(() -> getByPath(s.path))),
                        t -> getByPath(s.path))
                        .thenApply(opt -> opt.map(f -> new Pair<>(s, f))))
                .collect(Collectors.toList()))
                .thenApply(res -> res.stream()
                        .flatMap(Optional::stream)
                        .collect(Collectors.toList())));
    }

    public CompletableFuture<Set<FileWrapper>> getChildren(String path) {
        FileProperties.ensureValidPath(path);
        return entrie.getChildren(path, crypto.hasher, network);
    }

    public CompletableFuture<Optional<FileWrapper>> getByPath(Path path) {
        String pathString = IntStream.range(0, path.getNameCount())
                .mapToObj(path::getName)
                .map(Path::toString)
                .collect(Collectors.joining("/"));
        return getByPath(pathString);
    }

    @JsMethod
    public CompletableFuture<Optional<FileWrapper>> getByPath(String path) {
        if (path.equals("/"))
            return CompletableFuture.completedFuture(Optional.of(FileWrapper.createRoot(entrie)));
        FileProperties.ensureValidPath(path);
        String absolutePath = path.startsWith("/") ? path : "/" + path;
        return entrie.getByPath(absolutePath, crypto.hasher, network)
                .thenCompose(res -> {
                    if (res.isPresent())
                        return Futures.of(res);
                    return getPublicFile(PathUtil.get(path));
                });
    }

    public CompletableFuture<Optional<FileWrapper>> getByPath(String path, Snapshot version) {
        if (path.equals("/"))
            return CompletableFuture.completedFuture(Optional.of(FileWrapper.createRoot(entrie)));
        FileProperties.ensureValidPath(path);
        String absolutePath = path.startsWith("/") ? path : "/" + path;
        return entrie.getByPath(absolutePath, version, crypto.hasher, network);
    }

    public CompletableFuture<FileWrapper> getUserRoot() {
        return getByPath("/" + username).thenApply(opt -> opt.get());
    }

    /**
     * @return TrieNode for root of filesystem containing only our files
     */
    private static CompletableFuture<TrieNode> createOurFileTreeOnly(String ourName,
                                                                     UserStaticData.EntryPoints entry,
                                                                     WriterData userData,
                                                                     NetworkAccess network) {
        TrieNode root = TrieNodeImpl.empty();
        List<EntryPoint> ourFileSystemEntries = entry.entries
                .stream()
                .filter(e -> e.ownerName.equals(ourName))
                .map(e -> e.withOwner(userData.controller))
                .collect(Collectors.toList());
        return Futures.reduceAll(ourFileSystemEntries, root,
                (t, e) -> NetworkAccess.getLatestEntryPoint(e, network)
                        .thenApply(r -> t.put(r.getPath(), r.entry)),
                (a, b) -> a)
                .exceptionally(Futures::logAndThrow);
    }

    private CompletableFuture<TrieNode> buildFileTree(TrieNode ourRoot,
                                                      FileWrapper homeDir,
                                                      Predicate<String> includeUser,
                                                      NetworkAccess network,
                                                      Crypto crypto) {
        return time(() -> getFriendsEntryPoints(homeDir), "Get friend's entry points")
                .thenCompose(friendEntries -> {
                            List<EntryPoint> friendsOnly = friendEntries.stream()
                                    .filter(e -> includeUser.test(e.ownerName))
                                    .collect(Collectors.toList());

                            List<CompletableFuture<Optional<FriendSourcedTrieNode>>> friendNodes = friendsOnly.stream()
                                    .parallel()
                                    .map(e -> FriendSourcedTrieNode.build(capCache, e,
                                            (cap, o, n, s, c) -> addFriendGroupCap(cap, o, n, s, c), network, crypto))
                                    .collect(Collectors.toList());
                            return Futures.reduceAll(friendNodes, ourRoot,
                                    (t, e) -> e.thenApply(fromUser -> fromUser.map(userEntrie -> t.putNode(userEntrie.ownerName, userEntrie))
                                            .orElse(t)).exceptionally(ex -> t),
                                    (a, b) -> a);
                        }).thenCompose(root -> getFriendsGroupCaps(homeDir, homeDir.version, network)
                        .thenApply(groups -> { // now add the groups from each friend
                            Set<String> friendNames = root.getChildNames()
                                    .stream()
                                    .filter(includeUser)
                                    .collect(Collectors.toSet());
                            for (String friendName : friendNames) {
                                FriendSourcedTrieNode friend = (FriendSourcedTrieNode) root.getChildNode(friendName);
                                for (EntryPoint group : groups.left.getFriends(friendName)) {
                                    friend.addGroup(group);
                                }
                            }
                            return root;
                        }));
    }

    /**
     * @return TrieNode for root of filesystem
     */
    private CompletableFuture<TrieNode> createFileTree(TrieNode ourRoot,
                                                       String ourName,
                                                       NetworkAccess network,
                                                       Crypto crypto) {
        // need to retrieve all the entry points of our friends and any of their groups
        return ourRoot.getByPath(ourName, crypto.hasher, network)
                        .thenApply(Optional::get)
                .thenCompose(homeDir -> buildFileTree(ourRoot, homeDir, n -> ! n.equals(ourName), network, crypto))
                .exceptionally(Futures::logAndThrow);
    }

    private CompletableFuture<TrieNode> retrieveAndAddEntryPointToTrie(TrieNode root, EntryPoint e) {
        return NetworkAccess.retrieveEntryPoint(e, network)
                .thenCompose(r -> addRetrievedEntryPointToTrie(username, root, r.entry, r.getPath(), false,
                        capCache, this, network, crypto));
    }

    private CompletableFuture<List<EntryPoint>> getFriendsEntryPoints(FileWrapper homeDir) {
        return homeDir.getChild(ENTRY_POINTS_FROM_FRIENDS_FILENAME, crypto.hasher, network)
                .thenCompose(fopt -> {
                    return fopt.map(f -> {
                        List<EntryPoint> res = new ArrayList<>();
                        return f.getInputStream(network, crypto, x -> {})
                                .thenCompose(reader -> reader.parseStream(EntryPoint::fromCbor, res::add, f.getSize())
                                        .thenApply(x -> res));
                    }).orElse(CompletableFuture.completedFuture(Collections.emptyList()))
                            .thenCompose(fromFriends -> getBlocked(homeDir).thenCompose(blocked -> {
                                // filter out unfollowed and blocked users
                                return homeDir.getChild(UNFOLLOWED_USERNAMES_FILE, crypto.hasher, network)
                                        .thenCompose(bopt -> bopt.map(f -> f.getInputStream(network, crypto, x -> {})
                                                .thenCompose(in -> Serialize.readFully(in, f.getSize()))
                                                .thenApply(data -> new HashSet<>(Arrays.asList(new String(data).split("\n")))
                                                        .stream()
                                                        .collect(Collectors.toSet())))
                                                .orElse(CompletableFuture.completedFuture(Collections.emptySet()))
                                                .thenApply(toRemove -> fromFriends.stream()
                                                        .filter(e -> !toRemove.contains(e.ownerName) && ! blocked.contains(e.ownerName))
                                                        .collect(Collectors.toList())));
                            }));
                }).thenApply(entries -> {
                    // Only take the most recent version of each entry
                    Map<PublicKeyHash, EntryPoint> latest = new LinkedHashMap<>();
                    entries.forEach(e -> latest.put(e.pointer.writer, e));
                    return latest.values()
                            .stream()
                            .collect(Collectors.toList());
                });
    }

    private CompletableFuture<Pair<FriendsGroups, Optional<FileWrapper>>> getFriendsGroupCaps(FileWrapper homeDir,
                                                                                              Snapshot s,
                                                                                              NetworkAccess network) {
        return homeDir.getChild(ENTRY_POINTS_FROM_FRIENDS_GROUPS_FILENAME, crypto.hasher, network)
                .thenCompose(fopt -> fopt.map(f -> f.getInputStream(s.get(f.writer()), network, crypto, x -> {})
                        .thenCompose(reader -> Serialize.parse(reader, f.getSize(), FriendsGroups::fromCbor))
                        .thenApply(g -> new Pair<>(g, fopt)))
                        .orElse(CompletableFuture.completedFuture(new Pair<>(FriendsGroups.empty(), Optional.empty()))));
    }

    public CompletableFuture<Snapshot> addFriendGroupCap(CapabilityWithPath group,
                                                         String owner,
                                                         NetworkAccess network,
                                                         Snapshot s,
                                                         Committer c) {
        return entrie.getByPath("/" + username, s, crypto.hasher, network).thenApply(Optional::get)
                .thenCompose(home -> getFriendsGroupCaps(home, s, network)
                        .thenCompose(p -> {
                            FriendsGroups updated = p.left.addGroup(group, owner);
                            byte[] raw = updated.serialize();
                            AsyncReader reader = AsyncReader.build(raw);
                            if (p.right.isPresent())
                                return p.right.get().overwriteFile(reader, raw.length, network, crypto, x -> {}, s, c);

                            return home.uploadOrReplaceFile(ENTRY_POINTS_FROM_FRIENDS_GROUPS_FILENAME, reader, raw.length, true, s, c, network, crypto, () -> false, x -> {},
                                    crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH), Optional.of(Bat.random(crypto.random)), mirrorBatId());
                        }));
    }

    private static CompletableFuture<TrieNode> addRetrievedEntryPointToTrie(String ourName,
                                                                            TrieNode root,
                                                                            EntryPoint fileCap,
                                                                            String path,
                                                                            boolean checkOwner,
                                                                            IncomingCapCache capCache,
                                                                            UserContext context,
                                                                            NetworkAccess network,
                                                                            Crypto crypto) {
        // check entrypoint doesn't forge the owner
        return (fileCap.ownerName.equals(ourName) || ! checkOwner ? CompletableFuture.completedFuture(true) :
                fileCap.isValid(path, network)).thenCompose(valid -> {
            if (! valid)
                return Futures.errored(new IllegalStateException("Capability claims incorrect owner!"));
            String[] parts = path.split("/");
            if (parts.length < 3 || !parts[2].equals(SHARED_DIR_NAME))
                return CompletableFuture.completedFuture(root.put(path, fileCap));
            String username = parts[1];
            if (username.equals(ourName)) // This is a sharing directory of ours for a friend
                return CompletableFuture.completedFuture(root);
            // This is a friend's sharing directory, create a wrapper to read the capabilities lazily from it
            return root.getByPath(PathUtil.get(ourName, CapabilityStore.CAPABILITY_CACHE_DIR).toString(), crypto.hasher, network)
                    .thenApply(opt -> opt.get())
                    .thenCompose(cacheDir -> FriendSourcedTrieNode.build(capCache, fileCap, context::addFriendGroupCap, network, crypto))
                    .thenApply(fromUser -> fromUser.map(userEntrie -> root.putNode(username, userEntrie)).orElse(root));
        });
    }

    public static CompletableFuture<CommittedWriterData> getWriterData(NetworkAccess network,
                                                                       PublicKeyHash owner,
                                                                       PublicKeyHash writer) {
        return getWriterDataCbor(network.dhtClient, network.mutable, owner, writer)
                .thenApply(pair -> new CommittedWriterData(pair.left.updated, WriterData.fromCbor(pair.right), pair.left.sequence));
    }

    public static CompletableFuture<CommittedWriterData> getWriterData(ContentAddressedStorage ipfs,
                                                                       MutablePointers mutable,
                                                                       PublicKeyHash owner,
                                                                       PublicKeyHash writer) {
        return getWriterDataCbor(ipfs, mutable, owner, writer)
                .thenApply(pair -> new CommittedWriterData(pair.left.updated, WriterData.fromCbor(pair.right), pair.left.sequence));
    }

    /** For a username@peerid, the identity is the one the named server gives the username. */
    private static CompletableFuture<Pair<PointerUpdate, CborObject>> getWriterDataCbor(NetworkAccess network, LoginName name) {
        if (name.server.isEmpty())
            return getWriterDataCbor(network, name.username);
        return network.identityRouting.lookup(name.username, name.server.get())
                .thenCompose(owner -> getWriterDataCbor(network.dhtClient, network.mutable,
                        owner.orElseThrow(() -> new IllegalStateException("No public-key for user " + name)),
                        owner.get()));
    }

    public static CompletableFuture<Pair<PointerUpdate, CborObject>> getWriterDataCbor(NetworkAccess network, String username) {
        return network.coreNode.getPublicKeyHash(username)
                .thenCompose(signer -> {
                    PublicKeyHash owner = signer.orElseThrow(
                            () -> new IllegalStateException("No public-key for user " + username));
                    return getWriterDataCbor(network.dhtClient, network.mutable, owner, owner);
                });
    }

    private static CompletableFuture<PointerUpdate> getPointerUpdate(ContentAddressedStorage ipfs,
                                                                     MutablePointers mutable,
                                                                     PublicKeyHash owner,
                                                                     PublicKeyHash writer) {
        return mutable.getPointer(owner, writer)
                .thenCompose(casOpt -> casOpt.map(raw -> MutablePointers.parsePointerTarget(raw, owner, writer, ipfs))
                        .orElse(Futures.of(PointerUpdate.empty())));
    }

    private static CompletableFuture<Pair<PointerUpdate, CborObject>> getWriterDataCbor(ContentAddressedStorage ipfs,
                                                                                        MutablePointers mutable,
                                                                                        PublicKeyHash owner,
                                                                                        PublicKeyHash writer) {
        return getPointerUpdate(ipfs, mutable, owner, writer)
                .thenCompose(pointer -> {
                    if (! pointer.updated.isPresent())
                        throw new IllegalStateException("No pointer present for writer " + writer);
                    return ipfs.get(owner, (Cid) pointer.updated.get(), Optional.empty())
                            .thenApply(Optional::get)
                            .thenApply(cbor -> new Pair<>(pointer, cbor));
                });
    }

    public static CompletableFuture<Optional<CommittedWriterData>> getWriterDataIfPresent(ContentAddressedStorage ipfs,
                                                                                          MutablePointers mutable,
                                                                                          PublicKeyHash owner,
                                                                                          PublicKeyHash writer) {
        return getPointerUpdate(ipfs, mutable, owner, writer)
                .thenCompose(pointer -> ! pointer.updated.isPresent() ?
                        Futures.of(Optional.<CommittedWriterData>empty()) :
                        ipfs.get(owner, (Cid) pointer.updated.get(), Optional.empty())
                                .thenApply(cbor -> Optional.of(new CommittedWriterData(pointer.updated,
                                        WriterData.fromCbor(cbor.get()), pointer.sequence))));
    }

    @JsMethod
    public CompletableFuture<Boolean> unfollow(String friendName) {
        LOG.info("Unfollowing: " + friendName);
        return getUserRoot()
                .thenCompose(home -> home.getChild(UNFOLLOWED_USERNAMES_FILE, crypto.hasher, network)
                        .thenCompose(fopt -> home.appendToChild(UNFOLLOWED_USERNAMES_FILE,
                                fopt.map(f -> f.getSize()).orElse(0L), (friendName + "\n").getBytes(), true,
                                mirrorBatId(), network, crypto, x -> {})))
                .thenApply(b -> {
                    entrie = entrie.removeEntry("/" + friendName + "/");
                    return true;
                });
    }

    /** The users we have unfollowed, whose content we don't see directly, though they may still follow us. */
    @JsMethod
    public CompletableFuture<Set<String>> getUnfollowed() {
        return getUserRoot()
                .thenCompose(home -> home.getChild(UNFOLLOWED_USERNAMES_FILE, crypto.hasher, network))
                .thenCompose(this::getUnfollowed);
    }

    private CompletableFuture<Set<String>> getUnfollowed(Optional<FileWrapper> unfollowedUsernamesFile) {
        return unfollowedUsernamesFile.isEmpty() ?
                Futures.of(Collections.emptySet()) :
                unfollowedUsernamesFile.get().getInputStream(network, crypto, x -> {})
                        .thenCompose(in -> Serialize.readFully(in, unfollowedUsernamesFile.get().getSize()))
                        .thenApply(data -> Arrays.stream(new String(data).split("\n"))
                                .filter(u -> ! u.isEmpty())
                                .collect(Collectors.toSet()));
    }

    /** Start seeing what an unfollowed user shares with us directly again. */
    @JsMethod
    public CompletableFuture<Boolean> followAgain(String username) {
        return getBlocked().thenCompose(blocked -> blocked.contains(username) ?
                        Futures.<Boolean>errored(new IllegalStateException("User " + username + " is blocked, unblock them first")) :
                        removeFromUnfollowed(username))
                .thenCompose(x -> getUserRoot()
                        .thenCompose(home -> buildFileTree(entrie, home, n -> n.equals(username), network, crypto)).thenApply(updated -> {
                            this.entrie = updated;
                            return true;
                        }));
    }

    private CompletableFuture<Boolean> removeFromUnfollowed(String username) {
        return getUserRoot().thenCompose(home -> home.getChild(UNFOLLOWED_USERNAMES_FILE, crypto.hasher, network)
                .thenCompose(bopt -> bopt.isEmpty() ?
                        Futures.of(true) :
                        getUnfollowed(bopt).thenCompose(all -> {
                            if (! all.contains(username))
                                return Futures.of(true);
                            byte[] updated = all.stream()
                                    .filter(u -> !u.equals(username))
                                    .sorted()
                                    .map(u -> u + "\n")
                                    .collect(Collectors.joining())
                                    .getBytes();
                            return bopt.get().overwriteFile(AsyncReader.build(updated), updated.length, network, crypto, x -> {})
                                    .thenApply(x -> true);
                        })));
    }

    /** The users we have blocked, from whom we never see anything, even via someone else. */
    @JsMethod
    public CompletableFuture<Set<String>> getBlocked() {
        return getUserRoot().thenCompose(this::getBlocked);
    }

    private CompletableFuture<Set<String>> getBlocked(FileWrapper home) {
        return home.getChild(BLOCKED_USERS_FILE, crypto.hasher, network)
                .thenCompose(fopt -> fopt.isEmpty() ?
                        Futures.of(Collections.<String>emptySet()) :
                        Serialize.parse(fopt.get(), UserContext::blockedFromCbor, network, crypto));
    }

    private static Set<String> blockedFromCbor(Cborable cbor) {
        CborObject.CborMap m = (CborObject.CborMap) cbor;
        return new TreeSet<>(m.getList("u", c -> ((CborObject.CborString) c).value));
    }

    private CompletableFuture<Boolean> setBlocked(Set<String> blocked) {
        SortedMap<String, Cborable> state = new TreeMap<>();
        state.put("v", new CborObject.CborLong(1));
        state.put("u", new CborObject.CborList(blocked.stream()
                .sorted()
                .map(CborObject.CborString::new)
                .collect(Collectors.toList())));
        byte[] raw = CborObject.CborMap.build(state).serialize();
        return getUserRoot()
                .thenCompose(home -> home.getChild(BLOCKED_USERS_FILE, crypto.hasher, network)
                        .thenCompose(fopt -> fopt.isPresent() ?
                                fopt.get().overwriteFile(AsyncReader.build(raw), raw.length, network, crypto, x -> {}) :
                                home.uploadFileSection(BLOCKED_USERS_FILE, AsyncReader.build(raw), true, 0, raw.length,
                                        Optional.empty(), true, network, crypto, () -> false, x -> {}, crypto.random.randomBytes(32),
                                        Optional.empty(), Optional.of(Bat.random(crypto.random)), mirrorBatId())))
                .thenApply(x -> true);
    }

    /** Never see anything from them, even via someone else, and stop them following us. They are also unfollowed,
     *  so clients which predate blocking still stop showing what they share with us directly.
     */
    @JsMethod
    public CompletableFuture<Boolean> block(String usernameToBlock) {
        LOG.info("Blocking: " + usernameToBlock);
        if (usernameToBlock.equals(username))
            return Futures.errored(new IllegalStateException("You can't block yourself"));
        // record the block first, so we stop seeing them even if the rest fails
        return getBlocked()
                .thenCompose(blocked -> {
                    if (blocked.contains(usernameToBlock))
                        return Futures.of(true);
                    Set<String> updated = new TreeSet<>(blocked);
                    updated.add(usernameToBlock);
                    return setBlocked(updated);
                })
                .thenCompose(x -> getUnfollowed())
                .thenCompose(unfollowed -> unfollowed.contains(usernameToBlock) ?
                        Futures.of(true) :
                        unfollow(usernameToBlock))
                .thenCompose(x -> removeFromPendingOutgoing(usernameToBlock))
                .thenCompose(x -> revokeFollower(usernameToBlock))
                .thenApply(x -> {
                    entrie = entrie.removeEntry("/" + usernameToBlock + "/");
                    return true;
                });
    }

    /** Blocking takes several writes, and the block itself is recorded first, so finish any which were interrupted. */
    private CompletableFuture<Boolean> completeBlocks() {
        return getBlocked().thenCompose(blocked -> blocked.isEmpty() ?
                Futures.of(true) :
                getUnfollowed().thenCompose(unfollowed -> getFollowerRoots(false).thenCompose(dirs ->
                        getPendingOutgoingFollowRequests().thenCompose(pending -> Futures.reduceAll(blocked, true,
                                (b, u) -> (unfollowed.contains(u) ? Futures.of(true) : unfollow(u))
                                        .thenCompose(x -> pending.pendingOutgoingFollowRequests.contains(u) ?
                                                removeFromPendingOutgoing(u) :
                                                Futures.of(true))
                                        .thenCompose(x -> dirs.containsKey(u) ? revokeFollower(u) : Futures.of(true)),
                                (a, b) -> a && b)))));
    }

    /** They stay unfollowed, so see what they share with us directly again only after following them again. */
    @JsMethod
    public CompletableFuture<Boolean> unblock(String usernameToUnblock) {
        return getBlocked()
                .thenCompose(blocked -> {
                    if (! blocked.contains(usernameToUnblock))
                        return Futures.of(true);
                    Set<String> updated = new TreeSet<>(blocked);
                    updated.remove(usernameToUnblock);
                    return setBlocked(updated);
                });
    }

    public CompletableFuture<Optional<String>> getGroupUid(String groupName) {
        return getGroupNameMappings()
                .thenApply(m -> m.uidToGroupName.entrySet().stream()
                        .filter(e -> e.getValue().equals(groupName))
                        .map(e -> e.getKey())
                        .findFirst());
    }

    @JsMethod
    public CompletableFuture<Boolean> removeFollower(String usernameToRemove) {
        LOG.info("Remove follower: " + usernameToRemove);
        return revokeFollower(usernameToRemove);
    }

    /** Their sharing dir is first hidden, by renaming it, so they stop being listed as a follower in one step and the
     *  rest of the removal can be completed by reconcileGroups if this fails part way.
     */
    private CompletableFuture<Boolean> revokeFollower(String usernameToRemove) {
        // revoking their access re-shares with everyone else, which fails for a stale group member
        return getFollowerRoots(false)
                .thenCompose(dirs -> removeGroupMembersWithoutSharingDirs(dirs.keySet()))
                .thenCompose(x -> completeFollowerRemoval(usernameToRemove)) // in case an earlier removal was interrupted
                .thenCompose(x -> getSharingFolder())
                .thenCompose(sharing -> sharing.getChild(usernameToRemove, crypto.hasher, network)
                        .thenCompose(dir -> dir.isEmpty() ?
                                Futures.of(true) :
                                dir.get().rename(REMOVING_FOLLOWER_PREFIX + usernameToRemove, sharing,
                                        PathUtil.get(username, SHARED_DIR_NAME, usernameToRemove), this)
                                        .thenApply(y -> true)))
                .thenCompose(x -> completeFollowerRemoval(usernameToRemove));
    }

    private CompletableFuture<Boolean> completeFollowerRemoval(String usernameToRemove) {
        String hiddenName = REMOVING_FOLLOWER_PREFIX + usernameToRemove;
        Path hiddenDir = PathUtil.get(this.username, SHARED_DIR_NAME, hiddenName);
        return getByPath(hiddenDir)
                .thenCompose(dirOpt -> dirOpt.isEmpty() ?
                        Futures.of(true) :
                        unshareItemsInSharingFolder(hiddenName, usernameToRemove) // revoke access to everything ever shared with this user!
                                .thenCompose(x -> getSharingFolder())
                                .thenCompose(sharing -> getByPath(hiddenDir)
                                        .thenCompose(dir -> dir.get().remove(sharing, hiddenDir, this)))
                                .thenApply(x -> true))
                // they may have become a follower again since an interrupted removal
                .thenCompose(x -> getSharingFolder())
                .thenCompose(sharing -> sharing.hasChild(usernameToRemove, crypto.hasher, network))
                .thenCompose(isFollower -> isFollower ?
                        Futures.of(true) :
                        removeFromAllGroups(usernameToRemove));
    }

    /** Remove them from every group they are in, built in or not. */
    private CompletableFuture<Boolean> removeFromAllGroups(String usernameToRemove) {
        Set<String> toRemove = Collections.singleton(usernameToRemove);
        return getGroupNameMappings()
                .thenCompose(groups -> Futures.reduceAll(groups.uidToGroupName.keySet(), true,
                        (b, uid) -> removeMembersFromGroup(uid, toRemove),
                        (a, b) -> a && b));
    }

    /** Keep the built in groups in line with who our followers and friends are. Membership of them is managed
     *  automatically, so remove followers we no longer have a sharing dir for (e.g. after an interrupted removeFollower)
     *  and friends who are no longer mutual, e.g. because they removed us, and add those who are missing, e.g. after
     *  unblocking a friend. Also remove anyone we no longer have a sharing dir for from our other groups.
     */
    private CompletableFuture<Boolean> reconcileGroups(Set<String> following) {
        return getSharingFolder()
                .thenCompose(sharing -> sharing.getChildren(crypto.hasher, network))
                .thenCompose(children -> Futures.reduceAll(children.stream()
                                .map(FileWrapper::getName)
                                .filter(n -> n.startsWith(REMOVING_FOLLOWER_PREFIX))
                                .map(n -> n.substring(REMOVING_FOLLOWER_PREFIX.length()))
                                .collect(Collectors.toList()),
                        true,
                        (b, name) -> completeFollowerRemoval(name),
                        (a, b) -> a && b))
                .thenCompose(done -> getFollowerRoots(false)).thenCompose(dirs ->
                getGroupUid(SocialState.FOLLOWERS_GROUP_NAME).thenCompose(followersUid ->
                        getGroupUid(SocialState.FRIENDS_GROUP_NAME).thenCompose(friendsUid -> {
                            if (followersUid.isEmpty() || friendsUid.isEmpty())
                                return Futures.of(true);
                            return getGroupMembers(followersUid.get()).thenCompose(followers ->
                                    getGroupMembers(friendsUid.get()).thenCompose(friends -> {
                                        Set<String> staleFollowers = new TreeSet<>(followers);
                                        staleFollowers.removeAll(dirs.keySet());
                                        Set<String> staleFriends = new TreeSet<>(friends);
                                        staleFriends.removeAll(dirs.keySet());
                                        // only check friends we can't currently see, as that is usually nobody
                                        Set<String> suspects = new TreeSet<>(friends);
                                        suspects.retainAll(dirs.keySet());
                                        suspects.removeAll(following);
                                        return definitelyNotFollowing(dueForUnfollowCheck(suspects)).thenCompose(unfollowed -> {
                                            staleFriends.addAll(unfollowed);
                                            return removeMembersFromGroup(friendsUid.get(), staleFriends)
                                                    .thenCompose(x -> removeMembersFromGroup(followersUid.get(), staleFollowers))
                                                    .thenCompose(x -> removeGroupMembersWithoutSharingDirs(dirs.keySet()))
                                                    .thenCompose(x -> getPendingOutgoingFollowRequests())
                                                    .thenCompose(pending -> {
                                                        Set<String> current = new TreeSet<>(dirs.keySet());
                                                        current.removeAll(pending.pendingOutgoingFollowRequests);
                                                        Set<String> missingFollowers = new TreeSet<>(current);
                                                        missingFollowers.removeAll(followers);
                                                        Set<String> missingFriends = new TreeSet<>(current);
                                                        missingFriends.retainAll(following);
                                                        missingFriends.removeAll(friends);
                                                        return addMembersToGroup(followersUid.get(), missingFollowers)
                                                                .thenCompose(y -> addMembersToGroup(friendsUid.get(), missingFriends));
                                                    });
                                        });
                                    }));
                        })));
    }

    private static final long UNFOLLOW_CHECK_INTERVAL_MILLIS = 10 * 60_000;

    /** A friend whose server is unreachable looks the same as one who removed us until we ask their server, so
     *  don't make every getSocialState wait on it.
     */
    private Set<String> dueForUnfollowCheck(Set<String> suspects) {
        long now = System.currentTimeMillis();
        synchronized (lastUnfollowCheck) {
            Set<String> due = suspects.stream()
                    .filter(name -> lastUnfollowCheck.getOrDefault(name, 0L) + UNFOLLOW_CHECK_INTERVAL_MILLIS <= now)
                    .collect(Collectors.toSet());
            due.forEach(name -> lastUnfollowCheck.put(name, now));
            return due;
        }
    }

    /** The users for whom none of our entry points from them can be retrieved any more. A failure to retrieve, as
     *  opposed to it not being there, means we can't tell, so they are not included.
     */
    private CompletableFuture<Set<String>> definitelyNotFollowing(Set<String> usernames) {
        if (usernames.isEmpty())
            return Futures.of(Collections.emptySet());
        return getUserRoot().thenCompose(this::getFriendsEntryPoints)
                .thenCompose(entries -> Futures.combineAllInOrder(usernames.stream()
                                .map(name -> Futures.combineAllInOrder(entries.stream()
                                                .filter(e -> e.ownerName.equals(name))
                                                .map(this::isEntryPointGone)
                                                .collect(Collectors.toList()))
                                        .thenApply(gone -> gone.stream().allMatch(g -> g) ?
                                                Optional.of(name) :
                                                Optional.<String>empty()))
                                .collect(Collectors.toList()))
                        .thenApply(res -> res.stream()
                                .flatMap(Optional::stream)
                                .collect(Collectors.toSet())));
    }

    private CompletableFuture<Boolean> isEntryPointGone(EntryPoint e) {
        return network.coreNode.getPublicKeyHash(e.ownerName)
                .thenCompose(id -> {
                    // if they have changed identity key we can't tell from this entry point
                    if (id.isEmpty() || ! id.get().equals(e.pointer.owner))
                        return Futures.of(false);
                    return network.synchronizer.readOnlyValue(e.pointer.owner, e.pointer.writer)
                            .thenCompose(v -> {
                                // No pointer, e.g. their server is unreachable and an offline cache doesn't have it,
                                // looks the same as their dir having gone, so only trust its absence from a real tree
                                if (! v.contains(e.pointer.writer) || v.get(e.pointer.writer).props.flatMap(wd -> wd.tree).isEmpty())
                                    return Futures.of(false);
                                return network.getFile(v, e.pointer, Optional.empty(), e.ownerName)
                                        .thenApply(Optional::isEmpty);
                            });
                }).exceptionally(t -> false);
    }

    /** Only followers can be in a group, and removing anyone from a group fails while it has a member we no longer
     *  have a sharing dir for, e.g. left by an older client.
     */
    private CompletableFuture<Boolean> removeGroupMembersWithoutSharingDirs(Set<String> followerDirs) {
        return getGroupNameMappings()
                .thenCompose(groups -> Futures.reduceAll(groups.uidToGroupName.keySet(),
                        true,
                        (b, uid) -> getGroupMembers(uid).thenCompose(members -> {
                            Set<String> stale = new TreeSet<>(members);
                            stale.removeAll(followerDirs);
                            return removeMembersFromGroup(uid, stale);
                        }),
                        (a, b) -> a && b));
    }

    private CompletableFuture<Boolean> addMembersToGroup(String groupUid, Set<String> usernames) {
        if (usernames.isEmpty())
            return Futures.of(true);
        LOG.info("Adding " + usernames + " to group " + groupUid);
        return shareReadAccessWith(groupDir(groupUid), usernames).thenApply(x -> true);
    }

    /** Removing from a group rotates its keys and re-shares with the remaining members, so only do it for actual
     *  members, and all at once, as the re-share fails for any remaining member without a sharing dir.
     */
    private CompletableFuture<Boolean> removeMembersFromGroup(String groupUid, Set<String> usernames) {
        if (usernames.isEmpty())
            return Futures.of(true);
        return getGroupMembers(groupUid).thenCompose(members -> {
            Set<String> toRemove = new TreeSet<>(usernames);
            toRemove.retainAll(members);
            if (toRemove.isEmpty())
                return Futures.of(true);
            LOG.info("Removing " + toRemove + " from group " + groupUid);
            return unShareReadAccessWith(groupDir(groupUid), toRemove)
                    .thenCompose(x -> Futures.reduceAll(toRemove, true,
                            (b, u) -> unshareItemsInSharingFolder(groupUid, u),
                            (a, b) -> a && b));
        });
    }

    /** Remove a user from a group. This involves rotating the keys to the group sharing dir,
     *  and then also rotating the keys for everything ever shared with the group.
     *
     * @param groupUid
     * @param username
     * @return
     */
    public CompletableFuture<Boolean> removeFromGroup(String groupUid, String username) {
        return unShareReadAccess(PathUtil.get(this.username, SHARED_DIR_NAME, groupUid), username)
                .thenCompose(x -> unshareItemsInSharingFolder(groupUid, username));
    }

    public CompletableFuture<Boolean> unshareItemsInSharingFolder(String folderName, String usernameToRevoke) {
        return getByPath(PathUtil.get(username, SHARED_DIR_NAME, folderName))
                .thenCompose(opt -> {
                    if (opt.isEmpty())
                        return Futures.of(true);
                    return CapabilityStore.loadReadAccessSharingLinksFromIndex(null, opt.get(), null,
                            network, crypto, 0, false, false)
                            .thenCompose(readCaps -> revokeAllReadCaps(readCaps.getRetrievedCapabilities(), usernameToRevoke))
                            .thenCompose(x -> CapabilityStore.loadWriteAccessSharingLinksFromIndex(null, opt.get(), null,
                                    network, crypto, 0, false, false)
                                    .thenCompose(writeCaps -> revokeAllWriteCaps(writeCaps.getRetrievedCapabilities(), usernameToRevoke)));
                });
    }

    private CompletableFuture<Boolean> revokeAllReadCaps(List<CapabilityWithPath> caps, String usernameToRevoke) {
        return Futures.reduceAll(caps, true,
                (b, c) -> unShareReadAccess(PathUtil.get(c.path), usernameToRevoke),
                (a, b) -> a && b);
    }

    private CompletableFuture<Boolean> revokeAllWriteCaps(List<CapabilityWithPath> caps, String usernameToRevoke) {
        return Futures.reduceAll(caps, true,
                (b, c) -> unShareWriteAccess(PathUtil.get(c.path), usernameToRevoke),
                (a, b) -> a && b);
    }

    @JsMethod
    public CompletableFuture<Snapshot> cleanPartialUploads() {
        return cleanPartialUploads(t -> true);
    }

    /** Remove any writer that is owned by one of ours, but has no mutable pointer. Such a writer was authorised,
     *  but then never written to, which is what an interrupted authorisation leaves behind.
     *
     * @return the number of writers removed
     */
    @JsMethod
    public CompletableFuture<Integer> removeOrphanedWriters() {
        PublicKeyHash owner = signer.publicKeyHash;
        Set<PublicKeyHash> visited = new HashSet<>();
        visited.add(owner);
        Map<PublicKeyHash, PublicKeyHash> parentOf = new HashMap<>();
        return getWriterData(network, owner, owner)
                .thenCompose(cwd -> findOrphanedWriters(owner, cwd.props.get(), owner, visited, parentOf, new LinkedHashSet<>()))
                .thenCompose(orphans -> orphans.isEmpty() ?
                        Futures.of(0) :
                        removeOrphans(orphans, parentOf));
    }

    private CompletableFuture<Set<PublicKeyHash>> findOrphanedWriters(PublicKeyHash owner,
                                                                      WriterData current,
                                                                      PublicKeyHash writer,
                                                                      Set<PublicKeyHash> visited,
                                                                      Map<PublicKeyHash, PublicKeyHash> parentOf,
                                                                      Set<PublicKeyHash> orphans) {
        return current.directOwnedKeys(owner, network.dhtClient, crypto.hasher)
                .thenCompose(children -> Futures.reduceAll(children.stream()
                                .filter(visited::add)
                                .collect(Collectors.toList()),
                        orphans,
                        (acc, child) -> {
                            parentOf.put(child, writer);
                            return getWriterDataIfPresent(network.dhtClient, network.mutable, owner, child)
                                    .thenCompose(childData -> {
                                        if (! childData.isPresent() || ! childData.get().props.isPresent()) {
                                            acc.add(child);
                                            return Futures.of(acc);
                                        }
                                        return findOrphanedWriters(owner, childData.get().props.get(), child, visited, parentOf, acc);
                                    });
                        },
                        (a, b) -> b));
    }

    private CompletableFuture<Integer> removeOrphans(Set<PublicKeyHash> orphans,
                                                     Map<PublicKeyHash, PublicKeyHash> parentOf) {
        PublicKeyHash owner = signer.publicKeyHash;
        Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> signers = new HashMap<>();
        signers.put(owner, signer);
        Set<PublicKeyHash> wanted = orphans.stream()
                .map(parentOf::get)
                .filter(w -> ! signers.containsKey(w))
                .collect(Collectors.toSet());
        return (wanted.isEmpty() ?
                Futures.of(signers) :
                findSharedSigners(wanted, signers)
                        .thenCompose(cached -> cached.keySet().containsAll(wanted) ?
                                Futures.of(cached) :
                                getUserRoot().thenCompose(home -> findDirSigners(home, wanted,
                                        strictAncestors(wanted, parentOf), cached))))
                .thenCompose(found -> Futures.reduceAll(orphans, 0,
                        (count, orphan) -> {
                            PublicKeyHash parentHash = parentOf.get(orphan);
                            SigningPrivateKeyAndPublicHash parent = found.get(parentHash);
                            if (parent == null) {
                                LOG.info("Couldn't remove orphaned writer " + orphan + ", no key for its owner " + parentHash);
                                return Futures.of(count);
                            }
                            LOG.info("Removing orphaned writer " + orphan + " from " + parentHash);
                            return network.synchronizer.applyComplexUpdate(owner, parent,
                                            (v, c) -> CryptreeNode.deAuthoriseSigner(owner, parent, orphan, network, v, c))
                                    .thenApply(x -> count + 1);
                        },
                        (a, b) -> b));
    }

    private static Set<PublicKeyHash> strictAncestors(Set<PublicKeyHash> of,
                                                      Map<PublicKeyHash, PublicKeyHash> parentOf) {
        Set<PublicKeyHash> ancestors = new HashSet<>();
        for (PublicKeyHash writer : of) {
            PublicKeyHash parent = parentOf.get(writer);
            while (parent != null && ancestors.add(parent))
                parent = parentOf.get(parent);
        }
        return ancestors;
    }

    /** The signing key of one of our writing spaces, which is needed to write through a capability that was not
     *  reached by walking down from our home directory.
     */
    public CompletableFuture<Optional<SigningPrivateKeyAndPublicHash>> getOwnedSigner(PublicKeyHash writer) {
        return getUserRoot().thenCompose(home -> {
            if (home.writer().equals(writer))
                return Futures.of(Optional.of(home.signingPair()));
            return findSharedSigners(Collections.singleton(writer), new HashMap<>())
                    .thenApply(found -> Optional.ofNullable(found.get(writer)));
        });
    }

    /** Find the signing key of each wanted writing space from the paths we have write shared or linked, which is
     *  where a writing space is created.
     */
    private CompletableFuture<Map<PublicKeyHash, SigningPrivateKeyAndPublicHash>> findSharedSigners(
            Set<PublicKeyHash> wanted,
            Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> found) {
        return getUserRoot()
                .thenCompose(home -> sharedWithCache.getAllShares(username, home.version))
                .thenApply(UserContext::writeSharedOrLinkedPaths)
                .thenCompose(paths -> Futures.reduceAll(paths, found,
                        (acc, path) -> acc.keySet().containsAll(wanted) ?
                                Futures.of(acc) :
                                getByPath(path)
                                        .thenApply(opt -> {
                                            opt.filter(FileWrapper::isWritable)
                                                    .filter(f -> wanted.contains(f.writer()) && ! acc.containsKey(f.writer()))
                                                    .ifPresent(f -> acc.put(f.writer(), f.signingPair()));
                                            return acc;
                                        })
                                        .exceptionally(t -> acc),
                        (a, b) -> b))
                .exceptionally(t -> {
                    LOG.log(Level.WARNING, "Couldn't read the shared with cache", t);
                    return found;
                });
    }

    private static List<Path> writeSharedOrLinkedPaths(Map<Path, SharedWithState> shares) {
        return shares.entrySet().stream()
                .flatMap(e -> Stream.concat(
                                e.getValue().writeShares().entrySet().stream()
                                        .filter(w -> ! w.getValue().isEmpty())
                                        .map(Map.Entry::getKey),
                                e.getValue().links().entrySet().stream()
                                        .filter(l -> l.getValue().stream().anyMatch(link -> link.isLinkWritable))
                                        .map(Map.Entry::getKey))
                        .map(name -> e.getKey().resolve(name)))
                .collect(Collectors.toList());
    }

    /** Find the signing key of each wanted writing space by walking the directories of our drive. A writing space's
     *  signing key is only present in the cryptree node at its root, which is a child of a link node in the parent's
     *  writing space. Only spaces on the path to a wanted one are entered.
     */
    private CompletableFuture<Map<PublicKeyHash, SigningPrivateKeyAndPublicHash>> findDirSigners(FileWrapper home,
                                                                                                 Set<PublicKeyHash> wanted,
                                                                                                 Set<PublicKeyHash> descendInto,
                                                                                                 Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> found) {
        if (home.isWritable() && wanted.contains(home.writer()))
            found.put(home.writer(), home.signingPair());
        return findDirSigners(Collections.singletonList(home.getPointer()), home.version, wanted, descendInto,
                new HashSet<>(), found);
    }

    private CompletableFuture<Map<PublicKeyHash, SigningPrivateKeyAndPublicHash>> findDirSigners(
            List<RetrievedCapability> dirs,
            Snapshot version,
            Set<PublicKeyHash> wanted,
            Set<PublicKeyHash> descendInto,
            Set<Pair<PublicKeyHash, ByteArrayWrapper>> visited,
            Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> found) {
        if (dirs.isEmpty() || found.keySet().containsAll(wanted))
            return Futures.of(found);
        PublicKeyHash owner = signer.publicKeyHash;
        Set<PublicKeyHash> currentWriters = dirs.stream()
                .map(d -> d.capability.writer)
                .collect(Collectors.toSet());
        return Futures.combineAllInOrder(dirs.stream()
                        .map(d -> d.fileAccess.getAllChildrenCapabilities(version, d.capability, crypto.hasher, network)
                                .thenApply(children -> children.stream()
                                        .filter(c -> c.cap.writer.equals(d.capability.writer) ?
                                                c.isDir.orElse(true) :
                                                wanted.contains(c.cap.writer) || descendInto.contains(c.cap.writer))
                                        .collect(Collectors.toList()))
                                .exceptionally(t -> {
                                    LOG.log(Level.WARNING, "Couldn't list children of " + d.capability.writer, t);
                                    return Collections.<NamedAbsoluteCapability>emptyList();
                                }))
                        .collect(Collectors.toList()))
                .thenCompose(perDir -> {
                    List<NamedAbsoluteCapability> candidates = perDir.stream()
                            .flatMap(List::stream)
                            .collect(Collectors.toList());
                    Set<PublicKeyHash> childWriters = candidates.stream()
                            .map(c -> c.cap.writer)
                            .collect(Collectors.toSet());
                    return Futures.reduceAll(childWriters, version,
                                    (v, w) -> v.contains(w) ?
                                            Futures.of(v) :
                                            v.withWriter(owner, w, network).exceptionally(t -> v),
                                    (a, b) -> b)
                            .thenCompose(updated -> network.retrieveAllMetadata(candidates.stream()
                                            .filter(c -> updated.contains(c.cap.writer))
                                            .map(c -> c.cap)
                                            .collect(Collectors.toList()), updated)
                                    .thenCompose(retrieved -> {
                                        for (RetrievedCapability rc : retrieved.left) {
                                            PublicKeyHash w = rc.capability.writer;
                                            if (wanted.contains(w) && ! found.containsKey(w))
                                                getWritingSpaceSigner(rc).ifPresent(s -> found.put(w, s));
                                        }
                                        List<RetrievedCapability> next = retrieved.left.stream()
                                                .filter(rc -> rc.fileAccess.isDirectory())
                                                .filter(rc -> currentWriters.contains(rc.capability.writer)
                                                        || descendInto.contains(rc.capability.writer))
                                                .filter(rc -> visited.add(new Pair<>(rc.capability.writer,
                                                        new ByteArrayWrapper(rc.capability.getMapKey()))))
                                                .collect(Collectors.toList());
                                        return findDirSigners(next, updated, wanted, descendInto, visited, found);
                                    }));
                });
    }

    private static Optional<SigningPrivateKeyAndPublicHash> getWritingSpaceSigner(RetrievedCapability dir) {
        if (dir.capability.wBaseKey.isEmpty())
            return Optional.empty();
        try {
            return Optional.of(dir.fileAccess.getSigner(dir.capability.rBaseKey, dir.capability.wBaseKey.get(), Optional.empty()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public CompletableFuture<Snapshot> cleanPartialUploads(Predicate<Transaction> filter) {
        TransactionService txns = getTransactionService();
        return getUserRoot().thenCompose(home -> network.synchronizer
                .applyComplexUpdate(home.owner(), txns.getSigner(),
                        (s, comitter) -> txns.clearAndClosePendingTransactions(s, comitter, filter, this::isLinked)));
    }

    /** Whether a file may link what a transaction stored, though the transaction stayed open: asked of the folder now at
     *  the path the upload went to, and of the folder the first chunk names as its parent.
     */
    private CompletableFuture<Boolean> isLinked(Snapshot version, Transaction t) {
        FileUploadTransaction upload = (FileUploadTransaction) t;
        // at the version this update holds: a fresh read of our own writer would wait for the update to finish
        return Futures.asyncExceptionally(() -> getByPath(upload.folderPath(), version), e -> Futures.of(Optional.empty()))
                .thenCompose(folder -> upload.mayBeLinked(folder.filter(FileWrapper::isDirectory).map(f -> f.getPointer().capability),
                        version, network, crypto.hasher));
    }

    public void logout() {
        entrie = TrieNodeImpl.empty();
        DirTreeMerge.clear();
        DirTree.clearNodeCache();
        if (authoriser != null)
            authoriser.revoke().exceptionally(t -> false);
    }

    /** Whether this identity has committed to the next key a recovery key derives (remove-pki §3.2).
     *
     * @return "set", "unset", "upgrade" for a legacy account, which must change its password first, or "unavailable"
     * when its server doesn't run the routing log
     */
    @JsMethod
    public CompletableFuture<String> recoveryKeyStatus() {
        if (entryPoints.isEmpty())
            return Futures.of("upgrade");
        return network.identityRouting.status(signer.publicKeyHash)
                .thenApply(s -> ! s.running || s.server.isEmpty() ? "unavailable" :
                        s.committed ? "set" :
                        // a login moves the identity to SLH-DSA, and then a pin of the PKI must include that
                        signer.publicKeyHash.isEd25519() ? "rotating" :
                        s.waitingForPin ? "waiting" :
                        "unset")
                .exceptionally(t -> "unavailable");
    }

    /** Names this server in the routing log if it hosts the user but the log doesn't, as after a move that didn't
     *  get written.
     *
     * @return whether the user still needs to commit a recovery key
     */
    @JsMethod
    public CompletableFuture<Boolean> checkRoutingLog() {
        if (signer == null || entryPoints.isEmpty())
            return Futures.of(false);
        return network.identityRouting.status(signer.publicKeyHash)
                .thenCompose(s -> s.running && s.committed && ! s.listed ?
                        isHome().thenCompose(home -> home ? publishMove() : Futures.of(false)).thenApply(x -> false) :
                        Futures.of(s.running && ! s.committed && ! s.waitingForPin && ! signer.publicKeyHash.isEd25519()))
                .exceptionally(t -> false);
    }

    /** Commits this identity to the next identity key a recovery key derives, and leaves the home server what that
     *  key alone needs to recover the account: a recovery keypair wrapped by it, and a copy of the login data
     *  encrypted to that keypair. The user must have saved the recovery key first.
     */
    @JsMethod
    public CompletableFuture<Boolean> commitRecoveryKey(String recoveryKey) {
        try {
            RecoveryKey.requireStrong(recoveryKey);
        } catch (Exception e) {
            return Futures.errored(e);
        }
        if (entryPoints.isEmpty())
            return Futures.errored(new IllegalStateException("Change your password to upgrade your account first"));
        PublicKeyHash identity = signer.publicKeyHash;
        return network.identityRouting.status(identity).thenCompose(status -> {
            if (! status.running || status.server.isEmpty())
                return Futures.errored(new IllegalStateException("Your server doesn't run the routing log yet"));
            return network.dhtClient.getSigningKey(identity, identity)
                    .thenCompose(pub -> pub.get().type() != Bounds.IDENTITY_KEY_TYPE ?
                            Futures.<Boolean>errored(new IllegalStateException("Your identity must move to SLH-DSA first")) :
                            RecoveryKey.derive(recoveryKey, identity, crypto)
                            .thenCompose(derived -> BoxingKeyPair.randomHybrid(crypto)
                                    .thenCompose(recovery -> RecoveryCopy.build(entryPoints.get(), recovery.publicBoxingKey, crypto)
                                            .thenCompose(copy -> IdentityInception.build(new SigningKeyPair(pub.get(), signer.secret),
                                                            Collections.singletonList(status.server.get()), derived.nextIdentity.publicSigningKey, crypto.hasher)
                                                    .thenCompose(inception -> network.identityRouting.commit(inception,
                                                            RecoveryCopy.WrappedKey.wrap(recovery, derived.wrapKey), copy))))));
        });
    }

    /** Keeps the home server's recovery copy of the login data current, once a recovery key is committed. */
    private static CompletableFuture<Boolean> writeRecoveryCopy(UserStaticData.EntryPoints entries,
                                                                SigningPrivateKeyAndPublicHash identity,
                                                                NetworkAccess network,
                                                                Crypto crypto) {
        return network.identityRouting.status(identity.publicKeyHash).thenCompose(status -> {
            if (status.recoveryKey.isEmpty())
                return Futures.of(false);
            return addRecoveryCopy(entries, status.recoveryKey.get(), identity, network, crypto);
        }).exceptionally(t -> {
            LOG.log(Level.WARNING, "Couldn't update the recovery copy of the login data: " + t.getMessage(), t);
            return false;
        });
    }

    /** After a recovery: the copy stored with the new recovery key names the roots from before it, so until this
     *  one is stored the recovery isn't finished.
     */
    private static CompletableFuture<Boolean> requireRecoveryCopy(UserStaticData.EntryPoints entries,
                                                                  SigningPrivateKeyAndPublicHash identity,
                                                                  NetworkAccess network,
                                                                  Crypto crypto) {
        return network.identityRouting.status(identity.publicKeyHash).thenCompose(status -> {
            if (status.recoveryKey.isEmpty())
                return Futures.errored(new IllegalStateException("Your server holds no recovery key for you"));
            return addRecoveryCopy(entries, status.recoveryKey.get(), identity, network, crypto);
        });
    }

    private static CompletableFuture<Boolean> addRecoveryCopy(UserStaticData.EntryPoints entries,
                                                              PublicBoxingKey recoveryKey,
                                                              SigningPrivateKeyAndPublicHash identity,
                                                              NetworkAccess network,
                                                              Crypto crypto) {
        return RecoveryCopy.build(entries, recoveryKey, crypto)
                .thenCompose(copy -> identity.secret.signMessage(copy.serialize(), SigningDomain.RECOVERY_COPY))
                .thenCompose(signed -> network.identityRouting.addRecoveryCopy(identity.publicKeyHash, signed));
    }

    @JsMethod
    public static CompletableFuture<Boolean> isRecoveryOpen(NetworkAccess network) {
        return network.identityRouting.recoveryOpen().exceptionally(t -> false);
    }

    /** Takes an account back with its recovery key alone, after a thief may have had both the password and the
     *  identity key: the identity rotates to the key the recovery key derives, which the thief cannot sign with, the
     *  login data is restored from the recovery copies under a new password, every second factor is removed, and
     *  the account commits to a new recovery key, which the user must have saved first.
     */
    @JsMethod
    public static CompletableFuture<UserContext> recoverAccount(String username,
                                                                String recoveryKey,
                                                                String newPassword,
                                                                String newRecoveryKey,
                                                                boolean passwordStolen,
                                                                NetworkAccess network,
                                                                Crypto crypto,
                                                                Consumer<String> progress) {
        try {
            RecoveryKey.requireStrong(newRecoveryKey);
        } catch (Exception e) {
            return Futures.errored(e);
        }
        return network.coreNode.getPublicKeyHash(username).thenCompose(ownerOpt -> {
            PublicKeyHash owner = ownerOpt.orElseThrow(() -> new IllegalStateException("Unknown username " + username));
            progress.accept("Deriving keys from your recovery key");
            return RecoveryKey.derive(recoveryKey, owner, crypto).thenCompose(derived -> {
                SigningKeyPair next = derived.nextIdentity;
                return network.identityRouting.rotations(owner)
                        .thenCompose(records -> IdentityKeys.rotated(owner, records, crypto.hasher))
                        .thenCompose(current -> current.isPresent() && current.get().equals(next.publicSigningKey) ?
                                finishRotatedRecovery(username, owner, next, newRecoveryKey, newPassword, network, crypto, progress) :
                                startRecovery(username, owner, derived, newRecoveryKey, newPassword, passwordStolen, network, crypto, progress));
            });
        }).thenCompose(x -> {
            progress.accept("Logging in");
            return signIn(username, newPassword, req -> Futures.errored(new IllegalStateException("No second factor after recovery")),
                    false, false, network.clear(), crypto, progress);
        }).thenCompose(context -> {
            progress.accept("Signing your friend links again");
            return context.resignFriendLinks()
                    .exceptionally(t -> {
                        LOG.log(Level.WARNING, "Couldn't sign the friend links again after recovery", t);
                        return false;
                    })
                    .thenCompose(x -> Futures.asyncExceptionally(() -> context.continueSecuringAccount(newPassword, progress),
                            t -> Futures.errored(new IllegalStateException("Your account is recovered and its password reset, but replacing " +
                                    "its keys didn't finish: " + t.getMessage() + ". Sign in with your new password to finish.", t))));
        });
    }

    /** The stages of securing an account after a recovery from a stolen password, each stored in the login data
     *  before it starts, so one that stops is taken up again at the next sign in.
     */
    public static final long SECURE_ROTATE = 1, SECURE_CLEANUP = 2, SECURE_SOCIAL = 3, SECURE_CONTACTS = 4;

    /** 0 unless a recovery after a stolen password hasn't finished; then the stage it is at. */
    @JsMethod
    public int securingStage() {
        return entryPoints.flatMap(e -> e.securing).map(Long::intValue).orElse(0);
    }

    /** Replaces every key, then the social keys, leaving the owner to choose which contacts to keep before anything
     *  is sent again (finishSecuringAccount).
     */
    @JsMethod
    public CompletableFuture<UserContext> continueSecuringAccount(String password, Consumer<String> progress) {
        int stage = securingStage();
        if (stage == 0 || stage >= SECURE_CONTACTS)
            return Futures.of(this);
        Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> noMfa =
                req -> Futures.errored(new IllegalStateException("No second factor after recovery"));
        return (stage <= SECURE_ROTATE ? rotateAllKeys(password, progress) :
                stage == SECURE_CLEANUP ? cleanUpAfterRotation(password, entryPoints.get(), Collections.emptyList(), ownRootWriters(entryPoints.get())) :
                Futures.of(this))
                .thenCompose(ctx -> ctx.replaceSocialKeys(password, noMfa, progress)
                        .thenCompose(x -> ctx.setSecuring(password, noMfa, Optional.of(SECURE_CONTACTS))))
                .thenCompose(x -> signIn(username, password, noMfa, false, false, network.clear(), crypto, t -> {}));
    }

    /** Everyone a thief could have added: whoever we follow or follows us. */
    @JsMethod
    public CompletableFuture<List<String>> recoveryContacts() {
        return currentContacts().thenApply(ArrayList::new);
    }

    /** The last stage: the contacts the owner doesn't recognise are removed, shares are sent again to the rest, every
     *  secret link gets a new address, as a thief may have copied the old ones, and contacts are told our new keys.
     */
    @JsMethod
    public CompletableFuture<UserContext> finishSecuringAccount(String password, List<String> remove, Consumer<String> progress) {
        Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> noMfa =
                req -> Futures.errored(new IllegalStateException("No second factor after recovery"));
        progress.accept("Removing the contacts you don't recognise");
        return getFollowing().thenCompose(following -> getFollowerNames().thenCompose(followers -> Futures.reduceAll(remove, true,
                        (b, name) -> (followers.contains(name) ? removeFollower(name) : Futures.of(true))
                                .thenCompose(x -> following.contains(name) ? unfollow(name) : Futures.of(true)),
                        (a, b) -> a && b)))
                .thenCompose(x -> signIn(username, password, noMfa, false, false, network.clear(), crypto, t -> {}))
                .thenCompose(ctx -> ctx.sendAgainAfterRotatingAllKeys(progress)
                        .thenCompose(x -> ctx.setSecuring(password, noMfa, Optional.empty())))
                .thenCompose(x -> signIn(username, password, noMfa, false, false, network.clear(), crypto, t -> {}));
    }

    private CompletableFuture<Boolean> setSecuring(String password,
                                                   Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                   Optional<Long> stage) {
        return updateLoginEntries(password, mfa, e -> e.withSecuring(stage));
    }

    /** A recovery stopped after the identity rotated, before the login data was stored: the identity's key is
     *  already the one this recovery key derives, and the login data is restored from the copy stored with the new
     *  recovery key it committed to, which the user must give again.
     */
    private static CompletableFuture<Boolean> finishRotatedRecovery(String username,
                                                                    PublicKeyHash owner,
                                                                    SigningKeyPair next,
                                                                    String newRecoveryKey,
                                                                    String newPassword,
                                                                    NetworkAccess network,
                                                                    Crypto crypto,
                                                                    Consumer<String> progress) {
        progress.accept("Finishing an earlier recovery");
        return RecoveryKey.derive(newRecoveryKey, owner, crypto).thenCompose(nextDerived -> nextDerived.nextIdentity.secretSigningKey
                .signMessage(new IdentityRouting.RecoveryRequest(owner, System.currentTimeMillis()).serialize(), SigningDomain.RECOVERY_REQUEST)
                .thenCompose(signedReq -> network.identityRouting.recoveryData(owner, nextDerived.nextIdentity.publicSigningKey, signedReq))
                .exceptionally(t -> {
                    throw new IllegalStateException("An earlier recovery with this key replaced your identity key but didn't finish. " +
                            "Give the new recovery key you saved then, or use it as your recovery key.", t);
                })
                .thenCompose(data -> restoreEntryPoints(data.copies, data.wrapped.unwrap(nextDerived.wrapKey)))
                .thenCompose(entries -> {
                    if (network.dhtClient.identityKeys() instanceof IdentityKeys.Verifying)
                        ((IdentityKeys.Verifying) network.dhtClient.identityKeys()).invalidate(owner);
                    progress.accept("Setting your new password");
                    return setRecoveredLogin(username, owner, next, entries.withIdentity(Optional.of(next)), newPassword, network, crypto);
                }));
    }

    private static CompletableFuture<Boolean> startRecovery(String username,
                                                            PublicKeyHash owner,
                                                            RecoveryKey derived,
                                                            String newRecoveryKey,
                                                            String newPassword,
                                                            boolean passwordStolen,
                                                            NetworkAccess network,
                                                            Crypto crypto,
                                                            Consumer<String> progress) {
        SigningKeyPair next = derived.nextIdentity;
        return next.secretSigningKey.signMessage(new IdentityRouting.RecoveryRequest(owner, System.currentTimeMillis()).serialize(), SigningDomain.RECOVERY_REQUEST)
                .thenCompose(signedReq -> network.identityRouting.recoveryData(owner, next.publicSigningKey, signedReq))
                .thenCompose(data -> {
                    progress.accept("Restoring your login data");
                    BoxingKeyPair recovery = data.wrapped.unwrap(derived.wrapKey);
                    return restoreEntryPoints(data.copies, recovery)
                            .thenCompose(restored -> resolvableEntries(restored, username, owner, passwordStolen, network))
                            .thenApply(restored -> restored.withSecuring(passwordStolen ? Optional.of(SECURE_ROTATE) : Optional.empty()))
                            .thenCompose(restored -> RecoveryKey.derive(newRecoveryKey, owner, crypto)
                                    .thenCompose(nextDerived -> rotate(username, owner, next, restored, nextDerived,
                                            newPassword, network, crypto, progress)));
                });
    }

    /** After a recovery from a thief who had our password, and with it our home's keys: every key below our home is
     *  replaced, as a revoke of write access does, and each old writer is taken away, as a writer's key is held
     *  encrypted under keys the thief has, so replacing writers alone would not keep them out. Files' data keys are
     *  only marked dirty, so the thief can still read what they could already. Then shares, links and published files
     *  are sent again, and each friend is sent our new sharing directory for them, which their client takes in place
     *  of the old one.
     */
    public CompletableFuture<UserContext> rotateAllKeys(String password, Consumer<String> progress) {
        PublicKeyHash owner = signer.publicKeyHash;
        Map<PublicKeyHash, PublicKeyHash> rotatedSigners = new HashMap<>();
        Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> noMfa =
                req -> Futures.errored(new IllegalStateException("No second factor after recovery"));
        progress.accept("Replacing every key in your drive");
        // Every root of ours is rotated, not only the home: a thief could have added recovery copies naming others,
        // or a home of their own making, whose keys they know.
        List<EntryPoint> roots = new ArrayList<>();
        List<RotatedRoot> done = new ArrayList<>();
        return updateLoginEntries(password, noMfa, entries -> {
                    entries.entries.stream().filter(e -> e.ownerName.equals(username)).forEach(roots::add);
                    return entries;
                })
                .thenCompose(x -> getWriterQuotas(owner))
                // nothing old is deleted or taken away until every root has a new tree and the login data names them,
                // so a refused write or a closed tab leaves the drive as it was
                .thenCompose(quotas -> Futures.asyncExceptionally(() -> Futures.reduceAll(roots, done,
                                        (acc, root) -> rotateRoot(root, rotatedSigners).thenApply(r -> {
                                            r.ifPresent(acc::add);
                                            return acc;
                                        }),
                                        (a, b) -> b),
                                t -> removeNewWriters(done).thenCompose(x -> Futures.<List<RotatedRoot>>errored(new IllegalStateException(
                                        "Couldn't replace every key in your drive, so nothing was changed: " + t.getMessage(), t))))
                        .thenCompose(rotated -> carryOverWriterQuotas(quotas, rotatedSigners).thenApply(x -> rotated)))
                .thenCompose(rotated -> {
                    List<EntryPoint> newRoots = rotated.stream()
                            .map(r -> new EntryPoint(r.newCap, username))
                            .collect(Collectors.toList());
                    AtomicReference<UserStaticData.EntryPoints> stored = new AtomicReference<>();
                    return updateLoginEntries(password, noMfa, entries -> {
                                UserStaticData.EntryPoints updated = entries.withEntries(newRoots).withSecuring(Optional.of(SECURE_CLEANUP));
                                stored.set(updated);
                                return updated;
                            })
                            .thenCompose(x -> cleanUpAfterRotation(password, stored.get(), rotated, rotated.stream()
                                    .map(r -> r.newCap.writer)
                                    .collect(Collectors.toSet())));
                });
    }

    private Set<PublicKeyHash> ownRootWriters(UserStaticData.EntryPoints entries) {
        return entries.entries.stream()
                .filter(e -> e.ownerName.equals(username))
                .map(e -> e.pointer.writer)
                .collect(Collectors.toSet());
    }

    /** Once the login data names the new roots. A resumed recovery no longer knows the old roots, whose blocks are
     *  then left unreachable, but their writers still go with every other one not kept.
     */
    private CompletableFuture<UserContext> cleanUpAfterRotation(String password,
                                                                UserStaticData.EntryPoints entries,
                                                                List<RotatedRoot> rotated,
                                                                Set<PublicKeyHash> keep) {
        Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> noMfa =
                req -> Futures.errored(new IllegalStateException("No second factor after recovery"));
        return requireRecoveryCopy(entries.withSecuring(Optional.empty()), signer, network, crypto)
                .thenCompose(x -> Futures.reduceAll(rotated, true,
                        (b, r) -> removeOldRoot(r),
                        (a, b) -> a && b))
                .thenCompose(x -> removeOtherWriters(keep))
                .thenCompose(x -> setSecuring(password, noMfa, Optional.of(SECURE_SOCIAL)))
                .thenCompose(x -> signIn(username, password, noMfa, false, false, network.clear(), crypto, t -> {}));
    }

    private static final class RotatedRoot {
        final WritableAbsoluteCapability oldCap, newCap;
        final SigningPrivateKeyAndPublicHash oldSigner;

        RotatedRoot(WritableAbsoluteCapability oldCap, SigningPrivateKeyAndPublicHash oldSigner, WritableAbsoluteCapability newCap) {
            this.oldCap = oldCap;
            this.oldSigner = oldSigner;
            this.newCap = newCap;
        }
    }

    /** Writes a root's whole tree again under new keys and a new writer owned by the identity, beside the old one,
     *  which stays until the login data names the new root.
     *
     * @return empty for a root that is a folder inside another tree, which is rotated with that tree
     */
    private CompletableFuture<Optional<RotatedRoot>> rotateRoot(EntryPoint entry, Map<PublicKeyHash, PublicKeyHash> rotatedSigners) {
        PublicKeyHash owner = signer.publicKeyHash;
        return NetworkAccess.getLatestEntryPoint(entry, network).thenCompose(r -> {
            FileWrapper root = r.file;
            if (root.getPointer().fileAccess.hasParentLink(root.getPointer().capability.rBaseKey))
                return Futures.of(Optional.<RotatedRoot>empty());
            WritableAbsoluteCapability oldCap = root.writableFilePointer();
            SigningPrivateKeyAndPublicHash oldSigner = root.signingPair();
            return writeSynchronizer.applyComplexComputation(owner, signer,
                            (s, c) -> CryptreeNode.initAndAuthoriseSigner(owner, signer, SigningKeyPair.randomWriter(crypto), network, s, c)
                                    .thenCompose(made -> {
                                        SigningPrivateKeyAndPublicHash newSigner = made.right;
                                        rotatedSigners.put(oldSigner.publicKeyHash, newSigner.publicKeyHash);
                                        WritableAbsoluteCapability newCap = new WritableAbsoluteCapability(owner, newSigner.publicKeyHash,
                                                crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH), Optional.of(Bat.random(crypto.random)),
                                                SymmetricKey.random(), SymmetricKey.random());
                                        // a root has no parent: its writer is owned by the identity
                                        CryptreeNode.CapAndSigner identity = new CryptreeNode.CapAndSigner(new WritableAbsoluteCapability(owner, owner,
                                                crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH), Optional.empty(),
                                                SymmetricKey.random(), SymmetricKey.random()), signer);
                                        return root.getPointer().fileAccess.rotateAllKeys(true, new CryptreeNode.CapAndSigner(oldCap, oldSigner),
                                                        new CryptreeNode.CapAndSigner(newCap, newSigner), identity, identity, Optional.empty(),
                                                        Optional.empty(), mirrorBatId(), true, rotatedSigners, network, crypto, made.left, c)
                                                .thenApply(rotated -> new Pair<>(rotated.left, new RotatedRoot(oldCap, oldSigner, newCap)));
                                    }))
                    .thenApply(res -> Optional.of(res.right));
        });
    }

    /** Once the login data names a root's new tree: the old tree is deleted and its writer taken away. */
    private CompletableFuture<Boolean> removeOldRoot(RotatedRoot r) {
        PublicKeyHash owner = signer.publicKeyHash;
        return writeSynchronizer.applyComplexUpdate(owner, r.oldSigner,
                        (s, c) -> IpfsTransaction.call(owner, tid -> FileWrapper.deleteAllChunks(r.oldCap, r.oldSigner, true, tid,
                                crypto.hasher, network, s, c), network.dhtClient))
                .thenApply(x -> true)
                .exceptionally(t -> {
                    // taking the writer away below is what matters; its blocks are then unreachable
                    LOG.log(Level.WARNING, "Couldn't delete the old tree of " + r.oldCap.writer, t);
                    return false;
                })
                .thenCompose(x -> r.oldSigner.publicKeyHash.equals(owner) ?
                        Futures.of(true) :
                        writeSynchronizer.applyComplexUpdate(owner, signer,
                                (s, c) -> CryptreeNode.deAuthoriseSigner(owner, signer, r.oldSigner.publicKeyHash, network, s, c))
                                .thenApply(v -> true));
    }

    /** After a failed rotation, the new trees made so far are let go, as the login data never named them. */
    private CompletableFuture<Boolean> removeNewWriters(List<RotatedRoot> made) {
        PublicKeyHash owner = signer.publicKeyHash;
        return Futures.reduceAll(made, true,
                (b, r) -> writeSynchronizer.applyComplexUpdate(owner, signer,
                                (s, c) -> CryptreeNode.deAuthoriseSigner(owner, signer, r.newCap.writer, network, s, c))
                        .thenApply(v -> true)
                        .exceptionally(t -> {
                            LOG.log(Level.WARNING, "Couldn't remove the unused writer " + r.newCap.writer, t);
                            return false;
                        }),
                (a, b) -> a && b);
    }

    /** The peergos account's pki key is named on its identity, and only there means anything. */
    public static boolean keepsNamedKey(String username, String name, PublicKeyHash key, Set<PublicKeyHash> kept) {
        return kept.contains(key) || (username.equals("peergos") && name.equals("pki"));
    }

    /** A thief with our identity key could have given it writers of their own, which would let them keep writing in
     *  our space. Only the writers of our new roots, and our identity's own earlier keys, stay ours.
     */
    private CompletableFuture<Boolean> removeOtherWriters(Set<PublicKeyHash> keep) {
        PublicKeyHash owner = signer.publicKeyHash;
        return network.coreNode.getChain(username).thenCompose(chain -> {
            Set<PublicKeyHash> kept = new HashSet<>(keep);
            chain.forEach(link -> kept.add(link.owner));
            return writeSynchronizer.applyComplexUpdate(owner, signer, (s, c) -> {
                WriterData wd = s.get(signer).props.get();
                return wd.directOwnedKeys(owner, network.dhtClient, crypto.hasher)
                        .thenCompose(owned -> Futures.reduceAll(owned.stream()
                                        .filter(k -> ! kept.contains(k))
                                        .collect(Collectors.toList()), s,
                                (v, k) -> CryptreeNode.deAuthoriseSigner(owner, signer, k, network, v, c),
                                (a, b) -> b))
                        .thenCompose(v -> {
                            CommittedWriterData current = v.get(signer);
                            WriterData now = current.props.get();
                            WriterData named = now.retainNamedKeys((name, key) -> keepsNamedKey(username, name, key, kept));
                            if (named.equals(now))
                                return Futures.of(v);
                            return IpfsTransaction.call(owner, tid -> c.commit(owner, signer, named, current, tid), network.dhtClient);
                        });
            }).thenApply(x -> true);
        });
    }

    /** The thief read our social keypair and every friend link's from our home, so with them could read what contacts
     *  send us. Each is replaced, links keeping their ids, and their bundles signed again. What was sent to the old
     *  keys and not yet read is answered first, as it can't be read after.
     */
    private CompletableFuture<Boolean> replaceSocialKeys(String password,
                                                         Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                                         Consumer<String> progress) {
        progress.accept("Replacing your social keys");
        return processFollowRequests()
                .thenApply(x -> true)
                .exceptionally(t -> {
                    LOG.log(Level.WARNING, "Couldn't read what was sent to our old social keys", t);
                    return false;
                })
                .thenCompose(x -> getFriendLinkStore())
                .thenCompose(store -> Futures.combineAllInOrder(store.links.keySet().stream()
                        .map(id -> BoxingKeyPair.randomHybrid(crypto).thenApply(k -> new Pair<>(id, k)))
                        .collect(Collectors.toList())))
                .thenCompose(fresh -> changeFriendLinkStore(store -> store.withBoxers(fresh.stream()
                        .collect(Collectors.toMap(p -> p.left, p -> p.right)))))
                .thenCompose(x -> resignFriendLinks())
                // last, as it writes our WriterData by way of our login data, which this context won't see
                .thenCompose(x -> BoxingKeyPair.randomHybrid(crypto))
                .thenCompose(newBoxer -> replaceBoxer(password, mfa, newBoxer));
    }

    private CompletableFuture<Boolean> sendAgainAfterRotatingAllKeys(Consumer<String> progress) {
        progress.accept("Sending your shares and links again");
        return getUserRoot()
                .thenCompose(home -> writeSynchronizer.applyComplexUpdate(signer.publicKeyHash, home.signingPair(),
                        (s, c) -> reSendAllSharesRecursive(PathUtil.get(username), false, s, c)))
                .thenCompose(x -> renewSecretLinks())
                .thenCompose(x -> republish())
                .thenCompose(x -> requireRecoveryCopy(entryPoints.get(), signer, network, crypto))
                .thenCompose(x -> {
                    progress.accept("Sending your contacts your new keys");
                    return tellContactsOurNewKeys();
                });
    }

    /** Signed, so each contact takes our reply link's new keypair as their way back to us. A follower is sent our new
     *  sharing directory for them, which their client takes in place of the one that no longer resolves; anyone else
     *  an offer of the back-channel alone. Who hasn't been told yet is stored first, and told again at each login.
     */
    private CompletableFuture<Boolean> tellContactsOurNewKeys() {
        return currentContacts()
                .thenCompose(contacts -> changeFriendLinkStore(store -> store.withUntold(contacts)))
                .thenCompose(x -> tellUntoldContacts())
                .thenApply(untold -> untold == 0);
    }

    private CompletableFuture<Set<String>> currentContacts() {
        return getFollowing().thenCompose(following -> getFollowerNames().thenCompose(followers -> getBlocked().thenApply(blocked -> {
            Set<String> contacts = new TreeSet<>(following);
            contacts.addAll(followers);
            contacts.removeAll(blocked);
            contacts.remove(username);
            return contacts;
        })));
    }

    /** @return how many contacts are still to be told our new keys */
    private CompletableFuture<Integer> tellUntoldContacts() {
        return getFriendLinkStore().thenCompose(store -> {
            if (store.untold.isEmpty())
                return Futures.of(0);
            return currentContacts().thenCompose(contacts -> getSharingFolder().thenCompose(sharing -> getFollowerNames()
                    .thenCompose(followers -> Futures.reduceAll(new TreeSet<>(store.untold), 0,
                            (n, name) -> (contacts.contains(name) ? tellContactOurNewKeys(name, followers.contains(name), sharing) : Futures.of(true))
                                    .thenCompose(told -> told ?
                                            changeFriendLinkStore(s -> s.told(name)).thenApply(x -> n) :
                                            Futures.of(n + 1)),
                            (a, b) -> b))));
        });
    }

    private CompletableFuture<Boolean> tellContactOurNewKeys(String name, boolean follower, FileWrapper sharing) {
        return Futures.asyncExceptionally(() -> (follower ?
                        sharing.getChild(name, crypto.hasher, network)
                                .thenApply(dir -> dir.map(d -> new FollowRequest(
                                        Optional.of(new EntryPoint(d.getPointer().capability.readOnly(), username)),
                                        Optional.empty()))) :
                        Futures.of(Optional.<FollowRequest>empty()))
                        .thenCompose(req -> channelTo(name).thenCompose(channel ->
                                // over a legacy receiver the new reply key goes in an offer of its own
                                req.isPresent() && channel.linkId.isEmpty() ?
                                        sendSigned(channel, req.get()).thenCompose(sent -> sent ?
                                                sendSigned(channel, FollowRequest.backChannelOffer(username)) :
                                                Futures.of(false)) :
                                        sendSigned(channel, req.orElseGet(() -> FollowRequest.backChannelOffer(username))))),
                t -> {
                    LOG.log(Level.WARNING, "Couldn't send " + name + " our new keys", t);
                    return Futures.of(false);
                });
    }

    /** Every copy that decrypts counts, newest first: one a thief wrote can add an entry point but not hide ours. */
    /** Any recovery copy may be a thief's, so entries that lead nowhere are dropped rather than left to stop the login,
     *  and after a theft so is every entry into another's space, which can't be rotated out of a thief's reach. */
    private static CompletableFuture<UserStaticData.EntryPoints> resolvableEntries(UserStaticData.EntryPoints restored,
                                                                                 String username,
                                                                                 PublicKeyHash owner,
                                                                                 boolean passwordStolen,
                                                                                 NetworkAccess network) {
        // a root of ours whose writer was taken away, as after an earlier full recovery, is an old tree
        return WriterData.getWriterData(owner, owner, network.mutable, network.dhtClient)
                .thenCompose(wd -> wd.props.get().directOwnedKeys(owner, network.dhtClient, network.hasher))
                .thenCompose(owned -> {
                    List<CompletableFuture<Optional<EntryPoint>>> checked = restored.entries.stream()
                            .filter(e -> ! passwordStolen || e.ownerName.equals(username))
                            .filter(e -> ! e.ownerName.equals(username) || e.pointer.writer.equals(owner) || owned.contains(e.pointer.writer))
                            .map(e -> NetworkAccess.getLatestEntryPoint(e, network)
                                    .thenApply(r -> Optional.of(e))
                                    .exceptionally(t -> Optional.empty()))
                            .collect(Collectors.toList());
                    return Futures.combineAllInOrder(checked).thenApply(all -> restored.withEntries(all.stream()
                            .filter(Optional::isPresent)
                            .map(Optional::get)
                            .collect(Collectors.toList())));
                });
    }

    private static CompletableFuture<UserStaticData.EntryPoints> restoreEntryPoints(List<RecoveryCopy> copies, BoxingKeyPair recovery) {
        List<CompletableFuture<Optional<UserStaticData.EntryPoints>>> decrypted = copies.stream()
                // a copy for another recovery key, or a thief's, fails before any future exists
                .map(c -> Futures.asyncExceptionally(() -> c.decrypt(recovery).thenApply(Optional::of),
                        t -> Futures.of(Optional.<UserStaticData.EntryPoints>empty())))
                .collect(Collectors.toList());
        return Futures.combineAllInOrder(decrypted).thenApply(all -> {
            List<UserStaticData.EntryPoints> valid = all.stream()
                    .filter(Optional::isPresent)
                    .map(Optional::get)
                    .collect(Collectors.toList());
            if (valid.isEmpty())
                throw new IllegalStateException("No recovery copy of your login data could be decrypted");
            List<EntryPoint> entries = new ArrayList<>();
            for (UserStaticData.EntryPoints e : valid)
                for (EntryPoint entry : e.entries)
                    if (! entries.contains(entry))
                        entries.add(entry);
            UserStaticData.EntryPoints newest = valid.stream()
                    .filter(e -> e.boxer.isPresent())
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("No social keypair in the recovery copies"));
            return newest.withEntries(entries);
        });
    }

    private static CompletableFuture<Boolean> rotate(String username,
                                                     PublicKeyHash owner,
                                                     SigningKeyPair next,
                                                     UserStaticData.EntryPoints restored,
                                                     RecoveryKey nextRecovery,
                                                     String newPassword,
                                                     NetworkAccess network,
                                                     Crypto crypto,
                                                     Consumer<String> progress) {
        return network.identityRouting.status(owner).thenCompose(status -> network.identityRouting.records(owner)
                .thenCompose(records -> IdentityKeys.rotated(owner, records, crypto.hasher))
                .thenCompose(rotated -> rotated.isPresent() ?
                        Futures.of(rotated) :
                        network.dhtClient.getInlineSigningKey(owner, owner))
                .thenCompose(current -> IdentityRotation.build(current.get(), next,
                        Collections.singletonList(status.server.orElseThrow(() -> new IllegalStateException("Your server doesn't run the routing log"))),
                        nextRecovery.nextIdentity.publicSigningKey, crypto.hasher))
                .thenCompose(rotation -> BoxingKeyPair.randomHybrid(crypto)
                        .thenCompose(nextKeypair -> {
                            UserStaticData.EntryPoints entries = restored.withIdentity(Optional.of(next));
                            return RecoveryCopy.build(entries, nextKeypair.publicBoxingKey, crypto)
                                    .thenCompose(copy -> {
                                        progress.accept("Rotating your identity");
                                        return network.identityRouting.recover(owner, rotation,
                                                RecoveryCopy.WrappedKey.wrap(nextKeypair, nextRecovery.wrapKey), copy);
                                    })
                                    .thenCompose(x -> {
                                        if (network.dhtClient.identityKeys() instanceof IdentityKeys.Verifying)
                                            ((IdentityKeys.Verifying) network.dhtClient.identityKeys()).invalidate(owner);
                                        progress.accept("Setting your new password");
                                        return setRecoveredLogin(username, owner, next, entries, newPassword, network, crypto);
                                    });
                        })));
    }

    /** As a password change does, but signed by the identity's new key. */
    private static CompletableFuture<Boolean> setRecoveredLogin(String username,
                                                                PublicKeyHash owner,
                                                                SigningKeyPair identity,
                                                                UserStaticData.EntryPoints entries,
                                                                String newPassword,
                                                                NetworkAccess network,
                                                                Crypto crypto) {
        SigningPrivateKeyAndPublicHash signer = new SigningPrivateKeyAndPublicHash(owner, identity.secretSigningKey);
        return WriterData.getWriterData(owner, owner, network.mutable, network.dhtClient).thenCompose(cwd -> {
            SecretGenerationAlgorithm alg = cwd.props.get().generationAlgorithm
                    .orElseThrow(() -> new IllegalStateException("No login algorithm specified in user data!"));
            SecretGenerationAlgorithm newAlgorithm = SecretGenerationAlgorithm.withNewSalt(alg, crypto.random).withoutBoxerOrIdentity();
            return UserUtil.generateUser(username, newPassword, crypto, newAlgorithm).thenCompose(login -> {
                UserStaticData staticData = new UserStaticData(entries, login.getRoot());
                WriterData newIdBlock = cwd.props.get().withAlgorithm(newAlgorithm);
                byte[] rawBlock = newIdBlock.serialize();
                return crypto.hasher.sha256(rawBlock)
                        .thenCompose(blockHash -> signer.secret.signMessage(blockHash, SigningDomain.BLOCK)
                                .thenCompose(signedBlock -> {
                                    OpLog.BlockWrite blockWrite = new OpLog.BlockWrite(owner, signedBlock, rawBlock, false, Optional.empty());
                                    MaybeMultihash newHash = MaybeMultihash.of(new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, blockHash));
                                    PointerUpdate cas = new PointerUpdate(cwd.hash, newHash, PointerUpdate.increment(cwd.sequence));
                                    return signer.secret.signMessage(cas.serialize(), SigningDomain.POINTER)
                                            .thenCompose(signedCas -> network.account.setLoginData(
                                                    new LoginData(username, staticData, login.getUser().publicSigningKey,
                                                            Optional.of(new Pair<>(blockWrite, new OpLog.PointerWrite(owner, signedCas)))),
                                                    signer, false));
                                }))
                        .thenApply(b -> {
                            if (! b)
                                throw new IllegalStateException("Couldn't set the new password");
                            return true;
                        });
            });
        });
    }

    @JsMethod
    public CompletableFuture<List<ServerMessage>> getNewMessages() {
        //get all messages not dismissed
        return authoriser.withSignedRequest(Constants.SERVER_MESSAGE_URL + "retrieve", auth -> network.serverMessager.getMessages(username, auth));
    }

    @JsMethod
    public CompletableFuture<List<ServerConversation>> getServerConversations() {
        if (this.username == null) {
            return Futures.of(Collections.emptyList());
        }
        return authoriser.withSignedRequest(Constants.SERVER_MESSAGE_URL + "retrieve", auth -> network.serverMessager.getMessages(username, auth)).thenApply(ServerConversation::combine);
    }

    @JsMethod
    public CompletableFuture<Boolean> dismissMessage(ServerMessage message) {
        ServerMessage dismiss = new ServerMessage(message.id, ServerMessage.Type.Dismiss, System.currentTimeMillis(), "", Optional.empty(), true);
        return network.serverMessager.sendMessage(username, dismiss, signer.secret);
    }

    @JsMethod
    public CompletableFuture<Boolean> sendReply(ServerMessage prior, String message) {
        ServerMessage msg = new ServerMessage(prior.id, ServerMessage.Type.FromUser, System.currentTimeMillis(), message, Optional.of(prior.id), true);
        return network.serverMessager.sendMessage(username, msg, signer.secret);
    }

    @JsMethod
    public CompletableFuture<Boolean> sendFeedback(String message) {
        ServerMessage msg = ServerMessage.buildUserMessage(message);
        return network.serverMessager.sendMessage(username, msg, signer.secret);
    }

    public static <V> CompletableFuture<V> time(Supplier<CompletableFuture<V>> f, String name) {
        long t0 = System.currentTimeMillis();
        return f.get().thenApply(x -> {
            long t1 = System.currentTimeMillis();
            LOG.log(Level.INFO, name + " took " + (t1 - t0) + "ms");
            return x;
        });
    }
}
