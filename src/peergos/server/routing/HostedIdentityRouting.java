package peergos.server.routing;

import peergos.server.login.*;
import peergos.server.storage.admin.*;
import peergos.server.util.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.login.*;
import peergos.shared.login.mfa.*;
import peergos.shared.user.*;
import peergos.shared.routing.*;
import peergos.shared.storage.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.logging.*;
import java.util.stream.*;

/** The routing log for the users hosted here, and the recovery data that lets one of them take their account back
 *  with their recovery key alone. An inception is admitted only from the current identity key of a user with quota
 *  here, since the server owes proof of work for each one.
 */
public class HostedIdentityRouting implements IdentityRouting {
    private static final Logger LOG = Logging.LOG();
    public static final int MAX_COPIES_PER_DAY = 20, MAX_COPIES = 1_000;
    /** An honest copy, of a few entry points, is under 10 KiB. */
    public static final int MAX_COPY_BYTES = 64 * 1024;
    private static final long OFFER_TIMEOUT_SECONDS = 10;
    /** Lookups on other servers, which anyone can ask for, so they aren't a way to make this server call others. */
    public static final RateLimits.Rate REMOTE_LOOKUPS = new RateLimits.Rate(120, 500);
    private final RateLimits.TokenBuckets<String> remoteLookups = new RateLimits.TokenBuckets<>(REMOTE_LOOKUPS, System::currentTimeMillis);
    /** Requests, which anyone can make, that may wait at once on other servers for an identity's signatures. */
    public static final int MAX_WAITING_ON_PROVIDERS = 16;
    private final Semaphore waitingOnProviders = new Semaphore(MAX_WAITING_ON_PROVIDERS);

    private final CoreNode core;
    private final QuotaAdmin quotas;
    private final JdbcAccount account;
    private volatile Optional<ServerRouting> routing = Optional.empty();
    private volatile RoutingLookup lookup;
    private volatile Function<Multihash, RoutingPeer> dial;
    private volatile Optional<Hints> hints = Optional.empty();

    private final ContentAddressedStorage storage;
    private final List<Cid> ourIds;
    private final Function<Multihash, CoreNode> remoteCore;

    public HostedIdentityRouting(CoreNode core,
                                 QuotaAdmin quotas,
                                 JdbcAccount account,
                                 ContentAddressedStorage storage,
                                 List<Cid> ourIds,
                                 Function<Multihash, CoreNode> remoteCore) {
        this.core = core;
        this.quotas = quotas;
        this.account = account;
        this.storage = storage;
        this.ourIds = ourIds;
        this.remoteCore = remoteCore;
    }

    /** The routing log starts after the api, so until then it reports itself not running. */
    public void start(ServerRouting routing, RoutingLookup lookup, Function<Multihash, RoutingPeer> dial, Optional<Hints> hints) {
        this.lookup = lookup;
        this.dial = dial;
        this.hints = hints;
        this.routing = Optional.of(routing);
    }

    /** The current key of each identity whose log this server holds, for every signature it checks. */
    public static IdentityKeys keys(RoutingLookup lookup) {
        return identity -> Futures.of(lookup.identity(identity)
                .flatMap(log -> IdentityKeys.rotated(identity, log)));
    }

    private ServerRouting running() {
        return routing.orElseThrow(() -> new IllegalStateException("The routing log isn't running on this server"));
    }

    private String hostedUser(PublicKeyHash identity) {
        String username = core.getUsername(identity).join();
        if (quotas.getQuota(username) <= 0)
            throw new IllegalStateException(username + " is not hosted on this server");
        return username;
    }

    /** Recovery data is kept by the subject an identity's log is under, so a migrated identity finds it by either
     *  of its keys.
     */
    private byte[] recoveryId(PublicKeyHash identity) {
        return ((PublicKeyHash) running().replica.canonical(Subject.identity(identity)).id).serialize();
    }

    private Optional<IdentityLog> log(PublicKeyHash identity) {
        return running().replica.identity(Subject.identity(identity));
    }

    private static byte[] commitment(IdentityLog log) {
        return log.records.chain.currentEstablishment()
                .orElseThrow(() -> new IllegalStateException("No commitment to a next key"))
                .next();
    }

    private PublicSigningKey currentKey(PublicKeyHash identity) {
        IdentityLog log = log(identity).orElseThrow(() -> new IllegalStateException("No recovery key is committed"));
        return IdentityKeys.rotated(identity, log)
                .orElseGet(() -> log.currentKey().orElseThrow(() -> new IllegalStateException("No current key")));
    }

