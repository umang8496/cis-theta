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

# A2. Core Trade-off Vocabulary

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. Performance vs scalability (A2.01)](#01-performance-vs-scalability-a201)
  - [01.01 Definitions](#0101-definitions)
  - [01.02 Why adding nodes stops helping](#0102-why-adding-nodes-stops-helping)
  - [01.03 The trade-off](#0103-the-trade-off)
- [02. Latency vs throughput; percentiles and tail latency (A2.02)](#02-latency-vs-throughput-percentiles-and-tail-latency-a202)
  - [02.01 Definitions](#0201-definitions)
  - [02.02 Utilisation drives latency](#0202-utilisation-drives-latency)
  - [02.03 Batching: the explicit latency-for-throughput trade](#0203-batching-the-explicit-latency-for-throughput-trade)
  - [02.04 Percentiles](#0204-percentiles)
  - [02.05 Tail latency amplification](#0205-tail-latency-amplification)
  - [02.06 Code: nearest-rank percentile and fan-out probability](#0206-code-nearest-rank-percentile-and-fan-out-probability)
- [03. Availability vs consistency (A2.03)](#03-availability-vs-consistency-a203)
  - [03.01 CAP](#0301-cap)
  - [03.02 PACELC: the trade-off you pay every day](#0302-pacelc-the-trade-off-you-pay-every-day)
  - [03.03 Quorums: the knob between the two](#0303-quorums-the-knob-between-the-two)
  - [03.04 The architect's answer](#0304-the-architects-answer)
- [04. Vertical vs horizontal scaling (A2.04)](#04-vertical-vs-horizontal-scaling-a204)
- [05. Stateless vs stateful services (A2.05)](#05-stateless-vs-stateful-services-a205)
  - [05.01 Definitions](#0501-definitions)
  - [05.02 Where session state can live](#0502-where-session-state-can-live)
  - [05.03 When state must stay in the service](#0503-when-state-must-stay-in-the-service)
- [06. Push vs pull; sync vs async; batch vs stream (A2.06)](#06-push-vs-pull-sync-vs-async-batch-vs-stream-a206)
  - [06.01 Push vs pull](#0601-push-vs-pull)
  - [06.02 Sync vs async](#0602-sync-vs-async)
  - [06.03 Batch vs stream](#0603-batch-vs-stream)
- [07. Build vs buy; managed vs self-hosted (A2.07)](#07-build-vs-buy-managed-vs-self-hosted-a207)
  - [07.01 Terms](#0701-terms)
  - [07.02 Build vs buy](#0702-build-vs-buy)
  - [07.03 Managed vs self-hosted](#0703-managed-vs-self-hosted)
- [08. Using trade-offs in a design interview](#08-using-trade-offs-in-a-design-interview)
- [09. Exercises with answers](#09-exercises-with-answers)
  - [09.01 Utilisation and response time](#0901-utilisation-and-response-time)
  - [09.02 Fan-out tail](#0902-fan-out-tail)
  - [09.03 CP or AP](#0903-cp-or-ap)
  - [09.04 Sticky in-memory sessions](#0904-sticky-in-memory-sessions)
  - [09.05 Order flow: sync or async](#0905-order-flow-sync-or-async)
  - [09.06 Full-text search for a team of 6](#0906-full-text-search-for-a-team-of-6)

---

## 00. Terms used throughout

| Term              | Meaning                                                                                  |
| ----------------- | ---------------------------------------------------------------------------------------- |
| Load              | The work arriving at a system, usually requests per second                               |
| Capacity          | The maximum load a system sustains while still meeting its SLOs                          |
| Utilisation       | Fraction of time a resource (CPU, disk, thread) is busy; written as rho, between 0 and 1 |
| Service time      | Time a request spends actually being worked on                                           |
| Queueing delay    | Time a request spends waiting before work starts                                         |
| Response time     | Service time plus queueing delay plus network time; what the client sees                 |
| Node              | One machine or one process instance in a distributed system                              |
| Replica           | A copy of the same data held on another node                                             |
| Network partition | Some nodes can no longer exchange messages with others, while each side keeps running    |
| State             | Data a component remembers between requests                                              |
| Trade-off         | Gaining one quality attribute by giving up some of another; there is no free option      |

Why this vocabulary matters: a design review or an interview is mostly the defence of trade-offs.  
Each pair below is a decision you will state aloud, with the requirement that forced it (from A1) and the cost you accepted.

---

## 01. Performance vs scalability (A2.01)

### 01.01 Definitions

- **Performance:** how well one node serves work at a given load: latency per request, throughput per node.
- **Scalability:** how well performance holds as load grows, when resources are added. Defined in A1 as "absorbing more load at near-proportional cost".

Diagnostic from system-design-primer: if the system is slow for a single user, you have a performance problem.  
If it is fast for one user but slow under heavy load, you have a scalability problem.

### 01.02 Why adding nodes stops helping

**Amdahl's law** bounds the speed-up from parallelism. If a fraction p of the work can run in parallel and the rest is serial:

speed-up(N) = 1 / ((1 - p) + p / N)

| Nodes (N) | Speed-up at p = 0.95 |
| --------- | -------------------- |
| 4         | 3.5x                 |
| 16        | 9.1x                 |
| 64        | 15.4x                |
| Infinite  | 20x (hard ceiling)   |

A 5% serial part (a global lock, a single leader, one shared counter) caps you at 20x forever.

**Universal Scalability Law** (Gunther) adds a second penalty. Throughput with N nodes:

C(N) = N / (1 + alpha x (N - 1) + beta x N x (N - 1))

- alpha: contention, work that queues on a shared resource (the Amdahl term).
- beta: coherency, the cost of nodes keeping each other in sync (cache invalidation, gossip, distributed locks). It grows with N squared.

When beta is above zero, throughput peaks and then falls as nodes are added. Real systems do this: a cluster that needs every node to agree on every write gets slower as it grows.

### 01.03 The trade-off

| Choice that helps single-node performance | What it does to scalability                      |
| ----------------------------------------- | ------------------------------------------------ |
| Keep state in process memory              | Requests are tied to one node; hard to add nodes |
| Shared mutable data structures with locks | Contention (alpha) grows with load               |
| One big transaction across many tables    | Serial section; blocks partitioning              |

| Choice that helps scalability      | What it does to single-request performance       |
| ---------------------------------- | ------------------------------------------------ |
| Split into services and partitions | Extra network hops and serialisation per request |
| Replicate data                     | Write latency (coordination) or stale reads      |
| Make work asynchronous             | End-to-end completion time grows                 |

Architect stance: get per-node efficiency reasonable first (it multiplies everything), then design out serial sections and cross-node coordination on hot paths.

---

## 02. Latency vs throughput; percentiles and tail latency (A2.02)

### 02.01 Definitions

- **Latency:** time to complete one request (response time, as defined in 00).
- **Throughput:** requests completed per unit time.

They are linked by Little's Law (A1, section 04.01): in-flight requests = throughput x latency.  
They are not inverses. Batching raises throughput and raises latency at the same time.

### 02.02 Utilisation drives latency

A queue forms whenever requests arrive faster, for a moment, than they are served. The simplest queueing model, M/M/1 (one server, random arrivals, random service times), gives:

mean response time = service time / (1 - utilisation)

| Utilisation | Response time vs bare service time |
| ----------- | ---------------------------------- |
| 50%         | 2x                                 |
| 70%         | 3.3x                               |
| 80%         | 5x                                 |
| 90%         | 10x                                |
| 95%         | 20x                                |

This is why capacity plans target 60 to 70% utilisation at peak, and why latency "falls off a cliff" near saturation. Throughput barely rises past that point; latency explodes.

### 02.03 Batching: the explicit latency-for-throughput trade

| Mechanism                  | Throughput gain                      | Latency cost                                            |
| -------------------------- | ------------------------------------ | ------------------------------------------------------- |
| Kafka producer `linger.ms` | Fewer, larger network requests       | Each message waits up to the linger time                |
| Database group commit      | One disk flush for many transactions | Each commit waits for the group                         |
| Nagle's algorithm (TCP)    | Fewer small packets                  | Small writes delayed; often disabled with `TCP_NODELAY` |
| Bulk API endpoints         | One request carries many items       | Caller waits for the whole batch                        |

### 02.04 Percentiles

A percentile pNN is the value below which NN% of samples fall (defined in A1).

| Percentile | Meaning                 | Use                                    |
| ---------- | ----------------------- | -------------------------------------- |
| p50        | Median; typical request | Health of the common path              |
| p95        | 1 in 20 slower          | User-visible sluggishness              |
| p99        | 1 in 100 slower         | Standard SLO statistic                 |
| p99.9      | 1 in 1,000 slower       | Heavy users, fan-out systems, payments |

Three rules:

- **Never average percentiles.** The mean of each host's p99 is not the fleet p99. Merge the underlying histograms (HdrHistogram, t-digest) and compute the percentile from the merge.
- **The heaviest users see the tail most.** A user whose page makes 50 requests sees the p99 latency on about 40% of page loads (1 - 0.99^50).
- **Beware coordinated omission** (Gil Tene): a load generator that waits for each response before sending the next sends fewer requests during a stall, so the stall is under-represented.  
  Use open-loop load generators (fixed arrival rate), such as wrk2 or Gatling's constant-rate mode.

### 02.05 Tail latency amplification

Tail latency is the latency of the slowest requests (p99 and above).  
In fan-out (one request calls N backends in parallel and waits for all), the slowest backend decides the response time.

P(request is slow) = 1 - (1 - q)^N, where q is the chance one backend is slow.

| Fan-out N | Each backend slow 1% of the time (q = 0.01) |
| --------- | ------------------------------------------- |
| 1         | 1% of requests slow                         |
| 10        | 9.6%                                        |
| 100       | 63%                                         |

So at fan-out 100, a backend's p99 becomes your median experience. Source: Dean and Barroso, "The Tail at Scale" (2013).

Mitigations:

| Technique                     | How it works                                                                             | Cost                                        |
| ----------------------------- | ---------------------------------------------------------------------------------------- | ------------------------------------------- |
| Hedged request                | Send a second copy to another replica if no reply by the p95 time; take the first answer | About 5% extra load                         |
| Tied request                  | Send to two replicas; the first to start tells the other to cancel                       | Cancellation messages                       |
| Reduce fan-out                | Precompute, co-locate data, fewer shards per query                                       | Write cost, storage                         |
| Deadline with partial results | Return what arrived by the deadline                                                      | Slightly incomplete answers (search, feeds) |
| Timeout budget                | Each hop gets a share of the end-to-end deadline                                         | Must propagate deadlines (gRPC does this)   |

### 02.06 Code: nearest-rank percentile and fan-out probability

Java:

```java
import java.util.Arrays;

public final class Tail {

    private Tail() {}

    // Nearest-rank percentile: smallest sample with at least q% of samples at or below it.
    public static long percentile(long[] samples, double q) {
        if (samples.length == 0 || q <= 0 || q > 100) {
            throw new IllegalArgumentException("need samples and q in (0, 100]");
        }
        long[] sorted = samples.clone();
        Arrays.sort(sorted);
        int rank = (int) Math.ceil(q / 100.0 * sorted.length);
        return sorted[rank - 1];
    }

    // Chance that a fan-out to n backends hits at least one slow reply.
    public static double fanOutSlowProbability(double pSlow, int n) {
        return 1.0 - Math.pow(1.0 - pSlow, n);
    }
}

// percentile({12, 15, 11, 14, 13, 250, 16, 12, 13, 900}, 50) -> 13
// percentile(same, 90)                                        -> 250
// fanOutSlowProbability(0.01, 100)                            -> about 0.634
```

Rust:

```rust
/// Nearest-rank percentile: smallest sample with at least q% of samples at or below it.
pub fn percentile(samples: &[u64], q: f64) -> Option<u64> {
    if samples.is_empty() || q <= 0.0 || q > 100.0 {
        return None;
    }
    let mut sorted = samples.to_vec();
    sorted.sort_unstable();
    let rank = (q / 100.0 * sorted.len() as f64).ceil() as usize;
    Some(sorted[rank - 1])
}

/// Chance that a fan-out to `n` backends hits at least one slow reply.
pub fn fan_out_slow_probability(p_slow: f64, n: i32) -> f64 {
    1.0 - (1.0 - p_slow).powi(n)
}
```

Note the sample: the mean is about 126 ms, yet 80% of requests finish at or under 16 ms. The mean describes nobody.

---

## 03. Availability vs consistency (A2.03)

### 03.01 CAP

Terms, as CAP uses them:

- **Consistency (C):** linearizability. Every read returns the latest acknowledged write, as if there were one copy.
- **Availability (A):** every request to a non-failed node gets a non-error response.
- **Partition tolerance (P):** the system keeps operating while a network partition (00) exists.

CAP theorem (Brewer 2000, proved by Gilbert and Lynch 2002): during a partition, a replicated system cannot give both C and A.  
Partitions happen whether you like it or not, so the real choice is made only while one is happening:

| Choice during a partition | Behaviour                                                                            | Typical fit                                                           |
| ------------------------- | ------------------------------------------------------------------------------------ | --------------------------------------------------------------------- |
| CP                        | The minority side refuses reads or writes rather than risk stale or conflicting data | Balances, inventory, locks, leader election, config (etcd, ZooKeeper) |
| AP                        | Both sides keep answering; replicas diverge and are reconciled later                 | Carts, likes, presence, DNS, shopping catalogues                      |

### 03.02 PACELC: the trade-off you pay every day

CAP says nothing about the normal case. PACELC (Abadi 2012) completes it: if Partition, choose Availability or Consistency; Else, choose Latency or Consistency.

The "else" half matters more in practice.  
Keeping replicas consistent without a partition still means waiting for other replicas to acknowledge, and across regions that wait is tens to hundreds of ms on every write.

| System (default configuration) | Partition | Else | Notes                                                                      |
| ------------------------------ | --------- | ---- | -------------------------------------------------------------------------- |
| Google Spanner                 | PC        | EC   | Pays commit latency for global strong consistency                          |
| etcd, ZooKeeper                | PC        | EC   | Majority quorum on every write                                             |
| Amazon DynamoDB                | PA        | EL   | Eventually consistent reads by default; strongly consistent reads optional |
| Apache Cassandra               | PA        | EL   | Tunable per query with consistency levels                                  |

### 03.03 Quorums: the knob between the two

With N replicas, a write waits for W acknowledgements and a read queries R replicas.

- R + W > N: every read set overlaps every write set, so a read can find the latest acknowledged write. Leans consistent; tolerates fewer failures.
- R + W at most N: faster and more available; reads may be stale.

Example, N = 3: W = 2, R = 2 survives one node down and overlaps; W = 1, R = 1 is fastest but may read stale data.  
The precise guarantees (and why overlap alone is not full linearizability) are Part E.

### 03.04 The architect's answer

Choose per operation, not per system, and tie each choice to an A1 consistency requirement:

- Checkout stock decrement: CP; on partition, reject the order rather than oversell.
- Add to cart: AP; on partition, accept and merge later. Amazon's Dynamo paper used exactly this: a deleted item can reappear, which is cheaper than refusing a sale.
- Feed reads: AP with bounded staleness.

---

## 04. Vertical vs horizontal scaling (A2.04)

- **Vertical scaling (scale up):** a bigger machine: more CPU, RAM, faster disks.
- **Horizontal scaling (scale out):** more machines, with load spread across them.

| Aspect               | Vertical                                                      | Horizontal                                                |
| -------------------- | ------------------------------------------------------------- | --------------------------------------------------------- |
| Ceiling              | Largest machine on sale (hundreds of cores, terabytes of RAM) | Practically none, if the design partitions                |
| Cost curve           | Super-linear at the top end                                   | Roughly linear, using commodity nodes                     |
| Failure              | One machine is a SPOF                                         | Losing a node loses a fraction of capacity                |
| Change needed in app | None                                                          | Stateless tiers or partitioned state, a load balancer     |
| Data consistency     | Simple: one copy, local transactions                          | Hard: replication, partitioning, distributed transactions |
| Scaling event        | Often needs a restart or failover                             | Add nodes online; can autoscale                           |

Architect stance:

- Stateless tiers (API servers, workers): horizontal from day one; it is nearly free.
- Databases: scale vertically and add read replicas for as long as possible, because sharding is expensive and hard to undo.  
  Stack Overflow famously served huge traffic from a handful of large SQL Server machines.
- Know the vertical ceiling in numbers. "When writes exceed one primary's capacity of about X, we shard by Y" is an architect-level sentence.

---

## 05. Stateless vs stateful services (A2.05)

### 05.01 Definitions

- **Stateless service:** keeps no client data between requests in its own memory or disk. Any instance can serve any request; instances are interchangeable.
- **Stateful service:** an instance holds data that later requests need, so requests must reach the right instance.

Statelessness is relative: a stateless service pushes its state down to a stateful store (database, cache, object store).  
The pattern is stateless compute over stateful storage.

### 05.02 Where session state can live

Session state is per-user data across requests, such as login and cart.

| Option                 | How                                                      | Pros                     | Cons                                                               |
| ---------------------- | -------------------------------------------------------- | ------------------------ | ------------------------------------------------------------------ |
| Sticky sessions        | Load balancer pins a user to one instance                | No external store        | Instance loss logs users out; uneven load; blocks autoscaling down |
| External session store | Session kept in Redis or a database, keyed by session ID | Instances stay stateless | One more hop; the store must be highly available                   |
| Client-side token      | Signed token (e.g. JWT) carries the claims               | No server lookup         | Hard to revoke before expiry; token size on every request          |

### 05.03 When state must stay in the service

Some services are stateful by nature: databases, WebSocket gateways (open connections), game servers, stream processors (window state), caches. Techniques to scale them:

| Technique           | What it does                                                                           |
| ------------------- | -------------------------------------------------------------------------------------- |
| Partition ownership | Each key belongs to one instance; route by key (consistent hashing, covered in Part C) |
| Replication         | Copies on other instances survive a crash                                              |
| Leases              | Time-bound ownership, so a dead owner's keys can be reassigned safely                  |
| Rebalancing         | Move partitions when instances join or leave                                           |
| Checkpointing       | Periodically persist in-memory state for fast recovery (Flink, Kafka Streams)          |

Cost of statefulness: slower deploys (drain and hand off), harder autoscaling, and failure recovery that must restore data, not just restart a process.

---

## 06. Push vs pull; sync vs async; batch vs stream (A2.06)

### 06.01 Push vs pull

- **Push:** the producer sends data to the consumer when it is ready (webhooks, WebSockets, fan-out on write).
- **Pull:** the consumer asks for data when it is ready (polling, Kafka consumers, Prometheus scraping).
- **Backpressure:** a way for a slow consumer to slow the producer down instead of being overwhelmed.

| Aspect                   | Push                                         | Pull                                              |
| ------------------------ | -------------------------------------------- | ------------------------------------------------- |
| Latency                  | Lowest; delivered on arrival                 | Up to one poll interval (long polling narrows it) |
| Who controls rate        | Producer; consumer can be flooded            | Consumer; natural backpressure                    |
| Producer knows consumers | Yes, must track them and their failures      | No; consumers track their own position            |
| Failure handling         | Producer retries, needs dead-letter handling | Consumer resumes from its last offset             |
| Wasted work              | Low                                          | Empty polls when there is no data                 |

Classic case, a news feed:

- Fan-out on write (push): when a user posts, insert into every follower's precomputed timeline. Fast reads, but a celebrity with 50M followers means 50M writes per post.
- Fan-out on read (pull): build the feed at read time from followees' posts. Cheap writes, slow reads.
- Hybrid: push for normal users, pull for celebrities at read time. This is the standard answer.

### 06.02 Sync vs async

- **Synchronous:** the caller waits for the result before continuing (HTTP request and response, gRPC unary call).
- **Asynchronous:** the caller hands the work off (usually to a message queue) and continues; the result arrives later or not at all.
- **Temporal coupling:** both sides must be up at the same time for the interaction to succeed. Sync has it; async removes it.

| Aspect               | Sync                                                                 | Async                                                                   |
| -------------------- | -------------------------------------------------------------------- | ----------------------------------------------------------------------- |
| Availability         | Multiplies down the chain (A1: 99.9% x 99.9% x 99.9% is about 99.7%) | Caller survives a downstream outage; the queue buffers                  |
| Latency seen by user | Sum of the whole chain                                               | Only the hand-off                                                       |
| Load spikes          | Pass straight through to every dependency                            | Queue absorbs bursts (A1 burst factor)                                  |
| Consistency          | Result known immediately                                             | Eventual; user may need a "processing" state                            |
| Complexity           | Low                                                                  | Idempotency, ordering, retries, dead-letter queues, tracing across hops |

Rule: sync for what the user must see before the response (payment authorised, seat held). Async for side effects (emails, search index updates, analytics, thumbnails).

### 06.03 Batch vs stream

- **Batch processing:** run a job over a bounded dataset (yesterday's logs) on a schedule.
- **Stream processing:** process an unbounded sequence of events continuously as they arrive.

| Aspect                       | Batch                                       | Stream                                                            |
| ---------------------------- | ------------------------------------------- | ----------------------------------------------------------------- |
| Result latency               | Minutes to hours                            | Milliseconds to seconds                                           |
| Throughput per unit cost     | Highest                                     | Lower                                                             |
| Correctness and reprocessing | Easy: rerun the job on the same input       | Hard: state, late and out-of-order events, exactly-once semantics |
| State                        | Recomputed each run                         | Kept across events (windows, joins)                               |
| Tools                        | Spark, Hadoop MapReduce, dbt, warehouse SQL | Kafka Streams, Flink, Spark Structured Streaming                  |

Two reference architectures:

- **Lambda architecture:** run a batch layer (accurate, slow) and a speed layer (approximate, fast) side by side and merge results. Cost: two codebases for the same logic.
- **Kappa architecture:** a single stream pipeline over a replayable log; reprocessing means replaying the log. Simpler, now the common default.

Micro-batching (Spark Structured Streaming) sits between them: small batches every few hundred milliseconds to seconds.

---

## 07. Build vs buy; managed vs self-hosted (A2.07)

### 07.01 Terms

- **Build:** write and own the component yourself.
- **Buy:** adopt an existing product: SaaS, commercial software, or open source you do not write.
- **Managed service:** a cloud provider runs the software for you (Amazon RDS, Amazon MSK, Google Cloud Pub/Sub).
- **Self-hosted:** you run the software on your own VMs, Kubernetes, or hardware.
- **TCO (total cost of ownership):** licence or bill, plus infrastructure, plus engineer time to build, operate, upgrade, and be on call, over the system's life.
- **Lock-in:** the cost of switching away later.

### 07.02 Build vs buy

| Question                          | Points to build                   | Points to buy                                             |
| --------------------------------- | --------------------------------- | --------------------------------------------------------- |
| Is it a core differentiator?      | Yes, it is why customers pick you | No, it is commodity (auth, email, payments rails, search) |
| Does a product meet 80% of needs? | No                                | Yes                                                       |
| Time to market                    | Can wait                          | Needed now                                                |
| Team skills                       | Have domain depth                 | Would learn on the job                                    |
| Compliance and data control       | Must keep data in house           | Vendor certified (SOC 2, PCI DSS)                         |
| Long-run TCO                      | Lower at your scale               | Lower until very large scale                              |

Rule: build what differentiates, buy what does not. Most "we will build our own queue or database" proposals fail the first question.

### 07.03 Managed vs self-hosted

| Aspect              | Managed                                      | Self-hosted                             |
| ------------------- | -------------------------------------------- | --------------------------------------- |
| Operational burden  | Provider handles patching, backups, failover | You do, including on-call               |
| Cost at small scale | Lower (no dedicated staff)                   | Higher                                  |
| Cost at large scale | Premium can dominate the bill                | Can be much lower, if you have the team |
| Control and tuning  | Limited knobs, provider's versions           | Full control                            |
| Version lag         | New versions arrive late                     | Upgrade when you choose                 |
| Lock-in             | Higher, especially proprietary APIs          | Lower                                   |

Crossover reasoning (illustrative numbers): if self-hosting Kafka needs about 1.5 engineers at about $200k each, it pays only when the managed premium exceeds about $300k per year.  
Say this kind of sentence in an interview; the exact figures matter less than showing the comparison.

Reduce lock-in where it is cheap: prefer managed services that speak open protocols (PostgreSQL wire protocol, Kafka API, S3 API), and keep provider-specific code behind a thin seam.

---

## 08. Using trade-offs in a design interview

State every decision in one sentence with four parts:

"I choose X over Y, because requirement Z; the cost is W; I would revisit it if V."

Example: "I choose fan-out on write for normal users over fan-out on read, because feed reads are 100x writes and need p99 under 200 ms; the cost is write amplification, capped by pulling celebrity posts at read time; I would revisit if median follower count grew past about 10,000."

| Interviewer prompt                        | Trade-off it is probing                          |
| ----------------------------------------- | ------------------------------------------------ |
| "Why not just use a bigger machine?"      | Vertical vs horizontal (04)                      |
| "What happens if this region is cut off?" | Availability vs consistency (03)                 |
| "Users complain it is slow sometimes"     | Tail latency (02.05)                             |
| "Traffic grows 100x"                      | Performance vs scalability, serial sections (01) |
| "Can the API server crash safely?"        | Stateless vs stateful (05)                       |
| "Why a queue here?"                       | Sync vs async (06.02)                            |
| "Would you run Kafka yourself?"           | Managed vs self-hosted (07.03)                   |

---

## 09. Exercises with answers

### 09.01 Utilisation and response time

**Question:** A service runs at 80% CPU with a mean service time of 20 ms. Using M/M/1, estimate mean response time now, and at 90% after traffic grows. What utilisation would you plan for?

**Answer:**

| Utilisation | Calculation    | Mean response time |
| ----------- | -------------- | ------------------ |
| 80%         | 20 / (1 - 0.8) | 100 ms             |
| 90%         | 20 / (1 - 0.9) | 200 ms             |
| 70%         | 20 / (1 - 0.7) | About 67 ms        |

A 12.5% rise in traffic (80% to 90%) doubles response time. Plan for at most 70% at peak.  
Bringing the 90% load back to 70% needs 0.9 / 0.7 = about 1.29x capacity, so add about 30% more instances.

### 09.02 Fan-out tail

**Question:** A search page fans out to 40 shards. Each shard's p99 is 300 ms and p50 is 20 ms. Roughly what fraction of searches see at least 300 ms? Propose two mitigations and their costs.

**Answer:** Each shard is at or above 300 ms 1% of the time, so P(at least one slow shard) = 1 - 0.99^40 = about 33%. One search in three waits for a shard's p99.

| Mitigation                                  | Effect                                                     | Cost                                                  |
| ------------------------------------------- | ---------------------------------------------------------- | ----------------------------------------------------- |
| Hedged requests after the p95 time          | A slow shard's reply is replaced by a replica's faster one | About 5% extra shard load; needs shard replicas       |
| Deadline with partial results (e.g. 100 ms) | Return results from the shards that answered in time       | Results may miss some matches; ranking slightly worse |
| Fewer, larger shards (e.g. 10)              | P(slow) falls to 1 - 0.99^10 = about 10%                   | Each shard scans more data; per-shard p50 rises       |

### 09.03 CP or AP

**Question:** Classify each as CP or AP during a partition, with one line why: username registration, view counter, distributed lock, product reviews.

**Answer:**

| Data                  | Choice | Why                                                                     |
| --------------------- | ------ | ----------------------------------------------------------------------- |
| Username registration | CP     | Two users taking the same name on opposite sides cannot be merged later |
| View counter          | AP     | Approximate counts are fine; per-replica counts merge by adding         |
| Distributed lock      | CP     | Two holders at once breaks mutual exclusion, the lock's only purpose    |
| Product reviews       | AP     | A review appearing a few seconds late harms nobody                      |

### 09.04 Sticky in-memory sessions

**Question:** A team keeps user sessions in API server memory with sticky sessions. List three failures this causes and the replacement you would choose.

**Answer:** Failures:

01. An instance crash or deploy logs out every user pinned to it and loses their unsaved data.
02. Load becomes uneven: long-lived heavy users stay on one instance while new instances sit idle.
03. Scaling in and rolling deploys need connection draining that can take as long as the session timeout.

Replacement: an external, replicated session store (Redis) keyed by a session ID cookie, which makes the API tier stateless.  
Use a short-lived signed token (JWT) only for identity claims, not for mutable data such as a cart.

### 09.05 Order flow: sync or async

**Question:** For an e-commerce order flow (place order, charge card, send confirmation email, update recommendations), mark each step sync or async and justify.

**Answer:**

| Step                   | Mode  | Why                                                                                                    |
| ---------------------- | ----- | ------------------------------------------------------------------------------------------------------ |
| Place order            | Sync  | The user needs an order ID before the page returns                                                     |
| Charge card            | Sync  | The user must learn now whether payment failed; send an idempotency key so retries never double-charge |
| Confirmation email     | Async | A side effect; an email provider outage must not fail the order                                        |
| Update recommendations | Async | Analytics side effect; minutes of delay are invisible                                                  |

The async steps should be published with a transactional outbox: the event row is written in the same database transaction as the order, and a relay process publishes it to the queue.  
This avoids "order saved but event lost".

### 09.06 Full-text search for a team of 6

**Question:** Your team of 6 needs full-text search. Argue managed OpenSearch vs self-hosted vs building on PostgreSQL full-text search, and pick one.

**Answer:**

| Option                      | For                                                                           | Against                                                                      |
| --------------------------- | ----------------------------------------------------------------------------- | ---------------------------------------------------------------------------- |
| PostgreSQL full-text search | Data already there; no new system; transactional consistency with source rows | Weaker relevance tuning, facets, typo tolerance; competes with OLTP load     |
| Managed OpenSearch          | Rich relevance, facets, fuzzy matching; provider runs it                      | Another system to sync (change data capture or dual writes); monthly premium |
| Self-hosted OpenSearch      | Full control, cheapest at large scale                                         | Cluster operations, upgrades and on-call are too heavy for 6 people          |

Pick: PostgreSQL full-text search if search is a secondary feature over at most tens of millions of rows.  
Move to managed OpenSearch once relevance, facets or typo tolerance become product requirements, or search load hurts the primary database.  
Self-hosted is rejected for this team size.

---
