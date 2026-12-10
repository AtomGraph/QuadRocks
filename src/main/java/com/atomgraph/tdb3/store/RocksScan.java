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

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NoSuchElementException;

import org.apache.jena.atlas.iterator.IteratorCloseable;
import org.apache.jena.dboe.transaction.txn.TransactionException;
import org.rocksdb.ColumnFamilyHandle;

/**
 * An ordered scan of part of a column family, within one transaction: the stored
 * entries merged with the uncommitted changes of the transaction, if it has any.
 * <p>
 * The scan gives up its cursor when it reaches the end or is closed. Using a
 * scan after its transaction has finished is an error.
 */
public final class RocksScan<X> implements IteratorCloseable<X>, AutoCloseable {

    /** Convert an entry. */
    @FunctionalInterface
    public interface Mapper<X> {
        /**
         * @param key the key of the entry, from position zero to the limit. The buffer
         *     is reused for the next entry, so the result must not refer to it.
         * @param value the value of the entry, or null if the scan does not read values
         */
        X map(ByteBuffer key, byte[] value);
    }

    private final RocksTxn txn;
    private final ColumnFamilyHandle cf;
    private final byte[] upper;
    private final boolean withValues;
    private final Mapper<X> mapper;

    // The stored entries. The cursor is null once the scan has finished.
    private RocksCursor cursor;
    // The key the cursor is at, once read; null if not read yet, or if there are no more.
    private ByteBuffer storedKey = null;
    private boolean storedDone = false;
    // How the stored entries ran out: past the last entry, or at an entry at or after "upper".
    private boolean storedAtEnd = false;
    /** Whether the range is one a cursor can be left at the end of: it has an end, not before its start. */
    private final boolean parkable;

    // The uncommitted changes in the range, or null if there are none.
    private final Iterator<Map.Entry<byte[], byte[]>> changes;
    private Map.Entry<byte[], byte[]> change = null;

    private X slot = null;

    /** @param cursor at the first stored entry at or after {@code lower} */
    RocksScan(RocksTxn txn, ColumnFamilyHandle cf, RocksCursor cursor, NavigableMap<byte[], byte[]> changes,
              byte[] lower, byte[] upper, boolean withValues, Mapper<X> mapper) {
        this.txn = txn;
        this.cf = cf;
        this.cursor = cursor;
        this.upper = upper;
        this.withValues = withValues;
        this.mapper = mapper;
        this.parkable = upper != null && Arrays.compareUnsigned(lower, upper) <= 0;
        this.changes = changes == null ? null : range(changes, lower, upper).entrySet().iterator();
    }

    private static NavigableMap<byte[], byte[]> range(NavigableMap<byte[], byte[]> map, byte[] lower, byte[] upper) {
        if ( upper != null && Arrays.compareUnsigned(lower, upper) >= 0 )
            return Collections.emptyNavigableMap();
        if ( lower.length > 0 )
            map = map.tailMap(lower, true);
        if ( upper != null )
            map = map.headMap(upper, false);
        return map;
    }

    @Override
    public boolean hasNext() {
        if ( slot != null )
            return true;
        if ( cursor == null )
            return false;
        if ( txn.isClosed() )
            throw new TransactionException("Iterator used after its transaction finished");
        while ( true ) {
            ByteBuffer stored = storedKey();
            if ( change == null && changes != null && changes.hasNext() )
                change = changes.next();
            if ( stored == null && change == null ) {
                close();
                return false;
            }
            int c = stored == null ? 1 : change == null ? -1 : compareUnsigned(stored, change.getKey());
            if ( c < 0 ) {
                slot = mapper.map(stored, withValues ? cursor.value() : null);
                nextStored();
                return true;
            }
            // A change; it replaces a stored entry with the same key.
            if ( c == 0 )
                nextStored();
            Map.Entry<byte[], byte[]> entry = change;
            change = null;
            if ( entry.getValue() == RocksTxn.Write.DELETED )
                continue;
            slot = mapper.map(ByteBuffer.wrap(entry.getKey()), withValues ? entry.getValue() : null);
            return true;
        }
    }

    /** The key of the stored entry the cursor is at, or null if there are no more in range. */
    private ByteBuffer storedKey() {
        if ( storedKey == null && ! storedDone ) {
            if ( cursor.isValid() ) {
                ByteBuffer key = cursor.key();
                if ( upper == null || compareUnsigned(key, upper) < 0 )
                    storedKey = key;
            } else
                storedAtEnd = true;
            storedDone = ( storedKey == null );
        }
        return storedKey;
    }

    private void nextStored() {
        cursor.next();
        storedKey = null;
    }

    /** Compare a key held in a heap buffer with a key, as unsigned bytes. */
    private static int compareUnsigned(ByteBuffer key, byte[] other) {
        return Arrays.compareUnsigned(key.array(), 0, key.limit(), other, 0, other.length);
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
        if ( cursor != null ) {
            // Having passed every stored entry below "upper", the cursor is at the first entry
            // at or after "upper": a later scan from there on can start without a seek.
            // That needs the scan to have started at or before "upper".
            if ( storedDone && parkable )
                cursor.park(upper, storedAtEnd);
            txn.releaseCursor(cf, cursor);
            cursor = null;
        }
        slot = null;
    }
}
