# weft

[![CI](https://github.com/rishabh-j-23/weft/actions/workflows/ci.yml/badge.svg)](https://github.com/rishabh-j-23/weft/actions/workflows/ci.yml)

**A durable execution framework for AI agents — crash-safe workflows in Java 21 + Spring Boot + PostgreSQL.**

Weft is a Spring Boot starter plus a small engine for AI-agent style workflows: sequential `llm`, `http`,
`approval`, and Java `tool` steps that survive process crashes, retry transient failures with backoff, pause for
human review without holding a thread, enforce role-based approval policies, and make retried side effects safe
through idempotency keys. PostgreSQL is both the queue and the state store — no broker, no external workflow
service, and every state transition is an explicit transaction you can read in the SQL.

Workflows and tools are **Java first**: declare workflows as `Workflow` beans with a typed DSL and expose tools as
`@AgentTool` bean methods. Approvals are policy-aware (eligible roles, quorum, separation of duties), and an
optional Spring Security starter wires HTTP Basic or OAuth2/JWT into the API. The repository is a Maven reactor:

| Module | What it is |
|---|---|
| **`weft-core`** | Engine, stores, workflow model + Java DSL, approval authorization, tool SPI, sandboxed SpEL expressions, Flyway migrations. No web layer. |
| **`weft-spring-boot-starter`** | Spring Boot auto-configuration (every bean overridable), optional JSON HTTP API, `@AgentTool` discovery, a Spring AOP aspect that times/instruments tool calls, and the bundled customizable **`/weft/` operations dashboard**. |
| **`weft-spring-security-starter`** | Optional Spring Security auto-configuration: stateless filter chain, HTTP Basic or OAuth2 resource server (JWT), JSON 401/403, endpoint role gates, and the `PrincipalResolver` that feeds authenticated identities into approval policies. |
| **`weft-demo`** | Sample app built on both starters: `refund-triage` and `crash-probe` as Java workflow beans, tools using `RestClient`, sign-in dashboard, demo accounts, stand-in CRM/refunds endpoints, actuator, integration tests. |

The demo is the runnable showcase of the framework — not the framework itself. A separate consumer application,
[`weft-expense-approval`](https://github.com/rishabh-j-23/weft-expense-approval) (a sibling repository, not part of
this reactor), depends on the published starter artifacts and models expense claims with role-based, multi-level
approvals and an idempotent disbursement ledger.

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
| http://localhost:8088 | Demo dashboard (sign in as a demo user, launch scenarios, approve as two approvers, inspect steps/attempts/events; **Ops console** link in the header) |
| http://localhost:8088/weft/ | Generic, customizable operations dashboard shipped by the starter: submit/inspect runs, approve/reject, retry failed steps, inspect/register workflows, stats/audit/LLM usage, KPI/panel/theme customization |
| http://localhost:8088/actuator/health | Public health probe (liveness/readiness groups) |
| http://localhost:8088/actuator/prometheus | Micrometer/Prometheus metrics — ADMIN only; Prometheus is configured with the admin credentials |
| http://localhost:9090 | Prometheus (scrapes `app:8088` every 5 s using HTTP Basic) |
| http://localhost:3001 | Grafana (anonymous viewer; dashboard "weft — durable agent runtime" is provisioned) |

No LLM key is needed: the default provider is a deterministic offline mock. Set `WEFT_LLM_PROVIDER=openai` and
`WEFT_LLM_API_KEY` to call any OpenAI-compatible `/chat/completions` endpoint (see
[docs/API.md](docs/API.md#configuration)).

### Demo accounts (HTTP Basic; username = password, local demo only)

| User | Roles | Purpose |
|---|---|---|
| `requester` | `RUNNER` | Submit runs, view runs. Cannot approve: the refund approval needs REVIEWER or FINANCE. |
| `reviewer` | `RUNNER`, `REVIEWER` | Approve the first of the two required approvals; can also submit runs (and then cannot approve their own run — separation of duties). |
| `finance` | `FINANCE` | Approve the second required approval. |
| `admin` | `ADMIN` | Register JSON workflows (`POST /api/workflows`) and read actuator metrics. |

The demo uses HTTP Basic with in-memory users and a low-cost BCrypt encoder (cost 4) because stateless Basic
checks the password on every request; this is for local demonstration only. Real deployments set
`weft.security.mode=jwt` (OAuth2 resource server) or replace the `UserDetailsService`/filter chain.

![Dashboard](docs/screenshots/01-dashboard.png)

<table>
<tr>
<td width="50%"><img src="docs/screenshots/02-awaiting-approval.png" alt="Run parked for two human approvals after two retried CRM faults"></td>
<td width="50%"><img src="docs/screenshots/03-completed.png" alt="Completed run with two recorded approvals, reply and audit timeline"></td>
</tr>
</table>

### Generic operations dashboard (`/weft/`)

Every app using `weft-spring-boot-starter` (demo, expense-approval consumer, or your own Boot app) serves a
dependency-free operations dashboard at `/weft/` — no demo coupling, only the public weft API. It works with
HTTP Basic, Bearer/JWT tokens, the legacy API key, or open/unsecured apps.

- **Manage runs:** submit any workflow with JSON input and `Idempotency-Key`, filter/search runs, inspect steps,
  attempt history, outputs, LLM usage, step outputs, errors, and the append-only audit log.
- **Manage approvals:** policy banner from the run snapshot (eligible roles, distinct-approver quorum, separation
  of duties, timeout), vote list with subjects/roles, comment + approve/reject actions.
- **Manage failures:** retry the failed step of a `FAILED` run (ADMIN) right from the inspector.
- **Manage workflows:** inspect definitions, JSON editor to register/update a workflow version, start from a
  template.
- **Customize everything:** show/hide/reorder KPI cards (core stats + any `StatsExtension` fields such as
  `refundsInLedger`), show/hide panels with automatic layout reflow, title, accent theme (emerald/blue/violet/amber),
  density, auto-refresh interval — persisted per browser in `localStorage`, reset to defaults anytime.

![Generic weft operations dashboard](docs/screenshots/05-control-room.png)

![Dashboard customization drawer](docs/screenshots/06-control-room-customized.png)

![Provisioned Grafana dashboard](docs/screenshots/04-grafana.png)

## Add it to your Spring Boot app

The library modules are published to **GitHub Packages** by the `Publish packages` workflow on version tags
(`v*`), and can be installed locally with `./mvnw -DskipTests install`. They are not on Maven Central.

```xml
<dependency>
    <groupId>dev.weft</groupId>
    <artifactId>weft-spring-boot-starter</artifactId>
    <version>1.2.0</version>
</dependency>
<!-- optional: HTTP API security, PrincipalResolver, approval-role enforcement over HTTP -->
<dependency>
    <groupId>dev.weft</groupId>
    <artifactId>weft-spring-security-starter</artifactId>
    <version>1.2.0</version>
</dependency>
```

Define a workflow as a bean with the typed Java DSL. Steps are declarative data underneath (so every run can
snapshot its definition and resume after a restart), but the builder is compile-time checked and tool steps point
at real Java methods:

```java
@Bean
Workflow refundTriage() {
    return Workflow.named("refund-triage")
            .description("LLM triage -> CRM lookup -> approval when needed -> refund -> reply")
            .step("triage", s -> s.name("Classify request").retry(2, 200, 2.0, 1000)
                    .llmJson(TRIAGE_SYSTEM, "Customer: {{ input.customerName }}\nMessage: {{ input.message }}"))
            .step("lookup_order", s -> s.retry(4, 300, 2.0, 2000).tool("lookup_order"))
            .step("approval", s -> s
                    .when("input.amount > 250 or steps.triage.output.risk == 'high'")
                    .approval("Approve refund of INR {{ input.amount }} for {{ input.orderId }}?", 3600)
                    // two distinct approvers, each holding REVIEWER or FINANCE; never the requester
                    .approvers("REVIEWER", "FINANCE")
                    .requiredApprovals(2)
                    .separationOfDuties(true))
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

### Approval policies

`ApprovalConfig` gained optional policy fields (old definitions and stored snapshots keep working with single
approval, no role restriction, no separation of duties):

- `approverRoles` — any one of these roles makes a principal eligible (matched case-insensitively, `ROLE_` prefix
  ignored, `approvers("REVIEWER", "FINANCE")` in the DSL).
- `requiredApprovals` (default 1) — number of **distinct** approving principals needed before the step succeeds.
  Earlier approvals are stored as votes (`approval.vote_recorded` event, `approvalDecisions[]` on the step view,
  remaining `WAITING_APPROVAL`); the final approval resumes the run. Any eligible rejection vetoes immediately.
- `separationOfDuties` — the run's creator (`runs.created_by`, taken from the submitter's principal) cannot
  decide the step; a run with no recorded creator cannot satisfy a SoD step (fail closed).
- Duplicate votes by the same principal are idempotent; changing a vote returns `409 ALREADY_DECIDED`. Multi-level
  approvals (manager, then finance) are modelled as sequential approval steps, as in the consumer app.

Enforcement happens inside the `ApprovalService` transaction under the step/run row locks. `weft-core` knows only
`dev.weft.auth.Principal` (subject + normalised roles). Authentication is supplied by the application: the optional
security starter reads it from Spring Security.

### What the starters auto-configure

Registered through `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`; nothing in
the libraries is component-scanned, and every bean backs off when the app supplies its own.

- **`WeftAutoConfiguration`** — clock, virtual-thread `stepExecutor`, JDK `HttpClient`, scheduler, JSON codec,
  expressions, tool registry/scanner, workflow store/validator/service/registrar, run stores, approval-decision
  store, engine services, executors, the polling `WorkerLoop`, and the LLM provider chosen by
  `weft.llm.provider`. Scheduling is enabled here. If the application has no `MeterRegistry` bean (a plain Boot
  app without actuator), the engine falls back to an in-process `SimpleMeterRegistry`; when Boot's
  actuator/metrics auto-configuration is present, that registry is used. All beans use
  `@ConditionalOnMissingBean` (or a name for the executor).
- **`WeftWebAutoConfiguration`** — optional REST API (`/api/runs`, `/api/workflows`, `/api/stats`), `X-Request-Id`
  filter, error envelope, default `PrincipalResolver` (returns null without a security integration), and optional
  API-key interceptor. Set `weft.http.enabled=false` for no weft endpoints.
- **`WeftSecurityAutoConfiguration`** (in `weft-spring-security-starter`; ordered before the web
  auto-configuration) — stateless `SecurityFilterChain`, CSRF disabled, JSON `401 UNAUTHORIZED` / `403 FORBIDDEN`
  envelopes with request id, endpoint role gates (`POST /api/workflows` → ADMIN; `POST /api/runs` → RUNNER or
  ADMIN; `POST /api/runs/*/retry` → ADMIN; other `/api/**` authenticated; non-health actuator → ADMIN; static assets,
  `/actuator/health`, `/actuator/info`, `/api/demo/**` public), and `SecurityContextPrincipalResolver`. Modes:
  `weft.security.mode=basic` (HTTP Basic via the app's `UserDetailsService`) or `jwt` (OAuth2 resource server;
  `JwtDecoder` from `spring.security.oauth2.resourceserver.jwt.*`; `roles`, `groups`, `role`, `scope`, `scp` claims
  become `ROLE_*` authorities).
- **`WeftAopAutoConfiguration`** — `@EnableAspectJAutoProxy` + `AgentToolAspect`, which records
  `weft.tool.invocations` and `weft.tool.duration` (tagged by `tool` and `outcome`) and logs each tool call with the
  run id from MDC; also uses the registry fallback when no `MeterRegistry` bean exists. Set
  `weft.aop.enabled=false` to run tools without instrumentation.

Other switches: `weft.enabled=false` disables all weft auto-configuration; `weft.worker.enabled=false` keeps the
beans but stops this instance from polling (API-only node); `weft.security.enabled=false` switches off the security
starter (with `spring-boot-starter-security` still on the classpath, exclude Boot's `SecurityAutoConfiguration`
etc. to use the legacy API-key mode); `weft.security.runner-role` / `admin-role` customise endpoint role names.
All `weft.*` properties have `@DefaultValue` defaults. Full list in [docs/API.md](docs/API.md#configuration).

The JSON registration API (`POST /api/workflows`) remains as a secondary, language-neutral path; JSON tool steps
may only reference tool handlers that already exist in the running application.

## Why durable execution

Agent workflows combine slow, unreliable LLM and HTTP calls with actions that must not happen twice. That creates
a few hard requirements:

- **Crash safety.** An in-process run dies with its process. A checkpoint preserves data, not execution —
  something still has to notice the failure, re-enter the workflow, and resume from committed step outputs.
- **Retries without duplicate side effects.** Transient failures need backoff, but a step whose call succeeded
  just before a crash must not issue a second refund.
- **Human-in-the-loop waits with real controls.** Approvals can take hours or days; a parked run should hold no
  thread, worker slot, or lease, and should survive restarts — and only the right people (by role, quorum, and
  not the requester) should be able to approve.
- **Auditability.** For any run you should be able to answer what happened, in what order, on which attempt, and
  who decided an approval with which roles.

Weft implements those mechanics in one repository, with no broker or external workflow service. See
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the design and [docs/INTERNALS.md](docs/INTERNALS.md) for the
code-level walkthrough.

## What's inside

| Capability | How |
|---|---|
| **Durable queue & state** | Flyway migrations in `weft-core` (`V1` engine schema, `V2` approval authorization); `runs`, `step_runs`, `step_attempts`, `run_events`, `approval_decisions`, `workflows`, plus demo `demo_refunds`. Claiming uses `FOR UPDATE SKIP LOCKED` against partial indexes. |
| **At-least-once steps, crash recovery** | Leases with heartbeat. An expired lease is re-queued by a reaper; **attempt number + lease owner** fence out stale workers that wake up late. Verified with a two-instance integration test and a container killed mid-step. |
| **Retries with exponential backoff + jitter** | Per-step policy (`maxAttempts`, `initialDelayMs`, `multiplier`, `maxDelayMs`); only transient errors retry. Delays are persisted as `scheduled_at`. |
| **Durable human approval + policy** | `approval` steps park the run (`WAITING_APPROVAL`) with no lease/worker; eligible roles, quorum of distinct approvers, separation of duties, rejection veto, timeout, and per-vote audit (`approval_decisions`). |
| **Operator retry of failed steps** | `POST /api/runs/{runId}/retry` (ADMIN) re-queues the `FAILED` step of a `FAILED` run with a fresh attempt budget while keeping the attempt counter (fencing token) and committed prior outputs; failed approval steps restart a fresh decision round. Records `step.retry_requested` and `weft_steps_manual_retries_total`. |
| **Customizable operations dashboard** | Bundled at `/weft/` by the boot starter (static HTML/CSS/JS, zero dependencies, API-only): manage runs, approvals, retries, workflows, stats/extensions, audit/LLM usage; customize KPI cards (show/hide/reorder), panels, title, accent, density, refresh interval; works with Basic, JWT bearer, API key or open APIs. |
| **Java workflow DSL** | `Workflow.named(...).step("key", s -> s.llm(...) / .http(...) / .approval(...).approvers(...).requiredApprovals(...).separationOfDuties(true) / .tool(...))` builds the same validated, snapshotted `WorkflowDefinition` as JSON. |
| **Typed Java tools + AOP** | `@AgentTool` methods receive `StepContext` with typed `input(Class)` / `output(stepKey, Class)` conversion via Jackson records. `AgentToolAspect` adds `weft.tool_*` counters/timers and timing logs around the proxy call. |
| **Spring Security integration** | Optional `weft-spring-security-starter`: stateless Basic or OAuth2/JWT, JSON 401/403 envelopes, endpoint role gates, `PrincipalResolver`; approval roles/SoD are enforced inside `ApprovalService`, not just at the URL. |
| **Idempotent side effects** | `StepContext.idempotencyKey()` is `<runId>:<stepKey>`, identical across retries. The demo refund tool enforces it with a Postgres primary-key ledger; the consumer app does the same for expense disbursement. |
| **Idempotent run submission** | Optional `Idempotency-Key` on `POST /api/runs`, stored with a SHA-256 workflow+input fingerprint; duplicates return the original run (replays 200, conflicts 409), including concurrent duplicates. |
| **Safe workflow expressions** | Conditions and templates use SpEL inside `SimpleEvaluationContext` + `MapAccessor` — no type references, constructors, or method calls. Definitions are validated strictly at registration. |
| **Snapshotted workflow versions** | Each run stores the definition it started with; publishing a new version never changes an in-flight run. Java workflow beans are re-published on startup only when the definition changed. |
| **Modern Java 21 / Spring** | Records for configs, inputs, outputs, approval votes, and API views; virtual threads for the web tier and step execution; `RestClient`; `JdbcClient` + `TransactionTemplate`; auto-configuration with conditional beans; `@DefaultValue` record binding; Spring AOP; `SmartInitializingSingleton`; Spring Security; Testcontainers; multi-module Maven. |
| **Observability** | Request-id correlated logs; Micrometer counters/timers for runs, attempts, retries, lease expiries, approvals (requested, decisions, **votes**), LLM tokens/cost, and `@AgentTool` calls; provisioned 24-panel Grafana dashboard; health/readiness probes. |
| **Audit trail** | Ordered `events[]`, per-attempt history, and per-step `approvalDecisions[]` (subject, roles at decision time, decision, comment, timestamp) through the API and dashboard. |
| **CI, releases & consumer proof** | GitHub Actions: `mvn verify` (unit + auto-config + Testcontainers integration + two-instance tests) and Docker image build; tag-triggered publishing to GitHub Packages; a separate expense-approval app consumes the starter artifacts. |
| **Demo systems included** | A simulated CRM (optional transient 503s, optional latency) and an idempotent refunds service, so the demo runs offline. |
| **No-dependency load & chaos tooling** | `loadtest/loadtest.mjs` and `loadtest/chaos.mjs` (Node 18+; Basic-auth aware), raw results committed under `loadtest/results/`. |

The bundled demo workflow, `refund-triage` (declared in `weft-demo`'s `WorkflowConfiguration`):

```
triage (LLM -> JSON risk/decision)
  → lookup_order (Java tool @AgentTool "lookup_order": RestClient GET demo CRM; retries transient 503s)
  → approval (two distinct approvers with role REVIEWER or FINANCE; never the requester; skipped when
              input.amount <= 250 and risk is not 'high')
  → issue_refund (Java tool @AgentTool "issue_refund": RestClient POST with Idempotency-Key <runId>:issue_refund)
  → reply (LLM, drafts customer email from the committed tool output)
```

`crash-probe` is a second Java workflow bean: one slow declarative `http` step (`slow_lookup`, 9 s simulated
delay via the demo CRM) followed by an `llm` step; `loadtest/chaos.mjs` uses it for the mid-step kill experiment.

## Measured results

Measured on 2026-12-19/20 on one laptop (AMD Ryzen 5 5600H, 6 cores / 12 threads, 23 GB RAM, Windows 11; demo app,
load generator, and PostgreSQL 16 in Docker Desktop on the same host). The benchmark groups and crash experiments
were re-measured on the secured build (Spring Security HTTP Basic, two-approver quorum, demo BCrypt cost 4). Full
method, per-step numbers, raw JSON, and caveats: [docs/BENCHMARKS.md](docs/BENCHMARKS.md).

| Experiment | Runs | Success | Throughput | E2E p50 / p95 / p99 | Submit p50 / p95 |
|---|---:|---:|---:|---|---|
| Baseline, 400 runs (two trials) | 400 | 100% | **48.5 – 60.3 runs/s** | 583 / 824 / 894 ms · 447 / 644 / 730 ms | 66 / 129 · 48 / 97 ms |
| Injected faults: every lookup fails twice | 100 | 100% | 16.0 runs/s | 1254 / 1518 / 1592 ms | 35 / 83 ms |
| Approval required on every run (two approvers, 100 ms reviewer delay) | 60 | 100% | 24.0 runs/s | 492 / 557 / 578 ms | 28 / 48 ms |

- **Baseline:** 1,200 runs across four trials, 100% `SUCCEEDED`; retry and lease-recovery counters were 0.
- **Faults:** 200 retries were scheduled and counted, all 100 runs still succeeded, and **100 refunds** were issued
  (one per run — no duplicates).
- **Approvals:** 60 parked runs, 120 approval decisions (reviewer + finance), 60 refunds; approval wait p50 146 ms
  (load generator, including the simulated review delay). A run stays parked after the first approval until a
  second distinct eligible approver votes. A parked run holds no worker.

**Security cost, honestly:** an initial run with default BCrypt (cost 10) for the demo accounts measured only
9.0–11.2 runs/s because stateless HTTP Basic re-hashes the password on every request (including every poll). The
demo encoder was lowered to BCrypt cost 4 for the public local accounts; the table above is the re-run. Production
should use JWT/OIDC (`weft.security.mode=jwt`) or gateway authentication rather than per-request password hashing.
Earlier unsecured builds measured 75–81 runs/s; the difference is not a controlled A/B.

**Three crash experiments** ([details](docs/BENCHMARKS.md#crash-experiment-a--hard-kill-while-parked-at-human-approval)):

| Experiment | What happened |
|---|---|
| **A. Hard kill while parked at approval** | Run `7c5f413e…` was `WAITING_APPROVAL` with zero votes; the app container was `docker kill`ed and restarted (new JVM in 5.4 s). The run was still parked with its prompt intact, then approved by `reviewer` and `finance` and `SUCCEEDED`. Ledger rows for its refund key: **1**. |
| **B. Hard kill mid-step** | `crash-probe`'s 9 s slow `http` step was `RUNNING` when the container was killed. After restart, attempt 1 was marked `LEASE_EXPIRED` (10.0 s), the step was re-queued and ran as attempt 2 (9.1 s), then `SUCCEEDED`. Prometheus: `weft_steps_attempts_total{outcome="lease_expired"} 1`. |
| **C. Rewind a finished side-effecting step** | The DB was rewound to re-queue `issue_refund` of an already-succeeded run. The `@AgentTool` refund call replayed with the **same** `refundId` (`RF-F5EAA232`, `replayed: true`); the ledger still had **exactly 1 row** and the run succeeded again. |

**Honest limits of these numbers:** the default LLM is the in-process mock (~0 ms), so real LLM latency/cost are
not measured; the demo CRM/refund endpoints add ~20 ms of simulated latency each, and tool calls add a local HTTP
round trip back into the demo plus AOP instrumentation; the load generator authenticates every request and polls
over the same HTTP API, competing for CPU on the same laptop; single-instance throughput only (multi-instance
correctness is tested separately); trial variance was roughly ±20–24% in this session; Experiment C is a
SQL-simulated crash window, not a live kill between the remote call and commit. Full caveats are in
[docs/BENCHMARKS.md](docs/BENCHMARKS.md#what-was-measured--and-what-was-not).

## Tests

**123 tests in the weft reactor, 0 failures** (`./mvnw test`, ~45 s), plus **4 integration tests** in the separate
consumer app. Weft integration tests start a real PostgreSQL 16 container with Testcontainers (same
`postgres:16-alpine` image as Compose); `MultiInstanceIT` starts **two complete application contexts** against one
database, and `JwtSecurityIT` runs an embedded JWKS endpoint and real RS256 tokens through the OAuth2 resource
server filter chain.

- **`weft-core` (55 unit tests):**
  - `WorkflowValidatorTest` (15): strict JSON schema, unknown fields, duplicate keys, step-type configs, retry
    bounds, template/condition validation, tool steps must reference a registered handler, approval-policy fields
    (role names, duplicates, limits, legacy defaults).
  - `ToolExecutorTest` (8): typed `StepContext` input/output conversion, JSON normalisation of records/scalars/
    null, retryability preserved from `ToolException`, unexpected exceptions and unknown tools fail permanently,
    registry duplicate/blank-name rejection.
  - `WorkflowDslTest` (5): DSL produces the same validated, round-trippable definition as JSON; approval policy
    configuration and legacy defaults; one action per step; duplicate keys rejected by the validator.
  - `ExpressionsTest` (7), `RetryPolicyTest` (5), `LlmExecutorTest` (5), `MockLlmProviderTest` (5),
    `WeftPropertiesTest` (2), `PrincipalTest` (3): SpEL sandbox, backoff math, JSON-code-fence handling, mock
    triage/reply/pricing, property defaults, role normalisation and subject validation.
- **`weft-spring-boot-starter` (23 tests):**
  - `AgentToolAopTest` (3): `@AgentTool` calls go through the Spring proxy, `AgentToolAspect` records
    `weft.tool.invocations` / `weft.tool.duration` by tool + outcome, failures keep retryability, disabling AOP
    still runs tools without instrumentation.
  - `AgentToolScannerTest` (4): method-name fallback, signature validation (exactly one `StepContext`), public/
    non-final requirement for proxying, duplicate tool name rejection.
  - `WeftAutoConfigurationTest` (6): all engine beans from a plain context, bound defaults, LLM provider selection
    (`mock` / `openai` / custom bean), user overrides, starting without any `MeterRegistry` bean (SimpleMeterRegistry
    fallback) with zero-event counters pre-registered, `weft.enabled=false` backs everything off.
  - `WeftWebAutoConfigurationTest` (5): HTTP layer on by default, `weft.http.enabled=false`, back-off when core
    services are missing or the app is not servlet-based, user controller overrides.
  - `ApiKeyInterceptorTest` (5): legacy API-key gate for writes; reads stay open.
- **`weft-spring-security-starter` (10 tests):**
  - `WeftSecurityAutoConfigurationTest` (5): `SecurityContextPrincipalResolver` registered, custom filter chain
    and custom resolver back-off, disabling, back-off without core services, property normalisation.
  - `WeftJwtAuthenticationConverterTest` (3): `roles`/`groups`/`scope`/`scp` claims become `ROLE_*` authorities;
    space-separated and array claims; preferred-username fallback.
  - `SecurityContextPrincipalResolverTest` (2): authenticated principal mapping, anonymous/missing → null.
- **`weft-demo` (35 integration tests with real PostgreSQL):**
  - `EngineIT` (11): drives the lifecycle directly — durable parking/resume with the real two-approver policy,
    rejection, lease expiry + **fencing** of a stale worker's late success/failure, final-attempt expiry failure,
    approval timeout, retryable vs non-retryable failure and backoff, workflow snapshot immutability, idempotency
    replay/conflict, concurrent duplicate submissions converging on one run.
  - `ApprovalAuthorizationIT` (5): role eligibility (403 `ROLE_REQUIRED`, legacy fail-closed), separation of
    duties and unverifiable runs, quorum with idempotent duplicate votes and `409 ALREADY_DECIDED`, veto while a
    quorum is pending, partial-quorum expiry keeping votes.
  - `EndToEndIT` (7): full stack over real HTTP — low-amount runs skip approval and issue exactly one refund
    through `@AgentTool` steps, transient CRM faults retry then park for two approvals (reviewer + finance),
    high-risk language forces approval and rejection has no side effect, idempotent resubmission, 12 concurrent
    runs get distinct refunds, structured correlated errors + unknown-tool rejection, health/metrics/dashboard/
    stats/workflows served.
  - `SecurityIT` (5): public static assets/health/demo stand-ins and bundled `/weft/` assets vs JSON 401 with
    request id (including the no-`WWW-Authenticate` Ajax variant that avoids browser Basic prompts), wrong password
    401, endpoint role gates (finance cannot submit, requester cannot register workflows, admin can, Prometheus
    requires admin), full two-approver flow over HTTP with `403 ROLE_REQUIRED` for the requester and the
    approval-policy fields (`approvalsRequired`, `approverRoles`, `separationOfDuties`, `approvalTimeoutSeconds`),
    self-approval blocked by SoD for a reviewer who submitted their own run, reviewer rejection via HTTP.
  - `JwtSecurityIT` (2): real RS256 bearer tokens verified against an embedded JWKS endpoint in `mode=jwt` — 401
    JSON envelope without Basic challenge, malformed token 401, `roles`/`groups`/`scope` claims mapped to endpoint
    roles (`RUNNER` submits, `FINANCE`-only 403, Prometheus ADMIN-only), and a two-approver flow where JWT
    subjects/roles drive `ROLE_REQUIRED`, quorum, and `SELF_APPROVAL_FORBIDDEN`.
  - `ManualRetryIT` (3): admin-only `POST /api/runs/{id}/retry` on a failed HTTP step (anonymous 401,
    requester/finance 403), attempt counter kept while the budget grows (`maxAttempts` 1→2→3), CRM 503s retried
    until success followed by remaining steps, `409 RUN_NOT_FAILED` / `NO_FAILED_STEP` / `404 RUN_NOT_FOUND`, and
    a rejected approval step retried into a fresh decision round with prior audit events kept.
  - `MultiInstanceIT` (1): two full app instances on one PostgreSQL — cross-instance lease takeover, fenced stale
    completion (`weft_steps_stale_completions`), a 12-run batch with no duplicate refunds, approval parked on one
    instance decided through the other.
  - `ApiKeySecurityIT` (1): legacy API-key mode (security starter disabled) still works for starter-only users.
- **`weft-expense-approval` (4 integration tests, separate repository, no weft source):** low-value claim needs
  only manager approval (finance stage `SKIPPED`), high-value claim needs manager then finance with self-approval
  blocked, rejection stops before payment, and a SQL-rewound disbursement replays the same `paymentId` without a
  second budget decrement.

## Try it

Submit a run as the requester:

```bash
curl -s -u requester:requester -X POST http://localhost:8088/api/runs \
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

The response is the run detail (status `RUNNING` or `WAITING_APPROVAL`, with `steps[]` and `createdBy`). The demo
CRM returns HTTP 503 twice; the `lookup_order` tool wraps those as retryable `ToolException`s, the engine retries
with backoff, then the run parks at the `approval` step. Approve it with **two distinct eligible approvers**:

```bash
RUN_ID=...        # from the POST response
STEP_ID=...       # steps[] entry where key == "approval"
# requester (RUNNER only) is refused: 403 ROLE_REQUIRED
curl -s -u requester:requester -X POST "http://localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision" \
  -H 'Content-Type: application/json' -d '{"decision":"approve","comment":"self"}'

# first approver: reviewer (vote recorded, run stays WAITING_APPROVAL at 1 of 2)
curl -s -u reviewer:reviewer -X POST "http://localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision" \
  -H 'Content-Type: application/json' -d '{"decision":"approve","comment":"Order verified"}'

# second approver: finance (quorum of 2 satisfied, run resumes)
curl -s -u finance:finance -X POST "http://localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision" \
  -H 'Content-Type: application/json' -d '{"decision":"approve","comment":"Budget confirmed"}'
```

`issue_refund` and `reply` then run and the run reaches `SUCCEEDED`. Or open http://localhost:8088: sign in as
`requester`, choose **Aarav Sharma**, tick **Inject CRM fault**, press **Start workflow**; when the approval box
appears (0 of 2 approvals, eligible roles REVIEWER, FINANCE), use **Sign in** in the header to switch to
`reviewer` and approve (1 of 2), then switch to `finance` and approve; the run completes with both votes shown.

Resubmitting the same `POST /api/runs` with `Idempotency-Key: demo-1042` returns the original run (`200`,
`Idempotency-Replayed: true`). Reusing the key with different input returns `409 IDEMPOTENCY_KEY_REUSED`.

If a run ends `FAILED`, an admin can re-queue its failed step (fresh attempt budget, attempt counter kept; the
worker picks it up and continues from committed outputs):

```bash
curl -s -u admin:admin -X POST "http://localhost:8088/api/runs/$RUN_ID/retry"
```

Load test and crash-recovery driver (both default to the demo accounts; credentials are flags/env vars):

```bash
node loadtest/loadtest.mjs --label baseline --runs 200 --concurrency 32
node loadtest/loadtest.mjs --label faults --runs 100 --concurrency 24 --faultRate 1
node loadtest/loadtest.mjs --label approval --runs 60 --concurrency 12 --scenario approval --reviewDelayMs 100

# crash experiment A (kill/restart the app container or process between the two commands)
node loadtest/chaos.mjs start-waiting
node loadtest/chaos.mjs resume-approval

# crash experiment B: check-probe / start-probe → docker kill weft-app → docker start weft-app → await-probe
node loadtest/chaos.mjs check-probe
```

The complete endpoint reference, Java DSL/tool API, approval policies, security configuration, workflow JSON
schema, error codes, metrics, and environment variables are in [docs/API.md](docs/API.md).

## Design decisions (short version)

- **Framework-first, demo-second:** `weft-core` + `weft-spring-boot-starter` (+ optional
  `weft-spring-security-starter`) hold the reusable engine and integration; `weft-demo` and the separate
  `weft-expense-approval` app consume it. The starter registers everything through auto-configuration rather than
  component-scanning `dev.weft`, so it works from any application package and every bean backs off when the app
  supplies its own.
- **Java DSL over a typed tool SPI, with persisted definitions:** the DSL produces the same `WorkflowDefinition`
  JSON snapshot the engine already needed, while tool bodies stay compiled Java behind `@AgentTool` and a tool
  name. Workflow validation checks tool names against the live registry at startup.
- **Spring AOP for tool cross-cutting concerns:** a single `@Aspect` around `@AgentTool` methods keeps metrics
  and timing logs out of every tool implementation. It still lets tools run (unproxied) if AOP is disabled.
- **Authorization is a workflow concern, not a user database:** weft never stores users or passwords. It accepts
  a `Principal` (subject + roles), and `ApprovalService` enforces role eligibility, quorum, and separation of
  duties under the step/run row locks. The optional security starter supplies authentication from HTTP Basic or
  OAuth2/JWT and coarse endpoint role gates; Spring Security can be replaced by any `PrincipalResolver`/filter
  chain. A workflow cannot bypass a policy by calling a URL.
- **Approval votes are durable:** `approval_decisions` records every vote with the subject and roles at decision
  time; a partial approval leaves the run parked and is visible in the API/dashboard; duplicate votes are
  idempotent and changed votes conflict.
- **Manual retry preserves fencing:** a retried step keeps its attempt counter and gains additional allowed
  attempts (`max_attempts`), so a stale result from before the retry is still fenced and history remains monotonic.
  Failed approval steps restart cleanly by clearing the previous round's votes (events retain the audit trail).
- **Generic customizable dashboard lives in the starter:** `/weft/` is static, dependency-free HTML/CSS/JS that calls
  only the public JSON API; it adds no server-side state (preferences are per-browser) and works with any auth mode
  the host configures. The demo's `/` dashboard remains the curated showcase.
- **Ajax 401 responses skip the Basic challenge:** the security starter omits `WWW-Authenticate` when a request
  carries `X-Requested-With: XMLHttpRequest`, so dashboard fetches get a JSON 401 instead of hanging on the
  browser's native Basic-auth dialog; regular requests and curl still receive the challenge header.
- **PostgreSQL as queue + state store:** one dependency gives ACID state transitions, `SKIP LOCKED` claiming,
  partial indexes, JSONB, and the audit log in the same transaction. Claiming and state changes can never
  disagree.
- **Leases + attempt fencing, not locks held by a process:** a crashed worker cannot hold a lock, and a stalled
  worker that wakes up late is rejected at commit (`status = RUNNING`, same `lease_owner`, same `attempt`).
  `MultiInstanceIT` proves takeover between two real app instances.
- **Lock order `step_runs → runs` everywhere** (worker commit, reaper, approval decision) to keep them
  deadlock-free.
- **Explicit SQL with `JdbcClient` + `TransactionTemplate`** so row locks, `FOR UPDATE`, `SKIP LOCKED`, and
  partial indexes are visible in the stores rather than generated.
- **Virtual threads for steps** (I/O-bound LLM/HTTP/tool calls) behind a semaphore that bounds in-flight work per
  instance; the web tier also runs on virtual threads.
- **Snapshotted workflow definition per run** so publishing a new version cannot mutate in-flight runs.
- **Deterministic offline mock LLM by default** with a pluggable OpenAI-compatible provider.
- **MeterRegistry fallback:** the engine starts without actuator; metrics go to Boot's registry when present and
  to an in-process `SimpleMeterRegistry` otherwise.

The longer version — state machines, lock order, exact SQL, fencing, auto-configuration, approval authorization,
tool execution, failure modes, and alternatives considered — is in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).
For a code-level walkthrough (startup timeline, bean graph, transaction/fencing protocol, proxy/AOP call path,
data shapes, extension recipes, debugging SQL) see [docs/INTERNALS.md](docs/INTERNALS.md).

## Limitations

This is a focused framework + demo, not a platform. Things it deliberately does not do (and what I'd build next):

- **Sequential steps only** — no parallel branches, loops, timers, or child workflows. Multi-level approvals are
  sequential approval steps; quorum within one step is supported.
- **No user/role management or multi-tenancy** — identity comes from the host application (demo: in-memory HTTP
  Basic users; JWT/OIDC mode is available). There is no admin UI, tenant isolation, or RBAC beyond endpoint roles
  and approval-step policies.
- **Tool code is not versioned** — a run snapshots its declarative workflow definition, but a `@AgentTool` body is
  live Java. Deploying changed tool logic affects in-flight runs when they execute their next tool step, and
  removing a tool handler breaks workflows that reference it. Temporal-style deterministic replay is out of scope.
- **Textual templating for declarative steps** — `{{ … }}` is not JSON-escaping, so a quote in an input breaks a
  JSON request body or can confuse a prompt. Prefer tool steps when you need typed payloads; a JSON-tree renderer
  is the next fix for declarative steps.
- **SSRF is possible through `http` steps** — workflow authors can point a declarative `http` step at internal URLs;
  Java tool steps are code you already trust/deploy. A real deployment serving untrusted workflow definitions needs
  an egress allowlist.
- **HTTP Basic re-authenticates every request** — the demo relies on in-memory accounts and a deliberately weak
  BCrypt cost for local use, and the demo stand-in endpoints (`/api/demo/**`) are public so tools can call them
  without user context. Use `weft.security.mode=jwt`, a real IdP, and network controls in production.
- **Manual retry is operator-driven and run-level** — `POST /api/runs/{id}/retry` re-queues the failed step of a
  `FAILED` run, but there is no scheduled dead-letter queue, no automatic retry of rejections, and no way to
  re-drive an arbitrary step or edit context first. Retrying a failed approval step clears the prior round's
  decisions (its events stay in the audit log).
- **LLM latency/cost are not benchmarked** — the mock is ~0 ms and token/cost numbers are estimates at
  `gpt-4o-mini` list prices. A benchmark against a local OpenAI-compatible stub with injected latency is the next
  measurement.
- **Scale is unproven** — multi-instance *correctness* is tested with two real contexts, but no multi-instance
  throughput or soak numbers exist; only one JVM was benchmarked. The definition snapshot also duplicates workflow
  JSON per run.
- **Known zero-event metric series only** — common zero-event counters (runs finished by status are handled in
  the Grafana queries with `or vector(0)`; engine attempt/retry/skip/vote/decision/retry counters are pre-registered
  at 0). Histograms for steps or approval wait still show "No data" until the first observation.
- **Dashboard customization is browser-local** — the `/weft/` dashboard has no server-side saved views, user
  profiles, or role-aware UI hiding; preferences live in `localStorage` and admin actions are enforced by the API
  (a non-admin sees a Forbidden error). "Remember in this browser" stores Basic credentials or bearer tokens in
  browser storage; leave it unchecked for session-only storage, or use the demo's local accounts only. There is
  still no user/role administration UI or workflow delete (the API has no delete endpoint; register a new version
  instead).

## Repository map

```
pom.xml                         Maven parent (packaging pom), modules below
.github/workflows/              ci.yml (verify + Testcontainers tests + Docker build), publish.yml (GitHub Packages)
weft-core/                      engine + workflow model/DSL + approval authorization + tool SPI + Flyway V1/V2 (library jar)
  src/main/java/dev/weft/
    api/                        ApiException (int status, no spring-web dependency)
    auth/                       Principal (subject + normalised roles)
    common/                     JsonCodec (strict + typed conversion), RowSupport
    config/                     WeftProperties (@ConfigurationProperties record with @DefaultValue defaults)
    engine/                     WorkerLoop (poll/execute/heartbeat/reap), StepLifecycleService (fenced
                                transitions), Advancer, Expressions (sandboxed SpEL), WeftMetrics
    executor/                   LlmExecutor + Mock/OpenAI-compatible providers + pricing, HttpExecutor
    run/                        RunService (submit, idempotency, manual retry), ApprovalService (role/quorum/SoD),
                                ApprovalDecisionStore, stores (RunStore, StepStore, AttemptStore, EventStore),
                                RunViewFactory, RunViews
    workflow/                   WorkflowDefinition/StepDefinition/configs, WorkflowValidator, WorkflowStore,
                                WorkflowService
    workflow/dsl/               Workflow, StepBuilder — the Java DSL
    tool/                       StepContext, StepHandler, ToolRegistry, ToolExecutor, ToolException
  src/main/resources/db/migration/V1__init.sql, V2__approval_authorization.sql
weft-spring-boot-starter/       auto-configuration + optional HTTP API + @AgentTool AOP + ops dashboard (library jar)
  src/main/java/dev/weft/
    autoconfigure/              WeftAutoConfiguration, WeftWebAutoConfiguration, WeftAopAutoConfiguration,
                                AgentToolScanner, WorkflowRegistrar
    tool/                       @AgentTool annotation
    aop/                        AgentToolAspect (Micrometer counter/timer + logs)
    web/                        RunController, WorkflowController, StatsController, StatsExtension,
                                ApiExceptionHandler, RequestIdFilter, ApiKeyInterceptor, WeftWebConfig,
                                PrincipalResolver
  src/main/resources/
    META-INF/spring/...AutoConfiguration.imports
    META-INF/resources/weft/    index.html, weft-dashboard.css, weft-dashboard.js (generic customizable dashboard at /weft/)
weft-spring-security-starter/   optional Spring Security integration (library jar)
  src/main/java/dev/weft/security/
    WeftSecurityAutoConfiguration (filter chain, JSON 401/403, endpoint role gates, resolver; Ajax 401 skips Basic challenge)
    WeftSecurityProperties, SecurityContextPrincipalResolver, WeftJwtAuthenticationConverter
  src/main/resources/META-INF/spring/...AutoConfiguration.imports
weft-demo/                      sample Spring Boot app built on both starters (executable jar)
  src/main/java/dev/weft/demo/
    WeftDemoApplication, DemoSecurityConfiguration (demo users)
    WorkflowConfiguration       refund-triage (2-approver policy) and crash-probe as @Bean Workflow DSL definitions
    tools/                      CrmTools, RefundTools (@AgentTool + RestClient), typed records, ToolNames
    DemoController, DemoData, DemoOrder, DemoRefundStore (contributes refundsInLedger to /api/stats)
  src/main/resources/           application.yml, logback-spring.xml, static/ demo dashboard (sign-in, vote progress, Ops console link)
  src/test/java/dev/weft/       EngineIT, ApprovalAuthorizationIT, EndToEndIT, SecurityIT, JwtSecurityIT,
                                ManualRetryIT, MultiInstanceIT, ApiKeySecurityIT + Testcontainers support
loadtest/                       loadtest.mjs, chaos.mjs (Basic-auth aware), results/*.json (raw evidence)
ops/                            prometheus.yml (HTTP Basic for the admin scrape), Grafana provisioning + 24-panel dashboard
docs/                           ARCHITECTURE.md, INTERNALS.md, API.md, BENCHMARKS.md, screenshots/
docker-compose.yml, Dockerfile, Makefile, .env.example, mvnw
```

A separate consumer application lives outside this reactor in the sibling
[`weft-expense-approval`](https://github.com/rishabh-j-23/weft-expense-approval) repository: it depends on the
published GitHub Packages starter artifacts, defines an expense-claim workflow with manager and finance approval
levels, and has its own tests and README.

## Documentation

| Document | What's in it |
|---|---|
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Module map, state machines, SQL, fencing, worker path, approval authorization, security architecture, Java DSL + `@AgentTool` execution, auto-configuration, decisions and limitations |
| [docs/INTERNALS.md](docs/INTERNALS.md) | Code-level walkthrough: startup order, bean graph, request/worker paths, transaction and fencing protocol, approval decision internals, security filter chain, tool proxy/AOP mechanics, data shapes, extension recipes, debugging playbook, invariants |
| [docs/API.md](docs/API.md) | Every endpoint, bundled `/weft/` dashboard, Java DSL/tool API, approval policy fields, Spring Security modes, workflow JSON schema, expressions, statuses, events, error codes, metrics, properties |
| [docs/BENCHMARKS.md](docs/BENCHMARKS.md) | Method (including the Basic-auth performance note), raw results, crash experiments A/B/C, database footprint, caveats |

## License

MIT — see [LICENSE](LICENSE).
