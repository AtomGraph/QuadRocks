# QuadRocks performance

Measurements of QuadRocks against TDB2, what explains them, and what was tried. See the
[README](README.md) for what QuadRocks is.

## Setup

All figures are from `com.atomgraph.quadrocks.bench.Benchmark` (in the test sources) on one machine:
Apple M-series, 12 cores, JDK 25, Jena 6.3.0, RocksDB 11.14.0. The data is a generated product
catalogue with offers and reviews, 26 triples per product, all in the default graph. Both stores
are on disk. Each query form is run as a batch with different parameters, and the median time of
the batch is reported. Row counts are checked to be equal between the stores. Run-to-run noise
is about 10%, and occasionally much more for loading.

The queries:

| | Query form | Shape |
|---|---|---|
| Q1 | `:productN ?p ?o` | Lookup by subject |
| Q2 | `?p :producer :producerN ; :price ?price` | Lookup by object, then a probe for each result |
| Q3 | `?p a :TypeN ; :feature :featureM ; :label ?l ; :price ?x FILTER(?x > 1000)`, ordered, top 10 | Star join with a filter |
| Q4 | `?r :reviewer :personN ; :rating ?x ; :reviewFor ?p . ?p :producer ?producer` | Three hops from one person |
| Q5 | `?p a :TypeN OPTIONAL { ?o :product ?p ; :vendor :vendorM }` | Optional, many probes |
| Q6 | `SELECT (count(*) AS ?c) { ?s ?p ?o }` | Scan of everything |
| Q7 | `SELECT (count(*) AS ?c) { ?x :price ?v FILTER(?v < 100) }` | Scan of one predicate with a filter |
| Q8 | `?r :rating ?x ; :reviewFor ?p . ?p :producer ?producer`, average by producer | Join over all the data |
| Q9 | `SELECT DISTINCT ?p { ?s ?p ?o }` | Scan of everything, with distinct |

To reproduce:

    mvn -q test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt -Dmdep.includeScope=test
    java --enable-native-access=ALL-UNNAMED -Xmx8g -cp target/classes:target/test-classes:$(cat target/cp.txt) \
        com.atomgraph.quadrocks.bench.Benchmark 200000 /tmp/bench

## Data that fits in memory

5.2 million triples (200,000 products), both stores in one JVM with an 8 GB heap, 3 warm-up runs
and then the median of 7.

| Query | Queries per batch | TDB2 (ms) | QuadRocks (ms) | QuadRocks / TDB2 |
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

| | TDB2 | QuadRocks | QuadRocks, bulk loader |
|---|---|---|---|
| Load, triples/s | 144,000 - 160,000 | 157,000 - 181,000 | 185,000 - 209,000 |
| Size on disk, compacted | 992 MB | 272 MB | 259 MB |
| Size on disk, as loaded | 7.1 GB | 273 MB | 259 MB |

Load rates are ranges over several runs, in 100,000-triple transactions for the first two columns.
With 1,000,000-triple transactions TDB2 loaded at 216,000 triples/s and QuadRocks at 161,000 in one run.
TDB2 does not reuse the space of superseded blocks until `DatabaseMgr.compact` is run, which took
36 s here; the query timings above were taken before compaction, and a run after it gave the same
picture.

In short: QuadRocks is level with TDB2 on selective queries, faster on a large join whose input is in
index order, about twice as slow on queries that read a whole index, comparable to load, and
3.6 times smaller than a compacted TDB2 database.

## Limited memory

26 million triples (1,000,000 products) in a Docker container with a hard memory limit, which
covers the Java heap, RocksDB's caches and the page cache that TDB2's memory-mapped files and
RocksDB's files live in. Each store runs in its own container, on a Docker volume on an SSD,
loaded with its own bulk loader (TDB2: the phased loader, the default of `tdb2.tdbloader`; QuadRocks:
`QuadRocksLoader`), QuadRocks then compacted. 1 warm-up run, then the median of 3.

To reproduce, for each of `TDB2-bulk` and `QuadRocks-bulk`:

    src/test/scripts/benchmark-limited-memory.sh QuadRocks-bulk 1000000 4g 1500m

### 4 GB container, 1.5 GB heap

