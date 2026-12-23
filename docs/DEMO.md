# Demo walkthrough

## 2-minute showcase: the durable SRE incident commander (`incident-response`)

Prereqs: `docker compose up -d postgres`, then `make run` (or `./mvnw -pl weft-demo -am spring-boot:run`); app on
`http://localhost:8088`. Open `http://localhost:8088/weft/` and sign in as `admin` / `admin` (to see the builder,
profiles and config too) or `requester` / `requester` for the run flow. The offline mock model is deterministic; no
API key is needed.

1. **Submit the incident (10 s).** In `/weft/`, pick `incident-response` and paste:
   ```json
   {"incidentId":"INC-2041","reporter":"on-call-bot","title":"Checkout 5xx spike after release 4.8.2","symptom":"p99 latency 2.4s and 18% HTTP 500s on POST /payments"}
   ```
   Click submit. The run moves to `WAITING_APPROVAL` after ~1 second.
2. **Show the agent's investigation (25 s).** Click the run and point out the `investigate` step card:
   - agent panel: `turns: 5`, `tool calls: 5` - `get_incident`, `query_logs`, `get_recent_deploys` and
     `search_runbooks` ran automatically and returned real data; `rollback_deployment` is `AWAITING_APPROVAL` with
     arguments `incidentId=INC-2041, service=checkout-api, targetVersion=4.8.1`;
   - the persisted transcript (incident record, error signature `NullPointerException in
     PaymentIntentProcessor.applyRetryPolicy`, deploy list with suspect `4.8.2`, runbook `RB-104`);
   - the approval banner: **roles REVIEWER/ADMIN, quorum 1, separation of duties ON**, prompt "Approve the agent's
     production rollback for incident INC-2041?"; the idempotency key `<runId>:investigate:call-5`;
   - the audit log entries: `agent.started`, `agent.turn` x5, `agent.tool_call.completed` x4,
     `agent.tool_call.approval_requested`.
3. **Show the safety gate (10 s).** Try to approve as `requester` (or with `curl -u requester:requester`) → `403`.
   No remediation row exists yet (`remediationsInLedger` KPI stays 0).
4. **Approve and watch it resume (20 s).** Sign in as `reviewer` / `reviewer` and approve. The worker resumes in
   about a second: `rollback_deployment` executes once with its persisted idempotency key, `check_service_health`
   returns `healthy`, and the model returns the schema-validated postmortem JSON:
   `incidentId=INC-2041`, `service=checkout-api`, `severity=high`, `rootCause` with the NPE, `mitigation`
   `{action:"rollback_deployment", targetVersion:"4.8.1", status:"completed", remediationId:"REM-..."}`. The
   `status_update` step emits a 3-bullet stakeholder update. `remediationsInLedger` becomes 1.
5. **Show the denial path (25 s).** Submit `INC-2042` (`{"incidentId":"INC-2042","reporter":"kube-events",
   "title":"Catalog memory growth after cache rollout","symptom":"Pods OOMKilled every 40 minutes after release 7.1.0"}`);
   wait for `WAITING_APPROVAL`; reject as `reviewer` with "Change freeze during peak sale; capture a heap profile
   first". The run returns to `RUNNING` and **completes `SUCCEEDED`** with `mitigation.status: "blocked"`, empty
   `remediationId`, `rootCause` containing `OutOfMemoryError`, no `check_service_health` call, no remediation row,
   audit events `agent.tool_call.denied` + `agent.tool_call.denied_fed_back`, and a stakeholder update whose
   mitigation bullet says `(blocked)`.
6. **Close with the durability evidence (20 s).** Mention `AgentEngineIT` (lease expiry re-executes a `RUNNING`
   tool call with the same key -> 2 invocations, 1 ledger row), `IncidentAgentIT` (replaying the remediation key
   returns `replayed: true` and the same `remediationId`), `MultiInstanceIT` (two instances take over a running
   agent tool call), the 30-scenario `AgentEvalIT` / `AgentVsWorkflowEvalIT` and the live kill/restart experiments
   D/E in `docs/BENCHMARKS.md`. Show the Grafana "Durable agent loop" row after a few runs if running the full
   compose profile.

Screenshots captured from the running dashboard: `docs/screenshots/13-incident-awaiting-rollback.png` (parked on
rollback with diagnostics + approval policy), `14-incident-completed.png` (postmortem, remediation and status
update), plus the refund-agent and builder/profiles/config screenshots (07-12).

Curl equivalents:

```bash
# submit
curl -s -u requester:requester -X POST http://localhost:8088/api/runs \
  -H 'Content-Type: application/json' -H "Idempotency-Key: incident-$(date +%s)" \
  -d '{"workflow":"incident-response","input":{"incidentId":"INC-2041","reporter":"on-call-bot","title":"Checkout 5xx spike after release 4.8.2","symptom":"p99 latency 2.4s and 18% HTTP 500s on POST /payments"}}'
# inspect: GET /api/runs/{id} -> steps[key=investigate] (agent panel, approvalPrompt, approvalsRequired=1, approverRoles)
# approve as reviewer (or admin) - one on-call approver, requester refused
curl -s -u reviewer:reviewer -X POST http://localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision \
  -H 'Content-Type: application/json' -d '{"decision":"approve","comment":"Rollback approved"}'
# deny the rollback for INC-2042
curl -s -u reviewer:reviewer -X POST http://localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision \
  -H 'Content-Type: application/json' -d '{"decision":"reject","comment":"Change freeze during peak sale"}'
```

The bundled AI agent also includes the refund flow from earlier demos:

| Workflow | Showcases | Trigger |
|---|---|---|
| `incident-response` | Flagship: 6 typed tools, diagnostics -> approval-gated rollback -> health check -> schema postmortem -> stakeholder update; denial path | `INC-2041` / `INC-2042` / `INC-2043` |
| `support-agent` | Durable refund agent with two-person REVIEWER/FINANCE tool-call approval, plan/refund/answer, denial + crash replay | `{"orderId":"ORD-2087","customerName":"Meera Iyer","amount":199,"message":"Bought by mistake, please refund."}` |
| `refund-triage` | Deterministic + LLM triage, retries with backoff, step-level approval, idempotent tool step | `ORD-1042`, amount 1499, optional `"fault":"transient"` |
| `crash-probe` | Slow HTTP step used for lease-expiry/fencing chaos experiments | any input |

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
   approval requeues the step; denial/timeout is data fed back to the model, not a run failure. The
   `incident-response` demo is the concrete example: diagnostics run automatically, rollback waits for on-call
   approval, a rejected rollback still produces a blocked postmortem.
5. **Guardrails are product requirements:** turn/tool/token/cost budgets, loop detection, allowlists, JSON-Schema
   validation of arguments and final output.
6. **Prove it:** show the 2-invocation/1-side-effect lease test, the 30-scenario eval, incident and refund
   end-to-end tests, and the live kill/restart experiment; honest limits (mock model, no real-LLM latency
   benchmark yet).
7. **When not to build this:** Temporal, Spring AI, LangGraph; the seam (`ToolCallingModel`) and what you would
   adopt instead.
