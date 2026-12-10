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

import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.seaborne.tdb3.TDB3Exception;

/**
 * A position in the stored entries of a column family: a native iterator, and a
 * buffer that receives the key it is at, so that reading a key does not allocate.
 * <p>
 * This class makes every call through the RocksDB Java API. {@link RocksCursorFFM}
 * makes the calls that happen for each entry of a scan more cheaply.
 */
class RocksCursor {

    /** A cursor for {@code iterator}, which the cursor then owns. */
    static RocksCursor create(RocksIterator iterator) {
        return RocksCursorFFM.AVAILABLE ? new RocksCursorFFM(iterator) : new RocksCursor(iterator);
    }

    protected final RocksIterator iterator;
    // Large enough for any index key; grows for longer keys.
    private byte[] keyBytes = new byte[64];
    private ByteBuffer key = ByteBuffer.wrap(keyBytes);

    protected RocksCursor(RocksIterator iterator) {
        this.iterator = iterator;
    }

    /** Move to the first entry at or after {@code key}; a null key is the start. */
    final void seek(byte[] key) {
        if ( key == null )
            iterator.seekToFirst();
        else
            iterator.seek(key);
    }

    final void seekToLast() {
        iterator.seekToLast();
    }

    final void prev() {
        iterator.prev();
    }

    void next() {
        iterator.next();
    }

    /** Whether the cursor is at an entry; if not, it is past the end. */
    final boolean isValid() {
        if ( atEntry() )
            return true;
        try { iterator.status(); }
        catch (RocksDBException ex) { throw TDB3Exception.wrap(ex); }
        return false;
    }

    protected boolean atEntry() {
        return iterator.isValid();
    }

    /**
     * The key of the current entry, from position zero to the limit of the buffer.
     * The buffer is overwritten by the next call.
     */
    final ByteBuffer key() {
        int length = readKey(keyBytes);
        if ( length > keyBytes.length ) {
            keyBytes = new byte[Math.max(length, 2 * keyBytes.length)];
            key = ByteBuffer.wrap(keyBytes);
            readKey(keyBytes);
        }
        return key.limit(length);
    }

    /**
     * Copy the key of the current entry into {@code bytes}, as much as fits,
     * and return the length of the key.
     */
    protected int readKey(byte[] bytes) {
        // Copying into an array that is reused is the cheapest way to read a key
        // through JNI: less than half the cost of a new array or of a direct buffer.
        return iterator.key(bytes);
    }

    /** A copy of the key of the current entry. */
    final byte[] keyBytes() {
        return copy(key());
    }

    /** A copy of a key held in a heap buffer, from position zero to the limit. */
    static byte[] copy(ByteBuffer key) {
        return Arrays.copyOf(key.array(), key.limit());
    }

    /** The value of the current entry. */
    final byte[] value() {
        return iterator.value();
    }

    void close() {
        iterator.close();
    }
}
