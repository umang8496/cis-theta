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

# the outage that outlived its cause (metastable retry storm)

## 0. What the interviewer grades here

This is a staff-level resilience question. Extra signals:

| Signal                    | What the interviewer is listening for                                                           |
|---------------------------|-------------------------------------------------------------------------------------------------|
| Trigger vs sustainer      | Do you see that the cause is gone and something else keeps it broken?                           |
| Amplification instinct    | Do you spot that a downstream sees more load than its caller receives?                          |
| Bottleneck identification | Do you find the real constraint before adding capacity?                                         |
| Incident command          | Do you shed load fast with a kill switch instead of scaling?                                    |
| Consistency               | Is your long-term fix consistent with your own diagnosis?                                       |
| Layered defence           | Retry budgets, deadlines, shedding, breakers, probe hygiene, pooling, cache stampede protection |

---

## 1. The problem (as given)

- Search (30 pods) calls pricing (10 pods) per request; pricing reads Redis, falls back to Postgres.
- 19:42 Redis failover, ~20 s down. 19:43 healthy, hit rate normal by 19:50.
- From 19:43: search 60% errors; pricing 6x RPS, CPU 95%, p99 at 2 s timeout, pods restarting.
- 20:05 pricing 10 -> 20 pods: better 2 min, then worse.
- 20:28 flag `live_price_enrichment` off: recovers in 3 min. 20:38 back on: fine.

---

## 2. The conversation arc

```mermaid
flowchart LR
    A[1. Restate: trigger gone, failure persists] --> B[2. Read the signals]
    B --> C[3. Name the class: metastable, find the loop]
    C --> D[4. Incident plan: shed load first]
    D --> E[5. Targeted questions, update out loud]
    E --> F[6. Mechanism: loop + amplification + why scaling hurt]
    F --> G[7. Layered long-term defence + detect + prove]
    G --> H[8. 30-second wrap]
    E -->|new data| C
```

---

## 3. Step by step

### Step 1: Restate and name the anomaly

**Intention:** the single most important observation is in the title. Say it first.

Good:

```text
The trigger, a 20-second Redis outage, was gone by 19:43, but the outage lasted 45 minutes.  
So something other than Redis sustained it.  
Cutting load fixed it and restoring load at normal levels was fine.  
That's the signature of a metastable failure: a feedback loop that keeps the system overloaded after the trigger is gone.
```

Weak:

| Weak opening                                        | Why it hurts                                       |
|-----------------------------------------------------|----------------------------------------------------|
| "Redis went down, DB load went up, so latency rose" | Explains 19:42, not 19:43-20:28                    |
| "Was there a deploy? Schema change?"                | Reflex; nobody suggested it; time spent on nothing |
| "Pods crashed because CPU was 95%"                  | CPU doesn't crash pods; something kills them       |

---

### Step 2: Read the signals

Good:

```text
Pricing at 6x RPS while search traffic is normal: requests are amplified between search and pricing.  
That's retries until proven otherwise.

p99 pinned at exactly 2 s: requests hit the client timeout, and timeouts generate retries.

Pods restarting without a deploy or OOM: something kills them under load. Health probes are the usual suspect.

Scaling out made it worse: the bottleneck is downstream of pricing, probably Postgres.

Flag off fixed it in 3 minutes, flag on afterwards was fine: the system is healthy at normal load.  
It only needs load reduced below capacity to escape the loop.
```

Weak:

| Weak reading                                       | Why it is wrong                                                     |
|----------------------------------------------------|---------------------------------------------------------------------|
| Not asking why 6x                                  | The odd clue is the mechanism                                       |
| "Scaling out did nothing"                          | It made things worse, which locates the bottleneck downstream       |
| "Flag off meant pricing didn't need the DB"        | Flag off meant search stopped calling pricing; the load disappeared |
| "The flag is not to blame, it worked for 6 months" | True but irrelevant; the flag is the kill switch, not a suspect     |

---

### Step 3: Name the class and the loop

Good:

```text
Working hypothesis: a retry storm.  
Redis blipped, pricing latency crossed 2 s, search timed out and retried, clients retried search, load multiplied, latency stayed above 2 s, more retries.  
Aggravators to check: pods killed by health probes, work done on abandoned requests, DB connection limits.
```

Weak: listing unrelated causes with no unifying loop.

---

### Step 4: Incident plan (shed load first)

**Intention:** in a metastable state, capacity doesn't help; load reduction does. Say it with order.

Good:

