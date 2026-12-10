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

package com.atomgraph.tdb3.store;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListMap;

import org.apache.jena.atlas.lib.Bytes;
import org.apache.jena.dboe.transaction.txn.TransactionException;
import org.rocksdb.*;
import com.atomgraph.tdb3.TDB3Exception;

/**
 * The storage view of one transaction.
 * <p>
 * A read transaction reads a RocksDB snapshot, so it is isolated from writers that
 * commit while it runs. A write transaction keeps its changes in memory, in key
 * order: it reads its own changes over the committed database, and the changes
 * are applied to the database atomically at commit or dropped on abort. The
 * transaction coordinator allows one writer at a time, so writers never conflict.
 * <p>
 * A transaction belongs to one thread at a time.
 */
public abstract class RocksTxn implements AutoCloseable {

    // Maps keyed by column family are identity maps: ColumnFamilyHandle.hashCode is a native call.

    static final byte[] NO_VALUE = new byte[0];

    /** Cursors kept for one column family once scans are seen to follow each other in key order. */
    private static final int MAX_IDLE_CURSORS = 4;

    protected final RocksDatabase database;
    protected final RocksDB db;
    protected final ReadOptions readOptions = new ReadOptions();
    /** The first key of any column family. */
    private static final byte[] START = new byte[0];

    /** The cursors of one column family. */
    private static final class Cursors {
        /** Those that no scan is using, most recently used first. */
        final Deque<RocksCursor> idle = new ArrayDeque<>();
        int count = 0;
        /** Whether a scan has ever started from where an earlier scan left a cursor. */
        boolean reused = false;
    }

    /** Every cursor of this transaction, for closing. */
    private final List<RocksCursor> cursors = new ArrayList<>();
    private final Map<ColumnFamilyHandle, Cursors> cursorsByColumnFamily = new IdentityHashMap<>();
    private boolean closed = false;

    private RocksTxn(RocksDatabase database) {
        this.database = database;
        this.db = database.db();
    }

    static RocksTxn read(RocksDatabase database) {
        return new Read(database);
    }

