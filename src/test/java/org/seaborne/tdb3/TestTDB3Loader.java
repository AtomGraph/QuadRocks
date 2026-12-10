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
package org.seaborne.tdb3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.dboe.sys.Names;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.system.StreamRDF;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.sparql.exec.QueryExec;
import org.apache.jena.sparql.exec.RowSetOps;
import org.apache.jena.sparql.sse.SSE;
import org.apache.jena.system.Txn;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class TestTDB3Loader {

    private static final Node p = SSE.parseNode(":p");

    private static Node subject(int i) {
        return NodeFactory.createURI("http://example/s" + i);
    }

    private static long count(DatasetGraph dsg, String query) {
        return Txn.calculateRead(dsg, () -> RowSetOps.count(QueryExec.dataset(dsg).query(query).select()));
    }

    /** More than one batch, so the load takes several commits. */
    private static void loadTriples(DatasetGraph dsg, int n) {
        StreamRDF loader = TDB3Loader.stream(dsg);
        loader.start();
        loader.prefix("ex", "http://example/");
        for ( int i = 0; i < n; i++ )
            loader.triple(Triple.create(subject(i), p, SSE.parseNode(Integer.toString(i % 1000))));
        loader.quad(SSE.parseQuad("(:g :s :p 'in a named graph')"));
        loader.finish();
    }

    @Test
    public void loadInMemory() {
        DatasetGraph dsg = TDB3Factory.createDatasetGraph();
        try {
            int n = TDB3Loader.BATCH_SIZE + 1000;
            loadTriples(dsg, n);
            assertEquals(n, count(dsg, "SELECT * { ?s ?p ?o }"));
            assertEquals(1, count(dsg, "SELECT * { GRAPH ?g { ?s ?p ?o } }"));
            assertEquals(n / 1000, count(dsg, "PREFIX : <http://example/> SELECT * { ?s :p 7 }"));
            assertEquals(1, count(dsg, "PREFIX : <http://example/> SELECT * { :s" + (n - 1) + " ?p ?o }"));
            Txn.executeRead(dsg, () -> assertEquals("http://example/", dsg.prefixes().get("ex")));
        } finally {
            TDB3Factory.release(dsg);
        }
    }

    @Test
    public void loadFileThenUpdateAndReopen(@TempDir Path dir) throws IOException {
        Path data = dir.resolve("data.nq");
        Files.writeString(data, """
            <http://example/s> <http://example/p> "1" .
            <http://example/s> <http://example/p> "2" <http://example/g> .
            """);
        String location = dir.resolve("DB").toString();
        DatasetGraph dsg = TDB3Factory.connectDatasetGraph(location);
        assertEquals(2, TDB3Loader.load(dsg, data.toString()));
        // Loaded data and ordinary transactions mix: new terms get fresh NodeIds.
        Txn.executeWrite(dsg, () -> dsg.add(SSE.parseQuad("(_ :s :p 'after the load')")));
        Txn.executeWrite(dsg, () -> dsg.delete(SSE.parseQuad("(_ :s :p '1')")));
        TDB3Factory.optimize(dsg);
        assertTrue(Files.exists(dir.resolve("DB").resolve(Names.optStats)));
        TDB3Factory.release(dsg);

        DatasetGraph dsg2 = TDB3Factory.connectDatasetGraph(location);
        try {
            Txn.executeRead(dsg2, () -> {
                assertEquals(2, Iter.count(dsg2.find()));
                assertTrue(dsg2.contains(SSE.parseQuad("(_ :s :p 'after the load')")));
                assertTrue(dsg2.contains(SSE.parseQuad("(:g :s :p '2')")));
            });
        } finally {
            TDB3Factory.release(dsg2);
        }
    }

    @Test
    public void unfinishedLoadIsDetected(@TempDir Path dir) {
        String location = dir.toString();
        DatasetGraph dsg = TDB3Factory.connectDatasetGraph(location);
        StreamRDF loader = TDB3Loader.stream(dsg);
        loader.start();
        loader.triple(Triple.create(subject(1), p, subject(2)));
        // The load is abandoned: no finish().
        dsg.abort();
        dsg.end();
        TDB3Factory.release(dsg);
        TDB3Exception ex = assertThrows(TDB3Exception.class, () -> TDB3Factory.connectDatasetGraph(location));
        assertTrue(ex.getMessage().contains("bulk load"));
    }

    @Test
    public void loaderRequiresTDB3() {
        DatasetGraph other = org.apache.jena.sparql.core.DatasetGraphFactory.createTxnMem();
        assertThrows(TDB3Exception.class, () -> TDB3Loader.stream(other));
        assertThrows(TDB3Exception.class, () -> TDB3Factory.optimize(other));
    }
}
