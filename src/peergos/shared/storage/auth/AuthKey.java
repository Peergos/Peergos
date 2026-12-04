package peergos.shared.storage.auth;

import peergos.shared.cbor.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.random.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.util.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** A symmetric key that authorises an owner's time-limited reads on their home server, registered there once with
 *  a signature from their identity. Requests carry an S3 v4 signature keyed by it rather than an identity
 *  signature, which for a post-quantum identity is too big for a URL and too slow to make per request.
 */
public class AuthKey {
    public static final int ID_BYTES = 16, SECRET_BYTES = 32;
    public static final long MAX_LIFETIME_MILLIS = 7 * 24 * 3600 * 1000L;
    /** The error for a key the server doesn't hold, or no longer accepts: register a new one */
    public static final String UNKNOWN = "Unknown auth key";
    private static final String REGION = "peergos";

    public final byte[] id, secret;
    public final long expiryMillis;

    public AuthKey(byte[] id, byte[] secret, long expiryMillis) {
        if (id.length != ID_BYTES || secret.length != SECRET_BYTES)
            throw new IllegalStateException("Invalid auth key!");
        this.id = id;
        this.secret = secret;
        this.expiryMillis = expiryMillis;
    }

    public static AuthKey random(SafeRandom random, long expiryMillis) {
        return new AuthKey(random.randomBytes(ID_BYTES), random.randomBytes(SECRET_BYTES), expiryMillis);
    }

    public boolean expiresWithin(long millis) {
        return System.currentTimeMillis() + millis >= expiryMillis;
    }

    public CompletableFuture<byte[]> register(PublicKeyHash owner, Multihash server, SecretSigningKey identity) {
        Registration reg = new Registration(owner, id, secret, server, System.currentTimeMillis(), expiryMillis);
        return identity.signMessage(reg.serialize(), SigningDomain.AUTH_KEY);
    }

    /** Auth for a request to path, as a time-limited verifier accepts in place of an identity signature */
    public CompletableFuture<byte[]> sign(PublicKeyHash owner, String path, Hasher h) {
        return sign(owner, path, new TreeMap<>(), h);
    }

    public CompletableFuture<byte[]> sign(PublicKeyHash owner, String path, SortedMap<String, String> params, Hasher h) {
        long now = System.currentTimeMillis();
        return computeSignature(id, secret, owner, path, params, now, h)
                .thenApply(sig -> new RequestAuth(id, now, sig).serialize());
    }

    public static CompletableFuture<byte[]> computeSignature(byte[] id,
                                                             byte[] secret,
                                                             PublicKeyHash owner,
                                                             String path,
                                                             SortedMap<String, String> params,
                                                             long millis,
                                                             Hasher h) {
        if (params.containsKey("t"))
            throw new IllegalStateException("Reserved param name");
        Map<String, String> query = new TreeMap<>(params);
        query.put("t", Long.toString(millis));
        S3Request req = new S3Request("GET", owner.toString(), path, S3Request.UNSIGNED, Optional.empty(),
                Optional.empty(), false, false, query, new TreeMap<>(), ArrayOps.bytesToHex(id), REGION,
                datetime(millis));
        return S3Request.computeSignature(req, ArrayOps.bytesToHex(secret), h)
                .thenApply(ArrayOps::hexToBytes);
    }

    // the GWT emulation of LocalDateTime has no time of day getters
    private static String datetime(long millis) {
        long seconds = millis / 1000;
        int ofDay = (int) (seconds % 86400);
        String date = LocalDate.ofEpochDay(seconds / 86400).toString().replace("-", "");
        return date + "T" + pad(ofDay / 3600) + pad(ofDay / 60 % 60) + pad(ofDay % 60) + "Z";
    }

    private static String pad(int v) {
        return v < 10 ? "0" + v : "" + v;
    }

    /** What the identity signs to register a key with one server */
    public static class Registration implements Cborable {
        public final PublicKeyHash owner;
        public final byte[] id, secret;
        public final Multihash server;
        public final long createdMillis, expiryMillis;

        public Registration(PublicKeyHash owner, byte[] id, byte[] secret, Multihash server, long createdMillis, long expiryMillis) {
            this.owner = owner;
            this.id = id;
            this.secret = secret;
            this.server = server;
            this.createdMillis = createdMillis;
            this.expiryMillis = expiryMillis;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("o", owner);
            state.put("i", new CborObject.CborByteArray(id));
            state.put("k", new CborObject.CborByteArray(secret));
            state.put("s", new CborObject.CborByteArray(server.toBytes()));
            state.put("c", new CborObject.CborLong(createdMillis));
            state.put("e", new CborObject.CborLong(expiryMillis));
            return CborObject.CborMap.build(state);
        }

        public static Registration fromCbor(Cborable cbor) {
            if (! (cbor instanceof CborObject.CborMap))
                throw new IllegalStateException("Invalid cbor for auth key registration! " + cbor);
            CborObject.CborMap m = (CborObject.CborMap) cbor;
            return new Registration(m.get("o", PublicKeyHash::fromCbor), m.getByteArray("i"), m.getByteArray("k"),
                    Cid.cast(m.getByteArray("s")), m.getLong("c"), m.getLong("e"));
        }
    }

    /** The auth a request carries */
    public static class RequestAuth implements Cborable {
        public final byte[] keyId;
        public final long millis;
        public final byte[] signature;

        public RequestAuth(byte[] keyId, long millis, byte[] signature) {
            this.keyId = keyId;
            this.millis = millis;
            this.signature = signature;
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("a", new CborObject.CborByteArray(keyId));
            state.put("t", new CborObject.CborLong(millis));
            state.put("s", new CborObject.CborByteArray(signature));
            return CborObject.CborMap.build(state);
        }

        /** Empty unless auth is one of these, rather than an identity signature */
        public static Optional<RequestAuth> parse(byte[] auth) {
            try {
                CborObject cbor = CborObject.fromByteArray(auth);
                if (! (cbor instanceof CborObject.CborMap))
                    return Optional.empty();
                CborObject.CborMap m = (CborObject.CborMap) cbor;
                if (! m.keySet().equals(new HashSet<>(Arrays.asList("a", "s", "t"))))
                    return Optional.empty();
                byte[] keyId = m.getByteArray("a");
                if (keyId.length != ID_BYTES)
                    return Optional.empty();
                return Optional.of(new RequestAuth(keyId, m.getLong("t"), m.getByteArray("s")));
            } catch (RuntimeException e) {
                return Optional.empty();
            }
        }
    }
}
