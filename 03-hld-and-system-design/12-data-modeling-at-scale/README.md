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

# C6. Data Modeling for Scale

> Section 03, Part C6 of `cis-theta`. Covers HLD plan items C6.01 to C6.05. Builds on [C2. NoSQL Families](c2-nosql-families.md) and [C5. Partitioning and Sharding](c5-partitioning-and-sharding.md).
>
> Goal: turn a list of access patterns into tables and keys that serve each one from a single partition, and know the standard models for feeds, counters, leaderboards, graphs, deletion and tenants.

---

## Contents

- [00. Terms used throughout](#00-terms-used-throughout)
- [01. Modeling for query patterns; single-table design (C6.01)](#01-modeling-for-query-patterns-single-table-design-c601)
  - [01.01 The method](#0101-the-method)
  - [01.02 Cassandra: one table per query](#0102-cassandra-one-table-per-query)
  - [01.03 DynamoDB single-table design](#0103-dynamodb-single-table-design)
- [02. Fan-out on write vs fan-out on read (C6.02)](#02-fan-out-on-write-vs-fan-out-on-read-c602)
  - [02.01 Fan-out on read (pull)](#0201-fan-out-on-read-pull)
  - [02.02 Fan-out on write (push)](#0202-fan-out-on-write-push)
  - [02.03 Hybrid: the standard answer](#0203-hybrid-the-standard-answer)
  - [02.04 Choosing](#0204-choosing)
- [03. Counters, leaderboards, timelines, graphs at scale (C6.03)](#03-counters-leaderboards-timelines-graphs-at-scale-c603)
  - [03.01 Counters](#0301-counters)
  - [03.02 Leaderboards](#0302-leaderboards)
  - [03.03 Timelines and activity logs](#0303-timelines-and-activity-logs)
  - [03.04 Graphs at scale](#0304-graphs-at-scale)
- [04. Soft deletes, TTLs, archival and retention (C6.04)](#04-soft-deletes-ttls-archival-and-retention-c604)
  - [04.01 Soft deletes](#0401-soft-deletes)
  - [04.02 TTLs](#0402-ttls)
  - [04.03 Archival and tiering](#0403-archival-and-tiering)
  - [04.04 Retention and erasure](#0404-retention-and-erasure)
- [05. Multi-tenancy models (C6.05)](#05-multi-tenancy-models-c605)
  - [05.01 The three models](#0501-the-three-models)
  - [05.02 Comparison](#0502-comparison)
  - [05.03 Making the shared schema safe](#0503-making-the-shared-schema-safe)
  - [05.04 The hybrid most SaaS products end with](#0504-the-hybrid-most-saas-products-end-with)
- [06. Using this in a design interview](#06-using-this-in-a-design-interview)
- [07. Exercises with answers](#07-exercises-with-answers)
  - [07.01 Access patterns to DynamoDB keys](#0701-access-patterns-to-dynamodb-keys)
  - [07.02 Feed fan-out sizing](#0702-feed-fan-out-sizing)
  - [07.03 Leaderboard rank](#0703-leaderboard-rank)
  - [07.04 Soft delete and unique email](#0704-soft-delete-and-unique-email)
  - [07.05 Retention for event data](#0705-retention-for-event-data)
  - [07.06 Tenancy model](#0706-tenancy-model)

---

## 00. Terms used throughout

| Term                 | Meaning                                                                                            |
| -------------------- | -------------------------------------------------------------------------------------------------- |
| Access pattern       | One concrete read or write: its inputs, filter, sort, result size and frequency                    |
| Query-first modeling | Designing tables from the list of access patterns, rather than from the entities                   |
| Partition key (PK)   | Attribute that picks the partition (C5)                                                            |
| Sort key (SK)        | Attribute that orders items within a partition; called clustering column in Cassandra              |
| Item collection      | All items sharing one partition key value                                                          |
| GSI                  | Global secondary index (DynamoDB): a re-keyed, asynchronously maintained copy of chosen attributes |
| Denormalization      | Storing the same fact in several places so each read is cheap (C1.04)                              |
| Fan-out              | Delivering one event to many recipients                                                            |
| Timeline (feed)      | The ordered list of posts a user sees, built from the accounts they follow                         |
| Materialized view    | A stored, precomputed query result kept up to date as the source changes                           |
| Tenant               | A customer organization whose users and data are isolated from other customers in a shared system  |

Why this part matters: C2 to C5 explain the machines; this part is the craft of fitting data onto them. Most "design X" interview rounds reduce to one or two of the models below.

---

## 01. Modeling for query patterns; single-table design (C6.01)

### 01.01 The method

Relational modeling starts from entities and normalizes; queries come later. At scale on Cassandra or DynamoDB you reverse it:

01. **List access patterns** with numbers: "get the latest 20 orders of a customer, 3,000 per second".
02. **Pick a partition key** per pattern so the result lives in one partition, and a **sort key** so it is already in the needed order.
03. **Duplicate data** into as many tables (Cassandra) or index views (DynamoDB) as there are distinct patterns. Writes become multiple; reads become one partition read.
04. **Bound every partition:** add a time bucket or a shard suffix wherever a partition can grow without limit.
05. **Decide how copies stay in sync:** batch write, transaction, or asynchronous stream, and the staleness each allows.

### 01.02 Cassandra: one table per query

Example: a hotel booking system.

| Access pattern                              | Table                        | Partition key       | Clustering                        |
| ------------------------------------------- | ---------------------------- | ------------------- | --------------------------------- |
| Q1 Hotels in a city                         | `hotels_by_city`             | `city`              | `hotel_name`                      |
| Q2 Availability of a hotel for a date range | `availability_by_hotel`      | `(hotel_id, month)` | `date, room_type`                 |
| Q3 Reservations of a guest, newest first    | `reservations_by_guest`      | `guest_id`          | `start_date DESC, reservation_id` |
| Q4 Reservations of a hotel on a date        | `reservations_by_hotel_date` | `(hotel_id, date)`  | `reservation_id`                  |

One booking writes to Q3 and Q4 tables (and updates Q2). Cassandra **logged batches** guarantee that all statements in the batch are eventually applied, but they are not isolated and cost extra coordination; use them for keeping denormalized copies in step, not for bulk loading.

### 01.03 DynamoDB single-table design

DynamoDB charges and scales per request and per partition, and has no joins. **Single-table design** stores several entity types in one table, using generic key attributes (`PK`, `SK`) whose values are prefixed by entity type. Related items share a partition key, so one `Query` returns a parent and its children together: a pre-joined result.

Example: e-commerce customers and orders.

| PK          | SK                     | Type     | Attributes      | GSI1PK          | GSI1SK      |
| ----------- | ---------------------- | -------- | --------------- | --------------- | ----------- |
| `CUST#c19`  | `PROFILE`              | Customer | name, email     | `EMAIL#a@x.com` | `CUST#c19`  |
| `CUST#c19`  | `ORDER#2026-12-13#o81` | Order    | status, total   | `ORDER#o81`     | `ORDER#o81` |
| `CUST#c19`  | `ORDER#2026-11-02#o44` | Order    | status, total   | `ORDER#o44`     | `ORDER#o44` |
| `ORDER#o81` | `ITEM#1`               | Line     | sku, qty, price | -               | -           |
| `ORDER#o81` | `ITEM#2`               | Line     | sku, qty, price | -               | -           |

| Access pattern                        | Operation                                                                   |
| ------------------------------------- | --------------------------------------------------------------------------- |
| Customer profile and recent orders    | `Query PK = CUST#c19`, `ScanIndexForward = false`, limit 11                 |
| Orders of a customer in December 2026 | `Query PK = CUST#c19 AND SK BETWEEN ORDER#2026-12-01 AND ORDER#2026-12-31~` |
| Order by order ID                     | `Query GSI1 where GSI1PK = ORDER#o81`                                       |
| Customer by email (login)             | `Query GSI1 where GSI1PK = EMAIL#a@x.com`                                   |
| Line items of an order                | `Query PK = ORDER#o81 AND begins_with(SK, ITEM#)`                           |

Techniques used above:

- **Composite sort keys:** `ORDER#<date>#<id>` gives date-range queries with `BETWEEN` and `begins_with`.
- **GSI overloading:** one GSI (`GSI1PK`, `GSI1SK`) serves several access patterns for different entity types, because each item writes whatever values its own patterns need.
- **Sparse index:** only items that have the GSI attributes appear in the GSI. Give the attribute only to "open orders", and the GSI becomes a cheap list of open orders.
- **Adjacency list:** model many-to-many relations as edge items, `PK = A`, `SK = B`, and an inverted GSI (`GSI1PK = B`, `GSI1SK = A`) to traverse both directions.

Costs and limits of single-table design:

| Cost                                                | Mitigation                                                          |
| --------------------------------------------------- | ------------------------------------------------------------------- |
| Hard to add a new access pattern later              | New GSI plus a backfill; keep the access pattern list in the repo   |
| Hard to read raw data and to run analytics          | Export to S3 (DynamoDB export) and query with Athena or a warehouse |
| GSIs are eventually consistent                      | Use base-table reads where freshness matters                        |
| One item collection with an LSI is limited to 10 GB | Avoid LSIs unless needed; bucket partition keys                     |

Single-table design is an optimisation for known, stable, high-scale access patterns. For early-stage products with changing queries, several tables, or a relational database, are often the better trade. Say this in an interview.

---

## 02. Fan-out on write vs fan-out on read (C6.02)

Problem: a social feed. User U follows F accounts; U's home timeline shows recent posts from all of them, newest first.

### 02.01 Fan-out on read (pull)

Store posts only by author. When U opens the timeline, fetch the latest posts of each followed account and merge.

- Write: one insert. Cheap.
- Read: F partition reads plus a k-way merge on every timeline load. For F = 500, that is 500 reads per load; at many loads per second it is expensive, and the tail latency of 500 parallel reads is poor (A2.02).

### 02.02 Fan-out on write (push)

When an author posts, insert the post ID into a precomputed timeline per follower (usually a capped list in Redis or a wide-column table keyed by follower).

- Read: one partition read of U's timeline. Very fast.
- Write: one insert per follower. An author with 100 million followers creates 100 million writes per post, taking minutes and huge resources, and most of those timelines belong to inactive users.

```mermaid
flowchart LR
    subgraph Push["Fan-out on write"]
        A1["Author posts"] --> Q["Fan-out workers"]
        Q --> T1["Timeline of follower 1"]
        Q --> T2["Timeline of follower 2"]
        Q --> Tn["Timeline of follower n"]
        R1["Follower reads"] --> T1
    end
    subgraph Pull["Fan-out on read"]
        R2["Follower reads"] --> P1["Posts of followee 1"]
        R2 --> P2["Posts of followee 2"]
        R2 --> Pn["Posts of followee n"]
    end
```

### 02.03 Hybrid: the standard answer

| Author type                                                                  | Strategy                                                   |
| ---------------------------------------------------------------------------- | ---------------------------------------------------------- |
| Normal accounts (followers below a threshold, for example 10,000 to 100,000) | Fan-out on write into followers' timelines                 |
| Celebrities (above the threshold)                                            | No fan-out; their posts are pulled and merged at read time |
| Inactive followers (not seen for N days)                                     | Skip during fan-out; rebuild their timeline on next login  |

At read: take U's precomputed timeline, merge in the latest posts of the few celebrities U follows, rank, return. Twitter's published architecture used this shape.

Details that make it work:

01. Store **post IDs**, not post bodies, in timelines. Bodies are fetched in one batch and cached; edits and deletes then apply everywhere.
02. **Cap** each timeline (for example 800 entries). Older history falls back to fan-out on read.
03. Fan-out runs **asynchronously** through a queue; a new post appears in followers' feeds within seconds.
04. **Deletes and unfollows:** filter at read time (check the post still exists and the follow still holds) rather than chasing every copy.

### 02.04 Choosing

| Factor                        | Favours push               | Favours pull                 |
| ----------------------------- | -------------------------- | ---------------------------- |
| Read to write ratio           | High (feeds: often 100:1+) | Low                          |
| Follower count distribution   | Bounded                    | Heavy-tailed celebrities     |
| Feed freshness needed at read | Seconds of delay fine      | Must be exactly current      |
| Ranking                       | Simple, chronological      | Complex, per-request ranking |

The same choice appears beyond feeds: notification inboxes, activity streams, "new items in followed categories", and chat group delivery.

---

## 03. Counters, leaderboards, timelines, graphs at scale (C6.03)

### 03.01 Counters

| Need                                  | Model                                                                                                                                  |
| ------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------- |
| Exact, moderate rate                  | Atomic increment on one row (`UPDATE ... SET n = n + 1`), Redis `INCR`, DynamoDB `ADD`                                                 |
| Exact, very high rate on one key      | **Sharded counter:** k sub-counters, random sub-key per increment, sum on read (C5.03 salting)                                         |
| High rate, small delay acceptable     | Buffer increments in memory or a stream; flush aggregated deltas every second                                                          |
| Distinct counts (unique visitors)     | **HyperLogLog:** fixed memory per counter (Redis: 12 KB for 0.81% standard error) at any cardinality; mergeable across shards and days |
| Frequency of many keys (top items)    | **Count-min sketch** plus a heap for the top-k                                                                                         |
| Counts shown to users ("12.4K likes") | Approximate and cached; reconcile periodically from the source of truth                                                                |

Key point: exactness is a requirement to question. A view count off by 0.1% is fine; an account balance is not a counter but a ledger.

Cassandra has a native counter type, but counter updates are not idempotent: a timed-out increment cannot be safely retried, so counts can drift. For exactness, record events with unique IDs and aggregate.

### 03.02 Leaderboards

Redis **sorted sets** (members with a score, kept sorted; skip list plus hash) are the standard model:

```text
ZADD   lb:game42:2026-12 1500 player:9     # set score
ZINCRBY lb:game42:2026-12 25 player:9      # add points
ZREVRANGE lb:game42:2026-12 0 9 WITHSCORES # top 10
ZREVRANK lb:game42:2026-12 player:9        # my rank (0-based)
ZREVRANGE lb:game42:2026-12 140 160        # players around rank 150
```

Each operation is O(log n). One sorted set handles tens of millions of members on one node.

Scaling beyond one node:

| Approach                     | How                                                                                                | Trade-off                                                               |
| ---------------------------- | -------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------- |
| Partition by scope           | One leaderboard per game, region, season or friend group                                           | Natural; most products need this                                        |
| Shard by player, merge top-k | Each shard holds a sorted set of its players; global top 10 = merge of every shard's top 10        | Top-k exact; a single player's global rank needs counts from all shards |
| Score-bucket histogram       | Keep counts of players per score bucket; rank = players in higher buckets + rank within own bucket | Approximate rank for huge populations, cheap                            |
| Periodic batch               | Recompute exact ranks every few minutes in a batch job                                             | Stale ranks; exact                                                      |

Persist scores in a durable store; Redis is the serving index rebuilt from it.

Ties: encode a tie-breaker into the score (for example `score x 10^10 + (MAX_TS - achieved_at)` so earlier achievers rank higher), since Redis orders equal scores by member name.

### 03.03 Timelines and activity logs

Model: partition by owner, cluster by time descending, bucket by time.

| Store       | Shape                                                              |
| ----------- | ------------------------------------------------------------------ |
| Cassandra   | `PRIMARY KEY ((user_id, month), created_at DESC, event_id)`        |
| DynamoDB    | `PK = USER#u`, `SK = EVT#<iso-time>#<id>`                          |
| Redis cache | Capped list or sorted set of IDs per user: `LPUSH` + `LTRIM 0 799` |

Pagination uses a **cursor** (the last seen sort key), never an offset: "items with `created_at < cursor`, limit 20" reads one contiguous slice.

IDs: time-ordered unique IDs (Snowflake-style, ULID, UUIDv7) make "sort by time" and "unique" one column. The [unique ID generator playbook](../../05-interview-playbooks/unique-id-generator/README.md) covers them.

### 03.04 Graphs at scale

Social graphs (follows, friends) are too large for one graph database but have a simple dominant access pattern: "list the edges of one node". The standard model is **adjacency lists sharded by source node**, in a key-value or wide-column store:

| Table         | Partition key | Sort key                       | Serves                        |
| ------------- | ------------- | ------------------------------ | ----------------------------- |
| `following`   | `follower_id` | `created_at DESC, followee_id` | "Whom does U follow?"         |
| `followers`   | `followee_id` | `created_at DESC, follower_id` | "Who follows U?" (fan-out)    |
| `edge_counts` | `user_id`     | -                              | Follower and following counts |

Each follow writes both directions (asynchronously reconciled), plus counters. Celebrity follower lists get bucketed partition keys.

Meta's **TAO** generalises this: **objects** (nodes with a type and data) and **associations** (typed, directed, time-ordered edges), sharded by the source object ID, cached heavily in front of MySQL. Queries are limited to "edges of type T from object X, newest first, with counts", which covers almost all product queries.

Multi-hop queries (friends of friends) at this scale are precomputed offline (batch jobs produce "people you may know" candidates) or run on a specialised graph engine over a subset, not computed live on the sharded store.

---

## 04. Soft deletes, TTLs, archival and retention (C6.04)

### 04.01 Soft deletes

A **soft delete** marks a row deleted (`deleted_at TIMESTAMP NULL`) instead of removing it. A **hard delete** removes it.

| Reason to soft delete                                | Cost                                                                        |
| ---------------------------------------------------- | --------------------------------------------------------------------------- |
| Undo / trash bin                                     | Every query must filter `deleted_at IS NULL`; one missed filter leaks data  |
| Keep references valid (orders pointing to a product) | Unique constraints break: a deleted `email` blocks re-registration          |
| Audit trail                                          | Tables and indexes keep growing with dead rows                              |
| Sync to other systems (they need to see the delete)  | Conflicts with legal erasure requests (personal data must actually be gone) |

Making it safe:

01. Unique constraints as partial indexes: `CREATE UNIQUE INDEX ON users(email) WHERE deleted_at IS NULL`.
02. Enforce the filter centrally: a view, row-level security, or ORM-level filter (Hibernate `@SQLRestriction("deleted_at IS NULL")`), not in each query.
03. Purge job: hard delete or archive soft-deleted rows after the undo window.
04. Prefer a status column for business states ("cancelled", "closed"): those are not deletes.
05. Alternative: move deleted rows to an archive table in the same transaction, keeping the live table clean.

### 04.02 TTLs

A **time to live (TTL)** makes data expire automatically after a period.

| Store          | TTL mechanism                                          | Behaviour to know                                                                                                                    |
| -------------- | ------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------ |
| Redis          | `EXPIRE` / `SET ... EX`                                | Lazy expiry on access plus active sampling; expired keys vanish promptly                                                             |
| DynamoDB       | A numeric epoch attribute named as the TTL field       | Deleted by a background process, typically within a few days; filter expired items in reads; deletes appear in Streams for archiving |
| Cassandra      | `USING TTL` per write, or table `default_time_to_live` | Expired cells become tombstones; use time-window compaction (C3.02)                                                                  |
| MongoDB        | TTL index on a date field                              | Background monitor runs every 60 seconds                                                                                             |
| Object storage | Lifecycle expiration rules                             | Applied asynchronously, usually within a day                                                                                         |
| PostgreSQL     | None built in                                          | Partition by time and drop old partitions (fast, no vacuum load), or a scheduled delete job in small batches                         |

Rule: TTL removal is not a security control. If data must be unreadable at a deadline, filter by expiry in reads as well.

### 04.03 Archival and tiering

Data cools with age. A **tiered storage** plan moves it to cheaper storage as access drops:

```mermaid
flowchart LR
    H["Hot: primary DB, last 90 days"] -->|"nightly job / partition detach"| W["Warm: Parquet in S3, queried by warehouse, 2 years"]
    W -->|"lifecycle rule"| C["Cold: Glacier Deep Archive, 7 years"]
    C -->|"retention end"| X["Deleted"]
```

Design points:

01. **Partition by time** in the primary database, so archival is "copy partition, verify, drop partition" instead of millions of row deletes.
02. Archive in an open, columnar format (Parquet) with the schema version, so data stays readable after the application changes.
03. Keep the read path explicit: the product either says "orders older than 2 years are in your downloadable history" or queries the warehouse; do not silently query cold storage on the request path.
04. Test restores: an archive never restored is a hope, not a backup.

### 04.04 Retention and erasure

| Requirement                                         | Design                                                                                                                                        |
| --------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------- |
| Keep financial records 7 to 10 years                | Immutable ledger tables; archive tiers; object lock (WORM: write once, read many) for compliance                                              |
| Right to erasure (GDPR article 17 and similar laws) | Know every copy: primary, replicas, caches, search indexes, warehouse, backups, logs. Keep a data inventory                                   |
| Erasure across backups                              | **Crypto-shredding:** encrypt each user's personal data with a per-user key; delete the key to make all copies, including backups, unreadable |
| Legal hold                                          | A flag that suspends deletion and TTL for specified records                                                                                   |
| Minimise                                            | Do not store what you do not need; pseudonymise analytics data (replace identity with a token)                                                |

Conflict to name in interviews: retention rules ("keep invoices 10 years") and erasure rules ("delete personal data on request") apply to the same records. The usual answer is to separate personal data from the financial record, keep the record with a pseudonymous reference, and erase or crypto-shred the personal part.

---

## 05. Multi-tenancy models (C6.05)

### 05.01 The three models

**Multi-tenancy** means one deployment of a system serves many tenants while keeping their data isolated.

| Model               | How                                                                        | Also called  |
| ------------------- | -------------------------------------------------------------------------- | ------------ |
| Shared schema       | All tenants in the same tables; every row has `tenant_id`                  | Pool model   |
| Schema per tenant   | One database server; each tenant gets its own schema (namespace of tables) | Bridge model |
| Database per tenant | Each tenant gets its own database (and possibly its own server or account) | Silo model   |

```mermaid
flowchart TD
    subgraph Shared["Shared schema"]
        T["orders: tenant_id, id, ..."]
    end
    subgraph SchemaPer["Schema per tenant"]
        S1["tenant_a.orders"]
        S2["tenant_b.orders"]
    end
    subgraph DbPer["Database per tenant"]
        D1[("db_tenant_a")]
        D2[("db_tenant_b")]
    end
```

### 05.02 Comparison

| Property                     | Shared schema                                           | Schema per tenant                                                | Database per tenant                                     |
| ---------------------------- | ------------------------------------------------------- | ---------------------------------------------------------------- | ------------------------------------------------------- |
| Isolation                    | Logical only: one missing `WHERE tenant_id` leaks data  | Namespace-level                                                  | Strong: separate storage, credentials, possibly network |
| Noisy neighbour risk         | High: one tenant's heavy query hurts all                | High (shared server)                                             | Low                                                     |
| Cost per tenant              | Lowest                                                  | Low to medium                                                    | Highest                                                 |
| Number of tenants it handles | Millions                                                | Hundreds to low thousands (catalog bloat, migrations per schema) | Tens to thousands (with automation)                     |
| Schema migrations            | Once                                                    | Once per tenant schema                                           | Once per database; needs orchestration                  |
| Per-tenant backup / restore  | Hard (extract rows)                                     | Possible (dump one schema)                                       | Easy                                                    |
| Per-tenant customisation     | Hard                                                    | Possible                                                         | Easy                                                    |
| Cross-tenant analytics       | Easy                                                    | Union across schemas                                             | Needs a pipeline into a warehouse                       |
| Data residency per tenant    | Requires partitioning by region                         | Server per region                                                | Natural                                                 |
| Sharding                     | By `tenant_id` (C5), with a directory for large tenants | Move schemas between servers                                     | Move databases                                          |

### 05.03 Making the shared schema safe

01. `tenant_id` is the leading column of every primary key and index (`PRIMARY KEY (tenant_id, id)`), so every query is a tenant-prefixed index scan and the table can later be sharded by it.
02. Enforce isolation in the database, not only in code: PostgreSQL **row-level security (RLS)** with a policy `USING (tenant_id = current_setting('app.tenant_id')::uuid)`, set per transaction from the authenticated request.
03. Per-tenant quotas and rate limits in the API, and statement timeouts, to contain noisy neighbours.
04. Tests that run every query as tenant A and assert no tenant B rows are returned.

### 05.04 The hybrid most SaaS products end with

- Small and free tenants: shared schema, sharded by `tenant_id`.
- Large or regulated tenants (enterprise, healthcare, government): silo, a dedicated database or cell, priced accordingly.
- A **tenant directory** (C5.01) maps each tenant to its location; the routing layer reads it on every request, so a tenant can move from pool to silo without code changes.

This is also called **cell-based architecture** when whole stacks (app plus database) are replicated per group of tenants, limiting the blast radius of any failure to one cell.

---

## 06. Using this in a design interview

01. Write the access pattern list first, with rates, then derive keys. Interviewers reward this order.
02. For feeds and notifications, state push vs pull and the celebrity threshold for the hybrid.
03. For counters and rankings, question exactness, then pick atomic, sharded, buffered or probabilistic.
04. Give every growing dataset a retention rule, a TTL or partition-drop mechanism, and an archive tier.
05. For SaaS, name the tenancy model per tier of customer and how isolation is enforced in the database.
06. Mention deletion and erasure across caches, indexes and backups when personal data is involved.

---

## 07. Exercises with answers

### 07.01 Access patterns to DynamoDB keys

**Question:** A support-ticket system: (a) get a ticket with its comments, (b) list a customer's open tickets newest first, (c) list tickets assigned to an agent by priority, (d) look up a ticket by its public number. Design PK, SK and GSIs in one table.

**Answer:**

| Item    | PK          | SK                          | GSI1PK         | GSI1SK         | GSI2PK     | GSI2SK            |
| ------- | ----------- | --------------------------- | -------------- | -------------- | ---------- | ----------------- |
| Ticket  | `TICKET#t7` | `META`                      | `CUST#c3#OPEN` | `<created_at>` | `AGENT#a5` | `P1#<created_at>` |
| Comment | `TICKET#t7` | `COMMENT#<created_at>#<id>` | -              | -              | -          | -                 |
| Number  | `NUM#48213` | `TICKET#t7`                 | -              | -              | -          | -                 |

(a) `Query PK = TICKET#t7` returns the ticket and its comments in order. (b) `Query GSI1 PK = CUST#c3#OPEN`, descending; when a ticket closes, change GSI1PK to `CUST#c3#CLOSED` (or remove it to make the index sparse). (c) `Query GSI2 PK = AGENT#a5`, ascending, so P1 sorts before P2. (d) Read `NUM#48213` to get the ticket ID; or put the number in the ticket's own key if numbers are the primary identifier.

### 07.02 Feed fan-out sizing

**Question:** 200 million daily users, average 300 followees, 20 million posts per day, follower counts heavy-tailed (some accounts have 50 million followers). Average followers per post author is 400. Estimate pure fan-out-on-write cost and propose a design.

**Answer:** Pure push: 20 million posts x 400 average followers = 8 billion timeline inserts per day, about 93,000 per second on average and several times that at peak. The heavy tail makes it worse: one 50-million-follower post alone needs 50 million writes. Design: hybrid. Push for authors under about 10,000 followers (most posts), skip inactive followers (cutting writes perhaps in half), cap timelines at about 800 IDs in Redis. Celebrity posts are pulled at read time: each timeline read merges U's cached timeline with the latest posts of the (few) celebrities U follows, which are hot and cached.

### 07.03 Leaderboard rank

**Question:** A mobile game with 300 million players wants (a) global top 100 updated in real time, and (b) "your global rank" for every player. Design it.

**Answer:** (a) Shard players by ID across, say, 32 Redis sorted sets; each holds about 10 million members. Global top 100 = take the top 100 of each shard (32 x 100) and merge; cache the result for a second. (b) An exact rank for a mid-table player needs `ZCOUNT score..+inf` on all 32 shards and a sum, which is 32 O(log n) calls: acceptable on demand but not for millions of requests per second. Offer exact rank for the top 10,000 (from the merged set) and an approximate rank elsewhere via a score histogram (players per score bucket, maintained on each score change), shown as "top 3%". Scores are persisted in a durable database and the sorted sets are rebuilt from it.

### 07.04 Soft delete and unique email

**Question:** Users soft-delete accounts with `deleted_at`. A deleted user's email cannot be reused because of `UNIQUE(email)`, and the user then files a GDPR erasure request. Fix both.

**Answer:** Replace the constraint with a partial unique index `UNIQUE (email) WHERE deleted_at IS NULL`, so emails of deleted accounts no longer block sign-up. For erasure: after the undo window, or on request, hard-delete or overwrite the personal fields (email, name, phone) with null or a pseudonymous token, keeping the row ID so orders and invoices still reference it. Propagate the erasure to search indexes, caches and the warehouse via CDC, and handle backups by crypto-shredding the user's key or by documented expiry of backup retention.

### 07.05 Retention for event data

**Question:** An app writes 5 billion events per day into PostgreSQL. Events are queried for 30 days, kept 1 year for audits. Nightly `DELETE WHERE created_at < now() - interval '30 days'` runs for hours and the table bloats. Redesign.

**Answer:** Declare the table partitioned by day (`PARTITION BY RANGE (created_at)`). Each night: export the partition now 31 days old to Parquet in object storage (Standard-IA for the audit year, then delete via a lifecycle rule), verify row counts, then `DETACH` and `DROP` the partition. Dropping a partition is a metadata operation: no row deletes, no dead tuples, no vacuum load. Audit queries run on the Parquet files through a query engine. Also question whether 5 billion events per day belong in PostgreSQL at all: an append-only analytics store may fit better.

### 07.06 Tenancy model

**Question:** A B2B HR platform has 20,000 small companies (under 50 employees) and 40 enterprises (up to 200,000 employees), some requiring data in the EU only and customer-managed encryption keys. Choose a tenancy model.

**Answer:** Hybrid. Small companies: shared schema with `tenant_id` leading every key, PostgreSQL row-level security, sharded by `tenant_id` and placed per region (EU tenants on EU shards). Enterprises: database per tenant (silo) in their required region, with customer-managed keys at the database or volume level, and their own maintenance windows and backups. A tenant directory maps each tenant to its shard or silo, so a growing small company can be promoted to a silo by moving its rows. Analytics across tenants flows through CDC into a warehouse, respecting regional boundaries.
