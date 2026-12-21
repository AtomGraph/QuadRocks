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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.dboe.sys.Names;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.query.TxnType;
import org.apache.jena.riot.system.StreamRDF;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.sparql.exec.QueryExec;
import org.apache.jena.sparql.exec.RowSetOps;
import org.apache.jena.sparql.sse.SSE;
import org.apache.jena.system.Txn;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.atomgraph.quadrocks.store.RocksTransactions;

public class TestQuadRocksLoader {

    private static final Node p = SSE.parseNode(":p");

    private static Node subject(int i) {
        return NodeFactory.createURI("http://example/s" + i);
    }

    private static long count(DatasetGraph dsg, String query) {
        return Txn.calculateRead(dsg, () -> RowSetOps.count(QueryExec.dataset(dsg).query(query).select()));
    }

    /** More than one batch, so the load takes several commits. */
    private static void loadTriples(DatasetGraph dsg, int n) {
        StreamRDF loader = QuadRocksLoader.stream(dsg);
        loader.start();
        loader.prefix("ex", "http://example/");
        for ( int i = 0; i < n; i++ )
            loader.triple(Triple.create(subject(i), p, SSE.parseNode(Integer.toString(i % 1000))));
        loader.quad(SSE.parseQuad("(:g :s :p 'in a named graph')"));
        loader.finish();
    }

