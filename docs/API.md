# API & configuration reference

Base URL in local development: `http://localhost:8088`. All request and response bodies are JSON
(`Content-Type: application/json`) unless noted. The demo dashboard is served at `/` by `weft-demo`.

## Using weft from Java

`weft-spring-boot-starter` brings in `weft-core`, Spring Web, Spring AOP, validation, Flyway (PostgreSQL dialect),
PostgreSQL JDBC, and Micrometer. It does **not** bring actuator or a Prometheus registry; add those if you want
`/actuator/prometheus` like the demo does. `weft-spring-security-starter` is an optional module that adds Spring
Security (HTTP Basic or OAuth2 resource server) and a `PrincipalResolver`; it depends on the web starter. The web
starter also serves the generic customizable operations dashboard at `/weft/` (static assets, API-only; see
[Bundled operations dashboard](#bundled-operations-dashboard-weft)).

```xml
<dependency>
    <groupId>dev.weft</groupId>
    <artifactId>weft-spring-boot-starter</artifactId>
    <version>1.2.0</version>
</dependency>
<!-- optional: HTTP API security + authenticated principals for approval roles -->
<dependency>
    <groupId>dev.weft</groupId>
    <artifactId>weft-spring-security-starter</artifactId>
    <version>1.2.0</version>
</dependency>
```

The modules are published to GitHub Packages by the `Publish packages` workflow on `v*` tags and can be installed
locally with `./mvnw -DskipTests install`; they are not on Maven Central. A plain Boot app with no actuator has no
`MeterRegistry` bean: the starter falls back to an in-process `SimpleMeterRegistry` so it still starts, and uses
your/actuator's registry whenever one exists.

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
                    .approval("Approve refund of INR {{ input.amount }}?", 3600)
                    .approvers("REVIEWER", "FINANCE")
                    .requiredApprovals(2)
                    .separationOfDuties(true))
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
| `.approval(ApprovalConfig)`, `.approval(description)`, `.approval(description, timeoutSeconds)` | Human approval step (single approver, no role restriction by default) |
| `.approvers(String...)` | Roles eligible to decide an approval step (any one of them); empty = any authenticated approver |
| `.requiredApprovals(int)` | Distinct approving principals needed before the step succeeds (default 1; 1–10) |
| `.separationOfDuties(boolean)` | When true, the run's creator cannot decide this step; a run without a recorded creator cannot be decided |
| `.tool(toolName)` / `.tool(ToolConfig)` | `tool` step referencing a registered handler |

`Workflow.Builder` also accepts a pre-built `StepBuilder` via `.step(StepBuilder)`. Steps run strictly in the order
they were added.

### Approval authorization

Approval policy lives on the step's `ApprovalConfig` and is snapshotted with the workflow definition. `weft-core`
models the caller as `dev.weft.auth.Principal(String subject, Set<String> roles)`. Roles are normalised to trimmed
upper-case names with a leading `ROLE_` removed (`request` is case-insensitive, `hasRole`/`hasAnyRole` compare the
normalised form). Weft **never stores users or passwords** — authentication belongs to the host application.

| Field | Default | Rule |
|---|---|---|
| `approverRoles` | empty | If non-empty, the deciding principal must hold at least one listed role; each role matches `[A-Za-z][A-Za-z0-9_-]{0,47}`, at most 10, no duplicates ignoring case. |
| `requiredApprovals` | 1 | 1–10 distinct approving subjects needed to finalize the step. |
| `separationOfDuties` | false | If true, `principal.subject` must differ (case-insensitive) from `runs.created_by`; if `created_by` is null the decision fails closed (`403 SOD_UNVERIFIABLE`). |

Decision semantics (inside `ApprovalService.decide`, all under the `step_runs` → `runs` row locks):

1. Validate the decision (`approve`/`reject`), comment (≤ 500 chars); validate the principal exists.
2. Lock the step and run, require `WAITING_APPROVAL` for both, load the snapshotted `ApprovalConfig`.
3. **Eligibility:** roles check → `403 ROLE_REQUIRED`; separation of duties → `403 SELF_APPROVAL_FORBIDDEN` or
   `403 SOD_UNVERIFIABLE` if the run has no creator. Nothing is recorded on a denied decision.
4. **Duplicate votes:** the same principal repeating the same decision is an idempotent no-op (200, no new row or
   event); the same principal with the opposite decision gets `409 ALREADY_DECIDED`.
5. Insert a row in `approval_decisions(step_run_id, subject, roles, decision, comment, decided_at)` with
   `UNIQUE(step_run_id, subject)` and the principal's roles at decision time.
6. **Reject** from any eligible principal vetoes immediately: attempt `REJECTED`, step/run `FAILED`, output
   `{approved:false, decidedBy, comment?, decidedAt, requiredApprovals, approvers:[prior approvers]}`, events
   `approval.rejected` + `run.failed`.
7. **Approve:** count distinct approving rows. If fewer than `requiredApprovals`, the step/run stay
   `WAITING_APPROVAL`, the attempt stays `WAITING`, and `approval.vote_recorded` is appended; the controller responds
   `200` with the updated run showing the partial `approvalDecisions`. Once the count is reached, the attempt is
   closed `APPROVED`, the step succeeds with output
   `{approved:true, decidedBy:<final approver>, comment?, decidedAt, requiredApprovals, approvers:[...]}`, the event
   `approval.approved` is appended, and the next step is queued in the same transaction.
8. Approval deadlines are unchanged: if the quorum is not reached before `approval.timeoutSeconds`, the reaper
   fails the run (`approval.expired`); already recorded votes remain as audit rows.

Sequential multi-level approvals (e.g. manager, then finance) are separate approval steps in the workflow, each
with its own roles/policy; a single step with `requiredApprovals > 1` is a quorum of distinct principals. There is
no per-role quota within one step (use sequential steps for that). `withStepOutput`/progress counters are visible
in the step view (`approvalsRequired`, `approverRoles`, `approvalDecisions[]` — see the RunDetail section).

When no security integration is configured (starter web API without the security module), the default
`PrincipalResolver` returns `null`; the controller then treats the request body's `decidedBy` (default
`reviewer`) as an unverified subject with **no roles**. Legacy single-approver steps with no role restriction and
SoD off keep working; role-restricted or SoD steps fail closed over unsecured HTTP. Direct service callers use
`approvalService.decide(runId, stepId, principal, request)`.

### Tools — `@AgentTool` + Spring AOP

Write a normal Spring bean with a public, non-static, non-final method annotated with
`@dev.weft.tool.AgentTool` and return any JSON-serialisable value. Two signatures are supported:

- **Context-only** (`tool(StepContext ctx)`) for classic `tool` steps and run-input tools - the original signature.
- **Typed agent tool** (`tool(Args args)` or `tool(Args args, StepContext ctx)`) where `Args` is a concrete record or
  POJO (optionally annotated with `@ToolParam`). The scanner generates JSON Schema from `Args`, publishes it in the
  `ToolDefinition` shown to the model, and the agent loop validates model arguments against it before converting the
  JSON object into `Args` and invoking the method.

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
`contains(name)`, `names()` (sorted), `size()`. Typed tools register a `ToolDefinition(name, description,
inputSchema, typedArguments, invoker)` and `findDefinition(name)` returns it; `find(name)` remains the context-only
`StepHandler` view. A custom `ToolRegistry` bean replaces the auto-configured one and is what `WorkflowValidator`
checks against.

### Durable agent steps (`agent`)

An `agent` step is a bounded, persisted tool-calling loop owned by the engine. The configured `ToolCallingModel`
does exactly one model round trip; the engine persists the transcript, executes requested tools, parks for
per-tool-call human approvals, enforces budgets/guardrails, and resumes after crashes or approval waits.

