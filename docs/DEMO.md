# Demo walkthrough

## 2-minute demo recording (durable `support-agent`)

Prereqs: `docker compose up -d postgres`, then `make run` (or `./mvnw -pl weft-demo -am spring-boot:run`), app on
`http://localhost:8088`, open `http://localhost:8088/weft/` and sign in as `requester` / `requester` (or use the
demo dashboard at `/`). The offline mock model is deterministic; no API key is needed.

1. **Submit the agent run (10 s).** In `/weft/`, pick `support-agent` and paste:
   ```json
   {"orderId":"ORD-2087","customerName":"Meera Iyer","amount":199,"message":"Bought by mistake, please refund."}
   ```
   Click submit. The run moves to `WAITING_APPROVAL` after about a second.
2. **Show the parked agent loop (20 s).** Click the run. In the `resolve` step card, point out:
   - `agent` panel: `turns: 2`, `tool calls: 2`, `get_order: SUCCEEDED`, `issue_refund_for_order: AWAITING_APPROVAL`;
   - the persisted **transcript** (system, user, assistant tool call, `get_order` result);
   - the tool-call **idempotency key** `<runId>:resolve:call-2`;
   - the refund approval banner: quorum 2 distinct approvers (REVIEWER or FINANCE), separation of duties;
   - the refund ledger is still empty (the demo dashboard's `refundsInLedger` KPI, or `GET /api/stats`).
3. **Show the authorization gate (10 s).** Try to approve as `requester` (or via curl `-u requester:requester`) -
   `403 ROLE_REQUIRED`. Open the audit log briefly: `agent.started`, `agent.turn`,
   `agent.tool_call.requested`, `agent.tool_call.approval_requested`.
4. **Approve with two people (20 s).** Sign in as `reviewer` / `reviewer`, approve (comment optional) - still
   `WAITING_APPROVAL`, one vote shown. Sign in as `finance` / `finance`, approve. The worker resumes in about a
   second: `resolve` becomes `SUCCEEDED`, `agent.status COMPLETED`, final JSON output shows `status: issued`,
   `refundId: RF-...`; `reply` completes; run `SUCCEEDED`. Show that `demo_refunds` gained exactly one row (stats
   `refundsInLedger` +1).
5. **Show the denial path (20 s).** Submit a second run with the same input; wait for `WAITING_APPROVAL`; reject as
   `reviewer` with a comment. The run returns to `RUNNING` and **completes `SUCCEEDED`** with final output
   `status: blocked`, empty `refundId`, and the summary containing `denied by reviewer`; the refund ledger did not
   change. Point out `agent.tool_call.denied` and `agent.tool_call.denied_fed_back` in the audit log.
6. **Close with the crash proof (30 s, optional).** Mention `AgentEngineIT` (lease expiry re-executes a `RUNNING`
   call with the same key -> 2 invocations, 1 ledger row), the 30-scenario `AgentEvalIT`, and the live
   kill/restart evidence in `docs/BENCHMARKS.md` (Crash experiments D/E). Show the 30-panel Grafana dashboard
   (`http://localhost:3001`) with the "Durable agent loop" row after generating a few runs.

Curl equivalents (for terminal-only recording; `jq` optional):

```bash
# submit
curl -s -u requester:requester -X POST http://localhost:8088/api/runs \
  -H 'Content-Type: application/json' -H "Idempotency-Key: demo-$(date +%s)" \
  -d '{"workflow":"support-agent","input":{"orderId":"ORD-2087","customerName":"Meera Iyer","amount":199,"message":"Bought by mistake, please refund."}}'
# inspect: GET /api/runs/{id}  -> steps[key=resolve].agent.toolCalls / finalOutput
# approve as two distinct eligible approvers (step id from the run detail)
curl -s -u reviewer:reviewer -X POST http://localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision \
  -H 'Content-Type: application/json' -d '{"decision":"approve","comment":"Looks right"}'
curl -s -u finance:finance -X POST http://localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision \
  -H 'Content-Type: application/json' -d '{"decision":"approve","comment":"Budget confirmed"}'
# deny
curl -s -u reviewer:reviewer -X POST http://localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision \
  -H 'Content-Type: application/json' -d '{"decision":"reject","comment":"Outside refund window"}'
```

Screenshots already captured from the running dashboard with headless Chrome:
`docs/screenshots/07-agent-awaiting-approval.png` (parked mid-loop with policy chips, tool calls, idempotency keys
and approval box), `08-agent-completed.png` (schema-valid output, both approvers, executed refund) and
`09-agent-denied.png` (denial fed back, run completed `blocked`, no refund).

## Long-form write-up outline

A fuller version of these notes is in [`blog/durable-agent-loop.md`](blog/durable-agent-loop.md).

**Working title:** "Your AI agent's tool loop is not durable - here's what it takes in PostgreSQL"

1. **The bug in the naive loop:** a Spring AI / SDK tool loop lives in memory; a crash loses the transcript,
   retries can double-charge, and a human approval cannot hold a thread for hours.
2. **Make the loop state, not the process:** one model round trip per adapter call; persist transcript + usage;
   insert each tool call with `<runId>:<stepKey>:<toolCallId>` before execution; commit result + `tool` message in
   one transaction.
3. **Fence the workers:** leases + heartbeat + reaper + `(lease_owner, attempt)` fencing; lock order
   `step_runs -> runs`; what happens on every crash window (matrix in `docs/ARCHITECTURE.md`).
4. **Human-in-the-loop without dead ends:** roles, distinct-approver quorum, separation of duties, timeouts;
   approval requeues the step; denial/timeout is data fed back to the model, not a run failure.
5. **Guardrails are product requirements:** turn/tool/token/cost budgets, loop detection, allowlists, JSON-Schema
   validation of arguments and final output.
6. **Prove it:** show the 2-invocation/1-side-effect lease test, the 30-scenario eval, and the live kill/restart
   experiment; honest limits (mock model, no real-LLM latency benchmark yet).
7. **When not to build this:** Temporal, Spring AI, LangGraph; the seam (`ToolCallingModel`) and what you would
   adopt instead.
