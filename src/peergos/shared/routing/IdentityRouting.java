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

    CompletableFuture<Status> status(PublicKeyHash identity);

    /** The inception, with the recovery keypair wrapped by the recovery key and a first recovery copy. */
    CompletableFuture<Boolean> commit(IdentityInception inception, RecoveryCopy.WrappedKey wrapped, RecoveryCopy copy);

    /** Commits a legacy Ed25519 identity to the SLH-DSA key a migration inception names, once the user's login data
     *  key and second factor check on the server the legacy identity names, as Ed25519 alone no longer proves who
     *  the user is.
     *
     * @return a second factor to answer and resend the migration with, or nothing once it is taken
     */
    CompletableFuture<Optional<MultiFactorAuthRequest>> migrate(Migration migration);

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

    /** The identity's records, for a client to find its current key itself. */
    CompletableFuture<List<SignedRecord>> records(PublicKeyHash identity);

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
        public CompletableFuture<Optional<MultiFactorAuthRequest>> migrate(Migration migration) {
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

        public Status(boolean running, boolean committed, boolean listed, Optional<Multihash> server, Optional<PublicBoxingKey> recoveryKey) {
            this.running = running;
            this.committed = committed;
            this.listed = listed;
            this.server = server;
            this.recoveryKey = recoveryKey;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> m = new TreeMap<>();
            m.put("r", new CborObject.CborBoolean(running));
            m.put("c", new CborObject.CborBoolean(committed));
            m.put("l", new CborObject.CborBoolean(listed));
            server.ifPresent(s -> m.put("s", new CborObject.CborByteArray(s.toBytes())));
            recoveryKey.ifPresent(k -> m.put("k", k));
            return CborObject.CborMap.build(m);
        }

        public static Status fromCbor(Cborable cbor) {
            CborObject.CborMap m = RoutingCbor.map(cbor, "IdentityRouting.Status");
            return new Status(m.getBoolean("r"), m.getBoolean("c"), m.getBoolean("l"),
                    m.getOptional("s", c -> Multihash.decode(((CborObject.CborByteArray) c).value)),
                    m.getOptional("k", PublicBoxingKey::fromCbor));
        }
    }

    /** A migration inception, with what a commit carries, and the login the server checks before admitting it. */
    class Migration implements Cborable {
        public final IdentityInception inception;
        public final RecoveryCopy.WrappedKey wrapped;
        public final RecoveryCopy copy;
        public final String username;
        public final PublicSigningKey loginKey;
        /** The time, signed by the login key, as a login signs it. */
        public final byte[] auth;
        public final Optional<MultiFactorAuthResponse> mfa;

        public Migration(IdentityInception inception,
                         RecoveryCopy.WrappedKey wrapped,
                         RecoveryCopy copy,
                         String username,
                         PublicSigningKey loginKey,
                         byte[] auth,
                         Optional<MultiFactorAuthResponse> mfa) {
            this.inception = inception;
            this.wrapped = wrapped;
            this.copy = copy;
            this.username = username;
            this.loginKey = loginKey;
            this.auth = auth;
            this.mfa = mfa;
        }

        public Migration withAuth(byte[] auth, MultiFactorAuthResponse mfa) {
            return new Migration(inception, wrapped, copy, username, loginKey, auth, Optional.of(mfa));
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> m = new TreeMap<>();
            m.put("r", inception);
            m.put("w", wrapped);
            m.put("c", copy);
            m.put("u", new CborObject.CborString(username));
            m.put("k", loginKey);
            m.put("a", new CborObject.CborByteArray(auth));
            mfa.ifPresent(f -> m.put("f", f));
            return CborObject.CborMap.build(m);
        }

        public static Migration fromCbor(Cborable cbor) {
            CborObject.CborMap m = RoutingCbor.map(cbor, "IdentityRouting.Migration");
            return new Migration(IdentityInception.fromCbor(m.get("r")),
                    RecoveryCopy.WrappedKey.fromCbor(m.get("w")),
                    RecoveryCopy.fromCbor(m.get("c")),
                    m.getString("u"),
                    PublicSigningKey.fromCbor(m.get("k")),
                    m.getByteArray("a"),
                    m.getOptional("f", MultiFactorAuthResponse::fromCbor));
        }
    }

    static CborObject.CborMap secondFactor(Optional<MultiFactorAuthRequest> req) {
        SortedMap<String, Cborable> m = new TreeMap<>();
        req.ifPresent(r -> m.put("f", r));
        return CborObject.CborMap.build(m);
    }

    /** What the next key signs to fetch the recovery data, bound to the identity and the time against replay. */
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
        public CompletableFuture<Optional<MultiFactorAuthRequest>> migrate(Migration migration) {
            return poster.post(Constants.IDENTITY_ROUTING_URL + "migrate", migration.serialize(), false)
                    .thenApply(res -> ((CborObject.CborMap) CborObject.fromByteArray(res))
                            .getOptional("f", MultiFactorAuthRequest::fromCbor));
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
        public CompletableFuture<List<SignedRecord>> records(PublicKeyHash identity) {
            return poster.get(Constants.IDENTITY_ROUTING_URL + "records?identity=" + identity)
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
}
