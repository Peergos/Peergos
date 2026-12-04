package peergos.shared.user;

import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.io.ipfs.*;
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

    private final String username;
    private final SigningPrivateKeyAndPublicHash identity;
    private final NetworkAccess network;
    private final Crypto crypto;
    private CompletableFuture<Optional<AuthKey>> key = null;
    // what key came to, once it has: a future can't be joined in the browser, even once it is done
    private Optional<AuthKey> settled = null;
    private long lastFailedRegistration = 0;
    // e.g. quota and payment properties checked again by a payment server, which can't check an auth key
    private final Set<String> identityOnlyPaths = new HashSet<>();
    // the key each path last refused as unknown, e.g. after a revocation
    private final Map<String, AuthKey> unknownTo = new HashMap<>();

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

    private synchronized boolean useKey(String path) {
        return ! identityOnlyPaths.contains(path);
    }

    private synchronized void refuseKey(String path) {
        identityOnlyPaths.add(path);
    }

    /** A server other than the home server, e.g. for admin calls, doesn't know any of our keys, so stop trying once
     *  a second key is unknown to it
     */
    private synchronized void unknownKey(String path, AuthKey k) {
        AuthKey previous = unknownTo.put(path, k);
        if (previous != null && previous != k)
            identityOnlyPaths.add(path);
    }

    private <V> CompletableFuture<V> call(String path,
                                          Function<byte[], CompletableFuture<V>> request,
                                          Supplier<CompletableFuture<byte[]>> identityAuth) {
        Supplier<CompletableFuture<V>> withIdentity = () -> identityAuth.get().thenCompose(request);
        if (! useKey(path))
            return withIdentity.get();
        return getKey().thenCompose(k -> {
            if (k.isEmpty())
                return withIdentity.get();
            return Futures.asyncExceptionally(
                    () -> k.get().sign(identity.publicKeyHash, path, crypto.hasher).thenCompose(request),
                    t -> {
                        if (isUnknownKey(t)) {
                            unknownKey(path, k.get());
                            forget(k.get());
                        } else
                            refuseKey(path);
                        return withIdentity.get();
                    });
        });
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