    @Override
    public CompletableFuture<Status> status(PublicKeyHash identity) {
        if (routing.isEmpty())
            return Futures.of(Status.NOT_RUNNING);
        ServerRouting r = routing.get();
        Optional<IdentityLog> log = r.replica.identity(Subject.identity(identity));
        boolean committed = log.flatMap(IdentityLog::inception).isPresent();
        Optional<PublicBoxingKey> recoveryKey = committed ?
                r.replica.store().getRecoveryKey(recoveryId(identity), commitment(log.get()))
                        .map(b -> RecoveryCopy.WrappedKey.fromCbor(CborObject.fromByteArray(b)).publicKey) :
                Optional.empty();
        boolean listed = log.map(l -> l.providers().stream().anyMatch(p -> p.bareMultihash().equals(r.peerId.bareMultihash())))
                .orElse(false);
        return Futures.of(new Status(true, committed, listed, Optional.of(r.peerId), recoveryKey));
    }

    /** The wrapped key and copy are stored only with a new inception, so replaying a public one stores nothing. */
    @Override
    public CompletableFuture<Boolean> commit(IdentityInception inception, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy) {
        try {
            ServerRouting r = running();
            if (inception.legacy.isPresent())
                throw new IllegalStateException("A migration needs the user's login");
            PublicKeyHash identity = inception.identityHash();
            String username = hostedUser(identity);
            if (! core.getPublicKeyHash(username).join().equals(Optional.of(identity)))
                throw new IllegalStateException("Not the current identity key of " + username);
            checkCopy(copy);
            if (! r.replica.isValid(inception))
                throw new IllegalStateException("Invalid inception");
            // the lock keeps a concurrent commit of a different recovery key from storing its data too
            synchronized (r.admissions) {
                Optional<IdentityInception> held = log(identity)
                        .flatMap(IdentityLog::inception)
                        .map(v -> v.record);
                if (held.isPresent() && ! sameCommitment(held.get(), inception))
                    throw new IllegalStateException("This identity has already committed to a different recovery key");
                if (held.isEmpty()) {
                    Outcome res = r.admissions.submit(inception);
                    if (res != Outcome.Added && res != Outcome.Duplicate)
                        throw new IllegalStateException("The inception was not taken: " + res);
                }
                // stored only once the inception is taken. A retry, freshly signed, stores them if a crash came
                // between; the held inception is public, so a replay of it must not.
                if (held.isPresent() && held.get().equals(inception))
                    return Futures.of(true);
                byte[] id = recoveryId(identity);
                JdbcRoutingStore store = r.replica.store();
                if (store.getRecoveryKey(id, inception.next).isEmpty())
                    store.putRecoveryData(id, inception.next, wrapped.serialize(), System.currentTimeMillis(), copy.serialize());
            }
            return Futures.of(true);
        } catch (Exception e) {
            return Futures.errored(e);
        }
    }

    private static void checkCopy(RecoveryCopy copy) {
        if (copy.serialize().length > MAX_COPY_BYTES)
            throw new IllegalStateException("Recovery copy too large");
    }

    /** Signatures are randomised, so a client's retry is a different record committing to the same keys. */
    private static boolean sameCommitment(IdentityInception a, IdentityInception b) {
        return a.identity.equals(b.identity) && Arrays.equals(a.next, b.next);
    }

    @Override
    public CompletableFuture<Optional<MultiFactorAuthRequest>> migrate(Migration migration) {
        try {
            ServerRouting r = running();
            IdentityInception inception = migration.inception;
            if (inception.legacy.isEmpty())
                throw new IllegalStateException("Not a migration");
            Subject s = r.replica.canonical(Subject.identity(inception.subjectHash()));
            IdentityLog log = r.replica.identity(s)
                    .filter(IdentityLog::isLegacy)
                    .orElseThrow(() -> new IllegalStateException("Not a legacy identity"));
            LegacyIdentity legacy = log.legacy.get();
            if (! legacy.currentKey.equals(inception.legacy.get()))
                throw new IllegalStateException("Not the legacy identity's current key");
            if (! legacy.username.equals(migration.username))
                throw new IllegalStateException("Not " + migration.username + "'s identity");
            Subject us = r.replica.canonical(Subject.server(r.peerId));
            if (legacy.providers.stream().noneMatch(p -> r.replica.canonical(Subject.server(p)).equals(us)))
                throw new IllegalStateException("Only " + legacy.username + "'s own server can migrate them");
            if (quotas.getQuota(legacy.username) <= 0)
                throw new IllegalStateException(legacy.username + " is not hosted on this server");
            Optional<IdentityInception> held = log.inception().map(v -> v.record);
            if (held.isPresent()) {
                if (sameCommitment(held.get(), inception))
                    return Futures.of(Optional.empty());
                throw new IllegalStateException("This identity has already migrated");
            }
            // as a login checks it, so only someone with the password, and any second factor, can migrate the account
            TimeLimited.isAllowedTime(migration.auth, 24 * 3600, migration.loginKey);
            LoginResponse login = account.getEntryData(legacy.username, migration.loginKey, migration.mfa, Optional.empty()).join();
            if (login.resp.isB())
                return Futures.of(Optional.of(login.resp.b()));
            synchronized (r.admissions) {
                Optional<IdentityInception> now = r.replica.identity(s).flatMap(IdentityLog::inception).map(v -> v.record);
                if (now.isPresent()) {
                    if (sameCommitment(now.get(), inception))
                        return Futures.of(Optional.empty());
                    throw new IllegalStateException("This identity has already migrated");
                }
                JdbcRoutingStore store = r.replica.store();
                byte[] id = ((PublicKeyHash) s.id).serialize();
                store.putRecoveryKey(id, inception.next, migration.wrapped.serialize());
                store.addRecoveryCopy(id, System.currentTimeMillis(), migration.copy.serialize());
                Outcome res = r.admissions.submit(inception);
                if (res != Outcome.Added && res != Outcome.Duplicate)
                    throw new IllegalStateException("The migration was not taken: " + res);
            }
            return Futures.of(Optional.empty());
        } catch (Exception e) {
            return Futures.errored(e);
        }
    }

