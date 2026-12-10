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

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Iterator;

import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.dboe.base.record.Record;
import org.apache.jena.dboe.base.record.RecordFactory;
import org.apache.jena.dboe.base.record.RecordMapper;
import org.apache.jena.dboe.index.RangeIndex;
import org.rocksdb.ColumnFamilyHandle;

/**
 * A DBOE {@link RangeIndex} stored as one RocksDB column family.
 * Every operation runs in the transaction of the calling thread.
 */
public final class RocksRangeIndex implements RangeIndex {

    private final RocksTransactions transactions;
    private final ColumnFamilyHandle cf;
    private final RecordFactory factory;
    private final boolean checkedWrites;

    /**
     * @param checkedWrites whether {@link #insert} and {@link #delete} report if they
     *     changed the index, as the {@code Index} contract says. That costs a read
     *     before each write. If false, the read is skipped and they always return true.
     */
    public RocksRangeIndex(RocksTransactions transactions, ColumnFamilyHandle cf, RecordFactory factory, boolean checkedWrites) {
        this.transactions = transactions;
        this.cf = cf;
        this.factory = factory;
        this.checkedWrites = checkedWrites;
    }

    private RocksTxn txn() {
        return transactions.current();
    }

    private Record record(byte[] key, byte[] value) {
        return factory.create(key, factory.hasValue() ? value : null);
    }

    @Override
    public Record find(Record record) {
        byte[] value = txn().get(cf, record.getKey());
        return value == null ? null : record(record.getKey(), value);
    }

    @Override
    public boolean contains(Record record) {
        return txn().contains(cf, record.getKey());
    }

    @Override
    public boolean insert(Record record) {
        RocksTxn txn = txn();
        byte[] value = factory.hasValue() ? record.getValue() : null;
        if ( checkedWrites ) {
            byte[] current = txn.get(cf, record.getKey());
            if ( current != null && ( value == null || Arrays.equals(current, value) ) )
                return false;
        }
        txn.put(cf, record.getKey(), value);
        return true;
    }

    @Override
    public boolean delete(Record record) {
        RocksTxn txn = txn();
        if ( checkedWrites && ! txn.contains(cf, record.getKey()) )
            return false;
        txn.delete(cf, record.getKey());
        return true;
    }

    @Override
    public Iterator<Record> iterator() {
        return iterator(null, null);
    }

    @Override
    public Iterator<Record> iterator(Record recordMin, Record recordMax) {
        RocksScan.Mapper<Record> mapper = factory.hasValue()
            ? (key, iter) -> factory.create(key, iter.value())
            : (key, iter) -> factory.create(key, null);
        return txn().scan(cf, key(recordMin), key(recordMax), mapper);
    }

    @Override
    public <X> Iterator<X> iterator(Record recordMin, Record recordMax, RecordMapper<X> mapper) {
        // Each key is a fresh array, so the mapper reads it in place: no copy is asked for.
        return txn().scan(cf, key(recordMin), key(recordMax),
                          (key, iter) -> mapper.map(ByteBuffer.wrap(key), 0, null, factory));
    }

    private static byte[] key(Record record) {
        return record == null ? null : record.getKey();
    }

    @Override
    public Record minKey() {
        byte[] key = txn().firstKey(cf);
        return key == null ? null : factory.create(key);
    }

    @Override
    public Record maxKey() {
        byte[] key = txn().lastKey(cf);
        return key == null ? null : factory.create(key);
    }

    @Override
    public RecordFactory getRecordFactory() {
        return factory;
    }

    @Override
    public boolean isEmpty() {
        return txn().firstKey(cf) == null;
    }

    @Override
    public void clear() {
        RocksTxn txn = txn();
        // Runs to the end, which closes the scan.
        txn.scan(cf, null, null, (key, iter) -> key).forEachRemaining(key -> txn.delete(cf, key));
    }

    @Override
    public long size() {
        return Iter.count(iterator());
    }

    @Override public void check() {}
    @Override public void sync() {}
    @Override public void close() {}
}
