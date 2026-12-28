package peergos.shared.corenode;

import peergos.shared.cbor.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.routing.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

/** A home server's word, given after the user's login and second factor checked there, that an account it hosts is
 *  rotating its Ed25519 identity to the given key. The PKI takes such a rotation only with one, as the old key alone
 *  no longer proves anything. It travels as the token of the chain update.
 */
public class RotationApproval implements Cborable {
    public static final String CONTEXT = "peergos/pki/v1/rotation-approval";
    public static final String TOKEN_PREFIX = "rotation-approval:";
    public static final long VALID_MILLIS = 24 * 3600_000L;

    public final String username;
    public final PublicKeyHash newOwner;
    /** The hash of the chain this extends, so it can't be replayed onto a chain changed since. */
    public final byte[] chain;
    public final long time;
    public final byte[] signature;

    public RotationApproval(String username, PublicKeyHash newOwner, byte[] chain, long time, byte[] signature) {
        this.username = username;
        this.newOwner = newOwner;
        this.chain = chain;
        this.time = time;
        this.signature = signature;
    }

    private static byte[] signedBytes(String username, PublicKeyHash newOwner, byte[] chain, long time) {
        SortedMap<String, Cborable> m = new TreeMap<>();
        m.put("u", new CborObject.CborString(username));
        m.put("o", newOwner);
        m.put("c", new CborObject.CborByteArray(chain));
        m.put("t", new CborObject.CborLong(time));
        return CborObject.CborMap.build(m).serialize();
    }

    public static CompletableFuture<RotationApproval> sign(String username, PublicKeyHash newOwner, byte[] chain, long time, SecretSigningKey server) {
        return Signing.sign(server, CONTEXT, signedBytes(username, newOwner, chain, time))
                .thenApply(sig -> new RotationApproval(username, newOwner, chain, time, sig));
    }

    /** Whether this approves this username's chain, as it is, moving to this key, now, signed by this server key. */
    public CompletableFuture<Boolean> approves(String username, PublicKeyHash newOwner, byte[] chain, long now, PublicSigningKey server) {
        if (! this.username.equals(username) || ! this.newOwner.equals(newOwner) || ! Arrays.equals(this.chain, chain)
                || Math.abs(now - time) > VALID_MILLIS)
            return Futures.of(false);
        return Signing.verify(server, CONTEXT, signedBytes(username, newOwner, chain, time), signature);
    }

    public String toToken() {
        return TOKEN_PREFIX + ArrayOps.bytesToHex(serialize());
    }

    public static Optional<RotationApproval> fromToken(String token) {
        if (token == null || ! token.startsWith(TOKEN_PREFIX))
            return Optional.empty();
        try {
            return Optional.of(fromCbor(CborObject.fromByteArray(ArrayOps.hexToBytes(token.substring(TOKEN_PREFIX.length())))));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    @Override
    public CborObject toCbor() {
        SortedMap<String, Cborable> m = new TreeMap<>();
        m.put("u", new CborObject.CborString(username));
        m.put("o", newOwner);
        m.put("c", new CborObject.CborByteArray(chain));
        m.put("t", new CborObject.CborLong(time));
        m.put("s", new CborObject.CborByteArray(signature));
        return CborObject.CborMap.build(m);
    }

    public static RotationApproval fromCbor(Cborable cbor) {
        CborObject.CborMap m = (CborObject.CborMap) cbor;
        if (m.getByteArray("s").length > 64)
            throw new IllegalStateException("Signature too large");
        if (m.getByteArray("c").length > 32)
            throw new IllegalStateException("Chain hash too large");
        return new RotationApproval(m.getString("u"), m.get("o", PublicKeyHash::fromCbor), m.getByteArray("c"), m.getLong("t"), m.getByteArray("s"));
    }
}
