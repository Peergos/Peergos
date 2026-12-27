package peergos.shared.routing;

import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.login.mfa.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

/** A client's view of the routing log through its home server: committing its identity to a next key derived from
 *  a recovery key, keeping recovery copies of its login data there, and recovering with that key alone.
 */
public interface IdentityRouting {
    long RECOVERY_REQUEST_MILLIS = 5 * 60_000;

    /** Whether this server runs the routing log. A server from before it answers 404, which means no. */
    CompletableFuture<Boolean> runsLog();

    /** Whether accounts here can recover yet: not until every client, mirror and server runs the log. */
    CompletableFuture<Boolean> recoveryOpen();

    CompletableFuture<Status> status(PublicKeyHash identity);

    /** The inception, with the recovery keypair wrapped by the recovery key and a first recovery copy. */
    CompletableFuture<Boolean> commit(IdentityInception inception, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy);

    /** @param signedCopy a RecoveryCopy signed by the identity's current key */
    CompletableFuture<Boolean> addRecoveryCopy(PublicKeyHash identity, byte[] signedCopy);

    /** @param signedRequest a {@link RecoveryRequest} signed by the committed next key, which only the recovery key
     *                      derives */
    CompletableFuture<RecoveryData> recoveryData(PublicKeyHash identity, PublicSigningKey next, byte[] signedRequest);

    /** Rotates to the committed key, which the rotation is signed by, removes every second factor, and stores the
     *  wrapped key and a recovery copy for the next recovery key.
     */
    CompletableFuture<Boolean> recover(PublicKeyHash identity, IdentityRotation rotation, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy);

    /** Names this server as the identity's provider, after the user migrates here. */
    CompletableFuture<Boolean> move(PublicKeyHash identity, IdentityMove move);

    /** The home server's approval, for the PKI, of an account's rotation from its Ed25519 identity to a new key, once
     *  its login and second factor check here. The routing log needn't be running.
     */
    CompletableFuture<Approval> approveRotation(ApprovalRequest request);

    /** The identity's records, for a client to find its current key itself. */
    CompletableFuture<List<SignedRecord>> records(PublicKeyHash identity);

    /** Only what decides the current key: nothing for an identity that never rotated, which most never do, else its
     *  inception and rotations. */
    default CompletableFuture<List<SignedRecord>> rotations(PublicKeyHash identity) {
        return records(identity).thenApply(IdentityRouting::onlyRotations);
    }

    static List<SignedRecord> onlyRotations(List<SignedRecord> records) {
        if (records.stream().noneMatch(r -> r instanceof IdentityRotation))
            return Collections.emptyList();
        return records.stream()
                .filter(r -> r instanceof IdentityInception || r instanceof IdentityRotation)
                .collect(Collectors.toList());
    }

    /** Where to reach this server, for a link to carry. */
    CompletableFuture<ServerHint> hint();

    /** The identity a username labels on the named server, asked of that server (remove-pki §12.1). */
    CompletableFuture<Optional<PublicKeyHash>> lookup(String username, Multihash server);

    /** Has this server dial a server the log may not hold yet, from a link's hint, and pull its records and the
     *  identity's.
     *
     * @param signedTime the time, signed by the user's identity key
     * @return the hint's addresses this server will dial
     */
    CompletableFuture<List<String>> addHint(PublicKeyHash user, byte[] signedTime, ServerHint hint, Optional<PublicKeyHash> identity);

