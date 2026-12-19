# API & configuration reference

Base URL in local development: `http://localhost:8088`. All request and response bodies are JSON
(`Content-Type: application/json`) unless noted. The demo dashboard is served at `/` by `weft-demo`.

## Using weft from Java

`weft-spring-boot-starter` brings in `weft-core`, Spring Web, Spring AOP, validation, Flyway (PostgreSQL dialect),
PostgreSQL JDBC, and Micrometer. It does **not** bring actuator or a Prometheus registry; add those if you want
`/actuator/prometheus` like the demo does.

```xml
<dependency>
    <groupId>dev.weft</groupId>
    <artifactId>weft-spring-boot-starter</artifactId>
    <version>1.0.0</version>
</dependency>
```

(The modules are installed to your local Maven repository with `./mvnw -DskipTests install`; they are not on Maven
Central.)

### Workflows — Java DSL

Declare one `Workflow` bean per workflow. The starter's `WorkflowRegistrar` (an `ApplicationRunner`) publishes
them at startup, after tools are scanned and before the app is considered ready. Identical definitions are left
alone; a changed Java definition bumps the version. The builder produces the same serialisable `WorkflowDefinition`
used by the JSON API.

```java
@Bean
Workflow refundTriage() {
    return Workflow.named("refund-triage")
            .description("Classify, look up, approve if needed, refund, reply")
            .step("triage", s -> s.name("Classify request")
                    .retry(2, 200, 2.0, 1000)
                    .llmJson("You are a refund triage classifier...", "Message: {{ input.message }}"))
            .step("lookup_order", s -> s.retry(4, 300, 2.0, 2000).tool("lookup_order"))
            .step("approval", s -> s
                    .when("input.amount > 250 or steps.triage.output.risk == 'high'")
                    .approval("Approve refund of INR {{ input.amount }}?", 3600))
            .step("issue_refund", s -> s.when("steps.triage.output.decision == 'approve'")
                    .retry(4, 300, 2.0, 2000).tool("issue_refund"))
            .step("reply", s -> s.when("steps.triage.output.decision == 'approve'")
                    .llm("You are a warm, concise customer support agent.",
                            "Write the reply to {{ input.customerName }} about {{ input.orderId }}."))
            .build();
}
```

`StepBuilder` methods (each step has exactly one action; mixing action types on one step throws):

| Method | Meaning |
|---|---|
| `.name(String)` | Human label (defaults to the step key) |
| `.when(String)` | SpEL guard; false records the step `SKIPPED` |
| `.retry(RetryPolicy)` / `.retry(maxAttempts, initialDelayMs, multiplier, maxDelayMs)` | Retry policy; omit for a single attempt |
| `.llm(LlmConfig)`, `.llm(system, prompt)`, `.llm(model, system, prompt, temperature, maxTokens, expectJson)`, `.llmJson(system, prompt)` | `llm` step; `llmJson` sets `expectJson=true`, temperature 0, 512 max tokens |
| `.http(HttpConfig)`, `.http(method, url)`, `.http(method, url, headers, body, timeoutSeconds)` | Declarative `http` step |
| `.approval(ApprovalConfig)`, `.approval(description)`, `.approval(description, timeoutSeconds)` | Human approval step |
| `.tool(toolName)` / `.tool(ToolConfig)` | `tool` step referencing a registered handler |

`Workflow.Builder` also accepts a pre-built `StepBuilder` via `.step(StepBuilder)`. Steps run strictly in the order
they were added.

### Tools — `@AgentTool` + Spring AOP

Write a normal Spring bean with a public, non-static, non-final method that takes exactly one
`dev.weft.tool.StepContext` parameter and returns any JSON-serialisable value. Annotate it with
`@dev.weft.tool.AgentTool`:

```java
@Component
public class CrmTools {

    private final RestClient client;

    public CrmTools(RestClient weftDemoClient) { this.client = weftDemoClient; }

    @AgentTool(name = "lookup_order", description = "Looks up an order in the CRM")
    public CrmOrder lookupOrder(StepContext ctx) {
        RefundInput input = ctx.input(RefundInput.class);
        try {
            return client.get()
                    .uri("/orders/{id}?fault={fault}", input.orderId(), "none")
                    .header("X-Run-Id", ctx.runId().toString())
                    .retrieve()
                    .body(CrmOrder.class);
        } catch (RestClientResponseException e) {
            throw new ToolException("HTTP " + e.getStatusCode().value() + " from CRM", e.getStatusCode().value() >= 500);
        }
    }
}
```

- **Name:** `@AgentTool(name = "…")`; when `name` is blank the Java method name is used. Names must match
  `[A-Za-z][A-Za-z0-9_.-]{0,63}` and be unique across the application.
