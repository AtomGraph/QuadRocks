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
package com.atomgraph.quadrocks.assembler;

import static org.apache.jena.sparql.util.graph.GraphUtils.exactlyOneProperty;
import static org.apache.jena.sparql.util.graph.GraphUtils.getAsStringValue;
import static com.atomgraph.quadrocks.assembler.VocabQuadRocks.pLocation;
import static com.atomgraph.quadrocks.assembler.VocabQuadRocks.pUnionDefaultGraph;

import org.apache.jena.assembler.Assembler;
import org.apache.jena.assembler.exceptions.AssemblerException;
import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.assembler.AssemblerUtils;
import org.apache.jena.sparql.core.assembler.DatasetAssembler;
import org.apache.jena.tdb2.TDB2;
import com.atomgraph.quadrocks.QuadRocksFactory;

/**
 * Assembler for QuadRocks datasets:
 * <pre>
 * PREFIX quadrocks: &lt;https://w3id.org/atomgraph/quadrocks#&gt;
 *
 * &lt;#dataset&gt; a quadrocks:Dataset ;
 *     quadrocks:location "/path/to/DB" ;
 *     quadrocks:unionDefaultGraph true .   # optional
 * </pre>
 * Descriptions with the same location give the same dataset. Context settings
 * ({@code ja:context}) are applied to the dataset.
 */
public class DatasetAssemblerQuadRocks extends DatasetAssembler {

    @Override
    public DatasetGraph createDataset(Assembler a, Resource root) {
        if ( ! exactlyOneProperty(root, pLocation) )
            throw new AssemblerException(root, "Exactly one quadrocks:location is required");
        DatasetGraph dsg = QuadRocksFactory.connectDatasetGraph(Location.create(getAsStringValue(root, pLocation)));

        if ( root.hasProperty(pUnionDefaultGraph) ) {
            RDFNode value = root.getProperty(pUnionDefaultGraph).getObject();
            if ( ! value.isLiteral() )
                throw new AssemblerException(root, "quadrocks:unionDefaultGraph must be true or false: " + value);
            // QuadRocks queries run on the TDB2 engine, which is what reads this setting.
            dsg.getContext().set(TDB2.symUnionDefaultGraph, value.asLiteral().getBoolean());
        }
        AssemblerUtils.mergeContext(root, dsg.getContext());
        return dsg;
    }
}
