package peergos.server.corenode;

import peergos.server.*;
import peergos.server.storage.admin.*;
import peergos.server.util.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.auth.*;
import peergos.shared.util.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.logging.*;

public class SignUpFilter implements CoreNode {
    private static final Logger LOG = Logging.LOG();

    public final CoreNode target;
    private final QuotaAdmin quotaStore;
    private final Multihash ourNodeId;
    private final HttpSpaceUsage space;
    private final ContentAddressedStorage dht;
    private final Hasher hasher;
    private final DifficultyGenerator startPaidRateLimiter;
    private final DifficultyGenerator startPaidMirrorRateLimiter;
    private final int maxPaidSignupsPerDay;
    private final boolean isPki;
    private static final int MAX_PENDING_COMPLETIONS = 100;
    private static final int COMPLETION_RETRIES = 3;
    private static final long COMPLETION_RETRY_MILLIS = 3_000;
    private final Semaphore pendingCompletions = new Semaphore(MAX_PENDING_COMPLETIONS);
    private final Set<String> completing = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService completionScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "paid-completions");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService completionFinisher = Threads.newBoundedPool(MAX_PENDING_COMPLETIONS, "paid-completion-finish-");

    public SignUpFilter(CoreNode target,
                        QuotaAdmin quotaStore,
                        Multihash ourNodeId,
                        HttpSpaceUsage space,
                        ContentAddressedStorage dht,
                        Hasher hasher,
                        int maxPaidSignupsPerDay,
                        boolean isPki) {
        this.target = target;
        this.quotaStore = quotaStore;
        this.ourNodeId = ourNodeId;
        this.space = space;
        this.dht = dht;
        this.hasher = hasher;
        this.maxPaidSignupsPerDay = maxPaidSignupsPerDay;
        startPaidRateLimiter = new DifficultyGenerator(System.currentTimeMillis(), maxPaidSignupsPerDay);
        startPaidMirrorRateLimiter = new DifficultyGenerator(System.currentTimeMillis(), maxPaidSignupsPerDay);
        this.isPki = isPki;
    }

    @Override
    public CompletableFuture<Optional<RequiredDifficulty>> signup(String username,
                                                                  UserPublicKeyLink chain,
                                                                  OpLog setupOperations,
                                                                  ProofOfWork proof,
                                                                  String token) {
        if (! forUs(Arrays.asList(chain)))
            return target.signup(username, chain, setupOperations, proof, token);
        checkUsername(username);

        if (quotaStore.allowSignupOrUpdate(username, token)) {
            return target.signup(username, chain, setupOperations, proof, token).thenApply(res -> {
                if (res.isEmpty())
                    quotaStore.consumeToken(username, token);
                return res;
            });
        }
        if (! token.isEmpty())
            return Futures.errored(new IllegalStateException("Invalid signup token."));

        return Futures.errored(new IllegalStateException("This server is not currently accepting new sign ups. Please try again later"));
    }

    @Override
    public CompletableFuture<Either<PaymentProperties, RequiredDifficulty>> startPaidSignup(String username,
                                                                                            UserPublicKeyLink chain,
                                                                                            ProofOfWork proof) {
        if (isPki)
            return target.startPaidSignup(username, chain, proof);
        if (maxPaidSignupsPerDay == 0)
            return Futures.of(Either.b(new RequiredDifficulty(ProofOfWork.MAX_DIFFICULTY)));
        checkUsername(username);
        // Apply rate limiting based on IP, failures, etc.
        // Check proof of work is sufficient, unless it is a password change
        byte[] hash = hasher.sha256(ArrayOps.concat(proof.prefix, new CborObject.CborList(Arrays.asList(chain)).serialize())).join();
        startPaidRateLimiter.updateTime(System.currentTimeMillis());
        int requiredDifficulty = startPaidRateLimiter.currentDifficulty();
        if (! ProofOfWork.satisfiesDifficulty(requiredDifficulty, hash)) {
            LOG.log(Level.INFO, "Rejected start paid signup request with insufficient proof of work for difficulty: " +
                    requiredDifficulty + " and username " + username);
            return Futures.of(Either.b(new RequiredDifficulty(requiredDifficulty)));
        }

        //  reserve username, then create user and get payment url
        return target.startPaidSignup(username, chain, proof)
                .thenApply(res -> {
                    if (res.isA()) {
                        startPaidRateLimiter.addEvent();
                        return Either.a(quotaStore.createPaidUser(username, Optional.of(chain.owner)));
                    }
                    return res;
                });
    }

    @Override
    public CompletableFuture<PaymentProperties> completePaidSignup(String username,
                                                                   UserPublicKeyLink chain,
                                                                   OpLog setupOperations,
                                                                   byte[] signedSpaceRequest,
                                                                   ProofOfWork proof) {
        if (isPki)
            return target.completePaidSignup(username, chain, setupOperations, signedSpaceRequest, proof);
        checkUsername(username);
        if (! chain.claim.username.equals(username))
            return Futures.errored(new IllegalStateException("Username different from that in claim!"));
        if (! target.getChain(username).join().isEmpty())
            return Futures.errored(new IllegalStateException("User already exists!"));
        QuotaAdmin.parseQuotaRequest(username, chain.owner, signedSpaceRequest, dht);
        // take payment, and if successful, finalise account creation
        quotaStore.getQuota(username); // This will throw if the user doesn't exist in quota store
        return queueCompletion(username,
                () -> quotaStore.requestQuota(username, chain.owner, signedSpaceRequest, 0, true).join(),
                (result, quota) -> {
                    LOG.info("Paid signup: quota=" + quota + ", username=" + username);
                    if (quota >= result.desiredQuota && quota > 1024 * 1024) {// 1 MiB is the deletion quota
                        LOG.info("Successful Paid signup!");
                        AggregatedMetrics.PAID_SIGNUP_SUCCESS.inc();
                        return target.completePaidSignup(username, chain, setupOperations, signedSpaceRequest, proof).join();
                    } else if (result.hasError()) {
                        LOG.info("Payment error during Paid signup! username=" + username);
                        // payment failed, set desired quota to 0 to prevent future payment attempts
                        quotaStore.removeDesiredQuota(username);
                    }
                    return result;
                });
    }

    @Override
    public CompletableFuture<Boolean> startMirror(String username, BatWithId mirrorBat, byte[] auth, ProofOfWork proof) {
        long quota = quotaStore.getQuota(username);
        if (quota <= 1024*1024)
            throw new IllegalStateException("Not enough space quota!");
        return target.startMirror(username, mirrorBat, auth, proof);
    }

    @Override
    public CompletableFuture<Either<PaymentProperties, RequiredDifficulty>> startPaidMirror(String username,
                                                                                            byte[] auth,
                                                                                            ProofOfWork proof) {
        if (maxPaidSignupsPerDay == 0)
            return Futures.of(Either.b(new RequiredDifficulty(ProofOfWork.MAX_DIFFICULTY)));

        // Apply rate limiting based on IP, failures, etc.
        // Check proof of work is sufficient, unless it is a password change
        byte[] data = username.getBytes(StandardCharsets.UTF_8);
        byte[] hash = hasher.sha256(ArrayOps.concat(proof.prefix, data)).join();
        startPaidMirrorRateLimiter.updateTime(System.currentTimeMillis());
        int requiredDifficulty = startPaidMirrorRateLimiter.currentDifficulty();
        if (! ProofOfWork.satisfiesDifficulty(requiredDifficulty, hash)) {
            LOG.log(Level.INFO, "Rejected start paid mirror request with insufficient proof of work for difficulty: " +
                    requiredDifficulty + " and username " + username);
            return Futures.of(Either.b(new RequiredDifficulty(requiredDifficulty)));
        }

        // check auth signature
        target.startPaidMirror(username, auth, proof).join();
        startPaidMirrorRateLimiter.addEvent();

        // create user and get payment url
        return Futures.of(Either.a(quotaStore.createPaidUser(username, Optional.empty())));
    }

    @Override
    public CompletableFuture<PaymentProperties> completePaidMirror(String username,
                                                                   BatWithId mirrorBat,
                                                                   byte[] signedSpaceRequest,
                                                                   ProofOfWork proof) {
        // take payment, and if successful, finalise account creation
        PublicKeyHash owner = target.getPublicKeyHash(username).join()
                .orElseThrow(() -> new IllegalStateException("Unknown user " + username));
        QuotaAdmin.parseQuotaRequest(username, owner, signedSpaceRequest, dht);
        quotaStore.getQuota(username); // This will throw if the user doesn't exist in quota store
        return queueCompletion(username,
                () -> quotaStore.requestQuota(username, owner, signedSpaceRequest, 0, false).join(),
                (result, quota) -> {
                    LOG.info("Paid mirror: quota=" + quota + ", username=" + username);
                    if (quota >= result.desiredQuota && quota > 1024 * 1024) {// 1 MiB is the deletion quota
                        LOG.info("Successful Paid mirror!");
                        AggregatedMetrics.PAID_MIRROR_SUCCESS.inc();

                        // start mirror
                        target.completePaidMirror(username, mirrorBat, signedSpaceRequest, proof).join();
                    } else if (result.hasError()) {
                        LOG.info("Payment error during Paid mirror! username=" + username);
                        // payment failed, set desired quota to 0 to prevent future payment attempts
                        quotaStore.removeDesiredQuota(username);
                    }
                    return result;
                });
    }

    /** Completing a payment can wait up to 9s for a card to show up. Waiting on an api handler let a few requests a
     *  second hold all of them, as they share one bounded pool, so completions are queued instead, each retried on a
     *  single thread without blocking it, and replied to when done. The client sees the same response as before.
     */
    private CompletableFuture<PaymentProperties> queueCompletion(String username,
                                                                 Supplier<PaymentProperties> requestQuota,
                                                                 BiFunction<PaymentProperties, Long, PaymentProperties> finish) {
        if (! completing.add(username))
            return Futures.errored(new IllegalStateException("A payment for " + username + " is already being completed"));
        if (! pendingCompletions.tryAcquire()) {
            completing.remove(username);
            return Futures.errored(new IllegalStateException("The server is busy, please try again shortly"));
        }
        CompletableFuture<PaymentProperties> res = new CompletableFuture<>();
        res.whenComplete((r, t) -> {
            completing.remove(username);
            pendingCompletions.release();
        });
        try {
            completionScheduler.execute(() -> attemptCompletion(username, requestQuota, finish, 0, res));
        } catch (RejectedExecutionException e) {
            res.completeExceptionally(e);
        }
        return res;
    }

    private void attemptCompletion(String username,
                                   Supplier<PaymentProperties> requestQuota,
                                   BiFunction<PaymentProperties, Long, PaymentProperties> finish,
                                   int retries,
                                   CompletableFuture<PaymentProperties> res) {
        try {
            PaymentProperties result = requestQuota.get();
            long quota = quotaStore.getQuota(username);
            if (quota == 0 && ! result.hasError() && retries < COMPLETION_RETRIES) {// try again if no card showed up yet
                LOG.info("Paid completion for " + username + ": no cards available, retrying in 3s...");
                completionScheduler.schedule(() -> attemptCompletion(username, requestQuota, finish, retries + 1, res),
                        COMPLETION_RETRY_MILLIS, TimeUnit.MILLISECONDS);
                return;
            }
            // finishing writes the new user's data and waits for the pki, so it doesn't hold up the queue
            completionFinisher.execute(() -> {
                try {
                    res.complete(finish.apply(result, quota));
                } catch (Throwable t) {
                    res.completeExceptionally(t instanceof CompletionException && t.getCause() != null ? t.getCause() : t);
                }
            });
        } catch (Throwable t) {
            res.completeExceptionally(t instanceof CompletionException && t.getCause() != null ? t.getCause() : t);
        }
    }

    @Override
    public CompletableFuture<List<UserSnapshot>> getSnapshots(String prefix, BatWithId instanceBat, LocalDateTime lastLinkCountsUpdate) {
        return target.getSnapshots(prefix, instanceBat, lastLinkCountsUpdate);
    }

    @Override
    public CompletableFuture<List<UserPublicKeyLink>> getChain(String username) {
        return target.getChain(username);
    }

    @Override
    public CompletableFuture<Optional<RequiredDifficulty>> updateChain(String username,
                                                                       List<UserPublicKeyLink> chain,
                                                                       ProofOfWork proof,
                                                                       String token) {
        if (chain.isEmpty() || ! forUs(chain) || ! target.getChain(username).join().isEmpty())
            return target.updateChain(username, chain, proof, token);

        // a new username with us as storage provider is a signup
        checkUsername(username);
        if (! quotaStore.allowSignupOrUpdate(username, token)) {
            if (! token.isEmpty())
                return Futures.errored(new IllegalStateException("Invalid signup token."));
            return Futures.errored(new IllegalStateException("This server is not currently accepting new sign ups. Please try again later"));
        }
        return target.updateChain(username, chain, proof, token).thenApply(res -> {
            if (res.isEmpty())
                quotaStore.consumeToken(username, token);
            return res;
        });
    }

    /** Before a new username reaches the quota store */
    private static void checkUsername(String username) {
        if (! UsernameValidator.isValidUsername(username))
            throw new IllegalStateException("Invalid username");
    }

    private boolean forUs(List<UserPublicKeyLink> chain) {
        Multihash us = ourNodeId.bareMultihash();
        return chain.get(chain.size() - 1).claim.storageProviders.stream()
                .anyMatch(h -> h.bareMultihash().equals(us));
    }

    @Override
    public CompletableFuture<String> getUsername(PublicKeyHash key) {
        return target.getUsername(key);
    }

    @Override
    public CompletableFuture<List<String>> getUsernames(String prefix) {
        return target.getUsernames(prefix);
    }

    @Override
    public CompletableFuture<UserSnapshot> migrateUser(String username,
                                                       List<UserPublicKeyLink> newChain,
                                                       Multihash currentStorageId,
                                                       Optional<BatWithId> mirrorBat,
                                                       LocalDateTime linkCountsAfter,
                                                       long currentUsage,
                                                       boolean commitToPki) {
        if (forUs(newChain)) {
            checkUsername(username);
            if (! quotaStore.allowSignupOrUpdate(username, ""))
                throw new IllegalStateException("This server is not currently accepting new user migrations.");
            PublicKeyHash owner = newChain.get(newChain.size() - 1).owner;

            // check we have enough local quota to mirror all user's data
            long localQuota = quotaStore.getQuota(username);
            if (localQuota < currentUsage)
                throw new IllegalStateException("Not enough space for user to migrate user to this server!");
        }

        return target.migrateUser(username, newChain, currentStorageId, mirrorBat, linkCountsAfter, currentUsage, commitToPki);
    }

    @Override
    public CompletableFuture<Optional<Multihash>> getNextServerId(Multihash serverId) {
        return target.getNextServerId(serverId);
    }

    @Override
    public CompletableFuture<List<Multihash>> getStorageProviders(PublicKeyHash owner) {
        return target.getStorageProviders(owner);
    }

    @Override
    public CompletableFuture<Optional<Multihash>> getHomeServer(String username) {
        return target.getHomeServer(username);
    }

    @Override
    public CompletableFuture<Optional<PublicKeyHash>> getPublicKeyHash(String username) {
        return target.getPublicKeyHash(username);
    }

    @Override
    public void close() throws IOException {
        completionScheduler.shutdownNow();
        completionFinisher.shutdownNow();
        target.close();
    }
}
