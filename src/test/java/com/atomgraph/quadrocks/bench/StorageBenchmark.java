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
package com.atomgraph.quadrocks.bench;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.Function;

import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.atlas.lib.tuple.Tuple;
import org.apache.jena.atlas.lib.tuple.TupleFactory;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.system.Txn;
import org.apache.jena.tdb2.DatabaseMgr;
import org.apache.jena.tdb2.store.NodeId;
import org.apache.jena.tdb2.store.tupletable.TupleTable;
import org.apache.jena.tdb2.sys.TDBInternal;
import com.atomgraph.quadrocks.QuadRocksFactory;

/**
 * Times the storage operations under a query, on the triple table of a database
 * that {@link Benchmark} has loaded: a scan of everything, and index probes of
 * each shape, in random order and in key order.
 * <p>
 * Usage: {@code StorageBenchmark <TDB2|QuadRocks> <database directory>}, for
 * example {@code StorageBenchmark QuadRocks /tmp/bench/QuadRocks}.
 */
public class StorageBenchmark {

    private static final NodeId ANY = NodeId.NodeIdAny;
    private static final int PROBES = 150_000;
    private static final int ROUNDS = 6;

    private record Shape(String name, Function<Tuple<NodeId>, Tuple<NodeId>> pattern, boolean inKeyOrder) {}

    public static void main(String... args) {
        Locale.setDefault(Locale.ROOT);
        DatasetGraph dsg = args[0].equals("QuadRocks")
            ? QuadRocksFactory.connectDatasetGraph(args[1])
            : DatabaseMgr.connectDatasetGraph(args[1]);
        TupleTable table = TDBInternal.getDatasetGraphTDB(dsg).getTripleTable().getNodeTupleTable().getTupleTable();
        Tuple<NodeId> all = TupleFactory.tuple(ANY, ANY, ANY);

        // A sample of the triples to probe for.
        List<Tuple<NodeId>> sample = new ArrayList<>();
        long total = Txn.calculateRead(dsg, () -> {
            long n = 0;
            for ( Iterator<Tuple<NodeId>> it = table.find(all); it.hasNext(); n++ ) {
                Tuple<NodeId> t = it.next();
                if ( n % 26 == 0 )
                    sample.add(t);
            }
            return n;
        });
        Collections.shuffle(sample, new Random(3));
        List<Tuple<NodeId>> random = sample.subList(0, Math.min(PROBES, sample.size()));
        List<Tuple<NodeId>> ordered = new ArrayList<>(random);
        ordered.sort(Comparator.comparingLong(t -> t.get(0).getPtrLocation()));

        List<Shape> shapes = List.of(
            new Shape("subject", t -> TupleFactory.tuple(t.get(0), ANY, ANY), false),
            new Shape("subject, in key order", t -> TupleFactory.tuple(t.get(0), ANY, ANY), true),
            new Shape("subject and predicate", t -> TupleFactory.tuple(t.get(0), t.get(1), ANY), false),
            new Shape("subject and predicate, in key order", t -> TupleFactory.tuple(t.get(0), t.get(1), ANY), true),
            new Shape("whole triple (present)", t -> t, false),
            new Shape("whole triple (absent)", t -> TupleFactory.tuple(t.get(2), t.get(1), t.get(0)), false),
            new Shape("predicate and object, first 20", t -> TupleFactory.tuple(ANY, t.get(1), t.get(2)), false));

        System.out.printf("%s: %,d triples%n", args[0], total);
        for ( int round = 1; round <= ROUNDS; round++ ) {
            boolean report = ( round == ROUNDS );
            long start = System.nanoTime();
            long count = Txn.calculateRead(dsg, () -> Iter.count(table.find(all)));
            if ( report )
                System.out.printf("%-45s %8.0f ns per triple%n", "scan of everything", (System.nanoTime() - start) / (double)count);
            for ( Shape shape : shapes ) {
                List<Tuple<NodeId>> probes = shape.inKeyOrder ? ordered : random;
                start = System.nanoTime();
                long rows = Txn.calculateRead(dsg, () -> {
                    long n = 0;
                    for ( Tuple<NodeId> t : probes ) {
                        Iterator<Tuple<NodeId>> it = table.find(shape.pattern.apply(t));
                        for ( int k = 0; k < 20 && it.hasNext(); k++, n++ )
                            it.next();
                        Iter.close(it);
                    }
                    return n;
                });
                if ( report )
                    System.out.printf("%-45s %8.0f ns per probe (%.1f triples each)%n", "probe: " + shape.name,
                                      (System.nanoTime() - start) / (double)probes.size(), rows / (double)probes.size());
            }
        }
        System.exit(0);
    }
}
