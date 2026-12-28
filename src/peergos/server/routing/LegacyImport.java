package peergos.server.routing;

import peergos.server.corenode.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.resolution.*;
import peergos.shared.routing.*;
import peergos.shared.storage.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.logging.*;
import java.util.stream.*;

/** Imports a pin of the PKI's state as legacy bases (remove-pki §4.1). Legacy records are valid only inside a
 *  pinned state, so they are never gossiped: every node imports the same states, and anything else claiming to be
 *  legacy is not.
 *
 *  Pins roll: each release may ship a later one, which only extends the last. It adds identities and servers the
 *  PKI registered since, and carries a chain the PKI extended, as when an account still on Ed25519 rotated to
 *  SLH-DSA at login. A chain it doesn't extend, and any identity or server whose log has begun, is left as it was.
 *  Chains are found by their first owner, so a pin naming a username under an unrelated first key, which the PKI
 *  never writes, would add it as a new identity: a pin is trusted as the PKI is.
 */
public class LegacyImport {
    private static final Logger LOG = Logging.LOG();
    public static final String META_KEY = "legacy-state";
    /** The PKI root of the pin imported last, so the next reads only the chains that changed since. */
    public static final String ROOT_META_KEY = "legacy-pki-root";

    public static class Result {
        public final int identities, servers, invalid;

        public Result(int identities, int servers, int invalid) {
            this.identities = identities;
            this.servers = servers;
            this.invalid = invalid;
        }
    }

    public static Cid hash(byte[] state, Crypto crypto) {
        return Cid.buildCidV1(Cid.Codec.DagCbor, Multihash.Type.sha2_256, crypto.hasher.sha256(state).join());
    }

    /** Reads the chains in the PKI's champ as of the pinned WriterData that changed since the given earlier pin's,
     *  or all of them without one, from local storage or the given servers, the pki node typically, for blocks this
     *  server's mirror of the PKI lacks.
     */
    public static Map<String, List<UserPublicKeyLink>> chains(LegacyState state,
                                                              Optional<Cid> since,
                                                              PublicKeyHash pkiOwner,
                                                              List<Multihash> sources,
                                                              DeletableContentAddressedStorage storage,
                                                              Crypto crypto) {
        Map<String, List<UserPublicKeyLink>> chains = new HashMap<>();
        Cid ourId = storage.id().join();
        List<Multihash> peers = new ArrayList<>(sources);
        peers.add(ourId);
        IpfsCoreNode.updateAllMappings(peers, pkiOwner, since.map(MaybeMultihash::of).orElse(MaybeMultihash.empty()),
                MaybeMultihash.of(state.pki), ourId, crypto.hasher, storage, chains, new HashMap<>(), new ArrayList<>(), 60, true);
        return chains;
    }

    private static boolean heldByAnother(RoutingReplica replica, PublicKeyHash key, String username) {
        return replica.identity(Subject.identity(key))
                .flatMap(l -> l.legacy)
                .map(l -> ! l.username.equals(username))
                .orElse(false);
    }

    public static Optional<Cid> lastRoot(RoutingReplica replica) {
        return replica.store().getMeta(ROOT_META_KEY).map(Cid::cast);
    }

