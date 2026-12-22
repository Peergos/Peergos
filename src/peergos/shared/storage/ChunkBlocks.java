package peergos.shared.storage;

import peergos.shared.cbor.*;

import java.util.*;
import java.util.stream.*;

/** Where a local server has got to with a chunk's blocks: how many bytes have arrived, and all the blocks once they have */
public class ChunkBlocks implements Cborable {
    public final long bytesDone;
    public final List<byte[]> blocks;

    public ChunkBlocks(long bytesDone, List<byte[]> blocks) {
        this.bytesDone = bytesDone;
        this.blocks = blocks;
    }

    @Override
    public CborObject toCbor() {
        SortedMap<String, Cborable> state = new TreeMap<>();
        state.put("b", new CborObject.CborList(blocks.stream()
                .map(CborObject.CborByteArray::new)
                .collect(Collectors.toList())));
        state.put("d", new CborObject.CborLong(bytesDone));
        return CborObject.CborMap.build(state);
    }

    public static ChunkBlocks fromCbor(CborObject cbor) {
        if (! (cbor instanceof CborObject.CborMap))
            throw new IllegalStateException("Invalid cbor for ChunkBlocks!");
        CborObject.CborMap m = (CborObject.CborMap) cbor;
        return new ChunkBlocks(m.getLong("d"), m.getList("b", c -> ((CborObject.CborByteArray) c).value));
    }
}
