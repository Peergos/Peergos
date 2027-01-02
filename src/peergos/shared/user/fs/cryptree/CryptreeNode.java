package peergos.shared.user.fs.cryptree;

import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.random.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.inode.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

/** A cryptree node controls read and write access to a directory or file.
 *
 * A directory contains the following distinct symmetric read keys {base, parent}, and file contains {base == parent, data}
 * A directory or file also has a single base symmetric write key
 *
 * A link node is a special node that behaves like a directory with a single child, and contains only the filename.
 * These are used when granting write access to prevent the recipient from being able to rename the file/dir to
 * potentially clash with a sibling that they cannot see. This means you cannot rename something unless you have write
 * access to the parent directory, which is in line with unix et al.
 *
 * The serialized encrypted form stores a link from the base key to the other key.
 * For a directory, the base key encrypts the links to child directories and files. For a file the datakey encrypts the
 * file's data. The parent key encrypts the link to the parent directory's parent key and the metadata (FileProperties).
 *
 * There are three network visible components to the serialization:
 * 1) A fixed size block encrypted with the base key, containing the second key (parent or data key), the location of
 *       the next chunk, and an optional symmetric link to a signing pair
 * 2) A fragmented padded cipher text, padded to a multiple of 4096,
 *       containing the relative child links of a directory, or the data of a file chunk
 * 3) A padded cipher text (to a multiple of 16 bytes) of an optional relative parent link, and file properties
 *       The parent link is present on the first chunk of all files and directories except your home directory
 */
public class CryptreeNode implements Cborable {
    private static final java.util.logging.Logger LOG = java.util.logging.Logger.getGlobal();
    private static final int CURRENT_VERSION = 1;
    // large enough that a file and a directory with names of similar length have properties of one size
    private static final int META_DATA_PADDING_BLOCKSIZE = 512;
    private static final int BASE_BLOCK_PADDING_BLOCKSIZE = 64;
    private static final int MIN_FRAGMENT_SIZE = 4096;
    private static int MAX_CHILD_LINKS_PER_BLOB = 500;

    public static synchronized void setMaxChildLinkPerBlob(int newValue) {
        MAX_CHILD_LINKS_PER_BLOB = newValue;
    }

    public static synchronized int getMaxChildLinksPerBlob() {
        return MAX_CHILD_LINKS_PER_BLOB;
    }

    // clients from before pathless links can't read the restricted format those need, so it is only written where it is
    // already used, or where a link hides the path, until they have had a release or more to update
    private static boolean WRITE_PRE_PATHLESS_LINKS_FORMAT = true;

    /** Only for tests. */
    public static synchronized void setWritePrePathlessLinksFormat(boolean prePathlessLinks) {
        WRITE_PRE_PATHLESS_LINKS_FORMAT = prePathlessLinks;
    }

    public static synchronized boolean writePrePathlessLinksFormat() {
        return WRITE_PRE_PATHLESS_LINKS_FORMAT;
    }

    private transient final MaybeMultihash lastCommittedHash;
    private transient final boolean isDirectory;
    public final List<BatId> bats;
    private final PaddedCipherText fromBaseKey;
    private final FragmentedPaddedCipherText childrenOrData;
    private final PaddedCipherText fromParentKey;

    public CryptreeNode(MaybeMultihash lastCommittedHash,
                        boolean isDirectory,
                        List<BatId> bats,
                        PaddedCipherText fromBaseKey,
                        FragmentedPaddedCipherText childrenOrData,
                        PaddedCipherText fromParentKey) {
        this.lastCommittedHash = lastCommittedHash;
        this.isDirectory = isDirectory;
        this.bats = bats;
        this.fromBaseKey = fromBaseKey;
        this.childrenOrData = childrenOrData;
        this.fromParentKey = fromParentKey;
    }

    public int getVersion() {
        return CURRENT_VERSION;
    }

    /** In the restricted format the base block is under R = KDF(B), and holds a link from B to the parent key (dir)
     *  or data key (file), whose presence marks the format. Its parent or data key is P' = KDF(P) for a directory.
     */
    static class FromBase implements Cborable {
        public final SymmetricKey parentOrData;
        public final Optional<SymmetricLinkToSigner> signer;
        public final RelativeCapability nextChunk;
        public final Optional<SymmetricLink> fromFullKey;

        public FromBase(SymmetricKey parentOrData,
                        Optional<SymmetricLinkToSigner> signer,
                        RelativeCapability nextChunk,
                        Optional<SymmetricLink> fromFullKey) {
            this.parentOrData = parentOrData;
            this.signer = signer;
            this.nextChunk = nextChunk;
            this.fromFullKey = fromFullKey;
        }

        public FromBase withSigner(Optional<SymmetricLinkToSigner> newSigner) {
            return new FromBase(parentOrData, newSigner, nextChunk, fromFullKey);
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("k", parentOrData);
            signer.ifPresent(w -> state.put("w", w));
            state.put("n", nextChunk);
            fromFullKey.ifPresent(x -> state.put("x", x));
            return CborObject.CborMap.build(state);
        }

        public static FromBase fromCbor(CborObject cbor) {
            if (! (cbor instanceof CborObject.CborMap))
                throw new IllegalStateException("Incorrect cbor for FromBase: " + cbor);

            CborObject.CborMap m = (CborObject.CborMap) cbor;
            SymmetricKey k = m.get("k", SymmetricKey::fromCbor);
            Optional<SymmetricLinkToSigner> w = m.getOptional("w", SymmetricLinkToSigner::fromCbor);
            RelativeCapability nextChunk = m.get("n", RelativeCapability::fromCbor);
            Optional<SymmetricLink> x = m.getOptional("x", SymmetricLink::fromCbor);
            return new FromBase(k, w, nextChunk, x);
        }
    }

    /** In the restricted format the parent link is a nested cipher text, q, under the file's B or directory's P. */
    static class FromParent implements Cborable {
        public final Optional<RelativeCapability> parentLink;
        public final Optional<PaddedCipherText> encryptedParentLink;
        public final FileProperties properties;

        public FromParent(Optional<RelativeCapability> parentLink,
                          Optional<PaddedCipherText> encryptedParentLink,
                          FileProperties properties) {
            // a plaintext parent link alongside the encrypted one would show restricted holders where they are
            if (parentLink.isPresent() && encryptedParentLink.isPresent())
                throw new IllegalStateException("A parent block can't have both a plaintext and an encrypted parent link");
            this.parentLink = parentLink;
            this.encryptedParentLink = encryptedParentLink;
            this.properties = properties;
        }

        public FromParent withProperties(FileProperties newProps) {
            return new FromParent(parentLink, encryptedParentLink, newProps);
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            parentLink.ifPresent(p -> state.put("p", p));
            encryptedParentLink.ifPresent(q -> state.put("q", q));
            state.put("s", properties);
            return CborObject.CborMap.build(state);
        }

        public static FromParent fromCbor(CborObject cbor) {
            if (! (cbor instanceof CborObject.CborMap))
                throw new IllegalStateException("Incorrect cbor for FromParent: " + cbor);

            CborObject.CborMap m = (CborObject.CborMap) cbor;
            Optional<PaddedCipherText> q = m.getOptional("q", PaddedCipherText::fromCbor);
            // only a legacy node has p, and they never have q, so p with q was forged and must not lock out the owner
            Optional<RelativeCapability> parentLink = q.isPresent() ?
                    Optional.empty() :
                    m.getOptional("p", RelativeCapability::fromCbor);
            FileProperties properties = m.get("s", FileProperties::fromCbor);
            return new FromParent(parentLink, q, properties);
        }
    }

    public static final String RESTRICTED = "restricted";
    public static final String PROPERTIES = "properties";
    // so a child's full key link can't stand in for a directory's link to its parent key, which is directly under its full key
    public static final String CHILD_KEYS = "child-keys";
    // for a child whose full key was sealed to us, so that we remember it is pending when we link to it instead
    public static final String PENDING_CHILD_KEYS = "pending-child-keys";

    /** How a key opens this node: a full key to a legacy or restricted format node, a restricted key, or a parent
     *  key, which only opens the properties and parent link of a directory.
     */
    private enum Access { LEGACY, FULL, RESTRICTED, PARENT }

    private static class Opened {
        final Access access;
        final Optional<FromBase> base;

        Opened(Access access, Optional<FromBase> base) {
            this.access = access;
            this.base = base;
        }
    }

    private static class OpenedParent {
        final FromParent block;
        final SymmetricKey key;

        OpenedParent(FromParent block, SymmetricKey key) {
            this.block = block;
            this.key = key;
        }
    }

    private transient final Map<SymmetricKey, Opened> opened = new ConcurrentHashMap<>();
    private transient final Map<SymmetricKey, OpenedParent> openedParent = new ConcurrentHashMap<>();

    private Opened open(SymmetricKey key) {
        Opened cached = opened.get(key);
        if (cached != null)
            return cached;
        Opened res;
        Optional<FromBase> full = tryDecrypt(fromBaseKey, key.derive(RESTRICTED), FromBase::fromCbor);
        if (full.isPresent())
            res = new Opened(Access.FULL, full);
        else {
            Optional<FromBase> direct = tryDecrypt(fromBaseKey, key, FromBase::fromCbor);
            res = direct.map(b -> new Opened(b.fromFullKey.isPresent() ? Access.RESTRICTED : Access.LEGACY, direct))
                    .orElseGet(() -> new Opened(Access.PARENT, Optional.empty()));
        }
        opened.put(key, res);
        return res;
    }

