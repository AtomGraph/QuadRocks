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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

import org.apache.jena.atlas.io.IO;
import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.graph.Node;
import org.apache.jena.query.TxnType;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.sparql.exec.QueryExec;
import org.apache.jena.sparql.exec.RowSetOps;
import org.apache.jena.sparql.exec.UpdateExec;
import org.apache.jena.sparql.sse.SSE;
import org.apache.jena.system.Txn;
import org.apache.jena.tdb2.sys.TDBInternal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** End-to-end behaviour of a QuadRocks dataset: data, queries, transactions, persistence. */
public class TestQuadRocks {

    private static final Node g1 = SSE.parseNode(":g1");
    private static final Node g2 = SSE.parseNode(":g2");
    private static final Node s = SSE.parseNode(":s");
    private static final Node p = SSE.parseNode(":p");
    private static final Node q = SSE.parseNode(":q");

    private final DatasetGraph dsg = QuadRocksFactory.createDatasetGraph();

    @AfterEach
    public void release() {
        QuadRocksFactory.release(dsg);
    }

    private static long count(DatasetGraph dsg, String query) {
        return Txn.calculateRead(dsg, () -> RowSetOps.count(QueryExec.dataset(dsg).query(query).select()));
    }

    private static Node node(String string) {
        return SSE.parseNode(string);
    }

    @Test
    public void isTDBDataset() {
        assertTrue(QuadRocksFactory.isQuadRocks(dsg));
        // The TDB2 query engine is the one that executes queries.
        assertTrue(TDBInternal.isBackedByTDB(dsg));
    }

    @Test
    public void addFindDelete() {
        Txn.executeWrite(dsg, () -> {
            dsg.add(Quad.defaultGraphIRI, s, p, node("1"));
            dsg.add(g1, s, p, node("'abc'"));
            dsg.add(g1, s, p, node("'abc'@en"));
        });
        Txn.executeRead(dsg, () -> {
            assertTrue(dsg.contains(Quad.defaultGraphIRI, s, p, node("1")));
            assertTrue(dsg.contains(g1, s, p, node("'abc'@en")));
            assertFalse(dsg.contains(g2, s, p, node("'abc'")));
            assertEquals(3, Iter.count(dsg.find()));
            assertEquals(2, Iter.count(dsg.find(g1, Node.ANY, Node.ANY, Node.ANY)));
        });
        Txn.executeWrite(dsg, () -> dsg.delete(g1, s, p, node("'abc'")));
        Txn.executeRead(dsg, () -> {
            assertFalse(dsg.contains(g1, s, p, node("'abc'")));
            assertEquals(2, Iter.count(dsg.find()));
        });
    }

    @Test
    public void query() {
        Txn.executeWrite(dsg, () -> {
            for ( int i = 0; i < 100; i++ ) {
                Node x = node(":x" + i);
                dsg.add(Quad.defaultGraphIRI, x, p, node(Integer.toString(i)));
                dsg.add(Quad.defaultGraphIRI, x, q, node(":x" + (i + 1)));
            }
        });
        assertEquals(200, count(dsg, "SELECT * { ?s ?p ?o }"));
        assertEquals(1, count(dsg, "PREFIX : <http://example/> SELECT * { :x7 :p ?o }"));
        // Join
        assertEquals(99, count(dsg, "PREFIX : <http://example/> SELECT * { ?a :q ?b . ?b :p ?v }"));
        // Filter on a value held inline in the NodeId
        assertEquals(10, count(dsg, "PREFIX : <http://example/> SELECT * { ?a :p ?v FILTER(?v < 10) }"));
        // Path
        assertEquals(100, count(dsg, "PREFIX : <http://example/> SELECT * { :x0 :q+ ?b }"));
    }

    @Test
    public void namedGraphsAndUnionGraph() {
        Txn.executeWrite(dsg, () -> {
            dsg.add(g1, s, p, node("1"));
            dsg.add(g2, s, p, node("1"));
            dsg.add(g2, s, p, node("2"));
        });
        assertEquals(0, count(dsg, "SELECT * { ?s ?p ?o }"));
        assertEquals(3, count(dsg, "SELECT * { GRAPH ?g { ?s ?p ?o } }"));
        assertEquals(2, count(dsg, "SELECT DISTINCT ?g { GRAPH ?g { } }"));
        assertEquals(1, count(dsg, "PREFIX : <http://example/> SELECT * { GRAPH :g1 { ?s ?p ?o } }"));
        // The union graph does not repeat a triple that is in two graphs.
        assertEquals(2, count(dsg, "SELECT * { GRAPH <urn:x-arq:UnionGraph> { ?s ?p ?o } }"));
    }

