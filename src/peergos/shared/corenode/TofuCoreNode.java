package peergos.shared.corenode;

import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.io.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** The TOFU core node stores a local copy of all identity key mappings retrieved from the pki ina TOFU manner.
 *  The store is at /$username/.keystore in the user's Peergos space.
 */
public class TofuCoreNode implements CoreNode {

    public static final String KEY_STORE_NAME = ".keystore";
    private final CoreNode source;
    private final TofuKeyStore tofu;
    private final NetworkAccess network;
    private final Crypto crypto;
    private FileWrapper backingFile;

    public TofuCoreNode(CoreNode source, TofuKeyStore tofu, FileWrapper backingFile, NetworkAccess network, Crypto crypto) {
        // make sure we don't nest tofu core nodes, or their commits will clash
        this.source = source instanceof TofuCoreNode ? ((TofuCoreNode) source).source : source;
        this.tofu = tofu;
        this.backingFile = backingFile;
        this.network = network;
        this.crypto = crypto;
    }

    /**
     *
     * @param username
     * @param root
     * @param network
     * @param crypto
     * @return The TOFU core node for this user
     */
    public static CompletableFuture<TofuCoreNode> load(String username, TrieNode root, NetworkAccess network, Crypto crypto) {
        if (username == null)
            throw new IllegalStateException("Cannot build a tofu keystore if not logged in!");

        return root.getByPath(username, crypto.hasher, network)
                .thenApply(Optional::get)
                .thenCompose(homeDir -> homeDir.getChild(KEY_STORE_NAME, crypto.hasher, network)
                        .thenCompose(keystoreOpt -> {
                            if (keystoreOpt.isEmpty()) {
                                // initialize empty keystore
                                TofuKeyStore store = new TofuKeyStore();
                                byte[] raw = store.serialize();
                                return homeDir.uploadAndReturnFile(KEY_STORE_NAME, AsyncReader.build(raw), raw.length,
                                        true, homeDir.mirrorBatId(), network, crypto)
                                        .thenApply(f -> new TofuCoreNode(network.coreNode, store, f, network, crypto));
                            }

                            return keystoreOpt.get().getInputStream(network, crypto, x -> {}).thenCompose(reader -> {
                                byte[] storeData = new byte[(int) keystoreOpt.get().getSize()];
                                return reader.readIntoArray(storeData, 0, storeData.length)
                                        .thenApply(x -> new TofuCoreNode(network.coreNode,
                                                TofuKeyStore.fromCbor(CborObject.fromByteArray(storeData)),
                                                keystoreOpt.get(), network, crypto));
                            });
                        }));
    }

    private static final int COMMIT_ATTEMPTS = 3;

    private CompletableFuture<Boolean> commit() {
        return commit(COMMIT_ATTEMPTS);
    }

    private CompletableFuture<Boolean> commit(int attempts) {
        FileWrapper file = backingFile;
        // a commit queued behind another runs before backingFile is updated, so refresh the file from the snapshot,
        // and another session of ours may have written it since, so keep what it added
        return Futures.asyncExceptionally(() -> network.synchronizer.applyComplexUpdate(file.owner(), file.signingPair(),
                        (s, committer) -> file.getUpdated(s, network)
                                .thenCompose(current -> Serialize.readFully(current, crypto, network)
                                        .thenCompose(raw -> tofu.mergeFrom(TofuKeyStore.fromCbor(CborObject.fromByteArray(raw)), network.dhtClient))
                                        .thenCompose(x -> {
                                            byte[] data = tofu.serialize();
                                            return current.overwriteFile(new AsyncReader.ArrayBacked(data), data.length, network, crypto, x2 -> {}, s, committer);
                                        })))
                        .thenCompose(v -> file.getUpdated(v, network))
                        .thenApply(f -> {
                            this.backingFile = f;
                            return true;
                        }),
                // a failed commit reloads the synchronizer's state, so the next attempt sees the other session's write
                t -> attempts > 1 ? commit(attempts - 1) : Futures.errored(t));
    }

    @Override
    public CompletableFuture<Boolean> updateUser(String username) {
        return source.getChain(username)
                .thenCompose(chain -> tofu.updateChain(username, chain, network.dhtClient)
                        .thenCompose(changed -> {
                            if (changed)
                                return commit();
                            return Futures.of(true);
                        }));
    }

