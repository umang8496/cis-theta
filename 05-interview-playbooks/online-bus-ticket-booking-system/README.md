<!-- markdownlint-disable MD001 -->
<!-- markdownlint-disable MD024 -->
<!-- markdownlint-disable MD025 -->
<!-- markdownlint-disable MD026 -->
<!-- markdownlint-disable MD029 -->
<!-- markdownlint-disable MD033 -->
<!-- markdownlint-disable MD036 -->
<!-- markdownlint-disable MD040 -->
<!-- markdownlint-disable MD056 -->
<!-- markdownlint-disable MD060 -->

# Bus ticket booking HLD: staff-level reference

## Problem and phases at a glance

Design an intercity bus booking platform for 3,000 operators: search by source, destination and date, live seat map, hold, pay, ticket.  
Scale is 20M searches/day and 200K bookings/day with 10x festival peaks; no seat may ever be sold twice, including at the operator's own counter.  
Backend only; auth, invoicing and notifications are out of scope.

| Phase                        | Two-line summary                                                                                                                        |
| ---------------------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| 1 Requirements and scope     | Capabilities grouped by actor, core marked, cuts listed. Assumptions stated for veto, each with the design decision it forces.          |
| 2 NFRs and estimates         | Latency, availability and consistency per path, plus invariants. Estimates derived aloud from the given numbers, each driving a choice. |
| 3 Entities, interfaces, APIs | Entities with state machines and truth ownership. Operator interfaces with timeouts, and REST APIs with idempotency keys.               |
| 4 High-level workflows       | Components and stores justified by NFRs. Read and write paths per operator type, with the commit point and failure branches named.      |
| 5 Deep dive                  | How each invariant holds under concurrency, timeout and crash. Failure matrix, then the 10x peak tied to phase 2 numbers.               |
| 6 Recommendations and wrap   | Trade-offs accepted, risks and how to watch them. What to build next, ordered by business value.                                        |

## 1. Requirements and scope

List what the system must do, by actor, and commit to assumptions that shape the design. The invariant must carry its full boundary, including operator counters.

**Functional requirements** (\* = core)

- Operator
  - 1\* Two operator types: system-managed (inventory stored with us; their counter sells via our operator API) and self-managed (inventory stays with them; they expose search, seat map, block, confirm, cancel)
- End user
  - 2\* Search trips by source, destination, date
  - 3\* View the current seat map of a trip
  - 4\* Block 1 to 6 seats on one trip, all-or-nothing, 10-min TTL, released on expiry
  - 5\* Pay via an abstract gateway, then booking confirmed and ticket issued
  - 6 Cancel fully or partially; refund per operator policy
  - 7 View or print the ticket in its current state
- System
  - 8\* No seat sold twice across our users, both operator types, and the operator's own counter or other channels
  - 9\* Searchable inventory kept in sync: system-managed on every write, self-managed by periodic pull
  - 10\* Reconcile booking, payment and operator state: no money without a seat, no seat without money, no orphan blocks
  - 11 Operator-side changes (trip cancelled, fare or layout change) flow in; affected bookings flagged

**Out of scope:** AuthN/AuthZ, onboarding and KYC, payment gateway internals, invoicing, notifications, analytics and reporting, compliance (PII, GDPR, PCI-DSS), dynamic pricing, offers, reschedule.

**Assumptions** (statement, then the decision it forces)

| #   | Assumption                                                                                | Design consequence                                                       |
| --- | ----------------------------------------------------------------------------------------- | ------------------------------------------------------------------------ |
| A1  | System-managed: our DB is the truth. Self-managed: operator is the truth, ours is a cache | System-managed lock is a local txn; self-managed lock is a remote call   |
| A2  | Self-managed block API holds seats at their end with TTL >= ours                          | Their counter cannot sell a seat our user is paying for                  |
| A3  | Hold TTL 10 min; expiry checked on every access                                           | Correctness never depends on a cron; sweeper only cleans up              |
| A4  | Cancel allowed until a cutoff; refund async                                               | Seat released at once; refund is its own state machine                   |
| A5  | Multi-seat is all-or-nothing on one trip                                                  | N seats locked atomically; any failure rolls back all                    |
| A6  | System-managed counters sell only online via our API (hinge)                              | Single writer covers the counter clause; if vetoed, need a counter quota |

