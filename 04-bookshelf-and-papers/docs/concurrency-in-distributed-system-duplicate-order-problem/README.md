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

# Concurrency in Distributed Systems: The Duplicate Order Problem

## Table of Contents

01. [Background](#1-background)
02. [Problem Statement](#2-problem-statement)
03. [Why the Obvious Fixes Fail](#3-why-the-obvious-fixes-fail)
04. [The Core Principle](#4-the-core-principle)
05. [Solutions](#5-solutions)
06. [Beyond One Service: Atomicity and Consistency](#6-beyond-one-service-atomicity-and-consistency)
07. [Comparison of Solutions](#7-comparison-of-solutions)
08. [Recommended Design](#8-recommended-design)
09. [Common Pitfalls](#9-common-pitfalls)
10. [Interview Cheat Sheet](#10-interview-cheat-sheet)
11. [Glossary](#11-glossary)
12. [Appendix: What It Means to Lock a Row](#12-appendix-what-it-means-to-lock-a-row)

---

## 1. Background

An `order-service` exposes a `placeOrder` operation.  
To scale and stay available, it runs as **multiple identical instances** behind a load balancer, and all of them share one database.

`placeOrder` is written as **find-or-create**:

```java
public Order placeOrder(PlaceOrderRequest req) {
    Optional<Order> existing = orderRepo.findById(req.orderId());   // 1. check
    if (existing.isPresent()) {
        return existing.get();
    }
    Order order = new Order(req.orderId(), req.amount(), PENDING);
    return orderRepo.save(order);                                    // 2. act
}
```

The code is correct when only one request runs at a time.  
It is **not** correct when the same request runs on two instances at once.

```mermaid
flowchart LR
    C["Client"] --> LB["Load Balancer"]
    LB --> A["order-service #A"]
    LB --> B["order-service #B"]
    LB --> N["order-service #N"]
    A --> DB[("Shared Database")]
    B --> DB
    N --> DB
```

---

## 2. Problem Statement

### 2.1 Given

| #   | Condition                                                                                             |
| --- | ----------------------------------------------------------------------------------------------------- |
| G1  | `order-service` runs as **N ≥ 2 stateless instances** behind a load balancer.                         |
| G2  | All instances read and write **one shared database**.                                                 |
| G3  | `placeOrder` uses **find-or-create**: read the order by ID, insert it if absent.                      |
| G4  | The same logical request can arrive **more than once**, **concurrently**, at **different instances**. |
| G5  | Instances do **not share memory**. A lock inside one instance is invisible to the others.             |

### 2.2 Required invariants

| #   | Invariant                                                                                               |
| --- | ------------------------------------------------------------------------------------------------------- |
| I1  | **Uniqueness:** for each logical order, **at most one** order record exists.                            |
| I2  | **Single side effect:** each order's side effects (payment, stock reservation) happen **at most once**. |
| I3  | **Idempotent response:** every duplicate request returns the **same result** as the original.           |
| I4  | **Liveness:** if the instance processing an order crashes, the order must not stay stuck forever.       |

### 2.3 The problem

> Find-or-create is a **non-atomic check-then-act** sequence.  
> When two instances run it concurrently for the same `orderId`, both can observe "not found" before either has inserted, so both insert.  
> This violates **I1**, and if side effects run before the insert, it also violates **I2**.

This class of bug is called a **check-then-act race condition**, or **TOCTOU** (time-of-check to time-of-use): the state you checked has changed by the time you act on it.

### 2.4 The race, step by step

```mermaid
sequenceDiagram
    participant C as Client
    participant A as Instance A
    participant B as Instance B
    participant DB as Database

    C->>A: placeOrder(orderId=101)
    Note over C: Client times out and retries
    C->>B: placeOrder(orderId=101)

    A->>DB: SELECT order 101
    DB-->>A: not found
    B->>DB: SELECT order 101
    DB-->>B: not found

    A->>DB: INSERT order 101
    B->>DB: INSERT order 101
    Note over DB: Two orders for one purchase
```

| Time | Instance A               | Instance B               | DB state     |
| ---- | ------------------------ | ------------------------ | ------------ |
| t1   | `SELECT 101` → not found |                          | empty        |
| t2   |                          | `SELECT 101` → not found | empty        |
| t3   | `INSERT 101`             |                          | 1 order      |
| t4   |                          | `INSERT 101`             | **2 orders** |

### 2.5 Where duplicate requests come from

Duplicates aren't rare. They come from normal behavior in distributed systems:

| Source                  | How it creates a duplicate                               |
| ----------------------- | -------------------------------------------------------- |
| Client retry on timeout | First request is still running when the retry arrives.   |
| User double-click       | Two identical submissions within milliseconds.           |
| Gateway / LB retry      | Infrastructure retries a request it believes failed.     |
| Message redelivery      | Kafka, SQS and RabbitMQ deliver **at least once**.       |
| Webhook resend          | Provider resends when it doesn't receive a timely `2xx`. |

### 2.6 Impact

- Customer charged twice
- Stock deducted twice, which can make inventory go negative
- Item shipped twice
- Reports and reconciliation no longer match

---

## 3. Why the Obvious Fixes Fail

| Attempted fix                                    | Why it fails                                                                                                                |
| ------------------------------------------------ | --------------------------------------------------------------------------------------------------------------------------- |
| `synchronized` / `ReentrantLock` on `placeOrder` | The lock lives in one JVM. Instance B never sees Instance A's lock (G5).                                                    |
| Wrap in a DB transaction (READ COMMITTED)        | The `SELECT` finds no row, so there's **nothing to lock**. Both transactions continue and both insert.                      |
| `SELECT ... FOR UPDATE`                          | Same issue: you can't lock a row that doesn't exist. (MySQL gap locks partly help but cause deadlocks and aren't portable.) |
| `INSERT ... WHERE NOT EXISTS (...)`              | Still check-then-act inside one statement. Under READ COMMITTED, both can see "not exists" before either commits.           |
| Server generates the order ID                    | Each retry gets a **new** ID, so duplicates look like different orders and nothing can detect them.                         |

**Key insight:** a `WHERE` clause or a row lock can protect a row that **exists**.  
It **cannot** protect a row that doesn't exist yet. Creation needs a different tool: a **uniqueness guarantee**.  
See [section 12](#12-appendix-what-it-means-to-lock-a-row) for what locking a row means and why it only covers existing rows.

---

## 4. The Core Principle

> Instances can't coordinate through memory, so they need **one shared arbiter** that performs **check-and-set as a single atomic operation**.

Every solution below is one way to pick that arbiter:

| Arbiter                | Atomic primitive                                                     |
| ---------------------- | -------------------------------------------------------------------- |
| Database               | Unique constraint, conditional `UPDATE`, advisory lock, SERIALIZABLE |
| Distributed lock store | Redis `SET NX`, ZooKeeper/etcd ephemeral node                        |
| Routing                | Same key always goes to the same single writer                       |

There's one more prerequisite: **the request must carry a stable identity**, so the arbiter can tell that two requests are "the same."

---

## 5. Solutions

### 5.1 Prerequisite: Idempotency Key

The **client** generates a unique ID (usually a UUID) once per logical action, such as one click of "Place order," and sends it **unchanged on every retry**.

```http
POST /orders
Idempotency-Key: 7f3c9e1a-2b4d-4c8e-9f10-123456789abc
Content-Type: application/json

{ "orderId": "7f3c9e1a-...", "items": [...], "amount": 499.00 }
```

- In our case, the client-supplied `orderId` **is** the idempotency key.
- Without it, no solution below can work, because the system has no way to know two requests are duplicates.

---

### 5.2 Solution 1: Database Unique Constraint (Insert-First)

**Idea:** stop checking first. **Insert first** and let the database reject the duplicate.  
The database checks uniqueness and inserts in one atomic step.

```sql
CREATE TABLE orders (
    order_id    VARCHAR(64) PRIMARY KEY,      -- uniqueness enforced by DB
    status      VARCHAR(20) NOT NULL,
    amount      NUMERIC(12,2) NOT NULL,
    locked_at   TIMESTAMP,
    version     BIGINT NOT NULL DEFAULT 0
);
```

**Atomic insert-if-absent (PostgreSQL):**

```sql
INSERT INTO orders (order_id, status, amount)
VALUES (:orderId, 'PENDING', :amount)
ON CONFLICT (order_id) DO NOTHING;
-- rows affected = 1 → this request won
-- rows affected = 0 → a duplicate; read and return the existing order
```

MySQL equivalent: `INSERT IGNORE` or `INSERT ... ON DUPLICATE KEY UPDATE order_id = order_id`.

```java
@Modifying
@Query(value = """
    INSERT INTO orders (order_id, status, amount, version)
    VALUES (:id, 'PENDING', :amount, 0)
    ON CONFLICT (order_id) DO NOTHING
    """, nativeQuery = true)
int insertIfAbsent(@Param("id") String id, @Param("amount") BigDecimal amount);
```

```java
@Transactional
public Order placeOrder(PlaceOrderRequest req) {
    orderRepo.insertIfAbsent(req.orderId(), req.amount());
    return orderRepo.findById(req.orderId()).orElseThrow();
}
```

**The race, now fixed:**

```mermaid
sequenceDiagram
    participant A as Instance A
    participant B as Instance B
    participant DB as Database

    A->>DB: INSERT 101 ON CONFLICT DO NOTHING
    B->>DB: INSERT 101 ON CONFLICT DO NOTHING
    Note over DB: B waits until A commits
    DB-->>A: 1 row inserted (winner)
    DB-->>B: 0 rows inserted (duplicate)
    B->>DB: SELECT order 101
    DB-->>B: order 101
    Note over A,B: Both return the same single order
```

| Pros                                 | Cons                                                             |
| ------------------------------------ | ---------------------------------------------------------------- |
| Simple, no extra infrastructure      | Only guards the **insert**, not side effects that happen earlier |
| Correct with any number of instances | Needs a DB that supports unique constraints                      |
| Survives crashes (it's durable)      |                                                                  |

**Satisfies:** I1, I3. **Not yet:** I2, I4.

---

### 5.3 Solution 2: Claim-Before-Act (Reservation Row)

**Problem it solves:** if `placeOrder` **charges the card before** inserting, two instances can both charge before the constraint rejects one insert. The unique constraint fires too late.

**Idea:** reorder the steps.  
**Insert first as `PENDING`** to claim the order.  
Only the instance that wins the insert performs side effects.

```mermaid
flowchart TD
    S["Request for orderId"] --> I{"INSERT PENDING<br/>ON CONFLICT DO NOTHING"}
    I -- "1 row: winner" --> P["Charge payment"]
    P --> U["UPDATE status = COMPLETED"]
    U --> R1["Return order"]
    I -- "0 rows: duplicate" --> Q{"Existing status?"}
    Q -- "COMPLETED" --> R2["Return stored result"]
    Q -- "PENDING" --> R3["Return 409 / 202<br/>'in progress'"]
```

```java
public Order placeOrder(PlaceOrderRequest req) {
    boolean won = txTemplate.execute(s ->
        orderRepo.insertIfAbsent(req.orderId(), req.amount()) == 1);

    if (!won) {
        Order existing = orderRepo.findById(req.orderId()).orElseThrow();
        if (existing.getStatus() == PENDING) {
            throw new OrderInProgressException(req.orderId());   // → HTTP 409
        }
        return existing;
    }

    paymentClient.charge(req.orderId(), req.amount());           // side effect, winner only
    txTemplate.executeWithoutResult(s ->
        orderRepo.transition(req.orderId(), PENDING, COMPLETED));
    return orderRepo.findById(req.orderId()).orElseThrow();
}
```

**Also pass the key downstream.** Payment providers such as Stripe accept an `Idempotency-Key` header.  
If your own logic slips, the provider still won't charge twice.

```java
paymentClient.charge(orderId, amount, /* idempotencyKey */ orderId);
```

**Satisfies:** I1, I2, I3. **Not yet:** I4. If the winner crashes after inserting `PENDING`, the order is stuck.

---

### 5.4 Solution 3: Lease Takeover with a Conditional UPDATE (Compare-and-Set)

**Problem it solves:** the winner crashes and leaves the order `PENDING` forever.

**Idea:** the claim is a **lease** with a timestamp.  
If it's older than a timeout, another instance may take it over.  
The takeover is a **conditional UPDATE**, which is atomic because the row **exists**.  
The DB locks the row, re-checks the `WHERE`, and only one caller can succeed.

```sql
UPDATE orders
SET    locked_at = now(),
       version   = version + 1
WHERE  order_id  = :orderId
  AND  status    = 'PENDING'
  AND  locked_at < now() - INTERVAL '5 minutes';
-- 1 row  → you now own this order; resume processing
-- 0 rows → someone else holds a fresh lease, or it's already done
```

```mermaid
stateDiagram-v2
    [*] --> PENDING: INSERT wins
    PENDING --> COMPLETED: side effects succeed
    PENDING --> FAILED: side effect fails
    PENDING --> PENDING: lease expired, another instance takes over
    COMPLETED --> [*]
    FAILED --> [*]
```

A background job (or the next retry) runs the takeover query for stale `PENDING` rows.

> Because the takeover may re-run a side effect, the side effect itself must be idempotent.  
> This is why passing the idempotency key to the payment provider (5.3) matters.

**Satisfies:** I1, I2, I3, I4.

---

### 5.5 Solution 4: Optimistic Locking (Version Column)

**Use for:** concurrent **updates** to an order that already exists, such as two events both trying to change its status.

**Idea:** every row has a `version`. An update succeeds only if the version hasn't changed since you read it.

```sql
UPDATE orders
SET    status = 'PAID', version = version + 1
WHERE  order_id = :orderId AND version = :expectedVersion;
-- 0 rows → someone else changed it first; re-read and retry or abort
```

In JPA, add `@Version` and Hibernate does this automatically, throwing `OptimisticLockException` on conflict.

```java
@Entity
public class Order {
    @Id private String orderId;
    @Enumerated(EnumType.STRING) private OrderStatus status;
    @Version private long version;
}
```

A closely related form is a **state-machine guard**: `WHERE status = :expectedFrom`.  
It allows only legal transitions and turns duplicate events into no-ops.

```sql
UPDATE orders SET status = 'PAID'
WHERE order_id = :id AND status = 'PENDING';   -- a second "PaymentSucceeded" affects 0 rows
```

| Pros                           | Cons                                            |
| ------------------------------ | ----------------------------------------------- |
| No locks held, high throughput | Doesn't help with **creation** (row must exist) |
| Detects lost updates           | Caller must handle retries under contention     |

---

### 5.6 Solution 5: Pessimistic Locking in the Database

#### 5.6.1 `SELECT ... FOR UPDATE`

Locks the row so other transactions wait until you commit.

```sql
BEGIN;
SELECT * FROM orders WHERE order_id = :id FOR UPDATE;   -- others block here
-- read, decide, update
COMMIT;
```

**Limitation:** works only when the row **exists**. It doesn't solve find-or-create.

#### 5.6.2 Advisory Locks (PostgreSQL)

An advisory lock is a lock on an **arbitrary number**, not a row, so it can lock a key that doesn't exist yet.  
The database is shared, so the lock applies across all instances.

```sql
BEGIN;
SELECT pg_advisory_xact_lock(hashtext(:orderId));   -- one holder per orderId
SELECT * FROM orders WHERE order_id = :orderId;      -- safe check
-- INSERT if absent
COMMIT;                                              -- lock released automatically
```

| Pros                                             | Cons                                                        |
| ------------------------------------------------ | ----------------------------------------------------------- |
| Makes find-or-create safe without changing logic | PostgreSQL-specific                                         |
| Released automatically at commit or rollback     | Serializes requests; hash collisions add (harmless) waiting |

Keep the unique constraint anyway, as a safety net.

---

### 5.7 Solution 6: SERIALIZABLE Isolation

At `SERIALIZABLE`, the database guarantees the result is the same as if transactions ran one after another.  
In PostgreSQL (SSI), one of the two racing find-or-create transactions fails with a **serialization failure** (`SQLSTATE 40001`) and must be retried.

```java
@Transactional(isolation = Isolation.SERIALIZABLE)
@Retryable(retryFor = CannotAcquireLockException.class, maxAttempts = 3)
public Order placeOrder(PlaceOrderRequest req) { /* original find-or-create */ }
```

| Pros                                      | Cons                                     |
| ----------------------------------------- | ---------------------------------------- |
| Original logic becomes correct as written | Lower throughput, more aborts under load |
| Protects complex multi-row invariants     | Every caller needs retry logic           |

---

### 5.8 Solution 7: Distributed Lock (Redis, ZooKeeper, etcd)

**Use when:** you must block **work that happens before any DB write**, such as an expensive call that shouldn't run twice.

**Redis:**

```text
SET lock:order:101 <instance-id> NX PX 30000
```

| Flag       | Meaning                                                       |
| ---------- | ------------------------------------------------------------- |
| `NX`       | Set only if the key doesn't exist, so only one instance wins. |
| `PX 30000` | Expire after 30 s, so a crashed holder doesn't block forever. |
| value      | Unique owner ID, so you only release **your own** lock.       |

**Safe release (Lua, atomic compare-and-delete):**

```lua
if redis.call("GET", KEYS[1]) == ARGV[1] then
    return redis.call("DEL", KEYS[1])
else
    return 0
end
```

**The dangerous part: lock expiry.**

```mermaid
sequenceDiagram
    participant A as Instance A
    participant R as Redis
    participant B as Instance B
    participant DB as Database

    A->>R: SET lock NX PX 30000
    R-->>A: OK
    Note over A: Long GC pause (40 s)
    Note over R: Lock expires
    B->>R: SET lock NX PX 30000
    R-->>B: OK
    B->>DB: write order 101
    Note over A: Wakes up, still thinks it holds the lock
    A->>DB: write order 101
    Note over DB: Both wrote
```

**Fix: fencing tokens.** The lock service hands out a number that increases with every grant.  
The storage layer rejects writes that carry a token lower than the highest one it has seen.  
ZooKeeper's `zxid` or etcd's revision can serve as the token.

| Pros                                   | Cons                                                         |
| -------------------------------------- | ------------------------------------------------------------ |
| Guards work that happens before the DB | Extra infrastructure to run and monitor                      |
| Fast (in-memory)                       | Expiry, GC pauses and clock drift can break mutual exclusion |
|                                        | Needs fencing tokens or a DB constraint as a backstop        |

> **Rule:** a distributed lock is an **optimization** that reduces duplicate work.  
> The **correctness guarantee** must still come from the database (unique constraint or conditional update).

---

### 5.9 Solution 8: Partitioning / Single-Writer Routing

**Idea:** avoid the race entirely. Route every request for the same `orderId` to **the same single worker**.  
Duplicates then arrive **one after another**, not at the same time.

| Mechanism                       | How                                                                       |
| ------------------------------- | ------------------------------------------------------------------------- |
| Kafka partition key = `orderId` | All messages for one order go to one partition, consumed by one consumer. |
| Consistent hashing at the LB    | Hash `orderId` to pick the instance.                                      |
| Actor model (Akka, Orleans)     | One actor per order processes its messages sequentially.                  |

```mermaid
flowchart LR
    P["Producer"] -->|"key = orderId"| K["Kafka topic"]
    K --> P0["Partition 0"] --> C0["Consumer A"]
    K --> P1["Partition 1"] --> C1["Consumer B"]
    K --> P2["Partition 2"] --> C2["Consumer C"]
```

| Pros                                 | Cons                                                            |
| ------------------------------------ | --------------------------------------------------------------- |
| No locks, very high throughput       | During rebalancing or failover, two workers can briefly overlap |
| Natural fit for event-driven systems | Hot keys can overload one partition                             |

Keep the DB constraint as a safety net for the failover window.

---

## 6. Beyond One Service: Atomicity and Consistency

Placing an order usually spans several services: **Order → Payment → Inventory**.  
Concurrency control inside the Order service isn't enough on its own. Two more problems appear.

### 6.1 Problem: Dual Write

The Order service must **save the order** and **publish an event** (for example to Kafka).  
These are two different systems, so they can't be written atomically together.

| Failure                               | Result                                          |
| ------------------------------------- | ----------------------------------------------- |
| DB commits, Kafka publish fails       | Order exists; Payment never hears of it         |
| Kafka publish succeeds, DB rolls back | Payment charges for an order that doesn't exist |

### 6.2 Solution: Transactional Outbox

Write the event into an **`outbox` table in the same DB transaction** as the order.  
A separate relay (a poller or CDC tool such as Debezium) reads the outbox and publishes to Kafka.

```java
@Transactional
public Order placeOrder(PlaceOrderRequest req) {
    int inserted = orderRepo.insertIfAbsent(req.orderId(), req.amount());
    if (inserted == 1) {
        outboxRepo.save(new OutboxEvent("OrderPlaced", req.orderId(), toJson(req)));
    }
    return orderRepo.findById(req.orderId()).orElseThrow();
}
```

```mermaid
flowchart LR
    S["placeOrder"] -->|"one transaction"| T[("orders + outbox")]
    T --> R["Outbox relay / CDC"]
    R --> K["Kafka"]
    K --> PS["Payment service"]
```

Because the relay may publish an event **more than once**, every consumer must be idempotent (6.4).

### 6.3 Solution: Saga for Cross-Service Atomicity

Two-phase commit across services is slow, blocks on failures, and is rarely supported by message brokers.  
Instead, a **Saga** splits the work into local transactions.  
Each one publishes an event, and each one has a **compensating action** that undoes it.

```mermaid
sequenceDiagram
    participant O as Order
    participant P as Payment
    participant I as Inventory

    O->>P: OrderPlaced (101)
    P->>P: charge card
    P->>I: PaymentSucceeded (101)
    I->>I: reserve stock fails (out of stock)
    I->>P: StockReservationFailed (101)
    P->>P: refund (compensation)
    P->>O: PaymentRefunded (101)
    O->>O: status = CANCELLED (compensation)
```

| Step              | Action           | Compensation     |
| ----------------- | ---------------- | ---------------- |
| Order service     | Create `PENDING` | Mark `CANCELLED` |
| Payment service   | Charge card      | Refund           |
| Inventory service | Reserve stock    | Release stock    |

**Two coordination styles:**

| Style         | How                                                  | Trade-off                              |
| ------------- | ---------------------------------------------------- | -------------------------------------- |
| Choreography  | Services react to each other's events                | Simple; flow is harder to trace        |
| Orchestration | A central orchestrator tells each service what to do | Clear flow; orchestrator is extra code |

### 6.4 Idempotent Consumer

Brokers deliver **at least once**, so every handler must tolerate duplicates.  
Use a guarded state transition, or record processed message IDs in a table with a unique constraint.

```java
@Transactional
public void onPaymentSucceeded(String orderId) {
    int updated = orderRepo.transition(orderId, PENDING, PAID);
    if (updated == 0) return;               // duplicate or out-of-order event → no-op
    outboxRepo.save(new OutboxEvent("OrderPaid", orderId, null));
}
```

### 6.5 Consistency Model

- **Inside the Order service:** strong consistency, enforced by DB constraints and transactions.
- **Across services:** **eventual consistency**. For a short window an order is `PENDING` while payment is in progress.  
  The Saga guarantees every service ends in an agreed state (completed or fully compensated).

---

## 7. Comparison of Solutions

| Solution                  | Arbiter       | Handles creation | Handles updates | Extra infra | Correctness guarantee | Typical use                     |
| ------------------------- | ------------- | ---------------- | --------------- | ----------- | --------------------- | ------------------------------- |
| Unique constraint         | Database      | Yes              | No              | No          | Strong                | Default for create-once         |
| Claim-before-act          | Database      | Yes              | —               | No          | Strong                | Side effects before completion  |
| Lease takeover (CAS)      | Database      | —                | Yes             | No          | Strong                | Recovering stuck `PENDING` work |
| Optimistic locking        | Database      | No               | Yes             | No          | Strong                | Low-contention updates          |
| `SELECT FOR UPDATE`       | Database      | No               | Yes             | No          | Strong                | High-contention updates         |
| Advisory lock             | Database (PG) | Yes              | Yes             | No          | Strong                | Keep find-or-create logic as is |
| SERIALIZABLE              | Database      | Yes              | Yes             | No          | Strong (with retries) | Complex multi-row invariants    |
| Distributed lock          | Redis / ZK    | Yes              | Yes             | Yes         | Weak without fencing  | Block expensive pre-DB work     |
| Partition / single writer | Broker / LB   | Yes              | Yes             | Yes         | Weak during failover  | Event-driven, high throughput   |

**Choosing a solution:**

```mermaid
flowchart TD
    A{"Creating a new record<br/>or updating an existing one?"}
    A -- "Creating" --> B{"Side effects before<br/>the record is complete?"}
    B -- "No" --> U["Unique constraint<br/>+ ON CONFLICT"]
    B -- "Yes" --> CB["Claim-before-act<br/>+ lease takeover"]
    A -- "Updating" --> C{"Contention level?"}
    C -- "Low" --> OL["Optimistic locking /<br/>state-machine guard"]
    C -- "High" --> PL["SELECT FOR UPDATE"]
    CB --> X{"Expensive work before<br/>any DB write?"}
    X -- "Yes" --> DL["Add Redis lock as optimization<br/>(DB stays the safety net)"]
```

---

## 8. Recommended Design

Combining the pieces for `placeOrder`:

| Layer                  | Technique                                        | Invariant                       |
| ---------------------- | ------------------------------------------------ | ------------------------------- |
| Request identity       | Client-generated `orderId` (idempotency key)     | All                             |
| Creation               | `orderId` primary key + `ON CONFLICT DO NOTHING` | I1, I3                          |
| Side effects           | Claim `PENDING` first; winner does the work      | I2                              |
| Crash recovery         | Lease timeout + conditional `UPDATE` takeover    | I4                              |
| Downstream             | Pass the key to the payment provider             | I2                              |
| Status changes         | State-machine guard / `@Version`                 | I1, I2                          |
| Publishing events      | Transactional Outbox                             | Atomicity                       |
| Cross-service workflow | Saga with compensations                          | Atomicity, eventual consistency |
| Event handlers         | Idempotent consumers                             | I2                              |

```mermaid
sequenceDiagram
    participant C as Client
    participant OS as Order Service
    participant DB as Orders DB
    participant RL as Outbox Relay
    participant K as Kafka
    participant PS as Payment Service

    C->>OS: POST /orders (orderId=101)
    OS->>DB: INSERT 101 PENDING ON CONFLICT DO NOTHING + outbox row (one tx)
    DB-->>OS: 1 row (winner)
    OS-->>C: 202 Accepted, status PENDING
    RL->>DB: read outbox
    RL->>K: publish OrderPlaced(101)
    K->>PS: OrderPlaced(101)
    PS->>PS: charge (Idempotency-Key = 101)
    PS->>K: PaymentSucceeded(101)
    K->>OS: PaymentSucceeded(101)
    OS->>DB: UPDATE status=PAID WHERE status=PENDING
    Note over C,OS: Retry of POST 101 at any point returns the same order
```

---

## 9. Common Pitfalls

| Pitfall                                                                                      | Why it's a problem                                                                                                                        | Fix                                                                                                          |
| -------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------ |
| `repo.save(new Order(id, ...))` with an assigned ID in JPA                                   | `save` calls `merge`, which does SELECT then INSERT/UPDATE. That's check-then-act again, and it can **overwrite** another instance's row. | Use a native `INSERT ... ON CONFLICT`, or `persist()` with the constraint.                                   |
| Catching a duplicate-key exception and then reading in the **same** transaction (PostgreSQL) | After any error, PostgreSQL marks the transaction aborted. The follow-up `SELECT` fails with "current transaction is aborted."            | Use `ON CONFLICT DO NOTHING`, or run the insert in its own transaction (`REQUIRES_NEW`) and read afterwards. |
| Relying on `try { save() } catch` in JPA                                                     | JPA may defer the INSERT until flush or commit, so the exception surfaces outside your `try`.                                             | Use `saveAndFlush`, or a native insert.                                                                      |
| `ON CONFLICT` under REPEATABLE READ (PostgreSQL)                                             | A conflicting row committed by a concurrent transaction raises a serialization error instead of returning 0 rows.                         | Use READ COMMITTED (the default) for this path, or retry.                                                    |
| Server-generated order ID                                                                    | Retries look like new orders, so duplicates are undetectable.                                                                             | Client generates the ID once and reuses it on retry.                                                         |
| Distributed lock without fencing                                                             | Expiry plus a GC pause lets two holders act at once.                                                                                      | Fencing tokens, and keep the DB constraint as the final guard.                                               |
| Calling external services inside a DB transaction                                            | Holds DB connections and locks for the length of a network call, and the external call can't be rolled back.                              | Claim-before-act + outbox; keep transactions short.                                                          |
| Non-idempotent event handlers                                                                | At-least-once delivery re-runs side effects.                                                                                              | Guarded transitions or a processed-message table.                                                            |

---

## 10. Interview Cheat Sheet

**Name the problem:**
> "This is a check-then-act race condition, also called TOCTOU. The read and the insert aren't atomic, so two instances can both see 'not found' and both insert."

**Explain why simple fixes fail:**
> "An in-process lock only works inside one JVM. A plain transaction doesn't help either, because there's no row to lock yet."

**Give the solution:**
> "I'd make the API idempotent. The client sends a stable `orderId` as an idempotency key.  
> The database enforces uniqueness with a primary key, and I use `INSERT ... ON CONFLICT DO NOTHING`.  
> If 0 rows are inserted, I return the existing order. If there are side effects, I insert a `PENDING` row first so only the winner performs them, and I pass the same key to the payment provider.  
> If the winner crashes, a conditional `UPDATE` with a lease timeout lets another instance take over."

**Extend to the full system:**
> "To publish events atomically with the order, I'd use the transactional outbox.  
> Across services I'd use a Saga with compensating actions, which gives eventual consistency.  
> All consumers are idempotent because delivery is at-least-once."

**On distributed locks:**
> "A Redis lock can reduce duplicate work, but it isn't a correctness guarantee because of expiry and GC pauses. The database constraint stays as the safety net."

---

## 11. Glossary

| Term                    | Meaning                                                                                     |
| ----------------------- | ------------------------------------------------------------------------------------------- |
| Race condition          | The outcome depends on the timing of concurrent operations.                                 |
| Check-then-act / TOCTOU | Deciding based on a read, then acting after the state may have changed.                     |
| Atomic operation        | Runs as one indivisible step; no other operation can see it half done.                      |
| Idempotency             | Running an operation many times has the same effect as running it once.                     |
| Idempotency key         | Client-generated ID that marks a request as "the same" across retries.                      |
| Compare-and-set (CAS)   | Update a value only if it still equals what you expect.                                     |
| Optimistic locking      | Detect conflicts at write time using a version; retry on conflict.                          |
| Pessimistic locking     | Lock data before working on it so others must wait.                                         |
| Advisory lock           | Application-defined DB lock on an arbitrary key, not a row.                                 |
| Lease                   | A lock or claim that expires after a timeout.                                               |
| Fencing token           | Increasing number issued with a lock; storage rejects writes with stale tokens.             |
| Transactional Outbox    | Store outgoing events in the same DB transaction as the data change; publish them later.    |
| Saga                    | A sequence of local transactions with compensating actions instead of a global transaction. |
| Idempotent consumer     | A message handler that safely ignores duplicate deliveries.                                 |
| At-least-once delivery  | A message may be delivered more than once, but never lost.                                  |
| Eventual consistency    | All services reach the same state over time, not instantly.                                 |

---

## 12. Appendix: What It Means to Lock a Row

**Locking a row** means a transaction tells the database: "this row in `orders` is mine until I commit or roll back."  
While it holds the lock, any other transaction that tries to write that row, or lock it too, must **wait**.  
That waiting turns two concurrent requests into one-after-the-other.

The lock lives **in the shared database**, not in a JVM, so it works across all instances.  
That's the difference from `synchronized` / `ReentrantLock` in [section 3](#3-why-the-obvious-fixes-fail).

### 12.1 Locking a row on purpose: `SELECT ... FOR UPDATE`

A plain `SELECT` only reads. Adding `FOR UPDATE` also puts an exclusive lock on every row it returns ([5.6.1](#561-select--for-update)).

```sql
BEGIN;
SELECT * FROM orders WHERE order_id = 101 FOR UPDATE;   -- row 101 is now locked
-- read, decide, update
COMMIT;                                                 -- lock released
```

```mermaid
sequenceDiagram
    participant A as Instance A
    participant DB as Database
    participant B as Instance B

    A->>DB: SELECT order 101 FOR UPDATE
    DB-->>A: row 101 (locked by A)
    B->>DB: SELECT order 101 FOR UPDATE
    Note over B,DB: B waits for A's lock
    A->>DB: UPDATE status, COMMIT
    Note over DB: Lock released
    DB-->>B: row 101 with A's committed change
```

| Time | Instance A                                       | Instance B                                 |
| ---- | ------------------------------------------------ | ------------------------------------------ |
| t1   | `SELECT ... FOR UPDATE` → gets row 101, locks it |                                            |
| t2   |                                                  | `SELECT ... FOR UPDATE` on 101 → **waits** |
| t3   | Updates status, `COMMIT` → lock released         |                                            |
| t4   |                                                  | Wakes up and sees A's committed change     |

Instance B never acts on a stale read, so the check-then-act race disappears **for this row**.

### 12.2 Locking that happens anyway: the conditional `UPDATE`

Every `UPDATE` locks the rows it changes, even without `FOR UPDATE`.  
This is what makes the lease takeover in [5.4](#54-solution-3-lease-takeover-with-a-conditional-update-compare-and-set) safe.

When two instances run the same conditional `UPDATE ... WHERE status = 'PENDING' AND locked_at < ...` at the same moment:

1. The first one locks the row, finds the `WHERE` true, and updates it → **1 row**.
2. The second one waits for the lock. When it gets the row, it re-checks the `WHERE` against the **new** values, finds it false → **0 rows**.

The "1 row → you own it, 0 rows → someone else does" result is the row lock at work.

### 12.3 Why a row lock can't stop the duplicate order

In the race from [2.4](#24-the-race-step-by-step), both instances run `SELECT order 101` and get **not found**.  
There is no row, so `FOR UPDATE` has **nothing to lock**. Both carry on and both `INSERT`.

| Operation                           | Row exists? | Can a row lock protect it? |
| ----------------------------------- | ----------- | -------------------------- |
| Change status of an existing order  | Yes         | Yes                        |
| Take over an expired lease          | Yes         | Yes                        |
| Create a new order (find-or-create) | No          | **No**                     |

For creation, use a tool that doesn't need the row to exist:

| Tool              | How it works                                                     | Section                                                       |
| ----------------- | ---------------------------------------------------------------- | ------------------------------------------------------------- |
| Unique constraint | The database rejects the second `INSERT` of the same `order_id`. | [5.2](#52-solution-1-database-unique-constraint-insert-first) |
| Advisory lock     | Lock a number derived from the `orderId`, before the row exists. | [5.6.2](#562-advisory-locks-postgresql)                       |

> **MySQL gap locks** lock the *empty space* in an index where a row would go.  
> They can block the second insert, but they cause deadlocks and only exist in MySQL ([section 3](#3-why-the-obvious-fixes-fail)).

**Summary:** a row lock is a database-level "wait your turn" on one specific row.  
It makes read-decide-write safe for rows that **already exist** (status changes, lease takeover).  
It can't stop duplicate **creation**, because a row that doesn't exist yet can't be locked.

---
