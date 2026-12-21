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
import com.atomgraph.quadrocks.store.RocksTxn;

/**
 * Bulk loading for QuadRocks datasets.
 * <p>
 * The data is added in large write transactions, each of which is committed by
 * writing its changes as sorted files that RocksDB takes in directly. That is
 * faster than a normal commit and leaves the data closer to its final layout.
 * <p>
 * A transaction is held on the heap until it is committed, so it ends after a number
 * of triples and quads ({@link #BATCH_SIZE}) or when the index entries and new terms
 * it holds reach a number of bytes ({@link #BATCH_BYTES}), whichever comes first. The
 * second limit is what bounds the memory of a load with long literals. The heap a
 * batch takes is several times its bytes: the objects that hold them, and the terms in
 * the node cache. Both limits can be given, for a small heap.
 * <p>
 * <b>A bulk load is not a transaction.</b> Other transactions see the data
 * arrive in steps. If the load fails or the JVM stops part way through, the
 * indexes may not agree with each other, and the dataset can not be connected
 * again: delete it and reload. Use it to build a dataset, not to update one that
 * can not be rebuilt.
 */
public final class QuadRocksLoader {
    private QuadRocksLoader() {}

    /** Triples and quads per transaction, at most. A transaction is held on the heap, at very roughly 400 bytes per triple. */
    public static final int BATCH_SIZE = 500_000;

    /**
     * Bytes of index entries and new terms per transaction, at most: 256 MB. Half a million quads
     * with short terms are about 150 MB, so this limit ends a transaction only when the terms are long.
     */
    public static final long BATCH_BYTES = 256L * 1024 * 1024;

    /** Load files or URLs of any RDF syntax into a QuadRocks dataset; returns the number of triples and quads read. */
    public static long load(DatasetGraph dataset, String... sources) {
        return load(dataset, BATCH_SIZE, BATCH_BYTES, sources);
    }

    /**
     * Load files or URLs of any RDF syntax into a QuadRocks dataset, in transactions of at most
     * {@code maxQuads} triples and quads and about {@code maxBytes} bytes of index entries and new
     * terms; returns the number of triples and quads read.
     */
    public static long load(DatasetGraph dataset, int maxQuads, long maxBytes, String... sources) {
        Loader loader = new Loader(dataset, maxQuads, maxBytes);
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
        return stream(dataset, BATCH_SIZE, BATCH_BYTES);
    }

    /**
     * A destination for a bulk load, as {@link #stream(DatasetGraph)}, in transactions of at most
     * {@code maxQuads} triples and quads and about {@code maxBytes} bytes of index entries and new
     * terms: a transaction ends after the triple or quad that reaches either limit.
     */
    public static StreamRDF stream(DatasetGraph dataset, int maxQuads, long maxBytes) {
        return new Loader(dataset, maxQuads, maxBytes);
    }

    private static final class Loader implements StreamRDF {
        private final DatasetGraph dataset;
        private final RocksTransactions transactions;
        private final int maxQuads;
        private final long maxBytes;
        private long count = 0;
        // Of the transaction in progress.
        private RocksTxn txn;
        private int added;

        Loader(DatasetGraph dataset, int maxQuads, long maxBytes) {
            if ( maxQuads < 1 || maxBytes < 1 )
                throw new IllegalArgumentException("Limits of a batch must be positive: " + maxQuads + " quads, " + maxBytes + " bytes");
            this.dataset = dataset;
            this.maxQuads = maxQuads;
            this.maxBytes = maxBytes;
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
            txn = transactions.current();
            txn.commitByIngest();
            added = 0;
        }

        private void commit() {
            try {
                dataset.commit();
            } finally {
                dataset.end();
            }
        }

        private void added() {
            count++;
            if ( ++added >= maxQuads || txn.changedBytes() >= maxBytes ) {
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
