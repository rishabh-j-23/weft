# weft

**A durable execution framework for AI agents — crash-safe workflows in Java 21 + Spring Boot + PostgreSQL.**

Weft is a Spring Boot starter plus a small engine for AI-agent style workflows: sequential `llm`, `http`,
`approval`, and Java `tool` steps that survive process crashes, retry transient failures with backoff, pause for
human review without holding a thread, and make retried side effects safe through idempotency keys. PostgreSQL is
both the queue and the state store — no broker, no external workflow service, and every state transition is an
explicit transaction you can read in the SQL.

Workflows and tools are **Java first**: declare workflows as `Workflow` beans with a typed DSL and expose tools as
`@AgentTool` bean methods. The repository is a three-module Maven build:

| Module | What it is |
|---|---|
| **`weft-core`** | Engine, stores, workflow model + Java DSL, tool SPI, sandboxed SpEL expressions, Flyway migration. No web layer. |
| **`weft-spring-boot-starter`** | Spring Boot auto-configuration (every bean overridable), optional JSON HTTP API, `@AgentTool` discovery, and a Spring AOP aspect that times/instruments tool calls. |
| **`weft-demo`** | Sample app built on the starter: `refund-triage` and `crash-probe` as Java workflow beans, tools using `RestClient`, dashboard, stand-in CRM/refunds endpoints, actuator. |

The demo is the runnable showcase of the framework — not the framework itself.

```bash
docker compose up -d postgres      # PostgreSQL 16 on localhost:5433
make run                           # installs the library modules, runs weft-demo on http://localhost:8088
```

Or build and start the whole stack (demo app + Prometheus + Grafana) with one command:

```bash
docker compose --profile full up -d --build
```

| URL | What |
|---|---|
| http://localhost:8088 | Demo dashboard (launch scenarios, approve/reject, inspect steps/attempts/events) |
| http://localhost:8088/actuator/prometheus | Micrometer/Prometheus metrics |
| http://localhost:9090 | Prometheus (scrapes `app:8088` every 5 s) |
| http://localhost:3001 | Grafana (anonymous viewer; dashboard "weft — durable agent runtime" is provisioned) |

