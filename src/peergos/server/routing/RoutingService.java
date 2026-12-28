package peergos.server.routing;

import io.libp2p.core.*;
import io.libp2p.core.crypto.*;
import org.peergos.protocol.autonat.*;
import peergos.server.*;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.*;
import peergos.shared.routing.*;
import peergos.shared.user.*;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.logging.*;
import java.util.stream.*;

/** The routing log in a running server, behind -routing-log while it is built: the replica and this server's
 *  records, replication with the configured sync peers, and the proof of work it owes.
 */
public class RoutingService {
    private static final Logger LOG = Logging.LOG();

    public static final Command.Arg ARG_ROUTING_LOG = new Command.Arg("routing-log",
            "Run the routing log that replaces the PKI (in development)", false, "false");
    public static final Command.Arg ARG_ROUTING_RECOVERY = new Command.Arg("routing-recovery",
            "Test networks only: let accounts hosted here recover before the release opens recovery", false, "false");
    public static final Command.Arg ARG_ROUTING_SEED = new Command.Arg("routing-seed",
            "This is the network's first routing node, synced with no peers to sync from. The pki node always is", false, "false");
    public static final Command.Arg ARG_ROUTING_SQL_FILE = new Command.Arg("routing-sql-file",
            "The filename for the routing log datastore", false, "routing.sql");
    public static final Command.Arg ARG_ROUTING_PEERS = new Command.Arg("routing-peers",
            "Comma separated peerids of the full nodes this server syncs the routing log with. Without any, the pki node", false);
    public static final Command.Arg ARG_ROUTING_POW_THREADS = new Command.Arg("routing-pow-threads",
            "Cores used for the proof of work on identities signing up here", false);
    public static final Command.Arg ARG_ROUTING_INCEPTIONS_PER_DAY = new Command.Arg("routing-inceptions-per-day",
            "New inceptions taken per day from each address bucket, at least: more as the log grows", false, "" + RateLimits.DEFAULT_INCEPTIONS_PER_DAY);
    public static final Command.Arg ARG_ROUTING_LEGACY_STATE = new Command.Arg("routing-legacy-state",
            "Path to a copy of a pinned PKI state, used rather than fetching it if its hash is a pin", false);
    public static final Command.Arg ARG_ROUTING_LEGACY_STATE_HASH = new Command.Arg("routing-legacy-state-hash",
            "Test networks only: a pin of the PKI's state to import instead of the release's", false);

    public static final Command.Arg ARG_ROUTING_MODE = new Command.Arg("routing-mode",
            "compact, verifying every record and keeping it without its signature, archival, keeping every record " +
                    "in full, or light, asking the routing-peers as its full nodes", false, "archival");
    public static final Command.Arg ARG_ROUTING_RELAYS = new Command.Arg("routing-relays",
            "Comma separated peerids of relays to prefer when this server has no direct address", false);
    public static final Command.Arg ARG_ROUTING_RELAY_CLIENTS = new Command.Arg("routing-relay-clients",
            "Comma separated peerids of this operator's own servers, and others it relays for first and vouches for", false);
    public static final Command.Arg ARG_ROUTING_RELAY = new Command.Arg("routing-relay",
            "Relay for other servers once this server has a stable public address", false, "true");
    public static final Command.Arg ARG_ROUTING_RELAY_BANDWIDTH = new Command.Arg("routing-relay-bandwidth",
            "Bytes a second this server forwards as a relay, for all the servers it relays for together", false,
            "" + Relays.TOTAL_BYTES_PER_SECOND);
    public static final Command.Arg ARG_ROUTING_WORK_BITS = new Command.Arg("routing-work-bits",
            "Test networks only: one proof of work graph size for identities and servers, which every node must share", false);
    public static final Command.Arg ARG_ROUTING_EXPORT_LEGACY_STATE = new Command.Arg("routing-export-legacy-state",
            "On the pki node, write the PKI's current state to this path to be pinned, and log its hash", false);

