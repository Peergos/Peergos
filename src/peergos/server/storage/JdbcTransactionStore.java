package peergos.server.storage;

import peergos.server.sql.*;
import peergos.server.util.Logging;
import peergos.server.util.Threads;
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
    private static final String CLOSE_TRANSACTION = "UPDATE transactions SET closed = ? WHERE tid = ? AND owner = ?;";
    private static final String DELETE_OLD_TRANSACTIONS = "DELETE FROM transactions WHERE time < ? AND owner = ?;";
    private static final int INSERT_COLUMNS = 4;
    // keep the bound parameter count per statement well below sqlite's limit of 32766
    private static final int MAX_INSERT_ROWS = 1_000;
    // marks a gc left by crashing are ignored after this, and a gc never starts a deletion this long after marking
    public static final long DELETION_MARK_STALE_MILLIS = 10 * 60_000;
    public static final long DELETION_START_DEADLINE_MILLIS = DELETION_MARK_STALE_MILLIS / 2;
    private static final long MAX_DELETION_WAIT_MILLIS = 60_000;
    // a gc refreshes its gc_collecting rows well within this, so older ones are left by a gc that stopped
    public static final long COLLECTING_STALE_MILLIS = 10 * 60_000;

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
            // each statement commits by itself, and concurrent gc deletions and writes conflict if serializable
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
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
            commands.createTable(commands.createGcDeletingTableCommand(), conn);
            try {
                commands.createTable(commands.ensureColumnExistsCommand("transactions", "closed", commands.sqlInteger()), conn);
            } catch (SQLException f) {
                if (!f.getMessage().contains("duplicate column"))
                    throw new RuntimeException(f);
            }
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
        insertBlock(hash, tid, owner);
        awaitNotDeleting(List.of(hash));
    }

    private void insertBlock(Multihash hash, TransactionId tid, PublicKeyHash owner) {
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
            List<Multihash> chunk = hashes.subList(start, end);
            addBlocksChunk(chunk, tidStr, ownerStr, now);
            awaitNotDeleting(chunk);
        }
    }

    /** A gc marks blocks before checking them against open transactions, and a writer registers blocks before
     *  checking for marks, each in its own committed statement, so at least one of them sees the other: the gc keeps
     *  the block, or the writer waits for the deletion and stores the block after it.
     */
    private void awaitNotDeleting(List<? extends Multihash> hashes) {
        long start = System.currentTimeMillis();
        while (true) {
            long now = System.currentTimeMillis();
            if (! anyMarked(hashes, now - DELETION_MARK_STALE_MILLIS))
                return;
            if (now - start > MAX_DELETION_WAIT_MILLIS) {
                // a 429, which clients retry: nothing has been stored and no pointer set
                LOG.warning("Timed out waiting for garbage collection of a block being written");
                throw new RateLimitException();
            }
            Threads.sleep(100);
        }
    }

    private boolean anyMarked(List<? extends Multihash> hashes, long markedAfter) {
        try (Connection conn = getConnection();
             PreparedStatement select = conn.prepareStatement("SELECT 1 FROM gc_deleting WHERE time > ? AND hash IN ("
                     + placeholders(hashes.size()) + ") LIMIT 1;")) {
            select.setLong(1, markedAfter);
            for (int i = 0; i < hashes.size(); i++)
                select.setString(i + 2, hashes.get(i).toString());
            return select.executeQuery().next();
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
            throw new IllegalStateException(sqe);
        }
    }

    @Override
    public Set<Cid> startDeleting(String batch, Set<PublicKeyHash> owners, List<Cid> blocks) {
        long now = System.currentTimeMillis();
        Set<Cid> pending = new HashSet<>();
        for (int start = 0; start < blocks.size(); start += MAX_INSERT_ROWS) {
            List<Cid> chunk = blocks.subList(start, Math.min(start + MAX_INSERT_ROWS, blocks.size()));
            try (Connection conn = getConnection();
                 PreparedStatement insert = conn.prepareStatement("INSERT INTO gc_deleting (batch, hash, time) VALUES "
                         + SqlSupplier.valuePlaceholders(3, chunk.size()) + ";")) {
                for (int i = 0; i < chunk.size(); i++) {
                    insert.setString(3 * i + 1, batch);
                    insert.setString(3 * i + 2, chunk.get(i).toString());
                    insert.setLong(3 * i + 3, now);
                }
                insert.executeUpdate();
            } catch (SQLException sqe) {
                LOG.log(Level.WARNING, sqe.getMessage(), sqe);
                throw new IllegalStateException(sqe);
            }
        }
        for (int start = 0; start < blocks.size(); start += MAX_INSERT_ROWS) {
            List<Cid> chunk = blocks.subList(start, Math.min(start + MAX_INSERT_ROWS, blocks.size()));
            try (Connection conn = getConnection();
                 PreparedStatement select = conn.prepareStatement("SELECT DISTINCT hash FROM transactions WHERE owner IN ("
                         + placeholders(owners.size()) + ") AND hash IN (" + placeholders(chunk.size()) + ");")) {
                int param = 1;
                for (PublicKeyHash owner : owners)
                    select.setString(param++, owner.toString());
                for (Cid c : chunk)
                    select.setString(param++, c.toString());
                ResultSet rs = select.executeQuery();
                while (rs.next())
                    pending.add(Cid.decode(rs.getString(1)));
            } catch (SQLException sqe) {
                LOG.log(Level.WARNING, sqe.getMessage(), sqe);
                throw new IllegalStateException(sqe);
            }
        }
        return pending;
    }

    @Override
    public void finishDeleting(String batch) {
        try (Connection conn = getConnection();
             PreparedStatement delete = conn.prepareStatement("DELETE FROM gc_deleting WHERE batch = ? OR time < ?;")) {
            delete.setString(1, batch);
            delete.setLong(2, System.currentTimeMillis() - DELETION_MARK_STALE_MILLIS);
            delete.executeUpdate();
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
            throw new IllegalStateException(sqe);
        }
    }

    private static String placeholders(int n) {
        return String.join(",", Collections.nCopies(n, "?"));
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
        // While a gc collects the owner, the rows stay: this transaction's pointer may have been committed after the
        // gc's last pointer read, and the gc only checks these rows before deleting. A gc that starts after this
        // check reads pointers after that commit.
        boolean keep = isCollecting(owner);
        try (Connection conn = getConnection();
             PreparedStatement close = conn.prepareStatement(keep ? CLOSE_TRANSACTION : DELETE_TRANSACTION)) {
            int param = 1;
            if (keep)
                close.setLong(param++, System.currentTimeMillis());
            close.setString(param++, tid.toString());
            close.setString(param, owner.toString());
            close.executeUpdate();
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
        }
    }

    private boolean isCollecting(PublicKeyHash owner) {
        try (Connection conn = getConnection();
             PreparedStatement select = conn.prepareStatement("SELECT 1 FROM gc_collecting WHERE owner = ? AND time > ? LIMIT 1;")) {
            select.setString(1, owner.toString());
            select.setLong(2, System.currentTimeMillis() - COLLECTING_STALE_MILLIS);
            return select.executeQuery().next();
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
            return true;
        }
    }

    @Override
    public void markCollecting(PublicKeyHash owner, String gc) {
        long now = System.currentTimeMillis();
        try (Connection conn = getConnection();
             PreparedStatement refresh = conn.prepareStatement("UPDATE gc_collecting SET time = ? WHERE gc = ? AND owner = ?;")) {
            refresh.setLong(1, now);
            refresh.setString(2, gc);
            refresh.setString(3, owner.toString());
            if (refresh.executeUpdate() > 0)
                return;
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
            throw new IllegalStateException(sqe);
        }
        deleteClosedIfNotCollecting(owner);
        try (Connection conn = getConnection();
             PreparedStatement insert = conn.prepareStatement("INSERT INTO gc_collecting (gc, owner, time) VALUES (?, ?, ?);")) {
            insert.setString(1, gc);
            insert.setString(2, owner.toString());
            insert.setLong(3, now);
            insert.executeUpdate();
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
            throw new IllegalStateException(sqe);
        }
    }

    @Override
    public void finishCollecting(PublicKeyHash owner, String gc) {
        try (Connection conn = getConnection();
             PreparedStatement delete = conn.prepareStatement("DELETE FROM gc_collecting WHERE gc = ? AND owner = ?;")) {
            delete.setString(1, gc);
            delete.setString(2, owner.toString());
            delete.executeUpdate();
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
            return;
        }
        deleteClosedIfNotCollecting(owner);
    }

    /** A gc that starts after this reads pointers after the commits of these transactions */
    private void deleteClosedIfNotCollecting(PublicKeyHash owner) {
        try (Connection conn = getConnection();
             PreparedStatement delete = conn.prepareStatement("DELETE FROM transactions WHERE owner = ? AND closed IS NOT NULL " +
                     "AND NOT EXISTS (SELECT 1 FROM gc_collecting WHERE owner = ? AND time > ?);")) {
            delete.setString(1, owner.toString());
            delete.setString(2, owner.toString());
            delete.setLong(3, System.currentTimeMillis() - COLLECTING_STALE_MILLIS);
            delete.executeUpdate();
        } catch (SQLException sqe) {
            LOG.log(Level.WARNING, sqe.getMessage(), sqe);
        }
    }

    public void clearOldTransactions(PublicKeyHash owner, long cutoffMillis) {
        try (Connection conn = getConnection();
             PreparedStatement delete = conn.prepareStatement(DELETE_OLD_TRANSACTIONS);
             PreparedStatement stopped = conn.prepareStatement("DELETE FROM gc_collecting WHERE time < ? AND owner = ?;")) {
            for (PreparedStatement s : List.of(delete, stopped)) { // stopped: left by a gc that ended before it finished
                s.setLong(1, cutoffMillis);
                s.setString(2, owner.toString());
                s.executeUpdate();
            }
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
