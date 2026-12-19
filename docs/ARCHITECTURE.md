# Architecture

Weft is a durable workflow framework for AI-agent style workflows: sequential steps of type `llm`, `http`,
`approval`, and Java `tool`, persisted in PostgreSQL. The design goal is **crash-safe, at-least-once step execution
with durable human-in-the-loop pauses and idempotent tools**, implemented with ordinary Spring Boot + JDBC and
no external workflow/orchestration dependency.

It is packaged **framework-first**: a reusable core and Spring Boot starter, plus a demo application that shows
the starter in use. The engine's mechanisms (claiming, leases, fencing, retries, approvals) are the same whether a
workflow is declared with the Java DSL or registered as JSON; Java tools are a first-class step type.

> This document explains the design and its trade-offs. For a code-level walkthrough — startup timeline, bean
> graph, exact transaction and fencing sequence, tool proxy/AOP mechanics, data shapes, extension recipes, and a
> debugging playbook — see [INTERNALS.md](INTERNALS.md).

## Goals and non-goals

Goals

- A run survives any process death: committed step outputs are never lost or recomputed, in-flight steps are
  recovered after their lease expires, parked approvals wait indefinitely without holding a worker.
- Safe under concurrency: any number of app instances can poll the same database; a step is executed by at most
  one live owner at a time and stale workers are fenced out of committing.
- Side-effecting tools can be retried safely because workflows attach stable idempotency keys.
- Workflows and tools are authored in Java: a typed workflow DSL for structure, `@AgentTool` Spring beans for
  tool logic with a typed `StepContext`, and no component scanning required from the application.
- Every transition is observable: a per-run audit trail, structured logs with run/step/request ids, and
  Prometheus metrics (including Spring AOP instrumentation around tool calls) backing a provisioned Grafana
  dashboard.
- The engine is small enough to read end to end: one process, one database, no broker.