    @Override
    public CompletableFuture<Boolean> addRecoveryCopy(PublicKeyHash identity, byte[] signedCopy) {
        try {
            JdbcRoutingStore store = running().replica.store();
            hostedUser(identity);
            byte[] raw = currentKey(identity).unsignMessage(signedCopy, SigningDomain.RECOVERY_COPY).join();
            RecoveryCopy copy = RecoveryCopy.fromCbor(CborObject.fromByteArray(raw));
            checkCopy(copy);
            long now = System.currentTimeMillis();
            byte[] id = recoveryId(identity);
            if (store.countRecoveryCopies(id, now - 24 * 3600_000L) >= MAX_COPIES_PER_DAY
                    || store.countRecoveryCopies(id, 0) >= MAX_COPIES)
                throw new IllegalStateException("Too many recovery copies");
            store.addRecoveryCopy(id, now, copy.serialize());
            return Futures.of(true);
        } catch (Exception e) {
            return Futures.errored(e);
        }
    }

    @Override
    public CompletableFuture<RecoveryData> recoveryData(PublicKeyHash identity, PublicSigningKey next, byte[] signedRequest) {
        try {
            ServerRouting r = running();
            IdentityLog log = log(identity).orElseThrow(() -> new IllegalStateException("No recovery key is committed"));
            byte[] commitment = commitment(log);
            if (! Arrays.equals(Hash.sha256(next.serialize()), commitment))
                throw new IllegalStateException("Not the committed next key");
            RecoveryRequest req = RecoveryRequest.fromCbor(CborObject.fromByteArray(next.unsignMessage(signedRequest, SigningDomain.RECOVERY_REQUEST).join()));
            if (! req.identity.equals(identity) || Math.abs(System.currentTimeMillis() - req.time) > RECOVERY_REQUEST_MILLIS)
                throw new IllegalStateException("Stale recovery request");
            byte[] id = recoveryId(identity);
            RecoveryCopy.WrappedKey wrapped = r.replica.store().getRecoveryKey(id, commitment)
                    .map(b -> RecoveryCopy.WrappedKey.fromCbor(CborObject.fromByteArray(b)))
                    .orElseThrow(() -> new IllegalStateException("No recovery data is held here for this key"));
            List<RecoveryCopy> copies = new ArrayList<>();
            for (byte[] raw : r.replica.store().getRecoveryCopies(id))
                copies.add(RecoveryCopy.fromCbor(CborObject.fromByteArray(raw)));
            return Futures.of(new RecoveryData(wrapped, copies));
        } catch (Exception e) {
            return Futures.errored(e);
        }
    }

    /** Only a rotation new to the log has effect: one already in it is public, and replaying it must not remove the
     *  second factors the user set up since.
     */
    @Override
    public CompletableFuture<Boolean> recover(PublicKeyHash identity, IdentityRotation rotation, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy) {
        try {
            ServerRouting r = running();
            String username = hostedUser(identity);
            Subject s = Subject.identity(identity);
            checkCopy(copy);
            // one at a time, as two rotations from one key would freeze the identity
            synchronized (r.admissions) {
                IdentityLog log = log(identity).orElseThrow(() -> new IllegalStateException("No recovery key is committed"));
                byte[] hash = r.replica.hash(rotation);
                if (log.held().stream().anyMatch(v -> Arrays.equals(v.hash, hash)))
                    return Futures.of(true);
                IdentityLog after = (IdentityLog) r.replica.preview(s, List.of(rotation));
                if (! after.currentKey().equals(Optional.of(rotation.to)) || after.isFrozen())
                    throw new IllegalStateException("Not a rotation to the committed key");
                Outcome res = r.replica.add(s, rotation);
                if (res != Outcome.Added)
                    throw new IllegalStateException("The rotation was not taken: " + res);
                account.removeAllMfa(username);
                r.replica.store().putRecoveryData(recoveryId(identity), rotation.next, wrapped.serialize(),
                        System.currentTimeMillis(), copy.serialize());
            }
            return Futures.of(true);
        } catch (Exception e) {
            return Futures.errored(e);
        }
    }

