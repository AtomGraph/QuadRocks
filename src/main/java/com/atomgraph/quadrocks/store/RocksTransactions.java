/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * See the NOTICE file distributed with this work for additional
 * information regarding copyright ownership.
 */

package com.atomgraph.quadrocks.store;

import java.nio.ByteBuffer;

import org.apache.jena.dboe.transaction.txn.ComponentId;
import org.apache.jena.dboe.transaction.txn.TransactionException;
import org.apache.jena.dboe.transaction.txn.TransactionalComponentLifecycle;
import org.apache.jena.dboe.transaction.txn.TxnId;
import org.apache.jena.query.ReadWrite;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.util.Symbol;
import org.rocksdb.WriteOptions;
import com.atomgraph.quadrocks.QuadRocks;

/**
 * Ties a {@link RocksDatabase} into the DBOE transaction system: each DBOE
 * transaction gets a {@link RocksTxn}, which the indexes and node tables reach
 * through {@link #current()}.
 * <p>
 * RocksDB makes a commit atomic and durable through its own write-ahead log, and
 * recovers by itself when the database is opened, so this component has nothing
 * to write to the DBOE journal and nothing to do during DBOE recovery.
 */
public final class RocksTransactions extends TransactionalComponentLifecycle<RocksTxn> {

    private final RocksDatabase database;
    // A commit returns once it is on disk, as in TDB2.
    private final WriteOptions writeOptions = new WriteOptions().setSync(true);

    public RocksTransactions(RocksDatabase database) {
        // Nothing is journalled under this id, so it only has to be unique within the coordinator.
        super(ComponentId.allocLocal());
        this.database = database;
    }

    private static final Symbol symTransactions = Symbol.create(QuadRocks.namespace + "transactions");

    /** The storage transactions of a QuadRocks dataset, or null if {@code dataset} is not a QuadRocks dataset. */
    public static RocksTransactions of(DatasetGraph dataset) {
        return dataset.getContext().get(symTransactions);
    }

    /** Record this as the storage of {@code dataset}. */
    void attachTo(DatasetGraph dataset) {
        dataset.getContext().set(symTransactions, this);
    }

    public RocksDatabase getDatabase() {
        return database;
    }

    /** The storage view of the transaction of the calling thread. */
    public RocksTxn current() {
        RocksTxn txn = getDataState();
        if ( txn == null )
            throw new TransactionException("Not in a transaction");
        return txn;
    }

    @Override
    protected RocksTxn _begin(ReadWrite readWrite, TxnId txnId) {
        return readWrite == ReadWrite.WRITE ? RocksTxn.write(database) : RocksTxn.read(database);
    }

    @Override
    protected RocksTxn _promote(TxnId txnId, RocksTxn readTxn) {
        // The coordinator has decided the promotion is valid: either no writer has
        // committed since this transaction began, or it asked for "read committed".
        // Either way the transaction continues from the latest committed state.
        readTxn.close();
        return RocksTxn.write(database);
    }

    @Override
    protected ByteBuffer _commitPrepare(TxnId txnId, RocksTxn txn) {
        return null;
    }

    @Override
    protected void _commit(TxnId txnId, RocksTxn txn) {
        txn.commit(writeOptions);
    }

    @Override
    protected void _commitEnd(TxnId txnId, RocksTxn txn) {}

    @Override
    protected void _abort(TxnId txnId, RocksTxn txn) {}

    @Override
    protected void _complete(TxnId txnId, RocksTxn txn) {
        // Called more than once on some paths, and after the state has been released.
        if ( txn != null )
            txn.close();
    }

    @Override
    protected void _shutdown() {
        writeOptions.close();
        database.close();
    }

    @Override public void startRecovery() {}
    @Override public void recover(ByteBuffer ref) {}
    @Override public void finishRecovery() {}
    @Override public void cleanStart() {}
}
