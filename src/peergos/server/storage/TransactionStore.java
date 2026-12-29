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
     * @return those of the blocks that are in an open transaction, which must not be deleted
     */
    Set<Cid> startDeleting(String batch, List<Cid> blocks);

    void finishDeleting(String batch);

    /** While any gc collects the owner, closing a transaction leaves its blocks visible as pending */
    void startCollecting(PublicKeyHash owner, String gc);

    void finishCollecting(PublicKeyHash owner, String gc);
}
