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

import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.query.TxnType;
import org.apache.jena.riot.system.StreamRDF;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.system.Txn;
import com.atomgraph.quadrocks.QuadRocksFactory;
import com.atomgraph.quadrocks.QuadRocksLoader;

/**
 * A process that writes to a dataset until it is killed; {@link TestCrashRecovery}
 * starts it, kills it and looks at what it left. It reports on standard output,
 * a line at a time, what it has finished.
 */
public final class CrashWriter {
    private CrashWriter() {}

    /** New subjects in every step, so that every commit writes the node table as well; every fourth step is large. */
    static final Workload WORKLOAD = new Workload(0, 4, 5_000);

    public static void main(String[] args) throws InterruptedException {
        switch ( args[0] ) {
            case "write" -> write(args[1]);
            case "load" -> load(args[1], Integer.parseInt(args[2]));
            default -> throw new IllegalArgumentException(args[0]);
        }
    }

    private static void report(String line) {
        System.out.println(line);
        System.out.flush();
    }

    /** Continue the workload from where the dataset is, reporting each commit after it has returned. */
    private static void write(String directory) {
        DatasetGraph dsg = QuadRocksFactory.connectDatasetGraph(directory);
        long step = Txn.calculateRead(dsg, () -> WORKLOAD.step(dsg));
        report("ready " + step);
        while ( true ) {
            long n = ++step;
            if ( n % 5 == 0 ) {
                // A transaction that is given up must leave nothing.
                dsg.begin(TxnType.WRITE);
                try {
                    WORKLOAD.apply(dsg, n + 1000);
                    dsg.abort();
                } finally { dsg.end(); }
            }
            Txn.executeWrite(dsg, () -> WORKLOAD.apply(dsg, n));
            report("committed " + n);
        }
    }

    /** Bulk load {@code count} triples, then wait to be killed. */
    private static void load(String directory, int count) throws InterruptedException {
        DatasetGraph dsg = QuadRocksFactory.connectDatasetGraph(directory);
        StreamRDF loader = QuadRocksLoader.stream(dsg);
        loader.start();
        report("started");
        for ( int i = 0; i < count; i++ )
            loader.triple(loadTriple(i));
        loader.finish();
        report("finished");
        Thread.sleep(Long.MAX_VALUE);
    }

    static Triple loadTriple(int i) {
        return Triple.create(NodeFactory.createURI("http://example/s" + i),
                             NodeFactory.createURI("http://example/p" + i % 5),
                             NodeFactory.createLiteralString("value " + i % 1000));
    }
}
