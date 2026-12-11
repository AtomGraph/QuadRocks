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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.jena.assembler.exceptions.AssemblerException;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.query.Dataset;
import org.apache.jena.rdfconnection.RDFConnection;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.exec.QueryExec;
import org.apache.jena.sparql.exec.RowSetOps;
import org.apache.jena.sparql.sse.SSE;
import org.apache.jena.system.Txn;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.atomgraph.quadrocks.QuadRocksFactory;

public class TestAssemblerQuadRocks {

    private static final String PREFIXES = """
        PREFIX quadrocks:   <https://w3id.org/atomgraph/quadrocks#>
        PREFIX ja:     <http://jena.hpl.hp.com/2005/11/Assembler#>
        PREFIX fuseki: <http://jena.apache.org/fuseki#>
        """;

    private static Path write(Path dir, String name, String description) throws IOException {
        return Files.writeString(dir.resolve(name), PREFIXES + description);
    }

    private static long count(DatasetGraph dsg, String query) {
        return Txn.calculateRead(dsg, () -> RowSetOps.count(QueryExec.dataset(dsg).query(query).select()));
    }

    @Test
    public void assembleOnDisk(@TempDir Path dir) throws IOException {
        Path db = dir.resolve("DB");
        Path file = write(dir, "assembler.ttl", "<#dataset> a quadrocks:Dataset ; quadrocks:location '" + db.toUri().getPath() + "' .");
        Dataset dataset = QuadRocksFactory.assembleDataset(file.toString());
        DatasetGraph dsg = dataset.asDatasetGraph();
        try {
            assertTrue(QuadRocksFactory.isQuadRocks(dsg));
            Txn.executeWrite(dsg, () -> dsg.add(SSE.parseQuad("(:g :s :p :o)")));
            assertEquals(1, count(dsg, "SELECT * { GRAPH ?g { ?s ?p ?o } }"));
            // The same location is the same dataset.
            assertSame(dsg, QuadRocksFactory.assembleDataset(file.toString()).asDatasetGraph());
            assertTrue(Files.exists(db.resolve("CURRENT")));
        } finally {
            QuadRocksFactory.release(dsg);
        }
    }

    @Test
    public void assembleInMemoryWithUnionDefaultGraph(@TempDir Path dir) throws IOException {
        Path file = write(dir, "assembler.ttl",
                          "<#dataset> a quadrocks:Dataset ; quadrocks:location '--mem--' ; quadrocks:unionDefaultGraph true .");
        DatasetGraph dsg = QuadRocksFactory.assembleDataset(file.toString()).asDatasetGraph();
        try {
            Txn.executeWrite(dsg, () -> {
                dsg.add(SSE.parseQuad("(:g1 :s :p :o)"));
                dsg.add(SSE.parseQuad("(:g2 :s :p :o)"));
            });
            // The default graph of a query is the union of the named graphs, without repeats.
            assertEquals(1, count(dsg, "SELECT * { ?s ?p ?o }"));
        } finally {
            QuadRocksFactory.release(dsg);
        }
    }

    @Test
    public void locationIsRequired(@TempDir Path dir) throws IOException {
        Path file = write(dir, "assembler.ttl", "<#dataset> a quadrocks:Dataset .");
        assertThrows(AssemblerException.class, () -> QuadRocksFactory.assembleDataset(file.toString()));
    }

    /** A Fuseki server configured with a QuadRocks dataset: update and query over HTTP, then restart on the same data. */
    @Test
    public void fuseki(@TempDir Path dir) throws IOException {
        Path db = dir.resolve("DB");
        Path config = write(dir, "config.ttl", """
            <#service> a fuseki:Service ;
                fuseki:name "ds" ;
                fuseki:endpoint [ fuseki:operation fuseki:query ] ;
                fuseki:endpoint [ fuseki:operation fuseki:update ] ;
                fuseki:endpoint [ fuseki:operation fuseki:gsp-rw ] ;
                fuseki:dataset <#dataset> .
            <#dataset> a quadrocks:Dataset ; quadrocks:location '%s' .
            """.formatted(db.toUri().getPath()));

        FusekiServer server = FusekiServer.create().port(0).parseConfigFile(config.toString()).start();
        DatasetGraph dsg = server.getDataAccessPointRegistry().get("/ds").getDataService().getDataset();
        try ( RDFConnection conn = RDFConnection.connect("http://localhost:" + server.getPort() + "/ds") ) {
            conn.update("PREFIX : <http://example/> INSERT DATA { :s :p 1, 2 . GRAPH :g { :s :p 3 } }");
            conn.update("PREFIX : <http://example/> DELETE WHERE { :s :p 2 }");
            conn.queryResultSet("SELECT (count(*) AS ?c) { { ?s ?p ?o } UNION { GRAPH ?g { ?s ?p ?o } } }",
                                results -> assertEquals(2, results.next().getLiteral("c").getInt()));
            assertEquals(1, conn.fetch("http://example/g").size());
        } finally {
            server.stop();
            QuadRocksFactory.release(dsg);
        }

        // The data is there for a new server on the same directory.
        FusekiServer server2 = FusekiServer.create().port(0).parseConfigFile(config.toString()).start();
        DatasetGraph dsg2 = server2.getDataAccessPointRegistry().get("/ds").getDataService().getDataset();
        try ( RDFConnection conn = RDFConnection.connect("http://localhost:" + server2.getPort() + "/ds") ) {
            assertTrue(conn.queryAsk("PREFIX : <http://example/> ASK { :s :p 1 . GRAPH :g { :s :p 3 } }"));
        } finally {
            server2.stop();
            QuadRocksFactory.release(dsg2);
        }
    }
}