    static RocksTxn write(RocksDatabase database) {
        return new Write(database);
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

    /**
     * Commit this write transaction by adding its changes to the database as sorted
     * files, one column family after another, instead of as one atomic write. That is
     * much cheaper for a large transaction, but a failure during the commit can leave
     * the indexes disagreeing with each other. It is for bulk loading, bracketed by
     * {@link RocksDatabase#setBulkLoading}.
     */
    public abstract void commitByIngest();

    /** Make the changes of this transaction durable. */
    abstract void commit(WriteOptions writeOptions);

    /** The uncommitted changes to a column family, or null if there are none. */
    abstract NavigableMap<byte[], byte[]> changes(ColumnFamilyHandle cf);

    /**
     * Scan the keys from {@code lower} (inclusive, null for the first key) to
     * {@code upper} (exclusive, null for no limit), in order.
     *
     * @param withValues whether the mapper is given the values; if not, they are not read.
     */
    public <X> RocksScan<X> scan(ColumnFamilyHandle cf, byte[] lower, byte[] upper, boolean withValues,
                                 RocksScan.Mapper<X> mapper) {
        if ( lower == null )
            lower = START;
        return new RocksScan<>(this, cf, cursorAt(cf, lower), changes(cf), lower, upper, withValues, mapper);
    }

    /** The first key of a column family, or null if it is empty. */
    public byte[] firstKey(ColumnFamilyHandle cf) {
        try ( RocksScan<byte[]> scan = scan(cf, null, null, false, (key, value) -> RocksCursor.copy(key)) ) {
            return scan.hasNext() ? scan.next() : null;
        }
    }

    /** The last key of a column family, or null if it is empty. */
    public byte[] lastKey(ColumnFamilyHandle cf) {
        NavigableMap<byte[], byte[]> changes = changes(cf);
        Iterator<Map.Entry<byte[], byte[]>> changed = changes == null
            ? null
            : changes.descendingMap().entrySet().iterator();
        RocksCursor cursor = acquireCursor(cf);
        try {
            // Merge the two backwards; a change hides the stored entry with the same key.
            cursor.seekToLast();
            byte[] stored = cursor.isValid() ? cursor.keyBytes() : null;
            Map.Entry<byte[], byte[]> change = next(changed);
            while ( stored != null || change != null ) {
                int c = stored == null ? -1 : change == null ? 1 : Arrays.compareUnsigned(stored, change.getKey());
                if ( c > 0 )
                    return stored;
                if ( c == 0 ) {
                    cursor.prev();
                    stored = cursor.isValid() ? cursor.keyBytes() : null;
                }
                if ( change.getValue() != Write.DELETED )
                    return change.getKey();
                change = next(changed);
            }
            return null;
        } finally {
            releaseCursor(cf, cursor);
        }
    }

    private static <T> T next(Iterator<T> iterator) {
        return iterator != null && iterator.hasNext() ? iterator.next() : null;
    }

    /**
     * A cursor at the first stored entry of a column family at or after {@code lower}.
     * <p>
     * Cursors are kept for the life of the transaction, because creating a native
     * iterator costs far more than moving one. A cursor that an earlier scan left at
     * the right place is used as it is. Failing that, a few cursors are kept for each
     * column family instead of always moving the same one: a join with several
     * patterns on one index probes it at several places in turn, and each place then
     * keeps its own cursor.
     */
    private RocksCursor cursorAt(ColumnFamilyHandle cf, byte[] lower) {
        checkOpen();
        Cursors pool = cursorsByColumnFamily.computeIfAbsent(cf, x -> new Cursors());
        for ( Iterator<RocksCursor> idle = pool.idle.iterator(); idle.hasNext(); ) {
            RocksCursor cursor = idle.next();
            if ( cursor.parkedFor(lower) ) {
                idle.remove();
                pool.reused = true;
                return cursor;
            }
        }
        RocksCursor cursor;
        int limit = pool.reused ? MAX_IDLE_CURSORS : 2;
        if ( pool.idle.isEmpty() || pool.count < limit ) {
            cursor = RocksCursor.create(db.newIterator(cf, readOptions));
            cursors.add(cursor);
            pool.count++;
        } else
            cursor = pool.idle.removeLast();
        cursor.seek(lower);
        return cursor;
    }

    /** A cursor over a column family, at no particular place. */
    private RocksCursor acquireCursor(ColumnFamilyHandle cf) {
        return cursorAt(cf, START);
    }

    /** Return a cursor that is no longer in use. */
    void releaseCursor(ColumnFamilyHandle cf, RocksCursor cursor) {
        if ( ! closed )
            cursorsByColumnFamily.get(cf).idle.addFirst(cursor);
    }

    boolean isClosed() {
        return closed;
    }

    protected void checkOpen() {
        if ( closed )
            throw new TransactionException("Transaction has finished");
    }

    /** Release the native resources of this transaction. Changes that were not committed are lost. */
    @Override
    public void close() {
        if ( closed )
            return;
        closed = true;
        cursors.forEach(RocksCursor::close);
        cursors.clear();
        cursorsByColumnFamily.clear();
        releaseResources();
        readOptions.close();
    }

    protected abstract void releaseResources();

    // ---- Read transaction

    private static final class Read extends RocksTxn {
        private final Snapshot snapshot;

        Read(RocksDatabase database) {
            super(database);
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
        public void commitByIngest() {
            throw notWrite();
        }

        @Override
        void commit(WriteOptions writeOptions) {}

        @Override
        NavigableMap<byte[], byte[]> changes(ColumnFamilyHandle cf) {
            return null;
        }

        @Override
        protected void releaseResources() {
            db.releaseSnapshot(snapshot);
            snapshot.close();
        }
    }

    // ---- Write transaction

    static final class Write extends RocksTxn {
        /** The value of a key this transaction has deleted; compared by identity. */
        static final byte[] DELETED = new byte[0];

        // The changes per column family, in key order. Kept in Java because every
        // operation on a RocksDB write batch is a native call, and the indexed batch
        // is several times slower to insert into than a skip list here.
        // A skip list, not a tree: scans stay valid while the transaction changes it.
        private final Map<ColumnFamilyHandle, NavigableMap<byte[], byte[]>> changes = new IdentityHashMap<>();
        private final Map<ColumnFamilyHandle, long[]> sequences = new IdentityHashMap<>();

        private boolean byIngest = false;

        // Bulk loading: entries that have been put and not yet looked at, per column family, in the
        // order they were put. An index is only written during a load, so its entries can wait here
        // and be sorted once, at commit, which costs much less than keeping them sorted as they
        // arrive. Anything that looks at a column family's changes moves its entries into "changes" first.
        private final Map<ColumnFamilyHandle, List<Map.Entry<byte[], byte[]>>> unsorted = new IdentityHashMap<>();

        Write(RocksDatabase database) {
            super(database);
        }

        @Override
        public void commitByIngest() {
            byIngest = true;
        }

        @Override
        public boolean isWrite() {
            return true;
        }

        @Override
        NavigableMap<byte[], byte[]> changes(ColumnFamilyHandle cf) {
            sort(cf);
            return changes.get(cf);
        }

        /** Move the entries of a column family that are waiting unsorted into its sorted changes. */
        private void sort(ColumnFamilyHandle cf) {
            List<Map.Entry<byte[], byte[]>> waiting = unsorted.get(cf);
            if ( waiting == null || waiting.isEmpty() )
                return;
            NavigableMap<byte[], byte[]> sorted = changesForUpdate(cf);
            waiting.forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
            waiting.clear();
        }

        private NavigableMap<byte[], byte[]> changesForUpdate(ColumnFamilyHandle cf) {
            checkOpen();
            return changes.computeIfAbsent(cf, x -> new ConcurrentSkipListMap<>(Arrays::compareUnsigned));
        }

        @Override
        public byte[] get(ColumnFamilyHandle cf, byte[] key) {
            checkOpen();
            NavigableMap<byte[], byte[]> changed = changes(cf);
            byte[] value = changed == null ? null : changed.get(key);
            if ( value != null )
                return value == DELETED ? null : value;
            try {
                return db.get(cf, readOptions, key);
            } catch (RocksDBException ex) { throw TDB3Exception.wrap(ex); }
        }

        @Override
        public void put(ColumnFamilyHandle cf, byte[] key, byte[] value) {
            if ( value == null )
                value = NO_VALUE;
            if ( byIngest ) {
                checkOpen();
                unsorted.computeIfAbsent(cf, x -> new ArrayList<>()).add(Map.entry(key, value));
            } else
                changesForUpdate(cf).put(key, value);
        }

        @Override
        public void delete(ColumnFamilyHandle cf, byte[] key) {
            sort(cf);
            changesForUpdate(cf).put(key, DELETED);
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
            if ( byIngest ) {
                // The files are independent of each other, so they are written in parallel.
                Set<ColumnFamilyHandle> changed = Collections.newSetFromMap(new IdentityHashMap<>());
                changed.addAll(changes.keySet());
                changed.addAll(unsorted.keySet());
                changed.parallelStream().forEach(cf -> database.ingest(cf, sortedChanges(cf), DELETED));
                return;
            }
            try ( WriteBatch batch = new WriteBatch() ) {
                for ( Map.Entry<ColumnFamilyHandle, NavigableMap<byte[], byte[]>> changed : changes.entrySet() ) {
                    ColumnFamilyHandle cf = changed.getKey();
                    for ( Map.Entry<byte[], byte[]> change : changed.getValue().entrySet() ) {
                        if ( change.getValue() == DELETED )
                            batch.delete(cf, change.getKey());
                        else
                            batch.put(cf, change.getKey(), change.getValue());
                    }
                }
                db.write(writeOptions, batch);
            } catch (RocksDBException ex) { throw TDB3Exception.wrap(ex); }
        }

        /** All the changes to a column family, in key order. Not to be called concurrently for one column family. */
        private Iterable<Map.Entry<byte[], byte[]>> sortedChanges(ColumnFamilyHandle cf) {
            List<Map.Entry<byte[], byte[]>> waiting = unsorted.get(cf);
            NavigableMap<byte[], byte[]> sorted = changes.get(cf);
            if ( waiting == null || waiting.isEmpty() )
                return sorted == null ? List.of() : sorted.entrySet();
            if ( sorted != null && ! sorted.isEmpty() ) {
                // Some of each: the map takes the rest. It is a concurrent map, and each column family has its own.
                waiting.forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
                waiting.clear();
                return sorted.entrySet();
            }
            // Only unsorted entries, as for an index during a load: sort them once.
            @SuppressWarnings("unchecked")
            Map.Entry<byte[], byte[]>[] entries = waiting.toArray(new Map.Entry[0]);
            waiting.clear();
            // A stable sort: of entries with the same key, the last one put is the last.
            Arrays.parallelSort(entries, (a, b) -> Arrays.compareUnsigned(a.getKey(), b.getKey()));
            List<Map.Entry<byte[], byte[]>> distinct = new ArrayList<>(entries.length);
            for ( int i = 0; i < entries.length; i++ )
                if ( i + 1 == entries.length || ! Arrays.equals(entries[i].getKey(), entries[i + 1].getKey()) )
                    distinct.add(entries[i]);
            return distinct;
        }

        @Override
        protected void releaseResources() {
            changes.clear();
            unsorted.clear();
        }
    }
}
