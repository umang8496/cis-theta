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

# A3. Back-of-the-Envelope Estimation

## Contents

- [00. Terms and method](#00-terms-and-method)
  - [00.01 Running example used in this doc](#0001-running-example-used-in-this-doc)
- [01. Powers of two, bytes, units (A3.01)](#01-powers-of-two-bytes-units-a301)
  - [01.01 Powers of two and data units](#0101-powers-of-two-and-data-units)
  - [01.02 Bytes for common types](#0102-bytes-for-common-types)
  - [01.03 In-memory size is larger than raw size](#0103-in-memory-size-is-larger-than-raw-size)
  - [01.04 Two conversions to memorise](#0104-two-conversions-to-memorise)
- [02. Latency numbers every programmer should know (A3.02)](#02-latency-numbers-every-programmer-should-know-a302)
  - [02.01 The table](#0201-the-table)
  - [02.02 The same table at human scale](#0202-the-same-table-at-human-scale)
  - [02.03 What the numbers mean for design](#0203-what-the-numbers-mean-for-design)
- [03. QPS from DAU (A3.03)](#03-qps-from-dau-a303)
  - [03.01 Formulas](#0301-formulas)
  - [03.02 Running example](#0302-running-example)
- [04. Storage over 1, 3 and 5 years (A3.04)](#04-storage-over-1-3-and-5-years-a304)
  - [04.01 Formula](#0401-formula)
  - [04.02 Running example](#0402-running-example)
- [05. Bandwidth: ingress and egress (A3.05)](#05-bandwidth-ingress-and-egress-a305)
  - [05.01 Formulas](#0501-formulas)
  - [05.02 Running example](#0502-running-example)
- [06. Memory for cache sizing (A3.06)](#06-memory-for-cache-sizing-a306)
  - [06.01 The 80/20 rule](#0601-the-8020-rule)
  - [06.02 Running example](#0602-running-example)
- [07. Server count and connection limits (A3.07)](#07-server-count-and-connection-limits-a307)
  - [07.01 Server count](#0701-server-count)
  - [07.02 Running example: metadata API](#0702-running-example-metadata-api)
  - [07.03 Connection limits](#0703-connection-limits)
- [08. Availability math (A3.08)](#08-availability-math-a308)
  - [08.01 Nines to downtime](#0801-nines-to-downtime)
  - [08.02 Series and parallel](#0802-series-and-parallel)
  - [08.03 Composite example](#0803-composite-example)
  - [08.04 Code: series, parallel, k of n](#0804-code-series-parallel-k-of-n)
- [09. Estimation in a design interview](#09-estimation-in-a-design-interview)
- [10. Exercises with answers](#10-exercises-with-answers)
  - [10.01 Social posting service](#1001-social-posting-service)
  - [10.02 Cache for the URL shortener](#1002-cache-for-the-url-shortener)
  - [10.03 Availability with an external provider](#1003-availability-with-an-external-provider)
  - [10.04 WebSocket fleet](#1004-websocket-fleet)
  - [10.05 Latency floor](#1005-latency-floor)
  - [10.06 Video egress](#1006-video-egress)

---

## 00. Terms and method

| Term                          | Meaning                                                                                                        |
| ----------------------------- | -------------------------------------------------------------------------------------------------------------- |
| Back-of-the-envelope estimate | A quick calculation from rounded inputs, accurate to within a factor of about 2 to 10                          |
| Order of magnitude            | A power of ten; "same order of magnitude" means within 10x                                                     |
| DAU                           | Daily active users (defined in A1)                                                                             |
| QPS                           | Queries (requests) per second arriving at a component                                                          |
| Ingress / egress              | Data flowing into / out of a system over the network                                                           |
| Replication factor            | Number of full copies of each piece of data kept (commonly 3)                                                  |
| Working set                   | The subset of data actively read in a period; what a cache must hold                                           |
| Headroom                      | Spare capacity kept above peak to absorb a node or zone loss and keep utilisation below the latency cliff (A2) |
| Planning number               | A rough per-node capacity used before benchmarks exist; always replaced by measurement later                   |

Why estimate: the numbers decide the design. One database or a sharded fleet?  
Does the working set fit in memory? Is a CDN optional or mandatory? A design without numbers cannot answer these.

Method, every time:

01. Write the assumptions as inputs (DAU, actions per user, sizes, peak factor).
02. Round to one significant figure and powers of ten.
03. Carry units in every line; most errors are unit errors (bits vs bytes, per day vs per second).
04. Compute only the numbers that change a decision.
05. Sanity-check the result against something known ("1 PB/day is more than most companies store in total, so check the inputs").

### 00.01 Running example used in this doc

A photo-sharing app:

| Input                        | Value                                          |
| ---------------------------- | ---------------------------------------------- |
| DAU                          | 100M                                           |
| Uploads per user per day     | 0.1 (so 10M photos/day)                        |
| Photo views per user per day | 50 (so 5B views/day)                           |
| Stored size per photo        | 500 KB original + 50 KB of thumbnails = 550 KB |
| Average served image         | 200 KB (a display-size version)                |
| Metadata per photo           | 1 KB                                           |
| Peak factor                  | 3                                              |

---

## 01. Powers of two, bytes, units (A3.01)

### 01.01 Powers of two and data units

| Power | Exact value        | Approximation       | Decimal unit  | Binary unit    |
| ----- | ------------------ | ------------------- | ------------- | -------------- |
| 2^10  | 1,024              | Thousand (10^3)     | KB (kilobyte) | KiB (kibibyte) |
| 2^20  | 1,048,576          | Million (10^6)      | MB            | MiB            |
| 2^30  | 1,073,741,824      | Billion (10^9)      | GB            | GiB            |
| 2^40  | About 1.1 x 10^12  | Trillion (10^12)    | TB            | TiB            |
| 2^50  | About 1.13 x 10^15 | Quadrillion (10^15) | PB            | PiB            |

Decimal units (powers of 1,000) are used by disk vendors and network speeds.  
Binary units (powers of 1,024) are used by RAM and most operating systems.  
The gap is 2.4% at KB and 12.6% at PB. Ignore it in estimates; state which you mean in a spec.

Network speeds are in bits per second. Divide by 8 for bytes: 1 Gbps = 125 MB/s; 10 Gbps = 1.25 GB/s.

### 01.02 Bytes for common types

| Value                                  | Size                      | Note                                              |
| -------------------------------------- | ------------------------- | ------------------------------------------------- |
| Boolean, byte                          | 1 B                       | Java `boolean` in an array takes 1 byte           |
| Java `char`                            | 2 B                       | UTF-16 code unit                                  |
| ASCII character in UTF-8               | 1 B                       | Non-Latin scripts take 2 to 4 bytes per character |
| `int`, `float`                         | 4 B                       |                                                   |
| `long`, `double`, Unix timestamp in ms | 8 B                       |                                                   |
| Snowflake-style ID                     | 8 B                       | See the unique ID generator playbook (section 05) |
| UUID                                   | 16 B binary, 36 B as text | Store binary when you can                         |
| IPv4 / IPv6 address                    | 4 B / 16 B                |                                                   |
| SHA-256 hash                           | 32 B                      | 64 B as hex text                                  |
| Typical URL                            | About 100 B               | Long tail up to 2 KB                              |
| Short text post (280 chars)            | 280 B to about 1.1 KB     | Depends on script                                 |
| Small JSON record                      | 0.5 to 1 KB               | Field names repeat in every record                |
| Compressed photo                       | 200 KB to 2 MB            |                                                   |
| 1 minute of 1080p video at 5 Mbps      | About 37.5 MB             | 5 Mbps x 60 s / 8                                 |

### 01.03 In-memory size is larger than raw size

Raw data sizes understate memory. Plan for 2 to 5x in managed runtimes.

| Item                | Java (64-bit JVM, compressed pointers)      | Rust                                                         |
| ------------------- | ------------------------------------------- | ------------------------------------------------------------ |
| Object header       | 12 B, padded to a multiple of 8             | None                                                         |
| Boxed `Long`        | 16 B (vs 8 B for `long`)                    | `u64` is 8 B; boxing is explicit                             |
| Empty `String`      | About 40 B (object + backing array)         | 24 B (`String` is pointer, length, capacity) plus heap bytes |
| One `HashMap` entry | About 32 to 48 B plus key and value objects | About key + value + 1 control byte, at load factor up to 7/8 |

Redis adds about 50 to 100 B of overhead per key. A cache of 100M small keys therefore carries about 5 to 10 GB of pure overhead.

### 01.04 Two conversions to memorise

| Per day     | Per second (divide by 86,400) |
| ----------- | ----------------------------- |
| 1 million   | About 12                      |
| 10 million  | About 116                     |
| 100 million | About 1,160                   |
| 1 billion   | About 11,600                  |
| 10 billion  | About 116,000                 |

- 86,400 s/day is often rounded to 100,000 (10^5) for speed. That makes results about 14% low, which is fine for an estimate; say so.
- One year is about 3.15 x 10^7 seconds ("pi times ten million").

---

## 02. Latency numbers every programmer should know (A3.02)

### 02.01 The table

Values are approximate and hardware-dependent; learn the order of magnitude, not the digit.  
Based on the list popularised by Jeff Dean and Peter Norvig, adjusted for current NVMe SSDs and cloud networks.

| Operation                                  | Approximate latency | Order  |
| ------------------------------------------ | ------------------- | ------ |
| L1 cache reference                         | 1 ns                | ns     |
| Branch mispredict                          | 3 ns                | ns     |
| L2 cache reference                         | 4 ns                | ns     |
| Uncontended mutex lock/unlock              | 20 ns               | ns     |
| Main memory (RAM) reference                | 100 ns              | 100 ns |
| Compress 1 KB with Snappy or LZ4           | 1 to 3 us           | us     |
| Read 1 MB sequentially from RAM (one core) | About 50 us         | 10 us  |
| Random 4 KB read from NVMe SSD             | 20 to 100 us        | 100 us |
| Read 1 MB sequentially from NVMe SSD       | 200 to 500 us       | 100 us |
| Round trip within one datacenter zone      | 100 to 500 us       | 100 us |
| Round trip across zones in one region      | About 1 ms          | ms     |
| HDD seek                                   | 5 to 10 ms          | 10 ms  |
| Read 1 MB sequentially from HDD            | About 5 ms          | 10 ms  |
| Round trip US East to US West              | About 60 to 70 ms   | 100 ms |
| Round trip US East to Europe               | About 80 to 100 ms  | 100 ms |
| Round trip US East to India                | About 200 ms        | 100 ms |

Units: 1 ms = 1,000 us (microseconds); 1 us = 1,000 ns (nanoseconds).

### 02.02 The same table at human scale

Scale every number so that an L1 reference takes 1 second:

| Operation                  | Real   | At human scale    |
| -------------------------- | ------ | ----------------- |
| L1 cache reference         | 1 ns   | 1 second          |
| RAM reference              | 100 ns | About 1.7 minutes |
| NVMe SSD random read       | 100 us | About 1 day       |
| Round trip in a datacenter | 500 us | About 6 days      |
| HDD seek                   | 10 ms  | About 4 months    |
| Cross-continent round trip | 150 ms | About 5 years     |

### 02.03 What the numbers mean for design

- **RAM is hundreds to 1,000x faster than SSD random reads.** That is why caches exist and why a working set that fits in RAM changes the design.
- **Sequential beats random.** On HDDs by about 100x, on SSDs by several times. Append-only logs and LSM trees (Part C) exploit this.
- **A same-zone network hop is cheaper than an HDD seek.** Reading from a remote machine's memory beats reading from the local disk; this is the premise of distributed caches.
- **Cross-region round trips dominate everything.** No algorithm removes 80 ms of physics. Never put sequential cross-region calls on a user request path; replicate data into the region or make the call asynchronous.
- **Connection setup costs round trips.** TCP adds 1 RTT and TLS 1.3 adds 1 more (TLS 1.2 adds 2), so reuse connections (pooling, HTTP keep-alive, HTTP/2).
- **Compression is cheap compared with the network.** Compressing 1 KB costs a few microseconds; sending it across regions costs tens of milliseconds.

---

## 03. QPS from DAU (A3.03)

### 03.01 Formulas

- Average QPS = DAU x actions per user per day / 86,400.
- Peak QPS = average QPS x peak factor (A1, section 04.03; typically 2 to 3).
- Compute reads and writes separately, using the read/write ratio per use case (A1, section 03.01).

### 03.02 Running example

| Quantity            | Calculation  | Average        | Peak (x3)       |
| ------------------- | ------------ | -------------- | --------------- |
| Upload QPS (writes) | 10M / 86,400 | About 116/s    | About 350/s     |
| View QPS (reads)    | 5B / 86,400  | About 58,000/s | About 174,000/s |
| Read/write ratio    | 5B / 10M     | 500:1          |                 |

Design consequence already visible: 174k image reads/s at peak cannot come from application servers. Images must be served from a CDN, and the application only serves metadata.

---

## 04. Storage over 1, 3 and 5 years (A3.04)

### 04.01 Formula

Storage(Y years) = writes per day x record size x 365 x Y x replication factor x overhead factor.

- **Replication factor:** 3 for most self-managed databases. Object stores (Amazon S3, Google Cloud Storage) replicate or erasure-code internally (about 1.3 to 1.5x raw); you are billed per logical byte, so use 1x for cost and ignore internal copies.
- **Overhead factor:** indexes, secondary indexes, write-ahead logs and free space; 1.2 to 2x. Use 1.5 when unsure.
- **Growth:** if DAU grows, the yearly figure grows too. At 50% growth per year, 5 years hold 1 + 1.5 + 2.25 + 3.38 + 5.06 = about 13.2 "year-one units", not 5. State whether your number assumes flat or growing traffic.

### 04.02 Running example

| Data                                         | Per day | 1 year      | 3 years     | 5 years     |
| -------------------------------------------- | ------- | ----------- | ----------- | ----------- |
| Photos (object store, 550 KB each)           | 5.5 TB  | About 2 PB  | About 6 PB  | About 10 PB |
| Metadata raw (1 KB each)                     | 10 GB   | 3.65 TB     | About 11 TB | About 18 TB |
| Metadata stored (x3 replicas, x1.5 overhead) | 45 GB   | About 16 TB | About 49 TB | About 82 TB |

Design consequences:

- Photos belong in an object store, with lifecycle rules that move old photos to cheaper cold tiers (A1: data temperature).
- About 80 TB of metadata exceeds a comfortable single database node (a few TB to about 10 TB). Plan to shard metadata, or use a natively partitioned store, by year two or three.

---

## 05. Bandwidth: ingress and egress (A3.05)

### 05.01 Formulas

- Ingress = write QPS x request size.
- Egress = read QPS x response size.
- Multiply bytes per second by 8 for bits per second, the unit networks and NICs use.

Cloud providers usually charge little or nothing for ingress and significant amounts for egress to the internet. Egress is often the largest line in a media system's bill.

### 05.02 Running example

| Direction                 | Calculation                   | Average        | Peak (x3)      |
| ------------------------- | ----------------------------- | -------------- | -------------- |
| Ingress (uploads, 500 KB) | 116/s x 500 KB = 58 MB/s      | About 464 Mbps | About 1.4 Gbps |
| Egress (views, 200 KB)    | 58,000/s x 200 KB = 11.6 GB/s | About 93 Gbps  | About 280 Gbps |
| Egress per day            | 5B x 200 KB                   | 1 PB/day       |                |

Design consequences:

- 280 Gbps of peak egress makes a CDN mandatory; no origin fleet should serve this.
- At an illustrative CDN price of $0.02 per GB, 1 PB/day costs about $20,000 per day. Image format (WebP or AVIF instead of JPEG) and right-sized variants are cost decisions, not just quality ones.
- Uploads are bandwidth-heavy, not QPS-heavy. Let clients upload straight to object storage with pre-signed URLs (short-lived, signed upload URLs), so 500 KB bodies never pass through API servers.

---

## 06. Memory for cache sizing (A3.06)

### 06.01 The 80/20 rule

The Pareto principle applied to access: about 20% of items receive about 80% of reads.  
It is a rough form of the Zipf skew described in A1 (section 03.03). Real skew is often stronger.

Common sizing rule: cache 20% of the distinct items read per day.

Cache memory = distinct items read per day x 0.2 x in-memory item size.

Then add replica copies (for cache availability) and about 25 to 50% headroom for fragmentation and growth.

### 06.02 Running example

Cache photo metadata (the CDN already caches image bytes).

| Step                                                            | Value                        |
| --------------------------------------------------------------- | ---------------------------- |
| Views per day                                                   | 5B                           |
| Distinct photos viewed per day (assumption)                     | 500M                         |
| Hot 20%                                                         | 100M items                   |
| In-memory size per item (1 KB raw + about 100 B Redis overhead) | About 1.1 KB                 |
| Cache size                                                      | About 110 GB                 |
| With one replica per shard and 30% headroom                     | About 290 GB of RAM in total |

That fits on a small Redis cluster: for example, 6 primaries with about 24 GB of data each, plus 6 replicas.  
If the hot set were 10x larger, a cache would still be cheap compared with the database load it removes.

Hit rate is not guaranteed by the 80/20 rule.  
Measure it in production and resize; the target is set by how much read load the database can take without the cache.

---

## 07. Server count and connection limits (A3.07)

### 07.01 Server count

Servers = peak QPS / per-node QPS x headroom, rounded up, then spread evenly across zones.

Planning numbers per node, before any benchmark (order of magnitude only):

| Component                                               | Planning throughput per node              | What limits it                       |
| ------------------------------------------------------- | ----------------------------------------- | ------------------------------------ |
| Stateless API (JVM or Rust, JSON, light logic, 8 cores) | 1,000 to 5,000 RPS                        | CPU, serialisation, downstream calls |
| Reverse proxy or static content (Nginx)                 | 10,000 to 50,000+ RPS                     | Network, TLS handshakes              |
| Redis                                                   | About 100,000 ops/s; more with pipelining | One core runs commands               |
| Relational DB primary, point reads by key               | 10,000 to 50,000 QPS                      | CPU, buffer pool hit rate            |
| Relational DB primary, transactional writes             | 1,000 to 10,000 TPS                       | WAL flush, locks, indexes            |
| Kafka broker                                            | Hundreds of MB/s                          | Disk and network throughput          |

Little's Law (A1) converts throughput to concurrency: in-flight requests per node = node RPS x latency.  
At 2,000 RPS and 50 ms, 100 requests are in flight per node, so it needs at least 100 worker threads (platform threads) or virtual threads (Java 21) or an async runtime (Rust Tokio).

### 07.02 Running example: metadata API

Assume a feed page shows 10 photos, so feed API calls = 174,000 / 10 = about 17,400/s at peak.

| Step                     | Value                 |
| ------------------------ | --------------------- |
| Peak API QPS             | 17,400                |
| Per-node planning number | 2,000 RPS             |
| Raw nodes                | 8.7                   |
| x 1.5 headroom           | 13                    |
| Spread across 3 zones    | 15 nodes (5 per zone) |

Check zone loss: with 10 nodes left, each serves 1,740 RPS, under the 2,000 planning number. The design survives a zone failure at peak.

### 07.03 Connection limits

| Limit                                                        | Typical value                                                                 | Consequence                                                                                      |
| ------------------------------------------------------------ | ----------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------ |
| File descriptors per process                                 | Soft limit often 1,024 by default                                             | Raise to hundreds of thousands for servers holding many sockets                                  |
| Ephemeral ports per source IP to one destination IP and port | About 28,000 on Linux (ports 32768 to 60999)                                  | A proxy making many outbound connections to one backend runs out; use pooling or more source IPs |
| Memory per idle WebSocket (kernel buffers plus app state)    | About 10 to 50 KB                                                             | 1M connections need about 10 to 50 GB; a tuned server holds 100,000 to 1M                        |
| PostgreSQL connections                                       | One OS process per connection, several MB each; practical limit a few hundred | Needs a connection pooler (PgBouncer) once there are many app instances                          |

The database-connection trap: 15 API nodes x a pool of 20 connections = 300 connections, which is fine.  
Scaling to 100 nodes makes it 2,000, which exceeds what PostgreSQL handles well.  
Size pools small (HikariCP's guidance starts near 2 x CPU cores of the database) and put a pooler in front of the database.

---

## 08. Availability math (A3.08)

### 08.01 Nines to downtime

Full table in A1, section 02.04. The three to remember:

| SLO     | Downtime per year | Downtime per 30 days |
| ------- | ----------------- | -------------------- |
| 99.9%   | 8.77 hours        | 43.2 minutes         |
| 99.99%  | 52.6 minutes      | 4.32 minutes         |
| 99.999% | 5.26 minutes      | 26 seconds           |

Quick method: each extra nine divides downtime by 10. 99.9% is about 9 hours a year, so 99.99% is about 1 hour.

### 08.02 Series and parallel

| Arrangement                     | Formula                                                | Example                               |
| ------------------------------- | ------------------------------------------------------ | ------------------------------------- |
| Series (all must work)          | A = A1 x A2 x ... x An                                 | 99.9% x 99.9% = 99.8%                 |
| Parallel (any 1 of n is enough) | A = 1 - (1 - a)^n                                      | Two 99% replicas give 99.99%          |
| k of n (quorum)                 | Sum over i = k to n of C(n, i) x a^i x (1 - a)^(n - i) | 2 of 3 at 99% each gives about 99.97% |

C(n, i) is the binomial coefficient: the number of ways to choose i items from n.

Caveats that make real numbers worse than the formulas:

- **Independence is assumed.** Replicas in the same zone, running the same build, or sharing a config push fail together (correlated failures). Spread replicas across zones and stagger deploys.
- **Failover is not instant.** Detection plus promotion takes seconds to minutes, and that time counts as downtime.
- **Failover logic itself can fail.** Test it regularly (Part H covers chaos testing).

### 08.03 Composite example

A request passes through a load balancer pair, an app tier, and a database with automatic failover.

| Tier           | Arrangement                             | Availability                  |
| -------------- | --------------------------------------- | ----------------------------- |
| Load balancers | 2 in parallel, 99.9% each               | 1 - 0.001^2 = 99.9999%        |
| App servers    | 3 in parallel, 99.5% each               | 1 - 0.005^3 = about 99.99999% |
| Database       | Primary with failover, 99.95% as a unit | 99.95%                        |
| End to end     | Series of the three                     | About 99.95%                  |

Lesson: the weakest serial component sets the ceiling. Adding a fourth app server changes nothing; improving the database tier is the only lever here.

### 08.04 Code: series, parallel, k of n

Java:

```java
public final class Availability {

    private Availability() {}

    // All components must work: A1 x A2 x ... x An.
    public static double serial(double... parts) {
        double a = 1.0;
        for (double p : parts) {
            a *= p;
        }
        return a;
    }

    // Any one of n independent replicas is enough: 1 - (1 - a)^n.
    public static double parallel(double a, int n) {
        return 1.0 - Math.pow(1.0 - a, n);
    }

    // At least k of n independent replicas must work (e.g. a majority quorum).
    public static double kOfN(double a, int k, int n) {
        double total = 0.0;
        for (int i = k; i <= n; i++) {
            total += binomial(n, i) * Math.pow(a, i) * Math.pow(1.0 - a, n - i);
        }
        return total;
    }

    private static double binomial(int n, int k) {
        double r = 1.0;
        for (int i = 1; i <= k; i++) {
            r = r * (n - k + i) / i;
        }
        return r;
    }
}

// parallel(0.99, 2)                                          -> 0.9999
// kOfN(0.99, 2, 3)                                           -> about 0.999702
// serial(parallel(0.999, 2), parallel(0.995, 3), 0.9995)     -> about 0.999499
```

Rust:

```rust
/// All components must work: A1 x A2 x ... x An.
pub fn serial(parts: &[f64]) -> f64 {
    parts.iter().product()
}

/// Any one of n independent replicas is enough: 1 - (1 - a)^n.
pub fn parallel(a: f64, n: i32) -> f64 {
    1.0 - (1.0 - a).powi(n)
}

/// At least k of n independent replicas must work (e.g. a majority quorum).
pub fn k_of_n(a: f64, k: u32, n: u32) -> f64 {
    (k..=n)
        .map(|i| binomial(n, i) * a.powi(i as i32) * (1.0 - a).powi((n - i) as i32))
        .sum()
}

fn binomial(n: u32, k: u32) -> f64 {
    (1..=k).fold(1.0, |r, i| r * f64::from(n - k + i) / f64::from(i))
}

// parallel(0.99, 2)                                          -> 0.9999
// k_of_n(0.99, 2, 3)                                         -> about 0.999702
// serial(&[parallel(0.999, 2), parallel(0.995, 3), 0.9995])  -> about 0.999499
```

---

## 09. Estimation in a design interview

Budget: 3 to 5 minutes, right after requirements (Part P, step 02).

| Do                                                              | Avoid                                 |
| --------------------------------------------------------------- | ------------------------------------- |
| Say the assumptions aloud, then compute                         | Silent arithmetic                     |
| Round hard: 86,400 to 100,000, 0.9 to 1                         | Exact long division                   |
| Compute QPS (average and peak), storage, bandwidth, cache size  | Numbers that change no decision       |
| Name the decision each number drives ("174k reads/s, so a CDN") | Leaving numbers unused                |
| Sanity-check against known systems                              | Accepting a number that is 1,000x off |

Cheat sheet to know cold:

| Fact                                          | Value                        |
| --------------------------------------------- | ---------------------------- |
| Seconds per day                               | 86,400 (round to 10^5)       |
| Seconds per year                              | About 3.15 x 10^7            |
| 1M requests/day                               | About 12/s                   |
| 1B requests/day                               | About 12k/s                  |
| RAM reference vs SSD read vs cross-region RTT | 100 ns vs 100 us vs 100 ms   |
| 1 Gbps                                        | 125 MB/s                     |
| 99.9% / 99.99% per year                       | About 9 hours / about 1 hour |
| Two independent 99% replicas                  | 99.99%                       |

---

## 10. Exercises with answers

### 10.01 Social posting service

**Question:**  
200M DAU. Each user posts 2 short posts per day and reads 100.  
A post is 300 B of text plus 200 B of metadata; 10% of posts carry a 1 MB media file. Peak factor 2.  
Compute write and read QPS (average and peak), text storage over 5 years with 3 replicas, and media storage per day and per year.

**Answer:**

| Quantity                  | Calculation          | Result                                        |
| ------------------------- | -------------------- | --------------------------------------------- |
| Posts per day             | 200M x 2             | 400M                                          |
| Write QPS                 | 400M / 86,400        | About 4,600/s average, about 9,300/s peak     |
| Reads per day             | 200M x 100           | 20B                                           |
| Read QPS                  | 20B / 86,400         | About 231,000/s average, about 463,000/s peak |
| Text per day              | 400M x 500 B         | 200 GB                                        |
| Text, 5 years, 3 replicas | 200 GB x 365 x 5 x 3 | About 1.1 PB                                  |
| Media per day             | 40M x 1 MB           | 40 TB                                         |
| Media per year            | 40 TB x 365          | About 14.6 PB                                 |

Decisions: reads at 463k/s need precomputed timelines and heavy caching; text needs a sharded store; media goes to an object store behind a CDN.

### 10.02 Cache for the URL shortener

**Question:**  
The A1 URL shortener serves about 3,800 redirects/s on average, and each mapping is about 500 B.  
Size a cache with the 80/20 rule, treating the daily redirect count as the item count (the standard worst case).

**Answer:**

| Step                                        | Value                              |
| ------------------------------------------- | ---------------------------------- |
| Redirects per day                           | 3,800 x 86,400 = about 330M        |
| Hot 20%                                     | About 66M items                    |
| Size at 500 B                               | About 33 GB                        |
| With Redis overhead, a replica and headroom | About 80 to 100 GB of RAM in total |

This is one Redis primary with a replica on large-memory nodes, or a small cluster of 3 primaries for headroom.  
The real distinct-link count per day is far lower than 330M, so this is an upper bound.

### 10.03 Availability with an external provider

**Question:**  
A checkout service runs 2 app instances (99.5% each). It depends in series on an auth service (99.95%), a database (99.99%) and a payment provider (99.9%).  
Compute end-to-end availability and yearly downtime. What single change helps most?

**Answer:**

| Component                | Availability                                      |
| ------------------------ | ------------------------------------------------- |
| App tier (2 in parallel) | 1 - 0.005^2 = 99.9975%                            |
| Auth                     | 99.95%                                            |
| Database                 | 99.99%                                            |
| Payment provider         | 99.9%                                             |
| End to end (product)     | About 99.84%, about 14 hours of downtime per year |

The payment provider is the weakest link.  
Adding a second provider with automatic fallback makes that tier 1 - 0.001^2 = 99.9999%, and end to end rises to about 99.94% (about 5.5 hours per year).  
Auth then becomes the weakest link.

### 10.04 WebSocket fleet

**Question:**  
A chat service holds 10M concurrent WebSocket connections at 30 KB each.  
Servers have 64 GB of usable RAM and must stay under 60% memory.  
For blast radius (the share of users hit when one server fails), cap each server at 500,000 connections.  
The fleet must survive losing one of 3 zones. How many servers?

**Answer:**

| Check             | Calculation                                                                  | Servers          |
| ----------------- | ---------------------------------------------------------------------------- | ---------------- |
| Memory per server | 64 GB x 0.6 = 38.4 GB, so about 1.28M connections                            | 10M / 1.28M = 8  |
| Blast-radius cap  | 10M / 500,000                                                                | 20               |
| Zone loss         | 20 servers must remain after losing one zone, so 20 must be 2/3 of the fleet | 30 (10 per zone) |

Answer: 30 servers. The binding constraint is the blast-radius cap combined with zone loss, not memory.  
That is common: the limiting number is rarely the first one computed.

### 10.05 Latency floor

**Question:**  
A user request in US East makes 3 sequential calls to a service in Europe (80 ms round trip each) and 5 sequential database queries in the local datacenter (about 1 ms each).  
Estimate the latency floor and propose fixes.

**Answer:** 3 x 80 ms + 5 x 1 ms = about 245 ms before any processing. If each cross-region call opens a new TLS 1.3 connection, add 2 more round trips each (TCP plus TLS), giving about 725 ms.

Fixes, in order of impact:

01. Remove the cross-region calls from the request path: replicate the needed data into US East, or cache it locally.
02. If a call must stay, make the 3 calls in parallel (about 80 ms instead of 240 ms) and reuse pooled connections.
03. Batch the 5 database queries into one or two (5 ms becomes 1 to 2 ms; small, but free).

### 10.06 Video egress

**Question:**  
A live streaming service has 1M concurrent viewers at 5 Mbps each.  
What is total egress, and how much data is served per hour?

**Answer:**

| Quantity    | Calculation      | Result       |
| ----------- | ---------------- | ------------ |
| Egress rate | 1M x 5 Mbps      | 5 Tbps       |
| In bytes    | 5 Tbps / 8       | 625 GB/s     |
| Per hour    | 625 GB/s x 3,600 | 2.25 PB/hour |

No origin can serve 5 Tbps. A multi-CDN setup is mandatory, and bitrate (adaptive bitrate ladders, efficient codecs such as AV1) is the main cost lever.

---
