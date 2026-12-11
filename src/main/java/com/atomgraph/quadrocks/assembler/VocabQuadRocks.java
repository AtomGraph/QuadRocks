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

import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.sparql.core.assembler.AssemblerUtils;
import com.atomgraph.quadrocks.QuadRocks;

/** The assembler vocabulary of QuadRocks. */
public final class VocabQuadRocks {
    private VocabQuadRocks() {}

    public static final String NS = QuadRocks.namespace;

    /** The type of a QuadRocks dataset description. */
    public static final Resource tDataset = ResourceFactory.createResource(NS + "Dataset");

    /** The database directory, or {@code "--mem--"} for a dataset held in memory. */
    public static final Property pLocation = ResourceFactory.createProperty(NS + "location");

    /** Whether the default graph of a query is the union of the named graphs. */
    public static final Property pUnionDefaultGraph = ResourceFactory.createProperty(NS + "unionDefaultGraph");

    private static boolean initialized = false;

    /** Register the QuadRocks dataset assembler with Jena. */
    public static synchronized void init() {
        if ( initialized )
            return;
        initialized = true;
        AssemblerUtils.registerDataset(tDataset, new DatasetAssemblerQuadRocks());
    }
}
