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
package com.atomgraph.quadrocks.bench;

import org.apache.jena.graph.NodeFactory;
import org.apache.jena.riot.system.StreamRDF;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.Quad;
import com.atomgraph.quadrocks.QuadRocksFactory;
import com.atomgraph.quadrocks.QuadRocksLoader;

/**
 * Bulk loads quads of which every tenth has a long literal, to see what heap the loader needs
 * for long terms: run it with a small heap ({@code -Xmx1g -XX:+ExitOnOutOfMemoryError}) and see whether it ends.
 * <p>
 * Usage: {@code LoaderMemory <database directory> <quads> <characters of a long literal> [<quads per batch> <bytes per batch>]}
 */
public class LoaderMemory {

    public static void main(String... args) {
        java.util.Locale.setDefault(java.util.Locale.ROOT);
        DatasetGraph dsg = QuadRocksFactory.connectDatasetGraph(args[0]);
        int quads = Integer.parseInt(args[1]);
        String text = "x".repeat(Integer.parseInt(args[2]));
        StreamRDF loader = args.length > 3
            ? QuadRocksLoader.stream(dsg, Integer.parseInt(args[3]), Long.parseLong(args[4]))
            : QuadRocksLoader.stream(dsg);
        long start = System.nanoTime();
        loader.start();
        for ( int i = 0; i < quads; i++ )
            loader.quad(Quad.create(NodeFactory.createURI("https://example.org/g/" + i / 10),
                                    NodeFactory.createURI("https://example.org/s/" + i),
                                    NodeFactory.createURI("https://example.org/p"),
                                    NodeFactory.createLiteralString(i + (i % 10 == 0 ? text : ""))));
        loader.finish();
        System.out.printf("%,d quads loaded in %.1f s%n", quads, (System.nanoTime() - start) / 1e9);
        QuadRocksFactory.release(dsg);
        System.exit(0);
    }
}