Non-goals (deliberate, see [Known limitations](#known-limitations-and-what-id-build-next))

- Parallel branches / DAGs, timers/schedules, child workflows, signals, or arbitrary loops. Steps run strictly
  sequentially.
- Workflow definitions as arbitrary code/scripts. Tool *bodies* are trusted compiled Java beans; workflow
  structure itself is data (`WorkflowDefinition`).
- Deterministic replay of workflow code (Temporal-style). In-flight runs use the snapshotted declarative
  definition, but a tool's Java body is whatever version is deployed when the step executes.
- Multi-tenant auth, per-user roles, or a secrets manager.

## Modules

```
weft-demo                       Spring Boot application + executable jar (the only deployable)
  ├── weft-spring-boot-starter  auto-configuration, optional HTTP API, @AgentTool + AOP
  │     └── weft-core           engine, stores, workflow model + Java DSL, tool SPI, Flyway migration
  └── actuator, micrometer-registry-prometheus, demo workflows/tools/dashboard/tests
```

| Module | Depends on | Contains |
|---|---|---|
| `weft-core` | `spring-boot-starter-jdbc`, Jackson, Micrometer core, `jakarta.validation-api` (no web, no AOP) | engine, stores, workflow model/DSL, tool SPI, `V1__init.sql` |
| `weft-spring-boot-starter` | `weft-core`, `spring-boot-starter-web`, `spring-boot-starter-aop`, `spring-boot-starter-validation`, Flyway + PostgreSQL driver | three auto-configurations, `@AgentTool`, `AgentToolScanner`, `AgentToolAspect`, `WorkflowRegistrar`, web controllers/handler/filter/interceptor |
| `weft-demo` | starter, `spring-boot-starter-actuator`, `micrometer-registry-prometheus` | `WeftDemoApplication`, `WorkflowConfiguration` (Java DSL), `CrmTools`/`RefundTools` (`@AgentTool` + `RestClient`), demo CRM/refund endpoints + ledger, dashboard, integration tests |

Dependency direction is inward: demo → starter → core. `weft-core` knows nothing about HTTP controllers, Spring
MVC, AOP, or the demo. `ApiException` carries an `int` status so the core stays free of `spring-web`; the starter's
`ApiExceptionHandler` maps it to `HttpStatus`, the error envelope, and the request id.

## Runtime view

```
                     ┌──────────────────────────── weft-demo (JVM, Java 21) ─────────────────────────────┐
 Browser / curl ────▶│ weft-spring-boot-starter: RunController, WorkflowController, StatsController   │
 loadtest.mjs        │        │  one transaction per state change (TransactionTemplate + explicit SQL)  │
 chaos.mjs           │        ▼                                                                         │
                     │   PostgreSQL ◀────────── StepLifecycleService (claim / complete / fail /          │
                     │   (weft-postgres)          parkForApproval / recoverExpiredLeases / expire)        │
                     │        ▲   ▲                       ▲                                                 │
                     │        │   │                       │ virtual threads (stepExecutor, bounded by     │
                     │        │   └── WorkerLoop ─────────┤ a Semaphore; poll/heartbeat/reap @Scheduled) │
                     │        │       poll()              │                                                 │
                     │        │       heartbeat()         ├─▶ LlmExecutor ─▶ Mock / OpenAI-compatible      │
                     │        │       reap()              ├─▶ HttpExecutor ─▶ declarative http steps       │
                     │        │                           └─▶ ToolExecutor ─▶ ToolRegistry                │
                     │        │                                    │                                      │
                     │        │                                    ▼ (Spring proxy)                        │
                     │        │                           @AgentTool method ──▶ AgentToolAspect (AOP)       │
                     │        │                                    │            counter + timer + log      │
                     │        │                                    ▼                                      │
                     │        │                           demo CrmTools / RefundTools ─▶ RestClient ─▶     │
                     │        │                           /api/demo/crm, /api/demo/refunds (same JVM)     │
                     │        └── Read API ──▶ RunViewFactory ──▶ JSON (steps, attempts, events)             │
                     └───────────────────────────────────────────────────────────────────────────────────────┘
                                              │ /actuator/prometheus                      ▲ WorkflowRegistrar
                                              ▼                                           │ publishes Workflow beans
                          Prometheus (5 s scrape) ──▶ Grafana (provisioned "weft" dashboard, 24 panels)
```

## Package map

**`weft-core`** (`dev.weft.*`; plain classes, no stereotype annotations)

| Package | Responsibility |
|---|---|
| `api` | `ApiException` (int status + stable code + factories) |
| `common` | `JsonCodec` (lenient mapper, strict workflow mapper, typed `convert`, JSON `normalize`), `RowSupport` |
| `config` | `WeftProperties` record with `@DefaultValue` defaults and normalising compact constructors |
| `engine` | `WorkerLoop` (poll, execute, heartbeat, reap), `StepLifecycleService` (fenced transitions), `Advancer` (guards and next-step queueing), `Expressions` (sandboxed SpEL), `WeftMetrics` |
| `executor` | `LlmExecutor`, `LlmProvider`, `MockLlmProvider`, `OpenAiCompatibleLlmProvider`, `LlmPricing`, `HttpExecutor` |
| `run` | `RunService`, `ApprovalService`, `RunStore`, `StepStore`, `AttemptStore`, `EventStore`, `RunViewFactory`, `RunViews` |
| `workflow` | `WorkflowDefinition`, `StepDefinition`, `LlmConfig`, `HttpConfig`, `ApprovalConfig`, `ToolConfig`, `RetryPolicy`, `WorkflowValidator`, `WorkflowStore`, `WorkflowService` |
| `workflow.dsl` | `Workflow` (`Builder`), `StepBuilder` — the typed Java DSL |
| `tool` | `StepContext`, `StepHandler`, `ToolRegistry`, `ToolExecutor`, `ToolException` |
| resources | `db/migration/V1__init.sql` |

**`weft-spring-boot-starter`** (`dev.weft.*`)

| Package | Responsibility |
|---|---|
| `autoconfigure` | `WeftAutoConfiguration` (engine + infrastructure beans, scheduling, provider selection), `WeftWebAutoConfiguration` (REST API), `WeftAopAutoConfiguration` (AspectJ auto-proxy + aspect), `AgentToolScanner`, `WorkflowRegistrar` |
| `tool` | `@AgentTool` annotation |
| `aop` | `AgentToolAspect` — `@Around("@annotation(tool)")` Micrometer counter/timer + timing logs |
| `web` | `RunController`, `WorkflowController`, `StatsController`, `StatsExtension`, `ApiExceptionHandler`, `RequestIdFilter`, `ApiKeyInterceptor`, `WeftWebConfig` |
| resources | `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` (the three auto-configurations) |

**`weft-demo`** (`dev.weft.demo.*`)

| Package/class | Responsibility |
|---|---|
| `WeftDemoApplication` | `@SpringBootApplication` (scans only `dev.weft.demo`; everything weft comes from the starter) |
| `WorkflowConfiguration` | `@Bean Workflow refundTriage()` and `@Bean Workflow crashProbe()` built with the DSL |
| `tools.CrmTools`, `tools.RefundTools` | `@Component` beans with `@AgentTool` methods; call the demo CRM/refunds over `RestClient` |
| `tools.*` records/helpers | `RefundInput`, `TriageResult`, `CrmOrder`, `RefundResult`, `RefundRequest`; `ToolNames` constants shared by DSL and annotations; `ToolHttp` error mapping; `DemoClientConfiguration` builds the `RestClient` |
| `DemoController`, `DemoData`, `DemoOrder`, `DemoRefundStore` | Stand-in CRM (transient faults, `delayMs`) and refunds ledger; `DemoRefundStore implements StatsExtension` to add `refundsInLedger` to `/api/stats` |
| resources | `application.yml` (env-var mapping), `logback-spring.xml` (MDC pattern), `static/` dashboard |
| tests | `EngineIT`, `EndToEndIT`, `ApiKeySecurityIT`, `support/*` |

No application has to component-scan `dev.weft`; the starter is discovered through Spring Boot's
`AutoConfiguration.imports`. The demo's test contexts point at `WeftDemoApplication` explicitly.

## Auto-configuration and bean overrides

| Class | Order | Conditions | Registers |
|---|---|---|---|
| `WeftAutoConfiguration` | `before = TaskSchedulingAutoConfiguration` | `JdbcClient`, `PlatformTransactionManager`, `MeterRegistry` on classpath; `weft.enabled=true` (missing = true) | `@EnableConfigurationProperties(WeftProperties)`, `@EnableScheduling`, all core beans |
| `WeftWebAutoConfiguration` | `after = WeftAutoConfiguration` | servlet web app; `DispatcherServlet` + `JdbcClient` on classpath; `RunService` bean present; `weft.http.enabled=true` (missing = true) | `RunController`, `WorkflowController`, `StatsController`, `ApiExceptionHandler`, `RequestIdFilter`, `WeftWebConfig` |
| `WeftAopAutoConfiguration` | `after = WeftAutoConfiguration` | AspectJ `Aspect`, `@EnableAspectJAutoProxy`, `MeterRegistry` on classpath; `ToolRegistry` bean present; `weft.aop.enabled=true` (missing = true) | `@EnableAspectJAutoProxy(proxyTargetClass = true)`, `AgentToolAspect` |

`WeftAutoConfiguration` beans, in dependency order:

- infrastructure: `Clock` (UTC), `stepExecutor` (`Executors.newVirtualThreadPerTaskExecutor()`, bean name
  `stepExecutor`, `destroyMethod="close"`), `HttpClient` (3 s connect, no redirects, HTTP/1.1), `taskScheduler`
  (`ThreadPoolTaskScheduler`, 2 threads, `weft-sched-` prefix), `JsonCodec` (uses Boot's `ObjectMapper` when present,
  otherwise a Jackson mapper with modules found), `Expressions`;
- tools: `ToolRegistry`, `ToolExecutor`, `AgentToolScanner`;
- workflows: `WorkflowStore`, `WorkflowValidator` (receives the live `ToolRegistry`), `WorkflowService`,
  `WorkflowRegistrar`;
- runs/engine: `RunStore`, `StepStore`, `AttemptStore`, `EventStore`, `RunViewFactory`, `WeftMetrics`, `Advancer`,
  `StepLifecycleService`, `RunService`, `ApprovalService`;
- executors: `LlmPricing`, `MockLlmProvider` (when `weft.llm.provider=mock`, missing = mock) or
  `OpenAiCompatibleLlmProvider` (when `openai`), `LlmExecutor`, `HttpExecutor`, `WorkerLoop`.

Every bean method has `@ConditionalOnMissingBean` (or a name condition for `stepExecutor`), and the two provider
bean methods are also `@ConditionalOnMissingBean(LlmProvider.class)`. That means:

- an application can define its own `Clock`, `JsonCodec`, `ToolRegistry`, `LlmProvider`, `WorkerLoop`, or any
  service/storage bean and the auto-configured one backs off;
- `weft.llm.provider` selects one of the two built-in providers, and **any** user-defined `LlmProvider` bean wins
  over both (the built-ins back off by type);
- `weft.enabled=false` removes all weft beans; web and AOP configurations then back off because their required
  beans (`RunService`, `ToolRegistry`) are missing;
- `weft.worker.enabled=false` keeps every bean, including `WorkerLoop`, but its scheduled methods return
  immediately, so an instance can serve the API and record approval decisions without executing steps.

Why explicit beans instead of `@Component`/`@Service` in core: the library works from any application package
without component scanning, every collaborator is overridable, and tests can build the context with mocks. Bean
classes are non-final and use explicit constructors so Spring's CGLIB proxies (transactions, AOP, configuration)
can subclass them.

Scheduling is opted in only when `WeftAutoConfiguration` is active. Our `ThreadPoolTaskScheduler` is declared
before Boot's `TaskSchedulingAutoConfiguration`, so the worker's poll/heartbeat/reaper timers run on the
`weft-sched-` pool unless the application defines its own `TaskScheduler`.

## Workflow model and Java DSL

The persisted model is unchanged from the first version:

```java
record WorkflowDefinition(String name, String description, List<StepDefinition> steps)
record StepDefinition(String key, String name, StepType type, String when, RetryPolicy retry,
                      LlmConfig llm, HttpConfig http, ApprovalConfig approval, ToolConfig tool)
enum StepType { LLM("llm"), HTTP("http"), APPROVAL("approval"), TOOL("tool") }
record ToolConfig(String name)
```

The Java DSL (`Workflow.named(name).description(...).step(key, s -> ...).build()`) produces this model.
`StepBuilder` refuses mixed action types (`llm`/`http`/`approval`/`tool`) and a step with no action; the
validator handles everything else (key/name patterns, templates, bounds, tool existence, duplicate keys).
`WorkflowDslTest` asserts the DSL output validates and round-trips through strict JSON, and that JSON containing
tool steps parses to the same structure.

`WorkflowRegistrar` publishes `Workflow` beans at startup:

- `WorkflowService.registerIfChanged(definition)` validates, then leaves an identical stored definition alone or
  upserts (version + 1) when the Java definition changed. Two `Workflow` beans with the same name fail startup.
- The registrar is an `ApplicationRunner`, so it runs after `AgentToolScanner.afterSingletonsInstantiated`; a
  workflow referencing an unknown tool fails startup, not at the first execution.
- `POST /api/workflows` still uses `register(definition)` / `registerFromJson`, which always upsert (a submitted
  JSON definition is an explicit publish, so it bumps the version). JSON tool steps can reference only handlers
  already in the `ToolRegistry`.

## Tool steps: `StepContext`, registry, scanner, AOP

### Execution path

1. `WorkerLoop.runClaimed` switches on `definition.type()`. For `TOOL` it builds a `StepContext` from the run row
   and the step row and calls `ToolExecutor.execute(definition, context)`.
2. `StepContext` is a read-only snapshot: run id, workflow name/version, step key, attempt, `baseUrl`, an
   unmodifiable copy of the input map, and a map of committed outputs (`steps.<key>.output`). Typed helpers
   (`input(Class)`, `input(field, Class)`, `output(stepKey, Class)`) use Jackson `convertValue`; unknown step
   output or unconvertible types raise `IllegalArgumentException`. `idempotencyKey()` returns
   `"<runId>:<stepKey>"`, stable across retries and crash replays.
3. `ToolExecutor` resolves `definition.effectiveToolName()` in `ToolRegistry`; a missing handler is a permanent
   `ToolException`. It invokes the `StepHandler`, measures wall time, and normalises the return value with
   `JsonCodec.normalize` (null/void → `{}`; records/POJOs → maps/lists/scalars). `ToolException` passes through
   with its `retryable` flag; `InterruptedException` is retryable and restores the interrupt flag; any other
   exception becomes a non-retryable `ToolException("Tool '<name>' failed: …")`.
4. `WorkerLoop.executeTool` maps `ToolException` to `lifecycle.fail(step, workerId, message, retryable, duration)`
   exactly as `LlmException`/`HttpStepException` are handled for the other step types. Retry backoff, lease
   heartbeat, fencing, attempt history, and audit events are therefore identical for tool steps.

The declarative fields of a tool step (`key`, `name`, `when`, `retry`, `tool.name`) travel in the snapshotted
workflow definition. The handler's code never does.

### `@AgentTool` discovery

`AgentToolScanner implements SmartInitializingSingleton, BeanFactoryAware`:

- after all singletons and their AOP proxies exist, it iterates non-lazy bean definitions, obtains each bean, and
  inspects the **target class** (`AopUtils.getTargetClass(bean)`) and its superclasses for methods with
  `@AgentTool` (CGLIB overrides do not carry the annotation, so target-class inspection is required); the first
  annotated declaration for a signature wins over overridden ones;
- each annotated method must be `public`, non-static, non-final, and take exactly one parameter of type
  `StepContext`; otherwise startup fails with an `IllegalStateException` naming the tool;
- the tool name is `@AgentTool(name)` or the method name when blank. Duplicate names across beans fail startup
  (`ToolRegistry.register` uses `putIfAbsent`);
- the handler is a lambda capturing the bean and `AopUtils.selectInvocableMethod(method, bean.getClass())`. That
  resolves the proxy method for CGLIB and JDK proxies alike, so reflective invocation goes **through the Spring
  proxy**, not around it.

The scanner calls `getBean` for non-lazy beans after singleton instantiation. That is safe in a Boot application
(non-lazy singletons are already created) and skips lazy or unresolvable scoped beans; it does mean a lazy bean
with `@AgentTool` methods is not discovered.

### `AgentToolAspect`

```java
@Aspect
public class AgentToolAspect {
    @Around("@annotation(tool)")
    public Object around(ProceedingJoinPoint pjp, AgentTool tool) throws Throwable {
        // time proceed(); on exit record weft.tool.invocations{tool,outcome} and
        // weft.tool.duration{tool,outcome} (percentile histogram), then log duration + MDC runId
    }
}
```

The aspect runs on the worker's virtual thread, where `WorkerLoop` has already set MDC `runId` and `stepId`, so the
log line carries the run and step. Metrics failures are caught so instrumentation can never fail a tool. The
`outcome` tag is `success` or `error`; the exception (including its `ToolException.retryable` flag) propagates
unchanged. When `weft.aop.enabled=false` or AspectJ is absent, no aspect/proxy exists and the registry's handler
invokes the bean directly.

## Data model

Flyway migration `V1__init.sql` (shipped in `weft-core`, applied by Boot's Flyway auto-configuration):

| Table | Key columns | Notes |
|---|---|---|
| `workflows` | `name` UNIQUE, `definition` JSONB, `version` | Upsert bumps `version`. Only the latest definition is stored here. |
| `runs` | `definition` JSONB (snapshot), `status`, `input`, `context` JSONB, `idempotency_key` UNIQUE, `idempotency_fingerprint`, `current_step_index`, `error`, timestamps | The **snapshot** is what execution reads, so editing a workflow never changes an in-flight run. `context` holds `{input, steps: {<key>: {output: …}}}` for expression evaluation. |
| `step_runs` | `run_id`, `step_index` UNIQUE (`run_id, step_index`), `step_key`, `type`, `status`, `attempt`, `max_attempts`, `scheduled_at`, `lease_owner`, `lease_expires_at`, `output` JSONB, `error`, approval fields, LLM usage fields | One row per materialized step. Steps are materialized lazily by `Advancer` as the run reaches them, including `SKIPPED` rows. `output` stores tool outputs too. |
| `step_attempts` | `step_run_id`, `attempt` UNIQUE (`step_run_id, attempt`), `status`, `error`, timestamps | Full attempt history per step: `RUNNING`, `WAITING`, `SUCCEEDED`, `FAILED`, `LEASE_EXPIRED`, `APPROVED`, `REJECTED`, `EXPIRED`. |
| `run_events` | `run_id`, `seq` UNIQUE (`run_id, seq`), `type`, `payload` JSONB | Append-only audit trail; `seq` is `max(seq)+1` per run under the run row lock. |
| `demo_refunds` | `idempotency_key` PRIMARY KEY, `refund_id`, `order_id`, `amount`, `reason` | Side-effect ledger for the demo refund tool (demo-owned table in the shared schema). |

Partial indexes keep the hot sweep paths proportional to pending work rather than table size:

```sql
CREATE INDEX idx_step_runs_claimable       ON step_runs (scheduled_at)        WHERE status IN ('QUEUED', 'RETRY_SCHEDULED');
CREATE INDEX idx_step_runs_running_lease   ON step_runs (lease_expires_at)    WHERE status = 'RUNNING';
CREATE INDEX idx_step_runs_waiting_approval ON step_runs (approval_expires_at) WHERE status = 'WAITING_APPROVAL';
CREATE INDEX idx_step_runs_run_id          ON step_runs (run_id, step_index);
```

The migration is unchanged from the pre-refactor build (Flyway checksum stays valid for existing databases).
Tool steps reuse `type = 'tool'` in `step_runs`; no new table or column was needed.

## State machines

**Run**

```
           ┌──────────── approve / next step queued ────────────┐
           ▼                                                    │
  ┌───────┐   approval step parks   ┌─────────────────┐        │
  │RUNNING│ ──────────────────────▶ │ WAITING_APPROVAL│────────┘
  └───┬───┘                         └────────┬────────┘
      │ terminal step failure /              │ reject / approval timeout
      │ condition evaluation error           ▼
      ▼                                  ┌────────┐
  ┌────────┐                             │ FAILED │
  │SUCCEEDED│◀── last step done ─────────└────────┘
  └────────┘
```

**Step** (`step_runs.status`)

```
 QUEUED ──claim──▶ RUNNING ──success──▶ SUCCEEDED
   ▲                 │  │
   │                 │  ├─retryable failure & attempt < max ──▶ RETRY_SCHEDULED ──(scheduled_at due)──▶ claimed
   │                 │  └─terminal failure / final attempt ───▶ FAILED (run FAILED)
   │                 ├─approval step ──▶ WAITING_APPROVAL ──approve──▶ SUCCEEDED
   │                 │                                    └─reject/timeout──▶ FAILED (run FAILED)
   └──── lease expiry & attempt < max (reaper) ────────┘
```

A step's `attempt` is incremented at claim time and is the **fencing token**: every write a worker makes must
match `(step_runs.id, status = 'RUNNING', lease_owner = workerId, attempt = claimedAttempt)`.

## Request path: submitting and deciding

**`POST /api/runs`** (`RunService.create`) — one transaction:

1. Look up the workflow by name (404 otherwise) and validate input size (≤ 64 KiB).
2. Insert `runs` (with the workflow definition snapshot, fingerprint, and normalized `Idempotency-Key`).
3. Append `run.created`; increment `weft_runs_submitted_total`.
4. `Advancer.startNextStep(run, 0, context)`: evaluate the first step's `when`; insert a `SKIPPED` row for each
   false guard, or a `QUEUED` row for the first active step and mark the run `RUNNING`. If no step is active the run
   is marked `SUCCEEDED` immediately with a `run.succeeded` event.

`Idempotency-Key` handling (`RunService`): before the transaction, an existing key is looked up; same fingerprint
returns the existing run with `replayed=true` (HTTP 200), a different fingerprint throws `409
IDEMPOTENCY_KEY_REUSED`. A concurrent duplicate loses the unique-index race (`DataIntegrityViolationException`) and
re-runs the replay lookup, so both callers receive the same run.

**`POST /api/runs/{runId}/steps/{stepId}/decision`** (`ApprovalService.decide`) — one transaction:

1. Lock the step row (`FOR UPDATE`), verify it belongs to the run and is an `approval` step in `WAITING_APPROVAL`.
2. Lock the run row (`FOR UPDATE`), verify `WAITING_APPROVAL`.
3. **Approve:** close the open attempt as `APPROVED`, mark the step `SUCCEEDED` with output
   `{approved, decidedBy, comment, decidedAt}`, append `approval.approved`, record metrics, then
   `Advancer.startNextStep` queues the next active step in the same transaction.
4. **Reject:** close the attempt as `REJECTED`, fail step and run, append `approval.rejected` + `run.failed`.
   Nothing further is queued.

The decision does not need the worker that parked the run; any instance can accept it.

## Worker path

`WorkerLoop` is three `@Scheduled` methods plus a self-clocking poll.

### 1. Claim — `poll()`

Runs every `poll-interval-ms` as a safety net, and immediately at the end of every completed step (`runClaimed`'s
`finally` block), because a successful step usually queues its successor. A `Semaphore(concurrency)` caps in-flight
steps per instance; the loop claims while permits are available and claimable work exists.

`StepLifecycleService.claim` → `StepStore.claimNext` (single statement, `READ COMMITTED`):

```sql
WITH candidate AS (
    SELECT s.id
      FROM step_runs s
      JOIN runs r ON r.id = s.run_id
     WHERE s.status IN ('QUEUED', 'RETRY_SCHEDULED')
       AND s.scheduled_at <= now()
       AND r.status = 'RUNNING'
     ORDER BY s.scheduled_at, s.id
     FOR UPDATE OF s SKIP LOCKED
     LIMIT 1
)
UPDATE step_runs s
   SET status = 'RUNNING', attempt = s.attempt + 1, lease_owner = ?, lease_expires_at = now() + ?, …
  FROM candidate c WHERE s.id = c.id
RETURNING s.*;
```

The same transaction inserts a `RUNNING` row into `step_attempts`. `FOR UPDATE … SKIP LOCKED` lets N instances poll
concurrently without ever handing the same step to two of them; due time (`scheduled_at <= now()`) is enforced by
the database clock, not application clocks.

### 2. Execute — `runClaimed(step)` on a virtual thread

- Look up the run (skip if it is no longer `RUNNING`), take the step definition from the run's **snapshot**.
- Build the expression root (`input`, `steps` from the run context, `run`, `attempt`, `baseUrl`).
- `llm` / `http`: render templates, call the provider/endpoint, then `lifecycle.complete(...)`; on a typed
  `LlmException`/`HttpStepException` call `lifecycle.fail(error, retryable, durationMs, jitter)`.
- `tool`: build a `StepContext` snapshot and call `ToolExecutor.execute`; a `ToolException` becomes
  `lifecycle.fail(error, retryable, durationMs, jitter)`; success calls `lifecycle.complete`.
- `approval`: render the prompt and call `lifecycle.parkForApproval(step, workerId, prompt, timeoutSeconds)`.
- Any unexpected `RuntimeException` is logged and treated as a non-retryable failure. The permit is released and
  `poll()` is called again in `finally`.

Steps are I/O-bound (LLM latency, HTTP calls, tool calls), so each runs on its own virtual thread from
`Executors.newVirtualThreadPerTaskExecutor()`; the semaphore, not the thread pool, is the concurrency bound.

### 3. Commit with fencing — `complete`, `fail`, `parkForApproval`

Each is one transaction:

1. `SELECT … FROM step_runs WHERE id = ? FOR UPDATE`.
2. **Fence:** `owns(step, workerId, claimedAttempt)` must be true — status `RUNNING`, same `lease_owner`, same
   `attempt`. Otherwise discard the result, increment `weft_steps_stale_completions_total`, log, and return.
3. `SELECT … FROM runs WHERE id = ? FOR UPDATE`; verify the run is still `RUNNING` for success/park.
4. Apply the transition, close the attempt row, append events, record metrics.
5. On success: merge the output into the run context (`steps.<key>.output = …`), then `Advancer.startNextStep`
   evaluates the following guards and either inserts the next `QUEUED` step (and updates `runs.current_step_index`,
   `context`), skips more steps, or marks the run `SUCCEEDED`.

**Lock order is always `step_runs` → `runs`.** Workers, the reaper, and the approval endpoint all follow it, which
is what prevents deadlocks between a finishing worker and a concurrent decision or recovery sweep.

**Retry:** if the failure is retryable and `attempt < maxAttempts`, the step becomes `RETRY_SCHEDULED` with
`scheduled_at = now() + delay`, where `delay = round(min(initial × multiplier^(attempt−1), maxDelay) × jitter)` and
`jitter ∈ [0.8, 1.2]`. Otherwise step and run become `FAILED`. The attempt counter is **not** reset.

### 4. Heartbeat — `heartbeat()`

Every `heartbeat-interval-ms`, for each in-flight step id in this worker, extends
`lease_expires_at = now() + lease-duration-ms` **only if** `lease_owner = workerId AND status = 'RUNNING'`. If the
update affects 0 rows the worker has lost the lease; it logs a warning, and when the executing call eventually
returns, the fencing check in step 3 discards its result.

### 5. Reaper — `reap()`

Every `reaper-interval-ms` (per instance; `SKIP LOCKED` makes concurrent reapers safe):

- **Expired leases:** select up to 50 `RUNNING` steps with `lease_expires_at < now()` (`SKIP LOCKED`), then for each:
  lock step, lock run, close the open attempt as `LEASE_EXPIRED`, increment the `lease_expired` attempt counter and
  retry metric, append `step.lease_expired` and (if attempts remain) `step.retry_scheduled {reason:
  lease_expired, delayMs: 0}` and requeue (`QUEUED`, lease cleared). If the attempt was the last one, fail the step
  and run. Requeueing does not reset `attempt`, so a poison step cannot loop forever.
- **Expired approvals:** select up to 50 `WAITING_APPROVAL` steps with `approval_expires_at < now()`, fail step
  and run with `Approval timed out after Ns`, close the attempt as `EXPIRED`, append `approval.expired` +
  `run.failed`.

## Execution semantics

- **At-least-once steps, exactly-once side effects by contract.** A step whose output is committed is never
  re-executed (its successor is queued in the same transaction). A step whose worker died may run again. Therefore
  tools with side effects must be idempotent and workflows must pass a stable key — the demo's `issue_refund` tool
  sends `Idempotency-Key: <runId>:issue_refund` from `StepContext.idempotencyKey()`, and the demo refund endpoint
  enforces it with a primary-key ledger (see
  [BENCHMARKS.md](BENCHMARKS.md#crash-experiment-c--rewind-a-finished-side-effecting-step-idempotent-tool-replay)).
  The equivalent JSON form is `{{ run.id }}:issue_refund` in an `http` header.
- **Durable waits cost nothing.** A parked approval is a row with `status = 'WAITING_APPROVAL'`; no lease, no
  permit, no thread. Restarting or scaling the app does not affect it.
- **Durable timers.** Delayed retries are rows with `scheduled_at` in the future; a poll picks them up when due.
  There are no in-memory timers to lose on restart.
- **Condition failures fail the run.** If a `when` guard throws during `Advancer.startNextStep` (e.g. a missing
  property), the run is marked `FAILED` with a `Condition for step '…' failed: …` error rather than silently
  skipping or retrying forever.
- **Template failures** (LLM prompt, HTTP request, approval prompt rendering) fail the step as non-retryable.
- **Tool failures** are whatever the tool says they are: `ToolException(message, retryable)`; any other exception
  from a handler is non-retryable. A tool returning `null` commits `{}`.
- **LLM usage** (estimated or provider-reported tokens and list-price cost) is stored per step and summed in
  `/api/stats` and `weft_llm_*` metrics.

## Workflow versioning and expressions

`WorkflowService.registerIfChanged` (Java beans at startup) publishes only when the definition differs;
`register`/`registerFromJson` (JSON API) always bumps the version. `runs.definition` receives a copy at creation
and is the only definition execution reads. `EngineIT.runKeepsTheWorkflowDefinitionItStartedWith` verifies that
updating a workflow mid-run does not change the running run. Tool bodies are the exception: they are not
snapshotted (see limitations).

`Expressions` parses with `SpelExpressionParser` but evaluates only against
`SimpleEvaluationContext.forPropertyAccessors(new MapAccessor()).build()`. This permits `input.amount > 250 or
steps.triage.output.risk == 'high'` and `{{ steps.lookup_order.output.item }}` while blocking `T(java.lang.Runtime)`,
constructors, and method invocation — declarative workflow fields are data, not code.
`WorkflowValidator` parses every condition and every `{{ … }}` placeholder at registration so syntax errors
surface immediately; `ExpressionsTest.simpleEvaluationContextBlocksTypeReferencesAndMethodInvocation` guards the
sandbox property.

## Security posture

- **Trust boundary for tools:** `@AgentTool` methods are application code and run with the application's full
  privileges. Tool code is never accepted from a workflow definition; JSON workflows can only name a handler that
  is already registered at startup, and definition validation rejects unknown names. Treat the workflow JSON API
  as a trusted/admin surface when tool steps exist.
- `WEFT_API_KEY` (optional): constant-time comparison; protects non-GET `/api/**`; reads, the dashboard, actuator,
  and the demo endpoints stay open. Off by default for local review. It is a single shared key, not RBAC.
- Workflow JSON is validated strictly (unknown fields rejected, bounded sizes/timeouts/attempts, key and header-name
  patterns, one matching config block per step type, tool name pattern + registry lookup). No `Runtime.exec`,
  scripting, or class loading.
- **SSRF is not prevented for declarative `http` steps:** they can call any URL that does not have an invalid
  scheme. In a real deployment serving untrusted workflow definitions this needs an egress allowlist / network
  policy, or use a Java tool step that restricts destinations in code. This is called out in the README's
  limitations.
- Error responses are sanitized (`INTERNAL_ERROR` for unexpected exceptions); stack traces stay in logs.
- Passwords/keys come from environment variables; `.env` is git-ignored.

## Observability

- **Logs:** one line per event with MDC `req` (request id), `run` (run id), `step` (step key), e.g.
  `… WARN [weft-sched-2] d.w.engine.StepLifecycleService req= run=3455876a-… step= - Recovered expired lease on run …`.
  The AOP aspect logs each tool call: `Tool lookup_order failed in 31 ms (run=4a08532f-…)`, carrying the same MDC
  fields on the worker's virtual thread.
- **Engine metrics:** all meters are created in `WeftMetrics` so names/tags stay aligned with
  `ops/grafana/dashboards/weft.json` (run rates by status, step attempt outcomes, retry reasons, p50/p95/p99 step
  duration by type, pending approvals, approval wait, lease recoveries, stale completions, LLM tokens/cost).
  `WeftMetrics` documents why the submitted counter is `weft.runs.submitted` (Micrometer strips a trailing
  `created`, which would collide with `weft_runs_total`).
- **Tool metrics (AOP):** `AgentToolAspect` records `weft.tool.invocations{tool,outcome}` and
  `weft.tool.duration{tool,outcome}` with percentile histograms. These are emitted by the starter, independent of
  `WeftMetrics`, and appear in Grafana's "Tool steps — @AgentTool AOP" row (invocation rate by tool, duration
  p50/p95/p99 by tool). The provisioned dashboard has 24 panels.
- **Tests:** in tests, `/actuator/prometheus` is only registered with `@AutoConfigureObservability` on the demo's
  integration-test base class.
- **Health:** liveness/readiness probe groups enabled (demo actuator); details hidden.
- **Audit trail:** every run exposes its ordered `events[]` through the API and dashboard.

## Testing strategy

90 tests (`mvn test`, all passing) run across the three modules. Core and starter tests are fast unit/context
tests with no Docker; `weft-demo` integration tests use a real PostgreSQL 16 container via Testcontainers
(`TestEnvironment` starts one `postgres:16-alpine` container and picks a free port; the same image as
`docker-compose.yml`).

| Module | Class | Tests | What it pins down |
|---|---|---|---|
| core | `WorkflowValidatorTest` | 13 | strict JSON parsing (unknown fields rejected), JSON tool steps parsed/validated, duplicate keys, empty steps, bad names, bad LLM/HTTP config, tool config required + name pattern + registry lookup, config blocks for other types rejected, retry bounds, invalid condition/template |
| core | `ToolExecutorTest` | 8 | `StepContext` metadata/idempotency key, typed record input + single-field input, committed output conversion and errors, record output normalisation, null/scalar normalisation, `ToolException` retryability preserved, unexpected exceptions/unknown tools permanent, registry duplicate/blank-name rejection and sorted names |
| core | `WorkflowDslTest` | 4 | DSL builds all four step types with conditions/retries, validates and round-trips through strict JSON, step needs one action, mixed action types rejected, duplicate keys caught by validator, convenience overloads |
| core | `ExpressionsTest` | 7 | approval condition, scalar/nested/structured rendering, missing property fails, non-boolean condition fails, SpEL sandbox blocks type references and method calls, validation at registration |
| core | `RetryPolicyTest` | 5 | exponential growth, cap, jitter after cap, defaults, zero delay |
| core | `LlmExecutorTest` | 5 | code-fence stripping, JSON expectation, retryability propagation, non-retryable template errors |
| core | `MockLlmProviderTest` | 5 | mock triage low/high risk, reply content, generic prompt, pricing |
| core | `WeftPropertiesTest` | 2 | compact-constructor defaults and normalisation of blank/invalid values |
| starter | `AgentToolAopTest` | 3 | `@AgentTool` discovered and invoked through the Spring proxy, aspect records counter + timer by tool/outcome, failures counted as errors with retryability kept, `weft.aop.enabled=false` runs tools without metrics |
| starter | `AgentToolScannerTest` | 4 | method-name fallback + explicit name, invalid signature fails startup, private/final methods rejected, duplicate tool names across beans rejected |
| starter | `WeftAutoConfigurationTest` | 5 | all engine beans present from a plain context with bound defaults, `openai` provider selected, custom `LlmProvider` replaces both built-ins, user `Clock`/`JsonCodec`/`ToolRegistry` override and validator sees user registry, `weft.enabled=false` registers nothing |
| starter | `WeftWebAutoConfigurationTest` | 5 | web layer on by default, `weft.http.enabled=false` removes all web beans, back-off without core services, user controller wins, back-off outside servlet web apps |
| starter | `ApiKeyInterceptorTest` | 5 | writes without/with wrong key rejected with JSON error; header and Bearer accepted; reads always allowed |
| demo | `EngineIT` | 11 | integration, real DB, worker disabled: happy path + ordered audit log, durable parking + resume, rejection queues nothing further, invalid decisions, **expired lease re-queued and stale worker fenced from committing or failing**, lease expiry on final attempt fails the run, unreviewed approval expiry, retryable vs non-retryable failure and backoff, workflow snapshot immutability, idempotency replay/conflict, concurrent same-key submissions converge on one run |
| demo | `EndToEndIT` | 7 | full stack over real HTTP with polling workers: low-amount run skips approval and issues exactly one refund through `@AgentTool` steps, transient CRM faults retried then human approval resumes the run, high-risk language forces approval and rejection has no side effect, idempotent resubmission, 12 concurrent runs get distinct refunds, structured correlated errors + unknown-tool JSON workflow rejected, health/metrics (engine + `weft_tool_*`)/dashboard/stats/workflow list served |
| demo | `ApiKeySecurityIT` | 1 | `weft.api-key` gates writes, reads/stats/dashboard stay open, `X-Request-Id` present |

## Known limitations and what I'd build next

| Limitation | Consequence | Next step |
|---|---|---|
| Tool code is not snapshotted/versioned | Redeploying changed `@AgentTool` logic affects in-flight runs at their next tool step; removing a handler breaks workflows naming it | Persist a handler version per tool step and keep old versions, or constrain tools to additive changes; document tool contracts as durable APIs |
| Sequential steps only | No fan-out/fan-in, no loops | Add a DAG/`dependsOn` model or parallel groups; the claim/lease machinery already supports concurrent steps per run |
| Textual templating for declarative steps (not JSON-escaping) | Inputs containing quotes break JSON bodies and can confuse prompts | Render JSON bodies via a JSON tree instead of string substitution, or use typed tool steps |
| SSRF via declarative `http` steps | A workflow author can call internal endpoints | Egress allowlist/network policy; prefer reviewed `@AgentTool` beans in untrusted-definition deployments |
| Single shared API key / open reads | Not multi-tenant; anyone who can reach the UI can read runs | Per-tenant keys, read auth, RBAC for approvals |
| No payload encryption or secret interpolation | Workflow definitions and inputs are plain JSONB | Secret references resolved at execution time (Vault/env), field-level encryption |
| Polling-based claiming | Empty polls every 100 ms per instance (cheap with the partial index, not free) | `LISTEN/NOTIFY` or a dispatcher lease for sub-10 ms handoff; keep polling as the safety net |
| No dead-letter/replay API | Failed runs are inspected, not re-driven; Crash C needed SQL | Add an admin "retry from failed step" command that re-queues safely |
| Snapshot per run duplicates definition JSON | Storage grows with runs (~8 MB `runs` total for 1.4k runs) | Store `(workflow_id, version)` and keep immutable version rows; snapshot only if audit needs it |
| Mock LLM by default | Benchmarks exclude real LLM latency/cost/failure modes | Benchmark against a local OpenAI-compatible stub with injected latency and errors |
| Tool scanner instantiates non-lazy beans to inspect them | A non-lazy bean that fails outside a request context is skipped, not registered | Metadata-driven registration (annotation index) or a bean-definition attribute |
| One DB, one region | Not tested across network partitions or failover | Run PostgreSQL with synchronous replication and test reaper behavior during failover |

## Design decisions and alternatives

| Decision | Why | Alternative considered |
|---|---|---|
| Framework-first modules (`weft-core` → `weft-spring-boot-starter` → `weft-demo`) | Engine reusable from any Spring Boot app; demo stays a host, not the product; core stays web-free and testable | Single executable server: simpler jar, but workflows only exist as JSON and custom logic requires editing the engine |
| Explicit auto-configuration beans with `@ConditionalOnMissingBean` | Works from any package without component scanning; every piece is overridable; conditions are testable with `ApplicationContextRunner` | `@Component`/`@Service` scanning of `dev.weft`: collides with apps, all-or-nothing |
| Java DSL building the persisted definition model | Compile-time checked structure and tool references; keeps the existing snapshot/validator/resume model unchanged; JSON API remains for tooling | Code-only workflow lambdas with replay: closer to Temporal, but needs deterministic replay and a much larger runtime; JSON-only: no typed tools or compile-time checks |
| Tool steps as `@AgentTool` Spring beans behind a `ToolRegistry` | Tool bodies stay compiled Java; workflow validation fails startup on unknown names; normal Spring DI/proxy semantics apply | Scripting engine (sandbox/RCE risk); uploading code via API (unsafe); hard-coded step types (not extensible) |
| Spring AOP aspect for tool metrics/logs | One cross-cutting place records counter, histogram timer, and MDC-tagged logs; tool methods stay free of observability code; disabling AOP still runs tools | Manual instrumentation in every tool; Micrometer `@Timed` only gives duration, not outcome/errors/logs; engine-side timing only would miss proxy-level failures |
| PostgreSQL as queue and state store | One dependency gives ACID transitions, `SKIP LOCKED` claiming, partial indexes, JSONB, and a durable audit log. No broker to operate; tests run against the same engine. | Kafka + Redis + a separate DB: more moving parts, and the hard part (atomic state+queue transition) is still in the DB. Temporal: solves it, but the point is to build and understand the mechanism; it is also the right tool once you outgrow weft. |
| Explicit SQL via `JdbcClient` + `TransactionTemplate` | Row locks (`FOR UPDATE`), `SKIP LOCKED`, CTEs, and partial indexes are visible and reviewable in one place per store. | JPA/`@Version` optimistic locking — harder to reason about claim ordering and fencing with the exact SQL used. |
| Lease + heartbeat + attempt-number fencing | Recovers from any crash within ~lease duration without distributed locks; stale workers are rejected at commit. | `pg_try_advisory_lock` held for the duration of a step (session-bound, tricky with pooled connections and virtual threads). |
| Virtual threads + semaphore | Steps are I/O-bound; one virtual thread per in-flight step is cheap and lets blocking clients (`HttpClient.send`, `RestClient`, `Thread.sleep`) read naturally. | Fixed platform thread pool: works, but wastes threads when concurrency is raised for LLM latency. |
| `SimpleEvaluationContext` with `MapAccessor` | Declarative expressions must not become RCE. | Full SpEL (unsafe), a custom expression language (more code), no conditions (less useful). |
| Snapshotted workflow definition per run | Mid-run deploys cannot change step indexes or guards of in-flight runs. | Version table joined at execution time (normalized, more joins). |
| Deterministic mock LLM provider by default | Demo/tests/benchmarks run offline and repeatably; real provider is one env var away. | Requiring an API key to start: hostile to reviewers. |
| Persist `step_attempts` separately from `step_runs` | Attempt history (including lease-expired and rejected ones) is queryable for audit and metrics without parsing events. | Derive attempts from events only. |