```text
1. Shed load immediately: flag off, or set search retries to zero.  
   That's the lever that breaks the loop; I'd pull it at 19:45, not 20:28.
2. Don't scale pricing until I've checked DB connections and CPU.
3. Relax liveness probes so the kubelet stops killing pods that are doing work.
4. Re-enable gradually: 10%, 50%, 100%, watching pricing-to-search RPS ratio and DB connections.
5. Communicate: 'live fares degraded, cached fares shown.'
```

Weak:

| Weak plan                   | Why                                      |
|-----------------------------|------------------------------------------|
| Describing what on-call did | Not your plan                            |
| "Scale out / add HPA"       | Proven to worsen a downstream bottleneck |
| "Restart everything"        | Cold restarts into the same loop         |

---

### Step 5: Targeted questions

| #   | Question (how to phrase it)                                                                                    | Intention                   | If the answer is...                                     | Then say...                                                         |
|-----|----------------------------------------------------------------------------------------------------------------|-----------------------------|---------------------------------------------------------|---------------------------------------------------------------------|
| 1   | "Pricing is at 6x while search is normal. What's the retry policy between search and pricing, and in clients?" | Amplification               | Search 3x immediate; clients 2x on 503                  | "Up to 12x amplification, no backoff. That sustains the loop."      |
| 2   | "Why are pods restarting: OOM, crash, or probe failure? What does the liveness probe check?"                   | Probe-induced capacity loss | Liveness runs `SELECT 1` via the same pool, 1 s timeout | "Saturated pool fails liveness; kubelet kills working pods."        |
| 3   | "Postgres connections vs `max_connections`, before and after scale-out?"                                       | Downstream bottleneck       | 200-260 of 300; 460 demanded after scale-out            | "Scale-out exhausted connections. Postgres is the constraint."      |
| 4   | "Does pricing stop work when the caller's deadline has passed?"                                                | Wasted work                 | No deadline propagation                                 | "Pricing does work for requests nobody is waiting for."             |
| 5   | "What exactly does the flag do when off?"                                                                      | Kill switch semantics       | Search uses index fares, no pricing call                | "That's our load-shedding lever; it should have been pulled first." |
| 6   | "Postgres CPU during the blip and after?"                                                                      | Cache stampede              | 90% during blip, 55-65% after                           | "Blip stampeded the DB; afterwards the pool bounded DB load."       |

Weak questions:

| Weak question                                         | Problem                               | Better version                                            |
|-------------------------------------------------------|---------------------------------------|-----------------------------------------------------------|
| "Was there a deployment? Schema update?"              | Reflex; no clue points there          | Ask about the unexplained 6x                              |
| "What's the HPA policy?" (to see if pods come sooner) | Assumes capacity is the fix           | "Before scaling: what's the DB connection headroom?"      |
| "When was the flag introduced? Initial value?"        | Flag history doesn't explain the loop | "What does the flag do when off?"                         |
| "What was the CPU utilisation?" (which tier?)         | Ambiguous                             | "Postgres CPU and connections during and after the blip?" |

---

### Step 6: Mechanism

Good:

```text
The Redis blip stampeded Postgres for 20 s and pushed pricing past the 2 s timeout.  
Search retried 3 times with no backoff and clients retried twice, so each original request became up to 12 attempts; we saw 6x.  
Pricing kept working on abandoned requests, the DB pool saturated, latency stayed above 2 s, and the loop sustained itself without Redis.

Liveness probes go through the saturated pool, so the kubelet killed working pods, cutting capacity further.

Scaling to 20 pods gave a short dip while they warmed up, then their pools demanded 20 × 20 + 60 = 460 connections against 300.  
Postgres rejected connections and contention rose. Worse.

Flag off removed the load, which broke the loop.  
Flag on was safe because no trigger was present.
```

Weak:

| Weak conclusion                          | Why                                        |
|------------------------------------------|--------------------------------------------|
| "DB CPU went up, so pricing CPU went up" | Doesn't explain 6x RPS or persistence      |
| "Pods crashed from high CPU"             | Probes killed them; CPU doesn't crash pods |
| No mention of retries                    | Misses the sustainer                       |

---

### Step 7: Long-term (layered defence)

Good:

```text
Retries: one layer only, a retry budget (10% max), exponential backoff with jitter;  
clients don't auto-retry 503 and honour `Retry-After`.

Breaker + fallback: circuit breaker on search -> pricing, falling back to index fares automatically.  
The flag becomes automatic.

Deadlines: gRPC deadline propagation; pricing drops expired work.

Load shedding: concurrency limit in pricing; reject fast instead of queueing.

Probes: liveness checks only the process; readiness may check dependencies but never restarts.

Connections: pgbouncer; pods × pool + others <= max connections; HPA max bounded by DB capacity.

Cache: single-flight on misses, stale-while-revalidate, so a Redis blip doesn't stampede Postgres.

Prove and detect: chaos-test Redis failover at peak; alert on retry rate and pricing/search RPS ratio;  
runbook line 'trigger gone, errors persist: shed load'.
```

