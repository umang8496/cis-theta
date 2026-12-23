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

# E3. Time and Ordering

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. Physical clocks, skew and NTP (E3.01)](#01-physical-clocks-skew-and-ntp-e301)
  - [01.01 Two clocks in every machine](#0101-two-clocks-in-every-machine)
  - [01.02 Why clocks drift](#0102-why-clocks-drift)
  - [01.03 How NTP works](#0103-how-ntp-works)
  - [01.04 How the correction is applied](#0104-how-the-correction-is-applied)
  - [01.05 What accuracy to expect](#0105-what-accuracy-to-expect)
  - [01.06 Leap seconds](#0106-leap-seconds)
  - [01.07 What goes wrong when you trust wall clocks](#0107-what-goes-wrong-when-you-trust-wall-clocks)
- [02. Logical clocks (E3.02)](#02-logical-clocks-e302)
  - [02.01 Why logical clocks](#0201-why-logical-clocks)
  - [02.02 Lamport clocks](#0202-lamport-clocks)
  - [02.03 Vector clocks](#0203-vector-clocks)
  - [02.04 Version vectors: vector clocks for data](#0204-version-vectors-vector-clocks-for-data)
  - [02.05 Hybrid logical clocks (HLC)](#0205-hybrid-logical-clocks-hlc)
  - [02.06 Choosing an ordering mechanism](#0206-choosing-an-ordering-mechanism)
- [03. TrueTime and commit wait (E3.03)](#03-truetime-and-commit-wait-e303)
  - [03.01 The idea: admit the error, then bound it](#0301-the-idea-admit-the-error-then-bound-it)
  - [03.02 How ε is kept small](#0302-how-ε-is-kept-small)
  - [03.03 Commit wait](#0303-commit-wait)
  - [03.04 What commit wait buys](#0304-what-commit-wait-buys)
  - [03.05 Without TrueTime](#0305-without-truetime)
- [04. Using this in a design interview](#04-using-this-in-a-design-interview)
- [05. Exercises with answers](#05-exercises-with-answers)
  - [05.01 Monotonic or wall clock](#0501-monotonic-or-wall-clock)
  - [05.02 NTP offset](#0502-ntp-offset)
  - [05.03 LWW data loss](#0503-lww-data-loss)
  - [05.04 Concurrent or ordered](#0504-concurrent-or-ordered)
  - [05.05 Lamport limits](#0505-lamport-limits)
  - [05.06 HLC step](#0506-hlc-step)
  - [05.07 Commit wait](#0507-commit-wait)
  - [05.08 Design call](#0508-design-call)

---

## 00. Terms used throughout

| Term                           | Meaning                                                                                                                 |
| ------------------------------ | ----------------------------------------------------------------------------------------------------------------------- |
| Event                          | Something that happens at one node: a local step, sending a message, or receiving one                                   |
| Physical clock                 | A hardware oscillator (usually quartz) plus a counter that the OS turns into a time reading                             |
| Time-of-day clock (wall clock) | The clock that reports calendar time, e.g. 2026-12-20T13:30:00Z; can jump forward or backward when corrected            |
| Monotonic clock                | A clock that only moves forward and is meant for measuring durations; its absolute value is meaningless across machines |
| Drift                          | How fast a clock gains or loses time relative to true time, measured in ppm (parts per million)                         |
| Skew (offset)                  | The difference between two clocks' readings at the same instant                                                         |
| UTC                            | Coordinated Universal Time, the reference civil time scale                                                              |
| NTP                            | Network Time Protocol: synchronises a machine's clock with time servers over the network                                |
| Happens-before (a -> b)        | a could have influenced b: same node in order, or a is a send and b its receive, or a chain of those (defined in E2)    |
| Concurrent events (a or b)     | Neither a -> b nor b -> a; neither could have influenced the other                                                      |
| Logical clock                  | A counter that orders events by causality, not by real time                                                             |
| Uncertainty interval           | A range [earliest, latest] that is guaranteed to contain true time                                                      |

The core problem of this document: there is no single "now" across machines.  
Every technique below either measures how wrong the clocks can be, or stops using real time for ordering.

---

## 01. Physical clocks, skew and NTP (E3.01)

### 01.01 Two clocks in every machine

| Clock       | Java                                          | Rust                | Linux             | Use it for                                                                   | Never use it for                                                   |
| ----------- | --------------------------------------------- | ------------------- | ----------------- | ---------------------------------------------------------------------------- | ------------------------------------------------------------------ |
| Time-of-day | `System.currentTimeMillis()`, `Instant.now()` | `SystemTime::now()` | `CLOCK_REALTIME`  | Timestamps shown to humans, log lines, expiry dates stored in data           | Measuring how long something took; ordering events across machines |
| Monotonic   | `System.nanoTime()`                           | `Instant::now()`    | `CLOCK_MONOTONIC` | Timeouts, latency measurement, rate limiters, lease countdown on one machine | Comparing values between machines or across reboots                |

The time-of-day clock can jump backward when NTP steps it, so `end - start` measured with it can be negative.  
A timeout computed with it can fire early or never.  
Measure durations with the monotonic clock.

### 01.02 Why clocks drift

A quartz oscillator's frequency changes with temperature, age and voltage.  
Typical server clocks drift by tens of ppm. Google's Spanner design assumes a worst case of 200 ppm.

| Drift   | Error per hour | Error per day |
| ------- | -------------- | ------------- |
| 10 ppm  | 36 ms          | 0.86 s        |
| 50 ppm  | 180 ms         | 4.3 s         |
| 200 ppm | 720 ms         | 17.3 s        |

So an unsynchronised fleet drifts apart by seconds per day. Synchronisation is mandatory; the question is how close it gets.

### 01.03 How NTP works

Time sources are arranged in strata:

| Stratum     | What it is                                                             |
| ----------- | ---------------------------------------------------------------------- |
| 0           | Reference clock: GPS receiver, atomic clock; not on the network itself |
| 1           | Server directly attached to a stratum 0 source                         |
| 2           | Server synchronised to stratum 1 servers                               |
| 3 and below | Each level syncs to the one above; your hosts usually sit here         |

One NTP exchange records four timestamps:

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Time server
    Note over C: t1 = client send time
    C->>S: request
    Note over S: t2 = server receive time
    Note over S: t3 = server send time
    S-->>C: reply with t2 and t3
    Note over C: t4 = client receive time
```

```text
round-trip delay  d     = (t4 - t1) - (t3 - t2)
clock offset      theta = ((t2 - t1) + (t3 - t4)) / 2
```

The formula assumes the request and the reply took equal time.  
If the paths are asymmetric (different routes, a queue in one direction), the offset is wrong by up to d / 2 and NTP cannot detect it.

Worked example: t1 = 100.000, t2 = 100.060, t3 = 100.061, t4 = 100.041 (seconds).
d = (100.041 - 100.000) - (100.061 - 100.060) = 0.041 - 0.001 = 0.040 s.
theta = ((0.060) + (0.020)) / 2 = 0.040 s, so the client is about 40 ms behind the server, with an error of up to 20 ms if the paths were asymmetric.

### 01.04 How the correction is applied

| Method | What happens                                                                                      | Side effect                                                                   |
| ------ | ------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------- |
| Slew   | The clock runs slightly faster or slower until the offset is gone (ntpd caps the rate at 500 ppm) | Smooth and monotonic in direction, but correcting 1 s takes over half an hour |
| Step   | The clock jumps to the correct time (ntpd steps when the offset exceeds 128 ms by default)        | The time-of-day clock can go backward; code that trusted it breaks            |

### 01.05 What accuracy to expect

| Setup                                                           | Typical offset between hosts                                         |
| --------------------------------------------------------------- | -------------------------------------------------------------------- |
| Public NTP pool over the internet                               | Several ms to tens of ms; worse under asymmetric routes              |
| NTP or chrony to servers in the same data centre                | Sub-millisecond to about 1 ms                                        |
| Cloud time services (AWS Time Sync, Google internal NTP)        | Sub-millisecond; AWS offers microsecond-level on supported instances |
| PTP (IEEE 1588) with hardware timestamping in NICs and switches | Sub-microsecond                                                      |
| GPS receiver per rack                                           | Around 100 ns, if the antenna and receivers are healthy              |

These are typical, not guaranteed.  
NTP does not give you a bound you can safely build correctness on, because a misconfigured server, a firewall blocking UDP 123, or a VM pause can push a host far off without anyone noticing.

### 01.06 Leap seconds

UTC occasionally inserted a leap second (23:59:60).  
Many systems did not handle it, and past leap seconds caused outages (high CPU in kernels and JVMs in 2012, DNS issues in 2017).  
Common mitigation: **leap smearing**, where time servers spread the extra second over many hours (Google and AWS smear over 24 hours), so clocks never show 23:59:60.  
All servers in one system must use the same smear, or they disagree by up to 0.5 s during the window.  
The General Conference on Weights and Measures decided in 2022 to stop adding leap seconds by 2035.

### 01.07 What goes wrong when you trust wall clocks

| Use of wall clock                                                             | Failure                                                                                                                  |
| ----------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------ |
| Last-write-wins conflict resolution                                           | Node B's clock is 100 ms behind; B's later write gets an earlier timestamp and loses; the newer data is silently dropped |
| Ordering log lines from different hosts                                       | Effects appear before causes in the merged log                                                                           |
| Lease or lock expiry checked on a different host than the one that granted it | Two holders at once if their clocks disagree (E4)                                                                        |
| "Generate ID from timestamp" with a clock that stepped back                   | Duplicate or non-monotonic IDs (E6)                                                                                      |
| Measuring request duration with wall clock                                    | Negative or huge latencies during a step                                                                                 |

---

## 02. Logical clocks (E3.02)

### 02.01 Why logical clocks

Most systems do not need real time to order events; they need causal order: if a could have influenced b, then a comes first.  
Logical clocks give that order with counters, so clock skew does not matter at all.

### 02.02 Lamport clocks

Leslie Lamport, 1978. Each node keeps one integer counter L.

Rules:

01. Before each local event or send, L = L + 1.
02. Every message carries the sender's L.
03. On receive with timestamp Lm: L = max(L, Lm) + 1.

Example with three nodes:

```mermaid
sequenceDiagram
    participant A
    participant B
    participant C
    Note over A: a1 local, L=1
    A->>B: send m1 with L=2
    Note over B: receive m1, L = max(0,2)+1 = 3
    Note over C: c1 local, L=1
    B->>C: send m2 with L=4
    Note over C: receive m2, L = max(1,4)+1 = 5
```

Property:

- If a -> b then L(a) < L(b). Always.
- If L(a) < L(b), you **cannot** conclude a -> b. They may be concurrent. In the example, c1 (L = 1) and a1 (L = 1) are concurrent, and so is c1 with B's receive (L = 3), even though 1 < 3.

Total order: break ties with the node ID, comparing (L, nodeId). This gives every node the same total order that is consistent with causality.  
It is the basis of Lamport's mutual exclusion algorithm and of total-order broadcast designs.

Limitation: Lamport clocks cannot detect concurrency, so they cannot tell a real conflict (two concurrent writes) from an overwrite (a later write that saw the earlier one).

### 02.03 Vector clocks

Each node i keeps a vector V of n counters, one per node.

Rules:

01. Before each local event or send at node i: V[i] = V[i] + 1.
02. Every message carries the whole vector.
03. On receive at node i with vector Vm: V[k] = max(V[k], Vm[k]) for every k, then V[i] = V[i] + 1.

Comparison:

| Relation            | Condition                                                             |
| ------------------- | --------------------------------------------------------------------- |
| a -> b              | `V(a)[k]` <= `V(b)[k]` for every k, and they differ in at least one k |
| b -> a              | The reverse                                                           |
| a or b (concurrent) | Neither: some entries larger in a, some larger in b                   |

Worked example with nodes A, B, C:

| Step | Event          | A's vector | B's vector | C's vector |
| ---- | -------------- | ---------- | ---------- | ---------- |
| 01   | A writes x = 1 | [1,0,0]    | [0,0,0]    | [0,0,0]    |
| 02   | A sends to B   | [2,0,0]    | [0,0,0]    | [0,0,0]    |
| 03   | B receives     | [2,0,0]    | [2,1,0]    | [0,0,0]    |
| 04   | B writes x = 2 | [2,0,0]    | [2,2,0]    | [0,0,0]    |
| 05   | C writes x = 3 | [2,0,0]    | [2,2,0]    | [0,0,1]    |

Compare B's write [2,2,0] with A's write [1,0,0]: every entry is greater or equal, so A's write happened before B's; B's value overwrites.  
Compare B's write [2,2,0] with C's write [0,0,1]: B is larger in two entries, C in one.  
They are concurrent: a real conflict that the application or a CRDT must merge.

Cost: one counter per node, so the vector grows with the number of participants. With thousands of clients writing, this becomes large.

### 02.04 Version vectors: vector clocks for data

Databases use the same idea per data item, with one entry per **replica** (not per client), to detect conflicting versions of a key:

- Each replica that accepts a write to the key increments its own entry in the key's version vector.
- On sync, replicas compare vectors: if one dominates, keep it; if they are concurrent, keep both as **siblings** and let the reader or a merge function resolve them.
- Amazon's Dynamo paper and Riak use this. Riak later adopted **dotted version vectors** to avoid false conflicts when many clients write through the same replica.

Keeping entries per replica (a handful) instead of per client (millions) keeps vectors small.

### 02.05 Hybrid logical clocks (HLC)

Kulkarni and colleagues, 2014. Goal: timestamps that respect causality like Lamport clocks, but stay close to real time so humans and range queries ("give me data as of 10:00") can use them, and fit in 64 bits.

Each timestamp is a pair (l, c): l is the largest physical time seen so far, c is a counter that breaks ties when l does not advance.

Rules, with pt = local physical clock reading:

```text
Local event or send:
  l_new = max(l, pt)
  c     = (l_new == l) ? c + 1 : 0
  l     = l_new

Receive message with (l_m, c_m):
  l_new = max(l, l_m, pt)
  if   l_new == l and l_new == l_m:  c = max(c, c_m) + 1
  elif l_new == l:                    c = c + 1
  elif l_new == l_m:                  c = c_m + 1
  else:                               c = 0
  l = l_new
```

Properties:

| Property            | Meaning                                                                             |
| ------------------- | ----------------------------------------------------------------------------------- |
| Causality           | a -> b implies HLC(a) < HLC(b), same guarantee as Lamport                           |
| Close to real time  | l never exceeds true time by more than the clock skew bound                         |
| Fixed size          | Fits a 64-bit integer (for example 48 bits of milliseconds plus 16 bits of counter) |
| No special hardware | Works with ordinary NTP                                                             |

Used by CockroachDB, YugabyteDB and MongoDB (its cluster time). HLC does not remove skew; it guarantees that skew never breaks causal order.  
CockroachDB additionally assumes a maximum clock offset (500 ms by default), treats a read that sees a value within that uncertainty window as ambiguous and restarts it at a higher timestamp,  
and shuts down a node whose clock drifts too far from the others.

### 02.06 Choosing an ordering mechanism

| Mechanism            | Detects concurrency          | Close to real time       | Size                    | Typical use                                                       |
| -------------------- | ---------------------------- | ------------------------ | ----------------------- | ----------------------------------------------------------------- |
| Wall-clock timestamp | No                           | Yes, within skew         | 8 bytes                 | Display, logs, TTLs; LWW only if loss is acceptable               |
| Lamport clock        | No                           | No                       | 8 bytes                 | Total order consistent with causality; consensus terms and epochs |
| Vector clock         | Yes                          | No                       | One counter per node    | Causal broadcast, debugging, small fixed groups                   |
| Version vector       | Yes                          | No                       | One counter per replica | Conflict detection per key in multi-leader and leaderless stores  |
| HLC                  | No (orders, does not detect) | Yes                      | 8 bytes                 | MVCC timestamps, snapshot reads, change feeds in distributed SQL  |
| TrueTime interval    | N/A, gives bounded real time | Yes, with explicit error | Two timestamps          | Strict serializability (Spanner)                                  |

---

## 03. TrueTime and commit wait (E3.03)

### 03.01 The idea: admit the error, then bound it

Spanner does not pretend clocks are synchronised. It makes the uncertainty explicit and small.

| API            | Returns                                                        |
| -------------- | -------------------------------------------------------------- |
| `TT.now()`     | An interval [earliest, latest] guaranteed to contain true time |
| `TT.after(t)`  | True if t has definitely passed (t < earliest)                 |
| `TT.before(t)` | True if t has definitely not arrived (t > latest)              |

The half-width of the interval is epsilon (ε). In the 2012 Spanner paper, ε was typically between 1 and 7 ms, about 4 ms on average.

### 03.02 How ε is kept small

- Every data centre has time masters with GPS receivers and some with atomic clocks. GPS and atomic clocks fail in different ways, so they cross-check each other.
- Every machine runs a daemon that polls several masters (in its own and other data centres) every 30 seconds and rejects outliers.
- Between polls, the daemon assumes worst-case drift of 200 ppm, so ε grows from about 1 ms to about 7 ms over the 30 s cycle, then drops back after the next sync.
- A machine whose clock drifts beyond the bound is evicted.

### 03.03 Commit wait

Goal: external consistency (strict serializability, E2): if transaction T1 commits before T2 starts in real time, then T1's commit timestamp s1 < T2's timestamp s2.

Protocol for a read-write transaction, after it has acquired its locks:

01. Pick commit timestamp s = `TT.now().latest`. True time is now at most s.
02. Commit wait: do not make the write visible or acknowledge the client until `TT.after(s)` is true, meaning true time has definitely passed s.
03. Release locks and reply.

```mermaid
sequenceDiagram
    participant C as Client
    participant L as Spanner leader
    C->>L: commit T1
    Note over L: locks held, s1 = TT.now().latest
    Note over L: commit wait, about 2 epsilon, until TT.after(s1)
    L-->>C: committed at s1
    Note over C: any transaction that starts now sees true time above s1
```

Why it works: when the client receives the acknowledgment, true time is already greater than s1.  
Any T2 that starts afterwards will pick s2 = `TT.now().latest`, which is at least true time, so s2 > s1.  
Timestamp order now matches real-time order, on every machine in the world, without the machines talking to each other about it.

Cost: the wait is about 2ε, a few milliseconds, and it overlaps with Paxos replication (which takes longer anyway across regions).  
Smaller ε directly means lower commit latency, which is why Google invests in clock hardware.

### 03.04 What commit wait buys

| Benefit                                 | How                                                                                                                                       |
| --------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- |
| Lock-free snapshot reads anywhere       | A read-only transaction picks a timestamp and reads any sufficiently up-to-date replica at that timestamp; no locks, no leader round trip |
| Globally consistent backups and queries | "Read the whole database as of time t" is a consistent snapshot across all shards                                                         |
| Strict serializability across shards    | Real-time order holds even between transactions that never touch the same data                                                            |

### 03.05 Without TrueTime

Systems on ordinary clocks pick a different trade:

| System                  | Approach                                                                                 | Cost                                                                                                                            |
| ----------------------- | ---------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| CockroachDB, YugabyteDB | HLC plus an assumed maximum offset; reads inside the uncertainty window restart          | Occasional read restarts; correctness depends on the offset assumption holding; no strict serializability across unrelated keys |
| FoundationDB            | A central sequencer hands out commit versions                                            | The sequencer is a coordination point; works within one region                                                                  |
| AWS ClockBound          | Open-source daemon that exposes a TrueTime-style interval from the AWS Time Sync Service | Requires the time service and hardware support; your code must use the interval correctly                                       |

The lesson for design: clocks can be used for correctness only when the error is bounded and the system waits out the bound.  
Otherwise use logical clocks or a single sequencer.

---

## 04. Using this in a design interview

01. **Never order cross-machine events by wall-clock timestamps** unless you state the skew bound and what happens when it is exceeded.
02. **Name the right clock for timeouts.** "Lease countdown uses the monotonic clock on the holder; the lock service also issues fencing tokens because pauses happen."
03. **Use version vectors when you need to detect conflicts**, and say what happens to concurrent writes: siblings, CRDT merge, or LWW with accepted loss.
04. **Mention HLC for distributed SQL and change streams**: causal and close to real time in 64 bits.
05. **Explain commit wait in two sentences** if Spanner comes up: pick the latest possible time, wait until it has definitely passed, so later transactions get larger timestamps.
06. **Give numbers.** Same-DC NTP about 1 ms; internet NTP tens of ms; TrueTime ε 1 to 7 ms; commit wait about 2ε.

---

## 05. Exercises with answers

### 05.01 Monotonic or wall clock

**Question:** A rate limiter allows 100 requests per rolling second per user, computing windows with `System.currentTimeMillis()`. During an NTP step of -2 s, what happens, and what is the fix?

**Answer:** Time jumps back 2 s, so the current request's timestamp is earlier than recorded ones. Depending on the code, the window math produces negative ages (requests never expire, the user is blocked) or old entries look like they are in the future. Fix: use `System.nanoTime()` for window arithmetic within one process. If the limiter is distributed (Redis), let the single Redis server's clock define time (for example via `TIME` or server-side scripts) instead of each client's clock.

### 05.02 NTP offset

**Question:** t1 = 50.000, t2 = 50.120, t3 = 50.122, t4 = 50.010 seconds. Compute the delay and the offset. What is the worst-case error of the offset?

**Answer:** d = (50.010 - 50.000) - (50.122 - 50.120) = 0.010 - 0.002 = 0.008 s. theta = ((50.120 - 50.000) + (50.122 - 50.010)) / 2 = (0.120 + 0.112) / 2 = 0.116 s, so the client is about 116 ms behind. Worst-case error from path asymmetry is d / 2 = 4 ms.

### 05.03 LWW data loss

**Question:** Two replicas use last-write-wins with wall-clock timestamps. Replica B's clock is 300 ms behind. A user updates their address on A at true time 10:00:00.000, then 100 ms later corrects it on B. Which version survives, and why?

**Answer:** A stamps 10:00:00.000. B's correction happens at true 10:00:00.100, but B's clock reads 09:59:59.800. LWW keeps the highest timestamp, A's version, so the correction is silently lost, even though it came later and saw the first write. Fixes: version vectors to detect that B's write descends from A's (if B had read it) or is concurrent, HLC timestamps so that B's write after reading A's value is ordered after it, or route all writes for one user to one leader.

### 05.04 Concurrent or ordered

**Question:** Three versions of a key have vector clocks V1 = [2,1,0], V2 = [2,2,0], V3 = [1,1,3]. Which pairs are ordered and which are concurrent? Which versions must the store keep?

**Answer:** V1 vs V2: V2 >= V1 everywhere and differs in B's entry, so V1 -> V2. V1 vs V3: V1 is larger in A's entry, V3 in C's, so concurrent. V2 vs V3: V2 larger in A and B, V3 larger in C, so concurrent. V1 is obsolete (V2 supersedes it). The store keeps V2 and V3 as siblings until a merge produces a version that dominates both, for example [2,2,3] plus one increment by the merging replica.

### 05.05 Lamport limits

**Question:** Event a has Lamport time 5 and event b has Lamport time 9. Can you say that a happened before b? What if they were vector clocks [3,1] and [4,2]?

**Answer:** With Lamport clocks, no. L(a) < L(b) is consistent with a -> b and with a and b being concurrent; only the converse holds (if a -> b then L(a) < L(b)). With vector clocks [3,1] <= [4,2] in every entry and different, so yes, a -> b. That is exactly the extra information vector clocks carry.

### 05.06 HLC step

**Question:** A node has HLC (l = 1000, c = 2) and its physical clock reads 998. It receives a message stamped (l_m = 1000, c_m = 5). What is its new HLC? Then its physical clock reaches 1003 and it sends a message. What does it stamp?

**Answer:** Receive: l_new = max(1000, 1000, 998) = 1000. Both l and l_m equal l_new, so c = max(2, 5) + 1 = 6. New HLC (1000, 6). Send at pt = 1003: l_new = max(1000, 1003) = 1003, which differs from the old l, so c = 0. Stamp (1003, 0). Notice the physical clock lagging at 998 did not break causality: the receive is ordered after the message.

### 05.07 Commit wait

**Question:** TrueTime returns [100.000, 100.006] when a Spanner transaction is ready to commit. What timestamp is chosen, how long does commit wait last at minimum, and what would go wrong if Spanner acknowledged immediately?

**Answer:** s = latest = 100.006. The leader waits until `TT.now().earliest` > 100.006; with ε = 3 ms that is about 6 ms (2ε). If it acknowledged immediately, true time could still be 100.000. A client could then start a new transaction on another machine whose TrueTime reads [100.001, 100.004], pick s2 = 100.004 < s1, and the later transaction would be ordered before the earlier one, possibly missing its writes. That breaks external consistency.

### 05.08 Design call

**Question:** You are designing a globally distributed audit log where entries from many services must be shown in an order that never puts an effect before its cause, and roughly in real-time order otherwise. No special clock hardware is available. Which mechanism do you choose?

**Answer:** HLC timestamps on every entry, propagated on every request between services (for example in a header), so that any entry caused by another gets a larger timestamp, while timestamps stay within the NTP skew of real time for display and time-range queries. Sort by (l, c, serviceId) for a deterministic total order. Vector clocks would detect concurrency but grow with the number of services; Lamport clocks would lose the real-time meaning; plain wall clocks would put effects before causes whenever skew exceeds the gap between them.

---
