# Architecture

Weft is a durable workflow framework for AI-agent style workflows: sequential steps of type `llm`, `http`,
`approval`, Java `tool`, and durable `agent`, persisted in PostgreSQL. The design goal is **crash-safe,
at-least-once step execution with durable human-in-the-loop pauses and idempotent tools**, implemented with
ordinary Spring Boot + JDBC and no external workflow/orchestration dependency. An `agent` step is a bounded
tool-calling loop owned by the engine: its transcript, tool calls, tool-call approvals and usage are persisted, so
a crash, a rolling deploy or a multi-hour approval wait resumes exactly where the loop stopped.

It is packaged **framework-first**: a reusable core, a Spring Boot starter, an optional Spring Security starter,
and a demo application that shows them in use. The engine's mechanisms (claiming, leases, fencing, retries,
approvals) are the same whether a workflow is declared with the Java DSL or registered as JSON; Java tools are a
first-class step type. Approval steps carry an authorization policy — eligible roles, a quorum of distinct
approvers, and separation of duties — evaluated inside the engine's transaction against an authenticated
`Principal` supplied by the host application.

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
- User management, multi-tenancy, role administration, or a secrets manager. Weft consumes a `Principal` from the
  host application; the optional security starter supplies authentication from Spring Security (HTTP Basic or
  OAuth2/JWT) and coarse endpoint role gates, not an identity provider.

## Modules

```
weft-demo                       Spring Boot application + executable jar (the deployable sample)
  ├── weft-spring-boot-starter  auto-configuration, optional HTTP API, @AgentTool + AOP
  │     └── weft-core           engine, stores, workflow model + Java DSL, approval policy, tool SPI, Flyway V1/V2
  ├── weft-spring-security-starter (optional) stateless security filter chain, Basic/JWT, JSON 401/403,
  │     └── weft-spring-boot-starter   PrincipalResolver, endpoint role gates
  └── actuator, micrometer-registry-prometheus, demo workflows/tools/dashboard/tests

weft-expense-approval           separate repository consuming the published starter jars (no weft source)
```

| Module | Depends on | Contains |
|---|---|---|
| `weft-core` | `spring-boot-starter-jdbc`, Jackson, Micrometer core, `jakarta.validation-api` (no web, no AOP, no security) | engine, stores, workflow model/DSL, `Principal`, approval-policy enforcement, decision store, tool SPI, `V1`-`V5` Flyway migrations |
| | `weft-spring-boot-starter` | `weft-core`, `spring-boot-starter-web`, `spring-boot-starter-aop`, `spring-boot-starter-validation`, Flyway + PostgreSQL driver | three auto-configurations, `@AgentTool`, `AgentToolScanner`, `AgentToolAspect`, `WorkflowRegistrar`, web controllers/handler/filter/interceptor, `PrincipalResolver`, `WeftWebConfig`; `META-INF/resources/weft/` static operations dashboard |
| `weft-spring-security-starter` | `WeftSecurityAutoConfiguration` (filter chain, JSON 401/403, endpoint roles; Ajax 401 omits Basic challenge), `SecurityContextPrincipalResolver`, `WeftJwtAuthenticationConverter`, `WeftSecurityProperties` |
| `weft-demo` | both starters, `spring-boot-starter-actuator`, `micrometer-registry-prometheus` | `WeftDemoApplication`, `DemoSecurityConfiguration` (demo users), `WorkflowConfiguration` (Java DSL: `incident-response`, `refund-triage`, `support-agent`, `crash-probe`), `CrmTools`/`RefundTools`/`AgentTools`/`IncidentTools` (`@AgentTool` + `RestClient`), demo CRM/refund/incident stand-ins + ledgers, sign-in demo dashboard, integration tests |
| `weft-expense-approval` (separate repo) | published `weft-spring-boot-starter` + `weft-spring-security-starter` 1.2.0 | expense-claim workflow, manager + finance approval levels, roles + SoD + budget ledger, its own tests (also serves `/weft/`) |

Dependency direction is inward: demo/consumer → starters → core. `weft-core` knows nothing about HTTP
controllers, Spring MVC, AOP, Spring Security, or the demo. `ApiException` carries an `int` status so the core
stays free of `spring-web`; the starter's `ApiExceptionHandler` maps it to `HttpStatus`, the error envelope, and
the request id.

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
                          Prometheus (5 s scrape) ──▶ Grafana (provisioned "weft" dashboard, 30 panels)
