package peergos.server.corenode;

import peergos.shared.corenode.CoreNode;
import peergos.server.crypto.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.asymmetric.mldsa.*;
import peergos.shared.crypto.asymmetric.slhdsa.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.mutable.*;
import peergos.shared.social.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

public class UserRepository implements SocialNetwork, MutablePointers {
    private static final int MAX_POINTER_PAYLOAD = 2 + 2*36 + 9; // 2 cids + 2 (cbor list[3]) + cbor long
    public static final int MAX_POINTER_SIZE = TweetNaCl.SIGNATURE_SIZE_BYTES + MAX_POINTER_PAYLOAD;

    public static final int MAX_HYBRID_POINTER_SIZE = HybridEd25519MLDSAPublicKey.SIGNATURE_SIZE_BYTES + MAX_POINTER_PAYLOAD;

    public static final int MAX_SLHDSA_POINTER_SIZE = Slhdsa.SIGNATURE_BYTES + MAX_POINTER_PAYLOAD;

    /** The most any writer's signed pointer update can be */
    public static final int MAX_SIGNED_POINTER_SIZE = Math.max(MAX_HYBRID_POINTER_SIZE, MAX_SLHDSA_POINTER_SIZE);

    public static int maxPointerSize(PublicSigningKey writer) {
        switch (writer.type()) {
            case HybridEd25519MLDSA: return MAX_HYBRID_POINTER_SIZE;
            case SlhdsaSha2_128f: return MAX_SLHDSA_POINTER_SIZE;
            default: return MAX_POINTER_SIZE;
        }
    }

    private final DeletableContentAddressedStorage ipfs;
    private final JdbcIpnsAndSocial store;
    private final List<Multihash> us;
    private final Hasher hasher;
    private final TimeLimitedAuth auth;
    // for follow requests, which only the current identity reads or removes
    private final Optional<CoreNode> pki;

    public UserRepository(DeletableContentAddressedStorage ipfs, JdbcIpnsAndSocial store, Hasher hasher, TimeLimitedAuth auth, Optional<CoreNode> pki) {
        this.pki = pki;
        this.ipfs = ipfs;
        this.store = store;
        this.us = List.of(ipfs.id().join());
        this.hasher = hasher;
        this.auth = auth;
    }

    @Override
    public CompletableFuture<byte[]> getFollowRequests(PublicKeyHash owner, byte[] signedTime) {
        auth.isAllowedTime(FOLLOW_REQUESTS_PATH, signedTime, 300, ipfs, owner);
        pki.ifPresent(core -> CurrentIdentity.require(core, owner));
        return store.getFollowRequests(owner);
    }

    @Override
    public CompletableFuture<Boolean> sendFollowRequest(PublicKeyHash target, byte[] encryptedPermission) {
        // anyone can send one, and a malformed one would stop the target logging in
        if (BlindFollowRequest.parse(encryptedPermission).isEmpty())
            return CompletableFuture.completedFuture(false);
        return store.addFollowRequest(target, encryptedPermission);
    }

    /** Bundles are answered by FriendLinkSocialNetwork, which can read each user's friend link champ. */
    @Override
    public CompletableFuture<Optional<FriendLinkBundle.Signed>> getFriendLinkBundle(PublicKeyHash owner, byte[] linkId) {
        return Futures.of(Optional.empty());
    }

