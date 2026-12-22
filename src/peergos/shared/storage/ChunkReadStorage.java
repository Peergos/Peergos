package peergos.shared.storage;

import peergos.shared.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.storage.auth.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

/** Reads a chunk from the local app's server in one request rather than one per fragment. A browser only makes 6
 *  requests at once, so a request per fragment limits what the local server can be fetching from the remote one. */
public class ChunkReadStorage extends DelegatingStorage {
    private final ContentAddressedStorage target;

    public ChunkReadStorage(ContentAddressedStorage target) {
        super(target);
        this.target = target;
    }

    @Override
    public ContentAddressedStorage directToOrigin() {
        return target.directToOrigin();
    }

    @Override
    public CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash owner,
                                                                       List<Cid> hashes,
                                                                       List<BatWithId> bats,
                                                                       Hasher h,
                                                                       ProgressConsumer<Long> monitor,
                                                                       double spaceIncreaseFactor) {
        boolean inOneRequest = ! hashes.isEmpty() && hashes.size() <= MAX_BLOCK_AUTHS
                && hashes.stream().allMatch(c -> c.isRaw() && ! c.isIdentity())
                && (bats.isEmpty() || bats.size() == hashes.size());
        if (! inOneRequest)
            return NetworkAccess.downloadFragments(owner, hashes, bats, target, h, monitor, spaceIncreaseFactor);
        List<BlockMirrorCap> caps = IntStream.range(0, hashes.size())
                .mapToObj(i -> new BlockMirrorCap(hashes.get(i), bats.isEmpty() ? Optional.empty() : Optional.of(bats.get(i))))
                .collect(Collectors.toList());
        return Futures.asyncExceptionally(
                () -> readChunk(owner, caps, 0, monitor, spaceIncreaseFactor)
                        .thenApply(blocks -> IntStream.range(0, hashes.size())
                                .mapToObj(i -> new FragmentWithHash(new Fragment(blocks.get(i)), Optional.of(hashes.get(i))))
                                .collect(Collectors.toList())),
                t -> Exceptions.getRootCause(t) instanceof MajorRateLimitException ?
                        Futures.errored(t) :
                        NetworkAccess.downloadFragments(owner, hashes, bats, target, h, x -> {}, spaceIncreaseFactor));
    }

    private CompletableFuture<List<byte[]>> readChunk(PublicKeyHash owner,
                                                      List<BlockMirrorCap> caps,
                                                      long alreadyDone,
                                                      ProgressConsumer<Long> monitor,
                                                      double spaceIncreaseFactor) {
        return target.readChunkBlocks(owner, caps).thenCompose(res -> {
            if (res.bytesDone > alreadyDone)
                monitor.accept((long) ((res.bytesDone - alreadyDone) / spaceIncreaseFactor));
            if (res.blocks.size() == caps.size())
                return Futures.of(res.blocks);
            return readChunk(owner, caps, Math.max(alreadyDone, res.bytesDone), monitor, spaceIncreaseFactor);
        });
    }
}
