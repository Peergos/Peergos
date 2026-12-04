package peergos.shared.routing;

import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;

import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

/** IdentityInception { identity K0, providers, next H(K1), legacy? } signed by K0, plus an admission (remove-pki §4.1).
 *  An account still on a legacy Ed25519 identity migrates with one naming that key, which signs over the body too,
 *  and which only one of the legacy identity's own servers may admit, as Ed25519 alone no longer proves anything.
 */
public class IdentityInception extends SignedRecord implements Establishment {
    public final PublicSigningKey identity;
    public final List<Multihash> providers;
    public final byte[] next;
    public final Optional<PublicSigningKey> legacy;
    public final Optional<byte[]> legacySignature;
    public final Optional<Admission> admission;

    public IdentityInception(PublicSigningKey identity,
                             List<Multihash> providers,
                             byte[] next,
                             Optional<PublicSigningKey> legacy,
                             byte[] signature,
                             Optional<byte[]> legacySignature,
                             Optional<Admission> admission) {
        super(signature);
        this.identity = identity;
        this.providers = Collections.unmodifiableList(new ArrayList<>(providers));
        this.next = next;
        this.legacy = legacy;
        this.legacySignature = legacySignature;
        this.admission = admission;
    }

    public IdentityInception(PublicSigningKey identity, List<Multihash> providers, byte[] next, byte[] signature, Optional<Admission> admission) {
        this(identity, providers, next, Optional.empty(), signature, Optional.empty(), admission);
    }

    public static CompletableFuture<IdentityInception> build(SigningKeyPair identity,
                                                             List<Multihash> providers,
                                                             PublicSigningKey nextKey,
                                                             Hasher hasher) {
        return hasher.sha256(nextKey.serialize())
                .thenCompose(next -> {
                    IdentityInception unsigned = new IdentityInception(identity.publicSigningKey, providers, next, new byte[0], Optional.empty());
                    return Signing.sign(identity.secretSigningKey, unsigned.context(), unsigned.body().toByteArray())
                            .thenApply(sig -> new IdentityInception(identity.publicSigningKey, providers, next, sig, Optional.empty()));
                });
    }

    /** An inception for a new SLH-DSA key that a legacy Ed25519 identity migrates to. */
    public static CompletableFuture<IdentityInception> migration(SigningKeyPair identity,
                                                                 SigningKeyPair legacy,
                                                                 List<Multihash> providers,
                                                                 PublicSigningKey nextKey,
                                                                 Hasher hasher) {
        return hasher.sha256(nextKey.serialize())
                .thenCompose(next -> {
                    IdentityInception unsigned = new IdentityInception(identity.publicSigningKey, providers, next,
                            Optional.of(legacy.publicSigningKey), new byte[0], Optional.empty(), Optional.empty());
                    byte[] body = unsigned.body().toByteArray();
                    return Signing.sign(identity.secretSigningKey, unsigned.context(), body)
                            .thenCompose(sig -> Signing.sign(legacy.secretSigningKey, Signing.IDENTITY_MIGRATION, body)
                                    .thenApply(legacySig -> new IdentityInception(identity.publicSigningKey, providers, next,
                                            Optional.of(legacy.publicSigningKey), sig, Optional.of(legacySig), Optional.empty())));
                });
    }

    public IdentityInception withAdmission(Admission admission) {
        return new IdentityInception(identity, providers, next, legacy, signature, legacySignature, Optional.of(admission));
    }

    public PublicKeyHash identityHash() {
        return ContentAddressedStorage.hashKey(identity);
    }

    /** The identity this inception is for: the legacy one it migrates, if any, or its own key's. */
    public PublicKeyHash subjectHash() {
        return legacy.map(ContentAddressedStorage::hashKey).orElseGet(this::identityHash);
    }

    public CompletableFuture<Boolean> verifyLegacySignature() {
        if (legacy.isEmpty())
            return Futures.of(true);
        return Signing.verify(legacy.get(), Signing.IDENTITY_MIGRATION, body().toByteArray(), legacySignature.get());
    }

    public Multihash admittingServer() {
        return providers.get(0);
    }

    @Override
    public PublicSigningKey key() {
        return identity;
    }

    @Override
    public byte[] next() {
        return next;
    }

    @Override
    public CborObject.CborMap body() {
        Map<String, Cborable> m = new TreeMap<>();
        m.put("k", identity.toCbor());
        m.put("p", RoutingCbor.peerIds(providers));
        m.put("n", new CborObject.CborByteArray(next));
        legacy.ifPresent(k -> m.put("l", k.toCbor()));
        return CborObject.CborMap.build(m);
    }

    @Override
    public String context() {
        return Signing.IDENTITY_INCEPTION;
    }

    @Override
    public PublicSigningKey signer() {
        return identity;
    }

    @Override
    protected PublicSigningKey.Type keyType() {
        return Bounds.IDENTITY_KEY_TYPE;
    }

    @Override
    protected List<? extends Cborable> keys() {
        return Collections.singletonList(identity);
    }

    @Override
    protected void checkFields() {
        Bounds.checkProviders(providers);
        Bounds.checkCommitment(next);
        admission.ifPresent(Bounds::checkAdmission);
        if (legacy.isPresent() != legacySignature.isPresent())
            throw new IllegalStateException("A migration needs the legacy key's signature, and only a migration has one");
        if (legacy.isPresent())
            Bounds.checkMigration(legacy.get(), legacySignature.get());
    }

    @Override
    public CborObject toCbor() {
        SortedMap<String, Cborable> m = envelope();
        admission.ifPresent(a -> m.put("a", a));
        legacySignature.ifPresent(sig -> m.put("m", new CborObject.CborByteArray(sig)));
        return CborObject.CborMap.build(m);
    }

    public static IdentityInception fromCbor(Cborable cbor) {
        CborObject.CborMap m = RoutingCbor.map(cbor, "IdentityInception");
        CborObject.CborMap body = RoutingCbor.map(m.get("b"), "IdentityInception body");
        return new IdentityInception(PublicSigningKey.fromCbor(body.get("k")),
                RoutingCbor.peerIds(body.get("p")),
                body.getByteArray("n"),
                body.getOptional("l", PublicSigningKey::fromCbor),
                m.getByteArray("s"),
                m.getOptional("m", c -> ((CborObject.CborByteArray) c).value),
                m.getOptional("a", Admission::fromCbor));
    }
}
