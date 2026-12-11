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

package com.atomgraph.quadrocks.stress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.jena.query.TxnType;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.exec.QueryExec;
import org.apache.jena.sparql.exec.RowSetOps;
import org.apache.jena.system.Txn;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.atomgraph.quadrocks.QuadRocksFactory;
import com.atomgraph.quadrocks.store.RocksDatabase;

/**
 * Readers beside writers: every read transaction must see exactly the state after
 * some committed step, the same state for as long as it lasts, and no step older
 * than one whose commit had returned before the transaction began.
 * <p>
 * The build runs it for a few seconds. For a soak, give the time:
 * {@code mvn test -Dtest=TestConcurrentReadersWriter -Dquadrocks.soak.seconds=3600}; it then
 * reports once a minute, with the memory of the process, which should level off.
 */
public class TestConcurrentReadersWriter {

    private static final int SECONDS = Integer.getInteger("quadrocks.soak.seconds", 5);
    private static final int WRITERS = 2;
    private static final int READERS = 6;
    /** With the same subjects every 8 steps the node table stops growing, so the size of the database has a bound. */
    private static final Workload WORKLOAD = new Workload(8, 16, 3_000);
    private static final long MAX_BYTES_ON_DISK = 256L * 1024 * 1024;

    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    /** The highest step whose commit has returned. */
    private final AtomicLong committed = new AtomicLong();
    private final AtomicLong commits = new AtomicLong();
    private final AtomicLong aborts = new AtomicLong();
    private final AtomicLong promotionsRefused = new AtomicLong();
    private final AtomicLong reads = new AtomicLong();
    private volatile boolean stop = false;

    @Test
    public void readersBesideWriters(@TempDir Path directory) throws Exception {
        DatasetGraph dsg = QuadRocksFactory.connectDatasetGraph(directory.resolve("DB").toString());
        RocksDatabase database = RocksDatabase.of(dsg);
        try {
            List<Thread> threads = new ArrayList<>();
            for ( int i = 0; i < WRITERS; i++ )
                threads.add(thread("writer-" + i, i, seed -> write(dsg, seed)));
            for ( int i = 0; i < READERS; i++ )
                threads.add(thread("reader-" + i, 100 + i, seed -> read(dsg, seed)));
            threads.forEach(Thread::start);

            long start = System.nanoTime();
            long end = start + TimeUnit.SECONDS.toNanos(SECONDS);
            long nextReport = start + TimeUnit.MINUTES.toNanos(1);
            while ( System.nanoTime() < end && failure.get() == null ) {
                Thread.sleep(100);
                if ( System.nanoTime() > nextReport ) {
                    nextReport += TimeUnit.MINUTES.toNanos(1);
                    report(database, (System.nanoTime() - start) / 1_000_000_000L);
                }
            }
            stop = true;
            for ( Thread thread : threads )
                thread.join();
            if ( failure.get() != null )
                throw new AssertionError("After " + commits + " commits and " + reads + " read transactions: " + failure.get(), failure.get());

            report(database, (System.nanoTime() - start) / 1_000_000_000L);
            assertTrue(commits.get() > 0, "no commits");
            assertTrue(reads.get() > 0, "no read transactions");
            assertEquals(committed.get(), (long)Txn.calculateRead(dsg, () -> WORKLOAD.verify(dsg)), "the last step");

            // Every transaction has ended, so nothing may still hold the past.
            assertEquals(0, database.numberProperty("rocksdb.num-snapshots", false), "snapshots left open");
            QuadRocksFactory.compact(dsg);
            long bytes = database.numberProperty("rocksdb.total-sst-files-size", true);
            assertTrue(bytes < MAX_BYTES_ON_DISK, "The database holds the data of " + Workload.KEPT + " steps but is " + bytes + " bytes");
        } finally {
            stop = true;
            QuadRocksFactory.release(dsg);
        }
    }

    private interface Body { void run(long seed) throws Exception; }

    private Thread thread(String name, long seed, Body body) {
        return new Thread(() -> {
            try {
                body.run(seed);
            } catch (Throwable ex) {
                failure.compareAndSet(null, ex);
            }
        }, name);
    }

