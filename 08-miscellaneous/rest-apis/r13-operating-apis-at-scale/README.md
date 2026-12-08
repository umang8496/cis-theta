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

# R13. Operating APIs at Scale

## Contents

| #      | Sub-topic                                                                                                                       |
| ------ | ------------------------------------------------------------------------------------------------------------------------------- |
| R13.1  | [What goes wrong at scale](#r131-what-goes-wrong-at-scale)                                                                      |
| R13.2  | [Rate limiting algorithms](#r132-rate-limiting-algorithms)                                                                      |
| R13.3  | [Distributed rate limits and quotas](#r133-distributed-rate-limits-and-quotas)                                                  |
| R13.4  | [Telling clients about limits: `429`, `Retry-After`, `RateLimit`](#r134-telling-clients-about-limits-429-retry-after-ratelimit) |
| R13.5  | [Overload protection and isolation](#r135-overload-protection-and-isolation)                                                    |
| R13.6  | [API gateways](#r136-api-gateways)                                                                                              |
| R13.7  | [Backend for frontend (BFF)](#r137-backend-for-frontend-bff)                                                                    |
| R13.8  | [Observability: IDs, traces, logs, RED metrics, SLOs](#r138-observability-ids-traces-logs-red-metrics-slos)                     |
| R13.9  | [Client resilience: timeouts, breakers, bulkheads, hedging](#r139-client-resilience-timeouts-breakers-bulkheads-hedging)        |
| R13.10 | [Code: Spring Boot and Actix Web](#r1310-code-spring-boot-and-actix-web)                                                        |
| R13.11 | [Story: a runaway partner and a slow dependency](#r1311-story-a-runaway-partner-and-a-slow-dependency)                          |
| -      | [Exercises](#exercises) and [Solutions](#solutions)                                                                             |
| -      | [Takeaways](#takeaways)                                                                                                         |

## R13.1 What goes wrong at scale

At scale an API fails less from bugs than from load and dependencies: one client sends too much, one dependency gets slow, retries multiply traffic, and a shared pool of threads or connections fills up so that every endpoint fails together.  
The defences fall into four groups: **admission** (rate limits, load shedding), **isolation** (quotas, bulkheads, cells), **resilience** (timeouts, circuit breakers, fallbacks) and **visibility** (traces, logs, metrics, SLOs).

### Little's Law explains most outages

```text
in-flight requests  =  arrival rate  ×  time in system
L = λ × W
```

A service with 200 worker threads and 50 ms latency can serve 200 / 0.05 = **4,000 requests per second**.  
If a dependency slows the same calls to 2 s, capacity drops to 200 / 2 = **100 requests per second**.  
Arrival rate does not drop, so queues grow, latency grows further, clients time out and retry (R8.4), and the service fails for every route that shares the pool.  
Slowness is more dangerous than errors, because errors return quickly and slowness holds resources.

### Failure modes and their controls

| Failure mode                 | What happens                                          | Primary controls                                               |
| ---------------------------- | ----------------------------------------------------- | -------------------------------------------------------------- |
| One client floods the API    | Others are starved                                    | Per-client rate limits and quotas (R13.2 to R13.4)             |
| Traffic spike above capacity | Queues grow, latency explodes, everyone fails         | Load shedding, concurrency limits, autoscaling (R13.5)         |
| Slow dependency              | Threads and connections held, pool exhaustion spreads | Timeouts, bulkheads, circuit breakers (R13.9)                  |
| Retry storm                  | Load multiplies during recovery                       | Retry at one layer, budgets, jitter, `Retry-After` (R8.4)      |
| Noisy tenant                 | One tenant's heavy queries slow all tenants           | Per-tenant quotas, isolation, cells (R13.5)                    |
| Unknown cause                | Hours to locate the faulty hop                        | Request IDs, distributed traces, RED metrics per route (R13.8) |

```mermaid
flowchart LR
    C["Clients"] --> E["Edge: TLS, WAF, coarse IP limits"]
    E --> G["Gateway: auth, per-key rate limits and quotas"]
    G --> S["Service: concurrency limit, load shedding, deadline check"]
    S --> B["Bulkheads, timeouts, circuit breakers"]
    B --> D["Dependencies"]
    S -. "traces, logs, metrics" .-> O["Observability"]
```

## R13.2 Rate limiting algorithms

A rate limiter decides, per key, whether a request fits within an allowed rate.  
Fixed windows are simple but allow double bursts at window edges; sliding windows smooth that;  
the **token bucket** (or its equivalent, GCRA) allows a controlled burst and then a steady rate, which matches how real clients behave and is the usual default.  
Rate limits cap requests over time; concurrency limits cap requests in flight, and both are needed.

### The algorithms

| Algorithm              | How it works                                                               | Burst behaviour                      | State per key         | Notes                                                             |
| ---------------------- | -------------------------------------------------------------------------- | ------------------------------------ | --------------------- | ----------------------------------------------------------------- |
| Fixed window           | Count requests in the current minute; reset at the boundary                | Up to 2× the limit across a boundary | 1 counter             | Simplest; `INCR` + `EXPIRE` in Redis                              |
| Sliding log            | Store each request timestamp; count those in the last window               | Exact                                | One entry per request | Accurate, memory-heavy                                            |
| Sliding window counter | `current + previous × (1 − elapsed/window)`                                | Approximate smoothing                | 2 counters            | Good accuracy for little state                                    |
| Token bucket           | Bucket of capacity *B* refills at *r* tokens/s; each request takes a token | Bursts up to *B*, then steady *r*    | Tokens + timestamp    | Common default (AWS API Gateway, Stripe-style limits)             |
| Leaky bucket (queue)   | Requests queue and drain at a fixed rate                                   | Smooths output; adds latency         | Queue                 | Traffic shaping, not usually for APIs                             |
| GCRA                   | Track a "theoretical arrival time"; reject if it is too far ahead          | Same as token bucket                 | 1 timestamp           | Token bucket in one number; used by `governor` (Rust), redis-cell |
| Concurrency limit      | At most *N* requests in flight per key or per service                      | n/a                                  | 1 counter             | Protects against slow requests that rates miss                    |
| Adaptive concurrency   | Adjust *N* from observed latency (gradient, Vegas-style)                   | n/a                                  | Small                 | Netflix concurrency-limits, Envoy adaptive concurrency            |

### Token bucket in one picture

```text
capacity B = 20, refill r = 5 tokens/s

t = 0      bucket 20  → a burst of 20 requests passes, the 21st gets 429
t = 1 s    bucket 5   → 5 more pass
steady     5 requests/s pass indefinitely
```

Choose *r* from the sustained rate a client legitimately needs and *B* from its natural burst (a page load that fires 15 calls, a batch job's start).

### Rate vs concurrency

A client within 10 requests per second can still hold 300 connections if each request takes 30 s (a slow export, a large upload).  
Pair per-key rate limits with per-key and per-service **concurrency** limits for expensive routes.

## R13.3 Distributed rate limits and quotas

Limits must hold across all instances, so their state lives in a shared store (usually Redis, updated atomically with a script) or is approximated by local limiters with a share of the global budget.  
Key limits by the identity that should be constrained, weight expensive operations, decide in advance whether the limiter fails open or closed, and keep **quotas** (business allowances, often billed) separate from **rate limits** (protection).

### Where limits apply

| Layer             | Keyed by                                | Protects against                                |
| ----------------- | --------------------------------------- | ----------------------------------------------- |
| Edge / CDN / WAF  | IP, ASN, bot score                      | Volumetric abuse, scraping, credential stuffing |
| Gateway           | API key, client ID, user, tenant, route | One client starving others; plan limits         |
| Service           | Tenant, operation cost, in-flight count | Expensive operations, noisy tenants             |
| Dependency client | Per downstream                          | Exceeding a partner's own limits                |

### Keys and weights

- **Authenticated traffic**: key by client ID or tenant, not IP (many users share NAT and mobile carrier IPs; one attacker uses many IPs).

- **Unauthenticated traffic** (login, sign-up, password reset): key by IP **and** by target account, so neither a botnet against one account nor one IP against many accounts gets through.

- **Cost weights**: a search costs 1 token, a report export 50, a bulk create 1 per item. Limits then track load, not request count.

- **Per-route limits** on top of per-client limits for routes that are expensive or abusable (R10.9, API6).

### Implementation options

| Option                                                      | Accuracy                                     | Latency added                      | Failure behaviour                         |
| ----------------------------------------------------------- | -------------------------------------------- | ---------------------------------- | ----------------------------------------- |
| Redis, atomic Lua script per request                        | Exact                                        | One round trip (~0.5 ms in-region) | Redis down: fail open or closed by policy |
| Local limiter per instance with limit / N                   | Approximate (uneven load balancing skews it) | None                               | Independent per instance                  |
| Local limiter, periodically synced                          | Approximate                                  | None on the hot path               | Tolerates store outages                   |
| Gateway-native (Envoy global rate limit service, Kong, AWS) | Varies                                       | Varies                             | Configured per product                    |

Use the store's clock (Redis `TIME` inside the script), not each instance's clock, for the same reason as R8.5.

**Fail open or closed?**  
Fail open (allow) for general traffic, so a limiter outage does not become an API outage; fail closed for abuse-sensitive routes (login, SMS sending, payouts), where a short outage is cheaper than unlimited abuse. Alert either way.

### Quotas are a product feature

| Aspect     | Rate limit                   | Quota                                                                            |
| ---------- | ---------------------------- | -------------------------------------------------------------------------------- |
| Purpose    | Protect the system           | Enforce a plan or contract                                                       |
| Window     | Seconds to minutes           | Day, month, billing period                                                       |
| Exceeded   | `429` with `Retry-After`     | `429` or `403` with a problem type such as `quota-exceeded`, and an upgrade path |
| Storage    | Fast, approximate acceptable | Durable, exact, auditable (often billed)                                         |
| Visibility | Headers per response         | Dashboard, usage API, alerts at 80% and 100%                                     |

## R13.4 Telling clients about limits: `429`, `Retry-After`, `RateLimit`

A client over its limit gets `429 Too Many Requests` with `Retry-After` and a problem body (R7).  
Clients should be able to see their remaining budget before hitting the wall: the IETF `RateLimit-Policy` and `RateLimit` headers do that in a standard way; the older `X-RateLimit-*` trio is still common.  
Overload of the whole service is `503`, not `429`: the client did nothing wrong.

```text
HTTP/1.1 429 Too Many Requests
Content-Type: application/problem+json
Retry-After: 12
RateLimit-Policy: "per-minute";q=1000;w=60
RateLimit: "per-minute";r=0;t=12

{
  "type": "https://api.acme.com/problems/rate-limited",
  "title": "Rate limit exceeded",
  "status": 429,
  "detail": "This API key may make 1000 requests per minute.",
  "retryAfterSeconds": 12
}
```

| Header                                      | Meaning                                                                                                   |
| ------------------------------------------- | --------------------------------------------------------------------------------------------------------- |
| `Retry-After`                               | Seconds (or an HTTP-date) to wait before retrying; standard and widely honoured                           |
| `RateLimit-Policy` (IETF draft)             | Structured Field list of policies: `q` quota units, `w` window in seconds                                 |
| `RateLimit` (IETF draft)                    | Current state per policy: `r` remaining units, `t` seconds until the quota resets                         |
| `X-RateLimit-Limit`, `-Remaining`, `-Reset` | Legacy, unstandardised. `Reset` is epoch seconds at GitHub and seconds-from-now elsewhere: document which |

Rules:

- Send `RateLimit` on **successful** responses too, so well-behaved clients slow down before they are rejected.
- List the headers in `Access-Control-Expose-Headers` for browser clients (R4.6).
- The draft's header syntax has changed between revisions; pin the revision you implement in your documentation.
- Never reveal limits that help attackers tune abuse (login attempt counters per account); there, return a generic `429` with `Retry-After` only.

### `429` vs `503`

| Situation                                   | Status       | Who should change behaviour                 |
| ------------------------------------------- | ------------ | ------------------------------------------- |
| This client exceeded its own limit or quota | `429`        | The client                                  |
| The service is overloaded or shedding load  | `503`        | Nobody; retry later with `Retry-After`      |
| A dependency is down and no fallback exists | `503`        | Nobody                                      |
| A downstream API rate-limited **you**       | `503` (R7.6) | Not the caller: it is within its own limits |

## R13.5 Overload protection and isolation

When demand exceeds capacity, reject the excess quickly and cheaply instead of queueing it: a fast `503` is better than a slow timeout for everyone.  
Bound every queue, drop work whose caller has already given up, protect critical traffic over optional traffic, and isolate tenants and dependencies so one bad actor cannot consume shared capacity.

### Techniques

| Technique                         | How                                                                                                                                                            |
| --------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Concurrency limit at the entrance | Cap in-flight requests per instance; reject above it with `503` and `Retry-After`                                                                              |
| Bounded queues with timeouts      | A request that waited longer than the client's timeout is dropped before work starts                                                                           |
| Deadline propagation              | Pass the remaining budget downstream (`grpc-timeout`, or a header such as `Request-Deadline`); skip work that cannot finish in time                            |
| Priority shedding                 | Classify traffic (checkout > browse > recommendations > analytics); shed the lowest first                                                                      |
| Adaptive LIFO under overload      | Serve newest requests first when queues build, so some users get fast answers (used at Facebook with CoDel-style queue timeouts)                               |
| Bulkheads                         | Separate thread pools or semaphores per dependency or route class                                                                                              |
| Per-tenant isolation              | Quotas, separate pools, or separate cells for the largest tenants                                                                                              |
| Cells and shuffle sharding        | Partition customers across independent stacks; with shuffle sharding each customer maps to a random subset of nodes, so one poison customer affects few others |
| Graceful degradation              | Turn off expensive features (recommendations, live counts) behind flags under load                                                                             |

### Health checks that do not cascade

| Probe     | Answers                                    | Must not depend on                                                                                                                      |
| --------- | ------------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------- |
| Liveness  | "Is this process stuck? Restart it if so." | Dependencies: a slow database would restart every pod                                                                                   |
| Readiness | "Should traffic come here now?"            | Shared dependencies: if the database is down, every pod goes unready and the API returns nothing, not even cached or degraded responses |
| Startup   | "Has initialisation finished?"             | n/a                                                                                                                                     |

Graceful shutdown: on `SIGTERM`, fail readiness, stop accepting new connections, finish in-flight requests within a deadline, then exit.  
Without it, every deploy produces a burst of `502`s.

## R13.6 API gateways

A gateway is the managed front door for north-south traffic: routing, TLS, authentication, rate limits, request limits, observability and canary routing in one place.  
It should own cross-cutting policy and nothing else.  
Business logic in a gateway recreates the enterprise service bus: a central bottleneck owned by a team that is not responsible for the services behind it.

### Responsibilities

| Belongs in the gateway                                  | Belongs in services                                   |
| ------------------------------------------------------- | ----------------------------------------------------- |
| TLS termination, HTTP/2 and HTTP/3                      | Business validation                                   |
| Routing, path rewriting, canary and blue-green splits   | Object-level authorization (R10.5)                    |
| Token validation, API key verification, coarse scopes   | Domain rules, workflows                               |
| Rate limits, quotas, request size limits                | Aggregation for one client experience (that is a BFF) |
| Request ID injection, trace start, access logs          | Data transformation tied to the domain                |
| CORS, response compression, caching of public responses | Retries with domain knowledge                         |
| Developer portal, key issuance, usage analytics         |                                                       |

### Gateway, load balancer, service mesh

| Component     | Traffic            | Main concern                                        | Examples                                                                       |
| ------------- | ------------------ | --------------------------------------------------- | ------------------------------------------------------------------------------ |
| Load balancer | North-south, L4/L7 | Distribute connections, health-check targets        | AWS ALB/NLB, GCP LB, HAProxy                                                   |
| API gateway   | North-south, L7    | API policy: identity, limits, products, keys        | Kong, Apigee, AWS API Gateway, Azure APIM, Envoy Gateway, Spring Cloud Gateway |
| Service mesh  | East-west          | mTLS, retries, timeouts, telemetry between services | Istio, Linkerd, Consul                                                         |

On Kubernetes, the **Gateway API** (`Gateway`, `HTTPRoute` resources) is the standard way to configure ingress gateways across implementations.

### Gateway anti-patterns

- **Logic creep**: transformations and orchestration that encode business rules.

- **Single shared gateway for every team** without self-service configuration: the gateway team becomes the release bottleneck.

- **Trusting the gateway alone**: services still validate tokens and authorise objects (R10.1).

- **Unbounded retries in the gateway**: the gateway is a layer in the retry multiplication (R8.4).

## R13.7 Backend for frontend (BFF)

A BFF is a backend built for one client experience (web, iOS and Android, partner portal), owned by the team that owns that client.  
It aggregates calls to general-purpose services, shapes responses for its screens, and holds browser tokens server-side (R10.3).  
It keeps client-specific needs out of the core services, at the cost of one more service per experience.

```mermaid
flowchart TD
    W["Web app"] --> BW["Web BFF"]
    M["Mobile apps"] --> BM["Mobile BFF"]
    P["Partner systems"] --> G["Public API gateway"]
    BW --> O["Orders service"]
    BW --> U["Users service"]
    BM --> O
    BM --> U
    BM --> R["Recommendations service"]
    G --> O
```

| Concern            | General-purpose API        | BFF                                                      |
| ------------------ | -------------------------- | -------------------------------------------------------- |
| Shape of responses | Resource-oriented, generic | Screen-oriented: one call per screen                     |
| Change cadence     | Slow, versioned (R11)      | Moves with the app                                       |
| Owner              | Domain team                | Client team                                              |
| Auth               | Bearer tokens              | Session cookie to browser, tokens to services (R10.3)    |
| Failure handling   | Fail the request           | Partial responses: show the page without recommendations |

Rules:

- **Fan out in parallel with per-call timeouts** and a total deadline; return partial results with a marker (`"recommendations": null, "degraded": ["recommendations"]`) rather than failing the whole screen.

- **No domain logic.** If two BFFs implement the same rule, it belongs in a domain service.

- **One BFF per experience, not per platform variant.** iOS and Android usually share one.

- **Alternatives**: a GraphQL layer can play the BFF role for many clients at once; generic gateway aggregation works for simple joins but drifts into logic creep.

## R13.8 Observability: IDs, traces, logs, RED metrics, SLOs

Every request carries a request ID and a W3C trace context; every service emits spans, structured logs with those IDs, and RED metrics (rate, errors, duration) per route template as histograms.  
Reliability targets are SLOs on user-visible behaviour, and alerts fire on how fast the error budget is burning, not on CPU or individual errors.

### The three signals and how they connect

| Signal  | Answers                                       | Keys that join them                             |
| ------- | --------------------------------------------- | ----------------------------------------------- |
| Metrics | Is something wrong, and how much?             | Exemplars carry `trace_id` on histogram buckets |
| Traces  | Where in the call graph is the time or error? | `trace_id`, `span_id`                           |
| Logs    | What exactly happened in this request?        | `trace_id`, `span_id`, `request_id`             |

### Traces

- Propagate `traceparent` (and `tracestate`) on every outbound call, including to queues (in message headers).
- **Sampling**: head sampling (decide at the start, for example 5%) is cheap but misses rare failures; tail sampling (decide after the trace completes, keep all errors and slow traces) needs a collector that buffers traces.
  Typical production setup: tail sampling in the OpenTelemetry Collector keeping 100% of errors, 100% above the latency SLO, and a small percentage of the rest.
- Name spans by route template (`GET /orders/{id}`), never by raw URI: raw URIs explode cardinality.

### Structured logs

```json
{"ts":"2026-11-03T07:41:12.317Z","level":"WARN","service":"orders","env":"prod",
 "trace_id":"4bf92f3577b34da6a3ce929d0e0e4736","span_id":"00f067aa0ba902b7","request_id":"req_7f3a9c",
 "http.request.method":"POST","http.route":"/v1/orders/{id}/cancellation","http.response.status_code":409,
 "duration_ms":84,"client_id":"cli_partner_42","tenant":"t_acme","problem_type":"order-not-cancellable"}
```

- JSON, one event per line, consistent field names (OpenTelemetry semantic conventions where they exist).

- Never tokens, passwords, full card numbers or personal data beyond policy (R10.10).

- Log at boundaries (request completed, dependency failed), not every function call; sample high-volume success logs.

### RED metrics per route

| Metric                                         | Type                                                | Labels (bounded)                                                                |
| ---------------------------------------------- | --------------------------------------------------- | ------------------------------------------------------------------------------- |
| `http.server.request.duration` (OpenTelemetry) | Histogram, seconds                                  | `http.request.method`, `http.route`, `http.response.status_code`, `client_tier` |
| Requests per second                            | Derived from the histogram count                    | Same                                                                            |
| Error rate                                     | Derived: `5xx` / all (and `4xx` tracked separately) | Same                                                                            |
| In-flight requests                             | Gauge                                               | `http.route`                                                                    |

For resources (pools, queues, CPU) use **USE**: utilisation, saturation, errors.

Rules:

- **Histograms, not averages.** Report p50, p95, p99. Averages hide the tail, and percentiles cannot be averaged across instances; aggregate histogram buckets, then compute percentiles.

- **Bounded labels only.** Route templates, status classes, client tiers. Never user IDs, raw URIs or request IDs (those go in logs and traces).

- **Track `4xx` separately.** A spike in `401` or `422` after a release is a client-breaking change (R11), not noise.

### SLOs and burn-rate alerts

| Term         | Example                                                                     |
| ------------ | --------------------------------------------------------------------------- |
| SLI          | Proportion of `POST /checkout` requests that return non-`5xx` within 800 ms |
| SLO          | 99.9% over a rolling 30 days                                                |
| Error budget | 0.1% of requests, about 43 minutes of total outage in 30 days               |
| Burn rate    | How many times faster than "exactly on budget" errors are occurring         |

Alert on burn rate over two windows (Google SRE Workbook):

| Severity | Burn rate | Long window | Short window | Budget consumed if it continues |
| -------- | --------- | ----------- | ------------ | ------------------------------- |
| Page     | 14.4      | 1 hour      | 5 minutes    | 2% in 1 hour                    |
| Page     | 6         | 6 hours     | 30 minutes   | 5% in 6 hours                   |
| Ticket   | 1         | 3 days      | 6 hours      | 10% in 3 days                   |

The short window makes the alert stop quickly after recovery; the long window prevents paging on blips.

## R13.9 Client resilience: timeouts, breakers, bulkheads, hedging

Every outbound call has a timeout derived from the dependency's latency and the caller's own deadline. Retries follow R8.4. A circuit breaker stops calling a dependency that is failing or slow, so threads are not wasted and the dependency can recover. Bulkheads cap how much of your capacity one dependency can hold. Fallbacks degrade gracefully, and hedged requests cut tail latency for idempotent reads.

### Timeouts

| Timeout            | Typical setting                                                            |
| ------------------ | -------------------------------------------------------------------------- |
| Connect            | Short (100 ms to 1 s in-region)                                            |
| Per attempt (read) | Dependency p99 plus margin, never "infinite" (the default in many clients) |
| Total (deadline)   | The caller's remaining budget; covers all retries                          |

A service with an 800 ms SLO cannot give a dependency a 5 s timeout. Budget downward: if the checkout handler has 800 ms, the inventory call might get 150 ms and the payment call 400 ms, with retries only where the remaining budget allows.

### Circuit breaker

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN: failure or slow-call rate above threshold over the window
    OPEN --> HALF_OPEN: wait duration elapsed
    HALF_OPEN --> CLOSED: trial calls succeed
    HALF_OPEN --> OPEN: trial calls fail
```

| Setting                      | Example                                         | Why                                       |
| ---------------------------- | ----------------------------------------------- | ----------------------------------------- |
| Sliding window               | Last 100 calls or last 10 s                     | Enough samples to be meaningful           |
| Minimum calls                | 20                                              | Do not open on 2 failures out of 3        |
| Failure-rate threshold       | 50%                                             | Opens on a real outage, not on noise      |
| Slow-call threshold and rate | Calls above 1 s count as slow; open at 50% slow | Slowness is the dangerous failure (R13.1) |
| Wait in open state           | 10 to 30 s                                      | Gives the dependency time to recover      |
| Trial calls in half-open     | 5                                               | Probe before restoring full traffic       |

While open, calls fail immediately: return a fallback or `503` with `Retry-After` near the remaining open time.

### Bulkheads, fallbacks, hedging

| Pattern            | What it does                                                                                                       | Caution                                                                          |
| ------------------ | ------------------------------------------------------------------------------------------------------------------ | -------------------------------------------------------------------------------- |
| Bulkhead           | Semaphore or pool per dependency (for example 40 concurrent calls to recommendations)                              | Size from Little's Law: rate × p99 latency, plus headroom                        |
| Fallback           | Cached or stale value (R9 `stale-if-error`), default, or omit the section                                          | Must be visible in metrics; a silent fallback hides an outage                    |
| Hedged request     | For idempotent reads, send a second request if the first has not answered by the p95 latency; take the first reply | Adds a few percent of load; never for non-idempotent calls ("The Tail at Scale") |
| Request coalescing | Concurrent identical reads share one upstream call                                                                 | Same idea as R9.7 request collapsing                                             |

Order of wrappers (outer to inner), as Resilience4j applies them by default: **retry → circuit breaker → rate limiter → time limiter → bulkhead → call**. Retry sits outside the breaker so that an open breaker stops retries immediately.

## R13.10 Code: Spring Boot and Actix Web

### Spring Boot

**Distributed token bucket in Redis (atomic Lua script)**

```lua
-- KEYS[1] = bucket key. ARGV = capacity, refill per second, cost.
local cap, rate, cost = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3])
local t = redis.call('TIME')                                    -- Redis clock, not the app server's
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

local b = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(b[1]) or cap
local ts = tonumber(b[2]) or now
tokens = math.min(cap, tokens + (now - ts) / 1000 * rate)

local allowed, retry_ms = 0, 0
if tokens >= cost then
  tokens = tokens - cost
  allowed = 1
else
  retry_ms = math.ceil((cost - tokens) / rate * 1000)
end
redis.call('HSET', KEYS[1], 'tokens', tokens, 'ts', now)
redis.call('PEXPIRE', KEYS[1], math.ceil(cap / rate * 1000) + 1000)
return { allowed, math.floor(tokens), retry_ms }                -- integers: Lua floats are truncated on return
```

**Filter that applies it per client**

```java
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)                              // after authentication has set the principal
class RateLimitFilter extends OncePerRequestFilter {

    private static final RedisScript<List> SCRIPT =
            RedisScript.of(new ClassPathResource("token_bucket.lua"), List.class);
    private final StringRedisTemplate redis;
    private final PlanCatalog plans;                                 // capacity and refill per plan

    RateLimitFilter(StringRedisTemplate redis, PlanCatalog plans) { this.redis = redis; this.plans = plans; }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String client = ClientIdentity.from(req);                    // client ID from the validated token or API key
        Plan plan = plans.forClient(client);
        int cost = Costs.of(req);                                    // e.g. export = 50, search = 1

        List<Long> r;
        try {
            r = redis.execute(SCRIPT, List.of("rl:" + client), String.valueOf(plan.burst()),
                    String.valueOf(plan.perSecond()), String.valueOf(cost));
        } catch (DataAccessException e) {
            chain.doFilter(req, res);                                // fail open for general traffic; alert on this metric
            return;
        }
        long remaining = r.get(1), retryMs = r.get(2);
        long resetSec = (long) Math.ceil((plan.burst() - remaining) / (double) plan.perSecond());
        res.setHeader("RateLimit-Policy", "\"burst\";q=" + plan.burst() + ";w=" + (long) Math.ceil(plan.burst() / (double) plan.perSecond()));
        res.setHeader("RateLimit", "\"burst\";r=" + remaining + ";t=" + resetSec);

        if (r.get(0) == 1L) { chain.doFilter(req, res); return; }

        long retryAfter = Math.max(1, (retryMs + 999) / 1000);
        res.setStatus(429);
        res.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter));
        res.setContentType("application/problem+json");
        res.getWriter().write("""
                {"type":"https://api.acme.com/problems/rate-limited","title":"Rate limit exceeded","status":429,\
                "retryAfterSeconds":%d}""".formatted(retryAfter));
    }
}
```

Bucket4j (with its Redis or JCache back ends) packages the same algorithm if you prefer a library; the important decisions (key, cost, fail-open policy, headers) stay yours.

**Outbound client with timeouts, circuit breaker, bulkhead and retry (Resilience4j)**

```yaml
resilience4j:
  circuitbreaker:
    instances:
      inventory:
        sliding-window-type: COUNT_BASED
        sliding-window-size: 100
        minimum-number-of-calls: 20
        failure-rate-threshold: 50
        slow-call-duration-threshold: 300ms
        slow-call-rate-threshold: 50
        wait-duration-in-open-state: 15s
        permitted-number-of-calls-in-half-open-state: 5
  bulkhead:
    instances:
      inventory:
        max-concurrent-calls: 40          # ≈ 1,000 rps × 0.03 s p99 + headroom
        max-wait-duration: 0              # reject immediately when full
  retry:
    instances:
      inventory:
        max-attempts: 2                   # this layer owns one retry, idempotent reads only (R8.4)
        wait-duration: 50ms
        enable-exponential-backoff: true
        exponential-backoff-multiplier: 2
        enable-randomized-wait: true
        retry-exceptions: [java.io.IOException, org.springframework.web.client.ResourceAccessException]
```

```java
@Bean
RestClient inventoryClient(RestClient.Builder builder) {                // Boot's builder adds tracing and metrics
    JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(Duration.ofMillis(200)).build());
    factory.setReadTimeout(Duration.ofMillis(250));                     // per-attempt timeout
    return builder.baseUrl("https://inventory.internal").requestFactory(factory).build();
}

@Service
class InventoryGateway {
    private final RestClient inventory;
    private final StockCache cache;
    InventoryGateway(RestClient inventory, StockCache cache) { this.inventory = inventory; this.cache = cache; }

    @Retry(name = "inventory")
    @CircuitBreaker(name = "inventory", fallbackMethod = "cachedStock")
    @Bulkhead(name = "inventory")
    public Stock stock(String sku) {
        return inventory.get().uri("/stock/{sku}", sku).retrieve().body(Stock.class);
    }

    Stock cachedStock(String sku, Throwable cause) {                    // fallback: stale value, flagged
        Metrics.counter("inventory.fallback", "cause", cause.getClass().getSimpleName()).increment();
        return cache.lastKnown(sku).map(Stock::asStale).orElseThrow(() -> new DependencyUnavailable("inventory"));
    }
}
```

`DependencyUnavailable` maps to `503` with `Retry-After` (R7 `dependency-unavailable`).

**Observability configuration (Spring Boot 3.4+)**

```properties
management.tracing.sampling.probability=1.0                 # sample everything at the app; tail-sample in the Collector
management.otlp.tracing.endpoint=http://otel-collector:4318/v1/traces
management.metrics.distribution.percentiles-histogram.http.server.requests=true
management.observations.key-values.service.tier=checkout
logging.structured.format.console=ecs                       # JSON logs; trace and span IDs added automatically
```

`http.server.requests` is Micrometer's server timer, tagged with the route template (`uri`), method, status and outcome. With `micrometer-tracing-bridge-otel`, the trace and span IDs appear in logs via the MDC, and exemplars link histogram buckets to traces.

### Actix Web

**In-process GCRA rate limiter per client (`governor`)**

```rust
use actix_web::{body::{BoxBody, MessageBody}, dev::{ServiceRequest, ServiceResponse},
    http::header, middleware::Next, web, HttpMessage, HttpResponse};          // HttpMessage brings extensions()
use governor::{clock::{Clock, DefaultClock}, Quota, RateLimiter, state::keyed::DefaultKeyedStateStore};
use std::{num::NonZeroU32, sync::Arc};

pub type KeyedLimiter = RateLimiter<String, DefaultKeyedStateStore<String>, DefaultClock>;

pub fn limiter() -> Arc<KeyedLimiter> {
    let quota = Quota::per_second(NonZeroU32::new(5).unwrap())          // steady rate
        .allow_burst(NonZeroU32::new(20).unwrap());                     // bucket capacity
    Arc::new(RateLimiter::keyed(quota))
}

pub async fn rate_limit(
    req: ServiceRequest,
    next: Next<impl MessageBody + 'static>,
) -> Result<ServiceResponse<BoxBody>, actix_web::Error> {
    let limiter = req.app_data::<web::Data<Arc<KeyedLimiter>>>().expect("limiter registered").clone();
    let client = req.extensions().get::<Principal>().map(|p| p.client_id.clone())
        .unwrap_or_else(|| "anonymous".into());

    match limiter.check_key(&client) {
        Ok(()) => Ok(next.call(req).await?.map_into_boxed_body()),
        Err(not_until) => {
            let wait = not_until.wait_time_from(DefaultClock::default().now());
            let secs = wait.as_secs().max(1);
            let res = HttpResponse::TooManyRequests()
                .insert_header((header::RETRY_AFTER, secs.to_string()))
                .content_type("application/problem+json")
                .json(serde_json::json!({
                    "type": "https://api.acme.com/problems/rate-limited",
                    "title": "Rate limit exceeded", "status": 429, "retryAfterSeconds": secs }));
            Ok(req.into_response(res))
        }
    }
}
```

This limit is per instance. For a global limit, call the same Lua script as above through the `redis` crate (`redis::Script::new(LUA).key(k).arg(cap).arg(rate).arg(cost).invoke_async(&mut conn)`), and keep `governor` as a cheap local first line. Unused keys accumulate in the keyed store; call `limiter.retain_recent()` periodically.

**Concurrency limit for an expensive route**

```rust
use tokio::sync::Semaphore;

pub struct ExportSlots(pub Arc<Semaphore>);                            // e.g. Semaphore::new(8) per instance

#[post("/v1/exports")]
async fn create_export(slots: web::Data<ExportSlots>, /* ... */) -> Result<HttpResponse, ApiError> {
    let _permit = slots.0.clone().try_acquire_owned()
        .map_err(|_| ApiError::Overloaded { retry_after_secs: 5 })?;    // 503 + Retry-After, not a queue
    // ... start the export; the permit is released when dropped
    Ok(HttpResponse::Accepted().finish())
}
```

**Structured logs and traces (`tracing`, `tracing-actix-web`, OpenTelemetry)**

```rust
fn init_telemetry() {
    use tracing_subscriber::{layer::SubscriberExt, util::SubscriberInitExt, EnvFilter};
    tracing_subscriber::registry()
        .with(EnvFilter::from_default_env())
        .with(tracing_subscriber::fmt::layer().json().with_current_span(true))   // JSON lines with span fields
        .with(tracing_opentelemetry::layer().with_tracer(otel_tracer()))          // export spans via OTLP
        .init();
}

// App::new().wrap(tracing_actix_web::TracingLogger::default())
// One span per request, named by the matched route pattern, with method, status, latency,
// a request ID, and trace context extracted from traceparent when an OpenTelemetry propagator is set.
```

Exact `opentelemetry` crate APIs change between minor versions; keep `otel_tracer()` in one module and pin crate versions together.

**Outbound timeouts and a minimal circuit breaker**

```rust
let http = reqwest::Client::builder()
    .connect_timeout(Duration::from_millis(200))
    .timeout(Duration::from_millis(250))                               // whole request, per attempt
    .pool_max_idle_per_host(32)
    .build()?;

/// Count-based breaker: opens when at least `min_calls` of the last window failed above `threshold`.
pub struct Breaker {
    state: parking_lot::Mutex<BreakerState>,
    window: usize, min_calls: usize, threshold: f64, open_for: Duration,
}

struct BreakerState { results: std::collections::VecDeque<bool>, open_until: Option<Instant>, half_open_trial: bool }

impl Breaker {
    pub fn allow(&self) -> bool {
        let mut s = self.state.lock();
        match s.open_until {
            Some(t) if Instant::now() < t => false,                          // OPEN: fail fast
            Some(_) if !s.half_open_trial => { s.half_open_trial = true; true }   // HALF_OPEN: one trial
            Some(_) => false,
            None => true,                                                    // CLOSED
        }
    }

    pub fn record(&self, ok: bool) {
        let mut s = self.state.lock();
        if s.open_until.is_some() {                                          // result of the trial call
            if ok { s.open_until = None; s.results.clear(); }
            else { s.open_until = Some(Instant::now() + self.open_for); }
            s.half_open_trial = false;
            return;
        }
        s.results.push_back(ok);
        if s.results.len() > self.window { s.results.pop_front(); }
        let failures = s.results.iter().filter(|r| !**r).count();
        if s.results.len() >= self.min_calls && failures as f64 / s.results.len() as f64 >= self.threshold {
            s.open_until = Some(Instant::now() + self.open_for);
        }
    }
}
```

Count a timeout as a failure, so slow calls open the breaker too. In production prefer a maintained crate or a mesh-level breaker (Envoy outlier detection); the sketch shows the state machine.

## R13.11 Story: a runaway partner and a slow dependency

A retail API on a Tuesday afternoon. Two problems arrive within twenty minutes.

| Time  | Event                                                                                            | What the design did                                                                                                           | Control      |
| ----- | ------------------------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------------------------- | ------------ |
| 14:02 | A partner deploys a sync job with a bug: 9,000 requests per second, all on one API key           | Per-key token bucket at the gateway returned `429` with `Retry-After`; other clients saw no change                            | R13.2, R13.4 |
| 14:03 | The partner's job ignores `Retry-After` and retries immediately                                  | Rejections are cheap (one Redis call); an abuse rule at the edge blocked the key for 10 minutes and paged the partner manager | R13.3        |
| 14:15 | The recommendations service slows from 40 ms to 3 s after a bad index                            | Product pages kept rendering: the BFF's 150 ms timeout dropped recommendations and marked the response `degraded`             | R13.7, R13.9 |
| 14:16 | Slow-call rate on recommendations passes 50%                                                     | Circuit breaker opened; calls failed fast; only the bulkhead's 40 threads had ever been at risk                               | R13.9        |
| 14:17 | Burn-rate alert for the "product page under 800 ms" SLO pages on-call (14.4× over 1 h and 5 min) | Traces showed the time in the recommendations span; the exemplar on the p99 bucket linked straight to one trace               | R13.8        |
| 14:31 | Index fixed; half-open trial calls succeed                                                       | Breaker closed; recommendations reappeared without a deploy                                                                   | R13.9        |
| 14:40 | Postmortem                                                                                       | Error budget consumed: 1.6%. Action items: partner SDK honours `Retry-After`; recommendations get their own SLO               | R13.8        |

What made it work:

- Limits keyed by client, with cheap rejections and standard headers.

- Every outbound call had a timeout smaller than the caller's budget, a bulkhead and a breaker.

- Partial responses were designed into the BFF, not improvised during the incident.

- Alerts fired on user-visible SLO burn, and traces pointed to the hop.

## Exercises

**1. Token bucket.** Capacity 20, refill 5 tokens per second, starting full. At `t = 0` a client sends 30 requests at once. From `t = 0.1 s` it sends one request every 100 ms. How many of the first 30 succeed, and what is the steady pattern afterwards?

**2. Choose the limits.** For each, choose the algorithm, the key, the limit and the failure policy (open or closed):

- a) `POST /v1/auth/login`

- b) A partner API sold in plans of 600 and 6,000 requests per minute

- c) `POST /v1/reports/exports` (each export scans millions of rows)

- d) Anonymous `GET /v1/search`

**3. The response.** A partner on the 1,000-requests-per-minute plan has exhausted the minute; the window resets in 17 s. Write the full response (status, headers, body). Then write the headers on a **successful** response when 240 requests remain with 41 s left.

**4. Little's Law.** A service has 200 worker threads. p50 latency is 40 ms, of which 25 ms is a call to a pricing service. Pricing degrades to 2 s per call. Incoming traffic is 1,500 requests per second, and 30% of requests call pricing.

- a) What is the capacity before and during the degradation if nothing else changes?

- b) What happens to the requests that do not call pricing?

- c) Design the fix with timeouts, a bulkhead and a breaker; give numbers.

**5. Circuit breaker settings.** A dependency handles 1,000 requests per second from your service, with p99 latency of 120 ms. Propose sliding window, minimum calls, failure and slow-call thresholds, open duration and half-open trials, and justify each. What does the endpoint return while the breaker is open?

**6. SLO and alerts.** Checkout's SLO is 99.9% of requests successful (non-`5xx`, under 1 s) over 30 days, at 200 requests per second on average.

- a) How many failed requests is the error budget?

- b) What error rate triggers the 14.4× burn-rate page, and how much budget is consumed if it lasts one hour?

- c) Which RED metrics and labels would you put on the checkout dashboard?

## Solutions

### Solution 1

- At `t = 0`: 20 succeed (bucket empties), **10 get `429`**.

- Refill is 5 tokens/s = 0.5 token per 100 ms. At `t = 0.1` the bucket has 0.5 token: rejected. At `t = 0.2` it has 1.0: allowed, back to 0. The pattern repeats.

- Steady state: **every other request succeeds**, 5 per second, matching the refill rate. `Retry-After` on each rejection is 1 s (rounded up from 0.1 to 0.2 s), and a client honouring `RateLimit` would simply pace itself at 5 per second.

### Solution 2

| #   | Algorithm and key                                                                             | Limit (example)                                 | Failure policy                                                                                          |
| --- | --------------------------------------------------------------------------------------------- | ----------------------------------------------- | ------------------------------------------------------------------------------------------------------- |
| a   | Two token buckets: per IP and per target account; plus progressive delays per account         | 10/min per IP, 5/min per account, burst 3       | Closed (credential stuffing is worse than a short login outage); generic `429` without remaining counts |
| b   | Token bucket per API key, capacity = 10 s of the plan's rate                                  | 10/s burst 100, or 100/s burst 1,000            | Open, with alerting                                                                                     |
| c   | Concurrency limit per tenant and per instance, plus a daily quota; requests are cost-weighted | 2 concurrent per tenant, 8 per instance, 50/day | Closed for concurrency (it protects the database); return `503` or `429` with `Retry-After`             |
| d   | Sliding window or token bucket per IP at the edge, plus caching (R9) and bot rules            | 60/min per IP, burst 20                         | Open                                                                                                    |

### Solution 3

```
HTTP/1.1 429 Too Many Requests
Content-Type: application/problem+json
Retry-After: 17
RateLimit-Policy: "per-minute";q=1000;w=60
RateLimit: "per-minute";r=0;t=17
Access-Control-Expose-Headers: Retry-After, RateLimit, RateLimit-Policy

{
  "type": "https://api.acme.com/problems/rate-limited",
  "title": "Rate limit exceeded",
  "status": 429,
  "detail": "This API key may make 1000 requests per minute.",
  "retryAfterSeconds": 17
}
```

On a successful response:

```
RateLimit-Policy: "per-minute";q=1000;w=60
RateLimit: "per-minute";r=240;t=41
```

### Solution 4

**a)** Before: 200 / 0.040 s = **5,000 rps** capacity for 1,500 rps of load: about 30% utilised.

During: requests calling pricing take about 2.015 s; others 15 ms. Average time in system = 0.3 × 2.015 + 0.7 × 0.015 ≈ 0.615 s. Capacity = 200 / 0.615 ≈ **325 rps**, against 1,500 rps arriving.

**b)** They fail too. Pricing calls occupy almost every thread (450 rps × 2 s = 900 threads wanted, 200 available), queues fill, and requests that never touch pricing wait behind them and time out. This is the shared-pool failure from R13.1.

**c)** Fix:

| Control                       | Setting                                                                                      |
| ----------------------------- | -------------------------------------------------------------------------------------------- |
| Timeout on pricing calls      | 100 ms (normal p99 is about 40 ms)                                                           |
| Bulkhead for pricing          | 450 rps × 0.04 s ≈ 18 in flight normally; cap at **30** concurrent, no waiting               |
| Circuit breaker               | Opens at 50% failures or slow calls over 100 calls; open 15 s                                |
| Fallback                      | Last known price from a short-TTL cache, or `503` for pricing-dependent routes only          |
| Result during the degradation | Pricing holds at most 30 threads; 170 threads keep serving the other 70% of traffic normally |

### Solution 5

| Setting                | Value                   | Justification                                                                     |
| ---------------------- | ----------------------- | --------------------------------------------------------------------------------- |
| Sliding window         | Time-based, 10 s        | At 1,000 rps that is about 10,000 calls: stable statistics, reacts within seconds |
| Minimum calls          | 100                     | Avoids opening on a handful of early failures after a deploy or at low traffic    |
| Failure-rate threshold | 50%                     | Real outages exceed it quickly; normal error rates (under 1%) never approach it   |
| Slow-call threshold    | 300 ms (about 2.5× p99) | A dependency that is mostly slow is as harmful as one that is down                |
| Slow-call rate         | 50%                     | Same reasoning as failures                                                        |
| Open duration          | 15 s                    | Long enough for the dependency to shed load; short enough to recover quickly      |
| Half-open trials       | 10                      | Enough evidence before restoring 1,000 rps                                        |

While open: return the fallback if one is acceptable (stale data marked as such); otherwise `503` with problem type `dependency-unavailable` and `Retry-After` equal to the remaining open time, rounded up. Never `500`: nothing is broken in your service.

### Solution 6

**a)** 200 rps × 86,400 s × 30 days = 518,400,000 requests. Budget 0.1% = **518,400 failed requests**.

**b)** Burn rate 14.4 means an error rate of 14.4 × 0.1% = **1.44%**. One hour at that rate consumes 14.4 × (1 h / 720 h) = **2%** of the 30-day budget (about 10,368 failed requests). The page fires when the 1-hour **and** the 5-minute error rates both exceed 1.44%.

**c)** Dashboard:

| Panel                                        | Metric and labels                                                                   |
| -------------------------------------------- | ----------------------------------------------------------------------------------- |
| Request rate                                 | `http.server.request.duration` count by `http.route`, `http.request.method`         |
| Error rate (`5xx`) and client errors (`4xx`) | Same, by `http.response.status_code` class                                          |
| Latency p50, p95, p99                        | Histogram quantiles by `http.route`, with exemplars to traces                       |
| SLI and budget remaining                     | Good / total over 30 days; burn rate over 5 min, 1 h, 6 h                           |
| Dependencies                                 | Client-side RED for payment, inventory, pricing; breaker state; bulkhead saturation |
| Rate limiting                                | `429` count by client tier; limiter store errors (fail-open events)                 |

## Takeaways

- Load and slow dependencies cause more outages than bugs. Little's Law (`L = λ × W`) shows why latency, not errors, exhausts capacity.

- Rate limit per client identity with a token bucket or GCRA; add concurrency limits for expensive routes; weight operations by cost; keep quotas (plans, billing) separate from protective limits.

- Shared limiter state lives in Redis behind an atomic script using Redis's clock; decide fail-open or fail-closed per route.

- Over a client's limit: `429` with `Retry-After`, a problem body and `RateLimit` / `RateLimit-Policy` headers, also on successful responses. Service overload is `503`.

- Shed excess load early and cheaply, bound every queue, drop requests whose callers gave up, prioritise critical traffic, and isolate tenants and dependencies. Readiness checks must not depend on shared dependencies.

- Gateways own cross-cutting policy only; BFFs own one client experience's aggregation and degrade with partial responses; services still authenticate and authorise.

- Observability: request ID and `traceparent` everywhere, structured JSON logs joined by trace ID, RED histograms per route template with bounded labels, SLOs with multi-window burn-rate alerts.

- Every outbound call has a timeout inside the caller's deadline; retries follow R8.4; circuit breakers count slow calls as failures; bulkheads cap each dependency's share; fallbacks are visible; hedging only for idempotent reads.

---