**Parking lot:** late payment callback after hold expiry; operator timeout or downtime; festival peak.

## 2. NFRs and estimates

Set committed targets per path, not one blanket SLO: search is available and eventually consistent, booking is strongly consistent. Derive every number aloud from the given inputs and say which decision it drives.

| Path     | p99 latency                        | Availability | Consistency                  | Drives                                   |
| -------- | ---------------------------------- | ------------ | ---------------------------- | ---------------------------------------- |
| Search   | <= 500 ms                          | 99.9%        | Eventual, <= 60 s stale      | Cache-served index; no operator call     |
| Seat map | <= 800 ms                          | 99.9%        | <= 5 s stale                 | Layout cached long; availability fresh   |
| Block    | <= 1 s (SM), <= 3 s (self-managed) | 99.99%       | Strong, per seat             | Conditional write on the truth owner     |
| Confirm  | <= 3 s, excluding gateway          | 99.99%       | Strong + idempotent          | Operator confirm is the commit point     |
| Cancel   | <= 3 s                             | 99.9%        | Strong on seat; refund async | Seat released sync; refund state machine |

**Invariants (zero budget)**

- I1: a seat is in at most one active block or booking across our users, both operator types and the operator's counter.
- I2: no confirmed ticket without captured payment, and no captured payment without a ticket or refund; mismatches resolved within 15 min.
- I3: seats sold on a trip never exceed capacity.

**Cross-cutting:** zero loss of confirmed bookings and payments (RPO 0); every write is idempotent; operator calls time out at 3 s and the outcome is UNKNOWN, never assumed; payment window < our hold TTL <= operator TTL.

**Estimates**

| Flow     | Daily                  | Average   | Festival peak                       |
| -------- | ---------------------- | --------- | ----------------------------------- |
| Search   | 20M                    | \~230 RPS | \~7K RPS (x3 daytime, x10 festival) |
| Seat map | \~4M (20% of searches) | \~46 RPS  | \~1.4K RPS                          |
| Block    | \~400K (2 per booking) | \~4.6 RPS | \~140 RPS                           |
| Confirm  | 200K                   | \~2.3 RPS | \~70 RPS                            |

- Read:write (search:booking) is about 100:1, so search and booking scale separately and search never reads the booking DB.
- Hot bus: 40 seats, about 2K concurrent viewers, about 50 block attempts on the same seats within seconds; contention is per seat, so a row-level conditional update suffices.
- Storage sanity check: bookings \~150 GB/year and seat inventory \~11 GB fit one relational primary; storage drives no sharding decision.

## 3. Entities, interfaces and APIs

Every invariant needs a home in the data model: seat state is one enum, expiry is a field, and truth ownership shows in the schema. The server owns price, operator and seat state; every POST carries an Idempotency-Key.

**Entities** (fields the invariants depend on)

| Entity        | Key fields                                                                              | States                                                                                                    |
| ------------- | --------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------- |
| Trip          | tripId, operatorId, operatorType, src, dst, departAt, layoutId                          | SCHEDULED, CANCELLED, DEPARTED                                                                            |
| SeatInventory | (tripId, seatId), blockId, bookingId, expiresAt, version. Truth for system-managed only | AVAILABLE, BLOCKED, BOOKED; BLOCKED past expiresAt counts as AVAILABLE                                    |
| SeatSnapshot  | tripId, seatId, state, fetchedAt. Self-managed cache, never truth                       | mirrors operator                                                                                          |
| Block         | blockId, userId, tripId, seatIds\[1..6\], fareQuote, operatorBlockRef, expiresAt        | ACTIVE, CONVERTED, EXPIRED, RELEASED                                                                      |
| Booking       | bookingId (PNR), blockId, seats, amount, operatorConfirmRef                             | PENDING\_PAYMENT, PAYMENT\_CAPTURED, CONFIRMED, CONFIRM\_UNKNOWN, FAILED, CANCELLED, PARTIALLY\_CANCELLED |
| Payment       | paymentId, bookingId, gatewayRef, amount                                                | INITIATED, CAPTURED, FAILED, REFUND\_PENDING, REFUNDED                                                    |

