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

# D2. Cache Patterns and Policies

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. Read and write patterns (D2.01)](#01-read-and-write-patterns-d201)
  - [01.01 Cache-aside (lazy loading)](#0101-cache-aside-lazy-loading)
  - [01.02 Read-through](#0102-read-through)
  - [01.03 Write-through](#0103-write-through)
  - [01.04 Write-behind (write-back)](#0104-write-behind-write-back)
  - [01.05 Write-around](#0105-write-around)
  - [01.06 Refresh-ahead](#0106-refresh-ahead)
  - [01.07 Comparison](#0107-comparison)
- [02. Eviction (D2.02)](#02-eviction-d202)
  - [02.01 FIFO](#0201-fifo)
  - [02.02 LRU (least recently used)](#0202-lru-least-recently-used)
  - [02.03 LFU (least frequently used)](#0203-lfu-least-frequently-used)
  - [02.04 TTL-based removal](#0204-ttl-based-removal)
  - [02.05 ARC (adaptive replacement cache)](#0205-arc-adaptive-replacement-cache)
  - [02.06 W-TinyLFU](#0206-w-tinylfu)
  - [02.07 Comparison](#0207-comparison)
- [03. Invalidation strategies (D2.03)](#03-invalidation-strategies-d203)
  - [03.01 TTL only](#0301-ttl-only)
  - [03.02 Explicit delete on write](#0302-explicit-delete-on-write)
  - [03.03 Versioned keys](#0303-versioned-keys)
  - [03.04 Event-driven invalidation](#0304-event-driven-invalidation)
  - [03.05 Fan-out invalidation for derived data](#0305-fan-out-invalidation-for-derived-data)
  - [03.06 Comparison](#0306-comparison)
- [04. Using this in a design interview](#04-using-this-in-a-design-interview)
- [05. Exercises with answers](#05-exercises-with-answers)
  - [05.01 Set or delete](#0501-set-or-delete)
  - [05.02 Pick the write pattern](#0502-pick-the-write-pattern)
  - [05.03 Scan pollution](#0503-scan-pollution)
  - [05.04 Mass invalidation](#0504-mass-invalidation)
  - [05.05 Why W-TinyLFU](#0505-why-w-tinylfu)
  - [05.06 CDC or explicit delete](#0506-cdc-or-explicit-delete)

---

## 00. Terms used throughout

Terms from [D1 section 00](d1-where-to-cache.md#00-terms-used-throughout) (hit, miss, TTL, invalidation, eviction, working set) are used without redefinition.

| Term                      | Meaning                                                                                                                |
| ------------------------- | ---------------------------------------------------------------------------------------------------------------------- |
| Read path                 | The steps that serve a read: check cache, on miss fetch from origin, maybe fill cache                                  |
| Write path                | The steps that apply a write: update origin, and update, delete or skip the cache entry                                |
| Fill (populate)           | Storing a value into the cache after a miss                                                                            |
| Loader                    | The function that fetches a value from the origin on a miss                                                            |
| Durability                | A written value survives crashes; in this doc, it means the value has reached the database                             |
| Write amplification       | Extra writes caused by one logical write (here: writing both cache and database)                                       |
| Eviction policy           | The rule that picks which entry to remove when the cache is full                                                       |
| Admission policy          | The rule that decides whether a new entry is allowed into the cache at all                                             |
| Recency                   | How recently a key was accessed                                                                                        |
| Frequency                 | How often a key was accessed in a recent window                                                                        |
| Scan                      | A one-off pass over many keys (a batch job, a crawler) that touches each key once                                      |
| Scan resistance           | An eviction policy's ability to keep hot keys when a scan floods the cache with one-time keys                          |
| Ghost entry               | Metadata about a recently evicted key, kept without its value, used to learn from mistakes                             |
| Change data capture (CDC) | Reading the database's own change log (MySQL binlog, PostgreSQL WAL) to publish every committed row change as an event |

---

## 01. Read and write patterns (D2.01)

The patterns answer two questions: who talks to the database on a miss (application or cache), and what happens to the cache on a write.

### 01.01 Cache-aside (lazy loading)

The application owns both paths. The cache is a passive key-value store.

- **Read:** get from cache; on miss, read the database, then set the cache with a TTL.
- **Write:** update the database, then **delete** the cache key.

```mermaid
sequenceDiagram
    participant A as Application
    participant C as Cache
    participant DB as Database
    A->>C: GET user:42
    C-->>A: miss
    A->>DB: SELECT user 42
    DB-->>A: row
    A->>C: SET user:42 (TTL 10 min)
    Note over A,DB: write path
    A->>DB: UPDATE user 42
    A->>C: DEL user:42
```

```java
User getUser(long id) {
    String key = "user:" + id;
    User cached = cache.get(key);
    if (cached != null) return cached;
    User fresh = userRepo.findById(id);           // origin
    if (fresh != null) cache.set(key, fresh, Duration.ofMinutes(10));
    return fresh;
}

void updateUser(User u) {
    userRepo.save(u);                             // commit first
    cache.delete("user:" + u.id());               // then invalidate
}
```

Why delete instead of update the cache on write:

- Two concurrent writers can commit to the database in order A, B but reach the cache in order B, A. If they **set** the cache, it ends holding A's value forever (until TTL). If they **delete**, the next read loads B from the database.
- The written object may never be read again; computing and storing it is wasted work.
- The cached value is often derived from several rows (a joined view). Deleting is simpler than recomputing it in the write path.

Strengths: only requested data is cached; a cache outage degrades to "slow" rather than "down"; works with any cache server. Weaknesses: three round trips on a miss; first read after every write is a miss; a narrow race can still leave stale data (analysed in [D3 section 05](d3-cache-failure-modes.md#05-consistency-between-cache-and-database-d305)).

Cache-aside is the default for application data. Say it first in an interview, then explain when you would deviate.

### 01.02 Read-through

The cache itself calls the loader on a miss. The application only ever talks to the cache.

- Same data flow as cache-aside, but the miss logic lives in one place (a cache library or a cache service with a configured loader).
- Libraries such as Caffeine (`LoadingCache`) and Spring's `@Cacheable` give read-through semantics in process. Most distributed caches (plain Redis) do not call your database, so read-through over Redis is implemented in a client library.
- Benefit beyond tidiness: the cache can **coalesce** concurrent misses for the same key into one loader call (D3 stampede protection).

### 01.03 Write-through

Every write goes to the cache, and the cache (or the library) synchronously writes the database before acknowledging.

- **Write path:** write cache and database in the same request; acknowledge after both succeed.
- **Pro:** the cache is always populated with the latest written value; reads after writes hit.
- **Con:** higher write latency (two writes); write amplification; caches data that may never be read (pair it with a TTL); still not atomic across the two stores, so a failure between them needs a retry or a delete.

Use when the data is read soon after being written (user profile after edit, session data).

### 01.04 Write-behind (write-back)

The write is acknowledged once it is in the cache. The cache flushes to the database later, asynchronously, often batched.

- **Pro:** lowest write latency; absorbs write bursts; coalesces many updates to one key into one database write (a counter updated 1,000 times per second becomes one write per second).
- **Con:** data loss window. If the cache node dies before flushing, acknowledged writes are gone. The database lags the cache, so anything reading the database directly (reports, other services) sees old data. Ordering and failure handling of the flush need care.

Use only when losing the last few seconds of writes is acceptable, or when the cache itself is durable and replicated: view counters, likes, analytics, game state checkpoints. Never for payments or orders.

### 01.05 Write-around

Writes go straight to the database and do not touch the cache. The cache is filled only on a later read miss.

- Without a delete, the cache keeps serving the old value until TTL. In practice "write-around" is used either for data that is rarely read back (logs, bulk imports) or combined with a delete, which makes it cache-aside.
- **Pro:** bulk writes do not flood the cache with data nobody reads.

### 01.06 Refresh-ahead

The cache reloads an entry **before** it expires if it was accessed recently, so hot keys never miss.

- Typical rule: when a read finds an entry past a fraction (say 80%) of its TTL, return the current value and trigger an asynchronous reload.
- **Pro:** hot keys keep a near-zero miss latency; no synchronous reload on the request path.
- **Con:** wasted reloads if the prediction is wrong; still bounded staleness (the TTL), not invalidation.
- Caffeine's `refreshAfterWrite` and HTTP's `stale-while-revalidate` are both refresh-ahead.

### 01.07 Comparison

| Pattern       | Who loads on miss    | Write path                                  | Read after write                     | Data-loss risk            | Typical use                            |
| ------------- | -------------------- | ------------------------------------------- | ------------------------------------ | ------------------------- | -------------------------------------- |
| Cache-aside   | Application          | DB, then delete key                         | Miss, then fresh                     | None                      | Default for most entity data           |
| Read-through  | Cache library        | Usually paired with delete or write-through | Same as its write pair               | None                      | Libraries, central loaders, coalescing |
| Write-through | Cache library        | Cache and DB synchronously                  | Hit, fresh                           | None if both succeed      | Read-soon-after-write data             |
| Write-behind  | Cache library        | Cache now, DB later                         | Hit, fresh in cache                  | Unflushed writes on crash | Counters, high-rate soft data          |
| Write-around  | Application          | DB only                                     | Stale until TTL (or miss if deleted) | None                      | Rarely read-back data, bulk loads      |
| Refresh-ahead | Cache, in background | Independent                                 | Bounded by TTL                       | None                      | Hot keys with tolerable staleness      |

Read patterns (cache-aside, read-through, refresh-ahead) and write patterns (delete, write-through, write-behind, write-around) combine. A common production pairing: read-through with coalescing, plus delete-on-write, plus TTL as a safety net.

---

## 02. Eviction (D2.02)

A cache has finite memory. When it is full, the eviction policy picks a victim. The policy's job is to keep the keys most likely to be read next. Expiry (TTL) is a separate mechanism: it removes entries for correctness (staleness), not for space.

### 02.01 FIFO

Evict the oldest inserted entry. A queue; O(1). Ignores access entirely, so a hot key inserted early is evicted as readily as a cold one. Useful only as a baseline and as a building block (CLOCK, the window in W-TinyLFU).

### 02.02 LRU (least recently used)

Evict the entry not accessed for the longest time. Assumes recency predicts reuse, which is true for most interactive workloads.

Classic O(1) implementation: a hash map from key to node, plus a doubly linked list ordered by access. A hit moves the node to the head; eviction removes the tail.

```java
// Java: LinkedHashMap in access order is an LRU in a few lines (not thread-safe).
class Lru<K, V> extends LinkedHashMap<K, V> {
    private final int capacity;
    Lru(int capacity) { super(16, 0.75f, true); this.capacity = capacity; }
    @Override protected boolean removeEldestEntry(Map.Entry<K, V> e) {
        return size() > capacity;
    }
}
```

Weaknesses:

- **Not scan-resistant:** a batch job that reads 10 million keys once each pushes every hot key out.
- **Lock contention:** every hit mutates the list. Production caches avoid this by sampling (Redis) or by buffering access events and replaying them in batches (Caffeine).

**Approximations.** **CLOCK** keeps entries in a circular buffer with one "referenced" bit each; a hand sweeps, clearing set bits and evicting the first entry whose bit is already clear. No list moves on a hit. Operating systems and database buffer pools use CLOCK variants. **Redis approximated LRU** samples a few keys (`maxmemory-samples`, default 5) and evicts the least recently used of the sample. With 10 samples it is very close to true LRU at a fraction of the memory.

### 02.03 LFU (least frequently used)

Evict the entry with the fewest accesses. Better than LRU when popularity is stable (a product catalogue with steady best-sellers) and naturally scan-resistant, since one-time keys have count 1.

Weaknesses:

- **Stale popularity:** yesterday's viral item has a huge count and never leaves. Fix: **aging**, periodically halving all counts or decaying them over time.
- **New-item starvation:** a new hot key starts at count 1 and can be evicted before it builds a count.
- **Cost:** exact counters per key and a priority structure. Practical LFUs use approximate counters. Redis LFU stores an 8-bit logarithmic counter per key with a configurable decay (`lfu-decay-time`).

### 02.04 TTL-based removal

Not an eviction policy in the strict sense, but caches use expiry information when space runs out: Redis `volatile-ttl` evicts keys with the nearest expiry first. TTL also bounds memory for keys that are never read again. Always set a TTL on cached data, even with explicit invalidation; it is the safety net for every bug in the invalidation path.

### 02.05 ARC (adaptive replacement cache)

ARC (Megiddo and Modha, IBM, 2003) balances recency and frequency automatically.

- **T1:** keys seen once recently (recency list).
- **T2:** keys seen at least twice (frequency list).
- **B1, B2:** ghost lists holding only the keys recently evicted from T1 and T2.
- A target size p splits capacity between T1 and T2. A miss that hits ghost list B1 means "we evicted a recency key too early", so p grows toward T1. A hit in B2 shrinks p.

Result: scan-resistant (scans stay in T1 and flush through it) and self-tuning. Used in ZFS. Its use in some products was limited by an IBM patent, which has since expired.

### 02.06 W-TinyLFU

W-TinyLFU (Einziger, Friedman and Manes, 2017) is the policy in Caffeine (Java) and moka (Rust), and the best general-purpose choice for in-process caches today.

Parts:

- **Window cache (about 1% of capacity, LRU):** new entries land here, so a sudden burst of a new key gets a chance.
- **Main cache (about 99%, segmented LRU):** split into a probation segment and a protected segment; a key promoted on a second hit is protected.
- **TinyLFU admission filter:** when the window evicts a candidate, it competes with the main cache's eviction victim. The one with the higher estimated frequency stays.
- **Frequency sketch:** a Count-Min Sketch, a small fixed-size array of counters indexed by several hash functions; the estimate for a key is the minimum of its counters. It uses a few bytes per entry instead of a counter per key ever seen.
- **Aging:** after a fixed number of samples, all counters are halved, so old popularity decays.
- **Doorkeeper:** a Bloom filter (defined in [D3](d3-cache-failure-modes.md#0203-bloom-filters)) in front of the sketch, so one-time keys do not consume counters.

Why it wins: admission, not eviction, is the key insight. Most cache pollution comes from admitting keys that will never be read again. TinyLFU refuses them unless they are more popular than what they would replace. Caffeine's published benchmarks show hit ratios near the theoretical optimum across database, search and web traces.

```mermaid
flowchart LR
    NEW[New key] --> W[Window LRU 1%]
    W -- evicted candidate --> F{TinyLFU: candidate freq greater than victim freq?}
    M[Main SLRU 99%] -- eviction victim --> F
    F -- yes --> M
    F -- no --> DROP[Candidate dropped]
```

### 02.07 Comparison

| Policy    | Signal                           | Hit cost                  | Scan resistant | Adapts to change        | Where you meet it                  |
| --------- | -------------------------------- | ------------------------- | -------------- | ----------------------- | ---------------------------------- |
| FIFO      | Insert order                     | O(1), no update           | No             | No                      | Baselines, building block          |
| LRU       | Recency                          | O(1) with list move       | No             | Fast                    | Most caches, Memcached (segmented) |
| CLOCK     | Recency, approximate             | Set one bit               | No             | Fast                    | OS page cache, buffer pools        |
| LFU       | Frequency                        | O(log n) or O(1) bucketed | Yes            | Slow without aging      | Redis `allkeys-lfu`                |
| TTL       | Expiry time                      | None                      | Not applicable | Not applicable          | Every cache, as safety net         |
| ARC       | Recency plus frequency, adaptive | O(1)                      | Yes            | Yes                     | ZFS, some databases                |
| W-TinyLFU | Frequency admission plus recency | O(1) amortised            | Yes            | Yes (window plus aging) | Caffeine, moka                     |

Defaults to state in an interview: Redis as a cache uses `allkeys-lru` or `allkeys-lfu` (LFU if popularity is stable and scans are common). In-process caches use W-TinyLFU through Caffeine or moka. Do not write your own.

---

## 03. Invalidation strategies (D2.03)

Invalidation decides how quickly the cache learns that the origin changed. The strategy sets the staleness bound you can promise.

### 03.01 TTL only

Do nothing on write; let entries expire. Staleness bound = TTL. Simplest, no coupling between writers and the cache. Right for data where minutes of staleness are acceptable and writes are frequent or come from many systems you do not control.

### 03.02 Explicit delete on write

The writer deletes the key after committing (cache-aside). Staleness bound is roughly the delete latency, apart from the races in D3. Requires every writer to know every cache key the change affects. That is easy for `user:42`, hard for derived keys (the search result page that contains user 42, the team page that lists them).

### 03.03 Versioned keys

Put a version in the key, so old entries are never read again and simply age out.

- **Content version:** `product:42:v17`, where 17 comes from the row's version column. Readers must know the current version, usually from a cheap source (the row itself, or a small version map).
- **Namespace version:** keep a counter per group, e.g. `ns:catalog = 912`, and build keys as `catalog:912:product:42`. Bumping the counter to 913 invalidates the whole group in one write. Old keys become unreachable and are evicted by TTL or LRU.
- **Deploy version:** include the application or schema version in keys so a deploy that changes the serialised format never reads old-format entries.

Trade-off: no delete races and cheap mass invalidation, at the cost of an extra lookup for the version and memory held by orphaned entries until they are evicted.

### 03.04 Event-driven invalidation

Writers do not touch the cache at all. Changes flow as events, and an invalidator service deletes or refreshes keys.

- **Application events:** the service publishes `ProductUpdated(42)` after commit (use a transactional outbox so the event is not lost; see [D3 section 05](d3-cache-failure-modes.md#05-consistency-between-cache-and-database-d305)).
- **CDC:** a connector (for example Debezium) tails the database's change log and publishes every committed row change to a topic (for example Kafka). An invalidator maps row changes to cache keys and deletes them. This catches writes from every path, including migrations, admin scripts and other services that write the same table.

```mermaid
flowchart LR
    APP[Services and scripts] --> DB[(Database)]
    DB -- binlog / WAL --> CDC[CDC connector]
    CDC --> T[Change topic]
    T --> INV[Invalidator]
    INV -- DEL keys --> R[(Redis)]
    INV -- purge surrogate key --> CDN[CDN]
    INV -- broadcast --> L1[L1 caches]
```

Trade-off: one more pipeline to operate, and invalidation lags by the pipeline delay (typically tens to hundreds of milliseconds). In exchange, writers are decoupled and no write path can forget to invalidate.

### 03.05 Fan-out invalidation for derived data

Derived keys (pages, aggregates, search results) are the hard case. Options:

- **Tags:** record which entity IDs each derived entry depends on (`page:team:7` depends on `user:42`, `user:43`). On change, look up the tag and delete all dependent keys. CDN surrogate keys are exactly this.
- **Short TTL for derived data, explicit delete for entities:** accept a short staleness window on aggregates.
- **Recompute on event:** for a few very hot aggregates, rebuild them in the invalidator instead of deleting (avoids a stampede on the next read).

### 03.06 Comparison

| Strategy                  | Staleness bound          | Write-path coupling         | Handles derived keys    | Main risk                       |
| ------------------------- | ------------------------ | --------------------------- | ----------------------- | ------------------------------- |
| TTL only                  | TTL                      | None                        | Yes, by TTL             | Stale for full TTL              |
| Explicit delete           | Milliseconds, plus races | Every writer knows the keys | Poorly                  | A forgotten write path          |
| Versioned keys            | Version lookup freshness | Writer bumps a version      | Yes, via namespace bump | Orphaned memory, extra lookup   |
| Event-driven (app events) | Event pipeline lag       | Writer publishes an event   | Yes, in the invalidator | Lost events without an outbox   |
| Event-driven (CDC)        | CDC lag                  | None                        | Yes, in the invalidator | Pipeline to operate; lag spikes |

Production answer: TTL on everything, plus explicit delete or CDC for entities whose staleness matters, plus namespace versions for bulk invalidation.

---

## 04. Using this in a design interview

01. State the pattern: "cache-aside with delete-on-write and a 10-minute TTL" is a complete, defensible default.
02. Name the eviction policy and why: "Redis with `allkeys-lfu`, because catalogue popularity is stable and nightly jobs would scan an LRU cache."
03. Name the invalidation trigger and the staleness bound it gives.
04. Deviate deliberately: write-through for read-after-write data, write-behind only for data you can lose, refresh-ahead for a few hot keys.
05. Expect the follow-up "what if the delete fails?" and answer with TTL as the safety net plus CDC or retry (D3).

---

## 05. Exercises with answers

### 05.01 Set or delete

**Question:** A teammate changes cache-aside to update the cache with the new value on every write, "to save a miss". Describe a concrete interleaving that leaves the cache wrong, and the fix.

**Answer:** Writer A sets price 10, writer B sets price 12. Database commits A then B (final 12). A's cache SET is delayed by a GC pause; B's SET lands first (12), then A's lands (10). Cache holds 10 while the database holds 12, until TTL. Fix: delete instead of set, so the next reader loads 12 from the database. If set-on-write is required, make it conditional on a version (only overwrite if the new version is higher, using a Lua script or `WATCH`).

### 05.02 Pick the write pattern

**Question:** Choose a write pattern for (a) a video's view counter updated 20,000 times per second, (b) a user's shipping address, (c) a nightly import of 50 million product reviews.

**Answer:**

| Data             | Pattern                                               | Why                                                                                     |
| ---------------- | ----------------------------------------------------- | --------------------------------------------------------------------------------------- |
| View counter     | Write-behind (INCR in Redis, flush every few seconds) | Coalesces 20,000 writes into one per flush; losing a few seconds of views is acceptable |
| Shipping address | Cache-aside with delete-on-write                      | Must be correct at checkout; low write rate; durability first                           |
| Review import    | Write-around                                          | Most reviews are never read soon; filling the cache would evict hot keys                |

### 05.03 Scan pollution

**Question:** Every night at 02:00 a reporting job reads every product once through the same Redis cache configured with `allkeys-lru`. Morning latency is bad until about 09:00. Explain and give two fixes.

**Answer:** The scan touches every product once, making them all "recent", so LRU evicts the real hot set. In the morning the hot keys miss until traffic refills the cache. Fixes: (01) make the job bypass the cache and read a database replica; (02) switch to `allkeys-lfu`, where one-time keys have low counts and are evicted first. A scan-resistant policy (W-TinyLFU, ARC) solves the same problem for in-process caches.

### 05.04 Mass invalidation

**Question:** A pricing rule change affects all 2 million products. How do you invalidate their cached product objects without issuing 2 million deletes?

**Answer:** Use a namespace version. Keys are built as `catalog:{ns}:product:{id}`, with `ns` read from a small key (cached locally for a few seconds). Increment `ns` once; every reader now builds new keys and misses. Old entries are evicted by TTL and LRU. Pair it with stampede protection (D3) because the whole catalogue becomes cold at once; refresh the top 10,000 products right after the bump.

### 05.05 Why W-TinyLFU

**Question:** Explain in three sentences why W-TinyLFU beats LRU on most real traces.

**Answer:** LRU admits every new key and lets one-time keys push out popular ones. W-TinyLFU only admits a key into the main cache if a compact frequency sketch says it is more popular than the entry it would evict, so one-hit wonders are filtered out. A small LRU window lets genuinely new hot keys build frequency, and periodic halving of the counters lets popularity change over time.

### 05.06 CDC or explicit delete

**Question:** Three services and a weekly migration script all write the `orders` table. Order summaries are cached in Redis. Where should invalidation live?

**Answer:** In a CDC-driven invalidator. With explicit deletes, each of the four writers must know every derived key, and any one that forgets (the script is the likely culprit) leaves stale entries until TTL. CDC sees every committed change regardless of writer. Keep a TTL as a safety net for pipeline lag and outages, and monitor the CDC consumer's lag.