    private void write(DatasetGraph dsg, long seed) {
        Random random = new Random(seed);
        while ( ! stop && failure.get() == null ) {
            switch ( random.nextInt(4) ) {
                case 0 -> {
                    // Given up: must leave nothing.
                    dsg.begin(TxnType.WRITE);
                    try {
                        WORKLOAD.apply(dsg, WORKLOAD.step(dsg) + 1);
                        dsg.abort();
                        aborts.incrementAndGet();
                    } finally { dsg.end(); }
                }
                case 1 -> {
                    // Starts as a reader, and may write only if nobody has committed since.
                    dsg.begin(TxnType.READ_PROMOTE);
                    try {
                        long n = WORKLOAD.step(dsg) + 1;
                        if ( dsg.promote() ) {
                            WORKLOAD.apply(dsg, n);
                            dsg.commit();
                            committed(n);
                        } else
                            promotionsRefused.incrementAndGet();
                    } finally { dsg.end(); }
                }
                default -> committed(Txn.calculateWrite(dsg, () -> {
                    long n = WORKLOAD.step(dsg) + 1;
                    WORKLOAD.apply(dsg, n);
                    return n;
                }));
            }
        }
    }

    private void committed(long n) {
        committed.accumulateAndGet(n, Math::max);
        commits.incrementAndGet();
    }

    private void read(DatasetGraph dsg, long seed) {
        Random random = new Random(seed);
        while ( ! stop && failure.get() == null ) {
            long committedBefore = committed.get();
            Txn.executeRead(dsg, () -> {
                long k = WORKLOAD.step(dsg);
                assertTrue(k >= committedBefore, () -> "Step " + committedBefore + " had been committed, but a new reader sees " + k);
                switch ( random.nextInt(4) ) {
                    case 0 -> assertEquals(k, WORKLOAD.verify(dsg));
                    case 1 -> {
                        // The state must not move while the transaction lasts.
                        WORKLOAD.probe(dsg, k, random);
                        sleep(random.nextInt(300));
                        assertEquals(k, WORKLOAD.verify(dsg), "the step, later in the same transaction");
                    }
                    case 2 -> {
                        long named = WORKLOAD.expected(k).stream().filter(q -> ! q.isDefaultGraph()).count();
                        assertEquals(named, RowSetOps.count(QueryExec.dataset(dsg).query("SELECT * { GRAPH ?g { ?s ?p ?o } }").select()),
                                     "quads in named graphs, by query, at step " + k);
                    }
                    default -> WORKLOAD.probe(dsg, k, random);
                }
            });
            reads.incrementAndGet();
        }
    }

    private static void sleep(long millis) {
        try { Thread.sleep(millis); }
        catch (InterruptedException ex) { throw new IllegalStateException(ex); }
    }

    private void report(RocksDatabase database, long seconds) {
        System.out.printf("TestConcurrentReadersWriter: %,d s: %,d commits (step %,d), %,d aborts, %,d promotions refused, %,d read transactions;"
                          + " heap %,d MB, process %,d MB, on disk %,d MB, snapshots %d%n",
                          seconds, commits.get(), committed.get(), aborts.get(), promotionsRefused.get(), reads.get(),
                          ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() >> 20, residentMegabytes(),
                          database.numberProperty("rocksdb.total-sst-files-size", true) >> 20,
                          database.numberProperty("rocksdb.num-snapshots", false));
    }

    /** The resident memory of this process, which includes what RocksDB allocates outside the heap; -1 if it can not be found. */
    private static long residentMegabytes() {
        try {
            Process ps = new ProcessBuilder("ps", "-o", "rss=", "-p", Long.toString(ProcessHandle.current().pid())).start();
            String out = new String(ps.getInputStream().readAllBytes()).trim();
            return ps.waitFor() == 0 && ! out.isEmpty() ? Long.parseLong(out) / 1024 : -1;
        } catch (Exception ex) {
            return -1;
        }
    }
}
