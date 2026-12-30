package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.stream.*;

/** What the Rv probes share: an in-process server, clients whose reads can be made to fail for a while, and ways for
 *  someone with write access to write a folder's chunks as they like */
public class RvSupport {
    static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("enable-gc", "false");
    static UserService service;
    static final Crypto crypto = Main.initCrypto();
    static final Random random = new Random();

    static synchronized void init() {
        if (service == null)
            service = Main.PKI_INIT.main(args).localApi;
    }

    /** What a client's connection does. Nothing fails until told to. */
    static class Link {
        volatile Predicate<PublicKeyHash> pointerFails = w -> false;
        volatile Predicate<Cid> blockFails = c -> false;
        volatile Predicate<Cid> blockMissing = c -> false;
        volatile Supplier<Throwable> error = () -> new java.net.SocketTimeoutException("Read timed out");
        final AtomicInteger failures = new AtomicInteger(), missing = new AtomicInteger(), pointerReads = new AtomicInteger(), blockReads = new AtomicInteger(),
                champLookups = new AtomicInteger();

        void restore() {
            pointerFails = w -> false;
            blockFails = c -> false;
            blockMissing = c -> false;
        }

        <T> CompletableFuture<T> fail() {
            failures.incrementAndGet();
            return Futures.errored(error.get());
        }
    }

    private static class LinkPointers implements MutablePointers {
        private final MutablePointers target;
        private final Link link;

        LinkPointers(MutablePointers target, Link link) {
            this.target = target;
            this.link = link;
        }

        @Override
        public CompletableFuture<Boolean> setPointer(PublicKeyHash owner, PublicKeyHash writer, byte[] signed) {
            return target.setPointer(owner, writer, signed);
        }

        @Override
        public CompletableFuture<Boolean> setPointers(PublicKeyHash owner, List<SignedPointerUpdate> updates) {
            return target.setPointers(owner, updates);
        }

        @Override
        public CompletableFuture<Optional<byte[]>> getPointer(PublicKeyHash owner, PublicKeyHash writer) {
            link.pointerReads.incrementAndGet();
            if (link.pointerFails.test(writer))
                return link.fail();
            return target.getPointer(owner, writer);
        }

        @Override
        public MutablePointers clearCache() {
            return this;
        }
    }

    private static class LinkStorage extends DelegatingStorage {
        private final ContentAddressedStorage target;
        private final Link link;

        LinkStorage(ContentAddressedStorage target, Link link) {
            super(target);
            this.target = target;
            this.link = link;
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return new LinkStorage(target.directToOrigin(), link);
        }

        @Override
        public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid h, Optional<BatWithId> bat) {
            link.blockReads.incrementAndGet();
            if (link.blockFails.test(h))
                return link.fail();
            if (link.blockMissing.test(h)) {
                link.missing.incrementAndGet();
                return Futures.of(Optional.empty());
            }
            return target.getRaw(owner, h, bat);
        }

        @Override
        public CompletableFuture<Optional<CborObject>> get(PublicKeyHash owner, Cid h, Optional<BatWithId> bat) {
            return getRaw(owner, h, bat).thenApply(o -> o.map(CborObject::fromByteArray));
        }

