package peergos.shared.user;

import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.social.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

public class WriterData implements Cborable {
    /**
     *  Represents the root block that a public key maps to
     */

    // the public signing key controlling this subspace
    public final PublicKeyHash controller;

    // publicly readable and present on owner keys
    public final Optional<SecretGenerationAlgorithm> generationAlgorithm;
    // This is the root of an InodeFileSystem containing read only caps to publicly shared files and folders
    public final Optional<Multihash> publicData;
    // The public boxing key to encrypt follow requests to
    public final Optional<PublicKeyHash> followRequestReceiver;
    // Any keys directly owned by the controller, that aren't named, in a champ<key hash, owner proof> - only used by the pki user "peergos"
    public final Optional<Multihash> ownedKeys;

    // Any keys directly owned by the controller that have specific labels
    public final Map<String, OwnerProof> namedOwnedKeys;

    // Encrypted entry points to our file systems (present on legacy owner keys)
    public final Optional<UserStaticData> staticData;
    // This is the root of a champ containing the controller's filesystem (present on writer keys)
    public final Optional<Multihash> tree;
    // This is the root of a private champ containing encrypted secret links (present on identity keys)
    public final Optional<Multihash> secretLinks;
    // The writer this one's writing space has moved to (present on retired writers). Something missing from our tree is
    // looked for there
    public final Optional<PublicKeyHash> successor;
    // The root of a champ of signed friend link bundles, keyed by the hash of each live link id (present on identity keys)
    public final Optional<Multihash> friendLinks;

    /**
     *
     * @param controller the public signing key that controls writing to this subspace
     * @param generationAlgorithm The algorithm used to create the users key pairs and root key from the username and password
     * @param publicData A readable pointer to a subtree made public by this key
     * @param ownedKeys Any public keys owned by this key
     * @param staticData Any static data owner by this key (list of entry points)
     * @param tree Any file tree owned by this key
     */
    public WriterData(PublicKeyHash controller,
                      Optional<SecretGenerationAlgorithm> generationAlgorithm,
                      Optional<Multihash> publicData,
                      Optional<PublicKeyHash> followRequestReceiver,
                      Optional<Multihash> ownedKeys,
                      Map<String, OwnerProof> namedOwnedKeys,
                      Optional<UserStaticData> staticData,
                      Optional<Multihash> tree,
                      Optional<Multihash> secretLinks) {
        this(controller, generationAlgorithm, publicData, followRequestReceiver, ownedKeys, namedOwnedKeys, staticData, tree, secretLinks, Optional.empty(), Optional.empty());
    }

    public WriterData(PublicKeyHash controller,
                      Optional<SecretGenerationAlgorithm> generationAlgorithm,
                      Optional<Multihash> publicData,
                      Optional<PublicKeyHash> followRequestReceiver,
                      Optional<Multihash> ownedKeys,
                      Map<String, OwnerProof> namedOwnedKeys,
                      Optional<UserStaticData> staticData,
                      Optional<Multihash> tree,
                      Optional<Multihash> secretLinks,
                      Optional<PublicKeyHash> successor,
                      Optional<Multihash> friendLinks) {
        this.controller = controller;
        this.generationAlgorithm = generationAlgorithm;
        this.publicData = publicData;
        this.followRequestReceiver = followRequestReceiver;
        this.ownedKeys = ownedKeys;
        this.namedOwnedKeys = namedOwnedKeys;
        this.staticData = staticData;
        this.tree = tree;
        this.secretLinks = secretLinks;
        this.successor = successor;
        this.friendLinks = friendLinks;
    }

    public WriterData withController(PublicKeyHash newController) {
        return new WriterData(newController, generationAlgorithm, publicData, followRequestReceiver, ownedKeys, namedOwnedKeys, staticData, tree, secretLinks, successor, friendLinks);
    }

    public WriterData withChamp(Multihash treeRoot) {
        return new WriterData(controller, generationAlgorithm, publicData, followRequestReceiver, ownedKeys, namedOwnedKeys, staticData, Optional.of(treeRoot), secretLinks, successor, friendLinks);
    }

