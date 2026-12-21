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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.query.Query;
import org.apache.jena.query.QueryCancelledException;
import org.apache.jena.query.QueryFactory;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.StreamRDF;
import org.apache.jena.riot.system.StreamRDFWrapper;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.Var;
import org.apache.jena.sparql.engine.binding.Binding;
import org.apache.jena.sparql.exec.QueryExec;
import org.apache.jena.sparql.exec.RowSet;
import org.apache.jena.system.Txn;
import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.tdb2.DatabaseMgr;
import org.apache.jena.tdb2.params.StoreParams;
import org.apache.jena.tdb2.loader.DataLoader;
import org.apache.jena.tdb2.loader.LoaderFactory;
import com.atomgraph.quadrocks.QuadRocksFactory;
import com.atomgraph.quadrocks.QuadRocksLoader;
import com.atomgraph.quadrocks.store.QuadRocksStorageBuilder;

/**
 * Runs the queries of a directory against a dataset loaded from RDF files, on
 * TDB2 or on QuadRocks: a benchmark with someone's real data and queries.
 * <p>
 * Usage: {@code QueryFilesBenchmark <TDB2|QuadRocks> <database directory> <base URI> <queries directory> <data file>...}
 * <p>
 * The data is loaded with the store's bulk loader, unless the database already
 * has data. Every {@code .rq} file is then run, once to warm up and
 * {@code bench.runs} times (default 3); a run that takes longer than
 * {@code bench.timeout} seconds (default 120) is cancelled and the query is
 * not repeated. One line is printed per query, tab separated: the file name,
 * the number of results, a checksum of the results, and the median time in
 * milliseconds. The checksum does not depend on the order of the results or on
 * blank node labels, so the output of two stores can be compared line by line.
 */
public class QueryFilesBenchmark {

    private static final int RUNS = Integer.getInteger("bench.runs", 3);
    private static final long TIMEOUT_SECONDS = Long.getLong("bench.timeout", 120);

    public static void main(String... args) throws IOException {
        Locale.setDefault(Locale.ROOT);
        String store = args[0];
        Path directory = Files.createDirectories(Path.of(args[1]));
        String base = args[2];
        Path queries = Path.of(args[3]);
        List<String> files = List.of(args).subList(4, args.length);

        boolean quadrocks = store.equals("QuadRocks");
        DatasetGraph dsg = quadrocks
            ? QuadRocksFactory.connectDatasetGraph(Location.create(directory.toString()), quadIndexes())
            : DatabaseMgr.connectDatasetGraph(directory.toString());

        if ( Txn.calculateRead(dsg, () -> ! dsg.find().hasNext()) ) {
            long start = System.nanoTime();
            long count = quadrocks ? loadQuadRocks(dsg, base, files) : loadTDB2(dsg, base, files);
            double seconds = (System.nanoTime() - start) / 1e9;
            start = System.nanoTime();
            if ( quadrocks )
                QuadRocksFactory.compact(dsg);
            System.out.printf("# %s loaded %,d triples and quads in %.1f s (%,.0f /s), then %.1f s compacting; %,d MB on disk%n",
                              store, count, seconds, count / seconds, (System.nanoTime() - start) / 1e9,
                              sizeOnDisk(directory) / (1024 * 1024));
        }

        List<Path> queryFiles;
        try ( Stream<Path> list = Files.list(queries) ) {
            queryFiles = list.filter(p -> p.toString().endsWith(".rq")).sorted().toList();
        }
        System.out.println("# query\tresults\tchecksum\tms");
        for ( Path file : queryFiles ) {
            Query query = QueryFactory.create(Files.readString(file), base);
            String name = file.getFileName().toString();
            try {
                Result first = run(dsg, query);
                List<Double> millis = new ArrayList<>();
                for ( int i = 0; i < RUNS; i++ ) {
                    Result result = run(dsg, query);
                    if ( result.count != first.count || result.checksum != first.checksum )
                        throw new IllegalStateException(name + ": results changed between runs");
                    millis.add(result.millis);
                }
                millis.sort(null);
                System.out.printf("%s\t%d\t%016x\t%.1f%n", name, first.count, first.checksum, millis.get(millis.size() / 2));
            } catch (QueryCancelledException ex) {
                System.out.printf("%s\ttimeout\t-\t>%d000%n", name, TIMEOUT_SECONDS);
            } catch (RuntimeException ex) {
                System.out.printf("%s\terror\t-\t%s%n", name, ex.toString().replaceAll("\\s+", " "));
            }
        }
        System.exit(0);
    }