Weak:

| Weak fix                          | Why                                                     |
|-----------------------------------|---------------------------------------------------------|
| HPA on CPU / memory               | Contradicts diagnosis; scaling worsened a DB bottleneck |
| Raise Postgres `max_connections`  | Costs memory, more contention; use pooling and sizing   |
| Thresholds with no data ("8 GiB") | Every number needs evidence                             |
| Fixing only Redis availability    | Blips will happen; the system must not amplify them     |

---

### Step 8: 30-second wrap

```text
A 20-second Redis blip started a retry storm that sustained itself for 45 minutes:  
up to 12x amplification across two retry layers, health probes killing working pods, and pricing doing work for abandoned requests.  
Scaling made it worse because Postgres was the bottleneck.  
The fix during the incident is to shed load immediately via the kill switch.  
Long-term: retry budgets with backoff, a breaker with fallback, deadline propagation, load shedding, probe hygiene,  
pooled connections sized to the DB, and cache stampede protection, proven by chaos tests.
```

---

## 4. Model dialogue (condensed)

| Speaker     | Line                                                                                                   |
|-------------|--------------------------------------------------------------------------------------------------------|
| Candidate   | "Trigger gone at 19:43, failure for 45 min: metastable. Pricing 6x with normal search: amplification." |
| Candidate   | "Incident plan: kill switch first, don't scale until I see DB headroom, relax liveness, ramp back."    |
| Candidate   | "Retry policy between search and pricing, and in clients?"                                             |
| Interviewer | "Search 3x immediate, clients 2x on 503."                                                              |
| Candidate   | "Up to 12x. Why are pods restarting, what does liveness check?"                                        |
| Interviewer | "`SELECT 1` through the same pool."                                                                    |
| Candidate   | "Probes kill working pods. DB connections vs max, before and after scale-out?"                         |
| Interviewer | "200-260 of 300; 460 after."                                                                           |
| Candidate   | Mechanism, layered defence, detect, prove, wrap.                                                       |

---

## 5. Phrases that signal seniority vs phrases that hurt

| Signals seniority                                         | Hurts                                 |
|-----------------------------------------------------------|---------------------------------------|
| "The trigger is gone; what's sustaining it?"              | "Redis caused the outage."            |
| "Downstream sees 6x; where's the amplification?"          | Not asking about the 6x               |
| "Scaling made it worse, so the bottleneck is downstream." | "Scaling did nothing."                |
| "Shed load first; capacity doesn't break loops."          | "Add HPA so pods come faster."        |
| "Liveness must not check dependencies."                   | "Pods crashed due to CPU."            |
| "pods × pool + others ≤ max_connections."                 | "Increase the DB's connection limit." |

---

## 6. Self-check

- [ ] Did I name it metastable and separate trigger from sustainer?
- [ ] Did I explain the 6x with retry amplification and its arithmetic?
- [ ] Did I explain the restarts by their actual cause?
- [ ] Did I explain why scaling made it worse, with connection math?
- [ ] Is my incident plan ordered, with load shedding first?
- [ ] Is my long-term fix consistent with my diagnosis?
- [ ] Did I cover retries, breaker, deadlines, shedding, probes, pooling, cache?
- [ ] Did I add chaos testing, ratio alerts and a runbook?

---

## 7. Reusable question bank for cascading failures

| Category      | Question                                                        | Intention                      |
|---------------|-----------------------------------------------------------------|--------------------------------|
| Persistence   | "Is the trigger still present?"                                 | Trigger vs sustainer           |
| Amplification | "Callee RPS vs caller RPS? Retry policy at every layer?"        | Find multiplication            |
| Timeouts      | "Are latencies pinned at a timeout value?"                      | Timeouts feeding retries       |
| Wasted work   | "Does the callee honour caller deadlines?"                      | Work on dead requests          |
| Capacity loss | "Why are pods restarting? What do probes check?"                | Self-inflicted capacity loss   |
| Bottleneck    | "Which resource hits a hard limit: connections, threads, IOPS?" | Real constraint before scaling |
| Kill switches | "What levers shed load: flags, retries off, rate limits?"       | Fastest way out of the loop    |
| Recovery      | "Does it stay healthy at normal load once recovered?"           | Confirms metastability         |