- **Discovery:** `AgentToolScanner` runs after singleton initialisation, finds annotated methods on bean target
  classes, validates the signature, and registers a handler in the `ToolRegistry` under the tool name. Invalid
  signatures, non-public/non-final/static methods, and duplicate names fail startup with a clear exception.
- **Invocation:** `ToolExecutor` looks the handler up by `definition.effectiveToolName()` (the `tool.name`, or the
  step key when blank), calls it, times it, and normalises the return value with Jackson
  (`mapper.convertValue(value, Object.class)`). Records/POJOs become JSON objects, `null`/`void` becomes `{}`.
- **AOP:** registered handlers invoke the Spring proxy, so `AgentToolAspect` (`@Around("@annotation(tool)")`)
  records the `weft.tool.invocations` counter and `weft.tool.duration` timer (tags `tool`, `outcome`) and logs
  `Tool <name> succeeded|failed in N ms (run=<runId>)`. `weft.aop.enabled=false` removes the aspect/proxying;
  tools still execute. Metric recording failures never affect tool execution.
- **Errors:** throw `new ToolException(message, retryable)` (or `ToolException.retryable(msg)` /
  `ToolException.permanent(msg)`) to control whether the engine schedules another attempt. Any other exception
  from a handler is wrapped as a non-retryable `ToolException("Tool '<name>' failed: …")`. An unknown tool at
  execution time is non-retryable (registration-time validation prevents it in normal operation).
- **Tool code is live Java, not snapshotted:** redeploying a changed handler affects in-flight runs when they next
  execute that tool. Only workflow definitions are snapshotted per run.

`StepContext` (read-only snapshot for one step attempt):

| Method | Returns |
|---|---|
| `runId()`, `workflowName()`, `workflowVersion()`, `stepKey()`, `attempt()`, `baseUrl()` | run/step metadata |
| `idempotencyKey()` | `"<runId>:<stepKey>"`; identical on every retry and crash replay of this step |
| `input()` | unmodifiable run input map |
| `<T> input(Class<T>)` | whole input converted to a record/POJO via Jackson |
| `<T> input(String field, Class<T>)` | one top-level input field converted; `null` when absent |
| `outputs()`, `output(String stepKey)`, `hasOutput(String stepKey)` | raw committed outputs of earlier steps |
| `<T> output(String stepKey, Class<T>)` | committed output converted to a record/POJO; throws `IllegalArgumentException` if the step has not committed an output |

`ToolRegistry` can also be used programmatically: `register(name, StepHandler)` (duplicate = error), `find(name)`,
`contains(name)`, `names()` (sorted), `size()`. A custom `ToolRegistry` bean replaces the auto-configured one and is
what `WorkflowValidator` checks against.

### Auto-configuration and overriding

Registered through `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`; nothing in
`weft-core` or the starter is component-scanned. Classes are non-final with explicit constructors so CGLIB proxies
work.

| Auto-configuration | Condition | Beans |
|---|---|---|
| `WeftAutoConfiguration` (`before = TaskSchedulingAutoConfiguration`) | `@ConditionalOnClass({JdbcClient, PlatformTransactionManager, MeterRegistry})`, `weft.enabled=true` (missing = true); `@EnableConfigurationProperties(WeftProperties)`, `@EnableScheduling` | `Clock`; `stepExecutor` (virtual threads, `@Bean(name="stepExecutor", destroyMethod="close")`); `HttpClient`; `taskScheduler`; `JsonCodec`; `Expressions`; `ToolRegistry`; `ToolExecutor`; `AgentToolScanner`; `WorkflowStore`; `WorkflowValidator`; `WorkflowService`; `WorkflowRegistrar`; `RunStore`; `StepStore`; `AttemptStore`; `EventStore`; `RunViewFactory`; `WeftMetrics`; `Advancer`; `StepLifecycleService`; `RunService`; `ApprovalService`; `LlmPricing`; `MockLlmProvider` or `OpenAiCompatibleLlmProvider`; `LlmExecutor`; `HttpExecutor`; `WorkerLoop` |
| `WeftWebAutoConfiguration` (`after = WeftAutoConfiguration`) | servlet web app, `DispatcherServlet` + `JdbcClient` on classpath, `RunService` bean present, `weft.http.enabled=true` (missing = true) | `RunController`, `WorkflowController`, `StatsController`, `ApiExceptionHandler`, `RequestIdFilter`, `WeftWebConfig` |
| `WeftAopAutoConfiguration` (`after = WeftAutoConfiguration`) | `Aspect`, `@EnableAspectJAutoProxy`, `MeterRegistry` on classpath, `ToolRegistry` bean present, `weft.aop.enabled=true` (missing = true) | `@EnableAspectJAutoProxy(proxyTargetClass = true)` + `AgentToolAspect` |

LLM provider selection in `WeftAutoConfiguration`:

| `weft.llm.provider` | No user `LlmProvider` bean | User defines an `LlmProvider` bean |
|---|---|---|
| `mock` or absent | `MockLlmProvider` | user's bean (auto provider backs off via `@ConditionalOnMissingBean`) |
| `openai` | `OpenAiCompatibleLlmProvider` | user's bean |
| anything else | none — a user `LlmProvider` bean must exist, otherwise `LlmExecutor` creation fails at startup |

Every bean uses `@ConditionalOnMissingBean` (the executor uses `@ConditionalOnMissingBean(name="stepExecutor")`),
so defining e.g. a `@Bean Clock`, `JsonCodec`, `ToolRegistry`, `WorkerLoop`, or `LlmProvider` replaces the
auto-configured one. When `weft.enabled=false`, no weft beans at all are registered (web and AOP configs also back
off because their required beans are absent). `weft.worker.enabled=false` keeps every bean, including
`WorkerLoop`, but its scheduled `poll`/`heartbeat`/`reap` methods return immediately, giving an API-only node.

## HTTP API

The endpoints below exist when the starter's web auto-configuration is active (`weft.http.enabled=true`, default).
Set it to `false` for a worker-only application. `/api/demo/**` and the dashboard belong to `weft-demo`, not the
starter.

### Conventions

**Correlation.** Every response carries `X-Request-Id`. If the client sends a valid `X-Request-Id`
(`[A-Za-z0-9._-]{1,64}`) it is echoed; otherwise one is generated. The id appears in log lines (`req=…`) and in
error bodies. Every run and step log line also carries `run=<runId>` and `step=<stepKey>`; AOP tool log lines carry
the same MDC fields.

**Errors.** Errors use one envelope:

```json
{
  "error": { "code": "APPROVAL_NOT_PENDING", "message": "Step 'approval' is not waiting for approval (status SUCCEEDED)" },
  "requestId": "9f2c1a7b",
  "timestamp": "2026-12-19T14:25:25.071Z"
}
```

