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

# p99 latency spike that a rollback did not fix

## 0. How the interviewer grades this round

You are not graded on reaching the planted answer. You are graded on:

| Signal                | What the interviewer is listening for                                              |
|-----------------------|------------------------------------------------------------------------------------|
| Framing               | Do you restate the problem and read the signals before acting?                     |
| Hypothesis discipline | Do you form several ranked hypotheses, each with a check?                          |
| Question quality      | Is every question tied to a hypothesis, and does its answer change your next move? |
| Use of evidence       | Do you use every clue, especially the odd one? Do you update when data arrives?    |
| Bias to mitigate      | Do you protect users in parallel with investigating?                               |
| Depth of root cause   | Do you stop at the trigger or reach the design flaw?                               |
| Long-term thinking    | Do you fix the design, detection and process?                                      |
| Communication         | Do you narrate, summarise and converge, or scatter?                                |

---

## 1. The problem (as given)

- Seat-availability API, Kubernetes ~40 pods, Postgres + Redis.
- Tuesday afternoon: **p99 300 ms -> 2.5 s**, **p50 flat ~80 ms**.
- Error rate flat, pod CPU ~35%, DB CPU normal.
- Deploy ~20 min before spike. **Rolled back. p99 still 2.5 s.**

---

## 2. The conversation arc

```mermaid
flowchart LR
    A[1. Restate and frame<br/>1 min] --> B[2. Read the signals<br/>2 min]
    B --> C[3. Ranked hypotheses with checks<br/>3 min]
    C --> D[4. Mitigate in parallel<br/>1 min]
    D --> E[5. Ask targeted questions<br/>loop]
    E --> F[6. Converge on mechanism<br/>completeness check]
    F --> G[7. Fix: now, later, detect, process<br/>5 min]
    G --> H[8. 30-second wrap]
    E -->|new data| C
```

Rules for the whole conversation:

- **Narrate.** Say what you think and why, out loud. Silence or bare questions give the interviewer nothing to grade.
- **Every question carries its intention:** "I'm asking X because if Y, I drop hypothesis Z."
- **After each answer, update out loud:** "That rules out A, raises B."
- **Commit under uncertainty:** "My working hypothesis is B. I'll do X while confirming."

---

## 3. Step by step

### Step 1: Restate and frame (first minute)

**Intention:** prove you understood the problem, set an investigation plan, and show you will also protect users.

Good:

```text
Let me restate. Seat-availability API. Since Tuesday afternoon the tail went from 300 ms to 2.5 s while the median is unchanged.  
Errors, pod CPU and DB CPU look normal.  
A deploy landed 20 minutes before, was rolled back, and the tail did not recover.

I'll do three things in parallel: read what these signals rule in and out, form ranked hypotheses with a check for each, and find a mitigation so users stop hurting while we investigate.
```

Weak:

| Weak opening                                   | Why it hurts                                       |
|------------------------------------------------|----------------------------------------------------|
| Jumping straight to a cause ("it's the cache") | Shows story-first thinking; no framing             |
| "Can you tell me more about the system?"       | Open-ended; puts work on interviewer; no direction |
| Re-reading the numbers with no interpretation  | Restating is not reading                           |

---

### Step 2: Read the signals (say what each one means)

**Intention:** narrow the search space before asking anything. Every clue should both **point toward** and **rule out** something.

Good (say it like this):

```text
p50 flat and p99 up 8x: this is a tail problem.  
Most requests are fine; a subset is very slow.  
So I'm looking for what that subset has in common: an endpoint, a key, a pod, a dependency.  
Anything global, like a cold cache or CPU saturation, would have moved p50 too, so I'm deprioritising those.

Errors flat: requests are waiting, not failing.

CPU low on pods and DB: nothing is working harder, so the time is probably spent waiting: locks, connection pools, I/O or a downstream call.  
Low DB CPU does not clear the DB, because lock waits cost no CPU.

The rollback not fixing it is the strongest clue.  
Either the deploy is not the cause and something else changed at the same time, or the deploy changed something a rollback does not revert, like a migration, data or config stored elsewhere.  
First I'd confirm the rollback is complete on every pod.
```

Weak:

