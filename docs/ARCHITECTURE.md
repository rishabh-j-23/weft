# Architecture

Weft is a small durable workflow engine for AI-agent style workflows: sequential steps of type `llm`, `http`, and
`approval`, persisted in PostgreSQL. The design goal is **crash-safe, at-least-once step execution with durable
human-in-the-loop pauses and idempotent tools**, implemented with ordinary Spring Boot + JDBC and no external
workflow/orchestration dependency.

## Goals and non-goals

Goals

- A run survives any process death: committed step outputs are never lost or recomputed, in-flight steps are
  recovered after their lease expires, parked approvals wait indefinitely without holding a worker.
- Safe under concurrency: any number of app instances can poll the same database; a step is executed by at most
  one live owner at a time and stale workers are fenced out of committing.
- Side-effecting tools can be retried safely because workflows attach stable idempotency keys.
- Every transition is observable: a per-run audit trail, structured logs with run/step/request ids, and
  Prometheus metrics backing a provisioned Grafana dashboard.
- The engine is easy to reason about and demo: one process, one database, no broker.

Non-goals (deliberate, see [Limitations](#known-limitations-and-what-id-be-built-next))

- Parallel branches / DAGs, timers/schedules, child workflows, signals, or arbitrary loops. Steps run strictly
  sequentially.
- User-defined Java code steps (would need a sandbox). The step types are `llm`, `http`, and `approval`.
- Multi-tenant auth, per-user roles, or a secrets manager.

## Runtime view

```
                        ┌──────────────────────────── weft (JVM, Java 21) ───────────────────────────┐
  Browser / curl ──────▶│  REST API (RunController, WorkflowController, ApprovalService, StatsController) │
  loadtest.mjs           │        │  writes run/step rows + events in transactions (TransactionTemplate)     │
  chaos.mjs              │        ▼                                                                           │
                         │  PostgreSQL ◀────────────── StepLifecycleService (claim / complete / fail /      │
                         │  (weft-postgres)             parkForApproval / recoverExpiredLeases)            │
                         │        ▲   ▲                       ▲                                              │
                         │        │   │                       │ virtual threads (stepExecutor)               │
                         │        │   └── WorkerLoop ─────────┤                                              │
                         │        │       poll() @Scheduled   ├─▶ LlmExecutor ─▶ Mock / OpenAI-compatible    │
                         │        │       heartbeat()         └─▶ HttpExecutor ─▶ demo CRM / refunds / any   │
                         │        │       reap()                                                               │
                         │        └── Read API ──▶ RunViewFactory ──▶ JSON (steps, attempts, events)          │
                         └───────────────────────────────────────────────────────────────────────────────────┘
                                 │ /actuator/prometheus
                                 ▼
                     Prometheus (5 s scrape) ──▶ Grafana (provisioned "Weft" dashboard)
```

## Package map

| Package | Responsibility |
|---|---|
| `dev.weft.api` | `ApiException`, `ApiExceptionHandler` (one error envelope + request id), `StatsController` |
| `dev.weft.config` | `WeftProperties` (`@ConfigurationProperties`), `EngineConfig` (Clock, `HttpClient`, virtual-thread `stepExecutor`, scheduler), `RequestIdFilter` (MDC `requestId` + `X-Request-Id`), `ApiKeyInterceptor`, `WebConfig` |
| `dev.weft.workflow` | `WorkflowDefinition`/`StepDefinition`/`LlmConfig`/`HttpConfig`/`ApprovalConfig`/`RetryPolicy`, `WorkflowValidator`, `WorkflowStore`, `WorkflowService`, `WorkflowSeeder`, `WorkflowController` |
| `dev.weft.run` | Run/step/attempt/event persistence (`RunStore`, `StepStore`, `AttemptStore`, `EventStore`), `RunService`, `ApprovalService`, `RunViewFactory`, `RunViews`, `RunController` |
| `dev.weft.engine` | `WorkerLoop` (poll, execute, heartbeat, reap), `StepLifecycleService` (state transitions with fencing), `Advancer` (condition evaluation and next-step queueing), `Expressions` (SpEL templates/conditions), `WeftMetrics` |
| `dev.weft.executor` | `LlmExecutor` + `LlmProvider` (`MockLlmProvider`, `OpenAiCompatibleLlmProvider`), `HttpExecutor`, `LlmPricing` |
| `dev.weft.demo` | Demo data (`DemoData`), CRM/refund endpoints (`DemoController`), refund ledger (`DemoRefundStore`) |
| `dev.weft.common` | `JsonCodec` (lenient mapper + strict workflow mapper), `RowSupport` |

Dependencies point inward: controllers → services → stores; the engine only knows stores, executors, and
`Expressions`. SQL lives in the `*Store` classes; there is no JPA/Hibernate. `application.yml` enables Spring
Boot's virtual-thread support for the web tier; steps run on their own virtual-thread executor.

## Data model

Flyway migration `V1__init.sql`:

| Table | Key columns | Notes |
|---|---|---|
| `workflows` | `name` UNIQUE, `definition` JSONB, `version` | Upsert bumps `version`. Only the latest definition is stored here. |
| `runs` | `definition` JSONB (snapshot), `status`, `input`, `context` JSONB, `idempotency_key` UNIQUE, `idempotency_fingerprint`, `current_step_index`, `error`, timestamps | The **snapshot** is what execution reads, so editing a workflow never changes an in-flight run. `context` holds `{input, steps: {<key>: {output: …}}}` for expression evaluation. |
| `step_runs` | `run_id`, `step_index` UNIQUE (`run_id, step_index`), `step_key`, `type`, `status`, `attempt`, `max_attempts`, `scheduled_at`, `lease_owner`, `lease_expires_at`, `output` JSONB, `error`, approval fields, LLM usage fields | One row per materialized step. Steps are materialized lazily by `Advancer` as the run reaches them, including `SKIPPED` rows. |
| `step_attempts` | `step_run_id`, `attempt` UNIQUE (`step_run_id, attempt`), `status`, `error`, timestamps | Full attempt history per step: `RUNNING`, `WAITING`, `SUCCEEDED`, `FAILED`, `LEASE_EXPIRED`, `APPROVED`, `REJECTED`, `EXPIRED`. |
| `run_events` | `run_id`, `seq` UNIQUE (`run_id, seq`), `type`, `payload` JSONB | Append-only audit trail; `seq` is `max(seq)+1` per run under the run row lock. |
| `demo_refunds` | `idempotency_key` PRIMARY KEY, `refund_id`, `order_id`, `amount`, `reason` | Side-effect ledger for the demo refund tool. |

Partial indexes keep the hot sweep paths proportional to pending work rather than table size:

```sql
CREATE INDEX idx_step_runs_claimable       ON step_runs (scheduled_at)        WHERE status IN ('QUEUED', 'RETRY_SCHEDULED');
CREATE INDEX idx_step_runs_running_lease   ON step_runs (lease_expires_at)    WHERE status = 'RUNNING';
CREATE INDEX idx_step_runs_waiting_approval ON step_runs (approval_expires_at) WHERE status = 'WAITING_APPROVAL';
CREATE INDEX idx_step_runs_run_id          ON step_runs (run_id, step_index);
```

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
- `llm` / `http`: render template, call the provider/endpoint, then `lifecycle.complete(...)`; on a typed
  `LlmException`/`HttpStepException` call `lifecycle.fail(error, retryable, durationMs, jitter)`.
- `approval`: render the prompt and call `lifecycle.parkForApproval(step, workerId, prompt, timeoutSeconds)`.
- Any unexpected `RuntimeException` is logged and treated as a non-retryable failure. The permit is released and
  `poll()` is called again in `finally`.

Steps are I/O-bound (LLM latency, HTTP calls), so each runs on its own virtual thread from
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
  tools with side effects must be idempotent and workflows must pass a stable key — the bundled workflow sends
  `Idempotency-Key: {{ run.id }}:issue_refund`, and the demo refund endpoint enforces it with a primary-key ledger
  (see [BENCHMARKS.md](BENCHMARKS.md#crash-experiment-c--rewind-a-finished-side-effecting-step-idempotent-tool-replay)).
- **Durable waits cost nothing.** A parked approval is a row with `status = 'WAITING_APPROVAL'`; no lease, no
  permit, no thread. Restarting or scaling the app does not affect it.
- **Durable timers.** Delayed retries are rows with `scheduled_at` in the future; a poll picks them up when due.
  There are no in-memory timers to lose on restart.
- **Condition failures fail the run.** If a `when` guard throws during `Advancer.startNextStep` (e.g. a missing
  property), the run is marked `FAILED` with a `Condition for step '…' failed: …` error rather than silently
  skipping or retrying forever.
- **Template failures** (LLM prompt, HTTP request, approval prompt rendering) fail the step as non-retryable.
- **LLM usage** (estimated or provider-reported tokens and list-price cost) is stored per step and summed in
  `/api/stats` and `weft_llm_*` metrics.

## Workflow versioning and expressions

`WorkflowStore.upsert` stores the latest definition and bumps `version` on change; `runs.definition` receives a copy
at creation and is the only definition execution reads. `EngineIT.runKeepsTheWorkflowDefinitionItStartedWith`
verifies that updating a workflow mid-run does not change the running run.

`Expressions` parses with `SpelExpressionParser` but evaluates only against
`SimpleEvaluationContext.forPropertyAccessors(new MapAccessor()).build()`. This permits `input.amount > 250 or
steps.triage.output.risk == 'high'` and `{{ steps.lookup_order.output.item }}` while blocking `T(java.lang.Runtime)`,
constructors, and method invocation — workflow definitions are data, not code. `WorkflowValidator` parses every
condition and every `{{ … }}` placeholder at registration so syntax errors surface immediately;
`ExpressionsTest.simpleEvaluationContextBlocksTypeReferencesAndMethodInvocation` guards the sandbox property.

## Security posture

- `WEFT_API_KEY` (optional): constant-time comparison; protects non-GET `/api/**`; reads, the dashboard, actuator,
  and the demo endpoints stay open. Off by default for local review.
- Workflow JSON is validated strictly (unknown fields rejected, bounded sizes/timeouts/attempts, key and header-name
  patterns). No `Runtime.exec`, scripting, or class loading.
- **SSRF is not prevented:** `http` steps can call any URL that does not start with a placeholder-free invalid
  scheme. In a real deployment this needs an egress allowlist / network policy, because a workflow author can
  otherwise reach internal services. This is called out in the README's limitations.
- Error responses are sanitized (`INTERNAL_ERROR` for unexpected exceptions); stack traces stay in logs.
- Passwords/keys come from environment variables; `.env` is git-ignored.

## Observability

- **Logs:** one line per event with MDC `req` (request id), `run` (run id), `step` (step key), e.g.
  `… WARN [weft-sched-1] d.weft.engine.StepLifecycleService req= run=3455876a-… step= - Recovered expired lease …`.
- **Metrics:** all meters are created in `WeftMetrics` so names/tags stay aligned with
  `ops/grafana/dashboards/weft.json` (21 panels: run rates by status, step attempt outcomes, retry reasons, p50/p95
  step duration by type, pending approvals, approval wait, lease recoveries, stale completions, LLM tokens/cost).
  `WeftMetrics` documents why the submitted counter is `weft.runs.submitted` (Micrometer strips a trailing
  `created`, which would collide with `weft_runs_total`). In tests, `/actuator/prometheus` is only registered with
  `@AutoConfigureObservability` on the test base class.
- **Health:** liveness/readiness probe groups enabled; details hidden.
- **Audit trail:** every run exposes its ordered `events[]` through the API and dashboard.

## Testing strategy

56 tests (`mvn test`), all passing, run against a real PostgreSQL 16 container via Testcontainers
(`TestEnvironment` starts one `postgres:16-alpine` container and picks a free port; the same image as
`docker-compose.yml`).

| Class | Kind | What it pins down |
|---|---|---|
| `EngineIT` (11) | Integration, real DB, worker disabled, lifecycle driven directly | happy path + ordered audit log, durable parking + resume, rejection queues nothing further, invalid decisions, **expired lease re-queued and stale worker fenced from committing or failing**, lease expiry on final attempt fails the run, unreviewed approval expiry, retryable vs non-retryable failure and backoff, workflow snapshot immutability, idempotency replay/conflict, concurrent same-key submissions converge on one run |
| `EndToEndIT` (7) | Full stack over real HTTP with polling workers + demo tools | low-amount run skips approval and issues exactly one refund, transient CRM faults retried then human approval resumes the run, high-risk language forces approval and rejection has no side effect, idempotent resubmission, 8 concurrent runs get distinct refunds, structured correlated errors, health/metrics/dashboard/stats served |
| `ApiKeySecurityIT` (1), `ApiKeyInterceptorTest` (5) | Security | key required for writes, reads/dashboard open, header and Bearer accepted, wrong key rejected |
| `WorkflowValidatorTest` (10) | Unit | bundled workflow valid; unknown fields, duplicate keys, empty steps, bad names, bad LLM/HTTP config, retry bounds, invalid condition/template rejected |
| `ExpressionsTest` (7) | Unit | approval condition, scalar/nested/structured rendering, missing property fails, non-boolean condition fails, SpEL sandbox blocks type refs & method calls, validation at registration |
| `RetryPolicyTest` (5) | Unit | exponential growth, cap, jitter after cap, defaults, zero delay |
| `LlmExecutorTest` (5), `MockLlmProviderTest` (5) | Unit | code-fence stripping, JSON expectation, retryability propagation, non-retryable template errors; mock triage high/low risk, reply content, generic prompt, pricing |

## Known limitations and what I'd build next

| Limitation | Consequence | Next step |
|---|---|---|
| Sequential steps only | No fan-out/fan-in, no loops | Add a DAG/`dependsOn` model or parallel groups; the claim/lease machinery already supports concurrent steps per run |
| Textual templating (no JSON escaping) | Inputs containing quotes break JSON bodies (e.g. `http.body`) and can confuse prompts | Render JSON bodies via a JSON tree (`JsonNode` templating) instead of string substitution |
| SSRF via `http` steps | A workflow author can call internal endpoints | Egress allowlist or a tool registry with pre-approved hosts |
| Single shared API key / open reads | Not multi-tenant; anyone who can reach the UI can read runs | Per-tenant keys, read auth, RBAC for approvals |
| No payload encryption or secret interpolation | Workflow definitions are stored as plain JSONB | Secret references resolved at execution time (Vault/env), field-level encryption |
| Polling-based claiming | Empty polls every 100 ms per instance (cheap with the partial index, but not free) | `LISTEN/NOTIFY` or a dispatcher lease for sub-10 ms handoff; keep polling as the safety net |
| No dead-letter/replay API | Failed runs are inspected, not re-driven; Crash C needed SQL | Add an admin "retry from failed step" command that re-queues safely |
| Snapshot per run duplicates definition JSON | Storage grows with runs (~6 MB for 1.4k runs) | Store `(workflow_id, version)` and keep immutable version rows; snapshot only if needed for audit |
| Mock LLM by default | Benchmarks exclude real LLM latency/cost/failure modes | Benchmark against a local OpenAI-compatible stub with injected latency and errors |
| One DB, one region | Not tested across network partitions or failover | Run PostgreSQL with synchronous replication and test reaper behavior during failover |

## Design decisions and alternatives

| Decision | Why | Alternative considered |
|---|---|---|
| PostgreSQL as queue and state store | One dependency gives ACID transitions, `SKIP LOCKED` claiming, partial indexes, JSONB, and a durable audit log. No broker to operate; tests run against the same engine. | Kafka + Redis + a separate DB: more moving parts, and the hard part (atomic state+queue transition) is still in the DB. Temporal: solves it, but the point is to build and understand the mechanism; it is also the right tool once you outgrow Weft. |
| Explicit SQL via `JdbcClient` + `TransactionTemplate` | Row locks (`FOR UPDATE`), `SKIP LOCKED`, CTEs, and partial indexes are visible and reviewable in one place per store. | JPA/`@Version` optimistic locking — harder to reason about claim ordering and fencing with the exact SQL used. |
| Lease + heartbeat + attempt-number fencing | Recovers from any crash within ~lease duration without distributed locks; stale workers are rejected at commit. | `pg_try_advisory_lock` held for the duration of a step (session-bound, tricky with pooled connections and virtual threads). |
| Virtual threads + semaphore | Steps are I/O-bound; one virtual thread per in-flight step is cheap and makes blocking executors (`HttpClient.send`, `Thread.sleep`) read naturally. | Fixed platform thread pool: works, but wastes threads when concurrency is raised for LLM latency. |
| `SimpleEvaluationContext` with `MapAccessor` | Expressions in workflow JSON must not become RCE. | Full SpEL (unsafe), a custom expression language (more code), no conditions (less useful). |
| Snapshotted workflow definition per run | Mid-run deploys cannot change step indexes or guards of in-flight runs. | Version table joined at execution time (normalized, more joins). |
| Deterministic mock LLM provider by default | Demo/tests/benchmarks run offline and repeatably; real provider is one env var away. | Requiring an API key to start: hostile to reviewers. |
| Persist `step_attempts` separately from `step_runs` | Attempt history (including lease-expired and rejected ones) is queryable for audit and metrics without parsing events. | Derive attempts from events only. |