```java
// typed tool + schema metadata
public record IssueRefundArgs(
        @ToolParam(description = "Order id", pattern = "ORD-[A-Za-z0-9-]+") String orderId,
        @ToolParam(description = "Amount in INR", minimum = 0.01) BigDecimal amount,
        @ToolParam(description = "Reason", required = false, maxLength = 200) String reason) {}

@AgentTool(name = "issue_refund_for_order", description = "Issues an idempotent refund")
public RefundResult issueRefund(IssueRefundArgs args, StepContext ctx) {
    // ctx.idempotencyKey() == "<runId>:<stepKey>:<toolCallId>"
    // ctx.toolCallId(), ctx.toolName() are also available for agent tool calls
    return refunds.post().uri("/refunds").header("Idempotency-Key", ctx.idempotencyKey())...;
}

// workflow
Workflow.named("support-agent")
    .step("resolve", s -> s.retry(3, 300, 2.0, 2000).agent(AgentConfig.builder()
            .system("You are a careful refund support agent. Return strict JSON {refundId,status,summary}.")
            .prompt("Order: {{ input.orderId }} | Amount: {{ input.amount }} | {{ input.message }}")
            .tools("get_order", "issue_refund_for_order")
            .toolApproval("issue_refund_for_order", new ApprovalConfig(
                    "Approve refund of INR {{ input.amount }} for {{ input.orderId }}?",
                    3600, List.of("REVIEWER", "FINANCE"), 2, true))
            .maxTurns(8).maxToolCalls(6).maxIdenticalToolCalls(2)
            .expectJson(true).outputSchema(Map.of("type", "object", /* ... */))
            .build()))
    .build();
```

The DSL accepts `.agent(Consumer<AgentConfig.Builder>)`, `.agent(AgentConfig)` or `.agent(system, prompt, tools...)`.
JSON definitions use `"type": "agent"` and an `agent` block with the same fields:

| `AgentConfig` field | Default | Meaning / validation |
|---|---|---|
| `profile` | none | Optional name of a reusable `agent_profiles` entry. `WorkflowService` merges the profile with this config at registration (non-null inline fields win; lists/maps such as `tools`, `toolApprovals` and `outputSchema` are replaced as a whole) and snapshots the resolved config with `profile = null`. Name pattern `[a-z0-9][a-z0-9-]{1,63}` |
| `model` | `weft.llm.default-model` | Model name passed to the adapter |
| `system`, `prompt` | - | Templates rendered with the run root (`input`, `steps`, `run`, `attempt`, `baseUrl`); `prompt` required after profile resolution (a profile may omit it and the step supplies it) |
| `temperature` | `0.0` | 0-2 |
| `maxTokens` | `512` | 1-16384 per model turn |
| `tools` | `[]` | Explicit allowlist of registered tool names (max 24, unique, must exist at registration). Only these definitions are exposed to the model. Unset when a profile can provide it |
| `maxTurns` | `8` | 1-32 model round trips |
| `maxToolCalls` | `16` | 0-128 tool calls requested across the step |
| `maxTotalTokens` | unlimited | Optional cap on summed prompt+completion tokens |
| `maxCostMicros` | unlimited | Optional cap on estimated model cost (micro-dollars) |
| `maxIdenticalToolCalls` | `2` | 1-10; a third identical `(tool, arguments)` request trips `loop_detected` |
| `expectJson` | `false` | Final answer must parse as a JSON object (implied by `outputSchema`) |
| `outputSchema` | none | JSON Schema object for the final answer; invalid answers are sent back to the model for correction within `maxTurns` |
| `toolApprovals` | `{}` | Map of tool name or `"*"` to an `ApprovalConfig` (same fields/validation as approval steps); exact tool name wins over `"*"` |

**Lifecycle and durability**

- `agent` steps start with `maxAttempts = max(3, retry.maxAttempts)`; every re-claim after an approval or a crash
  extends `max_attempts` on requeue, so approvals do not consume the model error budget.
- `agent_state` (one row per step) stores `status`, `model`, `turn_count`, `tool_call_count`, token/cost usage,
  `pending_tool_call_id`, the JSONB `transcript[]`, `final_output`, `stop_reason`. `agent_tool_calls` stores each
  model-requested call (`tool_call_id`, unique `sequence`, **unique `idempotency_key` = `<runId>:<stepKey>:<toolCallId>`**,
  `tool_name`, `arguments`, `status`, `result`/`error`, approval metadata, timings). `agent_tool_decisions` stores
  per-call human votes (`unique (step_run_id, tool_call_id, subject)`).
- Each worker pass: bootstrap (create state with system+user messages on first claim) -> deliver missing tool
  results/feedback -> check `maxTurns` and token/cost budgets -> one model turn persisted atomically with its
  requested tool-call rows -> guardrails (tool-call budget, budgets, loop detection) -> execute calls one at a
  time (validate allowlist + schema, park if approval-gated, mark `RUNNING`, invoke tool, commit result and `tool`
  transcript message together).
- **Crash recovery:** a call left `RUNNING` by a dead worker is re-executed after lease expiry with the same
  persisted idempotency key; a crash after the final answer is persisted but before the step completes is healed by
  the next claim. All agent-table writes lock `step_runs` and verify `(lease_owner, attempt)`.
- **Approvals:** a gated call parks the step and run in `WAITING_APPROVAL` (no lease held). `POST .../decision` on
  an agent step resolves the pending call using the tool's `ApprovalConfig`: roles, quorum, SoD, duplicate-vote
  idempotency / `409 ALREADY_DECIDED` exactly as for approval steps. Approval marks the call `APPROVED` and requeues
  the step; the next worker executes it. **Rejection marks the call `DENIED` and requeues the step; the worker feeds
  the denial to the model as a `tool` message** (`{"ok":false,"error":"Tool call ... denied by ..."}`) so the model
  can finish without the side effect. An expired approval (`timeoutSeconds`) is likewise marked `EXPIRED` and fed
  back instead of failing the run. Step-level `approvalPrompt`/`approvalExpiresAt` mirror the pending tool call.
- **Tool errors and validation feedback:** unknown/not-allowlisted tools, arguments failing the JSON Schema, and
  tool exceptions mark the call `FAILED` and append a `tool` error message for the model; they do not fail the step.
  Model provider errors (`LlmException`) use the normal step retry policy.
- **Guardrails:** exceeding `maxTurns`, `maxToolCalls`, token/cost budget, or `maxIdenticalToolCalls` fails the step
  (non-retryable) and marks agent state `FAILED`; invalid final output on the last allowed turn fails with
  `invalid_output`. Fatal stops emit `agent.budget_exceeded` (reasons `*_exceeded`), `agent.loop_stopped`
  (`loop_detected`) and always `agent.guardrail.triggered`.
- **Final output:** without `expectJson`/`outputSchema` the step output is the final assistant text. With either,
  the final message must be a JSON object (validated against `outputSchema` when present) and the step output is the
  parsed JSON object, so downstream steps/templates use `steps.resolve.output.<field>`. `stopReason` is
  `final_answer`, `json_output` or `schema_output`. Step `llm` usage fields and `weft.llm.*` metrics are populated
  from the agent's accumulated turns.
- **Model adapters:** `ToolCallingModel` is a `@FunctionalInterface` (`AgentModelResponse complete(AgentModelRequest)`).
  `weft.llm.provider=mock` (default) registers `MockAgentModel` (deterministic lookup -> refund -> JSON answer
  policy); `provider=openai` registers `OpenAiCompatibleToolCallingModel` (native `tools`/`tool_calls` on
  `/chat/completions`, using the same base URL/key/timeout/pricing properties as the LLM step provider). A user
  `ToolCallingModel` bean replaces both. `MockAgentModel` emits structured JSON when the system prompt asks for
  `refundId` / strict JSON, so the demo `support-agent` exercises `outputSchema` offline.

**Agent events** (in addition to step/run events): `agent.started`, `agent.turn`, `agent.output_invalid`,
`agent.tool_call.requested`, `agent.tool_call.approval_requested`, `agent.tool_call.approval_vote_recorded`,
`agent.tool_call.approved`, `agent.tool_call.denied`, `agent.tool_call.approval_expired`,
`agent.tool_call.completed`, `agent.tool_call.failed`, `agent.tool_call.failed_fed_back`,
`agent.tool_call.denied_fed_back`, `agent.tool_call.expired_fed_back`, `agent.completed`,
`agent.guardrail.triggered`, `agent.budget_exceeded`, `agent.loop_stopped`.

### Reusable agent profiles

