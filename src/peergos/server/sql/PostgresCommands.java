package peergos.server.sql;

public class PostgresCommands implements SqlSupplier {

    @Override
    public String vacuumCommand() {
        return "";
    }

    @Override
    public String listTablesCommand() {
        return "SELECT tablename FROM pg_catalog.pg_tables " +
                "WHERE schemaname != 'pg_catalog' AND schemaname != 'information_schema';";
    }

    @Override
    public String tableExistsCommand() {
        return "SELECT table_name FROM information_schema.tables WHERE table_schema LIKE 'public' AND table_type LIKE 'BASE TABLE' AND table_name = ?;";
    }

    @Override
    public String addMetadataCommand(int rows) {
        return "INSERT INTO blockmetadata (owner, cid, version, size, links, batids) VALUES " +
                SqlSupplier.valuePlaceholders(6, rows) + " ON CONFLICT DO NOTHING;";
    }

    @Override
    public String updateMetadataCommand() {
        return "UPDATE blockmetadata SET owner=? WHERE cid=?;";
    }

    @Override
    public String setMetadataVersionAndOwnerCommand() {
        return "UPDATE blockmetadata SET version=?, owner=? WHERE cid=?;";
    }

    @Override
    public String createFollowRequestsTableCommand() {
        return "CREATE TABLE IF NOT EXISTS followrequests (id serial primary key, " +
                "name text not null, followrequest text not null);";
    }

    @Override
    public String ensureColumnExistsCommand(String table, String column, String type) {
        return "ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS " + column + " " + type + ";";
    }

    @Override
    public String insertTransactionCommand(int rows) {
        return "INSERT INTO transactions (tid, owner, hash, time) VALUES " +
                SqlSupplier.valuePlaceholders(4, rows) + " ON CONFLICT DO NOTHING;";
    }

    @Override
    public String insertServerIdCommand() {
        return "INSERT INTO serverids (peerid, record) VALUES(?, ?) ON CONFLICT DO NOTHING;";
    }

    @Override
    public String insertOrIgnoreCommand(String prefix, String suffix) {
        return prefix + suffix + " ON CONFLICT DO NOTHING;";
    }

    @Override
    public String getByteArrayType() {
        return "BYTEA";
    }

    @Override
    public String getSerialIdType() {
        return "SERIAL";
    }

    @Override
    public String sqlInteger() {
        return "BIGINT";
    }
}
