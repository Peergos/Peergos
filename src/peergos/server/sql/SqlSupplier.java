package peergos.server.sql;

import java.sql.*;
import java.util.*;

public interface SqlSupplier {

    String listTablesCommand();

    String tableExistsCommand();

    String createFollowRequestsTableCommand();

    String insertTransactionCommand(int rows);

    String insertServerIdCommand();

    String getByteArrayType();

    String getSerialIdType();

    String sqlInteger();

    String ensureColumnExistsCommand(String table, String column, String type);

    String addMetadataCommand(int rows);

    /** The number of columns in the blockmetadata primary key, 1 for the old cid only key */
    String blockMetadataPrimaryKeySizeCommand();

    String vacuumCommand();

    static String valuePlaceholders(int columns, int rows) {
        String row = "(" + String.join(", ", Collections.nCopies(columns, "?")) + ")";
        return String.join(", ", Collections.nCopies(rows, row));
    }

    default String createMutablePointersTableCommand() {
        return "CREATE TABLE IF NOT EXISTS metadatablobs (writingkey text primary key not null, hash text not null); " +
                "CREATE UNIQUE INDEX IF NOT EXISTS index_name ON metadatablobs (writingkey);";
    }

    default String createAccountTableCommand() {
        return "CREATE TABLE IF NOT EXISTS login (username text primary key not null, entry text not null, reader text not null); " +
                "CREATE UNIQUE INDEX IF NOT EXISTS login_index ON login (username);";
    }

    /** Login data for a password change that has been staged, but whose new key generation algorithm
     *  hasn't been published in the user's WriterData yet. There is a row per (username, reader) so
     *  that staging a new password change can never overwrite the login data for the current one.
     *  writer and target identify the WriterData this login data belongs to, so that we can tell
     *  whether it has since been published, and promote it into the login table if so.
     */
    default String createPendingAccountTableCommand() {
        return "CREATE TABLE IF NOT EXISTS pendinglogin (username text not null, entry text not null, " +
                "reader text not null, writer text not null, target text not null, created BIGINT not null, " +
                "PRIMARY KEY (username, reader));";
    }

    // credid is <= 1023 bytes
    default String createMfaTableCommand() {
        return "CREATE TABLE IF NOT EXISTS mfa (username text not null, name text not null, credid " + getByteArrayType() + " not null, " +
                "type " + sqlInteger() + " not null, " +
                "enabled boolean not null, " +
                "created " + sqlInteger() + " not null, " +
                "value " + getByteArrayType() + " not null); " +
                "CREATE INDEX IF NOT EXISTS mfa_index ON mfa (username);";
    }

    default String createMfaChallengeKeyTableCommand() {
        return "CREATE TABLE IF NOT EXISTS mfa_challenge_key (id " + sqlInteger() + " primary key not null, secret " + getByteArrayType() + " not null);";
    }

    default String createMfaUsedChallengeTableCommand() {
        return "CREATE TABLE IF NOT EXISTS mfa_used_challenge (challenge " + getByteArrayType() + " primary key not null, expiry " + sqlInteger() + " not null); " +
                "CREATE INDEX IF NOT EXISTS mfa_used_challenge_expiry_index ON mfa_used_challenge (expiry);";
    }

    default String createLoginFailuresTableCommand() {
        return "CREATE TABLE IF NOT EXISTS login_failures (username text not null, bucket text not null, " +
                "attempt text not null, time " + sqlInteger() + " not null, PRIMARY KEY (username, bucket, attempt)); " +
                "CREATE INDEX IF NOT EXISTS login_failures_time_index ON login_failures (time);";
    }

    default String createDeviceTokensTableCommand() {
        return "CREATE TABLE IF NOT EXISTS device_tokens (username text not null, token text not null, " +
                "lastused " + sqlInteger() + " not null, PRIMARY KEY (username, token));";
    }

    default String createAuthKeysTableCommand() {
        return "CREATE TABLE IF NOT EXISTS auth_keys (owner text not null, keyid text not null, secret text not null, " +
                "created " + sqlInteger() + " not null, expiry " + sqlInteger() + " not null, PRIMARY KEY (owner, keyid));";
    }

