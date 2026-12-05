package peergos.server.tests;

import io.libp2p.core.PeerId;
import io.libp2p.core.multiformats.Multiaddr;
import org.junit.Assert;
import org.junit.Test;
import peergos.server.JdbcAddressLRU;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

public class JdbcAddressBookTest {

    @Test
    public void lru() {
        JdbcAddressLRU lru = JdbcAddressLRU.buildSqlite(10, ":memory:");
        Multiaddr addr = new Multiaddr("/ip4/127.0.0.0/tcp/8000");
        HashMap<PeerId, Multiaddr> ram = new HashMap<>();
        for (int i=0; i < 10; i++) {
            lru.awaitWrites();
            Assert.assertEquals(i, lru.size());
            PeerId peer = PeerId.random();
            lru.setAddrs(peer, 0, addr);
            ram.put(peer, addr);
        }
        lru.setAddrs(PeerId.random(), 0, addr);
        lru.awaitWrites();
        Assert.assertEquals(8, lru.size());
    }

    /** Reads only write lastaccess hourly; a peer in use must still outlive DHT churn that turns the
     *  book over in minutes. */
    @Test
    public void peerInUseSurvivesChurn() throws Exception {
        JdbcAddressLRU lru = JdbcAddressLRU.buildSqlite(10, ":memory:");
        Multiaddr addr = new Multiaddr("/ip4/127.0.0.0/tcp/8000");
        PeerId inUse = PeerId.random();
        lru.setAddrs(inUse, 0, addr);
        for (int i = 0; i < 50; i++) {
            Thread.sleep(2);
            lru.setAddrs(PeerId.random(), 0, addr);
            lru.awaitWrites();
            Assert.assertEquals("evicted after " + i + " new peers", Set.of(addr),
                    lru.getAddrs(inUse).join().stream().collect(Collectors.toSet()));
        }
    }

    @Test
    public void add() {
        JdbcAddressLRU lru = JdbcAddressLRU.buildSqlite(10, ":memory:");
        Multiaddr addr1 = new Multiaddr("/ip4/127.0.0.0/tcp/8000");
        PeerId peer = PeerId.random();
        lru.setAddrs(peer, 0, addr1);
        Assert.assertEquals(Set.of(addr1), lru.getAddrs(peer).join().stream().collect(Collectors.toSet()));
        Multiaddr addr2 = new Multiaddr("/ip4/127.0.0.0/tcp/9000");
        lru.addAddrs(peer, 0, addr2);
        Assert.assertEquals(Set.of(addr1, addr2), lru.getAddrs(peer).join().stream().collect(Collectors.toSet()));
    }

    /** The LRU evicts whole peers, but a peer we keep serving is touched on every read and so is
     *  never evicted, while its address list only ever grows. Bound it per peer. */
    @Test
    public void addressesPerPeerAreBounded() {
        JdbcAddressLRU lru = JdbcAddressLRU.buildSqlite(10, ":memory:");
        PeerId peer = PeerId.random();
        for (int i = 0; i < 500; i++)
            lru.addAddrs(peer, 0, new Multiaddr("/ip4/8." + (i / 256) + "." + (i % 256) + ".7/tcp/4001"));

        int held = lru.getAddrs(peer).join().size();
        Assert.assertTrue("held " + held + " addresses for one peer",
                held <= JdbcAddressLRU.MAX_ADDRESSES_PER_PEER);
    }

    @Test
    public void addressesNotSeenRecentlyArePruned() {
        AtomicLong now = new AtomicLong(1_000_000L);
        JdbcAddressLRU lru = JdbcAddressLRU.buildSqlite(10, ":memory:", now::get);
        PeerId peer = PeerId.random();
        Multiaddr old = new Multiaddr("/ip4/8.1.1.1/tcp/4001");
        lru.addAddrs(peer, 0, old);

        now.addAndGet(2 * JdbcAddressLRU.DEFAULT_TTL_MILLIS);
        Multiaddr fresh = new Multiaddr("/ip4/8.2.2.2/tcp/4001");
        lru.addAddrs(peer, 0, fresh);

        Assert.assertEquals(Set.of(fresh), Set.copyOf(lru.getAddrs(peer).join()));
    }

    @Test
    public void reannouncingKeepsAnAddressAlive() {
        AtomicLong now = new AtomicLong(1_000_000L);
        JdbcAddressLRU lru = JdbcAddressLRU.buildSqlite(10, ":memory:", now::get);
        PeerId peer = PeerId.random();
        Multiaddr addr = new Multiaddr("/ip4/8.1.1.1/tcp/4001");

        for (int i = 0; i < 5; i++) {
            lru.addAddrs(peer, 0, addr);
            now.addAndGet(JdbcAddressLRU.DEFAULT_TTL_MILLIS / 2);
        }

        Assert.assertEquals("a peer that keeps announcing should stay reachable",
                Set.of(addr), Set.copyOf(lru.getAddrs(peer).join()));
    }

