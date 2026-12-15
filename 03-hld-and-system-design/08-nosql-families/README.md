<!-- markdownlint-disable MD001 -->
<!-- markdownlint-disable MD012 -->
<!-- markdownlint-disable MD024 -->
<!-- markdownlint-disable MD025 -->
<!-- markdownlint-disable MD026 -->
<!-- markdownlint-disable MD029 -->
<!-- markdownlint-disable MD033 -->
<!-- markdownlint-disable MD040 -->
<!-- markdownlint-disable MD056 -->
<!-- markdownlint-disable MD060 -->

# C2. NoSQL Families

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. Key-value stores (C2.01)](#01-key-value-stores-c201)
  - [01.01 Model](#0101-model)
  - [01.02 The three examples](#0102-the-three-examples)
  - [01.03 When to use, when not](#0103-when-to-use-when-not)
- [02. Wide-column stores (C2.02)](#02-wide-column-stores-c202)
  - [02.01 Model](#0201-model)
  - [02.02 The four examples](#0202-the-four-examples)
  - [02.03 When to use, when not](#0203-when-to-use-when-not)
- [03. Document stores (C2.03)](#03-document-stores-c203)
  - [03.01 Model](#0301-model)
  - [03.02 The two examples](#0302-the-two-examples)
  - [03.03 When to use, when not](#0303-when-to-use-when-not)
- [04. Graph databases (C2.04)](#04-graph-databases-c204)
  - [04.01 Model](#0401-model)
  - [04.02 The two examples](#0402-the-two-examples)
  - [04.03 When relationships dominate](#0403-when-relationships-dominate)
- [05. Time-series databases (C2.05)](#05-time-series-databases-c205)
  - [05.01 Model](#0501-model)
  - [05.02 The three examples](#0502-the-three-examples)
  - [05.03 When to use, when not](#0503-when-to-use-when-not)
- [06. Search engines (C2.06)](#06-search-engines-c206)
  - [06.01 The inverted index](#0601-the-inverted-index)
  - [06.02 Relevance](#0602-relevance)
  - [06.03 The examples and architecture](#0603-the-examples-and-architecture)
  - [06.04 When to use, when not](#0604-when-to-use-when-not)
- [07. Vector databases (C2.07)](#07-vector-databases-c207)
  - [07.01 Model](#0701-model)
  - [07.02 Why approximate](#0702-why-approximate)
  - [07.03 The examples](#0703-the-examples)
- [08. NewSQL / distributed SQL (C2.08)](#08-newsql--distributed-sql-c208)
  - [08.01 Model](#0801-model)
  - [08.02 The four examples](#0802-the-four-examples)
  - [08.03 What it costs](#0803-what-it-costs)
- [09. SQL vs NoSQL decision matrix (C2.09)](#09-sql-vs-nosql-decision-matrix-c209)
  - [09.01 Ask these questions in order](#0901-ask-these-questions-in-order)
  - [09.02 Matrix by access pattern](#0902-matrix-by-access-pattern)
  - [09.03 Polyglot persistence](#0903-polyglot-persistence)
- [10. Using this in a design interview](#10-using-this-in-a-design-interview)
- [11. Exercises with answers](#11-exercises-with-answers)
  - [11.01 Pick the family](#1101-pick-the-family)
  - [11.02 Cassandra table from a query](#1102-cassandra-table-from-a-query)
  - [11.03 Embed or reference](#1103-embed-or-reference)
  - [11.04 Search freshness bug](#1104-search-freshness-bug)
  - [11.05 HNSW vs IVF](#1105-hnsw-vs-ivf)
  - [11.06 NewSQL or not](#1106-newsql-or-not)

---

## 00. Terms used throughout

| Term                   | Meaning                                                                                                                                  |
| ---------------------- | ---------------------------------------------------------------------------------------------------------------------------------------- |
| NoSQL                  | "Not only SQL": databases that use a data model other than relational tables; most give up joins and multi-row transactions to scale out |
| Data model             | The shape the database stores and the operations it exposes (key to value, document, graph, ...)                                         |
| Access pattern         | A specific read or write the application performs, with its filter, sort and frequency                                                   |
| Partition (shard)      | A subset of the data held by one node; detailed in C5                                                                                    |
| Partition key          | The attribute whose value decides which partition holds an item                                                                          |
| Replication            | Keeping copies of each partition on several nodes; detailed in C4                                                                        |
| Leaderless replication | Any replica accepts writes; reads and writes go to several replicas at once (C4.01)                                                      |
| Quorum                 | The minimum number of replicas that must answer for a read or write to count (C4.05)                                                     |
| Tunable consistency    | The client picks, per request, how many replicas must answer, trading latency for freshness                                              |
| Eventual consistency   | If writes stop, all replicas converge to the same value; until then reads may be stale                                                   |
| Strong consistency     | Every read sees the latest committed write (formally: linearizability)                                                                   |
| Secondary index        | An index on an attribute other than the primary or partition key                                                                         |
| LSM tree               | Log-structured merge tree: a write-optimised storage engine that buffers writes in memory and flushes sorted files (C3)                  |
| Schema-on-read         | The database does not enforce a schema; the application interprets fields when it reads them                                             |

The core idea of the whole part: **relational databases model the data and let you query it any way later; most NoSQL databases make you model the queries up front.**  
You gain predictable latency at any scale for the queries you planned, and lose flexibility for the ones you did not.

---

## 01. Key-value stores (C2.01)

### 01.01 Model

A **key-value store** maps a unique key to an opaque value.  
Operations: `get(key)`, `put(key, value)`, `delete(key)`, sometimes atomic increment and compare-and-set.  
The database does not look inside the value (Redis is the exception: its values are typed data structures).

### 01.02 The three examples

| Store    | Storage                                                            | Replication and partitioning                                            | Distinctive features                                                                                                                               |
| -------- | ------------------------------------------------------------------ | ----------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------- |
| Redis    | In memory; optional disk snapshot (RDB) and append-only file (AOF) | Async leader-follower; Redis Cluster splits keys into 16,384 hash slots | Data structures (strings, hashes, lists, sets, sorted sets, streams); single-threaded command execution so each command is atomic; Lua scripts     |
| DynamoDB | Managed, SSD, LSM-like                                             | Automatic partitioning by partition key; 3 replicas across zones        | Partition key plus optional sort key; 400 KB item limit; on-demand or provisioned capacity; global secondary indexes; transactions up to 100 items |
| Riak KV  | Pluggable (Bitcask, LevelDB)                                       | Leaderless, consistent hashing, tunable N/R/W (Dynamo paper design)     | Sibling values and vector clocks for conflicts; now community-maintained after its company closed in 2017                                          |

Note on Redis licensing: in 2024 Redis moved from BSD to source-available licences, the Linux Foundation forked it as **Valkey** (BSD), and Redis 8 (2025) added AGPL as an option.  
AWS ElastiCache and Google Memorystore now offer Valkey.  
Check licence and fork when choosing.

### 01.03 When to use, when not

| Use it for                                                   | Avoid it for                                                      |
| ------------------------------------------------------------ | ----------------------------------------------------------------- |
| Session store, cache, feature flags, rate-limit counters     | Queries by anything other than the key                            |
| Lookup by ID at very high QPS with single-digit ms latency   | Reporting, ad hoc filters, aggregates                             |
| Leaderboards (Redis sorted set), queues (Redis streams)      | Data larger than memory (Redis) unless you accept cost or tiering |
| DynamoDB: OLTP with known access patterns at unbounded scale | Many-to-many relationships that need joins                        |

Redis as a primary database: only with AOF `everysec` or `always`, replicas, and acceptance that async replication can lose the last writes on failover. For money or orders, it is a cache, not the system of record.

---

## 02. Wide-column stores (C2.02)

### 02.01 Model

A **wide-column store** (also called a partitioned row store) stores rows grouped into partitions by a partition key; inside a partition, rows are sorted by **clustering columns**. A partition can hold millions of rows, and each row can have different columns. It is a two-level map:

partition key -> (sorted clustering key -> columns)

```sql
-- Cassandra CQL: messages in a chat channel, newest first
CREATE TABLE messages_by_channel (
    channel_id  uuid,
    bucket      text,          -- e.g. '2026-12', bounds partition size
    sent_at     timeuuid,
    sender_id   uuid,
    body        text,
    PRIMARY KEY ((channel_id, bucket), sent_at)
) WITH CLUSTERING ORDER BY (sent_at DESC);

-- The one query this table is built for
SELECT * FROM messages_by_channel
WHERE channel_id = ? AND bucket = '2026-12'
LIMIT 50;
```

`(channel_id, bucket)` is the partition key: it picks the node. `sent_at` is the clustering column: it sorts rows on disk within the partition, so "latest 50" is one sequential read.

### 02.02 The four examples

| Store     | Architecture                                                                                      | Consistency                                                                                              |
| --------- | ------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------- |
| Cassandra | Leaderless ring, consistent hashing, LSM storage, gossip membership                               | Tunable per query (ONE, QUORUM, LOCAL_QUORUM, ALL); lightweight transactions (Paxos) for compare-and-set |
| ScyllaDB  | Cassandra-compatible API, rewritten in C++, one shard per CPU core, no shared state between cores | Same tunable model; much higher per-node throughput                                                      |
| HBase     | Tables split into regions by row-key range; each region served by one region server; data on HDFS | Strong per row (single server per region); master and ZooKeeper coordinate                               |
| Bigtable  | Google managed; the 2006 paper that HBase copies; tablets (ranges) on Colossus file system        | Strong per row in one cluster; eventual across replicated clusters                                       |

The split that matters: **Cassandra and ScyllaDB are hash-partitioned and leaderless** (always writable, tunable consistency). **HBase and Bigtable are range-partitioned with one server per range** (strong per-row consistency, efficient range scans over row keys, a short unavailability window when a server fails).

### 02.03 When to use, when not

| Use it for                                                        | Avoid it for                                                   |
| ----------------------------------------------------------------- | -------------------------------------------------------------- |
| Very high write rates (event logs, messages, IoT, activity feeds) | Ad hoc queries; any query not served by a table's key          |
| Data much larger than one machine, growing without bound          | Multi-partition transactions                                   |
| Multi-region active-active writes (Cassandra)                     | Small datasets: the operational cost is not worth it           |
| Time-ordered data per entity (rows sorted by clustering key)      | Frequent updates and deletes of the same rows (tombstones, C3) |

Rules for modeling: one table per query; denormalize freely (writes are cheap); keep a partition under roughly 100 MB and 100,000 rows by adding a time bucket to the partition key. Detailed in C6.01.

---

## 03. Document stores (C2.03)

### 03.01 Model

A **document store** stores self-describing documents, usually JSON or a binary form of it (BSON in MongoDB), each with a unique ID. Documents in one collection need not share a schema. Unlike a key-value store, the database understands the fields: it can filter, index, and update inside a document.

```json
{
  "_id": "ord_8f3a",
  "customerId": "cus_19",
  "status": "PAID",
  "placedAt": "2026-12-13T10:15:00Z",
  "shipTo": { "city": "Pune", "pin": "411001" },
  "items": [
    { "sku": "BK-101", "qty": 2, "price": 450 },
    { "sku": "PN-007", "qty": 1, "price": 120 }
  ]
}
```

The design question is **embed or reference**:

| Embed (nest the child inside the parent)        | Reference (store the child's ID, fetch separately)         |
| ----------------------------------------------- | ---------------------------------------------------------- |
| Child is read with the parent almost every time | Child is read on its own, or shared by many parents        |
| One-to-few, bounded size (order lines)          | One-to-many unbounded (a user's comments), or many-to-many |
| Child has no life outside the parent            | Child changes often and independently                      |
| One-document update is atomic                   | Needs a multi-document transaction or eventual consistency |

### 03.02 The two examples

| Store     | Architecture                                                                                                              | Notes                                                                                                                                                        |
| --------- | ------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| MongoDB   | Replica set: one primary, secondaries, automatic election. Sharded cluster: data split by a shard key, routed by `mongos` | 16 MB document limit; single-document writes atomic; multi-document ACID transactions since 4.0 (4.2 across shards); write concern `majority` for durability |
| Couchbase | Memory-first key-value engine plus document indexes and SQL++ queries; hash partitioned into 1,024 vBuckets               | Strong for low-latency key access with a built-in cache tier; cross-datacenter replication                                                                   |

### 03.03 When to use, when not

| Use it for                                                                                | Avoid it for                                          |
| ----------------------------------------------------------------------------------------- | ----------------------------------------------------- |
| Aggregates read and written as a whole (product catalog entry, user profile, CMS content) | Highly relational data with many-to-many joins        |
| Fields that vary between records (catalog attributes per category)                        | Workloads that are mostly multi-document transactions |
| Fast iteration while the schema is still changing                                         | Reporting across many documents with joins            |

Correction to a common belief: "schemaless" means the schema moves into the application. Every reader must handle every historical shape of the document. Use schema validation (MongoDB `$jsonSchema`) and a version field.

PostgreSQL `JSONB` with GIN indexes covers many document use cases inside a relational database. Choose a dedicated document store when you need its built-in sharding or its developer model, not only to store JSON.

---

## 04. Graph databases (C2.04)

### 04.01 Model

A **graph database** stores **nodes** (entities), **edges** (relationships between two nodes, with a direction and a type) and **properties** (key-value attributes on both). This is the **property graph** model. The alternative **RDF** model stores subject-predicate-object triples, queried with SPARQL.

The core benefit is **traversal**: following edges from a node. In Neo4j this uses **index-free adjacency**: each node record points directly to its edges, so one hop costs the same whether the graph has a thousand or a billion nodes. In a relational database each hop is a join, and the cost of a join grows with table size.

```cypher
// Neo4j Cypher: friends-of-friends who work at a company, not already friends
MATCH (me:Person {id: $id})-[:FRIEND]->(f)-[:FRIEND]->(fof)-[:WORKS_AT]->(c:Company {name: $company})
WHERE fof <> me AND NOT (me)-[:FRIEND]->(fof)
RETURN DISTINCT fof.name
LIMIT 20;
```

Query languages: Cypher (Neo4j), openCypher, Gremlin (Apache TinkerPop), SPARQL (RDF), and GQL, the ISO standard graph query language published in 2024.

### 04.02 The two examples

| Store          | Model                  | Notes                                                                                                          |
| -------------- | ---------------------- | -------------------------------------------------------------------------------------------------------------- |
| Neo4j          | Property graph, Cypher | Native graph storage; clustering gives read scale and fault tolerance; writes go through a leader per database |
| Amazon Neptune | Property graph and RDF | Managed; Gremlin, openCypher and SPARQL; storage replicated six ways across three zones                        |

### 04.03 When relationships dominate

Use a graph database when the **query** is about paths and neighbourhoods, not when the data merely has relationships (all data does).

| Signal in requirements                         | Example                                                   |
| ---------------------------------------------- | --------------------------------------------------------- |
| Variable or unknown number of hops             | "Is A connected to B within 4 steps?"                     |
| Pattern matching over relationships            | Fraud rings: accounts sharing devices and cards           |
| Recommendations by neighbourhood               | "People who bought this also bought"                      |
| Hierarchies of unknown depth that change often | Org charts, bill of materials, access control inheritance |
| Knowledge graphs with many relationship types  | Entity linking, semantic search                           |

Avoid when: queries are mostly by ID or simple filters, data must be partitioned across many machines for size (graphs partition badly, because edges cross partitions), or you need heavy aggregation. PostgreSQL recursive CTEs (`WITH RECURSIVE`) handle 2 to 3 hops on modest data well enough.

---

## 05. Time-series databases (C2.05)

### 05.01 Model

A **time series** is a sequence of (timestamp, value) points for one source, such as CPU of host-17 every 10 seconds. A **time-series database (TSDB)** is optimised for:

- Append-mostly writes, arriving roughly in time order, at very high rates.
- Reads over a time range, usually aggregated (average per minute, 99th percentile per hour).
- Deleting whole old time ranges (retention), and **downsampling**: replacing old raw points with coarser aggregates.

Each series is identified by a metric name plus **labels** (tags), for example `http_requests_total{service="cart", status="500"}`. **Cardinality** is the number of distinct label combinations, which equals the number of series. High cardinality is the main way to break a TSDB: a label like `user_id` turns one metric into millions of series, each with its own index entry and memory.

Compression is what makes TSDBs cheap. Timestamps at fixed intervals compress to almost nothing with **delta-of-delta encoding** (store the change in the gap, usually 0). Values compress with **XOR encoding** of consecutive floats (Facebook's Gorilla paper). Prometheus averages around 1.3 to 2 bytes per sample instead of 16.

### 05.02 The three examples

| Store           | Architecture                                                                                                                                                    | Fits                                                                                                                        |
| --------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------- |
| Prometheus TSDB | Local, single node. Recent data in an in-memory "head" block with a WAL; every 2 hours written to an immutable block on disk; blocks compacted into larger ones | Operational metrics with pull-based scraping; 15 days or so of local retention; long-term storage via Thanos, Cortex, Mimir |
| InfluxDB        | Purpose-built TSDB. Version 3 is rebuilt on Apache Arrow, DataFusion and Parquet files on object storage, with SQL support                                      | Metrics, events and IoT, including higher-cardinality data than v1/v2 handled                                               |
| TimescaleDB     | PostgreSQL extension. A "hypertable" is automatically split into time-range "chunks"; old chunks compressed into columnar form                                  | Time-series that also needs SQL joins with relational data, in a team already on PostgreSQL                                 |

### 05.03 When to use, when not

Use a TSDB for metrics, monitoring, sensor data and financial ticks: high-rate appends, time-range aggregate reads, retention by age.

Avoid it for: data that is updated in place, per-event lookups by ID, or high-cardinality event data (one row per request with user IDs), which belongs in a log or analytics store (a columnar database such as ClickHouse, C3.03).

---

## 06. Search engines (C2.06)

### 06.01 The inverted index

A **search engine** is built for full-text search: find documents that contain words, ranked by how relevant they are. Its core data structure is the **inverted index**: a map from each term to the list of documents that contain it (a **posting list**), often with positions and frequencies.

| Document | Text                    |
| -------- | ----------------------- |
| d1       | "Red running shoes"     |
| d2       | "Blue running jacket"   |
| d3       | "Red jacket for winter" |

| Term    | Posting list |
| ------- | ------------ |
| red     | d1, d3       |
| running | d1, d2       |
| shoes   | d1           |
| blue    | d2           |
| jacket  | d2, d3       |
| winter  | d3           |

Query `red jacket` = intersect or union posting lists for `red` and `jacket`, then rank. The words are found by **analysis**: an **analyzer** turns text into terms by tokenising (splitting on word boundaries), lowercasing, removing stop words ("for"), and **stemming** (reducing "running" to "run"). The same analyzer runs at index time and at query time, or matches fail.

### 06.02 Relevance

**Relevance scoring** orders matches. The default in Lucene-based engines is **BM25**, which grows a document's score when:

- The term appears more often in the document (term frequency), with diminishing returns.
- The term is rare across all documents (inverse document frequency): "winter" counts more than "red".
- The document is shorter (a match in a title beats a match in a long description).

On top: field boosts (title matches worth 3x body), recency or popularity boosts, synonyms, fuzzy matching for typos, and, increasingly, hybrid search that combines BM25 with vector similarity (section 07, C2.07).

### 06.03 The examples and architecture

Elasticsearch, OpenSearch (an Apache-licensed fork of Elasticsearch 7.10 made in 2021) and Solr are all built on the **Apache Lucene** library.

- An **index** is split into **shards**; each shard is one Lucene index, with replicas on other nodes.
- A Lucene index is a set of immutable **segments**. New documents go to an in-memory buffer and become searchable at the next **refresh** (default every 1 second): search is **near real time**, not immediate.
- Updates are delete plus re-insert; deleted documents are purged when segments merge.
- A query is scattered to one copy of every shard and the top results are merged (scatter-gather).

### 06.04 When to use, when not

A search engine is a **secondary store**, not the system of record. Keep the truth in a database and feed the index from it with change data capture (CDC: streaming the database's committed changes, for example with Debezium reading the WAL) or an outbox. Be ready to rebuild the index from the source.

| Use it for                                              | Avoid it for                                                             |
| ------------------------------------------------------- | ------------------------------------------------------------------------ |
| Full-text search with ranking, typo tolerance, synonyms | System of record; transactional updates                                  |
| Faceted navigation (counts per brand, per price band)   | Read-after-write: a new item is invisible for up to the refresh interval |
| Log search and analytics (the ELK stack)                | Frequent updates of the same document (each one rewrites it)             |
| Autocomplete                                            | Exact-match lookups by ID that a database already serves                 |

---

## 07. Vector databases (C2.07)

### 07.01 Model

An **embedding** is a list of numbers (a vector, typically 384 to 3,072 dimensions) produced by a machine-learning model so that similar items get nearby vectors. Two sentences with the same meaning but different words have close embeddings. A **vector database** stores vectors with IDs and metadata and answers **k-nearest-neighbour (kNN) queries**: return the k vectors closest to a query vector.

Distance measures: **cosine similarity** (angle between vectors), **dot product**, and **Euclidean (L2) distance**. Use the one the embedding model was trained for.

Main use: **retrieval-augmented generation (RAG)**, which finds the document chunks most similar to a user question and passes them to a language model as context. Also semantic search, recommendations, image similarity, deduplication.

### 07.02 Why approximate

Exact kNN compares the query with every vector: N x d operations. For 100 million vectors of 768 dimensions that is about 77 billion multiply-adds per query: too slow. **Approximate nearest neighbour (ANN)** indexes give up a little **recall** (the fraction of the true top-k that the index returns) for orders of magnitude less work.

| Index | How it works                                                                                                                                                                             | Strengths                                         | Costs                                                                      |
| ----- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------- | -------------------------------------------------------------------------- |
| HNSW  | Hierarchical navigable small world: a multi-layer graph; top layers have few nodes and long links. Search starts at the top, greedily moves to closer neighbours, drops a layer, repeats | High recall at low latency; supports inserts      | Memory heavy (vectors plus graph links); slow to build; deletes degrade it |
| IVF   | Inverted file: k-means clustering splits vectors into lists around centroids. A query finds the nearest `nprobe` centroids and scans only those lists                                    | Less memory; fast build                           | Recall depends on `nprobe`; needs training data; drifts as data changes    |
| PQ    | Product quantization: compress each vector by splitting it into sub-vectors and replacing each with a codebook ID                                                                        | Cuts memory 10 to 50x; combines with IVF (IVF-PQ) | Lower accuracy; usually re-rank top candidates with full vectors           |

```mermaid
flowchart TD
    Q["Query vector"] --> L2["Layer 2: few nodes, long links"]
    L2 -- "closest entry point" --> L1["Layer 1: more nodes"]
    L1 -- "closer neighbour" --> L0["Layer 0: all vectors, short links"]
    L0 --> R["Top-k candidates"]
```

Tuning knobs trade recall for latency: HNSW `ef_search` (candidate list size at query time) and `M` (links per node); IVF `nlist` and `nprobe`.

### 07.03 The examples

| Store    | Type                                    | Notes                                                                                                                              |
| -------- | --------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| pgvector | PostgreSQL extension                    | HNSW and IVFFlat indexes; vectors next to relational data, joins and transactions; fine to tens of millions of vectors on one node |
| Milvus   | Open-source distributed vector database | Separates compute and storage; many index types (HNSW, IVF, DiskANN, GPU); billions of vectors                                     |
| Pinecone | Managed service                         | Serverless option, metadata filtering, no index tuning exposed                                                                     |

Filtering is the hard part: "nearest vectors where `tenant_id = 7`". Filtering after the ANN search can return too few results; filtering before it can make the graph useless. Check how a product handles filtered search before choosing it.

Decision: start with pgvector if you already run PostgreSQL and have under roughly 10 to 50 million vectors. Move to a dedicated engine for billions of vectors, heavy query rates, or when index rebuilds start hurting the OLTP database.

---

## 08. NewSQL / distributed SQL (C2.08)

### 08.01 Model

**NewSQL** (now usually called **distributed SQL**) databases keep the relational model, SQL and ACID transactions, and scale horizontally like NoSQL. They do this by:

01. Splitting tables into key ranges (Spanner "splits", CockroachDB "ranges", TiKV "regions") of roughly 64 to 512 MB, moved and split automatically.
02. Replicating each range with a **consensus protocol** (Paxos or Raft): a write commits once a majority of the range's replicas have it. Consensus is detailed in Part E4.
03. Running distributed transactions across ranges with a two-phase commit over those consensus groups, and ordering them with timestamps.

```mermaid
flowchart LR
    C["SQL client"] --> G["Any node: SQL layer"]
    G --> R1["Range A: Raft group (3 replicas)"]
    G --> R2["Range B: Raft group (3 replicas)"]
    R1 -. "2PC for a cross-range txn" .- R2
```

### 08.02 The four examples

| Database    | Wire compatibility                       | Replication | Clock / ordering                                                                                                                    | Default isolation                                         |
| ----------- | ---------------------------------------- | ----------- | ----------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------- |
| Spanner     | Own SQL, PostgreSQL dialect              | Paxos       | TrueTime: GPS and atomic clocks give a bounded clock error; commit waits out the uncertainty (a few ms) to get external consistency | Serializable (external consistency)                       |
| CockroachDB | PostgreSQL                               | Raft        | Hybrid logical clocks; uncertainty window causes occasional read restarts                                                           | Serializable (read committed available since 24.1)        |
| TiDB        | MySQL                                    | Raft (TiKV) | Central timestamp oracle in the Placement Driver (PD)                                                                               | Snapshot isolation (called repeatable read)               |
| YugabyteDB  | PostgreSQL (YSQL), Cassandra-like (YCQL) | Raft        | Hybrid logical clocks                                                                                                               | Snapshot (called repeatable read); serializable available |

External consistency means: if transaction T1 commits before T2 starts, in real time, then T2 sees T1. It is the strongest guarantee in the table.

### 08.03 What it costs

| Gain                                                                 | Cost                                                                                                                          |
| -------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------- |
| SQL, joins and ACID across a horizontally scaled cluster             | Every write waits for a majority round trip; multi-region writes cost tens to hundreds of ms                                  |
| No manual sharding; automatic rebalancing                            | Cross-range transactions cost 2PC; contention causes retries (serializable)                                                   |
| Survives node, zone, even region loss without data loss              | Higher cost per transaction than single-node PostgreSQL                                                                       |
| Geo-partitioning: pin rows to regions for latency and data residency | Operational complexity; vendor or licence lock-in (CockroachDB moved to a single enterprise licence with a free tier in 2024) |

Choose it when you need relational semantics and the write volume or availability need exceeds one primary, and sharding by hand looks worse. Do not choose it for a dataset that fits a single primary with replicas.

---

## 09. SQL vs NoSQL decision matrix (C2.09)

### 09.01 Ask these questions in order

01. **What are the access patterns?** List the top reads and writes with their filters and sort orders. Unknown or ad hoc means relational.
02. **What consistency does each operation need?** Money, inventory, uniqueness: strong and transactional. Feeds, counters, analytics: eventual is usually fine.
03. **What is the scale?** Data size, write rate, read rate, from estimation (A3). Most systems fit one relational primary plus replicas.
04. **What is the shape?** Tables with relationships, aggregates read whole, graphs, time series, text, vectors.
05. **Who operates it?** A database the team already runs well beats a theoretically better one.

### 09.02 Matrix by access pattern

| Dominant access pattern                              | Consistency need       | Scale                | First choice                           | Alternative                                    |
| ---------------------------------------------------- | ---------------------- | -------------------- | -------------------------------------- | ---------------------------------------------- |
| Mixed OLTP with joins, ad hoc queries                | Strong, multi-row ACID | Fits one primary     | PostgreSQL / MySQL                     | -                                              |
| Mixed OLTP with joins                                | Strong, multi-row ACID | Beyond one primary   | Distributed SQL (Spanner, CockroachDB) | Sharded PostgreSQL (Citus) or Vitess for MySQL |
| Get / put by key, ms latency                         | Per-key                | Any                  | DynamoDB, Redis                        | Cassandra                                      |
| High-rate append, read by entity and time range      | Eventual, tunable      | Large, multi-region  | Cassandra / ScyllaDB                   | DynamoDB, Bigtable                             |
| Aggregate read and written as a unit, varying fields | Per-document           | Medium to large      | MongoDB                                | PostgreSQL JSONB                               |
| Multi-hop relationship queries                       | Varies                 | Fits a few machines  | Neo4j, Neptune                         | PostgreSQL recursive CTE (shallow)             |
| Metrics with time-range aggregates                   | Eventual               | High write rate      | Prometheus (+ Mimir/Thanos), InfluxDB  | TimescaleDB                                    |
| Full-text search with ranking                        | Near real time         | Any                  | Elasticsearch / OpenSearch             | PostgreSQL full-text (small)                   |
| Semantic similarity                                  | Eventual               | Millions to billions | pgvector, then Milvus / Pinecone       | OpenSearch k-NN                                |
| Large-scale analytics (scan and aggregate)           | Batch / eventual       | TB to PB             | Columnar warehouse (C3.03)             | -                                              |

### 09.03 Polyglot persistence

Real systems use several stores, each for the job it does best: **polyglot persistence**. A typical e-commerce design:

```mermaid
flowchart LR
    API["Services"] --> PG[("PostgreSQL: orders, payments, users")]
    API --> RD[("Redis: sessions, cart, cache")]
    API --> ES[("OpenSearch: product search")]
    PG -- "CDC" --> ES
    PG -- "CDC" --> DW[("Warehouse: analytics")]
    API --> S3[("Object storage: images")]
```

Rule: one store is the **system of record** for each entity; every other copy is derived from it and can be rebuilt. Every extra store adds a sync path, a failure mode and an on-call skill, so add one only when a requirement forces it.

---

## 10. Using this in a design interview

01. Never say "NoSQL because it scales". Name the family, the access pattern it serves, and the guarantee you give up.
02. Write the partition key and sort key for every NoSQL table you draw, and the query each one serves.
03. Default to a relational database and argue yourself out of it with numbers from A3.
04. When you add a search engine or vector index, state the source of truth and the sync path (CDC or outbox), and the staleness window.
05. Mention known limits that change designs: DynamoDB 400 KB items, MongoDB 16 MB documents, Cassandra partition size, search refresh interval.

---

## 11. Exercises with answers

### 11.01 Pick the family

**Question:** For each, pick a family and name one product: (a) shopping cart for 50 million users, (b) "people you may know" up to 3 hops, (c) 2 million sensor readings per second kept 30 days, (d) chat message history per conversation, (e) product search with typo tolerance.

**Answer:**

| Case | Family                       | Product              | Why                                                                  |
| ---- | ---------------------------- | -------------------- | -------------------------------------------------------------------- |
| a    | Key-value                    | DynamoDB or Redis    | Get and put whole cart by user ID; no cross-cart queries             |
| b    | Graph                        | Neo4j                | Multi-hop traversal and exclusion of existing friends                |
| c    | Time-series (or wide-column) | InfluxDB / Cassandra | Append-heavy, time-range reads, retention by age                     |
| d    | Wide-column                  | Cassandra / ScyllaDB | Partition by conversation and time bucket, cluster by time           |
| e    | Search engine                | OpenSearch           | Inverted index, BM25, fuzzy matching; fed by CDC from the catalog DB |

### 11.02 Cassandra table from a query

**Question:** Query: "show the 20 most recent orders of a customer". Write the Cassandra table and say what happens if one customer has 5 million orders.

**Answer:**

```sql
CREATE TABLE orders_by_customer (
    customer_id uuid,
    placed_at   timestamp,
    order_id    uuid,
    total       decimal,
    status      text,
    PRIMARY KEY ((customer_id), placed_at, order_id)
) WITH CLUSTERING ORDER BY (placed_at DESC, order_id ASC);
```

`order_id` is in the clustering key so two orders at the same instant do not overwrite each other. A customer with 5 million orders makes one huge partition on one set of replicas: slow compaction and repairs, heap pressure, and a hot spot. Fix by adding a bucket to the partition key, such as `((customer_id, year))`, and reading the current bucket first, then the previous one if fewer than 20 rows come back.

### 11.03 Embed or reference

**Question:** In MongoDB, model blog posts with comments. Posts get 0 to 50,000 comments; the post page shows the latest 20.

**Answer:** Reference, with a small embedded preview. Embedding all comments risks the 16 MB document limit and rewrites a growing document on every comment. Use a `comments` collection with `{postId, createdAt, ...}` and an index on `(postId, createdAt desc)`. Optionally embed the latest 3 comments and a `commentCount` in the post for the list view, updated when a comment is added (accepting a small window of staleness, or using a transaction).

### 11.04 Search freshness bug

**Question:** A seller creates a product and is redirected to the search results page, where it does not appear. The product is in PostgreSQL and is indexed into Elasticsearch by CDC. Explain two causes and fixes.

**Answer:** Cause 01: CDC lag (the change is still in the pipeline). Cause 02: the Elasticsearch refresh interval (default 1 second) has not passed, so the new segment is not searchable. Fixes: redirect the seller to the product page read from PostgreSQL rather than to search; or for this path, write to Elasticsearch synchronously with `refresh=wait_for`; or show the just-created item from local state. Do not set `refresh=true` on every write: it creates tiny segments and hurts indexing throughput.

### 11.05 HNSW vs IVF

**Question:** You have 200 million 768-dimension float32 vectors and a memory budget of 256 GB. Can you use HNSW with full vectors? What would you do?

**Answer:** Raw vectors alone are 200,000,000 x 768 x 4 bytes, about 614 GB, before HNSW graph links (roughly another 200 million x 2M x 4 bytes, about 26 GB at M = 16). That does not fit 256 GB. Use IVF-PQ (or HNSW over PQ-compressed vectors, or a disk-based index such as DiskANN): PQ to 96 bytes per vector is about 19 GB in memory, then re-rank the top few hundred candidates using full vectors read from SSD. Alternatively, shard across several nodes. State the recall target and measure it against exact search on a sample.

### 11.06 NewSQL or not

**Question:** A payments ledger does 3,000 writes per second today, growing to 30,000 within two years, must survive a region loss with no data loss, and needs multi-row ACID. PostgreSQL or distributed SQL?

**Answer:** Distributed SQL (Spanner or CockroachDB) is justified. Two requirements break a single PostgreSQL primary: zero data loss on a region loss (RPO 0) needs synchronous replication to another region on every commit, and 30,000 ACID writes per second with cross-region sync is beyond comfortable single-primary range. Distributed SQL gives majority-commit across three regions and horizontal write scale. Accepted cost: write latency of a cross-region majority round trip (tens of ms), which a ledger tolerates. Model accounts so that most transactions touch one range, to avoid 2PC on the hot path.

---