| | TDB2 | QuadRocks |
|---|---|---|
| Load, triples/s | 231,228 | 213,847 |
| Size on disk | 4,351 MB | 1,302 MB |
| Peak memory of the container | 4.0 GB (the limit) | 2.96 GB |

| Query | TDB2 (ms) | QuadRocks (ms) | QuadRocks / TDB2 |
|---|---|---|---|
| Q1 product by subject | 81.4 | 86.0 | 1.06 |
| Q2 products of a producer | 124.9 | 129.5 | 1.04 |
| Q3 star join, filter, top 10 | 716.2 | 882.5 | 1.23 |
| Q4 reviews of a person, 3 hops | 81.5 | 114.6 | 1.41 |
| Q5 optional offers of a vendor | 1452.3 | 1018.9 | 0.70 |
| Q6 count all triples | 2255.6 | 5148.6 | 2.28 |
| Q7 count prices under 100 | 426.1 | 920.0 | 2.16 |
| Q8 average rating by producer | 6119.6 | 2476.3 | 0.40 |
| Q9 distinct predicates | 8792.4 | 11054.7 | 1.26 |

The picture is the one for data that fits in memory, at five times the size: lookups level,
scans about twice as slow in QuadRocks, the large joins faster in QuadRocks (Q8 by 2.5 times). TDB2's
4.35 GB did not fit in the roughly 2.5 GB left for file caches, but on a fast SSD and with these
queries that did not hurt it much. QuadRocks needed 1 GB less memory for the same work.

### 2.5 GB container, 1 GB heap

The same data and method with less memory: about 1.5 GB is left for file caches, a third of
TDB2's files and a little more than all of QuadRocks'.

| | TDB2 | QuadRocks |
|---|---|---|
| Load, triples/s | 18,894 | 350,725 |
| Load time | 23 minutes | 74 seconds |
| Size on disk | 4,351 MB | 1,302 MB |

| Query | TDB2 (ms) | QuadRocks (ms) | QuadRocks / TDB2 |
|---|---|---|---|
| Q1 product by subject | 81.8 | 90.4 | 1.11 |
| Q2 products of a producer | 6774.4 | 128.9 | 0.019 |
| Q3 star join, filter, top 10 | 45418.2 | 601.0 | 0.013 |
| Q4 reviews of a person, 3 hops | 3860.3 | 108.2 | 0.028 |
| Q5 optional offers of a vendor | 27952.5 | 2739.5 | 0.098 |
| Q6 count all triples | 2363.3 | 5336.0 | 2.26 |
| Q7 count prices under 100 | 446.5 | 928.0 | 2.08 |
| Q8 average rating by producer | 11560.3 | 2621.7 | 0.23 |
| Q9 distinct predicates | 8730.2 | 12370.1 | 1.42 |

This is where the two part. QuadRocks' times are those of the 4 GB run, except Q5, which is 2.7
times slower. TDB2 is unchanged where it reads an index from end to end (Q6, Q7, Q9) and on the
repeated small lookups of Q1, and between 4 and 75 times slower than QuadRocks on everything that
probes indexes at random: its pages no longer fit in memory and each probe may read from disk.
Its bulk load slowed twelve-fold for the same reason. Both stores hit the memory limit; neither
was killed for it.

One difference from the 4 GB run: by the time the QuadRocks half of this run started, the bulk loader
had been changed to sort each batch once (see "What made a difference"), which is why it loads
faster here than with more memory. The query times do not depend on how the data was loaded.

### Loading 26 million triples in ordinary transactions

QuadRocks loaded them in 130 transactions of 200,000 triples at 199,640 triples/s into 1,388 MB, in
the 4 GB container.

TDB2 could not do this. It does not reuse the blocks a transaction supersedes until the database
is compacted, and once the indexes are large every load transaction touches nearly every leaf
block, so each transaction adds about the size of the indexes to the files. The attempt filled a
disk with 27 GB free before it finished. TDB2 needs its bulk loader, or compaction between
batches, for data of this size.

## Real data and queries: LTLOD

