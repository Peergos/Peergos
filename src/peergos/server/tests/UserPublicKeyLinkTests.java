package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.crypto.asymmetric.curve25519.*;
import peergos.server.crypto.random.*;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.UserPublicKeyLink;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;
import peergos.shared.user.TofuKeyStore;
import peergos.shared.util.*;

import java.time.LocalDate;
import java.util.*;


public class UserPublicKeyLinkTests {
    private final ContentAddressedStorage ipfs;

    {
        ipfs = new FileContentAddressedStorage(PathUtil.get("blockstore"),
                new Cid(1, Cid.Codec.LibP2pKey, Multihash.Type.sha2_256, RAMStorage.hash("FileStorage".getBytes())),
                    JdbcTransactionStore.build(Main.buildEphemeralSqlite(), new SqliteCommands()),
                (a, b, c, d) -> Futures.of(true), PartitionStatus.DONE, Main.initCrypto().hasher);
    }

    private final List<Multihash> id;

    public UserPublicKeyLinkTests() throws Exception {
        id = Arrays.asList(ipfs.id().join());
    }

    @BeforeClass
    public static void init() {
        PublicSigningKey.addProvider(PublicSigningKey.Type.Ed25519, new Ed25519Java());
    }

    private PublicKeyHash putPublicSigningKey(SigningKeyPair user) throws Exception {
        PublicKeyHash owner = ContentAddressedStorage.hashKey(user.publicSigningKey);
        return ipfs.putSigningKey(
                user.secretSigningKey.signMessage(user.publicSigningKey.serialize(), SigningDomain.SIGNING_KEY).join(),
                owner,
                user.publicSigningKey, ipfs.startTransaction(owner).join()).get();
    }

    @Test
    public void createInitial() throws Exception {
        SigningKeyPair user = SigningKeyPair.random(new SafeRandomJava(), new Ed25519Java());
        UserPublicKeyLink.Claim node = UserPublicKeyLink.Claim.build("someuser", user.secretSigningKey, LocalDate.now().plusYears(2), id).join();

        PublicKeyHash owner = putPublicSigningKey(user);
        UserPublicKeyLink upl = new UserPublicKeyLink(owner, node);
        testSerialization(upl);
    }

    public void testSerialization(UserPublicKeyLink link) {
        byte[] serialized1 = link.serialize();
        UserPublicKeyLink upl2 = UserPublicKeyLink.fromCbor(CborObject.fromByteArray(serialized1));
        byte[] serialized2 = upl2.serialize();
        if (!Arrays.equals(serialized1, serialized2))
            throw new IllegalStateException("toByteArray not inverse of fromByteArray!");
    }

    @Test
    public void newChainIsValidated() throws Exception {
        SigningKeyPair user = SigningKeyPair.random(new SafeRandomJava(), new Ed25519Java());
        SigningKeyPair other = SigningKeyPair.random(new SafeRandomJava(), new Ed25519Java());
        PublicKeyHash owner = putPublicSigningKey(user);
        PublicKeyHash otherHash = putPublicSigningKey(other);
        SigningPrivateKeyAndPublicHash signer = new SigningPrivateKeyAndPublicHash(owner, user.secretSigningKey);
        LocalDate expiry = LocalDate.now().plusYears(2);

        List<UserPublicKeyLink> valid = UserPublicKeyLink.createInitial(signer, "someuser", expiry, id).join();
        Assert.assertEquals(valid, UserPublicKeyLink.merge("someuser", Collections.emptyList(), valid, ipfs).join());

        try {
            UserPublicKeyLink.merge("otheruser", Collections.emptyList(), valid, ipfs).join();
            Assert.fail("Accepted chain for a different username");
        } catch (Exception expected) {}

        List<UserPublicKeyLink> wrongOwner = List.of(new UserPublicKeyLink(otherHash, valid.get(0).claim));
        try {
            UserPublicKeyLink.merge("someuser", Collections.emptyList(), wrongOwner, ipfs).join();
            Assert.fail("Accepted claim not signed by its owner");
        } catch (Exception expected) {}
    }

    @Test
    public void createChain() throws Exception {
        SigningKeyPair oldUser = SigningKeyPair.random(new SafeRandomJava(), new Ed25519Java());
        SigningKeyPair newUser = SigningKeyPair.random(new SafeRandomJava(), new Ed25519Java());
        PublicKeyHash oldHash = putPublicSigningKey(oldUser);
        PublicKeyHash newHash = putPublicSigningKey(newUser);

        SigningPrivateKeyAndPublicHash oldSigner = new SigningPrivateKeyAndPublicHash(oldHash, oldUser.secretSigningKey);
        SigningPrivateKeyAndPublicHash newSigner = new SigningPrivateKeyAndPublicHash(newHash, newUser.secretSigningKey);

        List<UserPublicKeyLink> links = UserPublicKeyLink.createChain(oldSigner, newSigner, "someuser", LocalDate.now().plusYears(2), id).join();
        links.forEach(link -> testSerialization(link));
    }

