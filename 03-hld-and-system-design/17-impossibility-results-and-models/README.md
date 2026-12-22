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

# E1. Impossibility Results and Models

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. CAP theorem (E1.01)](#01-cap-theorem-e101)
  - [01.01 The precise statement](#0101-the-precise-statement)
  - [01.02 What a partition actually means](#0102-what-a-partition-actually-means)
  - [01.03 The proof in one picture](#0103-the-proof-in-one-picture)
  - [01.04 What CAP really forces: CP or AP during a partition](#0104-what-cap-really-forces-cp-or-ap-during-a-partition)
  - [01.05 Common misreadings](#0105-common-misreadings)
  - [01.06 How to use CAP in a design](#0106-how-to-use-cap-in-a-design)
- [02. PACELC (E1.02)](#02-pacelc-e102)
  - [02.01 The statement](#0201-the-statement)
  - [02.02 Why consistency costs latency even without partitions](#0202-why-consistency-costs-latency-even-without-partitions)
  - [02.03 Classifying systems](#0203-classifying-systems)
  - [02.04 PACELC in a design discussion](#0204-pacelc-in-a-design-discussion)
- [03. Fallacies of distributed computing (E1.03)](#03-fallacies-of-distributed-computing-e103)
  - [03.01 The eight fallacies](#0301-the-eight-fallacies)
  - [03.02 The fallacies that are not on the list](#0302-the-fallacies-that-are-not-on-the-list)
  - [03.03 The core consequence: you cannot tell failure from slowness](#0303-the-core-consequence-you-cannot-tell-failure-from-slowness)
- [04. FLP impossibility and system models (E1.04)](#04-flp-impossibility-and-system-models-e104)
  - [04.01 System models: timing](#0401-system-models-timing)
  - [04.02 System models: node failures](#0402-system-models-node-failures)
  - [04.03 System models: links](#0403-system-models-links)
  - [04.04 Fault-tolerance thresholds](#0404-fault-tolerance-thresholds)
  - [04.05 FLP impossibility](#0405-flp-impossibility)
  - [04.06 How real systems escape FLP](#0406-how-real-systems-escape-flp)
  - [04.07 CAP and FLP side by side](#0407-cap-and-flp-side-by-side)
- [05. Using this in a design interview](#05-using-this-in-a-design-interview)
- [06. Exercises with answers](#06-exercises-with-answers)
  - [06.01 Is it a partition?](#0601-is-it-a-partition)
  - [06.02 Pick CP or AP per operation](#0602-pick-cp-or-ap-per-operation)
  - [06.03 Why not CA?](#0603-why-not-ca)
  - [06.04 PACELC numbers](#0604-pacelc-numbers)
  - [06.05 Sizing a consensus cluster](#0605-sizing-a-consensus-cluster)
  - [06.06 FLP in plain words](#0606-flp-in-plain-words)
  - [06.07 Timeout outcomes](#0607-timeout-outcomes)

---

## 00. Terms used throughout

| Term                          | Meaning                                                                                                                                                         |
| ----------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Node                          | One process (a server, a container) that holds state and talks to others over a network                                                                         |
| Replica                       | A node holding a copy of the same data as other nodes                                                                                                           |
| Message                       | A unit of data sent from one node to another over the network                                                                                                   |
| Partition (network partition) | The network drops or delays messages between some groups of nodes, while each group still works internally                                                      |
| Linearizability               | Every operation appears to take effect at one instant between its start and its end, and all clients see the same order; the "C" in CAP (full definition in E2) |
| Availability (CAP sense)      | Every request that reaches a non-failed node gets a non-error response, eventually                                                                              |
| Quorum                        | A subset of replicas large enough that any two such subsets overlap; usually a majority                                                                         |
| Consensus                     | Several nodes agree on one value (or one ordered log of values), even if some fail                                                                              |
| Safety property               | "Something bad never happens", e.g. two nodes never decide different values                                                                                     |
| Liveness property             | "Something good eventually happens", e.g. every request eventually gets an answer                                                                               |
| System model                  | The stated assumptions about timing (how slow things can be) and faults (how nodes and links can fail)                                                          |
| Timeout                       | A deadline after which a node stops waiting for a reply and assumes something went wrong                                                                        |
| Failure detector              | A component that decides, usually with timeouts, which nodes are suspected to have failed                                                                       |

Every result in this document is a statement about a system model.  
Change the model and the result changes.  
That is the single most useful habit for this part of the plan: before you argue about whether something is possible, say what you assume about clocks, delays and failures.

---

## 01. CAP theorem (E1.01)

### 01.01 The precise statement

Eric Brewer stated CAP as a conjecture in 2000.  
Seth Gilbert and Nancy Lynch proved a formal version in 2002. The formal version is narrower than the slogan "pick two of three":

> In an asynchronous network where messages can be lost, no read/write register can guarantee both linearizability and availability in every execution where a partition occurs.

The three letters, as the proof defines them:

| Letter | Proof definition                                                                        | What it is not                                                   |
| ------ | --------------------------------------------------------------------------------------- | ---------------------------------------------------------------- |
| C      | Linearizability of a single read/write register                                         | Not the C of ACID (that is "constraints hold")                   |
| A      | Every request received by a non-failed node returns a non-error response; no time bound | Not "99.99% uptime"; a node that answers after 30 s still counts |
| P      | The network may lose any number of messages between nodes                               | Not a property you choose; it is a fault that happens to you     |

### 01.02 What a partition actually means

A partition is any situation where some nodes cannot get messages to other nodes in time.  
From the inside, a node cannot tell these cases apart:

01. The other node crashed.
02. The other node is alive but the link between them is down.
03. The other node is alive but paused (a long garbage collection pause, a VM migration, a swapped-out process).
04. The message is just slow and will arrive in 5 seconds.

All four look the same: no reply before the timeout. That is why a "partition" in practice includes GC pauses, overloaded nodes and saturated links, not only cut cables.

Shapes of partitions seen in production:

| Shape                | Description                                               | Example                                                           |
| -------------------- | --------------------------------------------------------- | ----------------------------------------------------------------- |
| Clean split          | Nodes form two groups; inside each group everything works | A top-of-rack switch fails; one rack is isolated                  |
| Partial              | A can reach B, B can reach C, but A cannot reach C        | A misconfigured firewall rule between two subnets                 |
| Asymmetric           | A's messages reach B, B's replies do not reach A          | One direction of a link drops packets                             |
| Single node isolated | One node loses all connectivity                           | A NIC failure; the node keeps serving its local clients           |
| Gray failure         | Some messages pass, many are dropped or slow              | A link at 30% packet loss; health checks pass, real traffic fails |

Partial and asymmetric partitions are the dangerous ones.  
Many leader-election bugs come from a leader that can still reach clients but not its followers, or vice versa.

### 01.03 The proof in one picture

Two replicas, G1 and G2, hold register x = v0. The network between them drops every message.

```mermaid
sequenceDiagram
    participant C1 as Client 1
    participant G1 as Replica G1
    participant G2 as Replica G2
    participant C2 as Client 2
    C1->>G1: write x = v1
    G1--xG2: replicate x = v1 (lost)
    Note over G1,G2: partition, no messages cross
    C2->>G2: read x
    Note over G2: must answer (A) but has not seen v1
    G2-->>C2: returns v0
    Note over C1,C2: write finished before read started, read saw old value, not linearizable
```

If G1 must stay available, it must accept the write without hearing from G2. If G2 must stay available, it must answer the read without hearing from G1. G2 can only return v0, which breaks linearizability. To keep linearizability, one of them must refuse (or wait forever), which breaks availability.

### 01.04 What CAP really forces: CP or AP during a partition

Since partitions will happen, the real choice is what each operation does while one is in progress:

| Choice | Behaviour during a partition                                                      | Behaviour without a partition                        | Typical examples                                                 |
| ------ | --------------------------------------------------------------------------------- | ---------------------------------------------------- | ---------------------------------------------------------------- |
| CP     | The minority side (or the side without the leader) rejects or blocks requests     | Linearizable and available                           | etcd, ZooKeeper writes, Spanner, HBase                           |
| AP     | Every side keeps accepting reads and writes; replicas diverge and reconcile later | Usually eventually consistent; may be tuned stronger | Cassandra and DynamoDB with weak settings, Riak, DNS, CDN caches |

"CA" is not a real option for a system with more than one node over a network. It means "assumes partitions never happen", and when one does, the system behaves in an undefined way, often losing writes. A single-node PostgreSQL is "CA" only because it is not distributed.

### 01.05 Common misreadings

01. **"Pick two of three."** You do not pick P. You pick what to give up when P happens.
02. **"CP systems are unavailable."** A CP system is unavailable only on the minority side of a partition. Clients that can reach the majority keep working. Brewer noted in 2017 that Spanner is formally CP but its availability is above five nines because partitions on Google's private network are rare.
03. **"A system is CP or AP."** The choice is per operation and per configuration. Cassandra with `QUORUM` reads and writes behaves differently from `ONE`. MongoDB's behaviour depends on read and write concern. ZooKeeper writes are linearizable, but its default reads are served locally and can be stale.
04. **"AP means no consistency."** AP rules out linearizability during partitions. It still allows weaker guarantees such as causal consistency and session guarantees (E2).
05. **"CAP is about latency."** It is not. The proof allows unbounded response time. PACELC fills that gap.

### 01.06 How to use CAP in a design

Do not label the whole system.  
Walk through each piece of data and ask: if this replica cannot reach the others, should this operation fail or answer with possibly stale data?

| Data                     | During a partition                               | Reason                                                         |
| ------------------------ | ------------------------------------------------ | -------------------------------------------------------------- |
| Account balance on debit | Fail (CP)                                        | Double spend costs real money                                  |
| Seat reservation         | Fail (CP) or reserve from a pre-split local pool | Overselling a seat is a visible bug                            |
| Shopping cart contents   | Accept (AP), merge later                         | A lost "add to cart" costs a sale; a duplicate is cheap to fix |
| Like counter             | Accept (AP)                                      | Off by a few for a minute is fine                              |
| User profile read        | Serve stale (AP)                                 | Old display name for a minute is fine                          |

---

## 02. PACELC (E1.02)

### 02.01 The statement

Daniel Abadi proposed PACELC (2010, published in IEEE Computer in 2012) because CAP says nothing about the normal case:

> If there is a **P**artition, choose between **A**vailability and **C**onsistency; **E**lse (normal operation), choose between **L**atency and **C**onsistency.

The "else" half matters more day to day. Partitions are rare. Latency is paid on every request.

### 02.02 Why consistency costs latency even without partitions

To return a linearizable result, a replica must know it has the latest value.  
That requires talking to other replicas (a quorum or the leader) before answering:

- Synchronous replication: the write waits for at least one remote acknowledgement. Within a data centre that adds about 0.5 to 1 ms. Across regions (for example US East to EU West, about 70 to 80 ms RTT) it adds at least one cross-region round trip to every write.
- Linearizable reads: either read from the leader (cross-region hop if the leader is far away) or confirm with a quorum.

Serving from the nearest replica without coordination is fast but may be stale.  
That is the L vs C trade, with no partition anywhere.

### 02.03 Classifying systems

Classification from Abadi's paper and common usage. Most modern systems are configurable, so read this as "default posture".

| System                     | If partition | Else         | Notes                                                             |
| -------------------------- | ------------ | ------------ | ----------------------------------------------------------------- |
| Dynamo, Cassandra, Riak    | PA           | EL           | Tunable with quorum settings toward PC/EC                         |
| BigTable, HBase            | PC           | EC           | Single owner per row range                                        |
| VoltDB, H-Store, Megastore | PC           | EC           | Strong consistency first                                          |
| MongoDB                    | PA           | EC           | Abadi's classification; depends heavily on read and write concern |
| Yahoo PNUTS                | PC           | EL           | Per-record master; reads may be stale                             |
| Google Spanner             | PC           | EC           | Pays commit wait (E3) for external consistency                    |
| Azure Cosmos DB            | Configurable | Configurable | Five named consistency levels from strong to eventual             |

### 02.04 PACELC in a design discussion

A good sentence in an interview: "Partitions are rare, so the bigger question is the else branch.  
For the order ledger we take EC and pay the cross-region quorum latency; for the product catalog we take EL and read from the local replica, accepting seconds of staleness."

---

## 03. Fallacies of distributed computing (E1.03)

### 03.01 The eight fallacies

L. Peter Deutsch and colleagues at Sun listed seven false assumptions in the 1990s; James Gosling added the eighth. Each one, if believed, produces a specific class of bug.

| #   | Fallacy                    | Reality                                             | Design response                                                            |
| --- | -------------------------- | --------------------------------------------------- | -------------------------------------------------------------------------- |
| 01  | The network is reliable    | Packets drop, connections reset, switches fail      | Timeouts on every call, retries with backoff and jitter, idempotency keys  |
| 02  | Latency is zero            | Same-DC RTT about 0.5 ms; cross-region 50 to 150 ms | Avoid chatty APIs, batch, co-locate data and compute, cache                |
| 03  | Bandwidth is infinite      | Links saturate; egress is metered                   | Compression, pagination, binary formats, avoid large fan-out payloads      |
| 04  | The network is secure      | Any hop can be observed or tampered with            | TLS everywhere, mTLS between services, zero-trust auth                     |
| 05  | Topology does not change   | Nodes come and go; IPs change on every deploy       | Service discovery, health checks, short DNS TTLs, no hard-coded addresses  |
| 06  | There is one administrator | Many teams, clouds and vendors own pieces           | Versioned contracts, backward-compatible changes, clear ownership          |
| 07  | Transport cost is zero     | Serialisation burns CPU; cloud egress costs money   | Measure serialisation cost, keep traffic in-zone where possible            |
| 08  | The network is homogeneous | Mixed hardware, OSes, languages, protocols          | Standard protocols and formats (HTTP, gRPC, JSON, Protobuf)                |

### 03.02 The fallacies that are not on the list

Two more assumptions cause as many outages as the original eight:

- **Clocks are synchronised.** Clock skew between nodes is normal; ordering events by wall-clock timestamps from different machines is unsafe (E3).
- **A slow node is a dead node.** It may come back and act on stale beliefs, for example a paused leader that still thinks it holds a lock. Fencing tokens (E4) exist for this.

### 03.03 The core consequence: you cannot tell failure from slowness

When a request times out, three outcomes are possible: the request never arrived, it arrived and was processed but the reply was lost, or it is still being processed.  
The caller cannot know which. So:

- A retry may execute the operation twice. Make operations idempotent.
- "No reply" is never proof that nothing happened. Design for the unknown outcome.

This is the Two Generals problem in practice: over an unreliable link, no finite number of messages lets two parties be certain they both agree.  
Systems live with uncertainty and resolve it later (retries, reconciliation, idempotency) rather than removing it.

---

## 04. FLP impossibility and system models (E1.04)

### 04.01 System models: timing

A timing model states what you assume about message delays and processing speed.

| Model                 | Assumption                                                                                          | Can timeouts detect failure? | Realistic?                                        |
| --------------------- | --------------------------------------------------------------------------------------------------- | ---------------------------- | ------------------------------------------------- |
| Synchronous           | Known upper bound on message delay and processing time                                              | Yes, exactly                 | No, except some hardware and real-time systems    |
| Asynchronous          | No bound at all; messages arrive eventually, after any delay                                        | Never reliably               | Safe to assume, too pessimistic to build on alone |
| Partially synchronous | The system is asynchronous for unknown periods but eventually behaves synchronously for long enough | Eventually, if timeouts grow | Yes; this is the model real systems target        |

Partial synchrony (Dwork, Lynch and Stockmeyer, 1988) is the model behind Paxos, Raft and most production consensus: correctness never depends on timing, but progress does.

### 04.02 System models: node failures

| Model          | What a faulty node can do                                               | Recovery         | Example concern                                                                                                         |
| -------------- | ----------------------------------------------------------------------- | ---------------- | ----------------------------------------------------------------------------------------------------------------------- |
| Crash-stop     | Stops forever; never sends another message                              | Never comes back | Simplest model; mostly used in proofs                                                                                   |
| Crash-recovery | Stops, then restarts later with its durable state (disk), losing memory | Comes back       | Must persist anything it promised before replying; Raft persists `currentTerm`, `votedFor` and the log before answering |
| Omission       | Fails to send or receive some messages                                  | N/A              | Models dropped packets at a node                                                                                        |
| Byzantine      | Arbitrary behaviour: lies, sends conflicting messages, is compromised   | N/A              | Blockchains, aircraft control, untrusted parties                                                                        |

Most data-centre systems assume crash-recovery with non-Byzantine nodes: nodes may crash and restart, but they do not lie. Corrupted disks and buggy nodes are handled with checksums and testing, not Byzantine protocols.

### 04.03 System models: links

| Link model | Guarantee                                                                                           |
| ---------- | --------------------------------------------------------------------------------------------------- |
| Reliable   | Every message sent is delivered exactly once; no invention                                          |
| Fair-loss  | Messages may be lost, duplicated or reordered, but if you keep retrying, it eventually gets through |
| Arbitrary  | An active adversary may drop, change or inject messages                                             |

A fair-loss link plus retries plus deduplication gives you a reliable link.  
That is what TCP does within one connection, and what idempotency keys do across connections.

### 04.04 Fault-tolerance thresholds

How many nodes n you need to tolerate f faulty ones while still making progress safely:

| Fault model           | Nodes needed | f = 1 | f = 2 | Why                                                     |
| --------------------- | ------------ | ----- | ----- | ------------------------------------------------------- |
| Crash (consensus)     | n >= 2f + 1  | 3     | 5     | Any two majorities overlap in at least one correct node |
| Byzantine (consensus) | n >= 3f + 1  | 4     | 7     | Overlaps must contain a majority of honest nodes        |

This is why etcd and ZooKeeper clusters have 3 or 5 members.  
A 4-node cluster tolerates only 1 failure (majority is 3), the same as 3 nodes, while adding another machine that can fail.

### 04.05 FLP impossibility

Fischer, Lynch and Paterson, 1985:

> In an asynchronous system, no deterministic consensus algorithm can guarantee termination if even one process may crash.

What it says, and what it does not:

| FLP says                                                                                   | FLP does not say                    |
| ------------------------------------------------------------------------------------------ | ----------------------------------- |
| You cannot guarantee both safety and liveness in a fully asynchronous model with one crash | Consensus is impossible in practice |
| There is always some schedule of message delays that keeps the algorithm undecided forever | That schedule is likely             |
| The root cause is that a crashed node and a slow node are indistinguishable                | Timeouts are useless                |

### 04.06 How real systems escape FLP

Each escape weakens one assumption of the theorem:

| Escape                         | Assumption weakened     | Used by                                                                                      |
| ------------------------------ | ----------------------- | -------------------------------------------------------------------------------------------- |
| Partial synchrony and timeouts | "Fully asynchronous"    | Paxos, Raft, ZAB: always safe; live once the network is stable long enough to elect a leader |
| Failure detectors              | "Cannot detect crashes" | Chandra and Toueg showed an eventually accurate detector is enough                           |
| Randomisation                  | "Deterministic"         | Ben-Or style protocols terminate with probability 1                                          |

The practical takeaway: every production consensus system chooses safety always, liveness when conditions allow.  
During a bad network period, Raft may spend a long time in repeated elections and accept no writes, but it will never let two leaders commit conflicting entries for the same term.

### 04.07 CAP and FLP side by side

|                  | CAP                                           | FLP                                                     |
| ---------------- | --------------------------------------------- | ------------------------------------------------------- |
| Problem          | Read/write register                           | Consensus                                               |
| Fault            | Network partition (lost messages)             | One crashed process                                     |
| Timing model     | Asynchronous                                  | Asynchronous                                            |
| Impossible       | Linearizable and available during a partition | Guaranteed agreement and guaranteed termination         |
| Practical answer | Choose per operation: CP or AP                | Stay safe always; make progress under partial synchrony |

---

## 05. Using this in a design interview

01. **State the model early.** "I assume crash-recovery nodes, no Byzantine faults, partially synchronous network, clocks skewed by up to a few hundred milliseconds." One sentence, and every later claim has a basis.
02. **Use CAP per operation, not per system.** Name which operations must fail during a partition and which may serve stale data, with a business reason for each.
03. **Move to PACELC quickly.** Interviewers value "partitions are rare; the real cost of strong consistency is latency on every request, here is how much".
04. **Put numbers on it.** "Synchronous cross-region replication adds about 70 ms to each write" beats "it is slower".
05. **Treat timeouts as unknown outcomes.** Whenever you draw an arrow between services, say what happens on timeout: retry with an idempotency key, or reconcile.
06. **Size quorums correctly.** 3 or 5 nodes for consensus groups; explain 2f + 1.
07. **Avoid the traps.** Do not say "we choose CA", do not equate CAP consistency with ACID consistency, and do not claim exactly-once delivery over a network (E5).

---

## 06. Exercises with answers

### 06.01 Is it a partition?

**Question:** A 5-node cluster has one node whose JVM enters a 40-second stop-the-world GC pause. The other four nodes cannot reach it. Is this a partition from the cluster's point of view, and what must the paused node assume when it wakes up?

**Answer:** Yes. To the other nodes it is indistinguishable from a crash or a network cut: messages to it get no reply before the timeout. The four nodes still hold a majority, so a CP system keeps working and may elect a new leader. When the paused node wakes up, it must assume its view is stale: any leadership, lease or lock it held may have been given to someone else. It must check its term or lease before acting, and the rest of the system should reject its writes using terms or fencing tokens (E4).

### 06.02 Pick CP or AP per operation

**Question:** For a hotel booking system spread over two regions, decide CP or AP during a cross-region partition for: (a) searching availability, (b) confirming a booking for the last room, (c) adding a hotel review, (d) cancelling a booking.

**Answer:** (a) AP: search may show slightly stale availability; the booking step re-checks. (b) CP: the region that does not own that hotel's inventory must refuse or forward, otherwise both regions can sell the last room. A common design gives each hotel a home region that owns its inventory. (c) AP: accept locally, replicate later; order among reviews does not matter. (d) Accept the request durably (AP in the sense of "take it in"), but apply it on the owning region; until then, show "cancellation pending". Cancelling twice is idempotent, so merging is easy.

### 06.03 Why not CA?

**Question:** A colleague proposes a "CA" design: two replicas with synchronous replication and no failover logic, arguing the network is reliable in their data centre. What happens when the link between the replicas fails?

**Answer:** One of two things, both bad. If the primary waits for the replica, every write blocks forever, so the system is unavailable, which is the CP outcome with no planned failover. If someone adds a timeout that lets the primary continue alone, and the replica is also promoted by an operator or script, both accept writes and the data diverges (split brain), which is AP with no merge strategy. "CA" only postpones the decision to the worst moment. The design should state which side wins (for example via a third witness node to form a majority) and what the other side does.

### 06.04 PACELC numbers

**Question:** A service runs in US East and EU West (RTT 75 ms). Writes go to a leader in US East with synchronous replication to EU West. A user in the EU performs a write. Roughly what latency does the database add, and how would an EL design change it?

**Answer:** The EU client's write first travels to the US East leader (about 75 ms round trip from the EU), then the leader waits for the EU replica's acknowledgement (another 75 ms round trip). About 150 ms before the write is confirmed, ignoring local processing. An EL design would accept the write at the EU replica and replicate asynchronously, giving a few milliseconds of latency, at the cost of conflicting writes during concurrent updates and possible loss of acknowledged writes if a region fails. A middle option is to home each user's data in their own region, so most writes are local and still strongly consistent for that user.

### 06.05 Sizing a consensus cluster

**Question:** You need a configuration store that survives the loss of any two nodes. How many nodes for a crash-fault Raft cluster, and why is 6 nodes a worse choice than 5?

**Answer:** n >= 2f + 1 = 5. With 6 nodes, the majority is 4, so the cluster still tolerates only 2 failures, but every write must reach 4 nodes instead of 3, which is slower, and there is one more machine that can fail. Even-sized clusters also allow a 3 to 3 split where neither side has a majority.

### 06.06 FLP in plain words

**Question:** An interviewer asks: "If FLP says consensus is impossible, how does etcd work?" Answer in three sentences.

**Answer:** FLP proves that in a fully asynchronous network, no deterministic algorithm can guarantee it will always decide if one node may crash, because a crashed node cannot be told apart from a slow one. etcd uses Raft, which never violates safety (no two leaders commit different values in the same term) and uses timeouts to make progress only when the network is stable enough to elect a leader. So etcd gives up guaranteed termination in the worst case, and in practice that worst case is rare and temporary.

### 06.07 Timeout outcomes

**Question:** A payment service calls a card processor and gets a timeout after 5 seconds. List the possible states of the payment and the right next step.

**Answer:** Three states: the request never reached the processor (not charged), it was processed and the reply was lost (charged), or it is still in progress (will be charged). The service must not report failure to the user or blindly retry without protection. Correct steps: retry with the same idempotency key so the processor returns the original result instead of charging twice, or query the processor for the status of that key. Until resolved, the payment stays in a "pending/unknown" state, and a reconciliation job closes any that remain unknown.

---
