package peergos.server.corenode;

import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.hamt.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.*;
import java.util.function.*;
import java.util.logging.*;
import java.util.stream.*;

/** Answers pki lookups from the pki's champ without mirroring it: the root is fetched at most once per refresh
 *  period, and a lookup fetches only the blocks on its path that aren't already stored locally.
 */
public class LazyPki {
    private static final Logger LOG = Logging.LOG();
    private static final long MISSING_KEY_RETRY_MILLIS = 30_000;
    private static final int CACHE_SIZE = 10_000;

    private record View(MaybeMultihash tree, long at) {}

    private final PublicKeyHash pkiOwner;
    private final Supplier<MaybeMultihash> fetchTree;
    private final ContentAddressedStorage pkiBlocks, keys;
    private final CoreNode pki;
    private final Function<PublicKeyHash, Optional<String>> localOwner;
    private final Hasher hasher;
    private final long refreshMillis;

    private volatile View view;
    private volatile boolean stale;
    private final ReentrantLock refreshing = new ReentrantLock();
    // each answer is valid for the tree it was read from
    private final LRUCache<String, Pair<MaybeMultihash, List<UserPublicKeyLink>>> chains = new LRUCache<>(CACHE_SIZE);
    private final LRUCache<PublicKeyHash, Pair<MaybeMultihash, String>> usernames = new LRUCache<>(CACHE_SIZE);
    private final LRUCache<PublicKeyHash, Long> missing = new LRUCache<>(CACHE_SIZE);

    /**
     * @param fetchTree reads the current root of the pki's champ from the pki
     * @param pkiBlocks gets blocks from local storage, or else from the pki, storing them
     * @param keys verifies the claims in a changed chain
     * @param localOwner the username of a key of a user of this server
     */
    public LazyPki(PublicKeyHash pkiOwner,
                   Supplier<MaybeMultihash> fetchTree,
                   ContentAddressedStorage pkiBlocks,
                   ContentAddressedStorage keys,
                   CoreNode pki,
                   Function<PublicKeyHash, Optional<String>> localOwner,
                   Hasher hasher,
                   long refreshMillis) {
        this.pkiOwner = pkiOwner;
        this.fetchTree = fetchTree;
        this.pkiBlocks = pkiBlocks;
        this.keys = keys;
        this.pki = pki;
        this.localOwner = localOwner;
        this.hasher = hasher;
        this.refreshMillis = refreshMillis;
    }

    /** The pki has changed through us, so read its root again at the next lookup */
    public void markStale() {
        stale = true;
    }

    private MaybeMultihash tree() {
        View v = view;
        if (isCurrent(v))
            return v.tree;
        refreshing.lock();
        try {
            v = view;
            if (isCurrent(v))
                return v.tree;
            // before the read, so a change made during it isn't missed
            stale = false;
            try {
                MaybeMultihash tree = fetchTree.get();
                view = new View(tree, System.currentTimeMillis());
                return tree;
            } catch (RuntimeException e) {
                if (v == null)
                    throw e;
                LOG.log(Level.WARNING, "Couldn't read the pki root, using the last one: " + e.getMessage(), e);
                // don't retry on every lookup while the pki is unreachable
                view = new View(v.tree, System.currentTimeMillis());
                return v.tree;
            }
        } finally {
            refreshing.unlock();
        }
    }

    private boolean isCurrent(View v) {
        return v != null && ! stale && System.currentTimeMillis() - v.at < refreshMillis;
    }

    public List<UserPublicKeyLink> getChain(String username) {
        return chainAt(tree(), username);
    }

    /** As of the last root read, for following the peergos identity while reading a new root */
    public List<UserPublicKeyLink> getChainWithoutRefresh(String username) {
        View v = view;
        return v == null ? Collections.emptyList() : chainAt(v.tree, username);
    }

