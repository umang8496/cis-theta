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

# D1. Where to Cache

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. Why cache at all](#01-why-cache-at-all)
  - [01.01 Effective access time](#0101-effective-access-time)
  - [01.02 Load shedding is the real win](#0102-load-shedding-is-the-real-win)
  - [01.03 When caching works](#0103-when-caching-works)
- [02. The cache layers (D1.01)](#02-the-cache-layers-d101)
  - [02.01 The request path](#0201-the-request-path)
  - [02.02 Layer by layer](#0202-layer-by-layer)
  - [02.03 Notes per layer](#0203-notes-per-layer)
- [03. Layering rules](#03-layering-rules)
  - [03.01 Closer to the user is faster and harder to invalidate](#0301-closer-to-the-user-is-faster-and-harder-to-invalidate)
  - [03.02 Stacked TTLs add up](#0302-stacked-ttls-add-up)
  - [03.03 Cache only what one layer owns](#0303-cache-only-what-one-layer-owns)
- [04. Local in-process cache vs distributed cache (D1.02)](#04-local-in-process-cache-vs-distributed-cache-d102)
  - [04.01 Definitions](#0401-definitions)
  - [04.02 Comparison](#0402-comparison)
  - [04.03 The coherence problem in numbers](#0403-the-coherence-problem-in-numbers)
  - [04.04 Two-tier caching (near cache)](#0404-two-tier-caching-near-cache)
  - [04.05 Redis vs Memcached](#0405-redis-vs-memcached)
- [05. Using this in a design interview](#05-using-this-in-a-design-interview)
- [06. Exercises with answers](#06-exercises-with-answers)
  - [06.01 Effective latency](#0601-effective-latency)
  - [06.02 Pick the layer](#0602-pick-the-layer)
  - [06.03 Stacked staleness](#0603-stacked-staleness)
  - [06.04 Local or distributed](#0604-local-or-distributed)
  - [06.05 Shared cache leak](#0605-shared-cache-leak)

---

## 00. Terms used throughout

| Term                     | Meaning                                                                              |
| ------------------------ | ------------------------------------------------------------------------------------ |
| Cache                    | A smaller, faster copy of data whose authoritative copy lives somewhere slower       |
| Origin (source of truth) | The system that owns the authoritative copy: usually a database or a backend service |
| Cache key                | The identifier a value is stored and looked up under, e.g. `user:42`                 |
| Hit                      | The requested key is in the cache and the value is served from it                    |
| Miss                     | The key is absent (or expired); the value must be fetched from the origin            |
| Hit ratio (h)            | Hits divided by total lookups, between 0 and 1                                       |
| Miss ratio               | 1 minus hit ratio                                                                    |
| TTL (time to live)       | How long an entry may be served after it was stored; after that it is expired        |
| Stale data               | A cached value that no longer matches the origin                                     |
| Staleness bound          | The longest a reader may see stale data; the consistency promise of a cache          |
| Invalidation             | Removing or marking an entry so the next read goes to the origin                     |
| Eviction                 | Removing an entry because the cache is full (covered in D2)                          |
| Working set              | The set of keys actually requested in a time window; what the cache must hold to hit |
| Cold cache               | A cache that is empty or nearly empty, e.g. right after a restart; hit ratio is low  |
| Warm cache               | A cache that already holds most of the working set                                   |
| Shared cache             | One cache serves many users (a CDN, Redis)                                           |
| Private cache            | A cache that serves exactly one user (a browser, a mobile app)                       |

A cache never removes the origin. It is a bet that the same data is read many times before it changes. Every design decision in Part D is about winning that bet while keeping the staleness bound acceptable.

---

## 01. Why cache at all

### 01.01 Effective access time

With hit ratio h, cache latency Tc and origin latency To, the average read latency is:

effective latency = h x Tc + (1 - h) x (Tc + To)

The miss path pays Tc too, because it checked the cache first.

Worked example: Redis read Tc = 0.5 ms, database query To = 10 ms.

| Hit ratio | Effective latency | Origin reads per 10,000 requests |
| --------- | ----------------- | -------------------------------- |
| 0%        | 10.5 ms           | 10,000                           |
| 80%       | 2.5 ms            | 2,000                            |
| 90%       | 1.5 ms            | 1,000                            |
| 99%       | 0.6 ms            | 100                              |
| 99.9%     | 0.51 ms           | 10                               |

Two lessons:

- Going from 90% to 99% hit ratio cuts origin load by 10x. The last few percent of hit ratio matter more than the first eighty.
- A cache adds latency to every miss. At a low hit ratio it makes the system slower and adds a component that can fail.

### 01.02 Load shedding is the real win

The latency gain is nice; the origin protection is what architects pay for. Origin load = (1 - h) x request rate. At 50,000 reads per second and h = 0.99, the database sees 500 reads per second. If the cache disappears, the database sees 50,000. Section D3 is about what happens then.

### 01.03 When caching works

Caching pays when three conditions hold:

01. **Read-heavy:** reads per write is high (10:1 or more). Each write potentially invalidates an entry; if data changes on every read, nothing is reused.
02. **Skewed access:** a small set of keys gets most requests. Real workloads often follow a Zipf distribution (the k-th most popular item gets traffic proportional to 1/k). With Zipf skew, caching the top 1 to 5% of keys commonly serves 80% or more of reads.
03. **Staleness is tolerable:** the product can accept data that is seconds or minutes old, or the design can invalidate precisely.

When to say no: write-heavy data, uniformly random access over a huge keyspace, or data that must be strongly consistent on every read (account balance at the moment of debit).

---

## 02. The cache layers (D1.01)

### 02.01 The request path

Every hop between a user and the disk can hold a cache. Each layer only sees requests that missed every layer in front of it.

```mermaid
flowchart LR
    U[User] --> C[Client cache: app memory, browser]
    C --> CDN[CDN / edge PoP]
    CDN --> GW[API gateway or reverse proxy cache]
    GW --> APP[App server: in-process cache]
    APP --> DC[Distributed cache: Redis, Memcached]
    DC --> DB[Database: buffer pool, OS page cache]
```

### 02.02 Layer by layer

Terms first:

- **CDN (content delivery network):** a provider-run network of servers placed close to users.
- **PoP (point of presence):** one CDN site in one city, holding a cache.
- **Edge:** the CDN PoP layer, plus any code that runs there (edge functions).
- **API gateway:** a server in front of your services that does routing, authentication and rate limiting; many can also cache responses.
- **Reverse proxy:** a server that accepts client requests on behalf of backend servers (NGINX, Varnish, Envoy).
- **Buffer pool:** memory a database reserves to hold disk pages it has recently read (InnoDB buffer pool, PostgreSQL shared buffers).
- **OS page cache:** memory the operating system uses to keep recently read file blocks.

| Layer                       | What it caches                                      | Scope                  | Who controls invalidation                 | Typical hit latency                     |
| --------------------------- | --------------------------------------------------- | ---------------------- | ----------------------------------------- | --------------------------------------- |
| Client app memory           | Parsed objects, images, API responses               | Private                | The app's own code                        | Nanoseconds to microseconds             |
| Browser HTTP cache          | HTTP responses by URL                               | Private                | Origin, only through headers sent earlier | Under 1 ms (disk or memory)             |
| CDN / edge                  | Static assets, public API responses, rendered pages | Shared, per PoP        | Origin headers plus purge API             | 5 to 30 ms (round trip to nearby PoP)   |
| API gateway / reverse proxy | Whole HTTP responses                                | Shared, per proxy node | Your infra: TTL, purge, cache key rules   | Under 1 ms in the data centre           |
| In-process (local)          | Objects in the service's heap                       | Per process            | The service                               | 50 to 500 ns                            |
| Distributed cache           | Serialised objects, computed results, sessions      | Shared, cluster-wide   | The services that write it                | 0.2 to 1 ms (one network round trip)    |
| Database buffer pool        | Disk pages (data and index)                         | Per database node      | The database itself, always coherent      | Microseconds, vs milliseconds from disk |
| OS page cache               | File blocks                                         | Per machine            | The kernel                                | Microseconds                            |

### 02.03 Notes per layer

**Client.** The fastest cache and the one you control least once shipped. Mobile apps cache aggressively for offline use. A bug that caches forever cannot be fixed until users update the app, so client caches need a server-driven version or TTL.

**Browser.** Controlled only through response headers: `Cache-Control: max-age=…`, `ETag` with conditional requests (`If-None-Match`, answered by `304 Not Modified`). You cannot reach into a browser to delete an entry. The standard workaround for static assets is **cache busting**: put a content hash in the file name (`app.3f9a1c.js`) and cache it for a year; a new deploy produces a new name. See [R9](../restful-apis/r9-caching.md) for the header details.

**CDN / edge.** Terms:

- **Cache key at the CDN:** usually method + host + path + selected query parameters and headers. Every extra header in the key (the `Vary` response header adds them) splits the cache and lowers hit ratio.
- **Purge:** an API call that removes entries from all PoPs. Purge by URL, by prefix, or by **surrogate key** (a tag the origin attaches to a response, e.g. `product-42`, so one call purges every page that showed product 42).
- **Origin shield:** one designated PoP that all other PoPs fetch through, so a miss across 300 PoPs becomes one origin request instead of 300.

Only public or carefully keyed content goes here. Caching a response that contains one user's data under a shared key leaks it to other users; this has caused real incidents. Mark such responses `Cache-Control: private` or `no-store`.

**API gateway / reverse proxy.** Caches whole responses close to the services. Useful for expensive, public, read-only endpoints. **Micro-caching** (caching for 1 to 5 seconds) is a cheap trick: an endpoint receiving 2,000 requests per second with a 1-second TTL reaches the backend about once per second per proxy node.

**In-process (local).** A map in the service's memory with eviction (Caffeine in Java, moka in Rust). Fastest server-side option, no network, no serialisation. Covered against distributed caching in section 03.

**Distributed cache.** A separate cluster (Redis, Memcached) shared by all service instances. One copy per key, so one invalidation is enough. Costs a network round trip and serialisation on every access. Deep dive in [D4](d4-redis-deep-dive.md).

**Database buffer pool and OS page cache.** Always on, always coherent, invisible to the application. Sizing the buffer pool to hold the working set of hot pages is often the cheapest "cache" you can add. Some databases had a query result cache; MySQL removed its query cache in 8.0 because invalidating it on every write to a table caused heavy lock contention. That history is a good interview example of why invalidation is the hard part.

---

## 03. Layering rules

### 03.01 Closer to the user is faster and harder to invalidate

| Property                    | Near the user (client, CDN)                      | Near the data (distributed cache, buffer pool) |
| --------------------------- | ------------------------------------------------ | ---------------------------------------------- |
| Latency saved               | Highest: skips the network to your data centre   | Lowest: skips only the database                |
| Load removed                | From every layer behind it                       | Only from the database                         |
| Invalidation control        | Weak: headers and purge APIs, eventually applied | Strong: your code deletes the key              |
| Personalised data           | Only in private caches                           | Safe, keyed per user                           |
| Blast radius of a bad entry | Many users, possibly for the full TTL            | Fixable in one call                            |

Rule of thumb: put immutable or slowly changing public data as far out as possible (assets at CDN with long TTL), put per-user or fast-changing data near the data (distributed cache with explicit invalidation).

### 03.02 Stacked TTLs add up

If a value passes through layers that each cache it, the worst-case staleness is the sum of their TTLs, because each layer may have fetched from the layer behind it just before that layer's entry expired.

Example: Redis TTL 60 s, gateway TTL 30 s, CDN TTL 300 s, browser `max-age` 60 s. A change at the database can take up to 60 + 30 + 300 + 60 = 450 s to reach a user, even though no single layer has a TTL above 5 minutes. State the end-to-end staleness bound, not the per-layer TTL.

### 03.03 Cache only what one layer owns

Pick one layer as the primary cache for each kind of data and keep the others short-lived or off. Caching the same object in four places multiplies invalidation work and debugging time.

---

## 04. Local in-process cache vs distributed cache (D1.02)

### 04.01 Definitions

- **Local (in-process) cache:** lives inside the service's process memory. Each service instance has its own copy.
- **Distributed (remote) cache:** a separate set of servers reached over the network. All service instances share one logical copy.
- **Coherence:** the property that all copies of a key agree. A cache layer with N independent copies has a coherence problem.

### 04.02 Comparison

| Dimension                       | Local in-process                      | Distributed                                     |
| ------------------------------- | ------------------------------------- | ----------------------------------------------- |
| Hit latency                     | 50 to 500 ns                          | 0.2 to 1 ms                                     |
| Serialisation                   | None; live objects                    | Every read and write                            |
| Capacity                        | Bounded by one process's heap         | Sum of cluster memory; scales out               |
| Copies per key                  | One per instance (N copies)           | One (plus replicas)                             |
| Coherence across instances      | No; each instance invalidates alone   | Yes for the primary copy                        |
| Effective hit ratio             | Lower: each instance warms separately | Higher: one warm-up serves all                  |
| Survives a deploy or restart    | No; cold after every restart          | Yes                                             |
| Failure mode                    | Lost with the process                 | A separate system that can go down or slow down |
| Garbage collection impact (JVM) | Large heaps lengthen GC pauses        | None on the service                             |
| Operational cost                | A library                             | A cluster to run, monitor and pay for           |

### 04.03 The coherence problem in numbers

With 40 service instances, each holding a local copy with TTL 60 s, an update is visible on some instances immediately (those that missed afterwards) and on others up to 60 s later. Users routed to different instances by the load balancer see the value flip back and forth. That is acceptable for a feature-flag list; it is not for a price shown in a cart.

### 04.04 Two-tier caching (near cache)

The common production answer combines both:

- **L1:** small local cache, short TTL (1 to 30 s), holds only the hottest keys.
- **L2:** distributed cache, the shared copy.
- **Invalidation broadcast:** when a writer changes a key, it deletes it in L2 and publishes an invalidation message (Redis pub/sub, a Kafka topic) that every instance consumes to drop its L1 entry. The short L1 TTL is the safety net for lost messages.

```mermaid
sequenceDiagram
    participant W as Writer instance
    participant DB as Database
    participant L2 as Redis (L2)
    participant BUS as Invalidation channel
    participant R as Reader instance (L1)
    W->>DB: UPDATE product 42
    W->>L2: DEL product:42
    W->>BUS: publish "product:42"
    BUS-->>R: "product:42"
    R->>R: evict product:42 from L1
    Note over R: next read misses L1, reads L2 or DB
```

Redis 6 and later offer **client-side caching** with server-assisted tracking (`CLIENT TRACKING`): the server remembers which keys a client read and pushes invalidation messages when they change. It is the same pattern built into the protocol.

A Java L1 with Caffeine (bounded size, short TTL, W-TinyLFU eviction from [D2](d2-cache-patterns-and-policies.md)):

```java
Cache<String, Product> l1 = Caffeine.newBuilder()
        .maximumSize(10_000)
        .expireAfterWrite(Duration.ofSeconds(10))
        .build();

Product get(String id) {
    return l1.get("product:" + id, key -> loadFromRedisOrDb(key));
}

// called by the invalidation listener
void onInvalidate(String key) {
    l1.invalidate(key);
}
```

### 04.05 Redis vs Memcached

Both are in-memory key-value stores used as distributed caches.

| Dimension                          | Redis                                                                    | Memcached                                                  |
| ---------------------------------- | ------------------------------------------------------------------------ | ---------------------------------------------------------- |
| Data model                         | Strings plus rich structures (hashes, sorted sets, streams; see D4)      | Opaque byte strings only                                   |
| Threading                          | Single-threaded command execution; optional I/O threads                  | Multi-threaded; scales on one large box                    |
| Persistence                        | Optional (RDB snapshots, AOF log)                                        | None                                                       |
| Replication and failover           | Built in (replicas, Sentinel, Cluster)                                   | None in the server; client-side sharding                   |
| Eviction                           | Configurable policies (LRU, LFU, TTL-based, random)                      | Segmented LRU per slab class                               |
| Memory efficiency for small values | Good, with compact encodings                                             | Good; slab allocator can waste memory if value sizes shift |
| Max value size                     | 512 MB per string                                                        | 1 MB default (configurable)                                |
| Fit                                | Cache plus data-structure server (locks, counters, leaderboards, queues) | Pure, simple, very high-throughput look-aside cache        |

Default pick: Redis (or its fork Valkey), because one system covers caching and the coordination patterns in D4. Pick Memcached when the need is only a plain look-aside cache at very high throughput per node and you want the simplest possible server.

---

## 05. Using this in a design interview

When the interviewer asks "where would you add caching?", answer per data type, not with "add Redis":

01. Name the read-to-write ratio and the access skew for the data (from your A3 estimation).
02. Pick the outermost layer that can still honour the staleness bound and the privacy rule.
03. State the TTL and the invalidation trigger.
04. State the end-to-end staleness bound across stacked layers.
05. Say what happens when that cache is cold or down (preview of D3).

Example answer for a product page: "Images and JS go to the CDN with hashed file names and a one-year TTL. The product JSON is public, so the CDN caches it for 60 s with a surrogate key per product and we purge on edit. Behind it, Redis holds the product object for 10 minutes, deleted on write. Price and stock are not cached at the CDN; they come from a separate endpoint with a 5 s micro-cache, because the business allows a 5-second-old stock count but not a 60-second one."

---

## 06. Exercises with answers

### 06.01 Effective latency

**Question:** A service reads user profiles. Cache latency is 1 ms, database latency is 15 ms, hit ratio is 95%. What is the effective latency, and how much database load does a 100,000 reads per second workload create? What happens to both if the hit ratio drops to 80% during a deploy?

**Answer:**

- At 95%: 0.95 x 1 + 0.05 x 16 = 0.95 + 0.80 = 1.75 ms. Database load = 0.05 x 100,000 = 5,000 reads per second.
- At 80%: 0.80 x 1 + 0.20 x 16 = 0.80 + 3.20 = 4.0 ms. Database load = 20,000 reads per second, 4x higher.

The latency change is tolerable; the 4x database load may not be. Size the database for the realistic worst hit ratio (cold start, deploys), or warm the cache before shifting traffic.

### 06.02 Pick the layer

**Question:** For each item, name the primary cache layer and TTL approach: (a) a site's CSS bundle, (b) a logged-in user's notification count, (c) the public "top 100 trending" list refreshed every minute, (d) a list of country codes.

**Answer:**

| Item               | Layer                                | TTL and invalidation                                                                     |
| ------------------ | ------------------------------------ | ---------------------------------------------------------------------------------------- |
| CSS bundle         | CDN plus browser                     | Content-hashed file name, `max-age` one year, `immutable`; a deploy changes the name     |
| Notification count | Distributed cache, keyed per user    | Short TTL (30 s) plus delete or increment on new notification; never on a shared CDN key |
| Trending list      | CDN or gateway micro-cache           | TTL 60 s aligned with the refresh job; no purge needed                                   |
| Country codes      | In-process cache, loaded at start-up | Hours or reload on deploy; data almost never changes                                     |

### 06.03 Stacked staleness

**Question:** A price passes through Redis (TTL 120 s), a gateway cache (TTL 10 s) and the CDN (TTL 60 s). The business wants price changes visible within 60 s. Does the design meet it, and what would you change?

**Answer:** Worst case is 120 + 10 + 60 = 190 s, so no. Options: delete the Redis key on price update (removes the 120 s term, since invalidation is explicit), and purge the CDN by surrogate key on update, or drop the CDN TTL to 30 s with the gateway at 10 s. With explicit Redis delete and CDN TTL 30 s, the bound is about 10 + 30 = 40 s, plus purge propagation time if purge is used.

### 06.04 Local or distributed

**Question:** A fraud-scoring service (60 instances) reads a 200 MB rules table that changes a few times a day, on every request, at 50,000 requests per second total. Local or distributed cache?

**Answer:** Local. 200 MB fits in every instance's heap. A distributed cache would add a network round trip and deserialisation of a large object to every request, and 50,000 reads per second of a hot object would create a hot key (D3). Load it at start-up and refresh it when a "rules changed" event arrives, with a periodic version check as a safety net. Make the refresh atomic (build the new table, then swap a reference) so requests never see a half-loaded table.

### 06.05 Shared cache leak

**Question:** After adding a CDN in front of `GET /api/me`, users report seeing other users' names. What went wrong and how do you fix it?

**Answer:** The response is per user, but the CDN cache key is only the URL, so the first user's response was stored and served to everyone. Fix: send `Cache-Control: private, no-store` on personalised responses so shared caches skip them, purge the CDN immediately, and add a test or CDN rule that refuses to cache responses to requests carrying an `Authorization` header or session cookie. Root cause in one line: a shared cache with a key that did not include the user.