| Weak reading                                 | Why it is wrong                                         |
|----------------------------------------------|---------------------------------------------------------|
| "p99 means most requests are slow"           | p99 is the slowest 1%; p50 flat means most are fine     |
| "DB CPU is normal, so it is not the DB"      | Locks, pool waits, I/O are slow with idle CPU           |
| Ignoring the failed rollback                 | It is the single most informative clue                  |
| "The deploy caused it" after rollback failed | Correlation in time; the evidence now argues against it |

---

### Step 3: Ranked hypotheses, each with a check

**Intention:** show structured thinking. A hypothesis without a check is a guess. Ranking shows judgment.

Good:

```text
1. Contention on a hot resource: row locks or connection-pool waits on a subset of keys.  
   Fits tail-only, low CPU everywhere. Check: lock waits in `pg_stat_activity`, pool wait metrics, and whether slow requests share a key.
2. Something external changed at the same time: traffic surge, sale event, infra change.  
   Explains why rollback did nothing. Check: change calendar and traffic by key.
3. Something the rollback did not undo: migration, config, data written by new code.  
   Check: diff migrations and config in that deploy.
4. A bad pod, node or AZ, or GC pauses: classic tail cause. Check: p99 by pod and AZ, GC logs.
5. A slow downstream dependency: check span breakdown in a slow trace.
6. Cold cache: least likely, it contradicts p50 flat and DB CPU normal. Check: hit rate.
```

Weak:

| Weak hypothesis handling                           | Better                                                 |
|----------------------------------------------------|--------------------------------------------------------|
| One hypothesis, defended                           | 4-6 hypotheses, ranked by fit to clues                 |
| Hypotheses with no check                           | Each with a check and the result that kills it         |
| "Maybe network latency from downstream calls"      | "Slow dependency; a trace span breakdown will show it" |
| Ranking by familiarity ("cache issues are common") | Ranking by fit to **these** clues                      |

---

### Step 4: Mitigate in parallel (before root cause)

**Intention:** staff engineers protect users first. Say it early, even if provisional.

Good:

```text
While investigating, I'd look for cheap, reversible mitigations: if the slowness clusters on a few pods, drain them; cap timeouts so threads aren't held for seconds;  
if it's a hot key, short-TTL cache it or rate-limit it. I'll pick once the first slice comes back.
```

Weak:

| Weak mitigation                           | Why                                                                      |
|-------------------------------------------|--------------------------------------------------------------------------|
| None until root cause is known            | Users keep suffering; signals poor incident instincts                    |
| "Revert the promo" (business lever first) | Kills revenue; not engineering's call; technical levers come first       |
| "Scale up" by reflex                      | Low CPU says capacity is not the issue; may worsen downstream contention |

---

### Step 5: Ask targeted questions

**Intention:** each question tests a hypothesis. State it. Afterwards, update out loud.

#### Question bank for this scenario

| #   | Question (how to phrase it)                                                                             | Intention (hypothesis tested) | If the answer is...                      | Then say...                                                                    |
|-----|---------------------------------------------------------------------------------------------------------|-------------------------------|------------------------------------------|--------------------------------------------------------------------------------|
| 1   | "Is the rollback complete on all 40 pods? Asking because a partial rollback keeps the old cause alive." | Incomplete rollback           | All 40 on old image                      | "Code is ruled out as the direct cause. Moving to non-code changes."           |
| 2   | "Did the deploy include a migration or config change? Those survive a rollback."                        | Non-reverted change           | Nullable column added, no index          | "Metadata-only in Postgres, no plan change. Likely a red herring; parking it." |
| 3   | "Can I see p99 broken down by endpoint, key, pod and AZ? I need what the slow 1% share."                | Tail subset                   | 2 endpoints, 3 tripIds, even across pods | "Not a pod or AZ issue. A hot-key problem in shared state, probably the DB."   |
| 4   | "Can I see one slow trace? I want to know which span holds the 2 seconds."                              | Dependency vs DB vs app       | 2.2 s in `SELECT ... FOR UPDATE`         | "It's a lock wait. Contention on those trips' rows."                           |
| 5   | "What do the app's connection-pool wait metrics show? Lock waits hold connections."                     | Pool exhaustion               | Waiters jumped from 0                    | "Lock waits are draining the pool, which spreads the delay."                   |
| 6   | "Did anything external change around 14:00: traffic, promos, partner pushes?"                           | Concurrent external change    | Promo on those 3 trips, holds 20x        | "That's the trigger. The mechanism is the trip-wide lock."                     |
| 7   | "What's the Redis hit rate? If normal, I drop the cold-cache theory."                                   | Cold cache                    | 94%, normal                              | "Cold cache eliminated."                                                       |

