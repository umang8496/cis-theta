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

# D4. Redis Deep Dive

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. Data structures (D4.01)](#01-data-structures-d401)
  - [01.01 Execution model first](#0101-execution-model-first)
  - [01.02 The types](#0102-the-types)
  - [01.03 Internals worth knowing](#0103-internals-worth-knowing)
- [02. Persistence, replication, Sentinel and Cluster (D4.02)](#02-persistence-replication-sentinel-and-cluster-d402)
  - [02.01 Persistence](#0201-persistence)
  - [02.02 Replication](#0202-replication)
  - [02.03 Sentinel (high availability without sharding)](#0203-sentinel-high-availability-without-sharding)
  - [02.04 Cluster (sharding plus failover)](#0204-cluster-sharding-plus-failover)
- [03. Redis as lock, rate limiter, queue, leaderboard and session store (D4.03)](#03-redis-as-lock-rate-limiter-queue-leaderboard-and-session-store-d403)
  - [03.01 Distributed lock](#0301-distributed-lock)
  - [03.02 Rate limiter](#0302-rate-limiter)
  - [03.03 Queue](#0303-queue)
  - [03.04 Leaderboard](#0304-leaderboard)
  - [03.05 Session store](#0305-session-store)
- [04. Licensing note](#04-licensing-note)
- [05. Using this in a design interview](#05-using-this-in-a-design-interview)
- [06. Exercises with answers](#06-exercises-with-answers)
  - [06.01 Pick the structure](#0601-pick-the-structure)
  - [06.02 Durability budget](#0602-durability-budget)
  - [06.03 Cluster multi-key failure](#0603-cluster-multi-key-failure)
  - [06.04 Lock gone wrong](#0604-lock-gone-wrong)
  - [06.05 Fixed window burst](#0605-fixed-window-burst)
  - [06.06 Sentinel or Cluster](#0606-sentinel-or-cluster)

---

## 00. Terms used throughout

| Term              | Meaning                                                                                                                |
| ----------------- | ---------------------------------------------------------------------------------------------------------------------- |
| Redis             | An in-memory data-structure server: keys map to typed values (strings, hashes, sorted sets and more), served over TCP  |
| Valkey            | A fork of Redis 7.2 run by the Linux Foundation under the BSD licence; command-compatible for everything in this doc   |
| Keyspace          | All keys in one Redis database                                                                                         |
| Command           | One operation, e.g. `GET`, `ZADD`; each command runs atomically                                                        |
| Event loop        | A single thread that waits for ready sockets and runs each command to completion, one at a time                        |
| Round trip (RTT)  | Time for a request to reach the server and the reply to come back                                                      |
| Pipelining        | Sending many commands without waiting for each reply, then reading all replies; saves round trips                      |
| Encoding          | The internal memory layout Redis picks for a value; small values use compact encodings                                 |
| fork              | A Unix system call that clones a process; parent and child share memory pages until one of them writes (copy-on-write) |
| fsync             | A system call that forces written file data from the OS page cache to the disk                                         |
| Primary / replica | The node that accepts writes / a node that copies the primary's data and serves reads                                  |
| Failover          | Promoting a replica to primary when the primary fails                                                                  |
| Quorum            | The minimum number of voters that must agree for a decision                                                            |
| Hash slot         | One of 16,384 buckets that Redis Cluster divides the keyspace into                                                     |
| Lua script        | A small program sent to Redis (`EVAL`) that runs atomically on the server                                              |

---

## 01. Data structures (D4.01)

### 01.01 Execution model first

Why Redis is fast, and what that implies for design:

- **All data in memory.** No disk read on the request path.
- **One thread executes commands.** No locks inside the data structures; each command is atomic for free. Since Redis 6, optional I/O threads read and write sockets in parallel, but command execution stays single-threaded.
- **Consequence:** one slow command (`KEYS *`, `SMEMBERS` on a 5-million-member set, `DEL` of a huge key) blocks every client of that shard. Use `SCAN`-family commands to iterate, `UNLINK` to delete large keys, and keep values small.
- **Round trips dominate.** A simple command costs microseconds on the server; the network round trip costs hundreds. Batch with pipelining, multi-key commands (`MGET`) or Lua scripts.

**Atomicity tools:**

| Tool                  | What it gives                                                    | Limit                                                        |
| --------------------- | ---------------------------------------------------------------- | ------------------------------------------------------------ |
| Single command        | Atomic by construction                                           | One operation                                                |
| `MULTI` / `EXEC`      | Queued commands run together, no interleaving                    | No rollback if one fails; no reading results mid-transaction |
| `WATCH` plus `MULTI`  | Optimistic check-and-set: `EXEC` aborts if a watched key changed | Retry loop under contention                                  |
| Lua script / Function | Arbitrary logic run atomically, can read then write              | Blocks the shard while running; keep it short                |

**Expiry:** any key can have a TTL (`EXPIRE`, `SET ... EX`). Redis removes expired keys two ways: lazily, when a client touches an expired key, and actively, by a background cycle that samples keys with TTLs and deletes expired ones. Since Redis 7.4, individual hash fields can have their own TTL (`HEXPIRE`).

**Eviction when memory is full** (`maxmemory-policy`):

| Policy                               | Evicts                                           | Use when                                           |
| ------------------------------------ | ------------------------------------------------ | -------------------------------------------------- |
| `noeviction` (default)               | Nothing; writes fail with an error               | Redis is a datastore, not a cache                  |
| `allkeys-lru`                        | Approximate least recently used among all keys   | General-purpose cache                              |
| `allkeys-lfu`                        | Approximate least frequently used among all keys | Stable popularity, scans present (D2)              |
| `volatile-lru` / `volatile-lfu`      | Same, only among keys with a TTL                 | Mixed: cache keys have TTL, persistent keys do not |
| `volatile-ttl`                       | Keys with the nearest expiry                     | Short-lived data should go first                   |
| `allkeys-random` / `volatile-random` | Random                                           | Uniform access patterns                            |

### 01.02 The types

| Type        | Model                                                     | Key commands                                          | Typical complexity          | Use for                                             |
| ----------- | --------------------------------------------------------- | ----------------------------------------------------- | --------------------------- | --------------------------------------------------- |
| String      | Bytes up to 512 MB; also integers and floats              | `GET`, `SET`, `INCR`, `SETNX`, `MGET`                 | O(1)                        | Cached objects, counters, locks, flags              |
| Hash        | Field to value map under one key                          | `HSET`, `HGET`, `HINCRBY`, `HGETALL`                  | O(1) per field              | Objects with fields, sessions                       |
| List        | Ordered sequence, push and pop at both ends               | `LPUSH`, `RPOP`, `BLMOVE`, `LRANGE`                   | O(1) at ends, O(n) by index | Simple queues, recent-items lists                   |
| Set         | Unordered unique members                                  | `SADD`, `SISMEMBER`, `SINTER`, `SCARD`                | O(1) add and check          | Tags, unique visitors (exact), relations            |
| Sorted set  | Unique members, each with a float score, ordered by score | `ZADD`, `ZINCRBY`, `ZRANGE`, `ZRANK`, `ZRANGEBYSCORE` | O(log n)                    | Leaderboards, priority queues, time-ordered indexes |
| Stream      | Append-only log of entries with time-based IDs            | `XADD`, `XREADGROUP`, `XACK`, `XAUTOCLAIM`            | O(1) append                 | Event logs, work queues with consumer groups        |
| HyperLogLog | Probabilistic distinct counter                            | `PFADD`, `PFCOUNT`, `PFMERGE`                         | O(1)                        | Approximate unique counts                           |
| Bitmap      | Bit operations on a string                                | `SETBIT`, `GETBIT`, `BITCOUNT`, `BITOP`               | O(1) per bit                | Daily active flags per user ID, feature flags       |
| Geo         | Members with longitude and latitude                       | `GEOADD`, `GEOSEARCH`, `GEODIST`                      | O(log n) plus results       | "Nearby" queries                                    |

Redis 8 also ships JSON documents, time series, probabilistic filters (Bloom, cuckoo, Count-Min Sketch, top-k) and vector sets in the core distribution; earlier versions needed separate modules for these.

### 01.03 Internals worth knowing

- **Compact encodings.** Small hashes, lists, sets and sorted sets are stored as a **listpack** (one contiguous byte array) instead of a hash table or tree. This cuts memory several times over. Past a size threshold (for example `hash-max-listpack-entries`, default 128), Redis converts to the full structure. Design hint: many small hashes are cheaper than many top-level string keys.
- **Sorted set** = a **skip list** (a linked list with extra express lanes of pointers, giving O(log n) search and ordered range scans) plus a hash table from member to score for O(1) score lookup.
- **List** = a **quicklist**: a doubly linked list of listpack nodes.
- **Stream** = a radix tree (a compressed prefix tree) of listpacks, keyed by entry ID (`<milliseconds>-<sequence>`).
- **HyperLogLog** uses at most 12 KB per key regardless of cardinality, with a standard error of 0.81%. Counting 100 million unique visitors exactly in a set costs gigabytes; in a HyperLogLog it costs 12 KB.
- **Bitmaps** are plain strings addressed by bit offset; up to 2^32 bits per key. 100 million users' "active today" flags fit in 12.5 MB.
- **Geo** is a sorted set whose score is a 52-bit geohash (an interleaving of latitude and longitude bits, so nearby points tend to have nearby scores).

---

## 02. Persistence, replication, Sentinel and Cluster (D4.02)

### 02.01 Persistence

Redis serves from memory; persistence only matters for restart and recovery.

**RDB (snapshot).** `BGSAVE` forks a child process that writes the whole dataset to a compact binary file, while the parent keeps serving. Thanks to copy-on-write, only pages modified during the save are duplicated. Triggered on a schedule (`save 3600 1 300 100 60 10000`) or manually.

**AOF (append-only file).** Every write command is appended to a log, which is replayed on restart. `appendfsync` sets durability:

| `appendfsync`        | When data reaches disk                  | Loss on power failure    | Cost                                     |
| -------------------- | --------------------------------------- | ------------------------ | ---------------------------------------- |
| `always`             | Every write, before reply               | At most one write        | Much lower throughput; latency per write |
| `everysec` (default) | Once per second, in background          | About 1 second of writes | Small                                    |
| `no`                 | When the OS decides (often around 30 s) | Up to tens of seconds    | Lowest                                   |

The AOF grows forever, so Redis periodically **rewrites** it from the current dataset. Since 7.0 the AOF is multi-part (a base file plus incremental files), and by default the base is written in RDB format (`aof-use-rdb-preamble yes`), so restarts load fast.

| Dimension        | RDB                                            | AOF (`everysec`)                          |
| ---------------- | ---------------------------------------------- | ----------------------------------------- |
| Data loss window | Since last snapshot (minutes)                  | About 1 second                            |
| Restart speed    | Fast (load binary)                             | Slower (replay), fast with RDB preamble   |
| File size        | Compact                                        | Larger                                    |
| Runtime cost     | fork plus copy-on-write spikes on big datasets | Continuous small writes, periodic rewrite |
| Use              | Backups, cache warm restart                    | When Redis holds data you cannot rebuild  |

For a pure cache: RDB (or nothing). For a datastore: AOF `everysec` plus RDB backups. Watch memory headroom: a fork under a heavy write load can briefly need up to twice the dataset's memory.

### 02.02 Replication

- A replica connects to the primary (`REPLICAOF host port`). First sync: the primary sends an RDB snapshot, then streams every subsequent write command.
- Each primary has a **replication ID** and an **offset** (bytes of the write stream). A reconnecting replica asks to continue from its offset (`PSYNC`); if that range is still in the primary's **backlog** buffer, only the gap is sent (partial resync), otherwise a full resync happens.
- **Replication is asynchronous.** The primary replies to the client before replicas have the write. If the primary dies, acknowledged writes that had not reached the promoted replica are lost.
- `WAIT numreplicas timeout` blocks until that many replicas acknowledge prior writes. It narrows the loss window but does not make Redis strongly consistent: a failover can still pick a replica that missed the write.
- `min-replicas-to-write` makes a primary refuse writes if too few replicas are connected, which limits writes lost to a partitioned primary.

### 02.03 Sentinel (high availability without sharding)

Sentinel is a separate process type that watches a primary and its replicas. Run at least three, on separate machines.

01. Each Sentinel pings the primary. If one gets no reply within `down-after-milliseconds`, it marks it **subjectively down**.
02. When a configured **quorum** of Sentinels agree, the primary is **objectively down**.
03. The Sentinels elect a leader among themselves (a majority of all Sentinels must vote), and the leader promotes the best replica (lowest priority setting, most data) and reconfigures the others to follow it.
04. Clients do not hard-code the primary address; they ask Sentinel for the current primary and reconnect after failover.

```mermaid
flowchart LR
    S1[Sentinel 1] -.monitor.-> P[(Primary)]
    S2[Sentinel 2] -.monitor.-> P
    S3[Sentinel 3] -.monitor.-> P
    P --> R1[(Replica 1)]
    P --> R2[(Replica 2)]
    APP[Client] -- "which is primary?" --> S1
    APP --> P
```

Sentinel gives failover for one dataset that fits on one primary. All writes still go to one node.

### 02.04 Cluster (sharding plus failover)

Redis Cluster partitions data across several primaries, each with replicas.

- **Hash slots:** the keyspace is split into 16,384 slots. slot = CRC16(key) mod 16384. Each primary owns a range of slots.
- **Hash tags:** if a key contains `{...}`, only the part inside braces is hashed. `cart:{user42}` and `orders:{user42}` land in the same slot, so multi-key commands, transactions and Lua scripts across them work. Multi-key operations on keys in different slots are rejected.
- **Redirects:** a client sending a command to the wrong node gets `MOVED <slot> <host:port>` and updates its slot map. During resharding (moving a slot between nodes), it may get `ASK`, meaning "try that node for this one request". Smart clients cache the slot map so almost every request goes straight to the right node.
- **Cluster bus:** nodes talk to each other on a second port (data port + 10,000) with a gossip protocol, exchanging health and slot ownership.
- **Failover:** when a majority of primaries agree a primary is down, one of its replicas is promoted. No Sentinel is needed.
- **Consistency:** still asynchronous replication, so acknowledged writes can be lost on failover. A primary isolated in a minority partition stops accepting writes after `cluster-node-timeout`; writes it accepted before that are lost.

```mermaid
flowchart TB
    C[Smart client with slot map]
    C --> A[(Primary A, slots 0 to 5460)]
    C --> B[(Primary B, slots 5461 to 10922)]
    C --> D[(Primary C, slots 10923 to 16383)]
    A --> A1[(Replica A1)]
    B --> B1[(Replica B1)]
    D --> D1[(Replica C1)]
```

| Dimension            | Single node       | Primary plus replicas with Sentinel | Cluster                        |
| -------------------- | ----------------- | ----------------------------------- | ------------------------------ |
| Capacity             | One machine's RAM | One machine's RAM                   | Sum of primaries               |
| Write throughput     | One node          | One node                            | Scales with primaries          |
| Automatic failover   | No                | Yes                                 | Yes                            |
| Multi-key operations | All               | All                                 | Same slot only (use hash tags) |
| Client complexity    | Low               | Sentinel-aware client               | Cluster-aware client           |

Pick Sentinel when the data fits on one node and you need availability; Cluster when memory or write throughput exceed one node. Managed services (ElastiCache, MemoryDB, Memorystore, Azure Cache for Redis) offer both modes.

---

## 03. Redis as lock, rate limiter, queue, leaderboard and session store (D4.03)

### 03.01 Distributed lock

A **distributed lock** gives mutual exclusion across processes on different machines. Two uses, with different requirements:

- **Efficiency lock:** avoid doing the same work twice (stampede rebuild, a cron job). A rare double execution is acceptable.
- **Correctness lock:** two holders at once corrupt data. A double execution is not acceptable.

Single-instance lock, correct for efficiency:

```text
SET lock:report:2026-12 <random-token> NX PX 30000     # acquire: only if absent, 30 s lease
```

```lua
-- release: delete only if we still own it
if redis.call("GET", KEYS[1]) == ARGV[1] then
    return redis.call("DEL", KEYS[1])
else
    return 0
end
```

Why each part:

- `NX` makes acquisition atomic; only one client can create the key.
- `PX` (a lease) frees the lock if the holder crashes.
- The random token plus compare-and-delete stops a client whose lease expired from deleting the lock that a new holder now owns.

**Redlock** extends this to five independent Redis primaries: acquire on a majority within a time less than the lease. It survives the loss of a Redis node. Martin Kleppmann's critique ("How to do distributed locking", 2016) applies to every lease-based lock, Redlock included: a holder can pause (GC, page fault, network delay) past its lease, another client acquires the lock, and the first one wakes up and writes anyway. Redlock also depends on bounded clock drift.

Fix for correctness locks: **fencing tokens.** Each acquisition gets a number that only ever increases (from `INCR` or the consensus store). The protected resource remembers the highest token it has seen and rejects writes with a lower one. For locks that must be correct, prefer a consensus system with fencing support (etcd, ZooKeeper; Part E) or a database row lock.

### 03.02 Rate limiter

**Rate limiting** caps how many requests a client may make per time window.

| Algorithm              | Redis implementation                                                                        | Accuracy                            | Memory per client               |
| ---------------------- | ------------------------------------------------------------------------------------------- | ----------------------------------- | ------------------------------- |
| Fixed window           | `INCR rl:{client}:{minute}` then `EXPIRE` 60 on first hit; reject above limit               | Up to 2x burst at window boundaries | One counter                     |
| Sliding log            | Sorted set of request timestamps: `ZREMRANGEBYSCORE` older than window, `ZCARD`, `ZADD now` | Exact                               | One entry per request in window |
| Sliding window counter | Two fixed-window counters, weighted by overlap                                              | Close approximation                 | Two counters                    |
| Token bucket           | Hash with `tokens` and `last_refill`, updated in a Lua script                               | Exact, allows controlled bursts     | Two fields                      |

Token bucket in one atomic Lua script (refill based on elapsed time, then try to take one token):

```lua
-- KEYS[1] = bucket key; ARGV = capacity, refill_per_sec, now_ms
local cap, rate, now = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3])
local b = redis.call("HMGET", KEYS[1], "tokens", "ts")
local tokens = tonumber(b[1]) or cap
local ts = tonumber(b[2]) or now
tokens = math.min(cap, tokens + (now - ts) / 1000 * rate)
local allowed = 0
if tokens >= 1 then tokens = tokens - 1; allowed = 1 end
redis.call("HSET", KEYS[1], "tokens", tokens, "ts", now)
redis.call("PEXPIRE", KEYS[1], math.ceil(cap / rate * 1000))
return allowed
```

Pass the time from the application (or use `redis.call("TIME")`) and keep one bucket per client key. The script must be atomic; a read-then-write from the client would let two concurrent requests both take the last token.

### 03.03 Queue

| Approach                   | Commands                                                                                                             | Delivery guarantee                                                | Limits                           |
| -------------------------- | -------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------- | -------------------------------- |
| List, simple               | `LPUSH` producer, `BRPOP` consumer (blocking pop)                                                                    | At most once: a consumer that crashes after popping loses the job | No acknowledgement, no replay    |
| List, reliable             | `BLMOVE jobs processing` moves the job atomically; `LREM` from `processing` when done; a janitor requeues stale jobs | At least once                                                     | Janitor logic is yours           |
| Stream with consumer group | `XADD`, `XREADGROUP`, `XACK`, `XAUTOCLAIM`                                                                           | At least once, tracked per consumer                               | Memory-bound; trim with `MAXLEN` |

Streams terms: a **consumer group** shares a stream among workers, each entry delivered to one consumer in the group. Delivered but unacknowledged entries sit in the **pending entries list (PEL)**. `XACK` removes them; `XAUTOCLAIM` lets a healthy consumer take over entries pending too long on a dead one.

Redis streams vs Kafka: Redis is simpler and lower latency, but its log is bounded by memory and protected by asynchronous replication. Use Redis for job queues and short-lived event streams; use Kafka (Part F) for durable, high-volume logs that many consumers replay.

### 03.04 Leaderboard

Sorted sets are built for this:

```text
ZINCRBY lb:game7:2026-12 50 player:91           # add 50 points
ZRANGE  lb:game7:2026-12 0 9 REV WITHSCORES     # top 10
ZREVRANK lb:game7:2026-12 player:91             # my rank (0-based)
ZSCORE  lb:game7:2026-12 player:91              # my score
ZRANGE  lb:game7:2026-12 <rank-5> <rank+5> REV  # players around me
```

All are O(log n). Design points:

- **Ties:** equal scores are ordered by member name, which is rarely what the product wants. To rank earlier achievers first, encode the score as points x 10^k plus a time-derived fraction. Scores are 64-bit floats, exact only up to 2^53, so keep the combined value within that range.
- **Periods:** one key per period (`:2026-12`) with a TTL; weekly or all-time boards are separate keys or built with `ZUNIONSTORE`.
- **Size:** a sorted set with 100 million members uses several GB. For huge games, keep top-N exactly in Redis and compute approximate ranks for the long tail from score buckets.

### 03.05 Session store

A **session** is server-side state for a logged-in user, found by a random session ID sent in a cookie.

- Store as a hash: `HSET session:{id} user_id 42 roles admin csrf <token>`. Fields can be read and updated individually.
- **Sliding expiry:** `EXPIRE session:{id} 1800` on each request keeps active users logged in; idle ones expire after 30 minutes. Enforce an absolute maximum lifetime too (store `created_at` and check it).
- **Logout:** `DEL` the key; this is the advantage over stateless tokens, which cannot be revoked before they expire.
- **Durability:** losing sessions logs users out; acceptable for most apps with replicas plus RDB, not acceptable if a session holds unsaved work (keep that in a database).
- Spring Session (`spring-session-data-redis`) and similar libraries implement this pattern; they make the application tier stateless (A2 section 05).

---

## 04. Licensing note

Redis changed licence in 2024 (version 7.4) from BSD to a source-available dual licence (RSALv2 and SSPLv1). In response, the Linux Foundation forked Redis 7.2 as **Valkey** under BSD, and several cloud providers moved their managed offerings to it. Redis 8 (2025) added AGPLv3 as a third option, making it open source again. For design interviews the commands and architecture in this doc apply to both; for real projects, check which licence your legal team accepts and which engine your managed provider runs.

---

## 05. Using this in a design interview

01. Name the data structure, not just "Redis": "a sorted set per leaderboard period", "a stream with a consumer group".
02. State the durability you get: "async replication, so we may lose about a second of writes on failover; that is fine for a cache and a leaderboard, not for payments."
03. State the topology and why: Sentinel if it fits on one node, Cluster if not; hash tags for keys that must be co-located.
04. For locks, say whether it is an efficiency or correctness lock, and bring up fencing tokens for the latter.
05. Mention the single-thread caveat: no `KEYS`, no huge values, Lua scripts short.

---

## 06. Exercises with answers

### 06.01 Pick the structure

**Question:** Pick a Redis type for each: (a) count unique visitors per page per day for 10,000 pages, (b) show the 20 most recent orders per user, (c) find drivers within 2 km, (d) track which of 50 million users logged in today.

**Answer:**

| Need                             | Type                                          | Why                                                                          |
| -------------------------------- | --------------------------------------------- | ---------------------------------------------------------------------------- |
| Unique visitors per page per day | HyperLogLog per page per day                  | 12 KB each, 120 MB for 10,000 pages; 0.81% error is acceptable for analytics |
| 20 most recent orders            | List with `LPUSH` plus `LTRIM 0 19`           | O(1) push, bounded size                                                      |
| Drivers within 2 km              | Geo (`GEOADD`, `GEOSEARCH ... BYRADIUS 2 km`) | Built-in radius search on a sorted set                                       |
| Logged in today                  | Bitmap keyed by day, bit offset = user ID     | 50 million bits is about 6 MB; `BITCOUNT` gives daily actives                |

### 06.02 Durability budget

**Question:** A team stores shopping carts only in Redis with AOF `everysec`, a primary and two replicas under Sentinel. What can be lost, and when?

**Answer:** Two windows. Power loss on the primary: about 1 second of writes not yet fsynced. Failover: writes the primary acknowledged but had not yet streamed to the promoted replica, typically milliseconds to a second, more if the replica was lagging. Carts tolerate this if the product accepts that a just-added item may vanish rarely. If not, persist carts in a database and use Redis as a cache in front, or use `WAIT 1` on cart writes to require one replica acknowledgement (narrows but does not close the gap).

### 06.03 Cluster multi-key failure

**Question:** After moving to Redis Cluster, a Lua script that updates `cart:42` and `inventory:sku9` fails with `CROSSSLOT`. Why, and what are the options?

**Answer:** The keys hash to different slots, possibly on different primaries, and Cluster only runs multi-key operations within one slot. Options: co-locate with hash tags when the keys share a natural owner (`cart:{42}`, `cart-meta:{42}`); here the cart and inventory have different owners, so tagging them together would put all inventory in one slot. Better: split the operation into two steps with idempotent compensation, or move the inventory reservation to the database, which is the system of record for stock.

### 06.04 Lock gone wrong

**Question:** Two workers both processed the same payout. The code used `SET lock NX PX 10000`, did the payout, then `DEL lock`. Logs show worker A took 14 seconds due to a GC pause. Explain both bugs and fix them.

**Answer:** Bug 01: A's lease expired at 10 s, B acquired the lock and started the payout, so two holders existed. Bug 02: when A finished it ran a plain `DEL`, deleting B's lock and allowing a third worker in. Fixes: release with the token compare-and-delete script; and because a payout is a correctness lock, make the payout itself safe: an idempotency key on the payout (unique constraint in the payments database) so the second execution is a no-op, or a fencing token checked by the payout store. The lock then only prevents wasted work.

### 06.05 Fixed window burst

**Question:** A limit of 100 requests per minute uses a fixed-window counter. Show how a client sends 200 requests in about 2 seconds without being rejected, and pick a better algorithm.

**Answer:** Send 100 requests at 12:00:59 (window 12:00, count reaches 100) and 100 more at 12:01:00 (new window 12:01, count starts at 0). That is 200 requests in about one second across the boundary. Use a token bucket (capacity 100, refill 100 per minute) or a sliding window counter. Token bucket is the usual pick: two fields per client, one atomic Lua call, and an explicit burst size.

### 06.06 Sentinel or Cluster

**Question:** The dataset is 40 GB and growing 2 GB per month; peak is 80,000 writes per second. Sentinel or Cluster?

**Answer:** Cluster. 40 GB fits on one large node today, but at 2 GB per month it reaches 64 GB within a year, and RDB or AOF rewrites need fork headroom, so a single node becomes awkward. 80,000 writes per second is near what one primary handles comfortably, with no room for growth. Start with three or more primaries with one replica each, and design keys with hash tags now, because retrofitting them after launch means migrating data.