    public static final List<Command.Arg> ARGS = List.of(ARG_ROUTING_LOG, ARG_ROUTING_RECOVERY, ARG_ROUTING_SEED, ARG_ROUTING_SQL_FILE, ARG_ROUTING_PEERS,
            ARG_ROUTING_POW_THREADS, ARG_ROUTING_INCEPTIONS_PER_DAY, ARG_ROUTING_LEGACY_STATE, ARG_ROUTING_LEGACY_STATE_HASH,
            ARG_ROUTING_MODE, ARG_ROUTING_RELAYS, ARG_ROUTING_RELAY_CLIENTS, ARG_ROUTING_RELAY, ARG_ROUTING_RELAY_BANDWIDTH, ARG_ROUTING_WORK_BITS, ARG_ROUTING_EXPORT_LEGACY_STATE);

    public static List<Multihash> peerIds(Args a, Command.Arg arg) {
        return a.getOptionalArg(arg.name)
                .map(s -> Arrays.stream(s.split(","))
                        .filter(p -> ! p.isBlank())
                        .map(p -> (Multihash) Cid.decodePeerId(p.trim()))
                        .collect(Collectors.toList()))
                .orElse(Collections.emptyList());
    }

    private static final long ANNOUNCE_MILLIS = 1_000, TICK_MILLIS = 60_000, SYNC_MILLIS = 10 * 60_000, ADDRESS_MILLIS = 10 * 60_000,
            PEERS_MILLIS = 60 * 60_000;
    /** Until synced, rounds run back to back, so a node catches up in minutes rather than one round per period. */
    private static final int CATCH_UP_ROUNDS = 5;

    public final ServerRouting server;
    public final RoutingNode node;
    public final RoutingLookup lookup;
    public final SyncPeers syncPeers;
    private final List<ScheduledExecutorService> timers;

    private RoutingService(ServerRouting server, RoutingNode node, RoutingLookup lookup, SyncPeers syncPeers,
                           List<ScheduledExecutorService> timers) {
        this.server = server;
        this.node = node;
        this.lookup = lookup;
        this.syncPeers = syncPeers;
        this.timers = timers;
    }

    private static final String RAN_MARKER = "routing-log-has-run";

    /** Once the log has run here this server may hold identities that rotated away from a stolen key, which only the
     *  log knows of: without it, the key in each identity's hash would verify again.
     */
    public static boolean hasRun(Args a) {
        return Files.exists(a.getPeergosDir().resolve(RAN_MARKER));
    }

    /** How many times this server's own logs, and those of identities it hosts, have changed: kept beside the
     *  store as well as in it, so a store that was lost or restored from an older backup is noticed.
     */
    private static final String CHANGES_META = "hosted-changes";

