# weft

[![CI](https://github.com/rishabh-j-23/weft/actions/workflows/ci.yml/badge.svg)](https://github.com/rishabh-j-23/weft/actions/workflows/ci.yml)

**A durable execution framework for AI agents - crash-safe workflows in Java 21 + Spring Boot + PostgreSQL.**

> **Proof at a glance:** durable `agent` step with a persisted tool-calling loop, per-tool-call human approvals and
> guardrails · **168 tests, 0 failures** (unit + auto-config + Testcontainers crash matrix + two-instance takeover)
> · **30/30** agent scenarios correct vs **29/30** for the fixed workflow · live kill/restart while parked at a
> tool-call approval resumes and issues exactly one refund · [benchmarks](docs/BENCHMARKS.md) ·
> [2-minute demo script](docs/DEMO.md) · [deploy guide](docs/DEPLOY.md)

Weft is a Spring Boot starter plus a small engine for AI-agent style workflows: sequential `llm`, `http`,
`approval`, Java `tool`, and durable **`agent`** steps that survive process crashes, retry transient failures with
backoff, pause for human review without holding a thread, enforce role-based approval policies, and make retried
side effects safe through idempotency keys. An `agent` step is a persisted tool-calling loop: the model can request
registered tools over several turns, every tool call is checkpointed with its own idempotency key before it runs,
and a human approval gate can park the whole run mid-loop. PostgreSQL is both the queue and the state store - no
broker, no external workflow service, and every state transition is an explicit transaction you can read in the SQL.

Workflows and tools are **Java first**: declare workflows as `Workflow` beans with a typed DSL and expose tools as
`@AgentTool` bean methods. Approvals are policy-aware (eligible roles, quorum, separation of duties), and an
optional Spring Security starter wires HTTP Basic or OAuth2/JWT into the API. The repository is a Maven reactor:

| Module | What it is |
|---|---|
| **`weft-core`** | Engine, stores, workflow model + Java DSL, approval authorization, tool SPI (typed tools + JSON Schema), durable agent loop + tool-calling model SPI, sandboxed SpEL expressions, Flyway migrations. No web layer. |
| **`weft-spring-boot-starter`** | Spring Boot auto-configuration (every bean overridable), optional JSON HTTP API, `@AgentTool` discovery (context-only and typed agent tools), a Spring AOP aspect that times/instruments tool calls, and the bundled customizable **`/weft/` operations dashboard** with an agent timeline. |
| **`weft-spring-security-starter`** | Optional Spring Security auto-configuration: stateless filter chain, HTTP Basic or OAuth2 resource server (JWT), JSON 401/403, endpoint role gates, and the `PrincipalResolver` that feeds authenticated identities into approval policies. |
| **`weft-demo`** | Sample app built on both starters: `incident-response` (flagship durable SRE agent), `refund-triage`, `support-agent` (durable tool-calling agent) and `crash-probe` as Java workflow beans, tools using `RestClient`, sign-in dashboard, demo accounts, stand-in CRM/refund/incident endpoints, actuator, integration tests. |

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
  of duties, timeout), vote list with subjects/roles, comment + approve/reject actions - including dynamic
  per-tool-call approvals on a parked `agent` step (the step exposes the pending tool call's policy).
- **Inspect agent runs:** an agent panel per `AGENT` step with model, turns, tool-call count, token/cost usage,
  final output, each durable tool call (arguments, idempotency key, status, approval prompt/votes/decider, result or
  error) and the persisted transcript.
- **Manage failures:** retry the failed step of a `FAILED` run (ADMIN) right from the inspector.
- **Manage workflows (visual builder + JSON):** edit any definition in a **visual builder** - steps with
  when/retry conditions, type-specific forms for LLM/HTTP/approval/tool/agent, a tool picker backed by
  `GET /api/tools` (names, descriptions, JSON Schema), agent profile picker, output schema JSON, per-tool approval
  rows, add/remove/reorder steps - while the **JSON** tab remains one click away for full control. Register/update
  publishes a new version through `POST /api/workflows`; a template starts a new workflow.
- **Reusable agent profiles:** a **profiles** section lists, creates, edits and deletes config presets
  (`/api/agent-profiles`, ADMIN writes). Agent steps reference a profile and inherit its model, prompts, tool
  allowlist, budgets and per-tool approvals, overriding any field inline; the resolved config is snapshotted at
  registration. Validation errors are shown inline before/after saving.
- **Read-only effective config:** a **Config** drawer (`GET /api/config`, ADMIN) shows the worker, LLM provider,
  engine flags and security mode bound at startup with API keys masked, so you know what is deployed without
  reading env files.
- **Customize everything:** show/hide/reorder KPI cards (core stats + any `StatsExtension` fields such as
  `refundsInLedger`), show/hide panels with automatic layout reflow, title, accent theme (emerald/blue/violet/amber),
  density, auto-refresh interval - persisted per browser in `localStorage`, reset to defaults anytime, and
  **exported/imported** as a `weft-dashboard-config.json` file to share a setup across browsers.

![Generic weft operations dashboard](docs/screenshots/05-control-room.png)

![Dashboard customization drawer](docs/screenshots/06-control-room-customized.png)

<table>
<tr>
<td width="50%"><img src="docs/screenshots/10-workflow-builder.png" alt="Visual workflow builder editing the support-agent workflow: step cards, agent profile picker, tool allowlist chips, budgets, output schema and per-tool approval rows"></td>
<td width="50%"><img src="docs/screenshots/11-agent-profiles.png" alt="Agent profiles panel: reusable refund-policy config listed and editable as JSON"></td>
</tr>
<tr>
<td width="50%"><img src="docs/screenshots/12-effective-config.png" alt="Read-only effective configuration drawer showing engine, worker, LLM provider and security settings with masked secrets"></td>
<td width="50%"></td>
</tr>
</table>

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

### Durable agent steps (`agent`)

A tool-calling loop is easy to write in memory and hard to make durable: process death loses the transcript, a
retried loop can fire the same refund twice, and a human approval in the middle of a loop cannot hold a thread.
Weft's `agent` step makes the loop itself engine state. The model adapter performs one round trip at a time; the
engine persists every turn, executes tools through the same `@AgentTool` registry, and parks/resumes the step
across workers and deployments.

```java
@Bean
Workflow supportAgent() {
    return Workflow.named("support-agent")
            .step("resolve", s -> s.name("Resolve refund with durable agent").retry(3, 300, 2.0, 2000)
                    .agent(AgentConfig.builder()
                            .system("You are a careful refund support agent. Finish with strict JSON "
                                    + "{\"refundId\":\"\",\"status\":\"\",\"summary\":\"\"}.")
                            .prompt("Order: {{ input.orderId }} | Amount: {{ input.amount }} | {{ input.message }}")
                            .tools("get_order", "issue_refund_for_order")
                            .toolApproval("issue_refund_for_order", new ApprovalConfig(
                                    "Approve refund of INR {{ input.amount }} for {{ input.orderId }}?",
                                    3600, List.of("REVIEWER", "FINANCE"), 2, true))
                            .maxTurns(8).maxToolCalls(6).maxIdenticalToolCalls(2)
                            .expectJson(true)
                            .outputSchema(Map.of("type", "object",
                                    "properties", Map.of("refundId", Map.of("type", "string"),
                                            "status", Map.of("type", "string"),
                                            "summary", Map.of("type", "string")),
                                    "required", List.of("refundId", "status", "summary")))
                            .build()))
            .step("reply", s -> s.llm("You are a warm, concise customer support agent.",
                    "Reply to {{ input.customerName }}. Outcome: {{ steps.resolve.output.summary }}"))
            .build();
}
```

Typed agent tools are ordinary `@AgentTool` methods whose first parameter is a record/POJO; the scanner turns the
class into JSON Schema (with optional `@ToolParam` docs/bounds) and the engine validates every model call against it:

```java
public record IssueRefundArgs(
        @ToolParam(description = "Order id", pattern = "ORD-[A-Za-z0-9-]+") String orderId,
        @ToolParam(description = "Amount in INR", minimum = 0.01) BigDecimal amount,
        @ToolParam(description = "Short reason", required = false, maxLength = 200) String reason) {}

@AgentTool(name = "issue_refund_for_order", description = "Issues a refund for an order")
public RefundResult issueRefund(IssueRefundArgs args, StepContext ctx) {
    // ctx.idempotencyKey() == "<runId>:<stepKey>:<toolCallId>", persisted before this call executes
    return refunds.post().uri("/refunds")
            .header("Idempotency-Key", ctx.idempotencyKey())
            .body(new RefundRequest(args.orderId(), args.amount(), args.reason()))
            .retrieve().body(RefundResult.class);
}
```

What the engine guarantees (and what the tests exercise):

- **Checkpointed turns.** The assistant message, requested tool calls and usage counters are committed in one
  fenced transaction (`agent_state`, `agent_tool_calls`); a crash never loses or re-asks for a model turn.
- **Per-call idempotency.** `<runId>:<stepKey>:<toolCallId>` is stored before the tool executes. A tool call left
  `RUNNING` by a dead worker is re-executed after lease recovery with the **same** key, so an idempotent tool
  (like the demo refund service) produces exactly one side effect.
- **Mid-loop human approval.** `toolApproval` uses the same `ApprovalConfig` semantics as approval steps (roles,
  distinct-approver quorum, separation of duties, timeout). The run parks in `WAITING_APPROVAL` with no lease; the
  decision endpoint works unchanged (optional `toolCallId`, inferred when omitted). Approval marks the call
  `APPROVED` and requeues the agent step; **rejection is fed back to the model as a `tool` error message** so it can
  finish without the side effect instead of failing the run. An approval timeout is also fed back as a denial.
- **Guardrails and budgets.** `maxTurns`, `maxToolCalls`, `maxTotalTokens`, `maxCostMicros`,
  `maxIdenticalToolCalls` (loop detection), explicit tool allowlist, JSON-Schema validation of tool arguments, and
  optional `outputSchema` validation of the final JSON answer (invalid answers are sent back for correction within
  the turn budget). Budget/loop stops fail the step with `agent.budget_exceeded` / `agent.loop_stopped` events.
- **Error feedback.** Tool exceptions, invalid arguments, unknown tools and human denials become `tool` messages
  the model can react to; transient model-provider errors use the step's normal retry policy.
- **Model SPI.** `ToolCallingModel` is a one-method interface: `MockAgentModel` (deterministic offline default) and
  `OpenAiCompatibleToolCallingModel` (`weft.llm.provider=openai`, native function calling) ship in core. Supply
  your own `ToolCallingModel` bean to use Spring AI, Anthropic, a local model, or a scripted eval model.
- **Observability.** `weft.agent.*` counters/timers, `agent.*` run events (`agent.started`, `agent.turn`,
  `agent.tool_call.*`, `agent.completed`, `agent.guardrail.triggered`), per-step `agent` view in the API
  (`status`, `model`, `turns`, `toolCallCount`, token/cost usage, `transcript`, `toolCalls[]` with approvals), and
  an agent timeline in the `/weft/` dashboard. `/api/stats` adds `agentSteps`, `agentTurns`, `agentToolCalls`,
  `agentPendingToolApprovals`, `agentDeniedToolCalls`, token/cost totals.

The engine does **not** let the model adapter own the loop: there is no hidden in-memory transcript, so restarting
a worker (or routing an approval to another instance) resumes from PostgreSQL with the persisted idempotency keys.
Live dashboard screenshots (headless Chrome against the running demo, captured during verification):

<table>
<tr>
<td width="33%"><img src="docs/screenshots/07-agent-awaiting-approval.png" alt="Agent step parked mid-loop for a two-person tool-call approval: policy chips, tool calls with idempotency keys, transcript"></td>
<td width="33%"><img src="docs/screenshots/08-agent-completed.png" alt="Completed agent step: schema-validated final output, both approvals, succeeded refund tool call with result"></td>
<td width="33%"><img src="docs/screenshots/09-agent-denied.png" alt="Denied tool call: reviewer rejection fed back to the model, run completes with status blocked and no refund"></td>
</tr>
</table>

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

```mermaid
flowchart LR
    subgraph App["Spring Boot app (any number of instances)"]
        API["REST API + /weft/ dashboard"] --> RS["RunService / ApprovalService"]
        W["WorkerLoop<br/>poll + leases + heartbeat + reaper"] --> LLM["LlmExecutor / HttpExecutor"]
        W --> TE["ToolExecutor + @AgentTool<br/>(context-only or typed)"]
        W --> ALE["AgentLoopExecutor<br/>durable tool-calling loop"]
        ALE --> TCM["ToolCallingModel<br/>mock / OpenAI-compatible / custom"]
        ALE --> TE
        RS --> LIF["StepLifecycleService / AgentPersistenceService"]
        ALE --> LIF
    end
    LIF -->|"fenced tx, lock order step_runs → runs"| DB[("PostgreSQL 16<br/>runs, step_runs, run_events,<br/>agent_state, agent_tool_calls,<br/>agent_tool_decisions")]
    DB -->|"FOR UPDATE SKIP LOCKED"| W
    API -->|"scrape /actuator/prometheus"| PROM["Prometheus"]
    GRAF["Grafana (30 panels)"] --> PROM
```

## What's inside

| Capability | How |
|---|---|
| **Durable queue & state** | Flyway migrations in `weft-core` (`V1` engine schema, `V2` approval authorization, `V3` durable agent state, `V4` reusable agent profiles, `V5` demo incident ledger); `runs`, `step_runs`, `step_attempts`, `run_events`, `approval_decisions`, `agent_state`, `agent_tool_calls`, `agent_tool_decisions`, `agent_profiles`, `workflows`, plus demo `demo_refunds` and `demo_remediations`. Claiming uses `FOR UPDATE SKIP LOCKED` against partial indexes. |
| **Durable agent loop (`agent` step)** | Persisted, resumable tool-calling loop: transcript + usage in `agent_state`, each model-requested call in `agent_tool_calls` with idempotency key `<runId>:<stepKey>:<toolCallId>` before execution. Typed argument JSON Schema from `@ToolParam`; output schema validation; `maxTurns` / `maxToolCalls` / token / cost / loop-detection guardrails; tool errors, invalid arguments and human denials fed back to the model. Lease replay re-executes a `RUNNING` call with the same key (verified: 1 side effect for 2 invocations). |
| **Dynamic tool-call approvals** | `toolApproval` policies reuse `ApprovalConfig` (roles, distinct-approver quorum, separation of duties, timeout) per tool or `"*"`; agents park in `WAITING_APPROVAL` mid-loop, decisions requeue the step, denials/timeouts become tool messages instead of failing the run. |
| **At-least-once steps, crash recovery** | Leases with heartbeat. An expired lease is re-queued by a reaper; **attempt number + lease owner** fence out stale workers that wake up late. Verified with a two-instance integration test and a container killed mid-step. |
| **Retries with exponential backoff + jitter** | Per-step policy (`maxAttempts`, `initialDelayMs`, `multiplier`, `maxDelayMs`); only transient errors retry. Delays are persisted as `scheduled_at`. |
| **Durable human approval + policy** | `approval` steps park the run (`WAITING_APPROVAL`) with no lease/worker; eligible roles, quorum of distinct approvers, separation of duties, rejection veto, timeout, and per-vote audit (`approval_decisions`). |
| **Operator retry of failed steps** | `POST /api/runs/{runId}/retry` (ADMIN) re-queues the `FAILED` step of a `FAILED` run with a fresh attempt budget while keeping the attempt counter (fencing token) and committed prior outputs; failed approval steps restart a fresh decision round. Records `step.retry_requested` and `weft_steps_manual_retries_total`. |
| **Customizable operations dashboard** | Bundled at `/weft/` by the boot starter (static HTML/CSS/JS, zero dependencies, API-only): manage runs, approvals, retries, workflows (**visual builder** with tool/profile pickers + JSON tab), reusable **agent profiles**, read-only effective **Config** drawer, stats/extensions, audit/LLM/agent timelines; customize KPI cards (show/hide/reorder), panels, title, accent, density, refresh interval plus **export/import** settings JSON; works with Basic, JWT bearer, API key or open APIs. |
| **Java workflow DSL** | `Workflow.named(...).step("key", s -> s.llm(...) / .http(...) / .approval(...).approvers(...).requiredApprovals(...).separationOfDuties(true) / .tool(...))` builds the same validated, snapshotted `WorkflowDefinition` as JSON. |
| **Typed Java tools + AOP** | `@AgentTool` methods receive either a `StepContext` (classic tools) or a typed record/POJO plus optional `StepContext` (agent tools); `ToolSchemaGenerator` emits JSON Schema and `ToolRegistry` stores name/description/schema/invoker. `AgentToolAspect` adds `weft.tool_*` counters/timers and timing logs around the proxy call. |
| **Spring Security integration** | Optional `weft-spring-security-starter`: stateless Basic or OAuth2/JWT, JSON 401/403 envelopes, endpoint role gates, `PrincipalResolver`; approval roles/SoD are enforced inside `ApprovalService`, not just at the URL. |
| **Idempotent side effects** | `StepContext.idempotencyKey()` is `<runId>:<stepKey>`, identical across retries. The demo refund tool enforces it with a Postgres primary-key ledger; the consumer app does the same for expense disbursement. |
| **Idempotent run submission** | Optional `Idempotency-Key` on `POST /api/runs`, stored with a SHA-256 workflow+input fingerprint; duplicates return the original run (replays 200, conflicts 409), including concurrent duplicates. |
| **Safe workflow expressions** | Conditions and templates use SpEL inside `SimpleEvaluationContext` + `MapAccessor` — no type references, constructors, or method calls. Definitions are validated strictly at registration. |
| **Snapshotted workflow versions** | Each run stores the definition it started with; publishing a new version never changes an in-flight run. Java workflow beans are re-published on startup only when the definition changed. |
| **Modern Java 21 / Spring** | Records for configs, inputs, outputs, approval votes, and API views; virtual threads for the web tier and step execution; `RestClient`; `JdbcClient` + `TransactionTemplate`; auto-configuration with conditional beans; `@DefaultValue` record binding; Spring AOP; `SmartInitializingSingleton`; Spring Security; Testcontainers; multi-module Maven. |
| **Observability** | Request-id correlated logs; Micrometer counters/timers for runs, attempts, retries, lease expiries, approvals (requested, decisions, **votes**), LLM tokens/cost, `@AgentTool` calls, and `weft.agent.*` (turns, tool calls/duration, tool-call approvals, guardrails, completions); per-step agent timeline in the API/dashboard; provisioned Grafana dashboard; health/readiness probes. |
| **Audit trail** | Ordered `events[]`, per-attempt history, and per-step `approvalDecisions[]` (subject, roles at decision time, decision, comment, timestamp) through the API and dashboard. |
| **Eval, comparison & live crash evidence** | 30-scenario end-to-end `support-agent` evaluation (`AgentEvalIT`), same 30 scenarios through the fixed `refund-triage` workflow for comparison (`AgentVsWorkflowEvalIT`), protocol-level OpenAI adapter tests, and live kill/restart experiments D/E while the agent is parked mid-loop (`loadtest/agent-chaos.mjs`). Raw results in `loadtest/results/{agent-eval,agent-vs-workflow,agent-chaos-*}.json`. |
| **CI, releases & consumer proof** | GitHub Actions: `mvn verify` (unit + auto-config + Testcontainers integration + two-instance tests, JaCoCo coverage and agent-eval artifacts uploaded) and Docker image build; tag-triggered publishing to GitHub Packages; a separate expense-approval app consumes the starter artifacts. |
| **Demo systems included** | Simulated CRM (optional transient 503s, optional latency), an idempotent refunds service, and incident-response stand-ins (incidents, logs, recent deploys, runbooks, health checks and an idempotent remediation ledger), so the demo runs offline. |
| **No-dependency load & chaos tooling** | `loadtest/loadtest.mjs` and `loadtest/chaos.mjs` (Node 18+; Basic-auth aware), raw results committed under `loadtest/results/`. |

**Flagship showcase: `incident-response` (durable SRE incident commander).** One `agent` step investigates a
production incident with six typed tools, pauses for on-call approval before the only mutating action, verifies
recovery and emits a schema-validated postmortem; a second step drafts the stakeholder update:

```
get_incident -> query_logs -> get_recent_deploys -> search_runbooks
  -> rollback_deployment  [approval: REVIEWER or ADMIN, separation of duties; denial/timeout fed back to the model]
  -> check_service_health -> strict JSON postmortem {incidentId, service, severity, rootCause, mitigation{...}, summary}
status_update (LLM -> 3-bullet stakeholder update built only from the postmortem facts)
```

Submit it from the `/weft/` dashboard or API with an incident id: `INC-2041` (checkout 5xx spike after release
4.8.2), `INC-2042` (catalog OOM after 7.1.0) or `INC-2043` (notification queue backlog). The agent correlates the
log error signature with the suspect deploy, reads the runbook, asks for approval to roll back to the previous
healthy version, executes the rollback once (idempotency ledger `demo_remediations`, key `<runId>:<stepKey>:<toolCallId>`),
verifies `healthy`, and returns the structured postmortem. Reject the rollback as `reviewer` and the denial is fed
back to the model, which completes the run with `mitigation.status: "blocked"`, empty `remediationId` and no
remediation row. `IncidentAgentIT` covers both paths end-to-end (parked at 5 turns / 6 tool calls completed;
`replayed: true` on a repeated remediation key).

The refund demo, `refund-triage` (declared in `weft-demo`'s `WorkflowConfiguration`):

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

`support-agent` is the durable agent workflow bean. One `agent` step calls typed tools `get_order` and
`issue_refund_for_order`; the refund tool is gated by a two-person REVIEWER/FINANCE approval (never the requester),
the final JSON answer is validated against an `outputSchema`, and a second `llm` step turns it into the customer
reply. With the offline mock model the full loop is deterministic: submit as `requester`, wait for
`WAITING_APPROVAL`, approve as `reviewer` and `finance`, and watch the step resume, issue exactly one refund and
complete. Reject as `reviewer` instead and the run still completes with `status: "blocked"` and no refund.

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

**Durable agent evaluation** (same 30 scenarios through two workflows, deterministic offline model; details in
[docs/BENCHMARKS.md](docs/BENCHMARKS.md#30-scenario-end-to-end-evaluation-agentevalit) and
[`loadtest/results/agent-vs-workflow.json`](loadtest/results/agent-vs-workflow.json)):

| Workflow | Task-correct scenarios | Runs `SUCCEEDED` | Refunds issued | Human decisions | Turns / model steps | Tool calls | Est. tokens (in + out) | Est. cost (micros) | Suite |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `support-agent` (durable agent) | **30/30** | **30/30** | 12 | 38 | 85 | 55 | 38,384 + 6,218 | 9,484 | 8.6 s |
| `refund-triage` (fixed workflow) | 29/30 | 13/30 | 13 (one wrong) | 31 | 43 | 50 | 3,963 + 1,657 | 1,590 | 5.8 s |

The fixed workflow is cheaper and simpler for the happy path, but it hard-fails on every denial and tool error
(17/30 runs `FAILED`) and auto-refunded a low-amount request that the scenario expected a human to deny, because
its approval gate is amount-based. The agent asks for approval per tool call, validates arguments, and feeds
denials and tool errors back to the model, so all 30 runs finish with a schema-valid outcome. With a real LLM the
agent's token/cost advantage would narrow; the numbers here are mock estimates and a real-LLM benchmark is still
the honest gap.

**Honest limits of these numbers:** the default LLM is the in-process mock (~0 ms), so real LLM latency/cost are
not measured; the demo CRM/refund endpoints add ~20 ms of simulated latency each, and tool calls add a local HTTP
round trip back into the demo plus AOP instrumentation; the load generator authenticates every request and polls
over the same HTTP API, competing for CPU on the same laptop; single-instance throughput only (multi-instance
correctness is tested separately); trial variance was roughly ±20–24% in this session; Experiment C is a
SQL-simulated crash window, not a live kill between the remote call and commit. Full caveats are in
[docs/BENCHMARKS.md](docs/BENCHMARKS.md#what-was-measured--and-what-was-not).

## Tests

**168 tests in the weft reactor, 0 failures** (`./mvnw test`), plus **4 integration tests** in the separate
consumer app. Weft integration tests start a real PostgreSQL 16 container with Testcontainers (same
`postgres:16-alpine` image as Compose); `MultiInstanceIT` starts **two complete application contexts** against one
database, and `JwtSecurityIT` runs an embedded JWKS endpoint and real RS256 tokens through the OAuth2 resource
server filter chain.

- **`weft-core` (77 unit tests):**
  - `WorkflowValidatorTest` (15): strict JSON schema, unknown fields, duplicate keys, step-type configs, retry
    bounds, template/condition validation, tool steps must reference a registered handler, approval-policy fields
    (role names, duplicates, limits, legacy defaults).
  - `AgentWorkflowTest` (9): agent DSL build, strict JSON round-trip, unknown-tool rejection, limits/budgets,
    output-schema and per-tool approval-policy validation, profile merge semantics (inline overrides, whole-list
    replacement), profile name validation, legacy step behaviour unchanged.
  - `ToolSchemaTest` (5): JSON Schema generation from records (required/optional, enums, arrays, numeric/string
    bounds), validator violations (`anyOf`/`additionalProperties`/patterns), typed `ToolDefinition` registry and
    context-only compatibility view.
  - `MockAgentModelTest` (4): deterministic lookup -> refund -> structured JSON answer policy, ineligible lookup and
    denied-refund feedback paths; incident-commander policy through approved rollback + health check; denied
    rollback producing a blocked postmortem.
  - `OpenAiCompatibleToolCallingModelTest` (3): OpenAI-compatible adapter against a local HTTP stub - native
    `tools`/`tool_calls` encoding, assistant tool-call and `tool` message replay, final answer parsing with usage
    fallback, retryable 5xx vs permanent 4xx `LlmException`, missing-key failure.
  - `ToolExecutorTest` (8): typed `StepContext` input/output conversion, JSON normalisation of records/scalars/
    null, retryability preserved from `ToolException`, unexpected exceptions and unknown tools fail permanently,
    registry duplicate/blank-name rejection.
  - `WorkflowDslTest` (5): DSL produces the same validated, round-trippable definition as JSON; approval policy
    configuration and legacy defaults; one action per step; duplicate keys rejected by the validator.
  - `ExpressionsTest` (7), `RetryPolicyTest` (5), `LlmExecutorTest` (5), `MockLlmProviderTest` (6),
    `WeftPropertiesTest` (2), `PrincipalTest` (3): SpEL sandbox, backoff math, JSON-code-fence handling, mock
    triage/reply/incident-update/pricing, property defaults, role normalisation and subject validation.
- **`weft-spring-boot-starter` (24 tests):**
  - `AgentToolAopTest` (3): `@AgentTool` calls go through the Spring proxy, `AgentToolAspect` records
    `weft.tool.invocations` / `weft.tool.duration` by tool + outcome, failures keep retryability, disabling AOP
    still runs tools without instrumentation.
  - `AgentToolScannerTest` (5): method-name fallback, legacy context-only signature, typed `(Args, StepContext)`
    tools with generated schema and argument conversion, public/non-final requirement for proxying, duplicate tool
    name rejection and clear invalid-signature errors.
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
- **`weft-demo` (57 integration tests with real PostgreSQL):**
  - `IncidentAgentIT` (2): flagship `incident-response` flow over real HTTP - diagnostics park at
    `rollback_deployment` (policy REVIEWER/ADMIN, 1 approval, SoD; requester refused `403`), reviewer approves,
    rollback runs once with its persisted idempotency key (ledger 1, replay returns same `remediationId`),
    `check_service_health` verifies recovery, final JSON postmortem + stakeholder update; denial path feeds the
    rejection back and completes `SUCCEEDED` with `mitigation.status: blocked`, no `check_service_health` call and
    zero remediation rows.
  - `AgentProfileIT` (1): dashboard configuration APIs over HTTP - `GET /api/tools` catalog with JSON Schema,
    `GET /api/config` ADMIN-only/masked values, agent profile CRUD (403 for non-admin, validation errors, version
    bump on update), workflow registration with `agent.profile` resolving and snapshotting the merged config
    (`profile` cleared), `UNKNOWN_AGENT_PROFILE` rejection, end-to-end run of a profile-backed agent (two-person
    approval -> one refund), and profile edits not mutating already-registered workflows.
  - `AgentEngineIT` (13): deterministic durable-agent tests with a scripted `ToolCallingModel` and the worker
    disabled - a `RUNNING` tool call reclaimed after lease expiry re-executes with the same idempotency key (2 tool
    invocations, 1 ledger side effect), external approval parks/resumes, expired approval is fed back, `maxTurns`
    plus manual retry resets the agent loop, identical-call loop detection, `maxToolCalls`, token and cost budgets,
    invalid tool arguments and unknown tools fed back without execution, schema-invalid final answers corrected
    within the turn budget, fatal invalid output and tool exceptions fed back to the model.
  - `AgentIT` (2): full HTTP stack - `support-agent` parks on the dynamic tool-call approval (role gate for the
    requester, `toolCallId` mismatch `409`, first vote stays `WAITING_APPROVAL`, idempotent replay / `409
    ALREADY_DECIDED`, second approver resumes), then issues exactly one refund, returns the schema-validated JSON
    answer and drafts the reply (events, agent timeline, `/api/stats` asserted); rejecting the tool call feeds the
    denial back, completes the run with `status: blocked` and leaves the refund ledger empty.
  - `AgentEvalIT` (1 test, **30 end-to-end scenarios**): deterministic evaluation over the real HTTP stack -
    12 issued (two-person approval), 6 denied, 4 over-amount refund-tool 422s, 3 schema-invalid zero amounts,
    5 unknown-order lookup failures; asserts outcomes, schema-valid output, tool-call states, reply step, and a
    ledger count equal to the 12 issued refunds. Raw results: `loadtest/results/agent-eval.json`.
  - `AgentVsWorkflowEvalIT` (1 test, **30 scenarios x 2 workflows = 60 runs**): runs the same scenarios through
    `support-agent` and `refund-triage`, asserting agent 30/30 task-correct vs fixed 29/30 (the fixed workflow
    auto-refunds a low-amount request the scenario expected a human to deny), 30/30 vs 13/30 runs `SUCCEEDED`,
    12 vs 13 refunds, and recording turns, tool calls, tokens and cost. Raw results:
    `loadtest/results/agent-vs-workflow.json`.
  - `EngineIT` (11): drives the lifecycle directly - durable parking/resume with the real two-approver policy,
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
  - `MultiInstanceIT` (3): two full app instances on one PostgreSQL - cross-instance lease takeover and fenced
    stale completion, a 12-run batch with no duplicate refunds, approval parked on one instance decided through
    the other; plus for `support-agent`: the tool-call approval parked on one instance resumed by the other with
    exactly one refund, and a `RUNNING` agent tool call taken over by the other instance with the same persisted
    idempotency key (one side-effect write for two tool invocations) while the stalled worker's late result is
    fenced out.
  - `ApiKeySecurityIT` (1): legacy API-key mode (security starter disabled) still works for starter-only users.
- **`weft-expense-approval` (4 integration tests, separate repository, no weft source):** low-value claim needs
  only manager approval (finance stage `SKIPPED`), high-value claim needs manager then finance with self-approval
  blocked, rejection stops before payment, and a SQL-rewound disbursement replays the same `paymentId` without a
  second budget decrement.

## Try it

**Flagship: launch the incident-response agent.** Submit as the requester, then approve the rollback as `reviewer`
(or `admin`):

```bash
curl -s -u requester:requester -X POST http://localhost:8088/api/runs \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: incident-2041' \
  -d '{
    "workflow": "incident-response",
    "input": {
      "incidentId": "INC-2041", "reporter": "on-call-bot",
      "title": "Checkout 5xx spike after release 4.8.2",
      "symptom": "p99 latency 2.4s and 18% HTTP 500s on POST /payments"
    }
  }'
# poll GET /api/runs/$RUN_ID until WAITING_APPROVAL, then (step key = investigate):
curl -s -u reviewer:reviewer -X POST "http://localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision" \
  -H 'Content-Type: application/json' -d '{"decision":"approve","comment":"Rollback approved"}'
```

The `investigate` step shows five turns of diagnostics (`get_incident`, `query_logs`, `get_recent_deploys`,
`search_runbooks`) then parks on `rollback_deployment`; after approval it rolls `checkout-api` back to `4.8.1`
through the idempotent remediation ledger, calls `check_service_health`, emits the schema-validated postmortem and
drafts the stakeholder update. Reject instead to see the denial fed back and a `blocked` mitigation. In the
dashboard: **Ops console** → `incident-response` → submit with the JSON above.

**Refund workflow.** Submit a run as the requester:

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

### Why not Temporal, Spring AI, or LangGraph?

- **Temporal** is a mature general-purpose workflow platform; if you already run it, model agent steps as Temporal
  activities/workflows. Weft is a smaller, embeddable alternative for Spring Boot + PostgreSQL teams that want no
  extra cluster and want AI-specific state (tool calls, approvals, token/cost budgets, JSON-Schema-validated tools)
  in the same database and schema as the workflow. The trade-off is a smaller ecosystem and no general-purpose
  SDK/long-history engine.
- **Spring AI** is the better choice for model/provider abstraction, chat memory and simple tool calling. Its tool
  loop executes in memory within one call; weft persists every turn and tool call, fences workers across crashes,
  and adds human-in-the-loop tool approvals and per-call idempotency around it. `ToolCallingModel` is deliberately
  a one-round-trip seam, so a Spring AI adapter could plug in; the repo ships dependency-light mock and
  OpenAI-compatible adapters to stay on Spring Boot 3.5 / Java 21.
- **LangGraph** is strong for graph-oriented multi-agent orchestration in Python with checkpointers. Weft targets
  JVM/Spring teams that want Java tools, Spring Security integration and PostgreSQL-native leasing instead of a
  Python runtime; it is not a general graph DSL.
- **Why a custom engine at all?** Building the lease/fencing/approval/agent loop with explicit SQL is the point of
  this project: it makes every state transition inspectable and gives a concrete story about crash safety,
  idempotency and human control. For a throwaway prototype, use Spring AI or a framework; for a durable production
  agent step, the hard parts are the ones weft makes explicit.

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

- **Sequential steps only** - no parallel branches, loops, timers, or child workflows. Multi-level approvals are
  sequential approval steps; quorum within one step is supported. Inside an `agent` step, model-requested tool
  calls are executed sequentially in order (no parallel tool calls yet), and the loop is bounded by guardrails.
- **Agent model adapters are intentionally narrow** - the only built-in tool-calling adapters are the offline
  `MockAgentModel` and an OpenAI-compatible `/chat/completions` client; Anthropic native tool use, Spring AI,
  MCP transports, RAG/vector tools, streaming and OpenTelemetry GenAI spans are extension points through the
  `ToolCallingModel` bean, not shipped integrations. The agent loop runs in-process while a step is leased; there
  is no separate agent server or per-token streaming.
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
- **LLM latency/cost are not benchmarked** - the mock model is deterministic (~0 ms agent turns) and token/cost
  numbers are estimates at `gpt-4o-mini` list prices. The OpenAI-compatible adapter is protocol-tested against a
  local HTTP stub, not against a live provider; a real-LLM benchmark with latency/cost distributions is the next
  measurement.
- **Scale is unproven** — multi-instance *correctness* is tested with two real contexts, but no multi-instance
  throughput or soak numbers exist; only one JVM was benchmarked. The definition snapshot also duplicates workflow
  JSON per run.
- **Known zero-event metric series only** — common zero-event counters (runs finished by status are handled in
  the Grafana queries with `or vector(0)`; engine attempt/retry/skip/vote/decision/retry counters are pre-registered
  at 0). Histograms for steps or approval wait still show "No data" until the first observation.
- **Dashboard customization is browser-local** — the `/weft/` dashboard has no server-side saved views, user
  profiles, or role-aware UI hiding; preferences live in `localStorage` (use Export/Import JSON to move them between
  browsers) and admin actions are enforced by the API
  (a non-admin sees a Forbidden error). "Remember in this browser" stores Basic credentials or bearer tokens in
  browser storage; leave it unchecked for session-only storage, or use the demo's local accounts only. There is
  still no user/role administration UI or workflow delete (the API has no delete endpoint; register a new version
  instead).

## Repository map

```
pom.xml                         Maven parent (packaging pom), modules below
.github/workflows/              ci.yml (verify + Testcontainers tests + Docker build), publish.yml (GitHub Packages)
weft-core/                      engine + workflow model/DSL + approval authorization + tool SPI + agent loop + Flyway V1-V5
  src/main/java/dev/weft/
    agent/                      AgentLoopExecutor (durable tool-calling loop), AgentPersistenceService (fenced
                                transcript/tool writes), AgentStateStore, AgentToolCallStore, AgentToolDecisionStore,
                                ToolCallingModel SPI, MockAgentModel, OpenAiCompatibleToolCallingModel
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
    workflow/                   WorkflowDefinition/StepDefinition/configs, AgentProfile/Store/Service (V4 reusable
                                profiles), WorkflowValidator, WorkflowStore, WorkflowService (profile resolution)
    workflow/dsl/               Workflow, StepBuilder - the Java DSL
    tool/                       StepContext, StepHandler, ToolRegistry, ToolExecutor, ToolException, ToolDefinition,
                                ToolParam, ToolSchemaGenerator, JsonSchemaValidator
  src/main/resources/db/migration/V1__init.sql, V2__approval_authorization.sql, V3__agent_steps.sql,
                                V4__agent_profiles.sql, V5__demo_incidents.sql
weft-spring-boot-starter/       auto-configuration + optional HTTP API + @AgentTool AOP + ops dashboard (library jar)
  src/main/java/dev/weft/
    autoconfigure/              WeftAutoConfiguration, WeftWebAutoConfiguration, WeftAopAutoConfiguration,
                                AgentToolScanner, WorkflowRegistrar
    tool/                       @AgentTool annotation
    aop/                        AgentToolAspect (Micrometer counter/timer + logs)
    web/                        RunController, WorkflowController, ToolController, AgentProfileController,
                                ConfigController, StatsController, StatsExtension, ApiExceptionHandler,
                                RequestIdFilter, ApiKeyInterceptor, WeftWebConfig, PrincipalResolver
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
    WorkflowConfiguration       incident-response (flagship SRE agent), refund-triage (2-approver policy),
                                support-agent (durable agent) and crash-probe DSL beans
    tools/                      CrmTools, RefundTools (context-only @AgentTool + RestClient), AgentTools (typed tools
                                get_order / issue_refund_for_order), IncidentTools (typed tools get_incident, query_logs,
                                get_recent_deploys, search_runbooks, rollback_deployment, check_service_health),
                                typed records, ToolNames
    DemoController, DemoData, DemoOrder, DemoRefundStore (contributes refundsInLedger to /api/stats)
    IncidentController, DemoIncidentData, DemoIncidentStore (incidents/logs/deploys/runbooks/health + idempotent
                                demo_remediations ledger; contributes remediationsInLedger to /api/stats)
  src/main/resources/           application.yml, logback-spring.xml, static/ demo dashboard (sign-in, vote progress, Ops console link)
  src/test/java/dev/weft/       EngineIT, ApprovalAuthorizationIT, AgentProfileIT, AgentEngineIT, AgentIT,
                                IncidentAgentIT, AgentEvalIT, AgentVsWorkflowEvalIT, EndToEndIT, SecurityIT,
                                JwtSecurityIT, ManualRetryIT, MultiInstanceIT, ApiKeySecurityIT + support
loadtest/                       loadtest.mjs, chaos.mjs, agent-chaos.mjs, agent-eval-real.mjs (Basic-auth aware), results/*.json (raw evidence)
ops/                            prometheus.yml (HTTP Basic for the admin scrape), Grafana provisioning + 30-panel dashboard
docs/                           ARCHITECTURE.md, INTERNALS.md, API.md, BENCHMARKS.md, DEPLOY.md, DEMO.md, blog/durable-agent-loop.md, screenshots/
render.yaml, fly.toml, railway.json   one-command deploy configs for the demo (see docs/DEPLOY.md)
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
| [docs/BENCHMARKS.md](docs/BENCHMARKS.md) | Method (including the Basic-auth performance note), raw results, crash experiments A/B/C/D/E (including the live agent-approval kill/restart), 30-scenario agent evaluation, agent-vs-fixed-workflow comparison, database footprint, caveats |
| [docs/DEPLOY.md](docs/DEPLOY.md) | Deploy the demo with Render Blueprint, Railway, Fly.io or Docker + Neon: env vars, smoke test, public-demo notes |
| [docs/DEMO.md](docs/DEMO.md) | 2-minute demo walkthrough (submit -> tool approval -> agent timeline -> denial path) and a short write-up outline |
| [docs/blog/durable-agent-loop.md](docs/blog/durable-agent-loop.md) | Long-form write-up: why in-memory tool loops aren't durable, the three tables, fencing, crash windows, approvals and the measured evidence |

## License

MIT — see [LICENSE](LICENSE).
