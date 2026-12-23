# Your AI agent's tool loop is not durable - here's what it takes in PostgreSQL

*Long-form write-up of the durable `agent` step. Screenshots referenced below live in `docs/screenshots/`.*

Most "agent" code in a Spring Boot app looks like this: call the model, let the SDK run the requested tool, append
the result to a list in memory, call the model again, repeat until it stops asking for tools. It demos beautifully
and fails in boring, expensive ways:

- a pod restarts mid-loop and the transcript is gone;
- a retry after a timeout fires the refund a second time;
- an approval has to happen between two tool calls, so the request thread sits there for four hours (or the
  approval is skipped entirely);
- a model gets stuck calling the same tool forever, and the only guardrail is the monthly bill.

I built [weft](https://github.com/rishabh-j-23/weft) - a small durable execution engine for Java 21 / Spring Boot /
PostgreSQL - and added a first-class `agent` step type. This post is about the mechanics that make an agent loop
survive process death, duplicate deliveries, and human latency. It is not about prompting.

## The shape of the problem

An agent loop is a state machine with three kinds of durable transitions:

1. **A model turn** produces an assistant message and zero or more requested tool calls.
2. **A tool call** has an externally visible side effect (a refund, an email, a shipment) and must be idempotent.
3. **A human decision** (approve/deny a particular tool call) may arrive minutes or days later, from another process.

If any of those lives only in a JVM, a crash loses it. So the loop itself has to be engine state. The model adapter
should do exactly one round trip and know nothing about tools, retries, approvals or budgets.

In weft the step type is declared like this:

```java
Workflow.named("support-agent")
    .step("resolve", s -> s.retry(3, 300, 2.0, 2000)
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
                    .outputSchema(Map.of("type", "object", /* refundId, status, summary */))
                    .build()))
    .build();
```

The rest of this post walks through how that stays correct.

## Three tables and one loop

Flyway migration `V3__agent_steps.sql` adds:

- **`agent_state`** - one row per agent step: transcript JSONB, model, turn/tool-call counters, token/cost usage,
  `pending_tool_call_id`, `final_output`, `stop_reason`.
- **`agent_tool_calls`** - one row per model-requested tool call, inserted **before execution**. It carries
  `idempotency_key`, arguments, status (`NEW -> AWAITING_APPROVAL -> APPROVED -> RUNNING -> SUCCEEDED/FAILED/DENIED/EXPIRED`),
  approval metadata, result/error and timings.
- **`agent_tool_decisions`** - per-call human votes, unique on `(step_run_id, tool_call_id, subject)`.

The important constraint is the unique idempotency key:

```
<runId>:<stepKey>:<toolCallId>
```

For classic tool steps the key is `<runId>:<stepKey>`. For an agent, the same step can call the same tool many
times, so the model's tool-call id becomes part of the key. The key is persisted before the side effect runs, which
is what lets a new worker replay a call after a crash without double-charging.

`AgentLoopExecutor` runs one worker pass of the loop:

```
claim step (attempt N, lease owner W)
  ├─ render system/prompt, resolve allowed ToolDefinitions
  ├─ bootstrap agent_state (system + user message) on first claim
  └─ repeat
       ├─ deliver results for calls without a tool message
       │    (DENIED/EXPIRED/FAILED -> tool error message; NEW/APPROVED/RUNNING -> execute)
       ├─ budgets: turns, tokens, cost -> fatal guardrail if exhausted
       ├─ model.complete(request)               // one round trip, adapter has no loop
       ├─ persist assistant turn + tool-call rows + usage in one tx
       ├─ guardrails: maxToolCalls, over-budget, identical-call loop detection
       ├─ no tool calls -> validate final JSON/outputSchema -> complete step
       └─ tool calls -> next iteration
```

Every mutation is a separate transaction through `AgentPersistenceService`, fenced by the step lease. After each
durable write the loop reloads state from PostgreSQL, so a crash between any two lines of that pseudocode is a
non-event.

## Fencing: a stale worker cannot write

Steps are claimed with `SELECT ... FOR UPDATE SKIP LOCKED` and a lease (`lease_owner`, `lease_expires_at`). Every
worker write first locks the `step_runs` row and checks:

```
step.status == RUNNING && step.lease_owner == workerId && step.attempt == claimedAttempt
```

If the lease expired and another worker took over, the attempt number has increased and the old worker's writes are
discarded; `weft_steps_stale_completions_total` increments. Lock order is always `step_runs -> runs` (workers, reaper,
approval endpoint), which keeps them deadlock-free.

The same predicate protects agent tables. `recordAssistantTurn`, `markToolRunning`, `finishToolCall`, `complete`,
`parkForToolApproval` and `recordGuardrail` all go through that check before touching `agent_state` or
`agent_tool_calls`.

## Every crash window

| Where the worker dies | What is in PostgreSQL | What happens next |
|---|---|---|
| Before bootstrap | step `RUNNING`, lease expires | Reaper marks attempt `LEASE_EXPIRED`, requeues; next claim creates agent state |
| After an assistant turn | transcript ends with the tool call; call row is `NEW` | Next claim skips the model and executes the call - the turn is not asked for twice |
| While a tool runs | call `RUNNING` | Lease expiry requeues; next claim re-executes with the **same key**; the tool/ledger deduplicates |
| After tool result | `tool` message is in the transcript | Next claim goes straight to the next model turn |
| After final state persisted | `COMPLETED` + `final_output`; step still `RUNNING` | Next claim completes the step from stored output |
| While parked at approval | step+run `WAITING_APPROVAL`, no lease, call `AWAITING_APPROVAL` | Human decision from any instance marks the call and requeues the step |

The test `runningToolCallReclaimedAfterLeaseExpiryReusesItsIdempotencyKeyAndDeduplicatesTheSideEffect` walks the
third row: it commits the assistant turn, marks the call `RUNNING`, records the remote side effect, expires the
lease, reclaims on another worker, and asserts **two tool invocations with the same key produce one ledger write**.
`MultiInstanceIT` does the same with two real application contexts, plus fencing the stalled worker's late result.

## Human approval in the middle of the loop

A tool approval is not a separate workflow step. The model may request a side-effecting tool at any turn, and the
engine has to stop right there:

1. Before executing a `NEW` call, the loop checks `AgentConfig.approvalFor(toolName)` (exact tool name, then `"*"`).
2. `parkForToolApproval` writes call `AWAITING_APPROVAL`, agent state `WAITING_TOOL_APPROVAL`, step/run
   `WAITING_APPROVAL`, releases the lease and appends `agent.tool_call.approval_requested`.
3. `POST /api/runs/{runId}/steps/{stepId}/decision` works on the agent step. `ApprovalService` resolves the pending
   call, reuses the same `authorize(...)` logic as step-level approvals (roles, distinct-approver quorum, separation
   of duties) and the same idempotent-vote / `409 ALREADY_DECIDED` rules.
4. **Approve:** mark the call `APPROVED`, close the waiting attempt, requeue the step, set the run back to `RUNNING`.
   Any instance's worker resumes from the transcript and executes the call.
5. **Reject:** mark the call `DENIED`, requeue the step the same way. The worker feeds the denial to the model as a
   `tool` message (`{"ok":false,"error":"Tool call ... denied by ..."}`). The model can finish with
   `status: "blocked"`; the run **completes** instead of failing.
6. **Timeout:** the existing reaper marks the call `EXPIRED` and requeues the step; the timeout is fed back as a tool
   error too.

That choice - denial as data for the model - is what makes the UI behaviour pleasant: a rejected refund doesn't leave
a failed run and an orphaned draft email; the agent explains the outcome and the next step runs. A rejection can
never be bypassed by the model because the gate is enforced server-side before `markToolRunning`.

![Agent step parked mid-loop for two-person tool-call approval](../screenshots/07-agent-awaiting-approval.png)

## Guardrails are product requirements

A model that can call tools in a loop needs bounds, and those bounds have to be enforced by the engine, not a
prompt:

- **`maxTurns`**, **`maxToolCalls`** - simple budgets, checked before each model turn and after each recorded turn.
- **`maxTotalTokens`**, **`maxCostMicros`** - accumulated usage is persisted on every turn and checked before/after
  model calls.
- **`maxIdenticalToolCalls`** - loop detection over `(tool name, canonical JSON arguments)`. The third identical
  call (default limit 2) fails with `agent.loop_stopped`.
- **Allowlist + JSON Schema** - only tools listed in `AgentConfig.tools` are sent to the model. Arguments are
  validated against the tool's generated schema (from `@ToolParam` on the argument record) before invocation;
  invalid arguments become a tool error message, not a crash.
- **`outputSchema`** - with `expectJson`/`outputSchema`, the final message must be a JSON object that validates
  against the schema. Invalid answers on a turn with budget left append a corrective user message and retry; on the
  last allowed turn the guardrail is fatal (`invalid_output`).

Fatal guardrails record `agent.budget_exceeded` / `agent.loop_stopped` + `agent.guardrail.triggered`, mark the agent
state `FAILED`, and fail the step non-retryably. Partial failures (tool errors, denials, expiries) are feedback, not
step failures.

## Typed tools without a framework migration

The project stays on Spring Boot 3.5 / Java 21, so `ToolCallingModel` is a one-method SPI in core. The repo ships a
deterministic `MockAgentModel` for offline demos and tests and an `OpenAiCompatibleToolCallingModel` that uses
native `/chat/completions` function calling. A user bean replaces either.

Tools are ordinary Spring beans. `@AgentTool` methods can keep the legacy `(StepContext)` shape or take a typed
record:

```java
public record IssueRefundArgs(
        @ToolParam(description = "Order id", pattern = "ORD-[A-Za-z0-9-]+") String orderId,
        @ToolParam(description = "Amount in INR", minimum = 0.01) BigDecimal amount,
        @ToolParam(description = "Reason", required = false, maxLength = 200) String reason) {}

@AgentTool(name = "issue_refund_for_order", description = "Issues an idempotent refund")
public RefundResult issueRefund(IssueRefundArgs args, StepContext ctx) {
    // ctx.idempotencyKey() == "<runId>:<stepKey>:<toolCallId>"
    return refunds.post().uri("/refunds")
            .header("Idempotency-Key", ctx.idempotencyKey())
            .body(new RefundRequest(args.orderId(), args.amount(), args.reason()))
            .retrieve().body(RefundResult.class);
}
```

`AgentToolScanner` generates the JSON Schema from the record, `ToolRegistry` stores name/description/schema/invoker,
and the Spring proxy keeps the existing AOP metrics around every call. Keeping the model loop out of the adapter
also means there is a clean seam for Spring AI, Anthropic, or a scripted eval model later.

## Evidence, not vibes

The repository has 160 tests. The ones that matter for this post:

- **Deterministic engine tests** (`AgentEngineIT`, 13 cases, worker disabled, scripted model): lease-expiry replay
  with one side effect, approval park/resume, expiry feedback, `maxTurns` + manual retry reset, loop detection,
  tool-call/token/cost budgets, invalid-argument and unknown-tool feedback, output-schema correction.
- **30 end-to-end scenarios** (`AgentEvalIT`, real HTTP + PostgreSQL + demo CRM/refunds, deterministic mock model):
  12 issued, 6 denied, 4 over-amount 422s, 3 zero-amount schema failures, 5 unknown-order 404s. 30/30 runs
  `SUCCEEDED`, 30/30 task-correct, 12 refunds for 12 issued runs.
- **Agent vs fixed workflow** (`AgentVsWorkflowEvalIT`, same 30 scenarios through both `support-agent` and the
  linear `refund-triage` workflow):

  | Workflow | Task-correct | Runs succeeded | Refunds | Est. tokens | Est. cost (micros) | Batch |
  |---|---:|---:|---:|---:|---:|---:|
  | `support-agent` | **30/30** | **30/30** | 12 | 38,384 + 6,218 | 9,484 | 8.6 s |
  | `refund-triage` | 29/30 | 13/30 | 13 (one wrong) | 3,963 + 1,657 | 1,590 | 5.8 s |

  The fixed workflow is cheaper, but it hard-fails on every denial/tool error and auto-refunded a low-amount
  request the scenario expected a human to deny. The agent asks per tool call, validates arguments and feeds errors
  back, at ~6x the mock tokens and ~1.5x the wall time.
- **Live crash experiment D** (`loadtest/agent-chaos.mjs`): run parked mid-loop at the refund approval, JVM
  force-killed, fresh JVM (5.6 s startup), `reviewer` + `finance` approved; the restarted worker resumed and issued
  exactly one refund (`RF-...`, ledger 0 -> 1, `replayed=false`).
- **Live crash experiment E**: same setup but rejected after restart; run completed `SUCCEEDED` with
  `status: "blocked"`, `DENIED` tool call and ledger 1 -> 1.
- **Multiple instances** (`MultiInstanceIT`): approval parked on instance A resumed by instance B with one refund;
  a `RUNNING` tool call taken over by the other instance with the same idempotency key (2 invocations, 1 side-effect
  write) and the stalled worker's late result fenced.

![Completed agent step](../screenshots/08-agent-completed.png)
![Denied tool call fed back to the model](../screenshots/09-agent-denied.png)

## What this costs, and what it does not prove

- **The mock model is not an LLM.** All numbers above are deterministic and local. The OpenAI-compatible adapter has
  protocol tests against a local HTTP stub, but real-model latency, cost and reliability are not measured yet;
  `loadtest/agent-eval-real.mjs` is the driver for that next run.
- **The agent is more expensive than a fixed workflow.** Persistent tool schemas and transcripts cost tokens every
  turn. Use a durable agent when the task is open-ended or tools can fail/need approval; keep linear workflows
  linear.
- **Single-process inference, not a platform.** The engine handles leases, fencing, retries, approvals, budgets and
  idempotency; it does not do RAG, vector stores, MCP transports, streaming tokens, or multi-agent graphs. Those
  are deliberate non-goals in the current scope.
- **The tool loop runs during a leased step.** Long model calls need a lease long enough (or a heartbeat, which the
  worker does); a dead worker's lease still has to expire before takeover.

## When not to build this

If you already run Temporal, model the agent loop as a workflow; if you are prototyping, use Spring AI or LangGraph
and keep the loop in memory. Build the durable loop when you are on Spring Boot + PostgreSQL, you need approvals
and side effects to be crash-safe, and you don't want another cluster. The useful part of this project is that every
state transition is explicit SQL you can inspect - which is also what makes it debuggable when something goes wrong
at 2am.

## Links

- Code + docs: <https://github.com/rishabh-j-23/weft>
- Architecture and internals: `docs/ARCHITECTURE.md`, `docs/INTERNALS.md`
- Benchmarks, crash experiments and evaluation: `docs/BENCHMARKS.md`
- Demo recording script: `docs/DEMO.md`