    IdentityRouting DISABLED = new IdentityRouting() {
        private <T> CompletableFuture<T> notRunning() {
            return Futures.errored(new IllegalStateException("The routing log isn't running"));
        }

        @Override
        public CompletableFuture<Boolean> runsLog() {
            return Futures.of(false);
        }

        @Override
        public CompletableFuture<Boolean> recoveryOpen() {
            return Futures.of(false);
        }

        @Override
        public CompletableFuture<Status> status(PublicKeyHash identity) {
            return Futures.of(Status.NOT_RUNNING);
        }

        @Override
        public CompletableFuture<Boolean> commit(IdentityInception inception, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy) {
            return notRunning();
        }

        @Override
        public CompletableFuture<Boolean> addRecoveryCopy(PublicKeyHash identity, byte[] signedCopy) {
            return notRunning();
        }

        @Override
        public CompletableFuture<RecoveryData> recoveryData(PublicKeyHash identity, PublicSigningKey next, byte[] signedRequest) {
            return notRunning();
        }

        @Override
        public CompletableFuture<Boolean> recover(PublicKeyHash identity, IdentityRotation rotation, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy) {
            return notRunning();
        }

        @Override
        public CompletableFuture<Boolean> move(PublicKeyHash identity, IdentityMove move) {
            return notRunning();
        }

        @Override
        public CompletableFuture<Approval> approveRotation(ApprovalRequest request) {
            return notRunning();
        }

        @Override
        public CompletableFuture<List<SignedRecord>> records(PublicKeyHash identity) {
            return Futures.of(Collections.emptyList());
        }

        @Override
        public CompletableFuture<ServerHint> hint() {
            return notRunning();
        }

        @Override
        public CompletableFuture<Optional<PublicKeyHash>> lookup(String username, Multihash server) {
            return notRunning();
        }

        @Override
        public CompletableFuture<List<String>> addHint(PublicKeyHash user, byte[] signedTime, ServerHint hint, Optional<PublicKeyHash> identity) {
            return notRunning();
        }
    };

    class Status implements Cborable {
        public static final Status NOT_RUNNING = new Status(false, false, false, Optional.empty(), Optional.empty());

        public final boolean running, committed;
        /** Whether the log names this server as the identity's provider. */
        public final boolean listed;
        /** The peerid that admits identities here, which an inception names as its first provider. */
        public final Optional<Multihash> server;
        /** What recovery copies are encrypted to, for the identity's current commitment. */
        public final Optional<PublicBoxingKey> recoveryKey;
        /** The account rotated in the PKI after the last pin, so can't commit until a later pin has the rotation. */
        public final boolean waitingForPin;

        public Status(boolean running, boolean committed, boolean listed, Optional<Multihash> server, Optional<PublicBoxingKey> recoveryKey) {
            this(running, committed, listed, server, recoveryKey, false);
        }

        public Status(boolean running, boolean committed, boolean listed, Optional<Multihash> server,
                      Optional<PublicBoxingKey> recoveryKey, boolean waitingForPin) {
            this.running = running;
            this.committed = committed;
            this.listed = listed;
            this.server = server;
            this.recoveryKey = recoveryKey;
            this.waitingForPin = waitingForPin;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> m = new TreeMap<>();
            m.put("r", new CborObject.CborBoolean(running));
            m.put("c", new CborObject.CborBoolean(committed));
            m.put("l", new CborObject.CborBoolean(listed));
            server.ifPresent(s -> m.put("s", new CborObject.CborByteArray(s.toBytes())));
            recoveryKey.ifPresent(k -> m.put("k", k));
            if (waitingForPin)
                m.put("w", new CborObject.CborBoolean(true));
            return CborObject.CborMap.build(m);
        }

        public static Status fromCbor(Cborable cbor) {
            CborObject.CborMap m = RoutingCbor.map(cbor, "IdentityRouting.Status");
            return new Status(m.getBoolean("r"), m.getBoolean("c"), m.getBoolean("l"),
                    m.getOptional("s", c -> Multihash.decode(((CborObject.CborByteArray) c).value)),
                    m.getOptional("k", PublicBoxingKey::fromCbor), m.getBoolean("w", false));
        }
    }

    /** What the next key signs to fetch the recovery data, bound to the identity and the time against replay. */
    /** A rotation to approve, with the user's login, as a login signs it. */
    class ApprovalRequest implements Cborable {
        public final String username;
        public final PublicKeyHash newOwner;
        public final PublicSigningKey loginKey;
        /** The time, signed by the login key. */
        public final byte[] auth;
        public final Optional<MultiFactorAuthResponse> mfa;

        public ApprovalRequest(String username, PublicKeyHash newOwner, PublicSigningKey loginKey, byte[] auth, Optional<MultiFactorAuthResponse> mfa) {
            this.username = username;
            this.newOwner = newOwner;
            this.loginKey = loginKey;
            this.auth = auth;
            this.mfa = mfa;
        }

