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

import java.util.Arrays;
import java.util.List;

/**
 * What a transaction remembers of a range it has scanned: after the range has
 * been asked for twice, the stored entries in it, if they are few.
 * <p>
 * A join asks for the same range again and again when the term it probes with
 * repeats from one solution to the next, or does not depend on the solution at
 * all. The stored entries do not change during a transaction, so the entries
 * of a small range can be replayed from memory, with no seek and no steps.
 */
final class RangeMemo {

    /** Ranges with more stored entries than this are not remembered. */
    static final int MAX_ENTRIES = 64;

    private final byte[] lower, upper;
    private int requests = 1;
    private boolean tooLarge = false;

    // The entries, once recorded. The values are null if they were not read.
    private byte[][] keys = null;
    private byte[][] values = null;

    RangeMemo(byte[] lower, byte[] upper) {
        this.lower = lower;
        this.upper = upper;
    }

    boolean isFor(byte[] lower, byte[] upper) {
        return Arrays.equals(this.lower, lower) && Arrays.equals(this.upper, upper);
    }

    void requested() {
        requests++;
    }

    /** Whether the entries can be replayed, for a scan that does or does not want the values. */
    boolean canReplay(boolean withValues) {
        return keys != null && ( ! withValues || values != null );
    }

    int size()              { return keys.length; }
    byte[] key(int i)       { return keys[i]; }
    byte[] value(int i)     { return values == null ? null : values[i]; }

    /**
     * Whether a scan of the range should record the stored entries it reads: when the range
     * is being repeated, and has not turned out to be large or been recorded already.
     * Scans of one range can overlap, so each records for itself and reports at its end.
     */
    boolean shouldRecord(boolean withValues) {
        return requests >= 2 && ! tooLarge && ! canReplay(withValues);
    }

    /** A scan found more stored entries in the range than are worth remembering. */
    void tooLarge() {
        tooLarge = true;
    }

    /** A scan read every stored entry of the range: these are they, with their values or null. */
    void remember(List<byte[]> keys, List<byte[]> values) {
        this.keys = keys.toArray(new byte[0][]);
        this.values = values == null ? null : values.toArray(new byte[0][]);
    }
}
