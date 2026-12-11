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

import org.apache.jena.graph.Triple;
import org.apache.jena.query.TxnType;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.StreamRDF;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.Quad;
import com.atomgraph.quadrocks.store.RocksTransactions;

/**
 * Bulk loading for QuadRocks datasets.
 * <p>
 * The data is added in large write transactions, each of which is committed by
 * writing its changes as sorted files that RocksDB takes in directly. That is
 * faster than a normal commit and leaves the data closer to its final layout,
 * and it bounds the memory used whatever the size of the input.
 * <p>
 * <b>A bulk load is not a transaction.</b> Other transactions see the data
 * arrive in steps. If the load fails or the JVM stops part way through, the
 * indexes may not agree with each other, and the dataset can not be connected
 * again: delete it and reload. Use it to build a dataset, not to update one that
 * can not be rebuilt.
 */
public final class QuadRocksLoader {
    private QuadRocksLoader() {}

    /** Triples and quads per transaction. A transaction is held on the heap, at very roughly 400 bytes per triple. */
    public static final int BATCH_SIZE = 500_000;

    /** Load files or URLs of any RDF syntax into a QuadRocks dataset; returns the number of triples and quads read. */
    public static long load(DatasetGraph dataset, String... sources) {
        Loader loader = new Loader(dataset);
        // The parser calls start and finish, so each source is a bulk load of its own.
        for ( String source : sources )
            RDFParser.source(source).parse(loader);
        return loader.count;
    }

    /**
     * A destination for a bulk load into a QuadRocks dataset. The load begins with
     * {@link StreamRDF#start} and is complete when {@link StreamRDF#finish} returns;
     * all calls must be made on one thread.
     */
    public static StreamRDF stream(DatasetGraph dataset) {
        return new Loader(dataset);
    }

    private static final class Loader implements StreamRDF {
        private final DatasetGraph dataset;
        private final RocksTransactions transactions;
        private long count = 0;

        Loader(DatasetGraph dataset) {
            this.dataset = dataset;
            this.transactions = RocksTransactions.of(dataset);
            if ( transactions == null )
                throw new QuadRocksException("Not a QuadRocks dataset");
        }

        @Override
        public void start() {
            transactions.getDatabase().setBulkLoading(true);
            begin();
        }

        @Override
        public void finish() {
            commit();
            transactions.getDatabase().setBulkLoading(false);
        }

        private void begin() {
            dataset.begin(TxnType.WRITE);
            transactions.current().commitByIngest();
        }

        private void commit() {
            try {
                dataset.commit();
            } finally {
                dataset.end();
            }
        }

        private void added() {
            if ( ++count % BATCH_SIZE == 0 ) {
                commit();
                begin();
            }
        }

        @Override
        public void triple(Triple triple) {
            dataset.add(Quad.defaultGraphIRI, triple.getSubject(), triple.getPredicate(), triple.getObject());
            added();
        }

        @Override
        public void quad(Quad quad) {
            dataset.add(quad);
            added();
        }

        @Override
        public void prefix(String prefix, String iri) {
            dataset.prefixes().add(prefix, iri);
        }

        @Override
        public void base(String base) {}

        @Override
        public void version(String version) {}
    }
}