    public WriterData withBoxer(Optional<PublicKeyHash> followRequestReceiver) {
        return new WriterData(controller, generationAlgorithm, publicData, followRequestReceiver, ownedKeys, namedOwnedKeys, staticData, tree, secretLinks, successor, friendLinks);
    }

    public WriterData withPublicRoot(Multihash publicChampRoot) {
        return new WriterData(controller, generationAlgorithm, Optional.of(publicChampRoot), followRequestReceiver, ownedKeys, namedOwnedKeys, staticData, tree, secretLinks, successor, friendLinks);
    }

    public WriterData withOwnedRoot(Multihash ownedRoot) {
        return new WriterData(controller, generationAlgorithm, publicData, followRequestReceiver, Optional.of(ownedRoot), namedOwnedKeys, staticData, tree, secretLinks, successor, friendLinks);
    }

    public WriterData withAlgorithm(SecretGenerationAlgorithm newAlg) {
        return new WriterData(controller, Optional.of(newAlg), publicData, followRequestReceiver, ownedKeys, namedOwnedKeys, staticData, tree, secretLinks, successor, friendLinks);
    }

    public CompletableFuture<WriterData> addOwnedKey(PublicKeyHash owner,
                                                     SigningPrivateKeyAndPublicHash signer,
                                                     OwnerProof newOwned,
                                                     ContentAddressedStorage ipfs,
                                                     Hasher hasher) {
        return IpfsTransaction.call(owner,
                tid -> (! ownedKeys.isPresent() ?
                        OwnedKeyChamp.createEmpty(owner, signer, ipfs, hasher, tid)
                                .thenCompose(root -> OwnedKeyChamp.build(owner, root, ipfs, hasher)) :
                        getOwnedKeyChamp(owner, ipfs, hasher))
                        .thenCompose(champ -> champ.add(owner, signer, newOwned, hasher, tid))
                        .thenApply(newRoot -> new WriterData(controller, generationAlgorithm, publicData, followRequestReceiver,
                                Optional.of(newRoot), namedOwnedKeys, staticData, tree, secretLinks, successor, friendLinks)), ipfs);
    }

    public CompletableFuture<Pair<WriterData, Cid>> addLink(SigningPrivateKeyAndPublicHash owner,
                                                            long label,
                                                            SecretLinkTarget value,
                                                            Optional<CborObject.CborMerkleLink> existing,
                                                            Optional<BatWithId> mirrorBat,
                                                            TransactionId tid,
                                                            ContentAddressedStorage ipfs,
                                                            Hasher hasher) {
        return (secretLinks.isEmpty() ?
                SecretLinkChamp.createEmpty(owner.publicKeyHash, owner, mirrorBat.map(BatWithId::id), ipfs, hasher, tid)
                        .thenCompose(root -> SecretLinkChamp.build(owner.publicKeyHash, root, mirrorBat, ipfs, hasher)) :
                getSecretLinkChamp(owner.publicKeyHash, mirrorBat, ipfs, hasher))
                .thenCompose(champ -> champ.add(owner, label, value, existing, mirrorBat.map(BatWithId::id), hasher, tid))
                .thenApply(newLinksRoot -> new Pair<>(new WriterData(controller, generationAlgorithm, publicData, followRequestReceiver,
                        ownedKeys, namedOwnedKeys, staticData, tree, Optional.of(newLinksRoot.left), successor, friendLinks), newLinksRoot.right));
    }

    public CompletableFuture<WriterData> removeLink(SigningPrivateKeyAndPublicHash owner,
                                                    long label,
                                                    Optional<BatWithId> mirrorBat,
                                                    TransactionId tid,
                                                    ContentAddressedStorage ipfs,
                                                    Hasher hasher) {
        if (secretLinks.isEmpty())
            return Futures.of(this);
        return getSecretLinkChamp(owner.publicKeyHash, mirrorBat, ipfs, hasher)
                .thenCompose(champ -> champ.remove(owner.publicKeyHash, owner, label, mirrorBat.map(BatWithId::id), tid))
                .thenApply(newLinksRoot -> new WriterData(controller, generationAlgorithm, publicData, followRequestReceiver,
                        ownedKeys, namedOwnedKeys, staticData, tree, Optional.of(newLinksRoot), successor, friendLinks));
    }

