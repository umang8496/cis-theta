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

# search shows sold seats (Kafka indexer lag)

## 0. What the interviewer grades here

Streaming scenarios add these signals:

| Signal                   | What the interviewer is listening for                                        |
|--------------------------|------------------------------------------------------------------------------|
| Queueing intuition       | Do you think in rates (in vs out) and ceilings?                              |
| Kafka model              | Do you know parallelism is capped by partitions, one consumer per partition? |
| Skepticism of totals     | Do you break aggregate lag down per partition / key?                         |
| Arithmetic               | Do you compute the ceiling and the deficit, and check they match the lag?    |
| State vs event semantics | Do you know stale state events can be coalesced or skipped?                  |
| Safe migration           | Can you change a partition key without breaking ordering?                    |

---

## 1. The problem (as given)

- `inventory-events`, 12 partitions -> indexer consumer group -> OpenSearch. SLO: <= 60 s stale.
- Since last Friday: lag 0 at 17:00 -> ~2M at 22:00, drains by ~03:00.
- Users see sold seats as available; conversion -9%.
- Producer peak/off-peak ratio unchanged for months.
- Indexer CPU ~25%, OpenSearch CPU ~40%.
- Scaled indexer 6 -> 12 pods: **no effect**.
- No deploys in a month.

---

## 2. The conversation arc

```mermaid
flowchart LR
    A[1. Restate as a rate problem] --> B[2. Read the signals]
    B --> C[3. Ranked hypotheses with checks]
    C --> D[4. Contain user impact now]
    D --> E[5. Targeted questions, update out loud]
    E --> F[6. Arithmetic + mechanism]
    F --> G[7. Tonight, long-term, detect, process]
    G --> H[8. 30-second wrap]
    E -->|new data| C
```

---

## 3. Step by step

### Step 1: Restate as a rate problem

**Intention:** lag is always "in rate > out rate". Frame it that way immediately.

Good:

```text
Lag grows when the inbound rate exceeds the consumption rate.  
It grows at peak and drains overnight, so there's a fixed consumption ceiling somewhere below the peak inbound rate.  
It started Friday with no deploys and no change in the overall load shape, so something about where the load goes changed, not how much.
```

Weak:

| Weak opening                          | Why it hurts                             |
|---------------------------------------|------------------------------------------|
| "Messages wait in the queue too long" | Restates the symptom; no mechanism       |
| "Booking traffic has grown recently"  | Contradicts given data (ratio unchanged) |
| "Scaling made it worse"               | Misquotes data (it had no effect)        |

---

### Step 2: Read the signals

Good:

```text
Doubling pods had no effect: consumer count isn't the limit.  
In Kafka a partition is consumed by at most one member of a group, so parallelism is capped by partition count, and a hot partition is capped by one consumer.

CPU 25% with no throttling: consumers are waiting, not working, probably on a per-message network round trip.

OpenSearch at 40% CPU: the sink isn't obviously saturated; I'll confirm with index latency and rejections.

Lag is reported as one total across 12 partitions: totals hide skew. I want it per partition.

Started on a specific day, no deploys: likely a new data source or tenant.
```

Weak:

| Weak reading                                           | Why it is wrong                                             |
|--------------------------------------------------------|-------------------------------------------------------------|
| "p99 40 min means the whole funnel is skewed"          | p50 2 s means most events are fresh; a subset is stale      |
| "OpenSearch latency flat, so no connection exhaustion" | Bigger inference: sink is not the bottleneck; cross it off  |
| "Indexer has some issue" (generic)                     | Name the issue class: per-partition ceiling, serial waiting |

---

### Step 3: Ranked hypotheses with checks

Good:

```text
1. Hot partition from key skew: one partition gets more than one consumer can handle.  
   Check: lag and inbound rate per partition; top keys.
2. Per-partition throughput ceiling: serial processing, one request per message.  
   Check: per-message processing time; batch size.
3. Sink slow or rejecting: check OpenSearch index latency and bulk rejections.
4. Stuck consumer or poison message: unlikely, since lag drains by itself. Check: committed offset advancing.
5. Rebalancing storms: check group rebalance count.
```

Weak:

| Weak hypothesis                   | Better                                                             |
|-----------------------------------|--------------------------------------------------------------------|
| "Indexer is inefficient"          | "Serial per-message requests cap each partition at 1/latency"      |
| "Is there a CPU upper bound?"     | "CPU is low, so it's waiting; what does each consumer wait on?"    |
| "Does the operator push on time?" | Upstream delay can't grow in-topic lag; irrelevant to this symptom |

