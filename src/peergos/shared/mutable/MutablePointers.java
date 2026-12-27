package peergos.shared.mutable;

import peergos.shared.cbor.CborObject;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.MaybeMultihash;
import peergos.shared.storage.ContentAddressedStorage;
import peergos.shared.storage.PointerCasException;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

public interface MutablePointers {

    /** Update the hash that a public key maps to (doing a cas with the existing value)
     *
     * @param owner The owner of this signing key
     * @param writer The public signing key
     * @param writerSignedBtreeRootHash the signed serialization of the HashCasPair
     * @return True when successfully completed
     */
    CompletableFuture<Boolean> setPointer(PublicKeyHash owner, PublicKeyHash writer, byte[] writerSignedBtreeRootHash);

    /** Atomically update the hashes for a set of writers under the same owner.
     *  All updates succeed or none do.
     */
    CompletableFuture<Boolean> setPointers(PublicKeyHash owner, List<SignedPointerUpdate> updates);

    default CompletableFuture<Boolean> setPointer(PublicKeyHash owner, SigningPrivateKeyAndPublicHash writer, PointerUpdate casUpdate) {
        return writer.secret.signMessage(casUpdate.serialize(), SigningDomain.POINTER)
                .thenCompose(signed -> setPointer(owner, writer.publicKeyHash, signed));
    }

    /** Note pointer updates that have already been applied by another route - a bulk commit, which
     *  carries its blocks and its pointer updates in one call - so that any cache of them stays true.
     */
    default void recordApplied(PublicKeyHash owner, List<SignedPointerUpdate> updates) {}

    /** Get the current hash a public key maps to
     *
     * @param writer The public signing key
     * @return The signed cas of the pointer from its previous value to its current value
     */
    CompletableFuture<Optional<byte[]>> getPointer(PublicKeyHash owner, PublicKeyHash writer);

    /**
     * Get the latest pointer state for a writer-key.
     * @param writer
     * @param ipfs
     * @return
     */
    default CompletableFuture<PointerUpdate> getPointerTarget(PublicKeyHash owner, PublicKeyHash writer, ContentAddressedStorage ipfs) {
        return getPointer(owner, writer)
                .thenCompose(current -> current.isPresent() ?
                        parsePointerTarget(current.get(), owner, writer, ipfs) :
                        Futures.of(PointerUpdate.empty()));
    }

    /** The source of committed state, bypassing any local write buffer. Retrievals which must not
     *  observe in-flight local writes use this.
     */
    default MutablePointers committed() {
        return this;
    }

    MutablePointers clearCache();

    static CompletableFuture<PointerUpdate> parsePointerTarget(byte[] pointerCas,
                                                               PublicKeyHash owner,
                                                               PublicKeyHash writerKeyHash,
                                                               ContentAddressedStorage ipfs) {
        return ipfs.getSigningKey(owner, writerKeyHash)
                .thenCompose(writerOpt -> priorKeys(owner, writerKeyHash, ipfs)
                        .thenCompose(prior -> writerOpt.map(writerKey -> unsignStored(pointerCas, writerKey, prior)
                                        .thenApply(signed -> PointerUpdate.fromCbor(CborObject.fromByteArray(signed))))
                                .orElse(Futures.of(PointerUpdate.empty()))));
    }

    /** For an identity's own pointer, every key it had before its current one, newest first, the key in its hash
     *  last: one of them signed what was stored before its latest rotation.
     */
    static CompletableFuture<List<PublicSigningKey>> priorKeys(PublicKeyHash owner, PublicKeyHash writer, ContentAddressedStorage ipfs) {
        if (! owner.equals(writer))
            return Futures.of(Collections.emptyList());
        return ipfs.identityKeys().chain(owner).thenCompose(chain -> ipfs.getInlineSigningKey(owner, writer).thenApply(inline -> {
            List<PublicSigningKey> res = new ArrayList<>();
            for (int i = chain.size() - 2; i >= 0; i--)
                res.add(chain.get(i));
            inline.filter(k -> ! res.contains(k)).ifPresent(res::add);
            return res;
        }));
    }

    /** A stored pointer was checked when it was written, which for an identity that has rotated since was against
     *  its key of the time, so any of its keys reads it. Only a new update must be signed by the current key.
     */
    static CompletableFuture<byte[]> unsignStored(byte[] signed, PublicSigningKey key, List<PublicSigningKey> prior) {
        CompletableFuture<byte[]> res = key.unsignMessage(signed, SigningDomain.POINTER);
        for (PublicSigningKey p : prior)
            if (! p.equals(key)) {
                CompletableFuture<byte[]> before = res;
                res = Futures.asyncExceptionally(() -> before, t -> p.unsignMessage(signed, SigningDomain.POINTER));
            }
        return res;
    }

    static CompletableFuture<Boolean> isValidUpdate(PublicSigningKey writerKey, Optional<byte[]> current, byte[] writerSignedBtreeRootHash) {
        return isValidUpdate(writerKey, Collections.emptyList(), current, writerSignedBtreeRootHash);
    }

    static CompletableFuture<Boolean> isValidUpdate(PublicSigningKey writerKey,
                                                    List<PublicSigningKey> priorKey,
                                                    Optional<byte[]> current,
                                                    byte[] writerSignedBtreeRootHash) {
        return writerKey.unsignMessage(writerSignedBtreeRootHash, SigningDomain.POINTER).thenCompose(bothHashes -> {
            PointerUpdate cas = PointerUpdate.fromCbor(CborObject.fromByteArray(bothHashes));
            return isValidUpdate(writerKey, priorKey, current, cas.original, cas.sequence);
        });
    }

    static CompletableFuture<Boolean> isValidUpdate(PublicSigningKey writerKey,
                                                    Optional<byte[]> current,
                                                    MaybeMultihash claimedCurrentHash,
                                                    Optional<Long> newSequence) {
        return isValidUpdate(writerKey, Collections.emptyList(), current, claimedCurrentHash, newSequence);
    }

    static CompletableFuture<Boolean> isValidUpdate(PublicSigningKey writerKey,
                                                    List<PublicSigningKey> priorKey,
                                                    Optional<byte[]> current,
                                                    MaybeMultihash claimedCurrentHash,
                                                    Optional<Long> newSequence) {
        Optional<CompletableFuture<PointerUpdate>> decoded = current.map(signed ->
                unsignStored(signed, writerKey, priorKey)
                        .thenApply(msg -> PointerUpdate.fromCbor(CborObject.fromByteArray(msg))));
        return decoded.map(f -> f.thenApply(p -> p.updated)).orElse(Futures.of(MaybeMultihash.empty()))
                .thenCompose(existing -> decoded.map(f -> f.thenApply(p -> p.sequence))
                        .orElse(Futures.of(Optional.empty()))
                        .thenCompose(currentSequence -> {
                            // check CAS [current hash, new hash]
                            boolean validSequence = currentSequence.isEmpty() || (newSequence.isPresent() && newSequence.get() > currentSequence.get());
                            if (!existing.equals(claimedCurrentHash))
                                return Futures.errored(new PointerCasException(existing, currentSequence, claimedCurrentHash));
                            if (!validSequence)
                                return Futures.errored(new IllegalStateException("Invalid sequence number update in mutable pointer: " + currentSequence + " => " + newSequence));
                            return Futures.of(true);
                        }));
    }
}
