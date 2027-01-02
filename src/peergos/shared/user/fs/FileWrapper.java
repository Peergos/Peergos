package peergos.shared.user.fs;
import java.nio.file.*;
import java.util.logging.*;

import jsinterop.annotations.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.random.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.user.fs.transaction.*;
import peergos.shared.util.*;

import java.io.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.stream.*;

/** This class is used to read and modify files and directories and represents a single file or directory and the keys
 *  to access it.
 *
 */
public class FileWrapper {
    public static final long THUMBNAIL_PROGRESS_OFFSET = 20*1024;
	private static final Logger LOG = Logger.getGlobal();

    private final static int THUMBNAIL_SIZE = 400;
    private static final NativeJSThumbnail thumbnail = new NativeJSThumbnail();

    private final RetrievedCapability pointer;
    private final Optional<RetrievedCapability> linkPointer;
    private final Optional<SigningPrivateKeyAndPublicHash> entryWriter;
    private final FileProperties props;
    private final String ownername;
    private final Optional<TrieNode> capTrie;
    public final Snapshot version;
    private final boolean isWritable;
    private AtomicBoolean modified = new AtomicBoolean(); // This only used as a guard against concurrent modifications

    /**
     *
     * @param capTrie This is only present if this is the global root, or this is read only
     * @param pointer
     * @param ownername
     */
    public FileWrapper(Optional<TrieNode> capTrie,
                       RetrievedCapability pointer,
                       Optional<RetrievedCapability> linkPointer,
                       Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                       String ownername,
                       Snapshot version) {
        this.capTrie = capTrie;
        this.pointer = pointer;
        this.linkPointer = linkPointer;
        this.entryWriter = entryWriter;
        this.ownername = ownername;
        this.version = version;
        this.isWritable = pointer != null &&
                pointer.capability instanceof WritableAbsoluteCapability ||
                entryWriter.map(s -> s.publicKeyHash.equals(pointer.capability.writer)).orElse(false);
        if (pointer != null) {
            SymmetricKey parentKey = this.getParentKey();
            FileProperties directProps = pointer.fileAccess.getProperties(parentKey);
            if (linkPointer.isPresent()) {
                RetrievedCapability link = linkPointer.get();
                FileProperties linkProps = link.getProperties();
                this.props = directProps.withLink(linkProps);
            } else {
                this.props = directProps;
            }
        } else
            props = null;
        if (pointer != null && ! version.contains(pointer.capability.writer))
            throw new IllegalStateException("File version doesn't include its own writer!");
        if (isWritable() && !signingPair().publicKeyHash.equals(pointer.capability.writer))
            throw new IllegalStateException("Invalid FileWrapper! public writing keys don't match!");
    }

    public FileWrapper(RetrievedCapability pointer,
                       Optional<RetrievedCapability> linkPointer,
                       Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                       String ownername,
                       Snapshot version) {
        this(Optional.empty(), pointer, linkPointer, entryWriter, ownername, version);
    }

    public FileWrapper withTrieNode(TrieNode trie) {
        return new FileWrapper(Optional.of(trie), pointer, linkPointer, entryWriter, ownername, version);
    }

    public FileWrapper withTrieNodeOpt(Optional<TrieNode> trie) {
        return new FileWrapper(trie, pointer, linkPointer, entryWriter, ownername, version);
    }

    public FileWrapper withLinkPointer(Optional<RetrievedCapability> link) {
        return new FileWrapper(capTrie, pointer, link, entryWriter, ownername, version);
    }

    public FileWrapper withVersion(Snapshot version) {
        return new FileWrapper(capTrie, pointer, linkPointer, entryWriter, ownername, version);
    }

    public CommittedWriterData getVersionRoot() {
        return version.get(writer());
    }

    @JsMethod
    public CompletableFuture<FileWrapper> getLatest(NetworkAccess network) {
        if (isRoot())
            return Futures.of(this);
        return network.synchronizer.readOnlyValue(owner(), writer())
                .thenCompose(latest -> getUpdated(latest, network));

    }

    @JsMethod
    public boolean samePointer(FileWrapper other) {
        return pointer.equals(other.getPointer());
    }

    public CompletableFuture<FileWrapper> getUpdated(NetworkAccess network) {
        return network.synchronizer.getValue(owner(), writer())
                .thenCompose(v -> getUpdated(v, network));
    }

    public CompletableFuture<FileWrapper> getUpdated(Snapshot version, NetworkAccess network) {
        return version.withWriter(owner(), writer(), network).thenCompose(v -> {
            if (! v.contains(writer()))
                throw new IllegalStateException("Couldn't retrieve " + getName() + ": its writing space, "
                        + writer() + ", has no mutable pointer.");
            if (this.version.contains(writer()) && this.version.get(writer()).equals(v.get(writer()))) {
                return CompletableFuture.completedFuture(this);
            }
            return network.getFile(v, pointer.capability, entryWriter, ownername)
                    .thenApply(Optional::get)
                    .thenApply(f -> f.withTrieNodeOpt(capTrie));
        });
    }

    public PublicKeyHash owner() {
        return pointer.capability.owner;
    }

    public PublicKeyHash writer() {
        return pointer.capability.writer;
    }

    public RetrievedCapability getPointer() {
        return pointer;
    }

    /** Our entry in our parent: by name, as a directory tree finds it by that */
    private NamedAbsoluteCapability linkInParent() {
        return new NamedAbsoluteCapability(props.name, isLink() ? linkPointer.get().capability : pointer.capability);
    }

    public RetrievedCapability getLinkPointer() {
        return linkPointer.get();
    }

    public boolean isRoot() {
        return pointer == null;
    }

    public CompletableFuture<String> getPath(NetworkAccess network) {
        return retrieveParent(network).thenCompose(parent -> {
            if (!parent.isPresent() || parent.get().isRoot())
                return CompletableFuture.completedFuture("/" + props.name);
            return parent.get().getPath(network).thenApply(parentPath -> parentPath + "/" + props.name);
        });
    }

    @JsMethod
    public CompletableFuture<Multihash> getContentHash(NetworkAccess network, Crypto crypto) {
        return getInputStream(network, crypto, x -> {})
                .thenCompose(reader -> crypto.hasher.hashFromStream(reader, getSize()));
    }

    public CompletableFuture<Optional<FileWrapper>> getDescendentByPath(String path,
                                                                        Hasher hasher,
                                                                        NetworkAccess network) {
        return getDescendentByPath(path, version, hasher, network);
    }

    public CompletableFuture<Optional<FileWrapper>> getDescendentByPath(String path,
                                                                        Snapshot version,
                                                                        Hasher hasher,
                                                                        NetworkAccess network) {
        ensureUnmodified();
        if (path.length() == 0)
            return CompletableFuture.completedFuture(Optional.of(this));

        if (path.equals("/"))
            if (isDirectory())
                return CompletableFuture.completedFuture(Optional.of(this));
            else
                return CompletableFuture.completedFuture(Optional.empty());

        // don't use PathUtil.get here, it trims, which breaks names with leading or trailing spaces
        String canon = path.replaceAll("\\\\", "/");
        if (canon.startsWith("/"))
            canon = canon.substring(1);
        int slash = canon.indexOf("/");
        String name = slash < 0 ? canon : canon.substring(0, slash);
        String rest = slash < 0 ? "" : canon.substring(slash + 1);
        return getChild(version, name, network).thenCompose(child -> {
            if (child.isPresent()) {
                if (rest.isEmpty())
                    return Futures.of(child);
                return child.get().getDescendentByPath(rest, child.get().version, hasher, network);
            }
            return CompletableFuture.completedFuture(Optional.empty());
        });
    }

    private void ensureUnmodified() {
        if (modified.get())
            throw new IllegalStateException("This file has already been modified, use the returned instance");
    }

    private void setModified() {
        if (modified.get())
            throw new IllegalStateException("This file has already been modified, use the returned instance");
        modified.set(true);
    }

    public CompletableFuture<Snapshot> updateChildLinks(
            Snapshot version,
            Committer committer,
            Collection<Pair<AbsoluteCapability, NamedAbsoluteCapability>> childCases,
            NetworkAccess network,
            SafeRandom random,
            Hasher hasher) {
        return getUpdated(version, network)
                .thenCompose(fresh -> fresh.pointer.fileAccess
                        .updateChildLinks(version, committer, (WritableAbsoluteCapability) fresh.pointer.capability, fresh.signingPair(),
                                childCases, network, random, hasher));
    }

    public CompletableFuture<Boolean> hasChildWithName(Snapshot version, String name, Hasher hasher, NetworkAccess network) {
        ensureUnmodified();
        return getChild(version, name, network)
                .thenApply(Optional::isPresent);
    }