---

### Step 4: Contain user impact now

Good:

```text
While we diagnose, users are seeing wrong seat counts.  
Cheap containment: for affected trips, show 'seats available' without a number, or overlay live counts from the inventory cache.  
The seat map already re-checks, so no oversell risk, just a bad experience.
```

Weak: no mitigation until root cause; or "scale more pods" (already proven useless).

---

### Step 5: Targeted questions

| #   | Question (how to phrase it)                                           | Intention             | If the answer is...                       | Then say...                                                      |
|-----|-----------------------------------------------------------------------|-----------------------|-------------------------------------------|------------------------------------------------------------------|
| 1   | "Can I see lag and inbound rate **per partition**? Totals hide skew." | Hot partition         | p7 1.9M lag, others < 10K                 | "One hot partition. Why p7?"                                     |
| 2   | "What's the partition key, and what are the top keys on p7?"          | Key skew              | `operatorId`; 80% SwiftLine               | "One big tenant hashes to one partition."                        |
| 3   | "What changed Friday? New operators or data sources?"                 | Trigger               | SwiftLine onboarded, 25% of events        | "That's the trigger."                                            |
| 4   | "What does each consumer do per message, and how long does it take?"  | Per-partition ceiling | 8 ms, single-doc request + commit, serial | "Ceiling = 1/8 ms = 125/s per partition."                        |
| 5   | "Inbound rate on p7 vs others at peak?"                               | Deficit size          | 400/s vs 100-110/s                        | "Deficit 275/s; others at 85% of ceiling. No headroom anywhere." |
| 6   | "OpenSearch index latency and rejections?"                            | Rule out sink         | 6/15 ms, no rejections                    | "Sink is fine. Crossed off."                                     |

Weak questions:

| Weak question                        | Problem                     | Better version                                                                   |
|--------------------------------------|-----------------------------|----------------------------------------------------------------------------------|
| "Any config change for the indexer?" | Reflex; no hypothesis       | "Did batch size, max poll records or commit mode change? That sets the ceiling." |
| "How about p50 and p99?" (of what?)  | Ambiguous metric            | "Freshness p50 and p99, event-time to indexed?"                                  |
| "Is there a CPU upper bound?"        | CPU is low; wrong direction | "What is each consumer waiting on?"                                              |
| "Does the operator push on time?"    | Cannot explain in-topic lag | Ask only what could explain the evidence                                         |

---

### Step 6: Arithmetic and mechanism

**Intention:** numbers turn a story into a proof.

Good:

```text
Per-partition ceiling: 1 / 8 ms = 125 msgs/s.  
p7 gets 400/s at peak: a 275/s deficit.  
Two hours at that is about 2M, which matches the lag.  
After 22:00, p7 inbound falls under 125/s and it drains, which matches 03:00.

Mechanism: `operatorId` keying sends all of SwiftLine to p7; serial single-doc indexing caps p7 at 125/s;  
extra pods can't help because p7 has exactly one consumer.  
CPU is low because consumers wait on the network.  
p50 is fine because 11 of 12 partitions are healthy.

Also: the healthy partitions run at 85% of their ceiling. We have no headroom anywhere.
```

Weak:

| Weak conclusion                       | Why                                                        |
|---------------------------------------|------------------------------------------------------------|
| "It's partition 7"                    | Where, not why. Name the ceiling and the skew              |
| "Events on p7 take longer to process" | Unverified and wrong; same per-message time, more messages |
| No numbers                            | Can't prove the mechanism explains the magnitude           |

---

### Step 7: Fix (tonight, long-term, detect, process)

Good:

```text
Tonight: switch to `_bulk` indexing, batching up to 500 messages or 50 ms and committing per batch, which lifts the ceiling to thousands per second.  
Within a batch keep only the latest event per trip, since seat count is state.  
Re-sync SwiftLine's trips from the DB and reset p7's offset to now: a 40-minute-old event is worthless.  
Keep the live-count overlay until proven.

Long-term: key by `tripId`, because ordering only matters per trip.  
Migrate via a v2 topic with more partitions, dual-write, drain v1, cut over.  
Every event carries a per-trip sequence and OpenSearch uses external versioning, so out-of-order or replayed events can't overwrite newer state.

Detect: per-partition lag, p99 freshness SLO burn, partition skew ratio, consumer utilisation per partition.

Process: capacity plan per partition at 50% or less at peak; large partner onboarding triggers a capacity check.
```

