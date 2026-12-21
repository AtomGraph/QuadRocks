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

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.sparql.core.DatasetGraph;
import org.rocksdb.*;
import com.atomgraph.quadrocks.QuadRocksException;

/**
 * An open RocksDB database: the database itself, its column families by name, and
 * every native resource that has to be released when it closes.
 * <p>
 * Each TDB index and node table is one column family. All keys are compared
 * bytewise, which is the order of DBOE records.
 */
public final class RocksDatabase implements AutoCloseable {

    static { RocksDB.loadLibrary(); }

    /** Smallest default size of the block cache. */
    private static final long MIN_BLOCK_CACHE_BYTES = 512L * 1024 * 1024;

    /**
     * System property for the size in bytes of the block cache; read when the first database is opened.
     * The default is a third of the memory of the machine (or container) that the Java heap can not take,
     * and at least 512 MB.
     */
    public static final String BLOCK_CACHE_PROPERTY = "quadrocks.blockCacheSize";

    /**
     * The block cache holds uncompressed data blocks. A lookup that misses it has to decompress a
     * block, which costs several times a lookup that hits, so its size matters once the data is larger
     * than it. It is shared by every database of the JVM, so that the memory it takes does not grow
     * with the number of datasets, and it lives as long as the JVM.
     */
    private static Cache blockCache = null;

    private static long blockCacheBytes;

    private static synchronized Cache blockCache() {
        if ( blockCache == null ) {
            blockCacheBytes = Long.getLong(BLOCK_CACHE_PROPERTY, defaultBlockCacheBytes());
            blockCache = new LRUCache(blockCacheBytes);
        }
        return blockCache;
    }

    /**
     * System property for the size in bytes of all the write buffers (memtables) of all the databases
     * of the JVM together; read when the first database is opened. The default is a quarter of the
     * block cache, and at most 256 MB. See {@link WriteBuffers}.
     */
    public static final String WRITE_BUFFER_PROPERTY = "quadrocks.writeBufferSize";

    /** Largest default limit of the write buffers: four times the write buffer of one column family. */
    private static final long MAX_DEFAULT_WRITE_BUFFER_BYTES = 256L * 1024 * 1024;

    private static synchronized WriteBufferManager writeBufferManager() {
        Cache cache = blockCache();
        return WriteBuffers.manager(cache, Math.min(blockCacheBytes / 4, MAX_DEFAULT_WRITE_BUFFER_BYTES));
    }

    /** The size in bytes of the block cache that all databases of the JVM share. */
    public static synchronized long blockCacheSize() {
        blockCache();
        return blockCacheBytes;
    }

    /** The size in bytes that the write buffers of all databases of the JVM are kept within. */
    public static long writeBufferSize() {
        writeBufferManager();
        return WriteBuffers.limit();
    }

    private static long defaultBlockCacheBytes() {
        long outsideHeap = 0;
        if ( ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os )
            outsideHeap = os.getTotalMemorySize() - Runtime.getRuntime().maxMemory();
        return Math.max(MIN_BLOCK_CACHE_BYTES, outsideHeap / 3);
    }

    private static final long BLOCK_BYTES = 16 * 1024;
    private static final long ARENA_BLOCK_BYTES = 64 * 1024;
    private static final double BLOOM_BITS_PER_KEY = 10;

    /** Present, in the default column family, while a bulk load is in progress. */
    private static final byte[] BULK_LOAD_KEY = "quadrocks.bulk-load".getBytes(UTF_8);
    /** Directory, under the database directory, for files on their way into the database. */
    private static final String INGEST_DIRECTORY = "ingest";

    private final Location location;
    private final String path;
    private final RocksDB db;
    /** For writing files that match the tables of the database. */
    private final Options tableOptions;
    private final EnvOptions envOptions = new EnvOptions();
    private final AtomicLong ingestFiles = new AtomicLong();
    private final Map<String, ColumnFamilyHandle> columnFamilies;
    /** Native resources, closed in reverse order of creation. */
    private final Deque<AutoCloseable> resources;
    private boolean closed = false;
    private final List<Runnable> closeActions = new CopyOnWriteArrayList<>();