No API key or LLM key is needed: the default provider is a deterministic offline mock. Set
`WEFT_LLM_PROVIDER=openai` and `WEFT_LLM_API_KEY` to call any OpenAI-compatible `/chat/completions` endpoint
(see [docs/API.md](docs/API.md#configuration)).

![Dashboard](docs/screenshots/01-dashboard.png)

<table>
<tr>
<td width="50%"><img src="docs/screenshots/02-awaiting-approval.png" alt="Run parked for human approval after two retried CRM faults"></td>
<td width="50%"><img src="docs/screenshots/03-completed.png" alt="Completed run with reply and audit timeline"></td>
</tr>
</table>

![Provisioned Grafana dashboard](docs/screenshots/04-grafana.png)

## Add it to your Spring Boot app

The library modules are not published to Maven Central; `./mvnw -DskipTests install` publishes them to your local
Maven repository (or build from this source tree).

```xml
<dependency>
    <groupId>dev.weft</groupId>
    <artifactId>weft-spring-boot-starter</artifactId>
    <version>1.0.0</version>
</dependency>
```

Define a workflow as a bean with the typed Java DSL. Steps are still declarative data underneath (so every run can
snapshot its definition and resume after a restart), but the builder is compile-time checked and tool steps point
at real Java methods:

```java
@Bean
Workflow refundTriage() {
    return Workflow.named("refund-triage")
            .description("LLM triage -> CRM lookup -> approval when needed -> refund -> reply")
            .step("triage", s -> s.name("Classify request").retry(2, 200, 2.0, 1000)
                    .llmJson(TRIAGE_SYSTEM, "Customer: {{ input.customerName }}\nMessage: {{ input.message }}"))
            .step("lookup_order", s -> s.retry(4, 300, 2.0, 2000)
                    .tool("lookup_order"))
            .step("approval", s -> s
                    .when("input.amount > 250 or steps.triage.output.risk == 'high'")
                    .approval("Approve refund of INR {{ input.amount }} for {{ input.orderId }}?", 3600))
            .step("issue_refund", s -> s.when("steps.triage.output.decision == 'approve'")
                    .retry(4, 300, 2.0, 2000).tool("issue_refund"))
            .step("reply", s -> s.when("steps.triage.output.decision == 'approve'")
                    .llm("You are a warm, concise customer support agent.",
                            "Write the reply to {{ input.customerName }}. Refund result: {{ steps.issue_refund.output }}"))
            .build();
}
```

Tools are ordinary Spring beans. Annotate a public method taking a single `StepContext` with `@AgentTool`; the
starter registers it (workflow validation rejects unknown tool names at startup) and proxies it so the AOP aspect
records Micrometer metrics and logs around every call:

```java
@AgentTool(name = "lookup_order", description = "Looks up an order in the CRM")
public CrmOrder lookupOrder(StepContext ctx) {
    RefundInput input = ctx.input(RefundInput.class);              // typed record converted from run input
    return crm.get().uri("/orders/{id}", input.orderId()).retrieve().body(CrmOrder.class);
}

@AgentTool(name = "issue_refund", description = "Issues an idempotent refund")
public RefundResult issueRefund(StepContext ctx) {
    RefundInput input = ctx.input(RefundInput.class);
    TriageResult triage = ctx.output("triage", TriageResult.class); // typed output of an earlier step
    return refunds.post().uri("/refunds")
            .header("Idempotency-Key", ctx.idempotencyKey())         // "<runId>:<stepKey>", identical on every retry
            .body(new RefundRequest(input.orderId(), input.amount(), triage.reason()))
            .retrieve().body(RefundResult.class);
}
```

Throw `new ToolException(message, retryable)` to classify failures; any other exception is treated as a permanent
failure. Return any JSON-serialisable value (records become JSON objects). `StepContext` also exposes `runId()`,
`stepKey()`, `attempt()`, `baseUrl()`, `input(field, type)`, `outputs()` and `hasOutput(stepKey)`.

What the starter auto-configures (in `META-INF/spring/...AutoConfiguration.imports`):

- **`WeftAutoConfiguration`** — clock, virtual-thread `stepExecutor`, JDK `HttpClient`, scheduler, JSON codec,
  expressions, tool registry/scanner, workflow store/validator/service/registrar, run stores, engine services,
  executors, the polling `WorkerLoop`, and the LLM provider chosen by `weft.llm.provider`. Scheduling is enabled
  here. Every bean is `@ConditionalOnMissingBean` (or a name for the executor), so an application can replace any
  piece — clock, providers, stores, `ToolRegistry`, even whole services — with its own bean.
- **`WeftWebAutoConfiguration`** — optional REST API (`/api/runs`, `/api/workflows`, `/api/stats`), `X-Request-Id`
  filter, error envelope, and optional API-key interceptor. Set `weft.http.enabled=false` to embed the engine in
  a worker-only app with no weft endpoints.
- **`WeftAopAutoConfiguration`** — `@EnableAspectJAutoProxy` + `AgentToolAspect`, which records
  `weft.tool.invocations` and `weft.tool.duration` (tagged by `tool` and `outcome`) and logs each tool call with the
  run id from MDC. Set `weft.aop.enabled=false` to run tools without instrumentation.

Other settings: `weft.enabled=false` disables all weft auto-configuration; `weft.worker.enabled=false` keeps the
beans but stops this instance from polling (an API-only node); `weft.api-key` protects non-GET `/api/**`; all
`weft.*` properties have `@DefaultValue` defaults. Full list in [docs/API.md](docs/API.md#configuration).

The JSON registration API (`POST /api/workflows`) remains as a secondary, language-neutral path; JSON tool steps
may only reference tool handlers that already exist in the running application.

## Why durable execution

Agent workflows combine slow, unreliable LLM and HTTP calls with actions that must not happen twice. That creates
a few hard requirements:

- **Crash safety.** An in-process run dies with its process. A checkpoint preserves data, not execution —
  something still has to notice the failure, re-enter the workflow, and resume from committed step outputs.
- **Retries without duplicate side effects.** Transient failures need backoff, but a step whose call succeeded
  just before a crash must not issue a second refund.
- **Human-in-the-loop waits.** Approvals can take hours or days; a parked run should hold no thread, worker slot,
  or lease, and should survive restarts.
- **Auditability.** For any run you should be able to answer what happened, in what order, and on which attempt.

Weft implements those mechanics in one repository, with no broker or external workflow service. See
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the state machines, SQL, and design trade-offs.

## What's inside

| Capability | How |
|---|---|
| **Durable queue & state** | Flyway migration in `weft-core`; `runs`, `step_runs`, `step_attempts`, `run_events`, `workflows`, plus demo `demo_refunds`. Claiming uses `FOR UPDATE SKIP LOCKED` against partial indexes. |
| **At-least-once steps, crash recovery** | Leases with heartbeat. An expired lease is re-queued by a reaper; **attempt number + lease owner** fence out stale workers that wake up late. |
| **Retries with exponential backoff + jitter** | Per-step policy (`maxAttempts`, `initialDelayMs`, `multiplier`, `maxDelayMs`); only transient errors retry. Delays are persisted as `scheduled_at`. |
| **Durable human approval** | An `approval` step parks the run (`WAITING_APPROVAL`) with no lease and no worker slot. Any instance can record `approve` or `reject`; decisions can't be applied twice; unapproved steps expire. |
| **Java workflow DSL** | `Workflow.named(...).step("key", s -> s.llm(...) / .http(...) / .approval(...) / .tool(...))` builds the same validated, snapshotted `WorkflowDefinition` as the JSON API. |
| **Typed Java tools + AOP** | `@AgentTool` methods receive a `StepContext` with typed `input(Class)` / `output(stepKey, Class)` conversion via Jackson records. `AgentToolAspect` adds Metrics + timing logs around the proxy call. |
| **Idempotent side effects** | Tools send a stable key: `StepContext.idempotencyKey()` is `<runId>:<stepKey>`, identical across retries. The demo refund tool enforces it with a Postgres primary-key ledger. |
| **Idempotent run submission** | Optional `Idempotency-Key` on `POST /api/runs`, stored with a SHA-256 workflow+input fingerprint; duplicates return the original run (replays are 200, conflicts 409), including concurrent duplicates. |
| **Safe workflow expressions** | Conditions and templates use SpEL inside `SimpleEvaluationContext` + `MapAccessor` — no type references, constructors, or method calls. Definitions are validated strictly at registration. |
| **Snapshotted workflow versions** | Each run stores the definition it started with; publishing a new version never changes an in-flight run. Java workflow beans are re-published on startup only when the definition changed. |
| **Modern Java 21 / Spring** | Records for configs, inputs, outputs, and API views; virtual threads for the web tier and for step execution; `RestClient` for demo tools; `JdbcClient` + `TransactionTemplate`; auto-configuration with conditional beans; `@DefaultValue` record property binding; Spring AOP; `SmartInitializingSingleton` tool discovery; Testcontainers. |
| **Observability** | Request-id correlated logs; Micrometer counters/timers for runs, attempts, retries, lease expiries, approvals, LLM tokens/cost, and `@AgentTool` calls; provisioned 24-panel Grafana dashboard; health/readiness probes. |
| **Audit trail** | Every run exposes an ordered `events[]` list and per-attempt history through the API and dashboard. |
| **Demo systems included** | A simulated CRM (optional transient 503s, optional latency) and an idempotent refunds service, so the demo runs offline. |
| **No-dependency load & chaos tooling** | `loadtest/loadtest.mjs` and `loadtest/chaos.mjs` (Node 18+), raw results committed under `loadtest/results/`. |

The bundled demo workflow, `refund-triage` (declared in `weft-demo`'s `WorkflowConfiguration`):

```
triage (LLM -> JSON risk/decision)
  → lookup_order (Java tool @AgentTool "lookup_order": RestClient GET demo CRM; retries transient 503s)
  → approval (human; ONLY when input.amount > 250 or risk == 'high')
  → issue_refund (Java tool @AgentTool "issue_refund": RestClient POST with Idempotency-Key <runId>:issue_refund)
  → reply (LLM, drafts customer email from the committed tool output)
```

`crash-probe` is a second Java workflow bean: one slow declarative `http` step (`slow_lookup`, 9 s simulated
delay via the demo CRM) followed by an `llm` step; `loadtest/chaos.mjs` uses it for the mid-step kill experiment.

## Measured results

Measured on 2026-12-19 on one laptop (AMD Ryzen 5 5600H, 6 cores / 12 threads, 23 GB RAM, Windows 11; demo app,
load generator, and PostgreSQL 16 in Docker Desktop on the same host). The benchmark groups were re-measured
after the framework-first refactor, where `lookup_order` and `issue_refund` became Java `@AgentTool` steps over
`RestClient`. Full method, per-step numbers, raw JSON, and caveats: [docs/BENCHMARKS.md](docs/BENCHMARKS.md).

| Experiment | Runs | Success | Throughput | E2E p50 / p95 / p99 | Submit p50 / p95 |
|---|---:|---:|---:|---|---|
| Baseline, 400 runs (two trials) | 400 | 100% | **74.9 – 81.2 runs/s** | 369 / 487 / 515 ms · 349 / 423 / 457 ms | 37 / 81 · 36 / 80 ms |
| Injected faults: every lookup fails twice | 100 | 100% | 17.0 runs/s | 1199 / 1354 / 1366 ms | 16 / 75 ms |
| Approval required on every run (100 ms reviewer) | 60 | 100% | 29.8 runs/s | 363 / 509 / 522 ms | 17 / 39 ms |

- **Baseline:** 1,200 runs across four trials, 100% `SUCCEEDED`; retry and lease-recovery counters were 0.
- **Faults:** 200 retries were scheduled and counted, all 100 runs still succeeded, and **100 refunds** were issued
  (one per run — no duplicates).
- **Approvals:** 60 parked runs, 60 approvals, 60 refunds; approval wait p50 126 ms. A parked run holds no worker.

**Three crash experiments** ([details](docs/BENCHMARKS.md#crash-experiment-a--hard-kill-while-parked-at-human-approval)):

| Experiment | What happened |
|---|---|
| **A. Hard kill while parked at approval** | Run `3c8c7c65…` was `WAITING_APPROVAL`; the app container was `docker kill`ed and restarted. The run was still parked with its prompt intact, approved after restart, and `SUCCEEDED`. Ledger rows for its refund key: **1**. |
| **B. Hard kill mid-step** | `crash-probe`'s 9 s slow `http` step was `RUNNING` when the container was killed. After restart, attempt 1 was marked `LEASE_EXPIRED`, the step was re-queued and ran as attempt 2, then `SUCCEEDED`. Prometheus: `weft_steps_attempts_total{outcome="lease_expired"} 1`. |
| **C. Rewind a finished side-effecting step** | The DB was rewound to re-queue `issue_refund` of an already-succeeded run. The `@AgentTool` refund call replayed with the **same** `refundId` (`replayed: true`); the ledger still had **exactly 1 row** and the run succeeded again. |

**Honest limits of these numbers:** the default LLM is the in-process mock (~0 ms), so real LLM latency/cost are
not measured; the demo CRM/refund endpoints add ~20 ms of simulated latency each, and tool calls add a local HTTP
round trip back into the demo plus AOP instrumentation; the load generator polls over the same HTTP API and
competes for CPU on the same laptop; single-instance only; trial variance is roughly ±15% (the 200-run and 400-run
pairs differ by ~18% and ~8% in throughput here); Experiment C is a SQL-simulated crash window, not a live kill
between the remote call and commit. Full caveats are in
[docs/BENCHMARKS.md](docs/BENCHMARKS.md#what-was-measured--and-what-was-not).

## Tests

**90 tests, 0 failures** (`./mvnw test`, ~25 s across the three modules). Integration tests start a real PostgreSQL
16 container with Testcontainers (same `postgres:16-alpine` image as Compose).

```bash
./mvnw test
```

- **`weft-core` (49 unit tests):**
  - `WorkflowValidatorTest` (13): strict JSON schema, unknown fields, duplicate keys, step-type configs, retry
    bounds, template/condition validation, tool steps must reference a registered handler.
  - `ToolExecutorTest` (8): typed `StepContext` input/output conversion, JSON normalisation of records/scalars/
    null, retryability preserved from `ToolException`, unexpected exceptions and unknown tools fail permanently,
    registry duplicate/blank-name rejection.
  - `WorkflowDslTest` (4): DSL produces the same validated, round-trippable definition as JSON; one action per
    step; duplicate keys rejected by the validator.
  - `ExpressionsTest` (7), `RetryPolicyTest` (5), `LlmExecutorTest` (5), `MockLlmProviderTest` (5),
    `WeftPropertiesTest` (2): SpEL sandbox blocks type references and method calls; backoff math; JSON-code-fence
    handling; mock triage/reply/pricing; property defaults.
- **`weft-spring-boot-starter` (22 tests):**
  - `AgentToolAopTest` (3): `@AgentTool` calls go through the Spring proxy, `AgentToolAspect` records
    `weft.tool.invocations` / `weft.tool.duration` by tool + outcome, failures keep retryability, disabling AOP
    still runs tools without instrumentation.
  - `AgentToolScannerTest` (4): method-name fallback, signature validation (exactly one `StepContext`), public/
    non-final requirement for proxying, duplicate tool name rejection.
  - `WeftAutoConfigurationTest` (5): all engine beans from a plain context, bound defaults, LLM provider selection
    (`mock` / `openai` / custom bean), user overrides (Clock, JsonCodec, ToolRegistry seen by the validator),
    `weft.enabled=false` backs everything off.
  - `WeftWebAutoConfigurationTest` (5): HTTP layer on by default, `weft.http.enabled=false`, back-off when core
    services are missing or the app is not servlet-based, user controller overrides.
  - `ApiKeyInterceptorTest` (5): optional API-key gate for writes; reads stay open.
- **`weft-demo` (19 integration tests with real PostgreSQL):**
  - `EngineIT` (11): drives the lifecycle directly — durable parking/resume, rejection, lease expiry + **fencing**
    of a stale worker's late success/failure, final-attempt expiry failure, approval timeout, retryable vs
    non-retryable failure and backoff, workflow snapshot immutability, idempotency replay/conflict, concurrent
    duplicate submissions converging on one run.
  - `EndToEndIT` (7): full stack over real HTTP with polling workers — low-amount runs skip approval and issue
    exactly one refund through `@AgentTool` steps, transient CRM faults retry then park for approval, high-risk
    language forces approval, rejection has no side effect, idempotent resubmission, 12 concurrent runs get
    distinct refunds, structured correlated errors + unknown-tool rejection, health/metrics (including
    `weft_tool_*`)/dashboard/stats/workflows served.
  - `ApiKeySecurityIT` (1): `weft.api-key` gates writes while reads and the dashboard stay open.

## Try it

Submit a run and fetch it:

```bash
curl -s -X POST http://localhost:8088/api/runs \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-1042' \
  -d '{
    "workflow": "refund-triage",
    "input": {
      "orderId": "ORD-1042", "customerName": "Aarav Sharma", "amount": 1499,
      "message": "The headphones I received have a crackling sound in the left ear. I would like a refund.",
      "fault": "transient"
    }
  }'
```

The response is the run detail (status `RUNNING` or `WAITING_APPROVAL`, with `steps[]`). The demo CRM returns
HTTP 503 twice; the `lookup_order` tool wraps those as retryable `ToolException`s, the engine retries with
backoff, then the run parks at the `approval` step. Approve it:

```bash
RUN_ID=...   # from the POST response
STEP_ID=...  # steps[] entry where key == "approval"
curl -s -X POST "http://localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision" \
  -H 'Content-Type: application/json' \
  -d '{"decision":"approve","decidedBy":"meera@support","comment":"Verified with customer"}'
```

`issue_refund` and `reply` then run and the run reaches `SUCCEEDED`. Run the desktop flow instead by opening
http://localhost:8088, choosing **Aarav Sharma**, ticking **Inject CRM fault**, and pressing **Start workflow**.

Resubmitting the same `POST /api/runs` with `Idempotency-Key: demo-1042` returns the original run (`200`,
`Idempotency-Replayed: true`). Reusing the key with different input returns `409 IDEMPOTENCY_KEY_REUSED`.

Load test and crash-recovery driver:

```bash
node loadtest/loadtest.mjs --label baseline --runs 200 --concurrency 32
node loadtest/loadtest.mjs --label faults --runs 100 --concurrency 24 --faultRate 1
node loadtest/loadtest.mjs --label approval --runs 60 --concurrency 12 --scenario approval --reviewDelayMs 100

# crash experiment A (kill/restart the app container or process between the two commands)
node loadtest/chaos.mjs start-waiting
node loadtest/chaos.mjs resume-approval
```

The complete endpoint reference, Java DSL/tool API, workflow JSON schema, error codes, metrics, and environment
variables are in [docs/API.md](docs/API.md).

## Design decisions (short version)

- **Framework-first, demo-second:** `weft-core` + `weft-spring-boot-starter` hold the reusable engine and
  integration; `weft-demo` is one host application. The starter registers everything through auto-configuration
  rather than component-scanning `dev.weft`, so it works from any application package and every bean backs off
  when the app supplies its own.
- **Java DSL over a typed tool SPI, with persisted definitions:** the DSL produces the same `WorkflowDefinition`
  JSON snapshot the engine already needed, while tool bodies stay compiled Java behind `@AgentTool` and a tool
  name. Workflow validation checks tool names against the live registry at startup.
- **Spring AOP for tool cross-cutting concerns:** a single `@Aspect` around `@AgentTool` methods keeps metrics
  and timing logs out of every tool implementation. It still lets tools run (unproxied) if AOP is disabled.
- **PostgreSQL as queue + state store:** one dependency gives ACID state transitions, `SKIP LOCKED` claiming,
  partial indexes, JSONB, and the audit log in the same transaction. Claiming and state changes can never
  disagree.
- **Leases + attempt fencing, not locks held by a process:** a crashed worker cannot hold a lock, and a stalled
  worker that wakes up late is rejected at commit (`status = RUNNING`, same `lease_owner`, same `attempt`).
- **Lock order `step_runs → runs` everywhere** (worker commit, reaper, approval decision) to keep them
  deadlock-free.
- **Explicit SQL with `JdbcClient` + `TransactionTemplate`** so row locks, `FOR UPDATE`, `SKIP LOCKED`, and
  partial indexes are visible in the stores rather than generated.
- **Virtual threads for steps** (I/O-bound LLM/HTTP/tool calls) behind a semaphore that bounds in-flight work per
  instance; the web tier also runs on virtual threads.
- **Snapshotted workflow definition per run** so publishing a new version cannot mutate in-flight runs.
- **Deterministic offline mock LLM by default** with a pluggable OpenAI-compatible provider.

The longer version — state machines, lock order, exact SQL, fencing, auto-configuration, tool execution, failure
modes, and alternatives considered (Temporal, Kafka/Redis, JPA, advisory locks) — is in
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md). For a code-level walkthrough (startup timeline, bean graph,
transaction/fencing protocol, proxy/AOP call path, data shapes, extension recipes, debugging SQL) see
[docs/INTERNALS.md](docs/INTERNALS.md).

## Limitations

This is a focused framework + demo, not a platform. Things it deliberately does not do (and what I'd build next):

- **Sequential steps only** — no parallel branches, loops, timers, or child workflows.
- **Tool code is not versioned** — a run snapshots its declarative workflow definition, but a `@AgentTool` body is
  live Java. Deploying changed tool logic affects in-flight runs when they execute their next tool step, and
  removing a tool handler breaks workflows that reference it. Temporal-style deterministic replay is out of scope.
- **Textual templating for declarative steps** — `{{ … }}` is not JSON-escaping, so a quote in an input breaks a JSON
  request body or can confuse a prompt. Prefer tool steps when you need typed payloads; a JSON-tree renderer is the
  next fix for declarative steps.
- **SSRF is possible through `http` steps** — workflow authors can point a declarative `http` step at internal URLs;
  Java tool steps are code you already trust/deploy. A real deployment serving untrusted workflow definitions needs
  an egress allowlist.
- **One shared API key (optional, off by default), open reads** — not multi-tenant; anyone who can reach the UI
  can read runs. No RBAC for approvals, no secret interpolation or payload encryption.
- **No dead-letter/replay API** — failed runs can be inspected but not re-driven from the UI (Experiment C
  required SQL). A "retry from failed step" command is the natural next feature.
- **LLM latency/cost are not benchmarked** — the mock is ~0 ms and token/cost numbers are estimates at
  `gpt-4o-mini` list prices. A benchmark against a local OpenAI-compatible stub with injected latency is the next
  measurement.
- **Scale is unproven** — no multi-instance or soak numbers; the lease protocol is designed for N instances and
  tested with competing workers, but only one JVM was measured on this laptop. The definition snapshot also
  duplicates workflow JSON per run.
- **Zero-event counters are absent until first increment**, so Grafana shows "No data" for panels like Failed
  runs or Stale worker results until the first such event occurs.

## Repository map

```
pom.xml                         Maven parent (packaging pom), modules below
weft-core/                      engine + workflow model/DSL + tool SPI + Flyway migration (library jar)
  src/main/java/dev/weft/
    api/                        ApiException (int status, no spring-web dependency)
    common/                     JsonCodec (strict + typed conversion), RowSupport
    config/                     WeftProperties (@ConfigurationProperties record with @DefaultValue defaults)
    engine/                     WorkerLoop (poll/execute/heartbeat/reap), StepLifecycleService (fenced
                                transitions), Advancer, Expressions (sandboxed SpEL), WeftMetrics
    executor/                   LlmExecutor + Mock/OpenAI-compatible providers + pricing, HttpExecutor
    run/                        RunService, ApprovalService, stores (RunStore, StepStore, AttemptStore,
                                EventStore), RunViewFactory, RunViews
    workflow/                   WorkflowDefinition/StepDefinition/configs, WorkflowValidator, WorkflowStore,
                                WorkflowService
    workflow/dsl/               Workflow, StepBuilder — the Java DSL
    tool/                       StepContext, StepHandler, ToolRegistry, ToolExecutor, ToolException
  src/main/resources/db/migration/V1__init.sql
weft-spring-boot-starter/       auto-configuration + optional HTTP API + @AgentTool AOP (library jar)
  src/main/java/dev/weft/
    autoconfigure/              WeftAutoConfiguration, WeftWebAutoConfiguration, WeftAopAutoConfiguration,
                                AgentToolScanner, WorkflowRegistrar
    tool/                       @AgentTool annotation
    aop/                        AgentToolAspect (Micrometer counter/timer + logs)
    web/                        RunController, WorkflowController, StatsController, StatsExtension,
                                ApiExceptionHandler, RequestIdFilter, ApiKeyInterceptor, WeftWebConfig
  src/main/resources/META-INF/spring/...AutoConfiguration.imports
weft-demo/                      sample Spring Boot app built on the starter (executable jar)
  src/main/java/dev/weft/demo/
    WeftDemoApplication
    WorkflowConfiguration       refund-triage and crash-probe as @Bean Workflow DSL definitions
    tools/                      CrmTools, RefundTools (@AgentTool + RestClient), typed records, ToolNames
    DemoController, DemoData, DemoOrder, DemoRefundStore (contributes refundsInLedger to /api/stats)
  src/main/resources/           application.yml, logback-spring.xml, static/ dashboard
  src/test/java/dev/weft/       EngineIT, EndToEndIT, ApiKeySecurityIT + Testcontainers support
loadtest/                       loadtest.mjs, chaos.mjs, results/*.json (raw evidence)
ops/                            prometheus.yml, Grafana provisioning + 24-panel dashboard
docs/                           ARCHITECTURE.md, INTERNALS.md, API.md, BENCHMARKS.md, screenshots/
docker-compose.yml, Dockerfile, Makefile, .env.example, mvnw
```

## Documentation

| Document | What's in it |
|---|---|
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Module map, state machines, SQL, fencing, worker path, Java DSL + `@AgentTool` execution, auto-configuration, decisions and limitations |
| [docs/INTERNALS.md](docs/INTERNALS.md) | Code-level walkthrough: startup order, bean graph, request/worker paths, transaction and fencing protocol, tool proxy/AOP mechanics, data shapes, extension recipes, debugging playbook, invariants |
| [docs/API.md](docs/API.md) | Every endpoint, Java DSL/tool API, workflow JSON schema, expressions, statuses, events, error codes, metrics, properties |
| [docs/BENCHMARKS.md](docs/BENCHMARKS.md) | Method, raw results, crash experiments A/B/C, database footprint, caveats |

## License

MIT — see [LICENSE](LICENSE).