    public CompletableFuture<WriterData> putFriendLink(SigningPrivateKeyAndPublicHash owner,
                                                       FriendLinkBundle.Signed bundle,
                                                       Optional<BatWithId> mirrorBat,
                                                       TransactionId tid,
                                                       ContentAddressedStorage ipfs,
                                                       Hasher hasher) {
        return putFriendLink(owner.publicKeyHash, owner, bundle, mirrorBat, tid, ipfs, hasher);
    }

    /** With the storage owner given, for the data of an identity still being registered under the one it replaces. */
    public CompletableFuture<WriterData> putFriendLink(PublicKeyHash storageOwner,
                                                       SigningPrivateKeyAndPublicHash owner,
                                                       FriendLinkBundle.Signed bundle,
                                                       Optional<BatWithId> mirrorBat,
                                                       TransactionId tid,
                                                       ContentAddressedStorage ipfs,
                                                       Hasher hasher) {
        return (friendLinks.isEmpty() ?
                FriendLinkChamp.createEmpty(storageOwner, owner, mirrorBat.map(BatWithId::id), ipfs, hasher, tid)
                        .thenCompose(root -> FriendLinkChamp.build(storageOwner, root, mirrorBat, ipfs, hasher)) :
                getFriendLinkChamp(storageOwner, mirrorBat, ipfs, hasher))
                .thenCompose(champ -> champ.put(storageOwner, owner, bundle, mirrorBat.map(BatWithId::id), tid))
                .thenApply(newRoot -> withFriendLinks(Optional.of(newRoot)));
    }

    public CompletableFuture<WriterData> removeFriendLink(SigningPrivateKeyAndPublicHash owner,
                                                          byte[] linkId,
                                                          Optional<BatWithId> mirrorBat,
                                                          TransactionId tid,
                                                          ContentAddressedStorage ipfs,
                                                          Hasher hasher) {
        if (friendLinks.isEmpty())
            return Futures.of(this);
        return getFriendLinkChamp(owner.publicKeyHash, mirrorBat, ipfs, hasher)
                .thenCompose(champ -> champ.remove(owner, linkId, mirrorBat.map(BatWithId::id), tid))
                .thenApply(newRoot -> withFriendLinks(Optional.of(newRoot)));
    }

    public CompletableFuture<FriendLinkChamp> getFriendLinkChamp(PublicKeyHash owner, Optional<BatWithId> mirrorBat, ContentAddressedStorage ipfs, Hasher hasher) {
        return friendLinks.map(root -> FriendLinkChamp.build(owner, (Cid)root, mirrorBat, ipfs, hasher))
                .orElseThrow(() -> new IllegalStateException("Friend link champ absent!"));
    }

    public WriterData withFriendLinks(Optional<Multihash> friendLinks) {
        return new WriterData(controller, generationAlgorithm, publicData, followRequestReceiver, ownedKeys, namedOwnedKeys, staticData, tree, secretLinks, successor, friendLinks);
    }

    public CompletableFuture<Snapshot> addOwnedKeyAndCommit(PublicKeyHash owner,
                                                            SigningPrivateKeyAndPublicHash signer,
                                                            OwnerProof newOwned,
                                                            MaybeMultihash currentHash,
                                                            Optional<Long> currentSequence,
                                                            NetworkAccess network,
                                                            Committer c,
                                                            TransactionId tid) {
        return getOwnedKeyChamp(owner, network.dhtClient, network.hasher)
                .thenCompose(champ -> champ.add(owner, signer, newOwned, network.hasher, tid)
                        .thenApply(newRoot -> new WriterData(controller, generationAlgorithm, publicData,
                                followRequestReceiver, Optional.of(newRoot), namedOwnedKeys, staticData, tree, secretLinks, successor, friendLinks)))
                .thenCompose(wd -> c.commit(owner, signer, wd, new CommittedWriterData(currentHash,this, currentSequence), tid));
    }