    @Override
    public CompletableFuture<Boolean> removeFollowRequest(PublicKeyHash owner, byte[] data) {
        pki.ifPresent(core -> CurrentIdentity.require(core, owner));
        return ipfs.getSigningKey(owner, owner).thenCompose(signerOpt -> {
            try {
                byte[] unsigned = signerOpt.get().unsignMessage(data, SigningDomain.FOLLOW_REQUEST_REMOVAL).join();
                return store.removeFollowRequest(owner, unsigned);
            } catch (TweetNaCl.InvalidSignatureException e) {
                return CompletableFuture.completedFuture(false);
            }
        });
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getPointer(PublicKeyHash owner, PublicKeyHash writer) {
        return store.getPointer(writer);
    }

    @Override
    public CompletableFuture<Boolean> setPointer(PublicKeyHash owner, PublicKeyHash writer, byte[] writerSignedBtreeRootHash) {
        return getPointer(owner, writer)
                .thenCompose(current -> ipfs.getSigningKey(owner, writer)
                        .thenCompose(writerOpt -> {
                            try {
                                if (! writerOpt.isPresent())
                                    throw new IllegalStateException("Couldn't retrieve writer key from ipfs with hash " + writer);
                                PublicSigningKey writerKey = writerOpt.get();
                                if (writerSignedBtreeRootHash.length > maxPointerSize(writerKey))
                                    throw new IllegalStateException("Pointer update too big! " + writerSignedBtreeRootHash.length);
                                byte[] bothHashes = writerKey.unsignMessage(writerSignedBtreeRootHash, SigningDomain.POINTER).join();
                                PointerUpdate cas = PointerUpdate.fromCbor(CborObject.fromByteArray(bothHashes));
                                MaybeMultihash claimedCurrentHash = cas.original;

                                return MutablePointers.isValidUpdate(writerKey, MutablePointers.priorKeys(owner, writer, ipfs).join(), current, claimedCurrentHash, cas.sequence)
                                        .thenCompose(x -> {

                                            // check the new target is valid for this writer (or a deletion)
                                            if (cas.updated.isPresent()) {
                                                Multihash newHash = cas.updated.get();
                                                CommittedWriterData newWriterData = DeletableContentAddressedStorage.getWriterData(us, owner, (Cid) newHash, cas.sequence, false, (Cid)us.get(0), hasher, ipfs).join();
                                                if (!newWriterData.props.get().controller.equals(writer))
                                                    return Futures.of(false);
                                            }

                                            return store.setPointer(writer, current, writerSignedBtreeRootHash);
                                        });
                            } catch (TweetNaCl.InvalidSignatureException e) {
                                System.err.println("Invalid signature during setMetadataBlob for sharer: " + writer);
                                return Futures.of(false);
                            }
                        }));

    }

    @Override
    public CompletableFuture<Boolean> setPointers(PublicKeyHash owner, List<SignedPointerUpdate> updates) {
        // Validate all signatures and CAS constraints concurrently, then write atomically.
        List<CompletableFuture<Optional<byte[]>>> validations = updates.stream()
                .map(u -> validateUpdate(owner, u))
                .collect(Collectors.toList());
        return Futures.combineAllInOrder(validations)
                .thenCompose(current -> store.setPointers(current, updates));
    }

    private CompletableFuture<Optional<byte[]>> validateUpdate(PublicKeyHash owner, SignedPointerUpdate u) {
        return getPointer(owner, u.writer)
                .thenCompose(current -> ipfs.getSigningKey(owner, u.writer)
                        .thenCompose(writerOpt -> {
                            try {
                                if (!writerOpt.isPresent())
                                    throw new IllegalStateException("Couldn't retrieve writer key from ipfs with hash " + u.writer);
                                PublicSigningKey writerKey = writerOpt.get();
                                if (u.signed.length > maxPointerSize(writerKey))
                                    throw new IllegalStateException("Pointer update too big! " + u.signed.length);
                                byte[] bothHashes = writerKey.unsignMessage(u.signed, SigningDomain.POINTER).join();
                                PointerUpdate cas = PointerUpdate.fromCbor(CborObject.fromByteArray(bothHashes));
                                return MutablePointers.isValidUpdate(writerKey, MutablePointers.priorKeys(owner, u.writer, ipfs).join(), current, cas.original, cas.sequence)
                                        .thenCompose(x -> {
                                            if (cas.updated.isPresent()) {
                                                Multihash newHash = cas.updated.get();
                                                CommittedWriterData newWriterData = DeletableContentAddressedStorage
                                                        .getWriterData(us, owner, (Cid) newHash, cas.sequence, false, (Cid) us.get(0), hasher, ipfs).join();
                                                if (!newWriterData.props.get().controller.equals(u.writer))
                                                    throw new IllegalStateException("WriterData controller mismatch for " + u.writer);
                                            }
                                            return Futures.of(current);
                                        });
                            } catch (TweetNaCl.InvalidSignatureException e) {
                                System.err.println("Invalid signature during setPointers for writer: " + u.writer);
                                return Futures.<Optional<byte[]>>errored(e);
                            }
                        }));
    }

    @Override
    public MutablePointers clearCache() {
        return this;
    }

    public static UserRepository build(DeletableContentAddressedStorage ipfs, JdbcIpnsAndSocial sqlNode, Hasher h) {
        return new UserRepository(ipfs, sqlNode, h, TimeLimitedAuth.IDENTITY_ONLY, Optional.empty());
    }

    public static UserRepository build(DeletableContentAddressedStorage ipfs, JdbcIpnsAndSocial sqlNode, Hasher h, TimeLimitedAuth auth, CoreNode pki) {
        return new UserRepository(ipfs, sqlNode, h, auth, Optional.of(pki));
    }
}
