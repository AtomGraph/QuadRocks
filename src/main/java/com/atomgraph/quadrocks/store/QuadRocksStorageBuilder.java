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

package com.atomgraph.quadrocks.store;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.apache.jena.atlas.lib.tuple.TupleMap;
import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.dboe.base.record.RecordFactory;
import org.apache.jena.dboe.trans.bplustree.BPlusTree;
import org.apache.jena.dboe.transaction.txn.TransactionCoordinator;
import org.apache.jena.dboe.transaction.txn.TransactionListener;
import org.apache.jena.dboe.transaction.txn.TransactionalBase;
import org.apache.jena.dboe.transaction.txn.TransactionalSystem;
import org.apache.jena.dboe.transaction.txn.journal.Journal;
import org.apache.jena.sparql.engine.main.QC;
import org.apache.jena.sparql.engine.optimizer.reorder.ReorderTransformation;
import org.apache.jena.sys.JenaSystem;
import org.apache.jena.tdb2.params.StoreParams;
import org.apache.jena.tdb2.solver.OpExecutorTDB2;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import org.apache.jena.tdb2.store.NodeId;
import org.apache.jena.tdb2.store.QuadTable;
import org.apache.jena.tdb2.store.StoragePrefixesTDB;
import org.apache.jena.tdb2.store.StorageTDB;
import org.apache.jena.tdb2.store.TripleTable;
import org.apache.jena.tdb2.store.nodetable.NodeTable;
import org.apache.jena.tdb2.store.nodetable.NodeTableCache;
import org.apache.jena.tdb2.store.nodetable.NodeTableInline;
import org.apache.jena.tdb2.store.nodetupletable.NodeTupleTable;
import org.apache.jena.tdb2.store.nodetupletable.NodeTupleTableConcrete;
import org.apache.jena.tdb2.store.nodetupletable.NodeTupleTableWrapper;
import org.apache.jena.tdb2.store.tupletable.TupleIndex;
import org.apache.jena.tdb2.store.tupletable.TupleIndexRecord;
import org.apache.jena.tdb2.sys.DatabaseOps;
import org.apache.jena.tdb2.sys.SystemTDB;

/**
 * Builds a QuadRocks dataset: the TDB2 dataset structure (triple, quad and prefix
 * tables over tuple indexes and node tables), with each {@link BPlusTree} and
 * node file of TDB2 replaced by a RocksDB column family.
 * <p>
 * The result is a {@link DatasetGraphTDB}, so the TDB2 query engine, graph views
 * and prefix handling apply to it unchanged.
 * <p>
 * {@link StoreParams} supplies the index layout and the node cache sizes; its
 * block and file settings do not apply.
 */
public final class QuadRocksStorageBuilder {

    static { JenaSystem.init(); }

    /** Suffix of the column family holding the terms of a node table; the hash index has the bare name. */
    private static final String NODE_DATA_SUFFIX = "-data";

    /**
     * The index layout of QuadRocks: the TDB2 indexes, and predicate-subject (PSO) ones as well.
     * <p>
     * A pattern with the predicate fixed is scanned through PSO, in subject order, and
     * so are the probes of a join on the subject. Those probes are then in key order,
     * and a probe that follows another in key order costs a step, not a seek (see
     * {@link RocksCursor#parkedFor}): the join is in effect a merge of two sorted ranges.
     * <p>
     * PSGO does the same for a join inside {@code GRAPH ?g}: scan and probes are both in
     * order of subject and then graph. It comes before the other predicate-subject indexes
     * because the first of equals is used. PSOG serves the union of the named graphs, for
     * which PSGO can not be used (see {@link RankedTupleIndex}).
     * <p>
     * The primary index stays first, and the preference for PSO is expressed by
     * {@link RankedTupleIndex}, which explains why.
     */
    public static final StoreParams DEFAULT_PARAMS = StoreParams.builder("QuadRocks")
        .tripleIndexes(new String[] { "SPO", "PSO", "POS", "OSP" })
        .quadIndexes(new String[] { "GSPO", "PSGO", "GPSO", "GPOS", "GOSP", "SPOG", "PSOG", "POSG", "OSPG" })
        .build();

    /** Whether an index is in predicate-subject order, by its name. */
    private static boolean isPredicateSubject(String indexName) {
        return indexName.contains("PS");
    }

    /**
     * Open the dataset at {@code location}, creating it if the location is empty.
     *
     * @param params index layout and cache sizes, or null for {@link #DEFAULT_PARAMS}; an
     *     existing database opened with null keeps the indexes it has
     * @param reorderTransform basic graph pattern optimizer, or null to choose as TDB2 does:
     *     by statistics if the location has a statistics file, otherwise by fixed rules
     */
    public static DatasetGraphTDB build(Location location, StoreParams params, ReorderTransformation reorderTransform) {
        if ( params == null )
            params = existingLayout(location, DEFAULT_PARAMS);
        if ( reorderTransform == null && ! location.isMem() )
            // As TDB2: from the statistics file in the location if there is one.
            reorderTransform = DatabaseOps.chooseReorderTransformation(location);
        if ( reorderTransform == null )
            reorderTransform = SystemTDB.getDefaultReorderTransform();

        RocksDatabase database = RocksDatabase.open(location, columnFamilies(params));
        RocksTransactions transactions = new RocksTransactions(database);
        // RocksDB has its own write-ahead log; the coordinator's journal stays empty.
        TransactionCoordinator coordinator = new TransactionCoordinator(Journal.create(Location.mem()));
        TransactionalSystem txnSystem = new TransactionalBase(coordinator);

        QuadRocksStorageBuilder builder = new QuadRocksStorageBuilder(transactions, txnSystem, params);
        StorageTDB storage = builder.buildStorage();
        StoragePrefixesTDB prefixes = builder.buildPrefixes(coordinator::shutdown);

        coordinator.add(transactions);
        builder.listeners.forEach(coordinator::addListener);
        coordinator.start();

        DatasetGraphTDB dsg = new DatasetGraphTDB(location, params, reorderTransform, storage, prefixes, txnSystem);
        transactions.attachTo(dsg);
        QC.setFactory(dsg.getContext(), OpExecutorTDB2.OpExecFactoryTDB);
        return dsg;
    }

