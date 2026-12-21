# Storage layout

How a QuadRocks dataset is laid out in RocksDB. The layout is TDB2's, with a column family
in place of each B+Tree and each node file. It may change between versions.

A dataset is one RocksDB database. All keys are fixed-width binary.

## Column families

| Column family | Key | Value |
|---|---|---|
| `SPO`, `PSO`, `POS`, `OSP` | 3 NodeIds (24 bytes), in the order of the name | empty |
| `GSPO`, `PSGO`, `GPSO`, `GPOS`, `GOSP`, `SPOG`, `PSOG`, `POSG`, `OSPG` | 4 NodeIds (32 bytes), in the order of the name | empty |
| `nodes` | 16-byte hash of the term | 8-byte NodeId |
| `nodes-data` | 8-byte sequence number | the term, in TDB2's Thrift encoding |
| `GPU` | 3 NodeIds: graph, prefix, URI | empty |
| `prefixes`, `prefixes-data` | as `nodes` and `nodes-data`, for the terms of the prefix table | |
| `default` | the key `quadrocks.bulk-load`, only while a bulk load is running | |

The names of the tuple indexes and node tables come from `StoreParams`; these are the
defaults (`QuadRocksStorageBuilder.DEFAULT_PARAMS`). A database opened without parameters
keeps the indexes it was created with.

## Triples and quads

A tuple index holds keys only. A triple in the default graph is one entry in each of the
four triple indexes, and a quad in a named graph is one entry in each of the nine quad
indexes.

For a triple whose subject, predicate and object have the NodeIds 5, 9 and 12:

| Column family | Key |
|---|---|
| `SPO` | `5 \| 9 \| 12` |
| `PSO` | `9 \| 5 \| 12` |
| `POS` | `9 \| 12 \| 5` |
| `OSP` | `12 \| 5 \| 9` |

A NodeId is 8 bytes, most significant byte first, so the byte order of the keys is the
order of the tuples. A pattern is answered by a range scan: `?s <p> ?o` reads the keys of
`PSO` that begin with 9.

Inside `GRAPH ?g`, a pattern with the predicate fixed is read through `PSGO`, which keeps the
quads of a subject together by graph. `PSGO` is not used for the union of the named graphs: TDB
drops repeated triples from the union only when they follow each other, so the index has to end
in the graph. `PSOG` serves those patterns.

## NodeIds and terms

- A term that is stored gets a sequence number as its NodeId: the last key of `nodes-data`
  plus one. The term is the value under that key.
- To find the NodeId of a term, its hash is looked up in `nodes`.
- Values that TDB2 inlines (integers, decimals, dates, booleans and others) are encoded in
  the NodeId itself and have no entry in `nodes` or `nodes-data`.

TDB2's node cache sits above both column families.

## Files

Each column family is a set of sorted files (SST), compressed with LZ4 and with a Bloom
filter for point lookups. All column families share one write-ahead log, which is what
makes a commit atomic across the indexes. A bulk load writes sorted files directly and adds
them to the column families; the `quadrocks.bulk-load` key is present until it finishes,
and a database that has it does not open.

Recent writes are held in each column family's write buffer (memtable) until it is written to
a file. A write buffer takes memory in blocks of 64 KB (RocksDB's default is 1 MB, which a
database with many small column families fills with nearly empty blocks). The write buffers of all
the databases of a JVM are kept within one limit, and charged to the block cache that they all
share: see [Memory](README.md#memory).
