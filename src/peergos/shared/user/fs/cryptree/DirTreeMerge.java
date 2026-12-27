package peergos.shared.user.fs.cryptree;

import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.random.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.hamt.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

/** Merges a commit the server rejected, because a commit from elsewhere landed first, when the only chunks both
 *  changed are nodes of directory trees, and no child name was changed by both. Each such directory is compared by
 *  name, between the version both started from and each side's, and our changes of names are made again on the
 *  server's version.
 */
public class DirTreeMerge {

    private static final class Edit {
        final WritableAbsoluteCapability dir;
        final SafeRandom random;

        Edit(WritableAbsoluteCapability dir, SafeRandom random) {
            this.dir = dir;
            this.random = random;
        }
    }

    private static final Map<Pair<PublicKeyHash, ByteArrayWrapper>, Edit> edits = new LRUCache<>(100_000);

    /** Note that the chunk at mapKey in writer's champ is a node of the directory tree at dir. */
    static synchronized void record(PublicKeyHash writer, byte[] mapKey, WritableAbsoluteCapability dir, SafeRandom random) {
        edits.put(new Pair<>(writer, new ByteArrayWrapper(mapKey)), new Edit(dir, random));
    }

    private static synchronized Optional<Edit> lookup(PublicKeyHash writer, ByteArrayWrapper mapKey) {
        return Optional.ofNullable(edits.get(new Pair<>(writer, mapKey)));
    }

    private static final class Change {
        final Optional<CborObject.CborMerkleLink> before, after;

        Change(Optional<CborObject.CborMerkleLink> before, Optional<CborObject.CborMerkleLink> after) {
            this.before = before;
            this.after = after;
        }
    }

    private static final class DirDelta {
        final Edit edit;
        final Set<ByteArrayWrapper> nodeKeys;
        final Map<String, Optional<NamedRelativeCapability>> ours;

        DirDelta(Edit edit, Set<ByteArrayWrapper> nodeKeys, Map<String, Optional<NamedRelativeCapability>> ours) {
            this.edit = edit;
            this.nodeKeys = nodeKeys;
            this.ours = ours;
        }
    }

    /** The writer data with both our changes since original and remote's, or a ChampUtil.ConcurrentModification. */
    public static CompletableFuture<WriterData> merge(PublicKeyHash owner,
                                                      SigningPrivateKeyAndPublicHash writer,
                                                      CommittedWriterData original,
                                                      CommittedWriterData ours,
                                                      CommittedWriterData remote,
                                                      TransactionId tid,
                                                      NetworkAccess network) {
        Map<ByteArrayWrapper, Change> ourChanges = new HashMap<>();
        Map<ByteArrayWrapper, Change> remoteChanges = new HashMap<>();
        return diff(owner, original, ours, ourChanges, network)
                .thenCompose(x -> diff(owner, original, remote, remoteChanges, network))
                .thenCompose(x -> {
                    Map<ByteArrayWrapper, Edit> dirs = new LinkedHashMap<>();
                    for (Map.Entry<ByteArrayWrapper, Change> e : ourChanges.entrySet()) {
                        Change theirs = remoteChanges.get(e.getKey());
                        if (theirs == null || theirs.after.equals(e.getValue().after))
                            continue;
                        Edit edit = lookup(writer.publicKeyHash, e.getKey())
                                .orElseThrow(ChampUtil.ConcurrentModification::new);
                        dirs.putIfAbsent(new ByteArrayWrapper(edit.dir.getMapKey()), edit);
                    }
                    return Futures.combineAllInOrder(dirs.values().stream()
                            .map(edit -> delta(edit, writer, original, ours, remote, ourChanges, remoteChanges, network))
                            .collect(Collectors.toList()));
                }).thenCompose(deltas -> {
                    Set<ByteArrayWrapper> dirKeys = deltas.stream()
                            .flatMap(d -> d.nodeKeys.stream())
                            .collect(Collectors.toSet());
                    CompletableFuture<WriterData> res = Futures.of(remote.props.get());
                    for (Map.Entry<ByteArrayWrapper, Change> e : ourChanges.entrySet()) {
                        if (dirKeys.contains(e.getKey()))
                            continue;
                        Change ourChange = e.getValue();
                        Change theirs = remoteChanges.get(e.getKey());
                        if (theirs != null) {
                            if (! theirs.after.equals(ourChange.after))
                                throw new ChampUtil.ConcurrentModification();
                            continue;
                        }
                        byte[] mapKey = e.getKey().data;
                        MaybeMultihash existing = hash(ourChange.before);
                        res = res.thenCompose(wd -> ourChange.after.isPresent() ?
                                network.tree.put(wd, owner, writer, mapKey, existing, ourChange.after.get().target, tid) :
                                network.tree.remove(wd, owner, writer, mapKey, existing, tid));
                    }
                    for (DirDelta d : deltas)
                        if (! d.ours.isEmpty())
                            res = res.thenCompose(wd -> apply(d, wd, owner, writer, remote.sequence, tid, network));
                    return res;
                });
    }