    default String createBatStoreTableCommand() {
        return "CREATE TABLE IF NOT EXISTS bats (username text not null, id text primary key not null, bat text not null); " +
                "CREATE UNIQUE INDEX IF NOT EXISTS bat_index ON bats (id);";
    }

    default String createLinkCountTableCommand() {
        return "CREATE TABLE IF NOT EXISTS linkcounts (username text not null, label "+sqlInteger()+" not null, count "+
                sqlInteger()+" not null, modified "+sqlInteger()+" not null, PRIMARY KEY (username, label)); ";
    }

    default String createSpaceRequestsTableCommand() {
        return "CREATE TABLE IF NOT EXISTS spacerequests (name text primary key not null, spacerequest text not null);";
    }

    default String createQuotasTableCommand() {
        return "CREATE TABLE IF NOT EXISTS freequotas (name text primary key not null, quota BIGINT not null);" +
                "CREATE TABLE IF NOT EXISTS signuptokens (token varchar(64) primary key not null);";
    }

    default String createTransactionsTableCommand() {
        return "CREATE TABLE IF NOT EXISTS transactions (" +
                "tid varchar(64) not null, owner varchar(64) not null, hash varchar(64) not null, time " + sqlInteger()+");" +
                "CREATE INDEX IF NOT EXISTS transactions_tid_index ON transactions (owner, tid);" +
                "CREATE INDEX IF NOT EXISTS transactions_hash_index ON transactions (hash);";
    }

    default String createGcDeletingTableCommand() {
        return "CREATE TABLE IF NOT EXISTS gc_deleting (" +
                "batch varchar(64) not null, hash varchar(64) not null, time " + sqlInteger() + " not null);" +
                "CREATE INDEX IF NOT EXISTS gc_deleting_hash_index ON gc_deleting (hash);" +
                "CREATE INDEX IF NOT EXISTS gc_deleting_batch_index ON gc_deleting (batch);" +
                "CREATE TABLE IF NOT EXISTS gc_collecting (" +
                "gc varchar(64) not null, owner varchar(64) not null, time " + sqlInteger() + " not null);";
    }

    default String createServerIdentitiesTableCommand() {
        return "CREATE TABLE IF NOT EXISTS serverids (" +
                "id " + getSerialIdType() + " primary key not null," +
                "peerid " + getByteArrayType() + " not null, " +
                "private " + getByteArrayType() + ", " +
                "record " + getByteArrayType() + " not null);";
    }

    default String createBlockMetadataStoreTableCommand() {
        return createBlockMetadataStoreTableCommand("blockmetadata");
    }

    default String createBlockMetadataStoreTableCommand(String table) {
        return "CREATE TABLE IF NOT EXISTS " + table + " (owner " + getByteArrayType() + " not null, " +
                "cid " + getByteArrayType() + " not null, " +
                "version varchar(160)," +
                "size " + sqlInteger() + " not null, " +
                "links " + getByteArrayType() + " not null, " +
                "batids " + getByteArrayType() + " not null, " +
                "PRIMARY KEY (owner, cid));";
    }

    default String createPartitionStatusTableCommand() {
        return "CREATE TABLE IF NOT EXISTS partitioned (done boolean);";
    }

    default String createServerMessageTableCommand() {
        return "CREATE TABLE IF NOT EXISTS messages (" +
                "id " + getSerialIdType() + " PRIMARY KEY NOT NULL," +
                "username VARCHAR(32) NOT NULL," +
                "type " + sqlInteger() + " NOT NULL," +
                "sent " + sqlInteger() + " NOT NULL," +
                "body text NOT NULL," +
                "priorid " + sqlInteger() + "," +
                "dismissed boolean" +
                ");";
    }

    String insertOrIgnoreCommand(String prefix, String suffix);

