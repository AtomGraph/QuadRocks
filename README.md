# QuadRocks

Experimental [RocksDB](https://rocksdb.org/) storage for [Apache Jena](https://jena.apache.org/) datasets.

QuadRocks is an independent project of AtomGraph. It is not part of Apache Jena and not
endorsed by it; please report problems [here](https://github.com/AtomGraph/QuadRocks/issues),
not to the Jena project.

A QuadRocks dataset is a TDB2 dataset (`DatasetGraphTDB`) in which the B+Trees and node
files are replaced by RocksDB column families. Everything above the storage layer
is TDB2 itself: the query engine working on NodeIds, graph views, prefixes, the
node cache and the inlining of values.

Requires Java 25. Built against Jena 6.3.0 and RocksDB 11.14.0.

## Status

**Experimental.** It passes the test suites of Apache Jena that apply to it and has been
measured against TDB2 (see [Performance](#performance)), but it is new code that has not run in
production, and the on-disk format may change.

**Where it comes from.** The starting point was an experiment by Andy Seaborne
([afs/TDB3](https://github.com/afs/TDB3)), last updated for Jena 4.7. This repository is a
rewrite of it for Jena 6, under another name. The idea is his: keep TDB2, and replace only the
indexes and node files underneath it. Versions 0.1.0 and 0.2.0 were tagged under the earlier name.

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

installs `com.atomgraph:quadrocks` in the local Maven repository; the latest tagged version is 0.4.1. Its Fuseki image is published to Docker Hub as `atomgraph/quadrocks-fuseki` (see [Docker](#docker)). It is not published to Maven Central.

## Usage

```java
Dataset dataset = QuadRocksFactory.connectDataset("/path/to/DB");
Txn.executeWrite(dataset, () -> RDFDataMgr.read(dataset, "data.trig"));
Txn.executeRead(dataset, () -> {
    try ( QueryExecution qExec = QueryExecution.dataset(dataset).query("SELECT * { ?s ?p ?o } LIMIT 10").build() ) {
        ResultSetFormatter.out(qExec.execSelect());
    }
});
QuadRocksFactory.release(dataset);
```

`QuadRocksFactory.createDataset()` gives an in-memory dataset.

### Bulk loading and optimizing

```java
DatasetGraph dsg = QuadRocksFactory.connectDatasetGraph("/path/to/DB");
QuadRocksLoader.load(dsg, "data.nq.gz");
QuadRocksFactory.optimize(dsg);
```

`QuadRocksLoader` adds data in large batches that RocksDB takes in as sorted files. A batch is held
on the Java heap, and ends after 500,000 triples and quads or 256 MB of index entries and new terms,
whichever comes first, so that long literals do not make it larger; `QuadRocksLoader.stream(dsg,
maxQuads, maxBytes)` and `load(dsg, maxQuads, maxBytes, files...)` take other limits, for a small
heap. It is not a transaction: if a load does not finish, the dataset is refused the next
time it is connected and has to be rebuilt. `QuadRocksFactory.optimize` compacts the data and
writes the statistics that the query optimizer uses from the next connect.

### Fuseki

With the QuadRocks jar and `rocksdbjni` on the classpath of a Fuseki server, a dataset is configured
by its assembler description (the [Docker image](#docker) has both):

```turtle
PREFIX fuseki: <http://jena.apache.org/fuseki#>
PREFIX quadrocks:   <https://w3id.org/atomgraph/quadrocks#>

<#service> a fuseki:Service ;
    fuseki:name "ds" ;
    fuseki:endpoint [ fuseki:operation fuseki:query ] ;
    fuseki:endpoint [ fuseki:operation fuseki:update ] ;
    fuseki:endpoint [ fuseki:operation fuseki:gsp-rw ] ;
    fuseki:dataset <#dataset> .

<#dataset> a quadrocks:Dataset ;
    quadrocks:location "/path/to/DB" ;        # or "--mem--"
    quadrocks:unionDefaultGraph true .        # optional
```

The assembler registers itself when Jena initializes. `ja:context` settings are applied to the
dataset. Outside Fuseki, `QuadRocksFactory.assembleDataset(file)` builds the dataset from such a file.
Fuseki's compaction operation (`/$/compact`) is for TDB2 databases and does not act on a QuadRocks
dataset. A QuadRocks dataset does not need it: see [Compaction](#compaction).

A location's directory is created when the dataset is first opened, with any folders above it that
are missing, as TDB2 does.

#### Datasets added and deleted with the admin operation

Fuseki's admin operation (`/$/datasets`) adds a dataset from a template by type (`dbType=tdb2`
uses `templates/config-tdb2` in the server's area, `FUSEKI_BASE`), and a template there can describe
a QuadRocks dataset instead:

```turtle
<#dataset> a quadrocks:Dataset ;
    quadrocks:location "{FUSEKI_BASE}/databases/{NAME}" .
```

`DELETE /$/datasets/NAME` removes the dataset from the server and closes it, which releases its
database. Fuseki then deletes a TDB2 database's files, but only when it added the dataset itself
(the dataset has a configuration file in the server's `configuration` area) and the files are at
`databases/NAME` in the server's area and are not a symbolic link. QuadRocks does the same for a
QuadRocks database, through a Fuseki module in the QuadRocks jar that Fuseki finds on its classpath,
with one more condition: the dataset's own location must be that directory. A database of a dataset
from the server's configuration file, or one stored anywhere else, is never deleted. A dataset added
again with the same name is then a new, empty one.

### Memory

RocksDB's memory is outside the Java heap and shared by all QuadRocks datasets of a JVM, so that it
does not grow with the number of datasets open:

- **The block cache** keeps uncompressed blocks. By default it is a third of the memory of the
  machine or container that the heap can not take, and at least 512 MB; set it in bytes with
  `-Dquadrocks.blockCacheSize`. It should not be much smaller than the data that queries touch.
- **The write buffers** (memtables) hold recent writes until they are written to files. Every
  column family has its own, up to two of 64 MB, and a database has about fifteen; a database written
  to a little and then left idle keeps what it holds. All the write buffers of the JVM are kept
  within one limit together, by default a quarter of the block cache and at most 256 MB; set it in bytes with
  `-Dquadrocks.writeBufferSize`. Their memory is charged to the block cache, so the two together
  stay within the size of the cache. When the total is over the limit, a write flushes the database
  it writes to, and every second the databases that hold the most are flushed, down to half the
  limit. A smaller limit means more, smaller files to compact.

Both are set when the first database is opened. The index and Bloom filters of the stored files are
held in memory as well, outside the cache, about 1.3 bytes for each stored key (a triple is four
keys, a quad nine).


## Docker

`atomgraph/quadrocks-fuseki` is Apache Jena Fuseki 6.3.0 with QuadRocks on its classpath, published
to Docker Hub for `linux/amd64` and `linux/arm64` when a version is tagged. It is built like
[`atomgraph/fuseki`](https://github.com/AtomGraph/fuseki-docker) (Apache Jena's reduced-footprint
Fuseki image) and can replace it: the same port (3030), user (`fuseki`, uid 1000), directories
(`/fuseki/databases`, `/fuseki/logs`), `JAVA_OPTIONS` variable (default `-Xmx4096m -Xms4096m`), and the
arguments after the image name are the Fuseki server's. It runs on Java 25.

Tags: `latest`, the version (`0.4.1`), the minor version (`0.4`) and the major version (`0`).

A QuadRocks dataset is configured by an assembler description, given with `--config`. The image
contains an example, `/fuseki/config.ttl` ([docker/config.ttl](docker/config.ttl)): one dataset at
`/ds`, stored in `/fuseki/databases/ds`, with the usual endpoints (`/ds/sparql`, `/ds/query`,
`/ds/update`, `/ds/data`, `/ds/get`):

    docker run --rm -p 3030:3030 -v quadrocks-data:/fuseki/databases \
        atomgraph/quadrocks-fuseki --config config.ttl

Your own configuration is mounted and named the same way:

    docker run --rm -p 3030:3030 -v quadrocks-data:/fuseki/databases \
        -v $(pwd)/config.ttl:/fuseki/my-config.ttl:ro \
        atomgraph/quadrocks-fuseki --config my-config.ttl

In Docker Compose:

```yaml
services:
  fuseki:
    image: atomgraph/quadrocks-fuseki:0.4.1
    command: [ "--config", "config.ttl" ]
    environment:
      JAVA_OPTIONS: "-Xmx2g"
    ports:
      - "3030:3030"
    volumes:
      - data:/fuseki/databases
volumes:
  data:
```

RocksDB's block cache and write buffers are outside the Java heap (see [Memory](#memory)): give the container more
memory than `-Xmx`. Any other Fuseki arguments work as in `atomgraph/fuseki` (`--mem /ds`, `--tdb2
--loc ...`, `--help`).

To build the image from this source tree:

    docker build -t quadrocks-fuseki .

### Smoke test

[docker/smoke-test.sh](docker/smoke-test.sh), run by CI on every pull request, starts the image with
the example configuration and writes 3,000 small documents, each its own named graph of 12 triples,
the way an application that keeps one document per graph writes them: a Graph Store `PUT` of the
document, then a SPARQL update (its modification time, and a link to it from a container graph), one
request at a time. It checks the counts (3,001 graphs, 42,000 quads), restarts the server, checks them
again, and measures the database on disk. Then it does the same with `atomgraph/fuseki:6.1.0` and a
TDB2 database, and measures that again after `tdb2.tdbcompact`.

One run on one machine (an Apple silicon laptop, Docker Desktop, `-Xmx1g`):

| | Time for the 6,000 requests | Size on disk |
|---|---|---|
| QuadRocks | 15 s | 10.2 MB |
| TDB2, as written | 124 s | 1,427.1 MB |
| TDB2, after compaction | | 17.2 MB |

TDB2 keeps the blocks that each write transaction superseded until it is compacted, and here every
request is a write transaction; RocksDB drops them as it compacts in the background (see
[Compaction](#compaction)). Much of the QuadRocks size does not grow with the data: with 50 documents, the database was already
4.7 MB (TDB2 compacted: 0.5 MB).

## Design

| Class | Role |
|---|---|
| `QuadRocksFactory` | Connect to, create, release, compact and optimize datasets. |
| `QuadRocksLoader` | Bulk loading. |
| `assembler.DatasetAssemblerQuadRocks` | Builds a dataset from an assembler description, for Fuseki. |
| `store.QuadRocksStorageBuilder` | Assembles the TDB2 dataset structure over RocksDB. |
| `store.RocksDatabase` | The open database: column families and native resources. |
| `store.RocksTransactions` | Gives each DBOE transaction its `RocksTxn`. |
| `store.RocksTxn` | The storage view of one transaction. |
| `store.RocksScan`, `store.RocksCursor` | An ordered scan, and the native iterator under it. |
| `store.RankedTupleIndex` | Makes TDB choose the PSO index (in `GRAPH ?g`, PSGO) for partly bound patterns. |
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
`-Dquadrocks.cursor=jni`, the Java API is used instead. Run the JVM with
`--enable-native-access=ALL-UNNAMED`.

Column families: one per tuple index (`SPO`, `PSO`, `POS`, `OSP`, `GSPO`, ..., `GPU`),
and two per node table (`nodes`: term hash to NodeId; `nodes-data`: NodeId to term;
likewise `prefixes`). [STORAGE.md](STORAGE.md) describes the keys and values.

### Compaction

RocksDB compacts by itself, in the background, all the time: data that has been overwritten or
deleted is dropped as files are merged, so a dataset that is updated does not keep growing and
no compaction has to be run to get space back. This is unlike TDB2, where the space of
superseded blocks comes back only when `DatabaseMgr.compact` is run. `QuadRocksFactory.compact`
(and `optimize`, which calls it) asks RocksDB for a full compaction at once, which is worth
doing after a bulk load; it is never required.

## Tests

`mvn verify` runs QuadRocks against the test suites of Apache Jena:

- the DBOE index and range index tests, and the TDB2 tuple index and node table tests, on the storage classes;
- the ARQ dataset, graph, transaction lifecycle, promotion and isolation tests, on the dataset;
- SPARQL query evaluation from test manifests: the TDB2 scripts, the ARQ scripts and the W3C SPARQL 1.0, 1.1 and 1.2 suites.
  The manifests and data are unpacked from the Jena source release during the build.
  18 of the 685 evaluation tests are excluded, listed in `TestScripts`: TDB2 gives the same
  non-standard results for them (values are stored in canonical form; no empty named graphs).

Two more tests are its own, in `com.atomgraph.quadrocks.stress`. Both apply a sequence of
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
| `-Dquadrocks.crash.rounds=2000`: 2,000 kills | Every dataset consistent. 208 kills fell while the database was being opened; 156 fell after a commit and before the process could report it. |
| `-Dquadrocks.crash.loadRounds=50`: 50 bulk loads killed | 45 datasets refused, 5 complete, none partial. |
| `-Dquadrocks.soak.seconds=3600`: an hour of readers and writers | 220,890 commits, 94,724 aborts, 86,315 read transactions, no wrong state. Process memory between 1.2 and 1.8 GB with no trend; database 8 - 68 MB on disk throughout; no snapshot left open. |

The process is killed, not the machine: what the operating system had accepted is still written.
Loss of power and failure of the disk are not covered.

## Performance

Measured against TDB2 on generated data, on a real dataset and with BSBM; details, method and everything that was tried are in
[PERFORMANCE.md](PERFORMANCE.md).

| | QuadRocks compared with TDB2 |
|---|---|
| A real workload: [LTLOD](https://github.com/AtomGraph/LTLOD), 33 million quads, 53 queries | Same answers; 20% less time in total; a quarter of the disk space |
| [BSBM](PERFORMANCE.md#bsbm), 25 million triples, through Fuseki | 1.7 times the query mixes per hour with 1 client, 10.7 times with 8; same results |
| Lookups and selective queries | Level (within 25% either way) |
| Large joins whose input is in index order | 1.8 - 2.5 times faster |
| Queries that read a whole index | About 2 times slower |
| Bulk load | Slower with enough memory (by 5 - 35% in different runs); 18 times faster when memory is short |
| Data three times the size of the memory for caches | 4 - 75 times faster on queries that probe indexes at random; still 2 times slower on whole-index scans |
| Load in ordinary transactions | Faster. QuadRocks stays small on disk, because RocksDB compacts in the background; TDB2 grows until `DatabaseMgr.compact` is run |
| Size on disk | A quarter to a third of a compacted or bulk-loaded TDB2 database (25 - 34% over four datasets) |
| Memory for the same work | About 1 GB less at 26 million triples |

## Limitations

- A write transaction is held in memory until it commits. Use `QuadRocksLoader` for large loads.
- Reading a whole index is about twice as slow as in TDB2. See [PERFORMANCE.md](PERFORMANCE.md).
- No command line tools yet.
- The on-disk format is not stable.
