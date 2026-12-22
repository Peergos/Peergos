package peergos.shared.mutable;

import peergos.shared.crypto.asymmetric.SigningDomain;

import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.storage.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

public class BufferedPointers implements MutablePointers {

    public static class WriterUpdate {
        public final PublicKeyHash writer;
        public final MaybeMultihash prevHash;
        public final MaybeMultihash currentHash;
        public final Optional<Long> currentSequence;

        public WriterUpdate(PublicKeyHash writer, MaybeMultihash prevHash, MaybeMultihash currentHash, Optional<Long> currentSequence) {
            this.writer = writer;
            this.prevHash = prevHash;
            this.currentHash = currentHash;
            this.currentSequence = currentSequence;
        }

        @Override
        public String toString() {
            return writer + ":" + prevHash + " => " + currentSequence + currentHash;
        }
    }

    private final MutablePointers target;
    // during signup nothing is ever committed to the target, so the buffer is the only source of truth
    private final boolean commitsToTarget;
    private final Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> writers = new HashMap<>();
    private final Map<PublicKeyHash, PublicKeyHash> owners = new HashMap<>();
    private final Map<PublicKeyHash, WriterUpdate> latest = new HashMap<>();
    private final Map<PublicKeyHash, WriterUpdate> lastCommits = new LRUCache<>(20);
    private final List<WriterUpdate> writerUpdates = new ArrayList<>();
    /** Updates a commit has taken, which later writes must chain from rather than merge into */
    private final List<WriterUpdate> sealed = new ArrayList<>();
    private final Set<MaybeMultihash> mergedTargets = new HashSet();

    public BufferedPointers(MutablePointers target) {
        this(target, true);
    }

    public BufferedPointers(MutablePointers target, boolean commitsToTarget) {
        if (target instanceof BufferedPointers)
            throw new IllegalStateException("Nested BufferedPointers!");
        this.target = target;
        this.commitsToTarget = commitsToTarget;
    }

    @Override
    public MutablePointers committed() {
        return commitsToTarget ? target : this;
    }

    public boolean isBufferedWrite(PublicKeyHash writer, MaybeMultihash target) {
        WriterUpdate latestWrite = latest.get(writer);
        if (latestWrite == null)
            return false;
        if (mergedTargets.contains(target))
            return true;
        return latestWrite.currentHash.equals(target);
    }

    public Optional<Pair<Optional<Cid>, Optional<Long>>> getCommittedPointerTarget(PublicKeyHash writer) {
        synchronized (writerUpdates) {
            Optional<Pair<Optional<Cid>, Optional<Long>>> buffered = writerUpdates.stream()
                    .filter(u -> u.writer.equals(writer))
                    .findFirst()
                    .map(m -> new Pair<>(m.prevHash.toOptional().map(h -> (Cid) h),
                            m.currentSequence.map(x -> x - 1)));
            if (buffered.isPresent())
                return buffered;
            return Optional.ofNullable(lastCommits.get(writer))
                    .map(w -> new Pair<>(w.currentHash.toOptional().map(h -> (Cid) h),
                            w.currentSequence));
        }
    }

    public List<WriterUpdate> getUpdates() {
        synchronized (writerUpdates) {
            return new ArrayList<>(writerUpdates);
        }
    }

    public List<WriterUpdate> getUpdates(Set<PublicKeyHash> forWriters) {
        synchronized (writerUpdates) {
            return writerUpdates.stream()
                    .filter(u -> forWriters.contains(u.writer))
                    .collect(Collectors.toList());
        }
    }

    /** These writers' updates that no commit has taken yet */
    public List<WriterUpdate> getUnsealedUpdates(Set<PublicKeyHash> forWriters) {
        synchronized (writerUpdates) {
            return writerUpdates.stream()
                    .filter(u -> forWriters.contains(u.writer) && ! isSealed(u))
                    .collect(Collectors.toList());
        }
    }

    public Set<PublicKeyHash> getWriters() {
        synchronized (writerUpdates) {
            return writerUpdates.stream()
                    .map(u -> u.writer)
                    .collect(Collectors.toSet());
        }
    }

    private boolean isSealed(WriterUpdate u) {
        return sealed.stream().anyMatch(s -> s == u);
    }

    /** Take these writers' updates for a commit, so writes made while it is in flight start new updates after them */
    public List<WriterUpdate> seal(Set<PublicKeyHash> forWriters) {
        synchronized (writerUpdates) {
            List<WriterUpdate> res = writerUpdates.stream()
                    .filter(u -> forWriters.contains(u.writer) && ! isSealed(u))
                    .collect(Collectors.toList());
            sealed.addAll(res);
            return res;
        }
    }

    /** Drop the updates a commit took, keeping any made while it was in flight */
    public void removeCommitted(List<WriterUpdate> committed) {
        synchronized (writerUpdates) {
            writerUpdates.removeIf(u -> committed.stream().anyMatch(c -> c == u));
            sealed.removeIf(u -> committed.stream().anyMatch(c -> c == u));
            Set<PublicKeyHash> remaining = writerUpdates.stream().map(u -> u.writer).collect(Collectors.toSet());
            for (WriterUpdate c : committed) {
                if (remaining.contains(c.writer))
                    continue;
                latest.remove(c.writer);
                writers.remove(c.writer);
                owners.remove(c.writer);
            }
        }
    }

    /** Drop whatever is buffered for these writers, leaving other writers' buffered updates in place. */
    public void remove(Set<PublicKeyHash> toRemove) {
        synchronized (writerUpdates) {
            sealed.removeIf(u -> toRemove.contains(u.writer));
            writerUpdates.removeIf(u -> toRemove.contains(u.writer));
            for (PublicKeyHash writer : toRemove) {
                latest.remove(writer);
                writers.remove(writer);
                owners.remove(writer);
            }
        }
    }

