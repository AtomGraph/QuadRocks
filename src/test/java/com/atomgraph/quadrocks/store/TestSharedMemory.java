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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.system.Txn;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.atomgraph.quadrocks.QuadRocksFactory;

/**
 * The memory of RocksDB is shared by all the databases of the JVM: one block cache, and one limit
 * for the write buffers of all of them, charged to the cache. Run in a JVM of its own with small
 * sizes (see the surefire configuration), since both are set once per JVM.
 */
public class TestSharedMemory {

    private static final int DATABASES = 40;
    private static final int TRANSACTIONS = 10;
    private static final int QUADS = 500;

    @Test
    public void sharedLimits(@TempDir Path dir) throws InterruptedException {
        long cacheSize = Long.getLong(RocksDatabase.BLOCK_CACHE_PROPERTY, -1);
        long writeBufferSize = Long.getLong(RocksDatabase.WRITE_BUFFER_PROPERTY, -1);
        assumeTrue(cacheSize > 0 && writeBufferSize > 0, "Run with both sizes set");
        assertEquals(cacheSize, RocksDatabase.blockCacheSize());
        assertEquals(writeBufferSize, RocksDatabase.writeBufferSize());

        List<DatasetGraph> datasets = new ArrayList<>();
        try {
            for ( int i = 0 ; i < DATABASES ; i++ )
                datasets.add(QuadRocksFactory.connectDatasetGraph(dir.resolve("db" + i).toString()));

            for ( int t = 0 ; t < TRANSACTIONS ; t++ ) {
                for ( int i = 0 ; i < DATABASES ; i++ ) {
                    DatasetGraph dsg = datasets.get(i);
                    int round = t;
                    Txn.executeWrite(dsg, () -> {
                        for ( int k = 0 ; k < QUADS ; k++ ) {
                            Node g = NodeFactory.createURI("http://example/g" + round);
                            Node s = NodeFactory.createURI("http://example/s" + round + "-" + k);
                            dsg.add(g, s, NodeFactory.createURI("http://example/p"),
                                    NodeFactory.createLiteralString("A literal of some length, " + round + "-" + k + ", as most are."));
                        }
                    });
                }
            }

            // Every database uses the one cache.
            for ( DatasetGraph dsg : datasets )
                assertEquals(cacheSize, RocksDatabase.of(dsg).numberProperty("rocksdb.block-cache-capacity", false));

            // The write buffers of all databases together are brought within the limit, by flushes that
            // run in the background: wait for them. Without the limit, these writes leave about 170 MB
            // in write buffers.
            long total = memTables(datasets);
            for ( int wait = 0 ; wait < 600 && total > writeBufferSize ; wait++ ) {
                Thread.sleep(100);
                total = memTables(datasets);
            }
            // More was written than the limit: even compressed in files, it is larger.
            long stored = 0;
            for ( DatasetGraph dsg : datasets )
                stored += RocksDatabase.of(dsg).numberProperty("rocksdb.total-sst-files-size", true);
            assertTrue(stored > writeBufferSize, "Write more: " + stored);
            assertTrue(total <= writeBufferSize,
                       "Write buffers of all databases: " + total + " bytes, limit " + writeBufferSize);
        } finally {
            datasets.forEach(QuadRocksFactory::release);
        }
    }

    /** The memory of the write buffers of all the databases. */
    private static long memTables(List<DatasetGraph> datasets) {
        long total = 0;
        for ( DatasetGraph dsg : datasets )
            total += RocksDatabase.of(dsg).numberProperty("rocksdb.cur-size-all-mem-tables", true);
        return total;
    }
}
