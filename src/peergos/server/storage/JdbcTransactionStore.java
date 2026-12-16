package peergos.server.storage;

import peergos.server.sql.*;
import peergos.server.util.Logging;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;

import java.sql.*;
import java.util.*;
import java.util.function.*;
import java.util.logging.*;

public class JdbcTransactionStore implements TransactionStore {
	private static final Logger LOG = Logging.LOG();

    private static final String SELECT_TRANSACTIONS_BLOCKS = "SELECT tid, hash, time FROM transactions WHERE owner=?;";
    private static final String DELETE_TRANSACTION = "DELETE FROM transactions WHERE tid = ? AND owner = ?;";
    private static final String DELETE_OLD_TRANSACTIONS = "DELETE FROM transactions WHERE time < ? AND owner = ?;";
    private static final int INSERT_COLUMNS = 4;
    // keep the bound parameter count per statement well below sqlite's limit of 32766
    private static final int MAX_INSERT_ROWS = 1_000;

    private Supplier<Connection> conn;
    private final SqlSupplier commands;
    private volatile boolean isClosed;

    public JdbcTransactionStore(Supplier<Connection> conn, SqlSupplier commands) {
        this.conn = conn;
        this.commands = commands;
        init(commands);
    }

    private Connection getConnection() {
        Connection connection = conn.get();
        try {
            connection.setAutoCommit(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            return connection;
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private synchronized void init(SqlSupplier commands) {
        if (isClosed)
            return;

        try (Connection conn = getConnection()) {
            commands.createTable(commands.createTransactionsTableCommand(), conn);
            try { // sqlite doesn't have an "if not exists" modifier on "add column"
                commands.createTable(commands.ensureColumnExistsCommand("transactions", "time", commands.sqlInteger() + " DEFAULT 0"), conn);
            } catch (SQLException f) {
                if (!f.getMessage().contains("duplicate column"))
                    throw new RuntimeException(f);
            }
            commands.createTable("CREATE INDEX IF NOT EXISTS transactions_time_index ON transactions (owner, time);", conn);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public TransactionId startTransaction(PublicKeyHash owner) {
        return new TransactionId(UUID.randomUUID().toString());
    }

    @Override
    public void addBlock(Multihash hash, TransactionId tid, PublicKeyHash owner) {
        try (Connection conn = getConnection();
             PreparedStatement insert = conn.prepareStatement(commands.insertTransactionCommand(1))) {
            insert.clearParameters();
            insert.setString(1, tid.toString());
            insert.setString(2, owner.toString());
            insert.setString(3, hash.toString());
            insert.setLong(4, System.currentTimeMillis());
            insert.executeUpdate();
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
            throw new IllegalStateException(sqe);
        }
    }

    @Override
    public void addBlocks(List<Multihash> hashes, TransactionId tid, PublicKeyHash owner) {
        if (hashes.isEmpty())
            return;
        long now = System.currentTimeMillis();
        String tidStr = tid.toString();
        String ownerStr = owner.toString();
        // Insert each chunk with a single statement, otherwise each row is committed (and fsynced) separately.
        // We can't use a transaction here because the sqlite connection is shared between all threads.
        for (int start = 0; start < hashes.size(); start += MAX_INSERT_ROWS) {
            int end = Math.min(start + MAX_INSERT_ROWS, hashes.size());
            addBlocksChunk(hashes.subList(start, end), tidStr, ownerStr, now);
        }
    }

    private void addBlocksChunk(List<Multihash> hashes, String tidStr, String ownerStr, long now) {
        try (Connection conn = getConnection();
             PreparedStatement insert = conn.prepareStatement(commands.insertTransactionCommand(hashes.size()))) {
            for (int i = 0; i < hashes.size(); i++) {
                int param = i * INSERT_COLUMNS;
                insert.setString(param + 1, tidStr);
                insert.setString(param + 2, ownerStr);
                insert.setString(param + 3, hashes.get(i).toString());
                insert.setLong(param + 4, now);
            }
            insert.executeUpdate();
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
            throw new IllegalStateException(sqe);
        }
    }

    @Override
    public void closeTransaction(PublicKeyHash owner, TransactionId tid) {
        try (Connection conn = getConnection();
             PreparedStatement delete = conn.prepareStatement(DELETE_TRANSACTION)) {
            delete.setString(1, tid.toString());
            delete.setString(2, owner.toString());
            delete.executeUpdate();
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
        }
    }

    public void clearOldTransactions(PublicKeyHash owner, long cutoffMillis) {
        try (Connection conn = getConnection();
             PreparedStatement delete = conn.prepareStatement(DELETE_OLD_TRANSACTIONS)) {
            delete.setLong(1, cutoffMillis);
            delete.setString(2, owner.toString());
            delete.executeUpdate();
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
        }
    }

    @Override
    public List<Cid> getOpenTransactionBlocks(PublicKeyHash owner) {
        try (Connection conn = getConnection();
             PreparedStatement select = conn.prepareStatement(SELECT_TRANSACTIONS_BLOCKS)) {
            select.setString(1, owner.toString());
            ResultSet rs = select.executeQuery();
            List<Cid> results = new ArrayList<>();
            while (rs.next())
            {
                String tid = rs.getString("tid");
                String hash = rs.getString("hash");
                results.add(Cid.decode(hash));
            }
            return results;
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
            throw new IllegalStateException(sqe);
        }
    }

    public synchronized void close() {
        if (isClosed)
            return;
        isClosed = true;
    }

    public static JdbcTransactionStore build(Supplier<Connection> conn, SqlSupplier commands) {
        return new JdbcTransactionStore(conn, commands);
    }
}
