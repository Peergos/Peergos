package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.mutable.*;
import peergos.server.space.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** A legacy account's password change replaces its identity, and its old identity's WriterData stays signed by the
 *  old key. Whoever holds that key, as anyone will once Ed25519 is broken, can rewrite it, and the server mustn't
 *  take it as the account's word: it goes by the identity at the tail of the chain.
 */
public class SupersededIdentityTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.useMemoryDbs(UserTests.buildArgs()).with("useIPFS", "false");
    private static UserService service;
    private static NetworkAccess network;
    private static final Random random = new Random(41);

    private static boolean hybridBefore;

    @BeforeClass
    public static void init() {
        hybridBefore = SigningKeyPair.HYBRID_WRITERS;
        service = Main.PKI_INIT.main(args).localApi;
        network = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    @AfterClass
    public static void reset() {
        SigningKeyPair.HYBRID_WRITERS = hybridBefore;
    }

    /** A legacy account, with a file, whose password change has given it a new identity */
    private static class Upgraded {
        final String username = generateUsername(random), password = generatePassword(), newPassword = generatePassword();
        final SigningPrivateKeyAndPublicHash oldIdentity;
        final UserContext context;
        final Path file;
        final byte[] data = new byte[1500];
        final String link;

        Upgraded() {
            SigningKeyPair.HYBRID_WRITERS = false;
            UserContext legacy = UserContext.signUpGeneral(username, password, "", Optional.empty(), id -> {},
                    Optional.empty(), LocalDate.now().plusMonths(2), network.clear(), crypto,
                    SecretGenerationAlgorithm.getLegacy(crypto.random), x -> {}).join();
            oldIdentity = legacy.signer;
            random.nextBytes(data);
            Path home = PathUtil.get(username);
            legacy.getByPath(home).join().get()
                    .uploadOrReplaceFile("a.bin", AsyncReader.build(data), data.length, legacy.network, crypto, () -> false, x -> {})
                    .join();
            file = home.resolve("a.bin");
            // made under the old identity, so it names it
            link = legacy.createSecretLink("/" + file, false, Optional.empty(), Optional.<Integer>empty(), "", false)
                    .join().toLinkString(oldIdentity.publicKeyHash);

            legacy.changePassword(password, newPassword, UserTests::noMfa).join();
            context = UserContext.signIn(username, newPassword, UserTests::noMfa, network.clear(), crypto).join();
            Assert.assertNotEquals(oldIdentity.publicKeyHash, context.signer.publicKeyHash);
        }

        /** Rewrite the old identity's WriterData, signed by the old key, as an attacker holding it could. Its pointer
         *  is frozen, so this goes below the server's ownership check, as a write it missed would, e.g. one taken
         *  by a server whose copy of the chain is behind.
         */
        void rewriteOldIdentity(BiFunction<WriterData, ContentAddressedStorage, WriterData> change) throws Exception {
            PublicKeyHash old = oldIdentity.publicKeyHash;
            CommittedWriterData current = WriterData.getWriterData(old, old, service.mutable, service.storage).join();
            // its blocks too go beneath the check, as the server refuses a replaced identity's writes
            ContentAddressedStorage uncheckedBlocks = uncheckedStorage(service.storage, Collections.newSetFromMap(new IdentityHashMap<>()));
            WriterData changed = change.apply(current.props.get(), uncheckedBlocks);
            try {
                IpfsTransaction.call(old, tid -> changed.commit(old, oldIdentity, current.hash, current.sequence,
                        service.mutable, service.storage, crypto.hasher, tid), service.storage).join();
                Assert.fail("A superseded identity's pointer was written");
            } catch (CompletionException expected) {}
            MutablePointers unchecked = unchecked(service.mutable, Collections.newSetFromMap(new IdentityHashMap<>()));
            IpfsTransaction.call(old, tid -> changed.commit(old, oldIdentity, current.hash, current.sequence,
                    unchecked, uncheckedBlocks, crypto.hasher, tid), uncheckedBlocks).join();
        }
    }

    @Test
    public void aSupersededIdentityCantRemoveOrRedirectSecretLinks() throws Exception {
        Upgraded user = new Upgraded();
        Assert.assertArrayEquals(user.data, readLink(user.link, user.file));

        user.rewriteOldIdentity((wd, storage) -> new WriterData(wd.controller, wd.generationAlgorithm, wd.publicData,
                wd.followRequestReceiver, wd.ownedKeys, wd.namedOwnedKeys, wd.staticData, wd.tree, Optional.empty(),
                wd.successor, wd.friendLinks));
        Assert.assertTrue(WriterData.getWriterData(user.oldIdentity.publicKeyHash, user.oldIdentity.publicKeyHash,
                network.mutable, network.dhtClient).join().props.get().secretLinks.isEmpty());

        // served from the current identity, which the old key can't sign for
        Assert.assertArrayEquals(user.data, readLink(user.link, user.file));
    }

    @Test
    public void aSupersededIdentityCantDisownTheCurrentOne() throws Exception {
        Upgraded user = new Upgraded();
        PublicKeyHash old = user.oldIdentity.publicKeyHash, current = user.context.signer.publicKeyHash;
        PublicKeyHash home = user.context.getUserRoot().join().writer();
        UsageStore store = usageStore();
        // the upgrade has been processed: the old identity names the new one
        waitFor(() -> store.getOwnedKeys(old).contains(current), "the upgrade to be processed");

        user.rewriteOldIdentity((wd, storage) -> wd.removeOwnedKey(old, user.oldIdentity, current, storage, crypto.hasher).join());
        waitFor(() -> ! store.getOwnedKeys(old).contains(current), "the removal to be processed");

        Assert.assertEquals(user.username, store.getOwner(current));
        Assert.assertEquals(user.username, store.getOwner(home));
        Assert.assertTrue(store.getOwnedKeys(current).contains(home));

        byte[] more = new byte[2000];
        random.nextBytes(more);
        UserContext context = UserContext.signIn(user.username, user.newPassword, UserTests::noMfa, network.clear(), crypto).join();
        context.getByPath(PathUtil.get(user.username)).join().get()
                .uploadOrReplaceFile("b.bin", AsyncReader.build(more), more.length, context.network, crypto, () -> false, x -> {})
                .join();
        Assert.assertArrayEquals(more, read(context, PathUtil.get(user.username, "b.bin")));
        Assert.assertArrayEquals(user.data, read(context, user.file));
    }

    /** The pointers the server's ownership check guards, found among those it serves */
    private static MutablePointers unchecked(Object pointers, Set<Object> seen) throws Exception {
        if (pointers instanceof OwnedWriterPointers) {
            java.lang.reflect.Field target = OwnedWriterPointers.class.getDeclaredField("target");
            target.setAccessible(true);
            return (MutablePointers) target.get(pointers);
        }
        if (! seen.add(pointers))
            return null;
        for (Class<?> c = pointers.getClass(); c != null; c = c.getSuperclass())
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (! MutablePointers.class.isAssignableFrom(f.getType()))
                    continue;
                f.setAccessible(true);
                Object inner = f.get(pointers);
                if (inner == null)
                    continue;
                MutablePointers found = unchecked(inner, seen);
                if (found != null)
                    return found;
            }
        return null;
    }

    /** The blocks beneath the server's write check, found among the storage it serves */
    private static ContentAddressedStorage uncheckedStorage(Object storage, Set<Object> seen) throws Exception {
        if (storage instanceof WriteFilter) {
            java.lang.reflect.Field target = WriteFilter.class.getDeclaredField("dht");
            target.setAccessible(true);
            return (ContentAddressedStorage) target.get(storage);
        }
        if (! seen.add(storage))
            return null;
        for (Class<?> c = storage.getClass(); c != null; c = c.getSuperclass())
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (! ContentAddressedStorage.class.isAssignableFrom(f.getType()))
                    continue;
                f.setAccessible(true);
                Object inner = f.get(storage);
                if (inner == null)
                    continue;
                ContentAddressedStorage found = uncheckedStorage(inner, seen);
                if (found != null)
                    return found;
            }
        return null;
    }

    private static byte[] readLink(String link, Path file) {
        return read(UserContext.fromSecretLinkV2(link, () -> Futures.of(""), network.clear(), crypto).join(), file);
    }

    private static byte[] read(UserContext context, Path path) {
        FileWrapper file = context.getByPath(path).join().get();
        AsyncReader in = file.getInputStream(context.network, crypto, x -> {}).join();
        return Serialize.readFully(in, file.getFileProperties().size).join();
    }

    private static void waitFor(Supplier<Boolean> condition, String what) throws InterruptedException {
        long end = System.currentTimeMillis() + 30_000;
        while (! condition.get()) {
            if (System.currentTimeMillis() > end)
                throw new AssertionError("Timed out waiting for " + what);
            Thread.sleep(50);
        }
    }

    private static UsageStore usageStore() throws Exception {
        java.lang.reflect.Field local = ProxyingSpaceUsage.class.getDeclaredField("local");
        local.setAccessible(true);
        SpaceCheckingKeyFilter filter = (SpaceCheckingKeyFilter) local.get(service.usage);
        java.lang.reflect.Field store = SpaceCheckingKeyFilter.class.getDeclaredField("usageStore");
        store.setAccessible(true);
        return (UsageStore) store.get(filter);
    }
}
