package peergos.server.storage;

import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;

import java.util.*;

public interface TransactionStore {

    TransactionId startTransaction(PublicKeyHash owner);

    void addBlock(Multihash hash, TransactionId tid, PublicKeyHash owner);

    void addBlocks(List<Multihash> hashes, TransactionId tid, PublicKeyHash owner);

    void closeTransaction(PublicKeyHash owner, TransactionId tid);

    List<Cid> getOpenTransactionBlocks(PublicKeyHash owner);

    void clearOldTransactions(PublicKeyHash owner, long cutoffUtcMillis);

    /** Marks blocks a gc is about to delete, so a writer that registers one of them waits until finishDeleting.
     *
     * @param owners whose transactions protect the blocks, as each owner's copy is separate
     * @return those of the blocks that are in a transaction of the owners, which must not be deleted
     */
    Set<Cid> startDeleting(String batch, Set<PublicKeyHash> owners, List<Cid> blocks);

    void finishDeleting(String batch);

    /** While any gc collects the owner, closing a transaction leaves its blocks visible as pending. A gc calls this
     *  again well within JdbcTransactionStore.COLLECTING_STALE_MILLIS, or its mark is ignored. */
    void markCollecting(PublicKeyHash owner, String gc);

    void finishCollecting(PublicKeyHash owner, String gc);
}
