package peergos.server.tests;

import org.junit.*;
import org.junit.runner.*;
import org.junit.runners.*;
import peergos.server.*;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.server.util.Sqlite;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

@RunWith(Parameterized.class)
public class TransactionsStoreTests {

    private final TransactionStore store;

    public TransactionsStoreTests(TransactionStore store) {
        this.store = store;
    }

    @Parameterized.Parameters()
    public static Collection<Object[]> parameters() throws Exception {
        TransactionStore ram = JdbcTransactionStore.build(Main.buildEphemeralSqlite(), new SqliteCommands());
        Path dbPath = Files.createTempFile("peergos-test", ".sqlite");
        Sqlite.UncloseableConnection conn = new Sqlite.UncloseableConnection(Sqlite.build(dbPath.toString()));
        TransactionStore file = JdbcTransactionStore.build(() -> conn, new SqliteCommands());

        return Arrays.asList(new Object[][] {
                {ram},
                {file}
        });
    }

    public static byte[] hash(byte[] input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(input);
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("couldn't find hash algorithm");
        }
    }

    public static Cid hashToCid(byte[] input, boolean isRaw) {
        byte[] hash = hash(input);
        return new Cid(1, isRaw ? Cid.Codec.Raw : Cid.Codec.DagCbor, Multihash.Type.sha2_256, hash);
    }

    @Test
    public void singleTransaction() {
        Cid multihash = hashToCid(new byte[2], true);
        PublicKeyHash owner = new PublicKeyHash(multihash);
        TransactionId tid = store.startTransaction(owner);
        List<Multihash> pending = new ArrayList<>();
        for (int i=0; i < 20; i++) {
            Cid block = hashToCid(new byte[]{(byte) i}, false);
            pending.add(block);
            store.addBlock(block, tid, owner);
        }
        List<Cid> uncommitted = store.getOpenTransactionBlocks(owner);
        Assert.assertTrue("All blocks present", uncommitted.containsAll(pending));

        store.closeTransaction(owner, tid);
        List<Cid> empty = store.getOpenTransactionBlocks(owner);
        Assert.assertTrue("All blocks removed", empty.isEmpty());
    }

    @Test
    public void bulk() {
        Cid multihash = hashToCid(new byte[2], true);
        PublicKeyHash owner = new PublicKeyHash(multihash);
        TransactionId tid = store.startTransaction(owner);
        List<Multihash> pending = new ArrayList<>();
        for (int i=0; i < 1000; i++) {
            Cid block = hashToCid(new byte[]{(byte) i}, false);
            pending.add(block);
        }
        store.addBlocks(pending, tid, owner);
        List<Cid> uncommitted = store.getOpenTransactionBlocks(owner);
        Assert.assertTrue("All blocks present", uncommitted.containsAll(pending));

        store.closeTransaction(owner, tid);
        List<Cid> empty = store.getOpenTransactionBlocks(owner);
        Assert.assertTrue("All blocks removed", empty.isEmpty());
    }

    private static List<Multihash> distinctCids(String prefix, int count) {
        List<Multihash> res = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            res.add(hashToCid((prefix + "-" + i).getBytes(StandardCharsets.UTF_8), false));
        }
        return res;
    }

    @Test
    public void bulkUsesOneStatementPerChunk() throws Exception {
        Path dbPath = Files.createTempFile("peergos-tx-count", ".sqlite");
        Connection underlying = Sqlite.build(dbPath.toString());
        try {
            Connection shared = new Sqlite.UncloseableConnection(underlying);
            AtomicInteger executeUpdateCount = new AtomicInteger(0);
            Connection countingConn = (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        try {
                            Object res = method.invoke(shared, args);
                            if ("prepareStatement".equals(method.getName()) && res instanceof PreparedStatement) {
                                PreparedStatement stmt = (PreparedStatement) res;
                                return Proxy.newProxyInstance(
                                        PreparedStatement.class.getClassLoader(),
                                        new Class<?>[]{PreparedStatement.class},
                                        (stmtProxy, stmtMethod, stmtArgs) -> {
                                            if ("executeUpdate".equals(stmtMethod.getName()))
                                                executeUpdateCount.incrementAndGet();
                                            try {
                                                return stmtMethod.invoke(stmt, stmtArgs);
                                            } catch (InvocationTargetException e) {
                                                throw e.getTargetException();
                                            }
                                        });
                            }
                            return res;
                        } catch (InvocationTargetException e) {
                            throw e.getTargetException();
                        }
                    });

            TransactionStore countingStore = JdbcTransactionStore.build(() -> countingConn, new SqliteCommands());
            PublicKeyHash owner = new PublicKeyHash(hashToCid("count-owner".getBytes(StandardCharsets.UTF_8), true));
            TransactionId tid = countingStore.startTransaction(owner);
            List<Multihash> pending = distinctCids("chunk", 2200);

            executeUpdateCount.set(0);
            countingStore.addBlocks(Collections.emptyList(), tid, owner);
            Assert.assertEquals("Empty addBlocks executes 0 statements", 0, executeUpdateCount.get());

            countingStore.addBlocks(pending, tid, owner);
            Assert.assertEquals("2200 blocks should execute 3 chunked statements", 3, executeUpdateCount.get());

            List<Cid> uncommitted = countingStore.getOpenTransactionBlocks(owner);
            Assert.assertEquals(pending.size(), uncommitted.size());
            Assert.assertEquals(new HashSet<>(pending), new HashSet<>(uncommitted));

            countingStore.closeTransaction(owner, tid);
            Assert.assertTrue("All blocks removed", countingStore.getOpenTransactionBlocks(owner).isEmpty());
        } finally {
            underlying.close();
            Files.deleteIfExists(dbPath);
        }
    }

    @Test
    public void concurrentBulkAndIndividualAdds() throws Exception {
        PublicKeyHash owner = new PublicKeyHash(hashToCid("concurrent-owner".getBytes(StandardCharsets.UTF_8), true));
        TransactionId tid = store.startTransaction(owner);
        List<Multihash> bulkCids = distinctCids("bulk", 2200);
        List<Multihash> singleCids = distinctCids("single", 500);

        // all threads share a single sqlite connection, so no insert may leave it in a transaction
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        Thread bulk = new Thread(() -> {
            try {
                store.addBlocks(bulkCids, tid, owner);
            } catch (Throwable t) {
                errors.add(t);
            }
        });
        Thread individual = new Thread(() -> {
            try {
                for (Multihash cid : singleCids) {
                    store.addBlock(cid, tid, owner);
                    store.getOpenTransactionBlocks(owner);
                }
            } catch (Throwable t) {
                errors.add(t);
            }
        });
        bulk.start();
        individual.start();
        bulk.join();
        individual.join();
        if (!errors.isEmpty())
            throw new RuntimeException(errors.get(0));

        Set<Multihash> expected = new HashSet<>(bulkCids);
        expected.addAll(singleCids);
        List<Cid> uncommitted = store.getOpenTransactionBlocks(owner);
        Assert.assertEquals(expected.size(), uncommitted.size());
        Assert.assertEquals(expected, new HashSet<>(uncommitted));

        store.closeTransaction(owner, tid);
        Assert.assertTrue("All blocks removed", store.getOpenTransactionBlocks(owner).isEmpty());
    }

    @Test
    public void multiRowInsertSql() {
        Assert.assertEquals(
                "INSERT OR IGNORE INTO transactions (tid, owner, hash, time) VALUES (?, ?, ?, ?), (?, ?, ?, ?), (?, ?, ?, ?);",
                new SqliteCommands().insertTransactionCommand(3));
        Assert.assertEquals(
                "INSERT INTO transactions (tid, owner, hash, time) VALUES (?, ?, ?, ?), (?, ?, ?, ?), (?, ?, ?, ?) ON CONFLICT DO NOTHING;",
                new PostgresCommands().insertTransactionCommand(3));
    }
}
