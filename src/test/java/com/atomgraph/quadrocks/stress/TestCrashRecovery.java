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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.system.Txn;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.atomgraph.quadrocks.QuadRocksException;
import com.atomgraph.quadrocks.QuadRocksFactory;

/**
 * Kills a process that is writing to a dataset, at a random moment, and checks
 * what the next process to connect finds.
 * <p>
 * The process is killed outright (SIGKILL), so this covers the failure of the
 * JVM. It does not cover the failure of the machine: data that the operating
 * system has accepted is still written.
 * <p>
 * The build runs a few rounds. For a real trial, give the number of rounds:
 * {@code mvn test -Dtest=TestCrashRecovery -Dquadrocks.crash.rounds=2000 -Dquadrocks.crash.loadRounds=50}.
 * A failure prints the seed; {@code -Dquadrocks.crash.seed} repeats the timing, as far as timing repeats.
 */
public class TestCrashRecovery {

    private static final int ROUNDS = Integer.getInteger("quadrocks.crash.rounds", 8);
    private static final int LOAD_ROUNDS = Integer.getInteger("quadrocks.crash.loadRounds", 2);
    private static final long SEED = Long.getLong("quadrocks.crash.seed", System.nanoTime());
    /** More than two batches of the loader. */
    private static final int LOAD_TRIPLES = 1_200_000;
    /** A new database after this many rounds, so that creation is covered and the database stays small. */
    private static final int ROUNDS_PER_DATABASE = 25;

    @Test
    public void killedWhileWriting(@TempDir Path directory) throws Exception {
        Random random = new Random(SEED);
        Workload workload = CrashWriter.WORKLOAD;
        Path database = null;
        long previous = 0;
        long steps = 0;
        int unreported = 0;
        int beforeReady = 0;
        for ( int round = 0; round < ROUNDS; round++ ) {
            if ( round % ROUNDS_PER_DATABASE == 0 ) {
                database = directory.resolve("DB" + round);
                previous = 0;
            }
            String context = "seed " + SEED + ", round " + round;
            Child child = Child.start("write", database.toString());
            if ( random.nextInt(5) == 0 ) {
                // While it is starting: perhaps while RocksDB is recovering from the last kill.
                Thread.sleep(random.nextInt(1500));
            } else {
                child.await("ready", context);
                Thread.sleep(random.nextInt(400));
            }
            child.kill(context);
            if ( ! child.saw("ready") )
                beforeReady++;

            long reported = Math.max(previous, child.lastNumber("committed"));
            DatasetGraph dsg = QuadRocksFactory.connectDatasetGraph(database.toString());
            long found;
            try {
                found = Txn.calculateRead(dsg, () -> workload.verify(dsg));
            } catch (AssertionError | RuntimeException ex) {
                throw new AssertionError(context + ": " + ex.getMessage(), ex);
            } finally {
                QuadRocksFactory.release(dsg);
            }
            // A commit that returned is there. One more may be: it finished, and the process died before saying so.
            assertTrue(found >= reported, context + ": step " + reported + " was committed, but the dataset is at " + found);
            assertTrue(found <= reported + 1, context + ": the dataset is at step " + found + ", but only " + reported + " was reported");
            if ( found > reported )
                unreported++;
            steps += found - previous;
            previous = found;
        }
        System.out.printf("TestCrashRecovery: %d kills (%d while starting), %d steps committed, %d commits found that had not been reported; seed %d%n",
                          ROUNDS, beforeReady, steps, unreported, SEED);
    }