    default String createUsageTablesCommand() {
        return "CREATE TABLE IF NOT EXISTS users (" +
                "id " + getSerialIdType() + " PRIMARY KEY NOT NULL," +
                "name VARCHAR(32) NOT NULL," +
                "CONSTRAINT uniq_users UNIQUE (name)" +
                ");" +
                "CREATE TABLE IF NOT EXISTS userusage (" +
                "user_id INTEGER REFERENCES users(id) PRIMARY KEY," +
                "total_bytes BIGINT NOT NULL," +
                "errored BOOLEAN NOT NULL," +
                "CONSTRAINT uniq_usage UNIQUE (user_id)" +
                ");" +
                "CREATE TABLE IF NOT EXISTS writers (" +
                "id " + getSerialIdType() + " PRIMARY KEY NOT NULL," +
                "key_hash " + getByteArrayType() + " NOT NULL," +
                "CONSTRAINT uniq_writers UNIQUE (key_hash)" +
                ");" +
                "CREATE TABLE IF NOT EXISTS pendingusage (" +
                "user_id INTEGER REFERENCES users(id)," +
                "writer_id INTEGER REFERENCES writers(id) PRIMARY KEY," +
                "pending_bytes BIGINT NOT NULL" +
                ");" +
                "CREATE TABLE IF NOT EXISTS writerusage (" +
                "writer_id INTEGER REFERENCES writers(id)," +
                "user_id INTEGER REFERENCES users(id)," +
                "target " + getByteArrayType() + "," +
                "direct_size BIGINT NOT NULL," +
                "CONSTRAINT uniq UNIQUE (writer_id)" +
                ");"+
                "CREATE TABLE IF NOT EXISTS ownedkeys (" +
                "parent_id INTEGER REFERENCES writers(id)," +
                "owned_id INTEGER REFERENCES writers(id)," +
                "PRIMARY KEY (parent_id, owned_id)" +
                ");";
    }

    /** A quota of -1 is a removed cap, kept so that an older signed request can't be replayed. */
    default String createWriterQuotasTableCommand() {
        return "CREATE TABLE IF NOT EXISTS writerquotas (" +
                "writer_id INTEGER REFERENCES writers(id) PRIMARY KEY," +
                "user_id INTEGER REFERENCES users(id) NOT NULL," +
                "quota BIGINT NOT NULL," +
                "time BIGINT NOT NULL," +
                "signed " + getByteArrayType() + " NOT NULL" +
                ");";
    }

    /** Writers a commit is registering, by key rather than id, so a row can be in before its writer is */
    default String createProvisionalWritersTableCommand() {
        return "CREATE TABLE IF NOT EXISTS provisionalwriters (" +
                "writer " + getByteArrayType() + " NOT NULL," +
                "parent " + getByteArrayType() + " NOT NULL," +
                "owner " + getByteArrayType() + " NOT NULL," +
                "new_writer BOOLEAN NOT NULL," +
                "signed " + getByteArrayType() + "," +
                "expires BIGINT NOT NULL," +
                "PRIMARY KEY (writer, parent)" +
                ");";
    }