    @Override
    public CompletableFuture<Boolean> move(PublicKeyHash identity, IdentityMove move) {
        try {
            ServerRouting r = running();
            if (! move.providers.equals(List.of(r.peerId)))
                throw new IllegalStateException("A move added here must name only this server");
            hostedUser(identity);
            Subject s = Subject.identity(identity);
            List<Multihash> before = log(identity).map(IdentityLog::providers).orElse(Collections.emptyList());
            Outcome res = r.replica.add(s, move);
            if (res != Outcome.Added && res != Outcome.Duplicate)
                throw new IllegalStateException("The move was not taken: " + res);
            // the server they left stops serving them once it sees this, rather than at its next sync
            List<CompletableFuture<Outcome>> offers = before.stream()
                    .filter(p -> ! p.bareMultihash().equals(r.peerId.bareMultihash()))
                    .map(p -> RoutedCoreNode.currentPeerId(lookup, p).orElse(p))
                    .map(p -> dial.apply(p.bareMultihash()).offer(s, List.of(move))
                            .orTimeout(OFFER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            .exceptionally(t -> {
                                LOG.log(Level.INFO, "Couldn't tell " + p + " that " + identity + " moved: " + t.getMessage());
                                return Outcome.Ignored;
                            }))
                    .collect(Collectors.toList());
            return Futures.combineAll(offers).thenApply(x -> true);
        } catch (Exception e) {
            return Futures.errored(e);
        }
    }

    @Override
    public CompletableFuture<ServerHint> hint() {
        try {
            running();
            return Futures.of(hints.orElseThrow(() -> new IllegalStateException("No address book here")).own());
        } catch (Exception e) {
            return Futures.errored(e);
        }
    }

    /** Asked of the named server itself, following its rotations, since the username is its label. */
    @Override
    public CompletableFuture<Optional<PublicKeyHash>> lookup(String username, Multihash server) {
        if (ourIds.stream().anyMatch(id -> id.bareMultihash().equals(server.bareMultihash())))
            return core.getPublicKeyHash(username);
        if (! remoteLookups.tryTake(""))
            return Futures.errored(new IllegalStateException("Too many lookups on other servers, try again shortly"));
        return Futures.asyncExceptionally(() -> remoteCore.apply(server).getPublicKeyHash(username),
                t -> core.getNextServerId(server).thenCompose(next -> next.isPresent() ?
                        remoteCore.apply(new Cid(1, Cid.Codec.LibP2pKey, next.get().type, next.get().getHash())).getPublicKeyHash(username) :
                        Futures.errored(t)));
    }

    @Override
    public CompletableFuture<List<String>> addHint(PublicKeyHash user, byte[] signedTime, ServerHint hint, Optional<PublicKeyHash> identity) {
        try {
            running();
            Hints h = hints.orElseThrow(() -> new IllegalStateException("No address book here"));
            hostedUser(user);
            TimeLimited.isAllowedTime(signedTime, 300, storage, user);
            return Futures.of(h.add(user, hint, identity));
        } catch (Exception e) {
            return Futures.errored(e);
        }
    }

    /** Whether a records request for this identity is answered from this server's own log, without asking others. */
    public boolean answersLocally(PublicKeyHash identity) {
        if (routing.isEmpty() || lookup.identity(identity).isEmpty())
            return true;
        return running().replica.servesAtOnce(Subject.identity(identity));
    }

    @Override
    public CompletableFuture<List<SignedRecord>> records(PublicKeyHash identity) {
        if (routing.isEmpty())
            return Futures.of(Collections.emptyList());
        try {
            if (lookup.identity(identity).isEmpty()) {
                if (! lookup.isSynced())
                    return Futures.errored(new IllegalStateException(RoutingNode.NOT_SYNCED));
                return Futures.of(Collections.emptyList());
            }
            RoutingReplica replica = running().replica;
            Subject s = Subject.identity(identity);
            if (replica.servesAtOnce(s))
                return Futures.of(replica.records(s, dial));
            if (! waitingOnProviders.tryAcquire())
                return Futures.errored(new IllegalStateException("Too many requests for records held elsewhere, try again shortly"));
            try {
                return Futures.of(replica.records(s, dial));
            } finally {
                waitingOnProviders.release();
            }
        } catch (Exception e) {
            return Futures.errored(e);
        }
    }
}