        public ApprovalRequest withAuth(byte[] auth, MultiFactorAuthResponse mfa) {
            return new ApprovalRequest(username, newOwner, loginKey, auth, Optional.of(mfa));
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> m = new TreeMap<>();
            m.put("u", new CborObject.CborString(username));
            m.put("o", newOwner);
            m.put("k", loginKey);
            m.put("a", new CborObject.CborByteArray(auth));
            mfa.ifPresent(f -> m.put("f", f));
            return CborObject.CborMap.build(m);
        }

        public static ApprovalRequest fromCbor(Cborable cbor) {
            CborObject.CborMap m = RoutingCbor.map(cbor, "IdentityRouting.ApprovalRequest");
            return new ApprovalRequest(m.getString("u"), m.get("o", PublicKeyHash::fromCbor),
                    PublicSigningKey.fromCbor(m.get("k")), m.getByteArray("a"),
                    m.getOptional("f", MultiFactorAuthResponse::fromCbor));
        }
    }

    /** The approval, as the token of the PKI chain update, or a second factor to answer and ask again with. */
    class Approval implements Cborable {
        public final Optional<String> token;
        public final Optional<MultiFactorAuthRequest> secondFactor;

        public Approval(Optional<String> token, Optional<MultiFactorAuthRequest> secondFactor) {
            this.token = token;
            this.secondFactor = secondFactor;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> m = new TreeMap<>();
            token.ifPresent(t -> m.put("t", new CborObject.CborString(t)));
            secondFactor.ifPresent(f -> m.put("f", f));
            return CborObject.CborMap.build(m);
        }

        public static Approval fromCbor(Cborable cbor) {
            CborObject.CborMap m = (CborObject.CborMap) cbor;
            return new Approval(m.getOptional("t", c -> ((CborObject.CborString) c).value),
                    m.getOptional("f", MultiFactorAuthRequest::fromCbor));
        }
    }

    class RecoveryRequest implements Cborable {
        public final PublicKeyHash identity;
        public final long time;

        public RecoveryRequest(PublicKeyHash identity, long time) {
            this.identity = identity;
            this.time = time;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> m = new TreeMap<>();
            m.put("i", identity);
            m.put("t", new CborObject.CborLong(time));
            return CborObject.CborMap.build(m);
        }

        public static RecoveryRequest fromCbor(Cborable cbor) {
            CborObject.CborMap m = RoutingCbor.map(cbor, "RecoveryRequest");
            return new RecoveryRequest(m.get("i", PublicKeyHash::fromCbor), m.getLong("t"));
        }
    }

    class RecoveryData implements Cborable {
        public final RecoveryCopy.WrappedKey wrapped;
        /** Newest first. */
        public final List<RecoveryCopy> copies;

        public RecoveryData(RecoveryCopy.WrappedKey wrapped, List<RecoveryCopy> copies) {
            this.wrapped = wrapped;
            this.copies = copies;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> m = new TreeMap<>();
            m.put("w", wrapped);
            m.put("c", new CborObject.CborList(copies));
            return CborObject.CborMap.build(m);
        }

        public static RecoveryData fromCbor(Cborable cbor) {
            CborObject.CborMap m = RoutingCbor.map(cbor, "RecoveryData");
            return new RecoveryData(RecoveryCopy.WrappedKey.fromCbor(m.get("w")), m.getList("c", RecoveryCopy::fromCbor));
        }
    }

    static CborObject.CborMap recovery(SignedRecord record, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy) {
        SortedMap<String, Cborable> m = new TreeMap<>();
        m.put("r", record);
        m.put("w", wrapped);
        m.put("c", copy);
        return CborObject.CborMap.build(m);
    }

    class HTTP implements IdentityRouting {
        private final HttpPoster poster;

        public HTTP(HttpPoster poster) {
            this.poster = poster;
        }

        private static boolean bool(byte[] res) {
            return ((CborObject.CborBoolean) CborObject.fromByteArray(res)).value;
        }

        @Override
        public CompletableFuture<Boolean> runsLog() {
            return poster.get(Constants.IDENTITY_ROUTING_URL + "running")
                    .thenApply(HTTP::bool)
                    .exceptionally(t -> {
                        if (notFound(t))
                            return false;
                        throw t instanceof RuntimeException ? (RuntimeException) t : new RuntimeException(t);
                    });
        }

