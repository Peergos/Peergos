package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** Clearing the champ entries of a user's writers that nothing in their tree reaches */
public class UserCleanupTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.buildArgs().with("useIPFS", "false");
    private static UserService service;
    private static final Random random = new Random(23);

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    private static NetworkAccess network() {
        return NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    private static UserContext login(String username, String password) {
        return ensureSignedUp(username, password, network(), crypto);
    }

    private static byte[] read(UserContext context, Path path) {
        FileWrapper file = context.getByPath(path).join()
                .orElseThrow(() -> new AssertionError(context.username + " can't see " + path));
        AsyncReader in = file.getInputStream(context.network, crypto, x -> {}).join();
        return Serialize.readFully(in, file.getFileProperties().size).join();
    }

    private static byte[] upload(UserContext context, Path dir, String name, int size) {
        byte[] data = new byte[size];
        random.nextBytes(data);
        context.getByPath(dir).join().get()
                .uploadOrReplaceFile(name, AsyncReader.build(data), data.length, context.network, crypto, () -> false, x -> {}).join();
        return data;
    }

    private static void mkdir(UserContext context, Path parent, String name) {
        context.getByPath(parent).join().get().mkdir(name, context.network, false, context.mirrorBatId(), crypto).join();
    }

    private static boolean inChamp(PublicKeyHash owner, PublicKeyHash writer, byte[] mapKey) {
        NetworkAccess network = network();
        WriterData wd = WriterData.getWriterData(owner, writer, network.mutable, network.dhtClient).join().props.get();
        return network.tree.get(wd, owner, writer, mapKey).join().isPresent();
    }

    /** What the tree reaches stays: a folder and a file shared for writing, each reached through a link in its
     *  parent's writer, and directories whose children run over several chunks. A node nothing links to goes
     */
    @Test
    public void keepsWhatTheTreeReachesAndClearsTheRest() {
        int maxChildren = CryptreeNode.getMaxChildLinksPerBlob();
        CryptreeNode.setMaxChildLinkPerBlob(3);
        try {
            String password = generatePassword(), friendPassword = generatePassword();
            UserContext owner = login(generateUsername(random), password);
            UserContext friend = login(generateUsername(random), friendPassword);
            friendBetweenGroups(Arrays.asList(owner), Arrays.asList(friend));
            Path home = PathUtil.get(owner.username), team = home.resolve("team"), big = home.resolve("big");
            Map<Path, byte[]> files = new HashMap<>();
            mkdir(owner, home, "team");
            owner.shareWriteAccessWith(team, Collections.singleton(friend.username)).join();
            files.put(team.resolve("t.bin"), upload(owner, team, "t.bin", 1000));
            files.put(home.resolve("w.bin"), upload(owner, home, "w.bin", 900));
            owner.shareWriteAccessWith(home.resolve("w.bin"), Collections.singleton(friend.username)).join();
            mkdir(owner, home, "big");
            for (int i = 0; i < 8; i++)
                files.put(big.resolve("f" + i), upload(owner, big, "f" + i, 100));

            PublicKeyHash id = owner.signer.publicKeyHash;
            SigningPrivateKeyAndPublicHash homeSigner = owner.getUserRoot().join().signingPair();
            byte[] stray = crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH);
            byte[] block = new CborObject.CborList(Collections.emptyList()).serialize();
            owner.network.synchronizer.applyComplexUpdate(id, homeSigner, (s, c) -> IpfsTransaction.call(id,
                    tid -> owner.network.dhtClient.put(id, homeSigner, block, crypto.hasher, tid)
                            .thenCompose(h -> owner.network.tree.put(s.get(homeSigner).props.get(), id, homeSigner, stray,
                                    MaybeMultihash.empty(), h, tid))
                            .thenCompose(wd -> c.commit(id, homeSigner, wd, s.get(homeSigner), tid)), owner.network.dhtClient)).join();
            Assert.assertTrue(inChamp(id, homeSigner.publicKeyHash, stray));

            UserCleanup.clearUnreachableChampNodes(owner);

            Assert.assertFalse("A node nothing links to is still there", inChamp(id, homeSigner.publicKeyHash, stray));
            UserContext after = login(owner.username, password);
            for (Map.Entry<Path, byte[]> e : files.entrySet())
                Assert.assertArrayEquals(e.getKey().toString(), e.getValue(), read(after, e.getKey()));
            Assert.assertEquals(8, after.getByPath(big).join().get().getChildren(crypto.hasher, after.network).join().size());
            UserContext friendNow = login(friend.username, friendPassword);
            Assert.assertArrayEquals(files.get(team.resolve("t.bin")), read(friendNow, team.resolve("t.bin")));
            Assert.assertArrayEquals(files.get(home.resolve("w.bin")), read(friendNow, home.resolve("w.bin")));
            byte[] later = upload(friendNow, team, "later.bin", 500);
            Assert.assertArrayEquals(later, read(login(owner.username, password), team.resolve("later.bin")));
        } finally {
            CryptreeNode.setMaxChildLinkPerBlob(maxChildren);
        }
    }
}