```

## Package map

**`weft-core`** (`dev.weft.*`; plain classes, no stereotype annotations)

| Package | Responsibility |
|---|---|
| `agent` | `AgentLoopExecutor` (durable tool-calling loop), `AgentPersistenceService` (fenced transcript/tool-call writes), `AgentStateStore`, `AgentToolCallStore`, `AgentToolDecisionStore`, `AgentState`, `AgentToolCall`, `AgentToolDecision`, `ToolCallingModel` SPI, `MockAgentModel`, `OpenAiCompatibleToolCallingModel` |
| `api` | `ApiException` (int status + stable code + factories incl. `forbidden`) |
| `auth` | `Principal` (subject + normalised role names; `ROLE_` stripped, case-insensitive matching) |
| `common` | `JsonCodec` (lenient mapper, strict workflow mapper, typed `convert`, JSON `normalize`), `RowSupport` |
| `config` | `WeftProperties` record with `@DefaultValue` defaults and normalising compact constructors |
| `engine` | `WorkerLoop` (poll, execute, heartbeat, reap), `StepLifecycleService` (fenced transitions), `Advancer` (guards and next-step queueing), `Expressions` (sandboxed SpEL), `WeftMetrics` |
| `executor` | `LlmExecutor`, `LlmProvider`, `MockLlmProvider`, `OpenAiCompatibleLlmProvider`, `LlmPricing`, `HttpExecutor` |
| `run` | `RunService`, `ApprovalService` (roles, quorum, SoD, vote idempotency), `ApprovalDecisionStore`, `RunStore`, `StepStore`, `AttemptStore`, `EventStore`, `RunViewFactory`, `RunViews` |
| `workflow` | `WorkflowDefinition`, `StepDefinition`, `LlmConfig`, `HttpConfig`, `ApprovalConfig` (description, timeout, approverRoles, requiredApprovals, separationOfDuties), `ToolConfig`, `AgentConfig` (profile, model, system/prompt, tool allowlist, budgets, loop detection, output schema, per-tool approvals), `AgentProfile`/`AgentProfileStore`/`AgentProfileService`, `RetryPolicy`, `WorkflowValidator`, `WorkflowStore`, `WorkflowService` (merges profiles and snapshots the resolved agent config) |
| `workflow.dsl` | `Workflow` (`Builder`), `StepBuilder` - the typed Java DSL (incl. `.agent(...)`) |
| `tool` | `StepContext`, `StepHandler`, `ToolRegistry`, `ToolDefinition`, `ToolExecutor`, `ToolException`, `AgentTool` (starter annotation), `ToolParam`, `ToolSchemaGenerator`, `JsonSchemaValidator` |
| resources | `db/migration/V1__init.sql` (engine schema), `V2__approval_authorization.sql` (`runs.created_by`, `approval_decisions`), `V3__agent_steps.sql` (`agent_state`, `agent_tool_calls`, `agent_tool_decisions`), `V4__agent_profiles.sql` (`agent_profiles`), `V5__demo_incidents.sql` (demo `demo_remediations` ledger) |

**`weft-spring-boot-starter`** (`dev.weft.*`)

| Package | Responsibility |
|---|---|
| `autoconfigure` | `WeftAutoConfiguration` (engine + infrastructure beans, scheduling, provider selection), `WeftWebAutoConfiguration` (REST API), `WeftAopAutoConfiguration` (AspectJ auto-proxy + aspect), `AgentToolScanner`, `WorkflowRegistrar` |
| `tool` | `@AgentTool` annotation |
| `aop` | `AgentToolAspect` — `@Around("@annotation(tool)")` Micrometer counter/timer + timing logs |
| `web` | `RunController`, `WorkflowController`, `StatsController`, `StatsExtension`, `ApiExceptionHandler`, `RequestIdFilter`, `ApiKeyInterceptor`, `WeftWebConfig` (API-key interceptor + `/weft` redirects), `PrincipalResolver` (SPI; default bean returns null in unsecured mode) |
| resources | `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` (three auto-configurations); `META-INF/resources/weft/{index.html,weft-dashboard.css,weft-dashboard.js}` (generic customizable dashboard) |

**`weft-spring-security-starter`** (`dev.weft.security`)

| Class | Responsibility |
|---|---|
| `WeftSecurityAutoConfiguration` | `SecurityFilterChain` (stateless, CSRF off, JSON 401/403 envelopes with request id, endpoint role rules, HTTP Basic or JWT resource server), `SecurityContextPrincipalResolver`; backs off on user `SecurityFilterChain`/`PrincipalResolver` |
| `WeftSecurityProperties` | `weft.security.*`: `enabled`, `mode` (`basic`/`jwt`), `runnerRole`, `adminRole` |
| `SecurityContextPrincipalResolver` | `PrincipalResolver` implementation reading `Authentication` (ignores anonymous, strips `ROLE_`/normalises roles) |
| `WeftJwtAuthenticationConverter` | maps JWT `roles`/`groups`/`role`/`scope`/`scp` claims to `ROLE_*` authorities and subject/`preferred_username` to the principal name |

**`weft-demo`** (`dev.weft.demo.*`)

| Package/class | Responsibility |
|---|---|
| `WeftDemoApplication` | `@SpringBootApplication` (scans only `dev.weft.demo`; everything weft comes from the starters) |
| `DemoSecurityConfiguration` | Demo-only in-memory `UserDetailsService` (`requester`, `reviewer`, `finance`, `admin`) with BCrypt cost 4 for local HTTP Basic |
| `WorkflowConfiguration` | `@Bean Workflow incidentResponse()` (flagship durable incident commander: six typed tools, on-call approval before `rollback_deployment`, schema-validated postmortem + stakeholder update), `@Bean Workflow refundTriage()` (two-approver REVIEWER/FINANCE policy, SoD), `@Bean Workflow supportAgent()` (durable refund agent), `@Bean Workflow crashProbe()` |
| `tools.CrmTools`, `tools.RefundTools` | `@Component` beans with context-only `@AgentTool` methods; call the demo CRM/refunds over `RestClient` |
| `tools.AgentTools` (+ `OrderLookupArgs`, `IssueRefundArgs`) | typed `@AgentTool` tools for the `support-agent` workflow (`get_order`, `issue_refund_for_order`) using `@ToolParam` schema metadata |
| `tools.*` records/helpers | `RefundInput`, `TriageResult`, `CrmOrder`, `RefundResult`, `RefundRequest`; `ToolNames` constants shared by DSL and annotations; `ToolHttp` error mapping; `DemoClientConfiguration` builds the `RestClient` |
| `DemoController`, `DemoData`, `DemoOrder`, `DemoRefundStore` | Stand-in CRM (transient faults, `delayMs`) and refunds ledger; `DemoRefundStore implements StatsExtension` to add `refundsInLedger` to `/api/stats` |
| `IncidentController`, `DemoIncidentData`, `DemoIncidentStore`, `tools.IncidentTools` | Incident-response stand-ins: three demo incidents with logs/deploys/runbooks/health plus `POST /api/demo/incidents/{id}/remediations` backed by the idempotent `demo_remediations` ledger (`remediationsInLedger` stat). `IncidentTools` exposes typed tools `get_incident`, `query_logs`, `get_recent_deploys`, `search_runbooks`, `rollback_deployment`, `check_service_health` |
| resources | `application.yml` (env-var mapping), `logback-spring.xml` (MDC pattern), `static/` dashboard |
| tests | `EngineIT`, `ApprovalAuthorizationIT`, `AgentEngineIT`, `AgentIT`, `AgentEvalIT`, `AgentVsWorkflowEvalIT`, `EndToEndIT`, `SecurityIT`, `JwtSecurityIT`, `ManualRetryIT`, `MultiInstanceIT`, `ApiKeySecurityIT`, `support/*` |

No application has to component-scan `dev.weft`; the starter is discovered through Spring Boot's
`AutoConfiguration.imports`. The demo's test contexts point at `WeftDemoApplication` explicitly.

## Auto-configuration and bean overrides

| Class | Order | Conditions | Registers |
|---|---|---|---|
| `WeftAutoConfiguration` | `before = TaskSchedulingAutoConfiguration` | `JdbcClient`, `PlatformTransactionManager`, `MeterRegistry` on classpath; `weft.enabled=true` (missing = true) | `@EnableConfigurationProperties(WeftProperties)`, `@EnableScheduling`, all core beans |
| `WeftSecurityAutoConfiguration` (security starter) | `after = WeftAutoConfiguration`, `before = {WeftWebAutoConfiguration, SecurityAutoConfiguration}` | servlet web app; `SecurityFilterChain` + `HttpSecurity` on classpath; `RunService` bean present; `weft.security.enabled=true` (missing = true) | `PrincipalResolver` (`SecurityContextPrincipalResolver`), stateless `SecurityFilterChain` (HTTP Basic or OAuth2/JWT, JSON 401/403, endpoint role rules) |
| `WeftWebAutoConfiguration` | `after = WeftAutoConfiguration` | servlet web app; `DispatcherServlet` + `JdbcClient` on classpath; `RunService` bean present; `weft.http.enabled=true` (missing = true) | default `PrincipalResolver` (returns null in unsecured mode), `RunController`, `WorkflowController`, `StatsController`, `ApiExceptionHandler`, `RequestIdFilter`, `WeftWebConfig` |
| `WeftAopAutoConfiguration` | `after = WeftAutoConfiguration` | AspectJ `Aspect`, `@EnableAspectJAutoProxy`, `MeterRegistry` on classpath; `ToolRegistry` bean present; `weft.aop.enabled=true` (missing = true) | `@EnableAspectJAutoProxy(proxyTargetClass = true)`, `AgentToolAspect` (uses the app registry, or a fallback `SimpleMeterRegistry`) |

`WeftAutoConfiguration` beans, in dependency order:

- infrastructure: `Clock` (UTC), `stepExecutor` (`Executors.newVirtualThreadPerTaskExecutor()`, bean name
  `stepExecutor`, `destroyMethod="close"`), `HttpClient` (3 s connect, no redirects, HTTP/1.1), `taskScheduler`
  (`ThreadPoolTaskScheduler`, 2 threads, `weft-sched-` prefix), `JsonCodec` (uses Boot's `ObjectMapper` when present,
  otherwise a Jackson mapper with modules found), `Expressions`;
- tools: `ToolRegistry`, `ToolExecutor`, `AgentToolScanner`;
- workflows: `WorkflowStore`, `WorkflowValidator` (receives the live `ToolRegistry`), `WorkflowService`,
  `WorkflowRegistrar`;
- runs/engine: `RunStore`, `StepStore`, `AttemptStore`, `EventStore`, `ApprovalDecisionStore`, `RunViewFactory`,
  `WeftMetrics`, `Advancer`, `StepLifecycleService`, `RunService`, `ApprovalService`;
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

**Registry fallback.** `WeftMetrics` and `AgentToolAspect` take an `ObjectProvider<MeterRegistry>` and use
`registry.getIfAvailable(SimpleMeterRegistry::new)`. With actuator/metrics auto-configuration (as in the demo and
the Grafana stack) they use the real registry; in a plain Boot app without actuator they still start and instrument
in-process instead of failing on a missing `MeterRegistry` bean. (This was found by the separate expense-approval
consumer, which has no actuator dependency.)

**Security ordering.** `WeftSecurityAutoConfiguration` is processed after the core configuration and *before*
`WeftWebAutoConfiguration` and Boot's `SecurityAutoConfiguration`. That lets its `PrincipalResolver` bean be the
one the web controllers receive (the web config's unsecured default backs off), and its `SecurityFilterChain`
be the one Boot uses instead of the default generated-password chain. If the app defines its own chain or
resolver, the corresponding auto-configured bean backs off. The security starter supplies authentication and
coarse endpoint rules only; approval-policy authorization stays inside `weft-core`'s `ApprovalService`.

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

## Durable agent steps (`agent`)

An `agent` step is the engine's alternative to letting a model framework run a hidden in-memory tool loop. The
adapter is deliberately stateless: `ToolCallingModel.complete(AgentModelRequest)` performs exactly one model round
trip and returns an `AgentModelResponse` (assistant message, tool calls, token/cost usage). Everything that makes
the loop durable lives in the engine.

### Components and data

| Component | Responsibility |
|---|---|
| `AgentLoopExecutor` | One worker pass of the loop: bootstrap, deliver pending results/feedback, budget checks, one model turn, guardrail checks, sequential tool execution, completion. All writes go through `AgentPersistenceService`. |
| `AgentPersistenceService` | Fenced transactions for agent state: bootstrap (`agent.started`), record assistant turn + tool-call rows, mark running, park for approval, commit tool result + `tool` transcript message, complete, record guardrail. Every method locks `step_runs` and checks `(lease_owner, attempt)`. |
| `AgentStateStore` | `agent_state`: one row per step (`status`, model, turn/tool-call counters, prompt/completion tokens, cost, `pending_tool_call_id`, JSONB `transcript`, `final_output`, `stop_reason`). |
| `AgentToolCallStore` | `agent_tool_calls`: one row per model-requested call, inserted **before execution**, with unique `idempotency_key = <runId>:<stepKey>:<toolCallId>`; status lifecycle `NEW -> AWAITING_APPROVAL -> APPROVED -> RUNNING -> SUCCEEDED/FAILED/DENIED/EXPIRED`; approval metadata, result/error, timings. |
| `AgentToolDecisionStore` | `agent_tool_decisions`: per-call human votes, `UNIQUE(step_run_id, tool_call_id, subject)`. |
| `ToolDefinition` / `ToolSchemaGenerator` / `JsonSchemaValidator` | Typed tool metadata: generated JSON Schema from record/POJO arguments (`@ToolParam`), argument validation in the loop, and final-answer output-schema validation. |
| `MockAgentModel`, `OpenAiCompatibleToolCallingModel` | Offline deterministic adapter and OpenAI-compatible `/chat/completions` native tool-calling adapter; a user `ToolCallingModel` bean replaces either. |

Migration `V3__agent_steps.sql` adds the three tables with cascades from `step_runs`, a unique idempotency key,
`(step_run_id, sequence)` uniqueness, a partial index for open calls, and the decision uniqueness constraint.

**Reusable profiles.** `V4__agent_profiles.sql` adds `agent_profiles(name PK, description, config JSONB, version,
timestamps)`. A step may set `agent.profile` instead of repeating model/system/tools/budgets/approvals.
`WorkflowService` resolves every profile reference before validation (`AgentConfig.merge`: non-null inline fields
override, null fields inherit; `tools`/`toolApprovals`/`outputSchema` are replaced as a whole), clears `profile`
and stores/validates the merged config. Runs snapshot that resolved definition, so profile edits or deletes only
affect workflows registered afterwards. `AgentProfileService` validates profile saves with the same
`WorkflowValidator` rules (a synthetic placeholder prompt is used when the profile omits `prompt`).

### One loop iteration

```
claim step (attempt N, lease owner W)
  └─ AgentLoopExecutor.execute
       ├─ render agent.system / agent.prompt with the sandboxed expression root
       ├─ bootstrap: create agent_state with system+user messages on first claim (agent.started)
       └─ repeat
            ├─ for calls in sequence without a tool message:
            │    DENIED / EXPIRED / FAILED  -> append tool error message (denied_fed_back / expired_fed_back)
            │    AWAITING_APPROVAL          -> park again (race/crash safety)
            │    NEW / APPROVED / RUNNING   -> validate allowlist + schema
            │         approval policy && NEW -> parkForToolApproval (run WAITING_APPROVAL, release lease)
            │         else mark RUNNING -> execute tool with StepContext.idempotencyKey()
            │              -> finishToolCall (result/error + tool message in one tx)
            ├─ if turn_count >= maxTurns / token or cost budget exhausted -> guardrail (fatal)
            ├─ model.complete(request)   [one round trip, adapter has no loop]
            ├─ recordAssistantTurn: transcript + tool-call rows + usage in one tx
            ├─ guardrails: maxToolCalls, token/cost over budget, identical-call loop detection
            ├─ no tool calls -> validate JSON/outputSchema (feedback loop or final output)
            │                    -> persistence.complete -> lifecycle.complete (fenced)
            └─ tool calls -> next iteration executes them
```

### Crash, approval and retry matrix

| Where the worker dies / waits | State left in PostgreSQL | What happens next |
|---|---|---|
| After lease claim, before bootstrap | step `RUNNING` with expired lease | Reaper marks attempt `LEASE_EXPIRED`, requeues; next claim creates `agent_state`. |
| After an assistant turn is committed | transcript ends with assistant tool call(s); calls `NEW` | Next claim skips the model and executes the calls; the turn is never asked for twice. |
| While a tool is executing | call `RUNNING`, step `RUNNING` | Lease expiry requeues; next claim re-executes the call with the **same persisted idempotency key**; the tool (or its downstream ledger) deduplicates. |
| After tool result commit, before next model call | tool message present in transcript | Next claim goes straight to the model turn. |
| After final `agent_state.complete`, before `lifecycle.complete` | agent state `COMPLETED` with `final_output`; step `RUNNING` | Next claim sees `COMPLETED` and completes the step with the stored output. |
| Parked for tool-call approval | step + run `WAITING_APPROVAL`, no lease, call `AWAITING_APPROVAL` | Human decision (any instance) marks the call and requeues the step (`APPROVED` or `DENIED`); timeout marks it `EXPIRED` and requeues. Next claim resumes from the transcript. |
| Human rejects the tool call | call `DENIED`, transcript has the assistant tool-call message but no tool result | Next claim appends `{"ok":false,"error":"... denied ..."}` as the `tool` message; the model finishes without the side effect; run succeeds. |
| Guardrail trips | `recordGuardrail` marks agent state `FAILED` + event, then `lifecycle.fail` fails the step/run | Admin manual retry deletes agent rows for the step and starts a fresh loop with the same attempt counter. |

### Locks, fencing and transactions

Agent persistence methods follow the engine lock order. `parkForToolApproval` locks `step_runs` then `runs`;
`recordAssistantTurn`, `markToolRunning`, `finishToolCall`, `appendToolResult`, `complete` and `recordGuardrail`
lock `step_runs` and verify ownership before touching agent tables. `ApprovalService` already holds the
`step_runs` then `runs` locks when it marks a tool call and requeues the step. `StepLifecycleService.expireApprovals`
reuses the same locks for expired tool-call approvals. A stale worker therefore cannot append a transcript message,
move a tool call, or complete the step after its lease was taken over; it increments the stale-completion metric.

### Approvals and guardrails

`toolApprovals` maps a tool name (or `"*"`) to the same `ApprovalConfig` used by approval steps. `ApprovalService`
detects `StepType.AGENT`, resolves the pending call from `agent_state.pending_tool_call_id` (or validates the
request's optional `toolCallId`), reuses `authorize(...)` for roles and separation of duties, and applies the same
quorum/idempotent-vote/conflict rules. Approval and denial both requeue the step with an extended `max_attempts`
so dynamic approvals never consume the agent's error retry budget. An approval timeout is treated as a denial fed
back to the model, not as a failed run.

Guardrails are enforced at two points: before each model turn (turn count, already-exhausted budgets) and right
after persisting a turn (tool-call count, token/cost overrun, identical-call loop detection). Fatal guardrails use
`GuardrailException` inside `AgentLoopExecutor`, which records `agent.budget_exceeded` / `agent.loop_stopped` +
`agent.guardrail.triggered` and marks state `FAILED` before the fenced `lifecycle.fail`. Invalid final output is
non-fatal while turns remain: corrective user feedback is appended and persisted, the model is called again, and
only exhausting `maxTurns` produces a fatal `invalid_output` guardrail.

## Approval authorization and security starters

### Policy on the snapshotted step

`ApprovalConfig` carries the human-approval policy in the workflow definition (and therefore in each run's
snapshot): the original `description` and `timeoutSeconds` plus three optional fields whose defaults preserve the
old single-approver behaviour:

| Field | Default | Meaning |
|---|---|---|
| `approverRoles` | empty | If non-empty, a principal must hold at least one of these roles to decide the step. Validated as 1–10 unique role names (`[A-Za-z][A-Za-z0-9_-]{0,47}`, case-insensitive). |
| `requiredApprovals` | 1 | Number of distinct approving principals needed to finalize (1–10). |
| `separationOfDuties` | false | The run's `created_by` principal cannot decide this step; a run without a recorded creator cannot be decided. |

The DSL exposes `.approvers("REVIEWER", "FINANCE")`, `.requiredApprovals(2)`, `.separationOfDuties(true)` on an
approval step. Ordered multi-level approvals are separate approval steps (e.g. manager, then finance in the
consumer app); a quorum within one step is `requiredApprovals > 1`.

### Identity model

`weft-core` defines `dev.weft.auth.Principal(String subject, Set<String> roles)`. Subject is trimmed to 1–200
characters; roles are trimmed, upper-cased, and stripped of a leading `ROLE_` (case-insensitive), so Spring Security
authorities, JWT claims, and workflow policies speak the same tokens. `hasRole`/`hasAnyRole` compare the normalised
form. Weft **never stores users, passwords, or role assignments** — the host application authenticates and supplies
a `Principal`.

`WeftWebAutoConfiguration` declares a `PrincipalResolver` bean (default returns `null` = unsecured mode). The
optional `weft-spring-security-starter` runs **before** it and registers `SecurityContextPrincipalResolver`, which
reads the authenticated `Authentication` (ignores anonymous/unauthenticated requests) and maps its authorities
with `Principal.normaliseRole`. Controllers:
- `POST /api/runs` records `principal.subject()` as `runs.created_by` (null without a resolver);
- `POST /api/runs/{id}/steps/{stepId}/decision` passes the resolved `Principal` to `ApprovalService`; in unsecured
  mode only, the legacy body field `decidedBy` (default `reviewer`) is used as a subject with **no roles**, so
  role-restricted or SoD policies fail closed over unsecured HTTP.

### Decision algorithm (one transaction, in `ApprovalService`)

1. Validate the request (`decision` approve/reject, comment ≤ 500 chars) and resolve the run/step; put the
   principal in the transaction under the existing lock order.
2. Lock `step_runs` (`FOR UPDATE`), require the approval type and `WAITING_APPROVAL`; lock `runs`, require
   `WAITING_APPROVAL`. Load the policy from `run.definition()` (snapshot), never from `workflows`.
3. **Eligibility** (`authorize`): if `approverRoles` is non-empty and the principal holds none of them →
   `403 ROLE_REQUIRED`; if SoD is enabled: missing `created_by` → `403 SOD_UNVERIFIABLE`, creator equals the
   principal (case-insensitive) → `403 SELF_APPROVAL_FORBIDDEN`. Denials happen before any write, so nothing is
   recorded.
4. **Duplicate vote:** `approval_decisions` has `UNIQUE (step_run_id, subject)`. The same principal repeating the
   same decision returns without changes (idempotent retry); the same principal with the opposite decision gets
   `409 ALREADY_DECIDED`. Concurrent requests by different principals serialize on the step row lock.
5. Insert the decision row `(step_run_id, subject, roles, decision, comment, decided_at)` — roles are the
   principal's roles at decision time, sorted and comma-joined, for audit even if role membership changes later.
6. **Approval:** count `decision = 'approve'` rows. If fewer than the policy's `requiredApprovals`, append
   `approval.vote_recorded {approvedBy, comment, approvals, requiredApprovals, waitedMs}`, increment
   `weft_approvals_votes_total{decision="approve"}`, and leave the step/run `WAITING_APPROVAL` (attempt stays
   `WAITING`). Once the quorum is reached: close the open attempt `APPROVED`, mark the step `SUCCEEDED` with output
   `{approved:true, decidedBy:<final subject>, comment?, decidedAt, requiredApprovals, approvers:[subject…]}`, append
   `approval.approved {…, approvals:[…], requiredApprovals}`, record `approvalDecided("approved", waitedMs)` and vote
   metrics, merge the output into the run context, and call `Advancer.startNextStep` in the same transaction.
7. **Rejection:** any eligible principal's rejection vetoes immediately regardless of pending approvals: attempt
   `REJECTED`, step/run `FAILED` with `Approval rejected by <subject>[: comment]`, output with `approved:false`
   and the prior approvers, events `approval.rejected` + `run.failed`, vote metrics. Nothing further is queued.
8. **Deadline:** unchanged. The reaper fails `WAITING_APPROVAL` steps whose `approval_expires_at < now()` with
   `approval.expired`; recorded votes remain for audit. Partial quorum does not extend the deadline.

`RunViewFactory` adds `approvalDecisions[]` (subject, roles, decision, comment, decidedAt) to the approval step
view and `approvalsRequired`/`approverRoles`/`separationOfDuties`/`approvalTimeoutSeconds` from the snapshot;
`RunDetail.createdBy` exposes the requester. The
partial state is therefore visible through the same `GET /api/runs/{id}` and dashboard timeline.

### Manual retry of a failed step

`RunService.retryFailedStep(runId, requestedBy)` (exposed as `POST /api/runs/{runId}/retry`, ADMIN-only in the
security starter) recovers a `FAILED` run without SQL:

1. Lock order is again `step_runs` → `runs`: read the run to require `FAILED`, lock its single `FAILED` step
   (`SELECT … FOR UPDATE`), lock the run and re-check both states; a run failed by a condition error has no
   `FAILED` step and gets `409 NO_FAILED_STEP`; non-`FAILED` runs get `409 RUN_NOT_FAILED`.
2. The step keeps its `attempt` (the fencing token never resets) and gets a fresh budget: `maxAttempts = attempt +
   configured` (approval steps use `max(3, configured)`). Output, error, lease, finish/duration, approval and LLM
   fields are cleared; status becomes `QUEUED`, `scheduled_at = now()`.
3. For a failed approval step the previous round's `approval_decisions` rows are deleted and the step parks again
   under the same snapshotted policy/timeout; prior events (`approval.vote_recorded`, `approval.rejected`) remain
   in the audit log.
4. The run returns to `RUNNING` at that step index with its context (earlier committed outputs) intact;
   `step.retry_requested` is appended and `weft_steps_manual_retries_total{type}` incremented. Any worker instance
   claims the step on its next poll and continues normally.

### Bundled operations dashboard

The boot starter ships a generic, customizable management UI at `/weft/`:
`classpath:/META-INF/resources/weft/{index.html,weft-dashboard.css,weft-dashboard.js}`. It is dependency-free
vanilla JS/CSS and calls only the public JSON API, so every host app using the starter (the demo, the
expense-approval consumer, or a custom app) gets the same control room without writing UI code. `WeftWebConfig`
redirects `/weft` and `/weft/` to `/weft/index.html`; the security starter keeps `/weft/**` public as static
assets while all data/actions go through authenticated API calls.

- **Feature coverage:** stats KPI cards (all core fields plus dynamically discovered numeric `StatsExtension`
  keys), workflow list/step chains, workflow JSON inspector + register/update, generic run submission with
  optional `Idempotency-Key`, run list with status/search/limit filters, run inspector (input, step metadata,
  outputs, errors, LLM usage, attempt history, approval policy/votes/actions), manual retry of failed runs,
  audit log and raw run JSON.
- **Auth-agnostic:** the browser signs in with HTTP Basic, a Bearer/JWT token, or `X-API-Key` (legacy), or uses
  an open API with no credentials. It probes `GET /api/stats` on load; credentials/tokens are kept in
  `localStorage` when remembered or `sessionStorage` otherwise. Fetch calls identify themselves with
  `X-Requested-With: XMLHttpRequest` so Basic-mode 401s return JSON without a browser auth challenge.
- **Customization is client-side:** the Customize drawer edits title, accent theme, density, refresh interval, KPI
  show/hide/reorder (including extension stats), and panel visibility (grid reflows); preferences persist in
  `localStorage["weft.dashboard.config.v1"]` and per-workflow input drafts in `localStorage["weft.dashboard.inputs.v1"]`.
  There is no server-side view storage, and admin actions (retry, register workflow) rely on the normal API role
  gates rather than client-side role hiding.
- **Demo dashboard vs control room:** `weft-demo`'s `/` page stays the curated refund-triage walkthrough (scenario
  picker, sign-in overlay, approval flow) and links to `/weft/` from its header.

### Why enforcement lives in `ApprovalService`

Endpoint role gates cannot express workflow-dependent rules (which role this step requires, whether this principal
already voted, whether they are the requester, whether a quorum is pending) and checking them outside the
transaction would race with a concurrent second approval. Doing eligibility + vote insert + quorum decision under
the same step/run row locks as every other state transition gives a single linearisation point and a fail-closed
result on any missing information (`SOD_UNVERIFIABLE`). The security filter chain handles authentication and
coarse URL roles only; it never decides approvals.

### Spring Security starter

`weft-spring-security-starter` auto-configures (`WeftSecurityAutoConfiguration`):
- `SecurityContextPrincipalResolver` as `PrincipalResolver`;
- a stateless `SecurityFilterChain` (`SessionCreationPolicy.STATELESS`, CSRF disabled), with JSON `401` and `403`
  responses in the normal error envelope (`requestId` from MDC, `timestamp`), `WWW-Authenticate: Basic realm="weft"`
  in basic mode for regular requests (omitted when the request sends `X-Requested-With: XMLHttpRequest`, so the
  bundled dashboard's fetch calls get a plain JSON 401 instead of triggering the browser's native auth dialog);
- endpoint rules: public static assets, `/weft`, `/weft/**` (bundled operations dashboard), `/actuator/health/**`,
  `/actuator/info`, `/api/demo/**`, `/error`;
  `POST /api/workflows` → ADMIN; `POST /api/runs` → RUNNER or ADMIN; `POST /api/runs/*/retry` → ADMIN; other
  `/api/**` → authenticated; other `/actuator/**` (including Prometheus) → ADMIN; everything else authenticated.
  Role names are `weft.security.runner-role` / `weft.security.admin-role` (default RUNNER/ADMIN);
- `mode=basic` (default): `httpBasic` against the app's `UserDetailsService`/`AuthenticationManager` (demo:
  in-memory `requester`, `reviewer`, `finance`, `admin` with BCrypt cost 4 — weak on purpose for local demo);
- `mode=jwt`: `oauth2ResourceServer().jwt(...)` using Boot's `JwtDecoder` from
  `spring.security.oauth2.resourceserver.jwt.*`; `WeftJwtAuthenticationConverter` maps `roles`, `groups`, `role`,
  `scope`, `scp` claims (strings or arrays) to `ROLE_*` authorities and uses `sub` (or `preferred_username`) as the
  subject. `JwtSecurityIT` exercises this mode end-to-end with an embedded JWKS endpoint and real RS256 tokens.

Ordering matters: `@AutoConfiguration(after = WeftAutoConfiguration.class, before = {WeftWebAutoConfiguration.class,
SecurityAutoConfiguration.class})`. Its `PrincipalResolver` bean exists before the web auto-configuration evaluates
its own `@ConditionalOnMissingBean(PrincipalResolver.class)`, and its `SecurityFilterChain` is registered before
Boot's default `SpringBootWebSecurityConfiguration` would create one. If the application defines its own
`SecurityFilterChain` or `PrincipalResolver`, the corresponding weft bean backs off; if it defines its own chain,
endpoint rules are the application's responsibility while the controller/approval behavior is unchanged.

**Performance note.** Stateless HTTP Basic re-verifies the password on every request. With the default BCrypt cost
10, the secured demo benchmark dropped to 9–11 runs/s (each API poll triggers a password hash). The demo uses cost
4 for its public local accounts; production should use JWT/OIDC or an authenticating gateway. The benchmarks in
[BENCHMARKS.md](BENCHMARKS.md) use cost 4 and are honest about this overhead.

### Legacy API-key mode

Without the security starter the starter API is unsecured by default; setting `weft.api-key` enables the original
constant-time `X-API-Key`/Bearer check for non-GET `/api/**` (`ApiKeyInterceptor`). This is a single shared key for
simple setups, not an identity system, and it cannot satisfy role/SoD approvals over HTTP. When the security module
is on the classpath and this mode is desired, set `weft.security.enabled=false` and exclude Boot's security
auto-configuration; the demo's `ApiKeySecurityIT` does exactly that.

## Data model

Flyway migration `V1__init.sql` (shipped in `weft-core`, applied by Boot's Flyway auto-configuration):

| Table | Key columns | Notes |
|---|---|---|
| `workflows` | `name` UNIQUE, `definition` JSONB, `version` | Upsert bumps `version`. Only the latest definition is stored here. |
| `runs` | `definition` JSONB (snapshot), `status`, `input`, `context` JSONB, `created_by`, `idempotency_key` UNIQUE, `idempotency_fingerprint`, `current_step_index`, `error`, timestamps | The **snapshot** is what execution reads, so editing a workflow never changes an in-flight run. `context` holds `{input, steps: {<key>: {output: …}}}` for expression evaluation. `created_by` is the authenticated submitter's subject (V2; null in unsecured mode) used by separation-of-duties checks. |
| `step_runs` | `run_id`, `step_index` UNIQUE (`run_id, step_index`), `step_key`, `type`, `status`, `attempt`, `max_attempts`, `scheduled_at`, `lease_owner`, `lease_expires_at`, `output` JSONB, `error`, approval fields, LLM usage fields | One row per materialized step. Steps are materialized lazily by `Advancer` as the run reaches them, including `SKIPPED` rows. `output` stores tool outputs too. |
| `step_attempts` | `step_run_id`, `attempt` UNIQUE (`step_run_id, attempt`), `status`, `error`, timestamps | Full attempt history per step: `RUNNING`, `WAITING`, `SUCCEEDED`, `FAILED`, `LEASE_EXPIRED`, `APPROVED`, `REJECTED`, `EXPIRED`. |
| `run_events` | `run_id`, `seq` UNIQUE (`run_id, seq`), `type`, `payload` JSONB | Append-only audit trail; `seq` is `max(seq)+1` per run under the run row lock. |
| `approval_decisions` | `id`, `step_run_id`, `subject`, `roles`, `decision`, `comment`, `decided_at`, UNIQUE (`step_run_id, subject`) | V2 table: one row per distinct approver per approval step, written under the step/run locks. `roles` is the comma-joined normalised roles at decision time; idempotency and quorum counting are enforced by the unique key and row count. |
| `demo_refunds` | `idempotency_key` PRIMARY KEY, `refund_id`, `order_id`, `amount`, `reason` | Side-effect ledger for the demo refund tool (demo-owned table in the shared schema). |

Partial indexes keep the hot sweep paths proportional to pending work rather than table size:

```sql
CREATE INDEX idx_step_runs_claimable       ON step_runs (scheduled_at)        WHERE status IN ('QUEUED', 'RETRY_SCHEDULED');
CREATE INDEX idx_step_runs_running_lease   ON step_runs (lease_expires_at)    WHERE status = 'RUNNING';
CREATE INDEX idx_step_runs_waiting_approval ON step_runs (approval_expires_at) WHERE status = 'WAITING_APPROVAL';
CREATE INDEX idx_step_runs_run_id          ON step_runs (run_id, step_index);
```

`V1__init.sql` is unchanged from the pre-refactor build (existing databases keep its checksum);
`V2__approval_authorization.sql` is additive (`ALTER TABLE runs ADD COLUMN created_by`, `CREATE TABLE
approval_decisions` + its index). Tool steps reuse `type = 'tool'` in `step_runs`; no further table was needed.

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
match `(step_runs.id, status = 'RUNNING', lease_owner = workerId, attempt = claimedAttempt)`. A `FAILED` run can
be returned to `RUNNING` by the admin-only manual retry, which re-queues its failed step while keeping `attempt`
and raising `max_attempts`.

## Request path: submitting and deciding

**`POST /api/runs`** (`RunService.create`) — one transaction:

1. Look up the workflow by name (404 otherwise) and validate input size (≤ 64 KiB).
2. Insert `runs` (with the workflow definition snapshot, fingerprint, normalized `Idempotency-Key`, and the
   resolved principal's subject as `created_by`, or null in unsecured mode).
3. Append `run.created`; increment `weft_runs_submitted_total`.
4. `Advancer.startNextStep(run, 0, context)`: evaluate the first step's `when`; insert a `SKIPPED` row for each
   false guard, or a `QUEUED` row for the first active step and mark the run `RUNNING`. If no step is active the run
   is marked `SUCCEEDED` immediately with a `run.succeeded` event.

`Idempotency-Key` handling (`RunService`): before the transaction, an existing key is looked up; same fingerprint
returns the existing run with `replayed=true` (HTTP 200), a different fingerprint throws `409
IDEMPOTENCY_KEY_REUSED`. A concurrent duplicate loses the unique-index race (`DataIntegrityViolationException`) and
re-runs the replay lookup, so both callers receive the same run.

**`POST /api/runs/{runId}/steps/{stepId}/decision`** (`ApprovalService.decide(..., Principal, ...)`) — one transaction:

1. Lock the step row (`FOR UPDATE`), verify it belongs to the run and is an `approval` step in `WAITING_APPROVAL`.
2. Lock the run row (`FOR UPDATE`), verify `WAITING_APPROVAL`; load the `ApprovalConfig` from the run's snapshot.
3. **Authorize:** approver roles, separation of duties (`created_by`), idempotent duplicate vote / opposite-vote
   `409 ALREADY_DECIDED` (full algorithm in [Approval authorization](#approval-authorization-and-security-starters)).
4. Insert the vote into `approval_decisions`. On a partial approval (fewer votes than `requiredApprovals`), append
   `approval.vote_recorded` and leave step/run `WAITING_APPROVAL`.
5. **Final approve (quorum reached):** close the open attempt as `APPROVED`, mark the step `SUCCEEDED` with output
   `{approved:true, decidedBy, comment?, decidedAt, requiredApprovals, approvers}`, append `approval.approved`,
   record metrics, then `Advancer.startNextStep` queues the next active step in the same transaction.
6. **Reject (veto):** close the attempt as `REJECTED`, fail step and run, append `approval.rejected` + `run.failed`.
   Nothing further is queued.

The decision does not need the worker that parked the run; any instance can accept any vote.

**`POST /api/runs/{runId}/retry`** (`RunService.retryFailedStep`) — one transaction: lock the failed step
(`FOR UPDATE`), lock the run, require both `FAILED`, keep `attempt`, raise `max_attempts`, clear the failed
step's output/error/approval round, mark the step `QUEUED` and the run `RUNNING` at that index, append
`step.retry_requested`. Any worker then claims it; see
[Manual retry of a failed step](#manual-retry-of-a-failed-step).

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
- `agent`: call `AgentLoopExecutor.execute(step, definition, root, run, workerId)`. The executor runs one worker
  pass of the persisted loop described in [Durable agent steps](#durable-agent-steps-agent): it either parks the
  step for a tool-call approval, completes it through `lifecycle.complete`, or fails it through `lifecycle.fail`.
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
- **Security starter (opt-in module, demo default):** `weft-spring-security-starter` makes the filter chain
  stateless with JSON `401`/`403` envelopes, gates `POST /api/workflows` on ADMIN and `POST /api/runs` on
  RUNNER or ADMIN, requires ADMIN for non-health actuator endpoints (including Prometheus), keeps static assets,
  health/info and `/api/demo/**` public, and resolves the authenticated identity into a `Principal`.
  Authentication is HTTP Basic (dev) or OAuth2 resource server with JWT claims mapped to roles. Approval policy
  (roles, quorum, SoD) is enforced inside `ApprovalService`'s transaction, never only at the URL. See
  [Approval authorization and security starters](#approval-authorization-and-security-starters).
- **No user store / no RBAC administration:** weft stores only decision audit rows (subject + roles at decision
  time). Identity, credentials and role assignment belong to the host application or IdP.
- **Legacy API key (starter-only, no security module):** constant-time comparison on non-GET `/api/**`; single
  shared key, not RBAC. Role-restricted approvals fail closed over unsecured HTTP.
- **Workflow JSON is validated strictly** (unknown fields rejected, bounded sizes/timeouts/attempts, key and
  header-name patterns, approval role names, one matching config block per step type, tool name pattern +
  registry lookup). No `Runtime.exec`, scripting, or class loading.
- **SSRF is not prevented for declarative `http` steps:** they can call any URL that does not have an invalid
  scheme. In a real deployment serving untrusted workflow definitions this needs an egress allowlist / network
  policy, or use a Java tool step that restricts destinations in code. This is called out in the README's
  limitations.
- Error responses are sanitized (`INTERNAL_ERROR` for unexpected exceptions); stack traces stay in logs. Security
  layer failures use the same JSON envelope with `requestId` and never include details beyond a generic message.
- Passwords/keys come from environment variables; `.env` is git-ignored. The demo's in-memory users with BCrypt
  cost 4 and public `/api/demo/**` stand-ins are for local demonstration only.

## Observability

- **Logs:** one line per event with MDC `req` (request id), `run` (run id), `step` (step key), e.g.
  `… WARN [weft-sched-2] d.w.engine.StepLifecycleService req= run=3455876a-… step= - Recovered expired lease on run …`.
  The AOP aspect logs each tool call: `Tool lookup_order failed in 31 ms (run=4a08532f-…)`, carrying the same MDC
  fields on the worker's virtual thread.
- **Engine metrics:** all meters are created in `WeftMetrics` so names/tags stay aligned with
  `ops/grafana/dashboards/weft.json` (run rates by status, step attempt outcomes, retry reasons, p50/p95/p99 step
  duration by type, pending approvals, approval wait, approval votes vs finalized decisions, manual retries, lease
  recoveries, stale completions, LLM tokens/cost). Common zero-event counters are pre-registered at 0 so dashboards
  show 0 instead of "No data", and the run-count stat panels use `or vector(0)`. `WeftMetrics` documents why the
  submitted counter is `weft.runs.submitted` (Micrometer strips a trailing `created`, which would collide with
  `weft_runs_total`) and takes an `ObjectProvider<MeterRegistry>` with a `SimpleMeterRegistry` fallback so plain
  Boot apps without actuator still start.
- **Tool metrics (AOP):** `AgentToolAspect` records `weft.tool.invocations{tool,outcome}` and
  `weft.tool.duration{tool,outcome}` with percentile histograms, using the app's registry or its own fallback
  `SimpleMeterRegistry`. These are emitted by the starter, independent of `WeftMetrics`, and appear in Grafana's
  "Tool steps — @AgentTool AOP" row (invocation rate by tool, duration p50/p95/p99 by tool). The provisioned
  dashboard has 30 panels (including the durable agent loop).
- **Tests:** in tests, `/actuator/prometheus` is only registered with `@AutoConfigureObservability` on the demo's
  integration-test base class.
- **Health:** liveness/readiness probe groups enabled (demo actuator); details hidden.
- **Audit trail:** every run exposes its ordered `events[]` through the API and dashboard.

## Testing strategy

**168 tests** (`mvn test`, all passing) run across the four modules - 77 core, 24 boot starter, 10 security
starter, 57 demo integration - plus 4 integration tests in the separate `weft-expense-approval` consumer. Core
and starter tests are fast unit/context tests with no Docker; `weft-demo` integration tests use a real PostgreSQL
16 container via Testcontainers (`TestEnvironment` starts one `postgres:16-alpine` container and picks a free
port; the same image as `docker-compose.yml`). `JwtSecurityIT` additionally serves an embedded JWKS endpoint and
signs real RS256 bearer tokens. JaCoCo produces a per-module report under `<module>/target/site/jacoco/`; CI
uploads those reports and the agent evaluation JSON artifacts.

| Module | Class | Tests | What it pins down |
|---|---|---|---|
| core | `WorkflowValidatorTest` | 15 | strict JSON parsing (unknown fields rejected), JSON tool steps parsed/validated, duplicate keys, empty steps, bad names, bad LLM/HTTP config, tool config required + name pattern + registry lookup, config blocks for other types rejected, retry bounds, approval-policy validation (role names, duplicates, quorum bounds, defaults), invalid condition/template |
| core | `ToolExecutorTest` | 8 | `StepContext` metadata/idempotency key, typed record input + single-field input, committed output conversion and errors, record output normalisation, null/scalar normalisation, `ToolException` retryability preserved, unexpected exceptions/unknown tools permanent, registry duplicate/blank-name rejection and sorted names |
| core | `WorkflowDslTest` | 5 | DSL builds all step types (incl. `agent`) with conditions/retries, validates and round-trips through strict JSON, step needs one action, mixed action types rejected, duplicate keys caught by validator, convenience overloads, `.approvers/.requiredApprovals/.separationOfDuties` serialization and legacy defaults |
| core | `AgentWorkflowTest` | 9 | `AgentConfig` DSL build + strict JSON round-trip, agent layout/layout-conflict rules, prompt/template validation, unknown-tool and limit/budget validation, output-schema and per-tool approval-policy validation, profile merge semantics + name validation, legacy step messages unchanged |
| core | `ToolSchemaTest` | 5 | JSON Schema generation from records (required/optional, enum, array, numeric/string bounds), validator violations, typed `ToolDefinition` registry and context-only compatibility view |
| core | `MockAgentModelTest` | 4 | deterministic lookup -> refund -> structured JSON answer policy, ineligible lookup and denied-refund feedback; incident commander diagnostics -> approved rollback -> health check -> postmortem; denied rollback -> blocked mitigation |
| core | `OpenAiCompatibleToolCallingModelTest` | 3 | native `tools`/`tool_calls` encoding, assistant tool-call + `tool` message replay, final answer parsing + usage fallback, retryable/permanent `LlmException`, missing-key failure (local `HttpServer` stub) |
| core | `ExpressionsTest` | 7 | approval condition, scalar/nested/structured rendering, missing property fails, non-boolean condition fails, SpEL sandbox blocks type references and method calls, validation at registration |
| core | `RetryPolicyTest` | 5 | exponential growth, cap, jitter after cap, defaults, zero delay |
| core | `LlmExecutorTest` | 5 | code-fence stripping, JSON expectation, retryability propagation, non-retryable template errors |
| core | `MockLlmProviderTest` | 6 | mock triage low/high risk, reply content, incident status update from postmortem facts, generic prompt, pricing |
| core | `WeftPropertiesTest` | 2 | compact-constructor defaults and normalisation of blank/invalid values |
| core | `PrincipalTest` | 3 | subject required/bounded, role normalisation (`ROLE_` stripped, case, trim, blank rejected), role matching |
| starter | `AgentToolAopTest` | 3 | `@AgentTool` discovered and invoked through the Spring proxy, aspect records counter + timer by tool/outcome, failures counted as errors with retryability kept, `weft.aop.enabled=false` runs tools without metrics |
| starter | `AgentToolScannerTest` | 5 | method-name fallback + explicit name, legacy context-only signature, typed `(Args, StepContext)` tool with generated schema + argument conversion, private/final methods rejected, duplicate tool names across beans rejected |
| starter | `WeftAutoConfigurationTest` | 6 | all engine beans present from a plain context with bound defaults, `openai` provider selected, custom `LlmProvider` replaces both built-ins, user `Clock`/`JsonCodec`/`ToolRegistry` override and validator sees user registry, `weft.enabled=false` registers nothing, no `MeterRegistry` bean still starts (`SimpleMeterRegistry` fallback), zero-event counters pre-registered at 0 |
| starter | `WeftWebAutoConfigurationTest` | 5 | web layer on by default, `weft.http.enabled=false` removes all web beans, back-off without core services, user controller wins, back-off outside servlet web apps |
| starter | `ApiKeyInterceptorTest` | 5 | writes without/with wrong key rejected with JSON error; header and Bearer accepted; reads always allowed |
| security | `WeftSecurityAutoConfigurationTest` | 5 | resolver + filter chain registered, user chain/resolver back-off, `weft.security.enabled=false`, back-off without core services, property normalisation |
| security | `WeftJwtAuthenticationConverterTest` | 3 | `roles`/`groups`/`role`/`scope`/`scp` claims (space-separated or arrays) become `ROLE_*` authorities; `preferred_username` fallback |
| security | `SecurityContextPrincipalResolverTest` | 2 | authenticated principal mapping; anonymous/missing authentication → null |
| demo | `EngineIT` | 11 | integration, real DB, worker disabled: happy path + ordered audit log, durable parking + resume under the real two-approver policy, rejection queues nothing further, invalid decisions, **expired lease re-queued and stale worker fenced from committing or failing**, lease expiry on final attempt fails the run, unreviewed approval expiry, retryable vs non-retryable failure and backoff, workflow snapshot immutability, idempotency replay/conflict, concurrent same-key submissions converge on one run |
| demo | `ApprovalAuthorizationIT` | 5 | role eligibility (`403 ROLE_REQUIRED`, legacy fail-closed), separation of duties + unverifiable run (`SELF_APPROVAL_FORBIDDEN` / `SOD_UNVERIFIABLE`), quorum with idempotent duplicate votes and `409 ALREADY_DECIDED`, veto while quorum pending, partial-quorum expiry retaining votes |
| demo | `EndToEndIT` | 7 | full stack over real HTTP (Basic auth): low-amount run skips approval and issues exactly one refund through `@AgentTool` steps, transient CRM faults retried then two approvals (reviewer + finance) resume the run, high-risk language forces approval and rejection has no side effect, idempotent resubmission, 12 concurrent runs get distinct refunds, structured correlated errors + unknown-tool JSON workflow rejected, health/metrics/dashboard/stats/workflows served |
| demo | `SecurityIT` | 5 | public assets/health/demo + bundled `/weft/` assets vs JSON 401 with request id and the no-`WWW-Authenticate` Ajax 401, wrong password 401, endpoint role gates (finance cannot submit, requester cannot register workflows, admin can, Prometheus requires admin), full two-approver HTTP flow with approval-policy fields, `403 ROLE_REQUIRED` for requester and SoD blocking self-approval, reviewer rejection over HTTP |
| demo | `JwtSecurityIT` | 2 | OAuth2 resource-server mode with embedded JWKS + real RS256 tokens: 401 JSON envelope/no Basic challenge, malformed token, `roles`/`groups`/`scope` claims to endpoint roles, `403 FORBIDDEN` for wrong role, Prometheus ADMIN-only, two-approver flow using JWT subjects for `ROLE_REQUIRED`/quorum, `SELF_APPROVAL_FORBIDDEN` when a RUNNER+REVIEWER submits their own run |
| demo | `ManualRetryIT` | 3 | admin-only retry (401 anonymous, 403 requester/finance, 404 unknown run), failed HTTP step retried with `attempt` kept and `maxAttempts` raised until it succeeds and continues, `409 RUN_NOT_FAILED`/`NO_FAILED_STEP`, rejected approval retried into a fresh decision round (prior events kept), `step.retry_requested` payload and `weft_steps_manual_retries_total` |
| demo | `AgentProfileIT` | 1 | HTTP config surfaces: `GET /api/tools` schema catalog, `GET /api/config` ADMIN-only/masked, profile CRUD/validation/versioning, workflow `agent.profile` resolution + snapshot, `UNKNOWN_AGENT_PROFILE`, profile-backed run end to end, profile edits not mutating registered workflows |
| demo | `IncidentAgentIT` | 2 | flagship `incident-response`: diagnostics park at `rollback_deployment` (REVIEWER/ADMIN, 1 approval, SoD; requester `403`), approval -> one remediation row with persisted key + replay returns same id + health check + postmortem + status update; denial fed back -> `SUCCEEDED` with blocked mitigation, no health check, zero remediation rows |
| demo | `AgentEngineIT` | 13 | deterministic durable agent loop with scripted model + worker disabled: lease-expiry takeover reuses idempotency key (2 invocations, 1 ledger side effect), park/resume, approval expiry feedback, `maxTurns` + manual retry reset, loop detection, `maxToolCalls`, token/cost budgets, invalid/unknown/tool-error feedback, schema correction, fatal invalid output |
| demo | `AgentIT` | 2 | full HTTP `support-agent`: two-person tool-call approval (role gate, `toolCallId` mismatch `409`, partial quorum, replay/conflict, policy fields on the step) -> one refund -> schema output + reply + stats; denial fed back -> run `SUCCEEDED` with `status: blocked`, zero refunds |
| demo | `AgentEvalIT` | 1 (30 scenarios) | 30 end-to-end scenarios: 12 issued, 6 denied, 4 over-amount 422s, 3 zero-amount schema failures, 5 unknown-order lookup failures; asserts outcomes, output schema, tool-call states, reply, ledger = 12 |
| demo | `AgentVsWorkflowEvalIT` | 1 (60 runs) | same 30 scenarios through `support-agent` and `refund-triage`: agent 30/30 task-correct vs fixed 29/30, 30/30 vs 13/30 succeeded, refunds 12 vs 13 (one wrong), token/latency comparison |
| demo | `MultiInstanceIT` | 3 | two full app contexts on one PostgreSQL: cross-instance lease takeover, fenced stale completion, 12-run batch with no duplicate refunds, approval parked on one instance decided through the other; `support-agent` approval resumed across instances with one refund; `RUNNING` agent tool call taken over with the same idempotency key (one side-effect write) and stalled worker fenced |
| demo | `ApiKeySecurityIT` | 1 | legacy starter-only mode (`weft.security.enabled=false` + Boot security excluded): `weft.api-key` gates writes, reads/stats/dashboard stay open, `X-Request-Id` present |

## Known limitations and what I'd build next

| Limitation | Consequence | Next step |
|---|---|---|
| Tool code is not snapshotted/versioned | Redeploying changed `@AgentTool` logic affects in-flight runs at their next tool step; removing a handler breaks workflows naming it | Persist a handler version per tool step and keep old versions, or constrain tools to additive changes; document tool contracts as durable APIs |
| Sequential steps only | No fan-out/fan-in, no loops | Add a DAG/`dependsOn` model or parallel groups; the claim/lease machinery already supports concurrent steps per run |
| Textual templating for declarative steps (not JSON-escaping) | Inputs containing quotes break JSON bodies and can confuse prompts | Render JSON bodies via a JSON tree instead of string substitution, or use typed tool steps |
| SSRF via declarative `http` steps | A workflow author can call internal endpoints | Egress allowlist/network policy; prefer reviewed `@AgentTool` beans in untrusted-definition deployments |
| No user/role administration or multi-tenancy | Identity comes from Spring Security / the host app; one shared database with no tenant column; demo stand-in endpoints are public | Tenant-scoped runs/definitions + RFC 8707-style per-tenant auth; admin UI for roles belongs to the IdP |
| Single shared API key (legacy starter-only mode) | Not multi-tenant, no per-user identity, cannot satisfy role/SoD approvals over HTTP | Use `weft-spring-security-starter` (JWT/OIDC in production); remove the legacy path once unused |
| HTTP Basic re-hashes per request in the demo | BCrypt cost 10 collapsed benchmark throughput; demo uses cost 4 and in-memory users | `weft.security.mode=jwt` / OAuth2 resource server or an authenticating gateway |
| No per-role quota within one approval step | `requiredApprovals` counts distinct principals, not "one manager + one finance" in the same step | Sequential approval steps (as in `weft-expense-approval`); or per-role quora as a future `ApprovalConfig` extension |
| Dashboard customization is browser-local | KPI/panel/theme settings and input drafts live in `localStorage`; no shared team views or server-side saved dashboards, and actions are not hidden by role (API enforces) | Server-stored dashboard profiles per user; role-aware UI hints from JWT claims; saved run-input templates in the engine |
| No workflow delete API / role admin UI | JSON editor can publish new versions but not delete workflows; `/weft/` cannot manage users/roles (host/IdP owns identity) | Add admin endpoints for workflow archival plus an IdP/admin console integration |
| No payload encryption or secret interpolation | Workflow definitions and inputs are plain JSONB | Secret references resolved at execution time (Vault/env), field-level encryption |
| Polling-based claiming | Empty polls every 100 ms per instance (cheap with the partial index, not free) | `LISTEN/NOTIFY` or a dispatcher lease for sub-10 ms handoff; keep polling as the safety net |
| No scheduled dead-letter queue / arbitrary-step replay | Manual retry re-queues the failed step of a `FAILED` run (admin only) and is the recovery path; events preserve prior approval rounds; there is no cron/backoff auto-retry for business rejections or UI button | Add scheduled retries/DLQ policies, step-level replay from any index, and an admin UI action |
| Snapshot per run duplicates definition JSON | Storage grows with runs (~8 MB `runs` total for 1.4k runs) | Store `(workflow_id, version)` and keep immutable version rows; snapshot only if audit needs it |
| Mock LLM by default | Benchmarks exclude real LLM latency/cost/failure modes | Benchmark against a local OpenAI-compatible stub with injected latency and errors |
| Tool scanner instantiates non-lazy beans to inspect them | A non-lazy bean that fails outside a request context is skipped, not registered | Metadata-driven registration (annotation index) or a bean-definition attribute |
| One DB, one region | Not tested across network partitions or failover | Run PostgreSQL with synchronous replication and test reaper behavior during failover |

## Design decisions and alternatives

| Decision | Why | Alternative considered |
|---|---|---|
| Framework-first modules (`weft-core` → `weft-spring-boot-starter` → `weft-spring-security-starter` → hosts `weft-demo` / `weft-expense-approval`) | Engine reusable from any Spring Boot app; security is optional; demo and consumer stay hosts, not the product; core stays web/security-free and testable | Single executable server: simpler jar, but workflows only exist as JSON and custom logic requires editing the engine; security baked into core forces an auth model on every host |
| Approval policy enforced in `ApprovalService`, not only at the URL | Roles, quorum, and SoD depend on workflow snapshot + run creator + prior votes; evaluating under the same step/run row locks is race-free and fail-closed. Security starter handles authentication + coarse endpoint gates only | URL-only role checks: cannot express per-step roles/SoD and races with concurrent votes; storing users in weft: duplicates the host's IdP |
| Approval votes as rows with `UNIQUE(step_run_id, subject)` | Idempotent retries, opposite-vote conflict, quorum counting, and audit (roles at decision time) in one place; partial quorum visible via API | Storing only a counter/JSON on the step row: loses subject-level idempotency and role-at-time audit |
| Manual retry keeps the attempt counter and raises `max_attempts` | Preserves the fencing-token monotonic invariant and attempt history; admin retry feeds the same claim/lease path with no special execution code; a fresh approval round clears votes but keeps events | Resetting `attempt` to 0: would blur attempt history and weaken fencing assumptions; a separate replay engine: unnecessary complexity |
| Optional Spring Security starter with ordered auto-configuration | `PrincipalResolver` and `SecurityFilterChain` bean ordering lets the web/security configs back off cleanly; Basic for local demo, JWT for production; apps can replace chain/resolver | Putting Security in the boot starter forces it on all consumers; ad-hoc filters per app duplicate the error envelope and endpoint policy |
| Generic customizable dashboard in the boot starter | Every host gets a management UI with zero frontend dependencies, no demo coupling, and no server-side state; customization (KPI cards/panels/theme/refresh) is per-browser `localStorage`; API-only keeps authorization in one place | Separate dashboard app: another deploy/dependency; server-saved layouts: needs tables and auth; demo-specific dashboard only: consumer apps have no UI and adding features doesn't update them |
| Ajax 401 skips the browser Basic challenge | Fetch/XHR 401 handling with `X-Requested-With: XMLHttpRequest` returns JSON instead of hanging on the browser's native auth prompt; curl/regular requests still get `WWW-Authenticate` | Always sending the challenge stalls save/retry/error flows in browsers; removing it entirely breaks standards/curl ergonomics |
| `MeterRegistry` fallback (`SimpleMeterRegistry`) | Plain Boot consumers without actuator still start; actuator/metrics hosts get the real registry | Requiring actuator in the starter: heavier dependency and fails the consumer app |
| Persist `step_attempts` separately from `step_runs` | Attempt history (including lease-expired and rejected ones) is queryable for audit and metrics without parsing events. | Derive attempts from events only. |