Agent configuration is often shared by several workflows: the same model, system prompt, tool allowlist, budgets
and per-tool approval policy, while the user prompt differs per step. An **agent profile** stores that shared
`AgentConfig` fragment in `agent_profiles` (Flyway `V4__agent_profiles.sql`: `name`, `description`, `config` JSONB,
`version`, timestamps).

```java
// Java DSL: use a profile and supply the per-step prompt (step fields override profile fields)
.step("resolve", s -> s.agent(a -> a.profile("refund-policy")
        .prompt("Order: {{ input.orderId }} | Amount: {{ input.amount }} | {{ input.message }}")))
// or the shorthand (prompt and everything else must then come from the profile):
.step("resolve", s -> s.agentProfile("refund-policy"))
```

```json
{"key":"resolve","type":"agent",
 "agent":{"profile":"refund-policy","prompt":"Order: {{ input.orderId }} | {{ input.message }}"}}
```

- **Resolution and snapshotting:** `WorkflowService.register` / `registerFromJson` / `registerIfChanged` resolve
  `agent.profile` before validation. Every non-null inline field wins; null fields inherit from the profile;
  `tools`, `toolApprovals` and `outputSchema` are replaced as a whole when set inline. The resolved config is what
  gets validated, stored, and snapshotted into each run (with `profile = null`). Editing or deleting a profile
  therefore never changes an already-registered workflow or in-flight run; re-register the workflow to pick up the
  new version.
- **Errors:** `UNKNOWN_AGENT_PROFILE` (unknown name at workflow registration, 400), `AGENT_PROFILE_UNAVAILABLE`
  (profile storage not configured), `INVALID_AGENT_PROFILE` (invalid name/description/config on save, 400 - tool
  names, budgets, output schema and approval policies are validated with the same `WorkflowValidator` rules),
  `AGENT_PROFILE_NOT_FOUND` (404 on GET/DELETE).
- **Ownership:** profiles are managed in the `agent_profiles` table, usually edited from the `/weft/` dashboard's
  **Agent profiles** section or the CRUD API below; writes are ADMIN-only in the security starter.

### Auto-configuration and overriding

Registered through `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`; nothing in
`weft-core` or the starter is component-scanned. Classes are non-final with explicit constructors so CGLIB proxies
work.

| Auto-configuration | Condition | Beans |
|---|---|---|
| `WeftAutoConfiguration` (`before = TaskSchedulingAutoConfiguration`) | `@ConditionalOnClass({JdbcClient, PlatformTransactionManager, MeterRegistry})`, `weft.enabled=true` (missing = true); `@EnableConfigurationProperties(WeftProperties)`, `@EnableScheduling` | `Clock`; `stepExecutor` (virtual threads, `@Bean(name="stepExecutor", destroyMethod="close")`); `HttpClient`; `taskScheduler`; `JsonCodec`; `Expressions`; `ToolRegistry`; `ToolExecutor`; `AgentToolScanner`; `AgentProfileStore`; `AgentProfileService`; `WorkflowStore`; `WorkflowValidator`; `WorkflowService`; `WorkflowRegistrar`; `RunStore`; `StepStore`; `AttemptStore`; `EventStore`; `ApprovalDecisionStore`; `AgentStateStore`; `AgentToolCallStore`; `AgentToolDecisionStore`; `MockAgentModel` or `OpenAiCompatibleToolCallingModel` (`ToolCallingModel`); `AgentPersistenceService`; `RunViewFactory`; `WeftMetrics`; `Advancer`; `StepLifecycleService`; `AgentLoopExecutor`; `RunService`; `ApprovalService`; `LlmPricing`; `MockLlmProvider` or `OpenAiCompatibleLlmProvider`; `LlmExecutor`; `HttpExecutor`; `WorkerLoop`. `WeftMetrics` takes `ObjectProvider<MeterRegistry>` and falls back to an in-process `SimpleMeterRegistry` when the app has no registry bean. |
| `WeftSecurityAutoConfiguration` (`weft-spring-security-starter`; `after = WeftAutoConfiguration`, `before = {WeftWebAutoConfiguration, SecurityAutoConfiguration}`) | servlet web app; `SecurityFilterChain` + `HttpSecurity` on classpath; `RunService` bean present; `weft.security.enabled=true` (missing = true) | `SecurityContextPrincipalResolver` (a `PrincipalResolver`), `SecurityFilterChain` (stateless, CSRF off, JSON 401/403, endpoint role rules, `httpBasic` in `mode=basic` or `oauth2ResourceServer().jwt(...)` in `mode=jwt`); backs off if the app defines its own chain/resolver |
| `WeftWebAutoConfiguration` (`after = WeftAutoConfiguration`) | servlet web app, `DispatcherServlet` + `JdbcClient` on classpath, `RunService` bean present, `weft.http.enabled=true` (missing = true) | `PrincipalResolver` default (returns null — unsecured mode), `RunController`, `WorkflowController`, `StatsController`, `ApiExceptionHandler`, `RequestIdFilter`, `WeftWebConfig` |
| `WeftAopAutoConfiguration` (`after = WeftAutoConfiguration`) | `Aspect`, `@EnableAspectJAutoProxy`, `MeterRegistry` on classpath, `ToolRegistry` bean present, `weft.aop.enabled=true` (missing = true) | `@EnableAspectJAutoProxy(proxyTargetClass = true)` + `AgentToolAspect` (uses the registry, or a fallback `SimpleMeterRegistry` when none exists) |

LLM provider selection in `WeftAutoConfiguration`:

| `weft.llm.provider` | No user `LlmProvider` bean | User defines an `LlmProvider` bean |
|---|---|---|
| `mock` or absent | `MockLlmProvider` (and `MockAgentModel` for agent steps) | user's bean (auto provider backs off via `@ConditionalOnMissingBean`) |
| `openai` | `OpenAiCompatibleLlmProvider` (and `OpenAiCompatibleToolCallingModel`) | user's bean |
| anything else | none - a user `LlmProvider` bean must exist, otherwise `LlmExecutor` creation fails at startup (a user `ToolCallingModel` bean must also exist for agent steps) |

Every bean uses `@ConditionalOnMissingBean` (the executor uses `@ConditionalOnMissingBean(name="stepExecutor")`),
so defining e.g. a `@Bean Clock`, `JsonCodec`, `ToolRegistry`, `WorkerLoop`, or `LlmProvider` replaces the
auto-configured one. When `weft.enabled=false`, no weft beans at all are registered (web and AOP configs also back
off because their required beans are absent). `weft.worker.enabled=false` keeps every bean, including
`WorkerLoop`, but its scheduled `poll`/`heartbeat`/`reap` methods return immediately, giving an API-only node.

## HTTP API

The endpoints below exist when the starter's web auto-configuration is active (`weft.http.enabled=true`, default).
Set it to `false` for a worker-only application. `/api/demo/**` and the demo dashboard at `/` belong to
`weft-demo`, not the starter; the generic operations dashboard at `/weft/` is bundled in the starter.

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

Unauthorized requests return `401` with the same envelope: `error.code = UNAUTHORIZED` (the security starter's
JSON entry point) or `{"error":{"code":"UNAUTHORIZED","message":"A valid API key is required for this request."}}`
(legacy API-key interceptor). Authenticated-but-forbidden requests return `403` with `error.code = FORBIDDEN`
(URL role gate) or a more specific approval-policy code from the list below.

**Error codes**

