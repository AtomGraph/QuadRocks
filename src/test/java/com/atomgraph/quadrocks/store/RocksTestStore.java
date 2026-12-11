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

import java.util.List;

import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.dboe.base.record.RecordFactory;
import org.apache.jena.dboe.transaction.txn.TransactionCoordinator;
import org.apache.jena.dboe.transaction.txn.TransactionalBase;
import org.apache.jena.dboe.transaction.txn.TransactionalSystem;
import org.apache.jena.dboe.transaction.txn.journal.Journal;
import org.apache.jena.query.ReadWrite;

/**
 * An in-memory RocksDB database with a write transaction open on the creating
 * thread, for tests of the storage classes below the dataset level.
 */
final class RocksTestStore implements AutoCloseable {

    private final RocksTransactions transactions;
    private final TransactionalSystem txnSystem;

    RocksTestStore(String... columnFamilies) {
        transactions = new RocksTransactions(RocksDatabase.open(Location.mem(), List.of(columnFamilies)));
        TransactionCoordinator coordinator = new TransactionCoordinator(Journal.create(Location.mem()));
        coordinator.add(transactions);
        coordinator.start();
        txnSystem = new TransactionalBase(coordinator);
        txnSystem.begin(ReadWrite.WRITE);
    }

    RocksTransactions transactions() {
        return transactions;
    }

    /** An index that follows the {@code Index} contract for the results of insert and delete. */
    RocksRangeIndex index(String columnFamily, RecordFactory factory) {
        return new RocksRangeIndex(transactions, transactions.getDatabase().columnFamily(columnFamily), factory, true);
    }

    /** Commit what has been written, so that it is stored, and begin another write transaction. */
    void commitAndBegin() {
        txnSystem.commit();
        txnSystem.end();
        txnSystem.begin(ReadWrite.WRITE);
    }

    @Override
    public void close() {
        txnSystem.abort();
        txnSystem.end();
        txnSystem.getTxnMgr().shutdown();
    }
}
