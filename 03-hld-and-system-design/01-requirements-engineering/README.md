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

# A1. Requirements Engineering

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. Functional vs non-functional requirements (A1.01)](#01-functional-vs-non-functional-requirements-a101)
  - [01.01 The distinction](#0101-the-distinction)
  - [01.02 Writing functional requirements crisply](#0102-writing-functional-requirements-crisply)
  - [01.03 Writing non-functional requirements measurably](#0103-writing-non-functional-requirements-measurably)
  - [01.04 Scoping to 3 to 5 core use cases](#0104-scoping-to-3-to-5-core-use-cases)
- [02. Quality attributes (A1.02)](#02-quality-attributes-a102)
  - [02.01 Terms used in this section](#0201-terms-used-in-this-section)
  - [02.02 Definitions, metrics, levers](#0202-definitions-metrics-levers)
  - [02.03 Availability vs reliability vs durability](#0203-availability-vs-reliability-vs-durability)
  - [02.04 Nines and downtime budgets](#0204-nines-and-downtime-budgets)
  - [02.05 Consistency levels you will name in requirements](#0205-consistency-levels-you-will-name-in-requirements)
  - [02.06 Attributes conflict](#0206-attributes-conflict)
- [03. Read/write ratio, access patterns, data shape, growth (A1.03)](#03-readwrite-ratio-access-patterns-data-shape-growth-a103)
  - [03.01 Read/write ratio](#0301-readwrite-ratio)
  - [03.02 Access patterns](#0302-access-patterns)
  - [03.03 Data shape](#0303-data-shape)
  - [03.04 Data growth](#0304-data-growth)
- [04. Users, regions, peak vs average, burst factor (A1.04)](#04-users-regions-peak-vs-average-burst-factor-a104)
  - [04.01 Users](#0401-users)
  - [04.02 Regions](#0402-regions)
  - [04.03 Peak vs average, and burst factor](#0403-peak-vs-average-and-burst-factor)
- [05. Non-goals, assumptions, constraints (A1.05)](#05-non-goals-assumptions-constraints-a105)
- [06. Requirements in a design interview](#06-requirements-in-a-design-interview)
- [07. Worked example: URL shortener requirements sheet](#07-worked-example-url-shortener-requirements-sheet)
  - [07.01 Functional (core)](#0701-functional-core)
  - [07.02 Scale](#0702-scale)
  - [07.03 Non-functional](#0703-non-functional)
  - [07.04 Non-goals and assumptions](#0704-non-goals-and-assumptions)
  - [07.05 What already falls out](#0705-what-already-falls-out)
- [08. Anti-patterns](#08-anti-patterns)
- [09. Exercises](#09-exercises)
- [10. Exercise answers](#10-exercise-answers)
  - [10.01 Payment authorisation API NFRs](#1001-payment-authorisation-api-nfrs)
  - [10.02 Ride-hailing core use cases](#1002-ride-hailing-core-use-cases)
  - [10.03 Chat system numbers](#1003-chat-system-numbers)
  - [10.04 Consistency levels](#1004-consistency-levels)
  - [10.05 News feed assumptions](#1005-news-feed-assumptions)

---

## 00. Terms used throughout

| Term                       | Meaning                                                                                                     |
| -------------------------- | ----------------------------------------------------------------------------------------------------------- |
| Requirement                | A statement of something the system must do or a property it must have, verifiable by a test or measurement |
| Stakeholder                | Anyone whose needs constrain the system: end users, operators, security, finance, regulators                |
| Actor                      | A person or external system that interacts with the system under design                                     |
| Use case                   | One goal an actor achieves through the system, e.g. "a user shortens a URL"                                 |
| Functional requirement     | What the system does: a behaviour, input to output                                                          |
| Non-functional requirement | How well the system does it: a measurable property of the whole, e.g. latency or availability               |
| Quality attribute          | The architecture name for a non-functional property (availability, latency, ...)                            |
| Constraint                 | A fixed decision imposed from outside: budget, stack, regulation, deadline                                  |
| SLI                        | Service Level Indicator: a measured quantity, e.g. fraction of requests served under 200 ms                 |
| SLO                        | Service Level Objective: a target for an SLI over a window, e.g. 99.9% over 28 days                         |
| SLA                        | Service Level Agreement: a contractual SLO with penalties; always looser than the internal SLO              |
| Error budget               | 1 minus SLO: the failure you are allowed to spend, e.g. 0.1% of requests                                    |

Why requirements engineering matters to an architect: every component in the final design must trace back to a requirement.  
If you cannot say which requirement breaks when a box is removed, the box is unjustified. Requirements are the ledger the design is audited against.

---

## 01. Functional vs non-functional requirements (A1.01)

### 01.01 The distinction

| Aspect               | Functional                          | Non-functional                                    |
| -------------------- | ----------------------------------- | ------------------------------------------------- |
| Answers              | What does it do?                    | How well, how much, under what conditions?        |
| Scope                | One feature or use case             | Cross-cutting, applies to the whole system        |
| Verified by          | Functional test: input gives output | Measurement under load, failure injection, audit  |
| Drives               | API, data model                     | Topology, replication, caching, datastore choice  |
| Typical failure mode | Missing feature                     | System works on a laptop, collapses in production |

Key architect insight: functional requirements rarely decide the architecture.  
A URL shortener at 10 QPS and at 1M QPS has identical functional requirements and completely different designs.  
Non-functional requirements are what make it a design problem.

### 01.02 Writing functional requirements crisply

Use actor + verb + object, one behaviour per line. A useful template is EARS (Easy Approach to Requirements Syntax, from Rolls-Royce):

| EARS form          | Pattern                         | Example                                                                         |
| ------------------ | ------------------------------- | ------------------------------------------------------------------------------- |
| Ubiquitous         | The system shall ...            | The system shall store each short code to long URL mapping.                     |
| Event-driven       | When ..., the system shall ...  | When a client requests a short code, the system shall redirect to the long URL. |
| Unwanted behaviour | If ..., the system shall ...    | If the short code does not exist, the system shall return 404.                  |
| State-driven       | While ..., the system shall ... | While a link is expired, the system shall return 410 Gone.                      |

### 01.03 Writing non-functional requirements measurably

"Fast" and "highly available" are not requirements. A measurable NFR has six parts:

| Part              | Example                                        |
| ----------------- | ---------------------------------------------- |
| Metric            | Redirect latency                               |
| Statistic         | p99 (99% of requests are at or below this)     |
| Target            | 50 ms                                          |
| Load condition    | At 12,000 requests per second                  |
| Measurement point | At the load balancer, excluding client network |
| Window            | Rolling 28 days                                |

Result: "Redirect p99 latency at most 50 ms at 12k RPS, measured at the load balancer, over a rolling 28 days."

The SEI quality attribute scenario (from Bass, Clements, Kazman) is the formal version, with six parts: source, stimulus, environment, artifact, response, response measure.

Example: "A zone (source) fails (stimulus) during peak traffic (environment); the redirect service (artifact) fails over to the surviving zones (response) with no more than 30 s of elevated errors (response measure)."

### 01.04 Scoping to 3 to 5 core use cases

A real system has hundreds of use cases. A design (or a 45-minute interview) can carry 3 to 5. Pick them by two axes:

| Axis                 | Question                                                           |
| -------------------- | ------------------------------------------------------------------ |
| Business value       | Does the product fail without it?                                  |
| Architectural impact | Does it introduce a new load path, datastore, or consistency need? |

Keep use cases that are high on both.  
Drop or defer the rest, and say so out loud (that becomes a non-goal, section 05).  
A use case that is high-value but adds no new load path (e.g. "edit profile") is assumed, not designed.

Prioritise with MoSCoW: Must, Should, Could, Won't (this time). "Won't" is the non-goal list.

Example, a news feed:

| Use case             | Value  | Architectural impact              | Decision |
| -------------------- | ------ | --------------------------------- | -------- |
| Publish a post       | High   | Write path, fan-out               | Core     |
| Read home feed       | High   | Hot read path, ranking, caching   | Core     |
| Follow a user        | High   | Social graph, changes fan-out set | Core     |
| Like a post          | Medium | High-write counter, hot keys      | Core     |
| Edit profile picture | Low    | Blob storage, CDN, nothing new    | Assume   |
| Direct messages      | Medium | Entirely separate system          | Non-goal |

---

## 02. Quality attributes (A1.02)

### 02.01 Terms used in this section

- **Percentile (pNN):** the value below which NN% of samples fall. p99 = 200 ms means 1 in 100 requests is slower. Averages hide the slow tail, so NFRs use percentiles. Deepened in A2.02.
- **MTBF / MTTR:** mean time between failures; mean time to recovery. Availability = MTBF / (MTBF + MTTR). Architects usually win more by cutting MTTR than by raising MTBF.
- **RPO (Recovery Point Objective):** maximum data loss tolerated, measured in time. RPO 0 means no acknowledged write may be lost, which forces synchronous replication.
- **RTO (Recovery Time Objective):** maximum time to restore service after a disaster.
- **Single point of failure (SPOF):** a component whose failure takes the system down.

### 02.02 Definitions, metrics, levers

| Attribute    | Definition                                                                | How it is stated                              | Main design levers                                    |
| ------------ | ------------------------------------------------------------------------- | --------------------------------------------- | ----------------------------------------------------- |
| Availability | Fraction of time (or of requests) the system serves correct responses     | 99.9% of requests succeed over 28 days        | Redundancy, failover, removing SPOFs                  |
| Reliability  | Probability the system operates correctly for a period without failure    | MTBF                                          | Fault tolerance, testing, safe deploys                |
| Scalability  | Ability to absorb more load by adding resources at near-proportional cost | Handles 10x load with about 10x nodes         | Statelessness, partitioning, async processing         |
| Latency      | Time to serve one request                                                 | p99 at most 200 ms at stated load             | Caching, locality, fewer hops, precomputation         |
| Throughput   | Work completed per unit time                                              | 50k writes/s, 2 GB/s ingest                   | Parallelism, batching, partitioning                   |
| Durability   | Probability acknowledged data is not lost                                 | 11 nines per object per year; RPO 0           | Replication, sync vs async commit, backups            |
| Consistency  | The guarantee about what a read returns after a write                     | Read-your-writes; staleness at most 1 s       | Replication mode, quorum, single leader               |
| Security     | Confidentiality, integrity, availability of data and actions              | Authn on all endpoints, PII encrypted at rest | Authn/authz, encryption, isolation, audit             |
| Cost         | Money to build and run, per unit of value                                 | At most $0.10 per 1,000 requests              | Right-sizing, storage tiering, managed vs self-hosted |
| Operability  | Ease of deploying, observing, debugging, and recovering the system        | Rollback in under 5 min; MTTR under 30 min    | Observability, automation, simple topology            |

### 02.03 Availability vs reliability vs durability

These are confused constantly.

| Attribute    | Question it answers                         | Counter-example                                                              |
| ------------ | ------------------------------------------- | ---------------------------------------------------------------------------- |
| Availability | Is it answering right now?                  | A system that restarts every hour for 1 s is highly available but unreliable |
| Reliability  | Does it keep working correctly over time?   | Includes returning correct data, not just any response                       |
| Durability   | Once I was told "saved", is it still there? | A system can be down (unavailable) yet durable (no data lost)                |

### 02.04 Nines and downtime budgets

| SLO     | Per year  | Per month (30.44 d) | Per week | What it typically needs                      |
| ------- | --------- | ------------------- | -------- | -------------------------------------------- |
| 99%     | 3.65 days | 7.31 h              | 1.68 h   | Single instance, manual recovery             |
| 99.9%   | 8.77 h    | 43.8 min            | 10.1 min | Redundant instances, one zone failure OK     |
| 99.95%  | 4.38 h    | 21.9 min            | 5.04 min | Multi-zone, automated failover               |
| 99.99%  | 52.6 min  | 4.38 min            | 1.01 min | Multi-zone, no manual steps in recovery path |
| 99.999% | 5.26 min  | 26.3 s              | 6.05 s   | Multi-region active-active, rare and costly  |

Two rules worth memorising:

- **Serial dependencies multiply:** availability of A then B = A x B. Three 99.9% services in series give about 99.7%. Your SLO cannot exceed the product of your hard dependencies.
- **Each extra nine costs roughly 10x** in engineering and infrastructure. Ask what the business loses per minute down before asking for more nines.

A small helper, Java first:

```java
import java.time.Duration;

public record Slo(double target, Duration window) {

    public Slo {
        if (target <= 0.0 || target >= 1.0) {
            throw new IllegalArgumentException("target must be in (0, 1)");
        }
    }

    public Duration downtimeBudget() {
        long millis = Math.round(window.toMillis() * (1.0 - target));
        return Duration.ofMillis(millis);
    }

    public static double serial(double... availabilities) {
        double product = 1.0;
        for (double a : availabilities) {
            product *= a;
        }
        return product;
    }
}

// new Slo(0.999, Duration.ofDays(28)).downtimeBudget()  -> PT40M19.2S
// Slo.serial(0.999, 0.999, 0.999)                       -> about 0.997003
```

Rust:

```rust
use std::time::Duration;

pub struct Slo {
    target: f64,
    window: Duration,
}

impl Slo {
    pub fn new(target: f64, window: Duration) -> Result<Self, String> {
        if target <= 0.0 || target >= 1.0 {
            return Err("target must be in (0, 1)".into());
        }
        Ok(Self { target, window })
    }

    pub fn downtime_budget(&self) -> Duration {
        self.window.mul_f64(1.0 - self.target)
    }
}

pub fn serial(availabilities: &[f64]) -> f64 {
    availabilities.iter().product()
}

// Slo::new(0.999, Duration::from_secs(28 * 86_400))?.downtime_budget()  -> about 2419.2 s
// serial(&[0.999, 0.999, 0.999])                                         -> about 0.997003
```

### 02.05 Consistency levels you will name in requirements

Stated here only at requirement level; mechanics come in Part E.

| Level                 | Guarantee to the reader                                    | Example need                    |
| --------------------- | ---------------------------------------------------------- | ------------------------------- |
| Strong (linearizable) | Every read sees the latest acknowledged write, system-wide | Account balance, inventory      |
| Read-your-writes      | A user always sees their own writes; others may lag        | Profile edits, own posts        |
| Monotonic reads       | A user never sees data go backwards in time                | Feed scrolling, comment threads |
| Bounded staleness     | Reads lag writes by at most a stated time or version count | Leaderboards, view counts       |
| Eventual              | Replicas converge if writes stop; no bound stated          | Like counts, analytics          |

Requirement form: "Balance reads are strongly consistent; feed reads are eventually consistent with staleness at most 5 s."  
Mixed consistency per data type is normal and is an architect-level answer.

### 02.06 Attributes conflict

| Push this up                  | Usually costs                                          |
| ----------------------------- | ------------------------------------------------------ |
| Strong consistency            | Latency (coordination), availability during partitions |
| More nines of availability    | Cost, complexity, sometimes consistency                |
| Durability (sync replication) | Write latency                                          |
| Low latency via caching       | Freshness (staleness), cost of memory                  |
| Security (checks, encryption) | Latency, operability                                   |
| Lower cost                    | Headroom, hence latency and availability under load    |

The architect's job is not to maximise every attribute. It is to rank them for this system, state the ranking explicitly, and accept the costs.  
ISO/IEC 25010 is the standard catalogue of quality characteristics if you want a checklist beyond these ten.

---

## 03. Read/write ratio, access patterns, data shape, growth (A1.03)

### 03.01 Read/write ratio

The ratio of read requests to write requests. It is the single number that most shapes the topology.

| Ratio (R:W)    | Example systems                       | Design consequence                                               |
| -------------- | ------------------------------------- | ---------------------------------------------------------------- |
| 100:1 and up   | URL shortener, product catalogue, CDN | Cache aggressively, read replicas, precompute, denormalise       |
| About 10:1     | Social feed, e-commerce orders        | Cache plus replicas; choose fan-out on write vs on read          |
| About 1:1      | Chat, collaborative editing           | Balance both paths; partition by conversation or document        |
| 1:10 and below | Metrics, logs, IoT telemetry, audit   | Append-only log storage, batching, LSM-tree stores, downsampling |

Ask for the ratio per use case, not per system. A feed is read-heavy, but "like" counters on the same system are write-heavy.

### 03.02 Access patterns

An access pattern is one specific query the system must answer, stated as input, output, frequency, and latency target.  
Datastores are chosen by access pattern, not by entity.

| Pattern             | Example                          | What it pushes you toward                              |
| ------------------- | -------------------------------- | ------------------------------------------------------ |
| Point lookup by key | Short code to long URL           | Key-value store, hash partitioning, cache              |
| Range scan          | Messages in a chat, newest first | Sorted keys, wide-column or B-tree, range partitioning |
| Fan-out read        | Home feed from 500 followees     | Precomputed timelines (fan-out on write)               |
| Aggregation         | Clicks per link per day          | Stream processing, OLAP column store                   |
| Full-text search    | Search products by words         | Inverted index (Elasticsearch, OpenSearch)             |
| Graph traversal     | Friends of friends               | Graph store or adjacency lists with caching            |
| Geospatial          | Drivers within 2 km              | Geohash, quadtree, S2 cells                            |

Write each core access pattern as one line: "Get long URL by short code; 12k/s peak; p99 at most 10 ms at the store." That line later becomes the datastore decision.

### 03.03 Data shape

| Property      | Question to ask                                 | Why it matters                                        |
| ------------- | ----------------------------------------------- | ----------------------------------------------------- |
| Record size   | Typical and max bytes per record?               | Storage, memory for cache, network per request        |
| Structure     | Relational, document, blob, time series, graph? | Datastore family                                      |
| Relationships | Joins needed? Across which entities?            | Whether you can partition without cross-shard queries |
| Mutability    | Append-only, update-in-place, or immutable?     | Immutable data is trivially cacheable and replicable  |
| Cardinality   | How many distinct keys?                         | Index size, partition count                           |
| Skew          | Is access uniform or concentrated (hot keys)?   | Hot partitions, need for key splitting or caching     |
| Temperature   | How fast does data go cold?                     | Tiered storage: SSD for hot, object store for cold    |

Skew needs its own note. Real access usually follows a power law (Zipf distribution): a small fraction of keys gets most traffic.  
A celebrity post or a viral link turns one partition into a hotspot regardless of how many partitions exist.  
Name the hot-key risk during requirements.

### 03.04 Data growth

Ask three things: write rate, record size, and retention (how long data must be kept, and whether it must be deleted).

Growth = writes per day x record size x retention, then multiply by replication factor and index overhead (often 1.2 to 2x).

Example: 3.3M records/day x 500 B = about 1.65 GB/day, about 600 GB/year raw, about 3 TB over 5 years, about 9 TB with 3 replicas. Full estimation drills live in A3.

Retention is also a legal question.  
GDPR (EU General Data Protection Regulation) gives users a right to erasure of their personal data, which makes "delete everywhere, including backups" a functional requirement.

---

## 04. Users, regions, peak vs average, burst factor (A1.04)

### 04.01 Users

| Term             | Meaning                                                                               |
| ---------------- | ------------------------------------------------------------------------------------- |
| DAU / MAU        | Daily / monthly active users. DAU/MAU ratio ("stickiness") is often 0.2 to 0.6        |
| Concurrent users | Users active at the same instant; drives connection count, not QPS directly           |
| QPS / RPS        | Queries or requests per second arriving at the system                                 |
| Client types     | Browsers, mobile apps, partner APIs, internal batch jobs; each has different patterns |

Concurrency and throughput are linked by Little's Law: L = lambda x W.

- L is the average number of requests in the system.
- lambda is the arrival rate.
- W is the average time each request spends in the system.

At 10,000 RPS and 200 ms per request, 2,000 requests are in flight at any moment. This sizes thread pools, connection pools, and WebSocket servers.

Ask who the clients are. Machine clients (other services, partners) retry aggressively and can produce traffic no human population would.

### 04.02 Regions

| Question                           | Why it matters                                                                                                 |
| ---------------------------------- | -------------------------------------------------------------------------------------------------------------- |
| Where are users?                   | Light in fibre travels about 200 km per ms. Mumbai to US East round trip is about 200 ms; no design removes it |
| Single or multi-region?            | Multi-region multiplies cost and forces a cross-region consistency decision                                    |
| Data residency laws?               | GDPR, India DPDP Act, etc. may require data to stay in a region; this constrains replication                   |
| Must a region failure be survived? | Drives active-passive vs active-active (Part H)                                                                |

### 04.03 Peak vs average, and burst factor

- **Average QPS** = total daily requests / 86,400 (seconds per day).
- **Peak factor** = peak-hour QPS / average QPS. Typically 2 to 3 for a single-region consumer product, because usage follows a daily cycle (called diurnal). Lower (about 1.5) for global products, where time zones flatten the curve.
- **Burst factor** = short-window (1 s to 1 min) peak / peak-hour QPS. Driven by events: flash sales, ticket drops, push notifications sent to everyone at once, a viral link. 10x to 100x is realistic.

Why separate peak from burst: peak is predictable and handled with capacity plus headroom.  
Bursts arrive faster than autoscaling reacts (new instances take minutes), so they are handled by:

- Buffering with queues.
- Rate limiting.
- Load shedding: rejecting excess requests early and cheaply.
- Pre-warming capacity before known events.

Sizing rule: provisioned capacity = average x peak factor x headroom.  
Headroom (typically 1.3 to 1.5) covers losing one zone or node and keeps utilisation below the point where latency climbs.  
Bursts above that are absorbed or shed, not provisioned for.

A related failure is the thundering herd: many clients retry or reconnect at the same moment (after an outage or a cache expiry).  
Requirements should state client retry behaviour.  
The design answer is jittered exponential backoff (random spread on retry delays) and request coalescing (many identical in-flight requests served by one backend call).

---

## 05. Non-goals, assumptions, constraints (A1.05)

| Item       | Definition                                                                | Example                                          |
| ---------- | ------------------------------------------------------------------------- | ------------------------------------------------ |
| Non-goal   | Something deliberately out of scope for this design                       | "No analytics dashboard; only a raw click count" |
| Assumption | Something taken as true without verification, which the design depends on | "Long URLs are under 2 KB"                       |
| Constraint | A fixed external limit you cannot negotiate                               | "Must run on AWS; team of 4; launch in 3 months" |

Why each matters:

- **Non-goals** protect the design from scope creep and protect you in an interview from being judged on what you chose not to build. Saying "spam detection is out of scope, I will leave a hook for it" is a strong signal; silently ignoring it is a weak one.
- **Assumptions** are risks in disguise. Record each with what changes if it is wrong. "Assume links are immutable. If edits are needed, caches need invalidation and the CDN TTL drops from days to seconds."
- **Constraints** cut the solution space before design starts. "Must use Postgres" removes half the datastore discussion.

A good assumption log:

| Assumption                   | Confidence | If wrong                                                |
| ---------------------------- | ---------- | ------------------------------------------------------- |
| Read/write ratio about 100:1 | Medium     | At 10:1, cache hit rate falls and DB replicas must grow |
| Links never edited           | High       | Need cache invalidation; CDN TTL drops                  |
| Single region is enough      | Low        | Multi-region replication; consistency decision reopens  |

---

## 06. Requirements in a design interview

Budget: 5 to 8 minutes. Ask only questions whose answers change the design, in this order:

| Step | Ask                                                      | Changes                         |
| ---- | -------------------------------------------------------- | ------------------------------- |
| 01   | Who are the users and what are the 3 to 5 core actions?  | Use cases, API surface          |
| 02   | How many DAU, actions per user per day, growth expected? | QPS, storage, partitioning      |
| 03   | Read/write ratio per use case; key access patterns?      | Caching, replicas, datastore    |
| 04   | Latency and availability targets per path?               | Sync vs async, redundancy level |
| 05   | Consistency needs per data type?                         | Replication mode, transactions  |
| 06   | Regions, residency, must a region failure be survived?   | Single vs multi-region          |
| 07   | Anything known to be out of scope?                       | Non-goals                       |

If the interviewer says "you decide", state a number and a reason, then move on: "I will assume 100M DAU and 99.99% for redirects, because downtime breaks every shared link."

Filler questions that do not change the design: "which language?", "which cloud?", "do we need logging?" (always yes). Avoid them.

Close the step by writing the summary on the board: core use cases, numeric NFRs, non-goals.  
This is what the Part P rubric line "scope pinned, non-functional targets numeric, non-goals named" checks.

---

## 07. Worked example: URL shortener requirements sheet

### 07.01 Functional (core)

01. A client submits a long URL and receives a 7-character short code.
02. When a client requests a short code, the system redirects (HTTP 301 or 302) to the long URL.
03. If the code does not exist or is expired, the system returns 404 or 410.
04. Links expire after a default of 5 years; a custom expiry may be set at creation.

### 07.02 Scale

| Quantity         | Value                                                |
| ---------------- | ---------------------------------------------------- |
| New links        | 100M per month: about 38/s average, about 120/s peak |
| Read/write ratio | 100:1: about 3,800/s average, about 12k/s peak       |
| Burst            | Viral link: 10x peak on a single key                 |
| Record size      | About 500 B                                          |
| Storage, 5 years | About 3 TB raw, about 9 TB with 3 replicas           |
| Key space        | Base62, 7 chars = 62^7, about 3.5 trillion codes     |

### 07.03 Non-functional

| Attribute    | Target                                                                    |
| ------------ | ------------------------------------------------------------------------- |
| Availability | Redirect 99.99%; create 99.9% (redirect failure breaks every shared link) |
| Latency      | Redirect p99 at most 50 ms server-side; create p99 at most 300 ms         |
| Durability   | RPO 0 for acknowledged links                                              |
| Consistency  | Read-your-writes for the creator; others may see 404 for at most 1 s      |
| Security     | Rate limit creation per API key; reject known malicious domains           |

### 07.04 Non-goals and assumptions

- **Non-goals:** custom domains, link editing, analytics beyond a raw click count, user accounts beyond API keys.
- **Assumptions:** links are immutable; single region at launch; long URLs at most 2 KB.

### 07.05 What already falls out

- Immutability plus 100:1 means cache everything with long TTLs.
- The 10x single-key burst means a CDN or in-process cache in front of the store.
- RPO 0 means synchronous replication on the write path, which is affordable because writes are only 120/s.

---

## 08. Anti-patterns

- Adjectives instead of numbers: "scalable", "fast", "highly available".
- One availability target for the whole system instead of per path.
- System-wide strong consistency by default; it is expensive and usually unnecessary.
- Designing for average load; production fails at peak and burst.
- Gold-plating: five nines and multi-region for an internal tool.
- Spending 15 minutes on requirements in a 45-minute round.
- Unstated assumptions that the interviewer then attacks.

---

## 09. Exercises

01. Write measurable NFRs (all six parts from 01.03) for a payment authorisation API.
02. For a ride-hailing app, pick 4 core use cases from a list of 10 and justify each with the value and impact axes.
03. A chat system has 50M DAU, 40 messages sent per user per day, peak factor 3. Compute average and peak write QPS, and concurrent WebSocket connections assuming 20% of DAU are online at peak.
04. Name the consistency level you would require for: cart contents, product price, stock count at checkout, review star average.
05. Write three assumptions for a news feed with the "if wrong" column filled.

---

## 10. Exercise answers

### 10.01 Payment authorisation API NFRs

An authorisation is the step where the card network approves or declines a charge and places a hold on funds.

| Attribute    | Metric and statistic                      | Target                                                 | Load condition             | Measurement point | Window          |
| ------------ | ----------------------------------------- | ------------------------------------------------------ | -------------------------- | ----------------- | --------------- |
| Latency      | Authorisation p99                         | At most 300 ms, excluding card-network time            | 5,000 TPS                  | API gateway       | Rolling 28 days |
| Availability | Fraction of requests not failing with 5xx | 99.99%                                                 | Any load up to 5,000 TPS   | API gateway       | Rolling 28 days |
| Durability   | Acknowledged authorisations lost          | Zero (RPO 0)                                           | Any single zone failure    | Ledger store      | Continuous      |
| Consistency  | Duplicate charges from retries            | Zero; same idempotency key returns same result         | Client retries within 24 h | Idempotency store | Continuous      |
| Security     | Card data exposure                        | No raw card number stored outside the PCI-scoped vault | All traffic                | Audit             | Quarterly audit |

Points worth saying aloud: card-network latency is outside your control, so exclude it from your SLO and track it as a separate SLI.  
Idempotency (a retried request with the same key has the same effect as one request) is a correctness requirement, not an optimisation.

### 10.02 Ride-hailing core use cases

Candidate list of 10: request a ride, match a driver, track driver location live, pay at trip end, rate the driver, schedule a ride, apply a promo code, driver earnings dashboard, trip history, in-app chat.

| Use case                   | Value  | Architectural impact                                           | Decision |
| -------------------------- | ------ | -------------------------------------------------------------- | -------- |
| Request a ride             | High   | Entry write path, trip state machine                           | Core     |
| Match a driver             | High   | Geospatial index, low-latency matching, contention on a driver | Core     |
| Track driver location live | High   | Very high write rate (every 4 s per driver), push to rider     | Core     |
| Pay at trip end            | High   | External payment provider, idempotency, strong consistency     | Core     |
| Rate the driver            | Medium | Simple write, no new path                                      | Assume   |
| Trip history               | Medium | Read of stored trips, nothing new                              | Assume   |
| Schedule a ride            | Low    | Delayed job, reuses matching                                   | Non-goal |
| Promo codes                | Low    | Pricing rule, small table                                      | Non-goal |
| Driver earnings dashboard  | Low    | Analytics path                                                 | Non-goal |
| In-app chat                | Medium | Separate messaging system                                      | Non-goal |

### 10.03 Chat system numbers

| Quantity              | Calculation | Result          |
| --------------------- | ----------- | --------------- |
| Messages per day      | 50M x 40    | 2B              |
| Average write QPS     | 2B / 86,400 | About 23k/s     |
| Peak write QPS        | 23k x 3     | About 70k/s     |
| Concurrent WebSockets | 50M x 20%   | 10M connections |

Design consequence: at about 100k to 500k connections per gateway server, 10M connections need roughly 20 to 100 servers, before headroom.  
Connection count, not message QPS, sizes the gateway tier.

### 10.04 Consistency levels

| Data                    | Level                                  | Reason                                                             |
| ----------------------- | -------------------------------------- | ------------------------------------------------------------------ |
| Cart contents           | Read-your-writes                       | The user must see what they just added; others never read it       |
| Product price           | Bounded staleness (e.g. at most 1 min) | Display may lag briefly; checkout re-reads the authoritative price |
| Stock count at checkout | Strong                                 | Overselling the last unit is a business failure                    |
| Review star average     | Eventual                               | Nobody notices or cares if it lags by minutes                      |

### 10.05 News feed assumptions

| Assumption                                                               | Confidence | If wrong                                                                           |
| ------------------------------------------------------------------------ | ---------- | ---------------------------------------------------------------------------------- |
| Median user follows about 200 accounts; few accounts exceed 1M followers | Medium     | Celebrity fan-out explodes write cost; need hybrid fan-out (pull for celebrities)  |
| Feed may be up to 30 s stale                                             | High       | Need push updates and tighter replication; cache TTLs drop                         |
| Feed order is reverse-chronological at launch                            | Medium     | Ranking adds a scoring service and feature store; precomputed timelines lose value |

---
