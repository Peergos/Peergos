package peergos.server.tests;

import peergos.shared.crypto.asymmetric.SigningDomain;

import org.junit.*;
import org.junit.runner.*;
import org.junit.runners.*;
import peergos.server.*;
import peergos.server.corenode.*;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.hamt.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

@RunWith(Parameterized.class)
public class ChampTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Hasher writeHasher = crypto.hasher;
    private final Function<ByteArrayWrapper, CompletableFuture<byte[]>> hasher;

    public ChampTests(Function<ByteArrayWrapper, CompletableFuture<byte[]>> hasher) {
        this.hasher = hasher;
    }

    public static byte[] identityHash(ByteArrayWrapper key) {
        return Arrays.copyOfRange(key.data, 0, 32);
    }

    @Parameterized.Parameters()
    public static Collection<Object[]> parameters() {
        Function<ByteArrayWrapper, CompletableFuture<byte[]>> identityHash = x -> Futures.of(ChampTests.identityHash(x));
        Function<ByteArrayWrapper, CompletableFuture<byte[]>> blake2b = IpfsCoreNode::keyHash;
        return Arrays.asList(new Object[][] {
                {identityHash},
                {blake2b}
        });
    }

    @Test
    public void insertAndRetrieve() throws Exception {
        DeletableContentAddressedStorage storage = new FileContentAddressedStorage(Files.createTempDirectory("peergos-tmp"),
                new Cid(1, Cid.Codec.LibP2pKey, Multihash.Type.sha2_256, RAMStorage.hash("FileStorage".getBytes())),
                JdbcTransactionStore.build(Main.buildEphemeralSqlite(), new SqliteCommands()),
                (a, b, c, d) -> Futures.of(true), PartitionStatus.DONE, crypto.hasher);
        RamPki pki = new RamPki();
        storage.setPki(pki);
        SigningPrivateKeyAndPublicHash user = createUser(storage, crypto);
        PublicKeyHash owner = user.publicKeyHash;
        pki.reverseLookup.put(owner, "alice");
        Random r = new Random(28);

        Supplier<Multihash> randomHash = () -> {
            byte[] hash = new byte[32];
            r.nextBytes(hash);
            return new Multihash(Multihash.Type.sha2_256, hash);
        };

        Map<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> state = new HashMap<>();

        Champ<CborObject.CborMerkleLink> current = Champ.empty(c -> (CborObject.CborMerkleLink)c);
        TransactionId tid = storage.startTransaction(owner).get();
        Multihash currentHash = storage.put(owner, user, current.serialize(), writeHasher, tid).get();
        int bitWidth = 5;
        int maxCollisions = 3;
        // build a random tree and keep track of the state
        int nKeys = 1000;
        for (int i = 0; i < nKeys; i++) {
            ByteArrayWrapper key = new ByteArrayWrapper(randomHash.get().toBytes());
            Multihash value = randomHash.get();
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.put(owner, user, key, hasher.apply(key).join(), 0,
                    Optional.empty(), Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage, writeHasher, currentHash).get();
            Optional<CborObject.CborMerkleLink> result = updated.left.get(owner, key, hasher.apply(key).join(), 0, bitWidth, storage).get();
            if (! result.equals(Optional.of(new CborObject.CborMerkleLink(value))))
                throw new IllegalStateException("Incorrect result!");
            current = updated.left;
            currentHash = updated.right;
            state.put(key, Optional.of(new CborObject.CborMerkleLink(value)));
        }

        // check every mapping
        for (Map.Entry<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> e : state.entrySet()) {
            Optional<CborObject.CborMerkleLink> res = current.get(owner, e.getKey(), hasher.apply(e.getKey()).join(), 0, bitWidth, storage).get();
            if (! res.equals(e.getValue()))
                throw new IllegalStateException("Incorrect state!");
        }

        long size = current.size(owner, 0, storage).get();
        if (size != nKeys)
            throw new IllegalStateException("Incorrect number of mappings! " + size);

        // change the value for every key and check
        for (Map.Entry<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> e : state.entrySet()) {
            ByteArrayWrapper key = e.getKey();
            Multihash value = randomHash.get();
            Optional<CborObject.CborMerkleLink> currentValue = current.get(owner, e.getKey(), hasher.apply(e.getKey()).join(), 0, bitWidth, storage).get();
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.put(owner, user, key, hasher.apply(key).join(), 0, currentValue,
                    Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage, writeHasher, currentHash).get();
            Optional<CborObject.CborMerkleLink> result = updated.left.get(owner, key, hasher.apply(key).join(), 0, bitWidth, storage).get();
            if (! result.equals(Optional.of(new CborObject.CborMerkleLink(value))))
                throw new IllegalStateException("Incorrect result!");
            state.put(key, Optional.of(new CborObject.CborMerkleLink(value)));
            current = updated.left;
            currentHash = updated.right;
        }

        // remove each key and check the mapping is gone
        for (Map.Entry<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> e : state.entrySet()) {
            ByteArrayWrapper key = e.getKey();
            Optional<CborObject.CborMerkleLink> currentValue = current.get(owner, e.getKey(), hasher.apply(e.getKey()).join(), 0, bitWidth, storage).get();
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.remove(owner, user, key, hasher.apply(key).join(), 0, currentValue,
                    bitWidth, maxCollisions, Optional.empty(), tid, storage, writeHasher, currentHash).get();
            Optional<CborObject.CborMerkleLink> result = updated.left.get(owner, key, hasher.apply(key).join(), 0, bitWidth, storage).get();
            if (! result.equals(Optional.empty()))
                throw new IllegalStateException("Incorrect state!");
        }

        // add a random mapping, then remove it, and check we return to the canonical state
        for (int i = 0; i < 100; i++) {
            ByteArrayWrapper key = new ByteArrayWrapper(randomHash.get().toBytes());
            Multihash value = randomHash.get();
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.put(owner, user, key, hasher.apply(key).join(), 0, Optional.empty(),
                    Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage, writeHasher, currentHash).get();
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> removed = updated.left.remove(owner, user, key, hasher.apply(key).join(), 0,
                    Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, Optional.empty(), tid, storage, writeHasher, updated.right).get();
            if (! removed.right.equals(currentHash))
                throw new IllegalStateException("Non canonical state!");
        }

        testInsertionOrderIndependence(state, currentHash, bitWidth, maxCollisions, storage, user);
    }

    private void testInsertionOrderIndependence(Map<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> state,
                                                Multihash expectedRoot,
                                                int bitWidth,
                                                int maxCollisions,
                                                ContentAddressedStorage storage,
                                                SigningPrivateKeyAndPublicHash user) {
        ArrayList<Map.Entry<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>>> mappings = new ArrayList<>(state.entrySet());
        Random r = new Random();
        int orderings = 1;
        for (int i = 0; i < orderings; i++) {
            Collections.shuffle(mappings, r);
            Champ<CborObject.CborMerkleLink> current = Champ.empty(c -> (CborObject.CborMerkleLink)c);
            TransactionId tid = storage.startTransaction(user.publicKeyHash).join();
            Multihash currentHash = storage.put(user.publicKeyHash, user, current.serialize(), writeHasher, tid).join();
            for (int k=0; k < mappings.size(); k++) {
                ByteArrayWrapper key = mappings.get(k).getKey();
                Multihash value = mappings.get(k).getValue().get().target;
                Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.put(user.publicKeyHash, user, key, hasher.apply(key).join(), 0,
                        Optional.empty(), Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage,
                        writeHasher, currentHash).join();
                current = updated.left;
                currentHash = updated.right;
            }
            if (! currentHash.equals(expectedRoot))
                throw new IllegalStateException("Champ is not insertion order independent!");
        }
    }

    @Test
    public void diff() throws Exception {
        DeletableContentAddressedStorage storage = new FileContentAddressedStorage(Files.createTempDirectory("peergos-tmp"),
                new Cid(1, Cid.Codec.LibP2pKey, Multihash.Type.sha2_256, RAMStorage.hash("FileStorage".getBytes())),
                JdbcTransactionStore.build(Main.buildEphemeralSqlite(), new SqliteCommands()),
                (a, b, c, d) -> Futures.of(true), PartitionStatus.DONE, crypto.hasher);
        RamPki pki = new RamPki();
        storage.setPki(pki);
        SigningPrivateKeyAndPublicHash user = createUser(storage, crypto);
        pki.reverseLookup.put(user.publicKeyHash, "eve");
        Random r = new Random(28);

        Supplier<Multihash> randomHash = () -> {
            byte[] hash = new byte[32];
            r.nextBytes(hash);
            return new Multihash(Multihash.Type.sha2_256, hash);
        };

        Map<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> state = new HashMap<>();

        Champ<CborObject.CborMerkleLink> current = Champ.empty(c -> (CborObject.CborMerkleLink)c);
        TransactionId tid = storage.startTransaction(user.publicKeyHash).get();
        Multihash currentHash = storage.put(user.publicKeyHash, user, current.serialize(), writeHasher, tid).get();
        int bitWidth = 4;
        int maxCollisions = 2;
        // build a random tree and keep track of the state
        for (int i = 0; i < 100; i++) {
            ByteArrayWrapper key = new ByteArrayWrapper(new byte[]{0, (byte)i, 0});
            Multihash value = randomHash.get();
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.put(user.publicKeyHash, user, key, hasher.apply(key).join(), 0,
                    Optional.empty(), Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage,
                    writeHasher, currentHash).get();
            current = updated.left;
            currentHash = updated.right;
            state.put(key, Optional.of(new CborObject.CborMerkleLink(value)));
        }
        Cid ourId = new Cid(1, Cid.Codec.Raw, Multihash.Type.sha2_256, new byte[32]);

        List<ByteArrayWrapper> keys = state.keySet().stream().collect(Collectors.toList());
        // update random entries
        for (int i=0; i < 100; i++) {
            ByteArrayWrapper key = keys.get(r.nextInt(keys.size()));
            Optional<CborObject.CborMerkleLink> currentValue = state.get(key);
            Optional<CborObject.CborMerkleLink> newValue = r.nextBoolean() ? Optional.of(new CborObject.CborMerkleLink(randomHash.get())) : Optional.empty();
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.put(user.publicKeyHash, user, key, hasher.apply(key).join(), 0, currentValue,
                    newValue, bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage, writeHasher, currentHash).get();
            List<Triple<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>, Optional<CborObject.CborMerkleLink>>> diffs = new ArrayList<>();

            IpfsCoreNode.applyToDiff(Collections.emptyList(), ourId, user.publicKeyHash, MaybeMultihash.of(currentHash), MaybeMultihash.of(updated.right), 0, hasher,
                    Collections.emptyList(), Collections.emptyList(), diffs::add, bitWidth, storage, crypto.hasher, c -> (CborObject.CborMerkleLink)c).join();
            if (diffs.size() != 1 || ! diffs.get(0).equals(new Triple<>(key, currentValue, newValue)))
                throw new IllegalStateException("Incorrect champ diff updating element!");
        }

        // add a random entry
        for (int i=0; i < 100; i++) {
            byte[] keyBytes = new byte[32];
            r.nextBytes(keyBytes);
            ByteArrayWrapper key = new ByteArrayWrapper(keyBytes);
            Optional<CborObject.CborMerkleLink> currentValue = Optional.ofNullable(state.get(key))
                    .orElse(Optional.empty());
            Optional<CborObject.CborMerkleLink> newValue = Optional.of(new CborObject.CborMerkleLink(randomHash.get()));
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.put(user.publicKeyHash, user, key, hasher.apply(key).join(), 0, currentValue,
                    newValue, bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage, writeHasher, currentHash).get();
            List<Triple<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>, Optional<CborObject.CborMerkleLink>>> diffs = new ArrayList<>();

            IpfsCoreNode.applyToDiff(Collections.emptyList(), ourId, user.publicKeyHash, MaybeMultihash.of(currentHash), MaybeMultihash.of(updated.right), 0, hasher,
                    Collections.emptyList(), Collections.emptyList(), diffs::add, bitWidth, storage, crypto.hasher, c -> (CborObject.CborMerkleLink)c).join();
            if (diffs.size() != 1 || ! diffs.get(0).equals(new Triple<>(key, currentValue, newValue)))
                throw new IllegalStateException("Incorrect champ diff updating element!");
        }

        // add random entries which share a key prefix
        for (int i=0; i < 100; i++) {
            ByteArrayWrapper keyPrefix = keys.get(r.nextInt(keys.size()));
            byte[] longerKey = Arrays.copyOfRange(keyPrefix.data, 0, keyPrefix.data.length + 1);
            longerKey[longerKey.length - 1] = (byte) r.nextInt();
            ByteArrayWrapper key = new ByteArrayWrapper(longerKey);
            Optional<CborObject.CborMerkleLink> currentValue = Optional.empty();
            Optional<CborObject.CborMerkleLink> newValue = Optional.of(new CborObject.CborMerkleLink(randomHash.get()));
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.put(user.publicKeyHash, user, key, hasher.apply(key).join(), 0, currentValue,
                    newValue, bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage, writeHasher, currentHash).get();
            List<Triple<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>, Optional<CborObject.CborMerkleLink>>> diffs = new ArrayList<>();
            IpfsCoreNode.applyToDiff(Collections.emptyList(), ourId, user.publicKeyHash, MaybeMultihash.of(currentHash), MaybeMultihash.of(updated.right), 0, hasher,
                    Collections.emptyList(), Collections.emptyList(), diffs::add, bitWidth, storage, crypto.hasher, c -> (CborObject.CborMerkleLink)c).join();
            if (diffs.size() != 1 || ! diffs.get(0).equals(new Triple<>(key, currentValue, newValue)))
                throw new IllegalStateException("Incorrect champ diff updating element!");
        }
    }

    @Test
    public void canonicalDelete() throws Exception {
        RAMStorage storage = new RAMStorage(crypto.hasher);
        int bitWidth = 5;
        int maxCollisions = 3;
        SigningPrivateKeyAndPublicHash user = createUser(storage, crypto);
        Random r = new Random(28);

        Supplier<Multihash> randomHash = () -> {
            byte[] hash = new byte[32];
            r.nextBytes(hash);
            return new Multihash(Multihash.Type.sha2_256, hash);
        };
        TransactionId tid = storage.startTransaction(user.publicKeyHash).get();

        for (int prefixLen = 0; prefixLen < 5; prefixLen++)
            for (int i=0; i < 100; i++) {
                int suffixLen = 5;
                int nKeys = r.nextInt(10);
                Pair<Champ<CborObject.CborMerkleLink>, Multihash> root = randomTree(user, r, prefixLen, suffixLen, nKeys, bitWidth, maxCollisions,
                        Optional.empty(), hasher, randomHash, storage);
                byte[] keyBytes = new byte[prefixLen + suffixLen];
                r.nextBytes(keyBytes);
                ByteArrayWrapper key = new ByteArrayWrapper(keyBytes);
                Multihash value = randomHash.get();
                Pair<Champ<CborObject.CborMerkleLink>, Multihash> added = root.left.put(user.publicKeyHash, user, key, hasher.apply(key).join(), 0,
                        Optional.empty(), Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage,
                        writeHasher, root.right).get();
                Pair<Champ<CborObject.CborMerkleLink>, Multihash> removed = added.left.remove(user.publicKeyHash, user, key, hasher.apply(key).join(), 0,
                        Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, Optional.empty(), tid, storage, writeHasher, added.right).get();
                if (! removed.right.equals(root.right))
                    throw new IllegalStateException("Non canonical delete!");
            }
    }

    @Test
    public void diffSeesEveryAddAndDelete() throws Exception {
        RAMStorage storage = new RAMStorage(crypto.hasher);
        int bitWidth = ChampWrapper.BIT_WIDTH;
        int maxCollisions = ChampWrapper.MAX_HASH_COLLISIONS_PER_LEVEL;
        SigningPrivateKeyAndPublicHash user = createUser(storage, crypto);
        PublicKeyHash owner = user.publicKeyHash;
        Random r = new Random(28);
        Supplier<Multihash> randomHash = () -> {
            byte[] hash = new byte[32];
            r.nextBytes(hash);
            return new Multihash(Multihash.Type.sha2_256, hash);
        };
        Function<Cborable, CborObject.CborMerkleLink> fromCbor = c -> (CborObject.CborMerkleLink) c;
        TransactionId tid = storage.startTransaction(owner).get();

        for (int i = 0; i < 100; i++) {
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> original = randomTree(user, r, 0, 32, 30 + r.nextInt(30),
                    bitWidth, maxCollisions, Optional.empty(), hasher, randomHash, storage);
            Map<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> existing = new LinkedHashMap<>();
            ChampUtil.applyToDiff(owner, MaybeMultihash.empty(), MaybeMultihash.of(original.right), 0, hasher,
                    Collections.emptyList(), Collections.emptyList(), t -> existing.put(t.left, t.right), bitWidth, storage, fromCbor).join();

            Set<ByteArrayWrapper> changed = new HashSet<>();
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = original;
            for (ByteArrayWrapper key : existing.keySet()) {
                if (changed.size() == 17)
                    break;
                updated = updated.left.remove(owner, user, key, hasher.apply(key).join(), 0, existing.get(key), bitWidth,
                        maxCollisions, Optional.empty(), tid, storage, writeHasher, updated.right).get();
                changed.add(key);
            }
            for (int j = 0; j < 10; j++) {
                byte[] keyBytes = new byte[32];
                r.nextBytes(keyBytes);
                ByteArrayWrapper key = new ByteArrayWrapper(keyBytes);
                updated = updated.left.put(owner, user, key, hasher.apply(key).join(), 0, Optional.empty(),
                        Optional.of(new CborObject.CborMerkleLink(randomHash.get())), bitWidth, maxCollisions, Optional.empty(),
                        hasher, tid, storage, writeHasher, updated.right).get();
                changed.add(key);
            }
            Set<ByteArrayWrapper> seen = new HashSet<>();
            ChampUtil.applyToDiff(owner, MaybeMultihash.of(original.right), MaybeMultihash.of(updated.right), 0, hasher,
                    Collections.emptyList(), Collections.emptyList(), t -> seen.add(t.left), bitWidth, storage, fromCbor).join();
            Assert.assertEquals("A merge keeps only the changes the diff sees", changed, seen);
        }
    }

    /** A champ node the storage doesn't have isn't an empty one, which a merge would take as everything below it deleted. */
    @Test
    public void diffFailsOnAMissingNode() throws Exception {
        RAMStorage storage = new RAMStorage(crypto.hasher);
        PublicKeyHash owner = createUser(storage, crypto).publicKeyHash;
        byte[] hash = new byte[32];
        new Random(29).nextBytes(hash);
        Cid missing = new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, hash);
        try {
            ChampUtil.<CborObject.CborMerkleLink>applyToDiff(owner, MaybeMultihash.empty(), MaybeMultihash.of(missing), 0, hasher,
                    Collections.emptyList(), Collections.emptyList(), t -> {}, ChampWrapper.BIT_WIDTH, storage,
                    c -> (CborObject.CborMerkleLink) c).join();
            Assert.fail("Took a missing champ node for an empty one");
        } catch (CompletionException expected) {}
    }

    @Test
    public void merge() throws Exception {
        RAMStorage storage = new RAMStorage(crypto.hasher);
        int bitWidth = 5;
        int maxCollisions = 3;
        SigningPrivateKeyAndPublicHash user = createUser(storage, crypto);
        PublicKeyHash owner = user.publicKeyHash;
        Random r = new Random(28);

        Supplier<Multihash> randomHash = () -> {
            byte[] hash = new byte[32];
            r.nextBytes(hash);
            return new Multihash(Multihash.Type.sha2_256, hash);
        };
        TransactionId tid = storage.startTransaction(user.publicKeyHash).get();

        for (int prefixLen = 0; prefixLen < 5; prefixLen++)
            for (int i=0; i < 100; i++) {
                int suffixLen = 5;
                int nKeys = r.nextInt(10);
                Pair<Champ<CborObject.CborMerkleLink>, Multihash> root = randomTree(user, r, prefixLen, suffixLen, nKeys, bitWidth, maxCollisions,
                        Optional.empty(), hasher, randomHash, storage);

                Map<ByteArrayWrapper, Triple<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>, Optional<CborObject.CborMerkleLink>>> original = new HashMap<>();
                Function<Cborable, CborObject.CborMerkleLink> fromCbor = c -> (CborObject.CborMerkleLink) c;
                ChampUtil.applyToDiff(owner, MaybeMultihash.empty(), MaybeMultihash.of(root.right), 0, hasher,
                        Collections.emptyList(), Collections.emptyList(), t -> original.put(t.left, t), bitWidth, storage, fromCbor).join();

                Map<ByteArrayWrapper, Triple<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>, Optional<CborObject.CborMerkleLink>>> remoteUpdated = new HashMap<>(original);
                Pair<Champ<CborObject.CborMerkleLink>, Multihash> remoteRoot = root;
                for (int j=0; j < 10; j++) {
                    byte[] keyBytes = new byte[prefixLen + suffixLen];
                    r.nextBytes(keyBytes);
                    ByteArrayWrapper key = new ByteArrayWrapper(keyBytes);
                    Multihash value = randomHash.get();
                    if (original.containsKey(key) || remoteUpdated.containsKey(key))
                        continue;
                    remoteUpdated.put(key, new Triple<>(key, Optional.empty(), Optional.of(new CborObject.CborMerkleLink(value))));
                    remoteRoot = remoteRoot.left.put(user.publicKeyHash, user, key, hasher.apply(key).join(), 0,
                            Optional.empty(), Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage,
                            writeHasher, root.right).get();
                }

                Map<ByteArrayWrapper, Triple<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>, Optional<CborObject.CborMerkleLink>>> localUpdated = new HashMap<>(original);
                Pair<Champ<CborObject.CborMerkleLink>, Multihash> localRoot = root;
                for (int j=0; j < 10; j++) {
                    byte[] keyBytes = new byte[prefixLen + suffixLen];
                    r.nextBytes(keyBytes);
                    ByteArrayWrapper key = new ByteArrayWrapper(keyBytes);
                    Multihash value = randomHash.get();
                    if (remoteUpdated.containsKey(key) || localUpdated.containsKey(key))
                        continue;
                    localUpdated.put(key, new Triple<>(key, Optional.empty(), Optional.of(new CborObject.CborMerkleLink(value))));
                    localRoot = localRoot.left.put(user.publicKeyHash, user, key, hasher.apply(key).join(), 0,
                            Optional.empty(), Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage,
                            writeHasher, root.right).get();
                }
                Pair<Champ<CborObject.CborMerkleLink>, Multihash> merged = ChampUtil.merge(owner, user, MaybeMultihash.of(root.right), MaybeMultihash.of(localRoot.right),
                        MaybeMultihash.of(remoteRoot.right), Optional.empty(), tid, bitWidth, maxCollisions, hasher, fromCbor, storage, writeHasher).join();

                Map<ByteArrayWrapper, Multihash> newMappings = new HashMap<>();
                ChampUtil.applyToDiff(owner, MaybeMultihash.empty(), MaybeMultihash.of(merged.right), 0,
                        hasher, Collections.emptyList(), Collections.emptyList(), t -> {
                            newMappings.put(t.left, t.right.get().target);
                        }, bitWidth, storage, fromCbor).join();
                Assert.assertTrue(newMappings.keySet().containsAll(localUpdated.keySet()));
                Assert.assertTrue(newMappings.keySet().containsAll(remoteUpdated.keySet()));
            }
    }

    @Test
    public void mirrorOnRoot() throws Exception {
        RAMStorage storage = new RAMStorage(crypto.hasher);
        int bitWidth = 5;
        int maxCollisions = 3;
        SigningPrivateKeyAndPublicHash user = createUser(storage, crypto);
        Random r = new Random(28);

        Supplier<Multihash> randomHash = () -> {
            byte[] hash = new byte[32];
            r.nextBytes(hash);
            return new Multihash(Multihash.Type.sha2_256, hash);
        };
        TransactionId tid = storage.startTransaction(user.publicKeyHash).get();
        Optional<BatId> mirrorBat = Optional.of(Bat.random(crypto.random).calculateId(crypto.hasher).join());

        for (int prefixLen = 0; prefixLen < 5; prefixLen++)
            for (int i=0; i < 100; i++) {
                int suffixLen = 5;
                int nKeys = r.nextInt(10);
                Pair<Champ<CborObject.CborMerkleLink>, Multihash> root = randomTree(user, r, prefixLen, suffixLen, nKeys, bitWidth, maxCollisions,
                        mirrorBat, hasher, randomHash, storage);
                byte[] keyBytes = new byte[prefixLen + suffixLen];
                r.nextBytes(keyBytes);
                ByteArrayWrapper key = new ByteArrayWrapper(keyBytes);
                Multihash value = randomHash.get();
                Pair<Champ<CborObject.CborMerkleLink>, Multihash> added = root.left.put(user.publicKeyHash, user, key, hasher.apply(key).join(), 0,
                        Optional.empty(), Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, mirrorBat, hasher, tid, storage,
                        writeHasher, root.right).get();
                Assert.assertTrue(added.left.mirrorBat.isPresent());

                Pair<Champ<CborObject.CborMerkleLink>, Multihash> removed = added.left.remove(user.publicKeyHash, user, key, hasher.apply(key).join(), 0,
                        Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, mirrorBat, tid, storage, writeHasher, added.right).get();
                Assert.assertTrue(removed.left.mirrorBat.isPresent());
                if (! removed.right.equals(root.right))
                    throw new IllegalStateException("Non canonical delete!");
            }
    }

    @Test
    public void correctDelete() throws Exception {
        DeletableContentAddressedStorage storage = new FileContentAddressedStorage(Files.createTempDirectory("peergos-tmp"),
                new Cid(1, Cid.Codec.LibP2pKey, Multihash.Type.sha2_256, RAMStorage.hash("FileStorage".getBytes())),
                JdbcTransactionStore.build(Main.buildEphemeralSqlite(), new SqliteCommands()),
                (a, b, c, d) -> Futures.of(true), PartitionStatus.DONE, crypto.hasher);
        RamPki pki = new RamPki();
        storage.setPki(pki);
        SigningPrivateKeyAndPublicHash user = createUser(storage, crypto);
        PublicKeyHash owner = user.publicKeyHash;
        pki.reverseLookup.put(owner, "bob");
        Random r = new Random(28);

        Supplier<Multihash> randomHash = () -> {
            byte[] hash = new byte[32];
            r.nextBytes(hash);
            return new Multihash(Multihash.Type.sha2_256, hash);
        };

        Map<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> state = new HashMap<>();

        Champ<CborObject.CborMerkleLink> current = Champ.empty(c -> (CborObject.CborMerkleLink)c);
        TransactionId tid = storage.startTransaction(user.publicKeyHash).get();
        Multihash currentHash = storage.put(user.publicKeyHash, user, current.serialize(), writeHasher, tid).get();
        int bitWidth = 4;
        int maxCollisions = 2;
        // build a random tree and keep track of the state
        for (int i = 0; i < 3; i++) {
            ByteArrayWrapper key = new ByteArrayWrapper(new byte[]{0, (byte)i, 0});
            Multihash value = randomHash.get();
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.put(user.publicKeyHash, user, key, hasher.apply(key).join(), 0,
                    Optional.empty(), Optional.of(new CborObject.CborMerkleLink(value)), bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage,
                    writeHasher, currentHash).get();
            current = updated.left;
            currentHash = updated.right;
            state.put(key, Optional.of(new CborObject.CborMerkleLink(value)));
        }

        // check every mapping
        for (Map.Entry<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> e : state.entrySet()) {
            Optional<CborObject.CborMerkleLink> res = current.get(owner, e.getKey(), hasher.apply(e.getKey()).join(), 0, bitWidth, storage).get();
            if (! res.equals(e.getValue()))
                throw new IllegalStateException("Incorrect state!");
        }

        long size = current.size(owner, 0, storage).get();
        if (size != 3)
            throw new IllegalStateException("Incorrect number of mappings! " + size);

        // delete one entry
        ByteArrayWrapper key = new ByteArrayWrapper(new byte[]{0, 1, 0});
        Optional<CborObject.CborMerkleLink> currentValue = current.get(owner, key, hasher.apply(key).join(), 0, bitWidth, storage).get();
        Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.remove(user.publicKeyHash, user, key, hasher.apply(key).join(), 0, currentValue,
                bitWidth, maxCollisions, Optional.empty(), tid, storage, writeHasher, currentHash).get();
        current = updated.left;
        state.remove(key);
        Optional<CborObject.CborMerkleLink> result = updated.left.get(owner, key, hasher.apply(key).join(), 0, bitWidth, storage).get();
        if (! result.equals(Optional.empty()))
            throw new IllegalStateException("Incorrect state!");

        long size_after_delete = current.size(owner, 0, storage).get();
        if (size_after_delete != 2)
            throw new IllegalStateException("Incorrect number of mappings! " + size);

        // check every mapping
        for (Map.Entry<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> e : state.entrySet()) {
            Optional<CborObject.CborMerkleLink> res = current.get(owner, e.getKey(), hasher.apply(e.getKey()).join(), 0, bitWidth, storage).get();
            if (! res.equals(e.getValue()))
                throw new IllegalStateException("Incorrect state!");
        }
    }

    @Test
    public void bulkDelete() throws Exception {
        RAMStorage storage = new RAMStorage(crypto.hasher);
        int bitWidth = 5;
        int maxCollisions = 3;
        SigningPrivateKeyAndPublicHash user = createUser(storage, crypto);
        PublicKeyHash owner = user.publicKeyHash;
        Random r = new Random(42);

        Supplier<Multihash> randomHash = () -> {
            byte[] hash = new byte[32];
            r.nextBytes(hash);
            return new Multihash(Multihash.Type.sha2_256, hash);
        };
        TransactionId tid = storage.startTransaction(owner).get();

        int nKeys = 1000;
        List<ByteArrayWrapper> keys = new ArrayList<>();
        List<CborObject.CborMerkleLink> values = new ArrayList<>();

        Champ<CborObject.CborMerkleLink> current = Champ.empty(c -> (CborObject.CborMerkleLink) c);
        Multihash currentHash = storage.put(owner, user, current.serialize(), writeHasher, tid).get();

        for (int i = 0; i < nKeys; i++) {
            ByteArrayWrapper key = new ByteArrayWrapper(randomHash.get().toBytes());
            CborObject.CborMerkleLink value = new CborObject.CborMerkleLink(randomHash.get());
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.put(owner, user, key,
                    hasher.apply(key).join(), 0, Optional.empty(), Optional.of(value),
                    bitWidth, maxCollisions, Optional.empty(), hasher, tid, storage, writeHasher, currentHash).get();
            current = updated.left;
            currentHash = updated.right;
            keys.add(key);
            values.add(value);
        }
        Assert.assertEquals(nKeys, (long) current.size(owner, 0, storage).get());

        Map<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> expectedAll = new HashMap<>();
        for (int i = 0; i < nKeys; i++) expectedAll.put(keys.get(i), Optional.of(values.get(i)));

        // --- Full bulk delete ---
        List<Pair<ByteArrayWrapper, byte[]>> allKeysAndHashes = keys.stream()
                .map(k -> new Pair<>(k, hasher.apply(k).join()))
                .collect(Collectors.toList());

        Pair<Champ<CborObject.CborMerkleLink>, Multihash> afterBulk = current.removeAll(owner, user,
                allKeysAndHashes, expectedAll, 0, bitWidth, maxCollisions, Optional.empty(),
                tid, storage, writeHasher, currentHash).get();

        Assert.assertEquals("tree must be empty after full bulk delete", 0L,
                (long) afterBulk.left.size(owner, 0, storage).get());
        for (ByteArrayWrapper key : keys) {
            Optional<CborObject.CborMerkleLink> res = afterBulk.left.get(owner, key,
                    hasher.apply(key).join(), 0, bitWidth, storage).get();
            Assert.assertEquals(Optional.empty(), res);
        }

        // Root must match the result of sequential removes (canonical structure)
        Champ<CborObject.CborMerkleLink> seqCurrent = current;
        Multihash seqHash = currentHash;
        for (int i = 0; i < nKeys; i++) {
            ByteArrayWrapper key = keys.get(i);
            seqCurrent = seqCurrent.remove(owner, user, key, hasher.apply(key).join(), 0,
                    Optional.of(values.get(i)), bitWidth, maxCollisions, Optional.empty(),
                    tid, storage, writeHasher, seqHash).get().left;
            seqHash = seqCurrent.equals(Champ.empty(c -> (CborObject.CborMerkleLink) c))
                    ? seqHash  // will be recomputed below
                    : seqHash; // placeholder — we just need the final seqHash
        }
        // Recompute seqHash properly
        seqCurrent = current;
        seqHash = currentHash;
        for (int i = 0; i < nKeys; i++) {
            ByteArrayWrapper key = keys.get(i);
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> step = seqCurrent.remove(owner, user,
                    key, hasher.apply(key).join(), 0, Optional.of(values.get(i)),
                    bitWidth, maxCollisions, Optional.empty(), tid, storage, writeHasher, seqHash).get();
            seqCurrent = step.left;
            seqHash = step.right;
        }
        Assert.assertEquals("full bulkDelete root must match sequential remove", seqHash, afterBulk.right);

        // --- Partial bulk delete: remove the first half, keep the second half ---
        int half = nKeys / 2;
        List<Pair<ByteArrayWrapper, byte[]>> partialKeysAndHashes = keys.subList(0, half).stream()
                .map(k -> new Pair<>(k, hasher.apply(k).join()))
                .collect(Collectors.toList());
        Map<ByteArrayWrapper, Optional<CborObject.CborMerkleLink>> partialExpected = new HashMap<>();
        for (int i = 0; i < half; i++) partialExpected.put(keys.get(i), Optional.of(values.get(i)));

        Pair<Champ<CborObject.CborMerkleLink>, Multihash> afterPartial = current.removeAll(owner, user,
                partialKeysAndHashes, partialExpected, 0, bitWidth, maxCollisions, Optional.empty(),
                tid, storage, writeHasher, currentHash).get();

        Assert.assertEquals("size must be half after partial bulk delete", (long) half,
                (long) afterPartial.left.size(owner, 0, storage).get());

        for (int i = 0; i < half; i++) {
            Optional<CborObject.CborMerkleLink> res = afterPartial.left.get(owner, keys.get(i),
                    hasher.apply(keys.get(i)).join(), 0, bitWidth, storage).get();
            Assert.assertEquals("deleted key must be absent", Optional.empty(), res);
        }
        for (int i = half; i < nKeys; i++) {
            Optional<CborObject.CborMerkleLink> res = afterPartial.left.get(owner, keys.get(i),
                    hasher.apply(keys.get(i)).join(), 0, bitWidth, storage).get();
            Assert.assertEquals("kept key must still be present", Optional.of(values.get(i)), res);
        }

        // Partial bulk-remove root must match sequential removes of the same keys
        Champ<CborObject.CborMerkleLink> seqPartial = current;
        Multihash seqPartialHash = currentHash;
        for (int i = 0; i < half; i++) {
            ByteArrayWrapper key = keys.get(i);
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> step = seqPartial.remove(owner, user,
                    key, hasher.apply(key).join(), 0, Optional.of(values.get(i)),
                    bitWidth, maxCollisions, Optional.empty(), tid, storage, writeHasher, seqPartialHash).get();
            seqPartial = step.left;
            seqPartialHash = step.right;
        }
        Assert.assertEquals("partial bulkDelete root must match sequential remove", seqPartialHash, afterPartial.right);
    }

    private static byte[] randomKey(byte[] startingWith, int extraBytes, Random r) {
        byte[] suffix = new byte[extraBytes];
        r.nextBytes(suffix);
        byte[] res = new byte[startingWith.length + extraBytes];
        System.arraycopy(startingWith, 0, res, 0, startingWith.length);
        System.arraycopy(suffix, 0, res, startingWith.length, suffix.length);
        return res;
    }

    private static Pair<Champ<CborObject.CborMerkleLink>, Multihash> randomTree(SigningPrivateKeyAndPublicHash user,
                                                     Random r,
                                                     int prefixLen,
                                                     int suffixLen,
                                                     int nKeys,
                                                     int bitWidth,
                                                     int maxCollisions,
                                                     Optional<BatId> mirrorBat,
                                                     Function<ByteArrayWrapper, CompletableFuture<byte[]>> hasher,
                                                     Supplier<Multihash> randomHash,
                                                     RAMStorage storage) throws Exception {
        Champ<CborObject.CborMerkleLink> current = Champ.empty(c -> (CborObject.CborMerkleLink)c).withBat(mirrorBat);
        TransactionId tid = storage.startTransaction(user.publicKeyHash).get();
        Multihash currentHash = storage.put(user.publicKeyHash, user, current.serialize(), writeHasher, tid).get();
        // build a random tree and keep track of the state
        byte[] prefix = new byte[prefixLen];
        r.nextBytes(prefix);
        for (int i = 0; i < nKeys; i++) {
            ByteArrayWrapper key = new ByteArrayWrapper(randomKey(prefix, suffixLen, r));
            Multihash value = randomHash.get();
            Pair<Champ<CborObject.CborMerkleLink>, Multihash> updated = current.put(user.publicKeyHash, user, key,
                    hasher.apply(key).join(), 0, Optional.empty(), Optional.of(new CborObject.CborMerkleLink(value)),
                    bitWidth, maxCollisions, mirrorBat, hasher, tid, storage, writeHasher, currentHash).get();
            current = updated.left;
            currentHash = updated.right;
        }
        return new Pair<>(current, currentHash);
    }

    public static SigningPrivateKeyAndPublicHash createUser(ContentAddressedStorage storage, Crypto crypto) {
        SigningKeyPair random = SigningKeyPair.random(crypto.random, crypto.signer);
        try {
            PublicKeyHash ownerHash = ContentAddressedStorage.hashKey(random.publicSigningKey);
            TransactionId tid = storage.startTransaction(ownerHash).get();
            PublicKeyHash publicHash = storage.putSigningKey(
                    random.secretSigningKey.signMessage(random.publicSigningKey.serialize(), SigningDomain.SIGNING_KEY).join(),
                    ownerHash,
                    random.publicSigningKey, tid).get();
            return new SigningPrivateKeyAndPublicHash(publicHash, random.secretSigningKey);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
