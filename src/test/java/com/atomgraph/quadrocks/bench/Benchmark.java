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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.ToLongBiFunction;
import java.util.function.IntFunction;
import java.util.stream.Stream;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.system.StreamRDF;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.exec.QueryExec;
import org.apache.jena.sparql.exec.RowSetOps;
import org.apache.jena.system.Txn;
import org.apache.jena.tdb2.DatabaseMgr;
import org.apache.jena.tdb2.loader.DataLoader;
import org.apache.jena.tdb2.loader.LoaderFactory;
import org.apache.jena.vocabulary.RDF;
import com.atomgraph.quadrocks.QuadRocksFactory;
import com.atomgraph.quadrocks.QuadRocksLoader;

/**
 * Compares QuadRocks with TDB2 on the same generated data and the same queries.
 * <p>
 * Usage: {@code Benchmark [products] [directory] [store] [query]}, where
 * {@code store} limits the run to TDB2 or QuadRocks and {@code query} to the query
 * forms whose names start with it, for profiling. An existing database in the
 * directory is reused instead of being loaded again. The data is a product
 * catalogue with offers and reviews, about 26 triples per product; the default
 * of 200,000 products gives 5.2 million triples. Both databases are created on
 * disk under the directory, loaded in transactions of the same size, and
 * queried in the same JVM.
 * <p>
 * After loading, each store is put in its best state for queries: TDB2 is
 * compacted, and QuadRocks is compacted.
 * <p>
 * Each query form is run as a batch with different parameters; a batch is run
 * 3 times to warm up and then 7 times, and the median time is reported. The
 * system properties {@code bench.warmups}, {@code bench.runs} and
 * {@code bench.batch} (triples per load transaction, default 100,000) change that.
 */
public class Benchmark {

    private static final String NS = "http://example/";
    /** Triples per transaction when loading in ordinary transactions. */
    private static final int LOAD_BATCH = Integer.getInteger("bench.batch", 100_000);
    private static final int WARMUPS = Integer.getInteger("bench.warmups", 3);
    private static final int RUNS = Integer.getInteger("bench.runs", 7);

    // ---- Data

    private static Node iri(String kind, int i) { return NodeFactory.createURI(NS + kind + i); }
    private static Node prop(String name)       { return NodeFactory.createURI(NS + name); }
    private static Node integer(int i)          { return NodeFactory.createLiteralByValue(i); }

    private static final Node label = prop("label"), price = prop("price"), producer = prop("producer"),
        feature = prop("feature"), product = prop("product"), vendor = prop("vendor"),
        reviewFor = prop("reviewFor"), reviewer = prop("reviewer"), rating = prop("rating"), text = prop("text");

    private static final int TYPES = 100, FEATURES = 2000;

    /** The triples about one product: 26 of them. */
    private static Stream<Triple> productTriples(int i, int products, Random random) {
        List<Triple> triples = new ArrayList<>(26);
        Node p = iri("product", i);
        triples.add(Triple.create(p, RDF.type.asNode(), iri("Type", i % TYPES)));
        triples.add(Triple.create(p, label, NodeFactory.createLiteralString("Product number " + i)));
        triples.add(Triple.create(p, price, integer(random.nextInt(10_000))));
        triples.add(Triple.create(p, producer, iri("producer", i % Math.max(1, products / 100))));
        for ( int f = 0; f < 6; f++ )
            triples.add(Triple.create(p, feature, iri("feature", random.nextInt(FEATURES))));
        for ( int k = 0; k < 2; k++ ) {
            Node offer = iri("offer", 2 * i + k);
            triples.add(Triple.create(offer, product, p));
            triples.add(Triple.create(offer, vendor, iri("vendor", random.nextInt(Math.max(1, products / 400)))));
            triples.add(Triple.create(offer, price, integer(random.nextInt(10_000))));
            triples.add(Triple.create(offer, label, NodeFactory.createLiteralString("Offer " + k + " of product " + i)));
            Node review = iri("review", 2 * i + k);
            triples.add(Triple.create(review, reviewFor, p));
            triples.add(Triple.create(review, reviewer, iri("person", random.nextInt(Math.max(1, products / 4)))));
            triples.add(Triple.create(review, rating, integer(1 + random.nextInt(10))));
            triples.add(Triple.create(review, text, NodeFactory.createLiteralString(
                "Review " + k + " of product " + i + ": " + Long.toHexString(random.nextLong()).repeat(6))));
        }
        return triples.stream();
    }

