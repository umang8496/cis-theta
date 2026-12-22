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

# E2. Consistency Models

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. Why consistency models exist](#01-why-consistency-models-exist)
  - [01.01 One copy vs many copies](#0101-one-copy-vs-many-copies)
  - [01.02 The spectrum](#0102-the-spectrum)
- [02. Single-object models (E2.01)](#02-single-object-models-e201)
  - [02.01 Linearizability (strong consistency)](#0201-linearizability-strong-consistency)
  - [02.02 Sequential consistency](#0202-sequential-consistency)
  - [02.03 Causal consistency](#0203-causal-consistency)
  - [02.04 Eventual consistency](#0204-eventual-consistency)
  - [02.05 Weak consistency](#0205-weak-consistency)
  - [02.06 Side-by-side comparison](#0206-side-by-side-comparison)
  - [02.07 Anomalies each model allows](#0207-anomalies-each-model-allows)
- [03. Session guarantees (E2.02)](#03-session-guarantees-e202)
  - [03.01 Why session guarantees](#0301-why-session-guarantees)
  - [03.02 The four guarantees](#0302-the-four-guarantees)
  - [03.03 Read-your-writes: the anomaly](#0303-read-your-writes-the-anomaly)
  - [03.04 Monotonic reads](#0304-monotonic-reads)
  - [03.05 Monotonic writes and writes-follow-reads](#0305-monotonic-writes-and-writes-follow-reads)
  - [03.06 Session guarantees in a real stack](#0306-session-guarantees-in-a-real-stack)
- [04. Serializability vs linearizability (E2.03)](#04-serializability-vs-linearizability-e203)
  - [04.01 Two different questions](#0401-two-different-questions)
  - [04.02 Serializable but not linearizable](#0402-serializable-but-not-linearizable)
  - [04.03 Linearizable but not serializable](#0403-linearizable-but-not-serializable)
  - [04.04 Strict serializability](#0404-strict-serializability)
  - [04.05 The hierarchy](#0405-the-hierarchy)
- [05. Choosing a model per piece of data](#05-choosing-a-model-per-piece-of-data)
- [06. Using this in a design interview](#06-using-this-in-a-design-interview)
- [07. Exercises with answers](#07-exercises-with-answers)
  - [07.01 Legal or not](#0701-legal-or-not)
  - [07.02 Which model breaks?](#0702-which-model-breaks)
  - [07.03 Read-your-writes across devices](#0703-read-your-writes-across-devices)
  - [07.04 Serializable but surprising](#0704-serializable-but-surprising)
  - [07.05 Pick the model](#0705-pick-the-model)
  - [07.06 Quorum is not linearizable](#0706-quorum-is-not-linearizable)
  - [07.07 Strict serializability in one sentence](#0707-strict-serializability-in-one-sentence)

---

## 00. Terms used throughout

| Term                          | Meaning                                                                                                                |
| ----------------------------- | ---------------------------------------------------------------------------------------------------------------------- |
| Operation                     | One read or write issued by a client against the store                                                                 |
| Invocation, response          | The moment a client sends an operation, and the moment it receives the result                                          |
| Concurrent operations         | Two operations whose invocation-to-response intervals overlap; neither finished before the other started               |
| Real-time order               | Operation A precedes B in real time if A's response happened before B's invocation                                     |
| Program order (session order) | The order in which one client issues its own operations                                                                |
| History                       | The full record of invocations and responses seen by all clients; a model says which histories are legal               |
| Register                      | The simplest object: holds one value; supports read and write                                                          |
| Happens-before (causal order) | A happens before B if the same client did A then B, or B read a value A wrote, or a chain of those links connects them |
| Session                       | The sequence of operations one client (a user, a device, an app instance) performs over time                           |
| Convergence                   | All replicas that have received the same writes end up in the same state                                               |
| Anomaly                       | A result that a stronger model forbids but a weaker one allows, e.g. reading an old value after a newer one            |
| Transaction                   | A group of reads and writes over several objects, applied as one unit                                                  |
| Isolation level               | The rule for how concurrent transactions may see each other's effects (the I of ACID)                                  |

A consistency model is a contract between the data store and its clients. It answers one question: which results may a read return, given the writes that happened? Stronger models allow fewer results, which makes the application simpler and the store slower and less available.

---

## 01. Why consistency models exist

### 01.01 One copy vs many copies

With one copy of the data and one thread serving requests, every read returns the latest write. Replication (for availability and read scale) and partitioning (for write scale) create many copies that update at different moments. A consistency model states how much of that internal mess the client is allowed to see.

### 01.02 The spectrum

```mermaid
flowchart LR
    W[Weak] --> E[Eventual] --> C[Causal] --> S[Sequential] --> L[Linearizable]
```

Moving right:

| Direction           | Application code                                | Coordination per operation          | Latency | Available during a partition       |
| ------------------- | ----------------------------------------------- | ----------------------------------- | ------- | ---------------------------------- |
| Toward linearizable | Simpler; behaves like one copy                  | More: quorum or leader round trip   | Higher  | No, minority side must refuse (E1) |
| Toward weak         | Harder; must handle stale and out-of-order data | Less: answer from the local replica | Lower   | Yes                                |

Causal consistency is the strongest model that can stay available on every side of a partition (for clients that stay attached to one replica). Everything stronger needs coordination that a partition blocks.

---

## 02. Single-object models (E2.01)

These models talk about individual operations on objects, usually one register or key at a time. Transactions over several objects come in section 04.

### 02.01 Linearizability (strong consistency)

**Definition:** every operation appears to take effect at a single instant somewhere between its invocation and its response. All clients agree on one order of operations, and that order respects real time.

In plain words: the system behaves as if there were one copy of the data, and once a write finishes (or any read has returned the new value), every later read returns that value or a newer one.

Example with register x = 0:

```text
time  ------------------------------------------------------------>
A:    [ write x = 1 ]
B:                      [ read x -> ? ]
C:            [ read x -> ? ]
```

- B starts after A's write finished. Under linearizability B must return 1.
- C overlaps A's write. C may return 0 or 1. But if C returns 1, then any read that starts after C finished must also return 1 (no flipping back).

How systems implement it:

| Technique                                 | How                                                                                                                             | Cost                                                      |
| ----------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------- |
| Single leader, reads and writes at leader | The leader serialises everything; reads must confirm it is still leader (a quorum round, Raft ReadIndex, or a time-bound lease) | Every operation goes to the leader, possibly cross-region |
| Consensus log (Raft, Paxos)               | Each write is committed by a majority; reads go through the log or ReadIndex                                                    | One majority round trip per write                         |
| Quorum with write-back (ABD algorithm)    | Read from a majority, and before returning write the newest value back to a majority                                            | Two rounds per read                                       |

A trap: Dynamo-style quorums with W + R > N are **not** automatically linearizable. Sloppy quorums, concurrent writes resolved by last-write-wins, and reads that do not write back can all return results that break it.

When you need it: leader election, distributed locks, uniqueness constraints (one username per account), account balances on debit, inventory for the last item. In short, any check-then-act where two clients acting on stale data would both succeed.

### 02.02 Sequential consistency

**Definition:** all operations appear in some single total order that every client agrees on, and each client's operations appear in that order in the order it issued them. Real time is not required.

Difference from linearizability, in one example:

```text
time  ------------------------------------------------------------>
A:    [ write x = 1 ]
B:                          [ read x -> 0 ]
```

Linearizable: illegal, because B started after A finished.
Sequential: legal, because the order "B's read, then A's write" respects each client's own order, and everyone can agree on it.

So sequential consistency allows a client to lag behind real time, as long as everyone lags in a consistent way.

Real system: ZooKeeper. Writes go through the leader and are linearizable. Reads are served by whichever server the client is connected to, so they can be stale, but each client sees updates in order and never goes backwards. A client that needs a fresh read calls `sync` before reading.

A related weaker model, **PRAM (FIFO) consistency**, only requires that writes from one client are seen by everyone in the order that client issued them; writes from different clients may be seen in different orders by different readers.

### 02.03 Causal consistency

**Definition:** operations that are causally related (happens-before) are seen by every client in that order. Operations that are concurrent (no causal link) may be seen in different orders by different clients.

Happens-before has three sources:

01. **Program order:** the same client did A, then B.
02. **Reads-from:** B read the value that A wrote.
03. **Transitivity:** A before B and B before C means A before C.

Classic example: a social feed.

```mermaid
sequenceDiagram
    participant Alice
    participant R1 as Replica 1
    participant R2 as Replica 2
    participant Bob
    participant Carol
    Alice->>R1: post "lost my keys"
    R1->>Bob: Bob reads the post
    Bob->>R1: reply "found them in the car"
    R1->>R2: replicates reply first
    R1->>R2: replicates post later
    Carol->>R2: reads feed
    Note over R2,Carol: eventual store may show the reply without the post, causal store must hide the reply until the post is visible
```

The reply causally depends on the post (Bob read the post, then wrote). Under causal consistency, no one may see the reply without the post. Two unrelated posts by different users, though, may show up in different orders for different readers.

How it is implemented: each write carries its dependencies (the versions it has seen), usually as a vector clock or a list of dependency versions (E3). A replica delays making a write visible until all its dependencies are visible locally.

Where it appears: MongoDB causally consistent sessions, research systems such as COPS, collaborative editors, comment threads, chat.

Why it matters: it gives most of the "makes sense to a human" behaviour of strong consistency while staying available during partitions and serving from the local replica.

### 02.04 Eventual consistency

**Definition:** if no new writes arrive, all replicas eventually converge to the same value.

What it does not say: anything about what a read returns while writes are happening, how long "eventually" is, or which of two concurrent writes wins. Reads may go back in time, show effects before causes, and differ between replicas.

Because concurrent writes can land on different replicas, an eventually consistent store needs a conflict-resolution rule:

| Strategy                      | How it works                                                                             | Risk                                                                     |
| ----------------------------- | ---------------------------------------------------------------------------------------- | ------------------------------------------------------------------------ |
| Last-write-wins (LWW)         | Keep the write with the highest timestamp                                                | Silently drops concurrent writes; clock skew picks the wrong winner (E3) |
| Version vectors with siblings | Detect concurrent writes and keep all of them; the application merges on the next read   | Application must write merge logic                                       |
| CRDTs                         | Data types whose merge is commutative, associative and idempotent (counters, sets, maps) | Limited set of types; metadata overhead                                  |

**Strong eventual consistency** is a stronger form provided by CRDTs: any two replicas that have received the same set of updates are in the same state immediately, with no further coordination or rollback.

In practice, measure "eventually" as replication lag: typically milliseconds within a data centre, and up to seconds or more across regions or under load.

### 02.05 Weak consistency

**Definition:** after a write, there is no guarantee that a later read sees it, even eventually in a bounded way. The system makes a best effort.

Examples: a cache with no invalidation that may serve an old value until eviction, memcached across a failure, real-time media streams where a lost update is simply skipped, metrics pipelines that drop samples under load.

Some texts use "weak consistency" as an umbrella for everything below linearizable. In this plan it means "no useful guarantee at all", the bottom of the spectrum.

### 02.06 Side-by-side comparison

| Model        | Real-time order respected | Single order all clients agree on  | Causal order respected | Available during partition | Typical use                                        |
| ------------ | ------------------------- | ---------------------------------- | ---------------------- | -------------------------- | -------------------------------------------------- |
| Linearizable | Yes                       | Yes                                | Yes                    | No                         | Locks, leader election, balances, uniqueness       |
| Sequential   | No                        | Yes                                | Yes                    | No                         | ZooKeeper reads, some multiprocessor memory models |
| Causal       | No                        | No (only for causally related ops) | Yes                    | Yes                        | Feeds, comments, chat, collaborative editing       |
| Eventual     | No                        | No                                 | No                     | Yes                        | Counters, carts, DNS, caches with TTL              |
| Weak         | No                        | No                                 | No                     | Yes                        | Best-effort caches, media streams, sampled metrics |

### 02.07 Anomalies each model allows

| Anomaly                                                          | Linearizable | Sequential | Causal                | Eventual     |
| ---------------------------------------------------------------- | ------------ | ---------- | --------------------- | ------------ |
| Read misses a write that finished before it started (stale read) | No           | Yes        | Yes                   | Yes          |
| Two clients see two independent writes in different orders       | No           | No         | Yes                   | Yes          |
| See an effect before its cause (reply before post)               | No           | No         | No                    | Yes          |
| Read a newer value, then an older one (time travel)              | No           | No         | No                    | Yes          |
| Concurrent writes silently lost                                  | No           | No         | Depends on merge rule | Yes with LWW |

---

## 03. Session guarantees (E2.02)

### 03.01 Why session guarantees

Most users do not need global guarantees; they need the system to behave sensibly from their own point of view. Terry and colleagues defined four session guarantees in 1994 (for the Bayou system). Each one fixes a specific anomaly within one client's session, and each can be added on top of an eventually consistent store cheaply.

### 03.02 The four guarantees

| Guarantee           | Promise                                                                  | Anomaly it prevents                                                          |
| ------------------- | ------------------------------------------------------------------------ | ---------------------------------------------------------------------------- |
| Read-your-writes    | A read reflects all earlier writes in the same session                   | User updates their bio, refreshes, sees the old bio                          |
| Monotonic reads     | Once a session has seen a version, later reads never return an older one | User refreshes twice: comment appears, then disappears                       |
| Monotonic writes    | Writes in a session are applied everywhere in the order issued           | "Set password" then "remove old password" applied in reverse on some replica |
| Writes-follow-reads | A write issued after reading version v is ordered after v everywhere     | Reply to a post becomes visible on a replica that does not have the post     |

Taken together, the four give a client roughly causal consistency for its own operations. They say nothing about other clients' sessions unless those sessions read from it.

### 03.03 Read-your-writes: the anomaly

```mermaid
sequenceDiagram
    participant U as User
    participant L as Leader
    participant F as Follower (lagging)
    U->>L: update bio = "Architect"
    L-->>U: 200 OK
    U->>F: GET profile
    F-->>U: bio = "Engineer" (old)
    L->>F: replication arrives 2 s later
```

Fix options:

| Technique                          | How                                                                                                                                                                                 | Trade-off                                                  |
| ---------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------- |
| Read own data from the leader      | Profile reads by the owner go to the leader; other users read followers                                                                                                             | Leader load grows with self-reads                          |
| Leader for a window after a write  | For N seconds after a user writes (N above typical lag), route that user's reads to the leader                                                                                      | Needs a per-user "last write time"; N is a guess           |
| Version token                      | The write returns its log position (e.g. PostgreSQL LSN); the client sends it on later reads; a follower waits until it has replayed to that position, or the request is redirected | Precise; client or gateway must carry the token            |
| Sticky to the replica you wrote to | In multi-leader or leaderless setups, route the session to the same replica                                                                                                         | Breaks when that replica fails or the user switches device |

Cross-device read-your-writes (write on phone, read on laptop) needs the token or the "last write time" stored server-side per user, because the laptop never saw the phone's token.

### 03.04 Monotonic reads

Problem: consecutive reads hit different followers with different lag, so the user sees time go backwards.

Fixes: route each user to one replica (for example by hashing the user ID), or have the client remember the highest version it has seen and reject (or retry elsewhere) any replica that is behind it.

### 03.05 Monotonic writes and writes-follow-reads

- In a single-leader system, monotonic writes comes for free: one leader applies one session's writes in order. In multi-leader or leaderless systems, each write must carry a dependency on the session's previous write.
- Writes-follow-reads means the write carries the version the client read. Replicas do not apply (or do not expose) the write until that version is present. This is the session-level form of causal consistency from 02.03.

### 03.06 Session guarantees in a real stack

| Layer             | What to do                                                                                                                                                |
| ----------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Client or gateway | Store the last-seen version token per user (cookie, header or server-side record)                                                                         |
| Read routing      | Send reads to a replica at or past the token, else to the leader                                                                                          |
| Database          | Expose the replication position (PostgreSQL: `pg_current_wal_lsn()` on the primary, `pg_last_wal_replay_lsn()` on replicas; MySQL: GTIDs)                 |
| Caches            | Treat the cache as another replica: invalidate on write or key the entry by version, or the cache breaks read-your-writes even when the database does not |

---

## 04. Serializability vs linearizability (E2.03)

### 04.01 Two different questions

These two words are often confused because both sound like "strong consistency". They answer different questions.

|                 | Linearizability                           | Serializability                                                                |
| --------------- | ----------------------------------------- | ------------------------------------------------------------------------------ |
| Field           | Distributed systems                       | Databases                                                                      |
| Unit            | Single operation on a single object       | Transaction over many objects                                                  |
| Promise         | Behaves like one copy; respects real time | Result equals some serial (one at a time) execution of the transactions        |
| Real-time order | Required                                  | Not required                                                                   |
| Guards against  | Stale reads                               | Concurrency anomalies between transactions (lost update, write skew, phantoms) |
| ACID letter     | Not in ACID                               | The I (strongest isolation level)                                              |

### 04.02 Serializable but not linearizable

Serializability allows any serial order, even one that contradicts real time.

```text
time  ------------------------------------------------------------>
T1:   [ BEGIN; write x = 1; COMMIT ]
T2:                                     [ BEGIN; read x -> 0; COMMIT ]
```

T2 started after T1 committed but read the old value. This is serializable (the serial order "T2 then T1" explains it) but not linearizable. It happens in practice when a serializable database serves T2 from an asynchronous read replica, or from an old snapshot.

### 04.03 Linearizable but not serializable

A key-value store with linearizable single-key operations and no transactions. Two clients each run "read x and y, then write one of them". Each single operation is linearizable, but the pair of operations is not atomic, so write skew is possible: both clients read the old state and both write, breaking an invariant across x and y that no serial order would break.

### 04.04 Strict serializability

**Strict serializability** = serializability + the serial order respects real time. If T1 commits before T2 starts, T1 appears before T2. It is linearizability applied to whole transactions, and the strongest model in this document.

| System                                                                   | Guarantee                                                  | Note                                                                    |
| ------------------------------------------------------------------------ | ---------------------------------------------------------- | ----------------------------------------------------------------------- |
| Google Spanner                                                           | Strict serializable (Google calls it external consistency) | Uses TrueTime and commit wait (E3)                                      |
| FoundationDB                                                             | Strict serializable                                        | Central sequencer for commit versions                                   |
| CockroachDB                                                              | Serializable; linearizable per key                         | Does not guarantee strict serializability across unrelated keys         |
| PostgreSQL `SERIALIZABLE`                                                | Serializable on one primary                                | Strict on the primary itself; reading from async replicas loses recency |
| Snapshot isolation (PostgreSQL `REPEATABLE READ`, Oracle "serializable") | Not serializable                                           | Allows write skew                                                       |

### 04.05 The hierarchy

```mermaid
flowchart TD
    SS[Strict serializable] --> SER[Serializable]
    SS --> LIN[Linearizable]
    LIN --> SEQ[Sequential]
    SEQ --> CAU[Causal]
    CAU --> SES[Session guarantees]
    SES --> EV[Eventual]
    SER --> SI[Snapshot isolation]
    SI --> RC[Read committed]
```

An arrow means "is stronger than and implies". The left branch is about transactions (isolation), the right about single operations (recency and order). Strict serializable is where they meet.

---

## 05. Choosing a model per piece of data

| Data                            | Weakest acceptable model                                                          | Why                                                   |
| ------------------------------- | --------------------------------------------------------------------------------- | ----------------------------------------------------- |
| Account balance on debit        | Strict serializable (or linearizable plus serializable transactions on one shard) | Must not overdraw on stale data                       |
| Username uniqueness             | Linearizable                                                                      | Two sign-ups must not both see "free"                 |
| Order status shown to its owner | Read-your-writes + monotonic reads                                                | User must see their own action; others can lag        |
| Comment thread                  | Causal                                                                            | Replies must not appear before what they reply to     |
| Product catalogue               | Eventual, with bounded lag                                                        | Seconds of staleness are fine                         |
| Like and view counters          | Eventual (CRDT counter)                                                           | Approximate is fine; must not lose increments forever |
| Live video frames               | Weak                                                                              | Late data is useless; drop it                         |

The habit to build: start from the weakest model the product accepts, then add exactly the guarantee that removes a user-visible anomaly. Paying for linearizability on data that does not need it costs latency and availability on every request (E1 PACELC).

---

## 06. Using this in a design interview

01. **Name the model per entity, not per system.** "Balances are strictly serializable within an account shard; the feed is causal; counters are eventual."
02. **Describe the anomaly, not only the label.** "With eventual consistency a user can post a comment, refresh and not see it. We add read-your-writes with an LSN token."
03. **Know the cost.** Linearizable writes cost a majority round trip; linearizable reads need a leader check or quorum. Put the number in milliseconds.
04. **Do not confuse the two S-words.** Serializability is about transactions; linearizability is about recency. If asked for "strong consistency", ask which one they mean, or say strict serializable if both.
05. **Remember caches.** A cache in front of a strongly consistent database makes the overall read path eventually consistent unless you invalidate or version it.
06. **Mention conflict resolution with eventual consistency.** LWW is the default in many stores and it silently drops writes.

---

## 07. Exercises with answers

### 07.01 Legal or not

**Question:** Register x starts at 0. Client A writes x = 1 from t = 0 to t = 10 ms. Client B reads x from t = 5 to t = 8 ms and gets 1. Client C reads x from t = 9 to t = 12 ms and gets 0. Is this history linearizable? Sequential?

**Answer:** Not linearizable: B's read finished at t = 8 with value 1, so the write's effect happened before t = 8. C started at t = 9, after B finished, so C must also see 1. Returning 0 means the value flipped back. It is sequentially consistent: the order "C reads 0, A writes 1, B reads 1" respects each client's own order (each client has one operation) and every client can agree on it. Sequential consistency ignores real time.

### 07.02 Which model breaks?

**Question:** In a chat app, Bob sees Carol's answer "Yes, 7 pm works" before he sees Alice's question "Dinner tomorrow?". Which model does the store violate, and which is the weakest model that prevents it?

**Answer:** Carol read Alice's question before replying, so the reply causally depends on the question. Seeing the reply without the question violates causal consistency. Eventual consistency allows it. The weakest model that prevents it is causal consistency (or, for Carol's own write, writes-follow-reads, propagated to readers).

### 07.03 Read-your-writes across devices

**Question:** A user changes their display name on the web app, then opens the mobile app and sees the old name. The web app already uses an LSN token in a cookie. Why did that not help, and what is the fix?

**Answer:** The token lives in the web browser's cookie, so the mobile app's request carries no token and is served by a lagging follower. Fix: keep the user's last write position server-side (for example a small record keyed by user ID in a fast store, with a TTL a bit longer than the worst replication lag). On each read, the gateway looks up that position and routes to a replica that has replayed past it, or to the leader. Alternative: route a user's reads to the leader for a short window after any write, tracked server-side.

### 07.04 Serializable but surprising

**Question:** A bank uses PostgreSQL with `SERIALIZABLE` isolation on the primary and serves balance reads from asynchronous replicas. A customer transfers money, gets a success response, and the balance page shows the old balance. Is serializability broken?

**Answer:** No. Serializability only promises that transactions behave as if run in some serial order, and an order in which the read ran before the transfer is legal. What is missing is recency, meaning linearizability or strict serializability. Fix: read balances for the account owner from the primary (or use a version token and wait for the replica to catch up), so the read reflects every transaction committed before it started.

### 07.05 Pick the model

**Question:** Choose the weakest acceptable model for: (a) shopping cart, (b) seat assignment on a flight, (c) a user's notification badge count, (d) a document in a collaborative editor.

**Answer:** (a) Eventual with a merge rule (add-wins set CRDT, as in Dynamo's cart): losing an "add" costs a sale, a resurrected removed item is a minor annoyance. Add read-your-writes so the user sees their own change. (b) Linearizable on the seat: two passengers must not get the same seat, so the "check free then assign" must be on fresh data, typically a conditional write on the seat row. (c) Eventual with monotonic reads: a badge that is a few seconds behind is fine, one that jumps 5, 3, 5 looks broken. (d) Causal, usually with strong eventual consistency from a CRDT or operational transformation, so edits stay in order relative to what each author saw and all copies converge.

### 07.06 Quorum is not linearizable

**Question:** A Cassandra-style store has N = 3, W = 2, R = 2 with last-write-wins. Give one way a read can return a value older than a read that completed earlier.

**Answer:** A write of x = 1 reaches replica 1 only and is still propagating (it has not yet reached a second replica, so it has not completed). Reader A queries replicas 1 and 2, sees x = 1 on replica 1 and returns it. Reader B starts after A finished and queries replicas 2 and 3, which both still hold x = 0, and returns 0. Real-time order is broken: B started after A and saw an older value. Fixing it needs read repair that writes the newest value back to a quorum before returning (the ABD approach), or routing through a leader. Clock skew under LWW adds another way: a later write with a lagging clock loses to an earlier one.

### 07.07 Strict serializability in one sentence

**Question:** Explain to an interviewer why Spanner needs strict serializability rather than plain serializability for a global bank ledger.

**Answer:** With plain serializability, a transfer that committed in Europe could be ordered after a balance check that started later in the US, so an auditor (or a second transfer) could act on a balance that the real world already knows is outdated. Strict serializability adds real-time order: anything that committed before a transaction started is always visible to it, which is what humans and downstream systems implicitly expect.

---
