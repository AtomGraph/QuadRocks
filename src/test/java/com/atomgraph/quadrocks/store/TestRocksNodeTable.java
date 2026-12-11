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

import org.apache.jena.dboe.base.record.RecordFactory;
import org.apache.jena.tdb2.store.nodetable.AbstractTestNodeTable;
import org.apache.jena.tdb2.store.nodetable.NodeTable;
import org.apache.jena.tdb2.sys.SystemTDB;
import org.junit.jupiter.api.AfterEach;

/** The stored node table alone: no cache and no inlining above it. */
public class TestRocksNodeTable extends AbstractTestNodeTable {

    private RocksTestStore store;

    @AfterEach
    public void closeStore() {
        if ( store != null )
            store.close();
    }

    @Override
    protected NodeTable createEmptyNodeTable() {
        closeStore();
        store = new RocksTestStore("nodes", "nodes-data");
        RecordFactory factory = new RecordFactory(SystemTDB.LenNodeHash, SystemTDB.SizeOfNodeId);
        return new RocksNodeTable(store.transactions(),
                                  store.transactions().getDatabase().columnFamily("nodes-data"),
                                  store.index("nodes", factory));
    }
}