    /** Load the generated data in ordinary transactions; returns the number of triples added (some repeat). */
    private static long load(DatasetGraph dsg, int products) {
        Random random = new Random(42);
        long count = 0;
        int i = 0;
        while ( i < products ) {
            int from = i, to = Math.min(products, i + LOAD_BATCH / 26);
            List<Triple> batch = new ArrayList<>();
            for ( int j = from; j < to; j++ )
                productTriples(j, products, random).forEach(batch::add);
            Txn.executeWrite(dsg, () -> batch.forEach(dsg.getDefaultGraph()::add));
            count += batch.size();
            i = to;
        }
        return count;
    }

    /** Load the generated data with the QuadRocks bulk loader. */
    private static long bulkLoad(DatasetGraph dsg, int products) {
        Random random = new Random(42);
        long[] count = { 0 };
        StreamRDF loader = QuadRocksLoader.stream(dsg);
        loader.start();
        for ( int i = 0; i < products; i++ )
            productTriples(i, products, random).forEach(triple -> { loader.triple(triple); count[0]++; });
        loader.finish();
        return count[0];
    }

    /** Load the generated data with the TDB2 bulk loader (the one {@code tdb2.tdbloader} uses by default). */
    private static long bulkLoadTDB2(DatasetGraph dsg, int products) {
        Random random = new Random(42);
        long[] count = { 0 };
        DataLoader loader = LoaderFactory.phasedLoader(dsg, (format, args) -> {});
        loader.startBulk();
        StreamRDF stream = loader.stream();
        for ( int i = 0; i < products; i++ )
            productTriples(i, products, random).forEach(triple -> { stream.triple(triple); count[0]++; });
        loader.finishBulk();
        return count[0];
    }

    // ---- Queries

    private static final String PREFIXES = "PREFIX : <" + NS + "> PREFIX rdf: <" + RDF.getURI() + "> ";

    /** A query form: {@code batch} queries, the i'th made from the i'th random parameter. */
    private record QueryForm(String name, int batch, IntFunction<String> query) {}

    private static List<QueryForm> queryForms(int products) {
        Random random = new Random(7);
        int[] r = random.ints(10_000, 0, Integer.MAX_VALUE).toArray();
        return List.of(
            new QueryForm("Q1 product by subject", 2000, i ->
                "SELECT * { :product" + r[i] % products + " ?p ?o }"),
            new QueryForm("Q2 products of a producer", 500, i ->
                "SELECT ?p ?price { ?p :producer :producer" + r[i] % (products / 100) + " ; :price ?price }"),
            new QueryForm("Q3 star, filter, top 10", 200, i ->
                "SELECT ?p ?l { ?p rdf:type :Type" + r[i] % TYPES + " ; :feature :feature" + r[i + 1] % FEATURES
                + " ; :label ?l ; :price ?x FILTER(?x > 1000) } ORDER BY ?x LIMIT 10"),
            new QueryForm("Q4 reviews of a person, 3 hops", 1000, i ->
                "SELECT ?r ?rating ?producer { ?r :reviewer :person" + r[i] % (products / 4)
                + " ; :rating ?rating ; :reviewFor ?p . ?p :producer ?producer }"),
            new QueryForm("Q5 optional offers of a vendor", 20, i ->
                "SELECT * { ?p rdf:type :Type" + r[i] % TYPES + " OPTIONAL { ?o :product ?p ; :vendor :vendor"
                + r[i + 1] % (products / 400) + " } }"),
            new QueryForm("Q6 count all triples", 1, i ->
                "SELECT (count(*) AS ?c) { ?s ?p ?o }"),
            new QueryForm("Q7 count prices under 100", 1, i ->
                "SELECT (count(*) AS ?c) { ?x :price ?v FILTER(?v < 100) }"),
            new QueryForm("Q8 average rating by producer", 1, i ->
                "SELECT ?producer (avg(?rating) AS ?avg) { ?r :rating ?rating ; :reviewFor ?p . ?p :producer ?producer }"
                + " GROUP BY ?producer"),
            new QueryForm("Q9 distinct predicates", 1, i ->
                "SELECT DISTINCT ?p { ?s ?p ?o }"));
    }

    /** Run one batch, each query in its own read transaction; returns the number of result rows. */
    private static long runBatch(DatasetGraph dsg, QueryForm form) {
        long rows = 0;
        for ( int i = 0; i < form.batch; i++ ) {
            String query = PREFIXES + form.query.apply(i);
            rows += Txn.calculateRead(dsg, () -> RowSetOps.count(QueryExec.dataset(dsg).query(query).select()));
        }
        return rows;
    }

    private record Timing(double medianMillis, long rows) {}