**Operator interfaces**

- We call self-managed operators (per-operator adapter, bulkhead, 3 s timeout): `searchTrips`, `getSeats`, `block(seats, ttl, ourRef)`, `confirm(operatorBlockRef, ourRef)`, `cancel`, `getStatus(ourRef)`. Block and confirm are idempotent on ourRef; getStatus resolves UNKNOWN after a timeout.
- System-managed operators call us: `PUT /op/v1/trips/{tripId}` to publish trips, layouts and fares; `POST /op/v1/trips/{tripId}/counter-sales` runs the same conditional update as the user path; `POST /op/v1/trips/{tripId}/cancellation` flags affected bookings.

**User APIs**

| Method + path                         | Request                 | Response                                                             |
| ------------------------------------- | ----------------------- | -------------------------------------------------------------------- |
| GET /v1/trips?src=&dst=&date=&cursor= | query params            | tripId, operator, departAt, arriveAt, fromFare, seatsLeft (no seats) |
| GET /v1/trips/{tripId}/seats          |                         | layout + per seat: seatId, state, fare                               |
| POST /v1/blocks                       | tripId, seatIds\[1..6\] | 201 blockId, expiresAt, fareQuote; 409 unavailableSeatIds            |
| POST /v1/bookings                     | blockId, passengers\[\] | 201 bookingId, PENDING\_PAYMENT, amount from fareQuote               |
| POST /v1/bookings/{id}/payments       |                         | paymentId, gatewayRedirectUrl                                        |
| POST /v1/payments/callback            | gateway webhook, signed | 200; deduped on gatewayRef                                           |
| GET /v1/bookings/{id}                 |                         | status, seats, ticket                                                |
| POST /v1/bookings/{id}/cancellations  | seatIds\[\]             | cancellationId, refundAmount, refundStatus                           |

**Why search is GET, not POST:** search is a safe, idempotent read. GET responses are cacheable by URL at the CDN, gateway and Redis, which carries the 7K RPS peak; retries need no idempotency key; results are shareable. Use POST only when the query is too large for a URL or carries sensitive data, and then model it as a resource: `POST /v1/searches` returns a searchId, `GET /v1/searches/{id}` returns results.

## 4. High-level workflows

Search is a cache-served read path that never touches the booking DB; booking writes go to the truth owner. The commit point is the seat update for system-managed operators and the operator's confirm for self-managed ones.

```mermaid
flowchart LR
  U[User] --> GW[API Gateway]
  subgraph Read path
    GW --> S[Search + Seat map] --> C[(Cache + search index)]
  end
  subgraph Write path
    GW --> B[Booking Svc] --> DB[(Booking + seat inventory DB)]
    CTR[Operator counter] --> B
    B --> P[Payment Svc] --> PG[Payment gateway]
    B --> A[Operator adapters] --> OP[Self-managed operators]
  end
  DB -. events .-> C
  R[Reconciler] -. fixes mismatches .-> B
```