    /**
     * The same triples in several graphs, read as a union with every combination of bound terms:
     * TDB relies on the index to bring equal triples together, which PSGO does not.
     */
    @Test
    public void unionGraphIsDistinct() {
        Txn.executeWrite(dsg, () -> {
            for ( String g : new String[] { ":g1", ":g2", ":g3" } )
                for ( String x : new String[] { ":a", ":b" } )
                    for ( String y : new String[] { ":p", ":q" } )
                        for ( String z : new String[] { "1", "2" } )
                            dsg.add(node(g), node(x), node(y), node(z));
        });
        String[] terms = { "?s", "?p", "?o" };
        String[] bound = { ":a", ":p", "1" };
        for ( int mask = 0; mask < 8; mask++ ) {
            StringBuilder pattern = new StringBuilder();
            Node[] find = new Node[3];
            for ( int i = 0; i < 3; i++ ) {
                boolean isBound = (mask & (1 << i)) != 0;
                pattern.append(isBound ? bound[i] : terms[i]).append(' ');
                find[i] = isBound ? node(bound[i]) : Node.ANY;
            }
            long triples = 8 >> Integer.bitCount(mask);
            String prefix = "PREFIX : <http://example/> SELECT * { GRAPH ";
            assertEquals(triples, count(dsg, prefix + "<urn:x-arq:UnionGraph> { " + pattern + "} }"), pattern.toString());
            assertEquals(3 * triples, count(dsg, prefix + "?g { " + pattern + "} }"), pattern.toString());
            assertEquals(triples, Txn.calculateRead(dsg, () -> Iter.count(dsg.getUnionGraph().find(find[0], find[1], find[2]))),
                         pattern.toString());
        }
        // Joins, in which the later patterns have their terms bound by the earlier ones.
        String join = "{ ?s :p ?x ; :q ?y } }";
        assertEquals(8, count(dsg, "PREFIX : <http://example/> SELECT * { GRAPH <urn:x-arq:UnionGraph> " + join));
        assertEquals(24, count(dsg, "PREFIX : <http://example/> SELECT * { GRAPH ?g " + join));
    }

    @Test
    public void update() {
        Txn.executeWrite(dsg, () -> {
            UpdateExec.dataset(dsg).update("PREFIX : <http://example/> INSERT DATA { :s :p 1, 2, 3 }").execute();
            UpdateExec.dataset(dsg).update("PREFIX : <http://example/> DELETE { ?s :p ?o } INSERT { ?s :q ?o } WHERE { ?s :p ?o FILTER(?o > 1) }").execute();
        });
        assertEquals(1, count(dsg, "PREFIX : <http://example/> SELECT * { ?s :p ?o }"));
        assertEquals(2, count(dsg, "PREFIX : <http://example/> SELECT * { ?s :q ?o }"));
        Txn.executeWrite(dsg, () -> UpdateExec.dataset(dsg).update("CLEAR ALL").execute());
        assertEquals(0, count(dsg, "SELECT * { ?s ?p ?o }"));
    }

    @Test
    public void prefixes() {
        Txn.executeWrite(dsg, () -> dsg.prefixes().add("ex", "http://example/"));
        Txn.executeRead(dsg, () -> assertEquals("http://example/", dsg.prefixes().get("ex")));
    }

    @Test
    public void writerSeesOwnChanges() {
        Txn.executeWrite(dsg, () -> dsg.add(Quad.defaultGraphIRI, s, q, node("0")));
        Txn.executeWrite(dsg, () -> {
            // Scans before, between and after the changes: each must see the state at that point.
            assertEquals(1, Iter.count(dsg.find()));
            dsg.add(Quad.defaultGraphIRI, s, p, node("1"));
            assertTrue(dsg.contains(Quad.defaultGraphIRI, s, p, node("1")));
            assertEquals(2, Iter.count(dsg.find()));
            dsg.delete(Quad.defaultGraphIRI, s, q, node("0"));
            assertEquals(1, Iter.count(dsg.find()));
            dsg.delete(Quad.defaultGraphIRI, s, p, node("1"));
            assertEquals(0, Iter.count(dsg.find()));
        });
    }

    @Test
    public void abortDiscardsChanges() {
        Txn.executeWrite(dsg, () -> dsg.add(Quad.defaultGraphIRI, s, p, node("1")));
        dsg.begin(TxnType.WRITE);
        dsg.add(Quad.defaultGraphIRI, s, p, node("'aborted'"));
        dsg.delete(Quad.defaultGraphIRI, s, p, node("1"));
        dsg.abort();
        dsg.end();
        Txn.executeRead(dsg, () -> {
            assertEquals(1, Iter.count(dsg.find()));
            assertTrue(dsg.contains(Quad.defaultGraphIRI, s, p, node("1")));
        });
        // The term of the aborted transaction is unknown, and a later term is stored correctly.
        Txn.executeWrite(dsg, () -> dsg.add(Quad.defaultGraphIRI, s, p, node("'later'")));
        Txn.executeRead(dsg, () -> {
            assertFalse(dsg.contains(Quad.defaultGraphIRI, s, p, node("'aborted'")));
            assertTrue(dsg.contains(Quad.defaultGraphIRI, s, p, node("'later'")));
            assertEquals(2, Iter.count(dsg.find()));
        });
    }

