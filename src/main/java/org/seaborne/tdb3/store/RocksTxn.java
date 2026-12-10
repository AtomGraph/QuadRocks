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

package org.seaborne.tdb3.store;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

import org.apache.jena.atlas.lib.Bytes;
import org.apache.jena.dboe.transaction.txn.TransactionException;
import org.rocksdb.*;
import org.seaborne.tdb3.TDB3Exception;

/**
 * The storage view of one transaction.
 * <p>
 * A read transaction reads a RocksDB snapshot, so it is isolated from writers that
 * commit while it runs. A write transaction collects its changes in an indexed write
 * batch: it reads its own changes over the committed database, and the batch is
 * applied atomically at commit or dropped on abort. The transaction coordinator
 * allows one writer at a time, so writers never conflict.
 * <p>
 * A transaction belongs to one thread at a time.
 */
public abstract class RocksTxn implements AutoCloseable {

    private static final byte[] NO_VALUE = new byte[0];

    protected final RocksDB db;
    protected final ReadOptions readOptions = new ReadOptions();
    /** Scans that are still open; they hold native iterators that must not outlive this transaction. */
    private final Set<RocksScan<?>> scans = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean closed = false;

    private RocksTxn(RocksDB db) {
        this.db = db;
    }

    static RocksTxn read(RocksDB db) {
        return new Read(db);
    }

    static RocksTxn write(RocksDB db) {
        return new Write(db);
    }

    public abstract boolean isWrite();

    /** The value for {@code key}, or null if there is none. A key stored without a value has an empty value. */
    public abstract byte[] get(ColumnFamilyHandle cf, byte[] key);

    public boolean contains(ColumnFamilyHandle cf, byte[] key) {
        return get(cf, key) != null;
    }

    /** Store {@code key}; a null {@code value} stores the key alone. */
    public abstract void put(ColumnFamilyHandle cf, byte[] key, byte[] value);

    public abstract void delete(ColumnFamilyHandle cf, byte[] key);

    /**
     * Allocate the next number in the sequence kept by a column family whose keys
     * are consecutive 8 byte big-endian numbers, starting at zero. The caller must
     * store the number as a key before the transaction commits. Numbers allocated
     * by an aborted transaction are reused.
     */
    public abstract long allocate(ColumnFamilyHandle cf);

    /** Make the changes of this transaction durable. */
    abstract void commit(WriteOptions writeOptions);

    /** A new native iterator over a column family as this transaction sees it. The caller closes it. */
    protected abstract RocksIterator newIterator(ColumnFamilyHandle cf);

    /**
     * Scan the keys from {@code lower} (inclusive, null for the first key) to
     * {@code upper} (exclusive, null for no limit), in order.
     */
    public <X> RocksScan<X> scan(ColumnFamilyHandle cf, byte[] lower, byte[] upper, RocksScan.Mapper<X> mapper) {
        checkOpen();
        RocksScan<X> scan = new RocksScan<>(this, newIterator(cf), lower, upper, mapper);
        scans.add(scan);
        return scan;
    }

    /** The first key of a column family, or null if it is empty. */
    public byte[] firstKey(ColumnFamilyHandle cf) {
        return endKey(cf, true);
    }

    /** The last key of a column family, or null if it is empty. */
    public byte[] lastKey(ColumnFamilyHandle cf) {
        return endKey(cf, false);
    }

    private byte[] endKey(ColumnFamilyHandle cf, boolean first) {
        checkOpen();
        try ( RocksIterator iter = newIterator(cf) ) {
            if ( first )
                iter.seekToFirst();
            else
                iter.seekToLast();
            if ( iter.isValid() )
                return iter.key();
            iter.status();
            return null;
        } catch (RocksDBException ex) { throw TDB3Exception.wrap(ex); }
    }

    void scanClosed(RocksScan<?> scan) {
        scans.remove(scan);
    }

