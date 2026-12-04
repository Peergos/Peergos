package peergos.shared.user;

import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.logging.*;

/** Authorises a user's time-limited reads with an auth key registered with their home server, which costs one
 *  identity signature per session rather than one per request. Falls back to the identity's signature, which
 *  works for an Ed25519 identity, while there is no key or for a path that refuses it.
 */
public class RequestAuthoriser {
    private static final Logger LOG = Logger.getGlobal();
    private static final long LIFETIME_MILLIS = AuthKey.MAX_LIFETIME_MILLIS - 3600_000L;
    private static final long RENEW_WITHIN_MILLIS = 24 * 3600_000L;
    private static final long RETRY_REGISTRATION_MILLIS = 10 * 60_000L;
    private static final long RETRY_REFUSED_MILLIS = 3600_000L;

    private final String username;
    private final SigningPrivateKeyAndPublicHash identity;
    private final NetworkAccess network;
    private final Crypto crypto;
    private CompletableFuture<Optional<AuthKey>> key = null;
    // what key came to, once it has: a future can't be joined in the browser, even once it is done
    private Optional<AuthKey> settled = null;
    private long lastFailedRegistration = 0;
    // until when each path refused a key, e.g. quota and payment properties checked again by a payment server
    private final Map<String, Long> refusedUntil = new HashMap<>();
    // the key each path didn't know, as a server other than our home doesn't
    private final Map<String, AuthKey> unknownTo = new HashMap<>();
    // the key that last worked for each path
    private final Map<String, AuthKey> workedFor = new HashMap<>();

    public RequestAuthoriser(String username, SigningPrivateKeyAndPublicHash identity, NetworkAccess network, Crypto crypto) {
        this.username = username;
        this.identity = identity;
        this.network = network;
        this.crypto = crypto;
    }

    /** Make a request whose verifier takes a TimeLimitedClient.SignedRequest for path */
    public <V> CompletableFuture<V> withSignedRequest(String path, Function<byte[], CompletableFuture<V>> request) {
        return call(path, request, () -> new TimeLimitedClient.SignedRequest(path, System.currentTimeMillis()).sign(identity.secret));
    }

    /** Make a request whose verifier takes an identity's signed time, bound to no path */
    public <V> CompletableFuture<V> withSignedTime(String path, Function<byte[], CompletableFuture<V>> request) {
        return call(path, request, () -> TimeLimitedClient.signNow(identity.secret));
    }

    private synchronized boolean useKey(String path, AuthKey k) {
        Long until = refusedUntil.get(path);
        return (until == null || System.currentTimeMillis() > until) && unknownTo.get(path) != k;
    }

    private synchronized void refuseKey(String path) {
        refusedUntil.put(path, System.currentTimeMillis() + RETRY_REFUSED_MILLIS);
    }

    private synchronized void worked(String path, AuthKey k) {
        workedFor.put(path, k);
        refusedUntil.remove(path);
    }

    /** A key that worked for a path, which now doesn't know it, was dropped by our home server, e.g. as one of too
     *  many, so we register another. One that never worked for it is unknown to a server other than our home, e.g. for
     *  admin calls, which knows none of our keys, so the path doesn't try it again, but our home keeps it.
     */
    private synchronized void unknownKey(String path, AuthKey k) {
        if (workedFor.get(path) == k)
            forget(k);
        else
            unknownTo.put(path, k);
    }

    private <V> CompletableFuture<V> call(String path,
                                          Function<byte[], CompletableFuture<V>> request,
                                          Supplier<CompletableFuture<byte[]>> identityAuth) {
        Supplier<CompletableFuture<V>> withIdentity = () -> identityAuth.get().thenCompose(request);
        return getKey().thenCompose(k -> {
            if (k.isEmpty() || ! useKey(path, k.get()))
                return withIdentity.get();
            return Futures.asyncExceptionally(
                    () -> k.get().sign(identity.publicKeyHash, path, crypto.hasher).thenCompose(request)
                            .thenApply(res -> {
                                worked(path, k.get());
                                return res;
                            }),
                    t -> {
                        // nothing was refused, and an identity's signature, slow for SLH-DSA, wouldn't get through either
                        if (isUnreachable(t))
                            return Futures.errored(t);
                        if (isUnknownKey(t)) {
                            unknownKey(path, k.get());
                            return withIdentity.get();
                        }
                        // a refusal, if the identity is taken where the key wasn't
                        return withIdentity.get().thenApply(res -> {
                            refuseKey(path);
                            return res;
                        });
                    });
        });
    }