    /**
     *
     * @param child
     * @param network
     * @return Updated version of this directory without the child
     */
    public CompletableFuture<FileWrapper> removeChild(FileWrapper child, NetworkAccess network, SafeRandom random, Hasher hasher) {
        setModified();
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                (cwd, committer) -> removeChild(cwd, committer, child, network, random, hasher))
                .thenCompose(newRoot -> getUpdated(newRoot, network));
    }

    public CompletableFuture<Snapshot> removeChild(Snapshot version,
                                                   Committer committer,
                                                   FileWrapper child,
                                                   NetworkAccess network,
                                                   SafeRandom random,
                                                   Hasher hasher) {
        return getUpdated(version, network)
                .thenCompose(fresh -> fresh.pointer.fileAccess.removeChildren(version, committer,
                        Arrays.asList(child.linkInParent()),
                        fresh.writableFilePointer(), fresh.entryWriter, network, random, hasher));
    }

    @JsMethod
    public String toLink() {
        return pointer.capability.readOnly().toLink();
    }

    @JsMethod
    public String toWritableLink() {
        if (! isWritable())
            throw new IllegalStateException("You do not have write access to " + getName());
        return pointer.capability.toLink();
    }

    @JsMethod
    public boolean isWritable() {
        return isWritable;
    }

    @JsMethod
    public boolean isReadable() {
        return pointer.fileAccess.isReadable(pointer.capability.rBaseKey);
    }

    public SymmetricKey getKey() {
        return pointer.capability.rBaseKey;
    }

    public Location getLocation() {
        return new Location(pointer.capability.owner, pointer.capability.writer, pointer.capability.getMapKey());
    }

    @JsMethod
    public CompletableFuture<Integer> getDirectChildrenCount(NetworkAccess network) {
        ensureUnmodified();
        if (!this.isDirectory())
            return CompletableFuture.completedFuture(0);
        return pointer.fileAccess.isDirTree(pointer.capability, network).thenCompose(isTree -> isTree ?
                DirTree.load(pointer.fileAccess, pointer.capability, version, network)
                        .thenCompose(t -> t.countUpTo(CryptreeNode.getMaxChildLinksPerBlob())) :
                pointer.fileAccess.getDirectChildrenCapabilities(pointer.capability, version, network)
                        .thenApply(Set::size));
    }

    @JsMethod
    public CompletableFuture<Set<NamedAbsoluteCapability>> getChildrenCapabilities(Hasher hasher, NetworkAccess network) {
        ensureUnmodified();
        if (!this.isDirectory())
            return CompletableFuture.completedFuture(Collections.emptySet());
        return pointer.fileAccess.getAllChildrenCapabilitiesOrFail(version, pointer.capability, hasher, network);
    }

    public CompletableFuture<Optional<FileWrapper>> retrieveParent(NetworkAccess network) {
        ensureUnmodified();
        return retrieveParent(linkPointer.orElse(pointer), ownername, version, network);
    }

    public CompletableFuture<Optional<RetrievedCapability>> getAnyLinkPointer(NetworkAccess network) {
        if (pointer == null)
            return CompletableFuture.completedFuture(Optional.empty());
        AbsoluteCapability cap = pointer.capability;
        CompletableFuture<RetrievedCapability> parent = pointer.fileAccess.getParent(cap.owner, cap.writer, cap.rBaseKey, network, version);
        return parent.thenApply(parentRFP -> {
            if (parentRFP == null)
                return Optional.empty();
            FileProperties parentProps = parentRFP.getProperties();
            if (! parentProps.isLink)
                return Optional.empty();
            return Optional.of(parentRFP);
        });
    }

    public static CompletableFuture<Optional<FileWrapper>> retrieveParent(RetrievedCapability pointer,
                                                                          String ownerName,
                                                                          Snapshot version,
                                                                          NetworkAccess network) {
        if (pointer == null)
            return CompletableFuture.completedFuture(Optional.empty());
        AbsoluteCapability cap = pointer.capability;
        CompletableFuture<RetrievedCapability> parent = pointer.fileAccess.getParent(cap.owner, cap.writer, cap.rBaseKey, network, version);
        return parent.thenCompose(parentRFP -> {
            if (parentRFP == null)
                return Futures.of(Optional.empty());
            FileProperties parentProps = parentRFP.getProperties();
            // a pending node's parent link is what its maker wrote, so we can't tell what is above it
            RetrievedCapability up = cap.isPending() ? new RetrievedCapability(parentRFP.capability.asPending(), parentRFP.fileAccess) : parentRFP;
            if (! parentProps.isLink)
                return version.withWriter(up.capability.owner, up.capability.writer, network)
                        .thenApply(fullVersion -> Optional.of(new FileWrapper(up, Optional.empty(),
                                Optional.empty(), ownerName, fullVersion)));
            return retrieveParent(up, ownerName, version, network);
        });
    }

    /** Whether we hold a restricted key, which can't reach anything above this. */
    @JsMethod
    public boolean isRestrictedKey() {
        return pointer != null && pointer.fileAccess.isRestrictedKey(pointer.capability.rBaseKey);
    }

    /** Whether this, or a folder above it, was made through a restricted key, so its maker may know our keys. */
    public boolean isPending() {
        if (pointer == null || isRestrictedKey())
            return false;
        if (pointer.capability.isPending())
            return true;
        SymmetricKey key = pointer.capability.rBaseKey;
        if (pointer.fileAccess.hasUnverifiedParentKey(key))
            return true;
        return pointer.fileAccess.hasParentLink(key) && pointer.fileAccess.getParentCapability(key).isEmpty();
    }

    /** A file already in the restricted format, or anything copied rather than moved, has nothing to upgrade. */
    private boolean mayNeedUpgradeAfterMove(FileWrapper target) {
        if (isRestrictedKey() || isPending() || target.isRestrictedKey() || target.isPending())
            return false;
        return isDirectory() || ! pointer.fileAccess.isRestrictedFormat(pointer.capability.rBaseKey);
    }

    /** Whether this is at dirLocation or below it. Paths can't tell, as they stop where a parent link can't be read. */
    private CompletableFuture<Boolean> isWithin(Location dirLocation, FileWrapper dir, Hasher hasher, NetworkAccess network) {
        if (getLocation().equals(dirLocation))
            return Futures.of(true);
        if (isRestrictedKey() || isPending())
            return dir.hasDescendantAt(getLocation(), new HashSet<>(), hasher, network);
        return retrieveParent(network)
                .thenCompose(p -> p.isEmpty() ? Futures.of(false) : p.get().isWithin(dirLocation, dir, hasher, network));
    }

    /** Where loc is below this, which is at ourPath, found by walking down, since a pending node's parent link can't be read. */
    public CompletableFuture<Optional<Path>> pathTo(Location loc, Path ourPath, Hasher hasher, NetworkAccess network) {
        return pathTo(loc, ourPath, new HashSet<>(), hasher, network);
    }

    private CompletableFuture<Optional<Path>> pathTo(Location loc, Path ourPath, Set<Location> seen, Hasher hasher, NetworkAccess network) {
        if (getLocation().equals(loc))
            return Futures.of(Optional.of(ourPath));
        if (! isDirectory() || ! seen.add(getLocation()))
            return Futures.of(Optional.empty());
        return getChildren(hasher, network)
                .thenCompose(children -> Futures.reduceAll(children, Optional.<Path>empty(),
                        (found, child) -> found.isPresent() ?
                                Futures.of(found) :
                                child.pathTo(loc, ourPath.resolve(child.getName()), seen, hasher, network),
                        (a, b) -> a.isPresent() ? a : b));
    }

    private CompletableFuture<Boolean> hasDescendantAt(Location loc, Set<Location> seen, Hasher hasher, NetworkAccess network) {
        // a restricted key holder can link to a folder from below it
        if (! isDirectory() || ! seen.add(getLocation()))
            return Futures.of(false);
        return getChildren(hasher, network)
                .thenCompose(children -> Futures.reduceAll(children, false,
                        (found, child) -> found || child.getLocation().equals(loc) ?
                                Futures.of(true) :
                                child.hasDescendantAt(loc, seen, hasher, network),
                        (a, b) -> a || b));
    }

    /** Rewrite this, the link node in front of it if any, and everything below it, into the restricted format. */
    public CompletableFuture<Boolean> upgradeToRestrictedFormat(NetworkAccess network, Crypto crypto) {
        if (! isWritable())
            return Futures.errored(new IllegalStateException("Couldn't hide the location of " + getName() + " without write access"));
        // a link node in front is a folder holding the target, so the walk covers both
        RetrievedCapability top = linkPointer.orElse(pointer);
        WritableAbsoluteCapability cap = (WritableAbsoluteCapability) top.capability;
        SigningPrivateKeyAndPublicHash signer = top.fileAccess.getSigner(cap.rBaseKey, cap.wBaseKey.get(), entryWriter);
        return network.synchronizer.applyComplexUpdate(cap.owner, signer,
                        (s, c) -> upgradeSubtree(top, signer, s, c, network, crypto))
                .thenApply(s -> true);
    }

    private static CompletableFuture<Snapshot> upgradeSubtree(RetrievedCapability node,
                                                              SigningPrivateKeyAndPublicHash parentSigner,
                                                              Snapshot s,
                                                              Committer c,
                                                              NetworkAccess network,
                                                              Crypto crypto) {
        if (! (node.capability instanceof WritableAbsoluteCapability))
            return Futures.errored(new IllegalStateException("Upgrading a node needs write access"));
        WritableAbsoluteCapability cap = (WritableAbsoluteCapability) node.capability;
        SigningPrivateKeyAndPublicHash signer = node.fileAccess.getSigner(cap.rBaseKey, cap.wBaseKey.get(), Optional.of(parentSigner));
        boolean isDir = node.fileAccess.isDirectory();
        Optional<byte[]> streamSecret = isDir ? Optional.empty() : node.getProperties().streamSecret;
        return s.withWriter(cap.owner, cap.writer, network)
                .thenCompose(s1 -> upgradeChunks(cap, signer, streamSecret, s1, c, network, crypto))
                .thenCompose(s2 -> ! isDir ?
                        Futures.of(s2) :
                        network.getMetadata(s2.get(cap.writer), cap)
                                .thenCompose(updated -> updated.get().getAllChildrenCapabilitiesInSnapshot(s2, cap, crypto.hasher, network))
                                .thenCompose(caps -> network.retrieveAllMetadata(caps.stream()
                                        .map(n -> n.cap)
                                        .collect(Collectors.toList()), s2))
                                .thenCompose(children -> Futures.reduceAll(children.left, s2,
                                        (s3, child) -> upgradeSubtree(child, signer, s3, c, network, crypto),
                                        (a, b) -> b)));
    }

    private static CompletableFuture<Snapshot> upgradeChunks(WritableAbsoluteCapability cap,
                                                             SigningPrivateKeyAndPublicHash signer,
                                                             Optional<byte[]> streamSecret,
                                                             Snapshot s,
                                                             Committer c,
                                                             NetworkAccess network,
                                                             Crypto crypto) {
        return network.getMetadata(s.get(cap.writer), cap).thenCompose(opt -> {
            if (opt.isEmpty())
                return Futures.of(s);
            CryptreeNode chunk = opt.get();
            return chunk.upgradeToRestrictedFormat(s, c, cap, signer, network, crypto)
                    .thenCompose(s2 -> chunk.getNextChunkLocation(cap.rBaseKey, streamSecret, cap.getMapKey(), cap.bat, crypto.hasher)
                            .thenCompose(next -> upgradeChunks(cap.withMapKey(next.left, next.right), signer, streamSecret, s2, c, network, crypto)));
        });
    }

    @JsMethod
    public boolean isUserRoot() {
        if (pointer == null)
            return false;
        return ! pointer.fileAccess.hasParentLink(pointer.capability.rBaseKey);
    }

    public SymmetricKey getParentKey() {
        return pointer.getParentKey();
    }

    private Optional<SigningPrivateKeyAndPublicHash> getChildsEntryWriter() {
        return pointer.capability.wBaseKey
                .map(wBase -> pointer.fileAccess.getSigner(pointer.capability.rBaseKey, wBase, entryWriter));
    }

    @JsMethod
    public CompletableFuture<Set<FileWrapper>> getChildren(Hasher hasher, NetworkAccess network) {
        if (capTrie.isPresent())
            return capTrie.get().getChildren("", hasher, network);
        return getChildren(version, hasher, network, true);
    }

    @JsMethod
    public CompletableFuture<Boolean> getChildrenFromCaps(Set<NamedAbsoluteCapability> caps,
                                                          Consumer<Set<FileWrapper>> results,
                                                          Hasher hasher,
                                                          NetworkAccess network) {
        if (capTrie.isPresent()) {
            return capTrie.get().getChildren("", hasher, network)
                    .thenAccept(results)
                    .thenApply(x -> true);
        }
        Optional<SigningPrivateKeyAndPublicHash> childsEntryWriter = pointer.capability.wBaseKey
                .map(wBase -> pointer.fileAccess.getSigner(pointer.capability.rBaseKey, wBase, entryWriter));
        List<Set<NamedAbsoluteCapability>> batched = new ArrayList<>();
        Set<NamedAbsoluteCapability> currentBatch = new HashSet<>();
        batched.add(currentBatch);
        for (NamedAbsoluteCapability cap : caps) {
            currentBatch.add(cap);
            if (currentBatch.size() == ContentAddressedStorage.MAX_CHAMP_GETS) {
                currentBatch = new HashSet<>();
                batched.add(currentBatch);
            }
        }
        return Futures.combineAllInOrder(batched.stream()
                        .filter(b -> !b.isEmpty())
                        .map(b -> getFiles(owner(), b, childsEntryWriter, ownername, network, version)
                                .thenAccept(p -> results.accept(p.left)))
                        .collect(Collectors.toList()))
                .thenApply(x -> true);
    }

    public CompletableFuture<Set<FileWrapper>> getChildren(Snapshot version, Hasher hasher, NetworkAccess network, boolean allowDanglingLinks) {
        if (capTrie.isPresent())
            return capTrie.get().getChildren("", hasher, version.merge(this.version), network);
        if (isReadable()) {
            Optional<SigningPrivateKeyAndPublicHash> childsEntryWriter = pointer.capability.wBaseKey
                    .map(wBase -> pointer.fileAccess.getSigner(pointer.capability.rBaseKey, wBase, entryWriter));
            return pointer.fileAccess.getAllChildrenCapabilities(version, pointer.capability, hasher, network)
                    .thenCompose(childCaps -> getFiles(owner(), childCaps, childsEntryWriter, ownername, network, version)
                            .thenCompose(p -> {
                                if (! p.right.isEmpty()) {
                                    List<NamedAbsoluteCapability> dangling = p.right.stream()
                                            .map(c -> childCaps.stream().filter(nc -> nc.cap.equals(c)).findFirst().get())
                                            .collect(Collectors.toList());
                                    // try once more
                                    return getFiles(owner(), new HashSet<>(dangling), childsEntryWriter, ownername, network, version)
                                            .thenApply(retry -> {
                                                if (! retry.right.isEmpty()) {
                                                    List<NamedAbsoluteCapability> retryDangling = retry.right.stream()
                                                            .map(c -> childCaps.stream().filter(nc -> nc.cap.equals(c)).findFirst().get())
                                                            .collect(Collectors.toList());
                                                    List<String> names = retryDangling.stream().map(nc -> nc.name.name).collect(Collectors.toList());
                                                    if (! allowDanglingLinks) {
                                                        throw new IllegalStateException("Couldn't retrieve children " + names + " in dir " + getName());
                                                    }
                                                    LOG.info("Couldn't retrieve children " + names + " in dir " + getName());
                                                }
                                                HashSet<FileWrapper> res = new HashSet<>(p.left);
                                                res.addAll(retry.left);
                                                return res;
                                            });
                                }
                                return Futures.of(p.left);
                            }));
        }
        throw new IllegalStateException("Unreadable FileWrapper!");
    }

    public CompletableFuture<Set<FileWrapper>> getChildren(Set<String> names, Hasher hasher, NetworkAccess network, boolean allowDanglingLinks) {
        if (capTrie.isPresent())
            return capTrie.get().getChildren("", hasher, network)
                    .thenApply(kids -> kids.stream()
                            .filter(f -> names.contains(f.getName()))
                            .collect(Collectors.toSet()));

        if (isReadable()) {
            Optional<SigningPrivateKeyAndPublicHash> childsEntryWriter = pointer.capability.wBaseKey
                    .map(wBase -> pointer.fileAccess.getSigner(pointer.capability.rBaseKey, wBase, entryWriter));
            return version.withWriter(owner(), pointer.capability.writer, network)
                    .thenCompose(v -> pointer.fileAccess.getChildrenCapabilitiesByName(names, v, pointer.capability, hasher, network))
                    .thenCompose(childCaps -> getFiles(owner(), childCaps, childsEntryWriter, ownername, network, version)
                            .thenCompose(p -> {
                                if (! p.right.isEmpty()) {
                                    List<NamedAbsoluteCapability> dangling = p.right.stream()
                                            .map(c -> childCaps.stream().filter(nc -> nc.cap.equals(c)).findFirst().get())
                                            .collect(Collectors.toList());
                                    // try once more
                                    return getFiles(owner(), new HashSet<>(dangling), childsEntryWriter, ownername, network, version)
                                            .thenApply(retry -> {
                                                if (! retry.right.isEmpty()) {
                                                    List<NamedAbsoluteCapability> retryDangling = retry.right.stream()
                                                            .map(c -> childCaps.stream().filter(nc -> nc.cap.equals(c)).findFirst().get())
                                                            .collect(Collectors.toList());
                                                    List<String> failednames = retryDangling.stream().map(nc -> nc.name.name).collect(Collectors.toList());
                                                    if (! allowDanglingLinks) {
                                                        throw new IllegalStateException("Couldn't retrieve children " + failednames + " in dir " + getName());
                                                    }
                                                    LOG.info("Couldn't retrieve children " + failednames + " in dir " + getName());
                                                }
                                                p.left.addAll(retry.left);
                                                return p.left;
                                            });
                                }
                                return Futures.of(p.left);
                            }));
        }
        throw new IllegalStateException("Unreadable FileWrapper!");
    }

    /**
     *
     * @param owner
     * @param caps
     * @param entryWriter
     * @param ownername
     * @param network
     * @param version
     * @return the children, and the list of caps pointing to deleted files
     */
    private static CompletableFuture<Pair<Set<FileWrapper>, List<AbsoluteCapability>>> getFiles(PublicKeyHash owner,
                                                                                                Set<NamedAbsoluteCapability> caps,
                                                                                                Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                                                                String ownername,
                                                                                                NetworkAccess network,
                                                                                                Snapshot version) {
        if (caps.isEmpty())
            return Futures.of(new Pair<>(Collections.emptySet(), Collections.emptyList()));
        Set<PublicKeyHash> childWriters = caps.stream()
                .map(c -> c.cap.writer)
                .collect(Collectors.toSet());
        return version.withWriters(owner, childWriters, network)
                .thenCompose(fullVersion -> network.retrieveAllMetadata(caps.stream().map(n -> n.cap).collect(Collectors.toList()), fullVersion)
                        .thenCompose(p -> Futures.combineAllInOrder(p.left.stream()
                                // one child that can't be loaded, e.g. a link whose target is gone, is left out like a missing one
                                .map(rc -> Futures.asyncExceptionally(() -> {
                                            FileProperties props = rc.getProperties();
                                            if (! props.isLink)
                                                return Futures.of(Either.<FileWrapper, AbsoluteCapability>a(
                                                        new FileWrapper(rc, Optional.empty(), entryWriter, ownername, fullVersion)));
                                            return NetworkAccess.getFileFromLink(owner, rc, entryWriter, ownername, network, version)
                                                    .thenApply(Either::<FileWrapper, AbsoluteCapability>a);
                                        }, t -> {
                                            // a request that failed says nothing about the child, which hiding would make look deleted
                                            if (! (Exceptions.getRootCause(t) instanceof IllegalStateException))
                                                return Futures.errored(t);
                                            LOG.log(Level.INFO, "Couldn't load a child", t);
                                            return Futures.of(Either.<FileWrapper, AbsoluteCapability>b(rc.capability));
                                        }))
                                .collect(Collectors.toList())).thenApply(loaded -> {
                                    Set<FileWrapper> files = loaded.stream()
                                            .filter(e -> e.isA())
                                            .map(e -> e.a())
                                            .collect(Collectors.toSet());
                                    List<AbsoluteCapability> missing = new ArrayList<>(p.right);
                                    loaded.stream()
                                            .filter(e -> ! e.isA())
                                            .forEach(e -> missing.add(e.b()));
                                    return new Pair<>(files, missing);
                                })));
    }

    @JsMethod
    public CompletableFuture<Optional<FileWrapper>> getChild(String name, Hasher hasher, NetworkAccess network) {
        return getChild(version, name, network);
    }

    public CompletableFuture<Optional<FileWrapper>> getChild(Snapshot version,
                                                             String name,
                                                             NetworkAccess network) {
        if (capTrie.isPresent())
            return capTrie.get().getByPath("/" + name, version.mergeAndOverwriteWith(this.version), network.hasher, network);
        return pointer.fileAccess.getChild(name, pointer.capability, version, network.hasher, network)
                .thenCompose(rcOpt -> {
                    if (rcOpt.isEmpty())
                        return Futures.of(Optional.empty());
                    RetrievedCapability rc = rcOpt.get();
                    FileProperties props = rc.getProperties();
                    Optional<SigningPrivateKeyAndPublicHash> childsEntryWriter = pointer.capability.wBaseKey
                            .map(wBase -> pointer.fileAccess.getSigner(pointer.capability.rBaseKey, wBase, entryWriter));
                    if (! props.isLink)
                        return version.withWriter(owner(), rc.capability.writer, network)
                                .thenApply(fullVersion -> Optional.of(new FileWrapper(rc, Optional.empty(),
                                        childsEntryWriter, ownername, fullVersion)));
                    return version.withWriter(owner(), rc.capability.writer, network)
                            .thenCompose(fullVersion ->
                                    NetworkAccess.getFileFromLink(owner(), rc, childsEntryWriter, ownername, network, fullVersion)
                                            .thenApply(Optional::of));
                });
    }

    @JsMethod
    public String getOwnerName() {
        return ownername;
    }

    @JsMethod
    public boolean isDirectory() {
        boolean isNull = pointer == null;
        return isNull || pointer.fileAccess.isDirectory();
    }

    public boolean isLink() {
        return linkPointer.isPresent();
    }

    public boolean isDirty() {
        ensureUnmodified();
        return pointer.fileAccess.isDirty(pointer.capability.rBaseKey);
    }

    /**
     *
     * @param current
     * @param committer
     * @param network
     * @param crypto
     * @return updated cleaned version
     */
    public CompletableFuture<Pair<FileWrapper, Snapshot>> clean(Snapshot current,
                                                                Committer committer,
                                                                NetworkAccess network,
                                                                Crypto crypto) {
        if (!isDirty())
            return CompletableFuture.completedFuture(new Pair<>(this, current));
        if (isDirectory()) {
            throw new IllegalStateException("Directories are never dirty (they are cleaned immediately)!");
        } else if (isRestrictedKey() || isPending()) {
            return Futures.errored(new IllegalStateException("The owner must open " + getName() + " before it can be changed"));
        } else {
            WritableAbsoluteCapability currentCap = writableFilePointer();
            boolean isLink = isLink();
            Optional<RelativeCapability> parentCap = pointer.fileAccess.getParentCapability(pointer.capability.rBaseKey);
            Location parentOrLinkLocation = isLink ?
                    linkPointer.get().capability.getLocation() :
                    parentCap.get().getLocation(owner(), writer());
            SymmetricKey parentOrLinkParentKey = isLink ?
                    linkPointer.get().getParentKey() :
                    parentCap.get().rBaseKey;
            Optional<Bat> parentOrLinkBat = isLink ?
                    linkPointer.get().capability.bat :
                    parentCap.get().bat;
            return pointer.fileAccess.cleanAndCommit(current, committer, currentCap, currentCap, props.streamSecret,
                    Optional.empty(), signingPair(), SymmetricKey.random(),
                    parentOrLinkLocation, parentOrLinkBat, parentOrLinkParentKey, network, crypto)
                    .thenCompose(cwd -> {
                        setModified();
                        return getUpdated(cwd, network).thenApply(updated -> new Pair<>(updated, cwd));
                    });
        }
    }

    public CompletableFuture<Pair<byte[], Optional<Bat>>> getMapKey(long offset, NetworkAccess network, Crypto crypto) {
        CryptreeNode fileAccess = pointer.fileAccess;
        return fileAccess.retriever(pointer.capability.rBaseKey, props.streamSecret, getLocation().getMapKey(), pointer.capability.bat, crypto.hasher)
                .thenCompose(retriever -> retriever
                        .getMapLabelAt(version.get(writer()), writableFilePointer(),
                                getFileProperties().streamSecret, offset, getFileProperties().dataChunkSize(), crypto.hasher, network)
                        .thenApply(Optional::get));
    }

    /** Cut us to newSize if we are longer, as we are in the update rather than as our copy has us */
    @JsMethod
    public CompletableFuture<FileWrapper> truncate(long newSize, NetworkAccess network, Crypto crypto) {
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(), (current, committer) ->
                getUpdated(current, network).thenCompose(us -> us.truncate(current, committer, newSize, network, crypto))
        ).thenCompose(finished -> getUpdated(finished, network));
    }

    /** Make us newSize long, as we are in the update rather than as our copy has us: cut, grown reading as zeros past
     *  our end, or left as we are */
    public CompletableFuture<FileWrapper> resize(long newSize, NetworkAccess network, Crypto crypto) {
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(), (s, committer) -> getUpdated(s, network)
                        .thenCompose(us -> us.getSize() >= newSize ? us.truncate(s, committer, newSize, network, crypto) :
                                // a write past our end fills the gap before it with zeros, so one zero as our last byte will do
                                us.clean(s, committer, network, crypto).thenCompose(c -> c.left.overwriteSection(c.right, committer,
                                        AsyncReader.build(new byte[1]), newSize - 1, newSize, Optional.empty(), network, crypto, x -> {}))))
                .thenCompose(finished -> getUpdated(finished, network));
    }

    public CompletableFuture<Snapshot> truncate(Snapshot initialVersion, Committer committer, long newSize, NetworkAccess network, Crypto crypto) {
        return truncate(initialVersion, committer, newSize, true, network, crypto);
    }

    /** @param updateHash false if the caller sets our hash itself, later in the same update */
    private CompletableFuture<Snapshot> truncate(Snapshot initialVersion,
                                                 Committer committer,
                                                 long newSize,
                                                 boolean updateHash,
                                                 NetworkAccess network,
                                                 Crypto crypto) {
        if (isDirectory())
            return Futures.errored(new IllegalStateException("You cannot truncate a directory!"));
        FileProperties props = getFileProperties();
        if (props.size <= newSize)
            return CompletableFuture.completedFuture(initialVersion);

        return initialVersion.withWriter(owner(), writer(), network)
                .thenCompose(snapshot ->
                        getInputStream(snapshot.get(writer()), network, crypto, props.size, 1, x -> {}).thenCompose(originalReader -> {
                            long startOfLastChunk = newSize - (newSize % props.dataChunkSize());
                            return originalReader.seek(startOfLastChunk).thenCompose(seekedOriginal -> {
                                byte[] lastChunk = new byte[(int)(newSize % props.dataChunkSize())];
                                // chunk 0 takes our new size, dropping our hash, before any chunk goes, so however much of
                                // this lands we read as cut
                                return seekedOriginal.readIntoArray(lastChunk, 0, lastChunk.length)
                                        .thenCompose(read -> pointer.fileAccess.updateProperties(snapshot, committer, writableFilePointer(),
                                                entryWriter, props.withSize(newSize), network))
                                        .thenCompose(resized -> {
                                            // then the chunks wholly past the cut go; chunk 0, our entry point, stays
                                            int kept = getNumberOfChunks(newSize, props.dataChunkSize());
                                            if (props.chunkCount() <= kept)
                                                return Futures.of(resized);
                                            return getMapKey(kept * (long) props.dataChunkSize(), network, crypto).thenCompose(firstGone ->
                                                    IpfsTransaction.call(owner(), tid ->
                                                                    deleteFileChunks(props.streamSecret.get(), props.chunkCount() - kept, writableFilePointer().withMapKey(firstGone.left, firstGone.right),
                                                                            signingPair(), tid, crypto.hasher, network, resized, committer),
                                                            network.dhtClient));
                                        })
                                        // and the chunk the cut is in is written again without the bytes past it, chunk 0
                                        // for a cut to nothing
                                        .thenCompose(deleted -> getUpdated(deleted, network).thenCompose(f -> f.clean(deleted, committer, network, crypto)
                                                .thenCompose(p -> p.left.overwriteSection(p.right, committer,
                                                        AsyncReader.build(lastChunk), startOfLastChunk, newSize, Optional.empty(), false, network, crypto, x -> {}))))
                                        .thenCompose(cut -> {
                                            if (! updateHash)
                                                return Futures.of(cut);
                                            // the whole chunks before the cut are as they were
                                            int whole = (int) (newSize / props.dataChunkSize());
                                            HashTreeBuilder hashes = new HashTreeBuilder(newSize, props.dataChunkSize());
                                            return (lastChunk.length > 0 || newSize == 0 ? hashes.setChunk(whole, lastChunk, crypto.hasher) : Futures.of(true))
                                                    .thenCompose(x -> keepStoredHashes(hashes, snapshot, whole, network))
                                                    .thenCompose(x -> storeTreeHash(cut, committer, Optional.of(hashes), network, crypto));
                                        });
                            });
                        }));
    }

    public static int getNumberOfChunks(long size, int chunkSize) {
        if (size == 0)
            return 1;
        return (int)((size + chunkSize - 1)/chunkSize);
    }

    public List<Location> generateChildLocationsFromSize(long fileSize, int chunkSize, SafeRandom random) {
        return generateChildLocations(getNumberOfChunks(fileSize, chunkSize), random);
    }

    public List<Location> generateChildLocations(int numberOfChunks,
                                                        SafeRandom random) {
        return IntStream.range(0, numberOfChunks + 1) //have to have one extra location
                .mapToObj(e -> new Location(owner(), writer(), random.randomBytes(32)))
                .collect(Collectors.toList());
    }

    @JsMethod
    public CompletableFuture<FileWrapper> appendFileJS(String filename,
                                                       AsyncReader fileData,
                                                       int lengthHi,
                                                       int lengthLow,
                                                       NetworkAccess network,
                                                       Crypto crypto,
                                                       ProgressConsumer<Long> monitor) {
        long fileSize = LongUtil.intsToLong(lengthHi, lengthLow);
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                (s, committer) -> getChild(s, filename, network).thenCompose(childOpt -> {
                if (childOpt.isEmpty()) {
                    throw new IllegalStateException("File does not exists with name " + filename);
                } else {
                    FileProperties props = childOpt.get().getFileProperties();
                    if (props.isHidden) {
                        throw new IllegalStateException("File is hidden " + filename);
                    }
                    long startIndex = props.size;
                    return uploadFileSection(s, committer, filename, fileData,
                            false, startIndex, startIndex + fileSize, Optional.empty(), false, true, false,
                            network, crypto, () -> false, monitor, crypto.random.randomBytes(32), Optional.empty(),
                            Optional.of(Bat.random(crypto.random)), mirrorBatId());
                }
        })).thenCompose(finished -> getUpdated(finished, network));
    }

    public CompletableFuture<FileWrapper> uploadFileJS(String filename,
                                                       AsyncReader fileData,
                                                       int lengthHi,
                                                       int lengthLow,
                                                       boolean overwriteExisting,
                                                       Optional<BatId> mirrorBat,
                                                       NetworkAccess network,
                                                       Crypto crypto,
                                                       ProgressConsumer<Long> monitor,
                                                       TransactionService transactions,
                                                       Function<FileUploadTransaction, CompletableFuture<Boolean>> resumeFile) {
        return uploadFileJS(filename, fileData, lengthHi, lengthLow, overwriteExisting, mirrorBat, network, crypto,
                monitor, transactions, resumeFile, () -> false);
    }

    @JsMethod
    public CompletableFuture<FileWrapper> uploadFileJS(String filename,
                                                       AsyncReader fileData,
                                                       int lengthHi,
                                                       int lengthLow,
                                                       boolean overwriteExisting,
                                                       Optional<BatId> mirrorBat,
                                                       NetworkAccess network,
                                                       Crypto crypto,
                                                       ProgressConsumer<Long> monitor,
                                                       TransactionService transactions,
                                                       Function<FileUploadTransaction, CompletableFuture<Boolean>> resumeFile,
                                                       Supplier<Boolean> isCancelled) {
        FileUploadProperties fileProps = new FileUploadProperties(filename, () -> fileData, lengthHi, lengthLow, Optional.empty(), Optional.empty(), false, overwriteExisting, monitor);
        FolderUploadProperties currentFolder = new FolderUploadProperties(Collections.emptyList(), Collections.singletonList(fileProps));
        return uploadSubtree(Stream.of(currentFolder), mirrorBat, network, crypto, transactions, resumeFile, f -> Futures.of(true), () -> true, isCancelled);
    }

    public CompletableFuture<Pair<Snapshot, Optional<NamedRelativeCapability>>> resumeUpload(FileUploadTransaction txn,
                                                                                             AsyncReader data,
                                                                                             Supplier<Boolean> isCancelled,
                                                                                             ProgressConsumer<Long> monitor,
                                                                                             Snapshot s,
                                                                                             Committer c,
                                                                                             NetworkAccess network,
                                                                                             Crypto crypto) {
        RelativeCapability fromParent = writableFilePointer().relativise(txn.writeCap());
        FileProperties props = txn.props;
        CompletableFuture<Optional<HashTree>> txnHash = txn.hash.isPresent() ?
                Futures.of(txn.hash) :
                HashTree.buildParallel(p -> data, (int) (txn.size() >>> 32), (int) txn.size(), props.dataChunkSize(), crypto.hasher, 1)
                        .thenApply(Optional::of);
        // first find how many chunks were already uploaded, then seek reader to that offset and continue
        long totalChunks = (txn.size() + props.dataChunkSize() - 1) / props.dataChunkSize();
        return txnHash
                .thenCompose(hash -> findFirstAbsentChunkIndex(txn.streamSecret(), txn.getFirstLocation(), txn.firstBat, totalChunks, s, network, crypto)
                        .thenCompose(startChunkIndex -> {
                            monitor.accept(Math.min(startChunkIndex * props.dataChunkSize(), txn.size()));
                            boolean prePathlessLinks = pointer.fileAccess.keepsPrePathlessLinksFormat(pointer.capability.rBaseKey);
                            FileUploader uploader = new FileUploader(txn.targetFilename(), data, startChunkIndex*(long)props.dataChunkSize(),
                                    txn.size(), txn.baseKey, txn.dataKey, getLocation(), getPointer().capability.bat, getParentKey(),
                                    monitor, props, hash, txn.getFirstLocation().getMapKey(), txn.firstBat, isCancelled, isRestrictedKey(),
                                    prePathlessLinks);
                            return uploader.uploadFrom(s, c, network, startChunkIndex.intValue(), txn.getFirstLocation().owner,
                                    signingPair(), mirrorBatId(), crypto.random, crypto.hasher)
                                    // chunks stored before a link hid this folder can't be read through the link
                                    .thenCompose(v -> prePathlessLinks || startChunkIndex == 0 ? Futures.of(v) :
                                            upgradeChunks(txn.writeCap(), signingPair(), Optional.of(txn.streamSecret()), v, c, network, crypto));
                        })).thenApply(v -> new Pair<>(v, Optional.of(new NamedRelativeCapability(txn.targetFilename(), fromParent,
                        Optional.of(props.isDirectory), Optional.of(props.mimeType), Optional.of(props.created)))));
    }

    /** How much of the file an interrupted upload into this folder was for is already stored, which
     *  resuming it (resumeUpload) does not send again.
     */
    public CompletableFuture<Long> storedOfUpload(FileUploadTransaction txn, NetworkAccess network, Crypto crypto) {
        int chunkSize = txn.props.dataChunkSize();
        long totalChunks = (txn.size() + chunkSize - 1) / chunkSize;
        return findFirstAbsentChunkIndex(txn.streamSecret(), txn.getFirstLocation(), txn.firstBat, totalChunks, version, network, crypto)
                .thenApply(chunks -> Math.min(chunks * chunkSize, txn.size()));
    }

    // 8-ary search: PROBE_COUNT probes per CHAMP call, narrowing the range by ~8x each round.
    private static final int PROBE_COUNT = 8;

    /**
     * Finds the first chunk index in [0, totalChunks] that has not yet been uploaded, using an
     * 8-ary search so each round issues PROBE_COUNT lookups in a single ChampWrapper call and
     * narrows the range by ~8x.
     *
     * The first call probes at chunk 0, totalChunks/8, 2*totalChunks/8, ..., 7*totalChunks/8
     * simultaneously — chunk 0 is included so no separate round-trip is needed even when
     * the upload has not started yet.
     *
     * Key derivation is cumulative left-to-right so total hash work is O(totalChunks).
     */
    private CompletableFuture<Long> findFirstAbsentChunkIndex(byte[] streamSecret,
                                                              Location firstLoc,
                                                              Optional<Bat> firstBat,
                                                              long totalChunks,
                                                              Snapshot s,
                                                              NetworkAccess network,
                                                              Crypto crypto) {
        if (totalChunks == 0)
            return Futures.of(0L);
        Function<List<Pair<byte[], Optional<Bat>>>, CompletableFuture<List<Boolean>>> lookup =
                caps -> network.chunksArePresent(s, firstLoc.owner, firstLoc.writer, caps);
        return binarySearchAbsentChunk(streamSecret, 0L, totalChunks,
                firstLoc.getMapKey(), firstBat, lookup, getFileProperties().dataChunkSize(), crypto.hasher);
    }

    /**
     * 8-ary search step.  Invariant: the answer is in [lo, hi], chunk[hi] is absent.
     * chunk[lo] is included as the first probe (probe[0] = lo) so an absent first chunk
     * is detected immediately without any prior invariant assumption.
     *
     * probeIndices[i] = lo + i * rangeSize / batchSize  (i = 0..batchSize-1)
     * → probe[0] = lo, probe[1] ≈ lo + 1/8 range, …, probe[7] ≈ lo + 7/8 range.
     */
    public static CompletableFuture<Long> binarySearchAbsentChunk(byte[] streamSecret,
                                                                  long lo,
                                                                  long hi,
                                                                  byte[] loKey,
                                                                  Optional<Bat> loBat,
                                                                  Function<List<Pair<byte[], Optional<Bat>>>, CompletableFuture<List<Boolean>>> lookup,
                                                                  int chunkSize,
                                                                  Hasher hasher) {
        if (lo >= hi)
            return Futures.of(lo);

        long rangeSize = hi - lo;
        int batchSize = (int) Math.min(rangeSize, PROBE_COUNT);

        long[] probeIndices = new long[batchSize];
        for (int i = 0; i < batchSize; i++)
            probeIndices[i] = lo + (long) i * rangeSize / batchSize;
        // probe[0] = lo; probe[batchSize-1] = lo+(batchSize-1)*rangeSize/batchSize < hi ✓

        Pair<byte[], Optional<Bat>>[] probes = new Pair[batchSize];
        probes[0] = new Pair<>(loKey, loBat);  // 0 steps from lo — no derivation needed
        return deriveProbesForIndices(streamSecret, loKey, loBat, lo, probeIndices, 1, probes, chunkSize, hasher)
                .thenCompose(ps -> lookup.apply(Arrays.asList(ps))
                        .thenCompose(presentFlags -> {
                            for (int i = 0; i < batchSize; i++) {
                                if (!presentFlags.get(i)) {
                                    if (i == 0) return Futures.of(lo);  // chunk lo itself is absent
                                    // probe[i-1] present, probe[i] absent → answer in (probe[i-1], probe[i]]
                                    return binarySearchAbsentChunk(streamSecret,
                                            probeIndices[i - 1], probeIndices[i], ps[i - 1].left, ps[i - 1].right, lookup, chunkSize, hasher);
                                }
                            }
                            // All probes present → advance lo to last probe; guard against rangeSize=1 loop
                            long newLo = probeIndices[batchSize - 1];
                            if (newLo + 1 >= hi) return Futures.of(hi);
                            return binarySearchAbsentChunk(streamSecret,
                                    newLo, hi, ps[batchSize - 1].left, ps[batchSize - 1].right, lookup, chunkSize, hasher);
                        }));
    }

    /** Derives (mapKey, bat) pairs for each probe index cumulatively. */
    private static CompletableFuture<Pair<byte[], Optional<Bat>>[]> deriveProbesForIndices(
            byte[] streamSecret,
            byte[] prevKey,
            Optional<Bat> prevBat,
            long prevIndex,
            long[] probeIndices,
            int pos,
            Pair<byte[], Optional<Bat>>[] probes,
            int chunkSize,
            Hasher hasher) {
        if (pos == probes.length)
            return Futures.of(probes);
        long steps = probeIndices[pos] - prevIndex;
        return FileProperties.calculateMapKey(streamSecret, prevKey, prevBat, steps * chunkSize, chunkSize, hasher)
                .thenCompose(kp -> {
                    probes[pos] = kp;
                    return deriveProbesForIndices(streamSecret, kp.left, kp.right, probeIndices[pos], probeIndices, pos + 1, probes, chunkSize, hasher);
                });
    }

    @JsMethod
    public CompletableFuture<FileWrapper> uploadOrReplaceFile(String filename,
                                                              AsyncReader fileData,
                                                              int fileSizeHi,
                                                              int fileSizeLow,
                                                              NetworkAccess network,
                                                              Crypto crypto,
                                                              ProgressConsumer<Long> monitor) {
        long fileSize = (fileSizeLow & 0xFFFFFFFFL) + ((fileSizeHi & 0xFFFFFFFFL) << 32);
        Supplier<Boolean> isCancelled = () -> false; // TODO support in UI
        return uploadOrReplaceFile(filename, fileData, fileSize, network, crypto, isCancelled, monitor,
                crypto.random.randomBytes(32), Optional.of(Bat.random(crypto.random)), mirrorBatId());
    }

    public CompletableFuture<FileWrapper> uploadOrReplaceFile(String filename,
                                                              AsyncReader fileData,
                                                              long length,
                                                              NetworkAccess network,
                                                              Crypto crypto,
                                                              Supplier<Boolean> isCancelled,
                                                              ProgressConsumer<Long> monitor) {
        return uploadOrReplaceFile(filename, fileData, length, network, crypto, isCancelled, monitor,
                crypto.random.randomBytes(32), Optional.of(Bat.random(crypto.random)), mirrorBatId());
    }

    public CompletableFuture<FileWrapper> uploadFileWithHash(String filename,
                                                             AsyncReader fileData,
                                                             long length,
                                                             Optional<HashTree> hash,
                                                             Optional<LocalDateTime> modificationTime,
                                                             Optional<Thumbnail> thumbnail,
                                                             NetworkAccess network,
                                                             Crypto crypto,
                                                             ProgressConsumer<Long> monitor) {
        return uploadFileWithHash(filename, fileData, length, hash, modificationTime, thumbnail, Optional.empty(),
                network, crypto, () -> false, monitor);
    }

    public CompletableFuture<FileWrapper> uploadFileWithHash(String filename,
                                                             AsyncReader fileData,
                                                             long length,
                                                             Optional<HashTree> hash,
                                                             Optional<LocalDateTime> modificationTime,
                                                             Optional<Thumbnail> thumbnail,
                                                             Optional<ResumeUploadProps> props,
                                                             NetworkAccess network,
                                                             Crypto crypto,
                                                             Supplier<Boolean> isCancelled,
                                                             ProgressConsumer<Long> monitor) {
        return uploadFileWithHash(filename, fileData, length, hash, Optional.empty(), Optional.empty(), modificationTime,
                thumbnail, props, network, crypto, isCancelled, monitor);
    }

    /** A resumable upload whose hash is only known once it has read all of the file, as that of what it read: the
     *  file is uploaded under hash, and given readHash before it is linked here, so it is never seen with a hash
     *  that isn't that of its contents. The file may have changed, and changed length, since a stopped upload with
     *  props wrote its first chunks: changedChunks gives which of the first n it has written no longer hold what the
     *  file does, which are written again first, and any past the file's end go.
     */
    public CompletableFuture<FileWrapper> uploadFileWithReadHash(String filename,
                                                                 AsyncReader fileData,
                                                                 long length,
                                                                 HashTree hash,
                                                                 Supplier<CompletableFuture<HashTree>> readHash,
                                                                 Function<Long, CompletableFuture<List<Long>>> changedChunks,
                                                                 Optional<LocalDateTime> modificationTime,
                                                                 Optional<Thumbnail> thumbnail,
                                                                 ResumeUploadProps props,
                                                                 NetworkAccess network,
                                                                 Crypto crypto,
                                                                 Supplier<Boolean> isCancelled,
                                                                 ProgressConsumer<Long> monitor) {
        return uploadFileWithHash(filename, fileData, length, Optional.of(hash), Optional.of(readHash), Optional.of(changedChunks),
                modificationTime, thumbnail, Optional.of(props), network, crypto, isCancelled, monitor);
    }

    private CompletableFuture<FileWrapper> uploadFileWithHash(String filename,
                                                              AsyncReader fileData,
                                                              long length,
                                                              Optional<HashTree> hash,
                                                              Optional<Supplier<CompletableFuture<HashTree>>> readHash,
                                                              Optional<Function<Long, CompletableFuture<List<Long>>>> changedChunks,
                                                              Optional<LocalDateTime> modificationTime,
                                                              Optional<Thumbnail> thumbnail,
                                                              Optional<ResumeUploadProps> props,
                                                              NetworkAccess network,
                                                              Crypto crypto,
                                                              Supplier<Boolean> isCancelled,
                                                              ProgressConsumer<Long> monitor) {
        if (! isWritable())
            throw new IllegalStateException("Folder not writable!");
        if (! isDirectory())
            throw new IllegalStateException("Cannot upload a file into a file!");
        int folderChunkSize = chunkSizeForNewChild();
        // an upload that can be resumed keeps the size it was hashed at, which any chunks it has sent were cut at
        int chunkSize = props.isPresent() && hash.isPresent() && hash.get().chunkSize != 0 ? hash.get().chunkSize : folderChunkSize;
        if (chunkSize != folderChunkSize && chunkSize != Chunk.LEGACY_SIZE
                && signingPair().secret.type() == peergos.shared.crypto.asymmetric.PublicSigningKey.Type.Ed25519)
            return Futures.errored(new IllegalStateException("Upload of " + filename + " was hashed at chunk size "
                    + chunkSize + ", but a new file here gets " + folderChunkSize));

        return network.synchronizer.applyComplexUpdate(owner(), signingPair(), (current, committer) ->
                        (props.isPresent() ?
                                calculateMimeType(fileData, length, filename)
                                        .thenCompose(mimeType -> fileData.reset().thenCompose(resetData -> (changedChunks.isEmpty() ?
                                                Futures.of(current) :
                                                repairUploaded(current, committer, props.get(), length, resetData, changedChunks.get(),
                                                        modificationTime, network, crypto))
                                                .thenCompose(repaired -> resumeUpload(new FileUploadTransaction(System.currentTimeMillis(),
                                                filename, filename, new FileProperties(filename,
                                                false, false, mimeType, length, modificationTime.orElseGet(() -> LocalDateTime.now(ZoneOffset.UTC)),
                                                modificationTime.orElseGet(() -> LocalDateTime.now(ZoneOffset.UTC)), false, thumbnail, props.map(p -> p.streamSecret), hash.map(t -> t.branch(0)), chunkSize),
                                                hash,
                                                signingPair(), new Location(owner(), writer(), props.get().firstChunkMapKey),
                                                props.map(p -> p.firstChunkBat), length, props.get().baseKey, props.get().dataKey,
                                                props.get().writeKey, props.get().streamSecret), resetData, isCancelled, monitor, repaired, committer, network, crypto))
                                                .thenCompose(p -> readHash.isEmpty() ? Futures.of(p) :
                                                        relabel(p, committer, uploadCap(props.get()), hash, length, modificationTime,
                                                                readHash.get(), network, crypto)))) :
                                uploadFileSection(current, committer, filename, fileData, thumbnail, false, 0, length, hash,
                                        modificationTime, Optional.empty(), Optional.empty(), Optional.empty(),
                                        false, false, false,
                                        network, crypto, isCancelled, monitor, crypto.random.randomBytes(32),
                                        Optional.of(crypto.random.randomBytes(32)), Optional.of(Bat.random(crypto.random)), mirrorBatId()))
                                .thenCompose(p -> getUpdated(p.left, network)
                                        .thenCompose(latest -> p.right.isEmpty() ?
                                                Futures.of(p.left) :
                                                latest.addChildPointer(p.left, committer, p.right.get(), network, crypto))))
                .thenCompose(finalBase -> getUpdated(finalBase, network));
    }

    private WritableAbsoluteCapability uploadCap(ResumeUploadProps props) {
        return new WritableAbsoluteCapability(owner(), writer(), props.firstChunkMapKey, Optional.of(props.firstChunkBat),
                props.baseKey, props.writeKey);
    }

    /** Gives an upload, which may have resumed from chunks written when the file was another length, the file's
     *  length and modified time, and the hash of what it read, before it is linked */
    private CompletableFuture<Pair<Snapshot, Optional<NamedRelativeCapability>>> relabel(Pair<Snapshot, Optional<NamedRelativeCapability>> uploaded,
                                                                                         Committer committer,
                                                                                         WritableAbsoluteCapability cap,
                                                                                         Optional<HashTree> hash,
                                                                                         long length,
                                                                                         Optional<LocalDateTime> modified,
                                                                                         Supplier<CompletableFuture<HashTree>> readHash,
                                                                                         NetworkAccess network,
                                                                                         Crypto crypto) {
        return readHash.get().thenCompose(read -> network.getFile(uploaded.left, cap, getChildsEntryWriter(), ownername).thenCompose(f -> {
            FileProperties props = f.get().getFileProperties();
            FileProperties wanted = props.withSize(length).withModified(modified.orElse(props.modified));
            boolean propsRight = props.size == length && props.modified.equals(wanted.modified);
            if (propsRight && hash.isPresent() && hash.get().rootHash.equals(read.rootHash))
                return Futures.of(uploaded);
            // the size goes first, as it decides which chunks hold the hash
            CompletableFuture<Snapshot> sized = propsRight ? Futures.of(uploaded.left) :
                    f.get().pointer.fileAccess.updateProperties(uploaded.left, committer, cap, f.get().entryWriter, wanted, network);
            return sized.thenCompose(s -> network.getFile(s, cap, getChildsEntryWriter(), ownername)
                            .thenCompose(g -> g.get().getHashUpdates(read, network, crypto.hasher))
                            .thenCompose(updates -> bulkSetSameNameProperties(s, committer, owner(), updates, network)))
                    .thenApply(s -> new Pair<>(s, uploaded.right));
        }));
    }

    /** Makes the chunks a stopped upload with props wrote hold what fileData, now length long, does, so the upload can
     *  carry on from them: they are made a whole file, those changedChunks gives are written again, and any past its
     *  end go.
     */
    private CompletableFuture<Snapshot> repairUploaded(Snapshot s,
                                                       Committer committer,
                                                       ResumeUploadProps props,
                                                       long length,
                                                       AsyncReader fileData,
                                                       Function<Long, CompletableFuture<List<Long>>> changedChunks,
                                                       Optional<LocalDateTime> modified,
                                                       NetworkAccess network,
                                                       Crypto crypto) {
        WritableAbsoluteCapability cap = uploadCap(props);
        return network.getFile(s, cap, getChildsEntryWriter(), ownername).thenCompose(uploaded -> {
            if (uploaded.isEmpty())
                return Futures.of(s);
            FileWrapper f = uploaded.get();
            FileProperties fp = f.getFileProperties();
            return findFirstAbsentChunkIndex(props.streamSecret, new Location(owner(), writer(), props.firstChunkMapKey),
                    Optional.of(props.firstChunkBat), fp.chunkCount(), s, network, crypto).thenCompose(written -> {
                long present = Math.min(fp.size, written * fp.dataChunkSize());
                CompletableFuture<Snapshot> whole = present == fp.size ? Futures.of(s) :
                        f.pointer.fileAccess.updateProperties(s, committer, cap, f.entryWriter, fp.withSize(present), network);
                return whole.thenCompose(v -> changedChunks.apply(written).thenCompose(changed -> Futures.reduceAll(changed, v,
                                (w, i) -> f.getUpdated(w, network).thenCompose(us -> {
                                    long start = i * fp.dataChunkSize();
                                    long end = Math.min(start + fp.dataChunkSize(), length);
                                    return fileData.seek(start).thenCompose(in -> us.overwriteSection(w, committer, in, start, end,
                                            // the resume counts these, with the rest it carries on from
                                            modified, false, network, crypto, x -> {}));
                                }), (a, b) -> b)))
                        .thenCompose(v -> f.getUpdated(v, network).thenCompose(us -> us.truncate(v, committer, length, false, network, crypto)));
            });
        });
    }

    public CompletableFuture<FileWrapper> uploadOrReplaceFile(String filename,
                                                              AsyncReader fileData,
                                                              long length,
                                                              NetworkAccess network,
                                                              Crypto crypto,
                                                              Supplier<Boolean> isCancelled,
                                                              ProgressConsumer<Long> monitor,
                                                              byte[] firstChunkMapKey,
                                                              Optional<Bat> firstChunkBat,
                                                              Optional<BatId> mirrorBat) {
        if (isWritable())
            return replaceFile(filename, fileData, length, false, network, crypto, isCancelled, monitor,
                    firstChunkMapKey, firstChunkBat, mirrorBat);
        return replaceChild(filename, fileData, length, network, crypto, monitor);
    }

    /** Replace the contents of a file we can write in a directory we can't: the file keeps its place, so only its own
     *  writing space changes. Truncating and writing happen in one update, as in replaceFile.
     */
    private CompletableFuture<FileWrapper> replaceChild(String filename,
                                                        AsyncReader fileData,
                                                        long length,
                                                        NetworkAccess network,
                                                        Crypto crypto,
                                                        ProgressConsumer<Long> monitor) {
        return getChild(filename, crypto.hasher, network)
                .thenCompose(c -> {
                    if (c.isEmpty())
                        return Futures.errored(new IllegalStateException("Cannot upload a file to a directory without write access!"));
                    FileWrapper child = c.get();
                    if (! child.isWritable())
                        return Futures.errored(new IllegalStateException("Cannot overwrite a file without write access!"));
                    // the file may have grown since our copy of this folder was taken, so cut it as it is now
                    return network.synchronizer.applyComplexUpdate(owner(), child.signingPair(),
                                    (current, committer) -> child.getUpdated(current, network)
                                            .thenCompose(now -> now.truncate(current, committer, length, network, crypto))
                                            .thenCompose(truncated -> child.getUpdated(truncated, network)
                                                    .thenCompose(updatedChild -> updateExistingChild(truncated, committer,
                                                            updatedChild, fileData, 0, length, network, crypto, monitor))))
                            .thenApply(childVersion -> withVersion(version.mergeAndOverwriteWith(childVersion)));
                });
    }

    /** Write a file's new contents and cut off any old tail in one update, so a failure part way leaves the old
     *  version rather than the new contents followed by the end of the old ones.
     */
    private CompletableFuture<FileWrapper> replaceFile(String filename,
                                                       AsyncReader fileData,
                                                       long length,
                                                       boolean isHidden,
                                                       NetworkAccess network,
                                                       Crypto crypto,
                                                       Supplier<Boolean> isCancelled,
                                                       ProgressConsumer<Long> monitor,
                                                       byte[] firstChunkMapKey,
                                                       Optional<Bat> firstChunkBat,
                                                       Optional<BatId> mirrorBat) {
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(), (current, committer) ->
                        uploadFileSection(current, committer, filename, fileData, isHidden, 0, length, Optional.empty(),
                                false, true, true, network, crypto, isCancelled, monitor, firstChunkMapKey,
                                Optional.empty(), firstChunkBat, mirrorBat))
                .thenCompose(finalBase -> getUpdated(finalBase, network));
    }

    public CompletableFuture<Snapshot> uploadOrReplaceFile(String filename,
                                                           AsyncReader fileData,
                                                           long length,
                                                           boolean isHidden,
                                                           Snapshot s,
                                                           Committer c,
                                                           NetworkAccess network,
                                                           Crypto crypto,
                                                           Supplier<Boolean> isCancelled,
                                                           ProgressConsumer<Long> monitor,
                                                           byte[] firstChunkMapKey,
                                                           Optional<Bat> firstChunkBat,
                                                           Optional<BatId> mirrorBat) {
        return uploadFileSection(s, c, filename, fileData, isHidden, 0, length,
                Optional.empty(), false, true, true, network, crypto,
                isCancelled, monitor, firstChunkMapKey, Optional.empty(), firstChunkBat, mirrorBat);
    }

    public CompletableFuture<FileWrapper> uploadAndReturnFile(String filename,
                                                              AsyncReader fileData,
                                                              long length,
                                                              boolean isHidden,
                                                              Optional<BatId> mirrorBat,
                                                              NetworkAccess network,
                                                              Crypto crypto) {
        return uploadAndReturnFile(filename, fileData, length, isHidden, () -> false, x -> {}, mirrorBat, network, crypto);
    }

    public CompletableFuture<FileWrapper> uploadAndReturnFile(String filename,
                                                              AsyncReader fileData,
                                                              long length,
                                                              boolean isHidden,
                                                              Supplier<Boolean> isCancelled,
                                                              ProgressConsumer<Long> progressMonitor,
                                                              Optional<BatId> mirrorBat,
                                                              NetworkAccess network,
                                                              Crypto crypto) {
        if (isWritable())
            return replaceFile(filename, fileData, length, isHidden, network, crypto, isCancelled, progressMonitor,
                    crypto.random.randomBytes(32), Optional.of(Bat.random(crypto.random)), mirrorBat)
                    .thenCompose(f -> f.getChild(filename, crypto.hasher, network))
                    .thenApply(Optional::get);
        return replaceChild(filename, fileData, length, network, crypto, progressMonitor)
                .thenCompose(f -> f.getChild(filename, crypto.hasher, network))
                .thenApply(Optional::get);
    }

    @JsMethod
    public CompletableFuture<FileWrapper> overwriteFileJS(AsyncReader fileData,
                                                          int endHigh,
                                                          int endLow,
                                                          NetworkAccess network,
                                                          Crypto crypto,
                                                          ProgressConsumer<Long> monitor) {
        long newSize = LongUtil.intsToLong(endHigh, endLow);
        return overwriteFile(fileData, newSize, network, crypto, monitor);
    }

    public CompletableFuture<Snapshot> overwriteFile(AsyncReader fileData,
                                                     long newSize,
                                                     NetworkAccess network,
                                                     Crypto crypto,
                                                     ProgressConsumer<Long> monitor,
                                                     Snapshot s,
                                                     Committer committer) {
        long size = getSize();
        return clean(s, committer, network, crypto)
                .thenCompose(u -> u.left.overwriteSection(u.right, committer, fileData,
                        0L, newSize, Optional.empty(), network, crypto, monitor))
                .thenCompose(v -> newSize >= size ?
                        Futures.of(v) :
                        getUpdated(v, network)
                                .thenCompose(f -> f.truncate(v, committer, newSize, network, crypto)));
    }

    public CompletableFuture<FileWrapper> overwriteFile(AsyncReader fileData,
                                                        long newSize,
                                                        NetworkAccess network,
                                                        Crypto crypto,
                                                        ProgressConsumer<Long> monitor) {
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                (s, committer) -> overwriteFile(fileData, newSize, network, crypto, monitor, s, committer))
                .thenCompose(v -> getUpdated(v, network));
    }

    public CompletableFuture<FileWrapper> overwriteChangedChunks(AsyncReader newData,
                                                                  long newSize,
                                                                  NetworkAccess network,
                                                                  Crypto crypto,
                                                                  ProgressConsumer<Long> monitor) {
        return overwriteChangedChunks(newData, newSize, Optional.empty(), Optional.empty(), network, crypto, monitor);
    }

    /** Overwrite the contents, and set the new contents' hash and modified time, in one update, so a failure part
     *  way can't leave new contents described by the old hash or time.
     */
    public CompletableFuture<FileWrapper> overwriteChangedChunks(AsyncReader newData,
                                                                  long newSize,
                                                                  Optional<HashTree> newHash,
                                                                  Optional<LocalDateTime> modified,
                                                                  NetworkAccess network,
                                                                  Crypto crypto,
                                                                  ProgressConsumer<Long> monitor) {
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                        (s, committer) -> overwriteChangedChunks(s, committer, newData, newSize, network, crypto, monitor)
                                .thenCompose(written -> setHashAndModified(written, committer, newHash, modified, network, crypto)))
                .thenCompose(v -> getUpdated(v, network));
    }

    /** Unchanged chunks are found by comparing with the file's chunk hashes, so they must be those of the file as it
     *  is now, not as our copy has it.
     */
    private CompletableFuture<Snapshot> overwriteChangedChunks(Snapshot s,
                                                               Committer committer,
                                                               AsyncReader newData,
                                                               long newSize,
                                                               NetworkAccess network,
                                                               Crypto crypto,
                                                               ProgressConsumer<Long> monitor) {
        return getUpdated(s, network)
                .thenCompose(current -> current.overwriteChangedChunksOf(s, committer, newData, newSize, network, crypto, monitor));
    }

    private CompletableFuture<Snapshot> overwriteChangedChunksOf(Snapshot s,
                                                                 Committer committer,
                                                                 AsyncReader newData,
                                                                 long newSize,
                                                                 NetworkAccess network,
                                                                 Crypto crypto,
                                                                 ProgressConsumer<Long> monitor) {
        long existingSize = getSize();
        int chunkSize = getFileProperties().dataChunkSize();
        int nChunks = newSize == 0 ? 1 : (int) ((newSize + chunkSize - 1) / chunkSize);
        Optional<HashBranch> existingBranch = getFileProperties().treeHash;

        // a stored list of another length than the file's chunks, or the first 1024 of them that one branch holds,
        // describes other contents, and a chunk that matched it could go unwritten
        if (existingBranch.isEmpty() || existingBranch.get().level1.isEmpty() || nChunks > 1024
                || existingBranch.get().level1.get().nChunks() != Math.min(getFileProperties().chunkCount(), 1024))
            return overwriteFile(newData, newSize, network, crypto, monitor, s, committer);

        ChunkHashList existingChunkHashes = existingBranch.get().level1.get();
        HashTreeBuilder newHashes = new HashTreeBuilder(newSize, chunkSize);

        return clean(s, committer, network, crypto)
                        .thenCompose(cleaned ->
                                Futures.reduceAll(
                                        IntStream.range(0, nChunks).boxed().collect(Collectors.toList()),
                                        cleaned,
                                        (state, chunkIndex) -> {
                                            long chunkStart = (long) chunkIndex * chunkSize;
                                            int chunkLen = (int) Math.min(chunkSize, newSize - chunkStart);
                                            byte[] chunkBuf = new byte[chunkLen];
                                            return readFully(newData, chunkBuf, 0, chunkLen)
                                                    .thenCompose(ignored -> HashTree.chunkHash(chunkBuf, chunkIndex, chunkSize, nChunks == 1, crypto.hasher))
                                                    .thenCompose(chunkHash -> {
                                                        newHashes.setChunkHash(chunkIndex, chunkHash);
                                                        if (chunkIndex < existingChunkHashes.nChunks()) {
                                                            byte[] existing = Arrays.copyOfRange(
                                                                    existingChunkHashes.chunkHashes,
                                                                    chunkIndex * 32, (chunkIndex + 1) * 32);
                                                            if (Arrays.equals(existing, chunkHash))
                                                                return Futures.of(state);
                                                        }
                                                        return state.left.getUpdated(state.right, network)
                                                                .thenCompose(updated -> updated.overwriteSection(
                                                                        state.right, committer,
                                                                        new AsyncReader.ArrayBacked(chunkBuf),
                                                                        chunkStart, chunkStart + chunkLen,
                                                                        Optional.empty(), false, network, crypto, monitor))
                                                                .thenApply(newSnap -> new Pair<>(state.left, newSnap));
                                                    });
                                        },
                                        (a, b) -> b)
                                        .thenCompose(finalState -> newSize >= existingSize
                                                ? Futures.of(finalState.right)
                                                : finalState.left.getUpdated(finalState.right, network)
                                                        .thenCompose(f -> f.truncate(finalState.right, committer,
                                                                newSize, false, network, crypto))))
                .thenCompose(written -> storeTreeHash(written, committer, Optional.of(newHashes), network, crypto));
    }

    private CompletableFuture<Snapshot> setHashAndModified(Snapshot s,
                                                           Committer committer,
                                                           Optional<HashTree> newHash,
                                                           Optional<LocalDateTime> modified,
                                                           NetworkAccess network,
                                                           Crypto crypto) {
        return (newHash.isEmpty() ? Futures.of(s) :
                getUpdated(s, network)
                        // a hash the write stored is of the bytes it wrote, which a hash of their source may not be
                        .thenCompose(f -> f.getFileProperties().treeHash.isPresent() ?
                                Futures.of(Collections.<PropsUpdate>emptyList()) :
                                f.getHashUpdates(newHash.get(), network, crypto.hasher))
                        .thenCompose(updates -> updates.isEmpty() ? Futures.of(s) :
                                bulkSetSameNameProperties(s, committer, owner(), updates, network)))
                .thenCompose(hashed -> modified.isEmpty() ? Futures.of(hashed) :
                        getUpdated(hashed, network).thenCompose(f -> f.pointer.fileAccess.updateProperties(hashed, committer,
                                f.writableFilePointer(), f.entryWriter, f.getFileProperties().withModified(modified.get()), network)));
    }

    private static CompletableFuture<Void> readFully(AsyncReader reader, byte[] buf, int offset, int remaining) {
        if (remaining == 0)
            return Futures.of(null);
        return reader.readIntoArray(buf, offset, remaining)
                .thenCompose(read -> read <= 0 ?
                        Futures.errored(new IllegalStateException("The data ended " + remaining + " bytes early")) :
                        readFully(reader, buf, offset + read, remaining - read));
    }

    @JsMethod
    public CompletableFuture<FileWrapper> overwriteSectionJS(AsyncReader fileData,
                                                             int startHigh,
                                                             int startLow,
                                                             int endHigh,
                                                             int endLow,
                                                             Optional<LocalDateTime> modified,
                                                             NetworkAccess network,
                                                             Crypto crypto,
                                                             ProgressConsumer<Long> monitor) {
        // the file may have grown since we were retrieved, and a write sized by our copy would cut it short
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                (s, committer) -> getUpdated(s, network).thenCompose(us -> us.overwriteSection(s, committer, fileData,
                        LongUtil.intsToLong(startHigh, startLow),
                        LongUtil.intsToLong(endHigh, endLow), modified, network, crypto, monitor)))
                .thenCompose(v -> getUpdated(v, network));
    }

    public static final class FileUploadProperties {
        public final String filename;
        public final Supplier<AsyncReader> fileData;
        public final long length;
        public final Optional<LocalDateTime> modifiedTime;
        public final Optional<HashTree> hash;
        public final boolean skipExisting;
        public final boolean overwriteExisting;
        public final ProgressConsumer<Long> monitor;

        @JsConstructor
        public FileUploadProperties(String filename,
                                    Supplier<AsyncReader> fileData,
                                    int lengthHi,
                                    int lengthLow,
                                    Optional<LocalDateTime> modifiedTime,
                                    Optional<HashTree> hash,
                                    boolean skipExisting,
                                    boolean overwriteExisting,
                                    ProgressConsumer<Long> monitor) {
            this.filename = filename;
            this.fileData = fileData;
            this.length = (((long)lengthHi) << 32) | (lengthLow & 0xFFFFFFFFL);
            this.modifiedTime = modifiedTime;
            this.hash = hash;
            this.skipExisting = skipExisting;
            this.overwriteExisting = overwriteExisting;
            this.monitor = monitor;
        }

        public FileUploadProperties withOverwriteExisting() {
            return new FileUploadProperties(filename, fileData,
                    (int)(length >> 32), (int) length,
                    modifiedTime, hash, skipExisting, true, monitor);
        }

        @Override
        public String toString() {
            return filename + " [" + length + "]";
        }
    }

    public static class FolderUploadProperties {
        public final List<String> relativePath;
        public final List<FileUploadProperties> files;

        @JsConstructor
        public FolderUploadProperties(List<String> relativePath, List<FileUploadProperties> files) {
            this.relativePath = relativePath;
            this.files = files;
        }

        public Path path() {
            return PathUtil.getUntrimmed(relativePath.stream().collect(Collectors.joining("/")));
        }
    }

    public CompletableFuture<FileWrapper> uploadSubtree(Stream<FolderUploadProperties> directories,
                                                        Optional<BatId> mirrorBat,
                                                        NetworkAccess network,
                                                        Crypto crypto,
                                                        TransactionService txns,
                                                        Function<FileUploadTransaction, CompletableFuture<Boolean>> resumeFile,
                                                        Function<String, CompletableFuture<Boolean>> replaceFile,
                                                        Supplier<Boolean> commitWatcher) {
        return uploadSubtree(directories, mirrorBat, network, crypto, txns, resumeFile, replaceFile, commitWatcher, () -> false);
    }

    /**
     * @param isCancelled checked before each file and each chunk. A cancelled upload keeps the files that were
     *                    added before it, and removes the chunks of the file it stopped part way through.
     */
    @JsMethod
    public CompletableFuture<FileWrapper> uploadSubtree(Stream<FolderUploadProperties> directories,
                                                        Optional<BatId> mirrorBat,
                                                        NetworkAccess network,
                                                        Crypto crypto,
                                                        TransactionService txns,
                                                        Function<FileUploadTransaction, CompletableFuture<Boolean>> resumeFile,
                                                        Function<String, CompletableFuture<Boolean>> replaceFile,
                                                        Supplier<Boolean> commitWatcher,
                                                        Supplier<Boolean> isCancelled) {
        // only use the supplied mirror BAT if the parent doesn't have a mirror BAT
        Optional<BatId> mirror = mirrorBatId().or(() -> mirrorBat);
        List<Transaction> opened = new ArrayList<>();
        return Futures.asyncExceptionally(() -> getPath(network).thenCompose(path ->
                network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                        (s, c) -> {
                            return getUpdated(s, network).thenCompose(us -> Futures.reduceAll(directories, us,
                                            (dir, children) -> dir.getOrMkdirs(children.relativePath, false, mirror, network, crypto, dir.version, c)
                                                    .thenCompose(p -> uploadFolder(joinNames(path, children.relativePath), p.right,
                                                            children, mirrorBat, txns, resumeFile, replaceFile, commitWatcher, isCancelled, opened, network, crypto, c)
                                                            .thenCompose(v -> dir.getUpdated(v, network))),
                                            (a, b) -> b))
                                    .thenApply(d -> d.version);
                        },
                        commitWatcher
                )).thenCompose(finished -> getUpdated(finished, network)),
                t -> {
                    network.enableCommits();
                    if (! isCancelled.get() || txns == null || opened.isEmpty())
                        return Futures.errored(t);
                    Set<String> names = opened.stream().map(Transaction::name).collect(Collectors.toSet());
                    return network.synchronizer.applyComplexUpdate(txns.getOwner(), txns.getSigner(),
                                    (s, c) -> txns.clearAndClosePendingTransactions(s, c, txn -> names.contains(txn.name()), (v, txn) -> Futures.of(false)))
                            .thenCompose(x -> Futures.<FileWrapper>errored(t));
                });
    }

    /** Stored names can end in a space, which a java.nio Path can't hold on Windows, so join them as strings */
    private static String joinNames(String path, List<String> names) {
        String parent = path.startsWith("/") ? path.substring(1) : path;
        return Stream.concat(Stream.of(parent), names.stream()).collect(Collectors.joining("/"));
    }

    public static CompletableFuture<Snapshot> uploadFolder(String toParent,
                                                           FileWrapper parent,
                                                           FolderUploadProperties children,
                                                           Optional<BatId> mirrorBat,
                                                           TransactionService transactions,
                                                           Function<FileUploadTransaction, CompletableFuture<Boolean>> resumeFile,
                                                           Function<String, CompletableFuture<Boolean>> replaceFile,
                                                           Supplier<Boolean> commitWatcher,
                                                           Supplier<Boolean> isCancelled,
                                                           List<Transaction> opened,
                                                           NetworkAccess network,
                                                           Crypto crypto,
                                                           Committer c) {
        Pair<Snapshot, List<NamedRelativeCapability>> identity = new Pair<>(parent.version, Collections.emptyList());

        // Upload in order of ascending file size
        List<FileUploadProperties> sortedChildren = children.files.stream()
                .sorted(Comparator.comparingLong(a -> a.length))
                .collect(Collectors.toList());
        // split into batches to see partial progress with many ~MiB files
        List<List<FileUploadProperties>> groupedChildren = new ArrayList<>();
        int currentTotal = 0;
        int batchSize = 10 * 1024 * 1024;
        groupedChildren.add(new ArrayList<>());
        for (int i=0; i < sortedChildren.size(); i++) {
            FileUploadProperties next = sortedChildren.get(i);
            if (currentTotal + next.length > batchSize) {
                groupedChildren.add(new ArrayList<>());
                currentTotal = 0;
            }
            groupedChildren.get(groupedChildren.size() - 1).add(next);
            currentTotal += next.length;
        }

        // Pre-load the existing children with these names, so the per-file loop needs no lookups.
        // List names across every chunk, then fetch metadata only for the matches: fetching all of it would make
        // each call O(directory size). This runs inside applyComplexUpdate, which holds the WriteSynchronizer lock,
        // so it must use the snapshot directly: withWriter() would try to re-take the lock and deadlock.
        Set<String> filenames = sortedChildren.stream().map(f -> f.filename).collect(Collectors.toSet());
        RetrievedCapability parentRc = parent.getPointer();
        return parentRc.fileAccess.getChildrenCapabilitiesByName(filenames, parent.version, parentRc.capability, crypto.hasher, network)
                .thenCompose(caps -> network.retrieveAllMetadata(caps.stream()
                        .map(n -> n.cap)
                        .collect(Collectors.toList()), parent.version))
                .thenApply(existing -> existing.left.stream()
                        .filter(rc -> filenames.contains(rc.getProperties().name))
                        .collect(Collectors.toMap(rc -> rc.getProperties().name, RetrievedCapability::getProperties)))
                .thenCompose(existingByName -> Futures.reduceAll(groupedChildren, identity, (id, group) -> Futures.reduceAll(group, id,
                        (p, f) -> {
                            if (isCancelled.get())
                                return Futures.errored(new IllegalStateException("Upload cancelled!"));
                            // Fast path: compare hash against the pre-loaded remote state before
                            // doing any per-file network work.
                            FileProperties existingProps = existingByName.get(f.filename);
                            if (existingProps != null && existingProps.isDirectory)
                                return Futures.errored(new IllegalStateException("Cannot replace folder " + toParent + "/" + f.filename + " with a file"));
                            if (existingProps != null) {
                                Optional<HashBranch> remoteHash = existingProps.treeHash;
                                if (f.hash.isPresent() && remoteHash.isPresent()
                                        && f.hash.get().rootHash.equals(remoteHash.get().rootHash)) {
                                    // Identical content already uploaded — skip silently.
                                    f.monitor.accept(f.length + THUMBNAIL_PROGRESS_OFFSET);
                                    return Futures.of(new Pair<>(p.left, p.right));
                                }
                                // Remote file exists but content differs — ask the caller.
                                return replaceFile.apply(toParent + "/" + f.filename)
                                        .thenCompose(replace -> replace ?
                                                replaceFilePart(toParent, parent, p, f.withOverwriteExisting(),
                                                        mirrorBat, transactions, resumeFile, commitWatcher, isCancelled, opened, network, crypto, c) :
                                                Futures.of(new Pair<>(p.left, p.right)));
                            }
                            return uploadFilePart(toParent, parent, p, f, true,
                                    mirrorBat, transactions, resumeFile, commitWatcher, isCancelled, opened, network, crypto, c);
                        },
                        (a, b) -> new Pair<>(b.left, Stream.concat(a.right.stream(), b.right.stream()).collect(Collectors.toList())))
                .thenCompose(r -> atomicallyClearTransactionsAndAddToParent(Collections.emptyList(), r.right, parent, transactions, r.left, c, commitWatcher, network, crypto)),
                        (a, b) -> new Pair<>(b.left, Stream.concat(a.right.stream(), b.right.stream()).collect(Collectors.toList())))
                .thenApply(x -> x.left));
    }

    /** Replace a file: by replaceContents if it is too big to be written over in one commit, and has the transactions'
     *  writer. With another's, as in a folder shared for writing, one of the file and its transaction could be committed
     *  without the other, so there it is still written over in place.
     */
    private static CompletableFuture<Pair<Snapshot, List<NamedRelativeCapability>>> replaceFilePart(
            String toParent,
            FileWrapper parent,
            Pair<Snapshot, List<NamedRelativeCapability>> p,
            FileUploadProperties f,
            Optional<BatId> mirrorBat,
            TransactionService transactions,
            Function<FileUploadTransaction, CompletableFuture<Boolean>> resumeFile,
            Supplier<Boolean> commitWatcher,
            Supplier<Boolean> isCancelled,
            List<Transaction> opened,
            NetworkAccess network,
            Crypto crypto,
            Committer c) {
        Supplier<CompletableFuture<Pair<Snapshot, List<NamedRelativeCapability>>>> inPlace = () ->
                uploadFilePart(toParent, parent, p, f, false, mirrorBat, transactions, resumeFile, commitWatcher,
                        isCancelled, opened, network, crypto, c);
        if (f.length <= Chunk.LEGACY_SIZE || transactions == null)
            return inPlace.get();
        return parent.getUpdated(p.left, network)
                .thenCompose(latest -> latest.getChild(p.left, f.filename, network))
                .thenCompose(child -> {
                    if (child.isEmpty() || child.get().getFileProperties().streamSecret.isEmpty()
                            || ! child.get().writer().equals(transactions.getSigner().publicKeyHash))
                        return inPlace.get();
                    AsyncReader fileData = f.fileData.get();
                    return sameContent(child.get().getFileProperties(), f.hash, fileData, 0, f.length, crypto.hasher).thenCompose(same -> {
                        if (same) {
                            fileData.close();
                            f.monitor.accept(f.length + THUMBNAIL_PROGRESS_OFFSET);
                            return Futures.of(p);
                        }
                        // the small files before this one are linked before commits are enabled, as in uploadFilePart
                        return (p.right.isEmpty() ? Futures.of(p.left) : parent.getUpdated(p.left, network)
                                .thenCompose(latest -> latest.addChildPointers(p.left, c, p.right, network.disableCommits(), crypto)))
                                .thenCompose(s -> child.get().getUpdated(s, network)
                                        .thenCompose(us -> us.clean(s, c, network.enableCommits(), crypto)))
                                .thenCompose(us -> us.left.replaceContents(toParent, f, fileData, us.right, c,
                                        transactions, commitWatcher, isCancelled, opened, network, crypto))
                                .thenApply(s -> {
                                    fileData.close();
                                    return new Pair<>(s, Collections.<NamedRelativeCapability>emptyList());
                                });
                    });
                });
    }

    /** Replace our contents in one step, keeping our capability, and so our links and shares. The new chunks after the
     *  first are stored beside the old ones, under a new stream secret. Then the first chunk, which holds the secret, is
     *  written and the old chunks go, in one commit. A replace that stops before that leaves us as we were.
     *
     *  The transaction names the new chunks from the second on, so clearing it never touches the first. Nor may it be
     *  open once we use those chunks, as clearing it would then lose them, so that same commit closes it.
     */
    private CompletableFuture<Snapshot> replaceContents(String toParent,
                                                        FileUploadProperties f,
                                                        AsyncReader fileData,
                                                        Snapshot current,
                                                        Committer c,
                                                        TransactionService transactions,
                                                        Supplier<Boolean> commitWatcher,
                                                        Supplier<Boolean> isCancelled,
                                                        List<Transaction> opened,
                                                        NetworkAccess network,
                                                        Crypto crypto) {
        FileProperties old = getFileProperties();
        int chunkSize = old.dataChunkSize();
        byte[] streamSecret = crypto.random.randomBytes(32);
        WritableAbsoluteCapability cap = writableFilePointer();
        HashTreeBuilder hashes = new HashTreeBuilder(f.length, chunkSize);
        Function<Snapshot, CompletableFuture<Snapshot>> commit = s ->
                network.commit(owner(), commitWatcher, Collections.singleton(writer())).thenApply(x -> s);

        return fileData.reset()
                .thenCompose(r -> calculateMimeType(r, f.length, f.filename))
                .thenCompose(mimeType -> FileProperties.calculateNextMapKey(streamSecret, cap.getMapKey(), cap.bat, crypto.hasher).thenCompose(second -> {
                    FileProperties props = new FileProperties(old.name, false, old.isLink, mimeType, f.length,
                            LocalDateTime.now(ZoneOffset.UTC), old.created, old.isHidden, Optional.empty(), Optional.of(streamSecret),
                            Optional.empty(), chunkSize);
                    // no file is uploaded to a path with an empty name in it, so no upload takes this for one to resume
                    return Transaction.buildFileUploadTransaction(toParent + "//" + f.filename, f.length - chunkSize,
                            props, Optional.empty(), streamSecret, cap.rBaseKey, SymmetricKey.random(),
                            SymmetricKey.random(), signingPair(), getLocation().withMapKey(second.left), second.right, crypto.hasher)
                            .thenCompose(txn -> openReplace(current, c, txn, transactions, commit)
                                    .thenCompose(s -> {
                                        opened.add(txn);
                                        return fileData.reset().thenCompose(r -> r.seek(chunkSize))
                                                .thenCompose(r -> Futures.<Pair<Snapshot, Pair<byte[], Optional<Bat>>>, Long>reduceAll(
                                                        LongStream.range(1, hashes.nChunks()).boxed(), new Pair<>(s, second),
                                                        (p, i) -> writeNewChunk(p.left, c, r, i, p.right, props, hashes, isCancelled, f.monitor, network, crypto),
                                                        (a, b) -> b));
                                    })
                                    .thenCompose(stored -> fileData.reset()
                                            .thenCompose(r -> generateThumbnail(network, r, (int) Math.min(f.length, Integer.MAX_VALUE), f.filename, mimeType))
                                            .thenCompose(thumbnail -> fileData.reset().thenCompose(r -> writeNewChunk(stored.left, c, r, 0L,
                                                    new Pair<>(cap.getMapKey(), cap.bat), props.withThumbnail(thumbnail), hashes, isCancelled, f.monitor,
                                                    network.disableCommits(), crypto))))
                                    .thenCompose(replaced -> deleteChunksAfterFirst(old, replaced.left, c, network, crypto))
                                    .thenCompose(s -> storeTreeHash(s, c, Optional.of(hashes), network, crypto))
                                    .thenCompose(s -> transactions.close(s, c, txn)))
                            .thenCompose(s -> {
                                network.enableCommits();
                                f.monitor.accept(THUMBNAIL_PROGRESS_OFFSET);
                                return network.isFull() ? commit.apply(s) : Futures.of(s);
                            });
                }));
    }

    /** Open the transaction of a replace, first freeing what an earlier replace of this file that stopped had stored. Its
     *  transaction is closed before its chunks go, so that if it is still under way in another session it fails to
     *  close it, rather than use chunks that have gone.
     */
    private CompletableFuture<Snapshot> openReplace(Snapshot s,
                                                    Committer c,
                                                    FileUploadTransaction txn,
                                                    TransactionService transactions,
                                                    Function<Snapshot, CompletableFuture<Snapshot>> commit) {
        return transactions.open(s, c, txn).thenCompose(r -> r.isA() ?
                Futures.of(r.a()) :
                transactions.close(s, c, r.b())
                        .thenCompose(commit)
                        .thenCompose(closed -> transactions.clear(closed, c, r.b()))
                        .thenCompose(commit)
                        .thenCompose(freed -> transactions.open(freed, c, txn))
                        .thenApply(e -> e.a()));
    }

    /** Write one of our chunks anew, with nothing of what it held, returning where the next one goes. */
    private CompletableFuture<Pair<Snapshot, Pair<byte[], Optional<Bat>>>> writeNewChunk(Snapshot s,
                                                                                         Committer c,
                                                                                         AsyncReader data,
                                                                                         long index,
                                                                                         Pair<byte[], Optional<Bat>> at,
                                                                                         FileProperties props,
                                                                                         HashTreeBuilder hashes,
                                                                                         Supplier<Boolean> isCancelled,
                                                                                         ProgressConsumer<Long> monitor,
                                                                                         NetworkAccess network,
                                                                                         Crypto crypto) {
        if (isCancelled.get())
            return Futures.errored(new IllegalStateException("Upload cancelled!"));
        CryptreeNode first = pointer.fileAccess;
        SymmetricKey baseKey = pointer.capability.rBaseKey;
        SymmetricKey dataKey = first.getDataKey(baseKey);
        byte[] raw = new byte[(int) Math.min(props.dataChunkSize(), props.size - index * props.dataChunkSize())];
        return data.readIntoArray(raw, 0, raw.length)
                .thenCompose(read -> read < raw.length ?
                        Futures.errored(new IllegalStateException(props.name + " ended " + (raw.length - read) + " bytes early")) :
                        hashes.setChunk((int) index, raw, crypto.hasher))
                .thenCompose(x -> index == 0 ? completedHash(Optional.of(hashes), crypto) : Futures.of(Optional.<HashBranch>empty()))
                .thenCompose(hash -> FileProperties.calculateNextMapKey(props.streamSecret.get(), at.left, at.right, crypto.hasher).thenCompose(next ->
                        FileUploader.uploadChunk(s, c, signingPair(), props.withHash(hash),
                                getPointer().getParentCap().getLocation(owner(), writer()), getPointer().getParentCap().bat,
                                getPointer().getParentParentKey(), baseKey,
                                new LocatedChunk(getLocation().withMapKey(at.left), at.right, index == 0 ? first.committedHash() : MaybeMultihash.empty(),
                                        new Chunk(raw, dataKey, at.left, dataKey.createNonce())),
                                getLocation().withMapKey(next.left), next.right,
                                index == 0 ? first.getWriterLink(baseKey) : Optional.empty(),
                                mirrorBatId(), first.keepsPrePathlessLinksFormat(baseKey), crypto.random, crypto.hasher, network, monitor)
                                .thenApply(written -> new Pair<>(written, next))));
    }

    private CompletableFuture<Snapshot> deleteChunksAfterFirst(FileProperties old,
                                                               Snapshot s,
                                                               Committer c,
                                                               NetworkAccess network,
                                                               Crypto crypto) {
        if (old.chunkCount() == 1)
            return Futures.of(s);
        WritableAbsoluteCapability cap = writableFilePointer();
        byte[] streamSecret = old.streamSecret.get();
        return FileProperties.calculateNextMapKey(streamSecret, cap.getMapKey(), cap.bat, crypto.hasher)
                .thenCompose(second -> IpfsTransaction.call(owner(),
                        tid -> deleteFileChunks(streamSecret, old.chunkCount() - 1, cap.withMapKey(second.left, second.right),
                                signingPair(), tid, crypto.hasher, network, s, c), network.dhtClient));
    }

    private static CompletableFuture<Pair<Snapshot, List<NamedRelativeCapability>>> uploadFilePart(
            String toParent,
            FileWrapper parent,
            Pair<Snapshot, List<NamedRelativeCapability>> p,
            FileUploadProperties f,
            boolean knownAbsent,
            Optional<BatId> mirrorBat,
            TransactionService transactions,
            Function<FileUploadTransaction, CompletableFuture<Boolean>> resumeFile,
            Supplier<Boolean> commitWatcher,
            Supplier<Boolean> isCancelled,
            List<Transaction> opened,
            NetworkAccess network,
            Crypto crypto,
            Committer c) {
        AsyncReader fileData = f.fileData.get();
        if (f.length <= Chunk.LEGACY_SIZE || transactions == null) // small files or writable public links
            return parent.uploadFileSection(p.left, c, f.filename, fileData, Optional.empty(), false, 0, f.length, f.hash, f.modifiedTime,
                            Optional.empty(), Optional.empty(), Optional.empty(), f.skipExisting,
                            f.overwriteExisting, true, knownAbsent, network.disableCommits(), crypto, isCancelled, f.monitor,
                            crypto.random.randomBytes(32), Optional.empty(), Optional.of(Bat.random(crypto.random)), mirrorBat)
                    .thenApply(pair -> new Pair<>(pair.left, Stream.concat(p.right.stream(), pair.right.stream()).collect(Collectors.toList())))
                    .thenCompose(r -> {
                        fileData.close();
                        if (! network.isFull())
                            return Futures.of(r);
                        return atomicallyClearTransactionsAndAddToParent(Collections.emptyList(), r.right, parent, transactions, r.left, c, commitWatcher, network, crypto);
                    });

        // Before enabling commits, flush any directory entries accumulated from
        // preceding small files into the buffer while commits are still disabled.
        // This ensures a subsequent auto-commit cannot permanently commit a small
        // file's chunk without its parent directory entry.
        CompletableFuture<Snapshot> preFlush = p.right.isEmpty() ?
                Futures.of(p.left) :
                parent.getUpdated(p.left, network)
                      .thenCompose(latest -> latest.addChildPointers(p.left, c, p.right, network.disableCommits(), crypto));
        return preFlush.thenCompose(flushedVersion -> {
            network.enableCommits();
            List<FileUploadTransaction> toClose = new ArrayList<>();
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            int chunkSize = parent.chunkSizeForNewChild();
            Optional<HashTree> hash = f.hash.filter(h -> h.fits(chunkSize));
            return calculateMimeType(fileData, f.length, f.filename).thenCompose(mimeType -> {
                FileProperties props = new FileProperties(f.filename,
                        false, false, mimeType, f.length,
                        now, now, false, Optional.empty(), Optional.of(crypto.random.randomBytes(32)), hash.map(t -> t.branch(0)),
                        chunkSize);
                return Transaction.buildFileUploadTransaction(toParent + "/" + f.filename, f.length,
                        props, hash, props.streamSecret.get(), SymmetricKey.random(), SymmetricKey.random(),
                        SymmetricKey.random(), parent.signingPair(), new Location(parent.owner(), parent.writer(),
                                crypto.random.randomBytes(32)), Optional.of(Bat.random(crypto.random)), crypto.hasher);
            }).thenCompose(txn -> transactions.open(flushedVersion, c, txn)
                            .thenCompose(r -> {
                                if (r.isB()) // we must clear legacy transactions which can't be resumed or ones whose parent has rotated writer
                                    return (r.b().isLegacy() || ! parent.writer().equals(r.b().writer()) ?
                                            Futures.of(false) :
                                            (r.b().props.treeHash.isPresent() &&
                                                    f.hash.isPresent() &&
                                                    r.b().props.treeHash.get().rootHash.equals(f.hash.get().rootHash)) ?
                                                    Futures.of(true) : resumeFile.apply(r.b()))
                                            .thenCompose(resume -> {
                                                if (resume) {
                                                    toClose.add(r.b());
                                                    opened.add(r.b());
                                                    return parent.resumeUpload(r.b(), fileData, isCancelled, f.monitor, flushedVersion, c, network, crypto)
                                                            .thenCompose(res -> fileData.reset().thenCompose(resetAgain ->
                                                                            parent.generateThumbnailAndUpdate(res.left, c, r.b().writeCap(), f.filename, resetAgain,
                                                                                    network, false, r.b().props.mimeType,
                                                                                    f.length, r.b().startTime(), r.b().startTime(), Optional.of(r.b().streamSecret()), f.monitor))
                                                                    .thenApply(s -> new Pair<>(s, res.right)));
                                                }
                                                // what it stored counts against the space used until cleared, unless it is a file
                                                // a folder links; committed at once, so a user near their quota gets the space back.
                                                // The clear and the close go in one commit, which can't be merged over a file another
                                                // session has just linked, and only in our own space: elsewhere the folder's writer
                                                // commits apart from ours, and a writer other than the folder's may no longer be ours
                                                return (parent.owner().equals(transactions.getOwner()) && parent.writer().equals(r.b().writer()) ?
                                                        r.b().mayBeLinked(Optional.of(parent.writableFilePointer()), flushedVersion, network, crypto.hasher).thenCompose(linked -> {
                                                            if (linked)
                                                                return transactions.close(flushedVersion, c, r.b());
                                                            network.disableCommits();
                                                            return transactions.clearAndClose(flushedVersion, c, r.b())
                                                                    .thenCompose(s -> network.enableCommits().commit(parent.owner(), commitWatcher, uploadWriters(parent, transactions))
                                                                            .thenApply(x -> s));
                                                        }) :
                                                        transactions.close(flushedVersion, c, r.b()))
                                                        .thenCompose(s2 -> transactions.open(s2, c, txn))
                                                        .thenCompose(r2 -> {
                                                            if (r2.isB())
                                                                throw new IllegalStateException("Error uploading file - concurrent upload of same file?");
                                                            toClose.add(txn);
                                                            opened.add(txn);
                                                            return fileData.reset().thenCompose(reset -> parent.uploadFileSection(r2.a(), c, f.filename, reset, Optional.empty(),
                                                                    false, 0, f.length, f.hash, f.modifiedTime, Optional.of(txn.baseKey), Optional.of(txn.dataKey), Optional.of(txn.writeKey),
                                                                    f.skipExisting, f.overwriteExisting, true, knownAbsent,
                                                                    network, crypto, isCancelled, f.monitor, txn.firstMapKey(),
                                                                    Optional.of(txn.streamSecret()), txn.firstBat, mirrorBat));
                                                        });
                                            }).thenApply(pair -> new Pair<>(pair.left, pair.right.stream().collect(Collectors.toList())));
                                toClose.add(txn);
                                opened.add(txn);
                                return fileData.reset().thenCompose(reset -> parent.uploadFileSection(r.a(), c, f.filename, fileData, Optional.empty(), false,
                                                0, f.length, f.hash, f.modifiedTime, Optional.of(txn.baseKey), Optional.of(txn.dataKey), Optional.of(txn.writeKey), f.skipExisting, f.overwriteExisting, true, knownAbsent,
                                                network, crypto, isCancelled, f.monitor, txn.firstMapKey(), Optional.of(txn.streamSecret()), txn.firstBat, mirrorBat))
                                        .thenApply(pair -> new Pair<>(pair.left, pair.right.stream().collect(Collectors.toList())));
                            })
            ).thenCompose(r -> atomicallyClearTransactionsAndAddToParent(toClose, r.right, parent, transactions, r.left, c, commitWatcher, network, crypto))
                    .thenApply(res -> {
                        fileData.close();
                        return res;
                    });
        });
    }

    /** The writers an upload writes to: the folder it is uploading into, and our own space for its transactions. */
    private static Set<PublicKeyHash> uploadWriters(FileWrapper parent, TransactionService transactions) {
        Set<PublicKeyHash> writers = new HashSet<>();
        writers.add(parent.writer());
        if (transactions != null)
            writers.add(transactions.getSigner().publicKeyHash);
        return writers;
    }

    private static CompletableFuture<Pair<Snapshot, List<NamedRelativeCapability>>> atomicallyClearTransactionsAndAddToParent(
            List<FileUploadTransaction> toClose,
            List<NamedRelativeCapability> childLinks,
            FileWrapper parent,
            TransactionService transactions,
            Snapshot in,
            Committer c,
            Supplier<Boolean> commitWatcher,
            NetworkAccess network,
            Crypto crypto) {
        if (toClose.isEmpty() && childLinks.isEmpty())
            return Futures.of(new Pair<>(in, childLinks));
        return parent.getUpdated(in, network)
                .thenCompose(latest -> latest.addChildPointers(in, c, childLinks, network.disableCommits(), crypto))
                .thenCompose(res -> Futures.reduceAll(toClose, res, (v, f) -> transactions.close(v, c, f), (a, b) -> b))
                .thenApply(s -> {network.enableCommits(); return s;})
                .thenCompose(s -> network.isFull() ?
                        network.commit(parent.owner(), commitWatcher, uploadWriters(parent, transactions)).thenApply(x -> s) :
                        Futures.of(s))
                .thenApply(s -> new Pair<>(s, Collections.<NamedRelativeCapability>emptyList()));
    }

    public Optional<BatId> mirrorBatId() {
        return pointer.fileAccess.mirrorBatId();
    }

    public CompletableFuture<Snapshot> overwriteSection(Snapshot current,
                                                        Committer committer,
                                                        AsyncReader fileData,
                                                        long inputStartIndex,
                                                        long endIndex,
                                                        Optional<LocalDateTime> modified,
                                                        NetworkAccess network,
                                                        Crypto crypto,
                                                        ProgressConsumer<Long> monitor) {
        return overwriteSection(current, committer, fileData, inputStartIndex, endIndex, modified, true, network, crypto, monitor);
    }

    /** @param updateHash false if the caller sets our hash itself, later in the same update */
    private CompletableFuture<Snapshot> overwriteSection(Snapshot current,
                                                         Committer committer,
                                                         AsyncReader fileData,
                                                         long inputStartIndex,
                                                         long endIndex,
                                                         Optional<LocalDateTime> modified,
                                                         boolean updateHash,
                                                         NetworkAccess network,
                                                         Crypto crypto,
                                                         ProgressConsumer<Long> monitor) {
        if (! isWritable())
            return Futures.errored(new IllegalStateException("Unable to modify file without write access!"));
        if (isDirty())
            return Futures.errored(new IllegalStateException("File needs cleaning before modification."));

        FileProperties props = getFileProperties();
        String filename = props.name;
        LOG.info("Overwriting section [" + Long.toHexString(inputStartIndex) + ", " + Long.toHexString(endIndex) + "] of: " + filename);

        Supplier<Location> legacyLocs = () -> new Location(getLocation().owner, getLocation().writer, crypto.random.randomBytes(32));

        // a restricted writer can't read the parent link, only copy it, and nor can anyone else if it's pending
        boolean restricted = isRestrictedKey() || isPending();
        Optional<PaddedCipherText> encryptedParentLink = restricted ?
                pointer.fileAccess.getEncryptedParentLink(pointer.capability.rBaseKey) :
                Optional.empty();
        SymmetricKey parentParentKey = restricted ? null : getPointer().getParentParentKey();
        Location parentLocation = restricted ? null : getPointer().getParentCap().getLocation(owner(), writer());
        Optional<Bat> parentBat = restricted ? Optional.empty() : getPointer().getParentCap().bat;
        WritableAbsoluteCapability ourCap = writableFilePointer();
        boolean wholeFile = inputStartIndex == 0 && endIndex >= props.size;
        // a write to part of the file can only hash the chunks it writes, and needs the stored hashes of the rest, which
        // are kept only while one branch holds them all (1024 chunks): past that, its hash is dropped instead
        Optional<HashTreeBuilder> treeHasher = updateHash && (wholeFile || props.treeHash.isPresent()
                && getNumberOfChunks(Math.max(endIndex, props.size), props.dataChunkSize()) <= 1024) ?
                Optional.of(new HashTreeBuilder(Math.max(endIndex, props.size), props.dataChunkSize())) :
                Optional.empty();
        return current.withWriter(owner(), writer(), network)
                .thenCompose(base -> {
                    FileWrapper us = this;
                    final AtomicLong filesSize = new AtomicLong(props.size);
                    return us.getRetriever(crypto.hasher).thenCompose(retriever -> {
                        SymmetricKey baseKey = us.pointer.capability.rBaseKey;
                        CryptreeNode fileAccess = us.pointer.fileAccess;
                        SymmetricKey dataKey = fileAccess.getDataKey(baseKey);

                        List<Long> startIndexes = new ArrayList<>();

                        // a write past our end starts at our end, so that every chunk before it exists, holding zeros up to
                        // its data as a write of zeros would, not as a hole the server could tell from data
                        long writeStart = inputStartIndex > props.size && endIndex > inputStartIndex ? props.size : inputStartIndex;
                        for (long startIndex = writeStart; startIndex < endIndex; startIndex = startIndex + props.dataChunkSize() - (startIndex % props.dataChunkSize()))
                            startIndexes.add(startIndex);
                        // truncate writes a cut to nothing as a write of nothing, without our hash: chunk 0 is written
                        // again all the same, so that the bytes cut don't stay in it behind our size
                        if (endIndex == 0 && props.size == 0 && ! updateHash)
                            startIndexes.add(0L);
                        long lastStart = startIndexes.isEmpty() ? -1 : startIndexes.get(startIndexes.size() - 1);

                        BiFunction<Snapshot, Long, CompletableFuture<Snapshot>> composer = (version, startIndex) -> {
                            MaybeMultihash currentHash = us.pointer.fileAccess.committedHash();
                            return retriever.getChunk(version.get(us.writer()), network, crypto, startIndex,
                                    filesSize.get(), props.dataChunkSize(), ourCap, props.streamSecret, currentHash, monitor)
                                    .thenCompose(currentLocation -> {
                                                CompletableFuture<Optional<Pair<Location, Optional<Bat>>>> locationAt = retriever
                                                        .getMapLabelAt(version.get(us.writer()), ourCap,
                                                                props.streamSecret, startIndex + props.dataChunkSize(), props.dataChunkSize(), crypto.hasher, network)
                                                        .thenApply(x -> x.map(mb -> new Pair<>(getLocation().withMapKey(mb.left), mb.right)));
                                                return locationAt.thenCompose(locationAndBat ->
                                                        CompletableFuture.completedFuture(new Pair<>(currentLocation, locationAndBat)));
                                            }
                                    ).thenCompose(pair -> {

                                        if (!pair.left.isPresent()) {
                                            CompletableFuture<Snapshot> result = new CompletableFuture<>();
                                            result.completeExceptionally(new IllegalStateException("Current chunk not present"));
                                            return result;
                                        }

                                        LocatedChunk currentOriginal = pair.left.get();
                                        Optional<Pair<Location, Optional<Bat>>> nextChunkLocationOpt = pair.right;
                                        CompletableFuture<Pair<Location, Optional<Bat>>> nextChunkLocationFut = nextChunkLocationOpt
                                                .map(Futures::of)
                                                .orElseGet(() -> props.streamSecret
                                                        .map(streamSecret -> FileProperties.calculateNextMapKey(streamSecret,
                                                                currentOriginal.location.getMapKey(), currentOriginal.bat, crypto.hasher)
                                                                .thenApply(nextMapKeyAndBat -> new Pair<>(us.getLocation().withMapKey(nextMapKeyAndBat.left), nextMapKeyAndBat.right)))
                                                        .orElseGet(() -> Futures.of(new Pair<>(legacyLocs.get(), Optional.empty()))));
                                        return nextChunkLocationFut.thenCompose(nextChunkLocationAndBat -> {
                                            Location nextChunkLocation = nextChunkLocationAndBat.left;
                                            Optional<Bat> nextChunkBat = nextChunkLocationAndBat.right;
                                            LOG.info("********** Writing to chunk at mapkey: " + ArrayOps.bytesToHex(currentOriginal.location.getMapKey()) + " next: " + nextChunkLocation);

                                            // modify chunk, re-encrypt and upload
                                            int internalStart = (int) (startIndex % props.dataChunkSize());
                                            int internalEnd = endIndex - (startIndex - internalStart) > props.dataChunkSize() ?
                                                    props.dataChunkSize() : (int) (endIndex - (startIndex - internalStart));
                                            // as a write grows us, our size goes to the end of each chunk as it lands, not
                                            // straight to the write's end, so a write that stops part way leaves us readable
                                            long updatedLength = startIndex + internalEnd - internalStart;
                                            // where our data starts in this chunk: at its end in one before the write
                                            int dataStart = (int) Math.min(internalEnd, Math.max(startIndex, inputStartIndex) - (startIndex - internalStart));
                                            byte[] rawData = currentOriginal.chunk.data();
                                            // extend data array if necessary
                                            if (rawData.length < internalEnd)
                                                rawData = Arrays.copyOfRange(rawData, 0, internalEnd);
                                            byte[] raw = rawData;
                                            Optional<SymmetricLinkToSigner> writerLink = startIndex < props.dataChunkSize() ?
                                                    us.pointer.fileAccess.getWriterLink(us.pointer.capability.rBaseKey) :
                                                    Optional.empty();

                                            return (dataStart < internalEnd ?
                                                    fileData.readIntoArray(raw, dataStart, internalEnd - dataStart) :
                                                    Futures.of(0))
                                                    .thenCompose(read -> treeHasher.isPresent() ?
                                                            treeHasher.get().setChunk((int)(startIndex / props.dataChunkSize()), raw, crypto.hasher) :
                                                            Futures.of(true))
                                                    // our last chunk completes our new hash, which then goes in the node write that makes
                                                    // our new contents readable rather than in one of its own
                                                    .thenCompose(x -> startIndex == lastStart ?
                                                            completedHash(treeHasher, crypto) :
                                                            Futures.of(Optional.<HashBranch>empty()))
                                                    .thenCompose(newHash -> {

                                                Chunk updated = new Chunk(raw, dataKey, currentOriginal.location.getMapKey(), dataKey.createNonce());
                                                LocatedChunk located = new LocatedChunk(currentOriginal.location, currentOriginal.bat, currentOriginal.existingHash, updated);
                                                long currentSize = filesSize.get();
                                                // our old hash goes as we are changing the file
                                                FileProperties newProps = new FileProperties(props.name, false,
                                                        props.isLink, props.mimeType,
                                                        Math.max(currentSize, updatedLength),
                                                        modified.orElseGet(() -> LocalDateTime.now(ZoneOffset.UTC)), props.created, props.isHidden,
                                                        props.thumbnail, props.streamSecret, startIndex < props.dataChunkSize() ? newHash : Optional.empty(),
                                                        props.dataChunkSize());

                                                Optional<BatId> mirrorBat = mirrorBatId();
                                                CompletableFuture<Snapshot> chunkUploaded = restricted ?
                                                        FileUploader.uploadRestrictedChunk(version, committer, us.signingPair(),
                                                                newProps, encryptedParentLink, fileAccess.restrictedKey(baseKey), located,
                                                                nextChunkLocation, nextChunkBat, writerLink, mirrorBat,
                                                                crypto.random, crypto.hasher, network, monitor) :
                                                        FileUploader.uploadChunk(version, committer, us.signingPair(),
                                                                newProps, parentLocation, parentBat, parentParentKey, baseKey, located,
                                                                nextChunkLocation, nextChunkBat, writerLink, mirrorBat,
                                                                fileAccess.keepsPrePathlessLinksFormat(baseKey), crypto.random, crypto.hasher, network, monitor);

                                                return chunkUploaded.thenCompose(updatedBase -> {
                                                    if (updatedLength > filesSize.get()) {
                                                        filesSize.set(updatedLength);

                                                        if (updatedLength > props.dataChunkSize()) {
                                                            // update file size and replace treehash in FileProperties of first chunk
                                                            return network.getFile(updatedBase, ourCap, entryWriter, ownername)
                                                                    .thenCompose(updatedUs -> {
                                                                        FileProperties correctedSize = updatedUs.get()
                                                                                .getPointer().fileAccess.getProperties(ourCap.rBaseKey)
                                                                                .withSize(updatedLength)
                                                                                .withHash(newHash);
                                                                        return updatedUs.get()
                                                                                .getPointer().fileAccess.updateProperties(updatedBase,
                                                                                        committer, ourCap, entryWriter, correctedSize, network);
                                                                    });
                                                        }
                                                    }
                                                    return CompletableFuture.completedFuture(updatedBase);
                                                });
                                            });
                                        });
                                    });
                        };

                        // once we are longer, a part chunk at our old end reads padded with zeros, so it has changed even
                        // if this didn't write it
                        int kept = endIndex > props.size ? (int) (props.size / props.dataChunkSize()) : props.chunkCount();
                        CompletableFuture<Boolean> hashed = treeHasher.isEmpty() ? Futures.of(true) :
                                wholeFile ?
                                        (endIndex == 0 ? treeHasher.get().setChunk(0, new byte[0], crypto.hasher) : Futures.of(true)) :
                                        keepStoredHashes(treeHasher.get(), base, kept, network);
                        // an update too big for the write buffer is committed in parts, so before the first of our chunks
                        // can land we change chunk 0, dropping our old hash and taking our modified time even with no
                        // hash to drop: of two writes to the file at once, both then change chunk 0 and one fails, rather
                        // than one storing a hash without the other's chunks. Writing chunk 0 changes it anyway, and bytes
                        // past our old end aren't read until our size grows, which changes it too. Callers that set our
                        // hash themselves have changed chunk 0 before they write into us without one: truncate resizes
                        // it first, and overwriteChangedChunks starts only with a hash, which its first write drops.
                        boolean changeChunk0 = ! startIndexes.isEmpty() && inputStartIndex >= props.dataChunkSize()
                                && inputStartIndex < props.size && (updateHash || props.treeHash.isPresent());
                        CompletableFuture<Snapshot> unhashed = hashed.thenCompose(x -> changeChunk0 ?
                                dropTreeHash(base, committer, Optional.of(modified.orElseGet(() -> LocalDateTime.now(ZoneOffset.UTC))), network) :
                                Futures.of(base));
                        return unhashed.thenCompose(start -> Futures.reduceAll(startIndexes, start, composer, (a, b) -> b))
                                .thenCompose(written -> updateHash ?
                                        storeTreeHash(written, committer, treeHasher, network, crypto) :
                                        Futures.of(written));
                    });
                });
    }

    /** Add the hashes of our first count chunks, which a write left as they were, as stored before it. Those of a
     *  copy of us that is out of date would describe other contents.
     */
    private CompletableFuture<Boolean> keepStoredHashes(HashTreeBuilder hashes, Snapshot before, int count, NetworkAccess network) {
        return getUpdated(before, network).thenApply(then -> {
            if (then.getSize() == getSize())
                hashes.keep(then.getFileProperties().treeHash, getSize(), count);
            return true;
        });
    }

    /** The complete hash of a write, if the node write of chunk 0 can hold it: that of a file of up to 1024 chunks with
     *  a stream secret, which are those whose hash getHashUpdates puts on chunk 0 alone. */
    private CompletableFuture<Optional<HashBranch>> completedHash(Optional<HashTreeBuilder> hashes, Crypto crypto) {
        if (hashes.isEmpty() || ! hashes.get().isComplete() || getFileProperties().streamSecret.isEmpty())
            return Futures.of(Optional.empty());
        return hashes.get().complete(crypto.hasher)
                .thenApply(tree -> tree.level1.size() == 1 ? Optional.of(tree.branch(0)) : Optional.empty());
    }

    /** Store the hash of what a write left in the file, or if it couldn't build that, drop the hash of what was there. */
    private CompletableFuture<Snapshot> storeTreeHash(Snapshot s,
                                                      Committer committer,
                                                      Optional<HashTreeBuilder> hashes,
                                                      NetworkAccess network,
                                                      Crypto crypto) {
        WritableAbsoluteCapability cap = writableFilePointer();
        return hashFirstChunkIfLacking(s, hashes, network, crypto).thenCompose(x -> {
            if (hashes.isPresent() && hashes.get().isComplete())
                // update hash branches every 5 GiB
                return hashes.get().complete(crypto.hasher)
                        .thenCompose(treeHash -> network.getFile(s, cap, entryWriter, ownername)
                                .thenCompose(updatedUs -> updatedUs.get().getHashUpdates(treeHash, network, crypto.hasher))
                                // nothing to commit for a write that changed nothing, or that stored this with its last chunk
                                .thenApply(hashUpdates -> hashUpdates.stream()
                                        .filter(u -> ! u.newProps.treeHash.equals(u.meta.getProperties(u.cap.rBaseKey).treeHash))
                                        .collect(Collectors.toList()))
                                .thenCompose(hashUpdates -> bulkSetSameNameProperties(s, committer, owner(), hashUpdates, network)));
            return dropTreeHash(s, committer, Optional.empty(), network);
        });
    }

    /** Hash chunk 0 as the file holds it in s, when that alone is lacking from a BLAKE3 tree of the file's size */
    private CompletableFuture<Boolean> hashFirstChunkIfLacking(Snapshot s,
                                                              Optional<HashTreeBuilder> hashes,
                                                              NetworkAccess network,
                                                              Crypto crypto) {
        if (hashes.isEmpty() || ! hashes.get().lacksOnlyFirstBlake3Chunk())
            return Futures.of(false);
        return network.getFile(s, writableFilePointer(), entryWriter, ownername).thenCompose(updated -> {
            if (updated.isEmpty())
                return Futures.of(false);
            FileWrapper now = updated.get();
            int chunkSize = now.getFileProperties().dataChunkSize();
            if (getNumberOfChunks(now.getSize(), chunkSize) != hashes.get().nChunks())
                return Futures.of(false);
            byte[] chunk = new byte[(int) Math.min(now.getSize(), chunkSize)];
            return now.getInputStream(s.get(writer()), network, crypto, x -> {})
                    .thenCompose(in -> in.readIntoArray(chunk, 0, chunk.length))
                    .thenCompose(read -> hashes.get().setChunk(0, chunk, crypto.hasher));
        });
    }

    /** Drop our hash, and take a write's modified time if given, which changes chunk 0 even when we have no hash */
    private CompletableFuture<Snapshot> dropTreeHash(Snapshot s, Committer committer, Optional<LocalDateTime> modified, NetworkAccess network) {
        WritableAbsoluteCapability cap = writableFilePointer();
        return network.getFile(s, cap, entryWriter, ownername).thenCompose(updatedUs -> {
            FileProperties now = updatedUs.get().getPointer().fileAccess.getProperties(cap.rBaseKey);
            if (now.treeHash.isEmpty() && modified.isEmpty())
                return Futures.of(s);
            return updatedUs.get().getPointer().fileAccess.updateProperties(s, committer, cap, entryWriter,
                    now.withHash(Optional.empty()).withModified(modified.orElse(now.modified)), network);
        });
    }

    public CompletableFuture<FileWrapper> uploadFileSection(String filename,
                                                            AsyncReader fileData,
                                                            boolean isHidden,
                                                            long startIndex,
                                                            long endIndex,
                                                            Optional<SymmetricKey> baseKey,
                                                            boolean overwriteExisting,
                                                            NetworkAccess network,
                                                            Crypto crypto,
                                                            Supplier<Boolean> isCancelled,
                                                            ProgressConsumer<Long> monitor) {
        return uploadFileSection(filename, fileData, isHidden, startIndex, endIndex, baseKey, overwriteExisting,
                network, crypto, isCancelled, monitor, crypto.random.randomBytes(32), Optional.empty(),
                Optional.of(Bat.random(crypto.random)), mirrorBatId());
    }

    /**
     *
     * @param filename
     * @param fileData
     * @param isHidden
     * @param startIndex
     * @param endIndex
     * @param baseKey The desired base key for the uploaded file. If absent a random key is generated.
     * @param overwriteExisting
     * @param network
     * @param crypto
     * @param monitor A way to report back progress in number of bytes of file written
     * @param firstChunkMapKey The planned location for the first chunk
     * @return The updated version of this directory after the upload
     */
    public CompletableFuture<FileWrapper> uploadFileSection(String filename,
                                                            AsyncReader fileData,
                                                            boolean isHidden,
                                                            long startIndex,
                                                            long endIndex,
                                                            Optional<SymmetricKey> baseKey,
                                                            boolean overwriteExisting,
                                                            NetworkAccess network,
                                                            Crypto crypto,
                                                            Supplier<Boolean> isCancelled,
                                                            ProgressConsumer<Long> monitor,
                                                            byte[] firstChunkMapKey,
                                                            Optional<byte[]> streamSecret,
                                                            Optional<Bat> firstBat,
                                                            Optional<BatId> mirrorBat) {
        if (isWritable())
            return network.synchronizer.applyComplexUpdate(owner(), signingPair(), (current, committer) ->
                    uploadFileSection(current, committer, filename, fileData, isHidden, startIndex, endIndex,
                            baseKey, false, overwriteExisting, false, network, crypto, isCancelled, monitor, firstChunkMapKey, streamSecret, firstBat, mirrorBat))
                    .thenCompose(finalBase -> getUpdated(finalBase, network));

        if (! overwriteExisting)
            return Futures.errored(new IllegalStateException("Cannot upload a file to a directory without write access!"));
        return getChild(filename, crypto.hasher, network)
                .thenCompose(c -> {
                    if (! c.isPresent())
                        return Futures.errored(new IllegalStateException("No child with name " + filename));
                    FileWrapper child = c.get();
                    // the file may have grown since our copy of this folder was taken, so write into it as it is now
                    return network.synchronizer.applyComplexUpdate(owner(), child.signingPair(),
                            (current, committer) -> child.getUpdated(current, network)
                                    .thenCompose(now -> updateExistingChild(current, committer, now,
                                            fileData, startIndex, endIndex, network, crypto, monitor)))
                            .thenApply(childVersion -> withVersion(version.mergeAndOverwriteWith(childVersion)));
                });
    }

    private CompletableFuture<Snapshot> updateSize(Committer committer,
                                                   long newSize,
                                                   NetworkAccess network) {
        FileProperties newProps = getFileProperties().withSize(newSize);
        return updateProperties(version, committer, newProps, network);
    }

    @JsMethod
    public CompletableFuture<FileWrapper> updateThumbnail(String base64Str, NetworkAccess network) {
        Optional<Thumbnail> thumbData = base64Str != null && base64Str.length() > 0 ?
                convertFromBase64(base64Str) :
                Optional.empty();
        // the file may have been written since we were retrieved: change only the thumbnail, on its properties as they are now
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                (s, committer) -> getUpdated(s, network).thenCompose(us -> us.updateProperties(s, committer,
                        us.getPointer().getProperties().withThumbnail(thumbData), network))
        ).thenCompose(finished -> getUpdated(finished, network));
    }

    public CompletableFuture<Snapshot> uploadFileSection(Snapshot initialVersion,
                                                         Committer committer,
                                                         String filename,
                                                         AsyncReader fileData,
                                                         boolean isHidden,
                                                         long startIndex,
                                                         long endIndex,
                                                         Optional<SymmetricKey> baseKey,
                                                         boolean skipExisting,
                                                         boolean overwriteExisting,
                                                         boolean truncateExisting,
                                                         NetworkAccess network,
                                                         Crypto crypto,
                                                         Supplier<Boolean> isCancelled,
                                                         ProgressConsumer<Long> monitor,
                                                         byte[] firstChunkMapKey,
                                                         Optional<byte[]> streamSecret,
                                                         Optional<Bat> firstBat,
                                                         Optional<BatId> requestedMirrorBat) {
        return uploadFileSection(initialVersion, committer, filename, fileData, Optional.empty(), isHidden, startIndex, endIndex, Optional.empty(), Optional.empty(),
                baseKey, Optional.empty(), Optional.empty(), skipExisting, overwriteExisting, truncateExisting, network, crypto, isCancelled, monitor, firstChunkMapKey, streamSecret, firstBat, requestedMirrorBat)
                .thenCompose(p -> getUpdated(p.left, network)
                        .thenCompose(latest -> p.right.isEmpty() ?
                                Futures.of(p.left) :
                                latest.addChildPointer(p.left, committer, p.right.get(), network, crypto)));
    }

    private CompletableFuture<Pair<Snapshot, Optional<NamedRelativeCapability>>> uploadFileSection(
            Snapshot initialVersion,
            Committer committer,
            String filename,
            AsyncReader fileData,
            Optional<Thumbnail> existingThumbnail,
            boolean isHidden,
            long startIndex,
            long endIndex,
            Optional<HashTree> hash,
            Optional<LocalDateTime> modificationTime,
            Optional<SymmetricKey> requestedBaseKey,
            Optional<SymmetricKey> requestedDataKey,
            Optional<SymmetricKey> requestedWriteKey,
            boolean skipExisting,
            boolean overwriteExisting,
            boolean truncateExisting,
            NetworkAccess network,
            Crypto crypto,
            Supplier<Boolean> isCancelled,
            ProgressConsumer<Long> monitor,
            byte[] firstChunkMapKey,
            Optional<byte[]> streamSecret,
            Optional<Bat> firstBat,
            Optional<BatId> requestedMirrorBat) {
        return uploadFileSection(initialVersion, committer, filename, fileData, existingThumbnail, isHidden, startIndex, endIndex,
                hash, modificationTime, requestedBaseKey, requestedDataKey, requestedWriteKey, skipExisting, overwriteExisting,
                truncateExisting, false, network, crypto, isCancelled, monitor, firstChunkMapKey, streamSecret, firstBat, requestedMirrorBat);
    }

    /** @param knownAbsent the caller has checked that the parent has no child with this name, so skip the lookup,
     *                     which scans every chunk of a large directory */
    private CompletableFuture<Pair<Snapshot, Optional<NamedRelativeCapability>>> uploadFileSection(
            Snapshot initialVersion,
            Committer committer,
            String filename,
            AsyncReader fileData,
            Optional<Thumbnail> existingThumbnail,
            boolean isHidden,
            long startIndex,
            long endIndex,
            Optional<HashTree> hash,
            Optional<LocalDateTime> modificationTime,
            Optional<SymmetricKey> requestedBaseKey,
            Optional<SymmetricKey> requestedDataKey,
            Optional<SymmetricKey> requestedWriteKey,
            boolean skipExisting,
            boolean overwriteExisting,
            boolean truncateExisting,
            boolean knownAbsent,
            NetworkAccess network,
            Crypto crypto,
            Supplier<Boolean> isCancelled,
            ProgressConsumer<Long> monitor,
            byte[] firstChunkMapKey,
            Optional<byte[]> streamSecret,
            Optional<Bat> firstBat,
            Optional<BatId> requestedMirrorBat) {
        if (!isLegalName(filename)) {
            return Futures.errored(new IllegalStateException("Illegal filename: " + filename));
        }
        if (! isDirectory()) {
            return Futures.errored(new IllegalStateException("Cannot upload a sub file to a file!"));
        }
        Optional<BatId> mirrorBat = mirrorBatId().or(() -> requestedMirrorBat);
        return initialVersion.withWriter(owner(), writer(), network)
                .thenCompose(current -> getUpdated(current, network)
                        .thenCompose(latest -> (knownAbsent ?
                                        Futures.of(Optional.<FileWrapper>empty()) :
                                        latest.getChild(current, filename, network))
                                        .thenCompose(childOpt -> {
                                            if (childOpt.isPresent()) {
                                                if (skipExisting)
                                                    return Futures.of(new Pair<>(current, Optional.empty()));
                                                FileWrapper child = childOpt.get();
                                                if (child.isDirectory())
                                                    throw new IllegalStateException("Cannot replace folder " + filename + " with a file");
                                                FileProperties childProps = child.getFileProperties();
                                                return sameContent(childProps, hash, fileData, startIndex, endIndex, crypto.hasher).thenCompose(same -> {
                                                    if (same) {
                                                        monitor.accept(endIndex - startIndex + THUMBNAIL_PROGRESS_OFFSET);
                                                        return Futures.of(new Pair<>(current, Optional.<NamedRelativeCapability>empty()));
                                                    }
                                                    if (! overwriteExisting)
                                                        throw new FileExistsException(filename);

                                                    TriFunction<FileWrapper, Snapshot, Long, CompletableFuture<Snapshot>> updatePropsIfNecessary =
                                                            (updatedChild, latestSnapshot, writeEnd) -> {
                                                        if (childProps.thumbnail.isEmpty()) {
                                                            if (writeEnd <= childProps.size)
                                                                return Futures.of(latestSnapshot);
                                                            // update size only
                                                            return updatedChild.updateSize(committer, writeEnd, network);
                                                        }
                                                        return updatedChild.getInputStream(latestSnapshot.get(updatedChild.writer()), network, crypto, l -> {})
                                                                .thenCompose(is -> updatedChild.recalculateThumbnail(
                                                                    latestSnapshot, committer, filename, is, isHidden,
                                                                    updatedChild.getSize(), updatedChild.props.created, network, (WritableAbsoluteCapability)updatedChild.pointer.capability,
                                                                    updatedChild.getFileProperties().streamSecret));
                                                    };
                                                    boolean redoMimetypeAndThumbnail = startIndex < 24;

                                                    if (truncateExisting && endIndex < childProps.size) {
                                                        return child.truncate(current, committer, endIndex, network, crypto).thenCompose( updatedSnapshot ->
                                                            getUpdated(updatedSnapshot, network).thenCompose( updatedParent ->
                                                                    child.getUpdated(updatedSnapshot, network).thenCompose( updatedChild ->
                                                                        updatedParent.updateExistingChild(updatedSnapshot, committer, updatedChild, fileData,
                                                                            startIndex, endIndex, network, crypto, monitor)
                                                                                // thumbnail what was just written, not what was there before
                                                                                .thenCompose(latestSnapshot -> updatedChild.getUpdated(latestSnapshot, network)
                                                                                        .thenCompose(written -> updatePropsIfNecessary.apply(written, latestSnapshot, endIndex))))))
                                                                .thenApply(s -> new Pair<>(s, Optional.<NamedRelativeCapability>empty()));
                                                    } else {
                                                        return updateExistingChild(current, committer, child, fileData,
                                                                startIndex, endIndex, network, crypto, monitor)
                                                                .thenCompose(s -> redoMimetypeAndThumbnail ?
                                                                        child.getUpdated(s, network)
                                                                                .thenCompose(updatedChild -> updatedChild.getInputStream(s.get(updatedChild.writer()), network, crypto, l -> {})
                                                                                        .thenCompose(is -> updatedChild.recalculateThumbnail(s, committer, filename, is, isHidden,
                                                                                                updatedChild.getSize(), updatedChild.props.created, network, (WritableAbsoluteCapability)updatedChild.pointer.capability,
                                                                                                updatedChild.getFileProperties().streamSecret))) :
                                                                        Futures.of(s))
                                                                .thenApply(s -> {
                                                                    monitor.accept(THUMBNAIL_PROGRESS_OFFSET);
                                                                    return new Pair<>(s, Optional.<NamedRelativeCapability>empty());
                                                                });
                                                    }
                                                });
                                            }
                                            return latest.uploadNewFile(current, committer, filename, fileData,
                                                    existingThumbnail, isHidden, startIndex, endIndex, hash, modificationTime,
                                                    requestedBaseKey, requestedDataKey, requestedWriteKey, network, crypto,
                                                    isCancelled, monitor, firstChunkMapKey, streamSecret, firstBat, mirrorBat);
                                        })
                        )
                );
    }

    /** Whether the data equals the existing file's, rehashing at the existing file's chunk size if the given hash
     *  is of another, or of an unknown one, which callers build at the size of a new file. Leaves the data at its start. */
    private static CompletableFuture<Boolean> sameContent(FileProperties existing,
                                                          Optional<HashTree> hash,
                                                          AsyncReader data,
                                                          long startIndex,
                                                          long endIndex,
                                                          Hasher hasher) {
        if (existing.treeHash.isEmpty() || hash.isEmpty())
            return Futures.of(false);
        RootHash existingRoot = existing.treeHash.get().rootHash;
        if (existingRoot.equals(hash.get().rootHash))
            return Futures.of(true);
        int hashedAt = hash.get().chunkSize != 0 ? hash.get().chunkSize : FileProperties.chunkSizeForNewFiles();
        if (existing.chunkSize == hashedAt || ! existing.hasSupportedChunkSize()
                || startIndex != 0 || endIndex != existing.size)
            return Futures.of(false);
        return data.reset()
                .thenCompose(r -> HashTree.build(r, (int) (endIndex >>> 32), (int) endIndex, existing.chunkSize, hasher))
                .thenCompose(rehashed -> data.reset().thenApply(r -> existingRoot.equals(rehashed.rootHash)));
    }

    /** Upload a new file into this directory. The filename is known not to already be present here.
     *
     * @return the new version, along with the child link that the caller must add to this directory
     */
    private CompletableFuture<Pair<Snapshot, Optional<NamedRelativeCapability>>> uploadNewFile(
            Snapshot current,
            Committer committer,
            String filename,
            AsyncReader fileData,
            Optional<Thumbnail> existingThumbnail,
            boolean isHidden,
            long startIndex,
            long endIndex,
            Optional<HashTree> hash,
            Optional<LocalDateTime> modificationTime,
            Optional<SymmetricKey> requestedBaseKey,
            Optional<SymmetricKey> requestedDataKey,
            Optional<SymmetricKey> requestedWriteKey,
            NetworkAccess network,
            Crypto crypto,
            Supplier<Boolean> isCancelled,
            ProgressConsumer<Long> monitor,
            byte[] firstChunkMapKey,
            Optional<byte[]> streamSecret,
            Optional<Bat> firstBat,
            Optional<BatId> mirrorBat) {
        if (startIndex > 0) {
            // TODO if startIndex > 0 prepend with a zero section
            throw new IllegalStateException("Unimplemented!");
        }
        SymmetricKey fileWriteKey = requestedWriteKey.orElseGet(SymmetricKey::random);
        SymmetricKey fileKey = requestedBaseKey.orElseGet(SymmetricKey::random);
        SymmetricKey dataKey = requestedDataKey.orElseGet(SymmetricKey::random);
        SymmetricKey rootRKey = pointer.capability.rBaseKey;
        CryptreeNode dirAccess = pointer.fileAccess;
        SymmetricKey dirParentKey = dirAccess.getParentKey(rootRKey);
        Location parentLocation = getLocation();
        Optional<Bat> parentBat = writableFilePointer().bat;
        LocalDateTime timestamp = modificationTime.orElseGet(() -> LocalDateTime.now(ZoneOffset.UTC));
        int chunkSize = chunkSizeForNewChild();
        // one built at another size is dropped, and the upload hashes what it writes instead
        Optional<HashTree> fitting = hash.filter(h -> h.fits(chunkSize));
        return fileData.reset()
                .thenCompose(reset -> calculateMimeType(reset, endIndex, filename)).thenCompose(mimeType -> fileData.reset()
                .thenCompose(resetReader -> {
                    Optional<byte[]> actualStreamSecret = streamSecret.isPresent() ?
                            streamSecret :
                            Optional.of(crypto.random.randomBytes(32));
                    FileProperties fileProps = new FileProperties(filename,
                            false, false, mimeType, endIndex,
                            timestamp, timestamp, isHidden, existingThumbnail, actualStreamSecret, fitting.map(t -> t.branch(0)),
                            chunkSize);

                    FileUploader chunks = new FileUploader(filename, resetReader,
                            startIndex, endIndex, fileKey, dataKey, parentLocation, parentBat,
                            dirParentKey, monitor, fileProps, fitting, firstChunkMapKey, firstBat, isCancelled, isRestrictedKey(),
                            pointer.fileAccess.keepsPrePathlessLinksFormat(pointer.capability.rBaseKey));

                    SigningPrivateKeyAndPublicHash signer = signingPair();
                    WritableAbsoluteCapability fileWriteCap = new
                            WritableAbsoluteCapability(owner(),
                            signer.publicKeyHash,
                            firstChunkMapKey, firstBat, fileKey,
                            fileWriteKey);

                    return chunks.upload(current, committer, network, parentLocation.owner,
                            signer, mirrorBat, crypto.random, crypto.hasher)
                            .thenCompose(cwd -> chunks.completeHash(crypto.hasher)
                                    .thenCompose(maybeHash -> maybeHash.isEmpty()
                                            ? Futures.of(cwd)
                                            : network.getFile(cwd, fileWriteCap, getChildsEntryWriter(), ownername)
                                                    .thenCompose(uploaded -> uploaded.get()
                                                            .getHashUpdates(maybeHash.get(), network, crypto.hasher))
                                                    .thenCompose(updates -> updates.isEmpty()
                                                            ? Futures.of(cwd)
                                                            : bulkSetSameNameProperties(cwd, committer, owner(), updates, network))))
                            .thenCompose(cwd -> fileData.reset().thenCompose(resetAgain ->
                                    generateThumbnailAndUpdate(cwd, committer, fileWriteCap, filename, resetAgain,
                                            network, isHidden, mimeType,
                                            endIndex, timestamp, timestamp, actualStreamSecret, monitor)))
                            .thenApply(s -> new Pair<>(s, Optional.of(new NamedRelativeCapability(filename,
                                    writableFilePointer().relativise(fileWriteCap), Optional.of(false), Optional.of(mimeType), Optional.of(timestamp)))));
                }));
    }

    @JsMethod
    public CompletableFuture<Boolean> calculateAndUpdateThumbnail(NetworkAccess network, Crypto crypto) {
        return network.synchronizer.applyComplexComputation(owner(), signingPair(),
                // the file may have been written since we were retrieved: thumbnail it, and keep its properties, as it is now
                (latestSnapshot, committer) -> getUpdated(latestSnapshot, network)
                        .thenCompose(us -> us.getInputStream(latestSnapshot.get(writer()), network, crypto, l -> {})
                                .thenCompose(is -> us.recalculateThumbnail(
                                        latestSnapshot, committer, us.getName(), is, us.props.isHidden,
                                        us.getSize(), us.props.created, network, (WritableAbsoluteCapability)us.pointer.capability,
                                        us.getFileProperties().streamSecret)))
                        .thenApply(res -> new Pair<>(res, true))
                        .exceptionally(ex -> new Pair<>(latestSnapshot, false))
        ).thenApply(p -> p.right);
    }

    private CompletableFuture<Snapshot> recalculateThumbnail(Snapshot snapshot, Committer committer, String filename,
                                                             AsyncReader fileData, boolean isHidden, long fileSize,
                                                             LocalDateTime createdDateTime, NetworkAccess network,
                                                             WritableAbsoluteCapability fileWriteCap, Optional<byte[]> streamSecret
    ) {
        return fileData.reset()
                .thenCompose(fileData2 -> calculateMimeType(fileData2, fileSize, filename)
                        .thenCompose(mimeType -> fileData.reset()
                                .thenCompose(resetAgain ->
                                    generateThumbnailAndUpdate(snapshot, committer, fileWriteCap, filename, resetAgain,
                                            network, isHidden, mimeType, fileSize, getFileProperties().modified, createdDateTime, streamSecret, true, x -> {}))));
    }

    private CompletableFuture<Snapshot> generateThumbnailAndUpdate(Snapshot base,
                                                                   Committer committer,
                                                                   WritableAbsoluteCapability cap,
                                                                   String fileName,
                                                                   AsyncReader fileData,
                                                                   NetworkAccess network,
                                                                   Boolean isHidden,
                                                                   String mimeType,
                                                                   long fileSize,
                                                                   LocalDateTime updatedDateTime,
                                                                   LocalDateTime createdDateTime,
                                                                   Optional<byte[]> streamSecret,
                                                                   ProgressConsumer<Long> monitor) {
        return generateThumbnailAndUpdate(base, committer, cap, fileName, fileData, network, isHidden,
                mimeType, fileSize, updatedDateTime, createdDateTime, streamSecret, false, monitor);
    }

    private CompletableFuture<Snapshot> generateThumbnailAndUpdate(Snapshot base,
                                                                   Committer committer,
                                                                   WritableAbsoluteCapability cap,
                                                                   String fileName,
                                                                   AsyncReader fileData,
                                                                   NetworkAccess network,
                                                                   Boolean isHidden,
                                                                   String mimeType,
                                                                   long fileSize,
                                                                   LocalDateTime updatedDateTime,
                                                                   LocalDateTime createdDateTime,
                                                                   Optional<byte[]> streamSecret,
                                                                   boolean replaceExistingThumbnail,
                                                                   ProgressConsumer<Long> monitor) {
        return network.getFile(base, cap, getChildsEntryWriter(), ownername).thenCompose(fileOpt -> {
            if (replaceExistingThumbnail || fileOpt.get().props.thumbnail.isEmpty()) {
                return generateThumbnail(network, fileData, (int) Math.min(fileSize, Integer.MAX_VALUE), fileName, mimeType)
                        .thenCompose(thumbData -> {
                            if (thumbData.isEmpty() && mimeType.equals(fileOpt.get().getFileProperties().mimeType))
                                return Futures.of(base);
                            FileProperties fileProps = new FileProperties(fileName, false, props.isLink, mimeType, fileSize,
                                    updatedDateTime, createdDateTime, isHidden, thumbData, streamSecret, fileOpt.get().props.treeHash,
                                    fileOpt.get().props.chunkSize);

                            return fileOpt.get().updateProperties(base, committer, fileProps, network);
                        });
            } else {
                return Futures.of(base);
            }
        }).thenApply(s -> {
            monitor.accept(THUMBNAIL_PROGRESS_OFFSET);
            return s;
        });
    }

    private CompletableFuture<Snapshot> updateProperties(Snapshot base,
                                                         Committer committer,
                                                         FileProperties newProps,
                                                         NetworkAccess network) {
        return getPointer().fileAccess.updateProperties(base, committer, writableFilePointer(),
                getChildsEntryWriter(), newProps, network);
    }

    private CompletableFuture<Snapshot> addChildPointer(Snapshot current,
                                                        Committer committer,
                                                        NamedRelativeCapability childCap,
                                                        NetworkAccess network,
                                                        Crypto crypto) {
        return addChildPointers(current, committer, Collections.singletonList(childCap), network, crypto);
    }

    private CompletableFuture<Snapshot> addChildPointers(Snapshot current,
                                                        Committer committer,
                                                        List<NamedRelativeCapability> childCaps,
                                                        NetworkAccess network,
                                                        Crypto crypto) {
        if (! isDirectory())
            return Futures.errored(new IllegalStateException("Cannot add a child to a file!"));
        return pointer.fileAccess.addChildrenAndCommit(current, committer,
                childCaps, writableFilePointer(), signingPair(), mirrorBatId(), network, crypto)
                .thenApply(newBase -> {
                    setModified();
                    return newBase;
                });
    }

    public CompletableFuture<FileWrapper> appendToChild(String filename,
                                                        long expectedSize,
                                                        byte[] fileData,
                                                        boolean isHidden,
                                                        Optional<BatId> mirrorBat,
                                                        NetworkAccess network,
                                                        Crypto crypto,
                                                        ProgressConsumer<Long> monitor) {
        if (! isWritable())
            return Futures.errored(new IllegalStateException("Cannot append to a file in a folder without write access!"));
        // check the size, and write at it, as the file is in the update, so an append that lands first fails this one
        // rather than being written over
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(), (current, committer) -> getUpdated(current, network)
                        .thenCompose(us -> us.getChild(current, filename, network))
                        .thenCompose(child -> {
                            long size = child.map(FileWrapper::getSize).orElse(0L);
                            if (size != expectedSize)
                                return Futures.errored(new IllegalStateException("File has been concurrently modified!"));
                            return uploadFileSection(current, committer, filename, AsyncReader.build(fileData), isHidden,
                                    size, size + fileData.length, Optional.empty(), false, true, false, network, crypto,
                                    () -> false, monitor, crypto.random.randomBytes(32), Optional.empty(),
                                    Optional.of(Bat.random(crypto.random)), mirrorBat);
                        }))
                .thenCompose(finalBase -> getUpdated(finalBase, network));
    }

    public CompletableFuture<Snapshot> append(byte[] fileData,
                                              NetworkAccess network,
                                              Crypto crypto,
                                              Committer committer,
                                              ProgressConsumer<Long> progress) {
        long size = getSize();
        return overwriteSection(version, committer, AsyncReader.build(fileData), size, size + fileData.length, Optional.empty(), network, crypto, progress);
    }

    /**
     *
     * @param current
     * @param committer
     * @param existingChild
     * @param fileData
     * @param inputStartIndex
     * @param endIndex
     * @param network
     * @param crypto
     * @param monitor
     * @return The committed root for the parent (this) directory
     */
    private CompletableFuture<Snapshot> updateExistingChild(Snapshot current,
                                                            Committer committer,
                                                            FileWrapper existingChild,
                                                            AsyncReader fileData,
                                                            long inputStartIndex,
                                                            long endIndex,
                                                            NetworkAccess network,
                                                            Crypto crypto,
                                                            ProgressConsumer<Long> monitor) {

        FileProperties existingProps = existingChild.getFileProperties();
        String filename = existingProps.name;
        LOG.info("Overwriting section [" + Long.toHexString(inputStartIndex) + ", " + Long.toHexString(endIndex) + "] of child with name: " + filename);

        return current.withWriter(existingChild.owner(), existingChild.writer(), network)
                .thenCompose(state ->
                        existingChild.clean(state, committer, network, crypto)
                                .thenCompose(pair -> pair.left.overwriteSection(pair.right, committer, fileData,
                        inputStartIndex, endIndex, Optional.empty(), network, crypto, monitor)));
    }

    static boolean isLegalName(String name) {
        return !name.contains("/") && ! name.equals(".") && ! name.equals("..") && ! name.isEmpty();
    }

    /**
     *
     * @param newFolderName
     * @param network
     * @param isSystemFolder
     * @param crypto
     * @return An updated version of this directory
     */
    @JsMethod
    public CompletableFuture<FileWrapper> mkdir(String newFolderName,
                                                NetworkAccess network,
                                                boolean isSystemFolder,
                                                Optional<BatId> mirrorBat,
                                                Crypto crypto) {
        return mkdir(newFolderName, network, null, Optional.empty(), isSystemFolder, mirrorBatId().or(() -> mirrorBat), crypto);
    }

    public CompletableFuture<FileWrapper> mkdir(String newFolderName,
                                                NetworkAccess network,
                                                SymmetricKey requestedBaseSymmetricKey,
                                                Optional<Bat> desiredBat,
                                                boolean isSystemFolder,
                                                Optional<BatId> mirrorBat,
                                                Crypto crypto) {

        return network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                (state, committer) -> mkdir(newFolderName, Optional.ofNullable(requestedBaseSymmetricKey),
                        Optional.empty(), Optional.empty(), desiredBat, isSystemFolder, mirrorBatId().or(() -> mirrorBat), network, crypto, state, committer))
                .thenCompose(version -> getUpdated(version, network));
    }

    public CompletableFuture<Snapshot> mkdir(String newFolderName,
                                             Optional<SymmetricKey> requestedBaseReadKey,
                                             Optional<SymmetricKey> requestedBaseWriteKey,
                                             Optional<byte[]> desiredMapKey,
                                             Optional<Bat> desiredBat,
                                             boolean isSystemFolder,
                                             Optional<BatId> mirrorBat,
                                             NetworkAccess network,
                                             Crypto crypto,
                                             Snapshot version,
                                             Committer committer) {

        if (!this.isDirectory()) {
            return Futures.errored(new IllegalStateException("Cannot mkdir in a file!"));
        }
        if (!isLegalName(newFolderName)) {
            return Futures.errored(new IllegalStateException("Illegal directory name: " + newFolderName));
        }
        Snapshot fullVersion = this.version.mergeAndOverwriteWith(version);
        Optional<BatId> mirror = mirrorBatId().or(() -> mirrorBat);
        return getUpdated(fullVersion, network).thenCompose(fresh -> fresh.hasChildWithName(fullVersion, newFolderName, crypto.hasher, network).thenCompose(hasChild -> {
            if (hasChild) {
                return Futures.errored(new IllegalStateException("Child already exists with name: " + newFolderName));
            }
            return fresh.pointer.fileAccess.mkdir(fullVersion, committer, newFolderName, network, fresh.writableFilePointer(), fresh.getChildsEntryWriter(),
                    requestedBaseReadKey, requestedBaseWriteKey, desiredMapKey, desiredBat, isSystemFolder, mirror, crypto).thenApply(x -> {
                setModified();
                return x;
            });
        }));
    }

    /** Get or create a descendant directory
     *
     * @param subPath
     * @param network
     * @param isSystemFolder
     * @param crypto
     * @return
     */
    @JsMethod
    public CompletableFuture<FileWrapper> getOrMkdirs(Path subPath,
                                                      NetworkAccess network,
                                                      boolean isSystemFolder,
                                                      Optional<BatId> mirrorBat,
                                                      Crypto crypto) {
        String finalPath = TrieNode.canonicalise(subPath.toString());
        return getOrMkdirs(Arrays.asList(finalPath.split("/")), network, isSystemFolder, mirrorBat, crypto);
    }

    public CompletableFuture<FileWrapper> getOrMkdirs(List<String> elements,
                                                      NetworkAccess network,
                                                      boolean isSystemFolder,
                                                      Optional<BatId> mirrorBat,
                                                      Crypto crypto) {
        if (elements.isEmpty())
            return Futures.of(this);
        if (! isWritable())
            return getChild(elements.get(0), crypto.hasher, network)
                    .thenCompose(kid -> kid.get().getOrMkdirs(elements.subList(1, elements.size()), network, isSystemFolder, mirrorBat, crypto));
        String finalPath = String.join("/", elements);
        // Only take the write lock if something is actually missing, otherwise opening an app whilst
        // an upload is in flight would wait for the upload
        return getLatest(network)
                .thenCompose(latest -> latest.getDescendentByPath(finalPath, crypto.hasher, network))
                .thenCompose(existing -> existing.isPresent() ?
                        Futures.of(existing.get()) :
                        network.synchronizer.applyComplexComputation(owner(), signingPair(),
                                        (state, committer) -> getOrMkdirs(elements, isSystemFolder, mirrorBat, network, crypto, state, committer))
                                .thenApply(p -> p.right));
    }

    public CompletableFuture<Pair<Snapshot, FileWrapper>> getOrMkdirs(List<String> subPath,
                                                                      boolean isSystemFolder,
                                                                      Optional<BatId> mirrorBat,
                                                                      NetworkAccess network,
                                                                      Crypto crypto,
                                                                      Snapshot version,
                                                                      Committer committer) {
        return getUpdated(version, network).thenCompose(fresh -> Futures.reduceAll(subPath, new Pair<>(version, fresh),
                (p, name) -> p.right.getOrMkdir(name, Optional.empty(), Optional.empty(), Optional.empty(),
                                Optional.empty(), isSystemFolder, p.right.mirrorBatId().or(() -> mirrorBat), network, crypto, p.left, committer),
                (a, b) -> b));
    }

    private CompletableFuture<Pair<Snapshot, FileWrapper>> getOrMkdir(String newFolderName,
                                                                      Optional<SymmetricKey> requestedBaseReadKey,
                                                                      Optional<SymmetricKey> requestedBaseWriteKey,
                                                                      Optional<byte[]> desiredMapKey,
                                                                      Optional<Bat> desiredBat,
                                                                      boolean isSystemFolder,
                                                                      Optional<BatId> mirrorBat,
                                                                      NetworkAccess network,
                                                                      Crypto crypto,
                                                                      Snapshot version,
                                                                      Committer committer) {

        if (! this.isDirectory()) {
            return Futures.errored(new IllegalStateException("Cannot mkdir in a file!"));
        }
        if (! isLegalName(newFolderName)) {
            return Futures.errored(new IllegalStateException("Illegal directory name: " + newFolderName));
        }
        Snapshot fullVersion = this.version.mergeAndOverwriteWith(version);
        return getChild(fullVersion, newFolderName, network).thenCompose(childOpt -> {
            if (childOpt.isPresent()) {
                return Futures.of(new Pair<>(fullVersion, childOpt.get()));
            }
            return pointer.fileAccess.mkdir(fullVersion, committer, newFolderName, network, writableFilePointer(), getChildsEntryWriter(),
                    requestedBaseReadKey, requestedBaseWriteKey, desiredMapKey, desiredBat, isSystemFolder, mirrorBat, crypto).thenCompose(x -> {
                setModified();
                return getUpdated(x, network).thenCompose(us -> us.getChild(newFolderName, crypto.hasher, network))
                        .thenApply(child -> new Pair<>(x, child.get()));
            });
        });
    }

    /**
     * @param newFilename
     * @param parent
     * @param userContext
     * @return the updated parent
     */
    @JsMethod
    public CompletableFuture<FileWrapper> rename(String newFilename,
                                                 FileWrapper parent,
                                                 Path ourPath,
                                                 UserContext userContext) {
        if (! isLegalName(newFilename))
            return CompletableFuture.completedFuture(parent);
        if (! parent.isWritable())
            return Futures.errored(new IllegalStateException("Unable to rename something without write access to the parent!"));
        ensureUnmodified();
        NetworkAccess network = userContext.network;
        boolean isLink = linkPointer.orElse(pointer).getProperties().isLink;
        SigningPrivateKeyAndPublicHash signer = isLink ? parent.signingPair() : signingPair();
        String oldName = getName();
        setModified();
        // the parent and we may both have changed since we were retrieved, so rename what is there now
        return network.synchronizer.applyComplexUpdate(owner(), signer,
                // the parent's listing is written too, and a folder that kept its own writer can be in it with no link
                (initial, committer) -> initial.withWriter(owner(), parent.writer(), network).thenCompose(s -> parent.getUpdated(s, network)
                        // from the versions we hold the lock on, and the folder itself, as it is writable, not a friend's shares
                        .thenCompose(freshParent -> freshParent.withTrieNodeOpt(Optional.empty())
                                .withVersion(freshParent.version.mergeAndOverwriteWith(s))
                                .getChildren(new HashSet<>(Arrays.asList(oldName, newFilename)), network.hasher, network, true)
                                .thenCompose(found -> {
                                    if (found.stream().anyMatch(f -> f.getName().equals(newFilename)))
                                        throw new IllegalStateException("Cannot rename, child already exists with name: " + newFilename);
                                    Optional<FileWrapper> freshUs = found.stream()
                                            .filter(f -> f.getName().equals(oldName))
                                            .findFirst();
                                    if (freshUs.isEmpty())
                                        throw new IllegalStateException("Cannot rename " + oldName + ", it is no longer in its folder");
                                    return freshUs.get().renameIn(s, committer, newFilename, freshParent, ourPath, isLink, userContext);
                                }))))
                .thenCompose(newVersion -> parent.getUpdated(newVersion, network));
    }

    private CompletableFuture<Snapshot> renameIn(Snapshot s,
                                                 Committer committer,
                                                 String newFilename,
                                                 FileWrapper parent,
                                                 Path ourPath,
                                                 boolean isLink,
                                                 UserContext userContext) {
        FileProperties currentProps = getFileProperties();
        RetrievedCapability ourPointer = linkPointer.orElse(pointer);
        WritableAbsoluteCapability us = (WritableAbsoluteCapability) ourPointer.capability;
        CryptreeNode nodeToUpdate = ourPointer.fileAccess;
        boolean isDir = this.isDirectory();
        FileProperties newProps = new FileProperties(newFilename, isDir, isLink,
                currentProps.mimeType, currentProps.size,
                currentProps.modified, currentProps.created, currentProps.isHidden,
                currentProps.thumbnail, currentProps.streamSecret, currentProps.treeHash, currentProps.chunkSize);
        return nodeToUpdate.updateProperties(s, committer, us, entryWriter, newProps, userContext.network)
                .thenCompose(updated -> parent.getUpdated(updated, userContext.network)
                        .thenCompose(fresh -> fresh.pointer.fileAccess.renameChildLink(updated, committer,
                                (WritableAbsoluteCapability) fresh.pointer.capability, fresh.signingPair(), currentProps.name, us,
                                new NamedAbsoluteCapability(newFilename, us,
                                        Optional.of(isDir),
                                        Optional.of(currentProps.mimeType),
                                        Optional.of(currentProps.created)),
                                userContext.network, userContext.crypto.random, userContext.crypto.hasher)))
                .thenCompose(v -> userContext.isSecretLink() ? Futures.of(v) :
                        userContext.sharedWithCache.rename(ourPath,
                                ourPath.getParent().resolve(newFilename), v, committer, userContext.network))
                .thenCompose(v -> {
                    if (! isLink)
                        return Futures.of(v);
                    // make sure to update name in link target for writable links, otherwise old name will leak
                    RetrievedCapability nonLinkPointer = pointer;
                    WritableAbsoluteCapability nonLinkUs = (WritableAbsoluteCapability) nonLinkPointer.capability;
                    CryptreeNode nonLinkNodeToUpdate = nonLinkPointer.fileAccess;
                    FileProperties nonLinkProps = new FileProperties(newFilename, isDir, false,
                            currentProps.mimeType, currentProps.size,
                            currentProps.modified, currentProps.created, currentProps.isHidden,
                            currentProps.thumbnail, currentProps.streamSecret, currentProps.treeHash, currentProps.chunkSize);
                    return v.withWriter(owner(), nonLinkUs.writer, userContext.network)
                            .thenCompose(v2 -> nonLinkNodeToUpdate.updateProperties(v2, committer, nonLinkUs,
                                    Optional.of(signingPair()), nonLinkProps, userContext.network));
                });
    }

    public CompletableFuture<Snapshot> addMirrorBat(BatId mirrorBat, boolean addToFragmentsOnly, NetworkAccess network) {
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                (s, committer) -> getPointer().fileAccess.addMirrorBat(s, committer, writableFilePointer(),
                        entryWriter, getFileProperties().streamSecret, mirrorBat, ! addToFragmentsOnly, network));
    }

    public CompletableFuture<Boolean> setProperties(FileProperties updatedProperties,
                                                    Hasher hasher,
                                                    NetworkAccess network,
                                                    Optional<FileWrapper> parent) {
        boolean isDir = isDirectory();
        setModified();
        String newName = updatedProperties.name;
        if (!isLegalName(newName)) {
            return Futures.errored(new IllegalArgumentException("Illegal file name: " + newName));
        }
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                (s, comitter) -> (! parent.isPresent() ?
                        CompletableFuture.completedFuture(s) :
                        s.withWriter(owner(), parent.get().writer(), network)
                ).thenCompose(withParent -> parent.get().getUpdated(withParent, network)
                                .thenCompose(freshParent -> freshParent.hasChildWithName(withParent, newName, hasher, network)
                        .thenCompose(hasChild -> ! hasChild ?
                                CompletableFuture.completedFuture(true) :
                                freshParent.getChildrenCapabilities(hasher, network)
                                        .thenApply(childCaps -> {
                                            if (! childCaps.stream()
                                                    .map(l -> new ByteArrayWrapper(l.cap.getMapKey()))
                                                    .collect(Collectors.toSet())
                                                    .contains(new ByteArrayWrapper(pointer.capability.getMapKey())))
                                                throw new IllegalStateException("Cannot rename to same name as an existing file");
                                            return true;
                                        })))).thenCompose(x -> current(isDir, s, network)
                                .thenCompose(us -> us.pointer.fileAccess.updateProperties(s, comitter, us.writableFilePointer(),
                                        us.entryWriter, updatedProperties, network))))
                .thenApply(fa -> true);
    }

    /** What to write new properties to. A folder's properties don't describe its children, so they can go on its
     *  listing as it is now. A file's describe its contents - size, hash, chunk size - so applying them to contents
     *  written since we were retrieved would be wrong; write our own copy, which fails if the file has changed.
     */
    private CompletableFuture<FileWrapper> current(boolean isDir, Snapshot s, NetworkAccess network) {
        return isDir ? getUpdated(s, network) : Futures.of(this);
    }

    public CompletableFuture<Boolean> setSameNameProperties(FileProperties updatedProperties,
                                                            NetworkAccess network) {
        String name = getName();
        boolean isDir = isDirectory();
        setModified();
        String newName = updatedProperties.name;
        if (! newName.equals(name)) {
            return Futures.errored(new IllegalArgumentException("Can't rename file here: " + newName));
        }
        return network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                        (s, c) -> current(isDir, s, network)
                                .thenCompose(us -> us.pointer.fileAccess.updateProperties(s, c, us.writableFilePointer(), us.entryWriter, updatedProperties, network)))
                .thenApply(fa -> true);
    }

    public static class PropsUpdate {
        public final WritableAbsoluteCapability cap;
        public final CryptreeNode meta;
        public final Optional<SigningPrivateKeyAndPublicHash> entryWriter;
        public final FileProperties newProps;

        public PropsUpdate(WritableAbsoluteCapability cap, CryptreeNode meta, Optional<SigningPrivateKeyAndPublicHash> entryWriter, FileProperties newProps) {
            this.cap = cap;
            this.meta = meta;
            this.entryWriter = entryWriter;
            this.newProps = newProps;
        }
    }

    public CompletableFuture<List<PropsUpdate>> getHashUpdates(HashTree hash, NetworkAccess network, Hasher hasher) {
        WritableAbsoluteCapability cap = writableFilePointer();
        if (getFileProperties().streamSecret.isEmpty())
            return Futures.of(Collections.emptyList());
        long fileSize = getSize();
        int chunkSize = getFileProperties().dataChunkSize();
        long nBranches = fileSize == 0 ? 1 : (fileSize + 1024L * chunkSize - 1) / (1024L * chunkSize);
        byte[] streamSecret = getFileProperties().streamSecret.get();
        return Futures.combineAllInOrder(LongStream.range(0, nBranches)
                .mapToObj(b -> FileProperties.calculateMapKey(streamSecret, cap.getMapKey(), cap.bat, b * 1024 * chunkSize, chunkSize, hasher)
                        .thenCompose(loc -> {
                            WritableAbsoluteCapability chunkCap = cap.withMapKey(loc.left, loc.right);
                            long chunkIndex = b * 1024;
                            return network.getMetadata(version.get(writer()), chunkCap)
                                    .thenApply(meta -> new PropsUpdate(chunkCap, meta.get(), entryWriter, meta.get().getProperties(chunkCap.rBaseKey)
                                            .withHash(Optional.of(hash.branch(chunkIndex)))));
                        }))
                .collect(Collectors.toList()));
    }

    public static CompletableFuture<Snapshot> bulkSetSameNameProperties(Snapshot s,
                                                                        Committer c,
                                                                        PublicKeyHash owner,
                                                                        List<PropsUpdate> updates,
                                                                        NetworkAccess network) {
        return Futures.reduceAll(updates, s,
                (v, p) -> v.withWriter(owner, p.cap.writer, network)
                        .thenCompose(v2 -> p.meta.updateProperties(v2, c, p.cap, p.entryWriter, p.newProps, network)),
                (a, b) -> a.mergeAndOverwriteWith(b));
    }

    public static CompletableFuture<Boolean> bulkSetSameNameProperties(List<PropsUpdate> updates,
                                                                       NetworkAccess network) {
        PropsUpdate first = updates.get(0);
        PublicKeyHash owner = first.cap.owner;
        SigningPrivateKeyAndPublicHash signer = first.meta.getSigner(first.cap.rBaseKey, first.cap.wBaseKey.get(), first.entryWriter);
        return network.synchronizer.applyComplexUpdate(owner, signer,
                        (s, c) -> bulkSetSameNameProperties(s, c, owner, updates, network))
                .thenApply(fa -> true);
    }

    @JsMethod
    public AbsoluteCapability readOnlyPointer() {
        return pointer.capability.readOnly();
    }

    public WritableAbsoluteCapability writableFilePointer() {
        if (! isWritable())
            throw new IllegalStateException("File is not writable!");
        return (WritableAbsoluteCapability) pointer.capability;
    }

    /** The chunk size a file created in this directory gets */
    @JsMethod
    public int chunkSizeForNewChild() {
        return FileProperties.chunkSizeForNewFiles(signingPair().secret.type());
    }

    public SigningPrivateKeyAndPublicHash signingPair() {
        if (! isWritable())
            throw new IllegalStateException("File is not writable!");
        return pointer.capability.wBaseKey
                .map(w -> pointer.fileAccess.getSigner(pointer.capability.rBaseKey, w, entryWriter))
                .orElseGet(entryWriter::get);
    }

    @JsMethod
    public CompletableFuture<Boolean> moveTo(FileWrapper target, FileWrapper parent, Path ourPath, UserContext context, Supplier<CompletableFuture<Boolean>> preserveAccess) {
        return moveTo(target, parent, ourPath, getName(), context, preserveAccess);
    }

    /** Moves this, which must be ours, into the trash as trashName. Nobody else can read it there: its secret links
     *  go, the move rotates its keys if it, anything below it or a folder above it was shared, linked or published,
     *  and its public capabilities go last. A deleted link leaves its record, so a move that fails leaves enough
     *  behind for the next try to rotate too.
     */
    @JsMethod
    public CompletableFuture<Boolean> moveToTrash(FileWrapper trash, FileWrapper parent, Path ourPath, String trashName, UserContext context) {
        if (context.signer == null || ! owner().equals(context.signer.publicKeyHash) || ! trash.owner().equals(owner()))
            return Futures.errored(new IllegalStateException("Only your own files can go to your trash"));
        return context.publishedAtOrBelow(ourPath)
                .thenCompose(published -> sharedAbove(ourPath, context)
                        .thenCompose(sharedAbove -> context.network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                                        (v, c) -> deleteSecretLinks(ourPath, v, c, context))
                                .thenCompose(x -> moveTo(trash, parent, ourPath, trashName, sharedAbove || ! published.isEmpty(),
                                        context, () -> Futures.of(false))))
                        .thenCompose(moved -> context.removePublicCaps(published)));
    }

    /** Whether a folder above ourPath, below the home folder, has readers, writers or links, which reach ourPath too. */
    private static CompletableFuture<Boolean> sharedAbove(Path ourPath, UserContext context) {
        List<Path> above = new ArrayList<>();
        for (Path p = ourPath.getParent(); p != null && p.getNameCount() > 1; p = p.getParent())
            above.add(p);
        return Futures.reduceAll(above, false,
                (shared, p) -> shared ? Futures.of(true) : context.sharedWith(p)
                        .thenApply(s -> ! s.readAccess.isEmpty() || ! s.writeAccess.isEmpty() || ! s.links.isEmpty()),
                (a, b) -> a || b);
    }

    /** Move into target and take newName there, in a single commit */
    @JsMethod(name = "moveToAs")
    public CompletableFuture<Boolean> moveTo(FileWrapper target,
                                             FileWrapper parent,
                                             Path ourPath,
                                             String newName,
                                             UserContext context,
                                             Supplier<CompletableFuture<Boolean>> preserveAccess) {
        return moveTo(target, parent, ourPath, newName, false, context, preserveAccess);
    }

    /** As above, where rotateKeys says a move must rotate keys whatever the sharing records say. */
    private CompletableFuture<Boolean> moveTo(FileWrapper target,
                                              FileWrapper parent,
                                              Path ourPath,
                                              String newName,
                                              boolean rotateKeys,
                                              UserContext context,
                                              Supplier<CompletableFuture<Boolean>> preserveAccess) {
        boolean ours = context.signer != null && owner().equals(context.signer.publicKeyHash);
        boolean restricted = isRestrictedKey() || parent.isRestrictedKey() || target.isRestrictedKey();
        if (! ours || restricted || ! (isPending() || parent.isPending() || target.isPending()))
            return moveWithoutAdopting(target, parent, ourPath, newName, rotateKeys, context, preserveAccess);
        // something pending can only be copied, which re-uploads its data, so adopt it first, which only rewrites
        // metadata, and then move it in place
        return (target.isPending() ?
                context.findPendingPath(target) :
                target.getPath(context.network).thenApply(p -> Optional.of(PathUtil.get(p))))
                .thenCompose(targetPath -> {
                    if (targetPath.isEmpty())
                        return moveWithoutAdopting(target, parent, ourPath, newName, rotateKeys, context, preserveAccess);
                    // adopting rotates keys, so everything is retrieved again after it
                    return context.adoptPending(ourPath)
                            .thenCompose(x -> context.adoptPending(targetPath.get()))
                            .thenCompose(x -> context.getByPath(ourPath))
                            .thenCompose(us -> context.getByPath(ourPath.getParent())
                                    .thenCompose(freshParent -> context.getByPath(targetPath.get())
                                            .thenCompose(freshTarget -> {
                                                if (us.isEmpty() || freshParent.isEmpty() || freshTarget.isEmpty())
                                                    throw new IllegalStateException("Couldn't find " + ourPath + " or where it's moving to after giving them new keys");
                                                return us.get().moveWithoutAdopting(freshTarget.get(), freshParent.get(), ourPath,
                                                        newName, rotateKeys, context, preserveAccess);
                                            })));
                });
    }

    private CompletableFuture<Boolean> moveWithoutAdopting(FileWrapper target,
                                                           FileWrapper parent,
                                                           Path ourPath,
                                                           String newName,
                                                           boolean rotateKeys,
                                                           UserContext context,
                                                           Supplier<CompletableFuture<Boolean>> preserveAccess) {
        ensureUnmodified();

        if (! isLegalName(newName))
            return Futures.errored(new IllegalStateException("Illegal file name: " + newName));
        if (! parent.isWritable())
            return Futures.errored(new IllegalStateException("Cannot move file without write access to parent"));
        if (! target.isDirectory()) {
            return Futures.errored(new IllegalStateException("CopyTo target " + target + " must be a directory"));
        }
        return target.hasChild(newName, context.crypto.hasher, context.network).thenApply(nameClash -> {
            if (nameClash)
                throw new IllegalStateException("Child already exists with name " + newName + " in destination folder.");
            return true;
        }).thenCompose(x -> {
            // ensure we aren't trying to move a folder to a descendant folder, which will result in data loss!
            if (! isDirectory())
                return Futures.of(true);
            return target.isWithin(getLocation(), this, context.crypto.hasher, context.network).thenApply(within -> {
                        if (within)
                            throw new IllegalStateException("You cannot move a folder to a descendant folder");
                        return true;
                    });
        }).thenCompose(x -> {
            Optional<BatId> targetMirrorBatId = target.mirrorBatId()
                    .or(() -> context.signer != null && target.owner().equals(context.signer.publicKeyHash) ?
                            context.mirrorBatId() :
                            Optional.empty());

            NetworkAccess net = context.network;
            String name = getName();
            return (rotateKeys ? Futures.of(true) : context.getPublicFile(ourPath).thenApply(Optional::isPresent))
                    .thenCompose(isPublic -> net.synchronizer.applyComplexUpdate(owner(), signingPair(),
                            // the folders and we may all have changed since we were retrieved, so move what is there now
                            (v, c) -> parent.getUpdated(v, net)
                                    .thenCompose(freshParent -> target.getUpdated(v, net)
                                            .thenCompose(freshTarget -> freshTarget.hasChildWithName(freshTarget.version.mergeAndOverwriteWith(v), newName, context.crypto.hasher, net)
                                            .thenCompose(nameClash -> {
                                                if (nameClash)
                                                    throw new IllegalStateException("Child already exists with name " + newName + " in destination folder.");
                                                return freshParent.getChild(freshParent.version.mergeAndOverwriteWith(v), name, net);
                                            })
                                                    .thenCompose(freshUs -> {
                                                        if (freshUs.isEmpty())
                                                            throw new IllegalStateException("Cannot move " + name + ", it is no longer in its folder");
                                                        return freshUs.get().moveIn(v, c, freshTarget, freshParent, ourPath, newName, isPublic,
                                                                targetMirrorBatId, context, preserveAccess);
                                                    })))))
                    // a link that hides where its items are can only read them in the restricted format
                    .thenCompose(s -> ! mayNeedUpgradeAfterMove(target) ?
                            Futures.of(true) :
                            target.getUpdated(s, net).thenCompose(to ->
                                    // others can't look up the owner's links, but while the old format is written only those make a folder restricted
                                    (CryptreeNode.writePrePathlessLinksFormat() && to.pointer.fileAccess.isRestrictedFormat(to.pointer.capability.rBaseKey) ?
                                            Futures.of(true) :
                                            target.getPath(net).thenCompose(path -> context.isInHiddenLink(PathUtil.get(path))))
                                    .thenCompose(hidden -> ! hidden ?
                                            Futures.of(true) :
                                            // from the folder itself, its path may have changed since target was retrieved
                                            to.withTrieNodeOpt(Optional.empty()).getChild(newName, context.crypto.hasher, net)
                                                    .thenCompose(moved -> moved.get().upgradeToRestrictedFormat(net, context.crypto)))));
        });
    }

    private CompletableFuture<Snapshot> moveIn(Snapshot v,
                                               Committer c,
                                               FileWrapper target,
                                               FileWrapper parent,
                                               Path ourPath,
                                               String newName,
                                               boolean isPublic,
                                               Optional<BatId> targetMirrorBatId,
                                               UserContext context,
                                               Supplier<CompletableFuture<Boolean>> preserveAccess) {
        NetworkAccess net = context.network;
        Hasher hasher = context.crypto.hasher;
        return context.sharedWithCache.getAllDescendantShares(ourPath, v)
                .thenCompose(shared -> {
                    return (isPublic || !owner().equals(target.owner()) ?
                            Futures.of(false) :
                            shared.isEmpty() // fast path
                                    ? Futures.of(true) : preserveAccess.get())
                            .thenCompose(keepAccess -> {
                                boolean differentParentWriter = !target.writer().equals(parent.writer());
                                // a restricted key can't write where we now are, nor give the new folder our full key, so copy instead
                                boolean restricted = isRestrictedKey() || target.isRestrictedKey() || parent.isRestrictedKey();
                                // whoever made a pending node knows its keys, so re-pointing would show them where we now are
                                boolean pending = isPending() || parent.isPending() || target.isPending();
                                boolean repoint = keepAccess && ! differentParentWriter && ! restricted && ! pending;
                                // TODO optimise different parent writer case by correcting owned keys
                                if (repoint) {
                                    // just update parent and child pointers, no need to re-upload, rotate keys etc.
                                    boolean differentWriter = !target.writer().equals(writer());
                                    boolean ourFile = context.signer != null && target.owner().equals(context.signer.publicKeyHash);
                                    RelativeCapability newParentLink = new RelativeCapability(differentWriter ?
                                            Optional.of(target.writer()) :
                                            Optional.empty(),
                                            target.getLocation().getMapKey(), target.writableFilePointer().bat, target.getParentKey(), Optional.empty());
                                    boolean renamed = ! newName.equals(getName());
                                    CryptreeNode newMetadata = renamed ?
                                            pointer.fileAccess.withParentLinkAndProperties(pointer.capability.rBaseKey, newParentLink, pointer.getProperties().withName(newName)) :
                                            pointer.fileAccess.withParentLink(pointer.capability.rBaseKey, newParentLink);
                                    RelativeCapability ourNewcap = target.writableFilePointer().relativise(pointer.capability);
                                    return IpfsTransaction.call(owner(),
                                            tid -> target.getPath(net).thenCompose(newPath -> v.withWriter(owner(), target.writer(), net)
                                                    .thenCompose(w -> net.uploadChunk(w, c, newMetadata, owner(), pointer.capability.getMapKey(), signingPair(), tid))
                                                    .thenCompose(v2 -> target.pointer.fileAccess.addChildrenAndCommit(v2, c,
                                                            Arrays.asList(new NamedRelativeCapability(newName, ourNewcap, Optional.of(isDirectory()), Optional.of(getFileProperties().mimeType), Optional.of(getFileProperties().created))),
                                                            target.writableFilePointer(), target.signingPair(), targetMirrorBatId, net, context.crypto))
                                                    // adding to the target changed the listing if it is also the parent's
                                                    .thenCompose(v3 -> parent.getUpdated(v3, net)
                                                            .thenCompose(freshParent -> freshParent.pointer.fileAccess
                                                                    .removeChildren(v3, c, Arrays.asList(linkInParent()), freshParent.writableFilePointer(),
                                                                            freshParent.entryWriter, net, context.crypto.random, hasher)))
                                                    .thenCompose(v4 -> !ourFile || shared.isEmpty() ? Futures.of(v4) :
                                                            moveSharedWith(v4, c, ourPath, newPath, newName, shared, context))),
                                            net.dhtClient);

                                }
                                boolean rootInParentSpace = linkPointer.orElse(pointer).capability.writer.equals(parent.writer());
                                if (keepAccess && rootInParentSpace && ! restricted && ! pending)
                                    return moveAcrossWritingSpaces(v, c, target, parent, ourPath, newName, shared,
                                            targetMirrorBatId, context);
                                if (! keepAccess && owner().equals(target.owner()) && ! restricted && ! pending)
                                    return moveRotatingKeys(v, c, target, parent, ourPath, newName, targetMirrorBatId, context);
                                return v.withWriter(owner(), target.writer(), net)
                                        .thenCompose(both -> target.getUpdated(both, net)
                                                .thenCompose(freshTarget -> copyToUnlinked(freshTarget, newName, this.props.thumbnail,
                                                        targetMirrorBatId, net, context.crypto, both, c)
                                                        .thenCompose(p -> addCopiedChild(p, freshTarget, c, net, context.crypto))))
                                        .thenCompose(v2 -> v2.withWriter(owner(), parent.writer(), net)
                                                .thenCompose(v3 -> parent.getUpdated(v3, net)
                                                        .thenCompose(freshParent -> freshParent.pointer.fileAccess
                                                                .removeChildren(v3, c, Arrays.asList(linkInParent()), freshParent.writableFilePointer(),
                                                                        freshParent.entryWriter, net, context.crypto.random, hasher)))
                                                .thenCompose(v4 -> IpfsTransaction.call(owner(),
                                                                tid -> FileWrapper.deleteAllChunks(
                                                                        isLink() ?
                                                                                (WritableAbsoluteCapability) getLinkPointer().capability :
                                                                                writableFilePointer(),
                                                                        parent.signingPair(), tid, hasher, net, v4, c), net.dhtClient)
                                                        .thenCompose(v5 -> context.isSecretLink() ? Futures.of(v5) :
                                                                context.sharedWithCache.clearSharedWith(ourPath, v5, c, net)))
                                        );
                            });
                });
    }

    /** Move the subtree's champ entries from its parent's writing space to the target's. Every block is kept, so
     *  nothing is re-encrypted or uploaded again, and writing spaces nested in it only change their parent link and
     *  owner. Caps to it now name the target's writer, so its shares and links are sent again.
     */
    private CompletableFuture<Snapshot> moveAcrossWritingSpaces(Snapshot v,
                                                                Committer c,
                                                                FileWrapper target,
                                                                FileWrapper parent,
                                                                Path ourPath,
                                                                String newName,
                                                                Map<Path, SharedWithState> shared,
                                                                Optional<BatId> targetMirrorBatId,
                                                                UserContext context) {
        NetworkAccess net = context.network;
        Hasher hasher = context.crypto.hasher;
        PublicKeyHash owner = owner();
        RetrievedCapability root = linkPointer.orElse(pointer);
        WritableAbsoluteCapability rootCap = (WritableAbsoluteCapability) root.capability;
        SigningPrivateKeyAndPublicHash from = parent.signingPair();
        SigningPrivateKeyAndPublicHash to = target.signingPair();
        WritableAbsoluteCapability movedCap = rootCap.withSigner(to.publicKeyHash);
        String oldName = getName();
        boolean renamed = ! newName.equals(oldName);
        boolean ourFile = context.signer != null && owner.equals(context.signer.publicKeyHash);
        RelativeCapability newParentLink = new RelativeCapability(Optional.empty(),
                target.getLocation().getMapKey(), target.writableFilePointer().bat, target.getParentKey(), Optional.empty());
        CryptreeNode newRoot = renamed ?
                root.fileAccess.withParentLinkAndProperties(root.capability.rBaseKey, newParentLink, root.getProperties().withName(newName)) :
                root.fileAccess.withParentLink(root.capability.rBaseKey, newParentLink);
        MovedSubtree moved = new MovedSubtree(parent.pointer.capability);
        return IpfsTransaction.call(owner, tid -> target.getPath(net).thenCompose(newPath -> v.withWriter(owner, from.publicKeyHash, net)
                .thenCompose(v1 -> v1.withWriter(owner, to.publicKeyHash, net))
                .thenCompose(v1 -> net.uploadChunkOverwriting(v1, c, newRoot, owner, rootCap.getMapKey(), to, tid))
                .thenCompose(v2 -> copyAllChunks(false, rootCap, to, tid, hasher, net, moved, v2, c))
                // before the reparenting below, which rewrites the link target from what is stored
                .thenCompose(v3 -> ! isLink() || ! renamed ? Futures.of(v3) :
                        v3.withWriter(owner, writer(), net)
                                .thenCompose(v4 -> pointer.fileAccess.updateProperties(v4, c, writableFilePointer(),
                                        Optional.of(signingPair()), pointer.getProperties().withName(newName), net)))
                .thenCompose(v5 -> context.reparentNestedWritingSpaces(moved.nestedWritingSpaces, owner, from, to, tid, v5, c))
                .thenCompose(v6 -> target.pointer.fileAccess.addChildrenAndCommit(v6, c,
                        Arrays.asList(new NamedRelativeCapability(newName, target.writableFilePointer().relativise(movedCap),
                                Optional.of(isDirectory()), Optional.of(getFileProperties().mimeType), Optional.of(getFileProperties().created))),
                        target.writableFilePointer(), to, targetMirrorBatId, net, context.crypto))
                .thenCompose(v7 -> parent.pointer.fileAccess.removeChildren(v7, c, Arrays.asList(new NamedAbsoluteCapability(oldName, rootCap)),
                        parent.writableFilePointer(), parent.entryWriter, net, context.crypto.random, hasher))
                .thenCompose(v8 -> net.deleteAllChunksIfPresent(v8, c, owner, from, moved.moved, moved.movedValues, tid))
                .thenCompose(v9 -> ! ourFile || shared.isEmpty() ? Futures.of(v9) :
                        moveSharedWith(v9, c, ourPath, newPath, newName, shared, context)
                                .thenCompose(v10 -> context.reSendAllSharesAndLinksRecursive(
                                        PathUtil.getUntrimmed(newPath).resolve(newName), v10, c)))),
                net.dhtClient);
    }

    /** Move without keeping existing access: the subtree is rotated into the target as a revocation would rotate it
     *  in place. Every cryptree node is written again under new keys, but file data keeps its blocks and data keys,
     *  which are marked dirty. Writing spaces nested in it get new signers owned by the target's writer.
     */
    private CompletableFuture<Snapshot> moveRotatingKeys(Snapshot v,
                                                         Committer c,
                                                         FileWrapper target,
                                                         FileWrapper parent,
                                                         Path ourPath,
                                                         String newName,
                                                         Optional<BatId> targetMirrorBatId,
                                                         UserContext context) {
        NetworkAccess net = context.network;
        Crypto crypto = context.crypto;
        PublicKeyHash owner = owner();
        SigningPrivateKeyAndPublicHash to = target.signingPair();
        CryptreeNode.CapAndSigner us = new CryptreeNode.CapAndSigner(writableFilePointer(), signingPair());
        CryptreeNode.CapAndSigner newUs = new CryptreeNode.CapAndSigner(new WritableAbsoluteCapability(owner,
                to.publicKeyHash, crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH),
                Optional.of(Bat.random(crypto.random)), SymmetricKey.random(), SymmetricKey.random()), to);
        CryptreeNode.CapAndSigner oldParent = new CryptreeNode.CapAndSigner(parent.writableFilePointer(), parent.signingPair());
        CryptreeNode.CapAndSigner newParent = new CryptreeNode.CapAndSigner(target.writableFilePointer(), to);
        RelativeCapability toTarget = new RelativeCapability(Optional.empty(), target.getLocation().getMapKey(),
                target.writableFilePointer().bat, target.getParentKey(), Optional.empty());
        NamedAbsoluteCapability inParent = linkInParent();
        return v.withWriter(owner, parent.writer(), net)
                .thenCompose(v1 -> v1.withWriter(owner, writer(), net))
                .thenCompose(v1 -> v1.withWriter(owner, to.publicKeyHash, net))
                .thenCompose(v1 -> pointer.fileAccess.rotateAllKeys(true, us, newUs, oldParent, newParent,
                        Optional.of(toTarget), Optional.empty(), targetMirrorBatId, true, new HashMap<>(), net, crypto, v1, c))
                .thenCompose(rotated -> (newName.equals(getName()) ?
                        Futures.of(rotated.left) :
                        net.getMetadata(rotated.left.get(to.publicKeyHash), rotated.right)
                                .thenCompose(node -> node.get().updateProperties(rotated.left, c, rotated.right, Optional.of(to),
                                        node.get().getProperties(node.get().getParentKey(rotated.right.rBaseKey)).withName(newName), net)))
                        .thenCompose(v2 -> target.pointer.fileAccess.addChildrenAndCommit(v2, c,
                                Arrays.asList(new NamedRelativeCapability(newName, target.writableFilePointer().relativise(rotated.right),
                                        Optional.of(isDirectory()), Optional.of(getFileProperties().mimeType), Optional.of(getFileProperties().created))),
                                target.writableFilePointer(), to, targetMirrorBatId, net, crypto)))
                .thenCompose(v3 -> parent.pointer.fileAccess.removeChildren(v3, c, Arrays.asList(inParent),
                        parent.writableFilePointer(), parent.entryWriter, net, crypto.random, crypto.hasher))
                .thenCompose(v4 -> IpfsTransaction.call(owner,
                        tid -> deleteAllChunks((WritableAbsoluteCapability) inParent.cap, parent.signingPair(), tid, crypto.hasher, net, v4, c),
                        net.dhtClient))
                .thenCompose(v5 -> context.isSecretLink() ? Futures.of(v5) :
                        context.sharedWithCache.clearSharedWith(ourPath, v5, c, net));
    }

    private CompletableFuture<Snapshot> moveSharedWith(Snapshot v,
                                                       Committer c,
                                                       Path ourPath,
                                                       String newPath,
                                                       String newName,
                                                       Map<Path, SharedWithState> shared,
                                                       UserContext context) {
        NetworkAccess net = context.network;
        Path newParent = PathUtil.getUntrimmed(newPath);
        return context.sharedWithCache.clearSharedWith(ourPath, v, c, net)
                // each key is a folder of shares, and is given here as a path in that folder
                .thenCompose(v2 -> context.sharedWithCache.addAllSharedWith(shared.entrySet().stream()
                        .collect(Collectors.toMap(e -> newParent.resolve(ourPath.getParent().relativize(e.getKey())).resolve(getName()),
                                e -> SharedWithCache.withMovedMembers(e.getValue(), ourPath, newParent.resolve(newName)))), v2, c, net))
                .thenCompose(v2 -> context.sharedWithCache.moveMembersOutside(shared, ourPath, newParent.resolve(newName), v2, c, net))
                .thenCompose(v3 -> newName.equals(getName()) ? Futures.of(v3) :
                        context.sharedWithCache.rename(newParent.resolve(getName()), newParent.resolve(newName), v3, c, net));
    }