    public Map<PublicKeyHash, SigningPrivateKeyAndPublicHash> getSigners() {
        return new HashMap<>(writers);
    }

    public Optional<PublicKeyHash> getOwner(PublicKeyHash writer) {
        return Optional.ofNullable(owners.get(writer));
    }

    public PointerUpdate addWrite(PublicKeyHash owner,
                                  SigningPrivateKeyAndPublicHash w,
                                  MaybeMultihash newHash,
                                  MaybeMultihash prevHash,
                                  Optional<Long> prevSequence) {
        synchronized (writerUpdates) {
            if (Objects.equals(prevHash, newHash) &&
                    (writerUpdates.isEmpty() || !writerUpdates.get(writerUpdates.size() - 1).currentHash.equals(newHash)))
                throw new IllegalStateException("Noop pointer update!");
            PublicKeyHash writer = w.publicKeyHash;
            writers.put(writer, w);
            owners.put(writer, owner);
            if (writerUpdates.isEmpty()) {
                writerUpdates.add(new WriterUpdate(writer, prevHash, newHash, PointerUpdate.increment(prevSequence)));
            } else {
                WriterUpdate last = writerUpdates.get(writerUpdates.size() - 1);
                if (last.writer.equals(writer) && ! isSealed(last)) {
                    mergedTargets.add(last.currentHash);
                    writerUpdates.set(writerUpdates.size() - 1, new WriterUpdate(writer, last.prevHash, newHash, last.currentSequence));
                } else {
                    // This is only valid because of atomic multi-writer commits with setPointers
                    int existingIdx = -1;
                    for (int i = writerUpdates.size() - 2; i >= 0; i--) {
                        if (writerUpdates.get(i).writer.equals(writer) && ! isSealed(writerUpdates.get(i))) {
                            existingIdx = i;
                            break;
                        }
                    }
                    if (existingIdx >= 0) {
                        WriterUpdate existing = writerUpdates.get(existingIdx);
                        mergedTargets.add(existing.currentHash);
                        writerUpdates.set(existingIdx, new WriterUpdate(writer, existing.prevHash, newHash, existing.currentSequence));
                    } else {
                        writerUpdates.add(new WriterUpdate(writer, prevHash, newHash, PointerUpdate.increment(prevSequence)));
                    }
                }
            }
            WriterUpdate result = writerUpdates.stream()
                    .filter(u -> u.writer.equals(writer) && ! isSealed(u))
                    .findFirst()
                    .get();
            latest.put(w.publicKeyHash, result);
            return new PointerUpdate(result.prevHash, result.currentHash, result.currentSequence);
        }
    }

    public boolean isEmpty() {
        synchronized (writerUpdates) {
            return writerUpdates.isEmpty();
        }
    }

    @Override
    public CompletableFuture<PointerUpdate> getPointerTarget(PublicKeyHash owner, PublicKeyHash writer, ContentAddressedStorage ipfs) {
        WriterUpdate cached = latest.get(writer);
        if (cached != null) {
            return Futures.of(new PointerUpdate(cached.prevHash, cached.currentHash, cached.currentSequence));
        }
        return target.getPointerTarget(owner, writer, ipfs);
    }

    @Override
    public CompletableFuture<Optional<byte[]>> getPointer(PublicKeyHash owner, PublicKeyHash writer) {
        throw new IllegalStateException("Shouldn't get here!");
    }

    @Override
    public CompletableFuture<Boolean> setPointer(PublicKeyHash owner, SigningPrivateKeyAndPublicHash writer, PointerUpdate casUpdate) {
        addWrite(owner, writer, casUpdate.updated, casUpdate.original, casUpdate.sequence);
        return Futures.of(true);
    }

    @Override
    public CompletableFuture<Boolean> setPointer(PublicKeyHash owner, PublicKeyHash writer, byte[] writerSignedBtreeRootHash) {
        throw new IllegalStateException("Shouldn't get here!");
    }

    @Override
    public CompletableFuture<Boolean> setPointers(PublicKeyHash owner, List<SignedPointerUpdate> updates) {
        throw new IllegalStateException("Shouldn't get here!");
    }

    public List<Cid> getRoots() {
        synchronized (writerUpdates) {
            return writerUpdates.stream()
                    .flatMap(u -> u.currentHash.toOptional().stream())
                    .map(c -> (Cid) c)
                    .collect(Collectors.toList());
        }
    }

    public CompletableFuture<Boolean> commit(PublicKeyHash owner,
                                             SigningPrivateKeyAndPublicHash signer,
                                             PointerUpdate casUpdate) {
        return signer.secret.signMessage(casUpdate.serialize(), SigningDomain.POINTER)
                .thenCompose(signed -> target.setPointer(owner, signer.publicKeyHash, signed))
                .thenApply(b -> {
                    if (b)
                        lastCommits.put(signer.publicKeyHash, new WriterUpdate(signer.publicKeyHash, casUpdate.original, casUpdate.updated, casUpdate.sequence));
                    return b;
                });
    }

    @Override
    public MutablePointers clearCache() {
        return new BufferedPointers(target.clearCache(), commitsToTarget);
    }

    public void recordCommitted(List<WriterUpdate> updates) {
        updates.forEach(u -> lastCommits.put(u.writer, u));
    }

    public void clear() {
        writers.clear();
        owners.clear();
        mergedTargets.clear();
        synchronized (writerUpdates) {
            writerUpdates.clear();
            sealed.clear();
        }
        latest.clear();
    }
}