    /**
     * The index layout to open QuadRocks with: the default one, or with the quad indexes of
     * {@code bench.quadIndexes} (comma separated, the primary index first). Only the indexes that
     * are named are updated, so a database opened with fewer than it has must only be read.
     */
    private static StoreParams quadIndexes() {
        String names = System.getProperty("bench.quadIndexes");
        if ( names == null )
            return null;
        return StoreParams.builder("QuadRocks", QuadRocksStorageBuilder.DEFAULT_PARAMS).quadIndexes(names.split(",")).build();
    }

    // ---- Loading

    /** A stream that leaves starting and finishing to the caller: a parser does both for every file. */
    private static StreamRDF withoutStartFinish(StreamRDF stream, long[] count) {
        return new StreamRDFWrapper(stream) {
            @Override public void start() {}
            @Override public void finish() {}
            @Override public void triple(Triple triple) { count[0]++; super.triple(triple); }
            @Override public void quad(org.apache.jena.sparql.core.Quad quad) { count[0]++; super.quad(quad); }
        };
    }

    private static void parse(String base, List<String> files, StreamRDF destination) {
        for ( String file : files )
            RDFParser.source(file).base(base).parse(destination);
    }

    private static long loadQuadRocks(DatasetGraph dsg, String base, List<String> files) {
        long[] count = { 0 };
        StreamRDF loader = QuadRocksLoader.stream(dsg);
        loader.start();
        parse(base, files, withoutStartFinish(loader, count));
        loader.finish();
        return count[0];
    }

    private static long loadTDB2(DatasetGraph dsg, String base, List<String> files) {
        long[] count = { 0 };
        DataLoader loader = LoaderFactory.phasedLoader(dsg, (format, args) -> {});
        loader.startBulk();
        parse(base, files, withoutStartFinish(loader.stream(), count));
        loader.finishBulk();
        return count[0];
    }

    // ---- Queries

    private record Result(long count, long checksum, double millis) {}

    private static Result run(DatasetGraph dsg, Query query) {
        return Txn.calculateRead(dsg, () -> {
            long start = System.nanoTime();
            long count = 0, checksum = 0;
            try ( QueryExec exec = QueryExec.dataset(dsg).query(query).timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS).build() ) {
                if ( query.isSelectType() ) {
                    RowSet rows = exec.select();
                    List<Var> vars = rows.getResultVars();
                    while ( rows.hasNext() ) {
                        Binding row = rows.next();
                        long hash = 17;
                        for ( Var var : vars )
                            hash = 31 * hash + hash(row.get(var));
                        checksum += mix(hash);
                        count++;
                    }
                } else if ( query.isAskType() ) {
                    count = exec.ask() ? 1 : 0;
                } else {
                    var triples = query.isConstructType() ? exec.constructTriples() : exec.describeTriples();
                    while ( triples.hasNext() ) {
                        Triple t = triples.next();
                        checksum += mix(31 * (31 * hash(t.getSubject()) + hash(t.getPredicate())) + hash(t.getObject()));
                        count++;
                    }
                }
            }
            return new Result(count, checksum, (System.nanoTime() - start) / 1e6);
        });
    }

    /** A hash of a term that is the same for every blank node, since their labels differ between stores. */
    private static long hash(Node node) {
        if ( node == null )
            return 1;
        if ( node.isBlank() )
            return 2;
        return node.toString().hashCode();
    }

    /** Spread a hash, so that the sum over the results is a usable checksum. */
    private static long mix(long x) {
        x ^= x >>> 33;
        x *= 0xff51afd7ed558ccdL;
        x ^= x >>> 33;
        return x;
    }

    private static long sizeOnDisk(Path dir) throws IOException {
        try ( Stream<Path> files = Files.walk(dir) ) {
            return files.filter(Files::isRegularFile).mapToLong(f -> f.toFile().length()).sum();
        }
    }
}