    private static MaybeMultihash hash(Optional<CborObject.CborMerkleLink> link) {
        return link.map(l -> MaybeMultihash.of(l.target)).orElse(MaybeMultihash.empty());
    }

    private static CompletableFuture<Boolean> diff(PublicKeyHash owner,
                                                   CommittedWriterData from,
                                                   CommittedWriterData to,
                                                   Map<ByteArrayWrapper, Change> res,
                                                   NetworkAccess network) {
        return ChampUtil.<CborObject.CborMerkleLink>applyToDiff(owner,
                MaybeMultihash.of(from.props.get().tree.get()),
                MaybeMultihash.of(to.props.get().tree.get()),
                0, k -> Futures.of(k.data), Collections.emptyList(), Collections.emptyList(),
                t -> res.put(t.left, new Change(t.middle, t.right)),
                ChampWrapper.BIT_WIDTH, network.dhtClient, c -> (CborObject.CborMerkleLink) c);
    }

    private static CompletableFuture<DirTree> load(WritableAbsoluteCapability dir, Snapshot version, NetworkAccess network) {
        return DirTree.current(dir, version, network)
                .thenCompose(root -> {
                    if (! root.isDirTree(dir.rBaseKey))
                        throw new ChampUtil.ConcurrentModification();
                    return DirTree.load(root, dir, version, network);
                });
    }

    private static boolean same(Cborable a, Cborable b) {
        return Arrays.equals(a.serialize(), b.serialize());
    }

    private static boolean same(Optional<NamedRelativeCapability> a, Optional<NamedRelativeCapability> b) {
        return a.isPresent() == b.isPresent() && (a.isEmpty() || same(a.get(), b.get()));
    }

    /** Each name whose link changed from before to after, with its new link, if any. */
    private static Map<String, Optional<NamedRelativeCapability>> changes(Map<String, NamedRelativeCapability> before,
                                                                          Map<String, NamedRelativeCapability> after) {
        Map<String, Optional<NamedRelativeCapability>> res = new HashMap<>();
        Set<String> names = new HashSet<>(before.keySet());
        names.addAll(after.keySet());
        for (String name : names) {
            Optional<NamedRelativeCapability> b = Optional.ofNullable(before.get(name));
            Optional<NamedRelativeCapability> a = Optional.ofNullable(after.get(name));
            if (! same(b, a))
                res.put(name, a);
        }
        return res;
    }