| Component            | Responsibility                          | Store and reason                                                     |
| -------------------- | --------------------------------------- | -------------------------------------------------------------------- |
| Search Svc           | Trips by src, dst, date                 | OpenSearch + Redis: 7K RPS, AP, <= 60 s stale                        |
| Seat Svc             | Layout + live seat state                | SM: inventory replica (<= 5 s lag); self-managed: adapter, 5 s cache |
| Booking Svc          | Block, booking, cancel, counter sales   | Postgres + sync replica: I1 conditional update, RPO 0                |
| Payment orchestrator | Payment init, webhook, refunds          | Payment table in booking DB: I2 in one local txn                     |
| Operator adapters    | Per-operator protocol, 3 s timeout      | Bulkhead + circuit breaker per operator                              |
| Poller + Indexer     | Pull self-managed inventory; feed index | Kafka, async; search never reads booking DB                          |
| Reconciler           | Resolve UNKNOWN and mismatches          | Converges I2 within 15 min                                           |

**Why seat inventory and bookings share one DB:** system-managed seat inventory lives in the same Postgres as bookings. Confirm moves seats BLOCKED to BOOKED and marks the booking CONFIRMED in one local transaction, so I1 and I2 hold atomically; separate DBs would need a saga or 2PC, with a window where seat and booking disagree. Separate them logically (own schema, owned by an Inventory module); the static catalog of routes, layouts and fares can sit in its own store. Split physically only when write load or team ownership forces it, and then shard both by tripId.

**Read path:** search goes gateway, Search Svc, Redis (key src:dst:date, TTL 30 s), then the index on a miss. Seat map takes layout from cache and seat state from the inventory replica (system-managed) or the adapter with a 5 s cache (self-managed). Correctness is enforced at block, not at view.

**Write path, system-managed**

1. Block: one transaction updates the requested seats to BLOCKED only where they are AVAILABLE or expired; fewer rows than requested means rollback and 409.
2. Booking: created as PENDING\_PAYMENT from an active block; amount comes from the server-side fareQuote.
3. Payment: initiated, gateway session shorter than the hold.
4. Webhook CAPTURED: one transaction moves the seats BLOCKED to BOOKED where blockId matches, confirms the booking and writes an outbox event. This is the commit point.

**Write path, self-managed**

1. Block via `adapter.block(ttl >= 10 min, ourRef)`; on timeout return 409 and let the reconciler cancel any orphan block.
2. Booking and payment as above; webhook marks the booking PAYMENT\_CAPTURED.
3. `adapter.confirm` is the commit point: OK confirms, REJECT fails and refunds, TIMEOUT becomes CONFIRM\_UNKNOWN for the reconciler.

**Cancel:** system-managed releases seats in one local transaction; self-managed calls `adapter.cancel` first. Refund runs async, idempotent on cancellationId.

**Deep-dive choice:** the self-managed confirm after payment capture, because truth is remote and two external systems must agree; the system-managed path is one conditional update in one DB.

## 5. Deep dive

Show how each invariant holds under concurrency, timeout and crash, including the race that would break it. Then cover the failure matrix and the 10x peak.

**I1 on system-managed operators: conditional update, no distributed lock**

```sql
UPDATE seat_inventory
SET state = 'BLOCKED', block_id = :b, expires_at = now() + interval '10 min'
WHERE trip_id = :t AND seat_id IN (:seats)
  AND (state = 'AVAILABLE' OR (state = 'BLOCKED' AND expires_at < now()));
-- affected rows = n ? commit : rollback (409)
```

- Safe because the row lock plus the WHERE re-check acts as compare-and-set per seat; the second concurrent writer re-evaluates and gets 0 rows.
- No distributed lock: truth is one DB, and a lock service adds a second truth, lease races and a new outage mode.
- Lock seats in seatId order to avoid deadlocks. Counter sales use the same update, which covers the counter clause.
- Late webhook after the seat was re-taken: the confirm update matches 0 rows, so the booking fails and the payment is refunded. The other user is never overwritten.

**I1 on self-managed operators: the operator's block is the lock**

- TTL chain from our clock: gateway session 8 min < our hold 10 min < operator block >= 12 min, so a successful payment always lands while the seat is still held.
- An operator that cannot block cannot get the I1 guarantee: exclude it from instant booking or sell request-to-book. State this openly.