Unauthorized write attempts (see [Auth](#auth)) return `401` with a shorter body:
`{"error":{"code":"UNAUTHORIZED","message":"A valid API key is required for this request."}}`.

**Error codes**

| HTTP | `error.code` | When |
|---:|---|---|
| 400 | `VALIDATION_FAILED` | Bean-validation failure (e.g. blank `workflow`) |
| 400 | `MALFORMED_REQUEST` | Unparseable JSON, wrong parameter type, missing required header |
| 400 | `INVALID_WORKFLOW` | Unknown JSON fields, bad keys, bad expressions, missing/mismatched config block, out-of-range retry/timeout, unknown tool handler |
| 400 | `INVALID_STATUS` | `GET /api/runs?status=…` is not one of the run statuses |
| 400 | `INVALID_IDEMPOTENCY_KEY` | `Idempotency-Key` longer than 200 characters |
| 400 | `INPUT_TOO_LARGE` | Run input JSON exceeds 64 KiB |
| 400 | `INVALID_DECISION` | `decision` is not `approve`/`reject`, or `decidedBy` > 80 / `comment` > 500 chars |
| 400 | `IDEMPOTENCY_KEY_REQUIRED`, `INVALID_REFUND` | Demo refund endpoint misuse |
| 401 | `UNAUTHORIZED` | Write request without the configured API key |
| 404 | `WORKFLOW_NOT_FOUND`, `RUN_NOT_FOUND`, `STEP_NOT_FOUND`, `ORDER_NOT_FOUND`, `NOT_FOUND` | Unknown resource / route |
| 409 | `IDEMPOTENCY_KEY_REUSED` | Same `Idempotency-Key`, different workflow or input |
| 409 | `NOT_AN_APPROVAL_STEP`, `APPROVAL_NOT_PENDING`, `RUN_NOT_WAITING` | Decision sent for a step/run that is not parked at approval |
| 422 | `REFUND_AMOUNT_INVALID` | Demo refund amount ≤ 0 or greater than the order amount |
| 500 | `INTERNAL_ERROR` | Unexpected server error (stack trace is logged, not returned) |
| 503 | `UPSTREAM_TIMEOUT`, `INTERRUPTED` | Demo CRM's simulated transient fault / interrupted simulated delay |

`ApiException` in `weft-core` stores the status as an `int` (helpers `badRequest`, `notFound`, `conflict`,
`unprocessable`, `serviceUnavailable`) so the core has no `spring-web` dependency; `ApiExceptionHandler` maps it to
the HTTP status and envelope.

### Auth

By default the API is open (it is a local demo). Set `WEFT_API_KEY` (`weft.api-key`) to require a key on every
non-GET `/api/**` request. `GET`, `HEAD`, `OPTIONS`, static assets and actuator stay open. Send the key as
`X-API-Key: <key>` or `Authorization: Bearer <key>`. Comparison is constant-time. This is deliberately a single
shared key, not a user system — see the README's limitations.

### Workflows

Workflows normally come from Java `Workflow` beans (above). The HTTP workflow API is a secondary, language-neutral
path: it stores JSON definitions that the same validator/snapshot machinery handles. A JSON `tool` step may only
reference a handler already registered in the running application; tool code itself is never uploaded through the
API.

#### `POST /api/workflows`

Register a workflow, or publish a new version of an existing one. Returns `201 Created` with the stored definition.
Registering an existing name increments its version; **in-flight runs keep the definition they started with**.

```bash
curl -s -X POST localhost:8088/api/workflows -H 'Content-Type: application/json' -d @workflow.json
```

#### `GET /api/workflows`, `GET /api/workflows/{name}`

List definitions, or fetch one by name (`404 WORKFLOW_NOT_FOUND` if absent). Workflows defined as Java beans are
included because the starter publishes them to the same store.

#### JSON definition format

Strict JSON: unknown fields are rejected at registration time so typos fail loudly. A step may carry only the
config block matching its type (`llm`, `http`, `tool` are required for their types; `approval` is optional), and
a config block for a different type is rejected.

```json
{
  "name": "refund-triage",
  "description": "Optional, up to 500 characters.",
  "steps": [
    {
      "key": "triage",
      "name": "Classify request with LLM",
      "type": "llm",
      "retry": { "maxAttempts": 2, "initialDelayMs": 200, "multiplier": 2.0, "maxDelayMs": 1000 },
      "llm": {
        "model": "gpt-4o-mini",
        "system": "You are a refund triage classifier. Reply with strict JSON only …",
        "prompt": "Customer: {{ input.customerName }}\nMessage: {{ input.message }}",
        "temperature": 0,
        "maxTokens": 200,
        "expectJson": true
      }
    },
    {
      "key": "lookup_order",
      "type": "tool",
      "when": "input.orderId != ''",
      "retry": { "maxAttempts": 4, "initialDelayMs": 300, "multiplier": 2.0, "maxDelayMs": 2000 },
      "tool": { "name": "lookup_order" }
    },
    {
      "key": "approval",
      "type": "approval",
      "when": "input.amount > 250 or steps.triage.output.risk == 'high'",
      "approval": {
        "description": "Approve a refund of INR {{ input.amount }} for {{ input.orderId }}?",
        "timeoutSeconds": 3600
      }
    }
  ]
}
```

**Validation rules** (`WorkflowValidator`)

| Field | Rule |
|---|---|
| `name` | `[a-z0-9][a-z0-9-]{1,63}` |
| `description` | ≤ 500 chars |
| `steps` | 1–50 steps |
| `steps[].key` | `[a-zA-Z][a-zA-Z0-9_]{0,39}`, unique, also the key under `steps.<key>.output` |
| `steps[].type` | `llm`, `http`, `approval`, or `tool` |
| `steps[].when` | optional SpEL boolean expression (validated at registration) |
| `retry.maxAttempts` | 1–10 (default 1 when `retry` is omitted) |
| `retry.initialDelayMs` | 0–60000 (default 250 when `retry` is present but fields are omitted) |
| `retry.multiplier` | 1.0–10.0 (default 2.0) |
| `retry.maxDelayMs` | 0–300000 (default 5000) |
| `llm` | required for `llm` steps; `prompt` required; `temperature` 0–2 (default 0); `maxTokens` 1–16384 (default 512); `expectJson` default false; `model` default from config |
| `http` | required for `http` steps; `url` starts with `http://`, `https://` or a `{{ … }}` placeholder; `method` one of GET/POST/PUT/PATCH/DELETE (default GET); `timeoutSeconds` 1–30 (default 10); header names `[A-Za-z0-9-]{1,64}` |
| `approval` | optional for `approval` steps; `timeoutSeconds` 1–2592000 (default 3600); `description` is a template rendered when the step parks; when omitted the prompt is `Approve step '<label>'?` |
| `tool` | required for `tool` steps; `name` optional (defaults to the step `key`), must match `[A-Za-z][A-Za-z0-9_.-]{0,63}` and exist in the running `ToolRegistry` at registration time |

**Templates and expressions**

`{{ expression }}` placeholders are rendered in `llm.system`, `llm.prompt`, `http.url`, `http.headers.*`,
`http.body`, and `approval.description`. `when` is a bare expression (no braces). Tool steps receive typed values
through `StepContext` instead of templates; the declarative fields of a tool step (`when`, `retry`, `tool.name`)
work like any other step.

The root object of every expression is:

| Name | Value |
|---|---|
| `input` | the run's immutable input map |
| `steps` | map of committed step outputs: `steps.<key>.output` (and `.output.<field>`) |
| `run` | `{ id, workflow, version, attempt }` |
| `attempt` | current attempt number of the step being rendered |
| `baseUrl` | `weft.base-url` (used for callbacks into the demo tools) |

Evaluation uses Spring's `SimpleEvaluationContext` with a `MapAccessor` only: property access, indexing, operators,
literals, and `and/or/not` work; type references (`T(…)`), constructors, and method calls do not. A missing
property makes the expression fail — a step whose condition cannot be evaluated fails the run; a step whose
request/prompt cannot be rendered fails as a non-retryable step error.

Rendering is textual: maps and lists are serialized as JSON, `null` becomes `""`. It is **not** JSON-escaping — see
the limitations in the README. Prefer a Java tool step when payloads need proper typing/serialisation.

**Step semantics worth knowing**

- Steps run sequentially, top to bottom. A step whose `when` is false is recorded as `SKIPPED` (with a
  `step.skipped` event) and the run moves on.
- `approval` steps always get `maxAttempts = max(3, retry.maxAttempts)` so a worker crash in the tiny window
  between claiming and parking the step is recoverable.
- `expectJson: true` parses the LLM reply (after stripping a ```json fence) and requires a JSON object; a
  non-object reply is a retryable `LlmException`. `expectJson: false` returns parsed JSON if the text happens to be
  JSON, otherwise the raw text.
- `http` steps treat 2xx as success. 408, 425, 429, 5xx, timeouts and I/O errors are retryable; other non-2xx are
  terminal for the attempt. JSON responses are parsed into objects/arrays, other bodies are returned as strings.
  Redirects are not followed.
- `tool` steps dispatch to a `StepHandler` registered in the `ToolRegistry` (for example an `@AgentTool` method).
  Return values are normalised to JSON-compatible maps/lists/scalars (`null` → `{}`). `ToolException(retryable)`
  controls retry; any other exception is non-retryable. Duration is recorded on the attempt/step and reported in
  `step.durationMs`.
- Retries use exponential backoff `min(initialDelayMs × multiplier^(attempt−1), maxDelayMs)`, rotated by a random
  jitter factor in `[0.8, 1.2]`.
- An LLM provider failure is retryable for 408, 409, 429, 5xx, timeouts, I/O errors, malformed provider JSON, and
  a missing `choices[0].message.content`.

### Runs

#### `POST /api/runs`

```bash
curl -s -X POST localhost:8088/api/runs \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: order-1042-refund-1' \
  -d '{"workflow":"refund-triage","input":{"orderId":"ORD-2087","customerName":"Meera Iyer","amount":199,"message":"I want a refund for this book.","fault":"none"}}'
```

- `201 Created` for a new run; `200 OK` when an `Idempotency-Key` replays an existing run.
- Response header `Idempotency-Replayed: true|false`.
- Body is the full run detail (below).
- `Idempotency-Key` is optional; when present it is stored in a unique index together with a SHA-256 fingerprint of
  `workflow + "\n" + canonical input JSON`. Replaying the same key with the same fingerprint returns the original
  run and never creates a second one (even under concurrent submissions — the loser of the unique-index race
  re-reads the winner). Reusing a key with a different workflow or input returns `409 IDEMPOTENCY_KEY_REUSED`.
- Input is a free-form JSON object, ≤ 64 KiB. Each workflow defines what keys it needs. `refund-triage` expects
  `orderId`, `customerName`, `amount` (number), `message`, and optional `fault` (`"none"` or `"transient"`).

#### `GET /api/runs?status=&limit=`

Returns an array of `RunSummary`, newest first. `status` is optional and one of `RUNNING`, `WAITING_APPROVAL`,
`SUCCEEDED`, `FAILED`. `limit` defaults to 50 and is clamped to 1–200.

```json
{
  "id": "48481889-8ade-4318-9f94-ccd8483a3c88",
  "workflow": "refund-triage",
  "workflowVersion": 2,
  "status": "RUNNING",
  "currentStepKey": "issue_refund",
  "createdAt": "2026-12-19T14:25:23.770524Z",
  "durationMs": 1840,
  "input": { "orderId": "ORD-2087", "amount": 199, "...": "..." },
  "stepsTotal": 3
}
```

#### `GET /api/runs/{runId}`

Returns `RunDetail`:

| Field | Meaning |
|---|---|
| `id`, `workflow`, `workflowVersion`, `status` | run identity and state |
| `input` | submitted input |
| `error` | terminal error message (null unless failed) |
| `createdAt`, `startedAt`, `finishedAt`, `durationMs` | timestamps; `durationMs` is `finishedAt − createdAt` once terminal, otherwise live |
| `steps[]` | one entry per materialized step, ordered by `index`: `id`, `key`, `name`, `index`, `type` (`llm`/`http`/`approval`/`tool`), `status`, `attempt`, `maxAttempts`, `scheduledAt`, `startedAt`, `finishedAt`, `durationMs`, `output`, `error`, `approvalPrompt`, `approvalExpiresAt`, `approvedBy`, `decidedAt`, `llm` (`model`, `promptTokens`, `completionTokens`, `costMicros`), `attempts[]` |
| `steps[].attempts[]` | `attempt`, `status` (`RUNNING`, `WAITING`, `SUCCEEDED`, `FAILED`, `LEASE_EXPIRED`, `APPROVED`, `REJECTED`, `EXPIRED`), `error`, `startedAt`, `finishedAt`, `durationMs` |
| `events[]` | append-only audit trail, ordered by `seq`: `seq`, `type`, `payload`, `createdAt` |

Run statuses: `RUNNING`, `WAITING_APPROVAL`, `SUCCEEDED`, `FAILED`.
Step statuses: `QUEUED`, `RUNNING`, `RETRY_SCHEDULED`, `WAITING_APPROVAL`, `SUCCEEDED`, `FAILED`, `SKIPPED`.

Event types: `run.created`, `step.queued`, `step.skipped`, `step.succeeded`, `step.attempt_failed`,
`step.retry_scheduled`, `step.lease_expired`, `step.failed`, `approval.requested`, `approval.approved`,
`approval.rejected`, `approval.expired`, `run.succeeded`, `run.failed`.

`step.retry_scheduled` payload has `reason: "error" | "lease_expired"`, `delayMs`, `attempt`, `nextAttempt`.

For a `tool` step, `llm` is null and `output` is whatever the handler returned after JSON normalisation (for example
`{"refundId":"RF-…","status":"issued","replayed":false,…}`).

#### `POST /api/runs/{runId}/steps/{stepId}/decision`

Decide a parked approval step.

```bash
curl -s -X POST localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision \
  -H 'Content-Type: application/json' \
  -d '{"decision":"approve","decidedBy":"meera@support","comment":"Verified with customer"}'
```

| Field | Rules |
|---|---|
| `decision` | `approve` or `reject` (case-insensitive, required) |
| `decidedBy` | optional, ≤ 80 chars, defaults to `reviewer` |
| `comment` | optional, ≤ 500 chars |

Returns `200` with the updated `RunDetail`.

- **Approve:** the step becomes `SUCCEEDED` with output `{"approved":true,"decidedBy":"…","comment":"…","decidedAt":"…"}`,
  the next eligible step is queued in the same transaction, and the run returns to `RUNNING` (or completes if no
  steps remain).
- **Reject:** the step becomes `FAILED`, the run becomes `FAILED` with `error`, nothing further is queued, so no
  later side effects (e.g. the refund) happen.
- Deciding an already-decided step (or a run that is no longer waiting) returns `409 APPROVAL_NOT_PENDING` /
  `409 RUN_NOT_WAITING`; the decision is atomic and cannot be applied twice.
- If nobody decides before `approval.timeoutSeconds`, the reaper fails the step and run with
  `Approval timed out after Ns` (`approval.expired` event).

### Stats

#### `GET /api/stats`

Cheap snapshot for the dashboard header (Prometheus remains the source of truth for time series). The core fields
come from the engine tables; application-specific counters are contributed flat into the same object by
`StatsExtension` beans (`key()` → `value()`), which is how `weft-demo` adds `refundsInLedger` without the starter
depending on demo tables.

```json
{
  "runsTotal": 1362,
  "runsByStatus": { "RUNNING": 0, "WAITING_APPROVAL": 0, "SUCCEEDED": 1362, "FAILED": 0 },
  "stepRetries": 201,
  "leaseRecoveries": 1,
  "refundsInLedger": 1361,
  "llmPromptTokens": 275752,
  "llmCompletionTokens": 126785,
  "llmCostMicros": 117251
}
```

`stepRetries` counts `step.retry_scheduled` events; `leaseRecoveries` counts attempts with status `LEASE_EXPIRED`.

## Demo application endpoints (`weft-demo`)

### Demo stand-in systems

These stand in for external systems so the demo runs offline. The demo's Java tools call them over HTTP on
`weft.base-url` using Spring's `RestClient` — just as a real `@AgentTool` would call a real CRM or payments API.

#### `GET /api/demo/orders`

Lists the four demo orders used by the dashboard's scenario picker.

| Order | Customer | Item | Amount (INR) |
|---|---|---|---:|
| `ORD-1042` | Aarav Sharma | Noise-cancelling headphones | 1499 |
| `ORD-2087` | Meera Iyer | Python Crash Course | 199 |
| `ORD-3150` | Rohan Verma | Smartwatch | 5999 |
| `ORD-4004` | Sneha Kapoor | Mechanical keyboard | 899 |

#### `GET /api/demo/crm/orders/{orderId}`

Query parameters:

| Param | Meaning |
|---|---|
| `fault=transient` | The first **two** calls for the same `X-Run-Id` + `orderId` pair return `503 UPSTREAM_TIMEOUT`; the third succeeds. Used to exercise retries. |
| `delayMs=<n>` | Optional 0–15000 ms artificial delay (clamped). Used by `crash-probe`'s `slow_lookup` HTTP step to keep work in flight while the app is killed. Returns `503 INTERRUPTED` if the thread is interrupted. |

Returns `{ orderId, customerName, item, amount, currency, eligibleForRefund, source }`, or `404 ORDER_NOT_FOUND`.

The demo's `CrmTools.lookupOrder` (`@AgentTool(name = "lookup_order")`) calls this endpoint with the header
`X-Run-Id: <runId>` and a `fault` taken from run input. It converts 408/425/429/5xx responses and I/O errors into
retryable `ToolException`s; other 4xx responses are permanent.

#### `POST /api/demo/refunds`

Header `Idempotency-Key` (required, ≤ 200 chars). Body `{ "orderId": "ORD-2087", "amount": 199, "reason": "…" }`.

The refund is recorded in the `demo_refunds` table keyed by the idempotency key (primary key). The first call
inserts a row and returns `"replayed": false`; any later call with the same key returns the **same** `refundId`
with `"replayed": true` and does not insert again. The refund ID is the first 8 hex characters of
`SHA-256(idempotencyKey)`, prefixed `RF-`, so it is stable by construction.

```json
{
  "refundId": "RF-FABFFD75", "orderId": "ORD-2087", "amount": 199.0, "currency": "INR",
  "status": "issued", "replayed": true, "ledgerTotal": 1361
}
```

| HTTP | Code | When |
|---:|---|---|
| 400 | `IDEMPOTENCY_KEY_REQUIRED` / `INVALID_IDEMPOTENCY_KEY` / `INVALID_REFUND` | Missing key, key too long, or missing `orderId`/`amount` |
| 404 | `ORDER_NOT_FOUND` | Unknown order |
| 422 | `REFUND_AMOUNT_INVALID` | Amount ≤ 0 or > order amount |

The demo's `RefundTools.issueRefund` (`@AgentTool(name = "issue_refund")`) reads `RefundInput` (typed) and the
`triage` step's `TriageResult` (typed) from `StepContext`, and sends `Idempotency-Key: <runId>:issue_refund` via
`ctx.idempotencyKey()`.

### Actuator & UI (demo)

| Path | Purpose |
|---|---|
| `GET /` | Vanilla-JS dashboard (launch scenarios, watch runs, approve/reject, inspect steps/attempts/events) |
| `GET /actuator/health` (+ `/liveness`, `/readiness`) | Health probes; details hidden (`show-details: never`) |
| `GET /actuator/prometheus` | Prometheus scrape endpoint (demo adds actuator + `micrometer-registry-prometheus`) |
| `GET /actuator/metrics`, `/actuator/metrics/{name}` | Micrometer metric inspection |
| `GET /actuator/info` | Empty info endpoint |

### Metrics (as exported on `/actuator/prometheus`)

All meters carry `application="weft"` (demo sets `management.metrics.tags.application`).

| Metric | Type | Tags | Meaning |
|---|---|---|---|
| `weft_runs_submitted_total` | counter | `workflow` | Runs accepted (new run created). The Micrometer name is `weft.runs.submitted`; a trailing `created` would be dropped by Micrometer's Prometheus naming. |
| `weft_runs_finished_total` | counter | `workflow`, `status` | Runs reaching `SUCCEEDED` / `FAILED` |
| `weft_steps_attempts_total` | counter | `type`, `outcome` (`succeeded`, `failed`, `lease_expired`) | Attempt outcomes |
| `weft_steps_retries_total` | counter | `type`, `reason` (`error`, `lease_expired`) | Retries scheduled |
| `weft_steps_skipped_total` | counter | `type` | Steps skipped by a false `when` |
| `weft_steps_stale_completions_total` | counter | — | Late results discarded by fencing (created lazily on first increment) |
| `weft_step_duration_seconds` | timer (histogram buckets) | `type`, `status` | Step attempt duration |
| `weft_approvals_pending` | gauge | — | Approval steps currently `WAITING_APPROVAL` |
| `weft_approvals_requested_total` | counter | — | Approval steps parked |
| `weft_approvals_decisions_total` | counter | `decision` (`approved`, `rejected`, `expired`) | Approval outcomes |
| `weft_approval_wait_seconds` | timer (histogram buckets) | `decision` | Time a run waited for a human |
| `weft_llm_tokens_total` | counter | `model`, `kind` (`prompt`, `completion`) | Estimated/actual tokens |
| `weft_llm_cost_micros_total` | counter | `model` | List-price cost estimate (micro-dollars) |
| `weft_tool_invocations_total` | counter (**AOP**) | `tool`, `outcome` (`success`, `error`) | Calls to `@AgentTool` methods, recorded by `AgentToolAspect` |
| `weft_tool_duration_seconds` | timer (histogram buckets, **AOP**) | `tool`, `outcome` | Wall-clock time inside `@AgentTool` methods |

`AgentToolAspect` records the tool metrics around every annotated method invocation (excluding the engine's
retry/backoff wait). The provisioned Grafana dashboard has 24 panels including tool invocation rate and tool
duration p50/p95/p99 by tool.

## Configuration

Every `weft.*` property has a default via `@DefaultValue` on `WeftProperties`; zero weft configuration works. The
demo's `application.yml` maps the environment variables below. Any property can also be set as
`--weft.<name>=…` or in `application.yml`.

| Variable | Property | Default | Purpose |
|---|---|---|---|
| `SERVER_PORT` | `server.port` | `8088` | HTTP port (demo) |
| `WEFT_ENABLED` | `weft.enabled` | `true` | Master switch for all weft auto-configuration |
| `WEFT_HTTP_ENABLED` | `weft.http.enabled` | `true` | Optional starter HTTP API; `false` = no weft endpoints |
| `WEFT_AOP_ENABLED` | `weft.aop.enabled` | `true` | `AgentToolAspect` + AOP proxying; `false` = tools run uninstrumented |
| `WEFT_API_KEY` | `weft.api-key` | empty (off) | Require `X-API-Key`/Bearer on non-GET `/api/**` (trimmed) |
| `WEFT_BASE_URL` | `weft.base-url` | `http://localhost:8088` | Base URL tools use to call the demo CRM/refunds endpoints |
| `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD` | `spring.datasource.*` (demo) | `localhost`, `5433`, `weft`, `weft`, `weft` | PostgreSQL connection |
| `DB_POOL_SIZE` | `spring.datasource.hikari.maximum-pool-size` | `16` | Hikari maximum pool size |
| `WEFT_WORKER_ENABLED` | `weft.worker.enabled` | `true` | Run polling worker, heartbeat, reaper in this process |
| `WEFT_WORKER_CONCURRENCY` | `weft.worker.concurrency` | `8` | Max steps in flight per instance (clamped to ≥ 1) |
| `WEFT_WORKER_POLL_INTERVAL_MS` | `weft.worker.poll-interval-ms` | `100` | Safety-net poll interval (workers also poll immediately after finishing a step) |
| `WEFT_WORKER_LEASE_DURATION_MS` | `weft.worker.lease-duration-ms` | `10000` | How long a claimed step's lease lasts without a heartbeat |
| `WEFT_WORKER_HEARTBEAT_INTERVAL_MS` | `weft.worker.heartbeat-interval-ms` | `2000` | Lease-extension interval |
| `WEFT_WORKER_REAPER_INTERVAL_MS` | `weft.worker.reaper-interval-ms` | `2000` | Sweep interval for expired leases and approvals |
| `WEFT_LLM_PROVIDER` | `weft.llm.provider` | `mock` | `mock` (offline, deterministic), `openai` (any OpenAI-compatible `/chat/completions`), or anything else when you supply your own `LlmProvider` bean |
| `WEFT_LLM_BASE_URL` | `weft.llm.base-url` | `https://api.openai.com/v1` | Provider base URL when `openai` |
| `WEFT_LLM_API_KEY` | `weft.llm.api-key` | empty | Provider key when `openai` |
| `WEFT_LLM_MODEL` | `weft.llm.default-model` | `gpt-4o-mini` | Default model for `llm` steps without `model` |
| `WEFT_LLM_TIMEOUT_SECONDS` | `weft.llm.timeout-seconds` | `30` | Provider request timeout |
| `WEFT_LLM_INPUT_USD_PER_M` | `weft.llm.input-usd-per-million-tokens` | `0.15` | Price used to estimate cost |
| `WEFT_LLM_OUTPUT_USD_PER_M` | `weft.llm.output-usd-per-million-tokens` | `0.60` | Price used to estimate cost |

`WEFT_WORKER_ENABLED=false` turns an instance into an API-only node; such an instance can still submit runs and
record approval decisions while other instances (with the worker enabled) execute them. The `WeftProperties`
record's compact constructors also trim/normalise directly constructed values (blank strings → defaults, worker
concurrency ≥ 1, positive intervals, non-negative prices).

**Mock LLM behaviour** (`MockLlmProvider`): a deterministic heuristic stand-in, not a language model. It returns
the triage JSON (risk `high` on words like "chargeback", "lawyer", "legal", "fraud", "angry"; otherwise `low`), a
refund reply templated from the prompt and the refund tool output, or `{"mock":true,"summary":"…"}` for any other
prompt. Token counts are estimated as `ceil(chars / 4)`. It is selected when `weft.llm.provider=mock` (the default)
unless the application defines its own `LlmProvider` bean.