    private static boolean isUnreachable(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            String text = c.toString();
            if (RetryStorage.isOffline(c) || text.contains("Network timeout") || text.contains("timed out")
                    || text.contains("Connection reset") || text.contains("RateLimitException")
                    || text.contains("TooManyRequestsException"))
                return true;
        }
        return false;
    }

    private static boolean isUnknownKey(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause())
            if (c.getMessage() != null && c.getMessage().contains(AuthKey.UNKNOWN))
                return true;
        return false;
    }

    private synchronized void forget(AuthKey k) {
        if (settled != null && settled.equals(Optional.of(k))) {
            key = null;
            settled = null;
        }
    }

    /** All our keys were revoked, this session's included, so the next request registers another */
    public synchronized void revoked() {
        key = null;
        settled = null;
        unknownTo.clear();
        workedFor.clear();
    }

    private synchronized void settle(CompletableFuture<Optional<AuthKey>> registration, Optional<AuthKey> k) {
        if (key == registration)
            settled = k;
    }

    private synchronized CompletableFuture<Optional<AuthKey>> getKey() {
        if (key != null && settled != null) {
            if (settled.isPresent() && settled.get().expiresWithin(RENEW_WITHIN_MILLIS))
                key = null;
            else if (settled.isEmpty() && System.currentTimeMillis() - lastFailedRegistration > RETRY_REGISTRATION_MILLIS)
                key = null;
        }
        if (key == null) {
            settled = null;
            CompletableFuture<Optional<AuthKey>> registration = register();
            key = registration;
            registration.thenAccept(k -> settle(registration, k));
        }
        return key;
    }

    /** A key whose registration is signed before its account exists, e.g. alongside a signup's other identity
     *  signatures, rather than after it at the login that uses it */
    public static final class Prepared {
        public final AuthKey key;
        public final CompletableFuture<byte[]> registration;

        private Prepared(AuthKey key, CompletableFuture<byte[]> registration) {
            this.key = key;
            this.registration = registration;
        }
    }

    public static Prepared prepare(SigningPrivateKeyAndPublicHash identity, CompletableFuture<? extends Multihash> home, Crypto crypto) {
        AuthKey k = AuthKey.random(crypto.random, System.currentTimeMillis() + LIFETIME_MILLIS);
        return new Prepared(k, home.thenCompose(server -> k.register(identity.publicKeyHash, server, identity.secret)));
    }

    /** Register a prepared key, or another if it's refused, e.g. as stale after a slow paid signup */
    public synchronized void usePrepared(Prepared p) {
        if (key != null)
            return;
        CompletableFuture<Optional<AuthKey>> registration = Futures.asyncExceptionally(
                () -> p.registration
                        .thenCompose(signed -> network.account.registerAuthKey(username, signed))
                        .thenApply(done -> {
                            if (! done)
                                throw new IllegalStateException("Auth key refused");
                            return Optional.of(p.key);
                        }),
                t -> register());
        key = registration;
        registration.thenAccept(k -> settle(registration, k));
    }

    private CompletableFuture<Optional<AuthKey>> register() {
        AuthKey k = AuthKey.random(crypto.random, System.currentTimeMillis() + LIFETIME_MILLIS);
        return Futures.asyncExceptionally(() -> network.coreNode.getHomeServer(username)
                        .thenCompose(home -> k.register(identity.publicKeyHash,
                                home.orElseThrow(() -> new IllegalStateException("No home server for " + username)),
                                identity.secret))
                        .thenCompose(signed -> network.account.registerAuthKey(username, signed))
                        .thenApply(done -> {
                            if (! done)
                                throw new IllegalStateException("Auth key refused");
                            return Optional.of(k);
                        }),
                t -> {
                    LOG.log(Level.INFO, "Couldn't register an auth key: " + t.getMessage());
                    synchronized (this) {
                        lastFailedRegistration = System.currentTimeMillis();
                    }
                    return Futures.of(Optional.empty());
                });
    }

    /** Whether our home server holds an auth key of ours. The releases that take them are those that take
     *  signatures too big for a url, as an SLH-DSA identity's are, in request bodies. */
    public CompletableFuture<Boolean> homeAcceptsAuthKeys() {
        return getKey().thenApply(Optional::isPresent);
    }

    /** Stop this session's key working, as at logout */
    public CompletableFuture<Boolean> revoke() {
        CompletableFuture<Optional<AuthKey>> current;
        synchronized (this) {
            current = key;
            key = Futures.of(Optional.empty());
            settled = Optional.empty();
            lastFailedRegistration = Long.MAX_VALUE / 2;
        }
        if (current == null)
            return Futures.of(true);
        return current.thenCompose(k -> k.isEmpty() ?
                Futures.of(true) :
                k.get().sign(identity.publicKeyHash, Account.REVOKE_AUTH_KEY_PATH, Account.revokeAuthKeyParams(k.get().id), crypto.hasher)
                        .thenCompose(auth -> network.account.revokeAuthKey(username, k.get().id, auth)));
    }
}
