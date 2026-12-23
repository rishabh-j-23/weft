# Internals — how weft works under the hood

This is the code-level companion to [ARCHITECTURE.md](ARCHITECTURE.md) (design rationale, state machines,
trade-offs) and [API.md](API.md) (public contract). It describes **how the current code executes**: startup
order, bean wiring, transaction boundaries, SQL, the tool/proxy/AOP path, data shapes, extension recipes, and a
debugging playbook.

Everything here can be verified against source and tests. Class and package names are in `code font`; method
names are given without line numbers because those move.

---

## 1. Code map

| Area | Classes (module) | Key mechanics |
|---|---|---|
| Configuration | `WeftProperties`, `WeftProperties.Worker`, `WeftProperties.Llm` (core); `WeftSecurityProperties` (security) | Java records, nested records, `@DefaultValue`, compact constructors normalise nulls/blank values |
| Security/identity | `Principal` (core, `auth`); `PrincipalResolver` (starter, `web`); `SecurityContextPrincipalResolver`, `WeftJwtAuthenticationConverter` (security) | host-supplied identity: subject + normalised roles; no user store in weft |
| JSON | `JsonCodec` (core) | lenient `ObjectMapper` for runtime data; private strict copy for incoming workflow JSON; typed `convert`; `normalize` |
| Expressions | `Expressions` (core) | `SpelExpressionParser` + one `SimpleEvaluationContext(MapAccessor)`; template rendering and validation |
| Workflow model | `WorkflowDefinition`, `StepDefinition`, `StepType`, `LlmConfig`, `HttpConfig`, `ApprovalConfig`, `ToolConfig`, `RetryPolicy` (core) | immutable records; serialised as the per-run snapshot; `ApprovalConfig` carries `approverRoles`, `requiredApprovals`, `separationOfDuties` |
| DSL | `Workflow`, `Workflow.Builder`, `StepBuilder` (core, `workflow.dsl`) | fluent builder that produces `WorkflowDefinition`; one action per step, no validation of keys/bounds (left to `WorkflowValidator`) |
| Tool SPI | `StepContext`, `StepHandler`, `ToolRegistry`, `ToolExecutor`, `ToolException` (core, `tool`) | typed context, handler lookup, JSON normalisation, retryability-carrying exception |
| Validation / registry | `WorkflowValidator`, `WorkflowStore`, `WorkflowService` (core, `workflow`) | parse-at-registration checks (incl. approval-policy roles/quorum); upsert SQL; `registerIfChanged` vs `register` |
| Executors | `LlmExecutor`, `LlmProvider`, `MockLlmProvider`, `OpenAiCompatibleLlmProvider`, `LlmPricing`, `HttpExecutor`, `HttpStepException`, `LlmException` (core, `executor`) | provider-agnostic LLM call; JDK `HttpClient` for declarative HTTP; all failures carry `retryable` |
| Engine | `WorkerLoop`, `StepLifecycleService`, `Advancer`, `WeftMetrics`, `StepResult` (core, `engine`) | polling worker, fenced transitions, guard evaluation, metrics (zero-event counters pre-registered; `ObjectProvider<MeterRegistry>` fallback) |
| Persistence | `RunStore`, `StepStore`, `AttemptStore`, `EventStore`, `ApprovalDecisionStore`, `RunViewFactory`, `RunViews`, rows/types (core, `run`) | explicit SQL via `JdbcClient`; row mappers; view assembly incl. `createdBy`, `approvalDecisions[]`; manual-retry requeue SQL |
| Services | `RunService`, `ApprovalService` (core, `run`) | run submission with idempotency and `created_by`; admin retry of a failed step; role/quorum/SoD approval decisions |
| Error type | `ApiException` (core, `api`) | `int status`, `String code`, factories incl. `forbidden`; no `spring-web` |
| Auto-config | `WeftAutoConfiguration`, `WeftWebAutoConfiguration`, `WeftAopAutoConfiguration`, `AgentToolScanner`, `WorkflowRegistrar` (starter, `autoconfigure`); `WeftSecurityAutoConfiguration` (security) | conditional bean definitions, tool discovery, workflow publishing, stateless security chain + resolver |
| Tool annotation / AOP | `AgentTool` (starter, `tool`), `AgentToolAspect` (starter, `aop`) | runtime method annotation; `@Around("@annotation(tool)")` metrics + logs, registry fallback |
| Web | `RunController`, `WorkflowController`, `StatsController`, `StatsExtension`, `ApiExceptionHandler`, `RequestIdFilter`, `ApiKeyInterceptor`, `WeftWebConfig`, `PrincipalResolver` (starter, `web`) | REST endpoints, error envelope, correlation id, optional legacy API key, principal SPI, `/weft` redirects |
| Dashboard | `META-INF/resources/weft/index.html`, `weft-dashboard.css`, `weft-dashboard.js` (starter resources) | generic customizable operations dashboard served at `/weft/`; calls only the public JSON API; no server code |
| Demo | `WeftDemoApplication`, `DemoSecurityConfiguration`, `WorkflowConfiguration`, `DemoController`, `DemoData`, `DemoOrder`, `DemoRefundStore`, `IncidentController`, `DemoIncidentData`, `DemoIncidentStore`, `tool`.* records and `CrmTools`/`RefundTools`/`AgentTools`/`IncidentTools` (demo) | Java workflows (`incident-response`, `refund-triage`, `support-agent`, `crash-probe`), `@AgentTool` tools over `RestClient`, stand-in CRM/refunds/incident systems + idempotency ledgers, in-memory demo users, sign-in dashboard |

Build layout: parent `pom.xml` (packaging `pom`) → `weft-core` → `weft-spring-boot-starter` →
`weft-spring-security-starter` (optional); `weft-demo` depends on both starters. `weft-core` has
`spring-boot-starter-jdbc`, Jackson, Micrometer core, `jakarta.validation-api` and no web/AOP/security.
The boot starter adds web, AOP, validation, Flyway + PostgreSQL and the `AutoConfiguration.imports` file; the
security starter adds Spring Security + OAuth2 resource server and its own `AutoConfiguration.imports`. The demo
adds actuator + Prometheus registry and is the only module using `spring-boot-maven-plugin` (`repackage`). The
separate `weft-expense-approval` consumer depends on the published starter jars (no weft source). Surefire
includes `**/*Test.java` and `**/*IT.java` in all modules via the parent.

---

## 2. Startup timeline

`SpringApplication.run(WeftDemoApplication.class, args)`:

1. **Component scan.** `@SpringBootApplication` lives in `dev.weft.demo`, so scanning covers only the demo
   package (`DemoController`, tools, `WorkflowConfiguration`, …). It does **not** scan `dev.weft.engine`,
   `dev.weft.web`, etc.
