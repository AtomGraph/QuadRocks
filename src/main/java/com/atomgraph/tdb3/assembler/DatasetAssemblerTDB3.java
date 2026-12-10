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
package com.atomgraph.tdb3.assembler;

import static org.apache.jena.sparql.util.graph.GraphUtils.exactlyOneProperty;
import static org.apache.jena.sparql.util.graph.GraphUtils.getAsStringValue;
import static com.atomgraph.tdb3.assembler.VocabTDB3.pLocation;
import static com.atomgraph.tdb3.assembler.VocabTDB3.pUnionDefaultGraph;

import org.apache.jena.assembler.Assembler;
import org.apache.jena.assembler.exceptions.AssemblerException;
import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.assembler.AssemblerUtils;
import org.apache.jena.sparql.core.assembler.DatasetAssembler;
import org.apache.jena.tdb2.TDB2;
import com.atomgraph.tdb3.TDB3Factory;

/**
 * Assembler for TDB3 datasets:
 * <pre>
 * PREFIX tdb3: &lt;https://w3id.org/atomgraph/tdb3#&gt;
 *
 * &lt;#dataset&gt; a tdb3:DatasetTDB3 ;
 *     tdb3:location "/path/to/DB" ;
 *     tdb3:unionDefaultGraph true .   # optional
 * </pre>
 * Descriptions with the same location give the same dataset. Context settings
 * ({@code ja:context}) are applied to the dataset.
 */
public class DatasetAssemblerTDB3 extends DatasetAssembler {

    @Override
    public DatasetGraph createDataset(Assembler a, Resource root) {
        if ( ! exactlyOneProperty(root, pLocation) )
            throw new AssemblerException(root, "Exactly one tdb3:location is required");
        DatasetGraph dsg = TDB3Factory.connectDatasetGraph(Location.create(getAsStringValue(root, pLocation)));

        if ( root.hasProperty(pUnionDefaultGraph) ) {
            RDFNode value = root.getProperty(pUnionDefaultGraph).getObject();
            if ( ! value.isLiteral() )
                throw new AssemblerException(root, "tdb3:unionDefaultGraph must be true or false: " + value);
            // TDB3 queries run on the TDB2 engine, which is what reads this setting.
            dsg.getContext().set(TDB2.symUnionDefaultGraph, value.asLiteral().getBoolean());
        }
        AssemblerUtils.mergeContext(root, dsg.getContext());
        return dsg;
    }
}