        @Override
        public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner, Cid root, List<ChunkMirrorCap> caps, Optional<Cid> committedRoot) {
            link.champLookups.incrementAndGet();
            return target.getChampLookup(owner, root, caps, committedRoot)
                    .thenCompose(blocks -> {
                        List<byte[]> kept = new ArrayList<>();
                        for (byte[] b : blocks) {
                            Cid h = crypto.hasher.hash(b, false).join();
                            if (link.blockFails.test(h))
                                return link.fail();
                            if (link.blockMissing.test(h))
                                link.missing.incrementAndGet();
                            else
                                kept.add(b);
                        }
                        return Futures.of(kept);
                    });
        }
    }

    static NetworkAccess network(Link link) {
        return NetworkAccess.buildBuffered(new LinkStorage(new CachingStorage(service.storage, 1_000, 50 * 1024), link),
                service.bats, service.coreNode, service.account, new LinkPointers(service.mutable, link), 0, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    /** The network of a client as the app and the web page build it: when the server can't be reached, pointers are
     *  answered from a cache, which holds those this client has read before */
    static NetworkAccess appNetwork(Link link) {
        Map<PublicKeyHash, byte[]> read = new ConcurrentHashMap<>();
        PointerCache cache = new PointerCache() {
            @Override
            public CompletableFuture<Boolean> put(PublicKeyHash owner, PublicKeyHash writer, byte[] signed) {
                read.put(writer, signed);
                return Futures.of(true);
            }

            @Override
            public CompletableFuture<Optional<byte[]>> get(PublicKeyHash owner, PublicKeyHash writer) {
                return Futures.of(Optional.ofNullable(read.get(writer)));
            }
        };
        return NetworkAccess.buildBuffered(new LinkStorage(new CachingStorage(service.storage, 1_000, 50 * 1024), link),
                service.bats, service.coreNode, service.account,
                new OfflinePointerCache(new LinkPointers(service.mutable, link), cache, new peergos.shared.OnlineState(() -> Futures.of(true))),
                0, service.social, service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    /** A client that talks to the server over HTTP, which gives the server's failures back in its own way */
    static NetworkAccess httpNetwork() {
        try {
            return Builder.buildJavaNetworkAccess(new java.net.URI("http://localhost:" + args.getArg("port")).toURL(), false,
                    Optional.empty(), Optional.empty()).join();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static UserContext signIn(String username, NetworkAccess network) {
        return PeergosNetworkUtils.ensureSignedUp(username, "password", network, crypto);
    }

    static UserContext signIn(String username, Link link) {
        return PeergosNetworkUtils.ensureSignedUp(username, "password", network(link), crypto);
    }

    static UserContext signIn(String username) {
        return signIn(username, new Link());
    }

    /** An owner with a/b, holding two files, shared with write access with a writer, and a/sibling */
    static Pair<UserContext, UserContext> sharedFolder(String prefix) {
        String suffix = "" + Math.abs(random.nextInt() % 1_000_000);
        UserContext owner = signIn(prefix + "o" + suffix);
        UserContext writer = signIn(prefix + "w" + suffix);
        PeergosNetworkUtils.friendBetweenGroups(List.of(owner), List.of(writer));
        mkdir(owner, PathUtil.get(owner.username), "a");
        Path a = PathUtil.get(owner.username, "a");
        mkdir(owner, a, "b");
        mkdir(owner, a, "sibling");
        Path b = a.resolve("b");
        upload(owner, b, "one.txt");
        upload(owner, b, "two.txt");
        owner.shareWriteAccessWith(b, Set.of(writer.username)).join();
        return new Pair<>(owner, signIn(writer.username));
    }

    static void mkdir(UserContext context, Path parent, String name) {
        FileWrapper dir = context.getByPath(parent).join().get();
        dir.mkdir(name, context.network, false, dir.mirrorBatId(), crypto).join();
    }

    static void upload(UserContext context, Path parent, String name) {
        upload(context, parent, name, ("contents of " + name).getBytes());
    }

    static void upload(UserContext context, Path parent, String name, byte[] data) {
        context.getByPath(parent).join().get()
                .uploadOrReplaceFile(name, AsyncReader.build(data), data.length, context.network, crypto, () -> false, x -> {}).join();
    }

    static String read(UserContext context, Path path) {
        FileWrapper f = context.getByPath(path).join().get();
        return new String(Serialize.readFully(f.getInputStream(context.network, crypto, x -> {}).join(), f.getSize()).join());
    }

    static Set<String> names(UserContext context, Path dir) {
        return names(context.getByPath(dir).join().get().getChildren(crypto.hasher, context.network).join());
    }

    static Set<String> names(Collection<FileWrapper> files) {
        return files.stream().map(FileWrapper::getName).collect(Collectors.toCollection(TreeSet::new));
    }

    static Set<String> linked(UserContext context, Path dir) {
        return context.getByPath(dir).join().get().getChildrenCapabilities(crypto.hasher, context.network).join().stream()
                .map(n -> n.name.name).collect(Collectors.toCollection(TreeSet::new));
    }

    /** What happened, in a line: the value, or the root cause of the failure */
    static String outcome(Supplier<Object> f) {
        try {
            return "" + f.get();
        } catch (Throwable t) {
            Throwable root = peergos.shared.util.Exceptions.getRootCause(t);
            if (System.getProperty("trace") != null)
                System.out.println("TRACE " + root + Arrays.stream(root.getStackTrace()).limit(14).map(e -> "\nTRACE   " + e).collect(Collectors.joining()));
            return "FAILED: " + root.getClass().getSimpleName() + ": " + root.getMessage();
        }
    }

    static String outcome(int seconds, Supplier<Object> f) {
        ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "rv-timeout");
            t.setDaemon(true);
            return t;
        });
        Future<String> res = pool.submit(() -> outcome(f));
        try {
            return res.get(seconds, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            return "HUNG for " + seconds + " s";
        } catch (Exception e) {
            return "FAILED: " + e;
        }
    }

    /** The chunks of a folder, in order, stopping where they end or after limit of them */
    static List<RetrievedCapability> chunks(UserContext c, FileWrapper dir, int limit) {
        List<RetrievedCapability> res = new ArrayList<>();
        RetrievedCapability at = dir.getPointer();
        while (res.size() < limit) {
            res.add(at);
            Optional<RetrievedCapability> next = at.fileAccess.getNextChunk(dir.version, at.capability, c.network,
                    Optional.empty(), crypto.hasher).join();
            if (next.isEmpty())
                break;
            at = next.get();
        }
        return res;
    }

    static List<NamedRelativeCapability> links(UserContext c, FileWrapper dir, RetrievedCapability chunk) {
        WritableAbsoluteCapability cap = chunk.capability.toWritable(dir.writableFilePointer().wBaseKey.get());
        return chunk.fileAccess.getDirectChildrenCapabilities(cap, dir.version, c.network).join().stream()
                .map(n -> new NamedRelativeCapability(n.name, cap.relativise(n.cap), n.isDir, n.mimetype, n.created))
                .collect(Collectors.toList());
    }

    static RelativeCapability pointerTo(RetrievedCapability chunk) {
        return RelativeCapability.buildSubsequentChunk(chunk.capability.getMapKey(), chunk.capability.bat, chunk.capability.rBaseKey);
    }

    /** Rewrite one chunk of a folder, the way its writer can, with the given links and next chunk */
    static void rewrite(UserContext writer, FileWrapper dir, RetrievedCapability chunk, boolean first,
                        List<NamedRelativeCapability> links, RelativeCapability next) {
        NetworkAccess network = writer.network;
        WritableAbsoluteCapability cap = chunk.capability.toWritable(dir.writableFilePointer().wBaseKey.get());
        CryptreeNode node = chunk.fileAccess;
        SymmetricKey parentKey = node.getParentKey(cap.rBaseKey);
        SigningPrivateKeyAndPublicHash signer = dir.signingPair();
        CryptreeNode.DirAndChildren made = CryptreeNode.createDir(node.committedHash(), cap.rBaseKey, first ? cap.wBaseKey.get() : null,
                first ? Optional.of(signer) : Optional.empty(), node.getProperties(parentKey), node.getParentCapability(cap.rBaseKey),
                parentKey, next, new CryptreeNode.ChildrenLinks(links), cap.bat, node.mirrorBatId(), crypto.random, crypto.hasher).join();
        network.synchronizer.applyComplexUpdate(cap.owner, signer, (v, c) -> IpfsTransaction.call(cap.owner,
                tid -> made.commit(v, c, cap, signer, network, tid), network.dhtClient)).join();
    }

    /** Put any block in place of whatever node is there now */
    static void replaceNode(UserContext writer, FileWrapper dir, AbsoluteCapability at, byte[] block) {
        WriterData wd = writerData(at.owner, at.writer);
        replaceNode(writer, dir, at, writer.network.tree.get(wd, at.owner, at.writer, at.getMapKey()).join(), block);
    }

    /** Put any block in place of a chunk, or at a new map key */
    static void replaceNode(UserContext writer, FileWrapper dir, AbsoluteCapability at, MaybeMultihash existing, byte[] block) {
        NetworkAccess network = writer.network;
        SigningPrivateKeyAndPublicHash signer = dir.signingPair();
        network.synchronizer.applyComplexUpdate(at.owner, signer, (s, c) -> IpfsTransaction.call(at.owner,
                tid -> network.dhtClient.put(at.owner, signer, block, crypto.hasher, tid)
                        .thenCompose(h -> network.tree.put(s.get(signer).props.get(), at.owner, signer, at.getMapKey(), existing, h, tid))
                        .thenCompose(wd -> c.commit(at.owner, signer, wd, s.get(signer), tid)), network.dhtClient)).join();
    }

    /** The node as a newer client might write it: the same, with a version this one doesn't know */
    static byte[] ofNewerVersion(CryptreeNode node) {
        CborObject.CborMap m = (CborObject.CborMap) node.toCbor();
        SortedMap<String, Cborable> state = new TreeMap<>();
        for (String k : List.of("v", "b", "p", "d", "bats", "mb", "fs"))
            if (m.get(k) != null)
                state.put(k, m.get(k));
        state.put("v", new CborObject.CborLong(2));
        return CborObject.CborMap.build(state).serialize();
    }

    static byte[] malformed() {
        return new CborObject.CborList(Collections.emptyList()).serialize();
    }

    static void deleteChunk(UserContext writer, FileWrapper dir, RetrievedCapability chunk) {
        NetworkAccess network = writer.network;
        SigningPrivateKeyAndPublicHash signer = dir.signingPair();
        network.synchronizer.applyComplexUpdate(chunk.capability.owner, signer, (v, c) -> IpfsTransaction.call(chunk.capability.owner,
                tid -> network.deleteChunk(v, c, chunk.fileAccess, chunk.capability.owner, chunk.capability.getMapKey(), signer, tid),
                network.dhtClient)).join();
    }

    static WriterData writerData(PublicKeyHash owner, PublicKeyHash writer) {
        NetworkAccess n = network(new Link());
        return WriterData.getWriterData(owner, writer, n.mutable, n.dhtClient).join().props.get();
    }

    static boolean isOwned(UserContext context, PublicKeyHash child) {
        NetworkAccess n = network(new Link());
        PublicKeyHash owner = context.signer.publicKeyHash;
        return DeletableContentAddressedStorage.getOwnedKeysRecursive(owner, owner, n.mutable,
                (h, s) -> ContentAddressedStorage.getWriterData(owner, h, s, n.dhtClient), n.dhtClient, crypto.hasher).join().contains(child);
    }
}
