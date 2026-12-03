package peergos.shared.crypto.asymmetric.slhdsa;

import peergos.shared.cbor.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

/** The 48 byte seed SK.seed || SK.prf || PK.seed; PK.root is recomputed when signing */
public class SlhdsaSecretKey implements SecretSigningKey {

    private final byte[] seed;
    private final Slhdsa provider;

    public SlhdsaSecretKey(byte[] seed, Slhdsa provider) {
        if (seed.length != Slhdsa.SEED_BYTES)
            throw new IllegalStateException("Invalid SLH-DSA seed size: " + seed.length);
        this.seed = seed;
        this.provider = provider;
    }

    @Override
    public PublicSigningKey.Type type() {
        return PublicSigningKey.Type.SlhdsaSha2_128f;
    }

    public SlhdsaPublicKey publicKey() {
        return new SlhdsaPublicKey(provider.publicKey(seed), provider);
    }

    @Override
    @SuppressWarnings("unusable-by-js")
    public CompletableFuture<byte[]> signMessage(byte[] message, SigningDomain domain) {
        return signatureOnly(message, domain)
                .thenApply(sig -> ArrayOps.concat(sig, message));
    }

    @Override
    @SuppressWarnings("unusable-by-js")
    public CompletableFuture<byte[]> signatureOnly(byte[] message, SigningDomain domain) {
        return provider.sign(message, SlhdsaPublicKey.context(domain), seed)
                .thenApply(sig -> {
                    if (sig.length != Slhdsa.SIGNATURE_BYTES)
                        throw new IllegalStateException("Invalid SLH-DSA signature size: " + sig.length);
                    return sig;
                });
    }

    @Override
    public CborObject toCbor() {
        return new CborObject.CborList(Arrays.asList(new CborObject.CborLong(type().value), new CborObject.CborByteArray(seed)));
    }

    public static SlhdsaSecretKey fromCbor(Cborable cbor, Slhdsa provider) {
        if (! (cbor instanceof CborObject.CborList))
            throw new IllegalStateException("Invalid cbor for SlhdsaSecretKey! " + cbor);
        CborObject.CborByteArray seed = (CborObject.CborByteArray) ((CborObject.CborList) cbor).value.get(1);
        return new SlhdsaSecretKey(seed.value, provider);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        return Arrays.equals(seed, ((SlhdsaSecretKey) o).seed);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(seed);
    }
}
