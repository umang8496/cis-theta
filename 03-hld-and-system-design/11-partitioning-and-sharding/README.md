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

# C5. Partitioning and Sharding

> Section 03, Part C5 of `cis-theta`. Covers HLD plan items C5.01 to C5.06. Builds on [C4. Replication](c4-replication.md).
>
> Goal: split a dataset across machines so that load spreads evenly, the important queries touch one partition, and the cluster can grow without downtime.

---

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. Range, hash and directory-based partitioning (C5.01)](#01-range-hash-and-directory-based-partitioning-c501)
  - [01.01 Range partitioning](#0101-range-partitioning)
  - [01.02 Hash partitioning](#0102-hash-partitioning)
  - [01.03 Directory-based partitioning](#0103-directory-based-partitioning)
  - [01.04 Comparison](#0104-comparison)
- [02. Consistent hashing, virtual nodes, rendezvous hashing (C5.02)](#02-consistent-hashing-virtual-nodes-rendezvous-hashing-c502)
  - [02.01 Why not hash mod N](#0201-why-not-hash-mod-n)
  - [02.02 Consistent hashing](#0202-consistent-hashing)
  - [02.03 Virtual nodes](#0203-virtual-nodes)
  - [02.04 Rendezvous hashing](#0204-rendezvous-hashing)
  - [02.05 Fixed partitions: the alternative most databases actually use](#0205-fixed-partitions-the-alternative-most-databases-actually-use)
- [03. Choosing a shard key; hot partitions; salting (C5.03)](#03-choosing-a-shard-key-hot-partitions-salting-c503)
  - [03.01 Criteria for a shard key](#0301-criteria-for-a-shard-key)
  - [03.02 Hot partitions and the celebrity problem](#0302-hot-partitions-and-the-celebrity-problem)
  - [03.03 Key salting](#0303-key-salting)
- [04. Secondary indexes: local vs global (C5.04)](#04-secondary-indexes-local-vs-global-c504)
  - [04.01 Local index (document-partitioned)](#0401-local-index-document-partitioned)
  - [04.02 Global index (term-partitioned)](#0402-global-index-term-partitioned)
  - [04.03 Comparison](#0403-comparison)
- [05. Rebalancing and resharding without downtime (C5.05)](#05-rebalancing-and-resharding-without-downtime-c505)
  - [05.01 Rebalancing strategies](#0501-rebalancing-strategies)
  - [05.02 Request routing](#0502-request-routing)
  - [05.03 Resharding an application-sharded database online](#0503-resharding-an-application-sharded-database-online)
- [06. Cross-shard queries and transactions (C5.06)](#06-cross-shard-queries-and-transactions-c506)
  - [06.01 Cross-shard queries](#0601-cross-shard-queries)
  - [06.02 Cross-shard transactions](#0602-cross-shard-transactions)
- [07. Using this in a design interview](#07-using-this-in-a-design-interview)
- [08. Exercises with answers](#08-exercises-with-answers)
  - [08.01 Keys moved](#0801-keys-moved)
  - [08.02 Pick the shard key](#0802-pick-the-shard-key)
  - [08.03 Celebrity writes](#0803-celebrity-writes)
  - [08.04 Local or global index](#0804-local-or-global-index)
  - [08.05 Online resharding](#0805-online-resharding)
  - [08.06 Cross-shard transfer](#0806-cross-shard-transfer)

---

## 00. Terms used throughout

| Term                      | Meaning                                                                                                                            |
| ------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| Partitioning              | Splitting one dataset into disjoint subsets so each record lives in exactly one subset                                             |
| Partition (shard)         | One subset; called shard (MongoDB, Elasticsearch), region (HBase, TiKV), tablet (Bigtable), range (CockroachDB), vnode (Cassandra) |
| Sharding                  | Partitioning across separate machines; in everyday use, the same thing                                                             |
| Partition key (shard key) | The attribute whose value decides a record's partition                                                                             |
| Routing                   | Finding which node holds the partition for a given key                                                                             |
| Skew                      | Uneven distribution of data or load across partitions                                                                              |
| Hot partition (hot spot)  | A partition receiving far more load than others                                                                                    |
| Rebalancing               | Moving partitions between nodes when nodes are added, removed, or overloaded                                                       |
| Scatter-gather            | Sending a query to all partitions and merging the results                                                                          |
| Hash function             | A function that maps a key to a number that looks random and is spread evenly                                                      |

Partitioning and replication (C4) are combined: each partition is replicated, and each node holds replicas of several partitions.

```mermaid
flowchart LR
    subgraph N1["Node 1"]
        P1L["P1 leader"]
        P2F["P2 follower"]
    end
    subgraph N2["Node 2"]
        P2L["P2 leader"]
        P3F["P3 follower"]
    end
    subgraph N3["Node 3"]
        P3L["P3 leader"]
        P1F["P1 follower"]
    end
```

Why partition: one machine cannot hold the data, or cannot absorb the write rate. Replication alone does not help writes, because every replica applies every write. Partitioning is the only way to scale writes horizontally.

---

## 01. Range, hash and directory-based partitioning (C5.01)

### 01.01 Range partitioning

Assign each partition a continuous range of keys: A-F, G-M, and so on. Boundaries are chosen to spread data, and adjusted as data grows.

- Strength: **range scans** are efficient. Keys in order sit together, so "all events of sensor 17 between 10:00 and 11:00" reads one partition, if the key is `(sensor_id, timestamp)`.
- Weakness: **sequential keys create hot spots.** If the key is a timestamp, all of today's writes go to the last partition while the others sit idle.
- Used by: HBase, Bigtable, Spanner, CockroachDB, TiKV, MongoDB range sharding, PostgreSQL declarative range partitioning (within one server).

### 01.02 Hash partitioning

Compute `hash(key)` and assign ranges of the hash space to partitions. A good hash spreads even sequential keys uniformly.

- Strength: even distribution of data and load by default.
- Weakness: **range scans over the key are lost.** Adjacent keys land on different partitions, so a range query is scatter-gather.
- Used by: Cassandra, DynamoDB, Redis Cluster, Riak, MongoDB hashed sharding, Elasticsearch document routing.

**Compound keys** combine both: hash the first part, sort by the rest. Cassandra's `PRIMARY KEY ((user_id), created_at)` hashes `user_id` to pick the partition, then stores that user's rows sorted by `created_at`. This gives even spread across users and efficient ranges within a user.

### 01.03 Directory-based partitioning

Keep an explicit **lookup table** (directory) that maps each key, or each group of keys, to its partition.

- Strength: total flexibility. Move one tenant to its own shard; place data by region for residency rules; rebalance by editing a row.
- Weakness: the directory is on every request's path. It must be highly available, consistent, and cached; it is a new component to operate.
- Used by: multi-tenant SaaS (tenant to shard map), Vitess (keyspace and vindex tables), Slack-style workspace routing, many hand-built sharded MySQL estates.

### 01.04 Comparison

| Property                 | Range                   | Hash                 | Directory              |
| ------------------------ | ----------------------- | -------------------- | ---------------------- |
| Distribution             | Depends on key values   | Even by construction | Whatever you assign    |
| Range scan on the key    | Efficient               | Scatter-gather       | Depends on the mapping |
| Sequential key hot spots | Yes                     | No                   | Depends                |
| Routing cost             | Compare with boundaries | Compute hash         | Lookup (cached)        |
| Moving one key or tenant | Split or move a range   | Not possible alone   | Change one entry       |
| Extra component          | Boundary metadata       | None, or a ring      | The directory service  |

---

## 02. Consistent hashing, virtual nodes, rendezvous hashing (C5.02)

### 02.01 Why not hash mod N

The naive rule `partition = hash(key) mod N` remaps almost every key when N changes. Going from N to N + 1 nodes, a key stays put only if `hash mod N == hash mod (N + 1)`, which holds for about 1/(N + 1) of keys. From 10 to 11 nodes, about 91% of keys move. For a cache, that is a near-total miss storm; for a database, a huge data copy.

Goal: when a node is added or removed, move only about 1/N of the keys.

### 02.02 Consistent hashing

**Consistent hashing** places nodes and keys on the same circular hash space (a **ring**, for example 0 to 2^64 - 1).

01. Hash each node's ID to a point (a **token**) on the ring.
02. Hash each key to a point; the key belongs to the first node found walking clockwise.
03. Adding a node takes over only the keys between it and its predecessor. Removing a node hands its keys to its successor.

```mermaid
flowchart LR
    NA["Node A, token 10"] --> K1(("key k1 at 25")) --> NB["Node B, token 40"]
    NB --> K2(("key k2 at 55")) --> NC["Node C, token 75"]
    NC -- "wraps past 100 to 0" --> NA
```

Walking clockwise, k1 (at 25) reaches Node B first and k2 (at 55) reaches Node C first. If Node D joins at token 50, only keys between 40 and 50 move, from C to D.

Replication on the ring: a key's N replicas are the first N distinct nodes clockwise (in Cassandra, also spread across racks).

Problem with one token per node: random points give very uneven arcs, so some nodes own several times the data of others, and when a node leaves, its whole load lands on one neighbour.

### 02.03 Virtual nodes

**Virtual nodes (vnodes)**: each physical node owns many tokens (many small arcs) spread around the ring.

- Load evens out, because each node's share is the sum of many random arcs.
- When a node leaves, its arcs are scattered, so its load spreads over many nodes rather than one.
- Heterogeneous hardware: give a bigger machine more vnodes.
- Cost: more metadata, and repairs or streaming touch more ranges. Cassandra 4.0 lowered the default `num_tokens` from 256 to 16 with a smarter token allocator.

Minimal Java implementation, to make the mechanism concrete:

```java
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.SortedMap;
import java.util.TreeMap;

public final class ConsistentHashRing {
    private final TreeMap<Long, String> ring = new TreeMap<>();
    private final int vnodes;

    public ConsistentHashRing(int vnodes) { this.vnodes = vnodes; }

    public void addNode(String node) {
        for (int i = 0; i < vnodes; i++) ring.put(hash(node + "#" + i), node);
    }

    public void removeNode(String node) {
        for (int i = 0; i < vnodes; i++) ring.remove(hash(node + "#" + i));
    }

    public String nodeFor(String key) {
        if (ring.isEmpty()) throw new IllegalStateException("empty ring");
        SortedMap<Long, String> tail = ring.tailMap(hash(key));       // first token >= key
        return tail.isEmpty() ? ring.firstEntry().getValue()           // wrap around
                              : tail.get(tail.firstKey());
    }

    private static long hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
            long h = 0;
            for (int i = 0; i < 8; i++) h = (h << 8) | (d[i] & 0xFF);
            return h;
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
```

Lookup is O(log V) for V tokens. In production use a fast non-cryptographic hash (Murmur3, xxHash); Cassandra uses Murmur3.

### 02.04 Rendezvous hashing

**Rendezvous hashing** (highest random weight, HRW): for a key, compute a score `hash(key, node)` for every node and pick the node with the highest score. For R replicas, pick the top R.

- Adding or removing a node moves only the keys for which that node is or was the winner: about 1/N, the minimum possible.
- No ring, no vnodes, perfectly even in expectation, and replica sets fall out naturally.
- Cost: O(N) hashes per lookup. Fine for tens to a few hundred nodes; for more, use a hierarchy (pick a group, then a node).
- Used by: some CDNs and load balancers to pick cache servers, Apache Ignite (affinity function), GitHub's load balancer director (GLB).

Related: **jump consistent hash** (Google, 2014) maps a key to one of N numbered buckets with no memory and minimal movement, but only supports adding or removing the last bucket, so it fits numbered shards, not arbitrary nodes.

### 02.05 Fixed partitions: the alternative most databases actually use

Instead of hashing keys straight to nodes, many systems create a **fixed, large number of partitions up front** and assign partitions to nodes. Rebalancing moves whole partitions; the key-to-partition mapping never changes.

| System        | Mapping                                                                       |
| ------------- | ----------------------------------------------------------------------------- |
| Redis Cluster | `CRC16(key) mod 16384` hash slots; slots assigned to nodes                    |
| Couchbase     | 1,024 vBuckets                                                                |
| Elasticsearch | Number of primary shards fixed at index creation; `hash(_routing) mod shards` |
| Kafka         | Partitions per topic; producers hash the key to a partition                   |

Pick the count so that each partition stays manageable at the largest cluster size you expect, but not so many that per-partition overhead dominates.

---

## 03. Choosing a shard key; hot partitions; salting (C5.03)

### 03.01 Criteria for a shard key

| Criterion                                                   | Why                                                                           |
| ----------------------------------------------------------- | ----------------------------------------------------------------------------- |
| High cardinality                                            | Need many more distinct values than partitions, or partitions cannot be split |
| Even frequency                                              | No single value should carry a large share of rows or traffic                 |
| Present in the hot queries                                  | Queries that include the key go to one partition; others scatter              |
| Matches transaction boundaries                              | Data changed together in one transaction should share a partition             |
| Not monotonically increasing (for hash-less range sharding) | Avoids all inserts landing on the last partition                              |
| Immutable                                                   | Changing a record's shard key means moving the record                         |

The design step: list the top queries and transactions, find the attribute they share (user, tenant, order, device), and test it against the criteria.

| Domain            | Good key                                     | Bad key and why                                         |
| ----------------- | -------------------------------------------- | ------------------------------------------------------- |
| Multi-tenant SaaS | `tenant_id` (with directory for big tenants) | `created_at`: hot latest partition                      |
| Social posts      | `author_id`                                  | `country`: low cardinality, very skewed                 |
| Orders            | `customer_id`                                | `status`: five values                                   |
| IoT events        | `(device_id, day)`                           | `device_id` alone: unbounded partition growth           |
| Chat              | `(channel_id, bucket)`                       | `message_id`: history of a channel scattered everywhere |

### 03.02 Hot partitions and the celebrity problem

Even a good key has outliers. A **hot key** is one key that receives far more traffic than a partition can handle. The **celebrity problem**: one account with 100 million followers, a viral post, a flash-sale product, a huge tenant. Hashing cannot help, because all requests for one key hash to the same place.

Detection: per-partition metrics (throughput, latency, CPU), top-key sampling (Redis `--hotkeys`, DynamoDB CloudWatch Contributor Insights).

| Remedy                         | For          | How                                                                                                                 |
| ------------------------------ | ------------ | ------------------------------------------------------------------------------------------------------------------- |
| Cache in front                 | Hot reads    | Cache the hot key in a CDN, local in-process cache, or replicated cache; even 1 second of caching absorbs most load |
| Read replicas of the partition | Hot reads    | Spread reads of that partition over more replicas                                                                   |
| Key salting                    | Hot writes   | Split the key into k sub-keys (below)                                                                               |
| Write buffering / batching     | Hot counters | Aggregate increments in memory or a queue, flush periodically                                                       |
| Isolate                        | Huge tenant  | Move it to a dedicated shard via the directory                                                                      |
| Adaptive splitting             | Hot ranges   | DynamoDB splits partitions for heat automatically; range-sharded systems split hot ranges                           |

### 03.03 Key salting

**Salting** appends a small suffix to a hot key so its writes spread over k partitions.

- Write: `key#r` where `r` is random (or round-robin) in 0 to k-1.
- Read: query all k sub-keys and merge (sum counters, merge lists).

```mermaid
flowchart LR
    W["Write like for post 42"] --> S{"pick r in 0..9"}
    S --> P0["post42#0"]
    S --> P1["post42#1"]
    S --> P9["post42#9"]
    R["Read count for post 42"] --> P0
    R --> P1
    R --> P9
```

Trade-off: k times more read work. So salt only keys known to be hot (keep a list of hot keys, or salt keys whose rate passes a threshold), and choose k from the write rate divided by per-partition capacity. A suffix derived from a stable attribute (`hash(user_id) mod k`) instead of a random one keeps each user's writes together, which helps dedupe.

Same idea for sequential keys in range-partitioned stores: prefix a timestamp key with `hash(id) mod k` so inserts spread across k ranges (HBase "salted row keys").

---

## 04. Secondary indexes: local vs global (C5.04)

A **secondary index** lets you find records by an attribute that is not the partition key, such as "products with color = red". When data is partitioned, the index must be partitioned too, in one of two ways.

### 04.01 Local index (document-partitioned)

Each partition indexes only its own records.

- Write: one partition updates its record and its local index, atomically. Cheap and consistent.
- Read by the indexed attribute: must ask **every** partition (scatter-gather) and merge. Latency is set by the slowest partition (tail latency, A2.02), and every query loads every partition.
- Used by: MongoDB, Cassandra secondary indexes (and SAI), Elasticsearch, DynamoDB local secondary indexes (which also share the base table's partition key, so they are not scatter-gather but are limited to one partition key value).

### 04.02 Global index (term-partitioned)

One index covers all data, and the index itself is partitioned by the **indexed value**: all entries for `color = red` live in one index partition, wherever the products are.

- Read by the indexed attribute: one index partition, then fetch the records (possibly from several data partitions). Efficient.
- Write: one record write may update index partitions on other nodes, which needs a distributed transaction to stay in sync. Most systems update global indexes **asynchronously**, so the index lags the data.
- Used by: DynamoDB global secondary indexes (eventually consistent, with their own capacity), CockroachDB, Spanner and TiDB (synchronous, transactional, at the cost of cross-node writes), Elasticsearch fed from a database (a global index outside the database).

```mermaid
flowchart TD
    subgraph Local["Local index: query scatters"]
        Q1["color = red"] --> A1["P1: data + index"]
        Q1 --> A2["P2: data + index"]
        Q1 --> A3["P3: data + index"]
    end
    subgraph Global["Global index: query targets"]
        Q2["color = red"] --> IX["Index partition for r..z"]
        IX --> D1["P1 data"]
        IX --> D3["P3 data"]
    end
```

### 04.03 Comparison

| Property                  | Local index                                                              | Global index                                                                     |
| ------------------------- | ------------------------------------------------------------------------ | -------------------------------------------------------------------------------- |
| Write cost                | One partition                                                            | Data partition plus index partitions                                             |
| Write consistency         | Synchronous with the data                                                | Usually async (lag), or distributed transaction                                  |
| Read by indexed attribute | All partitions                                                           | One index partition plus targeted fetches                                        |
| Fits                      | Write-heavy; queries that also include the partition key; small clusters | Read-heavy lookups by the attribute; large clusters                              |
| Hot spot risk             | Low                                                                      | An index value that is very common (status = active) makes a hot index partition |

---

## 05. Rebalancing and resharding without downtime (C5.05)

### 05.01 Rebalancing strategies

| Strategy                   | How                                                                                               | Used by                                                        |
| -------------------------- | ------------------------------------------------------------------------------------------------- | -------------------------------------------------------------- |
| Fixed number of partitions | Many more partitions than nodes, created up front; a new node steals whole partitions from others | Redis Cluster, Couchbase, Elasticsearch, Riak, Kafka           |
| Dynamic splitting          | A range partition that grows past a size (or load) threshold splits in two; one half can move     | HBase, MongoDB, Bigtable, Spanner, CockroachDB, TiKV, DynamoDB |
| Proportional to nodes      | Each node owns a fixed number of partitions (vnodes); a new node splits random existing ones      | Cassandra                                                      |

Rules that hold for all of them:

01. Move whole partitions, never re-hash keys.
02. Throttle the data movement so it does not starve live traffic.
03. Keep a human approval step for automatic rebalancing in large clusters: an automatic move triggered by a node that is only slow can cascade (it adds load to already loaded nodes).

### 05.02 Request routing

After partitions move, requests must find them.

| Approach               | How                                                                              | Examples                                                                              |
| ---------------------- | -------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------- |
| Any node forwards      | Client hits any node; it forwards to the owner (gossip keeps the map)            | Cassandra coordinator, Riak                                                           |
| Routing tier           | A proxy layer holds the map and forwards                                         | MongoDB `mongos`, Vitess `vtgate`, Twemproxy                                          |
| Partition-aware client | The client library caches the map and connects directly; refreshes on a redirect | Redis Cluster (`MOVED` / `ASK` replies), Cassandra token-aware drivers, Kafka clients |

The map itself lives in a coordination store (ZooKeeper, etcd, a config server) or is gossiped.

### 05.03 Resharding an application-sharded database online

When the application owns the sharding (for example, MySQL or PostgreSQL sharded by `user_id`), moving from 4 to 16 shards without downtime follows a standard sequence:

```mermaid
flowchart LR
    S1["01. Provision new shards"] --> S2["02. Copy snapshot (backfill)"]
    S2 --> S3["03. Stream changes (CDC) to catch up"]
    S3 --> S4["04. Verify: row counts, checksums, shadow reads"]
    S4 --> S5["05. Cut over reads"]
    S5 --> S6["06. Cut over writes (brief pause or dual-write)"]
    S6 --> S7["07. Keep old shards in reverse sync, then retire"]
```

01. **Provision** the new shards and the new routing map (kept inactive).
02. **Backfill:** copy a consistent snapshot of the moving data.
03. **Catch up:** apply ongoing changes from the source's change log (binlog or WAL via CDC) until lag is near zero. Alternative: application dual-writes to old and new, which is simpler to start but leaves inconsistencies on partial failure, so it still needs reconciliation.
04. **Verify:** compare counts and checksums per key range; run shadow reads against both and compare results.
05. **Cut over reads** to the new shards, a percentage at a time.
06. **Cut over writes:** stop writes to the moving range for seconds, wait for zero lag, flip the routing map, resume. This is the only pause.
07. **Reverse replication** from new to old for a while makes rollback possible. Then retire the old data.

Vitess automates exactly this (`Reshard` / `MoveTables` workflows with VReplication). Citus does the equivalent for PostgreSQL with shard moves. Plan shard count with headroom so this happens rarely: going from 4 to 16 at once is better than four steps.

Logical shards trick: create many **logical shards** (say 1,024 schemas or databases) on few physical servers from day one. Resharding then becomes moving whole logical shards to new servers, which needs no key re-mapping. Instagram's early sharding on PostgreSQL used thousands of logical shards this way.

---

## 06. Cross-shard queries and transactions (C5.06)

### 06.01 Cross-shard queries

| Query type                       | Strategy                                                                                                                                         |
| -------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------ |
| Includes the shard key           | Route to one shard: the goal for every hot query                                                                                                 |
| Filter without the shard key     | Scatter-gather; or a global index; or a separate read model indexed differently                                                                  |
| Top-k / pagination across shards | Ask each shard for its top k, merge, take k; deep pagination gets expensive (each shard returns offset + k)                                      |
| Aggregates (count, sum)          | Each shard computes partial aggregates; the coordinator combines (sum of sums; average = sum of sums / sum of counts, never average of averages) |
| Joins across shards              | Avoid: co-locate joined data on the same key; replicate small reference tables to every shard; or join in the application                        |
| Analytics                        | Do not run on shards: stream to a warehouse (C3.03)                                                                                              |

**Co-location** is the main design tool: shard related tables by the same key, so the user's orders, addresses and payments live with the user and join locally (Citus "distribution column", Spanner interleaved tables).

### 06.02 Cross-shard transactions

When one business operation must atomically change data on two shards:

**Two-phase commit (2PC):** a coordinator asks every participant to prepare (make the change durable but not visible, hold locks, vote yes or no). If all vote yes, it tells everyone to commit; otherwise abort.

```mermaid
sequenceDiagram
    participant C as Coordinator
    participant A as Shard A
    participant B as Shard B
    C->>A: PREPARE
    C->>B: PREPARE
    A-->>C: YES (locks held)
    B-->>C: YES (locks held)
    C->>C: Write decision to log
    C->>A: COMMIT
    C->>B: COMMIT
```

- Gives atomicity across shards.
- Costs two round trips and holds locks across them, so throughput drops under contention.
- **Blocking:** if the coordinator fails after participants voted yes, they must wait, holding locks, until it recovers. Distributed SQL systems remove this weakness by making the coordinator state itself replicated by consensus (Spanner, CockroachDB).
- XA is the standard 2PC interface for relational databases; it is rarely used in high-scale systems.

**Saga:** split the operation into local transactions, each on one shard or service, with a **compensating transaction** to undo each step if a later step fails. No locks held across steps, so intermediate states are visible (no isolation). Covered in depth in E5.02 (sagas) and G2.03 (data patterns).

| Approach              | Atomicity             | Isolation          | Availability / latency        | Fits                                            |
| --------------------- | --------------------- | ------------------ | ----------------------------- | ----------------------------------------------- |
| Avoid via co-location | Local ACID            | Full               | Best                          | Default design goal                             |
| 2PC / distributed SQL | Yes                   | Yes                | Extra round trips; lock waits | Must-be-atomic, low-contention operations       |
| Saga                  | Eventual (compensate) | None between steps | Good                          | Long-running business workflows across services |

Architect rule: design the shard key so that more than 95% of transactions are single-shard. Treat each cross-shard transaction as an explicit, named exception with a chosen mechanism.

---

## 07. Using this in a design interview

01. Say the partition key out loud, with the hot query and transaction it serves, and check it against cardinality, skew and growth.
02. Name the strategy (range, hash, directory, or fixed hash slots) and why the key's access pattern fits it.
03. Pre-empt the celebrity problem: which keys can get hot, and the remedy (cache, salting, isolation).
04. For every query that does not include the partition key, say how it is served: local index scatter-gather, global index, or a separate read model.
05. Describe how the system grows: logical shards or automatic splitting, and the online resharding steps.
06. Flag cross-shard transactions explicitly and pick 2PC (via distributed SQL) or a saga.

---

## 08. Exercises with answers

### 08.01 Keys moved

**Question:** A cache cluster grows from 8 to 10 nodes. What fraction of keys move with (a) `hash mod N`, (b) consistent hashing with many vnodes?

**Answer:** (a) A key stays only if `h mod 8 == h mod 10`. The pattern repeats every lcm(8, 10) = 40 values, and within one cycle it holds only for h = 0 to 7 (where both sides equal h): 8 of 40 values, so 20% stay and 80% move. (b) The two new nodes take their fair share: 2/10 = 20% of keys move, and only to the new nodes.

### 08.02 Pick the shard key

**Question:** A ride-hailing system stores trips. Hot queries: a rider's trip history, a driver's trip history, and the live state of an ongoing trip by trip ID. Writes: trip state updates every few seconds while active. Choose a shard key.

**Answer:** Shard the trips table by `trip_id` (hash): live updates and reads by trip ID, the hottest path, go to one shard, and load spreads evenly. Serve rider history and driver history from two separate read models (`trips_by_rider` keyed by `(rider_id, start_time)`, `trips_by_driver` keyed by `(driver_id, start_time)`) fed asynchronously by CDC; minutes of lag for history is acceptable. Sharding by `rider_id` would make driver history scatter-gather and vice versa, and both users touch one trip.

### 08.03 Celebrity writes

**Question:** A like counter row per post handles 1,000 writes per second per partition. A post receives 40,000 likes per second. Design it.

**Answer:** Salt the counter: split it into k = 64 sub-counters (`post_id#0..63`), giving about 625 writes per second each, below the limit with headroom. Increments pick a random (or user-hash) sub-key. Reading the total sums 64 sub-keys; cache that total for a second or two, since exact real-time counts are not needed. Alternatively, buffer increments in memory or a stream and flush one aggregated write per second. Apply salting only to posts detected as hot, so normal posts keep single-key reads.

### 08.04 Local or global index

**Question:** An e-commerce orders table is sharded by `customer_id` across 64 shards. Support teams need "find orders by email of the shipping recipient" a few hundred times per day; warehouse staff need "all orders with status READY_TO_SHIP for warehouse 7" constantly. Index each how?

**Answer:** Recipient email: rare queries, so a local index per shard with scatter-gather over 64 shards is acceptable at a few hundred per day. Warehouse status: constant and latency-sensitive, so scatter-gather over 64 shards would load every shard all the time. Build a global, warehouse-partitioned read model (`orders_by_warehouse_status` keyed by `(warehouse_id, status)`) fed by CDC, accepting seconds of lag; or, if lag is unacceptable, maintain it transactionally in a distributed SQL database.

### 08.05 Online resharding

**Question:** A PostgreSQL deployment is sharded by `user_id` into 4 shards with `hash mod 4`, all near capacity. Describe how you move to a larger cluster with minimal downtime, and what you would do differently from the start.

**Answer:** Move to `hash mod 16` (each old shard splits cleanly into 4 new ones, since 16 is a multiple of 4). Provision 16 shards; backfill each from a snapshot of its source shard, filtering rows by the new mapping; stream changes via logical replication until lag is near zero; verify with checksums and shadow reads; move reads over gradually; pause writes per old shard for seconds, drain lag, switch the routing map, resume; keep reverse replication for rollback, then drop moved rows. From the start: use many logical shards (for example 4,096 hash buckets mapped to physical servers through a directory), so growth is just moving buckets to new servers with no remapping of keys.

### 08.06 Cross-shard transfer

**Question:** A wallet service is sharded by `user_id`. User A (shard 3) sends money to user B (shard 9). How do you make it correct?

**Answer:** Options: (01) a saga: debit A on shard 3 in a local transaction that also writes a transfer record and an outbox event; a consumer credits B on shard 9 idempotently (keyed by transfer ID); if the credit is impossible (B closed), run a compensating credit back to A. Money is briefly "in flight", which is acceptable when the ledger records the in-flight state. (02) A distributed SQL database that runs the transfer as one serializable transaction with replicated 2PC. Choose the saga for a self-sharded system; never use plain XA 2PC whose coordinator crash can leave locks held on both shards.

---
