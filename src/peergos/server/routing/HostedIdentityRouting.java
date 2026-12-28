package peergos.server.routing;

import peergos.server.corenode.IpfsCoreNode;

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

import java.nio.ByteBuffer;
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
    private volatile boolean recoveryOpen = false;

    private final ContentAddressedStorage storage;
    private final List<Cid> ourIds;
    private final Function<Multihash, CoreNode> remoteCore;
    /** This server's peerid key, which approves its users' rotations for the PKI. */
    private final Optional<SecretSigningKey> serverKey;

    public HostedIdentityRouting(CoreNode core,
                                 QuotaAdmin quotas,
                                 JdbcAccount account,
                                 ContentAddressedStorage storage,
                                 List<Cid> ourIds,
                                 Function<Multihash, CoreNode> remoteCore,
                                 Optional<SecretSigningKey> serverKey) {
        this.serverKey = serverKey;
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
    /** Before the log is synced, an identity it lacks may have rotated elsewhere, so only one hosted here, which
     *  rotates only through this server, is taken as never rotated. */
    public IdentityKeys keys(RoutingLookup lookup) {
        return new IdentityKeys() {
            @Override
            public CompletableFuture<Optional<PublicSigningKey>> rotated(PublicKeyHash identity) {
                return chain(identity).thenApply(keys -> keys.isEmpty() ? Optional.empty() : Optional.of(keys.get(keys.size() - 1)));
            }

            @Override
            public CompletableFuture<List<PublicSigningKey>> chain(PublicKeyHash identity) {
                if (lookup.restoring())
                    return Futures.errored(new IllegalStateException(RoutingNode.NOT_SYNCED));
                Optional<IdentityLog> log = lookup.identity(identity);
                if (log.isEmpty() && ! lookup.isSynced() && ! hostedHere(identity))
                    return Futures.errored(new IllegalStateException(RoutingNode.NOT_SYNCED));
                try {
                    return Futures.of(log.map(l -> IdentityKeys.chain(identity, l)).orElse(Collections.emptyList()));
                } catch (Exception e) {
                    return Futures.errored(e);
                }
            }
        };
    }

    private static final long HOSTED_MILLIS = 5 * 60_000;
    private final Map<PublicKeyHash, Pair<Long, Boolean>> hosted = Collections.synchronizedMap(new LRUCache<>(10_000));

    /** Asked on every write while the log syncs, so kept a while rather than asking the quota store each time. */
    private boolean hostedHere(PublicKeyHash identity) {
        long now = System.currentTimeMillis();
        Pair<Long, Boolean> known = hosted.get(identity);
        if (known != null && now - known.left < HOSTED_MILLIS)
            return known.right;
        boolean res;
        try {
            String username = core.getUsername(identity).join();
            res = username != null && ! username.isEmpty() && quotas.getQuota(username) > 0;
        } catch (Exception e) {
            return false;
        }
        hosted.put(identity, new Pair<>(now, res));
        return res;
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

    /** Recovery data is kept by the subject an identity's log is under, so a legacy identity finds it by any of
     *  its keys.
     */
    private static String recoveredMeta(byte[] recoveryId) {
        return "recovered/" + ArrayOps.bytesToHex(recoveryId);
    }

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

    /** Recovery stays closed until every client, mirror and server runs the log: anything without it rejects a
     *  recovered account, as recovery keeps the identity and changes its key. */
    public void openRecovery(boolean open) {
        this.recoveryOpen = open;
    }

    private void requireRecoveryOpen() {
        if (! recoveryOpen)
            throw new IllegalStateException("Account recovery isn't open on this network yet");
    }

    @Override
    public CompletableFuture<Boolean> recoveryOpen() {
        return Futures.of(routing.isPresent() && recoveryOpen);
    }

    @Override
    public CompletableFuture<Boolean> runsLog() {
        return Futures.of(routing.isPresent());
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
        boolean waitingForPin = false;
        if (! committed) {
            try {
                waitingForPin = ! isPinned(r, core.getUsername(identity).join(), identity);
            } catch (Exception e) {}
        }
        return Futures.of(new Status(true, committed, listed, Optional.of(r.peerId), recoveryKey, waitingForPin));
    }

    /** The wrapped key and copy are stored only with a new inception, so replaying a public one stores nothing. */
    @Override
    public CompletableFuture<Boolean> commit(IdentityInception inception, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy) {
        try {
            ServerRouting r = running();
            PublicKeyHash identity = inception.identityHash();
            String username = hostedUser(identity);
            if (! core.getPublicKeyHash(username).join().equals(Optional.of(identity)))
                throw new IllegalStateException("Not the current identity key of " + username);
            if (! isPinned(r, username, identity))
                throw new IllegalStateException("Your account's new key isn't in the routing log yet. Try again after your server's next update.");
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

    /** An account that rotated in the PKI after the last pin commits once a pin includes the rotation: then the log
     *  names it by its new key, and its inception needs no proof of work.
     */
    private boolean isPinned(ServerRouting r, String username, PublicKeyHash identity) {
        List<UserPublicKeyLink> chain = core.getChain(username).join();
        for (int i = 0; i < chain.size() - 1; i++) {
            Optional<IdentityLog> earlier = r.replica.identity(Subject.identity(chain.get(i).owner));
            if (earlier.isPresent() && earlier.get().isLegacy() && earlier.get().inception().isEmpty()
                    && earlier.get().legacy.map(l -> l.username.equals(username)).orElse(false)
                    && ! earlier.get().currentKey().map(ContentAddressedStorage::hashKey).equals(Optional.of(identity)))
                return false;
        }
        return true;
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
    public CompletableFuture<Approval> approveRotation(ApprovalRequest req) {
        try {
            SecretSigningKey key = serverKey.orElseThrow(() -> new IllegalStateException("This server can't approve rotations"));
            if (quotas.getQuota(req.username) <= 0)
                throw new IllegalStateException(req.username + " is not hosted on this server");
            // as a login checks it, so only someone with the password, and any second factor, gets one
            TimeLimited.isAllowedTime(req.auth, 24 * 3600, req.loginKey);
            LoginResponse login = account.getEntryData(req.username, req.loginKey, req.mfa, Optional.empty()).join();
            if (login.resp.isB())
                return Futures.of(new Approval(Optional.empty(), Optional.of(login.resp.b())));
            byte[] chain = IpfsCoreNode.chainHash(core.getChain(req.username).join());
            return RotationApproval.sign(req.username, req.newOwner, chain, System.currentTimeMillis(), key)
                    .thenApply(a -> new Approval(Optional.of(a.toToken()), Optional.empty()));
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
            // counted from the last recovery, so copies a thief wrote before it can't leave the owner none after
            long since = store.getMeta(recoveredMeta(id)).map(b -> ByteBuffer.wrap(b).getLong()).orElse(0L);
            if (store.countRecoveryCopies(id, Math.max(since, now - 24 * 3600_000L)) >= MAX_COPIES_PER_DAY
                    || store.countRecoveryCopies(id, since) >= MAX_COPIES)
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
            requireRecoveryOpen();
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
     *  second factors the user set up since, or store recovery data. So everything else is done before the rotation
     *  is added, and a retry after a crash does it again.
     */
    @Override
    public CompletableFuture<Boolean> recover(PublicKeyHash identity, IdentityRotation rotation, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy) {
        try {
            requireRecoveryOpen();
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
                byte[] id = recoveryId(identity);
                long now = System.currentTimeMillis();
                JdbcRoutingStore store = r.replica.store();
                store.setMeta(recoveredMeta(id), ByteBuffer.allocate(8).putLong(now).array());
                store.putRecoveryData(id, rotation.next, wrapped.serialize(), now, copy.serialize());
                account.removeAllMfa(username);
                Outcome res = r.replica.add(s, rotation);
                if (res != Outcome.Added)
                    throw new IllegalStateException("The rotation was not taken: " + res);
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
            if (lookup.restoring())
                return Futures.errored(new IllegalStateException(RoutingNode.NOT_SYNCED));
            if (lookup.identity(identity).isEmpty()) {
                if (! lookup.isSynced() && ! hostedHere(identity))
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
