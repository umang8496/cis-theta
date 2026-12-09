<!-- markdownlint-disable MD001 -->
<!-- markdownlint-disable MD024 -->
<!-- markdownlint-disable MD025 -->
<!-- markdownlint-disable MD026 -->
<!-- markdownlint-disable MD029 -->
<!-- markdownlint-disable MD033 -->
<!-- markdownlint-disable MD040 -->
<!-- markdownlint-disable MD056 -->
<!-- markdownlint-disable MD060 -->

# System Design: An Online Chat System Powered by LLMs

High-level design of a Claude- or ChatGPT-style chat product: every subsystem a prompt passes through, from pressing Enter to the last word on screen.

- **Scope:** the whole product around the model. The inference system (how the model is served on GPUs) is treated as a **black box** with a defined contract.
- **Caveat:** vendors do not publish their internals. This document describes the standard architecture such products share. Numbers are assumptions chosen to show the method, not vendor figures.
- **Reference vendor:** Claude (API names, prices and errors use Claude's terms).

---

## Table of contents

01. [The core idea](#1-the-core-idea)
02. [Requirements](#2-requirements)
03. [Capacity estimates](#3-capacity-estimates)
04. [Architecture overview](#4-architecture-overview)
05. [API design](#5-api-design)
06. [Conversation model](#6-conversation-model)
07. [Edge layer](#7-edge-layer)
08. [API gateway](#8-api-gateway)
09. [Conversation service and storage](#9-conversation-service-and-storage)
10. [Job handoff: outbox, relay, queue](#10-job-handoff-outbox-relay-queue)
11. [Workers](#11-workers)
12. [Inference service (black box)](#12-inference-service-black-box)
13. [Return path: tokens to the screen](#13-return-path-tokens-to-the-screen)
14. [Completing an answer](#14-completing-an-answer)
15. [End-to-end walkthrough](#15-end-to-end-walkthrough)
16. [Capabilities](#16-capabilities)
17. [Prompt caching](#17-prompt-caching)
18. [Cross-cutting systems](#18-cross-cutting-systems)
19. [Scale and failure](#19-scale-and-failure)
20. [Requirements traceability](#20-requirements-traceability)
21. [Out of scope and next steps](#21-out-of-scope-and-next-steps)

---

## 1. The core idea

**The model is not the system.** The model is one component: a large file of weights running on GPUs.  
Everything around it is ordinary large-scale software (servers, databases, queues, caches).

What makes this system different is that one component is **extremely expensive, slow, and scarce**.  
Most design decisions exist to protect that component and keep it busy:

- save work durably before spending GPU time on it,
- absorb bursts so GPUs are fed at the rate they can handle,
- never make the GPU repeat work it has already done,
- reject excess load early and honestly instead of letting everyone slow down.

The overall shape, in one sentence:

> A stateful, ordinary web system saves your prompt, hands a small job to stateless workers, and those workers feed a scarce, stateless GPU service,  
> streaming its tokens back while saving them, so that nothing is lost and the GPUs are never wasted.

---

## 2. Requirements

### 2.1 Functional vs non-functional

| Type           | Describes                           | Test                                 | Example                       |
|----------------|-------------------------------------|--------------------------------------|-------------------------------|
| Functional     | **What** the system does (features) | Yes/no: it does it or it does not    | "Reopen a past chat"          |
| Non-functional | **How well** it does it (qualities) | Measured on a scale against a target | "First word within ~1 second" |

Features decide which components exist. Qualities decide how those components are built.

### 2.2 Functional requirements

**Core chat:**

| #   | Requirement                                                             |
|-----|-------------------------------------------------------------------------|
| F1  | Send a prompt and see the answer appear word by word                    |
| F2  | The model remembers earlier messages in the same chat                   |
| F3  | See past chats in a sidebar and reopen any of them                      |
| F4  | Edit an old prompt or regenerate an answer, and switch between versions |
| F5  | Stop an answer halfway                                                  |
| F6  | Lose the connection and still find the full answer on return            |

**Capabilities (built on the core):** tool use (web search, code execution, connectors), file uploads, memory across chats, images, model choice.

**Out of scope:** projects, voice, team administration, the public developer API.

### 2.3 Non-functional requirements

| #   | Quality                  | Target (typical)                                       |
|-----|--------------------------|--------------------------------------------------------|
| N1  | Fast first word          | ~1 s from Enter to first visible word                  |
| N2  | Never lose a sent prompt | Durable once Enter is pressed, even if a crash follows |
| N3  | Stay up under load       | Slow down slightly or say "busy, retry", never crash   |
| N4  | Low cost per answer      | Minimise wasted GPU time                               |

**Latency is two numbers.** Users judge speed by **time to first token** (TTFT), not total time.  
A 20-second answer that starts in 1 second feels fast; a 5-second answer that starts after 4 seconds feels broken. Streaming exists for this reason.

**Consistency is relaxed where users don't notice.** The user's own open chat must be correct immediately. A sidebar title can appear a few seconds late.

---

## 3. Capacity estimates

**Assumptions:** 50M daily users × 10 prompts/day; answers ~500 tokens; requests ~5,000 input tokens (system prompt + history).

| Quantity             | Calculation                                                         | Result                        |
|----------------------|---------------------------------------------------------------------|-------------------------------|
| Prompts per day      | 50M × 10                                                            | 500M                          |
| Prompts per second   | 500M ÷ 86,400                                                       | ~6,000 avg, ~18,000 peak (3×) |
| Input tokens/s       | 6,000 × 5,000                                                       | ~30M                          |
| Output tokens/s      | 6,000 × 500                                                         | ~3M                           |
| Open streams at once | 6,000 starts/s × ~10 s per answer                                   | ~60K avg, ~175K peak          |
| Storage per day      | 500M exchanges × ~3 KB (new text only)                              | ~1.5 TB/day                   |
| GPUs                 | 9M peak output tok/s ÷ ~2,500 tok/s per 8-GPU group = ~3,600 groups | ~30,000 GPUs                  |

Input is ~10× output because every turn resends the whole history. That is why prompt caching matters ([section 17](#17-prompt-caching)).

**What the numbers say:**

| Part             | Scale             | Hard?                               |
|------------------|-------------------|-------------------------------------|
| Request handling | ~18K requests/s   | No. Ordinary web scale.             |
| Open streams     | ~175K             | No. Standard servers handle it.     |
| Storage          | ~1.5 TB/day       | Moderate. Sharding solves it.       |
| GPUs             | Tens of thousands | **Yes. Scarce and very expensive.** |

---

## 4. Architecture overview

<p align="center">
  <a href="llm-chat-system-architecture.png">
    <img src="llm-chat-system-architecture.svg" alt="LLM-powered chat system architecture" width="100%">
  </a>
</p>

<p align="center"><sub>Vector diagram. Click for the full-resolution PNG (<a href="llm-chat-system-architecture.png">llm-chat-system-architecture.png</a>).</sub></p>

The same flow as a Mermaid diagram:

```mermaid
flowchart TD
    C[Client app<br/>web / mobile] -->|POST + Idempotency-Key| E[Edge PoP<br/>TLS, DDoS, bots, static files]
    E --> G[API gateway<br/>auth, request rate limits, routing]
    G --> CS[Conversation service<br/>stateless, holds SSE stream]

    subgraph HR[Home region]
        CS -->|one transaction| DB[(Chat DB, sharded by user<br/>conversations, messages, jobs)]
        DB --> R[Relay]
        R --> Q[[Durable queue<br/>priorities]]
        Q --> W[Workers<br/>stateless loop]
        W -->|append m4| DB
        W -->|publish tokens| CH{{Channel<br/>Redis pub/sub}}
        CH -->|subscribed| CS
        W --> S[Safety classifiers]
        W --> T[Tool services<br/>search, sandbox, MCP]
        W --> MS[(Memory store)]
        W --> OS[(Object storage<br/>files, large results)]
        W -->|usage events| M[Metering] --> B[Billing]
    end

    W -->|request| INF[Inference service<br/>BLACK BOX<br/>router to model copies on GPUs]
    INF -->|token stream| W
    CS -->|SSE| C
```

| Component            | Responsibility                                                        |
|----------------------|-----------------------------------------------------------------------|
| Client app           | Sends prompts, renders the SSE stream, retries with backoff           |
| Edge                 | Fast, safe entry close to the user                                    |
| API gateway          | Who you are, are you over your request limit, where the request goes  |
| Conversation service | Saves prompt + answer slot + job in one transaction; holds the stream |
| Chat DB              | Source of truth: conversations, messages (tree), jobs                 |
| Relay                | Moves pending jobs from the DB to the queue                           |
| Queue                | Delivers jobs reliably; absorbs bursts                                |
| Workers              | Build context, run the tool loop, stream tokens, save, finish         |
| Channel              | Live token feed from a worker to whichever instance holds the stream  |
| Inference service    | Turns a request into a stream of tokens on GPUs (black box)           |
| Tool services        | Web search, code sandbox, connectors to user apps                     |
| Object storage       | Uploaded files and large tool results, referenced by pointer          |
| Memory store         | Lasting facts per user, injected into the system prompt               |
| Safety               | Fast checks on input, output stream, tool results, uploads            |
| Metering / billing   | Counts tokens, enforces plan limits, invoices                         |
| Observability        | Traces, metrics, logs and alerts across everything                    |

---

## 5. API design

### 5.1 Resources and endpoints

The API is shaped around **conversations** (chats) and **messages** (turns inside them).

| Endpoint                            | Purpose                             | Requirement |
|-------------------------------------|-------------------------------------|-------------|
| `POST /conversations`               | Start a new chat                    | -           |
| `GET  /conversations`               | Sidebar list                        | F3          |
| `GET  /conversations/{id}`          | Reopen a chat; recover after a drop | F3, F6      |
| `POST /conversations/{id}/messages` | Send, edit, regenerate (streams)    | F1, F2, F4  |
| `POST /messages/{id}/cancel`        | Stop button                         | F5          |

All are ordinary quick request/response calls **except sending a message**, which streams.  
Edit and regenerate need no extra endpoints: they are the same send call pointing at an older parent.

### 5.2 The send call

```http
POST /conversations/c_42/messages
Idempotency-Key: 7f3a-...
Content-Type: application/json

{ "content": "why is my DB slow?", "parent_message_id": "m2", "model": "claude-opus-5-5" }
```

Response (Server-Sent Events):

```text
event: message_start
data: {"user_message_id": "m3", "assistant_message_id": "m4"}

event: delta
data: {"seq": 1, "text": "Usually"}

event: delta
data: {"seq": 2, "text": " it's a missing index."}

event: message_stop
data: {"stop_reason": "end_turn"}
```

Mental model: **a normal request in, a stream out.**

### 5.3 How SSE works

SSE is plain HTTP: **one request and one response, with the response body sent over time** while it is still being produced.  
(Like a large file download, except the server creates the bytes as it goes and the client shows each piece immediately.)

| Normal response                  | SSE response                                              |
|----------------------------------|-----------------------------------------------------------|
| `Content-Type: application/json` | `Content-Type: text/event-stream`                         |
| `Content-Length` known up front  | No `Content-Length`; size unknown                         |
| Whole body sent, then closed     | Events written and flushed as produced; closed at the end |

- Each event is `field: value` lines ended by a **blank line**.
- On HTTP/1.1 the body is sent with chunked transfer encoding; on HTTP/2 and HTTP/3 it is a stream of frames on a shared connection (not a dedicated TCP connection).
- **One-way** (server to client). Stopping an answer uses a separate cancel request.
- Preferred over WebSockets because it is ordinary HTTP and works with existing proxies, load balancers and CDNs.
- The browser's `EventSource` only supports GET, so chat clients use `fetch()` and read the body as a stream.

Server side, it is a write-and-flush loop:

```python
def send_message(request):
    response.start(status=200, headers={"Content-Type": "text/event-stream"})
    for token in generate_answer(request.content):
        response.write(f"data: {token}\n\n")
        response.flush()          # push now, don't buffer
    response.close()
```

### 5.4 Idempotency

If the network blips as the user presses Enter, the client cannot know whether the request arrived, so it retries.  
The client generates an **`Idempotency-Key`** once per send.  
If the server has already seen the key, it returns the existing message ids instead of saving the prompt twice and running the GPUs twice.  
Keys are kept in a fast store with a ~24 h expiry.

### 5.5 Errors

| When                    | How it arrives                                              | Examples                                                                |
|-------------------------|-------------------------------------------------------------|-------------------------------------------------------------------------|
| Before the stream opens | HTTP status code                                            | 400 bad request, 401 not logged in, 429 over your limit, 529 overloaded |
| After the stream opens  | An `event: error` inside the stream (status is already 200) | Inference failed mid-answer                                             |

Long streams also need raised load-balancer timeouts and periodic keep-alive `ping` events during silences (for example, while a tool runs).

---

## 6. Conversation model

### 6.1 Stateful app, stateless model

The client sends only the new message plus a pointer. The **server stores the whole conversation** and rebuilds history itself.

- F3 and F6 require the chat to exist on the server anyway.
- Re-uploading a long chat on every send would waste bandwidth.
- The server uses its own copy, so a client cannot rewrite history.

Underneath, the model API is **stateless**: it must receive the full message list on every call (as in the Claude Messages API).  
The chat product is a **stateful service built on top of a stateless model API**.

### 6.2 Message tree and `parent_message_id`

Messages form a **tree**, not a list, because of edit and regenerate (F4). Every message gets a server-assigned id.  
The first message in a chat has `parent_message_id: null`; every later send names the message it follows.

```mermaid
flowchart TD
    m1["m1 user: why is my DB slow?"] --> m2["m2 assistant: check indexes..."]
    m2 --> m3["m3 user: it's Postgres"] --> m4["m4 assistant: run EXPLAIN..."]
    m2 --> m5["m5 user: it's MySQL (edited m3)"] --> m6["m6 assistant: new answer"]
```

Editing m3 sends `parent_message_id: m2`, creating a second branch. The old branch is kept (the "< 2/2 >" switcher).  
To rebuild history for m5, the server walks up the parents (m5 → m2 → m1), reverses the chain, and ignores the other branch. The model never sees "Postgres".

```text
send 1: { content: "why is my DB slow?", parent: null }  -> server creates m1, m2
send 2: { content: "it's Postgres",      parent: "m2" }  -> server creates m3, m4
send 3: { content: "show the query",     parent: "m4" }  -> server creates m5, m6
```

The client learns new ids from `message_start`.

---

## 7. Edge layer

### 7.1 Why it exists

From Bangalore to US servers, one round trip is ~250 ms. TCP + TLS setup needs ~2 round trips, so **~500 ms passes before the prompt is even sent**.  
An edge server (**PoP**, point of presence) in Bangalore is ~10 ms away: 2 × 10 ms = **20 ms**.  
The PoP forwards the request to the origin over the provider's private backbone on connections that are already open.

### 7.2 How a request reaches the nearest PoP

1. **DNS:** the browser asks a resolver for `claude.ai`. The domain's DNS is delegated to the edge provider, whose nameservers return a provider-owned IP.
2. **Anycast + BGP:** hundreds of PoPs announce the **same IP**. Internet routers learn routes via BGP and keep the shortest path, so packets land at the nearest PoP automatically.
3. **Failover:** if a PoP goes down it stops announcing the IP, and routers pick the next nearest within seconds.

(Some providers instead return a different IP per user location via DNS. Same result.)

```text
claude.ai -> DNS resolver -> edge provider DNS -> "104.18.x.x"
  -> ISP routers pick the shortest path (BGP) -> nearest PoP (TLS, filtering)
  -> provider backbone -> company servers
```

### 7.3 What the PoP does

1. Terminates TLS close to the user.
2. Filters attacks: DDoS spread across PoPs, WAF rules, bot checks.
3. Serves static assets (JS, CSS, images). Chats are personal and never cached.
4. Forwards everything else to the origin.

Providers: Cloudflare, Akamai, Fastly, AWS CloudFront.

### 7.4 Edge vs API gateway

The edge knows about **traffic**. The gateway knows about **your business**.

| Question              | Edge                                | API gateway                                        |
|-----------------------|-------------------------------------|----------------------------------------------------|
| Who runs it?          | Usually a rented provider           | The company itself                                 |
| Where is it?          | Hundreds of cities, near users      | A few company regions, next to the services        |
| What does it know?    | IPs, request patterns, cached files | Users, tokens, plans, limits, routes               |
| What does it stop?    | Attacks, bots, junk traffic         | 401 not logged in, 429 over limit, 400 bad request |
| What does it improve? | Speed and protection                | Access control and fairness                        |

Analogy: the edge is the security checkpoint at the entrance to a business park; the gateway is the reception desk in your company's building.

---

## 8. API gateway

1. **Auth:** verifies the session token (usually a signed token, checked without a DB lookup) and attaches the trusted `user_id` and plan. Fails with 401.
2. **Rate limits:** per-user request counter in a fast shared store (token bucket in Redis). Fails with 429.
3. **Validation:** body size, required fields. Fails with 400.
4. **Routing:** `/conversations/...` goes to the conversation service; a load balancer picks a healthy instance using health checks.

The gateway counts **requests, not tokens**. It cannot know the token cost before the history is assembled and the answer is written.  
Token-based plan limits are enforced later ([section 18.2](#182-limits-metering-and-billing)).

Nothing is stored and nothing AI-specific happens here.

---

## 9. Conversation service and storage

### 9.1 What it does on a send

The conversation service keeps track of conversations and messages. It is plain CRUD: fast, cheap and never touching a GPU, because saving and loading chats happens constantly and must stay fast even when the AI side is slow.

1. **Ownership check:** does `c_42` belong to `u_7`? Never trust a client-supplied id.
2. **Idempotency check:** has this key been seen?
3. **One transaction** in the chat DB:
   - insert **m3** (user prompt, `complete`),
   - insert **m4** (empty assistant answer, `in_progress`),
   - insert **job j_9f2** (`pending`) into the jobs table (outbox, [section 10](#10-job-handoff-outbox-relay-queue)),
   - update `c_42.updated_at` (chat jumps to top of sidebar).
4. **Subscribe** to channel `m4` ([section 13](#13-return-path-tokens-to-the-screen)).
5. **Open the stream:** send `message_start {m3, m4}` and keep the response open.

Subscribe happens before the job can start, so the first tokens are never missed.

The prompt is durable **before any GPU work** (N2). Everything after this point can fail and be retried from the database.

The service is **stateless**: all state is in the DB, queue and channel, so any instance can serve any request and a reconnect can land on a different instance.

### 9.2 Data model

```text
conversations
  id      user_id   title                 updated_at
  c_42    u_7       "Slow DB debugging"   11:28

messages
  id   conversation_id  parent_id  role       content               status       seq
  m1   c_42             null       user       "why is my DB slow?"  complete     -
  m2   c_42             m1         assistant  "check indexes..."    complete     -
  m3   c_42             m2         user       "it's Postgres"       complete     -
  m4   c_42             m3         assistant  ""                    in_progress  0

jobs
  id     type             assistant_message_id  status   attempt  created_at  expires_at
  j_9f2  generate_answer  m4                    pending  1        11:28:00    11:30:00
```

- `parent_id` stores the tree.
- `status` on the answer (`in_progress` → `complete` / `failed`) is what makes F6 work.
- `conversation_id` is indexed, so loading a chat is one query.
- Files and large tool results live in object storage; rows hold pointers.

```mermaid
stateDiagram-v2
    [*] --> in_progress: created with m3
    in_progress --> complete: final token saved, or cancelled
    in_progress --> failed: retries exhausted / expired / error
```

### 9.3 Sharding and tiering

- One database cannot hold everything (~1.5 TB/day), so data is **sharded**.
- **Shard by `user_id`:** the sidebar query ("all of u_7's chats") hits one shard. Sharding by `conversation_id` would make the sidebar ask every shard.
- **Hot vs cold:** recent chats stay on fast storage; old chats move to cheaper storage and are loaded on demand.

---

## 10. Job handoff: outbox, relay, queue

### 10.1 Why not call the model directly

| Problem with a direct call | Effect                                                        |
|----------------------------|---------------------------------------------------------------|
| Bursts                     | A 9 AM spike exceeds GPU capacity; calls pile up and time out |
| Crashes                    | If the server doing the work dies, the answer is lost         |
| Tied to the connection     | A dropped connection could kill the generation                |

Instead, the conversation service creates a **job** and a pool of **workers** picks it up. (Restaurant analogy: the waiter pins a ticket on the rail; a free cook takes it.)

### 10.2 Transactional outbox

Writing messages to the DB and a job to the queue are **two separate systems** and cannot succeed or fail together:

- crash after the DB write, before enqueue: m4 stays empty forever;
- enqueue first, then the DB write fails: a worker gets a job for a missing m4.

**Fix:** write the job into a **jobs table in the same database, in the same transaction** as m3 and m4. A transaction is only all-or-nothing within one database, so a separate jobs database would reintroduce the bug.

A separate **relay** reads `pending` jobs, publishes them to the queue, and marks them `sent`. (Variant: change data capture, reading the DB's change log with a tool like Debezium.)

```mermaid
flowchart LR
    CS[Conversation service] -->|"BEGIN; m3, m4, job; COMMIT"| DB[(Chat DB)]
    DB -->|pending jobs| R[Relay]
    R -->|publish| Q[[Queue]]
    R -->|mark sent| DB
    Q --> W[Workers]
```

| Option                   | How                                                            | Fits                      |
|--------------------------|----------------------------------------------------------------|---------------------------|
| A. DB table as the queue | Workers claim rows with `SELECT ... FOR UPDATE SKIP LOCKED`    | Small to medium scale     |
| B. Outbox + queue        | Relay pushes pending rows to Kafka/SQS; workers read the queue | Large scale (chosen here) |

Option B keeps thousands of workers from polling the chat database.

### 10.3 The job object

A **command** (an instruction for exactly one worker), not an **event** (a fact many services may react to, such as `MessageCreated`).

```json
{
  "job_id": "j_9f2",
  "type": "generate_answer",
  "schema_version": 1,

  "user_id": "u_7",
  "conversation_id": "c_42",
  "user_message_id": "m3",
  "assistant_message_id": "m4",

  "model": "claude-opus-5-5",
  "tools_enabled": ["web_search"],
  "priority": "paid",

  "created_at": "2026-12-07T10:15:05Z",
  "expires_at": "2026-12-07T10:17:05Z",
  "attempt": 1,
  "trace_id": "t_81c"
}
```

| Field group | Purpose                                                                                    |
|-------------|--------------------------------------------------------------------------------------------|
| Identity    | Whose job; which rows to read and fill                                                     |
| Settings    | Fixed at send time so a retry behaves identically                                          |
| Control     | Ordering (`priority`), staleness (`expires_at`), retries (`attempt`), tracing (`trace_id`) |
| Versioning  | `schema_version` lets the format evolve without breaking running workers                   |

**No prompt or history in the job.** Content can be megabytes; the DB is the single source of truth (the user may edit or delete while the job waits); queues are logged and replicated (privacy); retries should read current state. Rule: **the job carries pointers and settings; the database carries content.**

```mermaid
stateDiagram-v2
    [*] --> pending: inserted with m3, m4
    pending --> sent: relay published
    sent --> running: worker claimed
    running --> done: answer complete
    running --> sent: lease expired, retry
    running --> failed: error / expired / max attempts
```

### 10.4 Queue durability

- Production queues (Kafka, SQS, RabbitMQ durable queues) write jobs to disk and replicate them to several machines before acknowledging.
- **Safety net:** a sweeper finds answers stuck `in_progress` with no live worker and re-queues them or marks them failed.
- **Expiry:** jobs only matter for a minute or two. Past `expires_at`, a worker marks m4 `failed` rather than generating a stale answer.

---

## 11. Workers

### 11.1 What a worker is

An ordinary, cheap **CPU** process, not a GPU. It prepares requests, calls the inference service, runs tools and saves results. It mostly waits on I/O, so one worker handles many jobs concurrently (async), and thousands can run cheaply.

### 11.2 Job lifecycle

1. **Claim:** the queue hides the job under a **lease** (e.g. 30 s).
2. **Heartbeat:** the worker keeps renewing the lease while it works.
3. **Ack:** at the end, the worker acknowledges and the queue deletes the job.
4. **Crash:** heartbeats stop, the lease expires, the job reappears, and another worker takes it.

**At-least-once delivery:** a slow worker can miss a heartbeat while still alive, so two workers may run the same job. Defences:

- check m4's `status` before starting (skip if `complete`);
- **fencing token:** each attempt gets an id, and every write says "update m4 only if the attempt id is still mine". A zombie worker's writes match nothing.

### 11.3 Building the model request (context assembly)

1. **Validate:** is m4 still `in_progress`? Has the job expired?
2. **Rebuild history:** one query fetches all messages of `c_42`; walk the tree in memory from m3 to the root; reverse.
3. **Add what the user never sees:** system prompt (product instructions, today's date, user preferences, memories) and tool definitions.
4. **Fit the context window:** if too long, drop the oldest turns, trim bulky items (old tool results, file text), or summarise older turns (compaction).
5. **Safety screen** on the input ([section 18.1](#181-safety)).
6. **Order for the prompt cache:** stable parts first, new message last ([section 17](#17-prompt-caching)).

```text
{ model: "claude-opus-5-5",
  system: "You are Claude... Today is 2026-12-07... User prefers concise answers.",
  tools: [web_search],
  messages: [ m1 user "...", m2 assistant "...", m3 user "it's Postgres" ] }
```

The client sent one sentence and a pointer; the worker turns it into a request of tens of thousands of tokens.

### 11.4 Stop button (F5)

The cancel call sets a flag for m4. The worker checks it between token chunks, stops calling the model, marks m4 `complete` with `stop_reason: cancelled`, and acks the job. Stopping early also frees GPU capacity.

---

## 12. Inference service (black box)

Treated as a black box with this contract:

```text
in:   { model, system, tools, messages, max_tokens }
out:  stream of tokens ... then { stop_reason, usage }
```

| Output        | Meaning                                                              |
|---------------|----------------------------------------------------------------------|
| Tokens        | Arrive a few at a time as the model writes them                      |
| `stop_reason` | `end_turn` finished, `max_tokens` cut off, `tool_use` wants a tool   |
| `usage`       | Input, cached and output token counts (basis for limits and billing) |

Just enough of the inside to explain its behaviour:

- many copies of each model, each spread over a group of GPUs; a router picks a copy, preferring one that recently served the same prefix;
- each copy serves many users at once;
- **reading the input** is one fast parallel pass (the wait before the first word); **writing the output** is one token at a time (the steady stream). Hence TTFT and tokens/s are separate numbers, and output tokens cost more than input tokens.

| Failure seen by the worker | Worker's response                                                      |
|----------------------------|------------------------------------------------------------------------|
| Overloaded before start    | Retry shortly / other region; else mark failed, user sees "overloaded" |
| Fails mid-answer           | Retry from scratch (reset m4) or send `event: error`                   |

---

## 13. Return path: tokens to the screen

### 13.1 Why a channel

The worker producing tokens and the conversation-service instance holding the user's stream are **different machines**, chosen independently from thousands of each.

| Option                       | Problem                                                        |
|------------------------------|----------------------------------------------------------------|
| Worker sends to the instance | Needs an address registry; breaks on restarts and reconnects   |
| Instance polls the DB        | ~175K streams × 10 reads/s ≈ 1.75M DB reads/s, and always late |
| **Channel (pub/sub)**        | Both sides agree on a **name** (`m4`), not an address          |

The conversation service **subscribes** to `m4`; the worker **publishes** tokens to `m4`; the channel system (in-memory, e.g. Redis) delivers them in milliseconds. Like a radio frequency: broadcaster and listeners share only the frequency.

### 13.2 Two paths per token

```mermaid
flowchart LR
    INF[Inference] -->|tokens| W[Worker]
    W -->|publish| CH{{Channel m4}} --> CS[Conversation service] -->|SSE delta| U[User screen]
    W -->|buffer, flush ~0.5 s| DB[(m4.content, last_seq)]
```

- **Channel = speed.** It holds nothing; if nobody listens, tokens vanish.
- **Database = truth.** The worker buffers tokens and appends them to m4 every ~0.5 s (one write per flush, not per token), updating `last_seq`.

### 13.3 Reconnects and other devices

Every chunk carries a sequence number. A reconnecting client (possibly on another instance or another device):

1. reads m4 from the DB;
2. if `complete`, shows the answer;
3. if `in_progress` with `last_seq: 40`, shows those 40 chunks, subscribes to `m4`, and continues from chunk 41.

Both devices read the same row, so they cannot disagree. The generation never notices the client left.

---

## 14. Completing an answer

When the inference service sends `stop_reason: end_turn` and `usage`, the worker finishes in order:

1. **Final DB write:** full m4 content, `status: complete`, `stop_reason`, `usage`.
2. **Publish `message_stop`** on `m4`; the conversation service sends the last SSE event and closes the response.
3. **Emit usage event** `{u_7, m4, model, input, cached, output}` to metering (fire-and-forget).
4. **Close the job:** jobs row `running → done`; ack the queue.
5. **Background jobs:** chat title for a new conversation (small model); memory extraction ([section 16.3](#163-memory-across-chats)).

The DB write precedes `message_stop`, so a refresh at that instant already shows `complete`.

---

## 15. End-to-end walkthrough

User in Bangalore, chat `c_42`, last message `m2`, types "it's Postgres". Times are illustrative.

```mermaid
sequenceDiagram
    autonumber
    participant U as Client
    participant E as Edge
    participant G as Gateway
    participant CS as Conversation svc
    participant DB as Chat DB
    participant R as Relay
    participant Q as Queue
    participant W as Worker
    participant I as Inference (black box)
    participant CH as Channel m4

    U->>E: POST /conversations/c_42/messages (parent m2, key)
    E->>G: forward (TLS ended at PoP)
    G->>CS: auth OK, under limit, route
    CS->>DB: BEGIN m3, m4 (in_progress), job (pending) COMMIT
    CS->>CH: subscribe m4
    CS-->>U: SSE message_start {m3, m4}
    R->>DB: read pending job
    R->>Q: publish job
    Q->>W: claim (lease)
    W->>DB: load c_42 messages, build context
    W->>I: request (system, tools, m1..m3)
    loop each token chunk
        I-->>W: tokens
        W->>CH: publish
        CH-->>CS: tokens
        CS-->>U: SSE delta {seq, text}
        W->>DB: append to m4 (every ~0.5 s)
    end
    I-->>W: stop_reason end_turn, usage
    W->>DB: m4 complete, job done
    W->>CH: message_stop
    CS-->>U: SSE message_stop, close
    W->>Q: ack
```

| Time     | Step                                                                                          |
|----------|-----------------------------------------------------------------------------------------------|
| 0 ms     | Client sends POST with text, `parent_message_id: m2`, idempotency key                         |
| ~10 ms   | Lands at Bangalore PoP via anycast; TLS, bot/DDoS checks; forwarded over backbone             |
| ~200 ms  | Gateway: token verified (`u_7`), under limit, routed to instance C17                          |
| ~210 ms  | C17: ownership, idempotency, transaction {m3, empty m4, job}, subscribe `m4`, `message_start` |
| ~220 ms  | Relay publishes job; worker W9 claims it under a 30 s lease                                   |
| ~240 ms  | W9 rebuilds history, adds system prompt and tools, fits window, safety screen passes          |
| ~250 ms  | Inference router picks a model copy that holds this prefix in cache                           |
| ~700 ms  | First token: W9 → channel → C17 → screen. **First word ~0.7 s after Enter**                   |
| 0.7–10 s | ~50 tokens/s streamed; m4 flushed to DB every ~0.5 s                                          |
| ~10 s    | `end_turn`: final DB write, `message_stop`, usage event, job done, ack                        |

If Wi-Fi drops at 5 s, W9 keeps generating and saving; on reconnect the client reads m4, resubscribes, and resumes from the next sequence number.

---

## 16. Capabilities

### 16.1 Tool use

The model cannot fetch fresh information or run code; it can only **ask**. The worker becomes a loop:

```text
worker -> model: question
model  -> worker: tool_use web_search("latest PostgreSQL release")   stop_reason: tool_use
worker runs the search -> results
worker -> model: same context + tool_use + tool_result
model  -> worker: "The latest version is ..."                        stop_reason: end_turn
```

| Design change             | Detail                                                                                                                        |
|---------------------------|-------------------------------------------------------------------------------------------------------------------------------|
| Worker is a loop          | Repeat until `end_turn`, with a hard cap (e.g. 20 rounds)                                                                     |
| Tools are services        | Search service; code sandbox (throwaway, locked-down micro-VM per chat); connectors (MCP) with the user's stored OAuth tokens |
| Answer is a list of parts | m4 holds `[tool_use, tool_result, text]`; new SSE events show "Searching the web..."                                          |
| Checkpoint every round    | Each tool result saved as it lands; a retry resumes rather than redoing rounds                                                |
| Side effects              | Tools like "send email" need their own idempotency keys and user confirmation                                                 |
| Budgets                   | Per-tool timeouts, maximum rounds, total token budget                                                                         |

**Tool results must be saved**, not discarded:

1. the next turn needs them in history ("what did the second link say?");
2. re-running tools gives different results and would change history and break the prompt cache;
3. side-effect tools cannot be re-run;
4. the UI shows sources and outputs on reload.

Large results are stored in object storage with a pointer in m4, plus a trimmed copy for rebuilding history; old bulky results are shortened further in later turns.

### 16.2 File uploads

```text
client  -> POST /files {name, size, type}   -> server creates f_9 (uploading)
server  -> one-time pre-signed upload URL (expires in minutes)
client  -> PUT bytes directly to object storage
storage -> "upload done" event -> processing job
```

1. **Bytes bypass the services:** gateway and conversation service handle small JSON only; the client gets a single-use URL, never storage credentials.
2. **Processing (queue + workers):** malware scan, real file type, size/page limits; extract text per page (plus page images for charts/scans); count tokens; mark `f_9 ready`.
3. **Attach by id:** `{content: "summarise this", attachments: ["f_9"]}`; m3 stores the pointer.
4. **Into the request, by size:**

| File              | ~Tokens | Approach                                                                                           |
|-------------------|---------|----------------------------------------------------------------------------------------------------|
| 40-page PDF       | ~30K    | **Inline:** full text in the message; stays in the cached prefix                                   |
| 2,000-page manual | ~1.5M   | **Retrieve:** chunk, embed, index; fetch relevant chunks (RAG), often as a "search this file" tool |

5. **Deletion cascades:** original file, extracted text and index entries are all deleted with the chat.

### 16.3 Memory across chats

**Write path (background, after the answer):** a small model extracts lasting facts ("database is Postgres", "prefers short answers"), reconciles them with existing memories (add, update, skip one-offs), and saves them to a per-user memory store.

**Read path:**

- a short memory summary goes into the **system prompt**; it changes rarely, so the cached prefix stays stable;
- a **search-past-chats tool** handles specific recall ("what did we decide last month?").

**Controls:** view/edit/delete API; off switch and incognito chats (extraction skipped); deletion cascades; strict per-user isolation keyed by the gateway's trusted `user_id`.

**Main risk:** wrong memory, not missing memory. A stale fact skews every future answer, so extraction is conservative and users can correct it.

### 16.4 Images (multimodal)

Nothing structurally new. Images in take the upload path and are added to the request as image blocks. Images out (charts, diagrams) come from a tool such as the code sandbox, stored in object storage and referenced in m4.

### 16.5 Model choice

| Who picks     | How                                                                                        |
|---------------|--------------------------------------------------------------------------------------------|
| User          | Model picker; travels in the send request and the job's `model` field                      |
| Product       | Automatic routing (simple → small model; heavy free-plan usage under load → smaller model) |
| Internal jobs | Always small models: titles, memory extraction, safety checks                              |

- Separate GPU pools and capacity planning per model.
- Stricter usage limits on larger models.
- Fallback when a model is overloaded: wait, return 529, or offer a smaller model (a product decision).
- The model is recorded on m4; retries use the same model.
- The prompt cache is per model: switching mid-chat means a cold, slower, costlier turn.

---

## 17. Prompt caching

### 17.1 The problem

Every turn resends the whole conversation. Turn 5 is turn 4 plus one new message:

```text
[system] [tools] [m1] [m2] [m3] [m4] [m5] [m6] [new message]
 \__________________ same as turn 4 ___________________/  \__ new __/
```

### 17.2 What is cached

The model reads the prompt **once per request**. For every token, at every layer, it computes and stores a **key** and a **value** (the **KV cache**: a large table of numbers, tokens × layers × K/V, held in GPU memory, often gigabytes for a long chat). While writing, it reuses this from token to token.

The key/value data for a token depends only on the text **before** it. If a new request starts with exactly the same text, that data is identical and can be reused.

| Level              | Reuses key/value data              | Saves                                    |
|--------------------|------------------------------------|------------------------------------------|
| KV cache           | Within one request, token to token | Rereading the prompt for every new token |
| **Prompt caching** | Across requests, turn to turn      | Recomputing the same prefix next turn    |

What is reused is the **computed data**, not the text (the text is still sent).

Analogy: a lawyer keeps notes on a 100-page case file and reads only the new page each day. If page 2 changes, everything from page 2 on must be reread.

### 17.3 Example

| Time  | Event                | Request size | Same start as last time? | Model reads         |
|-------|----------------------|--------------|--------------------------|---------------------|
| 10:00 | Turn 1               | 5,000        | Nothing cached yet       | 5,000 (notes saved) |
| 10:01 | Turn 2               | 5,600        | First 5,300 identical    | 300                 |
| 10:03 | Turn 3               | 6,200        | First 5,900 identical    | 300                 |
| 10:20 | Turn 4 after a break | 6,800        | Expired (5 min)          | 6,800 (cold)        |

Cost on Claude Opus 5.5 (input $4/M, cache read $0.20/M = 0.05×, 5-minute cache write 1.25× = $5/M), for a 20,000-token turn with 18,000 tokens reused:

| Case          | Calculation               | Cost       |
|---------------|---------------------------|------------|
| Without cache | 20K × $4/M                | **$0.080** |
| With cache    | 18K × $0.20/M + 2K × $5/M | **$0.014** |

About 6× cheaper, and a faster first word.

### 17.4 Rules

1. **Exact prefix only**, from the first token. One changed character near the top misses everything after it.
2. **Order:** tools → system → messages. Stable first; new content appended at the end.
3. **Expiry:** 5 minutes by default (1-hour option at 2× write cost); each hit refreshes the timer.
4. **Minimum size:** prefixes under 512 tokens (current Claude models) are not cached.
5. **Per model.**

### 17.5 Design consequences

- The worker always assembles requests in the same order; nothing that changes per request goes near the top (date, not time-to-the-second, in the system prompt).
- Memories change rarely, so injecting them keeps the prefix stable.
- The inference router prefers the GPU group (and region) that served the user's previous turn.
- Old tool results stay unchanged in history.
- On the Claude API the developer marks cache points with `cache_control`; in the chat product the worker does it on every request.

---

## 18. Cross-cutting systems

### 18.1 Safety

Checks at several points, mostly **small, fast classifier models** (a large model checking everything would double cost):

| Where                    | Checks                              | Why there                              |
|--------------------------|-------------------------------------|----------------------------------------|
| Worker, before inference | The prompt: clear policy violations | Stop before spending GPU time          |
| During streaming         | The answer, in chunks as written    | Problems can appear midway             |
| Tool results             | Web pages, files                    | Hidden instructions (prompt injection) |
| Upload processing        | Files and images                    | Malware and illegal content before use |
| Background, per account  | Patterns over many requests         | Abuse that shows only over time        |

- **Streaming:** if a chunk is flagged, the worker stops, the stream ends with a refusal-type `stop_reason`, and the UI replaces the partial text.
- **Prompt injection:** mark tool results as data, train the model to treat them so, scan them, and require user confirmation for side-effect tools.
- **Trade-offs:** latency (run checks in parallel), false positives (tune thresholds, log decisions), cost (small models).
- The model's own training to decline harmful requests is the first layer; these checks are a second layer.

### 18.2 Limits, metering and billing

The unit of cost is **tokens** (input, cached, output), not requests.

1. **Meter:** the worker's usage event goes onto an event stream; a metering service aggregates per user and window, de-duplicating by message id.
2. **Limiter:** before starting an answer, the worker checks the user's running total in a fast store. Two layers: gateway (requests/minute, cheap flood protection) and worker (tokens, the real plan limit). Cost is known only **after** an answer, so a user may go slightly over on their last answer; this is accepted rather than refusing to start or cutting answers off.
3. **Billing:** for subscriptions, usage feeds limits only; for pay-as-you-go, totals are priced per model and token type in a daily batch.

| Part    | Speed needed       | Accuracy needed          |
|---------|--------------------|--------------------------|
| Limiter | Milliseconds       | Approximate is fine      |
| Meter   | Seconds to minutes | Every event counted once |
| Billing | Hours or days      | Exact to the cent        |

### 18.3 Observability

| Tool    | Answers                            | Example                                           |
|---------|------------------------------------|---------------------------------------------------|
| Traces  | What happened to this one request? | `trace_id` from the gateway through every service |
| Metrics | How is the whole system doing now? | Dashboards of TTFT, queue depth, errors           |
| Logs    | What exactly did this service do?  | Searchable by `trace_id`                          |

```text
trace t_81c                                      total to first word: 15.2 s
  gateway                 12 ms
  conversation service    40 ms   (DB transaction 25 ms)
  relay -> queue          30 ms
  waiting in queue      13.8 s    <- bottleneck: GPUs saturated
  worker: build context   60 ms
  inference: first token 1.2 s
```

| Key metric                | Why it matters                                  |
|---------------------------|-------------------------------------------------|
| TTFT (p50, p99)           | The speed users feel                            |
| Tokens per second         | Streaming smoothness                            |
| Queue depth and wait time | Earliest sign GPUs are falling behind           |
| Error rate by type        | 429, 529, mid-stream failures                   |
| Prompt cache hit rate     | A drop means cost and latency are about to rise |
| GPU utilisation           | Are the most expensive machines busy?           |

Alerts on these page engineers before users complain. **Privacy rule:** traces and logs record ids, timings, token counts and error codes, not prompt or answer text. Access to content is separate, restricted and audited.

---

## 19. Scale and failure

### 19.1 Capacity and overload

GPUs cannot scale like web servers: buying takes months, loading model weights takes minutes, and idle spare capacity is very expensive. The fleet is sized for a normal busy peak, so demand sometimes exceeds it.

**Why GPUs are scarce:** demand from every lab, cloud and company for both training and serving; one dominant designer (Nvidia, with the CUDA software ecosystem); advanced chips made almost entirely by TSMC; high-bandwidth memory (HBM) from three suppliers and limited advanced packaging; data-centre power and cooling that take years to build out. One high-end GPU costs tens of thousands of dollars; an 8-GPU server several hundred thousand.

**Overload example:** capacity ~18K answers/s, demand spikes to 25K/s.

| Strategy              | Result                                                                                                     |
|-----------------------|------------------------------------------------------------------------------------------------------------|
| Accept everything     | Queue grows by 7K jobs/s; everyone waits; everyone has a bad experience                                    |
| **Admission control** | Past a queue-wait threshold, reject new requests immediately with **529**; admitted users get normal speed |

**429 vs 529:** 429 means *you* are over *your* limit; 529 means the *system* is over *its* capacity.

Softening overload before rejecting:

- **priorities** (paid and in-progress conversations first);
- **graceful degradation** (smaller model, lower answer-length limits);
- **move flexible work** (batch jobs, evaluations) to quiet hours;
- **other regions** with spare capacity;
- **client retries with exponential backoff and jitter**, so retries don't arrive together.

Principle: overload is normal at scale; decide in advance who waits, who gets less, and who is told no.

### 19.2 Failure modes

| What fails                      | What happens                                                  | What the user sees                        |
|---------------------------------|---------------------------------------------------------------|-------------------------------------------|
| Edge PoP                        | Stops announcing the IP; next nearest PoP takes over          | Nothing, or a slightly slower start       |
| Gateway / conversation instance | Load balancer removes it; stateless, others take over         | One retry or reconnect                    |
| DB main server                  | A replica is promoted within seconds                          | A few seconds of save/load errors         |
| Relay                           | Jobs wait safely in the jobs table; restarted relay continues | Delayed start                             |
| Queue machine                   | Replicated jobs served by another copy                        | Nothing                                   |
| Worker mid-answer               | Lease expires; another worker resumes; old one fenced out     | Pause, then continues or restarts         |
| Inference copy mid-answer       | Retry on another copy, or mark m4 failed                      | Restart, or "something went wrong, retry" |
| Channel (Redis)                 | Live feed lost; answer still saved to the DB                  | Stream stalls; refresh shows the answer   |
| Tool service                    | Error result returned to the model, which works around it     | "I couldn't search, but..."               |
| User's connection               | Generation continues; reconnect reads m4 and resubscribes     | Answer is there on return                 |

Principles:

1. **No single point of failure:** every component has multiple copies.
2. **Save first, then do risky work:** prompt and job are durable before GPU work.
3. **Stateless services:** state lives in the database, so anything can be replaced.
4. **Retries need idempotency:** idempotency keys, status checks, fencing tokens.
5. **Timeouts everywhere:** one stuck dependency cannot freeze the chain.
6. **Degrade instead of failing:** titles, memory or a tool can break without breaking chat.
7. **Circuit breakers:** stop calling a failing dependency for a while to let it recover.

### 19.3 Multiple regions

Why: survive a region outage; use GPUs around the clock as traffic follows daylight; data residency laws; some latency benefit.

**State and compute are treated differently:**

- **Compute moves freely.** Workers and inference are stateless, so inference can run in any allowed region with spare GPUs.
- **State has a home.** Each user has a **home region** holding their DB shard; reads and writes go there. A copy is replicated to a backup region **asynchronously**.

```text
user (home: Asia)
  -> edge -> Asia region: gateway, conversation service, DB (home)
  -> job -> worker -> inference in any allowed region with capacity
  -> tokens back to the Asia conversation service -> user
DB replicated to a backup region in the background
```

| Trade-off                        | Detail                                                                     |
|----------------------------------|----------------------------------------------------------------------------|
| Failover may lose seconds        | Async replication means the backup may miss the last few seconds of writes |
| Moving inference loses the cache | Prompt cache lives on GPUs in one region; the router prefers staying put   |
| Residency limits placement       | EU-only customers can use only EU GPUs                                     |

---

## 20. Requirements traceability

| Requirement             | Delivered by                                                           |
|-------------------------|------------------------------------------------------------------------|
| F1 Word-by-word answers | SSE + channel                                                          |
| F2 Remembers the chat   | Server-side history rebuilt by the worker                              |
| F3 Sidebar / reopen     | Conversations + messages tables, sharded by user                       |
| F4 Edit / regenerate    | Message tree via `parent_message_id`                                   |
| F5 Stop                 | Cancel request; worker checks flag between chunks                      |
| F6 Survives drops       | m4 saved as it grows; sequence numbers; reconnect + resubscribe        |
| N1 Fast first word      | Edge, short queue, prompt cache, cache-aware routing                   |
| N2 Never lose a prompt  | One transaction (m3, m4, job) before any GPU work; outbox              |
| N3 Stay up under load   | Queue, admission control (529), priorities, multi-region, failover     |
| N4 Low cost per answer  | Batching in inference, prompt caching, model choice, cheap CPU workers |

---

## 21. Out of scope and next steps

| Topic                                  | Status                                                                                                                        |
|----------------------------------------|-------------------------------------------------------------------------------------------------------------------------------|
| Inference system internals             | Separate topic: chat template, tokenisation, prefill and KV cache, decode loop, batching, routing                             |
| Projects (shared context across chats) | Skipped in this discussion                                                                                                    |
| SSE and channels deep dive             | Parked (including replay of chunks between last DB flush and resubscribe, e.g. via a replayable stream such as Redis Streams) |
| Low-level design                       | Service interfaces, schemas, event formats, state machines in detail                                                          |
| Capstone                               | Mock system design interview                                                                                                  |

---