    public CompletableFuture<WriterData> removeOwnedKey(PublicKeyHash owner,
                                                        SigningPrivateKeyAndPublicHash signer,
                                                        PublicKeyHash ownedKey,
                                                        ContentAddressedStorage ipfs,
                                                        Hasher hasher) {

        return getOwnedKeyChamp(owner, ipfs, hasher)
                .thenCompose(champ -> IpfsTransaction.call(owner,
                        tid -> champ.remove(owner, signer, ownedKey, tid), ipfs)
                        .thenApply(newRoot -> new WriterData(controller, generationAlgorithm, publicData, followRequestReceiver,
                                Optional.of(newRoot), namedOwnedKeys, staticData, tree, secretLinks, successor, friendLinks)));
    }

    public CompletableFuture<Boolean> ownsKey(PublicKeyHash identityKey,
                                              PublicKeyHash ownedKey,
                                              ContentAddressedStorage ipfs,
                                              MutablePointers mutable,
                                              Hasher hasher) {
        Set<PublicKeyHash> visited = new HashSet<>();
        visited.add(identityKey);
        return ownsKey(identityKey, ownedKey, Collections.singletonList(this), visited, ipfs, mutable, hasher);
    }

    private static CompletableFuture<Boolean> ownsKey(PublicKeyHash identityKey,
                                                      PublicKeyHash ownedKey,
                                                      List<WriterData> generation,
                                                      Set<PublicKeyHash> visited,
                                                      ContentAddressedStorage ipfs,
                                                      MutablePointers mutable,
                                                      Hasher hasher) {
        if (generation.isEmpty())
            return Futures.of(false);
        return Futures.combineAllInOrder(generation.stream()
                        .map(wd -> wd.directOwnedKeys(identityKey, ipfs, hasher))
                        .collect(Collectors.toList()))
                .thenCompose(owned -> {
                    Set<PublicKeyHash> all = owned.stream()
                            .flatMap(Set::stream)
                            .collect(Collectors.toSet());
                    if (all.contains(ownedKey))
                        return Futures.of(true);
                    List<PublicKeyHash> children = all.stream()
                            .filter(visited::add)
                            .collect(Collectors.toList());
                    return Futures.combineAllInOrder(children.stream()
                                    // a writer with no pointer was authorised, but never written to, so owns nothing
                                    .map(child -> UserContext.getWriterDataIfPresent(ipfs, mutable, identityKey, child))
                                    .collect(Collectors.toList()))
                            .thenCompose(next -> ownsKey(identityKey, ownedKey, next.stream()
                                    .filter(Optional::isPresent)
                                    .map(Optional::get)
                                    .filter(cwd -> cwd.props.isPresent())
                                    .map(cwd -> cwd.props.get())
                                    .collect(Collectors.toList()), visited, ipfs, mutable, hasher));
                });
    }

    public CompletableFuture<Set<PublicKeyHash>> directOwnedKeys(PublicKeyHash owner,
                                                                 ContentAddressedStorage ipfs,
                                                                 Hasher hasher) {
        return applyToOwnedKeys(owner, champ -> champ.applyToAllMappings(owner, Collections.<PublicKeyHash>emptySet(),
                        (acc, p) -> Futures.of(Stream.concat(acc.stream(), Stream.of(p.left)).collect(Collectors.toSet())),
                        ipfs),
                ipfs, hasher);
    }

    public CompletableFuture<OwnedKeyChamp> getOwnedKeyChamp(PublicKeyHash owner, ContentAddressedStorage ipfs, Hasher hasher) {
        return ownedKeys.map(root -> OwnedKeyChamp.build(owner, (Cid)root, ipfs, hasher))
                .orElseThrow(() -> new IllegalStateException("Owned key champ absent!"));
    }

