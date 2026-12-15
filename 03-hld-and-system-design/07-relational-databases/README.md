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

# C1. Relational Databases

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. ACID, isolation levels and anomalies (C1.01)](#01-acid-isolation-levels-and-anomalies-c101)
  - [01.01 ACID](#0101-acid)
  - [01.02 Anomalies](#0102-anomalies)
  - [01.03 Isolation levels](#0103-isolation-levels)
  - [01.04 Fixing each anomaly without going serializable](#0104-fixing-each-anomaly-without-going-serializable)
- [02. MVCC, locking, deadlocks, optimistic vs pessimistic (C1.02)](#02-mvcc-locking-deadlocks-optimistic-vs-pessimistic-c102)
  - [02.01 Two ways to isolate](#0201-two-ways-to-isolate)
  - [02.02 How MVCC stores versions](#0202-how-mvcc-stores-versions)
  - [02.03 Locks you will meet](#0203-locks-you-will-meet)
  - [02.04 Deadlocks](#0204-deadlocks)
  - [02.05 Pessimistic vs optimistic concurrency](#0205-pessimistic-vs-optimistic-concurrency)
- [03. Indexes (C1.03)](#03-indexes-c103)
  - [03.01 The B-tree index](#0301-the-b-tree-index)
  - [03.02 Index types](#0302-index-types)
  - [03.03 Composite index column order](#0303-composite-index-column-order)
  - [03.04 When indexes hurt](#0304-when-indexes-hurt)
- [04. Normalization vs denormalization (C1.04)](#04-normalization-vs-denormalization-c104)
  - [04.01 Normalization](#0401-normalization)
  - [04.02 Denormalization](#0402-denormalization)
  - [04.03 Decision rule](#0403-decision-rule)
- [05. Query planning, N+1, connection pooling (C1.05)](#05-query-planning-n1-connection-pooling-c105)
  - [05.01 How a query is planned](#0501-how-a-query-is-planned)
  - [05.02 The N+1 query problem](#0502-the-n1-query-problem)
  - [05.03 Connection pooling](#0503-connection-pooling)
- [06. SQL tuning, read replicas, federation (C1.06)](#06-sql-tuning-read-replicas-federation-c106)
  - [06.01 SQL tuning checklist](#0601-sql-tuning-checklist)
  - [06.02 Read replicas](#0602-read-replicas)
  - [06.03 Federation (functional partitioning)](#0603-federation-functional-partitioning)
  - [06.04 Scaling ladder for a relational database](#0604-scaling-ladder-for-a-relational-database)
- [07. Using this in a design interview](#07-using-this-in-a-design-interview)
- [08. Exercises with answers](#08-exercises-with-answers)
  - [08.01 Name the anomaly](#0801-name-the-anomaly)
  - [08.02 Lost update in MySQL](#0802-lost-update-in-mysql)
  - [08.03 Composite index design](#0803-composite-index-design)
  - [08.04 Optimistic or pessimistic](#0804-optimistic-or-pessimistic)
  - [08.05 Pool sizing](#0805-pool-sizing)
  - [08.06 Replica read after write](#0806-replica-read-after-write)
  - [08.07 Federation or sharding](#0807-federation-or-sharding)

---

## 00. Terms used throughout

| Term                | Meaning                                                                                                     |
| ------------------- | ----------------------------------------------------------------------------------------------------------- |
| Relational database | A database that stores data as tables (relations) of rows with a fixed set of typed columns, queried in SQL |
| RDBMS               | Relational database management system: the server software (PostgreSQL, MySQL, Oracle, SQL Server)          |
| Row (tuple)         | One record in a table                                                                                       |
| Primary key (PK)    | Column(s) whose value uniquely identifies a row                                                             |
| Foreign key (FK)    | Column(s) that must match a primary key in another table; the database enforces the link                    |
| Transaction         | A group of reads and writes that the database treats as one unit: all of it happens or none of it           |
| Commit              | The point at which a transaction's writes become permanent and visible to others                            |
| Abort (rollback)    | Ending a transaction by discarding all its writes                                                           |
| Concurrency         | Two or more transactions running at overlapping times                                                       |
| Lock                | A marker a transaction places on a row, range or table so that conflicting transactions must wait           |
| Index               | A separate data structure that maps column values to row locations so that lookups skip a full scan         |
| Full table scan     | Reading every row of a table to answer a query                                                              |
| OLTP                | Online transaction processing: many small reads and writes per second (orders, payments, logins)            |
| OLAP                | Online analytical processing: few large queries that scan and aggregate many rows (reports)                 |

Why this part matters: a relational database is the default answer for OLTP in most designs.  
An architect is expected to say which guarantees the workload needs and which ones the chosen database and settings actually give, because the defaults are weaker than most engineers assume.

---

## 01. ACID, isolation levels and anomalies (C1.01)

### 01.01 ACID

ACID names four properties of a transaction.

| Letter | Property    | What it promises                                                                                          | Mechanism that delivers it                     |
| ------ | ----------- | --------------------------------------------------------------------------------------------------------- | ---------------------------------------------- |
| A      | Atomicity   | All writes of a transaction take effect, or none do, even if the server crashes halfway                   | Undo information plus write-ahead log          |
| C      | Consistency | The transaction moves the database from one valid state to another (constraints, FKs, app invariants)     | Constraints in the database plus correct code  |
| I      | Isolation   | Concurrent transactions do not see each other's partial work; how strictly depends on the isolation level | Locks and/or multi-version concurrency control |
| D      | Durability  | Once commit returns, the data survives a crash                                                            | Write-ahead log flushed to disk at commit      |

Two terms used in the table:

- **Write-ahead log (WAL):** an append-only file on disk. Every change is written to the log before the data pages are changed.  
  After a crash the database replays the log to redo committed work and undo uncommitted work. Covered in depth in C3.
- **Multi-version concurrency control (MVCC):** keeping several versions of a row so readers see an older committed version while a writer works on a newer one. Covered in section 02.

Two traps:

- The C in ACID is mostly the application's job. The database checks only the constraints you declared. "Balance never negative" holds only if a CHECK constraint or correct code enforces it.
- The I in ACID is negotiable. Almost no production database runs at full isolation by default.

### 01.02 Anomalies

An **anomaly** is an outcome of concurrent transactions that could not happen if the same transactions ran one after another. The five that interviews ask about:

| Anomaly             | What happens                                                                                                          | Example                                                                            |
| ------------------- | --------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------- |
| Dirty read          | T1 reads a value T2 wrote but has not committed; T2 then aborts                                                       | A report shows a transfer that was rolled back                                     |
| Non-repeatable read | T1 reads a row twice and gets different values, because T2 updated and committed it in between                        | Balance check says 100, the later debit step sees 40                               |
| Phantom read        | T1 runs the same range query twice and gets a different set of rows, because T2 inserted or deleted a matching row    | "Count bookings for room 7 on Monday" returns 0, then 1                            |
| Lost update         | T1 and T2 both read a value, both compute a new value from it, both write; one write silently overwrites the other    | Two clerks add 10 and 20 to stock 100; final stock is 120 or 110, never 130        |
| Write skew          | T1 and T2 read the same data, each checks a condition, each writes a different row; together they break the condition | Two on-call doctors each see "2 on call", each takes themselves off; now 0 on call |

Write skew is the one to remember.  
No single row is written twice, so row locks and "first committer wins" checks do not catch it.  
Only serializable isolation, or an explicit lock on the data that was read, prevents it.

```mermaid
sequenceDiagram
    participant T1 as T1 (Alice)
    participant DB as Database
    participant T2 as T2 (Bob)
    T1->>DB: SELECT count(*) on_call  (sees 2)
    T2->>DB: SELECT count(*) on_call  (sees 2)
    T1->>DB: UPDATE doctors SET on_call=false WHERE name='Alice'
    T2->>DB: UPDATE doctors SET on_call=false WHERE name='Bob'
    T1->>DB: COMMIT (ok)
    T2->>DB: COMMIT (ok under snapshot isolation)
    Note over DB: 0 doctors on call: invariant broken
```

### 01.03 Isolation levels

An **isolation level** is the contract for which anomalies the database will prevent.  
The SQL standard (ANSI SQL-92) defines four levels by three anomalies.  
Lost update and write skew were added by later research (Berenson et al., 1995), which also defined **snapshot isolation (SI)**:  
each transaction reads from a consistent snapshot of the database taken at its start, and a write fails if another transaction committed a write to the same row after that snapshot ("first committer wins").

| Level              | Dirty read | Non-repeatable read | Phantom   | Lost update | Write skew |
| ------------------ | ---------- | ------------------- | --------- | ----------- | ---------- |
| Read uncommitted   | Possible   | Possible            | Possible  | Possible    | Possible   |
| Read committed     | Prevented  | Possible            | Possible  | Possible    | Possible   |
| Repeatable read    | Prevented  | Prevented           | Possible* | Depends**   | Possible   |
| Snapshot isolation | Prevented  | Prevented           | Prevented | Prevented   | Possible   |
| Serializable       | Prevented  | Prevented           | Prevented | Prevented   | Prevented  |

\* The standard allows phantoms at repeatable read; real engines often prevent them.

\*\* Depends on the engine, see the next table.

What the popular engines actually do:

| Engine       | Default level   | Notes                                                                                                                                                                                  |
| ------------ | --------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| PostgreSQL   | Read committed  | Its "repeatable read" is snapshot isolation: no phantoms, lost update detected and aborted, write skew possible. Read uncommitted acts as read committed                               |
| PostgreSQL   | (Serializable)  | Serializable snapshot isolation (SSI): runs like SI, tracks read/write dependencies, aborts one transaction if a cycle could form                                                      |
| MySQL InnoDB | Repeatable read | Plain SELECT reads a snapshot; UPDATE and SELECT FOR UPDATE read the latest committed row ("current read") and take next-key locks; app-level read-modify-write can still lose updates |
| Oracle       | Read committed  | Its "serializable" is snapshot isolation, so write skew is possible                                                                                                                    |
| SQL Server   | Read committed  | Lock-based by default; READ_COMMITTED_SNAPSHOT and SNAPSHOT options switch to versioned reads                                                                                          |

Architect takeaways:

01. Know your engine's default. "We use transactions" does not mean "we are safe from lost updates".
02. Serializable is correct but costs aborts under contention. The application must retry aborted transactions, so every transaction body must be safe to re-run.
03. The usual production setting is read committed plus targeted fixes for the few invariants that matter: atomic updates, row locks, unique constraints, or serializable for just those transactions.

### 01.04 Fixing each anomaly without going serializable

| Anomaly             | Targeted fix                                                                                                                          |
| ------------------- | ------------------------------------------------------------------------------------------------------------------------------------- |
| Lost update         | Atomic update in SQL (`SET stock = stock - 1`), or `SELECT ... FOR UPDATE`, or optimistic version check (02.05)                       |
| Non-repeatable read | Read everything you need in one statement, or use repeatable read for that transaction                                                |
| Phantom             | Unique constraint or exclusion constraint on the range; or lock a parent row that represents the range                                |
| Write skew          | Lock the rows the check reads (`FOR UPDATE`); if the rows do not exist yet, materialize a row to lock (a "slot" row per room per day) |

---

## 02. MVCC, locking, deadlocks, optimistic vs pessimistic (C1.02)

### 02.01 Two ways to isolate

- **Lock-based concurrency control:** readers take shared locks, writers take exclusive locks.  
  A **shared lock** lets other readers in but blocks writers.  
  An **exclusive lock** blocks everyone. Strict **two-phase locking (2PL)** holds every lock until commit, which gives serializability but makes readers and writers block each other.
- **MVCC:** a writer creates a new version of the row instead of overwriting it. Each reader picks the version that was committed as of its snapshot.  
  Readers never block writers and writers never block readers. Writers still block other writers on the same row.

All four major engines use MVCC for reads today. Locks remain for write-write conflicts and for explicit locking reads.

### 02.02 How MVCC stores versions

| Engine       | Where old versions live                                                            | Cleanup                                              | Consequence                                                                       |
| ------------ | ---------------------------------------------------------------------------------- | ---------------------------------------------------- | --------------------------------------------------------------------------------- |
| PostgreSQL   | New row version written into the table itself; old version stays as a "dead tuple" | VACUUM process reclaims dead tuples                  | Update-heavy tables bloat if vacuum falls behind; long transactions block cleanup |
| MySQL InnoDB | Row updated in place; previous version kept in the undo log                        | Purge thread discards undo once no snapshot needs it | Long-running transactions make the undo log (history list) grow                   |
| Oracle       | In-place update; old versions in undo segments                                     | Undo retention period                                | "Snapshot too old" error if undo is overwritten before a long query finishes      |

Interview point: a transaction left open for hours (a forgotten session, a slow batch) hurts an MVCC database for everyone, because no version newer than its snapshot can be cleaned up.

### 02.03 Locks you will meet

| Lock                    | Taken by                                    | Blocks                                               |
| ----------------------- | ------------------------------------------- | ---------------------------------------------------- |
| Row exclusive           | UPDATE, DELETE, SELECT ... FOR UPDATE       | Other writers and FOR UPDATE on that row             |
| Row shared              | SELECT ... FOR SHARE                        | Writers on that row                                  |
| Gap / next-key (InnoDB) | Locking reads and writes at repeatable read | Inserts into the locked index range (stops phantoms) |
| Table / metadata lock   | DDL (ALTER TABLE), some bulk operations     | Often all reads and writes on the table              |
| Advisory lock           | Application calls (`pg_advisory_lock`)      | Only other callers using the same key                |

Schema changes are an operational risk: an `ALTER TABLE` waiting for a table lock queues behind one long query, and every new query then queues behind the ALTER.  
Set a lock timeout on migrations.

### 02.04 Deadlocks

A **deadlock** is a cycle of waits: T1 holds lock A and waits for B, T2 holds B and waits for A. Neither can proceed.

```mermaid
flowchart LR
    T1["T1 holds row 1"] -- waits for row 2 --> T2["T2 holds row 2"]
    T2 -- waits for row 1 --> T1
```

How databases handle it: they build a **wait-for graph** (who waits on whom) and look for cycles.  
When one is found, one transaction (the victim) is aborted with a deadlock error.  
PostgreSQL checks after `deadlock_timeout` (default 1 second of waiting); InnoDB checks immediately on each wait by default.

How you prevent it:

01. Acquire locks in a consistent order, for example always lock accounts in ascending ID order in a transfer.
02. Keep transactions short; do no network calls while holding locks.
03. Lock everything needed up front with one statement (`SELECT ... WHERE id IN (...) ORDER BY id FOR UPDATE`).
04. Treat a deadlock error as retryable: retry the whole transaction with backoff.

### 02.05 Pessimistic vs optimistic concurrency

- **Pessimistic concurrency control:** assume conflicts are likely; lock first, then work. `SELECT ... FOR UPDATE`.
- **Optimistic concurrency control (OCC):** assume conflicts are rare; work without locks, then check at write time that nobody else changed the data.  
  Usually a **version column** incremented on every update.

```sql
-- Optimistic: read the version with the row
SELECT id, stock, version FROM product WHERE id = 42;          -- stock 100, version 7

-- Write only if nobody changed it since
UPDATE product
SET    stock = 99, version = 8
WHERE  id = 42 AND version = 7;
-- 1 row updated: success. 0 rows updated: someone else won; re-read and retry.
```

In Java with JPA, a field annotated `@Version` makes the provider add the version check and throw `OptimisticLockException` when 0 rows match.

| Factor                        | Pessimistic                                    | Optimistic                                                   |
| ----------------------------- | ---------------------------------------------- | ------------------------------------------------------------ |
| Best when conflicts are       | Frequent (hot rows: inventory of a flash sale) | Rare (users editing their own profiles)                      |
| Cost when no conflict         | Lock overhead, blocking, deadlock risk         | Almost none                                                  |
| Cost when conflict            | Waiting                                        | Wasted work plus retry; under heavy contention, retry storms |
| Spans user think time?        | No: never hold a lock while a human decides    | Yes: carry the version in the form or the `If-Match` ETag    |
| Works across services / HTTP? | No                                             | Yes (ETag plus `If-Match`, see R8)                           |

Two useful pessimistic variants:

- `FOR UPDATE NOWAIT`: fail at once instead of waiting.
- `FOR UPDATE SKIP LOCKED`: skip rows that other workers hold. This turns a table into a work queue where many workers each grab different jobs.

---

## 03. Indexes (C1.03)

### 03.01 The B-tree index

A **B-tree** (in practice a B+tree) is a balanced tree whose nodes are disk pages (8 KB in PostgreSQL, 16 KB in InnoDB).  
Internal pages hold keys and child pointers; leaf pages hold keys plus row locations and are linked left to right.

- A lookup reads one page per level. With hundreds of keys per page, a billion-row table has a tree only 4 to 5 levels deep, and the top levels sit in memory.
- Leaves are sorted and linked, so it serves equality (`=`), range (`<`, `BETWEEN`), prefix `LIKE 'abc%'`, `ORDER BY` and `MIN/MAX` efficiently.

```mermaid
flowchart TD
    R["Root: 100 | 200"] --> A["Internal: 20 | 50"]
    R --> B["Internal: 120 | 160"]
    R --> C["Internal: 230 | 300"]
    A --> L1["Leaf: 1..19"]
    A --> L2["Leaf: 20..49"]
    A --> L3["Leaf: 50..99"]
    L1 -.next.-> L2 -.next.-> L3
```

**Clustered vs heap storage** decides what the leaf points to:

- InnoDB stores the table itself as a B-tree on the primary key (a **clustered index**).  
  Secondary indexes store the primary key, so a secondary lookup is two tree walks.  
  Keep primary keys small and roughly increasing; random UUIDv4 keys split pages all over the tree.
- PostgreSQL stores rows in an unordered **heap** file. Every index, including the primary key, points to a physical row location.

### 03.02 Index types

| Type           | Serves                                          | Does not serve                     | Notes                                                 |
| -------------- | ----------------------------------------------- | ---------------------------------- | ----------------------------------------------------- |
| B-tree         | `=`, ranges, sort, prefix match                 | Suffix/infix `LIKE '%abc'`         | Default everywhere                                    |
| Hash           | `=` only                                        | Ranges, sort                       | Smaller for long keys; rarely worth it over B-tree    |
| Composite      | Queries on a leftmost prefix of its columns     | Queries that skip the first column | Column order is the design decision                   |
| Covering       | Queries answered from the index alone           | Columns not in the index           | PostgreSQL `INCLUDE (...)`; gives "index-only scans"  |
| Partial        | Queries whose WHERE implies the index predicate | Rows outside the predicate         | PostgreSQL `WHERE status = 'PENDING'`; MySQL lacks it |
| Expression     | Queries on a computed value (`lower(email)`)    | The raw column                     | Query must use the same expression                    |
| GIN / inverted | Arrays, JSONB keys, full-text words             | Ranges on scalars                  | Covered in C2.06 search engines                       |

### 03.03 Composite index column order

For an index on `(a, b, c)` the tree is sorted by a, then b within a, then c within b. So it helps:

| Query predicate              | Uses index?                          |
| ---------------------------- | ------------------------------------ |
| `a = ?`                      | Yes                                  |
| `a = ? AND b = ?`            | Yes                                  |
| `a = ? AND b > ? ORDER BY b` | Yes, range and sort from the index   |
| `a = ? AND c = ?`            | Partly: seeks on a, filters c within |
| `b = ?`                      | No (no leftmost column)              |
| `a > ? AND b = ?`            | Seeks on a range; b only filters     |

Rule of thumb: **equality columns first, then the range or sort column**.  
Among equality columns, order rarely matters for speed; pick the order that lets more queries share the index.

### 03.04 When indexes hurt

Every index is a second copy of some columns that must be kept in sync.

01. **Write cost:** each INSERT writes the table plus every index. Five indexes roughly means six page modifications and six WAL records per row.  
  In PostgreSQL an UPDATE that changes any indexed column cannot use the "HOT" (heap-only tuple) shortcut and must touch every index.
02. **Memory:** indexes compete with data for the buffer cache. An index that does not fit in memory turns each lookup into disk reads.
03. **Low selectivity:** **selectivity** is the fraction of rows a predicate matches.  
  An index on a boolean or a status column with three values is rarely used; a full scan is cheaper than random page reads for 30% of the table.  
  Use a partial index on the rare value instead.
04. **Planner confusion:** many overlapping indexes give the planner more ways to choose badly.

Practice: index for the queries you have, measured from the slow-query log, not for the columns you have.  
Drop indexes with zero scans (`pg_stat_user_indexes.idx_scan = 0`) after checking replicas too.

---

## 04. Normalization vs denormalization (C1.04)

### 04.01 Normalization

**Normalization** removes redundancy by splitting data into tables so that each fact is stored once. The normal forms, briefly:

| Form | Rule                                                                          | Violation example                                |
| ---- | ----------------------------------------------------------------------------- | ------------------------------------------------ |
| 1NF  | Each column holds one atomic value; no repeating groups                       | `phones = '555-1, 555-2'`                        |
| 2NF  | 1NF, and no non-key column depends on only part of a composite key            | `order_item(order_id, product_id, product_name)` |
| 3NF  | 2NF, and no non-key column depends on another non-key column                  | `employee(id, dept_id, dept_name)`               |
| BCNF | Every determinant (column set that decides another column) is a candidate key | Rare edge cases of overlapping candidate keys    |

What normalization buys: an **update anomaly** (changing a fact in one copy but not the others) cannot happen, because there is only one copy. Writes are small and simple.

What it costs: reads need joins. A join of large tables on every request is CPU and I/O on the hottest path.

### 04.02 Denormalization

**Denormalization** deliberately stores a fact in more than one place, or stores precomputed results, to make reads cheaper.

| Technique                | Example                                           | Who keeps copies in sync                     |
| ------------------------ | ------------------------------------------------- | -------------------------------------------- |
| Duplicate a column       | `order.customer_name` copied from `customer`      | Application, or trigger                      |
| Stored aggregate         | `post.comment_count`                              | Same transaction as the comment insert       |
| Materialized view        | Daily sales per region                            | Scheduled `REFRESH MATERIALIZED VIEW`        |
| Embedded document (JSON) | Order with its line items in one JSONB column     | Writes replace the whole document            |
| Read model (CQRS)        | Separate search-optimized table built from events | Asynchronous consumer; eventually consistent |

**CQRS** (command query responsibility segregation) means using one model for writes and a different, separately stored model for reads.

### 04.03 Decision rule

01. Start normalized (3NF) for OLTP. It is the safe default and the easiest to evolve.
02. Denormalize a specific read path only when measurements show the join or aggregate is the bottleneck.
03. For every copy, name the owner of the truth and the sync mechanism, and decide the staleness you accept.
04. Snapshot facts that must not change later are not denormalization: the price on an order line is the price at purchase time and belongs on the order line.

---

## 05. Query planning, N+1, connection pooling (C1.05)

### 05.01 How a query is planned

The **query planner** (optimizer) turns SQL into an **execution plan**: a tree of operators.  
A cost-based planner estimates the cost of many candidate plans using **statistics** (row counts, distinct values, value histograms per column, collected by `ANALYZE`) and picks the cheapest.

Access methods:

| Operator         | Reads                                             | Chosen when                                                   |
| ---------------- | ------------------------------------------------- | ------------------------------------------------------------- |
| Sequential scan  | Every page in order                               | Low selectivity or small table                                |
| Index scan       | Index, then one heap fetch per match              | High selectivity                                              |
| Index-only scan  | Index only                                        | Covering index (and, in PostgreSQL, pages marked all-visible) |
| Bitmap heap scan | Index to build a page bitmap, then pages in order | Medium selectivity                                            |

Join algorithms:

| Join        | How it works                                                 | Good when                               |
| ----------- | ------------------------------------------------------------ | --------------------------------------- |
| Nested loop | For each outer row, look up matches in the inner (by index)  | Outer side small, inner side indexed    |
| Hash join   | Build a hash table on the smaller side, probe with the other | Large unsorted inputs, equality joins   |
| Merge join  | Walk two inputs already sorted on the join key               | Both sides sorted or indexed on the key |

Read a plan with `EXPLAIN (ANALYZE, BUFFERS)` in PostgreSQL or `EXPLAIN ANALYZE` in MySQL 8.  
The first thing to look for: a large gap between **estimated rows** and **actual rows**. Bad estimates (stale statistics, correlated columns) cause most bad plans.

```sql
EXPLAIN (ANALYZE, BUFFERS)
SELECT o.id, o.total
FROM   orders o
WHERE  o.customer_id = 123 AND o.created_at > now() - interval '30 days'
ORDER  BY o.created_at DESC
LIMIT  20;
-- Want: Index Scan using orders_customer_created_idx (customer_id, created_at)
-- Not:  Seq Scan on orders + Sort
```

### 05.02 The N+1 query problem

**N+1** means running 1 query to fetch a list of N parents, then 1 more query per parent to fetch its children: N+1 round trips.  
It usually comes from an ORM (object-relational mapper, such as Hibernate) loading associations lazily inside a loop.

```java
List<Order> orders = orderRepo.findByCustomerId(123);   // 1 query
for (Order o : orders) {
    o.getItems().size();                                 // +1 query per order
}
```

At 1 ms per round trip, 200 orders cost 200 ms of pure network waiting.

Fixes:

| Fix                        | How                                                                      |
| -------------------------- | ------------------------------------------------------------------------ |
| Join fetch                 | `SELECT o FROM Order o JOIN FETCH o.items WHERE ...`                     |
| Batch fetch                | `@BatchSize(size = 100)` or `WHERE order_id IN (...)`: N/100 + 1 queries |
| Entity graph               | `@EntityGraph(attributePaths = "items")` on the repository method        |
| Dedicated read query / DTO | Hand-written SQL that returns exactly the columns the screen needs       |

Detect it in tests by counting statements per request (Hibernate statistics, or a datasource proxy) and failing the build when a count jumps.

The same problem exists between services: calling another service once per item in a loop. The fix is the same: a batch endpoint.

### 05.03 Connection pooling

A database **connection** is a TCP session plus server-side state.  
In PostgreSQL each connection is a separate operating-system process using several MB of memory.  
Opening one costs a TCP handshake, often TLS, authentication and process start: milliseconds.

A **connection pool** keeps a fixed set of open connections and lends them to request threads.  
In Java, HikariCP is the default in Spring Boot.

Sizing rule: the database does useful work with only about as many active queries as it has CPU cores plus disks busy.  
A starting point from the PostgreSQL wiki, also used by HikariCP:

connections = (CPU cores x 2) + effective spindle count

For an 8-core database server with SSDs, start near 20 and measure.  
More connections past that point add context switching and lock contention, so throughput falls and latency rises.

The fleet math is the trap:

| Item                               | Value |
| ---------------------------------- | ----- |
| App instances                      | 40    |
| Pool size per instance             | 20    |
| Connections the database must hold | 800   |

800 connections to PostgreSQL is too many.  
Fixes: a smaller pool per instance, or a server-side pooler in front of the database (PgBouncer in transaction mode, Amazon RDS Proxy) that multiplexes thousands of client connections onto a few dozen server connections.  
Transaction-mode pooling breaks session features (session-level prepared statements in older setups, `SET` without `LOCAL`, advisory session locks), so check your driver settings.

Pool settings that matter: maximum size, connection timeout (how long a thread waits for a connection: keep it short, around 1 to 3 seconds, so overload fails fast),  
and maximum lifetime (shorter than any idle timeout of firewalls or the database).

---

## 06. SQL tuning, read replicas, federation (C1.06)

### 06.01 SQL tuning checklist

Work in this order. Each step is cheaper than the next.

01. **Find the queries:** sort by total time (calls x mean), not only by slowest single call. Use `pg_stat_statements` or the MySQL slow-query log.
02. **Read the plan:** `EXPLAIN ANALYZE`; compare estimated vs actual rows.
03. **Fix the query:** select only needed columns; avoid functions on indexed columns in WHERE (`WHERE date(created_at) = ...` cannot use a plain index); replace `OFFSET 100000` pagination with keyset pagination (`WHERE id > :last_id ORDER BY id LIMIT 50`); batch writes.
04. **Fix the index:** add or reorder a composite index; make it covering; make it partial.
05. **Fix the statistics:** `ANALYZE`; raise the statistics target on skewed columns; extended statistics for correlated columns.
06. **Fix the schema:** denormalize the one hot read path; partition a huge table by time so old partitions drop cheaply.
07. **Fix the hardware or topology:** more memory so the working set fits, then read replicas, then caching (Part D), then sharding (C5).

### 06.02 Read replicas

A **read replica** is a copy of the database that applies the primary's changes (by shipping the WAL or a change log) and serves read-only queries.  
The **primary** is the only node that accepts writes.

```mermaid
flowchart LR
    App["App servers"] -- writes and critical reads --> P[("Primary")]
    App -- other reads --> R1[("Replica 1")]
    App -- other reads --> R2[("Replica 2")]
    P -- WAL stream, async --> R1
    P -- WAL stream, async --> R2
```

What it fixes: read throughput, and isolation of heavy reads (reports, exports) from OLTP traffic. It also gives a warm standby for failover.

What it does not fix: write throughput. Every replica applies every write.

**Replication lag** is the delay between a commit on the primary and its visibility on a replica.  
It is normally milliseconds, but seconds to minutes under load or during long queries on the replica.  
The classic bug: a user saves a profile, the next page reads from a replica and shows the old value.  
Remedies (detailed in C4.03):

| Remedy                    | How                                                                                                      |
| ------------------------- | -------------------------------------------------------------------------------------------------------- |
| Read-your-writes routing  | For N seconds after a user writes, route that user's reads to the primary                                |
| LSN / GTID wait           | Remember the log position of the write; read from a replica only once it has replayed past that position |
| Critical reads on primary | Checkout, balances and permission checks always read the primary                                         |

### 06.03 Federation (functional partitioning)

**Federation** splits one database into several by business function: users in one database, products in another, orders in a third.  
Each is smaller, each can be tuned and scaled on its own, and a problem in one does not take down the others.  
It is the database side of splitting a monolith into services.

| Gain                                | Cost                                                                     |
| ----------------------------------- | ------------------------------------------------------------------------ |
| Smaller working set per database    | No SQL joins across databases; join in the application or replicate data |
| Independent scaling and maintenance | No single-database transaction across functions; need sagas or outbox    |
| Fault isolation                     | More databases to operate, back up, and monitor                          |
| Clear data ownership per team       | Application must know which database holds what                          |

Federation is different from **sharding** (C5): federation splits by kind of data (different tables in different databases); sharding splits rows of the same table across databases by a key.

### 06.04 Scaling ladder for a relational database

| Step | Move                                        | Solves                                | Breaks or costs                                   |
| ---- | ------------------------------------------- | ------------------------------------- | ------------------------------------------------- |
| 01   | Tune queries and indexes                    | Most slowness                         | Engineering time only                             |
| 02   | Vertical scaling (bigger machine, more RAM) | CPU, memory, IOPS                     | Cost grows faster than capacity; a ceiling        |
| 03   | Server-side connection pooler               | Connection count                      | Some session features                             |
| 04   | Cache in front (Part D)                     | Hot reads                             | Invalidation, staleness                           |
| 05   | Read replicas                               | Read throughput                       | Replication lag in reads                          |
| 06   | Federation                                  | Write load split by function          | Cross-function joins and transactions             |
| 07   | Sharding (C5)                               | Write load and data size of one table | Cross-shard queries, resharding, operational load |
| 08   | Distributed SQL / NewSQL (C2.08)            | Sharding handled by the database      | Higher write latency, cost, new failure modes     |

A single well-tuned PostgreSQL or MySQL instance on current hardware handles tens of thousands of simple transactions per second and several TB of data.  
Climb the ladder only when estimation (A3) says you must.

---

## 07. Using this in a design interview

01. State the isolation you need per operation, not per system: "money transfer: serializable or row locks; product browsing: read committed from a replica".
02. When you draw a relational database, name the access patterns and the indexes that serve them, including composite column order.
03. Say how you prevent lost updates on the hot counter (atomic update, version check, or lock) before the interviewer asks.
04. Mention the connection math when the app tier has many instances.
05. When you add read replicas, immediately state the replication-lag rule for reads that follow writes.
06. Climb the scaling ladder in order, and justify each step with a number from your estimate.

---

## 08. Exercises with answers

### 08.01 Name the anomaly

A ticketing app checks `SELECT count(*) FROM seat_hold WHERE seat_id = 9`; if 0, it inserts a hold.  
Two users click at the same moment and both get the seat. The database is PostgreSQL at repeatable read.  
Which anomaly is this, why did repeatable read not stop it, and how do you fix it cheaply?

> It is a phantom that produces write skew: each transaction checked a condition over rows that did not exist yet, then inserted a new row.  
> Snapshot isolation (PostgreSQL repeatable read) only detects conflicts on rows both transactions wrote; here they wrote different new rows, so both commit.  
> Cheapest fix: a unique constraint on `seat_hold(seat_id)` (or on `(seat_id, event_id)`), so the second insert fails with a duplicate-key error that the app reports as "seat taken".  
> Alternatives: serializable isolation with retry, or `SELECT ... FOR UPDATE` on the existing `seat` row before inserting.

### 08.02 Lost update in MySQL

At MySQL repeatable read, code does `SELECT stock FROM product WHERE id = 1` (gets 10), computes 9 in Java, then `UPDATE product SET stock = 9 WHERE id = 1`.  
Two requests run concurrently.  
What is the final stock, and give two fixes.

> It can be 9 instead of 8: both read 10 from their snapshots, both write 9.  
> InnoDB's UPDATE takes a row lock, so the second update waits, but it then writes the constant 9 it computed from a stale read.  
> Fixes: (01) atomic update `UPDATE product SET stock = stock - 1 WHERE id = 1 AND stock > 0` and check rows affected; (02) `SELECT stock ... FOR UPDATE` so the second reader waits for the first commit and reads 9; (03) optimistic version column.

### 08.03 Composite index design

The hot query is `SELECT id, total FROM orders WHERE tenant_id = ? AND status = 'OPEN' ORDER BY created_at DESC LIMIT 20`.  
95% of orders are CLOSED.  
Design the index.

> In PostgreSQL: `CREATE INDEX ON orders (tenant_id, created_at DESC) INCLUDE (total) WHERE status = 'OPEN';`.  
> The partial predicate keeps the index at about 5% of rows, so it is small and stays in memory.  
> `tenant_id` first because it is the equality column; `created_at` second so the `ORDER BY ... LIMIT` reads the first 20 entries with no sort.  
> `INCLUDE (total)` makes it covering, allowing an index-only scan.  
> In MySQL (no partial indexes): `(tenant_id, status, created_at, total)`.

### 08.04 Optimistic or pessimistic

Choose a concurrency control for (a) a wiki page edited in a browser form for several minutes, and (b) decrementing stock on a product during a flash sale with 5,000 buyers per second on one row.

> (a) Optimistic: send the version (or ETag) with the form and update with `WHERE version = ?`, returning a conflict on 0 rows.  
> A lock cannot be held during human think time.  
> (b) Neither row-level approach scales well, since all 5,000 per second contend on one row.  
> Optimistic retries would storm.  
> Use an atomic conditional update (`stock = stock - 1 WHERE stock > 0`) as the minimum; for real flash-sale scale, split the stock into N bucket rows (or a Redis counter) and pick a bucket per request, so contention is divided by N.  
> C6.03 covers sharded counters.

### 08.05 Pool sizing

60 app pods each use HikariCP with the default maximum pool size of 10, against one 16-core PostgreSQL server.  
Is this fine? What would you change?

> It means up to 600 server connections, about 600 backend processes, far above the roughly 32 to 40 concurrent queries a 16-core server runs efficiently.  
> Under load, contention raises latency and memory use, and a pod scale-out can hit `max_connections`.  
> Change: put PgBouncer in transaction mode in front (for example 40 server connections) and/or cut each pod's pool to 3 to 5, with a short connection timeout so overload fails fast instead of queueing.

### 08.06 Replica read after write

After adding two async read replicas, users report "I changed my address, but checkout shows the old one".  
Explain and fix without sending all reads to the primary.

> The address write committed on the primary, and the checkout page read a replica that had not replayed it yet (replication lag).  
> Fix with read-your-writes: after a user writes, store the commit's log position (PostgreSQL LSN) or a timestamp in their session; route that user's reads to the primary, or to a replica only once it has replayed past that position, for a short window.  
> Also classify checkout as a critical read that always uses the primary.

### 08.07 Federation or sharding

An e-commerce monolith's database is at 85% CPU.  
70% of the load is the catalog (browse and search), 20% orders, 10% users. Orders and users are small.  
Which comes first: federation, sharding, or replicas?

> First read replicas, or a cache, for the catalog: its load is read-heavy and tolerates staleness, so this removes most of the 70% with no schema change.  
> Second, if write load or team ownership requires it, federation: move the catalog into its own database, accepting that catalog-order joins move into the application (the order line already snapshots name and price).  
> Sharding is not justified: no single table is too large for one machine, and sharding adds the highest cost.

---