        @Override
        public CompletableFuture<Boolean> recoveryOpen() {
            return poster.get(Constants.IDENTITY_ROUTING_URL + "recovery-open").thenApply(HTTP::bool);
        }

        private static boolean notFound(Throwable t) {
            for (Throwable c = t; c != null; c = c.getCause())
                if (c instanceof peergos.shared.storage.HttpFileNotFoundException ||
                        (c.getMessage() != null && c.getMessage().contains("Status code: 404")))
                    return true;
            return false;
        }

        @Override
        public CompletableFuture<Status> status(PublicKeyHash identity) {
            return poster.get(Constants.IDENTITY_ROUTING_URL + "status?identity=" + identity)
                    .thenApply(res -> Status.fromCbor(CborObject.fromByteArray(res)));
        }

        @Override
        public CompletableFuture<Boolean> commit(IdentityInception inception, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy) {
            return poster.post(Constants.IDENTITY_ROUTING_URL + "commit", recovery(inception, wrapped, copy).serialize(), false)
                    .thenApply(HTTP::bool);
        }

        @Override
        public CompletableFuture<Boolean> addRecoveryCopy(PublicKeyHash identity, byte[] signedCopy) {
            return poster.post(Constants.IDENTITY_ROUTING_URL + "copy?identity=" + identity, signedCopy, false)
                    .thenApply(HTTP::bool);
        }

        @Override
        public CompletableFuture<RecoveryData> recoveryData(PublicKeyHash identity, PublicSigningKey next, byte[] signedRequest) {
            SortedMap<String, Cborable> m = new TreeMap<>();
            m.put("k", next);
            m.put("s", new CborObject.CborByteArray(signedRequest));
            return poster.post(Constants.IDENTITY_ROUTING_URL + "recovery-data?identity=" + identity,
                            CborObject.CborMap.build(m).serialize(), false)
                    .thenApply(res -> RecoveryData.fromCbor(CborObject.fromByteArray(res)));
        }

        @Override
        public CompletableFuture<Boolean> recover(PublicKeyHash identity, IdentityRotation rotation, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy) {
            return poster.post(Constants.IDENTITY_ROUTING_URL + "recover?identity=" + identity,
                            recovery(rotation, wrapped, copy).serialize(), false)
                    .thenApply(HTTP::bool);
        }

        @Override
        public CompletableFuture<Boolean> move(PublicKeyHash identity, IdentityMove move) {
            return poster.post(Constants.IDENTITY_ROUTING_URL + "move?identity=" + identity, move.serialize(), false)
                    .thenApply(HTTP::bool);
        }

        @Override
        public CompletableFuture<Approval> approveRotation(ApprovalRequest request) {
            return poster.post(Constants.IDENTITY_ROUTING_URL + "approve-rotation", request.serialize(), false)
                    .thenApply(res -> Approval.fromCbor(CborObject.fromByteArray(res)));
        }

        @Override
        public CompletableFuture<List<SignedRecord>> records(PublicKeyHash identity) {
            return records("records?identity=" + identity);
        }

        @Override
        public CompletableFuture<List<SignedRecord>> rotations(PublicKeyHash identity) {
            return records("records?rotations=true&identity=" + identity);
        }

        private CompletableFuture<List<SignedRecord>> records(String query) {
            return poster.get(Constants.IDENTITY_ROUTING_URL + query)
                    .thenApply(res -> ((CborObject.CborList) CborObject.fromByteArray(res)).value.stream()
                            .map(RecordType::untag)
                            .collect(Collectors.toList()));
        }

        @Override
        public CompletableFuture<ServerHint> hint() {
            return poster.get(Constants.IDENTITY_ROUTING_URL + "hint")
                    .thenApply(res -> ServerHint.fromCbor(CborObject.fromByteArray(res)));
        }

        @Override
        public CompletableFuture<Optional<PublicKeyHash>> lookup(String username, Multihash server) {
            return poster.get(Constants.IDENTITY_ROUTING_URL + "lookup?username=" + username + "&server=" + new Cid(1, Cid.Codec.LibP2pKey, server.type, server.getHash()))
                    .thenApply(res -> {
                        CborObject cbor = CborObject.fromByteArray(res);
                        return cbor instanceof CborObject.CborNull ? Optional.empty() : Optional.of(PublicKeyHash.fromCbor(cbor));
                    });
        }