    @Test
    public void readerIsIsolatedFromLaterCommit() {
        Txn.executeWrite(dsg, () -> dsg.add(Quad.defaultGraphIRI, s, p, node("1")));
        dsg.begin(TxnType.READ);
        try {
            // Another thread commits while the read transaction is open.
            CompletableFuture.runAsync(() ->
                Txn.executeWrite(dsg, () -> dsg.add(Quad.defaultGraphIRI, s, p, node("'new term'")))).join();
            assertEquals(1, Iter.count(dsg.find()));
            assertFalse(dsg.contains(Quad.defaultGraphIRI, s, p, node("'new term'")));
        } finally {
            dsg.end();
        }
        Txn.executeRead(dsg, () -> assertEquals(2, Iter.count(dsg.find())));
    }

    @Test
    public void promote() {
        dsg.begin(TxnType.READ_PROMOTE);
        assertEquals(0, Iter.count(dsg.find()));
        dsg.add(Quad.defaultGraphIRI, s, p, node("1"));
        assertEquals(1, Iter.count(dsg.find()));
        dsg.commit();
        dsg.end();
        Txn.executeRead(dsg, () -> assertEquals(1, Iter.count(dsg.find())));
    }

    @Test
    public void accessOutsideTransactionIsRejected() {
        assertThrows(RuntimeException.class, () -> Iter.count(dsg.find()));
    }

    @Test
    public void persistent(@TempDir Path dir) {
        Location location = Location.create(dir.toString());
        DatasetGraph dsg1 = QuadRocksFactory.connectDatasetGraph(location);
        assertSame(dsg1, QuadRocksFactory.connectDatasetGraph(location));
        Txn.executeWrite(dsg1, () -> {
            dsg1.add(g1, s, p, node("'abc'"));
            dsg1.prefixes().add("ex", "http://example/");
        });
        QuadRocksFactory.release(dsg1);

        DatasetGraph dsg2 = QuadRocksFactory.connectDatasetGraph(location);
        try {
            Txn.executeRead(dsg2, () -> {
                assertTrue(dsg2.contains(g1, s, p, node("'abc'")));
                assertEquals("http://example/", dsg2.prefixes().get("ex"));
            });
            // New terms get NodeIds that do not clash with the stored ones.
            Txn.executeWrite(dsg2, () -> dsg2.add(g1, s, p, node("'def'")));
            QuadRocksFactory.compact(dsg2);
            assertEquals(2, count(dsg2, "SELECT * { GRAPH ?g { ?s ?p ?o } }"));
            assertEquals(1, count(dsg2, "SELECT * { GRAPH ?g { ?s ?p 'abc' } }"));
        } finally {
            QuadRocksFactory.release(dsg2);
        }
    }

    /** As TDB2: the folders above a new database's directory are created if they are missing. */
    @Test
    public void parentFoldersAreCreated(@TempDir Path dir) {
        Path path = dir.resolve("a/b/c/DB");
        DatasetGraph dsg1 = QuadRocksFactory.connectDatasetGraph(path.toString());
        try {
            Txn.executeWrite(dsg1, () -> dsg1.add(g1, s, p, node("'abc'")));
        } finally {
            QuadRocksFactory.release(dsg1);
        }
        assertTrue(Files.exists(path.resolve("CURRENT")));
        DatasetGraph dsg2 = QuadRocksFactory.connectDatasetGraph(path.toString());
        try {
            Txn.executeRead(dsg2, () -> assertTrue(dsg2.contains(g1, s, p, node("'abc'"))));
        } finally {
            QuadRocksFactory.release(dsg2);
        }
    }

    /**
     * Closing a dataset, as Fuseki does when it removes a service, releases its database: the
     * files are no longer held open, and connecting again opens the location afresh.
     */
    @Test
    public void closeReleasesDatabase(@TempDir Path dir) {
        Location location = Location.create(dir.resolve("DB").toString());
        DatasetGraph dsg1 = QuadRocksFactory.connectDatasetGraph(location);
        Txn.executeWrite(dsg1, () -> dsg1.add(g1, s, p, node("'abc'")));
        dsg1.close();
        dsg1.close();

        DatasetGraph dsg2 = QuadRocksFactory.connectDatasetGraph(location);
        try {
            assertNotSame(dsg1, dsg2);
            Txn.executeRead(dsg2, () -> assertTrue(dsg2.contains(g1, s, p, node("'abc'"))));
        } finally {
            QuadRocksFactory.release(dsg2);
        }

        // Released, the files can be deleted and the location is then a new, empty dataset.
        IO.deleteAll(dir.resolve("DB"));
        DatasetGraph dsg3 = QuadRocksFactory.connectDatasetGraph(location);
        try {
            Txn.executeRead(dsg3, () -> assertTrue(dsg3.isEmpty()));
        } finally {
            QuadRocksFactory.release(dsg3);
        }
    }
}