    private RocksDatabase(Location location, String path, RocksDB db, Options tableOptions,
                          Map<String, ColumnFamilyHandle> columnFamilies, Deque<AutoCloseable> resources) {
        this.location = location;
        this.path = path;
        this.db = db;
        this.tableOptions = tableOptions;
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
                .setBytesPerSync(1024 * 1024)
                .setWriteBufferManager(writeBufferManager())
                // No periodic statistics: nothing reads them, and the thread that gathers them walks
                // the block cache, which is shared with databases that may be closing meanwhile.
                .setStatsDumpPeriodSec(0)
                .setStatsPersistPeriodSec(0);

            Set<String> toOpen = new LinkedHashSet<>();
            toOpen.add(new String(RocksDB.DEFAULT_COLUMN_FAMILY, UTF_8));
            String path;
            if ( location.isMem() ) {
                dbOptions.setEnv(keep(resources, new RocksMemEnv(Env.getDefault())));
                path = "/quadrocks";
            } else {
                path = location.getDirectoryPath();
                // As TDB2: the directory is created with any folders above it that are missing.
                // RocksDB itself creates only the last one.
                try {
                    Files.createDirectories(Path.of(path));
                } catch (IOException ex) {
                    throw new QuadRocksException("Can not create the directory " + path, ex);
                }
                Set<String> existing = existingColumnFamilies(location);
                if ( ! existing.isEmpty() ) {
                    List<String> missing = names.stream().filter(n -> ! existing.contains(n)).toList();
                    if ( ! missing.isEmpty() )
                        throw new QuadRocksException("Database at " + path + " does not have " + missing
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
            Options tableOptions = keep(resources, new Options(dbOptions, cfOptions));
            RocksDatabase database = new RocksDatabase(location, path, db, tableOptions, columnFamilies, resources);
            keep(resources, database.envOptions);
            database.checkUsable();
            WriteBuffers.opened(database);
            return database;
        } catch (RocksDBException ex) {
            closeAll(resources);
            throw QuadRocksException.wrap(ex);
        } catch (RuntimeException ex) {
            closeAll(resources);
            throw ex;
        }
    }

    private static ColumnFamilyOptions columnFamilyOptions(Deque<AutoCloseable> resources) {
        BlockBasedTableConfig table = new BlockBasedTableConfig()
            .setBlockCache(blockCache())
            .setBlockSize(BLOCK_BYTES)
            // Point lookups (is this triple present? is this term known?) dominate updates.
            .setFilterPolicy(keep(resources, new BloomFilter(BLOOM_BITS_PER_KEY, false)))
            // The index and the Bloom filter of each file stay in memory, outside the block cache:
            // about 1.3 bytes for each stored key. In the cache they compete with data blocks, and
            // when the cache is small for the data a lookup that finds them evicted costs 50us, not 2.
            .setCacheIndexAndFilterBlocks(false);
        return new ColumnFamilyOptions()
            .setTableFormatConfig(table)
            .setCompressionType(CompressionType.LZ4_COMPRESSION)
            .setLevelCompactionDynamicLevelBytes(true)
            // A write buffer takes memory in blocks of this size, 1 MB by default: a database with about ten
            // column families written to holds 10 MB however little was written, and many databases soon
            // fill the shared limit with blocks that are nearly empty.
            .setArenaBlockSize(ARENA_BLOCK_BYTES);
    }

    /** The column families of the database at {@code location}; empty if there is no database. */
    static Set<String> existingColumnFamilies(Location location) {
        if ( location.isMem() )
            return Set.of();
        String path = location.getDirectoryPath();
        if ( ! Files.exists(Path.of(path, "CURRENT")) )
            return Set.of();
        Set<String> names = new LinkedHashSet<>();
        try ( Options options = new Options() ) {
            for ( byte[] name : RocksDB.listColumnFamilies(options, path) )
                names.add(new String(name, UTF_8));
        } catch (RocksDBException ex) { throw QuadRocksException.wrap(ex); }
        return names;
    }

    private static <T extends AutoCloseable> T keep(Deque<AutoCloseable> resources, T resource) {
        resources.push(resource);
        return resource;
    }

    private static void closeAll(Deque<AutoCloseable> resources) {
        for ( AutoCloseable resource : resources ) {
            try { resource.close(); }
            catch (Exception ex) { throw new QuadRocksException("Failed to close " + resource, ex); }
        }
        resources.clear();
    }

    /** Refuse a database that a bulk load left unfinished; clear out what an interrupted commit left behind. */
    private void checkUsable() throws RocksDBException {
        if ( db.get(BULK_LOAD_KEY) != null ) {
            close();
            throw new QuadRocksException("A bulk load into the database at " + path + " did not finish, so its indexes may not"
                                    + " agree with each other. Delete the database and load it again.");
        }
        if ( ! location.isMem() ) {
            File[] leftovers = new File(path, INGEST_DIRECTORY).listFiles();
            if ( leftovers != null )
                Stream.of(leftovers).forEach(File::delete);
        }
    }

    /**
     * Mark the start or the end of a bulk load. Between the two, the indexes may
     * not agree with each other, and a database found in that state is not opened.
     */
    public void setBulkLoading(boolean loading) {
        try ( WriteOptions sync = new WriteOptions().setSync(true) ) {
            if ( loading )
                db.put(sync, BULK_LOAD_KEY, new byte[0]);
            else
                db.delete(sync, BULK_LOAD_KEY);
        } catch (RocksDBException ex) { throw QuadRocksException.wrap(ex); }
    }

    /**
     * Add entries to a column family as a sorted file, without going through the
     * write-ahead log and the memtable. This is the fast way to add many entries.
     * One call is atomic and durable, but calls for several column families are
     * not atomic together.
     *
     * @param entries in key order; a value that is {@code deleted} (the same object) deletes the key
     */
    void ingest(ColumnFamilyHandle cf, Iterable<Map.Entry<byte[], byte[]>> entries, byte[] deleted) {
        String file = path + "/" + INGEST_DIRECTORY + "/" + ingestFiles.incrementAndGet() + ".sst";
        if ( ! location.isMem() )
            new File(path, INGEST_DIRECTORY).mkdirs();
        try ( SstFileWriter writer = new SstFileWriter(envOptions, tableOptions);
              IngestExternalFileOptions ingestOptions = new IngestExternalFileOptions().setMoveFiles(true) ) {
            writer.open(file);
            boolean empty = true;
            for ( Map.Entry<byte[], byte[]> entry : entries ) {
                if ( entry.getValue() == deleted )
                    writer.delete(entry.getKey());
                else
                    writer.put(entry.getKey(), entry.getValue());
                empty = false;
            }
            if ( empty )
                return;
            writer.finish();
            db.ingestExternalFile(cf, List.of(file), ingestOptions);
        } catch (RocksDBException ex) { throw QuadRocksException.wrap(ex); }
    }

    /** The database a QuadRocks dataset is stored in, or null if {@code dataset} is not a QuadRocks dataset. */
    public static RocksDatabase of(DatasetGraph dataset) {
        RocksTransactions transactions = RocksTransactions.of(dataset);
        return transactions == null ? null : transactions.getDatabase();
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
            throw new QuadRocksException("No such column family: " + name);
        return handle;
    }

    /**
     * A numeric property of the database as RocksDB reports it, such as
     * {@code rocksdb.num-snapshots}; for monitoring and for tests.
     *
     * @param total whether to add up the values of all column families, for a
     *     property that each has its own value of, such as {@code rocksdb.total-sst-files-size}
     */
    public long numberProperty(String name, boolean total) {
        try {
            return total ? db.getAggregatedLongProperty(name) : db.getLongProperty(name);
        } catch (RocksDBException ex) { throw QuadRocksException.wrap(ex); }
    }

    /** Compact the whole database. This blocks until the compaction has finished. */
    public void compact() {
        try {
            for ( ColumnFamilyHandle handle : columnFamilies.values() )
                db.compactRange(handle);
        } catch (RocksDBException ex) { throw QuadRocksException.wrap(ex); }
    }

    /** Run {@code action} once the database has been closed. */
    public void onClose(Runnable action) {
        closeActions.add(action);
    }

    /** The memory taken by the write buffers of the database, in bytes; 0 once it is closed. */
    synchronized long writeBufferBytes() {
        if ( closed )
            return 0;
        return numberProperty("rocksdb.cur-size-all-mem-tables", true);
    }

    /** Start writing the write buffers of every column family to files, without waiting for it to finish. */
    synchronized void flushWriteBuffers() {
        if ( closed )
            return;
        try ( FlushOptions options = new FlushOptions().setWaitForFlush(false) ) {
            db.flush(options, new ArrayList<>(columnFamilies.values()));
        } catch (RocksDBException ex) { throw QuadRocksException.wrap(ex); }
    }

    /** Close the database. No transaction may be in progress. */
    @Override
    public synchronized void close() {
        if ( closed )
            return;
        closed = true;
        WriteBuffers.closed(this);
        try {
            columnFamilies.values().forEach(ColumnFamilyHandle::close);
            db.closeE();
        } catch (RocksDBException ex) {
            throw QuadRocksException.wrap(ex);
        } finally {
            try {
                closeAll(resources);
            } finally {
                closeActions.forEach(Runnable::run);
            }
        }
    }
}
