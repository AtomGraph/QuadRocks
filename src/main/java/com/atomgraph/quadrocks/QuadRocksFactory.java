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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.dboe.sys.Names;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.DatasetFactory;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.assembler.AssemblerUtils;
import org.apache.jena.system.Txn;
import org.apache.jena.tdb2.params.StoreParams;
import org.apache.jena.tdb2.solver.stats.Stats;
import org.apache.jena.tdb2.solver.stats.StatsResults;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import com.atomgraph.quadrocks.assembler.VocabQuadRocks;
import com.atomgraph.quadrocks.store.RocksDatabase;
import com.atomgraph.quadrocks.store.QuadRocksStorageBuilder;

/**
 * Entry point for QuadRocks datasets: TDB datasets stored in RocksDB.
 * <p>
 * A database directory is open at most once in a JVM: connecting to the same
 * location again returns the same dataset. It stays open until {@link #release}, or until the
 * dataset is closed.
 */
public final class QuadRocksFactory {
    private QuadRocksFactory() {}

    private static final Map<Location, DatasetGraphTDB> connections = new ConcurrentHashMap<>();

    /** Connect to the dataset in a directory, creating the dataset if the directory is empty or absent. */
    public static DatasetGraph connectDatasetGraph(String directory) {
        return connectDatasetGraph(Location.create(directory));
    }

    /** Connect to the dataset at a location, creating the dataset if there is none. */
    public static DatasetGraph connectDatasetGraph(Location location) {
        return connectDatasetGraph(location, null);
    }

    /**
     * Connect to the dataset at a location, creating the dataset if there is none.
     *
     * @param params index layout and cache sizes for a location that is not already connected;
     *     null for the defaults. An existing database must be opened with the layout it was created with.
     */
    public static DatasetGraph connectDatasetGraph(Location location, StoreParams params) {
        // An unnamed memory location is a new dataset each time; "--mem--/NAME" is shared by name.
        if ( location.isMemUnique() )
            return QuadRocksStorageBuilder.build(location, params, null);
        return connections.computeIfAbsent(location, loc -> {
            DatasetGraphTDB dsg = QuadRocksStorageBuilder.build(loc, params, null);
            // Closed by whoever holds it (Fuseki closes the dataset of a service it removes): the
            // next connection opens the location again.
            RocksDatabase.of(dsg).onClose(() -> connections.remove(loc, dsg));
            return dsg;
        });
    }

    public static Dataset connectDataset(String directory) {
        return DatasetFactory.wrap(connectDatasetGraph(directory));
    }

    public static Dataset connectDataset(Location location) {
        return DatasetFactory.wrap(connectDatasetGraph(location));
    }

    /**
     * Build the QuadRocks dataset described in an assembler file: a resource of type
     * {@code quadrocks:Dataset}. See {@link com.atomgraph.quadrocks.assembler.DatasetAssemblerQuadRocks}.
     */
    public static Dataset assembleDataset(String assemblerFile) {
        QuadRocks.init();
        return (Dataset)AssemblerUtils.build(assemblerFile, VocabQuadRocks.tDataset);
    }

    /** Create a dataset that is held in memory and lost when it is released. */
    public static DatasetGraph createDatasetGraph() {
        return connectDatasetGraph(Location.mem());
    }

    /** Create a dataset that is held in memory and lost when it is released. */
    public static Dataset createDataset() {
        return DatasetFactory.wrap(createDatasetGraph());
    }

    /**
     * Close a QuadRocks dataset and its database. No transaction may be in progress.
     * The dataset can not be used afterwards; connect again to reopen it.
     */
    public static void release(DatasetGraph dataset) {
        requireDatabase(dataset);
        DatasetGraphTDB dsg = (DatasetGraphTDB)dataset;
        connections.remove(dsg.getLocation(), dsg);
        dsg.shutdown();
    }

    /** Compact the stored data of a QuadRocks dataset. This blocks until the compaction has finished. */
    public static void compact(DatasetGraph dataset) {
        requireDatabase(dataset).compact();
    }

    /**
     * Put a QuadRocks dataset in its best state for queries: compact the stored data, and
     * gather the statistics of the default graph that the query optimizer uses to
     * order triple patterns. The statistics are used from the next time the dataset
     * is connected. This reads all the data and blocks until it has finished.
     */
    public static void optimize(DatasetGraph dataset) {
        RocksDatabase database = requireDatabase(dataset);
        database.compact();
        Location location = database.getLocation();
        if ( location.isMem() )
            return;
        StatsResults statistics = Txn.calculateRead(dataset, () -> Stats.gather(dataset.getDefaultGraph()).results());
        Stats.write(location.getPath(Names.optStats), statistics);
    }

    /** Whether {@code dataset} is a QuadRocks dataset. */
    public static boolean isQuadRocks(DatasetGraph dataset) {
        return RocksDatabase.of(dataset) != null;
    }

    private static RocksDatabase requireDatabase(DatasetGraph dataset) {
        RocksDatabase database = RocksDatabase.of(dataset);
        if ( database == null )
            throw new QuadRocksException("Not a QuadRocks dataset");
        return database;
    }

    /** Close a QuadRocks dataset and its database. */
    public static void release(Dataset dataset) {
        release(dataset.asDatasetGraph());
    }
}
