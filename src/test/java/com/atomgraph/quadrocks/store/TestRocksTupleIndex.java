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

import org.apache.jena.atlas.lib.tuple.TupleMap;
import org.apache.jena.dboe.base.record.RecordFactory;
import org.apache.jena.tdb2.store.NodeId;
import org.apache.jena.tdb2.store.tupletable.AbstractTestTupleIndex;
import org.apache.jena.tdb2.store.tupletable.TupleIndex;
import org.apache.jena.tdb2.store.tupletable.TupleIndexRecord;
import org.junit.jupiter.api.AfterEach;

public class TestRocksTupleIndex extends AbstractTestTupleIndex {

    private static final RecordFactory factory = new RecordFactory(3 * NodeId.SIZE, 0);

    private RocksTestStore store;

    @AfterEach
    public void closeStore() {
        if ( store != null )
            store.close();
    }

    @Override
    protected TupleIndex create(String description) {
        closeStore();
        store = new RocksTestStore(description);
        return new TupleIndexRecord(3, TupleMap.create("SPO", description), description, factory,
                                    store.index(description, factory));
    }
}