    private static Timing time(DatasetGraph dsg, QueryForm form) {
        long rows = 0;
        for ( int i = 0; i < WARMUPS; i++ )
            rows = runBatch(dsg, form);
        double[] millis = new double[RUNS];
        for ( int i = 0; i < RUNS; i++ ) {
            long start = System.nanoTime();
            long n = runBatch(dsg, form);
            millis[i] = (System.nanoTime() - start) / 1e6;
            if ( n != rows )
                throw new IllegalStateException(form.name + ": row count changed between runs");
        }
        Arrays.sort(millis);
        return new Timing(millis[RUNS / 2], rows);
    }

    // ---- Main

    private record Store(String name, Function<String, DatasetGraph> connect,
                         ToLongBiFunction<DatasetGraph, Integer> load, Consumer<DatasetGraph> afterLoad) {}

    public static void main(String... args) throws IOException {
        java.util.Locale.setDefault(java.util.Locale.ROOT);
        int products = args.length > 0 ? Integer.parseInt(args[0]) : 200_000;
        Path directory = args.length > 1 ? Path.of(args[1]) : Files.createTempDirectory("tdb-benchmark");

        String only = args.length > 2 ? args[2] : null;
        String queryPrefix = args.length > 3 ? args[3] : "";
        List<Store> stores = Stream.of(
            new Store("TDB2", DatabaseMgr::connectDatasetGraph, Benchmark::load, dsg -> DatabaseMgr.compact(dsg, true)),
            new Store("TDB2-bulk", DatabaseMgr::connectDatasetGraph, Benchmark::bulkLoadTDB2, dsg -> {}),
            new Store("QuadRocks", QuadRocksFactory::connectDatasetGraph, Benchmark::load, QuadRocksFactory::compact),
            new Store("QuadRocks-bulk", QuadRocksFactory::connectDatasetGraph, Benchmark::bulkLoad, QuadRocksFactory::compact))
            .filter(store -> only == null || only.equals(store.name)).toList();

        Map<String, Map<String, Timing>> results = new LinkedHashMap<>();
        System.out.printf("Products: %,d  Directory: %s%n%n", products, directory);
        System.out.println("| Store | Triples added | Load (s) | Triples/s | After load (s) | Size on disk (MB) |");
        System.out.println("|---|---|---|---|---|---|");
        for ( Store store : stores ) {
            Path dir = Files.createDirectories(directory.resolve(store.name));
            DatasetGraph dsg = store.connect.apply(dir.toString());
            boolean loaded = Txn.calculateRead(dsg, () -> ! dsg.getDefaultGraph().isEmpty());
            long start = System.nanoTime();
            long triples = loaded ? 0 : store.load.applyAsLong(dsg, products);
            double loadSeconds = (System.nanoTime() - start) / 1e9;
            start = System.nanoTime();
            store.afterLoad.accept(dsg);
            double afterSeconds = (System.nanoTime() - start) / 1e9;
            System.out.printf("| %s | %,d | %.1f | %,.0f | %.1f | %,d |%n", store.name, triples, loadSeconds,
                              triples / loadSeconds, afterSeconds, sizeOnDisk(dir) / (1024 * 1024));

            Map<String, Timing> timings = new LinkedHashMap<>();
            for ( QueryForm form : queryForms(products) )
                if ( form.name.startsWith(queryPrefix) )
                    timings.put(form.name, time(dsg, form));
            results.put(store.name, timings);
        }

        System.out.println();
        System.out.println("| Query | Queries per batch | Rows | " + String.join(" (ms) | ", results.keySet()) + " (ms) |");
        System.out.println("|---|---|---|" + "---|".repeat(results.size()));
        for ( QueryForm form : queryForms(products) ) {
            List<Timing> timings = results.values().stream().map(r -> r.get(form.name)).filter(t -> t != null).toList();
            if ( timings.isEmpty() )
                continue;
            long rows = timings.get(0).rows;
            if ( timings.stream().anyMatch(t -> t.rows != rows) )
                throw new IllegalStateException(form.name + ": the stores disagree on the number of rows");
            StringBuilder line = new StringBuilder(String.format("| %s | %,d | %,d |", form.name, form.batch, rows));
            timings.forEach(t -> line.append(String.format(" %.1f |", t.medianMillis)));
            System.out.println(line);
        }
        System.exit(0);
    }

    private static long sizeOnDisk(Path dir) throws IOException {
        try ( Stream<Path> files = Files.walk(dir) ) {
            return files.filter(Files::isRegularFile).sorted(Comparator.naturalOrder()).mapToLong(f -> f.toFile().length()).sum();
        }
    }
}