@JsMethod
public CompletableFuture<Boolean> copyTo(FileWrapper target, UserContext context) {
    ensureUnmodified();
    NetworkAccess network = context.network;
    Crypto crypto = context.crypto;
    if (! target.isDirectory()) {
        return Futures.errored(new IllegalStateException("CopyTo target " + target + " must be a directory"));
    }

    Optional<BatId> targetMirrorBatId = target.mirrorBatId()
            .or(() -> context.signer != null && target.owner().equals(context.signer.publicKeyHash) ?
                    context.mirrorBatId() :
                    Optional.empty());
    return context.network.synchronizer.applyComplexUpdate(target.owner(), target.signingPair(),
                    (version, committer) -> version.withWriter(owner(), writer(), network)
                            .thenCompose(both -> copyTo(target, this.props.thumbnail, targetMirrorBatId, network, crypto, both, committer)))
            .thenApply(newAccess -> true);
    }

    public CompletableFuture<Optional<HashTree>> getHash(NetworkAccess network, Hasher hasher) {
        long size = getSize();
        Optional<HashBranch> hash = getFileProperties().treeHash;
        if (hash.isEmpty())
            return Futures.of(Optional.empty());
        int chunkSize = getFileProperties().dataChunkSize();
        if (size < 1024L * chunkSize)
            return Futures.of(hash.map(t -> new HashTree(t.rootHash, t
                    .level1.stream().collect(Collectors.toList()),
                    t.level2.stream().collect(Collectors.toList()),
                    t.level3.stream().collect(Collectors.toList()), chunkSize)));
        long nBranches = (size + 1024L * chunkSize - 1) / (1024L * chunkSize);
        return Futures.combineAllInOrder(LongStream.range(0, nBranches).mapToObj(b -> {
            WritableAbsoluteCapability cap = writableFilePointer();
            return FileProperties.calculateMapKey(getFileProperties().streamSecret.get(),
                    cap.getMapKey(), cap.bat, b * 1024 * chunkSize, chunkSize, hasher).thenCompose(loc -> {
                WritableAbsoluteCapability chunkCap = cap.withMapKey(loc.left, loc.right);
                return network.getMetadata(version.get(writer()), chunkCap)
                        .thenApply(meta -> meta.get().getProperties(chunkCap.rBaseKey).treeHash.get());
            });
        }).collect(Collectors.toList()))
                .thenApply(branches -> Optional.of(HashTree.fromBranches(branches).withChunkSize(chunkSize)));
    }

    private CompletableFuture<Snapshot> copyTo(FileWrapper target,
                                              Optional<Thumbnail> existingThumbnail,
                                              Optional<BatId> targetMirrorBat,
                                              NetworkAccess network,
                                              Crypto crypto,
                                              Snapshot version,
                                              Committer committer) {
        if (! target.isDirectory()) {
            return Futures.errored(new IllegalStateException("CopyTo target " + target + " must be a directory"));
        }
        return target.getUpdated(version, network)
                .thenCompose(freshTarget -> pickUniqueCopyName(freshTarget, version, crypto.hasher, network)
                        .thenCompose(uniqueName -> copyToUnlinked(freshTarget, uniqueName, existingThumbnail,
                                targetMirrorBat, network, crypto, version, committer)
                                .thenCompose(p -> addCopiedChild(p, freshTarget, committer, network, crypto))));
    }

    private static CompletableFuture<Snapshot> addCopiedChild(Pair<Snapshot, Optional<NamedRelativeCapability>> copied,
                                                              FileWrapper target,
                                                              Committer committer,
                                                              NetworkAccess network,
                                                              Crypto crypto) {
        return copied.right.isEmpty() ?
                Futures.of(copied.left) :
                target.getUpdated(copied.left, network)
                        .thenCompose(latest -> latest.addChildPointers(copied.left, committer,
                                Arrays.asList(copied.right.get()), network, crypto));
    }

    /** Copy this file or dir into target under a name that is known not to already be present there.
     *
     * @return the new version, along with the child link that the caller must add to target
     */
    private CompletableFuture<Pair<Snapshot, Optional<NamedRelativeCapability>>> copyToUnlinked(FileWrapper target,
                                                                                                String newName,
                                                                                                Optional<Thumbnail> existingThumbnail,
                                                                                                Optional<BatId> targetMirrorBat,
                                                                                                NetworkAccess network,
                                                                                                Crypto crypto,
                                                                                                Snapshot version,
                                                                                                Committer committer) {
        if (isDirectory()) {
            byte[] newMapKey = crypto.random.randomBytes(32);
            Optional<Bat> newBat = Optional.of(Bat.random(crypto.random));
            SymmetricKey newBaseR = SymmetricKey.random();
            SymmetricKey newBaseW = SymmetricKey.random();
            WritableAbsoluteCapability newCap = ((WritableAbsoluteCapability) target.getPointer().capability)
                    .withMapKey(newMapKey, newBat)
                    .withBaseKey(newBaseR)
                    .withBaseWriteKey(newBaseW);
            return withVersion(this.version.mergeAndOverwriteWith(version))
                    .getChildren(version, crypto.hasher, network, false)
                    .thenCompose(children -> target.getPointer().fileAccess.mkdirWithoutLink(
                                    target.version.mergeAndOverwriteWith(version), committer, newName, network,
                                    target.writableFilePointer(), target.getChildsEntryWriter(),
                                    Optional.of(newBaseR), Optional.of(newBaseW), Optional.of(newMapKey), newBat,
                                    getFileProperties().isHidden, target.mirrorBatId().or(() -> targetMirrorBat), crypto)
                            .thenCompose(p -> network.getFile(p.left, newCap, target.getChildsEntryWriter(), target.ownername)
                                    .thenCompose(newTargetOpt -> copyChildren(new ArrayList<>(children), newTargetOpt.get(),
                                            targetMirrorBat, network, crypto, p.left, committer))
                                    .thenApply(s -> new Pair<>(s, Optional.of(p.right)))));
        }
        return version.withWriter(owner(), writer(), network)
                .thenCompose(withSource -> withSource.withWriter(target.owner(), target.writer(), network))
                .thenCompose(snapshot -> getInputStream(snapshot.get(writer()), network, crypto, x -> {})
                        .thenCompose(stream -> getHash(network, crypto.hasher)
                                .thenCompose(hashTree -> target.uploadNewFile(snapshot, committer, newName, stream,
                                        existingThumbnail, false, 0, getSize(), hashTree,
                                        Optional.of(getFileProperties().modified),
                                        Optional.empty(), Optional.empty(), Optional.empty(), network, crypto,
                                        () -> false, x -> {}, crypto.random.randomBytes(32), Optional.empty(),
                                        Optional.of(Bat.random(crypto.random)),
                                        target.mirrorBatId().or(() -> targetMirrorBat)))));
    }

    /** Copy children into a newly created, empty directory. Their names are unique within it already, so no name
     *  lookups in the target are needed, and their links are added in batches rather than one at a time.
     */
    private static CompletableFuture<Snapshot> copyChildren(List<FileWrapper> children,
                                                            FileWrapper newTarget,
                                                            Optional<BatId> targetMirrorBat,
                                                            NetworkAccess network,
                                                            Crypto crypto,
                                                            Snapshot version,
                                                            Committer committer) {
        int batchSize = Math.max(1, CryptreeNode.getMaxChildLinksPerBlob());
        // in name order, so each batch into a directory tree touches only the nodes its names sort into
        children.sort(Comparator.comparing(FileWrapper::getName));
        List<List<FileWrapper>> batches = new ArrayList<>();
        for (int i = 0; i < children.size(); i += batchSize)
            batches.add(children.subList(i, Math.min(children.size(), i + batchSize)));
        return Futures.reduceAll(batches, new Pair<>(version, newTarget),
                        (p, batch) -> copyBatch(batch, p.right, targetMirrorBat, network, crypto, p.left, committer)
                                .thenCompose(s -> p.right.getUpdated(s, network)
                                        .thenApply(updated -> new Pair<>(s, updated))),
                        (a, b) -> b)
                .thenApply(p -> p.left);
    }

    /** Copy a batch of children, adding all their links to the target in a single update.
     */
    private static CompletableFuture<Snapshot> copyBatch(List<FileWrapper> batch,
                                                         FileWrapper newTarget,
                                                         Optional<BatId> targetMirrorBat,
                                                         NetworkAccess network,
                                                         Crypto crypto,
                                                         Snapshot version,
                                                         Committer committer) {
        List<NamedRelativeCapability> links = new ArrayList<>();
        return Futures.reduceAll(batch, version,
                        (s, child) -> child.copyToUnlinked(newTarget, child.getName(),
                                        child.getFileProperties().thumbnail, targetMirrorBat, network, crypto, s, committer)
                                .thenApply(p -> {
                                    p.right.ifPresent(links::add);
                                    return p.left;
                                }),
                        (a, b) -> b)
                .thenCompose(s -> links.isEmpty() ?
                        Futures.of(s) :
                        newTarget.addChildPointers(s, committer, links, network, crypto));
    }


    private CompletableFuture<String> pickUniqueCopyName(FileWrapper target,
                                                         Snapshot version,
                                                         Hasher hasher,
                                                         NetworkAccess network) {
        String originalName = getFileProperties().name;
        int dot = originalName.lastIndexOf('.');
        String base;
        String ext;
        if (dot > 0 && dot < originalName.length() - 1) {
            base = originalName.substring(0, dot);
            ext = originalName.substring(dot);
        } else {
            base = originalName;
            ext = "";
        }
        return pickUniqueCopyName(target, version, hasher, network, base, ext, 0);
    }

    private CompletableFuture<String> pickUniqueCopyName(FileWrapper target,
                                                         Snapshot version,
                                                         Hasher hasher,
                                                         NetworkAccess network,
                                                         String base,
                                                         String ext,
                                                         int n) {
        String candidate;
        if (n == 0) {
            candidate = base + ext;
        } else if (n == 1) {
            candidate = base + " (copy)" + ext;
        } else {
            candidate = base + " (copy " + n + ")" + ext;
        }
        return target.hasChildWithName(version, candidate, hasher, network)
                .thenCompose(exists -> exists ?
                        pickUniqueCopyName(target, version, hasher, network, base, ext, n + 1) :
                        Futures.of(candidate));
    }

    @JsMethod
    public CompletableFuture<Boolean> hasChild(String fileName, Hasher hasher, NetworkAccess network) {
        if (!isLegalName(fileName)) {
            return Futures.errored(new IllegalArgumentException("Illegal file/directory name: " + fileName));
        }
        return this.hasChildWithName(version, fileName, hasher, network);
    }

    public CompletableFuture<Boolean> hasChildren(NetworkAccess network) {
        return hasChildren(version, network);
    }

    public CompletableFuture<Boolean> hasChildren(Snapshot version,
                                                  NetworkAccess network) {
        if (capTrie.isPresent())
            return Futures.of(capTrie.get().isEmpty());
        return pointer.fileAccess.getAllChildrenCapabilities(version, pointer.capability, network.hasher, network)
                .thenApply(caps -> !caps.isEmpty());
    }

    /** The result of moving a subtree to a new signing key: the source locations that were moved,
     *  along with their values in the source CHAMP, and the roots of any nested writing spaces,
     *  which are left untouched and must be re-parented onto the new signing key by the caller.
     */
    public static class MovedSubtree {
        public final List<Pair<byte[], Optional<Bat>>> moved = new ArrayList<>();
        public final Map<ByteArrayWrapper, MaybeMultihash> movedValues = new HashMap<>();
        public final List<AbsoluteCapability> nestedWritingSpaces = new ArrayList<>();
        // the directory, or link, in the moved subtree whose child each nested writing space is
        public final List<AbsoluteCapability> nestedHolders = new ArrayList<>();
        // a next chunk or child link can lead back to a node already reached
        private final Set<Location> visited = new HashSet<>();
        private final Optional<AbsoluteCapability> parent;

        public MovedSubtree() {
            this.parent = Optional.empty();
        }

        public MovedSubtree(AbsoluteCapability parent) {
            this.parent = Optional.of(parent);
        }

        private boolean firstVisit(AbsoluteCapability cap) {
            parent.ifPresent(p -> CryptreeNode.checkBelow(p, cap));
            return CryptreeNode.firstVisit(visited, cap);
        }

        private void record(AbsoluteCapability cap, CryptreeNode chunk) {
            moved.add(new Pair<>(cap.getMapKey(), cap.bat));
            MaybeMultihash existing = chunk.committedHash();
            if (existing.isPresent())
                movedValues.put(new ByteArrayWrapper(cap.getMapKey()), existing);
        }
    }

    /** Find the writing spaces nested in a directory's subtree, and the directory or link holding each one's cap,
     *  without stopping at them or reading any file's chunks.
     */
    public static CompletableFuture<MovedSubtree> findNestedWritingSpaces(AbsoluteCapability dirCap,
                                                                         NetworkAccess network,
                                                                         MovedSubtree res,
                                                                         Snapshot initialVersion) {
        return findNestedWritingSpaces(dirCap, network, res, found -> false, initialVersion);
    }

    // how many nodes a search looks up at once: a few full bulk requests
    private static final int SEARCH_BATCH_SIZE = 4 * ContentAddressedStorage.MAX_CHAMP_GETS;

    /** The same, stopping once those found are enough */
    public static CompletableFuture<MovedSubtree> findNestedWritingSpaces(AbsoluteCapability dirCap,
                                                                         NetworkAccess network,
                                                                         MovedSubtree res,
                                                                         Predicate<MovedSubtree> enough,
                                                                         Snapshot initialVersion) {
        if (enough.test(res))
            return Futures.of(res);
        return initialVersion.withWriter(dirCap.owner, dirCap.writer, network)
                .thenCompose(version -> findNestedWritingSpaces(Collections.singletonList(dirCap), network, res, enough, version));
    }

    /** Files are looked up too, as a link to one that is a writing space of its own is listed in its directory just as
     *  a file is.
     *
     * @param nodes nodes of one writing space
     */
    private static CompletableFuture<MovedSubtree> findNestedWritingSpaces(List<AbsoluteCapability> nodes,
                                                                          NetworkAccess network,
                                                                          MovedSubtree res,
                                                                          Predicate<MovedSubtree> enough,
                                                                          Snapshot version) {
        List<AbsoluteCapability> unvisited = nodes.stream()
                .filter(res::firstVisit)
                .collect(Collectors.toList());
        List<List<AbsoluteCapability>> batches = new ArrayList<>();
        for (int i = 0; i < unvisited.size(); i += SEARCH_BATCH_SIZE)
            batches.add(unvisited.subList(i, Math.min(i + SEARCH_BATCH_SIZE, unvisited.size())));
        return Futures.reduceAll(batches, res, (r, batch) -> enough.test(r) ?
                        Futures.of(r) :
                        network.retrieveMetadataInWriter(batch, version)
                                .thenCompose(found -> Futures.combineAllInOrder(found.stream()
                                        .filter(n -> n.fileAccess.isDirectory())
                                        .map(dir -> searchDirectory(dir, network, r, version))
                                        .collect(Collectors.toList())))
                                .thenCompose(next -> findNestedWritingSpaces(next.stream()
                                        .flatMap(List::stream)
                                        .collect(Collectors.toList()), network, r, enough, version)),
                (a, b) -> b);
    }

    /** Note the writing spaces that are children in this chunk of a directory.
     *
     * @return where to search next: its other children and the directory's next chunk
     */
    private static CompletableFuture<List<AbsoluteCapability>> searchDirectory(RetrievedCapability dir,
                                                                              NetworkAccess network,
                                                                              MovedSubtree res,
                                                                              Snapshot version) {
        AbsoluteCapability dirCap = dir.capability;
        return dir.fileAccess.getDirectChildrenCapabilities(dirCap, version, network)
                .thenCompose(children -> dir.fileAccess.getNextChunkLocation(dirCap.rBaseKey, Optional.empty(),
                                dirCap.getMapKey(), dirCap.bat, network.hasher)
                        .thenApply(nextChunk -> {
                            List<AbsoluteCapability> next = new ArrayList<>();
                            synchronized (res) {
                                for (NamedAbsoluteCapability child : children) {
                                    if (child.cap.writer.equals(dirCap.writer))
                                        next.add(child.cap);
                                    else {
                                        res.nestedWritingSpaces.add(child.cap);
                                        res.nestedHolders.add(dirCap);
                                    }
                                }
                            }
                            next.add(dirCap.withMapKey(nextChunk.left, nextChunk.right));
                            return next;
                        }));
    }

    /** This copies all the cryptree nodes from one signing key to another for a file or subtree.
     *  The traversal stops at a nested writing space, whose blocks belong to a different signing
     *  key and must not be moved.
     *
     * @param includeFirst
     * @param currentCap
     * @param targetSigner
     * @param network
     * @return
     */
    public static CompletableFuture<Snapshot> copyAllChunks(boolean includeFirst,
                                                            AbsoluteCapability currentCap,
                                                            SigningPrivateKeyAndPublicHash targetSigner,
                                                            TransactionId tid,
                                                            Hasher hasher,
                                                            NetworkAccess network,
                                                            MovedSubtree res,
                                                            Snapshot initialVersion,
                                                            Committer committer) {

        return initialVersion.withWriter(currentCap.owner, currentCap.writer, network)
                .thenCompose(version -> network.getMetadata(version.get(currentCap.writer), currentCap)
                        .thenCompose(mOpt -> {
                            if (! mOpt.isPresent()) {
                                return CompletableFuture.completedFuture(version);
                            }
                            return copyAllChunks(includeFirst, currentCap, mOpt.get(), targetSigner, tid, hasher,
                                    network, res, version, committer);
                        }));
    }

    private static CompletableFuture<Snapshot> copyAllChunks(boolean includeFirst,
                                                             AbsoluteCapability currentCap,
                                                             CryptreeNode chunk,
                                                             SigningPrivateKeyAndPublicHash targetSigner,
                                                             TransactionId tid,
                                                             Hasher hasher,
                                                             NetworkAccess network,
                                                             MovedSubtree res,
                                                             Snapshot version,
                                                             Committer committer) {
        if (! res.firstVisit(currentCap))
            return Futures.of(version);
        FileProperties props = chunk.getProperties(chunk.getParentKey(currentCap.rBaseKey));
        Optional<byte[]> streamSecret = props.streamSecret;
        boolean normalFile = ! chunk.isDirectory() && streamSecret.isPresent() && props.hasSupportedChunkSize();
        res.record(currentCap, chunk);
        return (includeFirst ?
                network.addPreexistingChunk(chunk, currentCap.owner, currentCap.getMapKey(),
                        targetSigner, tid, version, committer) :
                CompletableFuture.completedFuture(version))
                .thenCompose(updated -> {
                    if (normalFile) {
                        // the chunk count tells us the locations, so there is no need to probe for them
                        if (props.chunkCount() <= 1)
                            return CompletableFuture.completedFuture(updated);
                        return getAllChunkLocations(currentCap.getMapKey(), currentCap.bat, streamSecret.get(),
                                props.chunkCount(), hasher)
                                .thenCompose(labels -> copyChunks(labels.subList(1, labels.size()), currentCap,
                                        targetSigner, tid, network, res, updated, committer));
                    }
                    return chunk.getNextChunkLocation(currentCap.rBaseKey,
                            streamSecret, currentCap.getMapKey(), currentCap.bat, hasher)
                            .thenCompose(nextChunkMapKeyAndBat ->
                                    copyAllChunks(true, currentCap.withMapKey(nextChunkMapKeyAndBat.left, nextChunkMapKeyAndBat.right),
                                            targetSigner, tid, hasher, network, res, updated, committer));
                })
                .thenCompose(updatedVersion -> {
                    if (! chunk.isDirectory())
                        return CompletableFuture.completedFuture(updatedVersion);
                    return chunk.getDirectChildrenCapabilities(currentCap, updatedVersion, network)
                            .thenCompose(childCaps -> {
                                List<AbsoluteCapability> sameSpace = new ArrayList<>();
                                for (NamedAbsoluteCapability child : childCaps) {
                                    if (child.cap.writer.equals(currentCap.writer))
                                        sameSpace.add(child.cap);
                                    else
                                        res.nestedWritingSpaces.add(child.cap);
                                }
                                return network.retrieveAllMetadata(sameSpace, updatedVersion)
                                        .thenCompose(retrieved -> Futures.reduceAll(retrieved.left,
                                                updatedVersion,
                                                (v, child) -> copyAllChunks(true, child.capability, child.fileAccess,
                                                        targetSigner, tid, hasher, network, res, v, committer),
                                                (x, y) -> y));
                            });
                });
    }

    public static CompletableFuture<Snapshot> deleteAllChunks(WritableAbsoluteCapability currentCap,
                                                              SigningPrivateKeyAndPublicHash signer,
                                                              TransactionId tid,
                                                              Hasher hasher,
                                                              NetworkAccess network,
                                                              Snapshot version,
                                                              Committer committer) {
        return deleteAllChunks(currentCap, signer, true, tid, hasher, network, version, committer);
    }

    /** @param removeSigningKeys whether a writing space found in this subtree is going away with it.
     *                           A rotation that keeps the existing signers rewrites their contents in
     *                           place, so the old chunks go but the writing spaces themselves stay.
     */
    public static CompletableFuture<Snapshot> deleteAllChunks(WritableAbsoluteCapability currentCap,
                                                              SigningPrivateKeyAndPublicHash signer,
                                                              boolean removeSigningKeys,
                                                              TransactionId tid,
                                                              Hasher hasher,
                                                              NetworkAccess network,
                                                              Snapshot version,
                                                              Committer committer) {
        return deleteAllChunks(currentCap, signer, removeSigningKeys, new SubtreeReads(hasher, network), tid, hasher,
                network, version, committer);
    }

    /** The nodes and child listings of a subtree being deleted, each listing fetched as soon as its parent's arrives.
     *  The deletes are sequential and bottom up, so without this the reads wait for every directory in turn
     *  rather than once per level of the tree. A node is only deleted after it has been read, so reads
     *  made against an earlier version see what a later one would.
     */
    private static class SubtreeReads {
        private final Map<ByteArrayWrapper, CryptreeNode> nodes = new ConcurrentHashMap<>();
        private final Map<ByteArrayWrapper, CompletableFuture<Pair<Set<NamedAbsoluteCapability>, List<RetrievedCapability>>>> children = new ConcurrentHashMap<>();
        // a child link can lead back up to a directory whose deletion is waiting on its children
        private final Set<Location> visited = new HashSet<>();
        private final Hasher hasher;
        private final NetworkAccess network;

        SubtreeReads(Hasher hasher, NetworkAccess network) {
            this.hasher = hasher;
            this.network = network;
        }

        boolean firstVisit(AbsoluteCapability cap) {
            return CryptreeNode.firstVisit(visited, cap);
        }

        CompletableFuture<Optional<CryptreeNode>> node(AbsoluteCapability cap, Snapshot current) {
            CryptreeNode known = nodes.remove(new ByteArrayWrapper(cap.getMapKey()));
            if (known != null)
                return Futures.of(Optional.of(known));
            return network.getMetadata(current.get(cap.writer), cap);
        }

        CompletableFuture<Pair<Set<NamedAbsoluteCapability>, List<RetrievedCapability>>> children(CryptreeNode dir,
                                                                                                 AbsoluteCapability cap,
                                                                                                 Snapshot current) {
            ByteArrayWrapper key = new ByteArrayWrapper(cap.getMapKey());
            CompletableFuture<Pair<Set<NamedAbsoluteCapability>, List<RetrievedCapability>>> existing = children.get(key);
            if (existing != null)
                return existing;
            CompletableFuture<Pair<Set<NamedAbsoluteCapability>, List<RetrievedCapability>>> res = new CompletableFuture<>();
            existing = children.putIfAbsent(key, res);
            if (existing != null)
                return existing;
            Futures.asyncExceptionally(() -> dir.getReadableChildrenCapabilities(current, cap, hasher, network)
                            .thenCompose(caps -> network.retrieveAllMetadata(caps.stream().map(c -> c.cap).collect(Collectors.toList()), current)
                                    .thenApply(retrieved -> new Pair<>(caps, retrieved.left))),
                    Futures::errored)
                    .whenComplete((r, t) -> {
                        if (t != null) {
                            res.completeExceptionally(t);
                            return;
                        }
                        // the nodes go in before the listing is handed out, so the deletes below find them
                        try {
                            for (RetrievedCapability child : r.right) {
                                if (! child.fileAccess.isDirectory())
                                    continue;
                                nodes.put(new ByteArrayWrapper(child.capability.getMapKey()), child.fileAccess);
                                current.withWriter(child.capability.owner, child.capability.writer, network)
                                        .thenAccept(v -> children(child.fileAccess, child.capability, v));
                            }
                        } catch (Throwable e) {
                            LOG.log(Level.FINE, "Couldn't prefetch below a directory being deleted", e);
                        }
                        res.complete(r);
                    });
            return res;
        }
    }

    private static CompletableFuture<Snapshot> deleteAllChunks(WritableAbsoluteCapability currentCap,
                                                               SigningPrivateKeyAndPublicHash signer,
                                                               boolean removeSigningKeys,
                                                               SubtreeReads reads,
                                                               TransactionId tid,
                                                               Hasher hasher,
                                                               NetworkAccess network,
                                                               Snapshot version,
                                                               Committer committer) {
        if (! reads.firstVisit(currentCap))
            return Futures.of(version);
        return version.withWriter(currentCap.owner, currentCap.writer, network)
                .thenCompose(current -> reads.node(currentCap, current)
                        .thenCompose(node -> isLetGo(node, currentCap, network)
                                .thenApply(gone -> gone ? Optional.<CryptreeNode>empty() : node))
                        .thenCompose(mOpt -> {
                            if (! mOpt.isPresent()) {
                                return CompletableFuture.completedFuture(current);
                            }
                            CryptreeNode chunk = mOpt.get();
                            SigningPrivateKeyAndPublicHash ourSigner = chunk
                                    .getSigner(currentCap.rBaseKey, currentCap.wBaseKey.get(), Optional.of(signer));
                            FileProperties props = chunk.getProperties(chunk
                                    .getParentKey(currentCap.rBaseKey));
                            Optional<byte[]> streamSecret = props.streamSecret;

                            boolean normalFile = ! chunk.isDirectory() && streamSecret.isPresent() && props.hasSupportedChunkSize();
                            if (normalFile)
                                return deleteFileChunks(props.streamSecret.get(), props.chunkCount(), currentCap, chunk.committedHash(), ourSigner, tid, hasher, network, current, committer)
                                        .thenCompose(s -> removeSigningKeys ?
                                                removeSigningKey(ourSigner, signer, currentCap.owner, network, s, committer) :
                                                Futures.of(s));
                            if (! chunk.isDirectory())
                                // legacy file without stream secret, or one whose chunk count is unknown
                                return network.deleteChunk(current, committer, chunk, currentCap.owner,
                                                        currentCap.getMapKey(), ourSigner, tid)
                                                .thenCompose(deletedVersion -> chunk.getNextChunkLocation(currentCap.rBaseKey, streamSecret,
                                                                currentCap.getMapKey(), currentCap.bat, hasher)
                                                        .thenCompose(nextChunkMapKeyAndBat ->
                                                                deleteAllChunks(currentCap.withMapKey(nextChunkMapKeyAndBat.left, nextChunkMapKeyAndBat.right), ourSigner, removeSigningKeys, tid, hasher,
                                                                        network, deletedVersion, committer)))
                                        .thenCompose(s -> removeSigningKeys ?
                                                removeSigningKey(ourSigner, signer, currentCap.owner, network, s, committer) :
                                                Futures.of(s));
                            // Directory: bottom-up. Collect children from ALL chunks first so that
                            // descendants are committed before the directory's own CHAMP entries.
                            // Any partial commit then leaves only reachable entries in the CHAMP.
                            return reads.children(chunk, currentCap, current)
                                    .thenCompose(listing -> {
                                        Set<NamedAbsoluteCapability> childCaps = listing.left;
                                        return Futures.of(listing.right)
                                                .thenCompose(retrievedChildren -> {
                                                    Map<ByteArrayWrapper, RetrievedCapability> retrievedMap = new HashMap<>();
                                                    for (RetrievedCapability rc : retrievedChildren)
                                                        retrievedMap.put(new ByteArrayWrapper(rc.capability.getMapKey()), rc);

                                                    List<NamedAbsoluteCapability> otherCaps = new ArrayList<>();
                                                    List<CompletableFuture<List<Pair<byte[], Optional<Bat>>>>> locationFutures = new ArrayList<>();
                                                    Map<ByteArrayWrapper, MaybeMultihash> knownValues = new HashMap<>();

                                                    for (NamedAbsoluteCapability namedCap : childCaps) {
                                                        WritableAbsoluteCapability wcap = (WritableAbsoluteCapability) namedCap.cap;
                                                        RetrievedCapability rc = retrievedMap.get(new ByteArrayWrapper(wcap.getMapKey()));
                                                        if (rc != null) {
                                                            FileProperties childProps = rc.getProperties();
                                                            boolean isNormalFile = !rc.fileAccess.isDirectory() && childProps.streamSecret.isPresent() && childProps.hasSupportedChunkSize();
                                                            SigningPrivateKeyAndPublicHash childSigner = rc.fileAccess.getSigner(wcap.rBaseKey, wcap.wBaseKey.get(), Optional.of(ourSigner));
                                                            if (isNormalFile && childSigner.publicKeyHash.equals(ourSigner.publicKeyHash)) {
                                                                MaybeMultihash hash = rc.fileAccess.committedHash();
                                                                if (hash.isPresent())
                                                                    knownValues.put(new ByteArrayWrapper(wcap.getMapKey()), hash);
                                                                locationFutures.add(getAllChunkLocations(wcap.getMapKey(), wcap.bat, childProps.streamSecret.get(), childProps.chunkCount(), hasher));
                                                                continue;
                                                            }
                                                        }
                                                        otherCaps.add(namedCap);
                                                    }

                                                    // 1. Cross-writer / dir children first
                                                    return Futures.reduceAll(otherCaps, current,
                                                                    (s, cap) -> deleteAllChunks((WritableAbsoluteCapability) cap.cap, ourSigner,
                                                                            removeSigningKeys, reads, tid, hasher, network, s, committer),
                                                                    (x, y) -> y)
                                                            // 2. Same-writer batchable files second
                                                            .thenCompose(v -> Futures.combineAllInOrder(locationFutures)
                                                                    .thenCompose(allLocLists -> {
                                                                        List<Pair<byte[], Optional<Bat>>> allLocs = allLocLists.stream()
                                                                                .flatMap(List::stream)
                                                                                .collect(Collectors.toList());
                                                                        return allLocs.isEmpty() ? Futures.of(v) :
                                                                                network.deleteAllChunksIfPresent(v, committer, currentCap.owner, ourSigner, allLocs, knownValues, tid);
                                                                    }))
                                                            // 3. Own chunk chain last
                                                            .thenCompose(v -> deleteChunkChain(currentCap, ourSigner, chunk, streamSecret, tid, hasher, network, v, committer))
                                                            .thenCompose(v -> chunk.isDirTree(currentCap, network).thenCompose(isTree -> ! isTree ? Futures.of(v) :
                                                                    DirTree.blocker(chunk, currentCap, network)
                                                                            .thenCompose(b -> b.isEmpty() ? Futures.of(v) :
                                                                                    network.deleteAllChunksIfPresent(v, committer, currentCap.owner, ourSigner,
                                                                                            Collections.singletonList(b.get()), tid))));
                                                });
                                    })
                                    .thenCompose(s -> removeSigningKeys ?
                                            removeSigningKey(ourSigner, signer, currentCap.owner, network, s, committer) :
                                            Futures.of(s));
                        }));
    }

    /** Whether the server has let go of the writing space a node is the root of. Anyone who can write to a folder can
     *  make it, by taking a space nested in it out of the keys the folder owns. It then refuses any more writes to the
     *  space and collects its blocks, so there is nothing left to delete.
     */
    private static CompletableFuture<Boolean> isLetGo(Optional<CryptreeNode> root,
                                                      WritableAbsoluteCapability cap,
                                                      NetworkAccess network) {
        return root.flatMap(node -> node.getWriterLink(cap.rBaseKey))
                .map(link -> Futures.asyncExceptionally(
                        () -> network.spaceUsage.getWriterUsage(cap.owner, cap.writer, link.target(cap.wBaseKey.get()).secret)
                                .thenApply(usage -> false),
                        t -> Futures.of(Exceptions.isUnknownWriter(t))))
                .orElseGet(() -> Futures.of(false));
    }

    private static CompletableFuture<Snapshot> deleteChunkChain(WritableAbsoluteCapability currentCap,
                                                                SigningPrivateKeyAndPublicHash ourSigner,
                                                                CryptreeNode chunk,
                                                                Optional<byte[]> streamSecret,
                                                                TransactionId tid,
                                                                Hasher hasher,
                                                                NetworkAccess network,
                                                                Snapshot version,
                                                                Committer committer) {
        return network.deleteChunk(version, committer, chunk, currentCap.owner, currentCap.getMapKey(), ourSigner, tid)
                .thenCompose(v -> chunk.getNextChunkLocation(currentCap.rBaseKey, streamSecret,
                                currentCap.getMapKey(), currentCap.bat, hasher)
                        .thenCompose(next -> {
                            WritableAbsoluteCapability nextCap = currentCap.withMapKey(next.left, next.right);
                            return v.withWriter(nextCap.owner, nextCap.writer, network)
                                    .thenCompose(vs -> network.getMetadata(vs.get(nextCap.writer), nextCap)
                                            .thenCompose(nextChunk -> nextChunk.isPresent() ?
                                                    deleteChunkChain(nextCap, ourSigner, nextChunk.get(), streamSecret, tid, hasher, network, v, committer) :
                                                    Futures.of(v)));
                        }));
    }

    public static CompletableFuture<Snapshot> deleteFileChunks(byte[] streamSecret,
                                                                int nChunks,
                                                                WritableAbsoluteCapability startCap,
                                                                SigningPrivateKeyAndPublicHash ourSigner,
                                                                TransactionId tid,
                                                                Hasher hasher,
                                                                NetworkAccess network,
                                                                Snapshot current,
                                                                Committer c) {
        return deleteFileChunks(streamSecret, nChunks, startCap, MaybeMultihash.empty(), ourSigner, tid, hasher, network, current, c);
    }

    /** @param startValue the champ value of the first chunk, if known, which saves looking it up */
    public static CompletableFuture<Snapshot> deleteFileChunks(byte[] streamSecret,
                                                                int nChunks,
                                                                WritableAbsoluteCapability startCap,
                                                                MaybeMultihash startValue,
                                                                SigningPrivateKeyAndPublicHash ourSigner,
                                                                TransactionId tid,
                                                                Hasher hasher,
                                                                NetworkAccess network,
                                                                Snapshot current,
                                                                Committer c) {
        Map<ByteArrayWrapper, MaybeMultihash> known = startValue.isPresent() ?
                Collections.singletonMap(new ByteArrayWrapper(startCap.getMapKey()), startValue) :
                Collections.emptyMap();
        return getAllChunkLocations(startCap.getMapKey(), startCap.bat, streamSecret, nChunks, hasher)
                .thenCompose(labels -> network.deleteAllChunksIfPresent(current, c, startCap.owner, ourSigner, labels, known, tid));
    }

    private static CompletableFuture<Snapshot> copyChunks(List<Pair<byte[], Optional<Bat>>> labels,
                                                          AbsoluteCapability firstCap,
                                                          SigningPrivateKeyAndPublicHash targetSigner,
                                                          TransactionId tid,
                                                          NetworkAccess network,
                                                          MovedSubtree res,
                                                          Snapshot version,
                                                          Committer committer) {
        List<AbsoluteCapability> caps = labels.stream()
                .map(l -> firstCap.withMapKey(l.left, l.right))
                .collect(Collectors.toList());
        return network.retrieveAllMetadata(caps, version)
                .thenCompose(retrieved -> Futures.reduceAll(retrieved.left, version,
                        (v, c) -> {
                            res.record(c.capability, c.fileAccess);
                            return network.addPreexistingChunk(c.fileAccess, firstCap.owner,
                                    c.capability.getMapKey(), targetSigner, tid, v, committer);
                        },
                        (x, y) -> y));
    }

    private static CompletableFuture<List<Pair<byte[], Optional<Bat>>>> getAllChunkLocations(byte[] first,
                                                                                             Optional<Bat> firstBat,
                                                                                             byte[] streamSecret,
                                                                                             int nChunks,
                                                                                             Hasher h) {
        List<Pair<byte[], Optional<Bat>>> res = new ArrayList<>(nChunks);
        res.add(new Pair<>(first, firstBat));
        return Futures.reduceAll(IntStream.range(1, nChunks).mapToObj(i -> i), res,
                (labels, i) -> FileProperties.calculateNextMapKey(streamSecret,
                                labels.get(labels.size() - 1).left, labels.get(labels.size() - 1).right, h)
                        .thenApply(next -> {
                            labels.add(next);
                            return labels;
                        }),
                (a, b) -> b);
    }

    @JsMethod
    public static CompletableFuture<FileWrapper> deleteChildren(FileWrapper parent,
                                                                Collection<FileWrapper> childrenToDelete,
                                                                Path parentPath,
                                                                UserContext context) {
        NetworkAccess network = context.network;
        Hasher hasher = context.crypto.hasher;
        parent.ensureUnmodified();
        if (! parent.pointer.capability.isWritable())
            return Futures.errored(new IllegalStateException("Cannot delete file without write access to it"));

        parent.setModified();
        network.disableCommits();
        PublicKeyHash owner = parent.owner();
        SigningPrivateKeyAndPublicHash parentSigner = parent.signingPair();
        // Partition children before the lambda so we can look up CHAMP values using the
        // pre-removeChildren snapshot (v2). Plain files sharing the parent's writer can be
        // batch-deleted; directories, links, and cross-writer files are handled per-child.
        Map<Boolean, List<FileWrapper>> partitioned = childrenToDelete.stream()
                .collect(Collectors.partitioningBy(f -> !f.isDirectory() && !f.isLink()
                        && f.getFileProperties() != null
                        && f.getFileProperties().streamSecret.isPresent()
                        && f.getFileProperties().hasSupportedChunkSize()
                        && f.writableFilePointer().writer.equals(parentSigner.publicKeyHash)));
        List<FileWrapper> batchableFiles = partitioned.get(true);
        List<FileWrapper> otherChildren = partitioned.get(false);
        return Futures.asyncExceptionally(() -> network.synchronizer.applyComplexUpdate(owner, parentSigner,
                (version, c) -> (context.isSecretLink() ? Futures.of(version) :
                        deleteSecretLinks(parentPath, childrenToDelete, version, c, context))
                .thenCompose(v1 -> v1.withWriter(owner, parent.writer(), network))
                .thenCompose(v2 -> {
                    // Look up committed CHAMP values for batchable files BEFORE removeChildren
                    // changes the CHAMP root.  retrieveAllMetadata uses the CryptreeCache —
                    // if the directory was recently displayed this costs 0 network calls (cache
                    // hits).  The returned RetrievedCapability objects are proper Java objects
                    // whose committedHash() is guaranteed to return the correct CID, avoiding a
                    // second bulk getChampLookup round-trip inside deleteAllChunksIfPresent.
                    // CIDs from R0 remain valid for CAS at R1/R2 because removeChildren only
                    // updates directory chunk entries, not individual file entries.
                    return network.retrieveAllMetadata(
                                    batchableFiles.stream()
                                            .map(f -> (AbsoluteCapability) f.writableFilePointer())
                                            .collect(Collectors.toList()), v2)
                            .thenCompose(retrieved -> {
                                Map<ByteArrayWrapper, MaybeMultihash> knownValues = new HashMap<>();
                                for (RetrievedCapability rc : retrieved.left) {
                                    MaybeMultihash hash = rc.fileAccess.committedHash();
                                    if (hash.isPresent())
                                        knownValues.put(new ByteArrayWrapper(rc.capability.getMapKey()), hash);
                                }
                                // Pre-compute chunk locations (read-only key derivation, no network writes)
                                CompletableFuture<List<Pair<byte[], Optional<Bat>>>> allLocsFuture =
                                        Futures.combineAllInOrder(batchableFiles.stream()
                                                .map(f -> {
                                                    WritableAbsoluteCapability cap = f.writableFilePointer();
                                                    FileProperties props = f.getFileProperties();
                                                    return getAllChunkLocations(cap.getMapKey(), cap.bat,
                                                            props.streamSecret.get(), props.chunkCount(), hasher);
                                                })
                                                .collect(Collectors.toList()))
                                        .thenApply(allLocs -> allLocs.stream().flatMap(List::stream).collect(Collectors.toList()));
                                // 1. Cross-writer / dir children first (puts W in pointerBuffer before P)
                                return Futures.reduceAll(otherChildren, v2,
                                                (s, f) -> deleteChild(owner, parent, parentPath, f, s, c, context),
                                                (a, b) -> a.mergeAndOverwriteWith(b))
                                        // 2. Same-writer batchable files second
                                        .thenCompose(v3 -> allLocsFuture
                                                .thenCompose(allKeys -> allKeys.isEmpty() ? Futures.of(v3) :
                                                        IpfsTransaction.call(owner,
                                                                tid -> network.deleteAllChunksIfPresent(v3, c, owner, parentSigner, allKeys, knownValues, tid),
                                                                network.dhtClient)))
                                        // 3. Parent listing update last, on the listing as it is now: the parent we were
                                        // given was retrieved before we got the writer lock and may since have changed
                                        .thenCompose(v4 -> parent.getUpdated(v4, network)
                                                .thenCompose(freshParent -> freshParent.pointer.fileAccess
                                                        .removeChildren(v4, c, childrenToDelete.stream()
                                                                        .map(FileWrapper::linkInParent)
                                                                        .collect(Collectors.toList()),
                                                                freshParent.writableFilePointer(),
                                                                freshParent.entryWriter, network, context.crypto.random, hasher)))
                                        .thenCompose(v5 -> context.isSecretLink() ? Futures.of(v5) :
                                                Futures.reduceAll(batchableFiles, v5,
                                                        (s, f) -> context.sharedWithCache.clearSharedWith(parentPath.resolve(f.getName()), s, c, network),
                                                        (a, b) -> a.mergeAndOverwriteWith(b)));
                            });
                })), t -> {
                    network.enableCommits();
                    return Futures.errored(t);
                })
                .thenApply(s -> {
                    network.enableCommits();
                    return s;
                })
                .thenCompose(s -> parent.getUpdated(s, network));
    }

    private static CompletableFuture<Snapshot> deleteChild(PublicKeyHash owner,
                                                           FileWrapper parent,
                                                           Path parentPath,
                                                           FileWrapper child,
                                                           Snapshot version,
                                                           Committer c,
                                                           UserContext context) {
        Hasher hasher = context.crypto.hasher;
        NetworkAccess network = context.network;
        return IpfsTransaction.call(owner,
                        tid -> FileWrapper.deleteAllChunks(
                                child.isLink() ?
                                        (WritableAbsoluteCapability) child.getLinkPointer().capability :
                                        child.writableFilePointer(),
                                parent.isWritable() ?
                                        parent.signingPair() :
                                        child.signingPair(), tid, hasher, network, version, c), network.dhtClient)
                .thenCompose(s -> context.isSecretLink() ? Futures.of(s) :
                        context.sharedWithCache.clearSharedWith(parentPath.resolve(child.getName()), s, c, network));
    }

    /** Deletes the secret links to anything at or under path, so none outlives what it points to. */
    private static CompletableFuture<Snapshot> deleteSecretLinks(Path path, Snapshot in, Committer c, UserContext context) {
        return context.sharedWithCache.getAllDescendantShares(path, in)
                .thenCompose(shares -> Futures.reduceAll(shares.entrySet().stream()
                                .flatMap(swe -> swe.getValue().links().entrySet().stream()
                                        .flatMap(e -> e.getValue().stream().map(p -> new Pair<>(swe.getKey().resolve(e.getKey()), p)))), in,
                        (v, linkp) -> context.deleteSecretLink(linkp.right.label, linkp.left, v, c),
                        (a, b) -> a.mergeAndOverwriteWith(b)));
    }

    /** Deletes the secret links to each child and to anything under it. The links to files are in their folder's
     *  sharing record, read once for all of them. */
    private static CompletableFuture<Snapshot> deleteSecretLinks(Path parentPath,
                                                                 Collection<FileWrapper> children,
                                                                 Snapshot in,
                                                                 Committer c,
                                                                 UserContext context) {
        return context.sharedWithCache.getDirSharingState(parentPath, in)
                .thenCompose(folder -> Futures.reduceAll(children, in,
                        (v, child) -> {
                            Path childPath = parentPath.resolve(child.getName());
                            if (child.isDirectory())
                                return deleteSecretLinks(childPath, v, c, context);
                            return Futures.reduceAll(folder.get(child.getName()).links, v,
                                    (v2, link) -> context.deleteSecretLink(link.label, childPath, v2, c),
                                    (a, b) -> a.mergeAndOverwriteWith(b));
                        },
                        (a, b) -> a.mergeAndOverwriteWith(b)));
    }

    /**
     * @param parent
     * @param context
     * @return updated parent
     */
    @JsMethod
    public CompletableFuture<FileWrapper> remove(FileWrapper parent, Path ourPath, UserContext context) {
        NetworkAccess network = context.network;
        Hasher hasher = context.crypto.hasher;
        ensureUnmodified();
        if (! pointer.capability.isWritable())
            return Futures.errored(new IllegalStateException("Cannot delete file without write access to it"));

        boolean writableParent = parent.isWritable();
        parent.setModified();
        network.disableCommits();
        return Futures.asyncExceptionally(() -> network.synchronizer.applyComplexUpdate(owner(), signingPair(),
                (v0, c) -> {
                    return (context.isSecretLink() ?
                            Futures.of(v0) :
                            deleteSecretLinks(ourPath, v0, c, context))
                            .thenCompose(v1 -> IpfsTransaction.call(owner(),
                                            tid -> FileWrapper.deleteAllChunks(
                                                    isLink() ?
                                                            (WritableAbsoluteCapability) getLinkPointer().capability :
                                                            writableFilePointer(),
                                                    writableParent ?
                                                            parent.signingPair() :
                                                            signingPair(), tid, hasher, network, v1, c), network.dhtClient))
                            .thenCompose(v2 -> (writableParent ? v2.withWriter(owner(), parent.writer(), network)
                                                                 .thenCompose(v3 -> parent.getUpdated(v3, network).thenCompose(freshParent -> freshParent.pointer.fileAccess
                                                                                    .removeChildren(v3, c, Arrays.asList(linkInParent()), parent.writableFilePointer(),
                                                                                            parent.entryWriter, network, context.crypto.random, hasher))) :
                                    Futures.of(v2)))
                            .thenCompose(s -> context.isSecretLink() ? Futures.of(s) :
                                    context.sharedWithCache.clearSharedWith(ourPath, s, c, network));
                }), t -> {
                    network.enableCommits();
                    return Futures.errored(t);
                })
                .thenApply(s -> {
                    network.enableCommits();
                    return s;
                })
                .thenCompose(s -> parent.getUpdated(s, network));
    }

    public static CompletableFuture<Snapshot> removeSigningKey(SigningPrivateKeyAndPublicHash signerToRemove,
                                                               SigningPrivateKeyAndPublicHash parentSigner,
                                                               PublicKeyHash owner,
                                                               NetworkAccess network,
                                                               Snapshot current,
                                                               Committer committer) {
        PublicKeyHash parentWriter = parentSigner.publicKeyHash;
        if (parentWriter.equals(signerToRemove.publicKeyHash))
            return CompletableFuture.completedFuture(current);
        CommittedWriterData toRemove = current.get(signerToRemove.publicKeyHash);

        return current.withWriter(owner, parentWriter, network)
                .thenCompose(s -> s.get(parentSigner).props.get()
                        .removeOwnedKey(owner, parentSigner, signerToRemove.publicKeyHash, network.dhtClient, network.hasher)
                        .thenCompose(removed -> IpfsTransaction.call(
                                owner,
                                tid -> committer.commit(owner, parentSigner, removed, s.get(parentSigner), tid),
                                network.dhtClient))
                        .thenApply(committed -> s.withVersion(parentWriter, committed.get(parentWriter))))
                .thenCompose(s -> IpfsTransaction.call(owner,
                        tid -> committer.commit(owner, signerToRemove, Optional.empty(), toRemove, tid), network.dhtClient)
                        .thenApply(s::mergeAndOverwriteWith));
    }

    public CompletableFuture<? extends AsyncReader> getInputStream(NetworkAccess network,
                                                                   Crypto crypto,
                                                                   ProgressConsumer<Long> monitor) {
        return network.synchronizer.readOnlyValue(owner(), writer())
                .thenCompose(state -> getInputStream(state.get(writer()), network, crypto, getFileProperties().size, 1, monitor));
    }

    public CompletableFuture<? extends AsyncReader> getInputStream(CommittedWriterData version,
                                                                   NetworkAccess network,
                                                                   Crypto crypto,
                                                                   ProgressConsumer<Long> monitor) {
        return getInputStream(version, network, crypto, getFileProperties().size, 1, monitor);
    }

    @JsMethod
    public CompletableFuture<? extends AsyncReader> getBufferedInputStream(NetworkAccess network,
                                                                           Crypto crypto,
                                                                           int fileSizeHi,
                                                                           int fileSizeLow,
                                                                           int nBufferedChunks,
                                                                           ProgressConsumer<Long> monitor) {
        return getInputStream(network, crypto, fileSize(fileSizeHi, fileSizeLow), nBufferedChunks, monitor);
    }

    /** A stream of the version this holds. The streams above read the chunks after the first from the latest version,
     *  so a file overwritten meanwhile comes out mixed; this one's bytes are those its size and properties describe.
     */
    @JsMethod
    public CompletableFuture<? extends AsyncReader> getVersionInputStream(NetworkAccess network,
                                                                          Crypto crypto,
                                                                          int nBufferedChunks,
                                                                          ProgressConsumer<Long> monitor) {
        return version.withWriter(owner(), writer(), network)
                .thenCompose(v -> getInputStream(v.get(writer()), network, crypto, getFileProperties().size, nBufferedChunks, monitor));
    }

    private static long fileSize(int fileSizeHi, int fileSizeLow) {
        return (fileSizeLow & 0xFFFFFFFFL) + ((fileSizeHi & 0xFFFFFFFFL) << 32);
    }

    @JsMethod
    public CompletableFuture<? extends AsyncReader> getInputStream(NetworkAccess network,
                                                                   Crypto crypto,
                                                                   int fileSizeHi,
                                                                   int fileSizeLow,
                                                                   ProgressConsumer<Long> monitor) {
        return network.synchronizer.readOnlyValue(owner(), writer())
                .thenCompose(state -> getInputStream(state.get(writer()), network, crypto, fileSize(fileSizeHi, fileSizeLow), 1, monitor));
    }

    public CompletableFuture<? extends AsyncReader> getInputStream(NetworkAccess network,
                                                                   Crypto crypto,
                                                                   long fileSize,
                                                                   ProgressConsumer<Long> monitor) {
        return getInputStream(network, crypto, fileSize, 1, monitor);
    }

    public CompletableFuture<? extends AsyncReader> getInputStream(NetworkAccess network,
                                                                   Crypto crypto,
                                                                   long fileSize,
                                                                   int nBufferedChunks,
                                                                   ProgressConsumer<Long> monitor) {
        return network.synchronizer.readOnlyValue(owner(), writer())
                .thenCompose(state -> getInputStream(state.get(writer()), network, crypto, fileSize, nBufferedChunks, monitor));
    }

    public CompletableFuture<? extends AsyncReader> getInputStream(CommittedWriterData version,
                                                                   NetworkAccess network,
                                                                   Crypto crypto,
                                                                   long fileSize,
                                                                   int nBufferedChunks,
                                                                   ProgressConsumer<Long> monitor) {
        ensureUnmodified();
        if (pointer.fileAccess.isDirectory())
            throw new IllegalStateException("Cannot get input stream for a directory!");
        CryptreeNode fileAccess = pointer.fileAccess;
        return fileAccess.retriever(pointer.capability.rBaseKey, props.streamSecret, getLocation().getMapKey(), pointer.capability.bat, crypto.hasher)
                .thenCompose(retriever ->
                        retriever.getFile(version, network, crypto, pointer.capability, props.streamSecret,
                                fileSize, props.dataChunkSize(), fileAccess.committedHash(), nBufferedChunks, monitor));
    }

    private CompletableFuture<FileRetriever> getRetriever(Hasher hasher) {
        if (pointer.fileAccess.isDirectory())
            throw new IllegalStateException("Cannot get input stream for a directory!");
        return pointer.fileAccess.retriever(pointer.capability.rBaseKey, props.streamSecret, getLocation().getMapKey(), pointer.capability.bat, hasher);
    }

    @JsMethod
    public String getBase64Thumbnail() {
        Optional<Thumbnail> thumbnail = props.thumbnail;
        if (thumbnail.isPresent()) {
            Thumbnail thumb = thumbnail.get();
            String base64Data = Base64.getEncoder().encodeToString(thumb.data);
            if (thumb.mimeType.equals("image/webp"))
                return "data:image/webp;base64," + base64Data;
            if (thumb.mimeType.equals("image/jpeg"))
                return "data:image/jpeg;base64," + base64Data;
            if (thumb.mimeType.equals("image/png"))
                return "data:image/png;base64," + base64Data;
            throw new IllegalStateException("Unknown thumbnail mimetype: " + thumb.mimeType);
        } else {
            return "";
        }
    }

    @JsMethod
    public FileProperties getFileProperties() {
        ensureUnmodified();
        return props;
    }

    @JsMethod
    public String getName() {
        return Optional.ofNullable(getFileProperties()).map(p -> p.name).orElse("/");
    }

    public long getSize() {
        return Optional.ofNullable(getFileProperties()).map(p -> p.size).orElse(0L);
    }

    public String toString() {
        return getName();
    }

    public static FileWrapper createRoot(TrieNode root) {
        return new FileWrapper(Optional.of(root), null, Optional.empty(), Optional.empty(), null, new Snapshot(new HashMap<>()));
    }

    public static Optional<Thumbnail> generateVideoThumbnail(byte[] videoBlob) {
        File tempFile = null;
        try {
            tempFile = File.createTempFile(UUID.randomUUID().toString(), ".mp4");
            Files.write(tempFile.toPath(), videoBlob, StandardOpenOption.WRITE);
            return VideoThumbnail.create(tempFile.getAbsolutePath(), THUMBNAIL_SIZE, THUMBNAIL_SIZE);
        } catch (IOException ioe) {
            LOG.log(Level.WARNING, ioe.getMessage(), ioe);
        } finally {
            if(tempFile != null) {
                try {
                    Files.delete(tempFile.toPath());
                }catch(IOException ioe){

                }
            }
        }
        return Optional.empty();
    }

    private static Optional<Thumbnail> convertFromBase64(String base64Url) {
        String base64data = base64Url.substring(base64Url.indexOf(",") + 1);
        byte[] data = Base64.getDecoder().decode(base64data);
        if (data.length == 0)
            return Optional.empty();
        if (base64Url.startsWith("data:image/jpeg;base64,"))
            return Optional.of(new Thumbnail("image/jpeg", data));
        if (base64Url.startsWith("data:image/webp;base64,"))
            return Optional.of(new Thumbnail("image/webp", data));
        throw new IllegalStateException("Unknown image type for generated thumbnail!");
    }

    private CompletableFuture<Optional<Thumbnail>> generateThumbnail(NetworkAccess network, AsyncReader fileData, int fileSize, String filename, String mimeType) {
        CompletableFuture<Optional<Thumbnail>> fut = new CompletableFuture<>();
        if (fileSize > MimeTypes.HEADER_BYTES_TO_IDENTIFY_MIME_TYPE) {
            if (mimeType.startsWith("image") && !mimeType.equals("image/svg+xml")) {
                if (network.isJavascript()) {
                    thumbnail.generateThumbnail(fileData, fileSize, filename).thenAccept(base64Str -> {
                        fut.complete(convertFromBase64(base64Str));
                    });
                } else {
                    byte[] bytes = new byte[fileSize];
                    fileData.readIntoArray(bytes, 0, fileSize).thenAccept(data -> {
                        fut.complete(ThumbnailGenerator.get().generateThumbnail(bytes));
                    }).exceptionally(t -> {
                        fut.complete(Optional.empty());
                        return null;
                    });
                }
            } else if (mimeType.startsWith("video")) {
                if (network.isJavascript()) {
                    thumbnail.generateVideoThumbnail(fileData, fileSize, filename, mimeType).thenAccept(base64Str -> {
                        if(base64Str == null) {
                            fut.complete(Optional.empty());
                        }
                        fut.complete(convertFromBase64(base64Str));
                    });
                } else {
                    // TODO find a cross platform way to generate (streaming) video thumbnails in Java
                    fut.complete(Optional.empty());
//                    byte[] bytes = new byte[fileSize];
//                    fileData.readIntoArray(bytes, 0, fileSize).thenAccept(data -> {
//                        fut.complete(generateVideoThumbnail(bytes));
//                    }).exceptionally(t -> {
//                        fut.complete(Optional.empty());
//                        return null;
//                    });
                }
            } else if (mimeType.startsWith("audio/mpeg")) {
                byte[] mp3Data = new byte[fileSize];
                fileData.readIntoArray(mp3Data, 0, fileSize).thenAccept(read -> {
                    try {
                        Mp3CoverImage mp3CoverImage = Mp3CoverImage.extractCoverArt(mp3Data);
                        if (mp3CoverImage.imageData == null) {
                            fut.complete(Optional.empty());
                        } else {
                            if (network.isJavascript()) {
                                AsyncReader.ArrayBacked imageBlob = new AsyncReader.ArrayBacked(mp3CoverImage.imageData);
                                thumbnail.generateThumbnail(imageBlob, mp3CoverImage.imageData.length, filename)
                                        .thenAccept(base64Str -> {
                                            fut.complete(convertFromBase64(base64Str));
                                        });
                            } else {
                                fut.complete(ThumbnailGenerator.get().generateThumbnail(mp3CoverImage.imageData));
                            }
                        }
                    } catch(Exception ex) {
                        fut.complete(Optional.empty());
                    }
                }).exceptionally(t -> {
                    fut.complete(Optional.empty());
                    return null;
                });
            } else {
                fut.complete(Optional.empty());
            }
        } else {
            fut.complete(Optional.empty());
        }
        return fut;
    }

    private static CompletableFuture<String> getFileType(AsyncReader imageBlob, String filename) {
        CompletableFuture<String> result = new CompletableFuture<>();
        byte[] data = new byte[MimeTypes.HEADER_BYTES_TO_IDENTIFY_MIME_TYPE];
        imageBlob.readIntoArray(data, 0, data.length).thenAccept(numBytesRead -> {
            imageBlob.reset().thenAccept(resetResult -> {
                if (numBytesRead < data.length) {
                    result.complete("");
                } else {
                    String mimeType = MimeTypes.calculateMimeType(data, filename);
                    result.complete(mimeType);
                }
            });
        });
        return result;
    }

    public static CompletableFuture<String> calculateMimeType(AsyncReader data, long fileSize, String filename) {
        byte[] header = new byte[(int) Math.min(fileSize, MimeTypes.HEADER_BYTES_TO_IDENTIFY_MIME_TYPE)];
        return data.readIntoArray(header, 0, header.length)
                .thenApply(read -> MimeTypes.calculateMimeType(header, filename));
    }
}
