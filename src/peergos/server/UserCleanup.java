package peergos.server;

import peergos.server.storage.*;
import peergos.server.util.Args;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.hamt.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.io.Console;
import java.net.*;
import java.util.*;
import java.util.stream.*;

public class UserCleanup {

    public static void main(String[] args) throws Exception {
        Crypto crypto = Main.initCrypto();
        NetworkAccess network = Builder.buildJavaNetworkAccess(new URL("https://peergos.net"), true, Optional.empty(), Optional.empty()).get();
        Args a = Args.parse(args);
        String username = a.getArg("username");
        Console console = System.console();
        String password;
        if (a.hasArg("PEERGOS_PASSWORD"))
            password = a.getArg("PEERGOS_PASSWORD");
        else
            password = new String(console.readPassword("Enter password for " + username + ":"));
        UserContext context = UserContext.signIn(username, password, Main::getMfaResponseCLI, network, crypto).get();
        long usage = context.getSpaceUsage(false).join();
//        checkRawUsage(context);
        clearUnreachableChampNodes(context);
    }

    public static void clearUnreachableChampNodes(UserContext c) {
        //  First clear any failed uploads
//        c.cleanPartialUploads(t -> true).join();

        ContentAddressedStorage storage = c.network.dhtClient;
        MutablePointers mutable = c.network.mutable;
        Hasher hasher = c.crypto.hasher;
        PublicKeyHash owner = c.signer.publicKeyHash;
        FileWrapper root = c.getUserRoot().join();
        List<Multihash> hosts = c.network.coreNode.getStorageProviders(owner).join();
        Set<PublicKeyHash> writers = DeletableContentAddressedStorage.getOwnedKeysRecursive(owner, owner, mutable,
                        (h, s) -> ContentAddressedStorage.getWriterData(owner, h, s, storage), storage, hasher).join()
                .stream()
                .filter(w ->  !w.equals(owner))
                .collect(Collectors.toSet());

        Set<PublicKeyHash> namedOwnedKeys = WriterData.getWriterData(owner, owner, mutable, storage).join()
                .props.get().namedOwnedKeys.values().stream()
                .map(p -> p.ownedKey)
                .collect(Collectors.toSet());

        Map<PublicKeyHash, PublicKeyHash> toParent = new HashMap<>();
        for (PublicKeyHash writer : writers) {
            Set<PublicKeyHash> owned = DeletableContentAddressedStorage.getDirectOwnedKeys(owner, writer, mutable,
                    (h, s) -> ContentAddressedStorage.getWriterData(owner, h, s, storage), storage, hasher).join();
            for (PublicKeyHash child : owned) {
                toParent.put(child, writer);
            }
        }

        // by key rather than by path, as the labels of chunks and links could match the name of another child
        Map<SigningPrivateKeyAndPublicHash, Set<ByteArrayWrapper>> reachableKeys = new HashMap<>();
        BatWithId mirrorBat = c.getMirrorBat().join().get();
        traverseDescendants(root, "/" + c.username, (s, cap, p, fopt) -> {
            reachableKeys.putIfAbsent(s, new HashSet<>());
            reachableKeys.get(s).add(new ByteArrayWrapper(cap.getMapKey()));
            fopt.ifPresent(f -> {
                RetrievedCapability rcap = f.getPointer();
                int nBats = f.getPointer().fileAccess.bats.size();
                boolean addToFragmentsOnly = rcap.capability.bat.isEmpty() || nBats == 2;
                System.out.println(p);
                f.addMirrorBat(mirrorBat.id(), addToFragmentsOnly, c.network).join();
            });
            return true;
        }, c);

        // handle each writing space separately
        for (PublicKeyHash writer : writers) {
            Map<ByteArrayWrapper, CborObject.CborMerkleLink> allKeys = new HashMap<>();
            Set<ByteArrayWrapper> emptyKeys = new HashSet<>();
            CommittedWriterData cwd = null;
            try {
                cwd = WriterData.getWriterData(owner, writer, mutable, storage).join();
            } catch (Exception e) {
                continue;
            }
            CommittedWriterData wd = cwd;
            ChampWrapper<CborObject.CborMerkleLink> champ = ChampWrapper.create(owner, (Cid) wd.props.get().tree.get(),
                    Optional.empty(), x -> Futures.of(x.data), storage, hasher, b -> (CborObject.CborMerkleLink) b).join();
            champ.applyToAllMappings(owner, p -> {
                if (p.right.isPresent())
                    allKeys.put(p.left, p.right.get());
                else
                    emptyKeys.add(p.left);
                return Futures.of(true);
            }).join();

            Set<ByteArrayWrapper> unreachableKeys = new HashSet<>(allKeys.keySet());
            Optional<SigningPrivateKeyAndPublicHash> keypair = reachableKeys.keySet()
                    .stream()
                    .filter(s -> s.publicKeyHash.equals(writer))
                    .findFirst();
            if (keypair.isEmpty()) {
                // a retired writer, owned by the writer its space moved to, which it names, is reached by no signer
                // in the tree, but old caps to the space read through it
                if (namedOwnedKeys.contains(writer) || wd.props.get().successor.equals(Optional.ofNullable(toParent.get(writer))))
                    continue;
                // writing space is unreachable, but non-empty. Remove it by orphaning it.
                PublicKeyHash parent = toParent.get(writer);
                Optional<SigningPrivateKeyAndPublicHash> parentKeypair = reachableKeys.keySet()
                    .stream()
                    .filter(s -> s.publicKeyHash.equals(parent))
                    .findFirst();
                if (parentKeypair.isEmpty())
                    continue;
                CommittedWriterData pwd = WriterData.getWriterData(owner, parent, mutable, storage).join();
                c.network.synchronizer.applyComplexComputation(owner, parentKeypair.get(), (s, comm) -> {
                    TransactionId tid = storage.startTransaction(owner).join();
                    WriterData newPwd = pwd.props.get().removeOwnedKey(owner, parentKeypair.get(), writer, storage, hasher).join();
                    Snapshot updated = comm.commit(owner, parentKeypair.get(), newPwd, pwd, tid).join();
                    storage.closeTransaction(owner, tid).join();
                    return Futures.of(new Pair<>(updated, true));
                }).join();

                continue;
            }
            SigningPrivateKeyAndPublicHash signer = keypair.get();
            unreachableKeys.removeAll(reachableKeys.get(signer));

            if (! emptyKeys.isEmpty()) {
                c.network.synchronizer.applyComplexComputation(owner, signer, (s, comm) -> {
                    TransactionId tid = storage.startTransaction(owner).join();
                    WriterData current = wd.props.get();

                    for (ByteArrayWrapper key : emptyKeys) {
                        current = c.network.tree.remove(current, owner, signer, key.data, MaybeMultihash.empty(), tid).join();
                    }
                    Snapshot updated = comm.commit(owner, signer, current, wd, tid).join();
                    storage.closeTransaction(owner, tid).join();
                    return Futures.of(new Pair<>(updated, true));
                }).join();
            }

            if (unreachableKeys.isEmpty())
                continue;

            c.network.synchronizer.applyComplexComputation(owner, signer, (s, comm) -> {
                TransactionId tid = storage.startTransaction(owner).join();
                WriterData current = wd.props.get();

                for (ByteArrayWrapper key : unreachableKeys) {
                    current = c.network.tree.remove(current, owner, signer, key.data, MaybeMultihash.of(allKeys.get(key).target), tid).join();
                }
                Snapshot updated = comm.commit(owner, signer, current, wd, tid).join();
                storage.closeTransaction(owner, tid).join();
                return Futures.of(new Pair<>(updated, true));
            }).join();
        }
    }