**I2: payment and booking always converge**

```mermaid
sequenceDiagram
  participant PG as Gateway
  participant PO as Payment orch
  participant BS as Booking svc
  participant OP as Operator
  PG->>PO: webhook CAPTURED (gatewayRef)
  PO->>PO: dedupe, Payment CAPTURED
  PO->>BS: confirm(bookingId) via outbox
  BS->>OP: confirm(operatorBlockRef, ourRef), 3 s timeout
  alt OK
    BS->>BS: Booking CONFIRMED
  else REJECT
    BS->>BS: Booking FAILED, refund
  else TIMEOUT
    BS->>BS: CONFIRM_UNKNOWN, reconciler calls getStatus
  end
```

- Idempotency at every hop: client key, webhook dedupe on gatewayRef, operator calls on ourRef.
- State change and outgoing event in one local transaction (outbox), so a crash loses no step.
- UNKNOWN is a state, never a guess: retry confirm first, refund only when the operator says not confirmed.
- Reconciler runs every minute and closes mismatches within 15 min, including lost webhooks by polling the gateway.

**Failure matrix**

| Failure                           | Effect                   | Handling                                       |
| --------------------------------- | ------------------------ | ---------------------------------------------- |
| Client retries a block            | Duplicate block          | Idempotency-Key returns the first result       |
| Payment fails                     | Seat held needlessly     | Block released immediately                     |
| Late webhook, seat already resold | Money without seat       | 0-row confirm, booking failed, auto refund     |
| Webhook lost                      | Paid, no ticket          | Reconciler polls the gateway                   |
| Operator timeout on block         | Orphan block at operator | 409 to user; reconciler cancels via ourRef     |
| Operator timeout on confirm       | I2 at risk               | CONFIRM\_UNKNOWN, getStatus, confirm or refund |
| Operator down                     | Its trips unbookable     | Circuit open; trips shown unavailable          |
| Booking DB primary fails          | Writes stop              | Promote sync replica, RPO 0, RTO < 1 min       |
| Indexer lag                       | Stale search             | Allowed up to 60 s; correctness at block       |
| Service crash mid-flow            | Step lost                | Outbox replays; every step idempotent          |

**10x festival peak**

- Search at 7K RPS: Redis per route and date, autoscaled stateless pods, cache pre-warmed for top routes before festivals.
- Seat map at 1.4K RPS: layout cached; self-managed seat state cached 5 s per trip, so an operator sees at most one call per 5 s per hot trip.
- Block at 140 RPS: trivial for one Postgres primary; a hot trip contends on at most 40 rows and losers get a fast 409.
- Operators: token bucket at each operator's rate limit, bulkhead and circuit breaker per operator.
- Overload: shed search before booking; a waiting room only for flash-sale trips.

## 6. Recommendations and wrap-up

Spend 1 to 2 minutes showing judgement, not recapping. Name your trade-offs and your least-certain risk before the interviewer does.

**One-line summary:** search is an AP, cache-served read path; booking is a CP path where the truth owner enforces no-double-sell, and payment and booking converge through idempotent steps plus reconciliation.

| Decision                              | Gave up                               | Why acceptable                         |
| ------------------------------------- | ------------------------------------- | -------------------------------------- |
| Search <= 60 s stale, seat map <= 5 s | Users sometimes hit "seat just taken" | Correctness enforced at block          |
| Conditional update, no lock service   | Atomicity across trips                | A booking never spans trips            |
| Operator confirm after capture        | Rare auto-refunds                     | Operator is truth; I2 holds via refund |
| Single Postgres primary for booking   | Write ceiling                         | 140 RPS peak is far below capacity     |
| 10-min hold                           | Seats locked by abandoners            | Lazy expiry frees them                 |

**Risks and what to watch**