| HTTP | `error.code` | When |
|---:|---|---|
| 400 | `VALIDATION_FAILED` | Bean-validation failure (e.g. blank `workflow`) |
| 400 | `MALFORMED_REQUEST` | Unparseable JSON, wrong parameter type, missing required header |
| 400 | `INVALID_WORKFLOW` | Unknown JSON fields, bad keys, bad expressions, missing/mismatched config block, out-of-range retry/timeout, unknown tool handler |
| 400 | `INVALID_STATUS` | `GET /api/runs?status=…` is not one of the run statuses |
| 400 | `INVALID_IDEMPOTENCY_KEY` | `Idempotency-Key` longer than 200 characters |
| 400 | `INPUT_TOO_LARGE` | Run input JSON exceeds 64 KiB |
| 400 | `INVALID_DECISION` | `decision` is not `approve`/`reject`, `comment` > 500 chars, or legacy `decidedBy` > 80 chars |
| 400 | `INVALID_PRINCIPAL` | Missing/blank principal on a decision, or `createdBy` > 200 chars |
| 400 | `IDEMPOTENCY_KEY_REQUIRED`, `INVALID_REFUND` | Demo refund endpoint misuse |
| 401 | `UNAUTHORIZED` | Missing/invalid HTTP Basic or bearer credentials (security starter), or missing API key in legacy API-key mode |
| 403 | `FORBIDDEN` | Authenticated but the URL role gate refused (e.g. a FINANCE user calling `POST /api/runs`, a RUNNER registering a workflow, or a non-admin calling retry) |
| 403 | `ROLE_REQUIRED` | Decision made by a principal without a role listed in the approval step's `approverRoles` |
| 403 | `SELF_APPROVAL_FORBIDDEN` | Decision by the run's creator on a step with `separationOfDuties=true` |
| 403 | `SOD_UNVERIFIABLE` | `separationOfDuties=true` but the run has no recorded `created_by` |
| 404 | `WORKFLOW_NOT_FOUND`, `RUN_NOT_FOUND`, `STEP_NOT_FOUND`, `ORDER_NOT_FOUND`, `NOT_FOUND` | Unknown resource / route |
| 409 | `IDEMPOTENCY_KEY_REUSED` | Same `Idempotency-Key`, different workflow or input |
| 409 | `NOT_AN_APPROVAL_STEP`, `APPROVAL_NOT_PENDING`, `RUN_NOT_WAITING` | Decision sent for a step/run that is not parked at approval |
| 409 | `ALREADY_DECIDED` | The same principal already voted the opposite way on this approval step |
| 409 | `RUN_NOT_FAILED` | `POST /api/runs/{runId}/retry` called on a run that is not `FAILED` (or was concurrently retried) |
| 409 | `NO_FAILED_STEP` | `POST /api/runs/{runId}/retry` on a `FAILED` run that has no `FAILED` step (e.g. condition-evaluation failure) |
| 422 | `REFUND_AMOUNT_INVALID` | Demo refund amount ≤ 0 or greater than the order amount |
| 500 | `INTERNAL_ERROR` | Unexpected server error (stack trace is logged; not returned; security-layer failures never include stack traces) |
| 503 | `UPSTREAM_TIMEOUT`, `INTERRUPTED` | Demo CRM's simulated transient fault / interrupted simulated delay |

`ApiException` in `weft-core` stores the status as an `int` (helpers `badRequest`, `forbidden`, `notFound`,
`conflict`, `unprocessable`, `serviceUnavailable`) so the core has no `spring-web` dependency;
`ApiExceptionHandler` maps it to the HTTP status and envelope.

### Auth

Two alternatives are supported; pick one.

**Spring Security starter (demo default).** Add `weft-spring-security-starter` and configure authentication.
`WeftSecurityAutoConfiguration` builds a stateless `SecurityFilterChain` (CSRF disabled, no sessions,
`PrincipalResolver` from the `Authentication`) with this endpoint policy:

| Request | Rule |
|---|---|
| `/`, `/index.html`, `/app.js`, `/styles.css`, `/favicon.ico`, `/error` | public (dashboard assets) |
| `/actuator/health`, `/actuator/health/**`, `/actuator/info` | public |
| `/weft`, `/weft/**` | public (bundled generic operations dashboard static assets; its API calls are authenticated normally) |
| `/api/demo/**` | public — the demo's stand-in CRM/refunds services are called by Java tools without user context; put real upstream services behind their own service auth |
| `POST /api/workflows` | `ROLE_ADMIN` (`weft.security.admin-role`) |
| `POST /api/agent-profiles`, `POST/PUT/DELETE /api/agent-profiles/**` | `ROLE_ADMIN` (`weft.security.admin-role`) - profile writes |
| `GET /api/config` | `ROLE_ADMIN` (`weft.security.admin-role`) - read-only effective configuration, secrets masked |
| `GET /api/tools`, `GET /api/agent-profiles` | any authenticated API user (tool catalog and profile reads) |
| `POST /api/runs` | `ROLE_RUNNER` or `ROLE_ADMIN` (`weft.security.runner-role`) |
| `POST /api/runs/*/retry` | `ROLE_ADMIN` (`weft.security.admin-role`) — manual retry is an operator action |
| other `/api/**` (run reads, stats, decisions, workflow reads) | any authenticated principal; approval decisions additionally enforce the step's roles and SoD inside `ApprovalService` |
| other `/actuator/**` (including `/actuator/prometheus`) | `ROLE_ADMIN` |
| anything else | authenticated |

Modes (`weft.security.mode`):