    public static void checkRawUsage(UserContext c) {
        PublicKeyHash owner = c.signer.publicKeyHash;
        long serverCalculatedUsage = c.getSpaceUsage(false).join();
        Optional<BatWithId> mirror = c.getMirrorBat().join();
        Set<PublicKeyHash> writers = DeletableContentAddressedStorage.getOwnedKeysRecursive(owner, owner, c.network.mutable,
                (h, s) -> ContentAddressedStorage.getWriterData(owner, h, s, c.network.dhtClient), c.network.dhtClient, c.crypto.hasher).join();
        checkRawUsage(owner, writers, mirror, serverCalculatedUsage, c.network.dhtClient, c.network.mutable);
    }

    public static void checkRawUsage(PublicKeyHash owner,
                                     Set<PublicKeyHash> writers,
                                     Optional<BatWithId> mirror,
                                     long serverCalculatedUsage,
                                     ContentAddressedStorage storage,
                                     MutablePointers mutable) {
        Map<Cid, Long> blockSizes = new HashMap<>();
        Map<Cid, List<Cid>> linkedFrom = new HashMap<>();

        for (PublicKeyHash writer : writers) {
            getAllBlocksWithSize(owner, (Cid) mutable.getPointerTarget(owner, writer, storage).join().updated.get(),
                    mirror, storage, blockSizes, linkedFrom);
        }

        long totalFromBlocks = blockSizes.values().stream().mapToLong(i -> i).sum();
        if (totalFromBlocks != serverCalculatedUsage)
            throw new IllegalStateException("Incorrect usage! Expected: " + serverCalculatedUsage + ", actual: " + totalFromBlocks);
    }