    @Test
    public void killedWhileBulkLoading(@TempDir Path directory) throws Exception {
        Random random = new Random(SEED);
        int refused = 0;
        int complete = 0;
        for ( int round = 0; round < LOAD_ROUNDS; round++ ) {
            String context = "seed " + SEED + ", load round " + round;
            String database = directory.resolve("load" + round).toString();
            Child child = Child.start("load", database, Integer.toString(LOAD_TRIPLES));
            child.await("started", context);
            if ( round % 10 == 9 )
                child.await("finished", context);
            else
                Thread.sleep(random.nextInt(4000));
            child.kill(context);

            DatasetGraph dsg;
            try {
                dsg = QuadRocksFactory.connectDatasetGraph(database);
            } catch (QuadRocksException ex) {
                // The only acceptable end of a load that did not finish: the dataset is refused.
                assertFalse(child.saw("finished"), context + ": the load finished, but the dataset is refused: " + ex.getMessage());
                assertTrue(ex.getMessage().contains("bulk load"), context + ": " + ex.getMessage());
                refused++;
                continue;
            }
            // Otherwise the load had finished, reported or not, and everything is there.
            try {
                Txn.executeRead(dsg, () -> {
                    DatasetGraphTDB tdb = (DatasetGraphTDB)dsg;
                    assertEquals(LOAD_TRIPLES, Workload.agree(tdb.getTripleTable().getNodeTupleTable().getTupleTable().getIndexes()), context);
                    assertEquals(LOAD_TRIPLES, Iter.count(dsg.getDefaultGraph().find()), context);
                    assertTrue(dsg.getDefaultGraph().contains(CrashWriter.loadTriple(LOAD_TRIPLES - 1)), context);
                });
            } finally {
                QuadRocksFactory.release(dsg);
            }
            complete++;
        }
        System.out.printf("TestCrashRecovery: %d loads killed: %d datasets refused, %d complete; seed %d%n",
                          LOAD_ROUNDS, refused, complete, SEED);
    }

    /** A {@link CrashWriter} process and what it has reported. */
    private static final class Child {
        private final Process process;
        private final Thread reader;
        private final List<String> lines = new ArrayList<>();

        private Child(Process process) {
            this.process = process;
            this.reader = new Thread(this::read, "crash-writer-output");
            reader.setDaemon(true);
            reader.start();
        }

        static Child start(String... arguments) throws IOException {
            List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Xmx1g",
                "-cp", System.getProperty("java.class.path")));
            String cursor = System.getProperty("quadrocks.cursor");
            if ( cursor != null )
                command.add("-Dquadrocks.cursor=" + cursor);
            command.add(CrashWriter.class.getName());
            command.addAll(List.of(arguments));
            return new Child(new ProcessBuilder(command).redirectErrorStream(true).start());
        }

        private void read() {
            try ( BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream())) ) {
                for ( String line; (line = in.readLine()) != null; ) {
                    synchronized (this) {
                        lines.add(line);
                        notifyAll();
                    }
                }
            } catch (IOException ex) {
                // The process was killed.
            }
        }

        synchronized boolean saw(String word) {
            return lines.stream().anyMatch(line -> line.startsWith(word));
        }

        /** The number on the last line that starts with {@code word}; -1 if there is none. */
        synchronized long lastNumber(String word) {
            long number = -1;
            for ( String line : lines )
                if ( line.startsWith(word + " ") )
                    number = Long.parseLong(line.substring(word.length() + 1).trim());
            return number;
        }

        /** Wait for the process to report {@code word}; it is a failure if it stops first. */
        synchronized void await(String word, String context) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
            while ( ! saw(word) ) {
                if ( ! process.isAlive() && ! reader.isAlive() )
                    fail(context + ": the writer stopped by itself:\n" + String.join("\n", lines));
                if ( System.nanoTime() > deadline )
                    fail(context + ": the writer did not report '" + word + "':\n" + String.join("\n", lines));
                wait(100);
            }
        }

        void kill(String context) throws InterruptedException {
            if ( ! process.isAlive() ) {
                reader.join();
                synchronized (this) {
                    fail(context + ": the writer stopped by itself:\n" + String.join("\n", lines));
                }
            }
            process.destroyForcibly();
            process.waitFor();
            // Everything it reported before it died.
            reader.join();
        }
    }
}