        @Override
        public CompletableFuture<List<String>> addHint(PublicKeyHash user, byte[] signedTime, ServerHint hint, Optional<PublicKeyHash> identity) {
            SortedMap<String, Cborable> m = new TreeMap<>();
            m.put("t", new CborObject.CborByteArray(signedTime));
            m.put("h", hint);
            identity.ifPresent(i -> m.put("i", i));
            return poster.post(Constants.IDENTITY_ROUTING_URL + "add-hint?identity=" + user, CborObject.CborMap.build(m).serialize(), false)
                    .thenApply(res -> ((CborObject.CborList) CborObject.fromByteArray(res)).value.stream()
                            .map(c -> ((CborObject.CborString) c).value)
                            .collect(Collectors.toList()));
        }
    }

    /** A client uses its home server's routing log only once the server says it runs one, so a client newer than its
     *  server treats every identity as never rotated, as the server does.
     */
    static IdentityRouting ifRunning(IdentityRouting server) {
        return new IfRunning(server);
    }

    class IfRunning implements IdentityRouting {
        private final IdentityRouting server;
        private volatile CompletableFuture<Boolean> running;

        IfRunning(IdentityRouting server) {
            this.server = server;
        }

        @Override
        public CompletableFuture<Boolean> runsLog() {
            CompletableFuture<Boolean> r = running;
            if (r != null && ! r.isCompletedExceptionally())
                return r;
            CompletableFuture<Boolean> asked = server.runsLog();
            running = asked;
            return asked;
        }

        @Override
        public CompletableFuture<Boolean> recoveryOpen() {
            return runsLog().thenCompose(r -> routing(r).recoveryOpen());
        }

        private IdentityRouting routing(boolean running) {
            return running ? server : DISABLED;
        }

        @Override
        public CompletableFuture<Status> status(PublicKeyHash identity) {
            return runsLog().thenCompose(r -> routing(r).status(identity));
        }

        @Override
        public CompletableFuture<Boolean> commit(IdentityInception inception, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy) {
            return runsLog().thenCompose(r -> routing(r).commit(inception, wrapped, copy));
        }

        @Override
        public CompletableFuture<Boolean> addRecoveryCopy(PublicKeyHash identity, byte[] signedCopy) {
            return runsLog().thenCompose(r -> routing(r).addRecoveryCopy(identity, signedCopy));
        }

        @Override
        public CompletableFuture<RecoveryData> recoveryData(PublicKeyHash identity, PublicSigningKey next, byte[] signedRequest) {
            return runsLog().thenCompose(r -> routing(r).recoveryData(identity, next, signedRequest));
        }

        @Override
        public CompletableFuture<Boolean> recover(PublicKeyHash identity, IdentityRotation rotation, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy) {
            return runsLog().thenCompose(r -> routing(r).recover(identity, rotation, wrapped, copy));
        }

        @Override
        public CompletableFuture<Boolean> move(PublicKeyHash identity, IdentityMove move) {
            return runsLog().thenCompose(r -> routing(r).move(identity, move));
        }

        @Override
        public CompletableFuture<Approval> approveRotation(ApprovalRequest request) {
            return server.approveRotation(request);
        }

        @Override
        public CompletableFuture<List<SignedRecord>> records(PublicKeyHash identity) {
            return runsLog().thenCompose(r -> routing(r).records(identity));
        }

        @Override
        public CompletableFuture<List<SignedRecord>> rotations(PublicKeyHash identity) {
            return runsLog().thenCompose(r -> routing(r).rotations(identity));
        }

        @Override
        public CompletableFuture<ServerHint> hint() {
            return runsLog().thenCompose(r -> routing(r).hint());
        }

        @Override
        public CompletableFuture<Optional<PublicKeyHash>> lookup(String username, Multihash server) {
            return runsLog().thenCompose(r -> routing(r).lookup(username, server));
        }

        @Override
        public CompletableFuture<List<String>> addHint(PublicKeyHash user, byte[] signedTime, ServerHint hint, Optional<PublicKeyHash> identity) {
            return runsLog().thenCompose(r -> routing(r).addHint(user, signedTime, hint, identity));
        }
    }
}
