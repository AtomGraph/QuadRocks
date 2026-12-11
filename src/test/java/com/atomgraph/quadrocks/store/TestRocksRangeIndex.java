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
import org.apache.jena.dboe.index.RangeIndex;
import org.apache.jena.dboe.index.testlib.AbstractTestRangeIndex;
import org.apache.jena.dboe.test.RecordLib;
import org.junit.jupiter.api.AfterEach;

public class TestRocksRangeIndex extends AbstractTestRangeIndex {

    private RocksTestStore store;

    @AfterEach
    public void closeStore() {
        if ( store != null )
            store.close();
    }

    @Override
    protected RangeIndex makeRangeIndex(int order, int minRecords) {
        closeStore();
        store = new RocksTestStore("index");
        return store.index("index", new RecordFactory(RecordLib.TestRecordLength, 0));
    }
}
