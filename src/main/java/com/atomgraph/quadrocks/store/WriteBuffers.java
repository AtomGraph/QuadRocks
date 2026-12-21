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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.rocksdb.Cache;
import org.rocksdb.WriteBufferManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The write buffers (memtables) of all the databases of the JVM, kept within one limit together.
 * <p>
 * Each column family has write buffers of its own, up to two of 64 MB, and a database has about
 * fifteen column families. A write buffer is written to a file when it is full, and a database that
 * is written to a little at a time and then left idle keeps what it holds in memory. Without a
 * common limit, the memory the write buffers take grows with the number of databases.
 * <p>
 * Two things keep them within the limit:
 * <ul>
 * <li>RocksDB's {@link WriteBufferManager}, one for the JVM, whose memory is charged to the shared
 * block cache: when the total is over the limit, a write flushes a write buffer of the database it
 * writes to. It can only flush the database being written, though, not the idle ones.</li>
 * <li>So, every second, the write buffers of all open databases are added up and, if they are over
 * the limit, those of the databases that hold the most are flushed, to half the limit.</li>
 * </ul>
 */
final class WriteBuffers {

    private WriteBuffers() {}

    private static final Logger LOG = LoggerFactory.getLogger(WriteBuffers.class);

    private static final long CHECK_MILLIS = 1000;

    private static WriteBufferManager manager = null;
    private static long limit;
    private static final Set<RocksDatabase> databases = ConcurrentHashMap.newKeySet();

    /** The write buffer manager for every database; created with the limit when first asked for. */
    static synchronized WriteBufferManager manager(Cache cache, long defaultLimit) {
        if ( manager == null ) {
            limit = Long.getLong(RocksDatabase.WRITE_BUFFER_PROPERTY, defaultLimit);
            manager = new WriteBufferManager(limit, cache);
            ScheduledExecutorService checker = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "QuadRocks write buffers");
                thread.setDaemon(true);
                return thread;
            });
            checker.scheduleWithFixedDelay(WriteBuffers::check, CHECK_MILLIS, CHECK_MILLIS, TimeUnit.MILLISECONDS);
        }
        return manager;
    }

    static synchronized long limit() {
        return limit;
    }

    static void opened(RocksDatabase database) {
        databases.add(database);
    }

    static void closed(RocksDatabase database) {
        databases.remove(database);
    }

    /** If the write buffers of all databases are over the limit, flush the largest ones. */
    static void check() {
        try {
            long total = 0;
            List<Map.Entry<RocksDatabase, Long>> sizes = new ArrayList<>();
            for ( RocksDatabase database : databases ) {
                long size = database.writeBufferBytes();
                if ( size > 0 ) {
                    sizes.add(Map.entry(database, size));
                    total += size;
                }
            }
            long max = limit();
            if ( total <= max )
                return;
            sizes.sort(Map.Entry.<RocksDatabase, Long>comparingByValue(Comparator.reverseOrder()));
            for ( Map.Entry<RocksDatabase, Long> entry : sizes ) {
                if ( total <= max / 2 )
                    break;
                entry.getKey().flushWriteBuffers();
                total -= entry.getValue();
            }
        } catch (RuntimeException ex) {
            LOG.warn("Failed to flush write buffers", ex);
        }
    }
}
