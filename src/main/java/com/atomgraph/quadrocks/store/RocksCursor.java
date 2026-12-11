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
import java.util.Arrays;

import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import com.atomgraph.quadrocks.QuadRocksException;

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

    // Where a finished scan left the cursor: at the first entry at or after "parkedFloor",
    // which is the entry whose key is in the key buffer, or past the last entry if "parkedAtEnd".
    // Null when that is not known. See parkedFor.
    private byte[] parkedFloor = null;
    private boolean parkedAtEnd = false;

    protected RocksCursor(RocksIterator iterator) {
        this.iterator = iterator;
    }

    /** Move to the first entry at or after {@code key}; the empty key is the start. */
    final void seek(byte[] key) {
        parkedFloor = null;
        iterator.seek(key);
    }

    final void seekToLast() {
        parkedFloor = null;
        iterator.seekToLast();
    }

    final void prev() {
        parkedFloor = null;
        iterator.prev();
    }

    final void next() {
        parkedFloor = null;
        step();
    }

    protected void step() {
        iterator.next();
    }

    /**
     * Record where a scan has left this cursor: at the first entry at or after
     * {@code floor}. If that is not past the last entry, the caller has just read
     * its key with {@link #key()}.
     */
    final void park(byte[] floor, boolean atEnd) {
        parkedFloor = floor;
        parkedAtEnd = atEnd;
    }

    /**
     * Whether this cursor is already at the first entry at or after {@code lower},
     * so that a scan from {@code lower} can start without a seek.
     * <p>
     * That is so when the cursor is known to be at the first entry at or after some
     * key that is no greater than {@code lower}, and that entry is itself no less
     * than {@code lower} (or there is no such entry). It happens when scans follow
     * each other in key order, as the probes of a join do when its input is in the
     * order of the index: the join then costs a step for each probe, not a seek.
     */
    final boolean parkedFor(byte[] lower) {
        return parkedFloor != null
            && Arrays.compareUnsigned(parkedFloor, lower) <= 0
            && ( parkedAtEnd || Arrays.compareUnsigned(lower, 0, lower.length, keyBytes, 0, key.limit()) <= 0 );
    }

    /** Given that {@link #parkedFor} holds for {@code key}: whether the entry the cursor is at has that key. */
    final boolean parkedAt(byte[] key) {
        return ! parkedAtEnd && Arrays.equals(keyBytes, 0, this.key.limit(), key, 0, key.length);
    }

    /**
     * Whether the cursor is known to be at an entry before {@code key} and close to it:
     * the two keys agree in at least their first half.
     */
    final boolean parkedJustBefore(byte[] key) {
        if ( parkedFloor == null || parkedAtEnd )
            return false;
        int length = this.key.limit();
        int mismatch = Arrays.mismatch(keyBytes, 0, length, key, 0, key.length);
        return mismatch >= key.length / 2 && mismatch < Math.min(length, key.length)
            && Byte.compareUnsigned(keyBytes[mismatch], key[mismatch]) < 0;
    }

    /** Whether the cursor is at an entry; if not, it is past the end. */
    final boolean isValid() {
        if ( atEntry() )
            return true;
        try { iterator.status(); }
        catch (RocksDBException ex) { throw QuadRocksException.wrap(ex); }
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
