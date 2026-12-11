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

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.Set;
import java.util.stream.Stream;

import org.apache.jena.arq.junit.Scripts;
import org.apache.jena.arq.junit.manifest.ManifestEntry;
import org.apache.jena.arq.junit.manifest.TestMaker;
import org.apache.jena.arq.junit.sparql.SparqlTests;
import org.apache.jena.query.ARQ;
import org.apache.jena.query.Dataset;
import org.apache.jena.sparql.expr.E_Function;
import org.apache.jena.sparql.expr.NodeValue;
import org.apache.jena.system.Txn;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.TestFactory;

/**
 * SPARQL query evaluation tests, driven by the test manifests of Apache Jena:
 * the TDB2 scripts, the ARQ scripts, and the W3C SPARQL test suites.
 * <p>
 * The manifests and their data are unpacked from the Jena source release by the
 * build, which passes their locations in system properties. Without those
 * properties (for example, when run from an IDE) the tests are skipped.
 */
public class TestScripts {

    private static final String testingARQ = System.getProperty("quadrocks.testing.arq");
    private static final String testingTDB2 = System.getProperty("quadrocks.testing.tdb2");

    /**
     * Tests, by name or URI, whose expected results TDB does not produce. TDB2 gives
     * the same results as QuadRocks for every one of them: they come from the layers
     * shared with TDB2, not from the storage. The same tests differ when each
     * runs on a dataset of its own, so sharing one dataset here is not the cause.
     */
    private static final Set<String> tdbVariances = Set.of(
        // Numbers, booleans and dates are stored as values, so their original lexical form is not kept.
        "boolean-false-canonical", "boolean-true-canonical", "boolean-EBV-canonical",
        "open-eq-01", "str-1", "str-2", "sameTerm-simple", "sameTerm-eq", "sameTerm-not-eq",
        "Equality 1-1 -- graph", "Equality 1-2 -- graph", "Numbers: Distinct", "All: Distinct",
        // "Group-1" of SPARQL 1.2, by URI: SPARQL 1.1 has a test of the same name, which passes.
        "https://w3c.github.io/rdf-tests/sparql/sparql12/grouping/manifest#group01",
        // A named graph exists only while it has triples.
        "COUNT: no GROUP BY inside of GRAPH",
        "VALUES inside GRAPH binding the same variable as the graph name",
        "outer GRAPH operator does not affect MINUS disjointness",
        // Not investigated; TDB2 differs in the same way.
        "BNODE(str)");

    private static boolean isTDBVariance(ManifestEntry entry) {
        // Not every entry has a URI or a name, and Set.of rejects null.
        return Stream.of(entry.getName(), entry.getURI()).anyMatch(x -> x != null && tdbVariances.contains(x));
    }

    private static Dataset dataset;

    @BeforeAll
    public static void beforeClass() {
        ARQ.setNormalMode();
        NodeValue.VerboseWarnings = false;
        E_Function.WarnOnUnknownFunction = false;
        dataset = QuadRocksFactory.createDataset();
    }

    @AfterAll
    public static void afterClass() {
        NodeValue.VerboseWarnings = true;
        E_Function.WarnOnUnknownFunction = true;
        QuadRocksFactory.release(dataset);
    }

    /** Every test runs on the one dataset, emptied first. */
    private static Dataset emptyDataset() {
        Txn.executeWrite(dataset, () -> dataset.asDatasetGraph().clear());
        return dataset;
    }

    private static Stream<DynamicNode> tests(String directory, String manifest, String namePrefix) {
        assumeTrue(directory != null, "Location of the Jena test manifests is not set");
        TestMaker testMaker = entry -> isTDBVariance(entry)
            ? null
            : SparqlTests.makeSPARQLTestExecOnly(entry, TestScripts::emptyDataset);
        return Scripts.manifestTestFactory(directory + "/" + manifest, namePrefix, testMaker);
    }

    @TestFactory
    @DisplayName("TDB2 scripts")
    public Stream<DynamicNode> tdb2() {
        return tests(testingTDB2, "manifest.ttl", "QuadRocks-");
    }

    @TestFactory
    @DisplayName("ARQ scripts")
    public Stream<DynamicNode> arq() {
        return tests(testingARQ, "ARQ/manifest-arq.ttl", "QuadRocks-ARQ-");
    }

    @TestFactory
    @DisplayName("SPARQL 1.0")
    public Stream<DynamicNode> sparql10() {
        return tests(testingARQ, "rdf-tests-cg/sparql/sparql10/manifest-evaluation.ttl", "QuadRocks-SPARQL10-");
    }

    @TestFactory
    @DisplayName("SPARQL 1.1")
    public Stream<DynamicNode> sparql11() {
        return tests(testingARQ, "rdf-tests-cg/sparql/sparql11/manifest-sparql11-query.ttl", "QuadRocks-SPARQL11-");
    }

    @TestFactory
    @DisplayName("SPARQL 1.2")
    public Stream<DynamicNode> sparql12() {
        return tests(testingARQ, "rdf-tests-cg/sparql/sparql12/manifest.ttl", "QuadRocks-SPARQL12-");
    }
}