    /** Rows written before addresses carried a last seen time must still load. */
    @Test
    public void legacyRowsWithoutTimestampsAreReadable() {
        Multiaddr addr1 = new Multiaddr("/ip4/8.1.1.1/tcp/4001");
        Multiaddr addr2 = new Multiaddr("/ip4/8.2.2.2/tcp/4001");
        long now = 1234L;

        Assert.assertEquals(Set.of(addr1, addr2),
                JdbcAddressLRU.parseAddresses(addr1 + "," + addr2, now).keySet());
        Assert.assertEquals("legacy addresses are treated as just seen",
                Set.of(now), Set.copyOf(JdbcAddressLRU.parseAddresses(addr1 + "," + addr2, now).values()));
        Assert.assertEquals("a mix of legacy and timestamped entries still loads",
                Set.of(addr1, addr2),
                JdbcAddressLRU.parseAddresses(addr1 + "|500," + addr2, now).keySet());
    }

    /** Netty calls the address book from its event loop, so a db locked by another connection mustn't stall it. */
    @Test(timeout = 10_000)
    public void lockedDbDoesNotBlockCallers() throws Exception {
        Path db = Files.createTempFile("address-book", ".sqlite");
        try {
            JdbcAddressLRU lru = JdbcAddressLRU.buildSqlite(10, db.toString());
            PeerId peer = PeerId.random();
            Multiaddr addr1 = new Multiaddr("/ip4/8.1.1.1/tcp/4001");
            Multiaddr addr2 = new Multiaddr("/ip4/8.2.2.2/tcp/4001");
            try (Connection other = DriverManager.getConnection("jdbc:sqlite:" + db);
                 Statement lock = other.createStatement()) {
                lock.execute("PRAGMA busy_timeout=0;");
                lock.execute("BEGIN EXCLUSIVE;");
                long start = System.currentTimeMillis();
                lru.addAddrs(peer, 0, addr1);
                lru.addAddrs(peer, 0, addr2);
                lru.setAddrs(PeerId.random(), 0, addr1);
                Assert.assertEquals(Set.of(addr1, addr2), Set.copyOf(lru.getAddrs(peer).join()));
                long took = System.currentTimeMillis() - start;
                Assert.assertTrue("took " + took + "ms with the db locked", took < 1_000);
                lock.execute("ROLLBACK;");
            }
            lru.awaitWrites();
            lru.close();

            JdbcAddressLRU reopened = JdbcAddressLRU.buildSqlite(10, db.toString());
            Assert.assertEquals("writes queued while locked land once it's released",
                    Set.of(addr1, addr2), Set.copyOf(reopened.getAddrs(peer).join()));
            reopened.close();
        } finally {
            Files.deleteIfExists(db);
            Files.deleteIfExists(Path.of(db + "-wal"));
            Files.deleteIfExists(Path.of(db + "-shm"));
        }
    }

    @Test
    public void reloadsFromDb() throws Exception {
        Path db = Files.createTempFile("address-book", ".sqlite");
        try {
            JdbcAddressLRU lru = JdbcAddressLRU.buildSqlite(10, db.toString());
            PeerId peer = PeerId.random();
            Multiaddr addr = new Multiaddr("/ip4/8.1.1.1/tcp/4001");
            lru.addAddrs(peer, 0, addr);
            lru.awaitWrites();
            lru.close();

            JdbcAddressLRU reopened = JdbcAddressLRU.buildSqlite(10, db.toString());
            Assert.assertEquals(Set.of(addr), Set.copyOf(reopened.getAddrs(peer).join()));
            reopened.close();
        } finally {
            Files.deleteIfExists(db);
            Files.deleteIfExists(Path.of(db + "-wal"));
            Files.deleteIfExists(Path.of(db + "-shm"));
        }
    }

    @Test
    public void set() {
        JdbcAddressLRU lru = JdbcAddressLRU.buildSqlite(10, ":memory:");
        Multiaddr addr1 = new Multiaddr("/ip4/127.0.0.0/tcp/8000");
        PeerId peer = PeerId.random();
        lru.setAddrs(peer, 0, addr1);
        Assert.assertEquals(Set.of(addr1), lru.getAddrs(peer).join().stream().collect(Collectors.toSet()));
        Multiaddr addr2 = new Multiaddr("/ip4/127.0.0.0/tcp/9000");
        lru.setAddrs(peer, 0, addr2);
        Assert.assertEquals(Set.of(addr2), lru.getAddrs(peer).join().stream().collect(Collectors.toSet()));
    }
}