    /** {@code params} without the indexes that an existing database at {@code location} lacks. */
    private static StoreParams existingLayout(Location location, StoreParams params) {
        Set<String> existing = RocksDatabase.existingColumnFamilies(location);
        if ( existing.isEmpty() )
            return params;
        return StoreParams.builder("QuadRocks", params)
            .tripleIndexes(Stream.of(params.getTripleIndexes()).filter(existing::contains).toArray(String[]::new))
            .quadIndexes(Stream.of(params.getQuadIndexes()).filter(existing::contains).toArray(String[]::new))
            .build();
    }

    private static List<String> columnFamilies(StoreParams params) {
        Stream<String> indexes = Stream.of(params.getTripleIndexes(), params.getQuadIndexes(), params.getPrefixIndexes())
            .flatMap(Stream::of);
        Stream<String> nodeTables = Stream.of(params.getNodeTableBaseName(), params.getPrefixTableBaseName())
            .flatMap(name -> Stream.of(name, name + NODE_DATA_SUFFIX));
        return Stream.concat(indexes, nodeTables).toList();
    }

    private final RocksTransactions transactions;
    private final TransactionalSystem txnSystem;
    private final StoreParams params;
    private final List<TransactionListener> listeners = new ArrayList<>();

    private QuadRocksStorageBuilder(RocksTransactions transactions, TransactionalSystem txnSystem, StoreParams params) {
        this.transactions = transactions;
        this.txnSystem = txnSystem;
        this.params = params;
    }

    private StorageTDB buildStorage() {
        NodeTable nodeTable = buildNodeTable(params.getNodeTableBaseName(),
                                             params.getNode2NodeIdCacheSize(),
                                             params.getNodeId2NodeCacheSize(),
                                             params.getNodeMissCacheSize());
        TripleTable tripleTable = new TripleTable(buildTupleIndexes(params.getPrimaryIndexTriples(), params.getTripleIndexes()),
                                                  nodeTable);
        QuadTable quadTable = new QuadTable(buildTupleIndexes(params.getPrimaryIndexQuads(), params.getQuadIndexes()),
                                            nodeTable);
        return new StorageTDB(txnSystem, tripleTable, quadTable);
    }

    /**
     * @param onClose run when the dataset is closed. {@link DatasetGraphTDB#close()} closes the prefix
     *     table last, and only {@link DatasetGraphTDB#shutdown()} would otherwise release the database.
     */
    private StoragePrefixesTDB buildPrefixes(Runnable onClose) {
        NodeTable nodeTable = buildNodeTable(params.getPrefixTableBaseName(),
                                             params.getPrefixNode2NodeIdCacheSize(),
                                             params.getPrefixNodeId2NodeCacheSize(),
                                             params.getPrefixNodeMissCacheSize());
        String primary = params.getPrimaryIndexPrefix();
        TupleIndex[] indexes = buildTupleIndexes(primary, params.getPrefixIndexes());
        NodeTupleTable table = new NodeTupleTableWrapper(new NodeTupleTableConcrete(primary.length(), indexes, nodeTable)) {
            @Override
            public void close() {
                try {
                    super.close();
                } finally {
                    onClose.run();
                }
            }
        };
        return new StoragePrefixesTDB(txnSystem, table);
    }

    private TupleIndex[] buildTupleIndexes(String primary, String[] names) {
        return Stream.of(names).map(name -> buildTupleIndex(primary, name)).toArray(TupleIndex[]::new);
    }

    private TupleIndex buildTupleIndex(String primary, String name) {
        TupleMap tupleMap = TupleMap.create(primary, name);
        RecordFactory factory = new RecordFactory(NodeId.SIZE * tupleMap.length(), 0);
        TupleIndex index = new TupleIndexRecord(primary.length(), tupleMap, name, factory, buildRangeIndex(factory, name));
        return new RankedTupleIndex(index, isPredicateSubject(name));
    }

    /** The tables above do not use the results of insert and delete, so writes are unchecked. */
    private RocksRangeIndex buildRangeIndex(RecordFactory factory, String name) {
        return new RocksRangeIndex(transactions, transactions.getDatabase().columnFamily(name), factory, false);
    }

    /** A node table with the TDB2 layers on top: a cache, then inlining of values into NodeIds. */
    private NodeTable buildNodeTable(String name, int nodeToIdCacheSize, int idToNodeCacheSize, int missCacheSize) {
        RecordFactory factory = new RecordFactory(SystemTDB.LenNodeHash, SystemTDB.SizeOfNodeId);
        NodeTable nodeTable = new RocksNodeTable(transactions,
                                                 transactions.getDatabase().columnFamily(name + NODE_DATA_SUFFIX),
                                                 buildRangeIndex(factory, name));
        nodeTable = NodeTableCache.create(nodeTable, nodeToIdCacheSize, idToNodeCacheSize, missCacheSize,
                                          params.getNodeCacheInitialCapacityFactor());
        // The cache must drop the terms of an aborted transaction.
        if ( nodeTable instanceof NodeTableCache cache )
            listeners.add(cache);
        return NodeTableInline.create(nodeTable);
    }
}