2. **Auto-configuration candidates.** Spring Boot reads `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`
   from the starter jars and loads `WeftAutoConfiguration`, `WeftSecurityAutoConfiguration` (from the security
   starter), `WeftWebAutoConfiguration`, `WeftAopAutoConfiguration` after user configuration. Conditions are
   evaluated (table in [§3](#3-auto-configuration-graph)) and the surviving `@Bean` methods become bean
   definitions named after the methods (`weftRunService`, `stepExecutor`, …). `WeftSecurityAutoConfiguration` is
   ordered `after = WeftAutoConfiguration` and `before = {WeftWebAutoConfiguration, SecurityAutoConfiguration}`,
   so its `PrincipalResolver` and `SecurityFilterChain` win over the web config's null-resolver default and
   Boot's generated-password chain.
3. **Scheduling infrastructure.** `@EnableScheduling` on `WeftAutoConfiguration` imports
   `ScheduledAnnotationBeanPostProcessor`. Because `WeftAutoConfiguration` declares
   `@AutoConfiguration(before = TaskSchedulingAutoConfiguration.class)`, its `taskScheduler` bean
   (`ThreadPoolTaskScheduler`, pool size 2, prefix `weft-sched-`) exists before Boot's task-scheduling
   auto-configuration, which then backs off. If the app defines its own `TaskScheduler`, the auto-configured one
   backs off instead.
4. **Singleton instantiation.** All non-lazy singletons are created. During post-processing:
   - `Advancer` is wrapped in a CGLIB proxy because of `@Transactional(propagation = MANDATORY)` on
     `startNextStep`.
   - Any bean with `@AgentTool` methods is wrapped by `AnnotationAwareAspectJAutoProxyCreator` because
     `AgentToolAspect` matches it (CGLIB by default; JDK dynamic proxy if the bean implements an interface and
     proxy-target-class is disabled).
   - `WorkerLoop` runs `@PostConstruct announce()` and logs
     `Worker worker-xxxxxxxx online (enabled=true, concurrency=16, lease=10000 ms)`.
5. **After all singletons: tool discovery.** Spring calls `SmartInitializingSingleton.afterSingletonsInstantiated()`
   on `AgentToolScanner`. It scans beans, validates annotated methods, and populates `ToolRegistry`
   (see [§6](#6-tool-steps-internals)). At this point AOP proxies already exist, which is why the scanner runs
   here rather than in a `BeanPostProcessor`.
6. **Context refresh → scheduling starts.** Scheduled tasks are registered during `finishRefresh`. The
   `WorkerLoop` poll/heartbeat/reap methods can begin ticking as soon as their initial delays elapse (default 100 ms
   for `poll`, 2000 ms for the others). A poll that runs before workflows are published simply finds no claimable
   steps.
7. **`ApplicationRunner`s.** `WorkflowRegistrar.run` publishes every `Workflow` bean through
   `WorkflowService.registerIfChanged`. Because tools were registered in step 5, `WorkflowValidator` can reject a
   workflow that names an unknown tool here — before the application is reported as ready. Each successful
   workflow logs `Workflow '<name>' ready: version=N, steps=M`.
8. **Ready.** Tomcat accepts requests; `/actuator/health` reports `UP`.

Why this order matters:

- **Validator vs registry:** `WorkflowValidator` is constructed in step 4 with the same `ToolRegistry` instance
  that the scanner fills in step 5. Construction order does not matter because the registry is mutable and empty
  at construction; only `validate` calls read it, and those happen in step 7.
- **Scanner vs proxies:** scanning in `afterSingletonsInstantiated` guarantees the bean reference used inside
  each handler is the fully wrapped proxy. A `BeanPostProcessor` running before the auto-proxy creator would have
  captured the raw target and bypassed the aspect.
- **Runners vs `@Scheduled`:** runners run after refresh, so scheduled polling is already live when workflows are
  registered; harmless, but it is why tests that care about exact ordering disable the worker
  (`weft.worker.enabled=false`).

---

## 3. Auto-configuration graph

### Conditions and order

| Class | Order / conditions | Beans (method names) |
|---|---|---|
| `WeftAutoConfiguration` | `before = TaskSchedulingAutoConfiguration`; `@ConditionalOnClass({JdbcClient, PlatformTransactionManager, MeterRegistry})`; `weft.enabled=true` (missing = true) | `Clock` (`weftClock`); `stepExecutor` (`ExecutorService`, virtual threads, `destroyMethod="close"`); `HttpClient`; `taskScheduler`; `JsonCodec`; `Expressions`; `ToolRegistry`; `ToolExecutor`; `AgentToolScanner`; `AgentProfileStore`; `AgentProfileService`; `WorkflowStore`; `WorkflowValidator`; `WorkflowService` (receives `AgentProfileStore` to resolve `agent.profile`); `WorkflowRegistrar`; `RunStore`; `StepStore`; `AttemptStore`; `EventStore`; `ApprovalDecisionStore`; `RunViewFactory`; `WeftMetrics`; `Advancer`; `StepLifecycleService`; `RunService`; `ApprovalService`; `LlmPricing`; `MockLlmProvider` or `OpenAiCompatibleLlmProvider`; `LlmExecutor`; `HttpExecutor`; `WorkerLoop` |
| `WeftSecurityAutoConfiguration` (security module) | `after = WeftAutoConfiguration`, `before = {WeftWebAutoConfiguration, SecurityAutoConfiguration}`; servlet web app; `SecurityFilterChain` + `HttpSecurity` on classpath; `RunService` bean present; `weft.security.enabled=true` (missing = true) | `SecurityContextPrincipalResolver` (a `PrincipalResolver`); `SecurityFilterChain` (stateless, CSRF disabled, JSON 401/403, endpoint role gates, `httpBasic` or `oauth2ResourceServer().jwt(...)` depending on `mode`); backs off if the app defines its own chain or `PrincipalResolver` |
| `WeftWebAutoConfiguration` | `after = WeftAutoConfiguration`; servlet web application; `DispatcherServlet` + `JdbcClient` on classpath; `RunService` bean present; `weft.http.enabled=true` (missing = true) | `PrincipalResolver` default (returns null — unsecured mode); `RunController`; `WorkflowController`; `StatsController`; `ApiExceptionHandler`; `RequestIdFilter`; `WeftWebConfig` |
| `WeftAopAutoConfiguration` | `after = WeftAutoConfiguration`; `Aspect`, `EnableAspectJAutoProxy`, `MeterRegistry` on classpath; `ToolRegistry` bean present; `weft.aop.enabled=true` (missing = true) | `@EnableAspectJAutoProxy(proxyTargetClass = true)`; `AgentToolAspect` (registry fallback) |

`WeftAutoConfiguration` also carries `@EnableConfigurationProperties(WeftProperties.class)` and
`@EnableScheduling`. There is no `spring.factories` entry and no component scan of `dev.weft`.

### Dependency chain inside `WeftAutoConfiguration`

```
jdbc (DataSource/JdbcClient), TransactionTemplate, ObjectProvider<MeterRegistry>, ObjectMapper (optional)
        │
        ├─ Stores: WorkflowStore(jdbc,json) RunStore(jdbc,json) StepStore(jdbc,json) EventStore(jdbc,json)
        │          AttemptStore(jdbc) ApprovalDecisionStore(jdbc)
        ├─ JsonCodec(ObjectProvider<ObjectMapper>) ─ Expressions(json)
        ├─ ToolRegistry ─ ToolExecutor(tools,json) ─ AgentToolScanner(tools)
        ├─ WorkflowValidator(expressions, tools) ─ WorkflowService(store, validator, json, agentProfiles)
        │        └─ WorkflowRegistrar(workflowService, ObjectProvider<Workflow>)
        ├─ WeftMetrics(registryProvider, stepStore) ─ Advancer(runs, steps, events, expressions, metrics)
        │        └─ StepLifecycleService(runs, steps, attempts, events, advancer, metrics, tx, props, clock)
        ├─ RunViewFactory(clock, json)
        ├─ LlmPricing(props) ─ Mock/OpenAi provider ─ LlmExecutor(provider, expressions, json, props)
        ├─ HttpExecutor(httpClient, expressions, json)
        ├─ RunService(runs, workflowStore, advancer, viewFactory, metrics, tx, props) ── createdBy is a parameter
        ├─ ApprovalService(runs, steps, attempts, events, decisions, advancer, viewFactory, metrics, tx, json, clock)
        └─ WorkerLoop(props, lifecycle, runs, steps, llm, http, toolExecutor, expressions, json, stepExecutor)
```

Not shown: `TransactionTemplate` comes from Spring Boot's `TransactionAutoConfiguration` (or the application);
`WeftAutoConfiguration` does not define it. `WeftMetrics` and `AgentToolAspect` take
`ObjectProvider<MeterRegistry>` and fall back to an in-process `SimpleMeterRegistry` when no registry bean exists,
so a plain Boot app without actuator/metrics still starts. When actuator is present (demo, Grafana stack),
`WeftMetrics` uses Boot's registry and the exported metrics appear on `/actuator/prometheus`.

### Details worth knowing

- **`JsonCodec` mapper choice.** It takes `ObjectProvider<ObjectMapper>` and uses Boot's mapper when present,
  otherwise `new ObjectMapper().findAndRegisterModules()`. The strict mapper is a `.copy()` with
  `FAIL_ON_UNKNOWN_PROPERTIES` — the runtime mapper stays lenient.
- **`stepExecutor` naming.** The bean is named `stepExecutor` and matched back off by
  `@ConditionalOnMissingBean(name = "stepExecutor")` rather than by type, so an application can define other
  `ExecutorService` beans without replacing the worker executor. `WorkerLoop` gets it via
  `@Qualifier("stepExecutor")` in the bean method parameter.
- **LLM provider matrix.** The two provider bean methods are in one configuration class, declared in this order:

  | `weft.llm.provider` | no user `LlmProvider` | user defines `LlmProvider` bean |
  |---|---|---|
  | `mock` or absent | `MockLlmProvider` | user bean (both built-ins back off) |
  | `openai` | `OpenAiCompatibleLlmProvider` | user bean |
  | anything else | no provider bean → `LlmExecutor` fails to instantiate (clear startup error) | user bean |

  The built-ins back off with `@ConditionalOnMissingBean(LlmProvider.class)`. They do not shadow each other
  because their `@ConditionalOnProperty` conditions are mutually exclusive: with `provider=openai` the mock
  method fails its property condition before its missing-bean check, so it is never registered.
- **`weft.worker.enabled` is a runtime flag, not a bean condition.** `WorkerLoop` is always registered; `poll()`,
  `heartbeat()`, and `reap()` return immediately when `properties.worker().enabled()` is false. This keeps
  `WorkerLoop` injectable in tests (for `workerId()`) and lets an instance switch roles only by configuration.
- **`weft.enabled=false` is a bean condition.** `WeftAutoConfiguration` registers nothing; the web and AOP
  configurations then back off because `@ConditionalOnBean(RunService.class)` / `@ConditionalOnBean(ToolRegistry.class)`
  cannot match. User-supplied weft beans (for example a manually constructed `ToolRegistry` or `RunService`) are
  untouched.
- **`weft.*` property namespace overlap.** `WeftProperties` has only `apiKey`, `baseUrl`, `worker`, and `llm`.
  `weft.enabled`, `weft.http.enabled`, and `weft.aop.enabled` are read only by `@ConditionalOnProperty`; the
  binder ignores them because record binding ignores unknown fields by default.
- **Normalisation lives in the record.** `WeftProperties` compact constructors trim strings, replace blank ones
  with defaults, clamp concurrency to ≥ 1, non-positive intervals to defaults, and negative prices to 0. Direct
  construction (`new WeftProperties(null, null, null, null)`) produces the same defaults as binding.
- **Scheduling placeholders bypass normalisation.** `@Scheduled(fixedDelayString = "${weft.worker.poll-interval-ms:100}", …)`
  reads the environment directly. A zero or negative value there is rejected by Spring's scheduler at startup even
  though the record would clamp it — configure positive values.
- **`@EnableScheduling` belongs to the auto-configuration.** If an application excludes it via
  `weft.enabled=false`, weft does not enable scheduling; the application can enable it for its own tasks.
- **`StatsController` extensions.** Its bean method takes `ObjectProvider<StatsExtension>` and passes
  `orderedStream().toList()`, so `@Order`/`Ordered` on extension beans controls the field order in the JSON.
- **`WorkflowRegistrar` user override.** It is a normal bean method, so an application can replace workflow
  publishing entirely by defining its own `WorkflowRegistrar`.
- **Security bean ordering.** `WeftSecurityAutoConfiguration` is processed before `WeftWebAutoConfiguration`, so
  its `SecurityContextPrincipalResolver` satisfies the web config's `@ConditionalOnMissingBean(PrincipalResolver.class)`
  and the default null resolver backs off. It is also before Boot's `SecurityAutoConfiguration`, so its
  `SecurityFilterChain` replaces the default generated-password chain (the demo's `DemoSecurityConfiguration`
  supplies the in-memory `UserDetailsService` + BCrypt encoder). A user-defined chain or `PrincipalResolver`
  makes the corresponding auto-configured bean back off.
- **Legacy API-key mode with the security starter present.** Because the demo depends on the security starter,
  Boot's security auto-configuration is active. To use the starter-only API key instead, set
  `weft.security.enabled=false` *and* exclude Boot's security auto-configurations (the demo's
  `ApiKeySecurityIT` excludes `SecurityAutoConfiguration` and the actuator management-security auto-config).

---

## 4. Workflow definition, validation, and registration

### Records and JSON

`WorkflowDefinition(name, description, steps)` and
`StepDefinition(key, name, type, when, retry, llm, http, approval, tool)` are plain records serialised by Jackson.
`StepDefinition` also has an eight-argument constructor (omitting `tool`) for declarative-only definitions in
tests and code. `StepType` maps wire values `llm`, `http`, `approval`, `tool`.

Two deserialisation modes:

- **Stored data** (`JsonCodec.readDefinition`): lenient mapper, used for `workflows.definition` and
  `runs.definition`. Unknown/extra or missing fields do not fail, so an old snapshot stays readable if the model
  later grows.
- **Incoming JSON API definitions** (`JsonCodec.readDefinitionStrict`): strict copy with
  `FAIL_ON_UNKNOWN_PROPERTIES`, so a typo such as `"htp"` fails at registration. Error messages are cut at the
  first newline to keep API errors readable.

### Validation order (`WorkflowValidator.validate`)

1. Definition non-null; `name` matches `[a-z0-9][a-z0-9-]{1,63}`; `description` ≤ 500 chars; 1–50 steps.
2. For each step: key non-null and matching `[a-zA-Z][a-zA-Z0-9_]{0,39}`; duplicate keys rejected; `type`
   non-null; `when` parsed by SpEL; retry bounds (attempts 1–10, initial 0–60000, factor 1.0–10.0, maxDelay
   0–300000) applied to `effectiveRetry()`.
3. `validateLayout`: config blocks for another type are rejected (`llm` only on `LLM`, `http` only on `HTTP`,
   `approval` only on `APPROVAL`, `tool` only on `TOOL`).
4. Type-specific checks:
   - `LLM`: `llm` non-null; prompt non-blank; temperature 0–2; maxTokens 1–16384; `system` and `prompt` templates
     validated.
   - `HTTP`: `http` non-null; URL non-blank and starts with `http://`, `https://`, or `{{`; host present when
     the scheme is static (placeholders are replaced with `placeholder` before `URI.create`); method in
     `GET/POST/PUT/PATCH/DELETE` (`methodOrDefault` defaults GET); timeout 1–30; header names `[A-Za-z0-9-]{1,64}`;
     URL, header values, and body templates validated.
   - `APPROVAL`: `approval` is optional; timeout is `approval.timeoutOrDefault()` (3600 when absent); timeout
     1–2,592,000; `description` template validated when present.
   - `TOOL`: `tool` non-null; `effectiveToolName()` (tool name or step key when blank) matches
     `[A-Za-z][A-Za-z0-9_.-]{0,63}`; if the validator has a registry, the name must already exist there. The
     failure message lists the registered tools, e.g.
     `step 'call' references unknown tool 'ghost_handler' (registered tools: issue_refund, lookup_order)`.
5. Every failure throws `ApiException.badRequest("INVALID_WORKFLOW", message)` (`ApiException` is unchecked).

`WorkflowValidator(Expressions)` leaves the registry `null` and checks only shape (useful for pure model tests);
the auto-configured validator always receives the live `ToolRegistry`.

### Publishing

| Caller | Method | Stored effect |
|---|---|---|
| `WorkflowRegistrar` (startup, Java `Workflow` beans) | `registerIfChanged` | validate → `findByName` → if existing definition `.equals(new)` keep row; otherwise `upsert` (version + 1) |
| `POST /api/workflows` (`WorkflowController` → `registerFromJson`) | `register` | validate → `upsert` always; version + 1 on conflict |
| Tests / ad-hoc code | `register` / `registerIfAbsent` | always upsert / insert only when absent |

`WorkflowStore.upsert` is one statement:

```sql
INSERT INTO workflows (id, name, description, definition, version)
VALUES (?, ?, ?, ?::jsonb, 1)
ON CONFLICT (name) DO UPDATE
   SET description = EXCLUDED.description,
       definition  = EXCLUDED.definition,
       version     = workflows.version + 1,
       updated_at  = now()
RETURNING *;
```

`WorkflowRegistrar` iterates `ObjectProvider<Workflow>.orderedStream()`, tracking names in a `HashSet`; two beans
with the same workflow name fail startup with `Multiple Workflow beans declare the name '<name>'`. Definition
equality is structural record equality, so a Java workflow restart without code changes does not bump the version.

### DSL construction rules

`Workflow.named(name).step(key, consumer)` creates a fresh `StepBuilder`, lets the consumer configure it, and
stores `builder.build()`. `StepBuilder` has a single mutable `type` field set by the first action method; a
second action of a different type throws `IllegalStateException("Step '…' is already configured as a … step; cannot configure it as …")`.
Calling `build()` with no action throws `IllegalStateException("Step '…' needs one of llm(...), http(...), approval(...), or tool(...)")`.
The DSL does not validate keys, templates, or bounds — `WorkflowValidator` does that at registration, so DSL and
JSON definitions go through identical checks.

---

## 5. Durable state and data shapes

### JSON written by the engine

| Column | Shape | Written by |
|---|---|---|
| `runs.input` | arbitrary JSON object submitted by caller | `RunStore.insert` |
| `runs.created_by` | text subject of the authenticated submitter (`Principal.subject()`), null in unsecured mode | `RunStore.insert` via `RunService.create` |
| `runs.context` | `{"input": {...}, "steps": {"<key>": {"output": <json>}}}` | `RunService` (initial `{"input":…,"steps":{}}`), `StepLifecycleService.complete`, `ApprovalService.decide` (via `withStepOutput`), `Advancer` on queueing/success |
| `runs.definition` | serialised `WorkflowDefinition` (the snapshot, incl. `ApprovalConfig` policy fields) | `RunStore.insert` from `workflows.definition` |
| `step_runs.output` | JSON value returned by the step (tool: JSON-normalised return value; LLM: object or string; HTTP: parsed JSON/scalar map; approval: `{approved, decidedBy, [comment], decidedAt, requiredApprovals, approvers}`) | `markSucceeded`, `approve`, `reject` |
| `approval_decisions` | one row per `(step_run_id, subject)`: `roles` (comma-joined normalised roles at decision time), `decision` (`approve`/`reject`), `comment`, `decided_at` | `ApprovalDecisionStore.insertIfAbsent` from `ApprovalService.decide` |
| `run_events.payload` | type-specific object, never null (empty `{}` for `run.succeeded`) | `EventStore.append` |

`ApprovalDecisionStore` exposes `insertIfAbsent(stepRunId, subject, roles, decision, comment)`, `listByStepIds(...)`,
`countApprovals(stepRunId)` and `findByStepAndSubject(...)`; the `UNIQUE (step_run_id, subject)` constraint plus
row locks make duplicate votes idempotent and opposite votes a conflict.

`withStepOutput` in `StepLifecycleService` is the only code that writes `steps.<key>.output`. It copies the
context map, extracts the existing `steps` map, inserts `{ "output": output }` under the step key, and returns
the new map. `runs.context` is updated on success (`Advancer.startNextStep` → `runs.markRunning` or
`markSucceeded`) or at creation. When an approval is approved, `ApprovalService` applies the same helper before
calling `Advancer`, and `Advancer`'s `markRunning`/`markSucceeded` persists the updated context.

### Event catalog and payload keys

| Event | Appended when | Payload keys |
|---|---|---|
| `run.created` | run row inserted | `workflow`, `version` |
| `step.queued` | a step becomes `QUEUED` | `step`, `index`, `type` |
| `step.skipped` | `when` evaluated false | `step`, `index`, `type`, `reason` (`"condition evaluated to false"`) |
| `step.succeeded` | result committed | `step`, `index`, `attempt`, `durationMs` |
| `step.attempt_failed` | attempt failed (before deciding retry) | `step`, `index`, `attempt`, `durationMs`, `error`, `willRetry` |
| `step.retry_scheduled` | backoff scheduled or lease requeued | `step`, `attempt`, `nextAttempt`, `delayMs`, `reason` (`"error"` or `"lease_expired"`), plus `error` for `"error"` |
| `step.lease_expired` | reaper detects expired lease | `step`, `attempt`, `worker` |
| `step.failed` | terminal step failure | `step`, `attempt`, `error` |
| `approval.requested` | approval step parked | `step`, `index`, `prompt`, `timeoutSeconds`, `requiredApprovals` |
| `approval.vote_recorded` | an approval vote was recorded but the quorum is not yet reached | `step`, `index`, `approvedBy`, `comment`, `approvals`, `requiredApprovals`, `waitedMs` |
| `approval.approved` | final approving decision (quorum reached) | `step`, `approvedBy`, `comment`, `approvals` (list of subjects), `requiredApprovals`, `waitedMs` |
| `approval.rejected` | any eligible rejection (veto) | `step`, `approvedBy`, `comment`, `approvals` (prior), `requiredApprovals`, `waitedMs` |
| `approval.expired` | approval deadline passed | `step`, `attempt`, `waitedMs` |
| `step.retry_requested` | an admin re-queued the failed step of a `FAILED` run | `step`, `index`, `attempt`, `maxAttempts`, `previousError`, `requestedBy` |
| `run.succeeded` | no active step remains | `{}` |
| `run.failed` | terminal failure (step, condition, timeout) | `step`, `error` |

`EventStore.append` assigns `seq` inside the insert:

```sql
INSERT INTO run_events (run_id, seq, type, payload)
SELECT ?, COALESCE(MAX(seq), 0) + 1, ?, ?::jsonb
  FROM run_events
 WHERE run_id = ?
```

Callers hold the run row lock (`SELECT … FROM runs … FOR UPDATE`) or have just inserted the run in the same
transaction, so concurrent appends to one run are serialised and `UNIQUE (run_id, seq)` cannot be violated by
normal engine traffic.

### Attempt rows

`step_attempts` has one row per `(step_run_id, attempt)`:

| Transition | SQL helper | Effect |
|---|---|---|
| claim | `AttemptStore.insertRunning(stepId, attempt)` | inserts status `RUNNING` |
| park approval | `AttemptStore.markWaiting(stepId, attempt)` | `RUNNING` → `WAITING` |
| worker commits/fails | `finishOpen(stepId, attempt, SUCCEEDED|FAILED, error)` | first matching attempt with `finished_at IS NULL` gets status/error/finished_at |
| lease reaper | `finishOpen(..., LEASE_EXPIRED, "Worker lease expired")` | closes the abandoned attempt |
| approval decision | `finishOpen(..., APPROVED|REJECTED, error)` | closes the `WAITING` attempt |
| approval timeout | `finishOpen(..., EXPIRED, error)` | closes the `WAITING` attempt |

`RunViewFactory` groups attempts by `step_run_id` and computes each attempt's duration using the injected `Clock`
when `finished_at` is null. `RunService` returns step views in `step_index` order; attempts were queried ordered by
`step_index, attempt`.

### Database clock vs JVM clock

- **Postgres `now()`** decides every scheduling/deadline fact: `scheduled_at`, `lease_expires_at`,
  `approval_expires_at`, `created_at`, `started_at`, `finished_at`, `decided_at`, `updated_at`, and event
  `created_at`. A worker's local clock cannot make a step due early or extend its own lease.
- **Injected `Clock`** (`Clock.systemUTC()` by default, overridable by a bean) is used only for *computed
  durations* and rendered timestamps: `StepLifecycleService` computes lease/approval wait durations for `FAILED`
  attempts and timeout messages; `ApprovalService` computes `waitedMs` and writes `output.decidedAt` (ISO-8601
  string from `clock.instant()`); `RunViewFactory` computes live `durationMs` values. Tests can freeze or shift
  this clock without touching the database clock.

---

## 6. Tool steps internals

### End-to-end call path

```
WorkerLoop.runClaimed(step)                      [virtual thread, MDC runId/stepId]
  │  definition.type() == TOOL
  ▼
WorkerLoop.executeTool(step, definition, run, startedNanos)
  │  new StepContext(json, run.id, workflowName, workflowVersion, stepKey, attempt,
  │                  run.input, committedOutputs(run.context), baseUrl)
  ▼
ToolExecutor.execute(definition, context)
  │  toolName = definition.effectiveToolName()
  ├─ ToolRegistry.find(toolName) ── absent ─▶ ToolException("No tool handler registered for '…'", retryable=false)
  ├─ handler.execute(context)
  │     └─ (handler from AgentToolScanner)
  │           Method.invoke(proxyBean, context)      [proxy subclass or JDK proxy]
  │             └─ AgentToolAspect.around(pjp, tool)  [@Around("@annotation(tool)")]
  │                   ├─ pjp.proceed() ─▶ real @AgentTool method
  │                   └─ finally: Timer + Counter + log line
  ├─ catch ToolException        → rethrow unchanged (retryability preserved)
  ├─ catch InterruptedException → Thread.currentThread().interrupt(); retryable ToolException
  ├─ catch Exception            → permanent ToolException("Tool '<name>' failed: <root cause>")
  └─ JsonCodec.normalize(result) → StepResult.of(output, durationMs)
  ▼
lifecycle.complete(step, workerId, result)    OR on ToolException: lifecycle.fail(..., retryable, durationMs, jitter)
```

`StepResult` for a tool has `llmModel`, token counts, and cost null; `step_runs.llm_*` columns stay null.

### `StepContext`

Built fresh per attempt. It copies `input` and the derived `outputs` map into unmodifiable `LinkedHashMap`s, so a
tool cannot mutate run state. `outputs` is built by `WorkerLoop.committedOutputs(run.context())`, which walks
`context.steps` and keeps `entry.output` for each step key. Only steps whose output has been committed (successful
tool/LLM/HTTP or approved approval) are visible.

- `input(Class<T>)` calls `JsonCodec.convert(inputMap, type)` — Jackson `convertValue`; records, POJOs, maps, and
  scalars work. Fields absent from the input are left at Jackson's normal defaults for the target type (null for
  reference types).
- `input(field, Class<T>)` returns null for absent or null fields; otherwise converts.
- `output(stepKey, Class<T>)` throws `IllegalArgumentException("No committed output for step '…' in run …")` if the
  key is not in the snapshot, then converts.
- `idempotencyKey()` is `runId + ":" + stepKey`; the step key is the workflow step key, not the tool name.

Conversion failures (`JsonCodec.convert`) wrap the Jackson exception in an `IllegalArgumentException` with the
target type and root cause. Inside a tool this surfaces as a tool exception; by default unexpected exceptions are
permanent (see below), so a schema mismatch is not retried forever.

### `JsonCodec.normalize`

| Input | Stored output |
|---|---|
| `null` / void method return | `{}` (`Map.of()`) |
| `String`, any `Number`, `Boolean` | passed through |
| record / POJO / `Map` / `List` / arrays | `mapper.convertValue(value, Object.class)` → maps, lists, boxed scalars; `BigDecimal` stays `BigDecimal`, `Instant` uses the mapper's date handling (ISO strings with Boot's mapper) |
| non-serialisable object | `IllegalArgumentException`, wrapped by `ToolExecutor` as permanent `ToolException("Tool '…' returned a non-serialisable value: …")` |

The output is later serialised with `json.write` into `step_runs.output` JSONB and merged into `run.context`.
Reads back through `JsonCodec.readAny` produce maps/lists/strings/numbers.

### `ToolException` taxonomy

| Source | Retryable? | Message seen in `step_runs.error` |
|---|---|---|
| handler throws `ToolException(msg, retryable)` | as supplied | `msg` unchanged |
| handler throws any other `Exception` | false | `Tool 'x' failed: <root-cause message>` |
| handler throws `Error` | not caught by `ToolExecutor`; propagates to `WorkerLoop.runClaimed`'s outer `catch (Throwable)` → non-retryable step failure | `Unexpected worker error: …` |
| `InterruptedException` | true (interrupt flag restored) | `Tool 'x' was interrupted` |
| unknown tool name at execution | false | `No tool handler registered for 'x'` |
| `JsonCodec.normalize` failure | false | `Tool 'x' returned a non-serialisable value: …` |

### `AgentToolScanner` discovery algorithm

`afterSingletonsInstantiated()`:

1. Iterate `beanFactory.getBeanDefinitionNames()`; skip abstract or lazy bean definitions.
2. For each remaining bean, `beanFactory.getBean(name)` inside a `try/catch (RuntimeException)`. Beans that cannot
   be resolved (for example request-scoped proxies outside a request) are skipped. Non-lazy singletons already
   exist, so this does not create extra instances in a normal Boot app.
3. `AopUtils.getTargetClass(bean)` gives the user class behind a CGLIB or JDK proxy. Annotations live on the
   target class, not on CGLIB override methods (those do not copy annotations).
4. Walk the target class and its superclasses (subclass first). For each declared, non-bridge, non-synthetic
   method with `@AgentTool` (merged annotation lookup), skip if a method with the same name and parameter types
   was already collected from a subclass. This suppresses overridden declarations.
5. Validate the method: `public`, non-static, non-final (so Spring AOP can intercept it), exactly one parameter of
   type `StepContext`. Violations throw `IllegalStateException` during context refresh, failing startup with the
   tool name and method signature in the message.
6. Tool name = `@AgentTool(name)` trimmed, or the Java method name when blank. `ToolRegistry.register` uses
   `ConcurrentHashMap.putIfAbsent` and throws `IllegalStateException("Tool 'x' is already registered")` on a
   duplicate; blank names are rejected with `IllegalArgumentException`.
7. Handler creation: `AopUtils.selectInvocableMethod(targetMethod, bean.getClass())` resolves the method that must
   be invoked on the bean instance — the proxy override for CGLIB, the interface method for JDK proxies. The
   handler is a lambda that calls `Method.invoke(bean, context)` on that invocable method, unwrapping
   `InvocationTargetException` (`Error` rethrown, `Exception` rethrown as-is, anything else wrapped).

Because the handler invokes the method on the **proxy instance**, the call enters the proxy's interceptor chain and
`AgentToolAspect` runs. Calling an annotated method from another method on the same bean (self-invocation) still
bypasses the proxy — that is standard Spring AOP behaviour and the reason the registry must be the caller.

The scanner logs each registration:

```
Registered @AgentTool 'lookup_order' -> CrmTools#lookupOrder
Registered 2 @AgentTool handler(s): [issue_refund, lookup_order]
```

### `AgentToolAspect`

- AspectJ annotation-style `@Around("@annotation(tool)")` with the annotation bound as a parameter. It matches
  methods carrying `@AgentTool`; the tool name falls back to `pjp.getSignature().getName()` if `name` is blank.
- Timer `weft.tool.duration`, built with `publishPercentileHistogram()`, records `System.nanoTime()` elapsed
  nanoseconds; tags are `tool` and `outcome` (`success` or `error`).
- Counter `weft.tool.invocations` is incremented with the same tags.
- The `finally` block records metrics after either return or throw; the original result/exception propagates
  unchanged (including `ToolException.retryable`).
- Any `RuntimeException` from Micrometer registration/recording is caught and logged at debug, so instrumentation
  cannot fail a tool.
- Log line uses MDC `runId` (set by `WorkerLoop.runClaimed` for the virtual thread): `Tool lookup_order failed in
  31 ms (run=4a08532f-…)`. The normal logback pattern also adds `run=` and `step=` from MDC.
- The aspect measures only the annotated method body, not the engine's retry backoff or tool lookup.
- Disabling: with `weft.aop.enabled=false` the auto-configuration does not register the aspect (nor its
  `@EnableAspectJAutoProxy`). Tools remain registered by the scanner and are invoked directly on the unproxied
  bean; `weft_tool_*` meters are not created.
- Advice ordering: the aspect has no `@Order`. If a tool is also `@Transactional` or has other advice, order is
  not defined by weft; add `@Order`/`Ordered` if the order matters.

### Programmatic tools

`ToolRegistry` is public API: `registry.register("name", ctx -> result)` works without annotations. A custom
`ToolRegistry` bean replaces the auto-configured one and is the instance `WorkflowValidator` checks. Useful for
generated handlers or tests; the AOP aspect only applies to annotated Spring beans, so programmatic handlers get
engine metrics (`weft_step_duration_seconds{type="tool"}`) but not `weft_tool_*`.

---

## 6.1 Durable agent loop internals

### Tables (V3__agent_steps.sql, V4__agent_profiles.sql, V5__demo_incidents.sql)

- `agent_state(step_run_id PK -> step_runs ON DELETE CASCADE, status, model, turn_count, tool_call_count,
  prompt_tokens, completion_tokens, cost_micros, pending_tool_call_id, transcript JSONB, final_output JSONB,
  stop_reason, created_at, updated_at)`.
- `agent_tool_calls(step_run_id, tool_call_id, sequence, idempotency_key UNIQUE, tool_name, arguments JSONB,
  status, result JSONB, error, approval_prompt, approval_expires_at, approved_by, decided_at, started_at,
  finished_at, duration_ms, created_at, updated_at, PK(step_run_id, tool_call_id), UNIQUE(step_run_id, sequence))`
  plus a partial index on open statuses (`NEW`, `AWAITING_APPROVAL`, `APPROVED`, `RUNNING`).
- `agent_tool_decisions(id, step_run_id, tool_call_id, subject, roles, decision, comment, decided_at,
  UNIQUE(step_run_id, tool_call_id, subject), FK(step_run_id, tool_call_id) -> agent_tool_calls ON DELETE CASCADE)`.
- `agent_profiles(name PK, description, config JSONB, version, created_at, updated_at)` - reusable `AgentConfig`
  fragments (`AgentProfileStore`). `WorkflowService.resolveProfiles` runs before validation in `register` /
  `registerIfChanged`: it loads the profile, calls `AgentConfig.merge(inline, profile)` (non-null inline fields
  win, null inherit; tools/toolApprovals/outputSchema replaced as a whole), clears `profile` and returns a new
  definition for validation/storage. `AgentProfileService.save` validates a synthetic agent step using the same
  `WorkflowValidator` (placeholder prompt when the profile omits prompt). Dashboard APIs: `GET /api/tools`,
  `GET /api/config` (ADMIN, masked), CRUD `/api/agent-profiles` (writes ADMIN).

`StepStore.insert` gives `agent` steps (like `approval` steps) `maxAttempts = max(3, effectiveRetry.attempts())`.
`StepStore.requeueAfterToolApproval` sets the step back to `QUEUED`, clears approval prompt/expiry/decision fields
and raises `max_attempts` by `max(2, effectiveRetry.attempts())` so each dynamic approval or crash re-claim does
not consume the model's error retry budget. `RunService.retryFailedStep` deletes `agent_tool_decisions`,
`agent_tool_calls` and `agent_state` for a failed `agent` step before requeueing it.

### Fenced write methods on `AgentPersistenceService`

All methods open one `TransactionTemplate` transaction, lock `step_runs` (`lockOwned`) and require
`status == RUNNING && lease_owner == workerId && attempt == claimed.attempt()` before touching agent tables.

| Method | Writes |
|---|---|
| `bootstrap` | Creates `agent_state` with system/user messages if absent and appends `agent.started`; returns existing state+calls on resume. |
| `recordAssistantTurn` | Appends the assistant message, increments turn/tool-call/usage counters, inserts each requested call row (`NEW`, unique idempotency key `<runId>:<stepKey>:<toolCallId>`, sequence = max+1) and emits `agent.tool_call.requested` + `agent.turn`. |
| `markToolRunning` | `NEW`/`APPROVED`/`RUNNING` -> `RUNNING` (sets `started_at`), refuses terminal calls. |
| `parkForToolApproval` | Locks `step_runs` then `runs`; sets call `AWAITING_APPROVAL` + prompt + expiry, `agent_state.status = WAITING_TOOL_APPROVAL` + pending call id, `step_runs` `WAITING_APPROVAL`, attempt `WAITING`, run `WAITING_APPROVAL`; emits `agent.tool_call.approval_requested`. |
| `finishToolCall` | Commits call `SUCCEEDED`/`FAILED` with result/error/duration, appends the `tool` transcript message (once), clears `pending_tool_call_id`, emits `agent.tool_call.completed`/`failed` (+ `failed_fed_back` for failures). |
| `appendToolResult` | Appends a `tool` error message for a call already marked `DENIED`/`EXPIRED`/`FAILED` outside the worker loop (approval denial or expiry), emits `denied_fed_back`/`expired_fed_back`/`failed_fed_back`. |
| `recordOutputFeedback` | Appends a corrective `user` message for invalid final JSON/output, emits `agent.output_invalid`. |
| `complete` | Marks `agent_state` `COMPLETED` with `final_output` + `stop_reason`, emits `agent.completed`; the caller then runs the normal fenced `StepLifecycleService.complete`. |
| `recordGuardrail` | Marks `agent_state` `FAILED` with the reason, emits `agent.budget_exceeded` (`*_exceeded`) or `agent.loop_stopped` (`loop_detected`) or `agent.guardrail.triggered`, plus `agent.guardrail.triggered` for the specific ones; the caller then calls `lifecycle.fail(..., retryable=false)`. |

### Loop invariants (`AgentLoopExecutor.execute`)

1. The loop reloads `(state, calls)` after every mutation, so a crash between any two calls is invisible on resume.
2. If `state.status == COMPLETED` the worker completes the step from `state.final_output` (heals a crash between
   `persistence.complete` and `lifecycle.complete`); `FAILED` calls `lifecycle.fail` with `stop_reason`.
3. Calls are processed in `sequence` order. A call that already has a `tool` message with its `toolCallId` in the
   transcript is skipped. `DENIED`/`EXPIRED`/`FAILED` without a tool message are fed back via `appendToolResult`;
   `AWAITING_APPROVAL` re-parks (safety); `NEW`, `APPROVED` and `RUNNING` go through `executeToolCall`.
4. `executeToolCall`: allowlist lookup -> `JsonSchemaValidator.errors(tool.inputSchema, arguments)` -> if the call
   is `NEW` and the tool has an approval policy, park (do not execute) -> `markToolRunning` -> `ToolExecutor`
   with a `StepContext` carrying `toolCallId`/`toolName` (so `idempotencyKey()` = `<runId>:<stepKey>:<toolCallId>`)
   -> `finishToolCall`. Unknown tools, schema violations and `ToolException`/runtime tool failures are marked
   `FAILED` and returned to the model as tool messages, never as step failures.
5. Before a model call: `turn_count >= maxTurns`, `tokens >= maxTotalTokens`, `cost_micros >= maxCostMicros`
   trigger guardrails. After `recordAssistantTurn`: `tool_call_count > maxToolCalls`, `tokens > maxTotalTokens`,
   `cost_micros > maxCostMicros` and identical-call loop detection (`same tool + JSON arguments` count
   `> maxIdenticalToolCalls`) trigger guardrails.
6. `sanitizeToolCalls` assigns unique ids to blank/duplicate model ids before persisting so `(step_run_id,
   tool_call_id)` and the idempotency key remain valid; the assistant message is stored with the sanitized ids.
7. Final answer without `expectJson`/`outputSchema` is stored as a string (`stopReason=final_answer`). With
   `expectJson` it must parse as a JSON object (`json_output`) and pass `outputSchema` when present
   (`schema_output`). Invalid output on a turn with budget left appends corrective user feedback and continues;
   on the last allowed turn it raises the fatal `invalid_output` guardrail.
8. Approval decisions never execute inside the worker: `ApprovalService.decideAgentToolCall` runs under the
   existing `step_runs -> runs` locks, applies the tool's `ApprovalConfig` with the shared `authorize(...)`, marks
   the call `APPROVED`/`DENIED`, closes the waiting attempt and requeues the step + run. `StepLifecycleService.
   expireApprovals` handles `WAITING_APPROVAL` agent steps by marking the call `EXPIRED` and requeueing instead of
   failing the run.

### Read side and metrics

`RunViewFactory` takes optional `AgentStateStore`, `AgentToolCallStore` and `AgentToolDecisionStore` (the old
`(Clock)` constructor still works with null agent views). For `AGENT` steps it attaches `RunViews.AgentView` with
state, usage, transcript and `AgentToolCallView[]` including per-call decisions. `StatsController` adds `agent*`
aggregate fields. `WeftMetrics` owns `weft.agent.*` counters/timers (`agentTurn`, `agentToolCall`,
`agentToolApproval`, `agentGuardrail`, `agentCompleted`); basic turn/tool/approval counters are pre-registered.

---
## 7. LLM and HTTP executor internals

### `LlmExecutor.execute(definition, root)`

1. Render `llm.system` (nullable) and `llm.prompt` with `Expressions.render`. Render failures throw
   `LlmException("Unable to render LLM prompt: …", retryable=false)`.
2. Model = `llm.model` if non-blank, else `properties.llm().defaultModel()`.
3. Start timer; call `provider.complete(new LlmRequest(model, system, prompt, temperatureOrDefault, maxTokensOrDefault))`.
4. Strip a leading Markdown code fence: if text starts with ```` ``` ````, drop the first line and a trailing
   ```` ``` ````.
5. If `expectJson` (true only when `Boolean.TRUE.equals(config.expectJson())`): parse with
   `json.tryParseJson`; if absent or not a `Map`, throw retryable `LlmException("Expected a JSON object from the
   LLM, got: …")`. Otherwise the parsed value (map/list) is the output when parseable, else the raw string.
6. Return `StepResult(output, durationMs, response.model, promptTokens, completionTokens, costMicros)`. The
   lifecycle records LLM usage metrics and `step.attempts`/steps columns when `result.llmModel() != null`.

Providers throw `LlmException(message, retryable)`; `LlmExecutor` lets them propagate. `MockLlmProvider` is
deterministic: it checks the system prompt for `"risk"` or `triage classifier` (triage JSON; `risk=high` on
chargeback/lawyer/legal/sue/fraud/social media/consumer court/angry/furious words), for `customer support` (reply
text built from the prompt and the embedded refund tool JSON), otherwise generic `{"mock":true,"summary":"…"}`.
Token estimates are `ceil(chars / 4)`; cost uses `LlmPricing.costMicros = round(promptTokens × inputPrice +
completionTokens × outputPrice)` (prices per million tokens, result in micro-dollars — see
[API.md](API.md#configuration)). `OpenAiCompatibleLlmProvider` POSTs `{model, messages, temperature, max_tokens}`
to `<base-url>/chat/completions` with the JDK `HttpClient`; timeouts, I/O errors, HTTP 408/409/429/5xx, malformed
JSON, or a missing `choices[0].message.content` are retryable; other non-2xx are permanent; missing API key is
permanent. Input/output tokens come from `usage.prompt_tokens`/`completion_tokens` when present, otherwise the
same estimate.

### `HttpExecutor.execute(definition, root)`

1. Render `method` (default GET), `url`, optional `body`, and every header value. Validation errors throw
   `HttpStepException(..., retryable=false)`.
2. `URI.create(renderedUrl)`; invalid URL → permanent error.
3. Request timeout = `timeoutSeconds` (default 10); optional body adds `Content-Type: application/json` unless a
   header (case-insensitive) already sets it; method + body publisher are applied.
4. `client.send` (the shared JDK `HttpClient` bean):
   - `HttpTimeoutException` → retryable `"HTTP <M> <path> timed out after <n>s"`;
   - `IOException` → retryable `"HTTP <M> <path> failed: <message>"`;
   - `InterruptedException` → interrupt flag restored, retryable `"… was interrupted"`.
5. Non-2xx → retryable for 408, 425, 429, or ≥ 500, permanent otherwise; message is `"HTTP <status> from <M>
   <path>: <one-line body, max 300 chars>"`. Error message includes the path only, not the query string.
6. 2xx body: blank → `Map.of("status", status)`; otherwise if `Content-Type` contains `json` or trimmed body
   starts with `{` or `[`, `json.tryParseJson` and return parsed value if successful; otherwise return the
   trimmed string. Redirects are never followed because the `HttpClient` is built with
   `followRedirects(NEVER)`; 3xx therefore falls into the non-2xx branch (permanent for 3xx).

---

## 8. Expressions and templates

`Expressions` (core, `engine`) owns all SpEL:

- `parser = new SpelExpressionParser()` — parsing happens on each `evaluate` (no expression cache; expressions are
  short and the engine's throughput is not SpEL-bound).
- `context = SimpleEvaluationContext.forPropertyAccessors(new MapAccessor()).build()` — a single shared instance.
  `SimpleEvaluationContext` disables type references, bean references, constructors, and method resolvers; only
  property/index access and built-in operators work. Map keys resolve as properties via `MapAccessor`.
- `render(template, root)` matches `\{\{(.*?)}}` with `DOTALL`, evaluates the trimmed group, and appends
  `Matcher.quoteReplacement(asText(value))`. `asText`: null → `""`, String as-is, `Map`/`Collection`/array →
  `json.write(value)` (JSON), other values → `String.valueOf`. This is plain text substitution, not JSON escaping
  or URL encoding.
- `condition(expression, root)` returns the evaluated `Boolean`; any non-Boolean throws
  `IllegalArgumentException("Condition did not evaluate to a boolean: …")`.
- `validateExpression` parses only; `validateTemplate` returns early if there is no `{{`, parses every matched
  expression, and after the loop rejects any further `{{` (unclosed placeholder) with
  `IllegalArgumentException("Unclosed '{{' placeholder in …")`. Validation catches syntax errors, not missing
  properties.
- `placeholders(template)` returns trimmed expression strings (used in tests).

Where they are evaluated:

| Location | How | Failure behaviour |
|---|---|---|
| `steps[].when` | `Advancer.startNextStep` via `condition` | missing property or exception → run `FAILED` with `Condition for step '<key>' failed: <msg>`, `run.failed` event, `weft_runs_finished_total{status="FAILED"}` |
| `llm.system`, `llm.prompt` | `LlmExecutor` via `render` | non-retryable `LlmException` naming the failing step attempt |
| `http.url`, `http.headers.*`, `http.body` | `HttpExecutor` via `render` | non-retryable `HttpStepException` |
| `approval.description` | `WorkerLoop.parkApproval` via `render` | non-retryable failure `Unable to render approval prompt: …` |

Tool steps do not use templates for payloads; typed conversion replaces it. The root map built by
`WorkerLoop.evaluationContext` for each claimed step is: `input` (run input), `steps` (context `steps` map or
`{}`), `run` (`id`, `workflow`, `version`, `attempt` — where `attempt` is the current step attempt), `attempt`
(same number), `baseUrl` (`weft.base-url`). Note `steps.<key>` is `{ "output": … }`, so fields are addressed as
`steps.triage.output.risk`; `run.id` is the UUID rendered as a string.

---

## 9. Request path internals

### Servlet filter and interceptor chain

The HTTP request crosses two filter layers before Spring MVC: **Spring Security's `DelegatingFilterProxy`**
(`springSecurityFilterChain`, registered by Boot's security auto-configuration when the security starter is on
the classpath) and weft's own `RequestIdFilter`.

1. **`RequestIdFilter`** (a `OncePerRequestFilter` bean, `Ordered.HIGHEST_PRECEDENCE`). Reads `X-Request-Id`,
   keeps it if it matches `[A-Za-z0-9._-]{1,64}`, otherwise takes the first 8 characters of a random UUID. Puts it
   in MDC `requestId`, sets the response header `X-Request-Id`, and removes MDC in `finally`. Spring Boot registers
   any `Filter` bean automatically; the `Ordered` implementation sets ordering. Logback in the demo prints
   `req=%X{requestId:-}`.
2. **Spring Security filter chain** (`WeftSecurityAutoConfiguration`): stateless (`SessionCreationPolicy.STATELESS`),
   CSRF disabled, JSON entry point/access-denied handler returning the error envelope with `requestId` from MDC;
   `401` includes `WWW-Authenticate: Basic realm="weft"` in `mode=basic`, except when the request carries
   `X-Requested-With: XMLHttpRequest` (fetch/XHR clients such as the bundled dashboard get a plain JSON 401 so the
   browser's native Basic-auth dialog is not triggered). Public assets (`/`, `/index.html`, `/app.js`,
   `/styles.css`, `/favicon.ico`, `/error`), the bundled dashboard (`/weft`, `/weft/**`), health/info, and demo
   stand-ins are `permitAll`; `POST /api/workflows` and `POST /api/runs/*/retry` require `ADMIN`, `POST /api/runs`
   requires `RUNNER` or `ADMIN`, other `/api/**` requires authentication, other `/actuator/**` requires `ADMIN`.
   `mode=basic` authenticates with `httpBasic()` against the app's `UserDetailsService`; `mode=jwt` uses
   `oauth2ResourceServer().jwt(...)` with Boot's `JwtDecoder` and `WeftJwtAuthenticationConverter`.
3. **`ApiKeyInterceptor`** (registered by `WeftWebConfig` for `/api/**` only when `weft.api-key` is non-blank;
   `WeftProperties` already trimmed it). Skips `GET`, `HEAD`, `OPTIONS`. Otherwise accepts `X-API-Key` or
   `Authorization: Bearer <key>` (case-insensitive prefix), compares bytes with `MessageDigest.isEqual`, and on
   failure writes HTTP 401 with `Content-Type: application/json` and a short body without the standard error
   envelope/request id. Because it is an MVC interceptor, it runs after filters and before controller argument
   resolution. In the security-starter setup this is the legacy mode (security disabled) and is normally unused.
4. **Controllers** (`RunController`, `WorkflowController`, `StatsController`) are plain `@RestController`s
   registered by the starter. `@Valid` on `CreateRunRequest` triggers Jakarta Bean Validation (`workflow` not
   blank); failures surface as `MethodArgumentNotValidException`. `RunController` resolves the caller through
   `PrincipalResolver` (the security starter's `SecurityContextPrincipalResolver` reads the `Authentication` and
   returns a `Principal` with normalised roles; without a security integration the default resolver returns null).

### `ApiExceptionHandler`

One `@RestControllerAdvice` maps:

| Exception | Status / code |
|---|---|
| `ApiException` | `HttpStatus.resolve(ex.status())` (fallback 500) + `ex.code()` + `ex.getMessage()` |
| `MethodArgumentNotValidException` | 400 `VALIDATION_FAILED`, message = first field error `"<field> <default message>"` |
| `HttpMessageNotReadableException`, `MethodArgumentTypeMismatchException`, `MissingRequestHeaderException` | 400 `MALFORMED_REQUEST` (generic message) |
| `NoResourceFoundException` | 404 `NOT_FOUND` |
| anything else | logged with stack trace; 500 `INTERNAL_ERROR`, generic message |

Every envelope is `{error:{code,message}, requestId, timestamp}` where `requestId` is read from MDC and
`timestamp` is `Instant.now()` on the JVM. Unauthorized responses from the interceptor are the documented
exception.

### `POST /api/runs` — `RunService.create`

1. `normaliseKey(Idempotency-Key)`: blank → null; trim; length > 200 → `ApiException.badRequest("INVALID_IDEMPOTENCY_KEY")`.
2. `input = request.input() == null ? Map.of() : request.input()`.
3. `fingerprint = hex(SHA-256(workflow + "\n" + json.write(input)))`.
4. If key != null: `replay(key, fingerprint)`:
   - `runs.findByIdempotencyKey(key)` — empty → continue to create;
   - stored `idempotency_fingerprint` (from `runs.findFingerprintByKey`) differs → throw `ApiException.conflict("IDEMPOTENCY_KEY_REUSED", ...)`;
   - otherwise return `CreateResult(get(existingId), replayed=true)` (controller returns 200 and
     `Idempotency-Replayed: true`).
5. New run, inside `TransactionTemplate.execute`:
   - workflow lookup by name, else 404 `WORKFLOW_NOT_FOUND`;
   - `json.write(input)` UTF-8 byte length > 65,536 → 400 `INPUT_TOO_LARGE`;
   - `context = {"input": input, "steps": {}}` (a `LinkedHashMap`);
   - `createdBy = principal == null ? null : principal.subject()` (truncated/validated ≤ 200; checked by
     `Principal` itself);
   - `runs.insert` (UUID, workflow row, `json.write(workflow.definition())` snapshot, input, context, key,
     fingerprint, `created_by`);
   - `EventStore.append(runId, "run.created", {workflow, version})`; `metrics.runCreated(workflowName)`;
   - `advancer.startNextStep(run, 0, context)` through the proxy (satisfies `MANDATORY`).
6. `DataIntegrityViolationException` from the insert (concurrent same-key race): if a key was supplied, retry
   `replay(key, fingerprint)` and return the winner; otherwise map to `409 IDEMPOTENCY_KEY_REUSED` (the only
   expected unique violation here is the idempotency key).
7. Return `new CreateResult(get(runId), false)` — the controller serialises the fresh view and returns 201.

`Advancer.startNextStep(run, index, context)` loop (inside the caller's transaction, holding the run row lock):

- If a step has `when`: evaluate with `Expressions.condition`. If evaluation throws, `runs.markFailed`,
  `run.failed` event, `runFinished(FAILED)` metric, and return (no further steps are inserted). If false, insert a
  `SKIPPED` step row (attempt 0, max_attempts computed but unused, timestamps now, duration 0), append
  `step.skipped`, increment `weft_steps_skipped_total{type}`, continue.
- First active step: insert `QUEUED` row, `runs.markRunning(runId, context, index)` (sets status RUNNING,
  context, current_step_index), append `step.queued`, return.
- Loop ends without an active step: `runs.markSucceeded(runId, context)`, append `run.succeeded`, metric
  `runFinished(SUCCEEDED)`.

`StepStore.insert` sets `max_attempts` from `definition.effectiveRetry().attempts()`, except for approval steps
where it is `max(3, attempts)` (so a crash in the claim→park window is recoverable). `SKIPPED` inserts set
`started_at`, `finished_at`, `duration_ms = 0` immediately.

### `POST /api/runs/{runId}/steps/{stepId}/decision` — `ApprovalService.decide`

The controller resolves a `Principal` through `PrincipalResolver`. If one exists, that identity (subject + roles)
is authoritative and the body `decidedBy` is ignored. Without a resolver (unsecured starter-only mode), the
trimmed body `decidedBy` (default `reviewer`, ≤ 80) becomes a subject with an **empty role set**;
`Principal` validates the subject (non-blank, ≤ 200).

Input processing: trim/lower-case decision; must be `approve` or `reject`, else 400 `INVALID_DECISION`; `comment`
trimmed, max 500. Then inside `tx.executeWithoutResult`:

1. `StepStore.findByIdForUpdate(stepId)`, filtered to `step.runId == runId`, else 404 `STEP_NOT_FOUND`.
2. Step `type != APPROVAL` → 409 `NOT_AN_APPROVAL_STEP`; status `!= WAITING_APPROVAL` → 409 `APPROVAL_NOT_PENDING`.
3. `RunStore.findByIdForUpdate(runId)`, else 404 `RUN_NOT_FOUND`; run status `!= WAITING_APPROVAL` → 409
   `RUN_NOT_WAITING`.
4. Load the `ApprovalConfig` from `run.definition()` (the snapshot) for the step at `step.stepIndex()`.
5. **Authorize:** (a) if `approverRoles` is non-empty and the principal has none of them → 403 `ROLE_REQUIRED`;
   (b) if `separationOfDuties`: `created_by` null → 403 `SOD_UNVERIFIABLE`, else `subject` equals
   `created_by` ignoring case → 403 `SELF_APPROVAL_FORBIDDEN`. All denials throw before any write.
6. **Vote idempotency:** check `approval_decisions` for `(step_run_id, subject)`. Existing row with the same
   decision → return the current run view unchanged (no row, no event, no state change). Existing row with the
   opposite decision → 409 `ALREADY_DECIDED`.
7. Insert the vote `(step_run_id, subject, roles | sorted normalised roles, decision, comment, decided_at=now())`.
8. `waitedMs = max(0, Duration.between(step.startedAt, clock.instant()).toMillis())`.
9. **Reject (veto):** error = `"Approval rejected by <subject>"` + optional `": <comment>"`;
   `attempts.finishOpen(REJECTED, error)`; `steps.reject` (status FAILED, output
   `{approved:false, decidedBy:subject, comment?, decidedAt, requiredApprovals, approvers:[prior approvers]}`,
   error, approved_by, decided_at/finished_at now(), duration_ms = waitedMs); `runs.markFailed(runId, "Step '<key>'
   failed: <error>")`; append `approval.rejected` and `run.failed`; metrics `approvalVote("reject")`,
   `approvalDecided("rejected", waitedMs)` and `runFinished(FAILED)`. Nothing further is queued.
10. **Approve:** count approving rows for the step. If `count < requiredApprovals`: append
   `approval.vote_recorded {step, index, approvedBy:subject, comment, approvals:count, requiredApprovals,
   waitedMs}`, increment `approvalVote("approve")`, and leave the attempt `WAITING` + step/run `WAITING_APPROVAL`;
   return the updated view (the vote is visible in `approvalDecisions[]`). If the quorum is reached:
   `attempts.finishOpen(APPROVED)`; `steps.approve` (status SUCCEEDED, output `{approved:true, decidedBy:subject,
   comment?, decidedAt, requiredApprovals, approvers:[subjects in decision order]}`, approved_by, decided_at/
   finished_at now(), duration_ms = waitedMs); append `approval.approved {step, approvedBy, comment, approvals:
   [...], requiredApprovals, waitedMs}`; metrics `approvalVote("approve")`, `approvalDecided("approved",
   waitedMs)`; then `advancer.startNextStep(run, stepIndex + 1, withStepOutput(run.context(), stepKey, output))`.

Concurrent duplicate decisions serialise on the `step_runs` row: the first commits the state transition, the
second either sees its own existing vote (idempotent 200) or, for a different principal after a veto, a non-
`WAITING_APPROVAL` step and gets 409 without touching the run. The `UNIQUE (step_run_id, subject)` constraint is
the backstop for duplicate inserts.

### `POST /api/runs/{runId}/retry` — `RunService.retryFailedStep`

The controller resolves the `Principal` (admin-only via the security starter's URL rule
`POST /api/runs/*/retry -> hasRole(adminRole)`) and passes its subject. `retryFailedStep(runId, requestedBy)`
normalises `requestedBy` (≤ 200, blank → null) and runs one `TransactionTemplate`:

1. `runs.findById(runId)` (non-locking) → 404 `RUN_NOT_FOUND`; if status is not `FAILED` → 409 `RUN_NOT_FAILED`.
2. `steps.findFailedByRunIdForUpdate(runId)` — `SELECT * FROM step_runs WHERE run_id = ? AND status = 'FAILED'
   ORDER BY step_index LIMIT 1 FOR UPDATE`; empty → 409 `NO_FAILED_STEP` (a run failed by a condition error has
   no `FAILED` step). This locks the step first, preserving the `step_runs -> runs` order.
3. `runs.findByIdForUpdate(runId)` and re-check both statuses; a concurrent retry made the state non-`FAILED`
   (or the failed step was already requeued) → 409 `RUN_NOT_FAILED`.
4. Read the step definition from the run snapshot: `configured = type == APPROVAL ? max(3, attempts) :
   attempts`; `newMaxAttempts = attempt + configured` (attempt is never reset).
5. If approval step: `ApprovalDecisionStore.deleteByStepId` removes the prior round's rows (events keep history).
6. `StepStore.requeueAfterManualRetry`: `status = QUEUED`, `scheduled_at = now()`, `max_attempts = ?`, clears
   lease, start/finish/duration, output, error, approval prompt/expiry/decider and LLM usage; `attempt` untouched.
7. `RunStore.markRetrying`: `status = RUNNING`, `error = null`, `finished_at = null`,
   `current_step_index = failed.stepIndex()`; `runs.context` keeps earlier committed outputs.
8. Append `step.retry_requested`, call `metrics.manualRetry(type)` (counter `weft.steps.manual_retries`,
   pre-registered). After commit `get(runId)` returns the view; any worker claims the queued step normally.

### View assembly (`RunViewFactory`)

`RunService.get(runId)` loads `runs`, `step_runs` (ordered by step_index), `step_attempts`, `run_events`, and
`approval_decisions` for the run's approval steps; `RunViewFactory.detail` maps them to `RunViews.RunDetail`:

- `RunDetail.createdBy` is `runs.created_by`.
- Attempts grouped by `step_run_id`; each `AttemptDetail` duration is `finishedAt ?: clock.instant()` minus
  `startedAt`.
- Each `StepDetail` looks up the step label from the **snapshotted** definition at `step.stepIndex()`; LLM usage
  view is present when `llm_model` or `llm_prompt_tokens` is non-null; approval steps expose `approvalsRequired`,
  `approverRoles`, `separationOfDuties` (from `ApprovalConfig.separationOfDutiesEnabled()`) and
  `approvalTimeoutSeconds` (from `ApprovalConfig.timeoutOrDefault()`) from the snapshot, `approvalDecisions[]`
  from `approval_decisions` (subject, roles, decision, comment, decidedAt), plus `approvedBy`/`decidedAt` for the
  final decision. The step's `attempts` list may be empty for `SKIPPED`/unclaimed steps.
- `RunDetail.durationMs` = `finishedAt ?: now` minus `startedAt` (null until started).
- `EventDetail` is the raw event row (`seq`, `type`, `payload`, `createdAt`).

`RunStore.list` is a single SQL statement with correlated subqueries for `current_step_key` (the highest
`step_index` row's key, including skipped steps) and `steps_total`; `durationMs` uses `finished_at ?: now` minus
`created_at`; `limit` is clamped 1–200 by `RunService.list`.

### Stats (`StatsController.stats`)

Four queries: `runs` grouped by status (all four enum names pre-seeded with 0), `count(*)` from `run_events` where
`type='step.retry_scheduled'`, `count(*)` from `step_attempts` where `status='LEASE_EXPIRED'`, and a one-row
aggregate of `step_runs.llm_*` sums with `COALESCE(...,0)`. Extension beans are called after the fixed fields and
before the LLM token fields; a thrown extension fails the request (500 envelope). The demo's
`DemoRefundStore` contributes `refundsInLedger`.

### Security and approval authorization internals

- **`Principal` (core, `auth`)**: record `(subject, roles)` with a compact constructor that rejects a blank
  subject (> 200 chars) and normalises each role — trim, strip a leading `ROLE_` (case-insensitive), upper-case,
  reject blank or > 64 chars — into an unmodifiable set. `hasRole`/`hasAnyRole` compare against the normalised
  form, so Spring Security `ROLE_REVIEWER`, JWT claim `"reviewer"` and policy `"REVIEWER"` all match.
- **`PrincipalResolver` (starter, `web`)**: functional SPI `Principal resolve()` (the current request). The
  web auto-configuration defines a default bean returning `null`; the security starter's
  `SecurityContextPrincipalResolver` takes precedence and returns null for missing/anonymous authentication, else
  maps `Authentication.getName()` + authorities (stripping `ROLE_`/normalising) to a `Principal`.
- **`WeftSecurityAutoConfiguration` (security)**: creates `SecurityFilterChain` from `HttpSecurity` with
  `csrf(disable)`, `sessionManagement(STATELESS)`, `exceptionHandling` (custom `AuthenticationEntryPoint` and
  `AccessDeniedHandler` writing the JSON `{error:{code:"UNAUTHORIZED"|"FORBIDDEN",message}, requestId, timestamp}`
  envelope; `JsonAuthenticationEntryPoint` adds the `WWW-Authenticate` header in Basic mode unless the request
  has `X-Requested-With: XMLHttpRequest`), `authorizeHttpRequests` with the endpoint rules (including public
  `/weft`, `/weft/**` and ADMIN-only `POST /api/runs/*/retry`), and
  either `httpBasic()` or `oauth2ResourceServer(o -> o.jwt(c -> c.jwtAuthenticationConverter(...)))`.
  `WeftSecurityProperties` (`weft.security.*`) normalises the role names and mode; `weft.security.enabled=false`
  backs off both beans.
  In `mode=jwt`, `WeftJwtAuthenticationConverter` reads `roles`, `groups`, `role`, `scope`, `scp` claims (string
  or collection; strings split on whitespace), normalises to `ROLE_*` authorities, and chooses
  `preferred_username` if present else `sub` as the name. `JwtSecurityIT` exercises this path end-to-end with an
  embedded JWKS HTTP server (`com.sun.net.httpserver`), real RS256 tokens minted by `NimbusJwtEncoder`, and Boot's
  `NimbusJwtDecoder` configured through `spring.security.oauth2.resourceserver.jwt.jwk-set-uri`.
- **Zero-event metrics.** `WeftMetrics`'s constructor calls `preRegisterZeroCounters(registry)`, which registers
  `weft.steps.attempts` for every `StepType` × `{succeeded, failed, lease_expired}`, `weft.steps.retries` for every
  type × `{error, lease_expired}`, `weft.steps.skipped` per type, `weft.steps.manual_retries` per type,
  `weft.steps.stale_completions`, `weft.approvals.requested`, `weft.approvals.votes` × `{approve, reject}`, and
  `weft.approvals.decisions` × `{approved, rejected, expired}` at 0. Counters then increment on the same
  name/tags, so dashboards see 0 instead of "No data"; run-count stat panels use `or vector(0)` because the
  `workflow` tag is only known at runtime.
- **`AgentToolAspect` fallback**: the aspect takes `ObjectProvider<MeterRegistry>` and lazily creates a
  `SimpleMeterRegistry` when no registry bean exists; metrics are recorded via `Counter`/`Timer` lookups on that
  registry. `WeftMetrics` has the same fallback (`registry.getIfAvailable(SimpleMeterRegistry::new)`).
- **`WorkflowValidator` approvals**: validates `approverRoles` (1–10 unique ignoring case, each matching
  `[A-Za-z][A-Za-z0-9_-]{0,47}`), `requiredApprovals` 1–10, timeout 1–2592000; missing policy fields decode as
  legacy defaults (`requiredApprovals=1`, empty roles, `separationOfDuties=false`), so old definitions/snapshots
  keep working. The DSL setter names are `approvers(String...)`, `requiredApprovals(int)`,
  `separationOfDuties(boolean)` on `StepBuilder`, mapping to `ApprovalConfig` fields.

---

## 10. Worker loop internals

### State held in memory (per instance)

| Field | Type | Purpose |
|---|---|---|
| `properties` | `WeftProperties` | worker flag, concurrency, lease length, base URL |
| `permits` | `Semaphore(Math.max(1, concurrency))` | bounds in-flight steps in this JVM |
| `inFlight` | `ConcurrentHashMap.newKeySet()` of step UUIDs | steps this worker is currently running; used by heartbeat |
| `workerId` | `"worker-" + first 8 hex of random UUID` | stored as `lease_owner`; written into events/logs |
| `stepExecutor` | `ExecutorService` (virtual threads) | runs `runClaimed(step)` |
| `stepExecutor` shutdown | `destroyMethod="close"` on the bean | `ExecutorService.close()` waits for tasks to finish on context close |

### `poll()` (annotated `@Scheduled(fixedDelayString="${weft.worker.poll-interval-ms:100}", initialDelayString=…)`)

```
if (!worker.enabled) return;
claimed = 0;
while (claimed < concurrency && permits.tryAcquire()) {
    try { next = lifecycle.claim(workerId); }
    catch (RuntimeException e) { permits.release(); log.error(...); return; }
    if (next.empty) { permits.release(); return; }
    inFlight.add(step.id);
    try { stepExecutor.submit(() -> runClaimed(step)); }
    catch (RejectedExecutionException e) { inFlight.remove; permits.release(); log.warn(...); return; }
    claimed++;
}
```

The loop drains available work in one tick, bounded by both the semaphore and `concurrency`. A failed claim releases
its permit and returns; the next scheduled tick retries. If the executor is shutting down after a successful
claim, the claimed step remains `RUNNING` with a lease and will be recovered by the lease reaper (after restart or
from another instance).

### `runClaimed(step)` (on a virtual thread)

1. Put MDC `runId` (UUID string) and `stepId` (step key).
2. Load the run; if missing or `status != RUNNING`, log and return (permit is released in `finally`; the step
   row is untouched and will expire by lease).
3. Take `definition = run.definition().steps().get(step.stepIndex())` from the **snapshot**, not from `workflows`.
4. Build the expression root (`evaluationContext`) and dispatch on `definition.type()`:
   - `LLM`: `llmExecutor.execute` → `lifecycle.complete`; `LlmException` → `failSafely(message, retryable)`;
     other `RuntimeException` → log + `failSafely("Unexpected LLM step error: …", false)`.
   - `HTTP`: same pattern with `httpExecutor` / `HttpStepException` / `"Unexpected HTTP step error: …"`.
   - `TOOL`: build `StepContext` and call `toolExecutor.execute` → `lifecycle.complete`; `ToolException` →
     `failSafely(message, retryable)`; other `RuntimeException` → log + `"Unexpected tool step error: …"` (false).
   - `APPROVAL`: render prompt (template = approval description if non-blank, else `"Approve step '<label>'?"`);
     render error → non-retryable failure. Timeout = `approval.timeoutOrDefault()` (3600 if config null).
     `lifecycle.parkForApproval`; a `RuntimeException` there is marked **retryable** (`"Unable to persist approval
     request: …"`), so the claim can be retried.
5. Outer `catch (Throwable)`: log error, `failSafely("Unexpected worker error: <root message>", false, elapsed)`.
6. `finally`: remove from `inFlight`, `permits.release()`, remove MDC keys, and if the worker is enabled call
   `poll()` again ("self-clock") inside a try/catch. Because a successful step has already committed its
   successor as `QUEUED`, this claims the next step immediately rather than waiting up to 100 ms for the next
   scheduled tick. The scheduled poll remains the safety net for delayed retries and expired leases.

`failSafely(step, error, retryable, durationMs)` picks a random jitter in `[0.8, 1.2]`,
sanitises the error (blank → `"Step failed without an error message"`, collapse whitespace, max 600 chars + `"..."`),
and calls `lifecycle.fail(...)`; if persisting the failure itself throws, it logs and leaves the step to the lease
reaper.

### `heartbeat()` (`@Scheduled` at heartbeat interval)

If enabled, iterates `inFlight` and calls `StepStore.heartbeat(stepId, workerId, leaseDurationMs)`. The SQL updates
`lease_expires_at = now() + interval` only `WHERE id = ? AND lease_owner = ? AND status = 'RUNNING'`; zero rows
updated logs `Lost lease on step <id>; any late result will be discarded`. Failures per step are logged as
warnings; the loop continues with the remaining steps.

### `reap()` (`@Scheduled` at reaper interval)

If enabled, calls `lifecycle.recoverExpiredLeases()` then `lifecycle.expireApprovals()`; any exception is logged
and retried on the next tick. See [§11](#11-transactions-locking-and-fencing) for the exact transitions.

---

## 11. Transactions, locking, and fencing

### The ownership predicate

Every state change a worker makes starts, inside one transaction, with:

1. `step = steps.findByIdForUpdate(step.id)` — `SELECT * FROM step_runs WHERE id = ? FOR UPDATE`.
2. `owns(step, workerId, claimedAttempt)`:

```java
step != null
    && step.status() == StepStatus.RUNNING
    && Objects.equals(step.leaseOwner(), workerId)
    && step.attempt() == claimedAttempt
```

If it is false, the write is discarded: `complete` returns `false`; `fail`, `parkForApproval` and stale reaper
paths return after incrementing `weft_steps_stale_completions_total` and logging `Discarding stale
success/failure for step …`. The `claimedAttempt` comes from the `StepRow` returned by `claim` (carried in the
worker's task), so the check is against the attempt this worker actually started. `complete` additionally
requires the run to exist and still be `RUNNING`; otherwise it increments the stale counter and returns `false`.

### Lock order

`step_runs` is always locked before `runs`:

| Operation | Step lock | Run lock |
|---|---|---|
| `complete` | `findByIdForUpdate(stepId)` | `findByIdForUpdate(runId)` |
| `fail` | `findByIdForUpdate(stepId)` | `findByIdForUpdate(runId)` |
| `parkForApproval` | `findByIdForUpdate(stepId)` | `findByIdForUpdate(runId)` |
| reaper lease expiry | `findExpiredLeases` selects candidates with `FOR UPDATE SKIP LOCKED`, then `findByIdForUpdate` re-locks each | `findByIdForUpdate(runId)` |
| reaper approval expiry | `findExpiredApprovals` (`FOR UPDATE SKIP LOCKED`), then step re-lock | `findByIdForUpdate(runId)` |
| decision | `findByIdForUpdate(stepId)` | `findByIdForUpdate(runId)` |

`claimNext` locks only the candidate `step_runs` row (inside a CTE with `FOR UPDATE OF s SKIP LOCKED`) and
updates it; it reads `runs` via join without locking. `RunService.create` inserts a new run and its first step;
that run is not visible to other transactions until commit, so it cannot race an existing worker. Following the
order everywhere is what avoids deadlocks between a finishing worker, a reaper on another instance, and an
approval decision.

### Claim SQL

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
   SET status = 'RUNNING',
       attempt = s.attempt + 1,
       lease_owner = ?,
       lease_expires_at = now() + make_interval(secs => CAST(? AS double precision)),
       started_at = COALESCE(s.started_at, now()),
       error = NULL,
       updated_at = now()
  FROM candidate c
 WHERE s.id = c.id
RETURNING s.*;
```

`StepLifecycleService.claim` wraps this in `TransactionTemplate.execute` and calls
`attempts.insertRunning(step.id(), step.attempt())` before returning the row. `started_at` is preserved across
retries (it records the first time the step was ever claimed), which is why approval timeouts can report
`Approval timed out after Ns` from `started_at` and lease expiry durations can be computed from `started_at`.

### Complete / fail / park — statement order

**`complete`** (`TransactionTemplate.execute`, returns `Boolean`):

```
SELECT step FOR UPDATE
if (!owns) { stale counter; return false }
SELECT run FOR UPDATE
if (run == null || run.status != RUNNING) { stale counter; return false }
attempts.finishOpen(step.id, step.attempt, SUCCEEDED, null)
steps.markSucceeded(step.id, output, durationMs, llmModel, promptTokens, completionTokens, costMicros)
    -- status=SUCCEEDED, output=JSON, error=NULL, duration_ms, finished_at=now, lease cleared, llm_* columns
metrics.attempt(type, "succeeded"); metrics.stepDuration(type, "SUCCEEDED", durationMs)
if (llmModel != null) metrics.llmUsage(...)
events.append(run, "step.succeeded", {step,index,attempt,durationMs})
context = withStepOutput(run.context, step.stepKey, output)
advancer.startNextStep(run, step.stepIndex + 1, context)     -- proxy, MANDATORY
return true
```

**`fail`**:

```
SELECT step FOR UPDATE; if (!owns) { stale counter; return }
SELECT run FOR UPDATE (orElseThrow)
attempts.finishOpen(step.id, step.attempt, FAILED, error)
metrics.attempt(type, "failed"); metrics.stepDuration(type, "FAILED", durationMs)
events.append("step.attempt_failed", {step,index,attempt,durationMs,error, willRetry = retryable && attempt < maxAttempts})
if (retryable && attempt < maxAttempts):
    policy = definitionOf(run, step).effectiveRetry()     -- from the snapshotted definition
    delayMs  = policy.delayForFailure(attempt, jitter)
    steps.scheduleRetry(step.id, delayMs, error)           -- status=RETRY_SCHEDULED, scheduled_at=now()+delay, lease cleared, error
    events.append("step.retry_scheduled", {step,attempt,nextAttempt=attempt+1,delayMs,reason="error",error})
    metrics.retry(type, "error"); log; return
errorText = "Step '<key>' failed: <error>"
steps.markFailed(step.id, error, durationMs)               -- status=FAILED, duration, finished_at, lease cleared, error
runs.markFailed(run.id, errorText)
events.append("step.failed", ...); events.append("run.failed", ...)
metrics.runFinished(workflow, FAILED)
```

The retry delay formula is `round(min(initialDelayMs × multiplier^(attempt−1), maxDelayMs) × jitter)` with
`attempt` being the failed attempt number (1-based) and `jitter ∈ [0.8, 1.2]`. `attempt` is never reset by
`scheduleRetry` or `requeueAfterLeaseExpiry`; `max_attempts` was fixed at step insert.

**`parkForApproval`**:

```
SELECT step FOR UPDATE; if (!owns) { stale counter; return }
SELECT run FOR UPDATE (orElseThrow)
if (run.status != RUNNING) return                              -- run already failed/succeeded
steps.parkForApproval(step.id, prompt, timeoutSeconds)
    -- status=WAITING_APPROVAL, approval_prompt, approval_expires_at=now()+timeout, lease cleared
attempts.markWaiting(step.id, step.attempt)                    -- RUNNING -> WAITING (only open attempts)
runs.markWaitingApproval(run.id)                               -- status=WAITING_APPROVAL, updated_at
events.append("approval.requested", {step,index,prompt,timeoutSeconds})
metrics.approvalRequested()
```

### Lease expiry reaper (`recoverExpiredLeases`)

One transaction for up to 50 expired `RUNNING` steps with `lease_expires_at < now()` selected `FOR UPDATE SKIP
LOCKED` ordered by `lease_expires_at`. For each: re-lock step (`findByIdForUpdate`), lock run; if run missing,
skip. Close open attempt as `LEASE_EXPIRED` with error `"Worker lease expired"`; metric
`attempt(type, "lease_expired")`; event `step.lease_expired {step, attempt, worker=previous lease_owner}`.

- If `attempt < max_attempts`: `requeueAfterLeaseExpiry` (status `QUEUED`, `scheduled_at = now()`, lease cleared,
  error `"Previous worker lease expired"`), event `step.retry_scheduled {reason:"lease_expired", delayMs:0,
  nextAttempt: attempt+1}`, metric `retry(type, "lease_expired")`, warn log
  `Recovered expired lease on run … step … attempt a/max (previous worker …)`.
- Else: terminal failure `"Worker lease expired after <attempt> attempt(s)"`; `markFailed` step with
  `durationMs = now(clock) − started_at`; `runs.markFailed` with `"Step '<key>' failed: <error>"`; events
  `step.failed` + `run.failed`; metric `runFinished(FAILED)`; error log.

Because `attempt` is incremented on every claim, a step can be executed at most `max_attempts` times across
workers and crashes. A worker that lost its lease and returns later is rejected by `owns` and counted as stale.

### Approval expiry reaper (`expireApprovals`)

Same shape for up to 50 `WAITING_APPROVAL` steps with `approval_expires_at < now()`: close attempt as `EXPIRED`
with error text; `steps.expireApproval(step.id, error, waitedMs)` (status `FAILED`, error, finished_at,
duration_ms = waitedMs, lease columns already null); `runs.markFailed`; events `approval.expired {step, attempt,
waitedMs}` + `run.failed`; metric `approvalDecided("expired", waitedMs)` and `runFinished(FAILED)`. The timeout
text is `"Approval timed out after <elapsedSeconds(started_at)>s"`, computed with the injected clock while the
deadline check itself uses the database clock. `waitedMs` for the step duration also comes from the injected clock
(`now − started_at`).

---

## 12. Web and demo internals

- **Demo client.** `DemoClientConfiguration` builds one `RestClient` bean (`weftDemoClient`) from Boot's
  `RestClient.Builder`: `baseUrl = weft.base-url`, request factory = `JdkClientHttpRequestFactory` over a JDK
  `HttpClient` with 2 s connect timeout, HTTP/1.1, and a 15 s read timeout. Tools inject it by type.
- **`CrmTools.lookupOrder`.** Converts input to `RefundInput` (record). Calls
  `GET /api/demo/crm/orders/{orderId}?fault={fault}` with `X-Run-Id: <runId>`; `fault` defaults to `"none"`.
  Maps `RestClientResponseException` to `ToolException("HTTP <status> from CRM lookup <orderId>: <body>",
  retryable = status in {408,425,429} or ≥ 500)`; maps `ResourceAccessException` (connect/read failures) to a
  retryable `ToolException`; null body becomes retryable. The demo CRM's transient-fault counter is a
  `ConcurrentHashMap<String, AtomicInteger>` keyed by `<X-Run-Id>:<orderId>`; calls 1 and 2 return 503
  `UPSTREAM_TIMEOUT` (`ApiException.serviceUnavailable`), from call 3 onward it returns the order JSON.
  `delayMs` is clamped to 15 s and sleeps on the request thread; interrupted sleep returns 503 `INTERRUPTED`.
- **`RefundTools.issueRefund`.** Converts input to `RefundInput`, reads the optional `triage` output as
  `TriageResult`, builds `RefundRequest(orderId, amount, reason)`, POSTs `/api/demo/refunds` with
  `Idempotency-Key: context.idempotencyKey()` (`<runId>:issue_refund`) and `X-Run-Id`. Same exception mapping via
  `ToolHttp`; 422 (`REFUND_AMOUNT_INVALID`) is permanent and not retried.
- **Refund endpoint.** `DemoController.issueRefund` validates the header and body, computes `refundId = "RF-" +
  first 8 uppercase hex chars of SHA-256(idempotencyKey)`, and calls `DemoRefundStore.insertIfAbsent`
  (`INSERT … ON CONFLICT (idempotency_key) DO NOTHING`). It re-reads the row and returns `refundId`, `orderId`,
  `amount`, `currency`, `status: "issued"`, `replayed: !created`, `ledgerTotal`. The primary key on
  `demo_refunds.idempotency_key` is the side-effect deduplication boundary.
- **`DemoRefundStore implements StatsExtension`**: `key() = "refundsInLedger"`, `value() = count()`.
- **Emulated latency.** `DemoController` calls `Thread.sleep(20)` in both endpoints (on Tomcat's virtual threads
  in the demo because `spring.threads.virtual.enabled=true`), and `Thread.sleep(Math.min(delayMs, 15000))` when
  `delayMs > 0` on the CRM endpoint.
- **Demo dashboard (`static/app.js`).** Dependency-free and polls every 1.2 s: `/api/stats`,
  `/api/runs?limit=60` (+ optional status filter), and `/api/runs/{selectedId}`; detail is re-rendered only when
  the serialised run changes. It shows a sign-in overlay for the demo accounts (`localStorage["weft.auth"]` holds
  Basic credentials), sends them with every request (plus `X-Requested-With` so a wrong password gets a JSON 401
  instead of a browser auth prompt), and updates the header account + sign-out control. It reads `steps[].type`
  generically, so `tool` steps render with the `.type-tool` badge; the workflow panel is built from
  `GET /api/workflows/refund-triage`. Approval steps render a progress line ("x of y"), eligible roles, recorded
  votes and approve/reject buttons; the header links to the generic `/weft/` control room.
- **Bundled control room (`META-INF/resources/weft/`).** The starter's static dashboard has three files:
  `index.html` (structure, customize drawer, auth overlay), `weft-dashboard.css` (theme variables via
  `body[data-accent]`, `body[data-density]`, layout selectors for `body[data-layout]`), and `weft-dashboard.js`
  (vanilla JS IIFE). `WeftWebConfig.addViewControllers` redirects `/weft` and `/weft/` to `/weft/index.html`.
  JS internals:
  - **State:** `config` loaded/merged from `localStorage["weft.dashboard.config.v1"]` (title, accent, density,
    refresh interval, showStats, panel visibility, ordered `{key,visible}` KPI list, runLimit, autoKey,
    lastWorkflow), `inputs` from `localStorage["weft.dashboard.inputs.v1"]` (last JSON input per workflow), auth
    from `localStorage`/`sessionStorage` `"weft.dashboard.auth.v1"` (`mode: basic|bearer|apikey`), plus stats,
    workflows, runs, selected run detail and approval comment drafts.
  - **API helper:** `api(path, options)` adds `Accept: application/json`, `X-Requested-With: XMLHttpRequest`,
    auth header (`Authorization: Basic …`, `Authorization: Bearer …`, or `X-API-Key`) and JSON content type;
    parses `error.code`/`error.message`; on `401` calls `handleUnauthorized()` (clears auth/data, opens the auth
    dialog). `probe(auth)` calls `GET /api/stats` to test saved or submitted credentials.
  - **KPI catalog:** `syncKpiCatalog()` walks `/api/stats` (including `runsByStatus.*` and any numeric/string
    extension field), appends unseen keys to `config.kpis` and saves; `renderKpis()` renders visible cards with
    tones, click-to-filter on run counts, and formats `llmCostMicros` as USD.
  - **Polling:** `schedulePolling()` owns one `setInterval` from `config.refreshMs` (`0` = manual only);
    `refreshAll()` runs stats/workflows/runs/detail concurrently with `Promise.allSettled`, updates
    `lastUpdated` and the live-status text, and pauses when the tab is hidden (refreshing on visibility).
  - **Actions:** submit (`POST /api/runs` + `Idempotency-Key`, records last input and regenerates the key if
    auto), register workflow (`POST /api/workflows` with strict JSON error display), approve/reject
    (`POST .../decision`, preserving comment drafts while deciding), retry (`POST /api/runs/{id}/retry`,
    disabled/retrying state; 403 from a non-admin surfaces as an error toast), auth sign-in/out,
    customize drawer (live-applies config and `applyConfig()` recomputes `data-layout` across all panel
    combinations; reset restores `defaultConfig()`).
  - **Rendering:** all HTML is built with `esc()` escaping; run detail re-renders only when the serialised detail
    signature changes (polling) or after a local action. The workflow JSON editor tracks `workflowJsonDirty` so
    polling never overwrites unsaved edits, and resets when the selected definition changes.
- **Demo security.** `DemoSecurityConfiguration` supplies an in-memory `UserDetailsService` with four users
  (`requester` RUNNER, `reviewer` RUNNER+REVIEWER, `finance` FINANCE, `admin` ADMIN; password = username) and a
  `BCryptPasswordEncoder(4)` bean. Cost 4 is deliberate for the public local demo (HTTP Basic re-hashes every
  request); cost 10 collapsed throughput to 9–11 runs/s. In production the app would use `weft.security.mode=jwt`
  with an OIDC provider or replace the `UserDetailsService`.
- **Demo workflow approval policy.** `WorkflowConfiguration.refundTriage()` v3 adds
  `.approvers("REVIEWER","FINANCE").requiredApprovals(2).separationOfDuties(true)` on the `approval` step. On
  startup `WorkflowRegistrar` sees the changed definition and publishes version 3; existing runs keep their
  snapshotted v2 policy (single approval, no roles).

---

## 13. Extension recipes

### Add a tool

1. Add a public method on a Spring bean (or `@Bean`-returned object), annotated
   `@AgentTool(name = "my_tool", description = "...")`.
   - **Classic tool / run-input tool:** parameters `(StepContext ctx)`; referenced from a `tool` step.
   - **Typed agent tool:** parameters `(Args args)` or `(Args args, StepContext ctx)` where `Args` is a concrete
     record/POJO. Use `@ToolParam(description=..., required=..., minLength=..., maxLength=..., pattern=...,
     minimum=..., maximum=...)` on components/fields for schema metadata; `ToolSchemaGenerator` emits the schema
     into `ToolDefinition` and `AgentLoopExecutor` validates model arguments against it.
2. Return a record/POJO/scalar/map. Throw `new ToolException(msg, retryable)` for classified failures. In agent
   tool calls, `ctx.idempotencyKey()` is `<runId>:<stepKey>:<toolCallId>` (stable across crash replays); in classic
   tool steps it remains `<runId>:<stepKey>`.
3. Reference the name from a workflow:
   - classic: `.step("my_step", s -> s.retry(3, 200, 2.0, 1000).tool("my_tool"))`
   - agent: `.step("resolve", s -> s.agent(a -> a.system("...").prompt("...").tools("my_tool")...))`
4. Reuse a shared constant (demo: `ToolNames`) for both the annotation and the workflow to avoid name drift.
5. Tests: call `ToolRegistry.findDefinition(name).invoke(ctx, args)` (typed) or `find(name)` (context-only), or
   test the bean directly; the starter's `AgentToolAopTest`/`AgentToolScannerTest` show both.

Alternatively, call `toolRegistry.register("name", ctx -> result)` for context-only handlers or
`toolRegistry.register(new ToolDefinition(name, description, schema, true, invoker))` for typed handlers from a
`@PostConstruct`, `CommandLineRunner`, or test setup. Programmatic handlers are not proxied/instrumented by
`AgentToolAspect`.

### Add a tool-calling model adapter

Implement `dev.weft.agent.ToolCallingModel` (one method: `AgentModelResponse complete(AgentModelRequest)`) and expose
it as a `@Bean`; `WeftAutoConfiguration`'s `MockAgentModel`/`OpenAiCompatibleToolCallingModel` back off via
`@ConditionalOnMissingBean`. Adapters only do one round trip: encode `AgentMessage`s and the `ToolDefinition`s
(name, description, `inputSchema`) for the provider, return an assistant `AgentMessage` (with `ToolCall`s when the
model requested tools) and token/cost usage. Do not run tools or loops inside the adapter - durability, approvals
and budgets belong to `AgentLoopExecutor`. `MockAgentModel` is the reference for deterministic evals/scripted
scenarios; `AgentEngineIT.ScriptedModel` is a test-side queue of responses.

### Replace an auto-configured bean

Define a bean of the same type (or `stepExecutor` by name) in the application. Because user configuration is
processed before auto-configuration, `@ConditionalOnMissingBean` sees it and the starter's bean backs off.
Common choices: `Clock` (frozen clock for tests), `JsonCodec`, `ToolRegistry`, `LlmProvider` (custom provider),
`ToolCallingModel` (custom agent model adapter), `AgentLoopExecutor`/`AgentPersistenceService` (custom agent
semantics), `HttpClient`, `WorkerLoop`, `RunService`, `TaskScheduler`, `PrincipalResolver` (custom identity), or
`SecurityFilterChain` (in a security-starter app; your chain replaces the endpoint rules). In tests,
`ApplicationContextRunner` + `AutoConfigurations.of(WeftAutoConfiguration.class)` (or
`WeftSecurityAutoConfiguration.class`) reproduces the same back-off.

### Add a stats field

Implement `StatsExtension` as a bean (`key()` unique JSON field name, `value()` evaluated per request). The
starter's `StatsController` collects all such beans; no change to starter code is needed.

### Add a migration

Add `weft-core/src/main/resources/db/migration/V6__<name>.sql`. Never edit `V1__init.sql`,
`V2__approval_authorization.sql`, `V3__agent_steps.sql`, `V4__agent_profiles.sql` or
`V5__demo_incidents.sql` after they have been applied anywhere - Flyway checksum validation fails on the next start. Demo integration tests share one Testcontainers database for the JVM, so any
new tables that tests touch must be added to the `TRUNCATE` in `AbstractEngineIT`/`AbstractEndToEndIT` (or isolated
with unique data; agent tables cascade from `step_runs`).
Flyway runs automatically from the starter's Flyway dependencies; `spring.flyway.locations` defaults to
`classpath:db/migration`. Note the consumer app uses a different schema/database (`db/expense`) and finds weft's
migrations via the starter; keep migrations additive for existing databases.

### Add a new declarative step type

The model is snapshotted into old runs, so think about compatibility before changing it:

1. Add the enum value in `StepType` (with `@JsonValue`/`@JsonCreator` wire mapping) and a config record in
   `dev.weft.workflow`.
2. Add a field to `StepDefinition`. Keep an overloaded constructor delegating with `null` if source
   compatibility matters. Old stored definitions deserialize with the new field missing → `null` (lenient
   mapper); old runs never contain the new type, so no execution branch is needed for them.
3. `WorkflowValidator`: add layout checks (config only on the matching type) and type-specific validation.
4. `WorkerLoop.runClaimed`: add a `case` and an execute method following the existing pattern: produce
   `StepResult` or call `failSafely` with the correct `retryable` flag. On success always go through
   `lifecycle.complete` (never write step state directly) so fencing/events/next-step logic stays consistent.
5. `StepBuilder`: add a fluent method that calls `claim(StepType.NEW)` and stores config.
6. `WorkflowValidatorTest`, DSL round-trip tests, an `EngineIT` case, and an end-to-end case if a demo tool is
   needed. JSON strict tests should cover the new `type` and config block.
7. Never repurpose the meaning of an existing field/type for old snapshots; add new fields instead. Bump the
   migration if a column is needed (e.g. a new `type`-specific state) and update `StepRow`/`StepStore.map`.

### Add a configuration property

Add a component to `WeftProperties` (record) with `@DefaultValue`, normalise in the compact constructor if
needed, and expose an env mapping in the demo's `application.yml` if it should be settable there. Use
`ObjectProvider` only when the collaborator is optional. Update the configuration table in [API.md](API.md).

### Common pitfalls

- **Self-invocation bypasses AOP.** Calling `this.otherTool(ctx)` from inside the same bean does not go through
  the proxy and records no `weft_tool_*` metrics. Invoke tools through the workflow/registry, or move the method
  to another bean.
- **Tool methods must be public, non-static, non-final** and take either one `StepContext`, one typed argument
  object, or `(typed argument object, StepContext)`. Anything else fails startup in `AgentToolScanner.validate` -
  by design, because Spring's proxy-based AOP cannot reliably intercept it. Scalar/String/Collection/Map/array
  parameters are rejected as typed argument objects; wrap them in a record/POJO.
- **Lazy beans are not scanned.** `AgentToolScanner` skips bean definitions with `lazyInit=true`. Make tool beans
  eager.
- **Changing a step key changes the idempotency key.** `StepContext.idempotencyKey()` and the JSON expression
  `{{ run.id }}:<stepKey>` depend on the step key; renaming a step for in-flight runs changes the key and can
  duplicate a side effect unless the tool's key is derived differently. Prefer not renaming keys of side-effecting
  steps across deploys.
- **Old snapshots are immutable input.** `RunViewFactory`, `WorkerLoop`, and retry policy read
  `run.definition()`, not `workflows`. Re-registering a workflow never changes an in-flight run; a new run is
  needed to pick up changes. Tool bodies are the exception (live Java).
- **Thread/DB clocks.** Do not use `Instant.now()` for leases or scheduling in new code; use database `now()` in
  SQL and the injected `Clock` only for computed durations/timestamps.
- **Approval authorization changes follow the snapshot rule.** `ApprovalService` reads `ApprovalConfig` from
  `run.definition()`, never `workflows`; new policy fields must deserialize with legacy defaults and be validated
  in `WorkflowValidator`. Do not move role/quorum/SoD checks out of the decision transaction or outside the
  step→run lock order.
- **Identity is host-supplied; never add a user/password store to core.** Core accepts a `Principal`; the
  security starter supplies authentication; `ApiExceptionHandler` never leaks stack traces or credential details.
- **`@Scheduled` placeholder values** must be positive; `WeftProperties` normalisation does not affect them.
- **Plain apps without actuator must start.** `MeterRegistry` is optional: use `ObjectProvider<MeterRegistry>`
  with a `SimpleMeterRegistry` fallback for any new metrics component, never a required `MeterRegistry` parameter.

---

## 14. Debugging playbook

### Useful SQL (run against the `weft` database)

```sql
-- recent runs and where they stopped
SELECT id, workflow_name, workflow_version, status, current_step_index, error, created_at
  FROM runs ORDER BY created_at DESC LIMIT 10;

-- step timeline for one run (leases are in the future unless something is stuck)
SELECT step_key, type, status, attempt, max_attempts, lease_owner,
       lease_expires_at, scheduled_at, started_at, finished_at, error
  FROM step_runs WHERE run_id = '<run-id>' ORDER BY step_index;

-- attempts for one step
SELECT a.attempt, a.status, a.error, a.started_at, a.finished_at
  FROM step_attempts a JOIN step_runs s ON s.id = a.step_run_id
 WHERE s.run_id = '<run-id>' AND s.step_key = '<step-key>' ORDER BY a.attempt;

-- audit trail
SELECT seq, type, payload FROM run_events WHERE run_id = '<run-id>' ORDER BY seq;

-- approval votes per step (subject, roles at decision time, decision)
SELECT s.step_key, d.subject, d.roles, d.decision, d.comment, d.decided_at
  FROM approval_decisions d JOIN step_runs s ON s.id = d.step_run_id
 WHERE s.run_id = '<run-id>' ORDER BY d.decided_at;

-- manually retried runs and their failed/requeued step
SELECT r.id, r.status, r.error, s.step_key, s.status AS step_status, s.attempt, s.max_attempts
  FROM runs r JOIN step_runs s ON s.run_id = r.id
 WHERE EXISTS (SELECT 1 FROM run_events e WHERE e.run_id = r.id AND e.type = 'step.retry_requested')
 ORDER BY r.created_at DESC LIMIT 10;

-- runs with an unverifiable creator for a SoD step
SELECT id, workflow_name, status, created_by FROM runs WHERE workflow_name = '<name>' ORDER BY created_at DESC LIMIT 10;

-- ensure the ledger matches a run's refund step
SELECT idempotency_key, refund_id, amount FROM demo_refunds WHERE idempotency_key LIKE '<run-id>%';

-- anything waiting on locks
SELECT pid, state, wait_event_type, wait_event, query FROM pg_stat_activity
 WHERE datname = 'weft' AND state <> 'idle';
```

### Symptom → likely cause → check

| Symptom | Likely cause | Where to look |
|---|---|---|
| `404 WORKFLOW_NOT_FOUND` right after startup | `WorkflowRegistrar` did not run or workflow bean not found (wrong package, not a `@Bean`) | startup log `Workflow '…' ready`; `GET /api/workflows` |
| Startup fails with `references unknown tool 'x'` | `WorkflowValidator` ran before the handler existed, or the tool name doesn't match `@AgentTool(name)` | `WorkflowRegistrar` log; scanner log `Registered @AgentTool`; compare `ToolNames` constants |
| Startup fails `must accept exactly one parameter` / `must be public, non-static and non-final` | invalid `@AgentTool` signature | `AgentToolScanner.validate` message includes method signature |
| Startup fails `Tool 'x' is already registered` | two annotated methods share a name (or duplicate programmatic registration) | scanner registrations in log |
| No `Registered @AgentTool` lines / `weft_tool_*` metrics missing | AOP disabled (`weft.aop.enabled=false`), tool bean is lazy, or self-invocation bypassed the proxy | `/actuator/prometheus`; `AgentToolAopTest`; check `@AgentTool` bean is eager |
| Run stays `RUNNING`, step `RUNNING` with expired lease | worker is disabled (`WEFT_WORKER_ENABLED=false`), reaper not running, or all worker threads blocked | `step_runs.lease_expires_at < now()`; startup log `Worker … online`; `weft_worker_enabled`; reaper logs `Recovered expired lease` |
| Step fails, error `Tool 'x' failed: …` and is not retried | handler threw a non-`ToolException` exception → permanent by design | `step_attempts.error`; throw `ToolException(msg, true)` for transient failures |
| Step fails with `HTTP 422 from refund issue …` | business/validation 4xx mapped as permanent (`ToolHttp.isRetryable`) | `RefundTools`/`ToolHttp`; demo controller error body |
| Run `FAILED` with `Condition for step '<key>' failed: …` | a `when` expression referenced a missing property, or evaluated to non-boolean | `run_events.payload` for `run.failed`; `Expressions.evaluate` semantics |
| Run parked at approval forever | no one decided, approval timeout is long/zero? (timeout min 1), reaper disabled | `step_runs.status='WAITING_APPROVAL'`, `approval_expires_at`; decide via API; check reaper |
| `401 UNAUTHORIZED` on every API call | missing/wrong Basic credentials or JWT; `weft.security.mode` mismatch | `WWW-Authenticate` header; auth server/JWT config (`spring.security.oauth2.resourceserver.jwt.*`); demo users/password = username |
| `403 FORBIDDEN` from the URL gate | authenticated user lacks `RUNNER`/`ADMIN` (e.g. `finance` submitting) | security chain decision logs (`logging.level.org.springframework.security=DEBUG`); `weft.security.runner-role`/`admin-role` |
| `403 ROLE_REQUIRED` on a decision | approver has no role in the snapshotted `approverRoles` | `GET /api/runs/{id}` → `steps[].approverRoles`; `run.definition`; JWT roles claims / `Principal.roles()` |
| `403 SELF_APPROVAL_FORBIDDEN` / `403 SOD_UNVERIFIABLE` | `.separationOfDuties(true)`: voter equals `runs.created_by`, or run has no recorded creator | `SELECT created_by FROM runs WHERE id=…`; check the security resolver is active and the submitter was authenticated |
| `409 ALREADY_DECIDED` on a decision | same subject already voted the opposite way on this step | `approval_decisions` for the step; same-decision repeats are idempotent 200 |
| `409 APPROVAL_NOT_PENDING` on decision | step already approved/rejected/expired | `step_runs.status`, attempts |
| `409 RUN_NOT_FAILED` on retry | run is `RUNNING`/`WAITING_APPROVAL`/`SUCCEEDED`, or a concurrent retry already requeued it | `SELECT status FROM runs WHERE id=…`; only `FAILED` runs are retryable |
| `409 NO_FAILED_STEP` on retry | run failed outside a step (e.g. `when` condition evaluation error) | `SELECT step_key,status FROM step_runs WHERE run_id=…`; no `FAILED` row to requeue |
| Run stays `FAILED` after `POST .../retry` | URL gate rejected (401/403) or worker disabled on all instances | response code; `WEFT_WORKER_ENABLED`; check `step.retry_requested` event and `weft_steps_manual_retries_total` |
| `500` on `GET /actuator/prometheus` with `Accept: application/json` | Prometheus endpoint negotiation quirk in this demo stack; scrape with default/plain headers | use `curl` (no JSON Accept) or Prometheus itself |
| `404`/`401` changes after adding the security starter | Boot auto-config active and security chain enforcing rules | check `weft.security.enabled`; in legacy API-key mode exclude Boot security auto-configs too |
| `/weft/` assets 404 or `/weft` not redirecting | request went to a static handler without the starter web config, or app defined its own `WebMvcConfigurer` replacing `WeftWebConfig` without keeping the redirects | check `GET /weft/index.html` directly; if only `/weft` fails, add a redirect or link `/weft/index.html`; custom `SecurityFilterChain` must also permit `/weft/**` |
| Browser sign-in hangs or shows native Basic auth prompt | a fetch/XHR client called `/api/**` without `X-Requested-With: XMLHttpRequest`, so the server included `WWW-Authenticate` | add the header in custom frontends; curl/regular clients keep receiving the challenge |
| `weft_steps_stale_completions_total` grows | worker lost its lease (long pause, DB blip) and returned after re-claim | logs `Lost lease` / `Discarding stale`; heartbeat interval vs lease duration |
| Stale-worker counter incremented for final-attempt expiry | lease expired on last attempt; reaper failed run | `step.attempts` has `LEASE_EXPIRED`; error `Worker lease expired after N attempt(s)` |
| Grafana panels show "No data" | counter metric not yet created (zero-event counters are absent until first increment) or app restarted and the 15 min window/data source is empty | Prometheus `/api/v1/query?query=weft_…`; re-run a scenario |
| Flyway `Validate failed: checksum mismatch` on start | `V1__init.sql` was edited after being applied to this database | restore original migration; add a `V2__*.sql` instead |
| Integration test fails `Unable to find a @SpringBootConfiguration` | a new test lacks `classes = WeftDemoApplication.class` and is not in/under `dev.weft.demo` | test annotations in `weft-demo` (`AbstractEngineIT`, `AbstractEndToEndIT`, `ApiKeySecurityIT` use it explicitly) |
| Tests fail with missing Docker/Testcontainers | integration tests need Docker | `Abstract*IT` usage; unit tests in core/starter/security don't |
| Flyway `Validate failed: checksum mismatch` on `V2` | `V2__approval_authorization.sql` edited after it was applied | restore original; use additive migrations from now on |
| Consumer/plain app fails `No qualifying bean of type MeterRegistry` | a metrics component took `MeterRegistry` directly instead of `ObjectProvider` fallback | check `WeftMetrics`/`AgentToolAspect`; use the provided fallback pattern |

### Log lines worth grepping

```text
Registered @AgentTool '<name>' -> <Bean>#<method>
Registered N @AgentTool handler(s): [...]
Workflow '<name>' ready: version=N, steps=M
Worker worker-xxxxxxxx online (enabled=…, concurrency=…, lease=… ms)
Recovered expired lease on run <id> step <key> attempt a/max (previous worker <id>)
Discarding stale success|failure for step <id> attempt <n> from <worker>
Lost lease on step <id>; any late result will be discarded
Tool <name> succeeded|failed in <n> ms (run=<runId>)
Run <id> step <key> attempt a/max failed, retrying in <n> ms: <error>
Run <id> is waiting for approval on step <key>
Recovered expired lease on run <id> step <key> attempt a/max (previous worker <id>)
```

Approval decisions and rejections are previewed through the API views (`approvalDecisions[]`, `events[]`); the
Spring Security filter chain logs denials under `logging.level.org.springframework.security=DEBUG`.

`logback-spring.xml` (demo) prints `req=%X{requestId:-} run=%X{runId:-} step=%X{stepId:-}`, so filtering logs by
one run id shows the HTTP request, worker activity, and AOP tool lines together.

### Prometheus checks

Prometheus names are Micrometer dotted names with `_` separators and `_total` for counters; tags become labels
(sorted alphabetically in the exported text, e.g. `{application="weft",outcome="success",tool="lookup_order"}`).
`application="weft"` comes from the demo's `management.metrics.tags.application`. Handy queries:

```promql
sum by (status) (increase(weft_runs_finished_total[5m]))
sum by (type, outcome) (increase(weft_steps_attempts_total[5m]))
sum by (reason) (increase(weft_steps_retries_total[5m]))
histogram_quantile(0.95, sum by (le, tool) (rate(weft_tool_duration_seconds_bucket[5m])))
sum by (tool, outcome) (increase(weft_tool_invocations_total[5m]))
sum by (decision) (increase(weft_approvals_votes_total[5m]))
sum by (decision) (increase(weft_approvals_decisions_total[5m]))
sum by (type) (increase(weft_steps_manual_retries_total[5m]))
histogram_quantile(0.5, sum by (le) (rate(weft_approval_wait_seconds_bucket[5m])))
```

---

## 15. Invariants to preserve when changing the engine

1. **No worker write without ownership.** Every transition driven by a worker starts with
   `findByIdForUpdate(stepId)` + `owns(step, workerId, claimedAttempt)` in the same transaction as the change.
2. **Lock order is `step_runs` → `runs`.** Do not add a path that locks a run before its step; new reaper-like
   scans must use `FOR UPDATE SKIP LOCKED` and re-lock in the same order.
3. **Commit output and queue the successor atomically.** `steps.markSucceeded`, `attempts.finishOpen`,
   `step.succeeded`, context update, and `Advancer.startNextStep` all happen in one transaction; a crash either
   loses none of them or leaves the prior attempt recoverable by lease expiry.
4. **Attempt is the fencing token and is never reset.** Only `claimNext` increments it; requeue/failure SQL must
   not modify `attempt`.
5. **`started_at` is first-claim time; `scheduled_at` controls due time; `now()` is the database clock.**
6. **The run snapshot is the only input to execution.** `WorkerLoop`, `Advancer`, retry policy, and
   `RunViewFactory` read `run.definition()`; `workflows` is only read when creating a new run.
7. **Events are appended under the run lock** (or right after inserting the run in the same transaction) so
   `seq` stays gap-free and monotonic per run.
8. **Tool names are validated when a workflow is registered** and resolved again at execution; handlers must be
   side-effect-idempotent per `StepContext.idempotencyKey()` because execution is at-least-once.
9. **`ToolExecutor` only classifies; `StepLifecycleService` only transitions.** Retry, backoff, events, and
   metrics stay in the lifecycle service; tool code never writes to the database.
10. **Every approval decision is authorized under the locks.** Eligibility, SoD, duplicate/opposite vote, quorum
    count, insertion into `approval_decisions`, the state transition, events, and next-step queueing happen in
    one `step_runs → runs` transaction; denials write nothing.
11. **Manual retry never resets `attempt`.** It requeues the failed step with a raised `max_attempts` under the
    same `step_runs → runs` locks and keeps prior context; deleting prior approval decisions on retry is the only
    destructive part and events retain the audit history.
12. **Auto-configured beans are optional and conditional.** Any new starter bean should use
    `@ConditionalOnMissingBean`, be registered in an auto-configuration listed in `AutoConfiguration.imports`, and
    have a test proving user replacement and `weft.enabled=false`/`weft.http.enabled=false`/`weft.aop.enabled=false`
    back-off where applicable.
11. **`weft-core` stays web/AOP-free.** HTTP status is an `int` in `ApiException`; controllers, filters, and
    aspects live in the starter. JSON conversion for tools belongs in `JsonCodec`, not in the web layer.
12. **Scheduled worker methods are cheap no-ops when `weft.worker.enabled=false`.**
13. **Stored snapshots remain readable with future code.** Add fields; do not rename or change the meaning of
    existing fields/types used by old runs. Incoming JSON definitions are strict; stored JSON is lenient.

Following these rules keeps the crash-recovery and idempotency tests meaningful. When one has to change, update
`EngineIT`/`EndToEndIT` and this document in the same commit.