    @Test
    public void keystoresMergeAKeyChange() throws Exception {
        SigningKeyPair oldUser = SigningKeyPair.random(new SafeRandomJava(), new Ed25519Java());
        SigningKeyPair newUser = SigningKeyPair.random(new SafeRandomJava(), new Ed25519Java());
        SigningPrivateKeyAndPublicHash oldSigner = new SigningPrivateKeyAndPublicHash(putPublicSigningKey(oldUser), oldUser.secretSigningKey);
        SigningPrivateKeyAndPublicHash newSigner = new SigningPrivateKeyAndPublicHash(putPublicSigningKey(newUser), newUser.secretSigningKey);
        String username = "someuser";
        LocalDate expiry = LocalDate.now().plusYears(2);
        List<UserPublicKeyLink> initial = UserPublicKeyLink.createInitial(oldSigner, username, expiry, id).join();
        List<UserPublicKeyLink> changed = UserPublicKeyLink.createChain(oldSigner, newSigner, username, expiry, id).join();

        TofuKeyStore stale = new TofuKeyStore();
        stale.updateChain(username, initial, ipfs).join();
        TofuKeyStore rotated = new TofuKeyStore();
        rotated.updateChain(username, initial, ipfs).join();
        rotated.updateChain(username, changed, ipfs).join();

        stale.mergeFrom(rotated, ipfs).join();
        Assert.assertEquals("an extended chain is taken", Optional.of(newSigner.publicKeyHash), stale.getPublicKey(username));
        Assert.assertEquals(Optional.of(username), stale.getUsername(newSigner.publicKeyHash));

        TofuKeyStore older = new TofuKeyStore();
        older.updateChain(username, initial, ipfs).join();
        rotated.mergeFrom(older, ipfs).join();
        Assert.assertEquals("an older chain is not", Optional.of(newSigner.publicKeyHash), rotated.getPublicKey(username));
    }

    @Test
    public void aRenewedExpiredChainIsKeptAndTheRenewalWins() throws Exception {
        SigningKeyPair user = SigningKeyPair.random(new SafeRandomJava(), new Ed25519Java());
        SigningPrivateKeyAndPublicHash signer = new SigningPrivateKeyAndPublicHash(putPublicSigningKey(user), user.secretSigningKey);
        String username = "someuser";
        List<UserPublicKeyLink> lapsed = UserPublicKeyLink.createInitial(signer, username, LocalDate.now().minusDays(1), id).join();
        List<UserPublicKeyLink> renewed = UserPublicKeyLink.createInitial(signer, username, LocalDate.now().plusYears(1), id).join();

        TofuKeyStore store = new TofuKeyStore(new HashMap<>(), new HashMap<>(Map.of(username, lapsed)));
        Assert.assertTrue(store.updateChain(username, renewed, ipfs).join());
        Assert.assertEquals(renewed, store.getChain(username));
        Assert.assertEquals(Optional.of(username), store.getUsername(signer.publicKeyHash));
        TofuKeyStore reloaded = TofuKeyStore.fromCbor(CborObject.fromByteArray(store.serialize()));
        Assert.assertEquals(renewed, reloaded.getChain(username));
    }

    @Test
    public void repeatedPassword() throws Exception {
        SigningKeyPair oldUser = SigningKeyPair.random(new SafeRandomJava(), new Ed25519Java());
        SigningKeyPair newUser = SigningKeyPair.random(new SafeRandomJava(), new Ed25519Java());
        PublicKeyHash oldHash = putPublicSigningKey(oldUser);
        PublicKeyHash newHash = putPublicSigningKey(newUser);

        SigningPrivateKeyAndPublicHash oldSigner = new SigningPrivateKeyAndPublicHash(oldHash, oldUser.secretSigningKey);
        SigningPrivateKeyAndPublicHash newSigner = new SigningPrivateKeyAndPublicHash(newHash, newUser.secretSigningKey);

        String username = "someuser";
        LocalDate expiry = LocalDate.now().plusYears(2);
        List<UserPublicKeyLink> initial = UserPublicKeyLink.createInitial(oldSigner, username, expiry, id).join();
        List<UserPublicKeyLink> newPassword = UserPublicKeyLink.createChain(oldSigner, newSigner, username, expiry, id).join();
        List<UserPublicKeyLink> changed = UserPublicKeyLink.merge(username, initial, newPassword, ipfs).join();
        List<UserPublicKeyLink> backToOldPassword = UserPublicKeyLink.createChain(newSigner, oldSigner, username, expiry, id).join();
        List<UserPublicKeyLink> finalChain = Arrays.asList(changed.get(0), backToOldPassword.get(0), backToOldPassword.get(1));
        try {
            UserPublicKeyLink.merge(username, changed, finalChain, ipfs).join();
        } catch (Exception e) {
            return;
        }
        throw new IllegalStateException("Should have failed!");
    }
}