    /** Imports the state if it is the pinned one and is not the pin imported last. */
    public static Optional<Result> run(byte[] rawState,
                                       Cid pinned,
                                       Map<String, List<UserPublicKeyLink>> chains,
                                       ContentAddressedStorage keys,
                                       RoutingReplica replica,
                                       Crypto crypto) {
        JdbcRoutingStore store = replica.store();
        if (store.getMeta(META_KEY).map(v -> Arrays.equals(v, pinned.toBytes())).orElse(false))
            return Optional.empty();
        if (! hash(rawState, crypto).equals(pinned))
            throw new IllegalStateException("Legacy state does not match the pinned hash " + pinned);
        LegacyState state = LegacyState.fromCbor(CborObject.fromByteArray(rawState));

        List<JdbcRoutingStore.Legacy> entries = new ArrayList<>(), aliasesOnly = new ArrayList<>();
        List<Subject> removed = new ArrayList<>();
        int invalid = 0, kept = 0;
        Map<String, Optional<LegacyIdentity>> validated = new java.util.concurrent.ConcurrentHashMap<>();
        chains.entrySet().parallelStream()
                .forEach(e -> validated.put(e.getKey(), validate(e.getKey(), e.getValue(), keys)));
        // A key in the chains of two usernames: only one could hold it, and the pin can't tell which, so neither
        // takes it. The PKI refuses that now; a key an earlier pin gave one username stays with it.
        Map<PublicKeyHash, Set<String>> heads = new HashMap<>();
        validated.forEach((username, id) -> id.ifPresent(i -> i.owners.forEach(k -> heads.computeIfAbsent(k, x -> new HashSet<>()).add(username))));
        for (String username : chains.keySet().stream().sorted().collect(Collectors.toList())) {
            Optional<LegacyIdentity> identity = validated.get(username);
            if (identity.isEmpty()) {
                invalid++;
                continue;
            }
            LegacyIdentity id = identity.get();
            List<PublicKeyHash> own = id.owners.stream()
                    .filter(k -> heads.get(k).size() == 1 && ! heldByAnother(replica, k, username))
                    .collect(Collectors.toList());
            if (! own.contains(id.identity())) {
                LOG.warning("The current key of " + username + " heads another username's chain too, so it isn't imported");
                invalid++;
                continue;
            }
            if (own.size() < id.owners.size())
                LOG.warning("A key of " + username + " heads another username's chain too, so it doesn't name " + username);
            Subject held = replica.canonical(Subject.identity(own.get(0)));
            SubjectLog log = replica.log(held);
            if (log.exists()) {
                Optional<LegacyIdentity> before = ((IdentityLog) log).legacy;
                if (log.inception().isPresent() || before.get().equals(id)) {
                    kept++;
                    continue;
                }
                if (! extends_(id.owners, before.get().owners)) {
                    LOG.warning("A later pin doesn't extend the chain of " + username + ", so it is kept as it was");
                    kept++;
                    continue;
                }
            }
            Subject named = Subject.identity(id.identity());
            if (! named.equals(held) && log.exists())
                removed.add(held);
            // one that committed as a new identity before the pin included its rotation keeps its log
            if (! named.equals(held) && replica.log(named).inception().isPresent())
                aliasesOnly.add(new JdbcRoutingStore.Legacy(named, null, new ArrayList<>(own)));
            else
                entries.add(new JdbcRoutingStore.Legacy(named, id, new ArrayList<>(own)));
        }
        int identities = entries.size() + aliasesOnly.size();
        for (LegacyServer server : servers(state, crypto)) {
            Subject first = Subject.server(server.first());
            SubjectLog log = replica.log(first);
            if (log.exists()) {
                Optional<LegacyServer> before = ((ServerLog) log).legacy;
                if (log.inception().isPresent() || before.isEmpty() || before.get().peerIds.equals(server.peerIds)
                        || ! extends_(server.peerIds, before.get().peerIds)) {
                    kept++;
                    continue;
                }
            }
            entries.add(new JdbcRoutingStore.Legacy(first, server, server.peerIds));
        }
        store.putLegacy(entries, removed, aliasesOnly, Optional.of(pinned.toBytes()));
        store.setMeta(ROOT_META_KEY, state.pki.toBytes());
        replica.clearCache();
        Result res = new Result(identities, entries.size() + aliasesOnly.size() - identities, invalid);
        LOG.info("Imported legacy state " + pinned + ": " + res.identities + " identities and " + res.servers +
                " server rotations new or extended, " + kept + " kept as they were, " + res.invalid + " invalid chains skipped");
        return Optional.of(res);
    }

    private static <T> boolean extends_(List<T> later, List<T> earlier) {
        return later.size() >= earlier.size() && later.subList(0, earlier.size()).equals(earlier);
    }

    /** The PKI's own rules for a chain: each claim signed by its owner for this username, each owner signing
     *  over the next, and one provider, on the last claim. Owner keys must be inline in their hashes.
     */
    public static Optional<LegacyIdentity> validate(String username, List<UserPublicKeyLink> chain, ContentAddressedStorage keys) {
        try {
            if (chain.isEmpty() || chain.stream().anyMatch(l -> ! l.owner.isIdentity()))
                return Optional.empty();
            if (! UserPublicKeyLink.validChain(chain, username, keys).join())
                return Optional.empty();
            UserPublicKeyLink last = chain.get(chain.size() - 1);
            PublicSigningKey current = PublicSigningKey.fromCbor(CborObject.fromByteArray(last.owner.getHash()));
            List<PublicKeyHash> owners = chain.stream().map(l -> l.owner).collect(Collectors.toList());
            return Optional.of(new LegacyIdentity(username, owners, current, last.claim.storageProviders));
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Invalid legacy chain for " + username + ": " + e.getMessage(), e);
            return Optional.empty();
        }
    }

    /** Follows the pinned rotations into chains of peerids. A record, where kept, must say the same as the pin. A
     *  peerid rotating to two others, or a cycle, is not a chain, and is dropped.
     */
    public static List<LegacyServer> servers(LegacyState state, Crypto crypto) {
        Map<Multihash, Multihash> next = new HashMap<>();
        Set<Multihash> forked = new HashSet<>();
        for (LegacyState.ServerRotation r : state.servers) {
            if (r.record.isPresent() && ! recordAgrees(r, crypto)) {
                LOG.warning("Legacy server rotation from " + r.from + " disagrees with its IPNS record");
                continue;
            }
            if (next.containsKey(r.from) && ! next.get(r.from).equals(r.to))
                forked.add(r.from);
            next.put(r.from, r.to);
        }
        forked.forEach(next::remove);
        Set<Multihash> targets = new HashSet<>(next.values());
        List<LegacyServer> res = new ArrayList<>();
        for (Multihash head : next.keySet().stream()
                .filter(f -> ! targets.contains(f))
                .sorted(Comparator.comparing(m -> new ByteArrayWrapper(m.toBytes())))
                .collect(Collectors.toList())) {
            List<Multihash> chain = new ArrayList<>();
            Set<Multihash> seen = new HashSet<>();
            for (Multihash at = head; at != null && seen.add(at); at = next.get(at))
                chain.add(at);
            res.add(new LegacyServer(chain));
        }
        return res;
    }

    private static boolean recordAgrees(LegacyState.ServerRotation r, Crypto crypto) {
        try {
            ResolutionRecord value = r.from.isIdentity() ?
                    r.record.get().getValue(r.from, crypto).join() :
                    r.record.get().getValue();
            return value.moved && value.host.map(h -> h.bareMultihash().equals(r.to)).orElse(false);
        } catch (Exception e) {
            return false;
        }
    }
}