    public CompletableFuture<SecretLinkChamp> getSecretLinkChamp(PublicKeyHash owner, Optional<BatWithId> mirrorBat, ContentAddressedStorage ipfs, Hasher hasher) {
        return secretLinks.map(root -> SecretLinkChamp.build(owner, (Cid)root, mirrorBat, ipfs, hasher))
                .orElseThrow(() -> new IllegalStateException("Owned key champ absent!"));
    }

    public <T> CompletableFuture<Set<T>> applyToOwnedKeys(PublicKeyHash owner,
                                                           Function<OwnedKeyChamp, CompletableFuture<Set<T>>> processor,
                                                           ContentAddressedStorage ipfs,
                                                           Hasher hasher) {
        return ownedKeys.map(x -> getOwnedKeyChamp(owner, ipfs, hasher).thenCompose(processor))
                .orElse(CompletableFuture.completedFuture(Collections.emptySet()));
    }

    public WriterData retainNamedKeys(java.util.function.BiPredicate<String, PublicKeyHash> keep) {
        Map<String, OwnerProof> updated = new TreeMap<>();
        namedOwnedKeys.forEach((name, proof) -> {
            if (keep.test(name, proof.ownedKey))
                updated.put(name, proof);
        });
        if (updated.size() == namedOwnedKeys.size())
            return this;
        return new WriterData(controller, generationAlgorithm, publicData, followRequestReceiver, ownedKeys, updated, staticData, tree, secretLinks, successor, friendLinks);
    }

    public WriterData addNamedKey(String name, OwnerProof newNamedKey) {
        Map<String, OwnerProof> updated = new TreeMap<>(namedOwnedKeys);
        updated.put(name, newNamedKey);
        return new WriterData(controller, generationAlgorithm, publicData, followRequestReceiver, ownedKeys, updated, staticData, tree, secretLinks, successor, friendLinks);
    }

    public WriterData withStaticData(Optional<UserStaticData> entryPoints) {
        return new WriterData(controller, generationAlgorithm, publicData, followRequestReceiver, ownedKeys, namedOwnedKeys, entryPoints, tree, secretLinks, successor, friendLinks);
    }