    @Override
    public CompletableFuture<Optional<PublicKeyHash>> getPublicKeyHash(String username) {
        Optional<PublicKeyHash> local = tofu.getPublicKey(username);
        if (local.isPresent())
            return CompletableFuture.completedFuture(local);
        return source.getChain(username)
                .thenCompose(chain -> {
                        if(chain.isEmpty()) {
                            return CompletableFuture.completedFuture(false);
                        } else {
                            return tofu.updateChain(username, chain, network.dhtClient)
                                    .thenCompose(x -> commit());
                        }
                    }
                ).thenApply(x -> x == false ? Optional.empty() : tofu.getPublicKey(username));
    }

    @Override
    public CompletableFuture<String> getUsername(PublicKeyHash key) {
        Optional<String> local = tofu.getUsername(key);
        if (local.isPresent())
            return CompletableFuture.completedFuture(local.get());
        return source.getUsername(key)
                .thenCompose(username -> source.getChain(username)
                        .thenCompose(chain -> tofu.updateChain(username, chain, network.dhtClient)
                                .thenCompose(x -> commit())
                                .thenApply(x -> username)));
    }

    @Override
    public CompletableFuture<List<UserPublicKeyLink>> getChain(String username) {
        List<UserPublicKeyLink> localChain = tofu.getChain(username);
        if (! localChain.isEmpty())
            return CompletableFuture.completedFuture(localChain);
        return source.getChain(username)
                .thenCompose(chain -> tofu.updateChain(username, chain, network.dhtClient)
                        .thenApply(x -> {
                            commit(); // not waited for, as a chat merge calls this holding the lock that commit needs
                            return tofu.getChain(username);
                        }));
    }

    @Override
    public CompletableFuture<Optional<RequiredDifficulty>> signup(String username,
                                                                  UserPublicKeyLink chain,
                                                                  OpLog setupOperations,
                                                                  ProofOfWork proof,
                                                                  String token) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<Either<PaymentProperties, RequiredDifficulty>> startPaidSignup(String username, UserPublicKeyLink chain, ProofOfWork proof) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<PaymentProperties> completePaidSignup(String username, UserPublicKeyLink chain, OpLog setupOperations, byte[] signedSpaceRequest, ProofOfWork proof) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<Boolean> startMirror(String username, BatWithId mirrorBat, byte[] auth, ProofOfWork proof) {
        return source.startMirror(username, mirrorBat, auth, proof);
    }

    @Override
    public CompletableFuture<Either<PaymentProperties, RequiredDifficulty>> startPaidMirror(String username, byte[] auth, ProofOfWork proof) {
        return source.startPaidMirror(username, auth, proof);
    }

    @Override
    public CompletableFuture<PaymentProperties> completePaidMirror(String username, BatWithId mirrorBat, byte[] signedSpaceRequest, ProofOfWork proof) {
        return source.completePaidMirror(username, mirrorBat, signedSpaceRequest, proof);
    }

    @Override
    public CompletableFuture<List<UserSnapshot>> getSnapshots(String prefix, BatWithId instanceBat, LocalDateTime lastLinkCountsUpdate) {
        throw new IllegalStateException("Unsupported operation!");
    }

    @Override
    public CompletableFuture<Optional<RequiredDifficulty>> updateChain(String username,
                                                                       List<UserPublicKeyLink> chain,
                                                                       ProofOfWork proof,
                                                                       String token) {
        return source.updateChain(username, chain, proof, token).thenCompose(res -> {
            if (res.isPresent())
                return Futures.of(res);
            return tofu.updateChain(username, chain, network.dhtClient)
                    .thenCompose(x -> commit())
                    .thenApply(x -> res);
        });
    }

    @Override
    public CompletableFuture<List<String>> getUsernames(String prefix) {
        return source.getUsernames(prefix);
    }

    @Override
    public CompletableFuture<UserSnapshot> migrateUser(String username,
                                                       List<UserPublicKeyLink> newChain,
                                                       Multihash currentStorageId,
                                                       Optional<BatWithId> mirrorBat,
                                                       LocalDateTime latestLinkCountUpdate,
                                                       long currentUsage,
                                                       boolean commitToPki) {
        return source.migrateUser(username, newChain, currentStorageId, mirrorBat, latestLinkCountUpdate, currentUsage, commitToPki)
                .thenCompose(res -> source.getChain(username)
                        .thenCompose(chain -> tofu.updateChain(username, chain, network.dhtClient)
                                .thenCompose(x -> commit())
                                .thenApply(x -> res)));
    }

    @Override
    public CompletableFuture<Optional<Multihash>> getNextServerId(Multihash serverId) {
        return source.getNextServerId(serverId);
    }

    @Override
    public void close() throws IOException {}
}
