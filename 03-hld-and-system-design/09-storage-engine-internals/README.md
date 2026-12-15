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

# C3. Storage Engine Internals

> Section 03, Part C3 of `cis-theta`. Covers HLD plan items C3.01 to C3.05. Builds on [C1. Relational Databases](c1-relational-databases.md) and [C2. NoSQL Families](c2-nosql-families.md).
>
> Goal: explain why a database is fast at some operations and slow at others by looking at how it lays bytes on disk, and pick the right storage layer (engine, block, file, object) for a workload.

---

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. B-tree vs LSM tree; the three amplifications (C3.01)](#01-b-tree-vs-lsm-tree-the-three-amplifications-c301)
  - [01.01 Two engine families](#0101-two-engine-families)
  - [01.02 The three amplifications](#0102-the-three-amplifications)
  - [01.03 How the two compare](#0103-how-the-two-compare)
- [02. WAL, memtable, SSTable, compaction (C3.02)](#02-wal-memtable-sstable-compaction-c302)
  - [02.01 Write-ahead log](#0201-write-ahead-log)
  - [02.02 The LSM write and read path](#0202-the-lsm-write-and-read-path)
  - [02.03 Compaction strategies](#0203-compaction-strategies)
- [03. Bloom filters; row vs columnar storage (C3.03)](#03-bloom-filters-row-vs-columnar-storage-c303)
  - [03.01 Bloom filters](#0301-bloom-filters)
  - [03.02 Row vs columnar storage](#0302-row-vs-columnar-storage)
- [04. Object storage: the S3 model (C3.04)](#04-object-storage-the-s3-model-c304)
  - [04.01 Model](#0401-model)
  - [04.02 Multipart upload](#0402-multipart-upload)
  - [04.03 Presigned URLs](#0403-presigned-urls)
  - [04.04 Storage classes](#0404-storage-classes)
- [05. Block vs file vs object storage; distributed file systems (C3.05)](#05-block-vs-file-vs-object-storage-distributed-file-systems-c305)
  - [05.01 The three storage interfaces](#0501-the-three-storage-interfaces)
  - [05.02 Distributed file systems: GFS and HDFS](#0502-distributed-file-systems-gfs-and-hdfs)
- [06. Using this in a design interview](#06-using-this-in-a-design-interview)
- [07. Exercises with answers](#07-exercises-with-answers)
  - [07.01 Write amplification](#0701-write-amplification)
  - [07.02 Bloom filter sizing](#0702-bloom-filter-sizing)
  - [07.03 Choose a compaction strategy](#0703-choose-a-compaction-strategy)
  - [07.04 Row or columnar](#0704-row-or-columnar)
  - [07.05 Upload design](#0705-upload-design)
  - [07.06 Which storage interface](#0706-which-storage-interface)

---

## 00. Terms used throughout

| Term                | Meaning                                                                                                                         |
| ------------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| Storage engine      | The part of a database that stores, retrieves and updates data on disk (InnoDB in MySQL, RocksDB in many systems)               |
| Page (block)        | The fixed-size unit the engine reads and writes, usually 4 to 16 KB                                                             |
| Sequential I/O      | Reading or writing adjacent disk locations in order; fast on every device                                                       |
| Random I/O          | Reading or writing scattered locations; slow on spinning disks, much better but still costlier on SSDs                          |
| fsync               | The system call that forces data from the operating system's memory cache onto the physical device; the true cost of durability |
| Buffer pool (cache) | Memory where the engine keeps recently used pages                                                                               |
| In-place update     | Overwriting the existing bytes of a record on disk                                                                              |
| Append-only         | Never overwriting: every change is written as a new record at the end                                                           |
| Immutable file      | A file that is never modified after it is written; only read, then eventually deleted                                           |
| Compaction          | Background merging of immutable files to drop overwritten and deleted data                                                      |
| Tombstone           | A marker record meaning "this key was deleted"; needed when files are immutable                                                 |
| Working set         | The part of the data accessed often enough that it should be in memory                                                          |

Why this part matters: when an interviewer asks "why Cassandra for writes and PostgreSQL for this read pattern", the real answer is the storage engine. Every design choice in C2 traces back to one of two engine families.

---

## 01. B-tree vs LSM tree; the three amplifications (C3.01)

### 01.01 Two engine families

- **B-tree engine (update in place):** data lives in a B-tree of fixed-size pages (C1.03). A write finds the page holding the key and modifies it. Used by PostgreSQL, MySQL InnoDB, Oracle, SQL Server, SQLite, MongoDB WiredTiger (by default), LMDB.
- **LSM-tree engine (append and merge):** writes go to an in-memory sorted buffer; when full it is written out as an immutable sorted file; background compaction merges files. Used by Cassandra, ScyllaDB, HBase, Bigtable, RocksDB and the systems built on it (TiKV, YugabyteDB's DocDB, MyRocks), Pebble (CockroachDB's Go rewrite of the same design), LevelDB, InfluxDB TSM.

```mermaid
flowchart LR
    subgraph BT["B-tree write"]
        W1["Write key k"] --> F1["Walk tree to leaf page"] --> M1["Modify page in place"] --> D1["Page flushed later (random I/O)"]
    end
    subgraph LSM["LSM write"]
        W2["Write key k"] --> L2["Append to WAL"] --> MT["Insert in memtable"] --> S2["Flush memtable as sorted file (sequential I/O)"]
    end
```

### 01.02 The three amplifications

| Amplification       | Definition                                                | Why it matters                            |
| ------------------- | --------------------------------------------------------- | ----------------------------------------- |
| Write amplification | Bytes written to the device / bytes the application wrote | Limits write throughput; wears out SSDs   |
| Read amplification  | Pages or files read per logical read                      | Read latency and IOPS needed              |
| Space amplification | Bytes on disk / bytes of live data                        | Disk cost; headroom needed for compaction |

The **RUM conjecture** (Read, Update, Memory) states that an access method can optimise at most two of read cost, update cost and memory/space cost. B-trees and LSM trees make different picks.

### 01.03 How the two compare

| Property               | B-tree                                                                       | LSM tree                                                                               |
| ---------------------- | ---------------------------------------------------------------------------- | -------------------------------------------------------------------------------------- |
| Write path             | Random page writes; WAL plus whole page even for a 100-byte change           | Sequential appends; WAL plus memtable; no read before write                            |
| Write amplification    | Page size / row size, plus WAL, plus full-page writes after checkpoints      | Each byte rewritten once per compaction level: often 10 to 30x with leveled compaction |
| Read amplification     | Low: one path from root to leaf (top levels cached), about 1 to 2 disk reads | Higher: memtable, then several files; bloom filters (03) cut most misses               |
| Range scans            | Excellent: linked sorted leaves                                              | Good after compaction; must merge across files                                         |
| Space amplification    | Pages often 50 to 70% full after splits; bloat from dead rows (PostgreSQL)   | Low with leveled compaction (about 1.1x); up to 2x with size-tiered                    |
| Latency predictability | Steady                                                                       | Compaction competes for disk; can cause latency spikes and write stalls                |
| Deletes                | Remove in place                                                              | Write a tombstone; space freed only after compaction                                   |
| Concurrency            | Page latches; contention on hot pages                                        | Memtable and immutable files: simple concurrency                                       |

Interview summary:

- **LSM**: high write throughput (sequential I/O, no read before write) and good compression, at the cost of read work, compaction I/O and tuning. Pick for write-heavy, append-mostly data.
- **B-tree**: predictable reads and range scans, mature transactional support. Pick for read-heavy or mixed OLTP with secondary indexes.

The distinction is not absolute: an LSM engine with a large block cache serves hot reads from memory, and a B-tree with a write buffer (InnoDB change buffer) absorbs some random writes.

---

## 02. WAL, memtable, SSTable, compaction (C3.02)

### 02.01 Write-ahead log

The **write-ahead log (WAL)** rule: a change must be durable in the log before it is applied to the main data structure. The log is append-only, so durability costs one sequential write plus one fsync at commit, instead of random writes to every page touched.

On crash recovery the engine reads the log from the last **checkpoint** (a point at which all earlier changes are known to be in the data files) and replays it.

Group commit: many transactions committing at the same moment share one fsync. This is why a database can commit tens of thousands of transactions per second on a disk that does a few thousand fsyncs per second.

Durability knobs trade safety for speed:

| Setting                                    | Effect                                                                                                    |
| ------------------------------------------ | --------------------------------------------------------------------------------------------------------- |
| PostgreSQL `synchronous_commit = off`      | Commit returns before the WAL fsync; a crash can lose the last few hundred ms of commits (never corrupts) |
| MySQL `innodb_flush_log_at_trx_commit = 2` | Write the log at commit, fsync once per second; an OS crash loses up to 1 s                               |
| Redis `appendfsync everysec`               | fsync the AOF once per second                                                                             |
| Cassandra `commitlog_sync = periodic`      | fsync every 10 s by default; relies on replicas for durability                                            |

The WAL is also the basis of replication (ship the log to replicas, C4) and change data capture (read the log as a stream of changes).

### 02.02 The LSM write and read path

Terms:

- **Memtable:** an in-memory sorted structure (skip list or balanced tree) holding recent writes.
- **SSTable (sorted string table):** an immutable file of key-value pairs sorted by key, with a sparse index of key to block offset and a bloom filter. Written when a memtable is flushed.

Write path:

01. Append the write to the WAL (for durability).
02. Insert into the memtable.
03. When the memtable reaches its size limit (for example 64 MB), freeze it, start a new one, and flush the frozen one to disk as a new SSTable. The matching WAL segment can then be deleted.

Read path for key k:

01. Check the memtable (and any frozen memtable).
02. Check SSTables from newest to oldest. For each, ask its bloom filter first; skip the file if the filter says "not present".
03. In a file that may contain k, use the sparse index to read one block and search it.
04. The first version found is the newest; stop. If it is a tombstone, the key is deleted.

```mermaid
flowchart TD
    R["Read key k"] --> MT{"In memtable?"}
    MT -- yes --> Done["Return value"]
    MT -- no --> S1{"Newest SSTable: bloom says maybe?"}
    S1 -- no --> S2{"Next SSTable: bloom says maybe?"}
    S1 -- yes --> B1["Read one block via sparse index"]
    B1 -- found --> Done
    B1 -- "not found (false positive)" --> S2
    S2 -- "... continue to older files" --> Miss["Not found"]
```

### 02.03 Compaction strategies

**Compaction** merges SSTables: it reads several sorted files, merge-sorts them, keeps only the newest version of each key, drops tombstones that are old enough, and writes new files. It is what keeps read and space amplification bounded, and it is where write amplification comes from.

| Strategy                                           | How it works                                                                                                                                            | Write amp                  | Read amp                    | Space amp                    | Fits                                         |
| -------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------- | --------------------------- | ---------------------------- | -------------------------------------------- |
| Size-tiered (STCS)                                 | When N files of similar size exist (default 4), merge them into one bigger file                                                                         | Low                        | High                        | High (up to 2x during merge) | Write-heavy, few reads, insert-mostly        |
| Leveled (LCS)                                      | Levels L0, L1, L2... each about 10x larger; files in a level do not overlap in key range; a file is merged into the overlapping files of the next level | High (about 10x per level) | Low (one file per level)    | Low (about 1.1x)             | Read-heavy, update-heavy                     |
| Time-window (TWCS)                                 | Group files by write-time window (for example one day); compact only within a window; drop whole windows when their TTL expires                         | Low                        | Low for recent-time queries | Low with TTL                 | Time-series with TTL, no updates to old data |
| Unified / hybrid (ScyllaDB ICS, RocksDB universal) | Tunable mix of tiered and leveled                                                                                                                       | Tunable                    | Tunable                     | Tunable                      | General purpose                              |

Tombstones need care: a tombstone cannot be dropped until every replica has seen it, or a replica that missed the delete would resurrect the data during repair. Cassandra keeps tombstones for `gc_grace_seconds` (default 10 days). Workloads that delete a lot, such as queues built on Cassandra, read through piles of tombstones and slow down: this is a known anti-pattern.

---

## 03. Bloom filters; row vs columnar storage (C3.03)

### 03.01 Bloom filters

A **bloom filter** is a compact bit array that answers "is key k in this set?" with either **definitely not** or **possibly yes**. It never gives a false negative; it gives false positives at a rate you choose by its size.

- Insert: hash the key with k different hash functions; set those k bits.
- Query: hash the same way; if any of the k bits is 0, the key is definitely absent.

For n keys in m bits with k hash functions, the false-positive rate is about:

p = (1 - e^(-k x n / m))^k, minimised at k = (m / n) x ln 2

| Bits per key (m / n) | Best k | False-positive rate |
| -------------------- | ------ | ------------------- |
| 5                    | 3      | about 9%            |
| 10                   | 7      | about 1%            |
| 15                   | 10     | about 0.1%          |
| 20                   | 14     | about 0.01%         |

So 10 bits (just over 1 byte) per key cuts 99% of useless SSTable reads. That is why LSM point reads stay fast. Bloom filters do not help range scans (RocksDB adds prefix bloom filters for prefix ranges) and cannot delete keys (a counting bloom filter or a cuckoo filter can).

Other uses: a CDN checks "have we seen this URL" before caching; a web crawler skips visited URLs; a database join skips probes (bloom join).

### 03.02 Row vs columnar storage

- **Row-oriented storage:** all columns of a row are stored together. Reading one whole row is one seek. Good for OLTP: fetch or update one order.
- **Column-oriented (columnar) storage:** each column is stored separately, in the same row order. A query that reads 3 of 100 columns reads 3% of the data. Good for OLAP: "sum revenue by region for 2026".

| Row layout                         | Column layout            |
| ---------------------------------- | ------------------------ |
| [1, Pune, 450] [2, Delhi, 120] ... | id: [1, 2, ...]          |
|                                    | city: [Pune, Delhi, ...] |
|                                    | amount: [450, 120, ...]  |

Why columnar is so much faster for analytics:

01. **Less I/O:** only the referenced columns are read.
02. **Compression:** values of one column are similar, so **run-length encoding** (store "Pune x 5,000"), **dictionary encoding** (replace strings with small integer codes) and bit-packing cut size 5 to 10x or more.
03. **Vectorised execution:** the CPU processes a batch of values of one type in a tight loop, using SIMD instructions.
04. **Skipping:** each block stores min and max per column, so whole blocks are skipped when the filter cannot match (zone maps).

The cost: inserting or updating one row touches every column file. Columnar engines therefore batch writes (often through an LSM-like in-memory buffer) and handle updates poorly.

| Use                   | Examples                                                                   |
| --------------------- | -------------------------------------------------------------------------- |
| Columnar file formats | Apache Parquet, Apache ORC; Apache Arrow as the in-memory columnar format  |
| Columnar databases    | ClickHouse, Apache Druid, Apache Pinot, DuckDB                             |
| Cloud warehouses      | Snowflake, BigQuery, Amazon Redshift                                       |
| Hybrid (HTAP)         | TiDB with TiFlash, SQL Server columnstore indexes, TimescaleDB compression |

**HTAP** (hybrid transactional and analytical processing) keeps a row store for OLTP and a columnar replica for analytics in one system.

Note: "wide-column" (C2.02) is not "columnar". Cassandra stores data row by row within a partition. The names are similar; the layouts are not.

---

## 04. Object storage: the S3 model (C3.04)

### 04.01 Model

**Object storage** stores **objects**: a blob of bytes (any size from 0 bytes to 5 TB in S3), a key, and metadata, inside a **bucket** (a named container). There are no real directories: the key `photos/2026/12/a.jpg` is one flat string, and "folders" are only prefixes used for listing. Objects are written whole and are immutable: no partial updates or appends (S3 Express One Zone is a narrow exception for appends).

Access is over HTTP: `PUT`, `GET` (including byte-range reads), `DELETE`, `LIST` by prefix, `HEAD` for metadata.

Properties of Amazon S3, the de facto standard API (also offered by Google Cloud Storage interoperability, Azure via gateways, MinIO, Ceph RGW, Cloudflare R2):

| Property              | Value                                                                                                    |
| --------------------- | -------------------------------------------------------------------------------------------------------- |
| Durability (Standard) | Designed for 99.999999999% (eleven nines) per year, by storing data across at least 3 availability zones |
| Consistency           | Strong read-after-write for PUT and DELETE, and for LIST, since December 2020                            |
| Throughput            | At least 3,500 writes and 5,500 reads per second per prefix, scaling with more prefixes                  |
| Single PUT limit      | 5 GB                                                                                                     |
| Object size limit     | 5 TB (via multipart upload)                                                                              |
| Latency               | Tens of ms to first byte: not a database, not a disk                                                     |

### 04.02 Multipart upload

**Multipart upload** splits one large object into parts uploaded independently, then assembled.

01. `CreateMultipartUpload` returns an upload ID.
02. Upload parts (5 MB to 5 GB each, up to 10,000 parts), in parallel and in any order. Each returns an ETag.
03. `CompleteMultipartUpload` with the list of part numbers and ETags. The object appears atomically.
04. A failed part is retried alone. An abandoned upload keeps its parts billed: set a lifecycle rule to abort incomplete uploads after some days.

Use it above roughly 100 MB: parallel parts saturate bandwidth, and a network failure costs one part, not the whole file.

### 04.03 Presigned URLs

A **presigned URL** is a URL that carries a signature (made with the server's credentials) granting one specific operation on one key until an expiry time (up to 7 days with AWS Signature Version 4, and no longer than the signing credentials themselves last).

The standard upload pattern keeps large bytes off your servers:

```mermaid
sequenceDiagram
    participant C as Client
    participant API as App API
    participant S3 as Object storage
    C->>API: POST /uploads (file name, size, type)
    API->>API: Check auth, quota; choose key
    API-->>C: Presigned PUT URL (expires in 15 min)
    C->>S3: PUT bytes to presigned URL
    S3-->>C: 200 OK
    S3-)API: Event notification (object created)
    API->>API: Scan, generate thumbnails, mark ready
```

Same for downloads: the API returns a short-lived presigned GET URL, or the files are served through a CDN with signed URLs or cookies. Guard rails: short expiry, fix content type and maximum size in the signed policy (presigned POST supports a size range condition), keys chosen by the server, not the client.

### 04.04 Storage classes

A **storage class** trades storage price against access price and retrieval latency.

| Class (S3)                 | Retrieval                                    | Minimum storage duration | Use                                   |
| -------------------------- | -------------------------------------------- | ------------------------ | ------------------------------------- |
| Standard                   | Milliseconds                                 | None                     | Hot data                              |
| Intelligent-Tiering        | Milliseconds (frequent and infrequent tiers) | None                     | Unknown or changing access patterns   |
| Standard-IA                | Milliseconds, per-GB retrieval fee           | 30 days                  | Accessed less than about once a month |
| One Zone-IA                | Milliseconds; one zone only                  | 30 days                  | Re-creatable data (thumbnails)        |
| Glacier Instant Retrieval  | Milliseconds                                 | 90 days                  | Archive read about once a quarter     |
| Glacier Flexible Retrieval | Minutes to hours                             | 90 days                  | Backups, rarely restored              |
| Glacier Deep Archive       | Up to 12 to 48 hours                         | 180 days                 | Compliance retention for years        |

**Lifecycle rules** move objects between classes by age and delete them at the end of retention. Example: Standard for 30 days, Standard-IA until 180 days, Deep Archive until 7 years, then delete.

---

## 05. Block vs file vs object storage; distributed file systems (C3.05)

### 05.01 The three storage interfaces

| Interface | Unit and addressing                       | Access                                                            | Examples                                      | Fits                                                                  |
| --------- | ----------------------------------------- | ----------------------------------------------------------------- | --------------------------------------------- | --------------------------------------------------------------------- |
| Block     | Fixed-size blocks by number on a volume   | Attached to one host as a disk; the host runs a file system on it | AWS EBS, GCP Persistent Disk, SAN, local NVMe | Database data files, boot disks: lowest latency, random I/O           |
| File      | Files in a directory tree, by path        | POSIX over the network (NFS, SMB); many hosts mount it at once    | AWS EFS, Azure Files, NetApp, CephFS          | Shared files for legacy apps, home directories, CMS uploads           |
| Object    | Whole objects in a flat namespace, by key | HTTP API                                                          | S3, GCS, Azure Blob                           | Media, backups, logs, data lakes: unlimited scale, lowest cost per GB |

| Property             | Block                       | File                 | Object                      |
| -------------------- | --------------------------- | -------------------- | --------------------------- |
| Latency              | Sub-ms                      | Low ms               | Tens of ms                  |
| Partial update       | Yes (any block)             | Yes (any byte range) | No (rewrite whole object)   |
| Shared by many hosts | Usually no                  | Yes                  | Yes                         |
| Scale                | Up to tens of TB per volume | Up to PB             | Effectively unlimited       |
| Cost per GB          | Highest                     | Middle               | Lowest                      |
| Metadata             | None                        | Fixed (POSIX)        | Custom key-value per object |

Rule: databases on block, shared legacy files on file, everything written once and read many times on object.

### 05.02 Distributed file systems: GFS and HDFS

A **distributed file system** spreads huge files across many commodity machines and presents them as one file system. The **Google File System (GFS, 2003 paper)** set the design, and **HDFS** (Hadoop Distributed File System) is its open-source copy.

| Part            | GFS          | HDFS                 | Role                                                                      |
| --------------- | ------------ | -------------------- | ------------------------------------------------------------------------- |
| Metadata server | Master       | NameNode             | Holds the namespace and the map from file to chunks/blocks, all in memory |
| Data servers    | Chunkservers | DataNodes            | Store chunks/blocks as local files                                        |
| Chunk / block   | 64 MB        | 128 MB (default)     | Large, so the metadata stays small and reads are long and sequential      |
| Replication     | 3 copies     | 3 copies, rack-aware | One replica on the local rack, two on another rack                        |

```mermaid
flowchart LR
    C["Client"] -- "01. where are blocks of /logs/day1?" --> NN["NameNode (metadata)"]
    NN -- "02. block list and DataNode addresses" --> C
    C -- "03. read block 1" --> D1["DataNode A"]
    C -- "03. read block 2" --> D2["DataNode B"]
    D1 -. "replica" .- D3["DataNode C"]
```

Key design points:

01. Data never flows through the metadata server; clients talk to data nodes directly. This keeps the master from being a throughput bottleneck.
02. Optimised for large sequential reads and appends, not for small files or random writes. Millions of small files exhaust NameNode memory (the "small files problem").
03. **Data locality:** compute jobs (MapReduce, Spark) are scheduled on the nodes that hold the blocks, moving computation to data.
04. The single metadata server was the weak point. HDFS added a standby NameNode with automatic failover and federation of namespaces. Google replaced GFS with Colossus, which shards metadata into Bigtable.

Where it stands now: new data platforms mostly use object storage instead of HDFS (compute and storage scale separately), with table formats such as **Apache Iceberg**, **Delta Lake** and **Apache Hudi** that add transactions, schema evolution and time travel on top of Parquet files in S3. HDFS is still common in existing on-premises Hadoop estates.

---

## 06. Using this in a design interview

01. When you choose a database, name its engine family and connect it to the workload: "write-heavy append-mostly, so an LSM store".
02. Mention compaction strategy for Cassandra designs with TTLs: time-window compaction, no updates to old rows, and no queue-like delete patterns.
03. Separate OLTP and OLAP: row store for the service, columnar warehouse fed by CDC for analytics.
04. Put large binary data in object storage, store only the key and metadata in the database, and upload via presigned URLs.
05. Pick storage classes and lifecycle rules for data with a retention requirement; quote the retrieval time of the archive tier.

---

## 07. Exercises with answers

### 07.01 Write amplification

**Question:** An app updates a 100-byte row once. Estimate write amplification on (a) InnoDB with 16 KB pages and (b) an LSM with leveled compaction across 4 levels with fanout 10.

**Answer:** (a) The page change is eventually flushed as a full 16 KB page, plus the redo log record, plus InnoDB's doublewrite buffer writing the page again: roughly 2 x 16 KB + about 200 bytes of log for 100 bytes of data, around 300x for this one isolated update. Many updates to the same page between flushes share one flush, so the real ratio under load is far lower. (b) The row is written to the WAL (1x), flushed into L0 (1x), then rewritten each time it is compacted into the next level. With fanout 10, a move from Ln to Ln+1 rewrites up to about 10 bytes of Ln+1 data per byte moved, so the total is roughly 1 + 1 + 10 x 3, about 30x in the worst case, typically 10 to 20x in practice. LSM amplification is per byte, independent of row size; B-tree amplification is dominated by page size for small random writes.

### 07.02 Bloom filter sizing

**Question:** An LSM node holds 2 billion keys. How much memory do bloom filters need for a 1% false-positive rate, and what happens to a point read for a missing key across 8 SSTable levels?

**Answer:** About 10 bits per key: 2 x 10^9 x 10 bits = 20 x 10^9 bits = 2.5 GB. A read for a missing key checks the memtable and then one bloom filter per level (all in memory). Each filter wrongly says "maybe" with probability 0.01, so the expected number of wasted disk reads is 8 x 0.01 = 0.08 per lookup, instead of 8 without filters.

### 07.03 Choose a compaction strategy

**Question:** For Cassandra, choose a compaction strategy for (a) IoT readings kept 90 days, never updated; (b) user profile table updated often, read by user ID; (c) a write-once audit log rarely read.

**Answer:** (a) Time-window compaction with daily windows: each window compacts once and whole windows drop when TTL expires, with no tombstone scanning. (b) Leveled: frequent updates create many versions of a key across files; leveled keeps each key in at most one file per level, so reads stay at a few file lookups and space stays near 1.1x. (c) Size-tiered: lowest write amplification, and read amplification does not matter for rare reads.

### 07.04 Row or columnar

**Question:** A product team wants a dashboard of revenue by day, category and country over 3 years of orders (2 billion rows, 60 columns), refreshed every 5 minutes. They want to run it on the OLTP PostgreSQL. What do you advise?

**Answer:** Do not run it on the OLTP database: each refresh scans billions of rows across all 60 columns in a row store, competes with transactions for I/O and buffer cache, and holds long snapshots that block vacuum. Stream changes by CDC into a columnar store (ClickHouse, BigQuery, Snowflake, or Parquet plus a query engine), which reads only the 4 to 5 columns involved, compressed, with block skipping. Add a pre-aggregated rollup table per day and category for the 5-minute refresh.

### 07.05 Upload design

**Question:** Users upload videos up to 20 GB from mobile networks. Design the upload path.

**Answer:** The client asks the API for an upload; the API authorises, picks the object key, and starts an S3 multipart upload. It returns presigned URLs for parts (for example 64 MB parts, about 320 for 20 GB, well under the 10,000 limit). The client uploads parts in parallel and retries failed parts alone, resuming after network loss by asking which parts are done (`ListParts`). The API completes the upload; an object-created event triggers transcoding. A lifecycle rule aborts incomplete uploads after 7 days. The video bytes never pass through the app servers.

### 07.06 Which storage interface

**Question:** Pick block, file or object for: (a) PostgreSQL data directory, (b) 10 legacy app servers sharing an uploads folder via file paths, (c) 3 PB of logs for occasional Spark jobs, (d) user profile photos served via a CDN.

**Answer:** (a) Block (EBS or local NVMe): low latency random I/O, single host. (b) File (EFS or NFS): POSIX paths shared by many hosts without code changes; plan to move to object later. (c) Object storage with Parquet and an Iceberg table, with lifecycle tiering: cheapest per GB, compute scales separately. (d) Object storage as the CDN origin: write once, read many, unlimited scale.

---