    public static CompletableFuture<WriterData> createEmpty(PublicKeyHash owner,
                                                            SigningPrivateKeyAndPublicHash writer,
                                                            ContentAddressedStorage ipfs,
                                                            Hasher hasher,
                                                            TransactionId tid) {
        return OwnedKeyChamp.createEmpty(owner, writer, ipfs, hasher, tid)
                .thenApply(ownedRoot -> new WriterData(writer.publicKeyHash,
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of(ownedRoot),
                        Collections.emptyMap(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty()));
    }

    public static CompletableFuture<WriterData> createIdentity(PublicKeyHash owner,
                                                               SigningPrivateKeyAndPublicHash writer,
                                                               Optional<PublicKeyHash> followRequestReceiver,
                                                               Optional<UserStaticData> entryData,
                                                               SecretGenerationAlgorithm algorithm,
                                                               ContentAddressedStorage ipfs,
                                                               Hasher hasher,
                                                               TransactionId tid) {
        return OwnedKeyChamp.createEmpty(owner, writer, ipfs, hasher, tid)
                .thenApply(ownedRoot -> new WriterData(writer.publicKeyHash,
                        Optional.of(algorithm),
                        Optional.empty(),
                        followRequestReceiver,
                        Optional.of(ownedRoot),
                        Collections.emptyMap(),
                        entryData,
                        Optional.empty(),
                        Optional.empty()));
    }

    public CommittedWriterData committed(MaybeMultihash hash, Optional<Long> sequence) {
        return new CommittedWriterData(hash, this, sequence);
    }

    public CompletableFuture<WriterData> changeKeys(String username,
                                                    SigningPrivateKeyAndPublicHash oldSigner,
                                                    SigningPrivateKeyAndPublicHash signer,
                                                    SigningKeyPair newIdentity,
                                                    PublicSigningKey newLogin,
                                                    BoxingKeyPair followRequestReceiver,
                                                    SymmetricKey currentKey,
                                                    SymmetricKey newKey,
                                                    SecretGenerationAlgorithm newAlgorithm,
                                                    Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> ownedKeys,
                                                    NetworkAccess network) {
        // This will upgrade legacy accounts to the new structure with secret UserStaticData
        network.synchronizer.putEmpty(oldSigner.publicKeyHash, signer.publicKeyHash);
        return network.synchronizer.applyUpdate(oldSigner.publicKeyHash, signer,
                (wd, tid) -> {
                    Optional<UserStaticData> newEntryPoints = staticData
                            .map(sd -> {
                                UserStaticData.EntryPoints staticData = sd.getData(currentKey);
                                Optional<BoxingKeyPair> boxer = Optional.of(staticData.boxer.orElse(followRequestReceiver));
                                Optional<SigningKeyPair> identity = Optional.of(staticData.identity.orElse(newIdentity));
                                return new UserStaticData(staticData.entries, newKey, identity, boxer);
                            });
                    return network.account.setLoginData(new LoginData(username, newEntryPoints.get(), newLogin, Optional.empty()), oldSigner, false)
                            .thenCompose(b -> {
                                if (! b)
                                    throw new IllegalStateException("Couldn't store new login data for " + username);
                                return network.hasher.sha256(followRequestReceiver.serialize());
                            })
                                    .thenCompose(boxerHash -> oldSigner.secret.signMessage(boxerHash, SigningDomain.BOXING_KEY)
                                            .thenCompose(signedBoxer -> network.dhtClient.putBoxingKey(oldSigner.publicKeyHash,
                                                    signedBoxer,
                                                    followRequestReceiver.publicBoxingKey, tid
                                            ))).thenCompose(boxerHash -> OwnedKeyChamp.createEmpty(oldSigner.publicKeyHash, oldSigner,
                                            network.dhtClient, network.hasher, tid)
                                    .thenCompose(ownedRoot -> {
                                        return Futures.combineAll(namedOwnedKeys.entrySet()
                                                .stream()
                                                        .map(e -> OwnerProof.build(ownedKeys.get(e.getValue().ownedKey), signer.publicKeyHash).thenApply(proof -> new Pair<>(e.getKey(), proof)))
                                                .collect(Collectors.toList())).thenApply(res -> res.stream()
                                                .collect(Collectors.toMap(p -> p.left, p -> p.right))).thenCompose(newNamedOwnedKeys -> {

                                            // need to add all our owned keys back with the new owner, except for the new signer itself
                                            WriterData base = new WriterData(signer.publicKeyHash,
                                                    Optional.of(newAlgorithm),
                                                    publicData,
                                                    Optional.of(new PublicKeyHash(boxerHash)),
                                                    Optional.of(ownedRoot),
                                                    newNamedOwnedKeys,
                                                    Optional.empty(),
                                                    tree,
                                                    secretLinks,
                                                    successor, friendLinks);
                                            return getOwnedKeyChamp(oldSigner.publicKeyHash, network.dhtClient, network.hasher)
                                                    .thenCompose(okChamp -> okChamp.applyToAllMappings(oldSigner.publicKeyHash, base, (nwd, p) ->
                                                            p.left.equals(signer.publicKeyHash) ? Futures.of(nwd) :
                                                                    OwnerProof.build(ownedKeys.get(p.left), signer.publicKeyHash)
                                                                            .thenCompose(proof -> nwd.addOwnedKey(oldSigner.publicKeyHash, signer,
                                                                                    proof,
                                                                                    network.dhtClient, network.hasher)), network.dhtClient)
                                                    );
                                        });
                                    }));
                })
                .thenApply(version -> version.get(signer).props.get())
                .exceptionally(t -> {
                    if (t.getMessage().contains("cas+failed"))
                        throw new IllegalStateException("You cannot reuse a previous password!");
                    throw new RuntimeException(t.getCause());
                });
    }

    public CompletableFuture<Snapshot> commit(PublicKeyHash owner,
                                              SigningPrivateKeyAndPublicHash signer,
                                              MaybeMultihash currentHash,
                                              Optional<Long> currentSequence,
                                              NetworkAccess network,
                                              TransactionId tid) {
        return commit(owner, signer, currentHash, currentSequence, network.mutable, network.dhtClient, network.hasher, tid)
                .thenCompose(s -> network.commit(owner).thenApply(x -> s));
    }

    public CompletableFuture<Snapshot> commit(PublicKeyHash owner,
                                              SigningPrivateKeyAndPublicHash signer,
                                              MaybeMultihash currentHash,
                                              Optional<Long> currentSequence,
                                              MutablePointers mutable,
                                              ContentAddressedStorage immutable,
                                              Hasher hasher,
                                              TransactionId tid) {
        byte[] raw = serialize();

        return immutable.put(owner, signer, raw, hasher, tid)
                .thenCompose(blobHash -> {
                    MaybeMultihash newHash = MaybeMultihash.of(blobHash);
                    if (newHash.equals(currentHash)) {
                        // nothing has changed
                        CommittedWriterData committed = committed(newHash, currentSequence);
                        return CompletableFuture.completedFuture(new Snapshot(signer.publicKeyHash, committed));
                    }
                    PointerUpdate cas = new PointerUpdate(currentHash, newHash, PointerUpdate.increment(currentSequence));
                    return Futures.asyncExceptionally(
                            () -> mutable.setPointer(owner, signer, cas),
                            t -> {
                                Throwable cause = Exceptions.getRootCause(t);
                                if (cause instanceof PointerCasException) {
                                    PointerCasException pce = (PointerCasException) cause;
                                    // Server is already at newHash: a previous timed-out attempt succeeded
                                    if (pce.existing.equals(newHash))
                                        return Futures.of(true);
                                }
                                return Futures.errored(t);
                            })
                            .thenApply(res -> {
                                if (!res)
                                    throw new IllegalStateException("Mutable pointer update failed! Concurrent Modification.");
                                CommittedWriterData committed = committed(newHash, cas.sequence);
                                return new Snapshot(signer.publicKeyHash, committed);
                            });
                });
    }

    public static CompletableFuture<Snapshot> commitDeletion(PublicKeyHash owner,
                                                             SigningPrivateKeyAndPublicHash signer,
                                                             MaybeMultihash currentHash,
                                                             Optional<Long> currentSequence,
                                                             MutablePointers mutable) {
        MaybeMultihash newHash = MaybeMultihash.empty();
        PointerUpdate cas = new PointerUpdate(currentHash, newHash, PointerUpdate.increment(currentSequence));
        return mutable.setPointer(owner, signer, cas)
                .thenApply(res -> {
                    if (!res)
                        throw new IllegalStateException("Mutable pointer update failed! Concurrent Modification.");
                    CommittedWriterData committed = new CommittedWriterData(newHash, Optional.empty(), cas.sequence);
                    return new Snapshot(signer.publicKeyHash, committed);
                });
    }

    @Override
    public CborObject toCbor() {
        Map<String, Cborable> result = new TreeMap<>();

        result.put("controller", new CborObject.CborMerkleLink(controller));
        generationAlgorithm.ifPresent(alg -> result.put("algorithm", alg.toCbor()));
        publicData.ifPresent(root -> result.put("public", new CborObject.CborMerkleLink(root)));
        followRequestReceiver.ifPresent(boxer -> result.put("inbound", new CborObject.CborMerkleLink(boxer)));
        ownedKeys.ifPresent(root -> result.put("owned", new CborObject.CborMerkleLink(root)));
        if (! namedOwnedKeys.isEmpty())
            result.put("named", CborObject.CborMap.build(new HashMap<>(namedOwnedKeys)));
        staticData.ifPresent(sd -> result.put("static", sd.toCbor()));
        tree.ifPresent(tree -> result.put("tree", new CborObject.CborMerkleLink(tree)));
        secretLinks.ifPresent(links -> result.put("links", new CborObject.CborMerkleLink(links)));
        successor.ifPresent(next -> result.put("next", new CborObject.CborMerkleLink(next)));
        friendLinks.ifPresent(links -> result.put("friend-links", new CborObject.CborMerkleLink(links)));
        return CborObject.CborMap.build(result);
    }

    public static WriterData fromCbor(Cborable cbor) {
        if (! ( cbor instanceof CborObject.CborMap))
            throw new IllegalStateException("Cbor for WriterData should be a map! " + cbor);

        CborObject.CborMap m = (CborObject.CborMap) cbor;

        PublicKeyHash controller = m.get("controller", PublicKeyHash::fromCbor);
        Optional<SecretGenerationAlgorithm> algo  = m.getOptional("algorithm", SecretGenerationAlgorithm::fromCbor);
        Optional<Multihash> publicData = m.getOptional("public", val -> ((CborObject.CborMerkleLink)val).target);
        Optional<PublicKeyHash> followRequestReceiver = m.getOptional("inbound", PublicKeyHash::fromCbor);
        Optional<Multihash> owned = m.getOptional("owned", val -> ((CborObject.CborMerkleLink)val).target);

        Map<String, OwnerProof> named = m.getOptional("named", c -> (CborObject.CborMap)c)
                .map(map -> map.toMap(k -> ((CborObject.CborString)k).value, OwnerProof::fromCbor))
                .orElseGet(() -> Collections.emptyMap());

        Optional<UserStaticData> staticData = m.getOptional("static", UserStaticData::fromCbor);
        Optional<Multihash> tree = m.getOptional("tree", val -> ((CborObject.CborMerkleLink)val).target);
        Optional<Multihash> secretLinks = m.getOptional("links", val -> ((CborObject.CborMerkleLink)val).target);
        Optional<PublicKeyHash> successor = m.getOptional("next", PublicKeyHash::fromCbor);
        Optional<Multihash> friendLinks = m.getOptional("friend-links", val -> ((CborObject.CborMerkleLink)val).target);
        return new WriterData(controller, algo, publicData, followRequestReceiver, owned, named, staticData, tree, secretLinks, successor, friendLinks);
    }

    public static CompletableFuture<CommittedWriterData> getWriterData(PublicKeyHash owner,
                                                                       PublicKeyHash controller,
                                                                       MutablePointers mutable,
                                                                       ContentAddressedStorage dht) {
        return mutable.getPointerTarget(owner, controller, dht)
                .thenCompose(opt -> {
                    if (! opt.updated.isPresent())
                        throw new IllegalStateException("No root pointer present for controller " + controller);
                    return getWriterData(owner, (Cid)opt.updated.get(), opt.sequence, dht);
                });
    }

    public static CompletableFuture<CommittedWriterData> getWriterData(PublicKeyHash owner,
                                                                       Cid hash,
                                                                       Optional<Long> sequence,
                                                                       ContentAddressedStorage dht) {
        return dht.get(owner, hash, Optional.empty())
                .thenApply(cborOpt -> {
                    if (! cborOpt.isPresent())
                        throw new IllegalStateException("Couldn't retrieve WriterData from dht! " + hash);
                    return new CommittedWriterData(MaybeMultihash.of(hash), WriterData.fromCbor(cborOpt.get()), sequence);
                });
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        WriterData that = (WriterData) o;
        return Objects.equals(controller, that.controller) && Objects.equals(generationAlgorithm, that.generationAlgorithm) && Objects.equals(publicData, that.publicData) && Objects.equals(followRequestReceiver, that.followRequestReceiver) && Objects.equals(ownedKeys, that.ownedKeys) && Objects.equals(namedOwnedKeys, that.namedOwnedKeys) && Objects.equals(staticData, that.staticData) && Objects.equals(tree, that.tree) && Objects.equals(secretLinks, that.secretLinks) && Objects.equals(successor, that.successor) && Objects.equals(friendLinks, that.friendLinks);
    }

    @Override
    public int hashCode() {
        return Objects.hash(controller, generationAlgorithm, publicData, followRequestReceiver, ownedKeys, namedOwnedKeys, staticData, tree, secretLinks, successor, friendLinks);
    }
}