    @Test
    public void loadInMemory() {
        DatasetGraph dsg = QuadRocksFactory.createDatasetGraph();
        try {
            int n = QuadRocksLoader.BATCH_SIZE + 1000;
            loadTriples(dsg, n);
            assertEquals(n, count(dsg, "SELECT * { ?s ?p ?o }"));
            assertEquals(1, count(dsg, "SELECT * { GRAPH ?g { ?s ?p ?o } }"));
            assertEquals(n / 1000, count(dsg, "PREFIX : <http://example/> SELECT * { ?s :p 7 }"));
            assertEquals(1, count(dsg, "PREFIX : <http://example/> SELECT * { :s" + (n - 1) + " ?p ?o }"));
            Txn.executeRead(dsg, () -> assertEquals("http://example/", dsg.prefixes().get("ex")));
        } finally {
            QuadRocksFactory.release(dsg);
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
        DatasetGraph dsg = QuadRocksFactory.connectDatasetGraph(location);
        assertEquals(2, QuadRocksLoader.load(dsg, data.toString()));
        // Loaded data and ordinary transactions mix: new terms get fresh NodeIds.
        Txn.executeWrite(dsg, () -> dsg.add(SSE.parseQuad("(_ :s :p 'after the load')")));
        Txn.executeWrite(dsg, () -> dsg.delete(SSE.parseQuad("(_ :s :p '1')")));
        QuadRocksFactory.optimize(dsg);
        assertTrue(Files.exists(dir.resolve("DB").resolve(Names.optStats)));
        QuadRocksFactory.release(dsg);

        DatasetGraph dsg2 = QuadRocksFactory.connectDatasetGraph(location);
        try {
            Txn.executeRead(dsg2, () -> {
                assertEquals(2, Iter.count(dsg2.find()));
                assertTrue(dsg2.contains(SSE.parseQuad("(_ :s :p 'after the load')")));
                assertTrue(dsg2.contains(SSE.parseQuad("(:g :s :p '2')")));
            });
        } finally {
            QuadRocksFactory.release(dsg2);
        }
    }

    @Test
    public void repeatedTriplesInOneBatch() {
        DatasetGraph dsg = QuadRocksFactory.createDatasetGraph();
        try {
            StreamRDF loader = QuadRocksLoader.stream(dsg);
            loader.start();
            // Each of 1000 triples, three times over.
            for ( int i = 0; i < 3000; i++ )
                loader.triple(Triple.create(subject(i % 1000), p, subject((i % 1000) % 7)));
            loader.finish();
            assertEquals(1000, count(dsg, "SELECT * { ?s ?p ?o }"));
            assertEquals(7, count(dsg, "SELECT DISTINCT ?o { ?s ?p ?o }"));
        } finally {
            QuadRocksFactory.release(dsg);
        }
    }

    /** What another thread sees committed, while the load is in progress on this one. */
    private static long committed(DatasetGraph dsg) {
        return CompletableFuture.supplyAsync(() -> count(dsg, "SELECT * { ?s ?p ?o }")).join();
    }

    /** A batch ends when the bytes it holds reach the limit, however few triples that is. */
    @Test
    public void batchEndsAtByteLimit() {
        DatasetGraph dsg = QuadRocksFactory.createDatasetGraph();
        try {
            String text = "x".repeat(10_000);
            // Far more triples than are loaded, and room for about five of these literals.
            StreamRDF loader = QuadRocksLoader.stream(dsg, 1_000_000, 50_000);
            loader.start();
            for ( int i = 0; i < 4; i++ )
                loader.triple(Triple.create(subject(i), p, NodeFactory.createLiteralString(i + text)));
            assertEquals(0, committed(dsg));
            for ( int i = 4; i < 23; i++ )
                loader.triple(Triple.create(subject(i), p, NodeFactory.createLiteralString(i + text)));
            long seen = committed(dsg);
            assertTrue(seen >= 15 && seen < 23, "committed during the load: " + seen);
            loader.finish();
            assertEquals(23, committed(dsg));
            assertEquals(23, count(dsg, "SELECT DISTINCT ?o { ?s ?p ?o }"));
        } finally {
            QuadRocksFactory.release(dsg);
        }
    }

    /** A batch ends at the number of triples given, and short terms stay far from the byte limit. */
    @Test
    public void batchEndsAtQuadLimit() {
        DatasetGraph dsg = QuadRocksFactory.createDatasetGraph();
        try {
            StreamRDF loader = QuadRocksLoader.stream(dsg, 10, QuadRocksLoader.BATCH_BYTES);
            loader.start();
            for ( int i = 0; i < 25; i++ )
                loader.triple(Triple.create(subject(i), p, subject(i + 1)));
            assertEquals(20, committed(dsg));
            loader.finish();
            assertEquals(25, committed(dsg));
            assertThrows(IllegalArgumentException.class, () -> QuadRocksLoader.stream(dsg, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> QuadRocksLoader.stream(dsg, 1, 0));
        } finally {
            QuadRocksFactory.release(dsg);
        }
    }

    /** A transaction that commits as a bulk load does still sees and can change what it has written. */
    @Test
    public void bulkTransactionReadsItsOwnWrites() {
        DatasetGraph dsg = QuadRocksFactory.createDatasetGraph();
        try {
            Txn.executeWrite(dsg, () -> dsg.add(SSE.parseQuad("(_ :s0 :p 0)")));
            dsg.begin(TxnType.WRITE);
            RocksTransactions.of(dsg).current().commitByIngest();
            for ( int i = 1; i <= 100; i++ )
                dsg.add(Quad.defaultGraphIRI, subject(i), p, SSE.parseNode(Integer.toString(i)));
            assertEquals(101, Iter.count(dsg.find()));
            assertTrue(dsg.contains(Quad.defaultGraphIRI, subject(50), p, SSE.parseNode("50")));
            dsg.delete(Quad.defaultGraphIRI, subject(50), p, SSE.parseNode("50"));
            dsg.delete(SSE.parseQuad("(_ :s0 :p 0)"));
            dsg.add(Quad.defaultGraphIRI, subject(101), p, SSE.parseNode("101"));
            assertEquals(100, Iter.count(dsg.find()));
            // And again after more writes, some of them to keys already written.
            dsg.add(Quad.defaultGraphIRI, subject(101), p, SSE.parseNode("101"));
            dsg.add(Quad.defaultGraphIRI, subject(50), p, SSE.parseNode("50"));
            assertEquals(101, Iter.count(dsg.find()));
            dsg.commit();
            dsg.end();
            Txn.executeRead(dsg, () -> {
                assertEquals(101, Iter.count(dsg.find()));
                assertFalse(dsg.contains(SSE.parseQuad("(_ :s0 :p 0)")));
                assertTrue(dsg.contains(Quad.defaultGraphIRI, subject(50), p, SSE.parseNode("50")));
            });
            assertEquals(1, count(dsg, "PREFIX : <http://example/> SELECT * { ?s :p 101 }"));
        } finally {
            QuadRocksFactory.release(dsg);
        }
    }

    @Test
    public void unfinishedLoadIsDetected(@TempDir Path dir) {
        String location = dir.toString();
        DatasetGraph dsg = QuadRocksFactory.connectDatasetGraph(location);
        StreamRDF loader = QuadRocksLoader.stream(dsg);
        loader.start();
        loader.triple(Triple.create(subject(1), p, subject(2)));
        // The load is abandoned: no finish().
        dsg.abort();
        dsg.end();
        QuadRocksFactory.release(dsg);
        QuadRocksException ex = assertThrows(QuadRocksException.class, () -> QuadRocksFactory.connectDatasetGraph(location));
        assertTrue(ex.getMessage().contains("bulk load"));
    }

    @Test
    public void loaderRequiresQuadRocks() {
        DatasetGraph other = org.apache.jena.sparql.core.DatasetGraphFactory.createTxnMem();
        assertThrows(QuadRocksException.class, () -> QuadRocksLoader.stream(other));
        assertThrows(QuadRocksException.class, () -> QuadRocksFactory.optimize(other));
    }
}