    private static void getAllBlocksWithSize(PublicKeyHash owner,
                                             Cid root,
                                             Optional<BatWithId> mirror,
                                             ContentAddressedStorage dht,
                                             Map<Cid,  Long> res,
                                             Map<Cid, List<Cid>> linkedFrom) {
        Optional<byte[]> raw = dht.getRaw(owner, root, mirror).join();
        if (raw.isEmpty())
            return;
        byte[] block = raw.get();
        res.put(root, (long) block.length);
        if (! root.isRaw()) {
            List<Cid> children = CborObject.fromByteArray(block).links().stream().map(c -> (Cid) c).collect(Collectors.toList());
            for (Cid child : children) {
                if (child.isIdentity())
                    continue;
                linkedFrom.putIfAbsent(child, new ArrayList<>());
                linkedFrom.get(child).add(root);
                getAllBlocksWithSize(owner, child, mirror, dht, res, linkedFrom);
            }
        }
    }

    interface ChunkProcessor {
        boolean apply(SigningPrivateKeyAndPublicHash signer, AbsoluteCapability cap, String path, Optional<FileWrapper> f);
    }

    private static void traverseDescendants(FileWrapper dir,
                                            String path,
                                            ChunkProcessor visitor,
                                            UserContext c) {
        visitor.apply(dir.signingPair(), dir.writableFilePointer(), path, Optional.of(dir));
        // a big directory's children carry on in further chunks, each reachable like the first
        AbsoluteCapability dirChunkCap = dir.getPointer().capability;
        CryptreeNode dirChunk = dir.getPointer().fileAccess;
        for (int i = 1; ; i++) {
            Optional<RetrievedCapability> next = dirChunk.getNextChunk(dir.version, dirChunkCap, c.network, Optional.empty(), c.crypto.hasher).join();
            if (next.isEmpty())
                break;
            dirChunkCap = next.get().capability;
            dirChunk = next.get().fileAccess;
            visitor.apply(dir.signingPair(), dirChunkCap, path + "[" + i + "]", Optional.empty());
        }
        Set<FileWrapper> children = dir.getChildren(c.crypto.hasher, c.network).join();
        for (FileWrapper child : children) {
            // a child in a writing space of its own is reached through a link in this directory's
            if (child.isLink())
                visitor.apply(dir.signingPair(), child.getLinkPointer().capability, path + "/" + child.getName() + " (link)", Optional.empty());
            if (! child.isDirectory()) {
                WritableAbsoluteCapability cap = child.writableFilePointer();
                byte[] firstChunk = cap.getMapKey();
                Optional<Bat> firstBat = cap.bat;
                SigningPrivateKeyAndPublicHash childSigner = child.signingPair();
                visitor.apply(childSigner, cap, path + "/" + child.getName(), Optional.of(child));
                int childChunkSize = child.getFileProperties().dataChunkSize();
                for (int i=0; i < child.getSize() / childChunkSize; i++) {
                    byte[] streamSecret = child.getFileProperties().streamSecret.get();
                    Pair<byte[], Optional<Bat>> chunk = FileProperties.calculateMapKey(streamSecret, firstChunk,
                            firstBat, (long) childChunkSize * (i + 1), childChunkSize, c.crypto.hasher).join();
                    visitor.apply(childSigner, cap.withMapKey(chunk.left, chunk.right), path + "/" + child.getName() + "[" + i + "]", Optional.empty());
                }
            } else
                traverseDescendants(child, path + "/" + child.getName(), visitor, c);
        }
    }
}
