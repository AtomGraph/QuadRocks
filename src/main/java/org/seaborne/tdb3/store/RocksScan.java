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

import java.util.Arrays;
import java.util.NoSuchElementException;

import org.apache.jena.atlas.iterator.IteratorCloseable;
import org.apache.jena.dboe.transaction.txn.TransactionException;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.seaborne.tdb3.TDB3Exception;

/**
 * An ordered scan of part of a column family, within one transaction.
 * <p>
 * The scan releases its native iterator when it reaches the end, when it is
 * closed, or when its transaction finishes, whichever comes first. Using a scan
 * after its transaction has finished is an error.
 */
public final class RocksScan<X> implements IteratorCloseable<X> {

    /** Convert the entry a native iterator is positioned at. */
    @FunctionalInterface
    public interface Mapper<X> {
        /** @param key the key of the entry; {@code iterator} gives access to its value. */
        X map(byte[] key, RocksIterator iterator);
    }

    private final RocksTxn txn;
    private final byte[] upper;
    private final Mapper<X> mapper;
    // Null once the scan has finished or been closed.
    private RocksIterator iterator;
    private X slot = null;
    private boolean exhausted = false;

    RocksScan(RocksTxn txn, RocksIterator iterator, byte[] lower, byte[] upper, Mapper<X> mapper) {
        this.txn = txn;
        this.iterator = iterator;
        this.upper = upper;
        this.mapper = mapper;
        if ( lower == null )
            iterator.seekToFirst();
        else
            iterator.seek(lower);
    }

    @Override
    public boolean hasNext() {
        if ( slot != null )
            return true;
        if ( iterator == null ) {
            if ( ! exhausted )
                throw new TransactionException("Iterator used after it was closed or its transaction finished");
            return false;
        }
        if ( ! iterator.isValid() ) {
            try { iterator.status(); }
            catch (RocksDBException ex) { throw TDB3Exception.wrap(ex); }
            finish();
            return false;
        }
        byte[] key = iterator.key();
        if ( upper != null && Arrays.compareUnsigned(key, upper) >= 0 ) {
            finish();
            return false;
        }
        slot = mapper.map(key, iterator);
        iterator.next();
        return true;
    }

    @Override
    public X next() {
        if ( ! hasNext() )
            throw new NoSuchElementException();
        X x = slot;
        slot = null;
        return x;
    }

    /** Close the scan; it then has no more elements. */
    @Override
    public void close() {
        exhausted = true;
        release();
        txn.scanClosed(this);
    }

    /** The transaction is finishing: release the native iterator. Further use of the scan is an error. */
    void invalidate() {
        release();
    }

    private void finish() {
        close();
    }

    private void release() {
        if ( iterator != null ) {
            iterator.close();
            iterator = null;
        }
        slot = null;
    }
}
