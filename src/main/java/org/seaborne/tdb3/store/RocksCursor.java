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
 * A native iterator together with a buffer that receives the key it is
 * positioned at, so that reading a key does not allocate.
 */
final class RocksCursor {

    private final RocksIterator iterator;
    // Large enough for any index key; grows for longer keys.
    private byte[] keyBytes = new byte[64];
    private ByteBuffer key = ByteBuffer.wrap(keyBytes);

    RocksCursor(RocksIterator iterator) {
        this.iterator = iterator;
    }

    RocksIterator iterator() {
        return iterator;
    }

    /** Whether the cursor is at an entry; if not, it is at the end. */
    boolean isValid() {
        if ( iterator.isValid() )
            return true;
        try { iterator.status(); }
        catch (RocksDBException ex) { throw TDB3Exception.wrap(ex); }
        return false;
    }

    /**
     * The key of the current entry, from position zero to the limit of the buffer.
     * The buffer is overwritten by the next call.
     */
    ByteBuffer key() {
        // Copying into an array that is reused is the cheapest way to read a key
        // through JNI: less than half the cost of a new array or of a direct buffer.
        int length = iterator.key(keyBytes);
        if ( length > keyBytes.length ) {
            keyBytes = new byte[Math.max(length, 2 * keyBytes.length)];
            key = ByteBuffer.wrap(keyBytes);
            iterator.key(keyBytes);
        }
        return key.limit(length);
    }

    /** A copy of the key of the current entry. */
    byte[] keyBytes() {
        return copy(key());
    }

    /** A copy of a key held in a heap buffer, from position zero to the limit. */
    static byte[] copy(ByteBuffer key) {
        return Arrays.copyOf(key.array(), key.limit());
    }

    void close() {
        iterator.close();
    }
}