    private static <T> Optional<T> tryDecrypt(PaddedCipherText cipherText, SymmetricKey key, Function<CborObject, T> fromCbor) {
        try {
            return Optional.of(cipherText.decrypt(key, fromCbor));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private SymmetricKey baseBlockKey(SymmetricKey key) {
        return open(key).access == Access.FULL ? key.derive(RESTRICTED) : key;
    }

    FromBase getBaseBlock(SymmetricKey baseKey) {
        Opened o = open(baseKey);
        if (o.base.isEmpty())
            throw new InvalidCipherTextException("Couldn't decrypt base block");
        return o.base.get();
    }

    /** Whether this node is in the format that supports restricted capabilities. */
    public boolean isRestrictedFormat(SymmetricKey baseKey) {
        Access a = open(baseKey).access;
        return a == Access.FULL || a == Access.RESTRICTED;
    }

    /** Whether to write what replaces this node, or is added to it, in the format from before pathless links. */
    public boolean keepsPrePathlessLinksFormat(SymmetricKey baseKey) {
        return writePrePathlessLinksFormat() && ! isRestrictedFormat(baseKey);
    }

    /** The key the base block is under, which is the restricted key for a restricted format node. */
    public SymmetricKey restrictedKey(SymmetricKey baseKey) {
        return baseBlockKey(baseKey);
    }

    /** Whether the key is a restricted key, which gives no way to the parent or any full key below. */
    public boolean isRestrictedKey(SymmetricKey baseKey) {
        return open(baseKey).access == Access.RESTRICTED;
    }

    private OpenedParent openParent(SymmetricKey parentKey) {
        OpenedParent cached = openedParent.get(parentKey);
        if (cached != null)
            return cached;
        // a legacy node or a restricted directory, a restricted format file, or a parent key to a restricted format
        // directory, tried most likely first
        Opened o = opened.get(parentKey);
        List<String> labels = isDirectory ?
                Arrays.asList(PROPERTIES, null, RESTRICTED) :
                o != null && o.access == Access.FULL ?
                        Arrays.asList(RESTRICTED, null, PROPERTIES) :
                        Arrays.asList(null, RESTRICTED, PROPERTIES);
        for (String label : labels) {
            SymmetricKey k = label == null ? parentKey : parentKey.derive(label);
            Optional<FromParent> block = tryDecrypt(fromParentKey, k, FromParent::fromCbor);
            if (block.isPresent()) {
                OpenedParent res = new OpenedParent(block.get(), k);
                openedParent.put(parentKey, res);
                return res;
            }
        }
        throw new InvalidCipherTextException("Couldn't decrypt parent block");
    }

    FromParent getParentBlock(SymmetricKey parentKey) {
        return openParent(parentKey).block;
    }

    /** In the restricted format only the encrypted parent link counts, and a plaintext one was forged. */
    private boolean onlyEncryptedParentLink(SymmetricKey baseKey) {
        Access access = open(baseKey).access;
        if (access != Access.PARENT)
            return isRestrictedFormat(baseKey);
        // a parent key opens a restricted format directory's parent block through a key derived from it
        return ! openParent(baseKey).key.equals(baseKey);
    }

    public static class DirAndChildren {
        public final CryptreeNode dir;
        public final List<FragmentWithHash> childData;

        public DirAndChildren(CryptreeNode dir, List<FragmentWithHash> childData) {
            this.dir = dir;
            this.childData = childData;
        }

        public CompletableFuture<Snapshot> commit(Snapshot current,
                                                  Committer committer,
                                                  WritableAbsoluteCapability us,
                                                  Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                  NetworkAccess network,
                                                  TransactionId tid) {
            SigningPrivateKeyAndPublicHash signer = dir.getSigner(us.rBaseKey, us.wBaseKey.get(), entryWriter);
            return commit(current, committer, us, signer, network, tid);
        }

        public CompletableFuture<Snapshot> commit(Snapshot current,
                                                  Committer committer,
                                                  WritableAbsoluteCapability us,
                                                  SigningPrivateKeyAndPublicHash signer,
                                                  NetworkAccess network,
                                                  TransactionId tid) {
            return commitChildrenLinks(us, signer, network, tid)
                    .thenCompose(hashes -> dir.commit(current, committer, us, signer, network, tid));
        }

        public CompletableFuture<List<Cid>> commitChildrenLinks(WritableAbsoluteCapability us,
                                                                Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                                NetworkAccess network,
                                                                TransactionId tid) {
            SigningPrivateKeyAndPublicHash signer = dir.getSigner(us.rBaseKey, us.wBaseKey.get(), entryWriter);
            return commitChildrenLinks(us, signer, network, tid);
        }

        public CompletableFuture<List<Cid>> commitChildrenLinks(WritableAbsoluteCapability us,
                                                                SigningPrivateKeyAndPublicHash signer,
                                                                NetworkAccess network,
                                                                TransactionId tid) {
            List<Fragment> frags = childData.stream()
                    .filter(f -> ! f.isInlined())
                    .map(f -> f.fragment)
                    .collect(Collectors.toList());
            return network.uploadFragments(frags, us.owner, signer, l -> {}, tid);
        }
    }

    public static class ChildrenLinks implements Cborable {
        // the entries of a DirTree node are its children here, so code that walks the chunks of a directory sees them
        public final Either<List<RelativeCapability>, List<NamedRelativeCapability>> children;
        public final Optional<DirTree.NodeData> tree;
        // The public half of a restricted format directory's sealing key pair
        public final Optional<byte[]> sealKey;

        public ChildrenLinks(List<NamedRelativeCapability> children) {
            this(Either.b(children), Optional.empty(), Optional.empty());
        }

        private ChildrenLinks(Either<List<RelativeCapability>, List<NamedRelativeCapability>> children,
                              Optional<DirTree.NodeData> tree,
                              Optional<byte[]> sealKey) {
            this.children = children;
            this.tree = tree;
            this.sealKey = sealKey;
        }

        public ChildrenLinks(DirTree.NodeData tree) {
            this(Either.b(tree.entries), Optional.of(tree), Optional.empty());
        }

        public ChildrenLinks withSealKey(Optional<byte[]> newSealKey) {
            return new ChildrenLinks(children, tree, newSealKey);
        }

        /** The same links, in the same order, in their stored form, keeping a tree node's other fields. */
        public ChildrenLinks withEntries(List<NamedRelativeCapability> entries) {
            return new ChildrenLinks(Either.b(entries), tree.map(t -> t.withEntryList(entries)), sealKey);
        }

        @Override
        public CborObject toCbor() {
            if (tree.isPresent()) {
                CborObject.CborMap node = (CborObject.CborMap) tree.get().toCbor();
                sealKey.ifPresent(e -> node.put("e", new CborObject.CborByteArray(e)));
                return node;
            }
            List<CborObject> mapped = children.map(
                    x -> x.stream().map(Cborable::toCbor).collect(Collectors.toList()),
                    x -> x.stream().map(Cborable::toCbor).collect(Collectors.toList()));
            if (sealKey.isEmpty())
                return new CborObject.CborList(mapped);
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("c", new CborObject.CborList(mapped));
            state.put("e", new CborObject.CborByteArray(sealKey.get()));
            return CborObject.CborMap.build(state);
        }

        public static ChildrenLinks fromCbor(CborObject cbor) {
            if (cbor instanceof CborObject.CborMap) {
                CborObject.CborMap m = (CborObject.CborMap) cbor;
                Optional<byte[]> sealKey = m.getOptionalByteArray("e");
                if (m.containsKey("v"))
                    return new ChildrenLinks(DirTree.NodeData.fromCbor(cbor)).withSealKey(sealKey);
                return fromCbor((CborObject) m.get("c")).withSealKey(sealKey);
            }
            if (! (cbor instanceof CborObject.CborList))
                throw new IllegalStateException("Incorrect cbor for ChildrenLinks: " + cbor);

            List<? extends Cborable> cborList = ((CborObject.CborList) cbor).value;
            if (cborList.isEmpty())
                return empty();
            CborObject.CborMap firstMap = (CborObject.CborMap) cborList.get(0);
            if (firstMap.containsKey("n"))
                return new ChildrenLinks(Either.b(cborList
                        .stream()
                        .map(NamedRelativeCapability::fromCbor)
                        .collect(Collectors.toList())), Optional.empty(), Optional.empty());
            return new ChildrenLinks(Either.a(cborList
                        .stream()
                        .map(RelativeCapability::fromCbor)
                        .collect(Collectors.toList())), Optional.empty(), Optional.empty());
        }

        public static ChildrenLinks empty() {
            return new ChildrenLinks(Either.b(Collections.emptyList()), Optional.empty(), Optional.empty());
        }
    }

    public MaybeMultihash committedHash() {
        return lastCommittedHash;
    }

    public boolean isDirectory() {
        return isDirectory;
    }

    /** Whether this is the first chunk of a directory whose children are in a DirTree */
    public CompletableFuture<Boolean> isDirTree(AbsoluteCapability us, NetworkAccess network) {
        return DirTree.isTreeRoot(this, us, network);
    }

    /** Whether a change to this directory goes through a DirTree, which a chunked one becomes on its next change */
    private CompletableFuture<Boolean> changesAsTree(AbsoluteCapability us, NetworkAccess network) {
        return isDirTree(us, network).thenApply(isTree -> isTree || (isDirectory && DirTree.newDirsAreTrees()
                && ! getProperties(getParentKey(us.rBaseKey)).isLink));
    }

    CryptreeNode withNextChunk(SymmetricKey baseKey, RelativeCapability nextChunk) {
        FromBase b = getBaseBlock(baseKey);
        SymmetricKey blockKey = baseBlockKey(baseKey);
        FromBase newBase = new FromBase(b.parentOrData, b.signer, nextChunk.withBaseKey(blockKey), b.fromFullKey);
        PaddedCipherText encryptedBaseBlock = PaddedCipherText.build(blockKey, newBase, BASE_BLOCK_PADDING_BLOCKSIZE);
        return new CryptreeNode(lastCommittedHash, isDirectory, bats, encryptedBaseBlock, childrenOrData, fromParentKey);
    }

    public boolean isReadable(SymmetricKey baseKey) {
        return open(baseKey).base.isPresent();
    }

    public Optional<SymmetricLinkToSigner> getWriterLink(SymmetricKey baseKey) {
        return getBaseBlock(baseKey).signer;
    }

    /** For a directory this is P, or P' for a restricted key. A file's base key opens its properties. */
    public SymmetricKey getParentKey(SymmetricKey baseKey) {
        if (! isDirectory())
            return baseKey;
        Opened o = open(baseKey);
        switch (o.access) {
            case FULL:
                // a further chunk added through a restricted key couldn't link from the full key
                return verifiedParentKey(baseKey).orElse(o.base.get().parentOrData);
            case LEGACY:
            case RESTRICTED: return o.base.get().parentOrData;
            default: return baseKey; // we don't have read access to this folder, so we must just have the parent key already
        }
    }

    /** A directory's parent key P, if it links from the full key. Anyone with the restricted key can write one that doesn't. */
    private Optional<SymmetricKey> verifiedParentKey(SymmetricKey baseKey) {
        try {
            return Optional.of(getBaseBlock(baseKey).fromFullKey.get().target(baseKey));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** Whether we hold a directory's full key, but its parent key wasn't linked from it, so a restricted key holder chose it. */
    public boolean hasUnverifiedParentKey(SymmetricKey baseKey) {
        return isDirectory && open(baseKey).access == Access.FULL && verifiedParentKey(baseKey).isEmpty();
    }

    public SymmetricKey getDataKey(SymmetricKey baseKey) {
        if (isDirectory())
            throw new IllegalStateException("Directories don't have a data key!");
        return getBaseBlock(baseKey).parentOrData;
    }

    public FileProperties getProperties(SymmetricKey parentKey) {
        return getParentBlock(parentKey).properties;
    }

    public SigningPrivateKeyAndPublicHash getSigner(SymmetricKey rBaseKey,
                                                    SymmetricKey wBaseKey,
                                                    Optional<SigningPrivateKeyAndPublicHash> entrySigner) {
        return getBaseBlock(rBaseKey).signer
                .map(link -> link.target(wBaseKey))
                .orElseGet(() -> entrySigner.orElseThrow(() ->
                        new IllegalStateException("No link to private signing key present on directory!")));
    }

    public CompletableFuture<FileRetriever> retriever(SymmetricKey baseKey,
                                                      Optional<byte[]> streamSecret,
                                                      byte[] currentMapKey,
                                                      Optional<Bat> currentBat,
                                                      Hasher hasher) {
        return getNextChunkLocation(baseKey, streamSecret, currentMapKey, currentBat, hasher)
                .thenApply(nextChunkLocation ->
                        new EncryptedChunkRetriever(childrenOrData, nextChunkLocation.left, nextChunkLocation.right, getDataKey(baseKey)));
    }

    public CompletableFuture<List<NamedRelativeCapability>> getDirectChildren(AbsoluteCapability us,
                                                                              Snapshot version,
                                                                              NetworkAccess network) {
        if (! isDirectory)
            return CompletableFuture.completedFuture(Collections.emptyList());
        return DirTree.links(this, us, network)
                .thenCompose(c -> {
                    if (c.children.isB())
                        return Futures.of(openChildren(us.rBaseKey, c.children.b()));
                    // Only get here on legacy format directories
                    return Futures.combineAllInOrder(c.children.a().stream()
                            .map(r -> network.retrieveMetadata(r.toAbsolute(us), version)
                                    .thenApply(opt -> opt.map(ret -> new NamedRelativeCapability(
                                            new PathElement(ret.getProperties().name),
                                            r, Optional.empty(), Optional.empty(), Optional.empty()))))
                            .collect(Collectors.toList()))
                            .thenApply(res -> res.stream()
                                    .flatMap(Optional::stream)
                                    .collect(Collectors.toList()));
                });
    }

    /** Stored child links as a holder of our key sees them: with each child's full key, if we have ours. */
    List<NamedRelativeCapability> openChildren(SymmetricKey ourKey, List<NamedRelativeCapability> stored) {
        if (open(ourKey).access != Access.FULL)
            return stored;
        // the stored public key is writable through the restricted key, so open with the one we derive
        Optional<byte[]> ourSealKey = stored.stream().anyMatch(n -> n.cap.sealedFullKey.isPresent()) ?
                Optional.of(SealedKey.publicKey(ourKey)) :
                Optional.empty();
        return stored.stream()
                .map(n -> {
                    // a restricted key holder can write a child whose full key we can't open, or one in the clear
                    if (! n.cap.hasWrappedFullKey())
                        return n.withCap(n.cap.asPending());
                    try {
                        return n.withCap(n.cap.unwrapFullKey(ourKey, ourSealKey));
                    } catch (Exception e) {
                        return n.withCap(n.cap.asPending());
                    }
                })
                .collect(Collectors.toList());
    }

    /** The link to a child's new capability, from its link as openChildren gives it. */
    static NamedRelativeCapability updatedLink(WritableAbsoluteCapability us,
                                               NamedRelativeCapability existing,
                                               PathElement name,
                                               NamedAbsoluteCapability newTarget) {
        RelativeCapability related = us.relativise(newTarget.cap);
        // the same keys are as pending as they were
        RelativeCapability newCap = existing.cap.isPending() && related.rBaseKey.equals(existing.cap.rBaseKey) ?
                related.asPending() :
                related;
        if (existing.cap.hasWrappedFullKey()) {
            if (! newCap.rBaseKey.equals(existing.cap.rBaseKey))
                throw new IllegalStateException("A restricted key can't replace a child");
            newCap = existing.cap.withWritingKey(newCap.writer);
        }
        return new NamedRelativeCapability(name, newCap, newTarget.isDir, newTarget.mimetype, newTarget.created);
    }

    public CompletableFuture<Set<NamedAbsoluteCapability>> getDirectChildrenCapabilities(AbsoluteCapability us,
                                                                                         Snapshot version,
                                                                                         NetworkAccess network) {
        return getDirectChildren(us, version, network)
                .thenApply(c ->c.stream()
                        .map(cap -> cap.toAbsolute(us))
                        .collect(Collectors.toSet()));
    }

    public CompletableFuture<Set<NamedAbsoluteCapability>> getAllChildrenCapabilities(Snapshot inVersion,
                                                                                      AbsoluteCapability us,
                                                                                      Hasher hasher,
                                                                                      NetworkAccess network) {
        return inVersion.withWriter(us.owner, us.writer, network)
                .thenCompose(version -> getAllChildrenCapabilitiesInSnapshot(version, us, hasher, network));
    }

    /** Like getAllChildrenCapabilities, but the version must already include our writer. */
    public CompletableFuture<Set<NamedAbsoluteCapability>> getAllChildrenCapabilitiesInSnapshot(Snapshot version,
                                                                                                AbsoluteCapability us,
                                                                                                Hasher hasher,
                                                                                                NetworkAccess network) {
        return listChildren(version, us, hasher, network, false);
    }

    /** Like getAllChildrenCapabilities, but fails where the chunks loop or one can't be read, for a caller that takes
     *  what isn't listed as gone. */
    public CompletableFuture<Set<NamedAbsoluteCapability>> getAllChildrenCapabilitiesOrFail(Snapshot inVersion,
                                                                                            AbsoluteCapability us,
                                                                                            Hasher hasher,
                                                                                            NetworkAccess network) {
        return inVersion.withWriter(us.owner, us.writer, network)
                .thenCompose(version -> listChildren(version, us, hasher, network, true));
    }

    private CompletableFuture<Set<NamedAbsoluteCapability>> listChildren(Snapshot version,
                                                                         AbsoluteCapability us,
                                                                         Hasher hasher,
                                                                         NetworkAccess network,
                                                                         boolean complete) {
        Set<Location> seen = startWalk(us);
        // looked up while we find out whether this is a tree, as a chunked directory needs both
        CompletableFuture<Optional<RetrievedCapability>> next = nextChunk(version, us, network, hasher, seen, complete);
        return isDirTree(us, network).thenCompose(isTree -> isTree ?
                DirTree.load(this, us, version, network)
                        .thenCompose(t -> complete ? t.getAllOrFail() : t.getAll())
                        .thenApply(all -> openChildren(us.rBaseKey, all).stream()
                                .map(c -> c.toAbsolute(us))
                                .collect(Collectors.toSet())) :
                getAllChildrenCapabilitiesInSnapshot(version, us, hasher, network, seen, complete, next));
    }

    /** Like getAllChildrenCapabilities, but without the children that can't be found, for deleting a directory. */
    public CompletableFuture<Set<NamedAbsoluteCapability>> getReadableChildrenCapabilities(Snapshot inVersion,
                                                                                           AbsoluteCapability us,
                                                                                           Hasher hasher,
                                                                                           NetworkAccess network) {
        return inVersion.withWriter(us.owner, us.writer, network)
                .thenCompose(version -> isDirTree(us, network).thenCompose(isTree -> isTree ?
                        DirTree.load(this, us, version, network)
                                .thenCompose(DirTree::getReadable)
                                .thenApply(all -> openChildren(us.rBaseKey, all).stream()
                                        .map(c -> c.toAbsolute(us))
                                        .collect(Collectors.toSet())) :
                        getAllChildrenCapabilitiesInSnapshot(version, us, hasher, network)));
    }

    private CompletableFuture<Set<NamedAbsoluteCapability>> getAllChildrenCapabilitiesInSnapshot(Snapshot version,
                                                                                                 AbsoluteCapability us,
                                                                                                 Hasher hasher,
                                                                                                 NetworkAccess network,
                                                                                                 Set<Location> seen,
                                                                                                 boolean complete,
                                                                                                 CompletableFuture<Optional<RetrievedCapability>> moreChildrenFuture) {
        CompletableFuture<Set<NamedAbsoluteCapability>> childrenFuture = getDirectChildrenCapabilities(us, version, network);

        return childrenFuture.thenCompose(children -> moreChildrenFuture.thenCompose(moreChildrenSource -> {
                    CompletableFuture<Set<NamedAbsoluteCapability>> moreChildren = moreChildrenSource
                            .map(d -> d.fileAccess.getAllChildrenCapabilitiesInSnapshot(version, d.capability, hasher, network, seen, complete,
                                    d.fileAccess.nextChunk(version, d.capability, network, hasher, seen, complete)))
                            .orElse(CompletableFuture.completedFuture(Collections.emptySet()));
                    return moreChildren.thenApply(moreRetrievedChildren -> Stream.concat(
                                    children.stream(),
                                    moreRetrievedChildren.stream())
                            .collect(Collectors.toSet()));
                })
        );
    }

    /** The children with any of the given names. The version must already include our writer. */
    public CompletableFuture<Set<NamedAbsoluteCapability>> getChildrenCapabilitiesByName(Set<String> names,
                                                                                         Snapshot version,
                                                                                         AbsoluteCapability us,
                                                                                         Hasher hasher,
                                                                                         NetworkAccess network) {
        Set<Location> seen = startWalk(us);
        CompletableFuture<Optional<RetrievedCapability>> next = nextDirChunk(version, us, network, hasher, seen);
        return isDirTree(us, network).thenCompose(isTree -> isTree ?
                DirTree.load(this, us, version, network)
                        .thenCompose(t -> t.getByNames(names))
                        .thenApply(found -> openChildren(us.rBaseKey, found).stream()
                                .map(c -> c.toAbsolute(us))
                                .collect(Collectors.toSet())) :
            getAllChildrenCapabilitiesInSnapshot(version, us, hasher, network, seen, false, next)
                    .thenApply(all -> all.stream()
                            .filter(c -> names.contains(c.name.name))
                            .collect(Collectors.toSet())));
    }

    public CompletableFuture<Set<RetrievedCapability>> getDirectChildren(NetworkAccess network,
                                                                         AbsoluteCapability us,
                                                                         Snapshot version) {
        return getDirectChildrenCapabilities(us, version, network)
                .thenCompose(c -> network.retrieveAllMetadata(c.stream()
                                .map(n -> n.cap)
                                .collect(Collectors.toList()), version)
                        .thenApply(p -> p.left)
                        .thenApply(HashSet::new));
    }

    public CompletableFuture<Optional<RetrievedCapability>> getDirectChild(NetworkAccess network,
                                                                           String name,
                                                                           AbsoluteCapability us,
                                                                           Snapshot version) {
        return getDirectChildrenCapabilities(us, version, network)
                .thenCompose(c -> {
                    Optional<NamedAbsoluteCapability> matching = c.stream()
                            .filter(n -> n.name.name.equals(name)).findFirst();
                    if (matching.isEmpty())
                        return Futures.of(Optional.empty());
                    return network.retrieveMetadata(matching.get().cap, version);
                });
    }

    public CompletableFuture<Optional<RetrievedCapability>> getChild(String name,
                                                                     AbsoluteCapability us,
                                                                     Snapshot version,
                                                                     Hasher hasher,
                                                                     NetworkAccess network) {
        return isDirTree(us, network).thenCompose(isTree -> isTree ?
                DirTree.load(this, us, version, network)
                        .thenCompose(t -> t.get(name))
                        .thenCompose(link -> link.isEmpty() ?
                                Futures.of(Optional.<RetrievedCapability>empty()) :
                                network.retrieveMetadata(openChildren(us.rBaseKey, List.of(link.get())).get(0).cap.toAbsolute(us), version)) :
            getChild(name, us, version, hasher, network, startWalk(us)));
    }

    private CompletableFuture<Optional<RetrievedCapability>> getChild(String name,
                                                                      AbsoluteCapability us,
                                                                      Snapshot version,
                                                                      Hasher hasher,
                                                                      NetworkAccess network,
                                                                      Set<Location> seen) {
        return getDirectChild(network, name, us, version)
                .thenCompose(directOpt -> {
                    if (directOpt.isPresent())
                        return Futures.of(directOpt);
                    return nextDirChunk(version, us, network, hasher, seen).thenCompose(nextOpt -> {
                        if (nextOpt.isPresent())
                            return nextOpt.get().fileAccess.getChild(name, nextOpt.get().capability, version, hasher, network, seen);
                        return Futures.of(Optional.empty());
                    });
                });
    }

    public CompletableFuture<Snapshot> updateProperties(Snapshot base,
                                                        Committer committer,
                                                        WritableAbsoluteCapability us,
                                                        Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                        FileProperties newProps,
                                                        NetworkAccess network) {

        OpenedParent parent = openParent(getParentKey(us.rBaseKey));
        FromParent newParentBlock = parent.block.withProperties(newProps);
        CryptreeNode updated = new CryptreeNode(lastCommittedHash, isDirectory, bats, fromBaseKey, childrenOrData,
                PaddedCipherText.build(parent.key, newParentBlock, META_DATA_PADDING_BLOCKSIZE));
        return IpfsTransaction.call(us.owner,
                tid -> network.uploadChunk(base, committer, updated, us.owner, us.getMapKey(), getSigner(us.rBaseKey, us.wBaseKey.get(), entryWriter), tid),
                network.dhtClient);
    }

    public CompletableFuture<Snapshot> addMirrorBat(Snapshot base,
                                                    Committer committer,
                                                    WritableAbsoluteCapability us,
                                                    Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                    Optional<byte[]> streamSecret,
                                                    BatId mirrorBat,
                                                    boolean addToUs,
                                                    NetworkAccess network) {
        return addMirrorBat(base, committer, us, entryWriter, streamSecret, mirrorBat, addToUs, network, startWalk(us));
    }

    private CompletableFuture<Snapshot> addMirrorBat(Snapshot base,
                                                     Committer committer,
                                                     WritableAbsoluteCapability us,
                                                     Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                     Optional<byte[]> streamSecret,
                                                     BatId mirrorBat,
                                                     boolean addToUs,
                                                     NetworkAccess network,
                                                     Set<Location> seen) {
        List<BatId> ourBats;
        if (addToUs) {
            List<BatId> newBats = new ArrayList<>(bats);
            if (newBats.size() != 1)
                throw new IllegalStateException("Can't add mirror bat unless chunk has exactly 1 BAT!");
            newBats.add(mirrorBat);
            ourBats = newBats;
        } else
            ourBats = bats;
        SigningPrivateKeyAndPublicHash signer = getSigner(us.rBaseKey, us.wBaseKey.get(), entryWriter);
        List<Cid> fragments = childrenOrData.getFragments();
        return addMirrorBatToFragments(mirrorBat, fragments, childrenOrData.getBats(), us.owner, signer, network)
                .thenCompose(frags -> frags.equals(fragments) && ourBats.equals(bats) ? Futures.of(base) : IpfsTransaction.call(us.owner,
                                tid -> network.uploadChunk(base, committer, new CryptreeNode(lastCommittedHash, isDirectory,
                                        ourBats, fromBaseKey, childrenOrData.withFragments(frags),
                                        fromParentKey), us.owner, us.getMapKey(), signer, tid),
                                network.dhtClient)
                        .thenCompose(s -> getNextChunk(s, us, network, streamSecret, network.hasher)
                                .thenCompose(next -> {
                                    if (next.isPresent() && firstVisit(seen, next.get().capability)) {
                                        return next.get().fileAccess.addMirrorBat(s, committer, (WritableAbsoluteCapability) next.get().capability,
                                                entryWriter, streamSecret, mirrorBat, addToUs, network, seen);
                                    }
                                    return Futures.of(s);
                                }))
                );
    }

    private CompletableFuture<List<Cid>> addMirrorBatToFragments(BatId mirrorBat,
                                                                 List<Cid> fragments,
                                                                 List<BatWithId> bats,
                                                                 PublicKeyHash owner,
                                                                 SigningPrivateKeyAndPublicHash signer,
                                                                 NetworkAccess network) {
        if (fragments.isEmpty())
            return Futures.of(fragments);
        if (bats.isEmpty()) // don't add mirror bat unless fragments already have an inline bat
            return Futures.of(fragments);

        return network.dhtClient.downloadFragments(owner, fragments, bats, network.hasher, x -> {}, 1.0)
                .thenCompose(frags -> {
                    if (frags.size() != bats.size())
                        throw new IllegalStateException("Couldn't download all chunk fragments!");
                    List<BatId> rawBlockBats = Bat.getRawBlockBats(frags.get(0).fragment.data);
                    int nBats = rawBlockBats.size();
                    if (nBats == 1) {
                        List<Fragment> withMirrorBat = frags.stream()
                                .map(f -> new Fragment(addMirrorBat(f.fragment.data, bats.get(fragments.indexOf(f.hash.get())).bat, mirrorBat)))
                                .collect(Collectors.toList());
                        return IpfsTransaction.call(owner, tid -> network.uploadFragments(withMirrorBat, owner, signer, x -> {}, tid), network.dhtClient);
                    }
                    return Futures.of(fragments);
                });
    }

    private byte[] addMirrorBat(byte[] existing, Bat inlineBat, BatId mirrorBatId) {
        return ArrayOps.concat(Bat.createRawBlockPrefix(inlineBat, Optional.of(mirrorBatId)), Bat.removeRawBlockBatPrefix(existing));
    }

    public boolean isDirty(SymmetricKey baseKey) {
        if (isDirectory())
            return false;
        return getBaseBlock(baseKey).parentOrData.isDirty();
    }

    public CryptreeNode withHash(Multihash hash) {
        return new CryptreeNode(MaybeMultihash.of(hash), isDirectory, bats, fromBaseKey, childrenOrData, fromParentKey);
    }

    public CryptreeNode withMirrorBat(BatId mirrorBatId) {
        if (bats.size() != 1)
            throw new IllegalStateException("Can only add a mirror BAT to a cryptree node with 1 BAT.");
        ArrayList<BatId> newBats = new ArrayList<>(bats);
        newBats.add(mirrorBatId);
        return new CryptreeNode(lastCommittedHash, isDirectory, newBats, fromBaseKey, childrenOrData, fromParentKey);
    }

    public CryptreeNode withWriterLink(SymmetricKey baseKey, SymmetricLinkToSigner newWriterLink) {
        return withWriterLink(baseKey, Optional.of(newWriterLink));
    }

    public CryptreeNode withWriterLink(SymmetricKey baseKey, Optional<SymmetricLinkToSigner> newWriterLink) {
        FromBase newBaseBlock = getBaseBlock(baseKey).withSigner(newWriterLink);
        PaddedCipherText encryptedBaseBlock = PaddedCipherText.build(baseBlockKey(baseKey), newBaseBlock, BASE_BLOCK_PADDING_BLOCKSIZE);
        return new CryptreeNode(lastCommittedHash, isDirectory, bats, encryptedBaseBlock, childrenOrData, fromParentKey);
    }

    public CompletableFuture<DirAndChildren> withChildren(AbsoluteCapability us,
                                                          ChildrenLinks children,
                                                          NetworkAccess network,
                                                          SafeRandom random,
                                                          Hasher hasher) {
        return toWrite(us, children, network, random)
                .thenCompose(toWrite -> buildChildren(toWrite, baseBlockKey(us.rBaseKey), mirrorBatId(), random, hasher))
                .thenApply(encryptedChildren -> {
                    CryptreeNode cryptreeNode = new CryptreeNode(lastCommittedHash, isDirectory, bats, fromBaseKey, encryptedChildren.left, fromParentKey);
                    return new DirAndChildren(cryptreeNode, encryptedChildren.right);
                });
    }

    /** The child links as they're stored: in a restricted format directory, with each child's full key linked from
     *  ours, or sealed to us if all we have is our restricted key.
     */
    private CompletableFuture<ChildrenLinks> toWrite(AbsoluteCapability us,
                                                     ChildrenLinks children,
                                                     NetworkAccess network,
                                                     SafeRandom random) {
        Access access = open(us.rBaseKey).access;
        if (access == Access.FULL)
            return Futures.of(wrapFullKeys(us.rBaseKey, children));
        if (access == Access.LEGACY)
            return Futures.of(children);
        return getLinkedData(us.owner, us.rBaseKey, ChildrenLinks::fromCbor, network.hasher, network, x -> {})
                .thenApply(existing -> sealFullKeys(existing.sealKey
                        .orElseThrow(() -> new IllegalStateException("Directory has no sealing key")), children, random));
    }

    /** Child links in a restricted format directory hold the child's restricted key, and its full key under ours. */
    private static ChildrenLinks wrapFullKeys(SymmetricKey ourFullKey, ChildrenLinks children) {
        return children.withEntries(children.children.b().stream()
                .map(c -> c.cap.hasWrappedFullKey() ? c : c.withCap(c.cap.wrapFullKey(ourFullKey)))
                .collect(Collectors.toList()))
                .withSealKey(Optional.of(SealedKey.publicKey(ourFullKey)));
    }

    /** New children added through a restricted key, which can only seal their full keys to us. */
    private static ChildrenLinks sealFullKeys(byte[] ourPublicKey, ChildrenLinks children, SafeRandom random) {
        return children.withEntries(children.children.b().stream()
                .map(c -> c.cap.hasWrappedFullKey() ? c : c.withCap(c.cap.sealFullKey(ourPublicKey, random)))
                .collect(Collectors.toList()))
                .withSealKey(Optional.of(ourPublicKey));
    }

    private static CompletableFuture<Pair<FragmentedPaddedCipherText, List<FragmentWithHash>>> buildChildren(ChildrenLinks children,
                                                                                                             SymmetricKey rBaseKey,
                                                                                                             Optional<BatId> mirrorBat,
                                                                                                             SafeRandom random,
                                                                                                             Hasher hasher) {
        return FragmentedPaddedCipherText.build(rBaseKey, children, MIN_FRAGMENT_SIZE, Fragment.MAX_LENGTH, mirrorBat, random, hasher, false);
    }

    public <T> CompletableFuture<T> getLinkedData(PublicKeyHash owner,
                                                  SymmetricKey baseOrDataKey,
                                                  Function<CborObject, T> fromCbor,
                                                  Hasher h,
                                                  NetworkAccess network,
                                                  ProgressConsumer<Long> progress) {
        return childrenOrData.getAndDecrypt(owner, baseOrDataKey, fromCbor, h, network, progress);
    }

    public CryptreeNode withParentLink(SymmetricKey baseKey, RelativeCapability newParentLink) {
        return withParentLinkAndProperties(baseKey, newParentLink, getProperties(getParentKey(baseKey)));
    }

    public CryptreeNode withParentLinkAndProperties(SymmetricKey baseKey, RelativeCapability newParentLink, FileProperties newProps) {
        Access access = open(baseKey).access;
        SymmetricKey parentKey = getParentKey(baseKey);
        OpenedParent parent = openParent(parentKey);
        FromParent newParentBlock;
        if (access == Access.FULL) {
            if (hasUnverifiedParentKey(baseKey))
                throw new IllegalStateException("This folder's parent key wasn't linked from its full key. Copy it instead.");
            SymmetricKey parentLinkKey = isDirectory ? parentKey : baseKey;
            newParentBlock = new FromParent(Optional.empty(),
                    Optional.of(PaddedCipherText.build(parentLinkKey, newParentLink, META_DATA_PADDING_BLOCKSIZE)), newProps);
        } else if (access == Access.LEGACY)
            newParentBlock = new FromParent(Optional.of(newParentLink), Optional.empty(), newProps);
        else
            throw new IllegalStateException("This can't be moved through a link that hides where it is. Copy it instead.");
        return new CryptreeNode(lastCommittedHash, isDirectory, bats, fromBaseKey, childrenOrData,
                PaddedCipherText.build(parent.key, newParentBlock, META_DATA_PADDING_BLOCKSIZE));
    }

    /**
     *
     * @param rBaseKey
     * @return the mapkey of the next chunk of this file or folder if present
     */
    public CompletableFuture<Pair<byte[], Optional<Bat>>> getNextChunkLocation(SymmetricKey rBaseKey,
                                                                               Optional<byte[]> streamSecret,
                                                                               byte[] currentMapKey,
                                                                               Optional<Bat> currentBat,
                                                                               Hasher hasher) {
        // It is important to use the hash based subsequent chunk location generator if the first chunk is labelled as such
        // Otherwise we are vulnerable to a downgrade attack where a malicious user with a malicious client
        // could upload a file that claimed to be using the new hash based generator, but the sequential links did not
        if (streamSecret.isPresent())
            return FileProperties.calculateNextMapKey(streamSecret.get(), currentMapKey, currentBat, hasher);

        // Support directories or legacy files uploaded before hash based seeking was implemented
        RelativeCapability nextChunk = getBaseBlock(rBaseKey).nextChunk;
        return Futures.of(new Pair<>(nextChunk.getMapKey(), nextChunk.bat));
    }

    public CompletableFuture<Optional<RetrievedCapability>> getNextChunk(Snapshot version,
                                                                         AbsoluteCapability us,
                                                                         NetworkAccess network,
                                                                         Optional<byte[]> streamSecret,
                                                                         Hasher hasher) {
        return getNextChunkLocation(us.rBaseKey, streamSecret, us.getMapKey(), us.bat, hasher)
                .thenCompose(mapkeyAndBat -> {
                    AbsoluteCapability nextChunkCap = us.withMapKey(mapkeyAndBat.left, mapkeyAndBat.right);
                    return getNextChunk(version, nextChunkCap, network);
                });
    }

    public CompletableFuture<Optional<RetrievedCapability>> getNextChunk(Snapshot version,
                                                                         AbsoluteCapability nextChunkCap,
                                                                         NetworkAccess network) {
        return network.getMetadata(version.get(nextChunkCap.writer), nextChunkCap)
                .thenApply(faOpt -> faOpt.map(fa -> new RetrievedCapability(nextChunkCap, fa)));
    }

    /** The chunks of a folder visited by one walk along them. Each links to the next by a pointer its writer chose,
     *  which can lead back to one already visited. */
    public static Set<Location> startWalk(AbsoluteCapability first) {
        Set<Location> seen = new HashSet<>();
        seen.add(first.getLocation());
        return seen;
    }

    /** @return false where a walk comes back to a chunk it has already visited */
    public static boolean firstVisit(Set<Location> seen, AbsoluteCapability chunk) {
        synchronized (seen) {
            if (seen.add(chunk.getLocation()))
                return true;
        }
        LOG.warning("The chunks of a folder loop back on themselves, so it ends at the last one before");
        return false;
    }

    /** A link in a folder can lead back up to the one it is in, which would then be moved or rotated along with it */
    public static void checkBelow(AbsoluteCapability parent, AbsoluteCapability reached) {
        if (reached.getLocation().equals(parent.getLocation()))
            throw new IllegalStateException("A link in this folder leads back up to the one it is in, so it can't be moved or have access to it changed.");
    }

    public static IllegalStateException loopedFolder() {
        return new IllegalStateException("This folder's chunks loop back on themselves, so it can't be changed. It can still be deleted, or have write access to it revoked.");
    }

    private CompletableFuture<Optional<RetrievedCapability>> nextChunk(Snapshot version,
                                                                       AbsoluteCapability us,
                                                                       NetworkAccess network,
                                                                       Hasher hasher,
                                                                       Set<Location> seen,
                                                                       boolean complete) {
        return complete ?
                nextChunkToChange(version, us, network, hasher, seen) :
                nextDirChunk(version, us, network, hasher, seen);
    }

    /** The next chunk of a folder, or empty where it loops back to one this walk has already visited, as reads
     *  treat that as the end of the folder */
    private CompletableFuture<Optional<RetrievedCapability>> nextDirChunk(Snapshot version,
                                                                          AbsoluteCapability us,
                                                                          NetworkAccess network,
                                                                          Hasher hasher,
                                                                          Set<Location> seen) {
        return getNextChunkLocation(us.rBaseKey, Optional.empty(), us.getMapKey(), us.bat, hasher)
                .thenCompose(next -> {
                    AbsoluteCapability nextCap = us.withMapKey(next.left, next.right);
                    if (! firstVisit(seen, nextCap))
                        return Futures.of(Optional.empty());
                    return getNextChunk(version, nextCap, network);
                });
    }

    /** The next chunk of a folder being changed, which can't end where it loops: past that point is a chunk that
     *  holds other children, and writing a new one there would replace it */
    private CompletableFuture<Optional<RetrievedCapability>> nextChunkToChange(Snapshot version,
                                                                               AbsoluteCapability us,
                                                                               NetworkAccess network,
                                                                               Hasher hasher,
                                                                               Set<Location> seen) {
        return getNextChunkLocation(us.rBaseKey, Optional.empty(), us.getMapKey(), us.bat, hasher)
                .thenCompose(next -> {
                    AbsoluteCapability nextCap = us.withMapKey(next.left, next.right);
                    if (! firstVisit(seen, nextCap))
                        throw loopedFolder();
                    return getNextChunk(version, nextCap, network)
                            .thenCompose(chunk -> (chunk.isPresent() ? Futures.of(false) : network.namesNode(version, nextCap))
                                    .thenApply(unreadable -> {
                                        if (unreadable)
                                            throw new IllegalStateException("Couldn't read a chunk of this folder, so there may be more in it");
                                        return chunk;
                                    }));
                });
    }

    public static class CapAndSigner {
        public final WritableAbsoluteCapability cap;
        public final SigningPrivateKeyAndPublicHash signer;

        public CapAndSigner(WritableAbsoluteCapability cap, SigningPrivateKeyAndPublicHash signer) {
            if (! cap.writer.equals(signer.publicKeyHash))
                throw new IllegalStateException("Signer doesn't match writer!");
            this.cap = cap;
            this.signer = signer;
        }

        public CapAndSigner withCap(WritableAbsoluteCapability newCap) {
            return new CapAndSigner(newCap, signer);
        }
    }

    private CompletableFuture<Pair<Snapshot, CapAndSigner>> generateNewChildCap(
            CapAndSigner currentChild,
            CapAndSigner currentParent,
            CapAndSigner newParent,
            boolean rotateSigner,
            Map<PublicKeyHash, PublicKeyHash> rotatedSigners,
            NetworkAccess network,
            Crypto crypto,
            Snapshot version,
            Committer committer) {
        SymmetricKey baseRead = SymmetricKey.random();
        SymmetricKey baseWrite = SymmetricKey.random();
        byte[] newMapKey = crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH);
        Optional<Bat> newBat = Optional.of(Bat.random(crypto.random));
        if (currentChild.cap.writer.equals(currentParent.cap.writer)) {
            WritableAbsoluteCapability newChildCap = new WritableAbsoluteCapability(currentChild.cap.owner,
                    newParent.cap.writer, newMapKey, newBat, baseRead, baseWrite);
            return Futures.of(new Pair<>(version, newParent.withCap(newChildCap)));
        }

        if (! rotateSigner) {
            WritableAbsoluteCapability newChildCap = new WritableAbsoluteCapability(currentChild.cap.owner,
                    currentChild.cap.writer, newMapKey, newBat, baseRead, baseWrite);
            return Futures.of(new Pair<>(version, currentChild.withCap(newChildCap)));
        }
        SigningKeyPair newSignerPair = SigningKeyPair.randomWriter(crypto);
        return initAndAuthoriseSigner(currentChild.cap.owner, newParent.signer, newSignerPair, network, version, committer)
                .thenApply(p -> {
                    rotatedSigners.put(currentChild.cap.writer, p.right.publicKeyHash);
                    return new Pair<>(p.left, new CapAndSigner(new WritableAbsoluteCapability(currentChild.cap.owner,
                            p.right.publicKeyHash, newMapKey, newBat, baseRead, baseWrite), p.right));
                });
    }

    public static CompletableFuture<Pair<Snapshot, SigningPrivateKeyAndPublicHash>> initAndAuthoriseSigner(
            PublicKeyHash owner,
            SigningPrivateKeyAndPublicHash parentSigner,
            SigningKeyPair newSignerPair,
            NetworkAccess network,
            Snapshot version,
            Committer committer) {
        return IpfsTransaction.call(owner,
                tid -> network.dhtClient.putSigningKey(owner, parentSigner, newSignerPair.publicSigningKey, network.hasher, tid)
                        .thenCompose(newSignerHash -> {
                            SigningPrivateKeyAndPublicHash newSigner =
                                    new SigningPrivateKeyAndPublicHash(newSignerHash, newSignerPair.secretSigningKey);
                            CommittedWriterData cwd = version.get(parentSigner);
                            return OwnerProof.build(newSigner, parentSigner.publicKeyHash)
                                    .thenCompose(proof -> cwd.props.get().addOwnedKeyAndCommit(owner, parentSigner, proof, cwd.hash, cwd.sequence, network, committer, tid))
                                    .thenCompose(v -> WriterData.createEmpty(owner, newSigner, network.dhtClient,
                                                    network.hasher, tid)
                                            .thenCompose(wd -> committer.commit(owner, newSigner, wd, new CommittedWriterData(MaybeMultihash.empty(), Optional.empty(), Optional.empty()), tid))
                                            .thenApply(s -> new Pair<>(version.mergeAndOverwriteWith(v).mergeAndOverwriteWith(s), newSigner)));
                        }), network.dhtClient);
    }

    public static CompletableFuture<Snapshot> deAuthoriseSigner(
            PublicKeyHash owner,
            SigningPrivateKeyAndPublicHash parentSigner,
            PublicKeyHash signer,
            NetworkAccess network,
            Snapshot version,
            Committer committer) {
        PublicKeyHash parentWriter = parentSigner.publicKeyHash;
        CommittedWriterData cwd = version.get(parentSigner);
        return IpfsTransaction.call(owner, tid -> cwd.props.get().removeOwnedKey(owner, parentSigner, signer,
                network.dhtClient, network.hasher)
                .thenCompose(wd -> wd.equals(cwd.props.get()) ?
                        Futures.of(version) :
                        committer.commit(owner, parentSigner, wd, cwd, tid)), network.dhtClient)
                .thenApply(committed -> version.withVersion(parentWriter, committed.get(parentWriter)));
    }

    /** Rotate the base read key, base write key, map key and signing key of a file or directory recursively
     *  This operation requires size(file/subtree)/1000 free space to complete
     *
     * @param rotatedSigners collects the new signer of each nested writing space whose signer is rotated
     * @param network
     * @param crypto
     * @param version
     * @param committer
     * @return
     */
    public CompletableFuture<Pair<Snapshot, WritableAbsoluteCapability>> rotateAllKeys(
            boolean isFirstChunk,
            CapAndSigner us,
            CapAndSigner newUs,
            CapAndSigner parent,
            CapAndSigner newParent,
            Optional<RelativeCapability> firstChunkOrParentCap,
            Optional<byte[]> fileStreamSecret,
            Optional<BatId> mirrorBat,
            boolean rotateSigner,
            Map<PublicKeyHash, PublicKeyHash> rotatedSigners,
            NetworkAccess network,
            Crypto crypto,
            Snapshot version,
            Committer committer) {
        Listings listings = new Listings(new HashSet<>(), version, network, parent.cap);
        listings.firstVisit(us.cap);
        return rotateAllKeys(isFirstChunk, us, newUs, parent, newParent, firstChunkOrParentCap, fileStreamSecret, mirrorBat,
                rotateSigner, rotatedSigners, Optional.empty(), listings, network, crypto, version, committer);
    }

    /** The directory listings of a subtree, each fetched as soon as its parent's arrives.
     *  The rotation itself is sequential, as each commit builds on the last, so without this it
     *  waits for every directory in turn rather than once per level of the tree.
     *  Listings are of the tree before the rotation, which leaves the old nodes in place until it finishes.
     */
    private static class Listings {
        private final Map<ByteArrayWrapper, CompletableFuture<Set<RetrievedCapability>>> byMapKey = new ConcurrentHashMap<>();
        private final Map<ByteArrayWrapper, CompletableFuture<Optional<RetrievedCapability>>> nextChunks = new ConcurrentHashMap<>();
        // a chunk can be reached again through a next chunk or child link that leads back up the tree
        private final Set<Location> visited;
        private final Snapshot version;
        private final NetworkAccess network;
        private final AbsoluteCapability parent;

        Listings(Set<Location> visited, Snapshot version, NetworkAccess network, AbsoluteCapability parent) {
            this.visited = visited;
            this.version = version;
            this.network = network;
            this.parent = parent;
        }

        boolean firstVisit(AbsoluteCapability cap) {
            checkBelow(parent, cap);
            return CryptreeNode.firstVisit(visited, cap);
        }

        CompletableFuture<Set<RetrievedCapability>> get(CryptreeNode dir, AbsoluteCapability cap) {
            ByteArrayWrapper key = new ByteArrayWrapper(cap.getMapKey());
            CompletableFuture<Set<RetrievedCapability>> existing = byMapKey.get(key);
            if (existing != null)
                return existing;
            CompletableFuture<Set<RetrievedCapability>> res = new CompletableFuture<>();
            existing = byMapKey.putIfAbsent(key, res);
            if (existing != null)
                return existing;
            Futures.asyncExceptionally(() -> version.withWriter(cap.owner, cap.writer, network)
                            .thenCompose(v -> dir.getDirectChildren(network, cap, v)),
                    Futures::errored)
                    .whenComplete((children, t) -> {
                        if (t != null) {
                            res.completeExceptionally(t);
                            return;
                        }
                        res.complete(children);
                        // only a prefetch, so a failure here is left for the rotation to meet when it gets there
                        try {
                            for (RetrievedCapability child : children)
                                if (child.fileAccess.isDirectory()) {
                                    get(child.fileAccess, child.capability);
                                    prefetchNextChunk(child.fileAccess, child.capability);
                                }
                        } catch (Throwable e) {
                            LOG.log(java.util.logging.Level.FINE, "Couldn't prefetch below a directory being rotated", e);
                        }
                    });
            return res;
        }

        private void prefetchNextChunk(CryptreeNode dir, AbsoluteCapability cap) {
            FileProperties props = dir.getProperties(dir.getParentKey(cap.rBaseKey));
            dir.getNextChunkLocation(cap.rBaseKey, props.streamSecret, cap.getMapKey(), cap.bat, network.hasher)
                    .thenAccept(next -> {
                        AbsoluteCapability nextCap = cap.withMapKey(next.left, next.right);
                        nextChunks.putIfAbsent(new ByteArrayWrapper(nextCap.getMapKey()),
                                version.withWriter(cap.owner, cap.writer, network)
                                        .thenCompose(v -> dir.getNextChunk(v, nextCap, network)));
                    });
        }

        CompletableFuture<Optional<RetrievedCapability>> nextChunk(CryptreeNode chunk, Snapshot current, AbsoluteCapability nextChunkCap, boolean inTree) {
            CompletableFuture<Optional<RetrievedCapability>> prefetched = nextChunks.remove(new ByteArrayWrapper(nextChunkCap.getMapKey()));
            // a tree's node that is there but can't be read isn't the end, as the children after it would be dropped
            return (prefetched != null ? prefetched : chunk.getNextChunk(current, nextChunkCap, network))
                    .thenCompose(next -> next.isPresent() || ! inTree ? Futures.of(next) :
                            network.readAgain(Collections.singletonList(nextChunkCap), current)
                                    .thenApply(l -> l.stream().findFirst()));
        }
    }

    private CompletableFuture<Pair<Snapshot, WritableAbsoluteCapability>> rotateAllKeys(
            boolean isFirstChunk,
            CapAndSigner us,
            CapAndSigner newUs,
            CapAndSigner parent,
            CapAndSigner newParent,
            Optional<RelativeCapability> firstChunkOrParentCap,
            Optional<byte[]> fileStreamSecret,
            Optional<BatId> mirrorBat,
            boolean rotateSigner,
            Map<PublicKeyHash, PublicKeyHash> rotatedSigners,
            Optional<Pair<byte[], Integer>> treeNode,
            Listings listings,
            NetworkAccess network,
            Crypto crypto,
            Snapshot version,
            Committer committer) {
        if (treeNode.isPresent() || ! isFirstChunk)
            return rotateKeysWithTree(isFirstChunk, us, newUs, parent, newParent, firstChunkOrParentCap, fileStreamSecret, mirrorBat,
                    rotateSigner, rotatedSigners, treeNode, listings, network, crypto, version, committer);
        return isDirTree(us.cap, network).thenCompose(isTree -> ! isTree ?
                rotateKeysWithTree(isFirstChunk, us, newUs, parent, newParent, firstChunkOrParentCap, fileStreamSecret, mirrorBat,
                        rotateSigner, rotatedSigners, Optional.empty(), listings, network, crypto, version, committer) :
                DirTree.forRotation(us.cap, version, committer, us.signer, network, crypto.random, crypto.hasher)
                        // a DirTree keeps its form, under a new secret, with each node rewritten at the same index
                        .thenCompose(p -> p.right.rotateKeysWithTree(isFirstChunk, us, newUs, parent, newParent, firstChunkOrParentCap,
                                fileStreamSecret, mirrorBat, rotateSigner, rotatedSigners,
                                Optional.of(new Pair<>(crypto.random.randomBytes(32), 0)),
                                p.right.committedHash().equals(committedHash()) ? listings : new Listings(listings.visited, p.left, network, listings.parent),
                                network, crypto, p.left, committer)));
    }

    private CompletableFuture<Pair<Snapshot, WritableAbsoluteCapability>> rotateKeysWithTree(
            boolean isFirstChunk,
            CapAndSigner us,
            CapAndSigner newUs,
            CapAndSigner parent,
            CapAndSigner newParent,
            Optional<RelativeCapability> firstChunkOrParentCap,
            Optional<byte[]> fileStreamSecret,
            Optional<BatId> mirrorBat,
            boolean rotateSigner,
            Map<PublicKeyHash, PublicKeyHash> rotatedSigners,
            Optional<Pair<byte[], Integer>> tree,
            Listings listings,
            NetworkAccess network,
            Crypto crypto,
            Snapshot version,
            Committer committer) {
        // If our new signer is different from the parent signer then we first need to add the new signer as an owned
        // key to authorise it to write to our storage. We also need to keep track of old signing keys to remove
        // at the end

        FileProperties props = getProperties(getParentKey(us.cap.rBaseKey));
        return getNextChunkLocation(us.cap.rBaseKey, props.streamSecret,
                us.cap.getMapKey(), us.cap.bat, crypto.hasher)
        .thenCompose(nextMapKeyAndBat -> {
            WritableAbsoluteCapability nextChunkCap = us.cap.withMapKey(nextMapKeyAndBat.left, nextMapKeyAndBat.right);
            Optional<byte[]> streamSecret = !isFirstChunk ?
                    fileStreamSecret :
                    isDirectory ?
                            Optional.empty() :
                            Optional.of(crypto.random.randomBytes(32));
            CompletableFuture<Pair<byte[], Optional<Bat>>> newNextChunkMapKeyFut = tree.isPresent() ?
                    DirTree.locationOf(tree.get().left, tree.get().right + 1, newUs.cap.bat.isPresent(), crypto.hasher) :
                    streamSecret.map(stream ->
                    FileProperties.calculateNextMapKey(stream, newUs.cap.getMapKey(), newUs.cap.bat, crypto.hasher))
                    .orElseGet(() -> Futures.of(new Pair<>(crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH), Optional.of(Bat.random(crypto.random)))));

            return newNextChunkMapKeyFut.thenCompose(newNextChunkMapKeyAndBat -> {
                WritableAbsoluteCapability newNextChunkCap = newUs.cap.withMapKey(newNextChunkMapKeyAndBat.left, newNextChunkMapKeyAndBat.right);
                SymmetricKey newParentKey = isFirstChunk ? SymmetricKey.random() : firstChunkOrParentCap.get().rBaseKey;
                // only first chunks have a link to their parent
                Optional<RelativeCapability> newParentCap = isFirstChunk ?
                        firstChunkOrParentCap.map(cap -> cap.withWritingKey(
                                newParent.cap.writer.equals(newUs.cap.writer) ?
                                        Optional.empty() : Optional.of(newParent.cap.writer))) :
                        Optional.empty();

                Optional<RelativeCapability> childCapToUs = isFirstChunk ?
                        Optional.of(new RelativeCapability(Optional.empty(), newUs.cap.getMapKey(), newUs.cap.bat, newParentKey, Optional.empty())) :
                        firstChunkOrParentCap;

                // a file that fits in one chunk has no next chunk, and looking for one is a round trip per file
                boolean singleChunkFile = isFirstChunk && ! isDirectory() && props.streamSecret.isPresent() && props.hasSupportedChunkSize() && props.chunkCount() <= 1;
                // do for subsequent chunks first
                return version.withWriter(us.cap.owner, us.cap.writer, network)
                        .thenCompose(s -> (singleChunkFile ?
                                Futures.of(Optional.<RetrievedCapability>empty()) :
                                listings.nextChunk(this, s, nextChunkCap, tree.isPresent()))
                                .thenCompose(opt -> {
                                    // the rotated folder ends where the old one looped
                                    if (!opt.isPresent() || ! listings.firstVisit(nextChunkCap))
                                        return Futures.of(new Pair<>(s, newNextChunkCap));
                                    return opt.get().fileAccess.rotateAllKeys(false,
                                            us.withCap(nextChunkCap),
                                            newUs.withCap(newNextChunkCap),
                                            parent,
                                            newParent,
                                            childCapToUs,
                                            streamSecret,
                                            mirrorBat,
                                            rotateSigner,
                                            rotatedSigners,
                                            tree.map(t -> new Pair<>(t.left, t.right + 1)),
                                            listings,
                                            network,
                                            crypto,
                                            s,
                                            committer);
                                })).thenCompose(nextChunk -> {
                            if (isDirectory()) {
                                // each new link with the old link's location, as a tree keeps a child under its link's name
                                Set<Pair<ByteArrayWrapper, NamedAbsoluteCapability>> empty = Collections.emptySet();
                                return listings.get(this, us.cap)
                                        .thenCompose(children -> Futures.reduceAll(children,
                                                new Pair<>(nextChunk.left, empty),
                                                (p, c) -> {
                                                    if (! listings.firstVisit(c.capability))
                                                        return Futures.of(p);
                                                    SigningPrivateKeyAndPublicHash childSigner = c.fileAccess.getSigner(
                                                            c.capability.rBaseKey,
                                                            c.capability.wBaseKey.get(),
                                                            Optional.of(us.signer));
                                                    CapAndSigner child = new CapAndSigner((WritableAbsoluteCapability) c.capability,
                                                            childSigner);
                                                    return generateNewChildCap(child, us, newUs, rotateSigner, rotatedSigners, network, crypto, p.left, committer)
                                                            .thenCompose(newChild -> c.fileAccess.rotateAllKeys(
                                                                    true,
                                                                    child,
                                                                    newChild.right,
                                                                    us,
                                                                    newUs,
                                                                    childCapToUs,
                                                                    Optional.empty(),
                                                                    mirrorBat,
                                                                    rotateSigner,
                                                                    rotatedSigners,
                                                                    Optional.empty(),
                                                                    listings,
                                                                    network,
                                                                    crypto,
                                                                    newChild.left,
                                                                    committer)
                                                                    .thenApply(updatedChild -> new Pair<>(updatedChild.left,
                                                                            Stream.concat(p.right.stream(),
                                                                                    Stream.of(new Pair<>(new ByteArrayWrapper(c.capability.getMapKey()),
                                                                                            new NamedAbsoluteCapability(c.getProperties().name,
                                                                                            updatedChild.right,
                                                                                            Optional.of(c.getProperties().isDirectory),
                                                                                            Optional.of(c.getProperties().mimeType),
                                                                                            Optional.of(c.getProperties().created)))))
                                                                                    .collect(Collectors.toSet()))));
                                                },
                                                (x, y) -> new Pair<>(x.left.merge(y.left),
                                                        Stream.concat(x.right.stream(), y.right.stream()).collect(Collectors.toSet()))))
                                        .thenCompose(newChildCaps -> {
                                            // Now rotate the current chunk, with the new child pointers
                                            Optional<SigningPrivateKeyAndPublicHash> signer = !isFirstChunk |
                                                    newUs.cap.writer.equals(newParent.cap.writer) ?
                                                    Optional.empty() :
                                                    Optional.of(newUs.signer);
                                            RelativeCapability nextChunkRel = RelativeCapability.buildSubsequentChunk(
                                                    nextChunk.right.getMapKey(), nextChunk.right.bat, newUs.cap.rBaseKey);
                                            Map<ByteArrayWrapper, NamedRelativeCapability> byOldLocation = new HashMap<>();
                                            for (Pair<ByteArrayWrapper, NamedAbsoluteCapability> p : newChildCaps.right) {
                                                NamedAbsoluteCapability n = p.right;
                                                byOldLocation.put(p.left, new NamedRelativeCapability(n.name, newUs.cap.relativise(n.cap), n.isDir, n.mimetype, n.created));
                                            }
                                            CompletableFuture<ChildrenLinks> newLinks = tree.isEmpty() ?
                                                    Futures.of(new ChildrenLinks(new ArrayList<>(byOldLocation.values()))) :
                                                    getLinkedData(us.cap.owner, baseBlockKey(us.cap.rBaseKey), ChildrenLinks::fromCbor, crypto.hasher, network, x -> {})
                                                            .thenApply(old -> old.tree
                                                                    .orElseThrow(() -> new IllegalStateException("Directory tree node has no tree node")))
                                                            .thenApply(old -> old.withEntryList(openChildren(us.cap.rBaseKey, old.entries))
                                                                    .withEntries(byOldLocation, us.cap, newUs.cap))
                                                            .thenApply(d -> new ChildrenLinks(isFirstChunk ? d.withSecret(tree.get().left) : d));
                                            return newLinks.thenCompose(links -> createDir(MaybeMultihash.empty(), newUs.cap.rBaseKey,
                                                    newUs.cap.wBaseKey.get(), signer, props, newParentCap, Optional.empty(), newParentKey,
                                                    nextChunkRel, links, newUs.cap.bat, mirrorBat, keepsPrePathlessLinksFormat(us.cap.rBaseKey), crypto.random, crypto.hasher))
                                                    .thenCompose(newUsDir ->
                                                            IpfsTransaction.call(us.cap.owner, tid -> newUsDir.commit(newChildCaps.left,
                                                                    committer, newUs.cap, newUs.signer, network, tid), network.dhtClient));
                                        });
                            } else {
                                Optional<SymmetricLinkToSigner> signerLink = !isFirstChunk |
                                        newUs.cap.writer.equals(newParent.cap.writer) ?
                                        Optional.empty() :
                                        Optional.of(SymmetricLinkToSigner.fromPair(newUs.cap.wBaseKey.get(), newUs.signer));
                                SymmetricKey dataKey = getDataKey(us.cap.rBaseKey).makeDirty();
                                CryptreeNode newFileChunk = createFile(MaybeMultihash.empty(), signerLink, newUs.cap.rBaseKey,
                                        dataKey,
                                        streamSecret.map(props::withNewStreamSecret).orElse(props),
                                        this.childrenOrData, newParentCap, Optional.empty(), RelativeCapability.buildSubsequentChunk(
                                                nextChunk.right.getMapKey(), nextChunk.right.bat, nextChunk.right.rBaseKey),
                                        newUs.cap.bat, mirrorBat, keepsPrePathlessLinksFormat(us.cap.rBaseKey), crypto.random);
                                return IpfsTransaction.call(us.cap.owner, tid -> newFileChunk.commit(nextChunk.left,
                                        committer, newUs.cap, newUs.signer, network, tid), network.dhtClient);
                            }
                        }).thenApply(v -> new Pair<>(v, newUs.cap));
            });
        });
    }

    /** Rewrite this chunk into the restricted format, keeping its keys, map key and bats, and its data or children. */
    public CompletableFuture<Snapshot> upgradeToRestrictedFormat(Snapshot base,
                                                                 Committer committer,
                                                                 WritableAbsoluteCapability us,
                                                                 SigningPrivateKeyAndPublicHash signer,
                                                                 NetworkAccess network,
                                                                 Crypto crypto) {
        Access access = open(us.rBaseKey).access;
        if (access == Access.FULL || access == Access.RESTRICTED)
            return Futures.of(base);
        if (access != Access.LEGACY)
            throw new IllegalStateException("Upgrading a node needs its full key");
        SymmetricKey full = us.rBaseKey;
        SymmetricKey restricted = full.derive(RESTRICTED);
        FromBase b = getBaseBlock(full);
        FromParent p = getParentBlock(getParentKey(full));
        if (! isDirectory) {
            FromBase newBase = new FromBase(b.parentOrData, b.signer, b.nextChunk.withBaseKey(restricted),
                    Optional.of(SymmetricLink.fromPair(full, b.parentOrData)));
            FromParent newParent = new FromParent(Optional.empty(),
                    p.parentLink.map(l -> PaddedCipherText.build(full, l, META_DATA_PADDING_BLOCKSIZE)), p.properties);
            CryptreeNode upgraded = new CryptreeNode(lastCommittedHash, false, bats,
                    PaddedCipherText.build(restricted, newBase, BASE_BLOCK_PADDING_BLOCKSIZE), childrenOrData,
                    PaddedCipherText.build(restricted, newParent, META_DATA_PADDING_BLOCKSIZE));
            return IpfsTransaction.call(us.owner, tid -> upgraded.commit(base, committer, us, signer, network, tid), network.dhtClient);
        }
        SymmetricKey parentKey = b.parentOrData;
        SymmetricKey propertiesKey = parentKey.derive(PROPERTIES);
        FromBase newBase = new FromBase(propertiesKey, b.signer, b.nextChunk.withBaseKey(restricted),
                Optional.of(SymmetricLink.fromPair(full, parentKey)));
        FromParent newParent = new FromParent(Optional.empty(),
                p.parentLink.map(l -> PaddedCipherText.build(parentKey, l, META_DATA_PADDING_BLOCKSIZE)), p.properties);
        // a tree node keeps its place in the tree
        return DirTree.links(this, us, network)
                .thenCompose(links -> links.tree.isPresent() ?
                        Futures.of(links) :
                        getDirectChildren(us, base, network).thenApply(ChildrenLinks::new))
                .thenCompose(children -> buildChildren(wrapFullKeys(full, children), restricted,
                        mirrorBatId(), crypto.random, crypto.hasher))
                .thenCompose(children -> IpfsTransaction.call(us.owner,
                        tid -> new DirAndChildren(new CryptreeNode(lastCommittedHash, true, bats,
                                PaddedCipherText.build(restricted, newBase, BASE_BLOCK_PADDING_BLOCKSIZE), children.left,
                                PaddedCipherText.build(propertiesKey, newParent, META_DATA_PADDING_BLOCKSIZE)), children.right)
                                .commit(base, committer, us, signer, network, tid),
                        network.dhtClient));
    }

    public Optional<BatId> mirrorBatId() {
        if (bats.size() < 2)
            return Optional.empty();
        return Optional.of(bats.get(bats.size() - 1));
    }

    public CompletableFuture<Snapshot> cleanAndCommit(Snapshot current,
                                                      Committer committer,
                                                      WritableAbsoluteCapability cap,
                                                      WritableAbsoluteCapability newCap,
                                                      Optional<byte[]> streamSecret,
                                                      Optional<byte[]> newStreamSecret,
                                                      SigningPrivateKeyAndPublicHash writer,
                                                      SymmetricKey newDataKey,
                                                      Location parentLocation,
                                                      Optional<Bat> parentBat,
                                                      SymmetricKey parentParentKey,
                                                      NetworkAccess network,
                                                      Crypto crypto) {
        FileProperties props = getProperties(cap.rBaseKey);
        Optional<byte[]> finalNewSecret = streamSecret.map(x -> newStreamSecret
                .orElseGet(() -> crypto.random.randomBytes(32)));
        FileProperties updatedFileProperties = finalNewSecret
                .map(ns -> props.withNewStreamSecret(ns))
                .orElse(props);
        return getNextChunkLocation(cap.rBaseKey, streamSecret, cap.getMapKey(), cap.bat, crypto.hasher)
                .thenCompose(nextMapKey -> {
                    WritableAbsoluteCapability nextCap = cap.withMapKey(nextMapKey.left, nextMapKey.right);
                    return getNextChunkLocation(cap.rBaseKey, finalNewSecret, newCap.getMapKey(), newCap.bat, crypto.hasher).thenCompose(newNextMapKey -> {
                        WritableAbsoluteCapability newNextCap = cap.withMapKey(newNextMapKey.left, newNextMapKey.right);

                        return retriever(cap.rBaseKey, streamSecret, cap.getMapKey(), cap.bat, crypto.hasher)
                                .thenCompose(retriever ->
                                        retriever.getFile(current.get(writer), network, crypto, cap, streamSecret, props.size,
                                                props.dataChunkSize(), committedHash(), 1, x -> {})
                                                .thenCompose(data -> {
                                                    int chunkSize = (int) Math.min(props.size, props.dataChunkSize());
                                                    byte[] chunkData = new byte[chunkSize];
                                                    return data.readIntoArray(chunkData, 0, chunkSize)
                                                            .thenCompose(read -> {
                                                                byte[] nonce = cap.rBaseKey.createNonce();
                                                                byte[] mapKey = newCap.getMapKey();

                                                                Chunk chunk = new Chunk(chunkData, newDataKey, mapKey, nonce);
                                                                LocatedChunk locatedChunk = new LocatedChunk(newCap.getLocation(), newCap.bat, lastCommittedHash, chunk);

                                                                return FileUploader.uploadChunk(current, committer, writer, updatedFileProperties, parentLocation,
                                                                        parentBat, parentParentKey, cap.rBaseKey, locatedChunk,
                                                                        newNextCap.getLocation(), newNextCap.bat,
                                                                        getWriterLink(cap.rBaseKey), mirrorBatId(), keepsPrePathlessLinksFormat(cap.rBaseKey),
                                                                        crypto.random, crypto.hasher, network, x -> {});
                                                            });
                                                }).thenCompose(updated -> network.getMetadata(updated.get(nextCap.writer), nextCap)
                                                .thenCompose(mOpt -> {
                                                    if (!mOpt.isPresent())
                                                        return CompletableFuture.completedFuture(updated);
                                                    return mOpt.get().cleanAndCommit(updated, committer, nextCap, newNextCap,
                                                            streamSecret, updatedFileProperties.streamSecret, writer, newDataKey,
                                                            parentLocation, parentBat, parentParentKey, network, crypto)
                                                            .thenCompose(snapshot ->
                                                                    IpfsTransaction.call(cap.owner, tid -> network.deleteChunk(snapshot, committer, mOpt.get(),
                                                                            cap.owner, nextCap.getMapKey(), writer, tid), network.dhtClient));
                                                })));
                    });
                });
    }

    public CompletableFuture<Snapshot> addChildrenAndCommit(Snapshot current,
                                                            Committer committer,
                                                            List<NamedRelativeCapability> targetCAPs,
                                                            WritableAbsoluteCapability us,
                                                            SigningPrivateKeyAndPublicHash signer,
                                                            Optional<BatId> mirrorBat,
                                                            NetworkAccess network,
                                                            Crypto crypto) {
        if (targetCAPs.isEmpty())
            return Futures.of(current);
        return changesAsTree(us, network).thenCompose(asTree -> asTree ?
                DirTree.forWrite(us, current, committer, signer, network, crypto.random, crypto.hasher)
                        .thenCompose(t -> t.isPresent() ?
                                t.get().right.add(t.get().left, committer, targetCAPs, us, signer, crypto.random, crypto.hasher) :
                                addChildrenToChunks(current, committer, targetCAPs, us, signer, mirrorBat, network, crypto, startWalk(us))) :
            addChildrenToChunks(current, committer, targetCAPs, us, signer, mirrorBat, network, crypto, startWalk(us)));
    }

    private CompletableFuture<Snapshot> addChildrenToChunks(Snapshot current,
                                                            Committer committer,
                                                            List<NamedRelativeCapability> targetCAPs,
                                                            WritableAbsoluteCapability us,
                                                            SigningPrivateKeyAndPublicHash signer,
                                                            Optional<BatId> mirrorBat,
                                                            NetworkAccess network,
                                                            Crypto crypto,
                                                            Set<Location> seen) {
        if (targetCAPs.isEmpty())
            return Futures.of(current);
        // This assumes that the new child names do not already exist in this dir
        // Make sure subsequent blobs use a different transaction to obscure linkage of different parts of this dir
        return getDirectChildren(us, current, network).thenCompose(children -> {
            if (children.size() + targetCAPs.size() > getMaxChildLinksPerBlob()) {
                return nextChunkToChange(current, us, network, crypto.hasher, seen).thenCompose(nextMetablob -> {

                    if (nextMetablob.isPresent()) {
                        AbsoluteCapability nextPointer = nextMetablob.get().capability;
                        CryptreeNode nextBlob = nextMetablob.get().fileAccess;
                        return nextBlob.addChildrenToChunks(current, committer, targetCAPs,
                                nextPointer.toWritable(us.wBaseKey.get()), signer, mirrorBat, network, crypto, seen);
                    } else {
                        // first fill this directory, then overflow into a new one
                        int freeSlots = getMaxChildLinksPerBlob() - children.size();
                        List<NamedRelativeCapability> addToUs = targetCAPs.subList(0, freeSlots);
                        List<NamedRelativeCapability> addToNext = targetCAPs.subList(freeSlots, targetCAPs.size());
                        return (addToUs.isEmpty() ?
                                CompletableFuture.completedFuture(current) :
                                addChildrenToChunks(current, committer, addToUs, us, signer, mirrorBat, network, crypto, seen))
                                .thenCompose(newBase -> {
                                    // create and upload new metadata blob
                                    SymmetricKey nextSubfoldersKey = us.rBaseKey;
                                    SymmetricKey ourParentKey = hasUnverifiedParentKey(us.rBaseKey) ? SymmetricKey.random() : getParentKey(us.rBaseKey);
                                    Optional<RelativeCapability> parentCap = getParentCapability(us.rBaseKey);
                                    RelativeCapability nextChunk = RelativeCapability.buildSubsequentChunk(
                                            crypto.random.randomBytes(32), Optional.of(Bat.random(crypto.random)), nextSubfoldersKey);
                                    List<NamedRelativeCapability> addToNextChunk = addToNext.stream()
                                            .limit(getMaxChildLinksPerBlob())
                                            .collect(Collectors.toList());
                                    List<NamedRelativeCapability> remaining = addToNext.stream()
                                            .skip(getMaxChildLinksPerBlob())
                                            .collect(Collectors.toList());
                                    boolean restricted = isRestrictedKey(us.rBaseKey);
                                    // through a restricted key, start the next chunk empty, so its children are sealed as they're added
                                    List<NamedRelativeCapability> addToNextAfterCreation = restricted ? addToNext : remaining;
                                    return getNextChunkLocation(us.rBaseKey, Optional.empty(), null, Optional.empty(), null)
                                            .thenCompose(nextMapKeyAndBat -> (restricted ?
                                                    getLinkedData(us.owner, us.rBaseKey, ChildrenLinks::fromCbor, network.hasher, network, x -> {})
                                                            .thenCompose(ours -> createRestrictedDirChunk(nextSubfoldersKey, ourParentKey, nextChunk,
                                                                    ours.sealKey.get(), ChildrenLinks.empty(), nextMapKeyAndBat.right, mirrorBat, crypto.random, crypto.hasher)) :
                                                    CryptreeNode.createDir(MaybeMultihash.empty(), nextSubfoldersKey,
                                                    null, Optional.empty(), FileProperties.EMPTY, parentCap, Optional.empty(),
                                                    ourParentKey, nextChunk, new ChildrenLinks(addToNextChunk), nextMapKeyAndBat.right, mirrorBat,
                                                    keepsPrePathlessLinksFormat(us.rBaseKey), crypto.random, crypto.hasher))
                                                    .thenCompose(next -> {
                                                        WritableAbsoluteCapability nextPointer = new WritableAbsoluteCapability(us.owner,
                                                                us.writer, nextMapKeyAndBat.left, nextMapKeyAndBat.right, nextSubfoldersKey, us.wBaseKey.get());
                                                        return IpfsTransaction.call(us.owner,
                                                                tid -> next.commit(newBase, committer, nextPointer, signer, network, tid)
                                                                        .thenCompose(updatedBase ->
                                                                                network.getMetadata(updatedBase.get(nextPointer.writer), nextPointer)
                                                                                        .thenCompose(nextOpt -> nextOpt.get().
                                                                                                addChildrenToChunks(updatedBase, committer, addToNextAfterCreation,
                                                                                                        nextPointer, signer, mirrorBat, network, crypto, seen)))
                                                                , network.dhtClient);
                                                    }));
                                });
                    }
                });
            } else {
                Set<String> existing = children.stream().map(c -> c.name.name).collect(Collectors.toSet());
                HashSet<String> toAdd = new HashSet<>(targetCAPs.stream().map(c -> c.name.name).collect(Collectors.toSet()));
                toAdd.retainAll(existing);
                if (! toAdd.isEmpty())
                    throw new IllegalStateException("Name conflict in target directory " + toAdd);
                ArrayList<NamedRelativeCapability> newFiles = new ArrayList<>(children);
                newFiles.addAll(targetCAPs);

                return IpfsTransaction.call(us.owner,
                        tid -> withChildren(us, new ChildrenLinks(newFiles), network, crypto.random, crypto.hasher)
                                .thenCompose(d ->
                                        d.commit(current, committer, us, signer, network, tid)),
                        network.dhtClient);
            }
        });
    }

    public CompletableFuture<Snapshot> mkdir(Snapshot base,
                                             Committer committer,
                                             String name,
                                             NetworkAccess network,
                                             WritableAbsoluteCapability us,
                                             Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                             Optional<SymmetricKey> optionalBaseKey,
                                             Optional<SymmetricKey> optionalBaseWriteKey,
                                             Optional<byte[]> desiredMapKey,
                                             Optional<Bat> desiredBat,
                                             boolean isSystemFolder,
                                             Optional<BatId> mirrorBat,
                                             Crypto crypto) {
        return mkdirWithoutLink(base, committer, name, network, us, entryWriter, optionalBaseKey, optionalBaseWriteKey,
                desiredMapKey, desiredBat, isSystemFolder, mirrorBat, crypto)
                .thenCompose(p -> addChildrenAndCommit(p.left, committer, Arrays.asList(p.right), us,
                        getSigner(us.rBaseKey, us.wBaseKey.get(), entryWriter), mirrorBat, network, crypto));
    }

    /** Create a new empty child directory, without linking it into this directory.
     *
     * @return the new version, along with the child link that the caller must add to this directory
     */
    public CompletableFuture<Pair<Snapshot, NamedRelativeCapability>> mkdirWithoutLink(Snapshot base,
                                                                                       Committer committer,
                                                                                       String name,
                                                                                       NetworkAccess network,
                                                                                       WritableAbsoluteCapability us,
                                                                                       Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                                                       Optional<SymmetricKey> optionalBaseKey,
                                                                                       Optional<SymmetricKey> optionalBaseWriteKey,
                                                                                       Optional<byte[]> desiredMapKey,
                                                                                       Optional<Bat> desiredBat,
                                                                                       boolean isSystemFolder,
                                                                                       Optional<BatId> mirrorBat,
                                                                                       Crypto crypto) {
        SymmetricKey dirReadKey = optionalBaseKey.orElseGet(SymmetricKey::random);
        SymmetricKey dirWriteKey = optionalBaseWriteKey.orElseGet(SymmetricKey::random);
        byte[] dirMapKey = desiredMapKey.orElseGet(() -> crypto.random.randomBytes(32)); // root will be stored under this in the tree
        Optional<Bat> dirBat = Optional.of(desiredBat.orElseGet(() -> Bat.random(crypto.random)));
        SymmetricKey ourParentKey = this.getParentKey(us.rBaseKey);
        RelativeCapability ourCap = new RelativeCapability(Optional.empty(), us.getMapKey(), us.bat, ourParentKey, Optional.empty());
        RelativeCapability nextChunk = new RelativeCapability(Optional.empty(), crypto.random.randomBytes(32),
                Optional.of(Bat.random(crypto.random)), dirReadKey, Optional.empty());
        WritableAbsoluteCapability childCap = us.withBaseKey(dirReadKey).withBaseWriteKey(dirWriteKey).withMapKey(dirMapKey, dirBat);
        LocalDateTime timestamp = LocalDateTime.now(ZoneOffset.UTC);
        FileProperties props = new FileProperties(name, true, false, "", 0, timestamp, timestamp, isSystemFolder,
                Optional.empty(), Optional.empty(), Optional.empty());
        return (isRestrictedKey(us.rBaseKey) ?
                CryptreeNode.createEmptyPendingDir(dirReadKey, dirWriteKey, props, SymmetricKey.random(), nextChunk,
                        dirBat, mirrorBat, crypto.random, crypto.hasher) :
                DirTree.newDirsAreTrees() ?
                DirTree.createEmptyRoot(dirReadKey, dirWriteKey, Optional.empty(), props, Optional.of(ourCap),
                        SymmetricKey.random(), dirBat, mirrorBat, keepsPrePathlessLinksFormat(us.rBaseKey), crypto.random, crypto.hasher) :
                CryptreeNode.createDir(MaybeMultihash.empty(), dirReadKey, dirWriteKey, Optional.empty(), props, Optional.of(ourCap),
                        Optional.empty(), SymmetricKey.random(), nextChunk, ChildrenLinks.empty(), dirBat, mirrorBat,
                        keepsPrePathlessLinksFormat(us.rBaseKey), crypto.random, crypto.hasher))
                .thenCompose(child -> {

                    SymmetricLink toChildWriteKey = SymmetricLink.fromPair(us.wBaseKey.get(), dirWriteKey);
                    // Use two transactions to not expose the child linkage
                    return IpfsTransaction.call(us.owner,
                            tid -> child.commit(base, committer, childCap, entryWriter, network, tid), network.dhtClient)
                            .thenCompose(updatedBase -> {
                                RelativeCapability cap = new RelativeCapability(Optional.empty(), dirMapKey, dirBat, dirReadKey, Optional.of(toChildWriteKey));
                                NamedRelativeCapability subdirPointer = new NamedRelativeCapability(new PathElement(name), cap, Optional.of(true), Optional.of(""), Optional.of(timestamp));
                                return Futures.of(new Pair<>(updatedBase, subdirPointer));
                            });
                });
    }

    public CompletableFuture<Snapshot> updateChildLink(Snapshot base,
                                                       Committer committer,
                                                       WritableAbsoluteCapability ourPointer,
                                                       SigningPrivateKeyAndPublicHash signer,
                                                       RetrievedCapability original,
                                                       RetrievedCapability modified,
                                                       NetworkAccess network,
                                                       SafeRandom random,
                                                       Hasher hasher) {
        NamedAbsoluteCapability newChild = new NamedAbsoluteCapability(modified.getProperties().name,
                modified.capability,
                Optional.of(original.getProperties().isDirectory),
                Optional.of(original.getProperties().mimeType),
                Optional.of(original.getProperties().created));
        return updateChildLinks(base, committer, ourPointer, signer,
                Arrays.asList(new Pair<>(original.capability, newChild)), network, random, hasher);
    }

    public CompletableFuture<Snapshot> updateChildLink(Snapshot base,
                                                       Committer committer,
                                                       WritableAbsoluteCapability ourPointer,
                                                       SigningPrivateKeyAndPublicHash signer,
                                                       AbsoluteCapability originalCap,
                                                       NamedAbsoluteCapability modifiedCap,
                                                       NetworkAccess network,
                                                       SafeRandom random,
                                                       Hasher hasher) {
        return updateChildLinks(base, committer, ourPointer, signer,
                Arrays.asList(new Pair<>(originalCap, modifiedCap)), network, random, hasher);
    }

    public CompletableFuture<Snapshot> updateChildLinks(Snapshot base,
                                                        Committer committer,
                                                        WritableAbsoluteCapability ourPointer,
                                                        SigningPrivateKeyAndPublicHash signer,
                                                        Collection<Pair<AbsoluteCapability, NamedAbsoluteCapability>> childCasPairs,
                                                        NetworkAccess network,
                                                        SafeRandom random,
                                                        Hasher hasher) {
        return changesAsTree(ourPointer, network).thenCompose(asTree -> asTree ?
                DirTree.forWrite(ourPointer, base, committer, signer, network, random, hasher)
                        .thenCompose(t -> t.isPresent() ?
                                t.get().right.update(t.get().left, committer, childCasPairs, ourPointer, signer, random, hasher) :
                                updateChunkLinks(base, committer, ourPointer, signer, childCasPairs, network, random, hasher, startWalk(ourPointer))) :
            updateChunkLinks(base, committer, ourPointer, signer, childCasPairs, network, random, hasher, startWalk(ourPointer)));
    }

    private CompletableFuture<Snapshot> updateChunkLinks(Snapshot base,
                                                         Committer committer,
                                                         WritableAbsoluteCapability ourPointer,
                                                         SigningPrivateKeyAndPublicHash signer,
                                                         Collection<Pair<AbsoluteCapability, NamedAbsoluteCapability>> childCasPairs,
                                                         NetworkAccess network,
                                                         SafeRandom random,
                                                         Hasher hasher,
                                                         Set<Location> seen) {
        // work from the stored links, which hold full keys we may not be able to read, but must keep
        return getDirectChildren(ourPointer, base, network).thenCompose(children -> {
            Function<NamedRelativeCapability, Location> location = c -> c.cap.getLocation(ourPointer.owner, ourPointer.writer);
            Set<Location> existingChildLocs = children.stream()
                    .map(location)
                    .collect(Collectors.toSet());

            Map<Location, NamedAbsoluteCapability> oldToNew = childCasPairs.stream()
                    .collect(Collectors.toMap(p -> p.left.getLocation(), p -> p.right));

            List<NamedRelativeCapability> unchanged = children.stream()
                    .filter(e -> ! oldToNew.containsKey(location.apply(e)))
                    .collect(Collectors.toList());

            List<NamedRelativeCapability> updatedLinks = children.stream()
                    .filter(e -> oldToNew.containsKey(location.apply(e)))
                    .map(c -> {
                        NamedAbsoluteCapability newTarget = oldToNew.get(location.apply(c));
                        return updatedLink(ourPointer, c, newTarget.name, newTarget);
                    })
                    .collect(Collectors.toList());

            Collection<Pair<AbsoluteCapability, NamedAbsoluteCapability>> remaining = childCasPairs.stream()
                    .filter(p -> ! existingChildLocs.contains(p.left.getLocation()))
                    .collect(Collectors.toSet());

            return (! updatedLinks.isEmpty() ?
                    IpfsTransaction.call(ourPointer.owner,
                            tid -> withChildren(ourPointer, new ChildrenLinks(Stream.concat(unchanged.stream(), updatedLinks.stream())
                                    .collect(Collectors.toList())), network, random, hasher)
                                    .thenCompose(d -> d.commit(base, committer, ourPointer, signer, network, tid)),
                            network.dhtClient) :
                    CompletableFuture.completedFuture(base)).thenCompose(
                    updated -> remaining.isEmpty() ?  CompletableFuture.completedFuture(updated) :
                            nextChunkToChange(base, ourPointer, network, hasher, seen)
                                    .thenCompose(nextOpt -> {
                                        if (! nextOpt.isPresent())
                                            throw new IllegalStateException("Child link not present!");
                                        WritableAbsoluteCapability writableNextPointer = nextOpt.get().capability.toWritable(ourPointer.wBaseKey.get());
                                        return nextOpt.get().fileAccess.updateChunkLinks(updated, committer,
                                                writableNextPointer, signer, remaining, network, random, hasher, seen);
                                    }));
        });
    }

    public CompletableFuture<Snapshot> renameChildLink(Snapshot base,
                                                       Committer committer,
                                                       WritableAbsoluteCapability ourPointer,
                                                       SigningPrivateKeyAndPublicHash signer,
                                                       String oldName,
                                                       AbsoluteCapability oldCap,
                                                       NamedAbsoluteCapability renamed,
                                                       NetworkAccess network,
                                                       SafeRandom random,
                                                       Hasher hasher) {
        List<Pair<AbsoluteCapability, NamedAbsoluteCapability>> change = Arrays.asList(new Pair<>(oldCap, renamed));
        return changesAsTree(ourPointer, network).thenCompose(asTree -> asTree ?
                DirTree.forWrite(ourPointer, base, committer, signer, network, random, hasher)
                        .thenCompose(t -> t.isPresent() ?
                                t.get().right.rename(t.get().left, committer, oldName, oldCap, renamed, ourPointer, signer, random, hasher) :
                                updateChunkLinks(base, committer, ourPointer, signer, change, network, random, hasher, startWalk(ourPointer))) :
            updateChunkLinks(base, committer, ourPointer, signer, change, network, random, hasher, startWalk(ourPointer)));
    }

    public CompletableFuture<Snapshot> removeChildren(Snapshot current,
                                                      Committer committer,
                                                      List<NamedAbsoluteCapability> namedChildrenToRemove,
                                                      WritableAbsoluteCapability ourPointer,
                                                      Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                      NetworkAccess network,
                                                      SafeRandom random,
                                                      Hasher hasher) {
        return changesAsTree(ourPointer, network).thenCompose(asTree -> {
            if (! asTree)
                return removeFromChunks(current, committer, namedChildrenToRemove, ourPointer, entryWriter, network, random, hasher, startWalk(ourPointer));
            SigningPrivateKeyAndPublicHash signer = getSigner(ourPointer.rBaseKey, ourPointer.wBaseKey.get(), entryWriter);
            return DirTree.forWrite(ourPointer, current, committer, signer, network, random, hasher)
                    .thenCompose(t -> t.isPresent() ?
                            t.get().right.remove(t.get().left, committer, namedChildrenToRemove, ourPointer, signer, random, hasher) :
                            removeFromChunks(current, committer, namedChildrenToRemove, ourPointer, entryWriter, network, random, hasher, startWalk(ourPointer)));
        });
    }

    private CompletableFuture<Snapshot> removeFromChunks(Snapshot current,
                                                         Committer committer,
                                                         List<NamedAbsoluteCapability> namedChildrenToRemove,
                                                         WritableAbsoluteCapability ourPointer,
                                                         Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                                         NetworkAccess network,
                                                         SafeRandom random,
                                                         Hasher hasher,
                                                         Set<Location> seen) {
        List<AbsoluteCapability> childrenToRemove = namedChildrenToRemove.stream()
                .map(n -> n.cap)
                .collect(Collectors.toList());
        Set<Location> locsToRemove = childrenToRemove.stream()
                .map(r -> r.getLocation())
                .collect(Collectors.toSet());
        return getDirectChildren(ourPointer, current, network).thenCompose(childCaps -> {
            List<NamedRelativeCapability> withRemoval = childCaps.stream()
                    .filter(e -> ! locsToRemove.contains(e.cap.getLocation(ourPointer.owner, ourPointer.writer)))
                    .collect(Collectors.toList());
            Set<Location> kidLocs = childCaps.stream()
                    .map(r -> r.cap.getLocation(ourPointer.owner, ourPointer.writer))
                    .collect(Collectors.toSet());

            List<NamedAbsoluteCapability> remaining = namedChildrenToRemove.stream()
                    .filter(c -> ! kidLocs.contains(c.cap.getLocation()))
                    .collect(Collectors.toList());

            return IpfsTransaction.call(ourPointer.owner,
                    tid -> withChildren(ourPointer, new ChildrenLinks(withRemoval), network, random, hasher)
                            .thenCompose(d -> d.commit(current, committer, ourPointer, entryWriter, network, tid)),
                    network.dhtClient).thenCompose(s -> {
                        if (remaining.isEmpty())
                            return Futures.of(s);
                        return getNextChunkLocation(ourPointer.rBaseKey, Optional.empty(), ourPointer.getMapKey(), ourPointer.bat, hasher)
                                .thenCompose(nextLoc -> {
                                    SigningPrivateKeyAndPublicHash signer = getSigner(ourPointer.rBaseKey, ourPointer.wBaseKey.get(), entryWriter);
                                    WritableAbsoluteCapability nextChunkCap = ourPointer.withMapKey(nextLoc.left, nextLoc.right);
                                    if (! firstVisit(seen, nextChunkCap))
                                        throw loopedFolder();
                                    return getNextChunk(s, nextChunkCap, network)
                                            .thenCompose(next -> {
                                                if (next.isEmpty())
                                                    throw new IllegalStateException("No subsequent dir chunk");
                                                RetrievedCapability rc = next.get();
                                                return rc.fileAccess.removeFromChunks(s, committer, remaining, nextChunkCap, Optional.of(signer), network, random, hasher, seen);
                                            });
                                });
            });
        });
    }

    public CompletableFuture<Snapshot> commit(Snapshot current,
                                              Committer committer,
                                              WritableAbsoluteCapability us,
                                              Optional<SigningPrivateKeyAndPublicHash> entryWriter,
                                              NetworkAccess network,
                                              TransactionId tid) {
        return commit(current, committer, us, getSigner(us.rBaseKey, us.wBaseKey.get(), entryWriter), network, tid);
    }

    public CompletableFuture<Snapshot> commit(Snapshot current,
                                              Committer committer,
                                              WritableAbsoluteCapability us,
                                              SigningPrivateKeyAndPublicHash signer,
                                              NetworkAccess network,
                                              TransactionId tid) {
        return network.uploadChunk(current, committer, this, us.owner, us.getMapKey(), signer, tid);
    }

    /** Whether there is a parent link, which a restricted key can't read. */
    public boolean hasParentLink(SymmetricKey baseKey) {
        FromParent block = getParentBlock(getParentKey(baseKey));
        return block.parentLink.isPresent() || block.encryptedParentLink.isPresent();
    }

    public Optional<RelativeCapability> getParentCapability(SymmetricKey baseKey) {
        Access access = open(baseKey).access;
        SymmetricKey parentKey = getParentKey(baseKey);
        FromParent block = getParentBlock(parentKey);
        if (block.encryptedParentLink.isEmpty())
            return onlyEncryptedParentLink(baseKey) ? Optional.empty() : block.parentLink;
        Optional<SymmetricKey> parentLinkKey = access == Access.FULL ?
                (isDirectory ? verifiedParentKey(baseKey) : Optional.of(baseKey)) :
                access == Access.PARENT ?
                        Optional.of(baseKey) :
                        Optional.empty();
        return parentLinkKey.flatMap(k -> tryDecrypt(block.encryptedParentLink.get(), k, RelativeCapability::fromCbor));
    }

    public CompletableFuture<RetrievedCapability> getParent(PublicKeyHash owner,
                                                            PublicKeyHash writer,
                                                            SymmetricKey baseKey,
                                                            NetworkAccess network,
                                                            Snapshot version) {
        Optional<RelativeCapability> parentLink = getParentCapability(baseKey);
        if (! parentLink.isPresent())
            return CompletableFuture.completedFuture(null);

        RelativeCapability relCap = parentLink.get();
        return network.retrieveMetadata(new AbsoluteCapability(owner, relCap.writer.orElse(writer), relCap.getMapKey(),
                relCap.bat, relCap.rBaseKey, Optional.empty()), version).thenApply(res -> {
            RetrievedCapability retrievedCapability = res.get();
            return retrievedCapability;
        });
    }

    public static CompletableFuture<Pair<CryptreeNode, List<FragmentWithHash>>> createFile(
            MaybeMultihash existingHash,
            PublicKeyHash ourWriter,
            SymmetricKey parentKey,
            SymmetricKey dataKey,
            FileProperties props,
            byte[] chunkData,
            Location parentLocation,
            Optional<Bat> parentBat,
            SymmetricKey parentparentKey,
            boolean pendingParent,
            RelativeCapability nextChunk,
            Optional<Bat> inlineBat,
            Optional<BatId> mirrorBat,
            boolean prePathlessLinks,
            SafeRandom random,
            Hasher hasher,
            boolean allowArrayCache) {
        return FragmentedPaddedCipherText.build(dataKey, new CborObject.CborByteArray(chunkData),
                        MIN_FRAGMENT_SIZE, Fragment.MAX_LENGTH, mirrorBat, random, hasher, allowArrayCache)
                .thenApply(linksAndData -> {
                    RelativeCapability toParent = new RelativeCapability(
                            parentLocation.writer.equals(ourWriter) ? Optional.empty() : Optional.of(parentLocation.writer),
                            parentLocation.getMapKey(),
                            parentBat,
                            parentparentKey,
                            Optional.empty());
                    CryptreeNode cryptree = createFile(existingHash, Optional.empty(), parentKey, dataKey, props,
                            linksAndData.left, Optional.of(toParent),
                            pendingParent ? Optional.of(pendingParentLink(random)) : Optional.empty(),
                            nextChunk, inlineBat, mirrorBat, prePathlessLinks, random);
                    return new Pair<>(cryptree, linksAndData.right);
                });
    }

    public static CryptreeNode createFile(MaybeMultihash existingHash,
                                          Optional<SymmetricLinkToSigner> signerLink,
                                          SymmetricKey parentKey,
                                          SymmetricKey dataKey,
                                          FileProperties props,
                                          FragmentedPaddedCipherText data,
                                          RelativeCapability toParentDir,
                                          RelativeCapability nextChunk,
                                          Optional<Bat> inlineBat,
                                          Optional<BatId> mirrorBat,
                                          SafeRandom random) {
        return createFile(existingHash, signerLink, parentKey, dataKey, props, data, Optional.of(toParentDir),
                Optional.empty(), nextChunk, inlineBat, mirrorBat, writePrePathlessLinksFormat(), random);
    }

    /** The parent link of a restricted format node, which a restricted writer copies without reading it. */
    public Optional<PaddedCipherText> getEncryptedParentLink(SymmetricKey baseKey) {
        return getParentBlock(getParentKey(baseKey)).encryptedParentLink;
    }

    /** A parent link, the size of a real one, that no one can open. For nodes made through a restricted key, which
     *  can't link to their parent.
     */
    public static PaddedCipherText pendingParentLink(SafeRandom random) {
        RelativeCapability unreachable = new RelativeCapability(Optional.empty(), random.randomBytes(RelativeCapability.MAP_KEY_LENGTH),
                Optional.of(Bat.random(random)), SymmetricKey.random(), Optional.empty());
        return PaddedCipherText.build(SymmetricKey.random(), unreachable, META_DATA_PADDING_BLOCKSIZE);
    }

    /** A file chunk written through a restricted key, which can only copy the chunk's parent link. */
    public static CompletableFuture<Pair<CryptreeNode, List<FragmentWithHash>>> createRestrictedFile(
            MaybeMultihash existingHash,
            SymmetricKey restrictedKey,
            SymmetricKey dataKey,
            FileProperties props,
            byte[] chunkData,
            Optional<PaddedCipherText> parentLink,
            RelativeCapability nextChunk,
            Optional<Bat> inlineBat,
            Optional<BatId> mirrorBat,
            SafeRandom random,
            Hasher hasher,
            boolean allowArrayCache) {
        return FragmentedPaddedCipherText.build(dataKey, new CborObject.CborByteArray(chunkData),
                        MIN_FRAGMENT_SIZE, Fragment.MAX_LENGTH, mirrorBat, random, hasher, allowArrayCache)
                .thenApply(linksAndData -> {
                    List<BatId> bats = inlineBat.isEmpty() ?
                            Collections.emptyList() :
                            Stream.concat(inlineBat.stream().map(BatId::inline), mirrorBat.stream()).collect(Collectors.toList());
                    // without the full key, link from a random key so the block looks like any other
                    FromBase fromBase = new FromBase(dataKey, Optional.empty(), nextChunk.withBaseKey(restrictedKey),
                            Optional.of(SymmetricLink.fromPair(SymmetricKey.random(), dataKey)));
                    FromParent fromParent = new FromParent(Optional.empty(), parentLink, props);
                    CryptreeNode chunk = new CryptreeNode(existingHash, false, bats,
                            PaddedCipherText.build(restrictedKey, fromBase, BASE_BLOCK_PADDING_BLOCKSIZE),
                            linksAndData.left,
                            PaddedCipherText.build(restrictedKey, fromParent, META_DATA_PADDING_BLOCKSIZE));
                    return new Pair<>(chunk, linksAndData.right);
                });
    }

    public static CryptreeNode createSubsequentFileChunk(MaybeMultihash existingHash,
                                                         Optional<SymmetricLinkToSigner> signerLink,
                                                         SymmetricKey parentKey,
                                                         SymmetricKey dataKey,
                                                         FileProperties props,
                                                         FragmentedPaddedCipherText data,
                                                         RelativeCapability nextChunk,
                                                         Optional<Bat> inlineBat,
                                                         Optional<BatId> mirrorBat,
                                                         SafeRandom random) {
        return createFile(existingHash, signerLink, parentKey, dataKey, props, data, Optional.empty(), Optional.empty(),
                nextChunk, inlineBat, mirrorBat, writePrePathlessLinksFormat(), random);
    }

    private static CryptreeNode createFile(MaybeMultihash existingHash,
                                           Optional<SymmetricLinkToSigner> signerLink,
                                           SymmetricKey parentKey,
                                           SymmetricKey dataKey,
                                           FileProperties props,
                                           FragmentedPaddedCipherText data,
                                           Optional<RelativeCapability> toParentDir,
                                           Optional<PaddedCipherText> pendingParent,
                                           RelativeCapability nextChunk,
                                           Optional<Bat> inlineBat,
                                           Optional<BatId> mirrorBat,
                                           boolean prePathlessLinks,
                                           SafeRandom random) {
        if (parentKey.equals(dataKey))
            throw new IllegalStateException("A file's base key and data key must be different!");
        List<BatId> bats = inlineBat.isEmpty() ?
                Collections.emptyList() :
                Stream.concat(inlineBat.stream().map(BatId::inline), mirrorBat.stream()).collect(Collectors.toList());
        if (prePathlessLinks)
            return new CryptreeNode(existingHash, false, bats,
                    PaddedCipherText.build(parentKey, new FromBase(dataKey, signerLink, nextChunk, Optional.empty()), BASE_BLOCK_PADDING_BLOCKSIZE),
                    data,
                    PaddedCipherText.build(parentKey, new FromParent(toParentDir, Optional.empty(), props), META_DATA_PADDING_BLOCKSIZE));
        SymmetricKey restricted = parentKey.derive(RESTRICTED);
        FromBase fromBase = new FromBase(dataKey, signerLink, nextChunk.withBaseKey(restricted),
                Optional.of(SymmetricLink.fromPair(parentKey, dataKey)));
        FromParent fromParent = new FromParent(Optional.empty(),
                pendingParent.isPresent() ?
                        pendingParent :
                        toParentDir.map(p -> PaddedCipherText.build(parentKey, p, META_DATA_PADDING_BLOCKSIZE)), props);

        PaddedCipherText encryptedBaseBlock = PaddedCipherText.build(restricted, fromBase, BASE_BLOCK_PADDING_BLOCKSIZE);
        PaddedCipherText encryptedParentBlock = PaddedCipherText.build(restricted, fromParent, META_DATA_PADDING_BLOCKSIZE);
        return new CryptreeNode(existingHash, false, bats, encryptedBaseBlock, data, encryptedParentBlock);
    }

    public static CompletableFuture<Snapshot> createAndCommitLink(FileWrapper parent,
                                                                  WritableAbsoluteCapability target,
                                                                  FileProperties targetProps,
                                                                  boolean prePathlessLinksTarget,
                                                                  WritableAbsoluteCapability linkCap,
                                                                  SymmetricKey parentKey,
                                                                  Optional<BatId> mirrorBat,
                                                                  Crypto crypto,
                                                                  NetworkAccess network,
                                                                  Snapshot startVersion,
                                                                  Committer committer) {
        return createLink(parent, linkCap, target, targetProps, prePathlessLinksTarget, parentKey, mirrorBat, crypto)
                .thenCompose(link -> IpfsTransaction.call(parent.owner(), tid -> link.commit(startVersion, committer,
                        linkCap, parent.signingPair(), network, tid), network.dhtClient));
    }

    public static CompletableFuture<DirAndChildren> createLink(FileWrapper parent,
                                                               WritableAbsoluteCapability linkCap,
                                                               WritableAbsoluteCapability target,
                                                               FileProperties targetProps,
                                                               boolean prePathlessLinksTarget,
                                                               SymmetricKey parentKey,
                                                               Optional<BatId> mirrorBat,
                                                               Crypto crypto) {
        RelativeCapability toTarget = linkCap.relativise(target);
        RelativeCapability nextChunk = RelativeCapability.buildSubsequentChunk(
                crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH), Optional.of(Bat.random(crypto.random)), linkCap.rBaseKey);
        SymmetricKey parentParentKey = parent.getParentKey();
        WritableAbsoluteCapability parentCap = parent.writableFilePointer();
        RelativeCapability toParent = new RelativeCapability(Optional.empty(), parentCap.getMapKey(),
                parentCap.bat, parentParentKey, Optional.empty());
        // The link must be in the same writing subspace as the parent
        Optional<SigningPrivateKeyAndPublicHash> empty = Optional.empty();
        return createDir(MaybeMultihash.empty(), linkCap.rBaseKey, linkCap.wBaseKey.get(), empty, targetProps.asLink(),
                Optional.of(toParent), Optional.empty(), parentKey, nextChunk,
                new ChildrenLinks(Collections.singletonList(new NamedRelativeCapability(new PathElement(targetProps.name), toTarget,
                        Optional.of(targetProps.isDirectory), Optional.of(targetProps.mimeType), Optional.of(targetProps.created)))),
                // a link that hides where the target is reads this through its restricted key, so it is in the target's format
                linkCap.bat, mirrorBat, prePathlessLinksTarget, crypto.random, crypto.hasher);
    }

    public static CompletableFuture<DirAndChildren> createEmptyDir(
            MaybeMultihash lastCommittedHash,
            SymmetricKey rBaseKey,
            SymmetricKey wBaseKey,
            Optional<SigningPrivateKeyAndPublicHash> signingPair,
            FileProperties props,
            Optional<RelativeCapability> parentCap,
            SymmetricKey parentKey,
            RelativeCapability nextChunk,
            Optional<Bat> inlineBat,
            Optional<BatId> mirrorBat,
            SafeRandom random,
            Hasher hasher) {
        return createDir(lastCommittedHash, rBaseKey, wBaseKey, signingPair, props, parentCap, parentKey, nextChunk,
                ChildrenLinks.empty(), inlineBat, mirrorBat, random, hasher);
    }

    public static CompletableFuture<DirAndChildren> createDir(
            MaybeMultihash lastCommittedHash,
            SymmetricKey rBaseKey,
            SymmetricKey wBaseKey,
            Optional<SigningPrivateKeyAndPublicHash> signingPair,
            FileProperties props,
            Optional<RelativeCapability> parentCap,
            SymmetricKey parentKey,
            RelativeCapability nextChunk,
            ChildrenLinks children,
            Optional<Bat> inlineBat,
            Optional<BatId> mirrorBat,
            SafeRandom random,
            Hasher hasher) {
        return createDir(lastCommittedHash, rBaseKey, wBaseKey, signingPair, props, parentCap, Optional.empty(), parentKey,
                nextChunk, children, inlineBat, mirrorBat, writePrePathlessLinksFormat(), random, hasher);
    }

    /** A further chunk of a directory, made through its restricted key. */
    private static CompletableFuture<DirAndChildren> createRestrictedDirChunk(SymmetricKey restrictedKey,
                                                                              SymmetricKey propertiesKey,
                                                                              RelativeCapability nextChunk,
                                                                              byte[] sealKey,
                                                                              ChildrenLinks children,
                                                                              Optional<Bat> inlineBat,
                                                                              Optional<BatId> mirrorBat,
                                                                              SafeRandom random,
                                                                              Hasher hasher) {
        // without the full key, link from a random key so the block looks like any other
        FromBase fromBase = new FromBase(propertiesKey, Optional.empty(), nextChunk.withBaseKey(restrictedKey),
                Optional.of(SymmetricLink.fromPair(SymmetricKey.random(), propertiesKey)));
        FromParent fromParent = new FromParent(Optional.empty(), Optional.empty(), FileProperties.EMPTY);
        List<BatId> bats = Stream.concat(inlineBat.stream().map(BatId::inline), mirrorBat.stream()).collect(Collectors.toList());
        return buildChildren(sealFullKeys(sealKey, children, random), restrictedKey, mirrorBat, random, hasher)
                .thenApply(built -> new DirAndChildren(new CryptreeNode(MaybeMultihash.empty(), true, bats,
                        PaddedCipherText.build(restrictedKey, fromBase, BASE_BLOCK_PADDING_BLOCKSIZE), built.left,
                        PaddedCipherText.build(propertiesKey, fromParent, META_DATA_PADDING_BLOCKSIZE)), built.right));
    }

    /** A later chunk of this directory, in this chunk's format, such as a node of its directory tree. */
    CompletableFuture<DirAndChildren> createLaterChunk(WritableAbsoluteCapability us,
                                                       RelativeCapability nextChunk,
                                                       ChildrenLinks children,
                                                       Optional<Bat> inlineBat,
                                                       NetworkAccess network,
                                                       SafeRandom random,
                                                       Hasher hasher) {
        Access access = open(us.rBaseKey).access;
        SymmetricKey parentKey = hasUnverifiedParentKey(us.rBaseKey) ? SymmetricKey.random() : getParentKey(us.rBaseKey);
        if (access == Access.RESTRICTED)
            return getLinkedData(us.owner, us.rBaseKey, ChildrenLinks::fromCbor, network.hasher, network, x -> {})
                    .thenCompose(ours -> createRestrictedDirChunk(us.rBaseKey, parentKey, nextChunk,
                            ours.sealKey.orElseThrow(() -> new IllegalStateException("Directory has no sealing key")),
                            children, inlineBat, mirrorBatId(), random, hasher));
        return createDir(MaybeMultihash.empty(), us.rBaseKey, us.wBaseKey.get(), Optional.empty(), FileProperties.EMPTY,
                getParentCapability(us.rBaseKey), Optional.empty(), parentKey, nextChunk, children, inlineBat, mirrorBatId(),
                access == Access.LEGACY, random, hasher);
    }

    /** A directory made through its parent's restricted key, which can't link to the parent. */
    public static CompletableFuture<DirAndChildren> createEmptyPendingDir(
            SymmetricKey rBaseKey,
            SymmetricKey wBaseKey,
            FileProperties props,
            SymmetricKey parentKey,
            RelativeCapability nextChunk,
            Optional<Bat> inlineBat,
            Optional<BatId> mirrorBat,
            SafeRandom random,
            Hasher hasher) {
        return createDir(MaybeMultihash.empty(), rBaseKey, wBaseKey, Optional.empty(), props, Optional.empty(),
                Optional.of(pendingParentLink(random)), parentKey, nextChunk, ChildrenLinks.empty(), inlineBat, mirrorBat,
                false, random, hasher);
    }

    public static CompletableFuture<DirAndChildren> createDir(
            MaybeMultihash lastCommittedHash,
            SymmetricKey rBaseKey,
            SymmetricKey wBaseKey,
            Optional<SigningPrivateKeyAndPublicHash> signingPair,
            FileProperties props,
            Optional<RelativeCapability> parentCap,
            Optional<PaddedCipherText> pendingParent,
            SymmetricKey parentKey,
            RelativeCapability nextChunk,
            ChildrenLinks children,
            Optional<Bat> inlineBat,
            Optional<BatId> mirrorBat,
            boolean prePathlessLinks,
            SafeRandom random,
            Hasher hasher) {
        if (rBaseKey.equals(parentKey))
            throw new IllegalStateException("A directory's base key and parent key must be different!");
        Optional<SymmetricLinkToSigner> writerLink = signingPair.map(pair -> SymmetricLinkToSigner.fromPair(wBaseKey, pair));
        // legacy caps have no BAT, so a mirror BAT alone would make this unreadable with them
        List<BatId> bats = inlineBat.isEmpty() ?
                Collections.emptyList() :
                Stream.concat(inlineBat.stream().map(BatId::inline), mirrorBat.stream()).collect(Collectors.toList());
        if (prePathlessLinks)
            return FragmentedPaddedCipherText.build(rBaseKey, children, MIN_FRAGMENT_SIZE, Fragment.MAX_LENGTH, mirrorBat, random, hasher, false)
                    .thenApply(linksAndData -> new DirAndChildren(new CryptreeNode(lastCommittedHash, true, bats,
                            PaddedCipherText.build(rBaseKey, new FromBase(parentKey, writerLink, nextChunk, Optional.empty()), BASE_BLOCK_PADDING_BLOCKSIZE),
                            linksAndData.left,
                            PaddedCipherText.build(parentKey, new FromParent(parentCap, Optional.empty(), props), META_DATA_PADDING_BLOCKSIZE)),
                            linksAndData.right));
        SymmetricKey restricted = rBaseKey.derive(RESTRICTED);
        FromBase fromBase = new FromBase(parentKey.derive(PROPERTIES), writerLink, nextChunk.withBaseKey(restricted),
                Optional.of(SymmetricLink.fromPair(rBaseKey, parentKey)));
        FromParent fromParent = new FromParent(Optional.empty(),
                pendingParent.isPresent() ?
                        pendingParent :
                        parentCap.map(p -> PaddedCipherText.build(parentKey, p, META_DATA_PADDING_BLOCKSIZE)), props);

        PaddedCipherText encryptedBaseBlock = PaddedCipherText.build(restricted, fromBase, BASE_BLOCK_PADDING_BLOCKSIZE);
        PaddedCipherText encryptedParentBlock = PaddedCipherText.build(parentKey.derive(PROPERTIES), fromParent, META_DATA_PADDING_BLOCKSIZE);
        return FragmentedPaddedCipherText.build(restricted, wrapFullKeys(rBaseKey, children), MIN_FRAGMENT_SIZE, Fragment.MAX_LENGTH, mirrorBat, random, hasher, false)
                .thenApply(linksAndData -> {
                    CryptreeNode metadata = new CryptreeNode(lastCommittedHash, true, bats, encryptedBaseBlock, linksAndData.left, encryptedParentBlock);
                    return new DirAndChildren(metadata, linksAndData.right);
                });
    }

    @Override
    public CborObject toCbor() {
        SortedMap<String, Cborable> state = new TreeMap<>();
        state.put("v", new CborObject.CborLong(getVersion()));
        if (! bats.isEmpty())
            state.put("bats", new CborObject.CborList(bats));
        state.put("b", fromBaseKey);
        state.put("p", fromParentKey);
        state.put("d", childrenOrData);
        return CborObject.CborMap.build(state);
    }

    public static class UnknownVersionException extends IllegalStateException {
        UnknownVersionException(int version) {
            super("Unknown cryptree version: " + version);
        }
    }

    public static CryptreeNode fromCbor(CborObject cbor, SymmetricKey base, Multihash hash) {
        if (! (cbor instanceof CborObject.CborMap))
            throw new IllegalStateException("Incorrect cbor for CryptreeNode: " + cbor);

        CborObject.CborMap m = (CborObject.CborMap) cbor;
        int version = (int) m.getLong("v");
        if (version != CURRENT_VERSION)
            throw new UnknownVersionException(version);

        List<BatId> bats = m.getList("bats", BatId::fromCbor);
        PaddedCipherText fromBaseKey = m.get("b", PaddedCipherText::fromCbor);
        PaddedCipherText fromParentKey = m.get("p", PaddedCipherText::fromCbor);
        FragmentedPaddedCipherText childrenOrData = m.get("d", FragmentedPaddedCipherText::fromCbor);

        Map<SymmetricKey, Opened> opened = new HashMap<>();
        Map<SymmetricKey, OpenedParent> openedParent = new HashMap<>();
        boolean isDirectory = isDirectory(base, fromBaseKey, fromParentKey, opened, openedParent);
        CryptreeNode res = new CryptreeNode(MaybeMultihash.of(hash), isDirectory, bats, fromBaseKey, childrenOrData, fromParentKey);
        res.opened.putAll(opened);
        res.openedParent.putAll(openedParent);
        return res;
    }

    /** Works out how the key opens the node on the way, so reading it afterwards doesn't try the same keys again. */
    private static boolean isDirectory(SymmetricKey base,
                                       PaddedCipherText fromBaseKey,
                                       PaddedCipherText fromParentKey,
                                       Map<SymmetricKey, Opened> opened,
                                       Map<SymmetricKey, OpenedParent> openedParent) {
        SymmetricKey restricted = base.derive(RESTRICTED);
        Optional<FromBase> full = tryDecrypt(fromBaseKey, restricted, FromBase::fromCbor);
        if (full.isPresent()) {
            opened.put(base, new Opened(Access.FULL, full));
            FromBase b = full.get();
            // a file links from its full key to its data key, and a directory to the key its properties key derives from
            Optional<SymmetricKey> linked = b.fromFullKey.flatMap(x -> {
                try {
                    return Optional.of(x.target(base));
                } catch (Exception e) {
                    return Optional.empty(); // a chunk made through a restricted key links from a random key
                }
            });
            if (linked.isPresent() && linked.get().equals(b.parentOrData))
                return false;
            if (linked.isPresent() && linked.get().derive(PROPERTIES).equals(b.parentOrData))
                return true;
            return ! openFileProperties(base, restricted, fromParentKey, openedParent);
        }
        Optional<FromBase> direct = tryDecrypt(fromBaseKey, base, FromBase::fromCbor);
        if (direct.isPresent()) {
            opened.put(base, new Opened(direct.get().fromFullKey.isPresent() ? Access.RESTRICTED : Access.LEGACY, direct));
            return ! openFileProperties(base, base, fromParentKey, openedParent);
        }
        opened.put(base, new Opened(Access.PARENT, Optional.empty()));
        // a parent key opens a directory's properties, directly or through a key derived from it
        for (SymmetricKey k : Arrays.asList(base.derive(PROPERTIES), base)) {
            Optional<FromParent> block = tryDecrypt(fromParentKey, k, FromParent::fromCbor);
            if (block.isPresent()) {
                openedParent.put(base, new OpenedParent(block.get(), k));
                return block.get().properties.isDirectory;
            }
        }
        return true;
    }

    /** A file's properties are under the key that opened its base block. */
    private static boolean openFileProperties(SymmetricKey base,
                                              SymmetricKey key,
                                              PaddedCipherText fromParentKey,
                                              Map<SymmetricKey, OpenedParent> openedParent) {
        Optional<FromParent> block = tryDecrypt(fromParentKey, key, FromParent::fromCbor);
        if (block.isEmpty())
            return false;
        openedParent.put(base, new OpenedParent(block.get(), key));
        return ! block.get().properties.isDirectory;
    }
}