- `basic` (default, used by the demo): HTTP Basic against the application's `UserDetailsService` /
  `AuthenticationManager`. Unauthenticated/invalid requests get `401` + `WWW-Authenticate: Basic realm="weft"`;
  URL role failures get `403`. Both use the JSON envelope with `requestId`. Requests carrying
  `X-Requested-With: XMLHttpRequest` (the bundled dashboard's fetch calls) get the same JSON 401 **without**
  `WWW-Authenticate`, so programmatic/browser fetch clients can show a sign-in form instead of hanging on the
  browser's native Basic-auth dialog; normal requests and curl still receive the challenge header.
- `jwt`: OAuth2 resource server. A `JwtDecoder` comes from Spring Boot's
  `spring.security.oauth2.resourceserver.jwt.issuer-uri` / `jwk-set-uri` configuration. `WeftJwtAuthenticationConverter`
  maps `roles`, `groups`, `role`, `scope`, and `scp` claims (space-separated strings or arrays) to `ROLE_*`
  authorities, so `{"sub":"alice","roles":["REVIEWER","FINANCE"]}` yields principal `alice` with roles REVIEWER and
  FINANCE, and a policy `approverRoles: ["REVIEWER"]` accepts it. `sub` (or `preferred_username` when absent) is the
  subject. Unauthenticated 401 / forbidden 403 use the same JSON envelope (no Basic challenge). This path is
  covered end-to-end in `JwtSecurityIT` with real RS256 tokens against an embedded JWKS endpoint.

The demo uses in-memory users `requester` (RUNNER), `reviewer` (RUNNER, REVIEWER), `finance` (FINANCE), and
`admin` (ADMIN), password = username, with BCrypt cost 4 for local use only. Stateless HTTP Basic verifies the
password on every request; with BCrypt cost 10 this dominated benchmark latency (9–11 runs/s) — use `jwt` or an
identity-aware proxy in production. `weft.security.enabled=false` turns the security auto-configuration off.
Defining your own `SecurityFilterChain` (or `PrincipalResolver`) bean replaces the auto-configured one; endpoint
rules are then yours.

**Legacy API key (starter only).** Without the security module, the starter API is open by default. Set
`WEFT_API_KEY` (`weft.api-key`) to require the key on every non-GET `/api/**` request (`GET`, `HEAD`, `OPTIONS`,
static assets and actuator stay open); send `X-API-Key: <key>` or `Authorization: Bearer <key>` (constant-time
comparison). It is a single shared key, not a user system. If the security module is on the classpath and you
want this mode, set `weft.security.enabled=false` and exclude Boot's security auto-configuration in the app, and
note that role-restricted/SoD approvals cannot be satisfied over this unsecured HTTP mode (`decidedBy` is recorded
as an unverified subject with no roles).

### Bundled operations dashboard (`/weft/`)

The web starter serves a generic, customizable dashboard from `classpath:/META-INF/resources/weft/` at
`/weft/` (`GET /weft` and `/weft/` redirect to `/weft/index.html`; assets: `/weft/weft-dashboard.css`,
`/weft/weft-dashboard.js`). It is static HTML/CSS/JS with zero dependencies and talks only to this API, so it works
in `weft-demo`, the expense-approval consumer, and any host app with the starter (including open, API-key, Basic, or
JWT-secured APIs). There is no server-side dashboard state; disable the API with `weft.http.enabled=false` and the
dashboard has nothing to talk to (and its `/weft` redirect is not registered).

- **Coverage:** `/api/stats` KPI cards (including every numeric `StatsExtension` field, discovered dynamically);
  workflow list + step chains; **visual workflow builder** (steps, LLM/HTTP/approval/tool/agent fields, tool picker
  from `GET /api/tools`, agent profile picker, output schema JSON, per-tool approval rows) with a JSON tab and
  `POST /api/workflows` register/update + template; **Agent profiles** panel (list, create/edit/delete JSON config
  via `/api/agent-profiles`); generic run submission (`workflow`, JSON input, optional `Idempotency-Key`,
  `Idempotency-Replayed` handling); run list with status filters, text search and limit; run inspector with input,
  step timeline, type / status / attempt chips, outputs, errors, LLM usage, agent timeline, attempts, approval policy
  (`roles`, quorum, `separationOfDuties`, timeout), votes, comment + approve/reject; `POST .../retry` for `FAILED`
  runs; audit log and raw run JSON; read-only **Config** drawer from `GET /api/config` (ADMIN).
- **Sign-in modes:** HTTP Basic (username/password), Bearer token (`Authorization: Bearer …`; JWT mode), or
  legacy API key (`X-API-Key`). On load it probes `GET /api/stats`; open APIs connect automatically, protected APIs
  show the sign-in dialog. Saved credentials/tokens go to `localStorage` when **Remember in this browser** is
  checked, otherwise `sessionStorage`; sign out clears both.
- **Customization:** all in the Customize drawer and persisted in `localStorage["weft.dashboard.config.v1"]` per
  browser: dashboard title, accent theme (`emerald`/`blue`/`violet`/`amber`), density (`comfortable`/`compact`),
  auto-refresh interval (`0`, `1s`, `2s`, `5s`, `10s`, `30s`), show/hide KPI strip, show/hide each panel (Submit a
  run, Workflows, Runs, Run inspector - the grid reflows and shows a hint if all are hidden), and show/hide/reorder
  every KPI card (up/down). Reset to defaults restores the initial layout. **Export** downloads the settings as
  `weft-dashboard-config.json`; **Import** merges a previously exported file back (validated/merged with defaults).
  Last input JSON per workflow is kept in `localStorage["weft.dashboard.inputs.v1"]`.
- **Role behavior:** the UI does not hide actions by role (JWT/Basic roles are not assumed to be known client
  side); `retry` and workflow registration call the API and show its `403 FORBIDDEN` error if the principal lacks
  ADMIN. The demo dashboard at `/` links to `/weft/` via **Ops console**.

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

#### `GET /api/tools`

Live tool catalog for builders and operators: an array of `{name, description, typedArguments, inputSchema}`
(sorted by name) from the application's `ToolRegistry`. `inputSchema` is the JSON Schema the agent loop sends to
the model. Any authenticated API user may read it; no handler code is exposed.

#### `GET /api/agent-profiles`, `GET /api/agent-profiles/{name}`

List reusable agent profiles (`name`, `description`, `config`, `version`, `createdAt`, `updatedAt`) or fetch one
(`404 AGENT_PROFILE_NOT_FOUND`). Any authenticated API user may read them.

#### `POST /api/agent-profiles`

Create or update (bump version) a profile. **ADMIN only** in the security starter. Body:
`{"name":"refund-policy","description":"...","config":{ ...AgentConfig fields... }}`. `config.prompt` may be
omitted (the workflow step supplies it). Invalid name/description/config returns
`400 INVALID_AGENT_PROFILE` with the validator message. Returns `201` with the stored profile and version.

#### `DELETE /api/agent-profiles/{name}`

Delete a profile (**ADMIN only**); `204` on success, `404 AGENT_PROFILE_NOT_FOUND` if absent. Registered workflows
keep their resolved snapshot and continue to work.

#### `GET /api/config`

Read-only effective configuration (**ADMIN only** in the security starter): `baseUrl`, `apiKeyConfigured`,
`engine` (`enabled`, `httpEnabled`, `aopEnabled`), `worker` (`enabled`, `concurrency`, poll/heartbeat/lease/reaper
intervals), `llm` (`provider`, `baseUrl`, `defaultModel`, `timeoutSeconds`, `apiKeyConfigured`, input/output
pricing), `security` (`enabled`, `mode`) and `notes`. Secrets are never returned - only booleans such as
`apiKeyConfigured`. Values are bound at startup; change them with environment variables / `application.yml` and
restart.

#### JSON definition format

Strict JSON: unknown fields are rejected at registration time so typos fail loudly. A step may carry only the
config block matching its type (`llm`, `http`, `tool`, and `agent` are required for their types; `approval` is
optional), and a config block for a different type is rejected.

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
        "timeoutSeconds": 3600,
        "approverRoles": ["REVIEWER", "FINANCE"],
        "requiredApprovals": 2,
        "separationOfDuties": true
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
| `steps[].type` | `llm`, `http`, `approval`, `tool`, or `agent` |
| `steps[].when` | optional SpEL boolean expression (validated at registration) |
| `retry.maxAttempts` | 1–10 (default 1 when `retry` is omitted) |
| `retry.initialDelayMs` | 0–60000 (default 250 when `retry` is present but fields are omitted) |
| `retry.multiplier` | 1.0–10.0 (default 2.0) |
| `retry.maxDelayMs` | 0–300000 (default 5000) |
| `llm` | required for `llm` steps; `prompt` required; `temperature` 0–2 (default 0); `maxTokens` 1–16384 (default 512); `expectJson` default false; `model` default from config |
| `http` | required for `http` steps; `url` starts with `http://`, `https://` or a `{{ … }}` placeholder; `method` one of GET/POST/PUT/PATCH/DELETE (default GET); `timeoutSeconds` 1–30 (default 10); header names `[A-Za-z0-9-]{1,64}` |
| `approval` | optional for `approval` steps; `timeoutSeconds` 1–2592000 (default 3600); `description` is a template rendered when the step parks; when omitted the prompt is `Approve step '<label>'?`; `approverRoles` optional (≤ 10 role names `[A-Za-z][A-Za-z0-9_-]{0,47}`, unique ignoring case; empty = any authenticated approver); `requiredApprovals` 1–10 (default 1); `separationOfDuties` boolean (default false) |
| `tool` | required for `tool` steps; `name` optional (defaults to the step `key`), must match `[A-Za-z][A-Za-z0-9_.-]{0,63}` and exist in the running `ToolRegistry` at registration time |
| `agent` | required for `agent` steps; `profile` optional name of a stored agent profile (resolved and snapshotted at registration; inline fields override, `prompt` required after merge); `prompt` required (unless a profile supplies it); `temperature` 0-2 (default 0); `maxTokens` 1-16384 (default 512); `tools` unique registered tool names (max 24); `maxTurns` 1-32 (default 8); `maxToolCalls` 0-128 (default 16); `maxTotalTokens` >= 1; `maxCostMicros` >= 0; `maxIdenticalToolCalls` 1-10 (default 2); `outputSchema` non-empty JSON object schema; `toolApprovals` keys `"*"` or tools listed in `tools`, values validated like `approval` (timeout, description template, roles, `requiredApprovals`, SoD) |

**Templates and expressions**

`{{ expression }}` placeholders are rendered in `llm.system`, `llm.prompt`, `http.url`, `http.headers.*`,
`http.body`, `approval.description`, `agent.system`, `agent.prompt`, and each `agent.toolApprovals.<tool>.description`. `when` is a bare expression (no braces). Tool steps receive typed values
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
  between claiming and parking the step is recoverable. Once parked, decisions follow the [approval policy](#approval-authorization):
  eligible roles, distinct-approver quorum, separation of duties, one vote per principal, veto on rejection, and
  expiry at `timeoutSeconds`. A partial quorum leaves the run `WAITING_APPROVAL` and records `approval.vote_recorded`.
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
- `agent` steps run the durable tool-calling loop described in [Durable agent steps](#durable-agent-steps-agent).
  Budget/loop/invalid-output guardrails fail the step non-retryably; tool errors and human denials are fed back to
  the model. Manual retry of a failed agent step clears `agent_state`, `agent_tool_calls` and `agent_tool_decisions`
  for that step (prior events stay in the audit log) so a fresh loop starts; side effects are still deduplicated by
  downstream tools when the model reuses tool-call ids/idempotency keys.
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
| `id`, `workflow`, `workflowVersion`, `status`, `createdBy` | run identity and state; `createdBy` is the submitting principal's subject (null in unsecured mode) and is what separation-of-duties policies compare against |
| `input` | submitted input |
| `error` | terminal error message (null unless failed) |
| `createdAt`, `startedAt`, `finishedAt`, `durationMs` | timestamps; `durationMs` is `finishedAt − createdAt` once terminal, otherwise live |
| `steps[]` | one entry per materialized step, ordered by `index`: `id`, `key`, `name`, `index`, `type` (`llm`/`http`/`approval`/`tool`/`agent`), `status`, `attempt`, `maxAttempts`, `scheduledAt`, `startedAt`, `finishedAt`, `durationMs`, `output`, `error`, `approvalPrompt`, `approvalExpiresAt`, `approvedBy`, `decidedAt`, `approvalsRequired` (approval steps, and parked agent steps while a tool-call approval is pending), `approverRoles` (same), `separationOfDuties` (boolean, approval steps / pending agent tool-call approvals; from the run snapshot), `approvalTimeoutSeconds` (same; from the run snapshot), `approvalDecisions[]` (`subject`, `roles`, `decision`, `comment`, `decidedAt`), `llm` (`model`, `promptTokens`, `completionTokens`, `costMicros`), `attempts[]`, `agent` (agent steps only) |
| `steps[].agent` | `status` (`RUNNING`, `WAITING_TOOL_APPROVAL`, `COMPLETED`, `FAILED`), `model`, `turns`, `toolCallCount`, `promptTokens`, `completionTokens`, `costMicros`, `pendingToolCallId`, `stopReason`, `finalOutput`, `transcript[]` (`role`, `content`, `toolCallId`, `toolName`, `toolCalls[]`), `toolCalls[]`: `toolCallId`, `sequence`, `idempotencyKey`, `tool`, `arguments`, `status` (`NEW`, `AWAITING_APPROVAL`, `APPROVED`, `RUNNING`, `SUCCEEDED`, `FAILED`, `DENIED`, `EXPIRED`), `result`, `error`, `approvalPrompt`, `approvalExpiresAt`, `approvedBy`, `decidedAt`, `startedAt`, `finishedAt`, `durationMs`, `decisions[]` (`subject`, `roles`, `decision`, `comment`, `decidedAt`) |
| `steps[].attempts[]` | `attempt`, `status` (`RUNNING`, `WAITING`, `SUCCEEDED`, `FAILED`, `LEASE_EXPIRED`, `APPROVED`, `REJECTED`, `EXPIRED`), `error`, `startedAt`, `finishedAt`, `durationMs` |
| `events[]` | append-only audit trail, ordered by `seq`: `seq`, `type`, `payload`, `createdAt` |

Run statuses: `RUNNING`, `WAITING_APPROVAL`, `SUCCEEDED`, `FAILED`.
Step statuses: `QUEUED`, `RUNNING`, `RETRY_SCHEDULED`, `WAITING_APPROVAL`, `SUCCEEDED`, `FAILED`, `SKIPPED`.

Event types: `run.created`, `step.queued`, `step.skipped`, `step.succeeded`, `step.attempt_failed`,
`step.retry_scheduled`, `step.lease_expired`, `step.retry_requested`, `step.failed`, `approval.requested`,
`approval.vote_recorded`, `approval.approved`, `approval.rejected`, `approval.expired`, `run.succeeded`, `run.failed`.
Agent steps add: `agent.started`, `agent.turn`, `agent.output_invalid`, `agent.tool_call.requested`,
`agent.tool_call.approval_requested`, `agent.tool_call.approval_vote_recorded`, `agent.tool_call.approved`,
`agent.tool_call.denied`, `agent.tool_call.approval_expired`, `agent.tool_call.completed`,
`agent.tool_call.failed`, `agent.tool_call.failed_fed_back`, `agent.tool_call.denied_fed_back`,
`agent.tool_call.expired_fed_back`, `agent.completed`, `agent.guardrail.triggered`, `agent.budget_exceeded`,
`agent.loop_stopped`.

`step.retry_scheduled` payload has `reason: "error" | "lease_expired"`, `delayMs`, `attempt`, `nextAttempt`.
`step.retry_requested` payload has `step`, `index`, `attempt` (the attempt number kept), `maxAttempts` (new budget),
`previousError`, `requestedBy` (admin subject or null in unsecured mode).
`approval.vote_recorded` payload has `step`, `index`, `approvedBy` (the voting subject), `comment`, `approvals`
(number of approvals so far), `requiredApprovals`, `waitedMs`. `approval.approved` adds `approvals` (list of
approving subjects) and `requiredApprovals`; approval output has `{approved, decidedBy, comment?, decidedAt,
requiredApprovals, approvers}`.

For a `tool` step, `llm` is null and `output` is whatever the handler returned after JSON normalisation (for example
`{"refundId":"RF-…","status":"issued","replayed":false,…}`).

#### `POST /api/runs/{runId}/steps/{stepId}/decision`

Decide a parked approval step as the authenticated principal. In the demo/security mode, Basic/auth credentials
identify the voter; the `decidedBy` body field is ignored. Only in unsecured starter mode (no security integration)
is `decidedBy` used as the unverified subject (default `reviewer`, ≤ 80 chars, no roles — policy steps that need
roles or SoD fail closed).

```bash
# first approver
curl -s -u reviewer:reviewer -X POST localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision \
  -H 'Content-Type: application/json' \
  -d '{"decision":"approve","comment":"Verified with customer"}'
# second distinct approver
curl -s -u finance:finance -X POST localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision \
  -H 'Content-Type: application/json' \
  -d '{"decision":"approve","comment":"Budget confirmed"}'
```

| Field | Rules |
|---|---|
| `decision` | `approve` or `reject` (case-insensitive, required) |
| `comment` | optional, ≤ 500 chars |
| `decidedBy` | only used in unsecured mode; ≤ 80 chars, defaults to `reviewer` |
| `toolCallId` | optional, agent steps only (≤ 120 chars): must match the pending tool call; when omitted it is taken from the agent state's `pendingToolCallId`. A mismatch is `409 TOOL_CALL_MISMATCH` |

Returns `200` with the updated `RunDetail` (which may still be `WAITING_APPROVAL` after a partial approval).

- **Agent tool-call approvals:** when the step is an `AGENT` step, the pending call is resolved against its
  `toolApproval` policy with the same role/quorum/SoD checks. A partial approval records
  `agent.tool_call.approval_vote_recorded`; the final approval emits `agent.tool_call.approved`, marks the call
  `APPROVED`, closes the waiting attempt as `APPROVED`, requeues the step and returns the run to `RUNNING` so a
  worker resumes the loop. A rejection emits `agent.tool_call.denied`, marks the call `DENIED`, requeues the step
  and returns the run to `RUNNING`; the worker then feeds the denial back to the model as a tool message (the run
  does **not** fail). Idempotent replay/conflict, `403 ROLE_REQUIRED`/`SELF_APPROVAL_FORBIDDEN`/`SOD_UNVERIFIABLE`
  and `409 APPROVAL_NOT_PENDING`/`RUN_NOT_WAITING` behave the same as step-level approvals.

- **Approve (quorum pending):** if fewer than `requiredApprovals` distinct approvals exist, the vote is recorded
  (`approval.vote_recorded`), the step/run remain `WAITING_APPROVAL`, and the response shows the vote in
  `steps[].approvalDecisions[]` with output still null.
- **Approve (final):** the step becomes `SUCCEEDED` with output `{approved:true, decidedBy:<final approver>,
  comment?, decidedAt, requiredApprovals, approvers:[…]}`, the next eligible step is queued in the same
  transaction, and the run returns to `RUNNING` (or completes if no steps remain).
- **Reject:** any eligible principal's rejection vetoes immediately: the step becomes `FAILED`, the run becomes
  `FAILED` with `error`, nothing further is queued, so no later side effects (e.g. the refund) happen. Output is
  `{approved:false, decidedBy:<rejecting subject>, comment?, decidedAt, requiredApprovals, approvers:[prior]}`.
- **Authorization:** a principal without a role listed in `approverRoles` gets `403 ROLE_REQUIRED`; the run creator
  on a `separationOfDuties` step gets `403 SELF_APPROVAL_FORBIDDEN`; a SoD step on a run without `createdBy` gets
  `403 SOD_UNVERIFIABLE`. Denied decisions record nothing.
- **Idempotency:** the same principal sending the same decision again is a no-op (`200`, no extra decision row or
  event); sending the opposite decision gets `409 ALREADY_DECIDED`.
- Deciding an already-decided step, a partial-quorum step after a veto, or a run that is no longer waiting returns
  `409 APPROVAL_NOT_PENDING` / `409 RUN_NOT_WAITING`; decisions are serialised on the step row lock.
- If a quorum is not reached before `approval.timeoutSeconds`, the reaper fails the step and run with
  `Approval timed out after Ns` (`approval.expired` event); recorded votes remain for audit.

#### `POST /api/runs/{runId}/retry`

Manually retry the failed step of a `FAILED` run. **Requires `ROLE_ADMIN`** in secured mode (anonymous `401`,
other roles `403 FORBIDDEN`). An admin can re-drive a failed tool/LLM/HTTP/approval step after fixing the upstream
cause.

```bash
curl -s -u admin:admin -X POST localhost:8088/api/runs/$RUN_ID/retry
```

Returns `200` with the updated `RunDetail`; the failed step is `QUEUED` (or already claimed/re-parked) and the run
is `RUNNING` (or `WAITING_APPROVAL` if a retried approval step has already parked again). A worker on any instance
claims the step.

- **Attempt counter is kept** (`attempt` is the fencing token and never resets); `maxAttempts` grows by the step's
  configured attempts (for approval steps, `max(3, configured)`), granting a fresh retry budget.
- The failed step's `output`, `error`, `finishedAt`/`durationMs`, start/lease fields, approval decision/expiry fields
  and LLM usage fields are cleared; committed outputs of earlier steps in `runs.context` are preserved so execution
  continues from the next step on success.
- **Failed approval steps** restart with a fresh decision round: rows in `approval_decisions` for that step are
  cleared (prior `approval.vote_recorded` / `approval.rejected` events remain in the audit trail) and the step
  parks again with its snapshotted prompt/policy and a new timeout. A previously used approver may vote again.
- **Failed agent steps** reset their durable loop state: `agent_tool_decisions`, `agent_tool_calls` and
  `agent_state` rows for that step are deleted (prior `agent.*` events remain in the audit trail) so the next
  attempt starts from the system+user prompt again. The attempt counter is kept as always.
- Appends `step.retry_requested` with `{step, index, attempt, maxAttempts, previousError, requestedBy}` and
  increments `weft_steps_manual_retries_total{type}`.
- Errors: `404 RUN_NOT_FOUND`; `409 RUN_NOT_FAILED` when the run is not `FAILED` (including `RUNNING`,
  `WAITING_APPROVAL` or `SUCCEEDED`); `409 NO_FAILED_STEP` when the run failed without a `FAILED` step (for example
  a `when` condition evaluation error).
- There is no scheduled dead-letter queue or automatic retry of rejections; manual retry is the recovery action.

### Stats

#### `GET /api/stats`

Cheap snapshot for the dashboard header (Prometheus remains the source of truth for time series). The core fields
come from the engine tables; application-specific counters are contributed flat into the same object by
`StatsExtension` beans (`key()` → `value()`), which is how `weft-demo` adds `refundsInLedger` and
`remediationsInLedger` without the starter depending on demo tables.

```json
{
  "runsTotal": 1362,
  "runsByStatus": { "RUNNING": 0, "WAITING_APPROVAL": 0, "SUCCEEDED": 1362, "FAILED": 0 },
  "stepRetries": 201,
  "leaseRecoveries": 1,
  "agentSteps": 12,
  "agentTurns": 31,
  "agentToolCalls": 24,
  "agentPendingToolApprovals": 0,
  "agentDeniedToolCalls": 1,
  "agentPromptTokens": 8420,
  "agentCompletionTokens": 1930,
  "agentCostMicros": 2421,
  "refundsInLedger": 1361,
  "llmPromptTokens": 275752,
  "llmCompletionTokens": 126785,
  "llmCostMicros": 117251
}
```

`stepRetries` counts `step.retry_scheduled` events; `leaseRecoveries` counts attempts with status `LEASE_EXPIRED`.
The `agent*` fields aggregate `agent_state` / `agent_tool_calls` (`agentToolCalls` = all recorded calls,
`agentPendingToolApprovals` = calls in `AWAITING_APPROVAL`, `agentDeniedToolCalls` = calls in `DENIED`).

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

#### Incident-response stand-ins (`incident-response` showcase)

Offline stand-ins for the systems an SRE incident-response agent investigates. All are public, like the CRM/refund
stand-ins, and are called by `IncidentTools` through `RestClient`. Demo incidents: `INC-2041` (`checkout-api`,
suspect deploy `4.8.2` -> previous `4.8.1`), `INC-2042` (`catalog-api`, `7.1.0` -> `7.0.9`), `INC-2043`
(`notifications`, `2.3.4` -> `2.3.3`).

| Endpoint | Returns |
|---|---|
| `GET /api/demo/incidents` | All demo incidents (`incidentId`, `service`, `title`, `severity`, `symptom`, `reportedBy`, `startedAt`, `errorSignature`, `logLines`) |
| `GET /api/demo/incidents/{incidentId}` | One incident (`404 INCIDENT_NOT_FOUND` if unknown) |
| `GET /api/demo/incidents/{incidentId}/logs` | `{incidentId, service, errorSignature, lines[]}` |
| `GET /api/demo/services/{service}/deploys` | `{service, suspectVersion, deploys[]}` where each deploy has `version`, `deployedAt`, `change`, `author` |
| `GET /api/demo/services/{service}/runbooks` | `{service, runbooks[]}` with `id`, `title`, `action`, `steps[]` |
| `GET /api/demo/services/{service}/health` | `{service, status: "healthy", p99LatencyMs, errorRate, checkedAt}` |
| `POST /api/demo/incidents/{incidentId}/remediations` | Executes/replays `rollback_deployment` (see below) |

`POST /api/demo/incidents/{incidentId}/remediations` requires `Idempotency-Key` (the agent passes
`context.idempotencyKey()` = `<runId>:<stepKey>:<toolCallId>`) and body
`{action: "rollback_deployment", service, targetVersion, reason}`. The remediation is stored in
`demo_remediations` keyed by the idempotency key: the first call returns `"replayed": false`, a replay with the same
key returns the same `remediationId` (`REM-` + SHA-256 prefix) with `"replayed": true` and does not insert again.
Errors: `400 IDEMPOTENCY_KEY_REQUIRED` / `INVALID_IDEMPOTENCY_KEY` / `INVALID_REMEDIATION`,
`404 INCIDENT_NOT_FOUND`, `422 UNSUPPORTED_ACTION` / `REMEDIATION_SERVICE_MISMATCH` / `INVALID_TARGET_VERSION`.
The demo `remediationsInLedger` stats field counts rows in this ledger.

### Actuator & UI (demo)

| Path | Purpose |
|---|---|
| `GET /` | Demo dashboard (launch scenarios, watch runs, approve/reject, inspect steps/attempts/events; links to `/weft/`) |
| `GET /weft/` | Bundled generic customizable operations dashboard (from `weft-spring-boot-starter`, also in the demo and consumer apps) |
| `GET /actuator/health` (+ `/liveness`, `/readiness`) | Health probes; public; details hidden (`show-details: never`) |
| `GET /actuator/prometheus` | Prometheus scrape endpoint — requires role `ADMIN` under the demo's Spring Security setup (`ops/prometheus.yml` sends the admin Basic credentials); return `500` if requested with `Accept: application/json`, use plain `curl`/Prometheus scraping |
| `GET /actuator/metrics`, `/actuator/metrics/{name}` | Micrometer metric inspection — `ADMIN` only |
| `GET /actuator/info` | Empty info endpoint (public) |

### Metrics (as exported on `/actuator/prometheus`)

All meters carry `application="weft"` (demo sets `management.metrics.tags.application`).

| Metric | Type | Tags | Meaning |
|---|---|---|---|
| `weft_runs_submitted_total` | counter | `workflow` | Runs accepted (new run created). The Micrometer name is `weft.runs.submitted`; a trailing `created` would be dropped by Micrometer's Prometheus naming. |
| `weft_runs_finished_total` | counter | `workflow`, `status` | Runs reaching `SUCCEEDED` / `FAILED` |
| `weft_steps_attempts_total` | counter | `type`, `outcome` (`succeeded`, `failed`, `lease_expired`) | Attempt outcomes |
| `weft_steps_retries_total` | counter | `type`, `reason` (`error`, `lease_expired`) | Retries scheduled |
| `weft_steps_skipped_total` | counter | `type` | Steps skipped by a false `when` |
| `weft_steps_stale_completions_total` | counter | — | Late results discarded by fencing (pre-registered at 0) |
| `weft_steps_manual_retries_total` | counter | `type` | Manual admin retries requested via `POST /api/runs/{runId}/retry` (pre-registered at 0) |
| `weft_step_duration_seconds` | timer (histogram buckets) | `type`, `status` | Step attempt duration |
| `weft_approvals_pending` | gauge | — | Approval steps currently `WAITING_APPROVAL` |
| `weft_approvals_requested_total` | counter | — | Approval steps parked |
| `weft_approvals_decisions_total` | counter | `decision` (`approved`, `rejected`, `expired`) | Finalized approval outcomes |
| `weft_approvals_votes_total` | counter | `decision` (`approve`, `reject`) | Every individual approval decision recorded (including partial approvals still awaiting a quorum) |
| `weft_approval_wait_seconds` | timer (histogram buckets) | `decision` | Time a run waited for a human until the finalizing decision/expiry |
| `weft_llm_tokens_total` | counter | `model`, `kind` (`prompt`, `completion`) | Estimated/actual tokens |
| `weft_llm_cost_micros_total` | counter | `model` | List-price cost estimate (micro-dollars) |
| `weft_tool_invocations_total` | counter (**AOP**) | `tool`, `outcome` (`success`, `error`) | Calls to `@AgentTool` methods, recorded by `AgentToolAspect` |
| `weft_tool_duration_seconds` | timer (histogram buckets, **AOP**) | `tool`, `outcome` | Wall-clock time inside `@AgentTool` methods |
| `weft_agent_turns_total` | counter | `outcome` (`tools`, `final`) | Durable agent model turns persisted |
| `weft_agent_tool_calls_total` | counter | `tool`, `outcome` (`succeeded`, `failed`) | Agent tool calls committed by the engine |
| `weft_agent_tool_duration_seconds` | timer (histogram buckets) | `tool`, `outcome` | Duration of a durable agent tool call (including failed/denied validation paths) |
| `weft_agent_tool_approvals_total` | counter | `outcome` (`requested`, `voted`, `approved`, `rejected`, `expired`) | Dynamic per-tool-call approval lifecycle |
| `weft_agent_guardrails_total` | counter | `reason` (`max_turns_exceeded`, `max_tool_calls_exceeded`, `token_budget_exceeded`, `cost_budget_exceeded`, `loop_detected`, `invalid_output`) | Agent guardrails triggered |
| `weft_agent_steps_completed_total` | counter | `stopReason` (`final_answer`, `json_output`, `schema_output`) | Completed agent steps |
| `weft_agent_step_turns_total`, `weft_agent_step_tool_calls_total` | counters | - | Sum of turns / tool calls across completed agent steps |

`AgentToolAspect` records the tool metrics around every annotated method invocation (excluding the engine's
retry/backoff wait). The provisioned Grafana dashboard has 30 panels including agent turns/tool calls/approvals/guardrails/agent-tool latency, tool invocation rate and tool
duration p50/p95/p99 by tool. `WeftMetrics` pre-registers the engine's known zero-event counters (step attempts by
type/outcome, retries by type/reason, skipped, stale completions, manual retries, approval requested/votes/decisions)
at 0 so stat panels show `0` on a healthy system instead of "No data"; run finished/submitted stat panels use
`or vector(0)` in the dashboard queries. Histograms still need a first observation.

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
| `WEFT_SECURITY_ENABLED` | `weft.security.enabled` | `true` | Enable the Spring Security auto-configuration (only relevant when `weft-spring-security-starter` is on the classpath) |
| `WEFT_SECURITY_MODE` | `weft.security.mode` | `basic` | `basic` (HTTP Basic via the app's `UserDetailsService`) or `jwt` (OAuth2 resource server; configure `spring.security.oauth2.resourceserver.jwt.issuer-uri` / `jwk-set-uri`) |
| `weft.security.runner-role` / `weft.security.admin-role` | — | `RUNNER` / `ADMIN` | Role names required for `POST /api/runs`, and `POST /api/workflows` / `POST /api/runs/*/retry` / non-health actuator |
| `WEFT_API_KEY` | `weft.api-key` | empty (off) | Legacy starter-only mode: require `X-API-Key`/Bearer on non-GET `/api/**` (trimmed); leave empty when using Spring Security |
| `WEFT_BASE_URL` | `weft.base-url` | `http://localhost:8088` | Base URL tools use to call the demo CRM/refunds endpoints |
| `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD` | `spring.datasource.*` (demo) | `localhost`, `5433`, `weft`, `weft`, `weft` | PostgreSQL connection |
| `DB_POOL_SIZE` | `spring.datasource.hikari.maximum-pool-size` | `16` | Hikari maximum pool size |
| `WEFT_WORKER_ENABLED` | `weft.worker.enabled` | `true` | Run polling worker, heartbeat, reaper in this process |
| `WEFT_WORKER_CONCURRENCY` | `weft.worker.concurrency` | `8` | Max steps in flight per instance (clamped to ≥ 1) |
| `WEFT_WORKER_POLL_INTERVAL_MS` | `weft.worker.poll-interval-ms` | `100` | Safety-net poll interval (workers also poll immediately after finishing a step) |
| `WEFT_WORKER_LEASE_DURATION_MS` | `weft.worker.lease-duration-ms` | `10000` | How long a claimed step's lease lasts without a heartbeat |
| `WEFT_WORKER_HEARTBEAT_INTERVAL_MS` | `weft.worker.heartbeat-interval-ms` | `2000` | Lease-extension interval |
| `WEFT_WORKER_REAPER_INTERVAL_MS` | `weft.worker.reaper-interval-ms` | `2000` | Sweep interval for expired leases and approvals |
| `WEFT_LLM_PROVIDER` | `weft.llm.provider` | `mock` | `mock` (offline, deterministic), `openai` (any OpenAI-compatible `/chat/completions`), or anything else when you supply your own `LlmProvider` bean. Also selects `MockAgentModel` / `OpenAiCompatibleToolCallingModel` for `agent` steps (override both with your own `ToolCallingModel` bean) |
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

**Demo users** (`DemoSecurityConfiguration`): `requester` (RUNNER), `reviewer` (RUNNER, REVIEWER), `finance`
(FINANCE), `admin` (ADMIN); username = password, BCrypt cost 4 (demo-only; HTTP Basic re-checks the password on
every request). Override with your own `UserDetailsService`/`PasswordEncoder` beans, your own
`SecurityFilterChain`, or `weft.security.mode=jwt` with an OAuth2 resource server. In `mode=jwt`, claims `roles`,
`groups`, `role`, `scope`, and `scp` (space-separated or arrays) are mapped to `ROLE_<normalised>` authorities.

**Mock LLM behaviour** (`MockLlmProvider`): a deterministic heuristic stand-in, not a language model. It returns
the triage JSON (risk `high` on words like "chargeback", "lawyer", "legal", "fraud", "angry"; otherwise `low`), a
refund reply templated from the prompt and the refund tool output, or `{"mock":true,"summary":"…"}` for any other
prompt. Token counts are estimated as `ceil(chars / 4)`. It is selected when `weft.llm.provider=mock` (the default)
unless the application defines its own `LlmProvider` bean.
