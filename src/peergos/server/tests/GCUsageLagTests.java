package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.space.*;
import peergos.server.sql.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.sql.*;
import java.util.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** GC must mark from every writer the user's tree names, not only those in the usage store, which lags pointers */
public class GCUsageLagTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.buildArgs().with("useIPFS", "false");
    private static UserService service;
    private static NetworkAccess network;
    private static final Random random = new Random(11);

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
        network = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    @Test
    public void writerMissingFromUsageStoreIsNotCollected() throws Exception {
        String password = generatePassword();
        UserContext owner = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        UserContext sharee = ensureSignedUp(generateUsername(random), generatePassword(), network.clear(), crypto);
        friendBetweenGroups(Arrays.asList(owner), Arrays.asList(sharee));

        String folderName = "team";
        Path folder = PathUtil.get(owner.username, folderName);
        owner.getUserRoot().join().mkdir(folderName, owner.network, false, owner.mirrorBatId(), crypto).join();
        owner.shareWriteAccessWith(folder, Collections.singleton(sharee.username)).join();
        FileWrapper dir = owner.getByPath(folder).join().get();
        PublicKeyHash writer = dir.writer();
        Assert.assertNotEquals(owner.getUserRoot().join().writer(), writer);

        byte[] data = new byte[5000];
        random.nextBytes(data);
        dir.uploadOrReplaceFile("data.bin", AsyncReader.build(data), data.length, owner.network, crypto, () -> false, x -> {}).join();

        Connection db = Sqlite.build(Sqlite.getDbPath(args, "space-usage-sql-file", "space-usage.sql"));
        UsageStore usage = new JdbcUsageStore(() -> new Sqlite.UncloseableConnection(db), new SqliteCommands());
        Assert.assertTrue(usage.getAllWriters(owner.username).contains(writer));
        removeWriter(usage, writer);
        Assert.assertFalse(usage.getAllWriters(owner.username).contains(writer));

        service.gc.collect(x -> Futures.of(true));

        UserContext again = ensureSignedUp(owner.username, password, network.clear(), crypto);
        FileWrapper file = again.getByPath(folder.resolve("data.bin")).join().get();
        AsyncReader in = file.getInputStream(again.network, crypto, x -> {}).join();
        Assert.assertArrayEquals(data, Serialize.readFully(in, file.getFileProperties().size).join());
    }

    /** With its identity missing from the usage store, a user's owner key is their home writer, not an identity. Their
     *  collection fails, with nothing deleted, and the round goes on to the other users. */
    @Test
    public void identityMissingFromUsageStoreLosesNothing() throws Exception {
        String password = generatePassword();
        UserContext owner = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        FileWrapper home = owner.getUserRoot().join();
        byte[] data = new byte[5000];
        random.nextBytes(data);
        home.uploadOrReplaceFile("data.bin", AsyncReader.build(data), data.length, owner.network, crypto, () -> false, x -> {}).join();

        Connection db = Sqlite.build(Sqlite.getDbPath(args, "space-usage-sql-file", "space-usage.sql"));
        UsageStore usage = new JdbcUsageStore(() -> new Sqlite.UncloseableConnection(db), new SqliteCommands());
        removeWriter(usage, owner.signer.publicKeyHash);
        Assert.assertTrue(usage.getAllOwners().stream().anyMatch(p -> p.left.equals(owner.username) && p.right.equals(home.writer())));

        service.gc.collect(x -> Futures.of(true));

        UserContext again = ensureSignedUp(owner.username, password, network.clear(), crypto);
        FileWrapper file = again.getByPath(PathUtil.get(owner.username, "data.bin")).join().get();
        AsyncReader in = file.getInputStream(again.network, crypto, x -> {}).join();
        Assert.assertArrayEquals(data, Serialize.readFully(in, file.getFileProperties().size).join());
    }

    /** The server may be writing to the same file over its own connection, which gives SQLITE_BUSY here: try again */
    private static void removeWriter(UsageStore usage, PublicKeyHash writer) throws InterruptedException {
        for (int attempt = 1; ; attempt++)
            try {
                usage.removeWriter(writer);
                return;
            } catch (RuntimeException e) {
                if (attempt == 20 || ! String.valueOf(e.getMessage()).contains("SQLITE_BUSY"))
                    throw e;
                Thread.sleep(250);
            }
    }
}
