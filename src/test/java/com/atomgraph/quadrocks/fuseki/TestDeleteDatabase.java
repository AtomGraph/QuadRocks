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

package com.atomgraph.quadrocks.fuseki;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.jena.fuseki.main.FusekiMain;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.main.runner.FusekiRunner;
import org.apache.jena.rdfconnection.RDFConnection;
import org.apache.jena.sparql.core.DatasetGraph;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.atomgraph.quadrocks.QuadRocksFactory;

/**
 * Datasets added and deleted with Fuseki's admin operation ({@code /$/datasets}): the database of a
 * QuadRocks dataset that Fuseki created is deleted with it, as Fuseki does for TDB2; others are kept.
 */
public class TestDeleteDatabase {

    private static final HttpClient http = HttpClient.newHttpClient();

    @TempDir
    Path dir;
    private Path base;
    private FusekiServer server;
    private DatasetGraph unmanaged;

    @BeforeEach
    public void start() throws IOException {
        base = Files.createDirectories(dir.resolve("run"));
        // The admin operation creates a dataset from a template, by type. As an application that
        // stores its datasets with QuadRocks: the "tdb2" template made a QuadRocks dataset, kept in
        // the server's databases area as TDB2's would be; and the "tdb" one, for the test, a
        // QuadRocks dataset kept elsewhere.
        Path templates = Files.createDirectories(base.resolve("templates"));
        Files.writeString(templates.resolve("config-tdb2"), template("{FUSEKI_BASE}/databases/{NAME}"));
        Files.writeString(templates.resolve("config-tdb"), template("{FUSEKI_BASE}/elsewhere/{NAME}"));
        // Fuseki keeps the place of the server's access control file in a system property.
        System.clearProperty("FUSEKI_SHIRO");
        // As the full server with the UI and the admin operations, and the modules found on the
        // classpath, which include QuadRocks's.
        FusekiServer.Builder builder = FusekiMain.builder(FusekiRunner.fmodsServerUI(), "--adminArea=" + base, "--port=0");
        // A dataset Fuseki did not create from a configuration of its own, in its databases area.
        unmanaged = QuadRocksFactory.connectDatasetGraph(base.resolve("databases/fixed").toString());
        builder.add("/fixed", unmanaged);
        server = builder.port(0).build().start();
    }

    @AfterEach
    public void stop() {
        server.stop();
        unmanaged.close();
    }

    private String url(String path) {
        return "http://localhost:" + server.getPort() + path;
    }

    private int send(HttpRequest.Builder request) throws IOException, InterruptedException {
        return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static String template(String location) {
        return """
            PREFIX fuseki:    <http://jena.apache.org/fuseki#>
            PREFIX quadrocks: <https://w3id.org/atomgraph/quadrocks#>
            <#service> a fuseki:Service ;
                fuseki:name "{NAME}" ;
                fuseki:endpoint [ fuseki:operation fuseki:query ] ;
                fuseki:endpoint [ fuseki:operation fuseki:update ] ;
                fuseki:dataset <#dataset> .
            <#dataset> a quadrocks:Dataset ; quadrocks:location "%s" .
            """.formatted(location);
    }

    /** Add a dataset with the admin operation, from the template for {@code type}. */
    private void create(String name, String type) throws IOException, InterruptedException {
        int status = send(HttpRequest.newBuilder(URI.create(url("/$/datasets")))
                              .header("Content-Type", "application/x-www-form-urlencoded")
                              .POST(HttpRequest.BodyPublishers.ofString("dbName=" + name + "&dbType=" + type)));
        assertEquals(200, status);
    }

    private int delete(String name) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(URI.create(url("/$/datasets/" + name))).DELETE());
    }

    private void insert(String name) {
        try ( RDFConnection conn = RDFConnection.connect(url("/" + name)) ) {
            conn.update("INSERT DATA { <http://example/s> <http://example/p> 1 }");
        }
    }

    private boolean isEmpty(String name) {
        try ( RDFConnection conn = RDFConnection.connect(url("/" + name)) ) {
            return ! conn.queryAsk("ASK { ?s ?p ?o }");
        }
    }

    @Test
    public void deletedWithTheDataset() throws Exception {
        Path location = base.resolve("databases/tenant1");
        create("tenant1", "tdb2");
        insert("tenant1");
        assertFalse(isEmpty("tenant1"));
        assertTrue(Files.exists(location.resolve("CURRENT")));

        assertEquals(200, delete("tenant1"));
        assertFalse(Files.exists(location));

        // The same name again is a new, empty dataset.
        create("tenant1", "tdb2");
        assertTrue(isEmpty("tenant1"));
        insert("tenant1");
        assertFalse(isEmpty("tenant1"));
        assertEquals(200, delete("tenant1"));
        assertFalse(Files.exists(location));
    }

    @Test
    public void keptWhenElsewhere() throws Exception {
        // Fuseki created the configuration, but the database is not where Fuseki keeps its own.
        // Its folder is created with the missing one above it.
        Path location = base.resolve("elsewhere/tenant2");
        create("tenant2", "tdb");
        insert("tenant2");
        assertEquals(200, delete("tenant2"));
        assertTrue(Files.exists(location.resolve("CURRENT")));

        // Released: it can be opened again, with its data.
        create("tenant2", "tdb");
        assertFalse(isEmpty("tenant2"));
        assertEquals(200, delete("tenant2"));
    }

    @Test
    public void keptWhenNotCreatedByFuseki() throws Exception {
        insert("fixed");
        assertEquals(200, delete("fixed"));
        assertTrue(Files.exists(base.resolve("databases/fixed/CURRENT")));
    }
}