    /** One row per identity or server in the routing log: its tagged records, and the hash of them that
     *  reconciliation compares. Pending rows are inceptions this server still owes proof of work for. Legacy rows
     *  are the PKI's final state, which is never gossiped, and aliases map every later legacy key or peerid to
     *  the first.
     */
    default String createRoutingTablesCommand() {
        return "CREATE TABLE IF NOT EXISTS routingrecords (" +
                "kind " + sqlInteger() + " NOT NULL, " +
                "subject " + getByteArrayType() + " NOT NULL, " +
                "records " + getByteArrayType() + " NOT NULL, " +
                "statehash " + getByteArrayType() + " NOT NULL, " +
                "PRIMARY KEY (kind, subject));" +
                "CREATE TABLE IF NOT EXISTS routingstates (" +
                "kind " + sqlInteger() + " NOT NULL, " +
                "slot " + sqlInteger() + " NOT NULL, " +
                "subject " + getByteArrayType() + " NOT NULL, " +
                "statehash " + getByteArrayType() + " NOT NULL, " +
                "PRIMARY KEY (kind, slot, subject));" +
                "CREATE TABLE IF NOT EXISTS routingsums (" +
                "kind " + sqlInteger() + " NOT NULL, " +
                "depth " + sqlInteger() + " NOT NULL, " +
                "prefix " + sqlInteger() + " NOT NULL, " +
                "count " + sqlInteger() + " NOT NULL, " +
                "sum " + getByteArrayType() + " NOT NULL, " +
                "PRIMARY KEY (kind, depth, prefix));" +
                "CREATE TABLE IF NOT EXISTS routingpending (" +
                "kind " + sqlInteger() + " NOT NULL, " +
                "subject " + getByteArrayType() + " NOT NULL, " +
                "PRIMARY KEY (kind, subject));" +
                "CREATE TABLE IF NOT EXISTS routingnextkeys (" +
                "peerid " + getByteArrayType() + " PRIMARY KEY NOT NULL, " +
                "private " + getByteArrayType() + " NOT NULL);" +
                "CREATE TABLE IF NOT EXISTS routinglegacy (" +
                "kind " + sqlInteger() + " NOT NULL, " +
                "subject " + getByteArrayType() + " NOT NULL, " +
                "legacy " + getByteArrayType() + " NOT NULL, " +
                "PRIMARY KEY (kind, subject));" +
                "CREATE TABLE IF NOT EXISTS routingaliases (" +
                "kind " + sqlInteger() + " NOT NULL, " +
                "alias " + getByteArrayType() + " NOT NULL, " +
                "subject " + getByteArrayType() + " NOT NULL, " +
                "PRIMARY KEY (kind, alias));" +
                "CREATE TABLE IF NOT EXISTS routingpeers (" +
                "peer " + getByteArrayType() + " PRIMARY KEY NOT NULL, " +
                "subject " + getByteArrayType() + " NOT NULL, " +
                "keyed " + sqlInteger() + " NOT NULL);" +
                "CREATE INDEX IF NOT EXISTS routingpeers_subject ON routingpeers (subject);" +
                "CREATE TABLE IF NOT EXISTS routingtokens (" +
                "kind " + sqlInteger() + " NOT NULL, " +
                "subject " + getByteArrayType() + " NOT NULL, " +
                "type " + sqlInteger() + " NOT NULL, " +
                "tokens " + sqlInteger() + " NOT NULL, " +
                "credited BIGINT NOT NULL, " +
                "PRIMARY KEY (kind, subject, type));" +
                "CREATE INDEX IF NOT EXISTS routingtokens_credited ON routingtokens (type, credited);" +
                "CREATE TABLE IF NOT EXISTS routingmirrored (" +
                "identity " + getByteArrayType() + " PRIMARY KEY NOT NULL, " +
                "home " + getByteArrayType() + " NOT NULL);" +
                "CREATE TABLE IF NOT EXISTS routingmeta (" +
                "name varchar(64) PRIMARY KEY NOT NULL, " +
                "value " + getByteArrayType() + " NOT NULL);" +
                "CREATE TABLE IF NOT EXISTS recoverykeys (" +
                "identity " + getByteArrayType() + " NOT NULL, " +
                "commitment " + getByteArrayType() + " NOT NULL, " +
                "wrapped " + getByteArrayType() + " NOT NULL, " +
                "PRIMARY KEY (identity, commitment));" +
                "CREATE TABLE IF NOT EXISTS recoverycopies (" +
                "identity " + getByteArrayType() + " NOT NULL, " +
                "created " + sqlInteger() + " NOT NULL, " +
                "copy " + getByteArrayType() + " NOT NULL);" +
                "CREATE INDEX IF NOT EXISTS recoverycopies_identity ON recoverycopies (identity, created);";
    }

    default void createTable(String sqlTableCreate, Connection conn) throws SQLException {
        Statement createStmt = conn.createStatement();
        createStmt.executeUpdate(sqlTableCreate);
        createStmt.close();
    }
}
