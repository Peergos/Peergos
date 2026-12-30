package peergos.server.tests;

import peergos.server.storage.BlockMetadata;
import peergos.server.storage.BlockMetadataStore;
import peergos.server.storage.BlockVersion;
import peergos.shared.crypto.hash.PublicKeyHash;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.util.Pair;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

class RequestCountingBlockMetadataStore implements BlockMetadataStore {
    private final BlockMetadataStore target;
    private final AtomicLong count = new AtomicLong(0);

    public RequestCountingBlockMetadataStore(BlockMetadataStore target) {
        this.target = target;
    }

    public long getRequestCount() {
        return count.get();
    }

    public void resetRequestCount() {
        count.set(0);
    }

    @Override
    public boolean isEmpty() {
        return target.isEmpty();
    }

    @Override
    public Map<Cid, BlockMetadata> getAll(PublicKeyHash owner, List<Cid> blocks) {
        count.incrementAndGet();
        return target.getAll(owner, blocks);
    }

    @Override
    public void setVersion(PublicKeyHash owner, Cid block, String version) {
        target.setVersion(owner, block, version);
    }

    @Override
    public void put(PublicKeyHash owner, Cid block, String version, BlockMetadata meta) {
        target.put(owner, block, version, meta);
    }

    @Override
    public long remove(PublicKeyHash owner, List<Cid> blocks) {
        return target.remove(owner, blocks);
    }

    @Override
    public boolean needsBlockstoreListing(PublicKeyHash owner) {
        return target.needsBlockstoreListing(owner);
    }

    @Override
    public void blockstoreListed(PublicKeyHash owner) {
        target.blockstoreListed(owner);
    }

    @Override
    public long size(PublicKeyHash owner) {
        return target.size(owner);
    }

    @Override
    public void applyToAll(Consumer<Cid> consumer) {
        target.applyToAll(consumer);
    }

    @Override
    public void applyToAllSizes(BiConsumer<Cid, Long> action) {
        target.applyToAllSizes(action);
    }

    @Override
    public Stream<BlockVersion> list(PublicKeyHash owner) {
        return target.list(owner);
    }

    @Override
    public void listCbor(PublicKeyHash owner, Consumer<List<BlockVersion>> res) {
        target.listCbor(owner, res);
    }

    @Override
    public void compact() {
        target.compact();
    }
}
