# TDB3

Experimental [Apache Jena](https://jena.apache.org/) TDB storage on [RocksDB](https://rocksdb.org/).

A TDB3 dataset is a TDB2 dataset (`DatasetGraphTDB`) in which the B+Trees and node
files are replaced by RocksDB column families. Everything above the storage layer
is TDB2 itself: the query engine working on NodeIds, graph views, prefixes, the
node cache and the inlining of values.

Requires Java 25. Built against Jena 6.3.0 and RocksDB 11.14.0.

## Status

**Experimental.** It passes the test suites of Apache Jena that apply to it and has been
measured against TDB2 (see [Performance](#performance)), but it is new code that has not run in
production, and the on-disk format may change. It is not part of Apache Jena.

**Where it comes from.** TDB3 began as an experiment by Andy Seaborne
([afs/TDB3](https://github.com/afs/TDB3)), last updated for Jena 4.7. This repository is a
rewrite of it for Jena 6. The idea is his: keep TDB2, and replace only the indexes and node
files underneath it.

**How it was written.** The rewrite, the test harness, the benchmarks and this documentation
were produced in December 2026 with an AI coding assistant (Claude, by Anthropic), directed by
AtomGraph; the commits say so. What that means for trusting it:

- *Checked by tests on every build:* behaviour as a Jena dataset, transactions, and SPARQL
  evaluation, by Jena's own suites (see [Tests](#tests)); the answers to 53 real queries were
  compared with TDB2's once ([PERFORMANCE.md](PERFORMANCE.md)).
- *Measured, mostly once, on one machine:* every performance figure. The comparisons with data
  larger than memory are single runs.
- *Tried once, at length:* a writing process killed 2,000 times, and an hour of readers beside
  writers, with nothing lost or inconsistent (see [Tests](#tests)).
- *Not tested:* failure of the machine or the disk, servers running for days, Windows.

## Building

    mvn install

installs `com.atomgraph:tdb3` in the local Maven repository; the latest tagged version is 0.2.0. It is not published to Maven Central.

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
Fuseki's compaction operation (`/$/compact`) is for TDB2 databases and does not act on a TDB3
dataset. A TDB3 dataset does not need it: see [Compaction](#compaction).

### Memory

RocksDB keeps uncompressed blocks in a block cache outside the Java heap, shared by all TDB3
datasets of a JVM. By default it is a third of the memory of the machine or container that the
heap can not take, and at least 512 MB; set it in bytes with `-Dtdb3.blockCacheSize`. It should
not be much smaller than the data that queries touch. The index and Bloom filters of the stored
files are held in memory as well, about 1.3 bytes for each stored key (a triple is four keys, a
quad eight).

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

### Compaction

RocksDB compacts by itself, in the background, all the time: data that has been overwritten or
deleted is dropped as files are merged, so a dataset that is updated does not keep growing and
no compaction has to be run to get space back. This is unlike TDB2, where the space of
superseded blocks comes back only when `DatabaseMgr.compact` is run. `TDB3Factory.compact`
(and `optimize`, which calls it) asks RocksDB for a full compaction at once, which is worth
doing after a bulk load; it is never required.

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

Two more tests are TDB3's own, in `com.atomgraph.tdb3.stress`. Both apply a sequence of
transactions whose result is known exactly, so that anything else in the dataset is an error.

- `TestCrashRecovery` kills a process that is writing, at a random moment, and checks what the
  next process finds: exactly the state after some transaction, none missing whose commit had
  returned, and the same tuples in every index. A bulk load that is killed must leave a dataset
  that is refused, or complete.
- `TestConcurrentReadersWriter` runs six readers beside two writers that commit, abort and
  promote. Every read transaction must see one committed state for as long as it lasts, and
  never one older than a commit that had returned before it began.

The build runs them briefly (8 kills, 5 seconds). The longer trial, once, on one machine:

| Trial | Result |
|---|---|
| `-Dtdb3.crash.rounds=2000`: 2,000 kills | Every dataset consistent. 208 kills fell while the database was being opened; 156 fell after a commit and before the process could report it. |
| `-Dtdb3.crash.loadRounds=50`: 50 bulk loads killed | 45 datasets refused, 5 complete, none partial. |
| `-Dtdb3.soak.seconds=3600`: an hour of readers and writers | 220,890 commits, 94,724 aborts, 86,315 read transactions, no wrong state. Process memory between 1.2 and 1.8 GB with no trend; database 8 - 68 MB on disk throughout; no snapshot left open. |

The process is killed, not the machine: what the operating system had accepted is still written.
Loss of power and failure of the disk are not covered.

## Performance

Measured against TDB2 on generated data, on a real dataset and with BSBM; details, method and everything that was tried are in
[PERFORMANCE.md](PERFORMANCE.md).

| | TDB3 compared with TDB2 |
|---|---|
| A real workload: [LTLOD](https://github.com/AtomGraph/LTLOD), 33 million quads, 53 queries | Same answers; 20% less time in total; a quarter of the disk space |
| [BSBM](PERFORMANCE.md#bsbm), 25 million triples, through Fuseki | 1.7 times the query mixes per hour with 1 client, 10.7 times with 8; same results |
| Lookups and selective queries | Level (within 25% either way) |
| Large joins whose input is in index order | 1.8 - 2.5 times faster |
| Queries that read a whole index | About 2 times slower |
| Bulk load | Slower with enough memory (by 5 - 35% in different runs); 18 times faster when memory is short |
| Data three times the size of the memory for caches | 4 - 75 times faster on queries that probe indexes at random; still 2 times slower on whole-index scans |
| Load in ordinary transactions | Faster. TDB3 stays small on disk, because RocksDB compacts in the background; TDB2 grows until `DatabaseMgr.compact` is run |
| Size on disk | 3.3 - 4 times smaller than a compacted or bulk-loaded TDB2 database |
| Memory for the same work | About 1 GB less at 26 million triples |

## Limitations

- A write transaction is held in memory until it commits. Use `TDB3Loader` for large loads.
- Reading a whole index is about twice as slow as in TDB2. See [PERFORMANCE.md](PERFORMANCE.md).
- No command line tools yet.
- The on-disk format is not stable.
