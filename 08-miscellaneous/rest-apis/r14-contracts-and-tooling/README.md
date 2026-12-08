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

# R14. Contracts and Tooling

## Contents

| #      | Sub-topic                                                                                               |
| ------ | ------------------------------------------------------------------------------------------------------- |
| R14.1  | [What a contract is, and where it lives](#r141-what-a-contract-is-and-where-it-lives)                   |
| R14.2  | [OpenAPI anatomy](#r142-openapi-anatomy)                                                                |
| R14.3  | [Design-first vs code-first](#r143-design-first-vs-code-first)                                          |
| R14.4  | [Writing a spec that tools and people can use](#r144-writing-a-spec-that-tools-and-people-can-use)      |
| R14.5  | [Contract testing](#r145-contract-testing)                                                              |
| R14.6  | [Mock servers](#r146-mock-servers)                                                                      |
| R14.7  | [SDK generation](#r147-sdk-generation)                                                                  |
| R14.8  | [The contract pipeline in CI](#r148-the-contract-pipeline-in-ci)                                        |
| R14.9  | [Documentation and discovery](#r149-documentation-and-discovery)                                        |
| R14.10 | [Code: Spring Boot and Actix Web](#r1410-code-spring-boot-and-actix-web)                                |
| R14.11 | [Story: one new enum value, three broken clients](#r1411-story-one-new-enum-value-three-broken-clients) |
| -      | [Exercises](#exercises) and [Solutions](#solutions)                                                     |
| -      | [Takeaways](#takeaways)                                                                                 |

<br>

## R14.1 What a contract is, and where it lives

An API **contract** is the set of promises a provider makes to its consumers: which requests are accepted, what comes back, which errors occur, and which behaviours (idempotency, caching, limits) hold.  
A **provider** is the service that implements the API; a **consumer** is any client that calls it.  
A contract is useful only when it is **written down in a machine-readable form**, kept in one place as the **source of truth**, and **checked automatically** against both the provider's code and the consumers' expectations.

### Layers of a contract

| Layer         | What it promises                                                              | Where it is written                                      | Checked by                                       |
| ------------- | ----------------------------------------------------------------------------- | -------------------------------------------------------- | ------------------------------------------------ |
| Syntax        | Paths, methods, parameters, headers, body schemas, status codes, media types  | OpenAPI description document                             | Linting, schema validation, spec diff            |
| Semantics     | What a field means, units, defaults, ordering, side effects                   | Descriptions in the spec, guides                         | Contract tests, functional tests, review         |
| Behaviour     | Idempotency, concurrency (`ETag`), caching, pagination stability, rate limits | Spec headers plus guides (R8, R9, R13)                   | Contract tests with provider states, integration |
| Compatibility | What may change without notice, deprecation and sunset rules (R11)            | Versioning policy, changelog, `Deprecation` and `Sunset` | Spec diff in CI, usage telemetry                 |
| Service level | Availability, latency, support                                                | SLO / SLA documents (R13.8)                              | Monitoring                                       |

An **OpenAPI description document** (often just "the spec") is a JSON or YAML file that describes an HTTP API's syntax and part of its semantics.  
It is the standard machine-readable contract for REST-style APIs. Other description formats cover other styles:

| Format              | Describes                                                   | Relation to OpenAPI                                    |
| ------------------- | ----------------------------------------------------------- | ------------------------------------------------------ |
| JSON Schema 2020-12 | The shape of one JSON document                              | OpenAPI 3.1 schemas **are** JSON Schema 2020-12        |
| AsyncAPI            | Message-driven APIs (Kafka, AMQP, WebSocket channels)       | Sister format; reuses JSON Schema                      |
| Protocol Buffers    | gRPC services and messages                                  | Alternative contract for RPC (R1)                      |
| GraphQL SDL         | A GraphQL schema                                            | Alternative contract for GraphQL                       |
| Arazzo 1.0          | Multi-step workflows across operations ("create, then pay") | References operations in OpenAPI documents             |
| Overlay 1.0         | Targeted edits applied to an OpenAPI document               | Adds docs or SDK hints without editing the source spec |

### One source of truth

The contract drifts whenever two artefacts both claim to be the truth: a wiki page and the code, a hand-edited spec and annotations, a mock server's fixtures and the real service.  
Pick exactly one source and **derive** everything else from it: docs, mocks, SDKs, server interfaces, and validation in tests.

<br>

## R14.2 OpenAPI anatomy

An OpenAPI document has a small fixed top level (`openapi`, `info`, `servers`, `paths`, `components`, `security`, `tags`, `webhooks`).  
Each **path item** holds **operations** keyed by HTTP method; each operation lists parameters, a request body and responses.  
Reusable pieces live in `components` and are referenced with `$ref`.  
Version **3.1** aligned schemas fully with JSON Schema 2020-12 and is the practical target today;  
**3.2** (September 2025) adds features such as the `QUERY` method, streaming media types and hierarchical tags, but tool support lags.

### The parts

| Part              | Holds                                                                          | Notes                                                                  |
| ----------------- | ------------------------------------------------------------------------------ | ---------------------------------------------------------------------- |
| `openapi`         | Specification version, e.g. `3.1.1`                                            | Tools decide parsing rules from this                                   |
| `info`            | Title, API version, description, contact, licence                              | `info.version` is the **document's** version, not a URI version        |
| `servers`         | Base URLs, optionally templated                                                | Production, sandbox; mock servers read this too                        |
| `paths`           | Path templates such as `/v1/orders/{orderId}`                                  | Each key is a path item                                                |
| Operation         | `operationId`, `summary`, `tags`, `parameters`, `requestBody`, `responses`     | `operationId` becomes the method name in generated SDKs                |
| `parameters`      | `in: path`, `query`, `header`, `cookie`                                        | Path parameters are always `required: true`                            |
| `requestBody`     | Content keyed by media type                                                    | `required: true` when a body is mandatory                              |
| `responses`       | Keyed by status code or range (`2XX`) or `default`                             | Each has `description`, `headers`, `content`, `links`                  |
| `components`      | `schemas`, `responses`, `parameters`, `headers`, `examples`, `securitySchemes` | Shared pieces; referenced with `$ref: '#/components/schemas/Order'`    |
| `security`        | Requirements: scheme name plus scopes                                          | Top-level default, overridable per operation (`security: []` = public) |
| `webhooks` (3.1+) | Outgoing calls the provider makes to consumers                                 | Describes R10's signed webhooks                                        |
| `x-*` extensions  | Vendor fields such as `x-rate-limit-tier`                                      | Ignored by tools that do not understand them                           |

### What 3.1 changed that you will trip over

| 3.0                                | 3.1                                                                  |
| ---------------------------------- | -------------------------------------------------------------------- |
| `nullable: true`                   | `type: [string, "null"]`                                             |
| `example` (single, on schemas)     | `examples` (array, JSON Schema style); `example` deprecated          |
| `exclusiveMinimum: true` (boolean) | `exclusiveMinimum: 0` (number)                                       |
| Schemas are an extended subset     | Schemas are full JSON Schema 2020-12 (`$defs`, `const`, `if`/`then`) |
| No `webhooks`                      | Top-level `webhooks`                                                 |
| `paths` required                   | `paths` optional (a document may hold only components or webhooks)   |

Many generators and validators still handle 3.0 better than 3.1. Check each tool in your pipeline against the version you emit before standardising.

### A fragment for the running orders API

```yaml
openapi: 3.1.1
info:
  title: Orders API
  version: 2026-11-03
servers:
  - url: https://api.acme.com
security:
  - oauth2: [orders:read]
paths:
  /v1/orders/{orderId}:
    get:
      operationId: getOrder
      tags: [Orders]
      summary: Get one order
      parameters:
        - $ref: '#/components/parameters/OrderId'
      responses:
        '200':
          description: The order
          headers:
            ETag:      { $ref: '#/components/headers/ETag' }
            RateLimit: { $ref: '#/components/headers/RateLimit' }
          content:
            application/json:
              schema: { $ref: '#/components/schemas/Order' }
        '404': { $ref: '#/components/responses/NotFound' }
        '429': { $ref: '#/components/responses/TooManyRequests' }
components:
  parameters:
    OrderId:
      name: orderId
      in: path
      required: true
      schema: { type: string, pattern: '^ord_[A-Za-z0-9]{12,}$' }
  headers:
    ETag:
      description: Strong entity tag of the representation (R8, R9)
      schema: { type: string }
    RateLimit:
      description: Remaining quota and reset time (R13.4)
      schema: { type: string }
  schemas:
    Order:
      type: object
      required: [id, status, total, createdAt]
      properties:
        id:        { type: string, readOnly: true, examples: [ord_7Hq2KxP9mL3a] }
        status:    { $ref: '#/components/schemas/OrderStatus' }
        total:     { $ref: '#/components/schemas/Money' }
        note:      { type: [string, "null"], maxLength: 500 }
        createdAt: { type: string, format: date-time, readOnly: true }
    OrderStatus:
      type: string
      description: >
        Extensible. Clients must treat unknown values as "other" (R11 tolerant reader).
      examples: [pending]
      enum: [pending, paid, shipped, cancelled]
    Money:
      type: object
      required: [amountMinor, currency]
      properties:
        amountMinor: { type: integer, format: int64 }
        currency:    { type: string, pattern: '^[A-Z]{3}$' }
    Problem:
      type: object
      properties:
        type:     { type: string, format: uri }
        title:    { type: string }
        status:   { type: integer }
        detail:   { type: string }
        instance: { type: string }
  responses:
    NotFound:
      description: No order with this ID is visible to the caller
      content:
        application/problem+json:
          schema: { $ref: '#/components/schemas/Problem' }
    TooManyRequests:
      description: Rate limit exceeded
      headers:
        Retry-After: { schema: { type: integer } }
      content:
        application/problem+json:
          schema: { $ref: '#/components/schemas/Problem' }
  securitySchemes:
    oauth2:
      type: oauth2
      flows:
        clientCredentials:
          tokenUrl: https://auth.acme.com/oauth2/token
          scopes:
            orders:read: Read orders
            orders:write: Create and change orders
```

The `enum` with an "extensible" description is a compromise: JSON Schema has no "open enum", so validators and generators treat `enum` as closed. R14.7 and the story in R14.11 show what that costs.

<br>

## R14.3 Design-first vs code-first

**Design-first** (also called spec-first or API-first) means the OpenAPI document is written and reviewed before any code, and server interfaces, clients and mocks are generated from it.  
**Code-first** means the code (controllers and annotations) is the source, and the spec is generated from it at build time. Both work; what fails is treating the spec as documentation nobody checks.  
Choose design-first when consumers outside the team depend on the API; choose code-first for internal APIs with one owning team, and in both cases **commit the spec, diff it in CI, and validate the running service against it**.

```mermaid
flowchart LR
    subgraph DF["Design-first"]
        D1["Write and review openapi.yaml"] --> D2["Generate server interfaces"]
        D1 --> D3["Mock server and SDKs"]
        D2 --> D4["Implement handlers"]
        D4 --> D5["Validate responses against the spec in tests"]
    end
    subgraph CF["Code-first"]
        C1["Write controllers and annotations"] --> C2["Generate openapi.json at build"]
        C2 --> C3["Commit and diff the generated spec in CI"]
        C3 --> C4["Mock server and SDKs from the committed spec"]
    end
```

### Comparison

| Aspect                     | Design-first                                                         | Code-first                                                                    |
| -------------------------- | -------------------------------------------------------------------- | ----------------------------------------------------------------------------- |
| Source of truth            | The spec file                                                        | The code; the spec is a build output                                          |
| Review happens on          | The spec, before implementation                                      | Code, plus the generated spec diff                                            |
| Parallel work              | Consumers start on mocks on day one                                  | Consumers wait for a build that emits the spec                                |
| Drift risk                 | Code diverges from spec unless interfaces are generated or validated | Annotations diverge from behaviour (documented `404` that never occurs)       |
| Spec quality               | Deliberate; reuses components; good descriptions                     | Mirrors code structure; often weak descriptions and duplicated schemas        |
| Developer friction         | Codegen setup; generated interfaces can feel rigid                   | Low; annotations next to code                                                 |
| Language-specific features | None leak into the contract                                          | Framework types can leak (`Page<T>` shapes, Java class names as schema names) |
| Best fit                   | Public and partner APIs, multi-team platforms, API products          | Internal services with one owning team, fast-moving prototypes                |

### Hybrids that work

- **Design-first with generated interfaces.** The spec generates a Java interface per tag; controllers implement it.  
  The compiler then fails if a handler's signature no longer matches the spec. This is the strongest drift guard on Spring Boot.

- **Code-first with a committed snapshot.** The build regenerates the spec and a test fails if it differs from the committed `openapi.json`.  
  The pull request then shows the contract change next to the code change, and the same file feeds `oasdiff` (R11.10).

- **Design-first for the shape, code-first for the details.** Agree the resource model and error catalogue in a short spec, then implement code-first and diff the generated output against the agreed design.  
  Useful on stacks where server generation is weak (Actix, see R14.10).

### Questions that decide it

1. Who consumes the API, and can they change when you change? External or many consumers: design-first.

2. Do consumers need to start before the provider exists? Yes: design-first with a mock server.

3. Does a good server generator exist for your stack? Spring Boot: yes (`openapi-generator`, `spring` generator). Actix Web: not really;  
  Rust has good **client** generators but server generation targets other frameworks.

4. Will someone own the spec as a product artefact (style guide, reviews)? If not, design-first decays into a stale file; prefer code-first with a snapshot.

<br>

## R14.4 Writing a spec that tools and people can use

A spec is consumed by generators, validators, mock servers and people.  
Generators need stable `operationId`s, named reusable schemas, explicit `required` lists and unambiguous polymorphism; people need descriptions, examples and every response (errors included) documented.  
Enforce this with a **linter** (a tool that checks the spec against rules), such as Spectral, Redocly CLI or Vacuum, running a house ruleset in CI.

### Rules that pay off

| Rule                                                               | Why                                                                                 |
| ------------------------------------------------------------------ | ----------------------------------------------------------------------------------- |
| Every operation has a unique, verb-first `operationId`             | It becomes the SDK method name; changing it is a breaking change for SDK users      |
| Schemas are named components, not inline                           | Generators create `InlineResponse200` for inline objects                            |
| `required` lists are explicit and correct                          | Generators make non-required fields optional (`Optional`, `Option<T>`, `?`)         |
| Optional vs nullable is deliberate (R6 tri-state)                  | `required` = may be absent; `type: [x, "null"]` = may be `null`                     |
| Every error response is documented with `application/problem+json` | Consumers handle documented errors; generators create typed error classes           |
| Headers that matter are documented                                 | `ETag`, `Location`, `RateLimit`, `Retry-After`, `Idempotency-Key`, `Deprecation`    |
| IDs are strings with a pattern                                     | Integer IDs leak sequence and overflow JavaScript numbers (R5)                      |
| `readOnly` / `writeOnly` on server-set and secret fields           | One schema serves request and response; generators and validators respect them      |
| `additionalProperties` left open on responses                      | Closed schemas make generated clients reject new fields, defeating tolerant readers |
| Polymorphism uses `oneOf` plus `discriminator` with a mapping      | Without a discriminator many generators produce untyped `Object`                    |
| Examples are real and validate against their schema                | Mock servers return them; bad examples become bad mocks                             |
| Pagination, sorting, filtering use shared parameter components     | Consistent across operations; SDK pagination helpers rely on it                     |
| Security requirements are per operation where they differ          | Generated clients attach tokens; docs show required scopes                          |
| `deprecated: true` on operations, parameters and properties        | Docs strike them through; SDKs emit deprecation warnings (R11)                      |

### A Spectral ruleset

```yaml
# .spectral.yaml
extends: ["spectral:oas"]
rules:
  operation-operationId: error
  operation-description: warn
  oas3-unused-component: warn

  error-responses-use-problem-json:
    description: 4xx and 5xx responses must use application/problem+json (R7)
    severity: error
    given: "$.paths[*][*].responses[?(@property.match(/^[45]/))].content"
    then:
      field: application/problem+json
      function: truthy

  paths-kebab-case-and-versioned:
    description: Paths are /v{n}/kebab-case segments (R5, R11)
    severity: error
    given: "$.paths"
    then:
      field: "@key"
      function: pattern
      functionOptions:
        match: "^/v[0-9]+(/([a-z0-9-]+|\\{[a-zA-Z]+\\}))*$"

  no-integer-ids:
    description: Fields named id are strings (R5)
    severity: error
    given: "$..properties.id"
    then:
      field: type
      function: pattern
      functionOptions:
        match: "string"
```

Rulesets are where an organisation's API style guide becomes enforceable.  
Start with a few rules that encode decisions you have already made (R5 to R13), fail the build on errors, and report warnings without failing.

<br>

## R14.5 Contract testing

A **contract test** checks that a provider and a consumer agree on the messages between them, without running both together in a shared environment.  
There are three families: **schema conformance** (the provider's real responses validate against the spec),  
**consumer-driven contracts** (each consumer records the interactions it relies on, and the provider replays them;  

Pact is the common tool), and **provider-driven contracts** (the provider writes contracts that generate both its own tests and stubs for consumers; Spring Cloud Contract).  
Contract tests replace most end-to-end integration tests, which are slow, flaky and need every service deployed at once.

### Why not just end-to-end tests

An **end-to-end test** deploys the consumer, the provider and their dependencies together and runs real requests through them. With 20 services, every test needs 20 correct deployments.  
Failures are hard to attribute, environments are shared and contended, and the feedback arrives after merge.  
Contract tests check each side alone, in its own build, in seconds.

### The families

| Family                        | Who writes the expectation        | Artefact                                    | Checks                                                      | Tools                                                       |
| ----------------------------- | --------------------------------- | ------------------------------------------- | ----------------------------------------------------------- | ----------------------------------------------------------- |
| Schema conformance (provider) | Spec author                       | OpenAPI document                            | Provider's responses match the spec                         | swagger-request-validator, Schemathesis, Dredd, Prism proxy |
| Schema conformance (consumer) | Spec author                       | OpenAPI document                            | Consumer's requests match the spec                          | Prism mock with validation, generated clients               |
| Consumer-driven contracts     | Each consumer, from its own code  | Pact file (JSON) per consumer-provider pair | Provider satisfies exactly what each consumer uses          | Pact (JVM, Rust, JS, Go, .NET), Pact Broker or PactFlow     |
| Bi-directional                | Consumer pacts plus provider spec | Pact files and the provider's OpenAPI       | Pacts are a subset of the spec; spec is verified separately | PactFlow (commercial)                                       |
| Provider-driven contracts     | Provider team                     | Contract files (YAML, Groovy, Java DSL)     | Generated provider tests; generated stubs for consumers     | Spring Cloud Contract                                       |
| Property-based (fuzzing)      | Generated from the spec           | OpenAPI document                            | No `5xx`, responses conform, for many generated inputs      | Schemathesis                                                |

### Consumer-driven contracts with Pact

Terms first:

- A **pact** (or pact file) is a JSON file listing **interactions**: each is one request the consumer sends and the minimal response it needs.

- A **mock provider** is a local HTTP server, started by the consumer's test, that replies according to the interactions and records what was called.

- A **provider state** is a named precondition such as "order ord_123 exists". The consumer names it; the provider's test code sets it up before replaying the interaction.

- The **Pact Broker** is a service that stores pacts and verification results, tagged with versions, branches and environments.

- **can-i-deploy** is a broker query: "is this version of this service compatible with every version currently deployed in the target environment?"

```mermaid
sequenceDiagram
    participant CT as Consumer test
    participant MP as Mock provider
    participant B as Pact Broker
    participant PV as Provider verification
    participant CD as Deploy step
    CT->>MP: Declare interactions with provider states
    CT->>MP: Run consumer code against the mock
    MP-->>CT: Responses from the interactions
    CT->>B: Publish pact for consumer version and branch
    B->>PV: Webhook, verify the new pact
    PV->>PV: Set provider state, replay each request, compare responses
    PV->>B: Publish verification result for provider version
    CD->>B: can-i-deploy consumer version to production
    B-->>CD: Yes only if verified against the deployed provider
```

### Rules for good pacts

| Rule                                                          | Why                                                                                             |
| ------------------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| Include only fields the consumer reads                        | The provider stays free to change everything else; this is what makes the contract precise      |
| Use type and regex **matchers**, not exact values             | `"total.amountMinor"` is "an integer", not `4999`; exact values make tests brittle              |
| Test the contract, not the provider's business logic          | "Refund over the limit returns `422`" belongs in provider unit tests; the pact checks the shape |
| Provider states describe data, not steps                      | "order ord_123 exists and is paid", not "call POST then PATCH"                                  |
| Exercise the consumer's real client code                      | Otherwise the pact describes requests the consumer does not actually send                       |
| Cover each error the consumer handles differently             | `404`, `409`, `422` with the problem `type` the consumer branches on                            |
| Verify pacts from deployed consumer versions, not only `main` | A provider change must not break the mobile app version still in users' hands                   |
| Gate deploys with `can-i-deploy` and record deployments       | The broker must know what runs where to answer compatibility questions                          |

### When consumer-driven contracts fit

They fit when the consumers are **known and cooperative**: internal services, your own web and mobile apps, close partners.  
They do not fit a public API with thousands of unknown consumers; there, the spec is the contract, enforced by schema conformance, `oasdiff` and the compatibility rules of R11.

<br>

## R14.6 Mock servers

A **mock server** is a stand-in HTTP server that answers requests from a contract instead of real logic.  
It lets consumers build and test before the provider exists, isolates consumer tests from slow or costly dependencies, and can back a public **sandbox**.  
Generate mocks from the contract (spec or pacts) rather than hand-writing fixtures, or they drift.

### Kinds

| Kind                   | Source of responses                                     | Tools                                         | Use                                                                |
| ---------------------- | ------------------------------------------------------- | --------------------------------------------- | ------------------------------------------------------------------ |
| Static, spec-driven    | `examples` in the OpenAPI document                      | Prism (`prism mock`), Microcks                | Front-end work before the backend exists; docs "try it"            |
| Dynamic, spec-driven   | Data generated from schemas                             | Prism `--dynamic`, Microcks                   | Load-free exploration; shakes out clients that assume fixed values |
| Validating proxy       | The real service, with traffic checked against the spec | Prism `proxy`                                 | Finds drift between spec and implementation in staging             |
| Stubbed from contracts | Pact interactions or Spring Cloud Contract stubs        | Pact stub server, WireMock stubs from SCC     | Consumer integration tests that match what the provider verified   |
| Programmable stubs     | Hand-written request matchers                           | WireMock, MockServer, `wiremock` (Rust crate) | Edge cases: timeouts, malformed bodies, `503` with `Retry-After`   |
| Sandbox environment    | A real deployment with fake money and fake partners     | Your own service in a test mode               | Partner integration; webhooks; full flows                          |

### What mocks cannot tell you

- They return what the contract says, so they cannot find **semantic** errors (wrong totals, wrong state transitions).
- Static mocks do not model state: a `POST` does not make the next `GET` return the new resource.
- They do not reproduce real latency, rate limits or partial failures unless you program them to. R13's resilience code should be tested against programmable stubs that inject delays and `503`s.

<br>

## R14.7 SDK generation

An **SDK** (software development kit) here means a client library for one language that wraps the HTTP API in typed methods.  
Generators turn the spec into SDKs (OpenAPI Generator, Microsoft Kiota, `progenitor` for Rust; commercial: Speakeasy, Stainless, Fern).  
A generated SDK is only as good as the spec and generator settings: it must tolerate unknown fields and enum values, surface problem details as typed errors, send idempotency keys and retry safely, and paginate.  
Version the SDK with semantic versioning, independent of the API version.

### What a production SDK must handle

| Concern             | Requirement                                                                       | Typical generator default                                   |
| ------------------- | --------------------------------------------------------------------------------- | ----------------------------------------------------------- |
| Unknown fields      | Ignore them                                                                       | Varies; some fail on unknown properties                     |
| Unknown enum values | Map to an `UNKNOWN` / `Other(String)` variant, never throw                        | Often throws (Java, Rust `serde` without `#[serde(other)]`) |
| Errors              | Typed exceptions or results carrying the problem `type`, `status`, extensions     | Generic HTTP error with raw body                            |
| Retries             | Retry idempotent requests and `POST` with `Idempotency-Key`; honour `Retry-After` | Usually none                                                |
| Idempotency keys    | Generate one per logical operation and reuse it across retries (R8)               | None                                                        |
| Timeouts            | Sensible defaults, configurable per call (R13.9)                                  | Often infinite                                              |
| Pagination          | Iterator or stream over cursor pages                                              | Single page methods only                                    |
| Authentication      | Token provider hook with refresh                                                  | Static token                                                |
| Telemetry           | `User-Agent` with SDK name and version; `traceparent` propagation                 | Generator name only                                         |
| Deprecation         | Log `Deprecation` and `Sunset` headers once (R11)                                 | Ignored                                                     |

### Versioning and release

- The SDK has its own semver. A new optional field in the API is a **minor** SDK release; a renamed `operationId` or a type change in generated code is a **major** SDK release even if the HTTP contract did not break.

- Pin the generator version. Upgrading a generator can rename classes and methods, which breaks SDK users with no API change at all.

- Keep a thin **hand-written layer** (retries, pagination, auth, error mapping) over the generated core, or use an Overlay document to add generator hints without editing the source spec.

- Regenerate, test and publish SDKs from CI on every released spec change, with a changelog derived from the spec diff.

### Generators by language (examples)

| Language   | Generators                                                                       | Notes                                                            |
| ---------- | -------------------------------------------------------------------------------- | ---------------------------------------------------------------- |
| Java       | OpenAPI Generator (`java`, with `native`, `restclient` or `webclient` libraries) | Set enum unknown-default options before shipping                 |
| TypeScript | OpenAPI Generator (`typescript-fetch`), Kiota, `openapi-typescript`              | `openapi-typescript` emits types only; pair with a small fetcher |
| Rust       | `progenitor` (Oxide), OpenAPI Generator (`rust`)                                 | Check OpenAPI 3.1 support in the version you use                 |
| Many       | Speakeasy, Stainless, Fern (commercial)                                          | Built-in retries, pagination, typed errors, release automation   |

<br>

## R14.8 The contract pipeline in CI

The contract is checked at every stage: lint the spec, diff it against the released version, verify that code and spec agree, verify consumer pacts, fuzz the running service, and gate deployment on compatibility.  
Docs, mocks and SDKs are published from the same commit, so they never disagree with what is deployed.

```mermaid
flowchart TD
    PR["Pull request changes code or spec"] --> L["Lint spec with house ruleset"]
    L --> DIFF["oasdiff against the released spec, fail on breaking"]
    DIFF --> AGREE["Code and spec agree: generated interfaces compile or snapshot test passes"]
    AGREE --> CONF["Responses validated against the spec in integration tests"]
    CONF --> PACT["Verify consumer pacts from main and deployed versions"]
    PACT --> FUZZ["Schemathesis against a test deployment"]
    FUZZ --> MERGE["Merge"]
    MERGE --> CID["can-i-deploy to production"]
    CID --> DEP["Deploy and record deployment in the broker"]
    DEP --> PUB["Publish docs, mock server, SDKs from the same spec"]
```

### What blocks what

| Check                                            | Blocks                                   | Why there                                                                |
| ------------------------------------------------ | ---------------------------------------- | ------------------------------------------------------------------------ |
| Lint errors                                      | Merge                                    | Cheap; style decisions are already made                                  |
| Breaking diff without an approved label          | Merge                                    | Breaks are policy decisions (R11), not accidents                         |
| Code-spec disagreement                           | Merge                                    | The contract must describe what ships                                    |
| Pact verification failure                        | Merge                                    | A known consumer would break                                             |
| Fuzzing finds a `5xx` or non-conforming response | Merge (or ticket, for existing findings) | New findings are regressions                                             |
| `can-i-deploy` says no                           | Deployment                               | Compatibility depends on what is deployed now, which changes after merge |

### Commands (illustrative)

```bash
# Lint
npx @stoplight/spectral-cli lint openapi.yaml --ruleset .spectral.yaml --fail-severity error

# Breaking-change diff against the last released spec
oasdiff breaking released/openapi.yaml openapi.yaml --fail-on ERR

# Property-based testing of a running test deployment
schemathesis run http://localhost:8080/openapi.json

# Consumer side: publish pacts with version and branch
pact-broker publish target/pacts --consumer-app-version "$GIT_SHA" --branch "$GIT_BRANCH"

# Before deploying either side
pact-broker can-i-deploy --pacticipant orders-api --version "$GIT_SHA" --to-environment production

# After deploying
pact-broker record-deployment --pacticipant orders-api --version "$GIT_SHA" --environment production

# Mock server for consumers
npx @stoplight/prism-cli mock openapi.yaml --port 4010

# SDK generation
npx @openapitools/openapi-generator-cli generate -i openapi.yaml -g typescript-fetch -o sdk/typescript
```

Flags change between tool versions; pin the versions in CI and check each command's help output when upgrading.

<br>

## R14.9 Documentation and discovery

Reference documentation is generated from the spec (Swagger UI, Redoc, Scalar).  
Reference docs alone are not enough: consumers also need guides for authentication, errors, pagination, idempotency, rate limits, versioning and a changelog.  
Make the spec itself discoverable: serve it from the API (`/openapi.json`), link it from the API root with `service-desc` (R12), list it in an internal catalogue, and for public APIs consider the `/.well-known/api-catalog` URI defined by RFC 9727.

### What consumers need

| Document                 | Content                                                                  | Generated or written                     |
| ------------------------ | ------------------------------------------------------------------------ | ---------------------------------------- |
| API reference            | Every operation, schema, example, error                                  | Generated from spec                      |
| Getting started          | Get credentials, make the first call, read the response                  | Written                                  |
| Concepts                 | Resource model, lifecycles and state machines, IDs, money, time          | Written                                  |
| Cross-cutting guides     | Auth (R10), errors (R7), pagination (R6), idempotency (R8), limits (R13) | Written, linked from the spec            |
| Changelog                | Every change, with dates and migration notes                             | Written, seeded from `oasdiff changelog` |
| Deprecations and sunsets | What is going away and when (R11)                                        | Written, mirrors headers                 |
| SDK docs                 | Install, configure, retries, pagination per language                     | Generated plus written                   |
| Sandbox and test data    | Test cards, test accounts, webhook replay                                | Written                                  |

### Serving the spec

- Serve the exact spec the running version was built from, at a stable path such as `/openapi.json`, with `Content-Type: application/vnd.oai.openapi+json` (or `application/json`) and caching headers (R9).

- Decide whether it is public. An internal API's spec reveals admin routes and internal fields; exclude internal operations with tags or a separate document rather than relying on obscurity.

- For a portfolio of internal APIs, register each spec in a catalogue (Backstage and similar developer portals) with owner, lifecycle stage and consumers.

<br>

## R14.10 Code: Spring Boot and Actix Web

### Spring Boot

**Code-first with springdoc-openapi**

```xml
<dependency>
  <groupId>org.springdoc</groupId>
  <artifactId>springdoc-openapi-starter-webmvc-ui</artifactId>
  <!-- 2.x for Spring Boot 3; check the matching line for your Boot version -->
</dependency>
```

```properties
springdoc.api-docs.path=/openapi.json
springdoc.api-docs.version=openapi_3_1
springdoc.swagger-ui.path=/docs
springdoc.default-produces-media-type=application/json
```

```java
@Configuration
class OpenApiConfig {
    @Bean
    OpenAPI ordersApi() {
        return new OpenAPI()
            .info(new Info().title("Orders API").version("2026-11-03"))
            .components(new Components().addSecuritySchemes("oauth2", new SecurityScheme()
                .type(SecurityScheme.Type.OAUTH2)
                .flows(new OAuthFlows().clientCredentials(new OAuthFlow()
                    .tokenUrl("https://auth.acme.com/oauth2/token")
                    .scopes(new Scopes().addString("orders:read", "Read orders")
                                        .addString("orders:write", "Create and change orders"))))))
            .addSecurityItem(new SecurityRequirement().addList("oauth2", "orders:read"));
    }
}

@RestController
@RequestMapping("/v1/orders")
@Tag(name = "Orders")
class OrderController {

    @Operation(operationId = "getOrder", summary = "Get one order")
    @ApiResponse(responseCode = "200", description = "The order",
        headers = @Header(name = "ETag", description = "Strong entity tag", schema = @Schema(type = "string")))
    @ApiResponse(responseCode = "404", description = "No order with this ID is visible to the caller",
        content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @GetMapping("/{orderId}")
    ResponseEntity<OrderDto> get(@PathVariable @Parameter(example = "ord_7Hq2KxP9mL3a") String orderId) { /* ... */ }
}

@Schema(name = "Order")
record OrderDto(
    @Schema(accessMode = Schema.AccessMode.READ_ONLY, example = "ord_7Hq2KxP9mL3a") String id,
    OrderStatus status,
    MoneyDto total,
    @Schema(nullable = true, maxLength = 500) String note,
    @Schema(accessMode = Schema.AccessMode.READ_ONLY) Instant createdAt) {}
```

Annotations document; they do not enforce. A `@ApiResponse(404)` stays in the spec after the code stops returning `404`.  
The snapshot test and response validation below close that gap.

**Snapshot test: the committed spec must equal the generated one**

```java
@SpringBootTest
@AutoConfigureMockMvc
class OpenApiSnapshotTest {
    @Autowired MockMvc mvc;

    @Test
    void specMatchesCommittedSnapshot() throws Exception {
        String generated = mvc.perform(get("/openapi.json")).andReturn().getResponse().getContentAsString();
        Path committed = Path.of("src/main/resources/openapi/openapi.json");
        if (Boolean.getBoolean("updateSpec")) Files.writeString(committed, pretty(generated));   // pretty-print with Jackson for readable diffs
        JSONAssert.assertEquals(Files.readString(committed), generated, JSONCompareMode.STRICT);
    }
}
```

Run with `-DupdateSpec=true` to accept a change on purpose; the pull request then shows the spec diff, and `oasdiff` classifies it.

**Design-first: generate interfaces, implement them**

```xml
<plugin>
  <groupId>org.openapitools</groupId>
  <artifactId>openapi-generator-maven-plugin</artifactId>
  <executions>
    <execution>
      <goals><goal>generate</goal></goals>
      <configuration>
        <inputSpec>${project.basedir}/src/main/resources/openapi/openapi.yaml</inputSpec>
        <generatorName>spring</generatorName>
        <apiPackage>com.acme.orders.api</apiPackage>
        <modelPackage>com.acme.orders.api.model</modelPackage>
        <configOptions>
          <interfaceOnly>true</interfaceOnly>
          <useSpringBoot3>true</useSpringBoot3>
          <useTags>true</useTags>
          <openApiNullable>true</openApiNullable>       <!-- JsonNullable for tri-state fields (R6) -->
          <skipDefaultInterface>true</skipDefaultInterface>
        </configOptions>
      </configuration>
    </execution>
  </executions>
</plugin>
```

```java
@RestController
class OrdersController implements OrdersApi {                  // generated from the "Orders" tag
    private final OrderService orders;
    OrdersController(OrderService orders) { this.orders = orders; }

    @Override
    public ResponseEntity<Order> getOrder(String orderId) {     // signature fixed by the spec
        var o = orders.get(orderId);
        return ResponseEntity.ok().eTag(o.etag()).body(OrderMapper.toApi(o));
    }
}
```

If the spec renames a parameter, adds a required one or changes a type, this class stops compiling.  
Keep generated models at the edge: map them to domain types in one place so generator upgrades do not ripple through the service.

**Response validation in tests (Atlassian swagger-request-validator)**

```java
import static com.atlassian.oai.validator.mockmvc.OpenApiValidationMatchers.openApi;

mvc.perform(get("/v1/orders/ord_7Hq2KxP9mL3a").accept(MediaType.APPLICATION_JSON))
   .andExpect(status().isOk())
   .andExpect(openApi().isValid("openapi/openapi.yaml"));       // request and response checked against the spec
```

Check the validator's OpenAPI 3.1 support in your version; it is strongest on 3.0.

**Consumer pact (Pact JVM, JUnit 5)**

```java
@ExtendWith(PactConsumerTestExt.class)
@PactTestFor(providerName = "orders-api")
class OrdersClientPactTest {

    @Pact(consumer = "checkout-web")
    V4Pact existingOrder(PactDslWithProvider builder) {
        PactDslJsonBody body = new PactDslJsonBody()
            .stringType("id", "ord_7Hq2KxP9mL3a")
            .stringMatcher("status", "pending|paid|shipped|cancelled", "paid");
        body.object("total")
            .integerType("amountMinor", 49999)
            .stringMatcher("currency", "[A-Z]{3}", "INR")
            .closeObject();

        return builder
            .given("order ord_7Hq2KxP9mL3a exists and is paid")
            .uponReceiving("get an existing order")
                .method("GET").path("/v1/orders/ord_7Hq2KxP9mL3a")
                .headers("Accept", "application/json")
            .willRespondWith()
                .status(200)
                .body(body)
            .toPact(V4Pact.class);
    }

    @Test
    @PactTestFor(pactMethod = "existingOrder")
    void readsAnOrder(MockServer server) {
        var client = new OrdersClient(RestClient.create(server.getUrl()));   // the real client code
        assertThat(client.get("ord_7Hq2KxP9mL3a").status()).isEqualTo(OrderStatus.PAID);
    }
}
```

The body lists only the three fields `checkout-web` reads. The provider can add fields or change `note` without touching this consumer.

**Provider verification**

```java
@Provider("orders-api")
@PactBroker                                                    // broker URL and token from system properties
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrdersProviderPactTest {
    @LocalServerPort int port;
    @MockitoBean OrderRepository repository;                   // provider states control data, not HTTP

    @BeforeEach
    void target(PactVerificationContext context) {
        context.setTarget(new HttpTestTarget("localhost", port));
    }

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider.class)
    void verify(PactVerificationContext context) {
        context.verifyInteraction();
    }

    @State("order ord_7Hq2KxP9mL3a exists and is paid")
    void paidOrder() {
        when(repository.findById("ord_7Hq2KxP9mL3a")).thenReturn(Optional.of(Orders.paid("ord_7Hq2KxP9mL3a")));
    }
}
```

Mock below the web layer (repository or downstream clients), so serialization, validation, error mapping and filters are part of what is verified.  
Authentication in verification: either a test security configuration or a request filter that adds a valid test token.

**Provider-driven alternative: Spring Cloud Contract**

```yaml
# src/test/resources/contracts/orders/get_existing_order.yml
request:
  method: GET
  url: /v1/orders/ord_7Hq2KxP9mL3a
  headers: { Accept: application/json }
response:
  status: 200
  headers: { Content-Type: application/json }
  body:
    id: ord_7Hq2KxP9mL3a
    status: paid
    total: { amountMinor: 49999, currency: INR }
  matchers:
    body:
      - path: $.total.amountMinor
        type: by_type
```

The build generates a provider test from each contract and publishes a WireMock **stubs jar** that consumers load with `@AutoConfigureStubRunner`.  
The provider owns the contracts, so it fits teams where the provider leads and consumers are Spring-based.

### Actix Web

**Code-first with `utoipa` (generates OpenAPI 3.1)**

```rust
use actix_web::{get, web, HttpResponse};
use utoipa::{Modify, OpenApi, ToSchema};
use utoipa::openapi::security::{ClientCredentials, Flow, OAuth2, Scopes, SecurityScheme};

#[derive(serde::Serialize, ToSchema)]
#[serde(rename_all = "camelCase")]
#[schema(as = Order)]
pub struct OrderDto {
    #[schema(read_only, example = "ord_7Hq2KxP9mL3a")]
    pub id: String,
    pub status: OrderStatus,
    pub total: Money,
    #[schema(max_length = 500)]
    pub note: Option<String>,                                  // emitted as type: [string, "null"]
    #[schema(read_only)]
    pub created_at: chrono::DateTime<chrono::Utc>,
}

#[derive(serde::Serialize, serde::Deserialize, ToSchema)]
#[serde(rename_all = "lowercase")]
pub enum OrderStatus { Pending, Paid, Shipped, Cancelled }

#[utoipa::path(
    get,
    path = "/v1/orders/{orderId}",
    operation_id = "getOrder",
    tag = "Orders",
    params(("orderId" = String, Path, description = "Order ID", example = "ord_7Hq2KxP9mL3a")),
    responses(
        (status = 200, description = "The order", body = OrderDto,
            headers(("ETag" = String, description = "Strong entity tag"))),
        (status = 404, description = "No order with this ID is visible to the caller",
            body = Problem, content_type = "application/problem+json"),
    ),
    security(("oauth2" = ["orders:read"]))
)]
#[get("/v1/orders/{orderId}")]
async fn get_order(path: web::Path<String>, svc: web::Data<OrderService>) -> Result<HttpResponse, ApiError> {
    // ...
}

#[derive(OpenApi)]
#[openapi(
    info(title = "Orders API", version = "2026-11-03"),
    paths(get_order),
    components(schemas(OrderDto, OrderStatus, Money, Problem)),
    modifiers(&OAuth2Scheme),
    tags((name = "Orders"))
)]
pub struct ApiDoc;

struct OAuth2Scheme;
impl Modify for OAuth2Scheme {
    fn modify(&self, api: &mut utoipa::openapi::OpenApi) {
        let flow = Flow::ClientCredentials(ClientCredentials::new(
            "https://auth.acme.com/oauth2/token",
            Scopes::from_iter([("orders:read", "Read orders"), ("orders:write", "Create and change orders")]),
        ));
        api.components.get_or_insert_with(Default::default)
            .add_security_scheme("oauth2", SecurityScheme::OAuth2(OAuth2::new([flow])));
    }
}

// Serve it:  .route("/openapi.json", web::get().to(|| async { HttpResponse::Ok().json(ApiDoc::openapi()) }))
// Docs UI:   utoipa-swagger-ui, utoipa-redoc or utoipa-scalar crates.
```

The `#[utoipa::path]` attribute repeats the route.  
Keep them adjacent, or use `utoipa-actix-web`, which collects paths from the registered services and removes the duplication.

**Snapshot test**

```rust
#[test]
fn openapi_matches_committed_snapshot() {
    let generated = ApiDoc::openapi().to_pretty_json().unwrap();
    let path = concat!(env!("CARGO_MANIFEST_DIR"), "/openapi/openapi.json");
    if std::env::var("UPDATE_SPEC").is_ok() {
        std::fs::write(path, &generated).unwrap();
    }
    let committed = std::fs::read_to_string(path).unwrap();
    assert_eq!(committed, generated, "spec changed: run with UPDATE_SPEC=1 and review the diff");
}
```

**Design-first on Rust**

Server generation for Actix is weak: OpenAPI Generator's Rust server generators target other frameworks.  
The workable pattern is to agree the spec first, implement with `utoipa`, and run `oasdiff` between the agreed spec and the generated snapshot in CI, failing on any difference that was not approved.  
For **clients**, `progenitor` generates a typed async `reqwest` client from a spec:

```rust
// In the consuming crate; generates a Client with one method per operationId.
progenitor::generate_api!(spec = "openapi/orders.json", interface = Builder);

// let order = client.get_order().order_id("ord_7Hq2KxP9mL3a").send().await?;
```

Check which OpenAPI versions your `progenitor` release accepts; convert 3.1 to 3.0 in the build if needed.

**Tolerant enums for consumers**

```rust
#[derive(serde::Deserialize, Debug, PartialEq)]
#[serde(rename_all = "lowercase")]
pub enum OrderStatus {
    Pending, Paid, Shipped, Cancelled,
    #[serde(other)]
    Unknown,                                                   // a new server value does not fail deserialization
}
```

**Consumer pact (`pact_consumer`)**

```rust
use pact_consumer::prelude::*;
use serde_json::json;

#[tokio::test(flavor = "multi_thread")]
async fn get_order_contract() {
    let server = PactBuilder::new("fulfilment-worker", "orders-api")
        .interaction("get an existing order", "", |mut i| {
            i.given("order ord_7Hq2KxP9mL3a exists and is paid");
            i.request.get().path("/v1/orders/ord_7Hq2KxP9mL3a").header("Accept", "application/json");
            i.response.ok().json_body(json_pattern!({
                "id": like!("ord_7Hq2KxP9mL3a"),
                "status": term!("^(pending|paid|shipped|cancelled)$", "paid"),
                "total": { "amountMinor": like!(49999), "currency": term!("^[A-Z]{3}$", "INR") }
            }));
            i
        })
        .start_mock_server_async(None, None)
        .await;

    let client = OrdersClient::new(server.url().as_str());       // the real client code
    let order = client.get_order("ord_7Hq2KxP9mL3a").await.unwrap();
    assert_eq!(order.status, OrderStatus::Paid);
}                                                               // pact file written to target/pacts on success
```

`pact_consumer` signatures change between releases (the `start_mock_server*` arguments in particular); pin the version and check its docs.

**Provider verification with provider states**

```rust
#[derive(serde::Deserialize)]
struct StateChange { state: String, action: Option<String> }      // action: "setup" or "teardown"

// Registered only when the binary runs with the test profile, never in production.
#[post("/_pact/provider-states")]
async fn provider_state(body: web::Json<StateChange>, db: web::Data<TestDb>) -> HttpResponse {
    if body.action.as_deref() != Some("teardown") {
        match body.state.as_str() {
            "order ord_7Hq2KxP9mL3a exists and is paid" => db.insert_paid_order("ord_7Hq2KxP9mL3a").await,
            _ => {}
        }
    }
    HttpResponse::Ok().finish()
}
```

```bash
pact_verifier_cli \
  --hostname localhost --port 8080 \
  --provider-name orders-api \
  --broker-url "$PACT_BROKER_URL" --token "$PACT_BROKER_TOKEN" \
  --state-change-url http://localhost:8080/_pact/provider-states \
  --publish --provider-version "$GIT_SHA" --provider-branch "$GIT_BRANCH"
```

<br>

## R14.11 Story: one new enum value, three broken clients

An orders platform with a web app, an Android app and a partner integration. The team ships a feature: orders can now be `on_hold` while fraud checks run.

| Step | Event                                                                                                                                                                                                       | What went wrong or right                                                                                       | Control       |
| ---- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------- | ------------- |
| 01   | Backend adds `on_hold` to `OrderStatus` and deploys; `oasdiff` reports "enum value added" without failing the build                                                                                         | Adding a response enum value is compatible on paper but breaks strict clients (R11)                            | R11.10, R14.8 |
| 02   | Android app, built on an SDK generated with default settings, throws on `on_hold`; order history screen crashes                                                                                             | Generator default: closed enums, no unknown-value fallback                                                     | R14.7         |
| 03   | Partner's Java client maps the field to a Java `enum` and returns `500` to its own users                                                                                                                    | Partner never told that enums are extensible; spec said so only in prose                                       | R14.4         |
| 04   | Web app shows "on_hold" raw but keeps working                                                                                                                                                               | It treated `status` as a string with known display values                                                      | R11.3         |
| 05   | Rollback; fraud holds stored as `pending` with a flag until clients are fixed                                                                                                                               | Expand-contract (R11): add `holdReason` first, new status later                                                | R11.4         |
| 06   | Fixes: SDK regenerated with unknown-enum fallback; Android pact gains an interaction with an unrecognised status; `oasdiff` rule for response enum additions raised to error and gated on an approval label | Contract tests now encode the tolerance consumers promised; risky-but-compatible changes need a human decision | R14.5, R14.8  |
| 07   | Six weeks later, `can-i-deploy` confirms every deployed Android version handles unknown statuses; `on_hold` ships                                                                                           | Compatibility decided from what is deployed, not from what is on `main`                                        | R14.5         |

The lesson: "compatible" is a property of the provider **and** its deployed consumers.  
The spec alone cannot know how clients were generated; consumer contracts and deployment records can.

<br>

## Exercises

**1. Design-first or code-first.** Choose and justify, and name the drift guard you would add:

- a) A payments API for external merchants, with SDKs in five languages.

- b) An internal service called only by your own team's BFF.

- c) A platform team's API used by 14 internal teams, written in Actix Web.

**2. Review a spec.** Find at least eight problems in this fragment and say what each breaks:

```yaml
paths:
  /v1/Orders/{id}:
    get:
      responses:
        '200':
          content:
            application/json:
              schema:
                type: object
                properties:
                  id:     { type: integer }
                  status: { type: string, enum: [pending, paid] }
                  total:  { type: number }
                  items:  { type: array }
                additionalProperties: false
    post:
      operationId: getOrder
      requestBody:
        content:
          application/json:
            schema: { $ref: '#/components/schemas/Order' }
      responses:
        '200': { description: OK }
```

**3. Write the operation.** Write the OpenAPI operation for `POST /v1/orders`: it takes an `Idempotency-Key` header (required), returns `201` with `Location` and `ETag`, and can return `409` (key reused with a different body), `422` (validation) and `429` (with `Retry-After` and `RateLimit`). Reuse components where you can.

**4. Pact design.** `checkout-web` calls `GET /v1/orders/{id}` and reads `id`, `status` and `total`. It shows a "not found" page on `404` and a retry banner on `503`.

- a) Which interactions and provider states should its pact contain?

- b) A colleague's draft uses exact values for every field, includes `createdAt` and `note`, and checks that a cancelled order cannot be refunded. What is wrong?

- c) The provider wants to rename `total` to `grandTotal`. What does the broker tell them, and what is the safe sequence?

**5. SDK requirements.** You are generating a Java SDK for the payments API. List the settings and hand-written pieces it needs before the first release, and say which version number the SDK gets when: (a) the API adds an optional response field, (b) the generator upgrade renames `PaymentsApi.createPayment` to `PaymentsApi.paymentsCreate`, (c) the API removes a deprecated operation after its sunset.

**6. Pipeline.** Design the CI and CD contract checks for the orders API (Spring Boot, design-first) with two known consumers using Pact and an unknown number of public consumers. For each check, say where it runs and what it blocks.

<br>

## Solutions

### Solution 1

| #   | Choice                                            | Reason                                                                    | Drift guard                                                                                                                      |
| --- | ------------------------------------------------- | ------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------- |
| a   | Design-first                                      | External consumers, SDKs generated from the spec, contract is the product | Generated server interfaces, response validation in tests, `oasdiff` gate, SDK CI on spec change                                 |
| b   | Code-first                                        | One owning team on both sides; speed matters more than a polished spec    | Committed snapshot plus `oasdiff`; optionally a Pact from the BFF                                                                |
| c   | Design-first for the shape, `utoipa` for the code | Many consumers need review before build; Actix lacks server generation    | `oasdiff` between the agreed spec and the `utoipa` snapshot, failing on unapproved differences; pacts from the largest consumers |

### Solution 2

| #   | Problem                                                  | What it breaks                                                                                           |
| --- | -------------------------------------------------------- | -------------------------------------------------------------------------------------------------------- |
| 01  | Path segment `Orders` is capitalised                     | House style (R5); linter rule; case-sensitive URIs confuse clients                                       |
| 02  | Path parameter `id` is not declared in `parameters`      | Invalid spec; generators fail or produce a method with no ID argument                                    |
| 03  | `GET` has no `operationId`                               | Generators invent a name like `v1OrdersIdGet`; renaming later breaks SDK users                           |
| 04  | `POST` is named `getOrder`                               | Misleading SDK method; collides with the `GET` operation's natural name                                  |
| 05  | Inline response schema                                   | Generated type `InlineResponse200`; not reusable                                                         |
| 06  | `id` is an integer                                       | Leaks sequence; overflows JavaScript beyond 2^53 (R5)                                                    |
| 07  | `total` is a `number` without currency                   | Floating-point money, unknown currency (R5)                                                              |
| 08  | `items` is an array with no `items` schema               | Untyped list in every SDK                                                                                |
| 09  | `additionalProperties: false` on a response              | Strict clients and validators reject new fields; every addition becomes breaking                         |
| 10  | No `required` list                                       | Every field optional in generated code; consumers must null-check everything                             |
| 11  | No error responses, no `description` on `200`            | Consumers do not know about `404`, `401`, `429`; `description` is required by the spec for each response |
| 12  | `POST` returns `200` with no body or `Location`          | Creation should be `201` with `Location` (R3, R5)                                                        |
| 13  | `requestBody` not `required: true`; no `Idempotency-Key` | Body optional by default; retries create duplicates (R8)                                                 |
| 14  | No `security`                                            | Docs and SDKs do not know the scopes; may look public                                                    |
| 15  | Closed `enum` with no extensibility note                 | Adding a status breaks generated clients (R14.11)                                                        |

### Solution 3

```yaml
paths:
  /v1/orders:
    post:
      operationId: createOrder
      tags: [Orders]
      summary: Create an order
      security:
        - oauth2: [orders:write]
      parameters:
        - name: Idempotency-Key
          in: header
          required: true
          description: Unique per logical operation; reuse the same key on retries (R8)
          schema: { type: string, maxLength: 255 }
      requestBody:
        required: true
        content:
          application/json:
            schema: { $ref: '#/components/schemas/CreateOrderRequest' }
      responses:
        '201':
          description: Order created
          headers:
            Location:  { description: URI of the new order, schema: { type: string, format: uri-reference } }
            ETag:      { $ref: '#/components/headers/ETag' }
            RateLimit: { $ref: '#/components/headers/RateLimit' }
          content:
            application/json:
              schema: { $ref: '#/components/schemas/Order' }
        '409':
          description: The idempotency key was already used with a different request body
          content:
            application/problem+json:
              schema: { $ref: '#/components/schemas/Problem' }
        '422': { $ref: '#/components/responses/ValidationFailed' }
        '429': { $ref: '#/components/responses/TooManyRequests' }
```

Notes: `components/responses/TooManyRequests` should also declare `RateLimit` and `RateLimit-Policy` headers; `ValidationFailed` uses a `ValidationProblem` schema that extends `Problem` with an `errors` array (R7.4). A replayed request with the same key and body returns the original `201` again (R8), which the description of `201` should state.

### Solution 4

**a) Interactions:**

| Interaction                    | Provider state                                   | Response the pact asserts                                                                                     |
| ------------------------------ | ------------------------------------------------ | ------------------------------------------------------------------------------------------------------------- |
| Get an existing order          | "order ord_X exists and is paid"                 | `200`, `id` (string), `status` (regex or any string), `total.amountMinor` (integer), `total.currency` (regex) |
| Get an order with a new status | "order ord_Y exists with an unrecognised status" | `200`, `status: "on_hold"` example; proves the client tolerates unknown values                                |
| Get a missing order            | "no order ord_Z exists"                          | `404`, `Content-Type: application/problem+json`, `type` matching the not-found URI                            |

`503` is not a contract interaction: the provider cannot be put into that state meaningfully, and the retry banner is consumer behaviour. Test it against a programmable stub (WireMock) in the consumer's own tests.

**b)** Exact values make the test fail on any data change; use type and regex matchers. `createdAt` and `note` are not read, so including them freezes fields the provider should be free to change. "Cancelled order cannot be refunded" is provider business logic; it belongs in provider tests, and including it couples the pact to behaviour the consumer does not observe through this interaction.

**c)** Verification of the provider build fails against `checkout-web`'s pact, because the consumer requires `total`. The broker shows which consumer versions depend on it. Safe sequence (expand-contract, R11):

1. Provider returns both `total` and `grandTotal`; deploy.

2. Consumer switches to `grandTotal`; its new pact no longer mentions `total`; deploy all consumer versions.

3. When `can-i-deploy` confirms no deployed consumer version needs `total`, the provider removes it.

### Solution 5

**Before the first release:**

- Generator pinned to an exact version; library `native` or `restclient` with sensible timeouts.

- Enum unknown-value fallback enabled (`enumUnknownDefaultCase=true` in OpenAPI Generator) and unknown JSON fields ignored.

- Hand-written layer: retries for idempotent calls and for `POST` with an `Idempotency-Key` generated once per call and reused across attempts; honour `Retry-After`; typed exceptions built from problem details (`type`, `status`, `detail`, extensions); cursor-pagination iterator; token provider with refresh; `User-Agent: acme-payments-java/1.0.0`; `traceparent` propagation; one-time warnings on `Deprecation` and `Sunset` headers.

- Contract tests for the SDK itself against the mock server, plus a pact if the SDK is the consumer of record.

**Versions:**

| Change                                  | SDK version bump | Why                                                                                                               |
| --------------------------------------- | ---------------- | ----------------------------------------------------------------------------------------------------------------- |
| a) API adds an optional response field  | Minor            | New getter; existing code unaffected                                                                              |
| b) Generator upgrade renames the method | Major            | Source-incompatible for SDK users even though HTTP did not change; better: pin `operationId` and avoid the rename |
| c) API removes a sunset operation       | Major            | Removing a public method is breaking for SDK users                                                                |

### Solution 6

| Stage                      | Check                                                                                                                        | Blocks                    |
| -------------------------- | ---------------------------------------------------------------------------------------------------------------------------- | ------------------------- |
| Pull request               | Spectral lint with house ruleset                                                                                             | Merge                     |
| Pull request               | `oasdiff breaking` against the last released spec; intended breaks need an approval label and a new major version (R11)      | Merge                     |
| Pull request               | Build with generated interfaces (compile fails on drift)                                                                     | Merge                     |
| Pull request               | Integration tests with response validation against the spec                                                                  | Merge                     |
| Pull request               | Pact verification of consumer pacts from `main` and from deployed versions                                                   | Merge                     |
| Pull request (nightly too) | Schemathesis against an ephemeral deployment                                                                                 | Merge on new findings     |
| Consumer pull request      | Webhook-triggered provider verification of the changed pact                                                                  | Consumer merge            |
| Before deploy              | `can-i-deploy --to-environment production`                                                                                   | Deployment                |
| After deploy               | `record-deployment`; publish the spec at `/openapi.json`; update docs, mock server, SDKs; changelog from `oasdiff changelog` | Nothing (publishing step) |
| Staging, continuous        | Prism validating proxy on a share of staging traffic                                                                         | Nothing; alerts on drift  |

Public consumers are protected by the spec gate and the compatibility rules, since they have no pacts.

<br>

## Takeaways

- A contract is syntax, semantics, behaviour and compatibility rules. Keep exactly one machine-readable source of truth and derive docs, mocks, SDKs and server interfaces from it.

- OpenAPI 3.1 is the practical target: schemas are JSON Schema 2020-12 (`type: [x, "null"]`, `examples`). Check every tool in the pipeline against the version you emit.

- Design-first for APIs with external or many consumers; code-first for internal single-team APIs. Either way, commit the spec, diff it in CI, and verify that the running service matches it.

- Write specs for generators and people: stable `operationId`s, named schemas, correct `required` lists, documented errors and headers, open response objects, extensible enums. Enforce with a linter ruleset.

- Contract tests replace most end-to-end tests: schema conformance for every API, consumer-driven pacts for known consumers, `can-i-deploy` against what is actually deployed.

- Pacts contain only what the consumer reads, use matchers, set up data through provider states and leave business logic to provider tests.

- Mock servers come from the contract; programmable stubs cover timeouts and failures; a validating proxy catches drift in staging.

- Generated SDKs need configuration and a hand-written layer: unknown-value tolerance, typed problem errors, safe retries with idempotency keys, pagination, timeouts. Version the SDK with its own semver and pin the generator.

---
