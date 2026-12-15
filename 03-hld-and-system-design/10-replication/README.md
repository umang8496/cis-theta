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

# C4. Replication

> Section 03, Part C4 of `cis-theta`. Covers HLD plan items C4.01 to C4.06. Builds on [C1. Relational Databases](c1-relational-databases.md) and [C3. Storage Engine Internals](c3-storage-engine-internals.md).
>
> Goal: pick a replication topology and mode from availability, durability and latency requirements, and state exactly which anomalies users will see and how failover can go wrong.

---

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. Single-leader, multi-leader, leaderless (C4.01)](#01-single-leader-multi-leader-leaderless-c401)
  - [01.01 Single-leader](#0101-single-leader)
  - [01.02 How the log is shipped](#0102-how-the-log-is-shipped)
  - [01.03 Multi-leader](#0103-multi-leader)
  - [01.04 Leaderless](#0104-leaderless)
  - [01.05 Comparison](#0105-comparison)
- [02. Synchronous vs asynchronous vs semi-synchronous (C4.02)](#02-synchronous-vs-asynchronous-vs-semi-synchronous-c402)
  - [02.01 The three modes](#0201-the-three-modes)
  - [02.02 What "acknowledged" means](#0202-what-acknowledged-means)
  - [02.03 Choosing](#0203-choosing)
- [03. Replication lag and the consistency it breaks (C4.03)](#03-replication-lag-and-the-consistency-it-breaks-c403)
  - [03.01 Why lag shows up to users](#0301-why-lag-shows-up-to-users)
  - [03.02 Read-your-writes](#0302-read-your-writes)
  - [03.03 Monotonic reads](#0303-monotonic-reads)
  - [03.04 Consistent prefix reads](#0304-consistent-prefix-reads)
  - [03.05 Summary](#0305-summary)
- [04. Conflict resolution (C4.04)](#04-conflict-resolution-c404)
  - [04.01 Last-write-wins (LWW)](#0401-last-write-wins-lww)
  - [04.02 Detecting concurrency: version vectors](#0402-detecting-concurrency-version-vectors)
  - [04.03 CRDTs](#0403-crdts)
  - [04.04 Choosing a resolution](#0404-choosing-a-resolution)
- [05. Quorums and repair (C4.05)](#05-quorums-and-repair-c405)
  - [05.01 N, W, R](#0501-n-w-r)
  - [05.02 Sloppy quorum and hinted handoff](#0502-sloppy-quorum-and-hinted-handoff)
  - [05.03 Read repair](#0503-read-repair)
  - [05.04 Anti-entropy with Merkle trees](#0504-anti-entropy-with-merkle-trees)
- [06. Failover: leader election, split brain, fencing (C4.06)](#06-failover-leader-election-split-brain-fencing-c406)
  - [06.01 The failover steps](#0601-the-failover-steps)
  - [06.02 What goes wrong](#0602-what-goes-wrong)
  - [06.03 Split brain](#0603-split-brain)
  - [06.04 Fencing](#0604-fencing)
- [07. Using this in a design interview](#07-using-this-in-a-design-interview)
- [08. Exercises with answers](#08-exercises-with-answers)
  - [08.01 Pick the topology](#0801-pick-the-topology)
  - [08.02 Quorum arithmetic](#0802-quorum-arithmetic)
  - [08.03 Version vectors](#0803-version-vectors)
  - [08.04 Shopping cart with LWW](#0804-shopping-cart-with-lww)
  - [08.05 Async failover data loss](#0805-async-failover-data-loss)
  - [08.06 Split brain and a lock](#0806-split-brain-and-a-lock)
  - [08.07 Read-your-writes across devices](#0807-read-your-writes-across-devices)

---

## 00. Terms used throughout

| Term                                   | Meaning                                                                                                              |
| -------------------------------------- | -------------------------------------------------------------------------------------------------------------------- |
| Replication                            | Keeping a copy of the same data on several nodes, connected by a network                                             |
| Replica                                | A node holding one copy                                                                                              |
| Leader (primary, master)               | A replica that accepts writes and sends them to others                                                               |
| Follower (secondary, standby, replica) | A replica that applies changes received from a leader; may serve reads                                               |
| Replication log                        | The ordered stream of changes a leader sends to followers                                                            |
| Replication lag                        | How far behind the leader a follower is, in time or in log position                                                  |
| Failover                               | Making a follower the new leader when the old leader fails                                                           |
| RPO                                    | Recovery point objective: the maximum data loss allowed, measured in time (RPO 0 = no committed write lost)          |
| RTO                                    | Recovery time objective: the maximum time to restore service                                                         |
| Availability zone (AZ)                 | An isolated data centre (or group) within a cloud region, with independent power and network                         |
| Concurrent writes                      | Two writes where neither node knew about the other when it wrote; not "at the same clock time"                       |
| Conflict                               | Two concurrent writes to the same data accepted on different replicas                                                |
| Linearizability                        | The system behaves as if there is one copy and every operation takes effect at one instant between its start and end |

Replication exists for four reasons: **durability** (survive losing a disk or a machine), **availability** (keep serving while a node is down), **read scaling** (spread reads across copies), and **latency** (put a copy near users). Every topology below is a different trade among them.

---

## 01. Single-leader, multi-leader, leaderless (C4.01)

### 01.01 Single-leader

One leader takes all writes and streams its log to followers. Reads go to the leader or to followers.

```mermaid
flowchart LR
    C["Clients"] -- writes --> L[("Leader")]
    C -- reads --> F1[("Follower 1")]
    C -- reads --> F2[("Follower 2")]
    L -- log --> F1
    L -- log --> F2
```

- Used by: PostgreSQL, MySQL, SQL Server, Oracle Data Guard, MongoDB replica sets, Redis, Kafka partitions. Consensus systems (Raft, Paxos in etcd, CockroachDB, Spanner) are also single-leader per group, with an automatic, safe election.
- Strength: no write conflicts, because one node orders all writes. Simple to reason about.
- Weakness: write throughput is capped at one node; the leader is a failover point; writers far from the leader pay cross-region latency.

### 01.02 How the log is shipped

| Method                  | What is sent                                               | Trade-off                                                                                                                   |
| ----------------------- | ---------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------- |
| Statement-based         | The SQL statements                                         | Non-deterministic functions (`now()`, `rand()`) differ on followers; mostly abandoned                                       |
| Physical (WAL shipping) | The storage engine's own log of byte changes to pages      | Exact copy; follower must run the same major version; cannot filter tables (PostgreSQL streaming replication)               |
| Logical (row-based)     | Row-level change events: inserted, updated, deleted values | Works across versions and even different systems; basis of CDC (MySQL binlog in ROW format, PostgreSQL logical replication) |

### 01.03 Multi-leader

Several nodes accept writes, usually one leader per data centre, and replicate to each other asynchronously.

```mermaid
flowchart LR
    U1["Users in EU"] --> L1[("Leader EU")]
    U2["Users in US"] --> L2[("Leader US")]
    L1 <-- "async, both directions" --> L2
```

- Used for: multi-region active-active writes, offline-capable clients (each phone is a "leader" that syncs later), collaborative editing.
- Strength: local write latency in every region; a region keeps working when cut off.
- Weakness: **write conflicts** are inevitable: two regions update the same record concurrently. You must resolve them (section 04). Auto-increment keys, unique constraints and triggers all become hard.
- Products: MySQL Group Replication in multi-primary mode, PostgreSQL BDR/pgEdge, CouchDB, DynamoDB global tables (last-writer-wins), Cosmos DB multi-region writes.

Architect rule: avoid multi-leader unless a requirement demands local writes in several regions. When you use it, route each record's writes to one "home" region where possible, so conflicts become rare instead of routine.

### 01.04 Leaderless

Any replica accepts reads and writes. The client (or a coordinator node acting for it) sends each write to all N replicas and waits for W acknowledgements; it sends each read to replicas and waits for R answers. Detailed in section 05.

```mermaid
flowchart LR
    C["Client / coordinator"] -- write --> A[("Replica A")]
    C -- write --> B[("Replica B")]
    C -- write --> D[("Replica C")]
```

- Used by: Amazon's original Dynamo, Cassandra, ScyllaDB, Riak, Voldemort. (Amazon DynamoDB the service uses leaders per partition internally, despite the name.)
- Strength: no failover step: losing a node does not stop writes. Good for multi-region and very high write availability.
- Weakness: no single order of writes, so concurrent writes to one key need conflict handling; reads can be stale unless quorums are configured carefully; stronger guarantees cost latency.

### 01.05 Comparison

| Property                        | Single-leader                   | Multi-leader               | Leaderless                                           |
| ------------------------------- | ------------------------------- | -------------------------- | ---------------------------------------------------- |
| Write conflicts                 | None                            | Yes, routinely             | Yes, per key                                         |
| Write availability on node loss | Pauses until failover           | Continues in other regions | Continues if W replicas are up                       |
| Write latency (multi-region)    | High for far writers            | Local                      | Tunable by W and which replicas count                |
| Strong consistency possible     | Yes (read from leader, or sync) | No, not across leaders     | Limited (quorums are not linearizable by themselves) |
| Operational difficulty          | Low                             | High (conflicts, topology) | Medium (repair, tuning)                              |

---

## 02. Synchronous vs asynchronous vs semi-synchronous (C4.02)

### 02.01 The three modes

- **Synchronous:** the leader confirms a commit only after the follower has the change durably. No acknowledged write is lost if the leader dies. Every commit waits for the slowest required follower, and the leader stalls if that follower is down.
- **Asynchronous:** the leader confirms as soon as the change is durable locally and ships it afterwards. Fastest, and followers' failures do not affect writes. A leader crash loses whatever the followers had not received yet.
- **Semi-synchronous:** the leader waits for at least one follower (out of several) to acknowledge receipt, then confirms. One extra copy of every commit exists, without depending on any specific follower.

```mermaid
sequenceDiagram
    participant C as Client
    participant L as Leader
    participant F as Follower
    C->>L: COMMIT
    L->>L: Write WAL, fsync
    alt Asynchronous
        L-->>C: OK
        L->>F: Ship log later
    else Synchronous / semi-sync
        L->>F: Ship log
        F-->>L: ACK (received or applied)
        L-->>C: OK
    end
```

### 02.02 What "acknowledged" means

The wait point matters as much as the mode:

| PostgreSQL `synchronous_commit` | Leader waits until the standby has...           | Protects against                             |
| ------------------------------- | ----------------------------------------------- | -------------------------------------------- |
| `off`                           | Nothing, not even its own fsync                 | Nothing for the last few hundred ms          |
| `local`                         | Nothing remote; own fsync only                  | Leader crash (not leader loss)               |
| `remote_write`                  | Written the WAL to its OS (not fsynced)         | Leader loss, unless both fail together       |
| `on`                            | Flushed the WAL to disk                         | Leader loss                                  |
| `remote_apply`                  | Replayed the WAL, so reads on it see the commit | Leader loss, and stale reads on that standby |

`synchronous_standby_names = 'ANY 1 (s1, s2)'` gives semi-synchronous behaviour: one of two standbys must confirm.

MySQL semi-sync with `AFTER_SYNC` (the default wait point since 5.7) waits until a replica has written the transaction to its relay log before the commit becomes visible to other clients. If no replica answers within `rpl_semi_sync_master_timeout` (10 s default), MySQL silently falls back to async. That fallback is a hidden RPO change: monitor it.

### 02.03 Choosing

| Requirement                               | Mode                                                                                                                               |
| ----------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| RPO of seconds acceptable, lowest latency | Async                                                                                                                              |
| RPO 0 within a region                     | Semi-sync to any 1 of 2 standbys in other AZs (adds about 1 ms per commit)                                                         |
| RPO 0 across regions                      | Sync to another region (adds a cross-region round trip, often 30 to 100 ms per commit), or a consensus database spanning 3 regions |
| Followers must never serve stale reads    | `remote_apply` or read from the leader                                                                                             |

Practical pattern: one synchronous (or quorum) standby in another AZ for zero-loss failover, plus async read replicas and an async cross-region replica for disaster recovery.

Durability math: async with average lag of 50 ms means a leader loss loses about 50 ms of commits. At 2,000 writes per second, that is about 100 acknowledged writes gone.

---

## 03. Replication lag and the consistency it breaks (C4.03)

### 03.01 Why lag shows up to users

With async followers, a read from a follower returns the state as of some moment in the past. Normally milliseconds; under load, long-running queries on the follower, or network trouble, seconds to minutes. Three guarantees address the visible symptoms. Each is weaker than linearizability and much cheaper.

### 03.02 Read-your-writes

**Read-your-writes (read-after-write) consistency:** a user always sees their own writes after making them. It says nothing about other users' writes.

Symptom without it: "I updated my bio and it reverted when I refreshed."

| Technique                     | How                                                                                                      |
| ----------------------------- | -------------------------------------------------------------------------------------------------------- |
| Read own data from the leader | Profile owner reads their own profile from the leader; others read followers                             |
| Time window                   | For 1 minute (longer than typical lag) after a user's write, route their reads to the leader             |
| Log position tracking         | Return the commit's LSN or GTID to the client; read from a follower only when it has replayed past it    |
| Cross-device                  | Store the "last write position" server-side, not in a cookie, so the user's phone and laptop both see it |

### 03.03 Monotonic reads

**Monotonic reads:** once a user has seen a value, later reads do not show an older one. Time never moves backwards for one user.

Symptom without it: a comment appears, the user refreshes, it disappears (second read hit a more lagged follower), refreshes again, it reappears.

Technique: pin each user to one follower, for example by hashing the user ID to a replica. If that replica fails, re-pin, accepting a possible step back once.

### 03.04 Consistent prefix reads

**Consistent prefix reads:** if writes happen in a certain order, anyone reading sees them in that order. Prevents seeing an answer before its question.

Symptom without it: in a partitioned database, a reader sees Ravi's reply "Yes, rolled back" before Asha's question "Did the deploy fail?", because the two messages live on partitions with different lag.

Technique: write causally related data to the same partition (the whole conversation in one partition, C5.03), or track causal dependencies explicitly.

### 03.05 Summary

| Guarantee         | Protects                            | Cheapest technique                                    |
| ----------------- | ----------------------------------- | ----------------------------------------------------- |
| Read-your-writes  | A user seeing their own writes      | Route that user to the leader briefly                 |
| Monotonic reads   | One user seeing time move backwards | Sticky replica per user                               |
| Consistent prefix | Seeing effects before causes        | Keep causally related data in one partition           |
| Linearizability   | Everyone seeing one up-to-date copy | Read from the leader with fencing, or consensus reads |

---

## 04. Conflict resolution (C4.04)

Conflicts arise in multi-leader and leaderless systems. A database can resolve them automatically, keep all versions for the application to merge, or use data types that cannot conflict.

### 04.01 Last-write-wins (LWW)

Each write carries a timestamp; on conflict, the highest timestamp wins and the others are discarded.

- Simple and convergent: all replicas end with the same value.
- **Silently loses data.** If two users add different items to a cart concurrently, one addition vanishes.
- Depends on clocks. Wall clocks across machines drift by milliseconds or more, so a write that truly happened later can lose to one with a faster clock.

Used by Cassandra (per cell, using client or coordinator timestamps) and DynamoDB global tables.

Use it only when losing a concurrent update is acceptable: caches, "last seen" timestamps, immutable writes keyed by a unique ID (if every key is written once, there is nothing to lose).

### 04.02 Detecting concurrency: version vectors

To keep concurrent updates instead of dropping one, the system must tell **concurrent** writes from **sequential** ones (where one write had seen the other). Timestamps cannot. A **version vector** can.

A version vector is a map from replica ID to a counter: how many writes from each replica this version includes. Comparing two vectors:

| Comparison                                        | Meaning             | Action                        |
| ------------------------------------------------- | ------------------- | ----------------------------- |
| Every entry of A is at most B's, and one is lower | A happened before B | Keep B, drop A                |
| Every entry equal                                 | Same version        | Nothing                       |
| Some entry higher in A and another higher in B    | Concurrent          | Keep both ("siblings"), merge |

Example: replicas X and Y.

01. Write 1 at X: `{X:1, Y:0}` value [milk].
02. Replicated to Y. Client A, at X, adds eggs: `{X:2, Y:0}` [milk, eggs].
03. Concurrently client B, at Y, adds flour: `{X:1, Y:1}` [milk, flour].
04. Compare `{X:2, Y:0}` with `{X:1, Y:1}`: X is higher in the first, Y higher in the second, so they are concurrent. Keep both siblings.
05. A later read returns both; the application merges to [milk, eggs, flour] and writes `{X:2, Y:1}`, which dominates both.

Riak exposes siblings like this. A **vector clock** is the same idea applied to events in processes; in databases the per-replica form is the version vector.

The catch: merge logic lives in the application, and deletes need care (merging a removed item back in "resurrects" it unless a tombstone records the removal).

### 04.03 CRDTs

A **conflict-free replicated data type (CRDT)** is a data type whose merge is mathematically guaranteed to converge regardless of the order in which updates arrive or how often they are delivered (the merge is commutative, associative and idempotent). No coordination, no lost updates, no application merge code.

| CRDT                       | How it works                                                                                    | Use                                         |
| -------------------------- | ----------------------------------------------------------------------------------------------- | ------------------------------------------- |
| G-Counter                  | One counter per replica; increment your own; value = sum; merge = max per replica               | Likes, views                                |
| PN-Counter                 | Two G-Counters, one for increments, one for decrements; value = P - N                           | Stock adjustments that can go both ways     |
| LWW-Register               | A value plus timestamp; merge keeps the latest                                                  | Single fields where LWW is acceptable       |
| OR-Set (observed-remove)   | Each add gets a unique tag; remove deletes only the tags it has seen; a concurrent add survives | Shopping cart, tags, membership             |
| Sequence CRDTs (RGA, YATA) | Each character has a unique, ordered ID                                                         | Collaborative text editing (Yjs, Automerge) |

G-Counter example with three replicas:

| Step                         | A's vector | B's vector | Value seen |
| ---------------------------- | ---------- | ---------- | ---------- |
| A gets 3 likes               | [3, 0, 0]  | [0, 0, 0]  | A: 3       |
| B gets 2 likes               | [3, 0, 0]  | [0, 2, 0]  | B: 2       |
| A and B merge (max per slot) | [3, 2, 0]  | [3, 2, 0]  | 5          |

Products: Riak data types, Redis Enterprise active-active (CRDT-based), Azure Cosmos DB, Automerge and Yjs for apps.

Limits: CRDTs cannot express invariants that need coordination, such as "stock never below 0" or "username unique". Those still need a single leader or consensus.

### 04.04 Choosing a resolution

| Data                                | Resolution                                    |
| ----------------------------------- | --------------------------------------------- |
| Write-once records with unique keys | None needed                                   |
| Cache entries, last-seen timestamps | LWW                                           |
| Counters                            | PN-Counter CRDT                               |
| Sets, carts, tags                   | OR-Set CRDT, or siblings with union merge     |
| Collaborative documents             | Sequence CRDTs or operational transformation  |
| Balances, inventory, uniqueness     | Avoid conflicts: single leader for the record |

---

## 05. Quorums and repair (C4.05)

### 05.01 N, W, R

In a leaderless store:

- **N:** number of replicas of each key.
- **W:** replicas that must acknowledge a write for it to succeed.
- **R:** replicas that must answer a read.

If **W + R > N**, every read set overlaps every write set in at least one replica, so a read normally sees the latest successful write (the reader picks the newest version among the answers).

| Config (N = 3) | W   | R   | Behaviour                                                |
| -------------- | --- | --- | -------------------------------------------------------- |
| Quorum both    | 2   | 2   | Overlap; tolerates 1 node down for both reads and writes |
| Fast writes    | 1   | 3   | Writes survive 2 down; reads need all 3                  |
| Fast reads     | 3   | 1   | Reads survive 2 down; writes need all 3                  |
| Fast and loose | 1   | 1   | No overlap; reads may be stale; maximum availability     |

In Cassandra these are consistency levels per request: `ONE`, `QUORUM`, `LOCAL_QUORUM` (a majority in the local data centre only, the usual multi-region choice), `EACH_QUORUM`, `ALL`.

```mermaid
flowchart LR
    W["Write v2, W=2"] --> A[("A: v2")]
    W --> B[("B: v2")]
    W -. "missed" .-> C[("C: v1")]
    R["Read, R=2"] --> B
    R --> C
    B --> Pick["Newest of {v2, v1} = v2"]
    C --> Pick
```

Quorums are **not** linearizable on their own. Edge cases that still return stale or inconsistent data:

01. A write that succeeded on fewer than W replicas reports failure but is not rolled back; later reads may or may not see it.
02. Concurrent writes resolved by LWW can lose one write.
03. A read concurrent with a write can return the new value, and a later read the old one, unless the reader performs read repair before returning.
04. Sloppy quorums (next) break the overlap.

### 05.02 Sloppy quorum and hinted handoff

When some of the N "home" replicas of a key are unreachable, a **sloppy quorum** accepts the write on other healthy nodes that are not normally responsible for that key, so W acknowledgements are still reached. Each such node stores the write with a **hint**: "this belongs to node C". When C comes back, the node forwards the write: **hinted handoff**.

- Gains write availability during failures.
- Breaks the W + R > N guarantee: the R replicas you read may not include the stand-ins holding the latest write.
- Cassandra uses hinted handoff but does not count hints toward the consistency level (except `ANY`), so its quorums stay strict. Dynamo and Riak supported sloppy quorums.

### 05.03 Read repair

**Read repair:** when a read gathers answers from several replicas and they disagree, the coordinator writes the newest version back to the stale replicas. It fixes data that is read; data that is never read stays divergent.

### 05.04 Anti-entropy with Merkle trees

**Anti-entropy** is a background process that compares replicas and copies missing data. Comparing every key over the network would cost as much as copying the data. A **Merkle tree** (hash tree) makes it cheap:

- Split the key range into buckets; hash the contents of each bucket (leaves).
- Each parent node is the hash of its children; the root summarises the whole range.
- Two replicas compare roots. If equal, done. If not, compare children and descend only into subtrees whose hashes differ.

```mermaid
flowchart TD
    Root["root = H(H12 + H34)"] --> H12["H12 = H(h1 + h2)"]
    Root --> H34["H34 = H(h3 + h4)"]
    H12 --> h1["h1: keys 0-24"]
    H12 --> h2["h2: keys 25-49"]
    H34 --> h3["h3: keys 50-74 (differs)"]
    H34 --> h4["h4: keys 75-99"]
```

A single differing bucket is found with about log2(number of buckets) comparisons, and only that bucket's keys are exchanged. Cassandra's `nodetool repair` builds Merkle trees per token range; it should run within every `gc_grace_seconds` window so tombstones reach all replicas before being purged (C3.02).

| Mechanism      | Triggered by  | Fixes                                           |
| -------------- | ------------- | ----------------------------------------------- |
| Hinted handoff | Node recovery | Writes missed while it was down (short outages) |
| Read repair    | Reads         | Hot data                                        |
| Anti-entropy   | Schedule      | Everything, including cold data                 |

---

## 06. Failover: leader election, split brain, fencing (C4.06)

### 06.01 The failover steps

01. **Detect** the leader is dead. There is no reliable way: a slow, overloaded or network-isolated leader looks the same as a crashed one. Systems use timeouts on heartbeats. Too short: needless failovers under load spikes, which add more load. Too long: longer outage. Typical values are 10 to 30 seconds.
02. **Choose** a new leader, ideally the follower with the most recent data (smallest lag). The choice must be agreed by a majority, otherwise two nodes may each think they won.
03. **Reconfigure:** clients and other followers must send writes to the new leader; the old leader, if it returns, must become a follower.

Tools: Patroni (PostgreSQL, with etcd or Consul for agreement), MySQL Orchestrator / InnoDB Cluster, managed services (RDS Multi-AZ, Cloud SQL HA), built-in Raft in MongoDB-style replica sets and consensus databases.

### 06.02 What goes wrong

| Problem                       | What happens                                                                                                           | Mitigation                                                                           |
| ----------------------------- | ---------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------ |
| Lost writes on async failover | Writes acknowledged by the old leader but not replicated are discarded                                                 | Semi-sync or sync standby for RPO 0; accept and quantify otherwise                   |
| Key reuse after lost writes   | New leader reissues auto-increment IDs the old leader used; other systems (cache, search) still reference the old rows | Never reuse IDs: use IDs not tied to the leader's sequence (UUIDv7, Snowflake-style) |
| Split brain                   | Two nodes both act as leader and accept writes                                                                         | Majority-based election, fencing                                                     |
| Flapping                      | Repeated failovers from a too-tight timeout                                                                            | Reasonable timeouts, damping, manual approval for cross-region failover              |
| Clients keep old address      | Writes go to the demoted node                                                                                          | Virtual IP, DNS with short TTL, or a proxy that follows the topology                 |

### 06.03 Split brain

**Split brain** means two nodes believe they are leader at the same time. It happens when the old leader was only cut off (or paused, for example by a long garbage-collection pause) rather than dead: the cluster elects a new leader, and the old one wakes up still believing it leads. Both accept writes, the data diverges, and there is no automatic way to merge.

```mermaid
sequenceDiagram
    participant L1 as Old leader
    participant S as Storage / other nodes
    participant L2 as New leader
    Note over L1: Long GC pause (20 s)
    Note over S,L2: Timeout: L2 elected (epoch 6)
    L2->>S: Write with epoch 6
    Note over L1: Wakes up, still thinks it is leader (epoch 5)
    L1->>S: Write with epoch 5
    S-->>L1: Rejected: epoch 5 < 6 (fenced)
```

Prevention rests on two rules:

01. **Majority quorum for election:** a leader needs votes from a majority of nodes. Two disjoint majorities cannot exist, so at most one leader per **epoch** (also called term or generation: a number that increases with each election). Use an odd number of voters, at least 3, spread over 3 failure domains (AZs). With 2 data centres, add a lightweight witness or arbiter in a third.
02. **Fencing:** a demoted leader must be stopped from doing harm even if it does not know it was demoted.

### 06.04 Fencing

| Technique             | How                                                                                                                                                                                   |
| --------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Fencing token         | Each election (or lock grant) issues a monotonically increasing number. Every write to shared storage carries it. Storage rejects tokens lower than the highest it has seen           |
| Leader lease          | A leader may act only while it holds a time-bounded lease renewed through the majority; it stops itself before the lease could have expired elsewhere (relies on bounded clock drift) |
| STONITH               | "Shoot the other node in the head": power off or cut the network of the old leader via an out-of-band channel (power controller, cloud API) before promoting a new one                |
| Storage-level fencing | Revoke the old leader's access to the shared disk or volume (SCSI reservations, detach the cloud volume)                                                                              |

The same applies to any distributed lock: a lock service alone does not prevent two holders, because the holder can pause after acquiring it. The protected resource must check the fencing token. Part E4 (consensus and coordination) covers Raft and leases in depth.

---

## 07. Using this in a design interview

01. For each store, state topology, mode, and RPO/RTO: "PostgreSQL, single leader, semi-sync to one standby in another AZ (RPO 0 in-region), async cross-region replica (RPO seconds, RTO 15 minutes for region loss)".
02. When reads go to replicas, say which guarantee you provide (read-your-writes for the author, monotonic via sticky routing).
03. If you propose multi-region writes, name the conflict strategy per entity, and route conflict-sensitive entities to a home region.
04. For leaderless stores, give N, W, R per operation and the reason.
05. Mention fencing whenever a design has a leader or a lock.

---

## 08. Exercises with answers

### 08.01 Pick the topology

**Question:** Choose a replication topology for (a) a banking core ledger in one country, (b) a global note-taking app that must work offline, (c) a write-heavy IoT event store across three regions where losing a few duplicate readings is fine.

**Answer:** (a) Single-leader with a synchronous or quorum standby in another AZ (or a consensus database), because no conflicts are allowed and RPO must be 0. (b) Multi-leader in its extreme form: each device is a leader that syncs later; use CRDTs (sequence CRDT for text, OR-Set for tags) so offline edits merge without loss. (c) Leaderless (Cassandra) with `LOCAL_QUORUM` writes and reads per region: no failover step, local latency, and events are write-once with unique IDs, so conflicts do not arise.

### 08.02 Quorum arithmetic

**Question:** N = 5. Which (W, R) pairs guarantee overlap? Which choice tolerates the most node failures for both reads and writes at the same time?

**Answer:** Overlap requires W + R > 5, so W + R at least 6: (1,5), (2,4), (3,3), (4,2), (5,1) and anything larger. Writes survive N - W failures and reads survive N - R. For (3,3), both tolerate 2 failures; any other overlapping pair tolerates fewer on one side, so W = R = 3 maximises tolerance for both.

### 08.03 Version vectors

**Question:** Replicas P and Q. Version A is `{P:3, Q:1}`, version B is `{P:2, Q:2}`, version C is `{P:3, Q:2}`. Which pairs are concurrent and which supersede?

**Answer:** A vs B: P is higher in A, Q higher in B, so concurrent. C vs A: C is at least A in both entries and higher in Q, so C supersedes A. C vs B: C is at least B in both entries and higher in P, so C supersedes B. C is the merge of A and B; keep only C.

### 08.04 Shopping cart with LWW

**Question:** A cart is stored in a multi-region store with last-write-wins. A user adds a book on their phone (served by EU) and a pen on their laptop (served by US) within the same second. What does the cart show, and how would you fix it?

**Answer:** One of the two items, whichever write had the higher timestamp; the other is silently lost. Fix: model the cart as an OR-Set CRDT (each add has a unique tag, merge is the union, removes only remove tags they observed), or store each cart line as its own row keyed by `(cart_id, line_id)` so adds never touch the same key and LWW applies only to quantity edits of the same line.

### 08.05 Async failover data loss

**Question:** A PostgreSQL primary does 5,000 commits per second with async replicas averaging 200 ms lag. It dies and a replica is promoted. What is lost, what can break downstream, and what would you change?

**Answer:** About 5,000 x 0.2 = 1,000 acknowledged commits are lost. Downstream: emails, payments or events already emitted for those orders refer to rows that no longer exist, and the new primary's sequences can reissue their IDs, so cache and search entries collide with new rows. Changes: add a synchronous or `ANY 1` quorum standby in another AZ and fail over only to it (RPO 0 at about 1 ms extra commit latency); use IDs not generated by the database sequence; emit events via an outbox that is part of the replicated commit, so lost commits also lose their events.

### 08.06 Split brain and a lock

**Question:** A job scheduler uses a Redis lock with a 30-second TTL so only one worker writes a nightly report to object storage. Logs show two workers wrote it. How did that happen and how do you fix it?

**Answer:** Worker 1 acquired the lock, then paused (GC or a slow network) for more than 30 s. The lock expired, worker 2 acquired it and started writing, then worker 1 resumed, unaware it had lost the lock, and wrote too. A TTL lock alone cannot prevent this. Fix: issue a fencing token with every acquisition (an increasing number from a consensus-backed lock service such as etcd or ZooKeeper, or Redis `INCR` on a counter alongside the lock) and have the write path reject tokens lower than the last accepted one, for example via a conditional write on a metadata row. Or make the job idempotent so a duplicate run is harmless.

### 08.07 Read-your-writes across devices

**Question:** A user edits a post on their laptop and immediately opens it on their phone, which reads from a lagging replica. Your read-your-writes solution stores the last write time in a cookie. Why does it fail and what is the fix?

**Answer:** The cookie lives on the laptop, so the phone's request carries no record of the recent write and is routed to a replica. Store the user's last write position (LSN or timestamp) server-side, keyed by user ID, in a fast store such as Redis, and have the read path check it for every device; route to the leader, or to a replica that has replayed past that position, until the window passes.

---