    protected void checkOpen() {
        if ( closed )
            throw new TransactionException("Transaction has finished");
    }

    protected static byte[] valueOrEmpty(byte[] value) {
        return value == null ? NO_VALUE : value;
    }

    /** Release the native resources of this transaction. Changes that were not committed are lost. */
    @Override
    public void close() {
        if ( closed )
            return;
        closed = true;
        scans.forEach(RocksScan::invalidate);
        scans.clear();
        releaseResources();
        readOptions.close();
    }

    protected abstract void releaseResources();

    // ---- Read transaction

    private static final class Read extends RocksTxn {
        private final Snapshot snapshot;

        Read(RocksDB db) {
            super(db);
            this.snapshot = db.getSnapshot();
            readOptions.setSnapshot(snapshot);
        }

        @Override
        public boolean isWrite() {
            return false;
        }

        @Override
        public byte[] get(ColumnFamilyHandle cf, byte[] key) {
            checkOpen();
            try {
                return db.get(cf, readOptions, key);
            } catch (RocksDBException ex) { throw TDB3Exception.wrap(ex); }
        }

        @Override
        public void put(ColumnFamilyHandle cf, byte[] key, byte[] value) {
            throw notWrite();
        }

        @Override
        public void delete(ColumnFamilyHandle cf, byte[] key) {
            throw notWrite();
        }

        @Override
        public long allocate(ColumnFamilyHandle cf) {
            throw notWrite();
        }

        private static TransactionException notWrite() {
            return new TransactionException("Not in a write transaction");
        }

        @Override
        void commit(WriteOptions writeOptions) {}

        @Override
        protected RocksIterator newIterator(ColumnFamilyHandle cf) {
            return db.newIterator(cf, readOptions);
        }

        @Override
        protected void releaseResources() {
            db.releaseSnapshot(snapshot);
            snapshot.close();
        }
    }

    // ---- Write transaction

    private static final class Write extends RocksTxn {
        // overwriteKey: the batch keeps one entry per key, which is what iterating it requires.
        private final WriteBatchWithIndex batch = new WriteBatchWithIndex(true);
        private final Map<ColumnFamilyHandle, long[]> sequences = new HashMap<>();

        Write(RocksDB db) {
            super(db);
        }

        @Override
        public boolean isWrite() {
            return true;
        }

        @Override
        public byte[] get(ColumnFamilyHandle cf, byte[] key) {
            checkOpen();
            try {
                return batch.getFromBatchAndDB(db, cf, readOptions, key);
            } catch (RocksDBException ex) { throw TDB3Exception.wrap(ex); }
        }

        @Override
        public void put(ColumnFamilyHandle cf, byte[] key, byte[] value) {
            checkOpen();
            try {
                batch.put(cf, key, valueOrEmpty(value));
            } catch (RocksDBException ex) { throw TDB3Exception.wrap(ex); }
        }

        @Override
        public void delete(ColumnFamilyHandle cf, byte[] key) {
            checkOpen();
            try {
                batch.delete(cf, key);
            } catch (RocksDBException ex) { throw TDB3Exception.wrap(ex); }
        }

        @Override
        public long allocate(ColumnFamilyHandle cf) {
            long[] next = sequences.computeIfAbsent(cf, x -> {
                byte[] last = lastKey(cf);
                return new long[] { last == null ? 0 : Bytes.getLong(last) + 1 };
            });
            return next[0]++;
        }

        @Override
        void commit(WriteOptions writeOptions) {
            checkOpen();
            try {
                db.write(writeOptions, batch);
            } catch (RocksDBException ex) { throw TDB3Exception.wrap(ex); }
        }

        @Override
        protected RocksIterator newIterator(ColumnFamilyHandle cf) {
            // The returned iterator owns the base iterator.
            return batch.newIteratorWithBase(cf, db.newIterator(cf, readOptions), readOptions);
        }

        @Override
        protected void releaseResources() {
            batch.close();
        }
    }
}