[LTLOD](https://github.com/AtomGraph/LTLOD) is Lithuanian open data as linked data: one named
graph for each document, and a set of analytical SPARQL queries with `GRAPH` patterns, property
paths, aggregates, subqueries and `OPTIONAL`. This is the kind of dataset LinkedDataHub serves,
and the first measurement here that uses named graphs.

`com.atomgraph.quadrocks.bench.QueryFilesBenchmark` loads RDF files into one store with its bulk
loader and runs every query of a directory, with one warm-up run and the median of 3, in a JVM
with a 4 GB heap. It prints the number of results and a checksum of them for each query, so the
answers of the two stores can be compared:

    java --enable-native-access=ALL-UNNAMED -Xmx4g -cp target/classes:target/test-classes:$(cat target/cp.txt) \
        com.atomgraph.quadrocks.bench.QueryFilesBenchmark QuadRocks /tmp/ltlod/QuadRocks https://linkeddata.lt/ \
        LTLOD/queries LTLOD/datasets/current/*/*.trig

19 TriG files, 33.0 million quads, everything in memory:

| | TDB2 | QuadRocks |
|---|---|---|
| Bulk load, quads/s | 319,233 | 270,260 |
| Bulk load time | 103 s | 122 s, and 31 s compacting |
| Size on disk | 12.6 GB | 3.1 GB |
| All 53 queries, sum of medians | 74.0 s | 59.2 s |

The QuadRocks figures are from the latest run, with everything described below in place; TDB2 was
run once, at the start. Earlier QuadRocks runs took 61.3 s and 62.0 s in total.

All 53 queries gave the same number of results and the same checksum on both stores. 43 of them
gave no results on either: the data for them (people, parliament membership, elections,
declarations) was not among the files on the machine. The ten that did:

| Query | Results | TDB2 (ms) | QuadRocks (ms) | QuadRocks / TDB2 |
|---|---|---|---|---|
| wikidata-coverage | 14 | 36,960 | 26,739 | 0.72 |
| suppliers-under-threshold | 2,093 | 2,209 | 1,937 | 0.88 |
| legal-entities-top-streets | 20 | 1,098 | 1,097 | 1.00 |
| procurement-dissolved-suppliers | 22 | 627 | 597 | 0.95 |
| procurement-on-holidays | 2 | 580 | 637 | 1.10 |
| procurement-top-suppliers | 20 | 477 | 387 | 0.81 |
| eu-funds-and-procurement | 1,344 | 476 | 389 | 0.82 |
| taxes-contractors-with-arrears | 852 | 432 | 401 | 0.93 |
| taxes-contract-value-vs-paid | 3,259 | 381 | 366 | 0.96 |
| land-new-companies | 25 | 137 | 136 | 0.99 |

On this workload QuadRocks is faster than TDB2 on seven of the ten queries (by up to 28%), level on
two and slower on one (by 10%), in a quarter of the disk space. TDB2's bulk loader is 18%
faster here.

### A quad index with the graph before the object

The figures above are from before the `PSGO` index was added. Nearly all of these queries join
patterns inside `GRAPH ?g { ... }` with the graph not known in advance. The scan of the first
pattern came through `PSOG`, and the probes for the next, with the graph now bound, went to `GPSO`:
a different graph, and a seek, for each. `PSGO` serves both, in order of subject and then graph,
so the probes follow the scan, as they do in `PSO` for the default graph.

One database with nine quad indexes, opened with and without `PSGO`; two runs of each, alternating,
on the same machine in one session. All 53 queries gave the same results in every run:

| | Without `PSGO` | With `PSGO` |
|---|---|---|
| All 53 queries, sum of medians | 58.1 s, 57.2 s | 51.0 s, 47.7 s |
| Without wikidata-coverage, which does not change | 30.9 s, 30.7 s | 22.9 s, 21.6 s |
| suppliers-under-threshold | 1,873 ms, 1,853 ms | 1,307 ms, 1,257 ms |
| procurement-dissolved-suppliers | 597 ms, 569 ms | 431 ms, 423 ms |

Most of the time saved is in queries that have no results on this data, because later patterns
find nothing; the joins before that point are executed all the same. Among the ten queries with
results the gain is up to 32%, and three do not change.

The price, from one load each: 3,513 MB on disk instead of 3,137 MB (12% more), the same loading
time (131 s and 130 s) and a longer compaction (41 s and 32 s). Ordinary transactions, and memory
smaller than the data, were not measured with it. A database created without `PSGO` keeps working
without it, and has to be loaded again to get it.

Dropping `PSOG` in exchange was as fast here (49.1 s and 48.9 s), but it was kept: it gives joins over the
union of the named graphs their order, which `PSGO` can not, and no query here uses the union.

## BSBM

The [Berlin SPARQL Benchmark](http://wbsg.informatik.uni-mannheim.de/bizer/berlinsparqlbenchmark/),
run the standard way: the dataset from the BSBM generator (70,812 products, 24,784,608 triples),
each store behind a Fuseki server (QuadRocks through its assembler), and the BSBM test driver sending
the "explore" query mix over HTTP: 50 warm-up mixes, then 500 measured, with 1 client and with
8. Both stores were given statistics for the optimizer; without them query 5 of the mix ran for
more than 20 minutes in TDB2 and the run was abandoned. `src/test/scripts/bsbm.sh` does all of this.

| | TDB2 | QuadRocks |
|---|---|---|
| Bulk load, triples/s | 351,500 | 231,377 |
| Size on disk | 5.0 GB | 1.7 GB |
| Statistics | 49 s | 23 s, with a compaction |
| **1 client, query mixes per hour** | **1,409** | **2,386** |
| **8 clients, query mixes per hour** | **1,263** | **13,466** |

The BSBM qualification tool compared the results of the two stores for the nine query types it
checks (50 mixes): all identical.

The mix is 25 queries, and 99% of its time is query 5, which is run twice ("products similar to
this one": products sharing a feature with a given product, with two numeric properties in a
range). Average times per query:

| | TDB2, 1 client | QuadRocks, 1 client | TDB2, 8 clients | QuadRocks, 8 clients |
|---|---|---|---|---|
| Query 5 | 1,266 ms | 737 ms | 11,287 ms | 1,042 ms |
| The other ten | 0.35 - 1.6 ms | 0.67 - 3.2 ms | 2.1 - 12 ms | 0.57 - 2.5 ms |

The other queries look slower in QuadRocks with one client than they are: run as a mix without
query 5, they take the same time in both builds discussed below (175,000 - 185,000 mixes per hour).

### Why TDB2 does not gain from more clients

Eight clients got through fewer mixes than one. With eight threads running query 5 in one JVM,
65% of the samples of their stacks were blocked in `BlockAccessMapped.getByteBuffer`: every read
of a B+Tree block takes the lock of its file. In QuadRocks 6% of the samples were blocked, and eight
clients did 5.6 times the work of one.

### Why QuadRocks was slower with one client, and what changed

The first run gave QuadRocks 1,134 mixes per hour with one client, 19% fewer than TDB2, and 7,385
with eight. Query 5 took 1,515 ms in QuadRocks against 1,185 ms in TDB2 (in process, the same 40
products in both).

Both stores execute the same plan, and it is a poor one. A filter in the query makes TDB order
its patterns in three separate blocks, and the first is `?product rdfs:label ?productLabel`
alone. So for each of the 97,515 things with a label, the features of the given product are read
again (21 of them), and each is looked up on the candidate. Counting the storage operations of
one execution in QuadRocks:

| | Per execution of query 5 |
|---|---|
| "Is this triple present?" | 2,128,000, of which 14,000 found |
| Scans started | 129,800, of which 735 without a seek |
| Entries read by scans | 2,258,000 |

Hypotheses, and what the experiments said:

| Hypothesis | Experiment | Result |
|---|---|---|
| The time goes on scanning, where RocksDB is slowest | Counts above, times the cost of each operation | No. Scans are about a tenth of the time; the lookups are over half. Each was a native call. |
| Probes rarely find a cursor in place, and seek | Counts above | True, 0.6% do, but the seeks are a small part of the time. |
| The two stores choose different plans | Print the executed plan in both | No. The same. |
| The PSO index sends query 5 the wrong way | Load QuadRocks with the TDB2 indexes only | No. 711 ms without PSO, 686 ms with. |
| The block cache is too small for 25 million triples | Run with 512 MB and with 64 MB | No. 693 and 711 ms, against 686 ms with the default 14.5 GB. |

Two changes followed, both in the storage layer:

- **Lookups in ascending order are answered by a cursor that follows them.** The lookups above
  come in key order, 21 for one candidate and then 21 for the next. A cursor at the first entry
  at or after a key answers the lookup for that key, and for every key up to the entry it is
  at, without a native call; the next keys cost a few steps. A lookup is otherwise still a get,
  which a Bloom filter makes cheap for an absent key: a cursor starts following only after
  lookups that are close together, and gives up when most of them need a seek.
- **A small range scanned repeatedly is replayed from memory.** The 21 features of the given
  product were being read 97,515 times. From the second request for a range, the transaction
  records its stored entries if there are at most 64, and replays them from then on. The stored
  entries do not change during a transaction.

| Query 5, mean of 40 | 1 thread | 8 threads |
|---|---|---|
| TDB2 | 1,185 ms | 8,600 ms |
| QuadRocks before | 1,515 ms | 1,900 ms |
| QuadRocks, lookups by a following cursor | 981 ms | |
| QuadRocks, and repeated ranges replayed | 686 ms | 1,068 ms |

A first version followed any ascending lookups, and cost the star join of the synthetic
benchmark (Q3) a third (137 ms against about 100): its lookups ascend but are far apart, one
subject each. Requiring lookups that are close together to start with put that right, and the
other benchmarks are where they were (LTLOD: 59.2 s in total against 61.3 s).

### What would help both stores far more

Written with its label pattern last, query 5 returns the same results in 54 ms in TDB2 and
50 ms in QuadRocks: twenty times faster. BSBM measures, more than anything else, that TDB does not
move that pattern.

## What the storage operations cost

This is why the results are what they are. `com.atomgraph.quadrocks.bench.StorageBenchmark` times the
operations under a query on the triple table of the 5.2 million triple database, through the
same interface for both stores:

    java --enable-native-access=ALL-UNNAMED -Xmx8g -cp target/classes:target/test-classes:$(cat target/cp.txt) \
        com.atomgraph.quadrocks.bench.StorageBenchmark QuadRocks /tmp/bench/QuadRocks

| Operation | TDB2 (B+Tree, memory mapped) | QuadRocks (RocksDB) |
|---|---|---|
| Scan of everything, per triple | 19 ns | 81 ns |
| Probe for a subject (6 triples), random order | 1,230 ns | 2,097 ns |
| Probe for a subject, in key order | 744 ns | 1,148 ns |
| Probe for a subject and predicate (2 triples), random order | 1,143 ns | 1,292 ns |
| Probe for a subject and predicate, in key order | 658 ns | 677 ns |
| Is this triple present: yes | 738 ns | 1,646 ns |
| Is this triple present: no | 498 ns | 402 ns |
| Probe for a predicate and object, first 20 triples, random order | 1,616 ns | 2,334 ns |

The figures are after all the changes below. Probes for a subject and predicate go through PSO
in QuadRocks, which is why they are level with TDB2 when they come in key order: that is the case the
cursors were made for. Finding a triple that is present is the worst case, at over twice TDB2's
time; finding that one is absent is faster than in TDB2, thanks to the Bloom filters.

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

Stepping a RocksDB iterator costs about 60 ns whatever the caller does, against 19 ns for a whole
B+Tree scan step in TDB2. That is the floor under Q6, Q7 and Q9. A seek costs as much as a dozen
steps, which is why the order in which a join probes an index matters so much more here than in TDB2.

## What made a difference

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
| Index and Bloom filter blocks kept in memory outside the block cache; block cache sized from the machine's memory and shared by all databases of the JVM | Matters when the cache is small for the data. With a 64 MB cache and 5.2 million triples: finding a triple that is present 49.8 us to 3.7 us. With an ample cache: unchanged. See below. |
| Lookups in ascending order answered by a cursor that follows them; small ranges scanned repeatedly replayed from memory | BSBM, 1 client: 1,134 to 2,386 query mixes per hour; 8 clients: 7,385 to 13,466. See BSBM above. |
| Bulk loader: entries wait unsorted and each batch is sorted once, in parallel for each index, instead of being kept sorted as they arrive | Bulk load of 5.2 million triples 185,000 - 209,000 to 316,000 triples/s (TDB2's bulk loader in the same run: 345,000). 26 million in the 2.5 GB container: 351,000. |

**Joins as merges.** TDB joins by taking each solution so far and probing an index for the next
pattern. With a B+Tree a probe is cheap. With RocksDB a probe is a seek, unless the cursor is
already in the right place. A cursor now remembers where its last scan ended, and a scan that
starts exactly there starts without a seek. That happens when probes arrive in the order of the
index, and the PSO index makes it happen for joins on the subject: `?r :rating ?x` is scanned
through PSO in subject order, so the probes for `?r :reviewFor ?p` walk the `:reviewFor` part of
PSO one step at a time. TDB2's nested loop join then does the work of a merge join, with no change
to the query engine. With PSO present but not preferred for these probes, Q8 takes 950 ms; with it
preferred, 563 ms.

**The block cache.** RocksDB keeps uncompressed blocks in a cache of fixed size; a lookup that
misses it has to decompress a block. At first the cache was 512 MB whatever the machine, and held
the index and Bloom filter blocks of the files as well as data. Times for the storage operations
with caches of different sizes, 5.2 million triples:

| Operation | 64 MB, filters in the cache | 64 MB, filters outside | 512 MB or 4 GB, either |
|---|---|---|---|
| Probe for a subject | 4,302 ns | 4,247 ns | 2,200 - 2,500 ns |
| Is this triple present: yes | 49,813 ns | 3,709 ns | 1,760 - 1,820 ns |
| Is this triple present: no | | 400 ns | 400 - 440 ns |
| Scan, per triple | 90 ns | 99 ns | 82 - 87 ns |

So the index and filter blocks are now kept in memory outside the cache (about 1.3 bytes for each
stored key), and the cache is by default a third of the memory that the Java heap can not take, at
least 512 MB; `-Dquadrocks.blockCacheSize=<bytes>` sets it. It is one cache for all the databases of a
JVM. The limited-memory measurements above, and the first LTLOD run, were made before this, with
512 MB, which was less than the data in both. It made no difference to LTLOD, though: run again with the new
settings (a cache of 14.7 GB on this machine), the 53 queries took 62.0 s in total against 61.3 s
before, each within 13% of its earlier time. Those queries were not short of cache. The limited-memory
runs have not been repeated. Partitioned index and filter blocks, the other way to make a
small cache tolerable, cost 20 - 35% on point lookups when the cache is ample (2,150 against
1,780 ns present, 580 against 420 ns absent) and were not kept.

Sharing the cache exposed a crash in RocksDB: its periodic statistics thread walks the cache and
can meet the entries of a database that has just closed. The periodic statistics are turned off.

**Statistics for the optimizer.** `QuadRocksFactory.optimize` writes the statistics that TDB's
optimizer uses to order the patterns of a query, in place of fixed rules. On the benchmark only
Q8 changes: 450 to 361 ms in QuadRocks, and 807 to 604 ms in TDB2 with statistics gathered the same way.

The price of PSO is one more index to write: 273 MB instead of 231 MB, and somewhat slower loading
(157,000 - 176,000 triples/s in ordinary transactions, against 177,000 - 181,000). Q7 became slower (141 to 178 ms). Its pattern is now scanned through PSO, in subject order, where
it was scanned through POS, in order of the value. The scan costs the same either way (48 and
50 ms for the 600,000 entries); it is the filter that is slower, 111 ms against 95 ms for the same
comparisons, when the values do not arrive in order.

## What made no difference

- RocksDB table and read options, each measured on scans, seeks and gets and all within noise:
  block restart interval 1 and 4, no delta encoding, 4K / 32K / 64K blocks, no compression, hash
  index in data blocks, `HyperClockCache`, index and filter blocks outside the block cache,
  `ignore_range_deletions`, `pin_data`, no checksum verification, reading at a snapshot or not.
- Memory-mapped reads of uncompressed tables were much slower (seek 2.3 us, get 82 us).
- `keyExists`, and `get` into a reused buffer, cost the same as `get`. Asking whether a triple is
  present without copying its (empty) value out changed nothing measurable (1,646 against 1,625 ns).
- Looking a present triple up with a seek instead of a `get` would be about a quarter cheaper, but
  for an absent triple it would give up the Bloom filter and cost two to three times as much.
  (Lookups that come in runs of nearby keys are another matter: see BSBM.)
- The scan path above RocksDB has nothing left to trim: 81 ns per triple, of which 67 ns is
  stepping the iterator and reading the key, and the rest is mostly building the tuple.
- Writing a bulk load as sorted files instead of through the write-ahead log and the memtable
  gained only 10 - 20% by itself: once the write batch was gone the commit was not the
  bottleneck, keeping the entries sorted was. Sorting each batch once is what made the loader fast.

## What was found out about TDB2

- TDB2 fails the same 18 of the 685 SPARQL evaluation tests that are excluded here, on the same
  manifests. They are about the lexical form of numbers, booleans and dates (TDB stores the value)
  and about empty named graphs (TDB has none), except `BNODE(str)`, whose cause has not been looked into.
- `TupleIndexRecord` returns the match for a pattern with every term fixed in the order of the
  index, not as S, P, O. TDB2 never notices, because such a pattern always goes to the first index,
  SPO. With PSO listed first, TDB2 with its own storage gives wrong answers for patterns with
  variables inside triple terms. `RankedTupleIndex` keeps such patterns on the primary index.

- Every read of a block of a memory-mapped TDB2 file takes the lock of the file
  (`BlockAccessMapped.getByteBuffer`). Queries that read many blocks do not run in parallel: eight
  clients running BSBM got through less than one did.
- TDB orders the patterns of a query within blocks that filters divide it into. BSBM query 5 takes
  1.2 s as written and 54 ms with one pattern moved to the end.

## Many datasets in one server

A server that keeps a dataset per tenant adds datasets with Fuseki's admin operation, writes a little
to each, and leaves most of them idle. Each QuadRocks database has about fifteen column families, and
each column family has write buffers of its own, so memory outside the Java heap grew with the number
of datasets: a write buffer is written to a file only when it is full, which a small, idle dataset
never makes it. Now the write buffers of all databases share one limit (see [Memory](README.md#memory)).

[src/test/scripts/memory-per-dataset.sh](src/test/scripts/memory-per-dataset.sh) adds datasets to the
Fuseki image, writes 5 updates of 1,000 triples to each, and reads the resident memory of the Java
process 10 seconds after the last write. The heap is fixed and touched at start
(`-Xms3g -Xmx3g -XX:+AlwaysPreTouch`), so that what grows is memory outside it. One run of each on one
machine (an Apple silicon laptop, Docker Desktop with 16 GB, where the default block cache is about 4.2 GB):

| Datasets | 0.4.0 | This version, default limit (256 MB) | This version, `-Dquadrocks.writeBufferSize=67108864` (64 MB) |
|---|---|---|---|
| 0 | 3,268 MB | 3,266 MB | 3,268 MB |
| 25 | +178 MB | +189 MB | +145 MB |
| 50 | +340 MB | +360 MB | +206 MB |
| 100 | +664 MB | +470 MB | +310 MB |
| 150 | +840 MB | +639 MB | +425 MB |

Until the limit is reached the two versions grow alike, about 7 MB for each dataset; past it, the
write buffers stop growing and what remains is about 2 to 3.5 MB for each open database (RocksDB's own
structures for each database and column family, and the index and filters of its files). With the
limit the write buffers are flushed more often, into more and smaller files: in
`TestSharedMemory` (40 databases, an 8 MB limit, far below what they hold) the writes took 7.3 s,
against 3.9 s without a limit.

The Java heap grows with the number of datasets too, as it does for TDB2: each dataset has TDB2's
node caches, sized by its store parameters (by default 200,000 and 750,000 entries). With
`-Xmx1g`, the server ran out of heap between 100 and 150 such datasets, with either version.

## Not measured yet

- Data much larger than memory, or on slow disks. The limited-memory runs above only go as far as data
  a few times the size of the memory left for caches, on an SSD.
- Readers while a writer is active. BSBM with 8 clients is the only measurement of concurrent
  readers.
- Named graphs under the synthetic benchmark and BSBM, which use the default graph only; LTLOD
  is the one measurement with named graphs.

