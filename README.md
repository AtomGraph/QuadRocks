# TDB3

Experimental [Apache Jena](https://jena.apache.org/) TDB storage on [RocksDB](https://rocksdb.org/).

A TDB3 dataset is a TDB2 dataset (`DatasetGraphTDB`) in which the B+Trees and node
files are replaced by RocksDB column families. Everything above the storage layer
is TDB2 itself: the query engine working on NodeIds, graph views, prefixes, the
node cache and the inlining of values.

Requires Java 25. Built against Jena 6.3.0 and RocksDB 11.14.0.

## Usage

```java
Dataset dataset = TDB3Factory.connectDataset("/path/to/DB");
Txn.executeWrite(dataset, () -> RDFDataMgr.read(dataset, "data.trig"));
Txn.executeRead(dataset, () -> {
    try ( QueryExecution qExec = QueryExecution.dataset(dataset).query("SELECT * { ?s ?p ?o } LIMIT 10").build() ) {
        ResultSetFormatter.out(qExec.execSelect());
    }
});
TDB3Factory.release(dataset);
```

`TDB3Factory.createDataset()` gives an in-memory dataset.

### Bulk loading and optimizing

```java
DatasetGraph dsg = TDB3Factory.connectDatasetGraph("/path/to/DB");
TDB3Loader.load(dsg, "data.nq.gz");
TDB3Factory.optimize(dsg);
```

`TDB3Loader` adds data in large batches that RocksDB takes in as sorted files, in bounded
memory. It is not a transaction: if a load does not finish, the dataset is refused the next
time it is connected and has to be rebuilt. `TDB3Factory.optimize` compacts the data and
writes the statistics that the query optimizer uses from the next connect.

### Fuseki

With the TDB3 jar and `rocksdbjni` on the classpath of a Fuseki server, a dataset is configured
by its assembler description:

```turtle
PREFIX fuseki: <http://jena.apache.org/fuseki#>
PREFIX tdb3:   <https://w3id.org/atomgraph/tdb3#>

<#service> a fuseki:Service ;
    fuseki:name "ds" ;
    fuseki:endpoint [ fuseki:operation fuseki:query ] ;
    fuseki:endpoint [ fuseki:operation fuseki:update ] ;
    fuseki:endpoint [ fuseki:operation fuseki:gsp-rw ] ;
    fuseki:dataset <#dataset> .

<#dataset> a tdb3:DatasetTDB3 ;
    tdb3:location "/path/to/DB" ;        # or "--mem--"
    tdb3:unionDefaultGraph true .        # optional
```

The assembler registers itself when Jena initializes. `ja:context` settings are applied to the
dataset. Outside Fuseki, `TDB3Factory.assembleDataset(file)` builds the dataset from such a file.
The Fuseki administration operations that are specific to TDB2 (compaction, backup) do not apply
to TDB3 datasets.

## Design

| Class | Role |
|---|---|
| `TDB3Factory` | Connect to, create, release, compact and optimize datasets. |
| `TDB3Loader` | Bulk loading. |
| `assembler.DatasetAssemblerTDB3` | Builds a dataset from an assembler description, for Fuseki. |
| `store.TDB3StorageBuilder` | Assembles the TDB2 dataset structure over RocksDB. |
| `store.RocksDatabase` | The open database: column families and native resources. |
| `store.RocksTransactions` | Gives each DBOE transaction its `RocksTxn`. |
| `store.RocksTxn` | The storage view of one transaction. |
| `store.RocksScan`, `store.RocksCursor` | An ordered scan, and the native iterator under it. |
| `store.RankedTupleIndex` | Makes TDB choose the PSO index for partly bound patterns. |
| `store.RocksRangeIndex` | A DBOE `RangeIndex` in a column family; used for every tuple index. |
| `store.RocksNodeTable` | NodeId to RDF term, in a column family. |

Transactions are the same as TDB2 from the outside: multiple readers and a single
writer, serializable. A reader reads a RocksDB snapshot. A writer keeps its
changes in memory in key order, reads through them, and applies them
atomically, synced to disk, at commit. RocksDB's write-ahead log provides
durability and recovery, so the DBOE journal is not used.

Scans step through RocksDB iterators by calling the RocksDB C API with the Java
foreign function interface, which costs about a third less per entry than the
RocksDB Java API. If the C API can not be found in the loaded library, or with
`-Dtdb3.cursor=jni`, the Java API is used instead. Run the JVM with
`--enable-native-access=ALL-UNNAMED`.

Column families: one per tuple index (`SPO`, `PSO`, `POS`, `OSP`, `GSPO`, ..., `GPU`),
and two per node table (`nodes`: term hash to NodeId; `nodes-data`: NodeId to term;
likewise `prefixes`).

## Tests

`mvn verify` runs TDB3 against the test suites of Apache Jena:

- the DBOE index and range index tests, and the TDB2 tuple index and node table tests, on the storage classes;
- the ARQ dataset, graph, transaction lifecycle, promotion and isolation tests, on the dataset;
- SPARQL query evaluation from test manifests: the TDB2 scripts, the ARQ scripts and the W3C SPARQL 1.0, 1.1 and 1.2 suites.
  The manifests and data are unpacked from the Jena source release during the build.
  18 of the 685 evaluation tests are excluded, listed in `TestScripts`: TDB2 gives the same
  non-standard results for them (values are stored in canonical form; no empty named graphs).

## Performance

All figures are from `org.seaborne.tdb3.bench.Benchmark` (in the test sources) on one machine:
Apple M-series, 12 cores, JDK 25, Jena 6.3.0, RocksDB 11.14.0. The data is a generated product
catalogue with offers and reviews, 5.2 million triples, which fits in memory for both stores.
Both stores are on disk and queried in the same JVM; each query form is run as a batch with
different parameters, 3 warm-up runs and then the median of 7. Row counts are checked to be
equal. Run-to-run noise is about 10%, and occasionally much more for loading.

To reproduce:

    mvn -q test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt -Dmdep.includeScope=test
    java --enable-native-access=ALL-UNNAMED -Xmx8g -cp target/classes:target/test-classes:$(cat target/cp.txt) \
        org.seaborne.tdb3.bench.Benchmark 200000 /tmp/bench

### TDB3 against TDB2

| Query | Queries per batch | TDB2 (ms) | TDB3 (ms) | TDB3 / TDB2 |
|---|---|---|---|---|
| Q1 product by subject | 2,000 | 82.7 | 76.7 | 0.93 |
| Q2 products of a producer | 500 | 89.5 | 108.2 | 1.21 |
| Q3 star join, filter, top 10 | 200 | 134.5 | 105.0 | 0.78 |
| Q4 reviews of a person, 3 hops | 1,000 | 67.0 | 85.6 | 1.28 |
| Q5 optional offers of a vendor | 20 | 178.0 | 188.4 | 1.06 |
| Q6 count all triples | 1 | 486.7 | 1051.1 | 2.16 |
| Q7 count prices under 100 | 1 | 91.1 | 178.1 | 1.96 |
| Q8 average rating by producer (3-pattern join over everything) | 1 | 1017.4 | 563.3 | 0.55 |
| Q9 distinct predicates | 1 | 1971.0 | 2350.9 | 1.19 |

| | TDB2 | TDB3 | TDB3, bulk loader |
|---|---|---|---|
| Load, triples/s | 144,000 - 160,000 | 157,000 - 181,000 | 185,000 - 209,000 |
| Size on disk | 7.1 GB | 273 MB | 259 MB |

Load rates are ranges over several runs (100,000-triple transactions for the first two columns).
The TDB2 size is what `du` reports after loading in 52 transactions; TDB2 does not reuse the
space of superseded blocks until it is compacted.

In short: TDB3 is level with TDB2 on selective queries, faster on a large join whose input is in
index order, about twice as slow on queries that read a whole index, faster to load, and about
26 times smaller.

### What the storage operations cost

This is why the results are what they are. Measured on the SPO index of the same data:

| Operation | TDB2 (B+Tree, memory mapped) | TDB3 (RocksDB) |
|---|---|---|
| Scan, per entry, through the tuple index | 24 ns | about 100 ns |
| Probe for a subject, about 6 entries, random order | 1.3 - 1.6 us | 2.5 - 3.3 us |
| Probe for a subject, in key order | 0.9 us | 1.3 us (before cursors kept their place) |
| Is this triple present, random order | 0.8 us | 2.0 - 2.6 us |

And inside RocksDB, called directly:

| RocksDB operation | Cost |
|---|---|
| Step an iterator to the next entry and check it | about 60 ns |
| Read the key: new `byte[]` or direct buffer through the Java API | + 88 ns |
| Read the key: into a reused `byte[]` through the Java API | + 38 ns |
| Read the key: C API through the foreign function interface | + 3 ns |
| Seek to a random key | 750 - 850 ns |
| Get a key that exists | 1.6 - 2.0 us |
| Get a key that does not exist (Bloom filter) | 0.4 us |

Stepping a RocksDB iterator costs about 60 ns whatever the caller does, against 24 ns for a whole
B+Tree scan step in TDB2. That is the floor under Q6, Q7 and Q9. A seek costs as much as a dozen
steps, which is why the order in which a join probes an index matters so much more here than in TDB2.

### What made a difference

In the order the changes were made; Q6 and Q8 are the scan and join queries above.

| Change | Effect |
|---|---|
| First working version: a RocksDB `WriteBatchWithIndex` per write transaction, a new iterator per scan | Load 80,000 triples/s. Q6 1452 ms, Q8 2049 ms. |
| Reuse iterators within a transaction | Q8 1548 ms, Q5 263 to 194 ms. A query makes one scan per join probe, and creating an iterator costs far more than moving one. |
| Read keys into a reused array | Q6 1080 ms. |
| Keep a write transaction's changes in sorted maps in Java, merged into scans, instead of the indexed write batch | Load 177,000 triples/s. Profiling had 46% of load time in the batch's `put`, 24% reading back through it and 30% in the commit. |
| Identity maps for anything keyed by `ColumnFamilyHandle` | Its `hashCode` is a native call. With the previous change: Q8 1130 - 1200 ms, Q2 179 to 123 ms. |
| Step and read keys through the RocksDB C API with the foreign function interface | 100 to 67 ns per entry. Q6 1040 ms, Q7 164 to 141 ms. |
| PSO index, and cursors that stay where a scan left them | Q8 563 ms. See below. |

**Joins as merges.** TDB joins by taking each solution so far and probing an index for the next
pattern. With a B+Tree a probe is cheap. With RocksDB a probe is a seek, unless the cursor is
already in the right place. A cursor now remembers where its last scan ended, and a scan that
starts exactly there starts without a seek. That happens when probes arrive in the order of the
index, and the PSO index makes it happen for joins on the subject: `?r :rating ?x` is scanned
through PSO in subject order, so the probes for `?r :reviewFor ?p` walk the `:reviewFor` part of
PSO one step at a time. TDB2's nested loop join then does the work of a merge join, with no change
to the query engine. With PSO present but not preferred for these probes, Q8 takes 950 ms; with it
preferred, 563 ms.

The price of PSO is one more index to write: 273 MB instead of 231 MB, and somewhat slower loading
(157,000 - 176,000 triples/s in ordinary transactions, against 177,000 - 181,000). Q7 became slower (141 to 178 ms), because its pattern is now scanned in subject
order through PSO where it was scanned through POS before; I have not looked into why that costs more.

### What made no difference

- RocksDB table and read options, each measured on scans, seeks and gets and all within noise:
  block restart interval 1 and 4, no delta encoding, 4K / 32K / 64K blocks, no compression, hash
  index in data blocks, `HyperClockCache`, index and filter blocks outside the block cache,
  `ignore_range_deletions`, `pin_data`, no checksum verification, reading at a snapshot or not.
- Memory-mapped reads of uncompressed tables were much slower (seek 2.3 us, get 82 us).
- `keyExists`, and `get` into a reused buffer, cost the same as `get`.
- The bulk loader is at most 10 - 20% faster than ordinary transactions at this size. Once the
  write batch was gone the commit was no longer the bottleneck; term handling and the sorted
  maps are. Its use is that it loads any amount of data in bounded memory.

### What was found out about TDB2

- TDB2 fails the same 18 of the 685 SPARQL evaluation tests that are excluded here, on the same
  manifests. They are about the lexical form of numbers, booleans and dates (TDB stores the value)
  and about empty named graphs (TDB has none), except `BNODE(str)`, whose cause I did not look for.
- `TupleIndexRecord` returns the match for a pattern with every term fixed in the order of the
  index, not as S, P, O. TDB2 never notices, because such a pattern always goes to the first index,
  SPO. With PSO listed first, TDB2 with its own storage gives wrong answers for patterns with
  variables inside triple terms. `RankedTupleIndex` keeps such patterns on the primary index.

### Not measured yet

- Data larger than memory. Everything above is the case that suits TDB2 best; its files are 26
  times larger and would stop fitting in memory first.
- Concurrent readers and writers.
- Named graphs: the benchmark uses the default graph only.

## Limitations

- A write transaction is held in memory until it commits. Use `TDB3Loader` for large loads.
- Reading a whole index is about twice as slow as in TDB2 when the data fits in memory. See Performance.
- No command line tools yet.
- The on-disk format is not stable.