    /** Our changes to the children of a directory, which mustn't include any of remote's. A child that moved between
     *  nodes was in a node each side changed both before and after, so comparing the changed nodes finds every change.
     */
    private static CompletableFuture<DirDelta> delta(Edit edit,
                                                     SigningPrivateKeyAndPublicHash writer,
                                                     CommittedWriterData original,
                                                     CommittedWriterData ours,
                                                     CommittedWriterData remote,
                                                     Map<ByteArrayWrapper, Change> ourChanges,
                                                     Map<ByteArrayWrapper, Change> remoteChanges,
                                                     NetworkAccess network) {
        WritableAbsoluteCapability dir = edit.dir;
        return load(dir, new Snapshot(writer.publicKeyHash, original), network)
                .thenCompose(o -> load(dir, new Snapshot(writer.publicKeyHash, ours), network)
                        .thenCompose(u -> load(dir, new Snapshot(writer.publicKeyHash, remote), network)
                                .thenCompose(r -> {
                                    CryptreeNode oRoot = o.rootNode(), uRoot = u.rootNode(), rRoot = r.rootNode();
                                    if (! same(oRoot.getBaseBlock(dir.rBaseKey), uRoot.getBaseBlock(dir.rBaseKey))
                                            || ! same(oRoot.getBaseBlock(dir.rBaseKey), rRoot.getBaseBlock(dir.rBaseKey)))
                                        throw new ChampUtil.ConcurrentModification();
                                    SymmetricKey parentKey = oRoot.getParentKey(dir.rBaseKey);
                                    // only the children are merged, so the rest of the first chunk is remote's
                                    if (! same(oRoot.getParentBlock(parentKey), uRoot.getParentBlock(parentKey))
                                            && ! same(uRoot.getParentBlock(parentKey), rRoot.getParentBlock(parentKey)))
                                        throw new ChampUtil.ConcurrentModification();
                                    int upTo = Math.max(o.allocated(), Math.max(u.allocated(), r.allocated()));
                                    return DirTree.nodeKeys(dir, o.secret(), upTo, network.hasher)
                                            .thenCompose(nodeKeys -> {
                                                List<Integer> ourIds = idsIn(nodeKeys, ourChanges);
                                                List<Integer> remoteIds = idsIn(nodeKeys, remoteChanges);
                                                return o.entriesIn(ourIds)
                                                        .thenCompose(oa -> u.entriesIn(ourIds)
                                                                .thenCompose(ua -> o.entriesIn(remoteIds)
                                                                        .thenCompose(ob -> r.entriesIn(remoteIds)
                                                                                .thenApply(rb -> {
                                                                                    Map<String, Optional<NamedRelativeCapability>> mine = changes(oa, ua);
                                                                                    Map<String, Optional<NamedRelativeCapability>> theirs = changes(ob, rb);
                                                                                    for (Map.Entry<String, Optional<NamedRelativeCapability>> t : theirs.entrySet()) {
                                                                                        Optional<NamedRelativeCapability> m = mine.get(t.getKey());
                                                                                        if (m == null)
                                                                                            continue;
                                                                                        if (! same(m, t.getValue()))
                                                                                            throw new ChampUtil.ConcurrentModification();
                                                                                        mine.remove(t.getKey());
                                                                                    }
                                                                                    return new DirDelta(edit, nodeKeys.keySet(), mine);
                                                                                }))));
                                            });
                                })));
    }

    private static List<Integer> idsIn(Map<ByteArrayWrapper, Integer> nodeKeys, Map<ByteArrayWrapper, Change> changes) {
        return nodeKeys.entrySet().stream()
                .filter(e -> changes.containsKey(e.getKey()))
                .map(Map.Entry::getValue)
                .collect(Collectors.toList());
    }

    private static CompletableFuture<WriterData> apply(DirDelta d,
                                                       WriterData wd,
                                                       PublicKeyHash owner,
                                                       SigningPrivateKeyAndPublicHash writer,
                                                       Optional<Long> sequence,
                                                       TransactionId tid,
                                                       NetworkAccess network) {
        Committer local = (o, w, updated, e, t) -> network.dhtClient.put(o, w, updated.get().serialize(), network.hasher, t)
                .thenApply(h -> new Snapshot(w.publicKeyHash, new CommittedWriterData(MaybeMultihash.of(h), updated, e.sequence)));
        return network.dhtClient.put(owner, writer, wd.serialize(), network.hasher, tid)
                .thenCompose(h -> {
                    Snapshot base = new Snapshot(writer.publicKeyHash, new CommittedWriterData(MaybeMultihash.of(h), wd, sequence));
                    return load(d.edit.dir, base, network)
                            .thenCompose(t -> t.apply(base, local, d.ours, d.edit.dir, writer, d.edit.random, network.hasher));
                })
                .thenApply(s -> s.get(writer.publicKeyHash).props.get());
    }
}
