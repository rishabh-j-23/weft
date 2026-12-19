# API & configuration reference

Base URL in local development: `http://localhost:8088`. All request and response bodies are JSON
(`Content-Type: application/json`) unless noted. The dashboard is served at `/`.

## Conventions

**Correlation.** Every response carries `X-Request-Id`. If the client sends a valid `X-Request-Id`
(`[A-Za-z0-9._-]{1,64}`) it is echoed; otherwise one is generated. The id appears in log lines (`req=…`)
and in error bodies. Every run and step log line also carries `run=<runId>` and `step=<stepKey>`.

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
| 400 | `INVALID_WORKFLOW` | Workflow JSON has unknown fields, bad keys, bad expressions, missing config, out-of-range retry/timeout |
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

## Auth

By default the API is open (it is a local demo). Set `WEFT_API_KEY` to require a key on every non-GET `/api/**`
request (`GET`, `HEAD`, `OPTIONS` and the dashboard stay open for easy review). Send the key as `X-API-Key: <key>`
or `Authorization: Bearer <key>`. Comparison is constant-time. This is deliberately a single shared key, not a
user system — see the README's limitations.

## Workflows

### `POST /api/workflows`

Register a workflow, or publish a new version of an existing one. Returns `201 Created` with the stored definition.
Re-registering an existing name increments its version; **in-flight runs keep the definition they started with**
(the full definition is snapshotted on the run row).

```bash
curl -s -X POST localhost:8088/api/workflows -H 'Content-Type: application/json' -d @workflow.json
```

### `GET /api/workflows`, `GET /api/workflows/{name}`

List definitions, or fetch one by name (`404 WORKFLOW_NOT_FOUND` if absent).

### Definition format

Strict JSON: unknown fields are rejected at registration time so typos fail loudly.

```json
{
  "name": "refund-triage",
  "description": "Optional, up to 500 characters.",
  "steps": [
    {
      "key": "triage",
      "name": "Classify request with LLM",
      "type": "llm",
      "when": "input.amount > 250 or steps.triage.output.risk == 'high'",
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
      "type": "http",
      "retry": { "maxAttempts": 4, "initialDelayMs": 300, "multiplier": 2.0, "maxDelayMs": 2000 },
      "http": {
        "method": "GET",
        "url": "{{ baseUrl }}/api/demo/crm/orders/{{ input.orderId }}",
        "headers": { "X-Run-Id": "{{ run.id }}" },
        "body": null,
        "timeoutSeconds": 5
      }
    },
    {
      "key": "approval",
      "type": "approval",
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
| `steps[].key` | `[a-zA-Z][a-zA-Z0-9_]{0,39}`, unique, also used as the key under `steps.<key>.output` |
| `steps[].type` | `llm`, `http`, or `approval` |
| `steps[].when` | Optional SpEL boolean expression (validated at registration) |
| `retry.maxAttempts` | 1–10 (default 1 when `retry` is omitted) |
| `retry.initialDelayMs` | 0–60000 (default 250) |
| `retry.multiplier` | 1.0–10.0 (default 2.0) |
| `retry.maxDelayMs` | 0–300000 (default 5000) |
| `llm` | required for `llm` steps; `prompt` required; `temperature` 0–2 (default 0); `maxTokens` 1–16384 (default 512); `expectJson` default false; `model` default from config |
| `http` | required for `http` steps; `url` starts with `http://`, `https://` or a `{{ … }}` placeholder; `method` one of GET/POST/PUT/PATCH/DELETE (default GET); `timeoutSeconds` 1–30 (default 10); header names `[A-Za-z0-9-]{1,64}` |
| `approval` | optional for `approval` steps; `timeoutSeconds` 1–2592000 (default 3600); `description` is a template rendered when the step parks |

**Templates and expressions**

`{{ expression }}` placeholders are rendered in `llm.system`, `llm.prompt`, `http.url`, `http.headers.*`,
`http.body`, and `approval.description`. `when` is a bare expression (no braces).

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
the limitations in the README.