Weak:

| Weak fix                                    | Why                                                        |
|---------------------------------------------|------------------------------------------------------------|
| "Better partitioning logic"                 | Goal, not design. Name the key and the migration           |
| "Add more partitions to the existing topic" | Remaps keys (ordering break); SwiftLine still lands on one |
| "Revert SwiftLine onboarding"               | Business lever; engineering must handle the load           |
| "I need more info" for the short-term fix   | The data was sufficient; commit                            |

---

### Step 8: 30-second wrap

```text
A newly onboarded large operator made partition 7 hot because we key by operator.  
Serial, per-message indexing caps each partition at 125/s, and p7 needed 400, so lag grew every evening;  
more pods couldn't help because one partition has one consumer.  
Tonight: bulk indexing, coalescing, and a resync plus offset reset.  
Long-term: key by trip through a versioned v2 topic, per-partition capacity planning, and skew alerts.
```

---

## 4. Model dialogue (condensed)

| Speaker     | Line                                                                                                                   |
|-------------|------------------------------------------------------------------------------------------------------------------------|
| Candidate   | "In-rate exceeds a fixed out-rate ceiling at peak. Pods didn't help, so the limit is per partition. Totals hide skew." |
| Candidate   | Ranked hypotheses with checks; containment for users.                                                                  |
| Candidate   | "Lag and inbound per partition?"                                                                                       |
| Interviewer | "p7 has 95% of the lag."                                                                                               |
| Candidate   | "Partition key and top keys on p7? And what changed Friday?"                                                           |
| Interviewer | "`operatorId`; SwiftLine onboarded Friday, 25% of events."                                                             |
| Candidate   | "Per-message processing time?"                                                                                         |
| Interviewer | "8 ms, serial, single-doc."                                                                                            |
| Candidate   | Arithmetic: 125/s ceiling, 400/s inbound, 2M matches. Mechanism + tonight + long-term + detect + wrap.                 |

---

## 5. Phrases that signal seniority vs phrases that hurt

| Signals seniority                                                | Hurts                                   |
|------------------------------------------------------------------|-----------------------------------------|
| "Lag is in-rate minus out-rate. What sets the out-rate ceiling?" | "Messages are waiting too long."        |
| "Kafka parallelism is capped by partitions."                     | "Let's add more pods."                  |
| "Show me lag per partition; totals hide skew."                   | Reasoning from the total                |
| "1 / 8 ms = 125/s; deficit 275/s; matches 2M."                   | No numbers                              |
| "Seat count is state; old events can be coalesced or skipped."   | Processing a 40-minute backlog in order |
| "Key by the narrowest ordering scope: trip."                     | "Better partitioning logic."            |

---

## 6. Self-check

- [ ] Did I frame lag as in-rate vs out-rate ceiling?
- [ ] Did I explain why more pods had no effect?
- [ ] Did I ask for per-partition data before theorising?
- [ ] Did I compute the ceiling, the deficit, and check it against observed lag?
- [ ] Did I notice the headroom risk on healthy partitions?
- [ ] Did I use state semantics (coalesce, skip stale) in tonight's plan?
- [ ] Did I name the new key and a safe migration with versioned writes?
- [ ] Did I add per-partition detection?

---

## 7. Reusable question bank for queue / stream lag

| Category      | Question                                                          | Intention                               |
|---------------|-------------------------------------------------------------------|-----------------------------------------|
| Rates         | "Inbound vs consumed rate over the day?"                          | Find the ceiling                        |
| Distribution  | "Lag and inbound per partition? Top keys?"                        | Find skew                               |
| Parallelism   | "Partitions vs consumers? Any idle consumers?"                    | Is scaling even possible?               |
| Per-item cost | "Per-message processing time and what it waits on?"               | Compute ceiling                         |
| Batching      | "Batch size, commit mode, sync or async writes?"                  | Cheap ceiling lifts                     |
| Sink          | "Sink latency, rejections, throttling?"                           | Rule sink in or out                     |
| Semantics     | "Are events deltas or full state? Is order needed, and per what?" | What can be coalesced, skipped, rekeyed |
| Change        | "New producers, tenants or keys in that window?"                  | Trigger                                 |
| Headroom      | "Utilisation of healthy partitions at peak?"                      | Next failure                            |

---