#### What weak questions look like

| Weak question                                             | Problem                            | Better version                                                                                              |
|-----------------------------------------------------------|------------------------------------|-------------------------------------------------------------------------------------------------------------|
| "Any config change?" (bare)                               | No hypothesis; reads as a reflex   | "Did the deploy change config or schema? Those survive a rollback, which would explain why it didn't help." |
| "What does the new column do? It might reveal something." | Fishing                            | "A migration can add locks or change plans. Did it add an index or rewrite the table?"                      |
| "Can you tell me more?"                                   | Puts the work on the interviewer   | Name the slice or metric you want and why                                                                   |
| "Is the DB slow?"                                         | Vague; slow how?                   | "Are there lock waits or pool waits? CPU won't show those."                                                 |
| Asking 5 questions at once with no reasoning              | Scattered; can't show updating     | 1-2 questions, update, next                                                                                 |
| Asking about something already ruled out                  | Shows you're not tracking evidence | Keep a running "ruled out" list and say it                                                                  |

#### After every answer: update out loud

```text
That rules out X. It raises Y. My working hypothesis is now Z. Next I want to check W.
```

This single habit is the largest visible difference between mid and senior candidates.

---

### Step 6: Converge on the mechanism (completeness check)

**Intention:** reach the design flaw, not just the trigger, and prove it explains **every** symptom, including the normal ones.

Good:

```text
Root cause: the hold path does `SELECT ... WHERE trip_id = ? FOR UPDATE`, which locks every seat row on the trip.  
The promo drove 20x holds onto 3 trips, so they serialise on those locks.  
Each waiter holds a DB connection, so the pool drains and other requests on that path queue too.

Check against every symptom: tail-only because other trips don't touch those rows.  
CPU normal on pods and DB because everyone is waiting.  
Errors flat because waits finish before timeouts.  
Even across pods because the contention is in the shared DB.  
Rollback did nothing because the deploy was coincidental; it landed 20 minutes before the promo.
```

Weak:

| Weak conclusion                             | Why                                                            |
|---------------------------------------------|----------------------------------------------------------------|
| "The promo caused it"                       | That is the trigger. Why did the promo hurt? (the lock design) |
| "Cache warmup"                              | Contradicts p50 flat, DB normal; never tested against clues    |
| Root cause that explains only the slow part | Must also explain what stayed normal                           |

---

### Step 7: Fix (now, later, detect, process)

**Intention:** show range from incident to architecture to organisation.

Good:

```text
Now: set a short `lock_timeout` or use `NOWAIT` so contended holds fail fast with 'seat taken, retry';  
move `GET /availability` off the locking path to Redis or a plain read; rate-limit holds per trip for those 3 trips; bulkhead their connection pool.

Later: fix lock granularity.  
Lock only the requested seats with one conditional update: `UPDATE ... WHERE seat_id IN (...) AND status = 'AVAILABLE'`, check rows affected, seats in sorted order.  
Add admission control or a waiting room for flash sales.  
Serve availability from cache with a stated staleness bound.

Detect: alert on lock wait and pool wait time, not just CPU; a dashboard of p99 by top keys.

Process: partners give notice of promos; load-test hot-trip scenarios; postmortem notes the rollback-by-correlation that cost time.
```

Weak:

| Weak fix                                             | Why                                          |
|------------------------------------------------------|----------------------------------------------|
| "A mechanism so requests don't drain the pool"       | Goal, not design. Name it                    |
| Repeating the interviewer's mitigations back         | Adds nothing; extend them                    |
| Only short-term, or only long-term                   | Staff covers both plus detection and process |
| Fix that contradicts the diagnosis (e.g. scale pods) | Low CPU says capacity isn't the problem      |

---

### Step 8: 30-second wrap

**Intention:** converge. Interviewers remember the summary.

```text
Summary: a tail-latency incident caused by trip-wide row locks under a 20x promo spike on 3 trips.  
The deploy was a coincidence.  
Mitigated with lock timeouts, cached reads and per-trip limits.  
Fixed long-term with per-seat conditional updates and admission control, detected next time by lock-wait and pool-wait alerts.
```

---

## 4. Model dialogue (condensed)

