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

package com.atomgraph.quadrocks;

import org.apache.jena.query.Dataset;
import org.apache.jena.query.ReadWrite;
import org.apache.jena.sparql.core.AbstractTestDataset;
import org.junit.jupiter.api.AfterEach;

public class TestDatasetQuadRocks extends AbstractTestDataset {

    private Dataset dataset = null;

    @AfterEach
    public void after() {
        if ( dataset == null )
            return;
        dataset.abort();
        dataset.end();
        QuadRocksFactory.release(dataset);
    }

    @Override
    protected Dataset createDataset() {
        dataset = QuadRocksFactory.createDataset();
        dataset.begin(ReadWrite.WRITE);
        return dataset;
    }
}