- Self-managed operators that cannot block or are not idempotent: contract tests at onboarding, otherwise request-to-book only.
- Reconciliation backlog: alert on CONFIRM\_UNKNOWN age over 5 min.
- Hot festival trips: watch the 409 rate per trip; add a waiting room if it spikes.
- Clock skew on TTLs: compute expiry from the DB clock; keep a 2-min operator TTL margin.
- Key metrics: double-sell count (must be 0), auto-refund rate, UNKNOWN age p99, search p99 and cache hit ratio, per-operator error rate.

**Build next, by business value:** seat-level audit log; push integration for operators that can send webhooks; dynamic pricing and offers; multi-region; reschedule; operator settlement ledger.

**Not covered, said openly:** notifications, invoicing, auth, bot protection against seat hoarding, PII handling.

## Staff-level expectations, dos and don'ts

Structure gets you to senior; staff comes from content: the invariant with its full boundary, assumptions that force decisions, and every choice tied to an NFR.

| Phase               | Staff expectation                                     | Do                                                     | Don't                                                                |
| ------------------- | ----------------------------------------------------- | ------------------------------------------------------ | -------------------------------------------------------------------- |
| 1 Requirements      | Invariant with full boundary; system FRs; hinge named | Group by actor, mark core, state assumptions for veto  | Drop a stated constraint; ask "consensus?"; put numbers or tech here |
| 2 NFRs              | Per-path targets, invariants, derived numbers         | Commit to single numbers; say what each number decides | Use ranges; one blanket SLO; estimate storage at length              |
| 3 Entities and APIs | Each invariant has a home in the model                | State enums, expiresAt, idempotency keys, REST nouns   | Boolean plus status; client-sent price; POST for search              |
| 4 Workflows         | Stores justified by NFRs; commit point explicit       | Separate read and write paths; name failure branches   | Distributed lock by reflex; narrate flows in depth                   |
| 5 Deep dive         | Proof sketch plus the race that breaks it             | Model timeouts as UNKNOWN; align TTLs numerically      | Hide where the guarantee cannot hold                                 |
| 6 Wrap              | Trade-offs and least-certain risk named               | Order next steps by business value                     | Recap the design; reopen earlier phases                              |

**Across all phases**

- Do: announce each phase change, keep a parking lot, go breadth before depth, and revise assumptions out loud ("Revising A3 because X").
- Do: copy every interviewer number exactly and do the arithmetic aloud.
- Don't: mix layers (design in requirements, numbers in scope), write prose where bullets fit, or invent numbers the interviewer did not give.

## Suggestions for the interview session

Treat the round as a performance with a fixed script: a 45-minute budget, spoken transitions, and a whiteboard laid out before you start.

| Phase                | Time budget (45 min) |
| -------------------- | -------------------- |
| 1 Requirements       | 5 min                |
| 2 NFRs and estimates | 5 min                |
| 3 Entities and APIs  | 7 min                |
| 4 Workflows          | 10 min               |
| 5 Deep dive          | 13 min               |
| 6 Wrap               | 3 min                |
| Buffer for questions | 2 min                |

- Open with the plan: "I'll go requirements, NFRs, APIs, high-level design, then deep-dive the riskiest part." It signals control.
- Split the board into fixed zones: requirements, NFRs and numbers, entities, diagram, parking lot. Write once, point back often.
- Say the invariant early and return to it at every phase; it is the thread that ties scattered ideas together.
- State assumptions as "I'll assume X; correct me if wrong", then move on. Never wait for a reply to continue.
- When an interviewer hints or corrects, repeat the correction back in one line and apply it everywhere it touches.
- Choose your own deep dive by risk before they choose for you, and say why it is the riskiest part.
- If time runs short, name what you would cover next in one line each. Prioritising aloud scores better than rushing.
- Practise this problem solo end to end, timed, at least twice before the real round, then repeat with a new problem (payments, ticketing flash sale).

---