    private List<UserPublicKeyLink> chainAt(MaybeMultihash tree, String username) {
        Pair<MaybeMultihash, List<UserPublicKeyLink>> cached;
        synchronized (chains) {
            cached = chains.get(username);
        }
        if (cached != null && cached.left.equals(tree))
            return cached.right;
        List<UserPublicKeyLink> read = readChain(tree, username);
        if (cached != null && ! cached.right.isEmpty() && ! read.equals(cached.right)) {
            try {
                UserPublicKeyLink.merge(username, cached.right, read, keys).orTimeout(30, TimeUnit.SECONDS).join();
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Ignoring invalid change to the chain of " + username + ": " + e.getMessage(), e);
                read = cached.right;
            }
        }
        synchronized (chains) {
            chains.put(username, new Pair<>(tree, read));
        }
        return read;
    }

    private List<UserPublicKeyLink> readChain(MaybeMultihash tree, String username) {
        if (! tree.isPresent())
            return Collections.emptyList();
        ChampWrapper<CborObject.CborMerkleLink> champ = ChampWrapper.create(pkiOwner, (Cid) tree.get(), Optional.empty(),
                IpfsCoreNode::keyHash, pkiBlocks, hasher, c -> (CborObject.CborMerkleLink) c)
                .orTimeout(30, TimeUnit.SECONDS).join();
        Optional<CborObject.CborMerkleLink> link = champ.get(username.getBytes()).orTimeout(30, TimeUnit.SECONDS).join();
        if (link.isEmpty())
            return Collections.emptyList();
        CborObject chain = pkiBlocks.get(pkiOwner, (Cid) link.get().target, Optional.empty())
                .orTimeout(30, TimeUnit.SECONDS).join()
                .orElseThrow(() -> new IllegalStateException("Couldn't retrieve the claim chain of " + username));
        return ((CborObject.CborList) chain).value.stream()
                .map(UserPublicKeyLink::fromCbor)
                .collect(Collectors.toList());
    }

    private static boolean names(List<UserPublicKeyLink> chain, PublicKeyHash key) {
        return chain.stream().anyMatch(link -> link.owner.equals(key));
    }

    private void remember(PublicKeyHash key, MaybeMultihash tree, String username) {
        synchronized (usernames) {
            usernames.put(key, new Pair<>(tree, username));
        }
    }

    public String getUsername(PublicKeyHash key) {
        MaybeMultihash tree = tree();
        Pair<MaybeMultihash, String> cached;
        synchronized (usernames) {
            cached = usernames.get(key);
        }
        if (cached != null) {
            if (cached.left.equals(tree) || names(chainAt(tree, cached.right), key)) {
                remember(key, tree, cached.right);
                return cached.right;
            }
            synchronized (usernames) {
                usernames.remove(key);
            }
        }
        Optional<String> local = localOwner.apply(key);
        if (local.isPresent() && names(chainAt(tree, local.get()), key)) {
            remember(key, tree, local.get());
            return local.get();
        }

        long now = System.currentTimeMillis();
        synchronized (missing) {
            Long missedAt = missing.get(key);
            if (missedAt != null && now - missedAt < MISSING_KEY_RETRY_MILLIS)
                throw new IllegalStateException("Unknown identity key: " + key);
        }
        try {
            String claimed = pki.getUsername(key).orTimeout(30, TimeUnit.SECONDS).join();
            if (names(chainAt(tree, claimed), key)) {
                remember(key, tree, claimed);
                return claimed;
            }
            // the pki can be ahead of the root we last read; this is checked against the tree after its next read
            if (names(pki.getChain(claimed).orTimeout(30, TimeUnit.SECONDS).join(), key)) {
                remember(key, tree, claimed);
                return claimed;
            }
        } catch (Exception e) {
            LOG.log(Level.FINE, "Couldn't look up key " + key + ": " + e.getMessage(), e);
        }
        synchronized (missing) {
            missing.put(key, now);
        }
        throw new IllegalStateException("Unknown identity key: " + key);
    }

    /** The users looked up since this server started */
    public List<String> getCachedUsernames() {
        synchronized (chains) {
            return chains.entrySet().stream()
                    .filter(e -> ! e.getValue().right.isEmpty())
                    .map(Map.Entry::getKey)
                    .collect(Collectors.toList());
        }
    }
}
