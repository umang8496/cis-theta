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

# D3. Cache Failure Modes

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. Cache stampede (thundering herd) (D3.01)](#01-cache-stampede-thundering-herd-d301)
  - [01.01 Mechanism](#0101-mechanism)
  - [01.02 Fix 01: request coalescing (in process)](#0102-fix-01-request-coalescing-in-process)
  - [01.03 Fix 02: distributed lock on rebuild](#0103-fix-02-distributed-lock-on-rebuild)
  - [01.04 Fix 03: serve stale while revalidating](#0104-fix-03-serve-stale-while-revalidating)
  - [01.05 Fix 04: probabilistic early expiration (XFetch)](#0105-fix-04-probabilistic-early-expiration-xfetch)
  - [01.06 Comparison](#0106-comparison)
- [02. Cache penetration (missing keys) (D3.02)](#02-cache-penetration-missing-keys-d302)
  - [02.01 Mechanism](#0201-mechanism)
  - [02.02 Fix 01: negative caching](#0202-fix-01-negative-caching)
  - [02.03 Bloom filters](#0203-bloom-filters)
  - [02.04 Other defences](#0204-other-defences)
- [03. Cache avalanche (mass expiry) (D3.03)](#03-cache-avalanche-mass-expiry-d303)
  - [03.01 Mechanism](#0301-mechanism)
  - [03.02 Fixes for synchronised expiry](#0302-fixes-for-synchronised-expiry)
  - [03.03 Fixes for cache loss](#0303-fixes-for-cache-loss)
- [04. Hot keys (D3.04)](#04-hot-keys-d304)
  - [04.01 Mechanism](#0401-mechanism)
  - [04.02 Detecting hot keys](#0402-detecting-hot-keys)
  - [04.03 Fixes](#0403-fixes)
  - [04.04 Big keys](#0404-big-keys)
- [05. Consistency between cache and database (D3.05)](#05-consistency-between-cache-and-database-d305)
  - [05.01 The dual-write problem](#0501-the-dual-write-problem)
  - [05.02 The cache-aside read race](#0502-the-cache-aside-read-race)
  - [05.03 Fixes, from cheapest to strongest](#0503-fixes-from-cheapest-to-strongest)
  - [05.04 What you can actually promise](#0504-what-you-can-actually-promise)
- [06. Using this in a design interview](#06-using-this-in-a-design-interview)
- [07. Exercises with answers](#07-exercises-with-answers)
  - [07.01 Size a stampede](#0701-size-a-stampede)
  - [07.02 Bloom filter sizing](#0702-bloom-filter-sizing)
  - [07.03 Avalanche after a deploy](#0703-avalanche-after-a-deploy)
  - [07.04 Flash-sale hot key](#0704-flash-sale-hot-key)
  - [07.05 Stale profile after edit](#0705-stale-profile-after-edit)
  - [07.06 Should the balance be cached](#0706-should-the-balance-be-cached)

---

## 00. Terms used throughout

Terms from D1 and D2 (hit ratio, TTL, cache-aside, loader, CDC) are used without redefinition.

| Term               | Meaning                                                                                                                           |
| ------------------ | --------------------------------------------------------------------------------------------------------------------------------- |
| Origin overload    | The database or backend receives more load than its capacity because the cache stopped absorbing it                               |
| Recompute time     | How long the loader takes to rebuild one cache entry from the origin                                                              |
| Concurrent misses  | Requests that miss the same key while its value is still being rebuilt                                                            |
| Request coalescing | Merging concurrent requests for the same key so only one loader call runs; the others wait for its result                         |
| Single-flight      | Another name for request coalescing, from Go's `singleflight` package                                                             |
| Lock (mutex)       | A flag only one holder can own at a time; here it marks "someone is already rebuilding this key"                                  |
| Negative caching   | Caching the fact that a key does not exist                                                                                        |
| Bloom filter       | A compact probabilistic set that answers "definitely not present" or "possibly present"                                           |
| False positive     | A Bloom filter says "possibly present" for a key that was never added                                                             |
| Jitter             | A random amount added to a value (here a TTL) to spread events out in time                                                        |
| Hot key            | One key that receives a disproportionate share of all requests                                                                    |
| Big key            | One key whose value is very large (megabytes) or holds very many elements                                                         |
| Shard              | One server (or primary with replicas) that owns a subset of keys in a partitioned cache                                           |
| Dual write         | Writing two separate systems (database and cache, or database and queue) as two independent operations with no shared transaction |
| Load shedding      | Rejecting some requests on purpose so the rest succeed                                                                            |
| Circuit breaker    | A wrapper that stops calling a failing dependency for a while after errors cross a threshold                                      |

The five failure modes, in one line each:

| Failure mode  | What happens                                                              |
| ------------- | ------------------------------------------------------------------------- |
| Stampede      | One hot key expires; many requests rebuild it at once                     |
| Penetration   | Requests for keys that do not exist always miss and always hit the origin |
| Avalanche     | Many keys expire at the same moment, or the whole cache goes down         |
| Hot key       | One key's traffic exceeds what one cache shard can serve                  |
| Inconsistency | The cache and the database disagree for longer than the staleness bound   |

---

## 01. Cache stampede (thundering herd) (D3.01)

### 01.01 Mechanism

A hot key expires (or is deleted). Every request that arrives during the recompute time misses, and each one runs the loader.

Concurrent loader calls = request rate for the key x recompute time.

Example: a home-page feed key read 5,000 times per second, rebuilt by a 200 ms query. On expiry, about 5,000 x 0.2 = 1,000 identical queries hit the database at once. The extra load makes the query slower, so the recompute time grows, so more requests pile up. That feedback loop is what turns a stampede into an outage.

### 01.02 Fix 01: request coalescing (in process)

Only the first miss in a process runs the loader; later misses for the same key wait on the same future.

```java
private final ConcurrentHashMap<String, CompletableFuture<Feed>> inFlight = new ConcurrentHashMap<>();

CompletableFuture<Feed> load(String key) {
    return inFlight.computeIfAbsent(key, k ->
        CompletableFuture.supplyAsync(() -> {
            Feed f = db.buildFeed(k);
            cache.set(k, f, Duration.ofMinutes(5));
            return f;
        }, loaderPool)
        .whenComplete((v, e) -> inFlight.remove(k)));
}
```

Caffeine's `LoadingCache` does this for you. Limit: it coalesces per process. With 200 application instances, the database still sees up to 200 concurrent loads; a big improvement over 1,000 or more, but not one.

### 01.03 Fix 02: distributed lock on rebuild

Coalesce across instances with a short lock in the cache itself:

01. On miss, try `SET lock:feed:home <random-token> NX PX 5000` (set only if absent, expire in 5 s).
02. The winner rebuilds, writes the value, and deletes the lock (only if the token still matches; see [D4](d4-redis-deep-dive.md#0301-distributed-lock)).
03. Losers either wait briefly and re-read the cache, or serve a stale copy if one exists.

The lock expiry protects against a winner that crashes. Cost: an extra round trip on misses, and losers add latency while waiting.

### 01.04 Fix 03: serve stale while revalidating

Store the value with two times: a soft expiry and a hard expiry. After the soft expiry, the first reader triggers one background rebuild (guarded by the lock) and everyone keeps getting the old value until the new one lands. Nobody waits and the database sees one query. The cost is bounded extra staleness. This is the same idea as HTTP `stale-while-revalidate` and refresh-ahead (D2 section 01.06).

### 01.05 Fix 04: probabilistic early expiration (XFetch)

Each reader independently decides, with growing probability as expiry approaches, to recompute early. No locks, no coordination. From Vattani, Chierichetti and Lowenstein, "Optimal Probabilistic Cache Stampede Prevention" (VLDB 2015):

recompute early if: now - delta x beta x ln(rand()) >= expiry

- delta: the last measured recompute time (store it with the value).
- beta: a tuning knob, 1.0 by default; above 1 recomputes earlier.
- rand(): uniform in (0, 1], so ln(rand()) is negative and the term pushes "now" forward by a random amount scaled by delta.

```java
boolean shouldRecomputeEarly(Entry e, double beta) {
    double gap = -e.deltaMillis() * beta * Math.log(ThreadLocalRandom.current().nextDouble());
    return System.currentTimeMillis() + gap >= e.expiryMillis();
}
```

Expensive values (large delta) start refreshing earlier. Under high traffic, one request almost always refreshes shortly before expiry, so the key never actually expires.

### 01.06 Comparison

| Fix                                  | Database loads per expiry | Added latency               | Extra staleness                    | Complexity                     |
| ------------------------------------ | ------------------------- | --------------------------- | ---------------------------------- | ------------------------------ |
| Coalescing (in process)              | One per instance          | Waiters wait recompute time | None                               | Low (library)                  |
| Distributed lock                     | About one                 | Losers wait or poll         | None, or stale if served           | Medium                         |
| Serve stale while revalidating       | One                       | None                        | Up to recompute time past soft TTL | Medium                         |
| Probabilistic early expiry           | About one, before expiry  | None                        | Slightly shorter effective TTL     | Low                            |
| Never-expire plus background refresh | Scheduled                 | None                        | Refresh interval                   | Low, for a known small hot set |

Combine: coalescing everywhere (cheap), plus stale-while-revalidate or XFetch for the known hot keys.

---

## 02. Cache penetration (missing keys) (D3.02)

### 02.01 Mechanism

Cache-aside only caches values that exist. A request for a key the database does not have (`user:-1`, a random product ID from a scraper, a deleted item) misses the cache, misses the database, and caches nothing. Every repeat goes to the database. An attacker sending random IDs bypasses the cache entirely and turns it into a 0% hit ratio for that traffic.

### 02.02 Fix 01: negative caching

Cache a sentinel meaning "not found" with a short TTL:

- Store a marker such as an empty value or `{"_nf":true}` under `user:-1` for 30 to 300 seconds.
- Use a short TTL because the key may be created later (a user signs up with that ID). Or delete the negative entry on create, like any other write.
- Cost: memory for absent keys. A scanner sending 10 million unique random IDs fills the cache with markers and evicts real data, so negative caching alone does not stop a random-key attack.

### 02.03 Bloom filters

A Bloom filter is a bit array of m bits plus k hash functions.

- **Add a key:** compute its k hashes and set those k bits to 1.
- **Query a key:** if any of its k bits is 0, the key was **definitely never added**. If all are 1, it was **possibly** added.
- No false negatives, tunable false positives, no stored keys. Standard filters cannot delete (clearing a bit may remove other keys); counting Bloom filters or cuckoo filters support deletes.

Sizing, for n keys and target false-positive rate p:

m = -n x ln(p) / (ln 2)^2 bits, and k = (m / n) x ln 2 hash functions

| Keys (n)    | False-positive rate (p) | Bits per key | Memory | Hash functions (k) |
| ----------- | ----------------------- | ------------ | ------ | ------------------ |
| 10 million  | 1%                      | 9.6          | 12 MB  | 7                  |
| 100 million | 1%                      | 9.6          | 120 MB | 7                  |
| 100 million | 0.1%                    | 14.4         | 180 MB | 10                 |

Use against penetration: load all valid IDs into a filter (in process, or in Redis with the Bloom filter type that Redis 8 includes). Before reading the cache, check the filter; "definitely not present" returns 404 at once. False positives fall through to the normal path, so 1% of bogus requests still reach the database. New IDs must be added to the filter at create time, and the filter rebuilt periodically to drop deleted IDs.

### 02.04 Other defences

- **Validate input:** reject IDs that are malformed or out of range before any lookup.
- **Rate-limit per client:** a scraper sending thousands of 404-producing requests is abuse; throttle it.
- **Unguessable IDs:** random 128-bit IDs make enumeration pointless (but cost index locality; see the unique ID playbook in section 05).

---

## 03. Cache avalanche (mass expiry) (D3.03)

### 03.01 Mechanism

Two causes, same effect: a large fraction of keys miss at the same moment and the origin is flooded.

- **Synchronised expiry:** a batch job warmed 2 million keys at 06:00 with TTL 1 hour. At 07:00 they all expire together.
- **Cache loss:** the cache cluster (or a big shard) restarts, fails over to an empty replica, or is flushed by mistake. The hit ratio drops from 99% to near 0.

From [D1 section 01.02](d1-where-to-cache.md#0102-load-shedding-is-the-real-win): origin load = (1 - h) x request rate. Losing the cache multiplies database load by about 100x at h = 0.99. No database is sized for that, so it falls over and the outage outlives the cache failure.

### 03.02 Fixes for synchronised expiry

- **Jittered TTL:** TTL = base + random(0, 10 to 20% of base). A 1-hour TTL with 0 to 10 minutes of jitter spreads 2 million expiries over 10 minutes (about 3,300 per second instead of 2 million in one second).
- **Stampede fixes per key** (section 01) still apply.
- **Do not warm everything at once;** stagger warm-up batches.

### 03.03 Fixes for cache loss

- **High availability for the cache:** replicas with automatic failover (Redis Sentinel or Cluster; see D4), spread across availability zones.
- **Persistence for warm restarts:** Redis RDB or AOF lets a restarted node come back warm instead of empty.
- **Two-tier caching:** an L1 in-process cache (D1 section 04.04) keeps the hottest keys served while L2 is down.
- **Protect the origin:** a circuit breaker around the cache so a slow cache fails fast; concurrency limits and load shedding in front of the database so it serves some traffic well rather than all traffic badly.
- **Gradual traffic ramp:** after a cache restart, admit traffic in steps or pre-warm the hot set from a key list or access log before opening the gates.
- **Capacity plan for it:** know the hit ratio below which the database fails, and alert well above it.

---

## 04. Hot keys (D3.04)

### 04.01 Mechanism

A partitioned cache sends each key to one shard. If one key (a celebrity's profile, a flash-sale item, a global config) receives most traffic, that shard saturates while the others idle. Adding shards does not help: the key still lives on one.

Rough numbers: a single Redis shard serves on the order of 100,000 simple operations per second per core, and its network card has a limit too. A 50 KB value read 20,000 times per second is 1 GB/s, about 8 Gbit/s, which saturates a 10 Gbit network link before the CPU.

### 04.02 Detecting hot keys

- **Cache side:** with an LFU eviction policy, `redis-cli --hotkeys` scans for keys with high access counters. Cloud providers expose per-shard CPU and network metrics; one shard far above the rest means a hot key or a big key.
- **Client side:** sample key accesses in the application and count with a heavy-hitters algorithm (a Count-Min Sketch with top-k), then report.
- **Predict:** product launches, sales and live events are known in advance.

### 04.03 Fixes

| Fix                                   | How it works                                                                                                        | Cost                                                    |
| ------------------------------------- | ------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------- |
| Local L1 cache                        | Each app instance caches the hot key for 1 to 5 s; cache traffic drops by roughly the requests per instance per TTL | Staleness up to L1 TTL; coherence across instances (D1) |
| Read replicas                         | Send reads for the key to replicas of its shard                                                                     | Replica lag; only scales reads                          |
| Key splitting (replication by suffix) | Store copies as `item:9:0` to `item:9:N-1` on different shards; readers pick a random suffix                        | N copies to write and invalidate                        |
| Shrink the value                      | Cache only the fields the hot path needs; compress                                                                  | Code changes                                            |
| Counter sharding (hot write key)      | Split a counter into N sub-counters, each incremented randomly; sum on read                                         | Reads cost N fetches (or cache the sum)                 |

For read-hot keys, local L1 with a short TTL is the first answer: it removes almost all network traffic for the key and needs no change to the cache cluster. Key splitting is for when even per-instance misses overload one shard. For write-hot keys (likes, stock counters), split the key or batch writes with write-behind.

### 04.04 Big keys

Related problem: one key with a 10 MB value or a hash with 5 million fields. Reading or deleting it blocks a single-threaded Redis shard for milliseconds and creates network spikes. Fixes: split into smaller keys, paginate large collections, delete with `UNLINK` (non-blocking, frees memory in the background) rather than `DEL`.

---

## 05. Consistency between cache and database (D3.05)

### 05.01 The dual-write problem

Any design that writes the database and the cache as two separate steps is a dual write. There is no transaction spanning both, so a crash, timeout or network error between the two steps leaves them disagreeing:

- Database updated, cache delete fails: the cache serves the old value until TTL.
- Cache updated first, database write fails: the cache serves a value that never existed in the database.

Rule: the database is the source of truth, always write it first, and make the cache step an invalidation (delete), never the only copy of a write.

### 05.02 The cache-aside read race

Even with "commit, then delete", one interleaving leaves stale data:

```mermaid
sequenceDiagram
    participant R as Reader
    participant C as Cache
    participant DB as Database
    participant W as Writer
    R->>C: GET k
    C-->>R: miss
    R->>DB: SELECT k
    DB-->>R: v1 (old)
    W->>DB: UPDATE k = v2, commit
    W->>C: DEL k
    R->>C: SET k = v1
    Note over C: stale v1 until TTL
```

The reader's SET arrives after the writer's DEL. It requires the reader's database read plus SET to span the writer's whole update plus delete, so it is rare, but at high traffic rare means daily.

### 05.03 Fixes, from cheapest to strongest

| Fix                       | Mechanism                                                                                                                 | What it closes                                               | Cost                                                               |
| ------------------------- | ------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------ | ------------------------------------------------------------------ |
| TTL as safety net         | Every entry expires                                                                                                       | Bounds any staleness to TTL                                  | Stale for up to TTL                                                |
| Retry failed deletes      | Put failed deletes on a retry queue                                                                                       | Failed-delete case                                           | A queue and a worker                                               |
| Delayed double delete     | Delete after commit, then delete again after a delay (e.g. 500 ms)                                                        | Most read races                                              | Guessing the delay; extra deletes                                  |
| Leases                    | On miss the cache issues a lease token; a DEL invalidates outstanding tokens; a SET with an invalidated token is rejected | The read race                                                | Needs cache support (Facebook's memcache did this) or a Lua script |
| Versioned conditional set | Store a version with the value; a SET only succeeds if its version is higher than the stored one                          | Read race and reordered sets                                 | Version column in the database; Lua script                         |
| CDC invalidation          | Deletes driven by the database's committed change log                                                                     | Forgotten write paths, failed deletes (retried from the log) | A CDC pipeline; invalidation lag                                   |
| Transactional outbox      | Write an invalidation event row in the same database transaction; a relay publishes it                                    | Lost invalidations when the app crashes after commit         | A table and a relay process                                        |

Leases come from "Scaling Memcache at Facebook" (NSDI 2013). They also solve stampedes: only the lease holder may fill the key; other readers wait briefly or take a stale value.

### 05.04 What you can actually promise

- **Eventual consistency with a bound:** "a read reflects a write within TTL, typically within milliseconds." Achievable with delete-on-write, retries and TTL.
- **Read-your-writes for the writer:** after a user edits their profile, route that user's reads past the cache (or to the primary database) for a few seconds, or write-through their own session's copy. Other users can see the old value briefly.
- **Strong consistency:** a cache in front of a database cannot provide linearisable reads without coordinating every read with the database, which removes the point of the cache. For data that needs it (balances at debit time, inventory at reservation), read the database, and use the cache only for display.

---

## 06. Using this in a design interview

01. After adding a cache, say "now let's look at what it can do to us" and walk the five modes in one sentence each.
02. Give numbers: concurrent loads in a stampede, database load at zero hit ratio, bandwidth of a hot key.
03. Name the default fixes: coalescing plus stale-while-revalidate, negative caching plus input validation, jittered TTLs plus replicated cache plus origin protection, L1 for hot keys, delete-after-commit plus TTL plus CDC.
04. State the consistency promise and which data is not served from cache at all.

---

## 07. Exercises with answers

### 07.01 Size a stampede

**Question:** A leaderboard key is read 12,000 times per second across 60 instances. Rebuilding it takes 400 ms. How many database queries does one expiry cause with no protection, with in-process coalescing, and with a distributed lock?

**Answer:** No protection: 12,000 x 0.4 = 4,800 queries. Coalescing per instance: at most 60 (one per instance), since each instance receives 200 requests during the rebuild and merges them. Distributed lock: about 1, with the other instances waiting or serving stale. If the value tolerates a few seconds of staleness, stale-while-revalidate gives 1 query and no waiting.

### 07.02 Bloom filter sizing

**Question:** You have 500 million valid product IDs and want a Bloom filter with a 1% false-positive rate. How much memory, how many hash functions, and what happens to the 1%?

**Answer:** Bits per key = -ln(0.01) / (ln 2)^2 = 4.605 / 0.4805 = 9.59. Total = 500 million x 9.59 = 4.79 billion bits, about 600 MB. Hash functions k = 9.59 x 0.693 = 6.6, so 7. The 1% of bogus IDs that pass the filter fall through to cache and database; negative caching and per-client rate limits handle them. 600 MB is too much for every app instance, so keep the filter in Redis (one shared copy) or shard it by ID range.

### 07.03 Avalanche after a deploy

**Question:** A deploy changed the serialisation format, and the team bumped the key prefix from `v3:` to `v4:`. Within a minute the database hit 100% CPU. What happened and how should it have been rolled out?

**Answer:** Changing the prefix is a namespace bump: every key became a miss at once, the same as losing the whole cache, so the database took the full read load. Better rollout: deploy code that reads `v4:` and falls back to `v3:` (deserialising old format), writing `v4:` on miss; or pre-warm `v4:` for the hot set before switching; and ramp traffic to the new version gradually (canary), so the miss rate grows slowly. Keep the database's load-shedding in place as the last line.

### 07.04 Flash-sale hot key

**Question:** A flash sale sends 300,000 reads per second to `item:777` (8 KB) on a Redis cluster with 20 shards. What breaks and what do you do?

**Answer:** All 300,000 reads per second land on one shard: beyond the operation rate of a single shard, and 300,000 x 8 KB = 2.4 GB/s (about 19 Gbit/s) exceeds a typical network link. Fix: L1 in-process cache with a 1 s TTL. With 300 app instances, cache traffic drops to about 300 reads per second. The stock count must stay accurate, so keep it out of the cached item object: decrement it in its own key (or sharded counters) and accept that the displayed stock is up to 1 s old, with the real check at reservation time against the authoritative store.

### 07.05 Stale profile after edit

**Question:** Users sometimes see their old display name for 10 minutes after editing it, even though the code deletes the cache key after commit. Give the likely cause and two fixes.

**Answer:** The cache-aside read race in section 05.02: a concurrent reader loaded the old row before commit and set it after the delete. The 10 minutes is the TTL. Fixes: versioned conditional set (the reader's SET with version n is rejected because the stored or deleted marker is version n+1), or delayed double delete; add read-your-writes for the editing user by bypassing the cache for their own profile for a few seconds. Shortening the TTL reduces the impact but does not remove the race.

### 07.06 Should the balance be cached

**Question:** A banking app shows account balances on the home screen and checks them before transfers. Where, if anywhere, does a cache belong?

**Answer:** For display, cache the balance with a short TTL or invalidate on every posted transaction; a balance a few seconds old on the home screen is acceptable if labelled with an "as of" time. For the transfer check, never use the cache: the check must happen inside the database transaction that debits the account (a conditional update or a row lock), because a stale balance there causes overdrafts. The cache is a display optimisation, not part of the correctness path.