| Speaker     | Line                                                                                                                                                    |
|-------------|---------------------------------------------------------------------------------------------------------------------------------------------------------|
| Interviewer | (states the problem)                                                                                                                                    |
| Candidate   | Restates. "Tail problem, not global. Low CPU means waiting. Rollback failing is the key clue. Plan: read clues, rank hypotheses, mitigate in parallel." |
| Candidate   | Gives ranked list of 5-6 hypotheses with checks.                                                                                                        |
| Candidate   | "First: is the rollback complete, and did the deploy include schema or config changes? Those survive rollbacks."                                        |
| Interviewer | "All pods rolled back. A nullable column was added; migration not reverted."                                                                            |
| Candidate   | "Nullable add is metadata-only in Postgres. Did it add an index? If not, parking it. Can I see p99 by endpoint, key and pod?"                           |
| Interviewer | "Two endpoints, 3 tripIds, even across pods."                                                                                                           |
| Candidate   | "Not a pod issue. Hot keys in shared state. Can I see a slow trace and pool metrics?"                                                                   |
| Interviewer | "2.2 s in `SELECT ... FOR UPDATE`; pool waiters up."                                                                                                    |
| Candidate   | "Lock contention draining the pool. What changed for those 3 trips around 14:00?"                                                                       |
| Interviewer | "Partner promo, holds 20x."                                                                                                                             |
| Candidate   | Mechanism + completeness check, then now / later / detect / process, then 30-second wrap.                                                               |

Total questions asked: ~6. Every one tied to a hypothesis. Every answer followed by an update.

---

## 5. Phrases that signal seniority vs phrases that hurt

| Signals seniority                                                       | Hurts                                         |
|-------------------------------------------------------------------------|-----------------------------------------------|
| "This rules out X and raises Y."                                        | "Maybe it's X." (no check)                    |
| "I'm asking because if A, I drop hypothesis B."                         | "Any config change?" (bare)                   |
| "My working hypothesis is Z; I'll mitigate while confirming."           | "I need more info before I can say anything." |
| "That's the trigger. The mechanism is..."                               | "The promo caused it."                        |
| "Does this explain the symptoms that stayed normal?"                    | Ignoring the normal signals                   |
| "Low CPU means waiting, not healthy."                                   | "CPU is normal, so it's not the DB."          |
| "I'd fail fast, isolate, then shed load. Business levers last."         | "Revert the promo."                           |
| "Long-term: per-seat conditional update, admission control, bulkheads." | "Some mechanism to protect the pool."         |

---

## 6. Self-check before you finish an answer

- [ ] Did I restate the problem and name what kind of problem it is (tail vs global)?
- [ ] Did I say what each clue rules in **and** out?
- [ ] Did I explain the odd clue (failed rollback)?
- [ ] Did I give 4-6 ranked hypotheses, each with a check?
- [ ] Was every question tied to a hypothesis?
- [ ] Did I update out loud after each answer?
- [ ] Did I offer a mitigation before the root cause was confirmed?
- [ ] Did I name the mechanism (design flaw), not just the trigger?
- [ ] Does my root cause explain every symptom, including the normal ones?
- [ ] Did I cover now, later, detect and process?
- [ ] Did I close with a 30-second summary?

---

## 7. Reusable question bank for any latency incident

| Category           | Question                                                                          | Intention                              |
|--------------------|-----------------------------------------------------------------------------------|----------------------------------------|
| Shape              | "Did p50 move, or only the tail?"                                                 | Global vs subset                       |
| Shape              | "Is it errors, latency, or both?"                                                 | Failing vs waiting                     |
| Change             | "What changed: deploys, config, schema, flags, traffic, infra, partners?"         | Trigger candidates, including non-code |
| Change             | "Did the rollback complete, and what does it not revert?"                         | Tests the deploy hypothesis properly   |
| Slice              | "p99 by endpoint, key, pod, AZ, client, version?"                                 | Find what the slow subset shares       |
| Where time goes    | "One slow trace, span breakdown?"                                                 | App vs DB vs dependency                |
| Waiting vs working | "Lock waits, pool waits, thread pool queue, GC pauses?"                           | Explains slow-with-low-CPU             |
| Saturation         | "Any resource near a hard limit: connections, threads, file handles, partitions?" | Hidden ceilings                        |
| Blast radius       | "Which users or flows are affected? Revenue impact?"                              | Prioritises mitigation                 |
| Mitigation options | "What levers exist: flags, rate limits, timeouts, drain, cache?"                  | Find a fast, reversible fix            |

---