**Semantics worth knowing**

- Steps run sequentially, top to bottom. A step whose `when` is false is recorded as `SKIPPED` (with a
  `step.skipped` event) and the run moves on.
- `approval` steps always get `maxAttempts = max(3, retry.maxAttempts)` so a worker crash in the tiny window
  between claiming and parking the step is recoverable.
- `expectJson: true` parses the LLM reply (after stripping a ```json fence) and requires a JSON object; a
  non-object reply is a retryable `LlmException`. `expectJson: false` returns parsed JSON if the text happens to be
  JSON, otherwise the raw text.
- HTTP steps treat 2xx as success. 408, 425, 429, 5xx, timeouts and I/O errors are retryable; other non-2xx are
  terminal for the attempt. JSON responses are parsed into objects/arrays, other bodies are returned as strings.
  Redirects are not followed.
- Retries use exponential backoff `min(initialDelayMs × multiplier^(attempt−1), maxDelayMs)`, rotated by a random
  jitter factor in `[0.8, 1.2]`.
- An LLM provider failure is retryable for 408, 409, 429, 5xx, timeouts, I/O errors, malformed provider JSON, and
  a missing `choices[0].message.content`.

## Runs

### `POST /api/runs`

```bash
curl -s -X POST localhost:8088/api/runs \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: order-1042-refund-1' \
  -d '{"workflow":"refund-triage","input":{"orderId":"ORD-2087","customerName":"Meera Iyer","amount":199,"message":"I want a refund for this book.","fault":"none"}}'
```

- `201 Created` for a new run; `200 OK` when an `Idempotency-Key` replays an existing run.
- Response header `Idempotency-Replayed: true|false`.
- Body is the full [run detail](#get-apirunsrunid).
- `Idempotency-Key` is optional; when present it is stored in a unique index together with a SHA-256 fingerprint of
  `workflow + "\n" + canonical input JSON`. Replaying the same key with the same fingerprint returns the original
  run and never creates a second one (even under concurrent submissions — the loser of the unique-index race
  re-reads the winner). Reusing a key with a different workflow or input returns `409 IDEMPOTENCY_KEY_REUSED`.
- Input is free-form JSON object, ≤ 64 KiB. Each workflow defines what keys it needs. `refund-triage` expects
  `orderId`, `customerName`, `amount` (number), `message`, and optional `fault` (`"none"` or `"transient"`).

### `GET /api/runs?status=&limit=`

Returns an array of `RunSummary`, newest first. `status` is optional and one of `RUNNING`, `WAITING_APPROVAL`,
`SUCCEEDED`, `FAILED`. `limit` defaults to 50 and is clamped to 1–200.

```json
{
  "id": "48481889-8ade-4318-9f94-ccd8483a3c88",
  "workflow": "refund-triage",
  "workflowVersion": 1,
  "status": "RUNNING",
  "currentStepKey": "issue_refund",
  "createdAt": "2026-12-19T14:25:23.770524Z",
  "durationMs": 1840,
  "input": { "orderId": "ORD-2087", "amount": 199, "...": "..." },
  "stepsTotal": 3
}
```

### `GET /api/runs/{runId}`

Returns `RunDetail`:

| Field | Meaning |
|---|---|
| `id`, `workflow`, `workflowVersion`, `status` | run identity and state |
| `input` | submitted input |
| `error` | terminal error message (null unless failed) |
| `createdAt`, `startedAt`, `finishedAt`, `durationMs` | timestamps; `durationMs` is `finishedAt − createdAt` once terminal, otherwise live |
| `steps[]` | one entry per materialized step, ordered by `index`: `id`, `key`, `name`, `index`, `type`, `status`, `attempt`, `maxAttempts`, `scheduledAt`, `startedAt`, `finishedAt`, `durationMs`, `output`, `error`, `approvalPrompt`, `approvalExpiresAt`, `approvedBy`, `decidedAt`, `llm` (`model`, `promptTokens`, `completionTokens`, `costMicros`), `attempts[]` |
| `steps[].attempts[]` | `attempt`, `status` (`RUNNING`, `WAITING`, `SUCCEEDED`, `FAILED`, `LEASE_EXPIRED`, `APPROVED`, `REJECTED`, `EXPIRED`), `error`, `startedAt`, `finishedAt`, `durationMs` |
| `events[]` | append-only audit trail, ordered by `seq`: `seq`, `type`, `payload`, `createdAt` |

Run statuses: `RUNNING`, `WAITING_APPROVAL`, `SUCCEEDED`, `FAILED`.
Step statuses: `QUEUED`, `RUNNING`, `RETRY_SCHEDULED`, `WAITING_APPROVAL`, `SUCCEEDED`, `FAILED`, `SKIPPED`.

Event types: `run.created`, `step.queued`, `step.skipped`, `step.succeeded`, `step.attempt_failed`,
`step.retry_scheduled`, `step.lease_expired`, `step.failed`, `approval.requested`, `approval.approved`,
`approval.rejected`, `approval.expired`, `run.succeeded`, `run.failed`.

`step.retry_scheduled` payload has `reason: "error" | "lease_expired"`, `delayMs`, `attempt`, `nextAttempt`.

### `POST /api/runs/{runId}/steps/{stepId}/decision`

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

## Stats

### `GET /api/stats`

Cheap snapshot for the dashboard header (Prometheus remains the source of truth for time series):

```json
{
  "runsTotal": 1386,
  "runsByStatus": { "RUNNING": 0, "WAITING_APPROVAL": 0, "SUCCEEDED": 1386, "FAILED": 0 },
  "stepRetries": 200,
  "leaseRecoveries": 1,
  "refundsInLedger": 1385,
  "llmPromptTokens": 274000,
  "llmCompletionTokens": 123000,
  "llmCostMicros": 118000
}
```

`stepRetries` counts `step.retry_scheduled` events; `leaseRecoveries` counts attempts with status `LEASE_EXPIRED`.

## Demo tools

These stand in for external systems so the demo runs offline. They are ordinary HTTP endpoints — workflows call
them over HTTP like any other tool.

### `GET /api/demo/orders`

Lists the four demo orders used by the dashboard's scenario picker.

| Order | Customer | Item | Amount (INR) |
|---|---|---|---:|
| `ORD-1042` | Aarav Sharma | Noise-cancelling headphones | 1499 |
| `ORD-2087` | Meera Iyer | Python Crash Course | 199 |
| `ORD-3155` | Rohan Verma | Mechanical keyboard | 2499 |
| `ORD-4210` | Ananya Nair | 4K monitor | 8999 |

### `GET /api/demo/crm/orders/{orderId}`

Query parameters:

| Param | Meaning |
|---|---|
| `fault=transient` | The first **two** calls for the same `X-Run-Id` + `orderId` pair return `503 UPSTREAM_TIMEOUT`; the third succeeds. Used to exercise retries. |
| `delayMs=<n>` | Optional 0–15000 ms artificial delay (clamped). Used by the crash-recovery experiment to keep a step in flight while the app is killed. Returns `503 INTERRUPTED` if the thread is interrupted. |

Returns `{ orderId, customerName, item, amount, currency, eligibleForRefund, source }`, or `404 ORDER_NOT_FOUND`.

### `POST /api/demo/refunds`

Header `Idempotency-Key` (required, ≤ 200 chars). Body `{ "orderId": "ORD-2087", "amount": 199, "reason": "…" }`.

The refund is recorded in the `demo_refunds` table keyed by the idempotency key (primary key). The first call
inserts a row and returns `"replayed": false`; any later call with the same key returns the **same** `refundId`
with `"replayed": true` and does not insert again. The refund ID is the first 8 hex characters of
`SHA-256(idempotencyKey)`, prefixed `RF-`, so it is stable by construction.

```json
{
  "refundId": "RF-FABFFD75", "orderId": "ORD-2087", "amount": 199.0, "currency": "INR",
  "status": "issued", "replayed": true, "ledgerTotal": 1385
}
```

| HTTP | Code | When |
|---:|---|---|
| 400 | `IDEMPOTENCY_KEY_REQUIRED` / `INVALID_IDEMPOTENCY_KEY` / `INVALID_REFUND` | Missing key, key too long, or missing `orderId`/`amount` |
| 404 | `ORDER_NOT_FOUND` | Unknown order |
| 422 | `REFUND_AMOUNT_INVALID` | Amount ≤ 0 or > order amount |

## Actuator & UI

| Path | Purpose |
|---|---|
| `GET /` | Vanilla-JS dashboard (launch scenarios, watch runs, approve/reject, inspect steps/attempts/events) |
| `GET /actuator/health` (+ `/liveness`, `/readiness`) | Health probes; details hidden (`show-details: never`) |
| `GET /actuator/prometheus` | Prometheus scrape endpoint |
| `GET /actuator/metrics`, `/actuator/metrics/{name}` | Micrometer metric inspection |
| `GET /actuator/info` | Empty info endpoint |

### Metrics (as exported on `/actuator/prometheus`)

All meters carry `application="weft"`.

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

## Configuration

Everything has a working default; override with environment variables (or `--weft.*` Spring properties).

| Variable | Default | Purpose |
|---|---|---|
| `SERVER_PORT` | `8088` | HTTP port |
| `WEFT_API_KEY` | empty (off) | Require `X-API-Key`/Bearer on non-GET `/api/**` |
| `WEFT_BASE_URL` | `http://localhost:${SERVER_PORT}` | Base URL workflows use to call back into the demo tools |
| `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD` | `localhost`, `5433`, `weft`, `weft`, `weft` | PostgreSQL connection |
| `DB_POOL_SIZE` | `16` | Hikari maximum pool size |
| `WEFT_WORKER_ENABLED` | `true` | Run the polling worker, heartbeat, and reaper in this process |
| `WEFT_WORKER_CONCURRENCY` | `8` | Max steps in flight per instance |
| `WEFT_WORKER_POLL_INTERVAL_MS` | `100` | Safety-net poll interval (workers also poll immediately after finishing a step) |
| `WEFT_WORKER_LEASE_DURATION_MS` | `10000` | How long a claimed step's lease lasts without a heartbeat |
| `WEFT_WORKER_HEARTBEAT_INTERVAL_MS` | `2000` | Lease-extension interval |
| `WEFT_WORKER_REAPER_INTERVAL_MS` | `2000` | Sweep interval for expired leases and approvals |
| `WEFT_LLM_PROVIDER` | `mock` | `mock` (offline, deterministic) or `openai` (any OpenAI-compatible `/chat/completions`) |
| `WEFT_LLM_BASE_URL` | `https://api.openai.com/v1` | Provider base URL when `openai` |
| `WEFT_LLM_API_KEY` | empty | Provider key when `openai` |
| `WEFT_LLM_MODEL` | `gpt-4o-mini` | Default model for `llm` steps without `model` |
| `WEFT_LLM_TIMEOUT_SECONDS` | `30` | Provider request timeout |
| `WEFT_LLM_INPUT_USD_PER_M` | `0.15` | Price used to estimate cost |
| `WEFT_LLM_OUTPUT_USD_PER_M` | `0.60` | Price used to estimate cost |

`WEFT_WORKER_ENABLED=false` turns an instance into an API-only node; such an instance can still submit runs and
record approval decisions while other instances (with the worker enabled) execute them.

**Mock LLM behaviour** (`MockLlmProvider`): a deterministic heuristic stand-in, not a language model. It returns
the triage JSON (risk `high` on words like "chargeback", "lawyer", "legal", "fraud", "angry"; otherwise `low`), a
refund reply templated from the prompt and the refund tool output, or `{"mock":true,"summary":"…"}` for any other
prompt. Token counts are estimated as `ceil(chars / 4)`.
