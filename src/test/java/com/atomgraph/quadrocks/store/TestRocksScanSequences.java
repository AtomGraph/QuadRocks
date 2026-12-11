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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.atlas.lib.Bytes;
import org.apache.jena.dboe.base.record.Record;
import org.apache.jena.dboe.base.record.RecordFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Scans that follow each other on one index. A scan may start from where an
 * earlier one left its cursor, without a seek; whatever the sequence of scans,
 * each must return exactly the entries in its range.
 */
public class TestRocksScanSequences {

    private static final RecordFactory factory = new RecordFactory(Long.BYTES, 0);

    private final RocksTestStore store = new RocksTestStore("index");
    private final RocksRangeIndex index = store.index("index", factory);
    /** The keys that should be in the index. */
    private final TreeSet<Long> model = new TreeSet<>();

    @AfterEach
    public void closeStore() {
        store.close();
    }

    private static Record record(long key) {
        return factory.create(Bytes.packLong(key));
    }

    private void insert(long key) {
        index.insert(record(key));
        model.add(key);
    }

    private void delete(long key) {
        index.delete(record(key));
        model.remove(key);
    }

    /** Scan [lower, upper), reading at most {@code limit} entries before closing, and check what was read. */
    private void scan(long lower, long upper, int limit) {
        List<Long> expected = new ArrayList<>(lower < upper ? model.subSet(lower, upper) : List.of());
        if ( expected.size() > limit )
            expected = expected.subList(0, limit);
        var iterator = index.iterator(record(lower), record(upper));
        List<Long> actual = new ArrayList<>();
        while ( actual.size() < limit && iterator.hasNext() )
            actual.add(Bytes.getLong(iterator.next().getKey()));
        Iter.close(iterator);
        assertEquals(expected, actual, "scan [" + lower + ", " + upper + ") limit " + limit);
    }

    @Test
    public void adjacentRangesInOrder() {
        for ( long key = 0; key < 1000; key += 3 )
            insert(key);
        store.commitAndBegin();
        for ( long lower = 0; lower < 1100; lower += 10 )
            scan(lower, lower + 10, Integer.MAX_VALUE);
    }

    @Test
    public void rangesWithGapsAndRepeats() {
        for ( long key = 100; key < 200; key++ )
            insert(key);
        store.commitAndBegin();
        scan(0, 50, Integer.MAX_VALUE);       // before the first key: the cursor stops at 100
        scan(60, 70, Integer.MAX_VALUE);      // still before it
        scan(100, 110, Integer.MAX_VALUE);
        scan(110, 120, Integer.MAX_VALUE);    // starts where the last one ended
        scan(110, 120, Integer.MAX_VALUE);    // the same again: behind the cursor now
        scan(115, 125, Integer.MAX_VALUE);
        scan(190, 300, Integer.MAX_VALUE);    // runs off the end
        scan(300, 400, Integer.MAX_VALUE);    // past the end
        scan(150, 160, Integer.MAX_VALUE);    // back from the end
        scan(170, 160, Integer.MAX_VALUE);    // empty: bounds the wrong way round
        scan(160, 175, Integer.MAX_VALUE);    // in the range the empty one skipped
    }

    private void lookup(long key) {
        assertEquals(model.contains(key), index.contains(record(key)), "contains " + key);
    }

    /** The same ranges again and again, as a join does when the term it probes with repeats. */
    @Test
    public void repeatedRanges() {
        for ( long key = 0; key < 400; key += 2 )
            insert(key);
        store.commitAndBegin();
        for ( int i = 0; i < 6; i++ ) {
            scan(100, 120, Integer.MAX_VALUE);          // small: remembered after the second time
            scan(200, 400, Integer.MAX_VALUE);          // too large to remember
            scan(100, 120, 3);                          // closed early
            scan(301, 302, Integer.MAX_VALUE);          // empty
            scan(500, 600, Integer.MAX_VALUE);          // past the end
        }
        // Changes made by the transaction show through a remembered range.
        insert(101);
        delete(110);
        for ( int i = 0; i < 3; i++ )
            scan(100, 120, Integer.MAX_VALUE);
        // Once committed, they are stored entries, and nothing is remembered from before.
        store.commitAndBegin();
        for ( int i = 0; i < 3; i++ )
            scan(100, 120, Integer.MAX_VALUE);
    }

    /** Lookups in runs of ascending keys, as a join makes for the objects of one subject after another. */
    @Test
    public void lookupSequences() {
        Random random = new Random(5);
        for ( int i = 0; i < 3000; i++ )
            insert(random.nextInt(20_000));
        store.commitAndBegin();
        long key = 0;
        for ( int i = 0; i < 200_000; i++ ) {
            // Mostly small steps forward, present and absent keys alike; sometimes a jump, forward or back.
            int kind = random.nextInt(100);
            if ( kind < 80 )
                key += random.nextInt(8);
            else if ( kind < 95 )
                key += random.nextInt(2000);
            else
                key = random.nextInt(21_000);
            if ( key > 21_000 )
                key = 0;
            lookup(key);
            if ( random.nextInt(1000) == 0 )
                insert(random.nextInt(20_000));
            if ( random.nextInt(1000) == 0 && ! model.isEmpty() )
                delete(model.ceiling((long)random.nextInt((int)(model.last() + 1))));
            if ( random.nextInt(5000) == 0 )
                store.commitAndBegin();
            // A scan now and then, sharing the column family with the lookups.
            if ( random.nextInt(200) == 0 )
                scan(key, key + random.nextInt(50), Integer.MAX_VALUE);
        }
    }

    /** Lookups that ascend but are far apart: following them does not pay, and the answers stay right. */
    @Test
    public void sparseAscendingLookups() {
        for ( long key = 0; key < 200_000; key += 7 )
            insert(key);
        store.commitAndBegin();
        for ( long key = 0; key < 200_000; key += 131 )
            lookup(key);
    }

    @Test
    public void randomSequences() {
        Random random = new Random(11);
        for ( int i = 0; i < 400; i++ )
            insert(random.nextInt(2000));
        store.commitAndBegin();
        long position = 0;
        for ( int i = 0; i < 5000; i++ ) {
            // Mostly moving forward in small steps, as the probes of a join do; sometimes anywhere.
            long lower = random.nextInt(10) == 0 ? random.nextInt(2100) : position + random.nextInt(4);
            long upper = lower + random.nextInt(12) - 1;
            int limit = random.nextInt(5) == 0 ? random.nextInt(3) : Integer.MAX_VALUE;
            scan(lower, upper, limit);
            position = upper > 2100 ? 0 : Math.max(lower, upper);
            // Changes made by this transaction are merged into later scans.
            if ( random.nextInt(50) == 0 )
                insert(random.nextInt(2000));
            if ( random.nextInt(50) == 0 && ! model.isEmpty() )
                delete(model.ceiling((long)random.nextInt((int)(model.last() + 1))));
            if ( random.nextInt(500) == 0 )
                store.commitAndBegin();
        }
    }
}
