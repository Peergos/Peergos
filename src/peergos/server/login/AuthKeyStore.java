package peergos.server.login;

import peergos.server.sql.*;
import peergos.server.util.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.util.*;

import java.sql.*;
import java.util.*;
import java.util.function.*;
import java.util.logging.*;

/** The auth keys owners have registered with this server, which authorise their time-limited reads */
public class AuthKeyStore {
    private static final Logger LOG = Logging.LOG();

    public static final int MAX_KEYS_PER_OWNER = 16;

    private static final String CREATE = "INSERT INTO auth_keys (owner, keyid, secret, created, expiry) VALUES(?, ?, ?, ?, ?);";
    private static final String GET = "SELECT secret, expiry FROM auth_keys WHERE owner = ? AND keyid = ?;";
    private static final String LIMIT = "DELETE FROM auth_keys WHERE owner = ? AND keyid NOT IN " +
            "(SELECT keyid FROM auth_keys WHERE owner = ? ORDER BY created DESC LIMIT ?);";
    private static final String PRUNE = "DELETE FROM auth_keys WHERE owner = ? AND expiry <= ?;";
    private static final String REVOKE = "DELETE FROM auth_keys WHERE owner = ? AND keyid = ?;";
    private static final String REVOKE_ALL = "DELETE FROM auth_keys WHERE owner = ?;";

    public record Stored(byte[] secret, long expiryMillis) {}

    private final Supplier<Connection> conn;

    public AuthKeyStore(Supplier<Connection> conn, SqlSupplier commands) {
        this.conn = conn;
        try (Connection c = conn.get()) {
            commands.createTable(commands.createAuthKeysTableCommand(), c);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public void register(PublicKeyHash owner, byte[] keyId, byte[] secret, long createdMillis, long expiryMillis) {
        String o = owner.toString();
        try (Connection c = conn.get()) {
            c.setAutoCommit(true);
            try (PreparedStatement prune = c.prepareStatement(PRUNE)) {
                prune.setString(1, o);
                prune.setLong(2, System.currentTimeMillis());
                prune.executeUpdate();
            }
            try (PreparedStatement insert = c.prepareStatement(CREATE)) {
                insert.setString(1, o);
                insert.setString(2, ArrayOps.bytesToHex(keyId));
                insert.setString(3, ArrayOps.bytesToHex(secret));
                insert.setLong(4, createdMillis);
                insert.setLong(5, expiryMillis);
                insert.executeUpdate();
            }
            try (PreparedStatement limit = c.prepareStatement(LIMIT)) {
                limit.setString(1, o);
                limit.setString(2, o);
                limit.setInt(3, MAX_KEYS_PER_OWNER);
                limit.executeUpdate();
            }
        } catch (SQLException e) {
            LOG.log(Level.WARNING, e.getMessage(), e);
            throw new RuntimeException(e);
        }
    }

    public Optional<Stored> get(PublicKeyHash owner, byte[] keyId) {
        try (Connection c = conn.get();
             PreparedStatement stmt = c.prepareStatement(GET)) {
            stmt.setString(1, owner.toString());
            stmt.setString(2, ArrayOps.bytesToHex(keyId));
            ResultSet rs = stmt.executeQuery();
            if (! rs.next())
                return Optional.empty();
            return Optional.of(new Stored(ArrayOps.hexToBytes(rs.getString("secret")), rs.getLong("expiry")));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, e.getMessage(), e);
            throw new RuntimeException(e);
        }
    }

    public void revoke(PublicKeyHash owner, byte[] keyId) {
        update(REVOKE, owner.toString(), ArrayOps.bytesToHex(keyId));
    }

    public void revokeAll(PublicKeyHash owner) {
        update(REVOKE_ALL, owner.toString());
    }

    private void update(String sql, String... params) {
        try (Connection c = conn.get();
             PreparedStatement stmt = c.prepareStatement(sql)) {
            c.setAutoCommit(true);
            for (int i = 0; i < params.length; i++)
                stmt.setString(i + 1, params[i]);
            stmt.executeUpdate();
        } catch (SQLException e) {
            LOG.log(Level.WARNING, e.getMessage(), e);
            throw new RuntimeException(e);
        }
    }
}
