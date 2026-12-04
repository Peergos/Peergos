package peergos.shared.crypto.asymmetric.slhdsa;

import peergos.shared.cbor.*;
import peergos.shared.crypto.asymmetric.PublicSigningKey;
import peergos.shared.crypto.asymmetric.SigningDomain;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

/** An SLH-DSA-SHA2-128f key, for identities. The signing domain is the FIPS 205 context, so a signature for one
 *  domain doesn't verify in another. Signed messages are signature || message.
 */
public class SlhdsaPublicKey implements PublicSigningKey {

    private final byte[] publicKey;
    private final Slhdsa provider;

    public SlhdsaPublicKey(byte[] publicKey, Slhdsa provider) {
        if (publicKey.length != Slhdsa.PUBLIC_KEY_BYTES)
            throw new IllegalStateException("Invalid SLH-DSA public key size: " + publicKey.length);
        this.publicKey = publicKey;
        this.provider = provider;
    }

    @Override
    public Type type() {
        return Type.SlhdsaSha2_128f;
    }

    static byte[] context(SigningDomain domain) {
        return domain.label.getBytes();
    }

    @Override
    public CompletableFuture<byte[]> unsignMessage(byte[] signed, SigningDomain domain) {
        if (provider == null)
            throw new IllegalStateException("Uninitialized crypto-implementation: call peergos.shared.Crypto::init");
        if (signed.length < Slhdsa.SIGNATURE_BYTES)
            return Futures.errored(new IllegalStateException("Invalid signature"));
        byte[] signature = Arrays.copyOfRange(signed, 0, Slhdsa.SIGNATURE_BYTES);
        byte[] message = Arrays.copyOfRange(signed, Slhdsa.SIGNATURE_BYTES, signed.length);
        return provider.verify(signature, message, context(domain), publicKey)
                .thenApply(valid -> {
                    if (! valid)
                        throw new IllegalStateException("Invalid signature");
                    return message;
                });
    }

    @Override
    public CborObject toCbor() {
        return new CborObject.CborList(Arrays.asList(new CborObject.CborLong(type().value), new CborObject.CborByteArray(publicKey)));
    }

    public static SlhdsaPublicKey fromCbor(Cborable cbor, Slhdsa provider) {
        if (! (cbor instanceof CborObject.CborList))
            throw new IllegalStateException("Invalid cbor for SlhdsaPublicKey! " + cbor);
        CborObject.CborByteArray key = (CborObject.CborByteArray) ((CborObject.CborList) cbor).value.get(1);
        return new SlhdsaPublicKey(key.value, provider);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        return Arrays.equals(publicKey, ((SlhdsaPublicKey) o).publicKey);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(publicKey);
    }

    @Override
    public String toString() {
        return Base64.getEncoder().encodeToString(serialize());
    }
}