    private static long markedChanges(Args a) {
        try {
            String s = Files.readString(a.getPeergosDir().resolve(RAN_MARKER)).trim();
            return s.isEmpty() ? 0 : Long.parseLong(s);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static long storedChanges(JdbcRoutingStore store) {
        return store.getMeta(CHANGES_META).map(b -> ByteBuffer.wrap(b).getLong()).orElse(0L);
    }

    private static synchronized void markChanges(Args a, JdbcRoutingStore store, long changes) {
        store.setMeta(CHANGES_META, ByteBuffer.allocate(8).putLong(changes).array());
        try {
            Files.writeString(a.getPeergosDir().resolve(RAN_MARKER), Long.toString(changes));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void markRun(Args a, JdbcRoutingStore store) {
        if (! hasRun(a))
            markChanges(a, store, storedChanges(store));
    }

    public static Optional<RoutingService> start(Args a,
                                                 Optional<PrivKey> identity,
                                                 Optional<ReachabilityManager> reachability,
                                                 Supplier<List<Multihash>> heldRelays,
                                                 BucketVerifier.Dialler dialler,
                                                 ServerIdentityStore ids,
                                                 Crypto crypto,
                                                 SqlSupplier commands,
                                                 Supplier<Connection> db,
                                                 DeletableContentAddressedStorage storage,
                                                 HttpPoster p2p) {
        if (! a.getBoolean(ARG_ROUTING_LOG.name, false))
            return Optional.empty();
        Optional<PrivKey> key = identity.or(() -> a.getOptionalArg("ipfs.identity.priv-key")
                .map(k -> KeyKt.unmarshalPrivateKey(Base64.getDecoder().decode(k))));
        if (key.isEmpty()) {
            LOG.warning("The routing log needs this server's identity key");
            return Optional.empty();
        }
        PrivKey priv = key.get();
        if (! ServerSigningKeys.isEd25519(priv)) {
            LOG.warning("The routing log needs an Ed25519 server identity; rotate this server's identity first");
            return Optional.empty();
        }
        PeerId current = PeerId.fromPubKey(priv.publicKey());
        ServerAddresses.Mode mode = ServerAddresses.Mode.byName(a.getArg(ARG_ROUTING_MODE.name, ARG_ROUTING_MODE.defaultValue.get()));
        boolean light = mode == ServerAddresses.Mode.Light;
        JdbcRoutingStore store = new JdbcRoutingStore(db, commands);
        int threads = a.getInt(ARG_ROUTING_POW_THREADS.name, Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
        Optional<CuckooCycle> testWork = a.getOptionalArg(ARG_ROUTING_WORK_BITS.name)
                .map(bits -> new CuckooCycle(Integer.parseInt(bits), 0));
        List<Multihash> legacySources = new ArrayList<>(List.of(Builder.getPkiServerId(a).bareMultihash()));
        legacySources.addAll(peerIds(a, ARG_ROUTING_PEERS));
        AtomicBoolean legacyDone = new AtomicBoolean(true);
        SigningKeyPair serverKey = ServerSigningKeys.fromLibp2p(priv, crypto.signer);
        Subject selfSubject = Subject.server(ServerKeys.peerId(serverKey.publicSigningKey));
        Subject ownSubject = store.resolveAlias(selfSubject).orElse(selfSubject);
        AtomicBoolean restoring = new AtomicBoolean(! light && hasRun(a)
                && (storedChanges(store) < markedChanges(a) || store.get(ownSubject).isEmpty()));
        if (restoring.get())
            LOG.severe("The routing log's store (" + a.getArg(ARG_ROUTING_SQL_FILE.name, ARG_ROUTING_SQL_FILE.defaultValue.get()) +
                    ") is missing or older than what this server held. Restore it from a backup if you can: it holds the " +
                    "recovery data of the accounts hosted here, and may hold this server's next key. Until it has synced " +
                    "from peers again, this server answers no key lookups.");
        Optional<peergos.shared.crypto.asymmetric.PublicSigningKey> committedNext = ServerRouting.committedNext(ids, current, crypto);
        ServerRouting server = ServerRouting.start(store, serverKey, committedNext, crypto,
                testWork.orElse(CuckooCycle.IDENTITY), testWork.orElse(CuckooCycle.SERVER), threads,
                replica -> legacyDone.set(importLegacy(a, replica, storage, crypto, legacySources, p2p)), s -> {},
                ! restoring.get());
        if (mode == ServerAddresses.Mode.Compact)
            server.replica.compact(server.peerId);
        List<String> announced = a.getOptionalArg("ipfs-announce-addresses")
                .map(addrs -> Arrays.asList(addrs.split(",")))
                .orElse(Collections.emptyList());
        ServerAddressPublisher addresses = new ServerAddressPublisher(server.replica, server.serverKey, announced,
                () -> reachability.map(r -> r.getConfirmedPublicAddresses().stream()
                        .map(Object::toString)
                        .collect(Collectors.toList()))
                        .orElse(Collections.emptyList()),
                mode, heldRelays, a.getBoolean(ARG_ROUTING_RELAY.name, true), System::currentTimeMillis);
        ExecutorService work = Executors.newFixedThreadPool(4, daemon("Routing replication"));
        BucketVerifier buckets = new BucketVerifier(RoutingLookup.full(server.replica), dialler,
                (relay, target) -> new HttpRoutingPeer(relay, p2p).vouches(target), System::currentTimeMillis,
                Executors.newFixedThreadPool(16, daemon("Routing bucket checks")));
        RoutingNode node = new RoutingNode(server.replica, crypto.hasher, System::currentTimeMillis,
                a.getInt(ARG_ROUTING_INCEPTIONS_PER_DAY.name, RateLimits.DEFAULT_INCEPTIONS_PER_DAY),
                buckets::bucket, peer -> new HttpRoutingPeer(peer, p2p), work);
        boolean seed = a.getBoolean(ARG_ROUTING_SEED.name, false) || a.getOptionalArg("pki-node-id")
                .map(id -> Cid.decodePeerId(id).bareMultihash().equals(server.peerId.bareMultihash()))
                .orElse(false);
        List<RoutingPeer> peers = new ArrayList<>();
        for (Multihash peer : peerIds(a, ARG_ROUTING_PEERS))
            peers.add(new HttpRoutingPeer(peer.bareMultihash(), p2p));
        // with nobody to sync from it would never be synced, and couldn't look up anyone hosted elsewhere
        if (peers.isEmpty() && ! seed) {
            Multihash pki = Builder.getPkiServerId(a).bareMultihash();
            LOG.info("No -" + ARG_ROUTING_PEERS.name + " given, so the routing log syncs with the pki node " + pki);
            peers.add(new HttpRoutingPeer(pki, p2p));
        }
        node.setSelf(Subject.server(server.peerId));
        node.setSeed(seed);
        node.setPlacer(buckets::place);
        SyncPeers syncPeers = new SyncPeers(node, buckets, peers, server.peerId, light, new Random());
        RoutingLookup lookup;
        if (light) {
            // its own threads: a lookup waits on a full node, and must not wait behind replication either
            LightLookup lightLookup = new LightLookup(node, server.peerId, peers, System::currentTimeMillis, new Random(),
                    Executors.newFixedThreadPool(4, daemon("Routing lookups")));
            lightLookup.sampleFrom(syncPeers::drawn);
            server.replica.onChange((s, log) -> work.submit(() -> lightLookup.publish(s, log)));
            lookup = lightLookup;
        } else {
            peers.forEach(node::addSyncPeer);
            node.setConfigured(peers.stream().map(RoutingPeer::id).collect(Collectors.toList()));
            lookup = RoutingLookup.full(server.replica, node::isSynced, restoring::get);
        }
        AtomicLong changes = new AtomicLong(Math.max(storedChanges(store), hasRun(a) ? markedChanges(a) : 0));
        server.replica.onChange((s, log) -> {
            if (restoring.get())
                return;
            boolean ours = s.equals(ownSubject) || (log instanceof IdentityLog
                    && ((IdentityLog) log).providers().stream().anyMatch(p -> p.bareMultihash().equals(server.peerId.bareMultihash())));
            if (ours)
                markChanges(a, store, changes.incrementAndGet());
        });
        // Each on its own thread: a sync round waits on peers, and must not hold up the rate limits' clock or this
        // server's own address updates.
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(daemon("Routing sync"));
        ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(daemon("Routing tick"));
        ScheduledExecutorService addressTimer = Executors.newSingleThreadScheduledExecutor(daemon("Routing addresses"));
        ticker.scheduleWithFixedDelay(() -> run(node::tick), TICK_MILLIS, TICK_MILLIS, TimeUnit.MILLISECONDS);
        node.announceEvery(ticker, ANNOUNCE_MILLIS);
        ScheduledExecutorService peerTimer = Executors.newSingleThreadScheduledExecutor(daemon("Routing peer choice"));
        peerTimer.scheduleWithFixedDelay(() -> run(syncPeers::refresh), SYNC_MILLIS / 2, PEERS_MILLIS, TimeUnit.MILLISECONDS);
        if (light) {
            Subject self = Subject.server(server.peerId);
            timer.scheduleWithFixedDelay(() -> run(() -> ((LightLookup) lookup).publish(self, server.replica.log(self))),
                    0, SYNC_MILLIS, TimeUnit.MILLISECONDS);
        } else
            timer.scheduleWithFixedDelay(() -> run(() -> {
                if (restoring.get() && node.isSynced()) {
                    // a peer would have given us our inception; with none, as on a network of one, it is made anew
                    ServerRouting.ensureInception(server.replica, serverKey, committedNext, crypto);
                    markChanges(a, store, changes.get());
                    restoring.set(false);
                    LOG.info("The routing log's store has synced again");
                }
                for (int i = 0; i < CATCH_UP_ROUNDS || node.isBootstrapping(); i++)
                    if (node.syncRound() == 0 && node.isSynced())
                        return;
            }), 0, SYNC_MILLIS, TimeUnit.MILLISECONDS);
        addressTimer.scheduleWithFixedDelay(() -> run(addresses::refresh), 0, ADDRESS_MILLIS, TimeUnit.MILLISECONDS);
        if (! legacyDone.get())
            // a pin's state that couldn't be found at start, as when the pki node wasn't reachable yet
            addressTimer.scheduleWithFixedDelay(() -> run(() -> {
                if (! legacyDone.get())
                    legacyDone.set(importLegacy(a, server.replica, storage, crypto, legacySources, p2p));
            }), LEGACY_RETRY_MILLIS, LEGACY_RETRY_MILLIS, TimeUnit.MILLISECONDS);
        reachability.ifPresent(r -> r.addListener(state -> addressTimer.execute(() -> run(addresses::refresh))));
        LOG.info("Routing log started for " + server.peerId + (light ?
                " as a light server asking " + peers.size() + " full nodes" :
                " with " + node.syncPeers().size() + " sync peers"));
        markRun(a, store);
        return Optional.of(new RoutingService(server, node, lookup, syncPeers, List.of(timer, ticker, addressTimer, peerTimer)));
    }

    private static void run(Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            LOG.log(Level.WARNING, "Routing task failed: " + t.getMessage(), t);
        }
    }

    private static final long LEGACY_RETRY_MILLIS = 60_000;

    private static Path legacyStates(Args a) {
        return a.getPeergosDir().resolve("legacy-states");
    }

    /** The PKI roots of the pinned states this server holds, which its garbage collection must keep: the next pin
     *  is read as a diff against the last, and without its tree every server would read the whole PKI again. */
    public static List<Cid> keptPkiRoots(Args a) {
        Path dir = legacyStates(a);
        if (! Files.isDirectory(dir))
            return List.of();
        List<Cid> roots = new ArrayList<>();
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            for (Path p : files.collect(Collectors.toList())) {
                try {
                    roots.add(LegacyState.fromCbor(peergos.shared.cbor.CborObject.fromByteArray(Files.readAllBytes(p))).pki);
                } catch (Exception e) {
                    LOG.warning("Unreadable legacy state " + p + ": " + e.getMessage());
                }
            }
        } catch (IOException e) {
            LOG.warning("Couldn't list the legacy states: " + e.getMessage());
        }
        return roots;
    }

    /** A pinned state this server holds, to import or to serve to others. */
    public static Optional<byte[]> legacyState(Args a, Cid pin, Crypto crypto) {
        try {
            Path p = legacyStates(a).resolve(pin.toString());
            if (! Files.exists(p))
                return Optional.empty();
            byte[] raw = Files.readAllBytes(p);
            return LegacyImport.hash(raw, crypto).equals(pin) ? Optional.of(raw) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public static void keepLegacyState(Args a, byte[] raw, Crypto crypto) throws IOException {
        Path dir = legacyStates(a);
        Files.createDirectories(dir);
        Files.write(dir.resolve(LegacyImport.hash(raw, crypto).toString()), raw);
    }

    /** The release's pins, or a test network's own. */
    private static List<Cid> pins(Args a) {
        return a.getOptionalArg(ARG_ROUTING_LEGACY_STATE_HASH.name)
                .map(h -> List.of(Cid.decode(h)))
                .orElse(LegacyPins.PINS);
    }

    /** Imports, in order, each pin after the one imported last, fetching each state by its hash from the pki node or
     *  a sync peer when this server holds no copy.
     *
     * @return whether every pin is imported; if not, a state couldn't be found, and the rest wait for a later try
     */
    private static boolean importLegacy(Args a,
                                        RoutingReplica replica,
                                        DeletableContentAddressedStorage storage,
                                        Crypto crypto,
                                        List<Multihash> sources,
                                        HttpPoster p2p) {
        List<Cid> pins = pins(a);
        if (pins.isEmpty())
            return true;
        Optional<byte[]> last = replica.store().getMeta(LegacyImport.META_KEY);
        if (last.map(l -> Arrays.equals(l, pins.get(pins.size() - 1).toBytes())).orElse(false))
            return true;
        int from = 0;
        for (int i = 0; i < pins.size(); i++)
            if (last.isPresent() && Arrays.equals(last.get(), pins.get(i).toBytes()))
                from = i + 1;
        PublicKeyHash pkiOwner = PublicKeyHash.fromString(a.getArg("peergos.identity.hash"));
        Multihash pki = Builder.getPkiServerId(a).bareMultihash();
        for (Cid pin : pins.subList(from, pins.size())) {
            Optional<byte[]> raw = findLegacyState(a, pin, crypto, sources, p2p);
            if (raw.isEmpty()) {
                LOG.warning("Can't find the PKI state pinned as " + pin + " yet, will try again");
                return false;
            }
            try {
                keepLegacyState(a, raw.get(), crypto);
                LegacyState state = LegacyState.fromCbor(peergos.shared.cbor.CborObject.fromByteArray(raw.get()));
                List<Multihash> blocks = List.of(new Cid(1, Cid.Codec.LibP2pKey, pki.type, pki.getHash()));
                Map<String, List<UserPublicKeyLink>> chains;
                try {
                    try {
                        chains = LegacyImport.chains(state, LegacyImport.lastRoot(replica), pkiOwner, blocks, storage, crypto);
                    } catch (Exception e) {
                        LOG.warning("Can't read the PKI as of the pin imported last, so reading all of it: " + e.getMessage());
                        chains = LegacyImport.chains(state, Optional.empty(), pkiOwner, blocks, storage, crypto);
                    }
                } catch (Exception e) {
                    // every chain or none, else servers would differ on who is legacy, and a later pin wouldn't fill the gap
                    LOG.warning("Can't read all of the PKI pinned as " + pin + " yet, will try again: " + e.getMessage());
                    return false;
                }
                LegacyImport.run(raw.get(), pin, chains, storage, replica, crypto);
            } catch (Exception e) {
                throw new IllegalStateException("Legacy import of " + pin + " failed, so the routing log is not started: " + e.getMessage(), e);
            }
        }
        return true;
    }

    private static Optional<byte[]> findLegacyState(Args a, Cid pin, Crypto crypto, List<Multihash> sources, HttpPoster p2p) {
        Optional<byte[]> held = legacyState(a, pin, crypto);
        if (held.isPresent())
            return held;
        Optional<String> path = a.getOptionalArg(ARG_ROUTING_LEGACY_STATE.name);
        if (path.isPresent())
            try {
                byte[] raw = Files.readAllBytes(Paths.get(path.get()));
                if (LegacyImport.hash(raw, crypto).equals(pin))
                    return Optional.of(raw);
            } catch (IOException e) {
                LOG.warning("Couldn't read " + path.get() + ": " + e.getMessage());
            }
        for (Multihash source : sources)
            try {
                byte[] raw = new HttpRoutingPeer(source, p2p).legacyState(pin)
                        .orTimeout(RoutingNode.PAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS).join();
                if (LegacyImport.hash(raw, crypto).equals(pin))
                    return Optional.of(raw);
                LOG.warning(source + " sent a state other than the pin " + pin);
            } catch (Exception e) {
                LOG.info("Couldn't fetch the pinned state " + pin + " from " + source + ": " + e.getMessage());
            }
        return Optional.empty();
    }

    /** Writes the PKI's state as of its current WriterData, with the rotations of every server its claims name. */
    public static void exportLegacy(Args a,
                                    PublicKeyHash pkiKey,
                                    MutablePointers pointers,
                                    DeletableContentAddressedStorage storage,
                                    Crypto crypto) throws Exception {
        Optional<String> path = a.getOptionalArg(ARG_ROUTING_EXPORT_LEGACY_STATE.name);
        if (path.isEmpty())
            return;
        PublicKeyHash pkiOwner = PublicKeyHash.fromString(a.getArg("peergos.identity.hash"));
        Cid writerData = (Cid) pointers.getPointerTarget(pkiOwner, pkiKey, storage).join().updated.get();
        LegacyState pin = new LegacyState(writerData, List.of());
        Map<String, List<UserPublicKeyLink>> chains = LegacyImport.chains(pin, Optional.empty(), pkiOwner, List.of(), storage, crypto);
        LegacyState state = LegacyExport.build(writerData, chains, server -> {
            try {
                return Optional.ofNullable(storage.getIpnsEntry(server).get(30, TimeUnit.SECONDS));
            } catch (Exception e) {
                return Optional.empty();
            }
        });
        byte[] raw = state.serialize();
        Files.write(Paths.get(path.get()), raw);
        keepLegacyState(a, raw, crypto);
        LOG.info("Wrote the PKI's legacy state for " + chains.size() + " users and " + state.servers.size() +
                " server rotations to " + path.get() + ", hash " + LegacyImport.hash(raw, crypto));
    }

    private static ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    public void stop() {
        timers.forEach(ExecutorService::shutdownNow);
        server.stop();
    }
}
