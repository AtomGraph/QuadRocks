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

package org.seaborne.tdb3.store;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.util.Symbol;
import org.rocksdb.*;
import org.seaborne.tdb3.TDB3Exception;

/**
 * An open RocksDB database: the database itself, its column families by name, and
 * every native resource that has to be released when it closes.
 * <p>
 * Each TDB index and node table is one column family. All keys are compared
 * bytewise, which is the order of DBOE records.
 */
public final class RocksDatabase implements AutoCloseable {

    static { RocksDB.loadLibrary(); }

    /** Uncompressed block cache, shared by all column families of one database. */
    private static final long BLOCK_CACHE_BYTES = 512L * 1024 * 1024;
    private static final long BLOCK_BYTES = 16 * 1024;
    private static final double BLOOM_BITS_PER_KEY = 10;

    private static final Symbol symDatabase = Symbol.create("http://jena.apache.org/TDB3#database");

    private final Location location;
    private final RocksDB db;
    private final Map<String, ColumnFamilyHandle> columnFamilies;
    /** Native resources, closed in reverse order of creation. */
    private final Deque<AutoCloseable> resources;
    private boolean closed = false;

    private RocksDatabase(Location location, RocksDB db, Map<String, ColumnFamilyHandle> columnFamilies,
                          Deque<AutoCloseable> resources) {
        this.location = location;
        this.db = db;
        this.columnFamilies = columnFamilies;
        this.resources = resources;
    }

    /**
     * Open the database at {@code location}, creating it if the location is empty.
     * A {@linkplain Location#isMem() memory location} gives a database that is not persistent.
     *
     * @param names the column families the caller will use. A new database is
     *     created with them; an existing database must already have them, because a
     *     missing index can not be told apart from an empty one.
     */
    public static RocksDatabase open(Location location, Collection<String> names) {
        Deque<AutoCloseable> resources = new ArrayDeque<>();
        try {
            DBOptions dbOptions = keep(resources, new DBOptions())
                .setCreateIfMissing(true)
                .setCreateMissingColumnFamilies(true)
                .setMaxBackgroundJobs(Math.max(2, Runtime.getRuntime().availableProcessors() / 2))
                .setBytesPerSync(1024 * 1024);

            Set<String> toOpen = new LinkedHashSet<>();
            toOpen.add(new String(RocksDB.DEFAULT_COLUMN_FAMILY, UTF_8));
            String path;
            if ( location.isMem() ) {
                dbOptions.setEnv(keep(resources, new RocksMemEnv(Env.getDefault())));
                path = "/tdb3";
            } else {
                path = location.getDirectoryPath();
                Set<String> existing = existingColumnFamilies(path);
                if ( ! existing.isEmpty() ) {
                    List<String> missing = names.stream().filter(n -> ! existing.contains(n)).toList();
                    if ( ! missing.isEmpty() )
                        throw new TDB3Exception("Database at " + path + " does not have " + missing
                                                + "; it was created with a different index layout");
                }
                // RocksDB requires every existing column family to be opened.
                toOpen.addAll(existing);
            }
            toOpen.addAll(names);

            ColumnFamilyOptions cfOptions = keep(resources, columnFamilyOptions(resources));
            List<ColumnFamilyDescriptor> descriptors = toOpen.stream()
                .map(name -> new ColumnFamilyDescriptor(name.getBytes(UTF_8), cfOptions))
                .toList();
            List<ColumnFamilyHandle> handles = new ArrayList<>();
            RocksDB db = RocksDB.open(dbOptions, path, descriptors, handles);

            Map<String, ColumnFamilyHandle> columnFamilies = new LinkedHashMap<>();
            int i = 0;
            for ( String name : toOpen )
                columnFamilies.put(name, handles.get(i++));
            return new RocksDatabase(location, db, columnFamilies, resources);
        } catch (RocksDBException ex) {
            closeAll(resources);
            throw TDB3Exception.wrap(ex);
        } catch (RuntimeException ex) {
            closeAll(resources);
            throw ex;
        }
    }

    private static ColumnFamilyOptions columnFamilyOptions(Deque<AutoCloseable> resources) {
        BlockBasedTableConfig table = new BlockBasedTableConfig()
            .setBlockCache(keep(resources, new LRUCache(BLOCK_CACHE_BYTES)))
            .setBlockSize(BLOCK_BYTES)
            // Point lookups (is this triple present? is this term known?) dominate updates.
            .setFilterPolicy(keep(resources, new BloomFilter(BLOOM_BITS_PER_KEY, false)))
            .setCacheIndexAndFilterBlocks(true)
            .setPinL0FilterAndIndexBlocksInCache(true);
        return new ColumnFamilyOptions()
            .setTableFormatConfig(table)
            .setCompressionType(CompressionType.LZ4_COMPRESSION)
            .setLevelCompactionDynamicLevelBytes(true);
    }

    /** The column families of the database at {@code path}; empty if there is no database. */
    private static Set<String> existingColumnFamilies(String path) throws RocksDBException {
        if ( ! Files.exists(Path.of(path, "CURRENT")) )
            return Set.of();
        Set<String> names = new LinkedHashSet<>();
        try ( Options options = new Options() ) {
            for ( byte[] name : RocksDB.listColumnFamilies(options, path) )
                names.add(new String(name, UTF_8));
        }
        return names;
    }

    private static <T extends AutoCloseable> T keep(Deque<AutoCloseable> resources, T resource) {
        resources.push(resource);
        return resource;
    }

    private static void closeAll(Deque<AutoCloseable> resources) {
        for ( AutoCloseable resource : resources ) {
            try { resource.close(); }
            catch (Exception ex) { throw new TDB3Exception("Failed to close " + resource, ex); }
        }
        resources.clear();
    }

    /** The database a TDB3 dataset is stored in, or null if {@code dataset} is not a TDB3 dataset. */
    public static RocksDatabase of(DatasetGraph dataset) {
        return dataset.getContext().get(symDatabase);
    }

    /** Record this database as the storage of {@code dataset}. */
    void attachTo(DatasetGraph dataset) {
        dataset.getContext().set(symDatabase, this);
    }

    public Location getLocation() {
        return location;
    }

    RocksDB db() {
        return db;
    }

    /** The column family called {@code name}, which must have been given to {@link #open}. */
    public ColumnFamilyHandle columnFamily(String name) {
        ColumnFamilyHandle handle = columnFamilies.get(name);
        if ( handle == null )
            throw new TDB3Exception("No such column family: " + name);
        return handle;
    }

    /** Compact the whole database. This blocks until the compaction has finished. */
    public void compact() {
        try {
            for ( ColumnFamilyHandle handle : columnFamilies.values() )
                db.compactRange(handle);
        } catch (RocksDBException ex) { throw TDB3Exception.wrap(ex); }
    }

    /** Close the database. No transaction may be in progress. */
    @Override
    public synchronized void close() {
        if ( closed )
            return;
        closed = true;
        try {
            columnFamilies.values().forEach(ColumnFamilyHandle::close);
            db.closeE();
        } catch (RocksDBException ex) {
            throw TDB3Exception.wrap(ex);
        } finally {
            closeAll(resources);
        }
    }
}
