# Benchmarks & failure experiments

All numbers below were measured on a single developer laptop on 2026-12-19. The benchmark groups and the three
crash experiments were **re-measured after the framework-first refactor** (three-module build, Java DSL workflows,
`@AgentTool` tool steps over Spring `RestClient`, AOP instrumentation), from the Dockerized demo app built by
the root `Dockerfile`. Raw outputs are checked in under [`loadtest/results/`](../loadtest/results). Read the
[method and caveats](#method-and-caveats) before quoting any figure.

## TL;DR

| Experiment | Runs | Succeeded | Throughput | E2E p50 / p95 / p99 (ms) | Submit p50 / p95 (ms) | Notes |
|---|---:|---:|---:|---|---|---|
| Baseline, 200 runs ([a](../loadtest/results/baseline-200.json), [b](../loadtest/results/baseline-200b.json)) | 200 | 100% | 56.2 – 66.1 runs/s | 448 / 741 / 857 · 375 / 546 / 614 | 45 / 294 · 43 / 252 | first trials, warming |
| Baseline, 400 runs ([a](../loadtest/results/baseline-400.json), [b](../loadtest/results/baseline-400b.json)) | 400 | 100% | 74.9 – 81.2 runs/s | 369 / 487 / 515 · 349 / 423 / 457 | 37 / 81 · 36 / 80 | steady state |
| Injected faults: every lookup fails twice ([json](../loadtest/results/faults-100.json)) | 100 | 100% | 17.0 runs/s | 1199 / 1354 / 1366 | 16 / 75 | 200 retries observed & counted, 100 refunds, 0 duplicates |
| Human approval on every run ([json](../loadtest/results/approval-60.json)) | 60 | 100% | 29.8 runs/s | 363 / 509 / 522 | 17 / 39 | 100 ms simulated reviewer delay; approval wait p50 126 ms |
| Crash A: hard kill while parked at approval | 1 | 100% | — | — | — | approval survived kill, run finished after restart |
| Crash B: hard kill mid-step | 1 | 100% | — | — | — | attempt #1 `LEASE_EXPIRED`, attempt #2 `SUCCEEDED` |
| Crash C: rewind a finished run's side-effecting step | 1 | 100% | — | — | — | `@AgentTool` refund replayed (`replayed: true`), same refund ID, 1 ledger row |

**Headline:** ~75–81 completed `refund-triage` runs/sec (≈ 300–324 executed step attempts/sec, or ≈ 375–405 of the
five defined steps/sec including skipped approvals) on a 6-core/12-thread laptop with a mock LLM and PostgreSQL
running in Docker Desktop, with 100% success across 1,360 baseline/fault/approval runs and a 1:1 correspondence
between successful refund-triage runs and rows in the idempotent refund ledger.

## Method and caveats

**Hardware / software**

- Windows 11 Home, AMD Ryzen 5 5600H (6 cores / 12 logical processors), 23.3 GB RAM.
- Java 21.0.13.1 (Temurin), Spring Boot 3.5.16, Node v24.13.0, PostgreSQL 16.15 in Docker Desktop (`weft-postgres`).
- Demo app (`weft-demo`) running as Docker container `weft-app`, built by the multi-module `Dockerfile`
  (`mvn -DskipTests -pl weft-demo -am package`), started with `docker compose --profile full up -d --build`.
- App, load generator, and PostgreSQL all on the same host. They compete for the same CPU and loopback interface.

**App configuration during benchmarks** (the `app` service in `docker-compose.yml`; defaults come from
`application.yml` / `WeftProperties`):

| Setting | Value |
|---|---|
| `WEFT_WORKER_CONCURRENCY` | 16 (set by `docker-compose.yml` for the `app` service; the `application.yml` default is 8) |
| `WEFT_WORKER_POLL_INTERVAL_MS` | 100 |
| `WEFT_WORKER_LEASE_DURATION_MS` | 10000 |
| `WEFT_WORKER_HEARTBEAT_INTERVAL_MS` | 2000 |
| `WEFT_WORKER_REAPER_INTERVAL_MS` | 2000 |
| Hikari pool (`DB_POOL_SIZE`) | 16 |
| `WEFT_LLM_PROVIDER` | `mock` (in-process, deterministic, ~0 ms; token counts are estimated at 4 chars/token) |
| Demo CRM / refund latency | `Thread.sleep(20)` ms each |
| `weft.aop.enabled` | true (`AgentToolAspect` records `weft.tool_*` metrics around every tool call) |

**Workflow under test:** `refund-triage`, declared as a Java `Workflow` bean in `weft-demo`. In the `auto`
scenario (`ORD-2087`, INR 199, low-risk message) the `approval` step is skipped, so each run executes 4 real steps:
LLM triage (in-process mock, ~0 ms), `lookup_order` (`@AgentTool` method calling the demo CRM over `RestClient`,
20 ms simulated CRM latency), `issue_refund` (`@AgentTool` method calling the demo refunds endpoint with
`Idempotency-Key: <runId>:issue_refund`, 20 ms simulated latency + one Postgres insert), and LLM reply (in-process
mock, ~0 ms). Roughly 40 ms per run is the demo's own simulated latency; the rest is engine, queueing, local HTTP
round trips, and AOP instrumentation.

**Load generator:** [`loadtest/loadtest.mjs`](../loadtest/loadtest.mjs), a zero-dependency Node script. It is
closed-loop: `concurrency` workers repeatedly submit `POST /api/runs` with a fresh `Idempotency-Key`, then poll
`GET /api/runs/{id}` with adaptive intervals (15 ms, ×1.25 each poll, capped at 150 ms) until the run is terminal.

- The polling traffic is real load on the same app and competes with the worker. A push-based results channel
  would report lower end-to-end latency; the numbers here are **API-observed** latency including poll granularity.
- `endToEndLatencyMs` is measured from just before `POST /api/runs` until the first poll that observes a terminal
  status. It includes submit latency and up to ~150 ms of polling lag at the tail. Treat the p50–p99 spread as
  including that observation error.
- `submitLatencyMs` is the time for `POST /api/runs` to return.
- `stepDurationMs` comes from each step's recorded `durationMs` in `GET /api/runs/{id}` (millisecond resolution).
- The script snapshots `/api/stats` before and after and records the delta (`serverStatsDelta`), and counts
  `step.retry_scheduled` / `step.lease_expired` events in the runs it observed.
- Before the benchmark groups, `runs, demo_refunds` were truncated
  (`TRUNCATE runs, demo_refunds RESTART IDENTITY CASCADE`); workflow rows were kept. The Java workflow beans had
  already been published by the starter's `WorkflowRegistrar` at app startup (workflow version 2, after the
  tool-step refactor changed the definitions). The app container had served two verification runs before the
  truncation, so the JVM was warm; no separate warm-up result file is kept.
- Trial-to-trial variance is roughly ±15–20% (JIT compilation, GC, Docker Desktop VM scheduling, background load).
  Two trials are reported for each baseline size for that reason; do not treat the best trial as the expected value.
- These are fresh numbers for the refactored build. An earlier pre-refactor, single-module version of this repo
  measured 43–46 runs/s for the same 400-run trial on the same machine; that is not a controlled A/B comparison
  (background load and container/JIT state differed), so the two sets should not be used to attribute a speed-up
  to the refactor.

## Baseline (no faults)

| Trial | Runs | Concurrency | Wall (s) | Throughput | Submit p50 / p95 / p99 | E2E p50 / p95 / p99 | lookup p50 / p95 | refund p50 / p95 |
|---|---:|---:|---:|---:|---|---|---|---|
| `baseline-200` | 200 | 32 | 3.56 | 56.19 runs/s | 44.9 / 294.2 / 437.8 ms | 448 / 741 / 857 ms | 37 / 52 ms | 53 / 73 ms |
| `baseline-200b` | 200 | 32 | 3.03 | 66.08 runs/s | 42.6 / 252.2 / 255.7 ms | 375 / 546 / 614 ms | 33 / 47 ms | 46 / 63 ms |
| `baseline-400` | 400 | 32 | 5.34 | 74.90 runs/s | 37.5 / 81.1 / 109.3 ms | 369 / 487 / 515 ms | 28 / 37 ms | 42 / 61 ms |
| `baseline-400b` | 400 | 32 | 4.93 | 81.21 runs/s | 35.8 / 80.0 / 106.7 ms | 349 / 423 / 457 ms | 26 / 33 ms | 38 / 55 ms |

Observations:

- All 1,200 runs in these four trials ended `SUCCEEDED`; `serverStatsDelta.runs` and `.refunds` matched the run
  count in every trial (200/200, 200/200, 400/400, 400/400), and retries / lease recoveries were 0.
- The first trial after the reset was the slowest (`baseline-200` 56.2 runs/s) and the last was the fastest
  (`baseline-400b` 81.2). Submit p95 and E2E p95 also dropped as the JVM and connection pools warmed. Results are
  reported as a range.
- `triage` and `reply` mock-LLM steps recorded 0 ms (occasionally 1–2 ms max); `lookup_order` and `issue_refund` are
  `tool` steps whose server-reported p50s include the 20 ms simulated latency plus a loopback `RestClient` call.
  Their p50s fell from 37/53 ms in the first 200-run trial to 26/38 ms in the last 400-run trial as queueing eased.
- The 400-run E2E p50 of ~0.35–0.37 s is dominated by queueing behind the 16 worker permits plus the 100 ms poll
  tick for follow-up work, not by the step bodies (~40 ms of simulated latency plus engine overhead).
- The load generator's poll loop adds observation error at the tail: 400-run E2E p99 is 457–515 ms while submit
  p99 is 107–109 ms.

## Fault injection: every run retries twice

Command: `node loadtest/loadtest.mjs --label faults-100 --runs 100 --concurrency 24 --faultRate 1`.

With `fault: "transient"` in the input, the demo CRM returns HTTP 503 for the first two lookups of each run (keyed
by `X-Run-Id` + order). `lookup_order` is a Java tool (`CrmTools.lookupOrder`) that wraps the 503 as a retryable
`ToolException`; the step is configured with `maxAttempts: 4`, `initialDelayMs: 300`, `multiplier: 2.0`,
`maxDelayMs: 2000`, and the engine applies 0.8–1.2 jitter.

| Metric | Value |
|---|---|
| Runs / succeeded | 100 / 100 |
| Throughput | 16.95 runs/s (5.90 s wall) |
| Submit p50 / p95 | 16.2 / 74.6 ms |
| E2E p50 / p95 / p99 | 1199.2 / 1353.8 / 1366.1 ms |
| `step.retry_scheduled` events observed | 200 (2 per run) |
| Server-side retry delta (`/api/stats`) | 200 |
| Refunds issued | 100 (1:1 with runs) |
| Lease recoveries | 0 |
| Failures | 0 |

The retry backoff is visible in the end-to-end latency: two failures add roughly 240–360 ms + 480–720 ms of
scheduled backoff (first and second retry), i.e. ~0.7–1.1 s, which matches the ~0.8 s p50 increase over the
400-run baseline and the drop in throughput (closed-loop clients wait on the backoff). Timings from one failing
run (`20749675-30ac-4f77-bd2d-bf02ef66d945`):

```
attempt 1 failed after 25 ms  -> retry scheduled in 331 ms (300 ms * jitter ~1.10)
  error: HTTP 503 from CRM lookup ORD-2087: {"error":{"code":"UPSTREAM_TIMEOUT",
         "message":"Simulated CRM timeout (call 1 of 2 before recovery)"},...}
attempt 2 failed after 30 ms  -> retry scheduled in 630 ms (600 ms * jitter ~1.05)
attempt 3 succeeded after 22 ms
```

The important invariant is not the latency; it is that 200 failures produced exactly 200 retries, 100 runs, and
100 refunds — every step that failed transiently was retried by the durable engine, and the side-effecting
`issue_refund` tool was called exactly once per run.

## Human approval on every run

Command: `node loadtest/loadtest.mjs --label approval-60 --runs 60 --concurrency 12 --scenario approval --reviewDelayMs 100`.

The `approval` scenario uses `ORD-1042` / INR 1499, so the `approval` step's `when` guard is true. The load
generator waits until the run is `WAITING_APPROVAL`, sleeps 100 ms (simulated reviewer), posts an approval, then
waits for completion.

| Metric | Value |
|---|---|
| Runs / succeeded | 60 / 60 |
| Throughput | 29.79 runs/s (2.01 s wall) |
| Submit p50 / p95 | 16.8 / 39.4 ms |
| E2E p50 / p95 / p99 | 362.7 / 509.1 / 522.0 ms |
| Approval wait p50 / p95 (server-recorded, `approval.startedAt → decidedAt`, includes the 100 ms reviewer delay) | 125.8 / 136.8 ms |
| `approval` step duration p50 / p95 (includes wait) | 158 / 178 ms |
| Refunds issued | 60 (1:1) |
| Approvals skipped | 0 |

A parked run holds no worker permit and no lease: while it waits for a human, the worker that parked it has already
released its slot. Waiting for days costs nothing (see Crash A for the kill-and-restart proof).

## Crash experiment A — hard kill while parked at human approval

Goal: prove that a waiting human-in-the-loop run lives in PostgreSQL, not in a JVM.

1. `node loadtest/chaos.mjs start-waiting` created run `3c8c7c65-be61-449b-bdf7-fca0f255d53b` (`refund-triage`,
   INR 1499, `ORD-1042`), approval step `52ccecdb-1718-45d8-b71c-991d3cfc3f4a`, status `WAITING_APPROVAL`; 276 ms
   after creation it was parked with the prompt intact.
2. The app container was hard-killed (`docker kill weft-app`, no graceful shutdown, no in-flight drain) while the
   run was parked.
3. `docker start weft-app` started a fresh JVM: log `Started WeftDemoApplication in 4.916 seconds` and
   `Workflow 'refund-triage' ready: version=2, steps=5`.
4. `GET /api/runs/3c8c7c65-…` after restart showed the run still `WAITING_APPROVAL` with the approval step still
   `WAITING_APPROVAL`. `node loadtest/chaos.mjs resume-approval` then approved it as `chaos-operator`.

Result:

- Run `SUCCEEDED`, total elapsed 9,022 ms (17:04:33.507 → 17:04:42.530 UTC); the approval step recorded 8,677 ms
  of wait (8,672 ms in the attempt), including the kill, restart, and reviewer time. Steps `triage` (0 ms),
  `lookup_order` (24 ms), `approval` (8,677 ms), `issue_refund` (166 ms), `reply` (0 ms) each ran as attempt 1.
- Events: `run.created → step.queued → step.succeeded → step.queued → step.succeeded → step.queued →
  approval.requested → approval.approved → step.queued → step.succeeded → step.queued → step.succeeded →
  run.succeeded`.
- `issue_refund` output: `{"amount":1499,"status":"issued","orderId":"ORD-1042","currency":"INR",
  "refundId":"RF-D0C8894D","replayed":false,"ledgerTotal":1361}`.
- Ledger check: `SELECT count(*) FROM demo_refunds WHERE idempotency_key = '3c8c7c65-…:issue_refund'` → **1**
  (`RF-D0C8894D`, 1499.00).

## Crash experiment B — hard kill mid-step, lease expiry, fencing, re-execution

Goal: prove that work in flight on a killed instance is detected via its expired lease, re-queued, and completed
by the restarted instance — without any in-process recovery code.

The `crash-probe` workflow is a Java `Workflow` bean in `weft-demo`: one slow declarative HTTP step (`slow_lookup`:
`GET {{ baseUrl }}/api/demo/crm/orders/ORD-1042?delayMs=9000`, timeout 20 s, `maxAttempts: 3`) followed by a
mock-LLM `summarise` step. `chaos.mjs check-probe` verifies it is registered (it no longer uploads a workflow).

1. `node loadtest/chaos.mjs start-probe` created run `e37a04e8-815b-4e60-95e6-3ae9db84bdaa` and waited until
   `slow_lookup` was `RUNNING`, attempt 1, owned by `worker-11f19c0f`.
2. The database row right after `docker kill weft-app` was
   `slow_lookup | RUNNING | attempt 1 | worker-11f19c0f | lease still valid = t`.
3. `docker start weft-app` started a fresh JVM: healthy at 17:05:08 UTC, log
   `Started WeftDemoApplication in 4.557 seconds`. At 17:05:12.015 the reaper logged
   `Recovered expired lease on run e37a04e8-… step slow_lookup attempt 1/3 (previous worker worker-11f19c0f)`.
4. `node loadtest/chaos.mjs await-probe` waited for the run to reach a terminal state and printed
   `PASS: recovered expired lease, re-ran the step, and completed the run`.

Result ([raw JSON](../loadtest/results/chaos-probe-output.json)):

- Run `SUCCEEDED`, elapsed 20,598 ms from creation (finished 17:05:21.272 UTC). `slow_lookup` ended `SUCCEEDED` at
  attempt 2; `summarise` succeeded at attempt 1.
- Attempt history for `slow_lookup`:

  | Attempt | Status | Duration | Error |
  |---:|---|---:|---|
  | 1 | `LEASE_EXPIRED` | 11,210 ms (started → detected) | Worker lease expired |
  | 2 | `SUCCEEDED` | 9,105 ms | — |

- Events: `run.created → step.queued → step.lease_expired (attempt 1, worker-11f19c0f) →
  step.retry_scheduled (reason: lease_expired, delayMs 0, nextAttempt 2) → step.succeeded (attempt 2) →
  step.queued (summarise) → step.succeeded → run.succeeded`.
- Prometheus after recovery:
  `weft_runs_finished_total{application="weft",status="SUCCEEDED",workflow="crash-probe"} 1.0` and
  `weft_steps_attempts_total{application="weft",outcome="lease_expired",type="http"} 1.0`.

Why the first attempt is 11.2 s: the process died just after claiming the step; the remaining ~10 s lease had to
expire before a reaper could recover it. The restarted JVM was healthy in ~4.6 s but had to wait for the lease
deadline, then recovered the step at 17:05:12.015. Attempt 2's ~9.1 s is the demo endpoint's `delayMs=9000`
simulation. The default 10 s lease / 2 s reaper were used; the integration tests use much shorter values.

The DB after the probe: `slow_lookup` has two attempt rows (attempt 1 `LEASE_EXPIRED`, attempt 2 `SUCCEEDED`), and
the worker that had claimed attempt 1 never wrote a success — if its process had somehow survived and returned
late, the fencing check in `StepLifecycleService.complete` (`step.status == RUNNING && lease_owner == workerId &&
step.attempt == claimedAttempt`) would have discarded the result and incremented
`weft_steps_stale_completions_total`. That counter is covered by the integration tests
(`EngineIT.expiredLeaseIsRequeuedAndStaleWorkerCannotCommitOrFailTheStep`); it did not need to fire in this live run
because the old process was dead.

## Crash experiment C — rewind a finished side-effecting step (idempotent tool replay)

Goal: prove that re-executing a step whose side effect already happened does not duplicate the side effect.
A process crash between "HTTP call succeeded" and "step result committed" is a narrow real window; this experiment
simulates landing in that window by rewinding the database with SQL.

Target: run `742fe975-7b56-4d72-8f47-1cd66829def7` from the baseline trials — INR 199, `ORD-2087`, `approval` skipped,
`lookup_order` had already succeeded, run `SUCCEEDED`. Before the rewind, the refund step's output was
`{"amount":199.0,"status":"issued","orderId":"ORD-2087","currency":"INR","refundId":"RF-002729E9","replayed":false,"ledgerTotal":4}`
and the ledger held exactly one row for key `742fe975-…:issue_refund` (`RF-002729E9`, 199.00).

Simulated crash window (single transaction):

```sql
BEGIN;
-- make the engine re-run issue_refund: drop the later step and this step's attempts/history
DELETE FROM step_runs WHERE run_id = '<id>' AND step_key = 'reply';
DELETE FROM step_attempts WHERE step_run_id =
       (SELECT id FROM step_runs WHERE run_id = '<id>' AND step_key = 'issue_refund');
UPDATE step_runs
   SET status = 'QUEUED', attempt = 0, output = NULL, error = NULL,
       finished_at = NULL, duration_ms = NULL, started_at = NULL,
       lease_owner = NULL, lease_expires_at = NULL, scheduled_at = now(), updated_at = now()
 WHERE run_id = '<id>' AND step_key = 'issue_refund';
UPDATE runs SET status = 'RUNNING', finished_at = NULL, current_step_index = 3, updated_at = now()
 WHERE id = '<id>';
COMMIT;
```

Only the step was re-queued; `StepContext.idempotencyKey()` is derived from immutable run data
(`<run.id>:issue_refund`, here `742fe975-…:issue_refund`), so the re-executed `RefundTools.issueRefund`
(`@AgentTool`) sent the same key to `POST /api/demo/refunds`.

Result (observed within seconds via `GET /api/runs/<id>` and SQL):

- Run `SUCCEEDED` again. `issue_refund`: `SUCCEEDED`, attempt 1, 83 ms, output
  `{"amount":199.0,"status":"issued","orderId":"ORD-2087","currency":"INR","refundId":"RF-002729E9","replayed":true,"ledgerTotal":1361}`.
  Same `refundId` as before; `replayed: true` tells the caller the ledger row already existed. (`ledgerTotal` is
  1361 now because the benchmark runs and Crash A's refund happened after the original run.)
- `reply` was re-run and re-created (mock LLM, 0 ms, deterministic).
- Ledger: `SELECT count(*) FROM demo_refunds WHERE idempotency_key = '742fe975-…:issue_refund'` → **1**.
- Event log tail: `… → step.succeeded → run.succeeded → step.succeeded (issue_refund, re-run) → step.queued (reply)
  → step.succeeded → run.succeeded`.
- Across the refund-triage runs at the end of the experiment session: 1,362 runs (1,360 benchmark runs, Crash A's
  refund-triage run, and one separate `crash-probe` run that issues no refund), 1,361 ledger rows for the 1,361
  refund-triage runs (1:1), and exactly one step output with `replayed: true` (the rewound one).

Honest limit: this is a **simulated** crash window (SQL rewind), not a live kill between the remote call and the
commit. The real guarantee comes from the tool's idempotency contract plus the engine's at-least-once step
semantics: any step may run more than once, so tools with side effects must be idempotent and the workflow must
supply a stable key. In the bundled workflow that key is `StepContext.idempotencyKey()` (`<runId>:issue_refund`,
equivalent to `{{ run.id }}:issue_refund` in a declarative HTTP header).

## Database footprint

After all benchmarks and crash experiments (1,362 runs, 15,505 events):

| Table | Size (incl. indexes/toast) | Notes |
|---|---|---|
| `runs` | 7,904 kB | one row per run, includes the snapshotted workflow definition and context JSONB |
| `run_events` | 4,616 kB | ~11–19 events per refund-triage run |
| `step_runs` | 3,720 kB | materialized steps including 1,300 `SKIPPED` approval rows |
| `step_attempts` | 1,416 kB | every attempt, including the 200 fault retries and lease expiry |
| `demo_refunds` | 552 kB | 1,361 refund ledger rows |
| `workflows` | 48 kB | two workflow definitions (`refund-triage`, `crash-probe`) |

Counts: 1,362 runs, all `SUCCEEDED`; 1,361 `demo_refunds` rows; 200 failed attempts from injected faults; 1
lease-expired attempt; 61 approved approval steps; 1 `step_runs` row in `SKIPPED` state for each of 1,300 skipped
approvals; 1 step output with `replayed: true`; `/api/stats` reports `stepRetries: 201` (200 error retries + 1
lease-expiry requeue) and `leaseRecoveries: 1`.

## What was measured — and what was not

Measured:

- API-observed end-to-end latency and throughput of the full five-step `refund-triage` workflow through its HTTP
  API, with PostgreSQL-backed execution, polling workers, leases, retries, approval parking, and idempotent Java
  `@AgentTool` calls (including AOP instrumentation).
- Retry scheduling under injected CRM 503s; approval waiting under a simulated reviewer; container kill/restart
  recovery of a parked run; lease-expiry recovery of an in-flight step; idempotent replay of a side-effecting tool
  step.
- Server-side accounting: runs, refunds, retries, and lease recoveries verified via `/api/stats`, the API, and SQL.

Not measured / caveats:

- **LLM latency.** The default provider is the in-process deterministic mock (~0 ms). Real LLM calls (hundreds of
  ms to seconds, with their own rate limits and failures) are not benchmarked. The demo's processed-token numbers
  are 4-chars-per-token estimates, and cost is a list-price estimate at `gpt-4o-mini` prices
  ($0.15 / $0.60 per million input/output tokens): e.g. `baseline-400` used 80,790 prompt + 37,200 completion
  estimated tokens ≈ $0.034; `baseline-200` used 40,390 + 18,600 ≈ $0.017.
- **Real tool latency / AOP cost attribution.** The demo tools call back into the same JVM over loopback HTTP with
  20 ms simulated latency each. The measured step durations include that HTTP round trip, the AOP aspect's timer/
  counter recording, and the real `RestClient` work; AOP overhead was not isolated in a separate A/B benchmark.
- **Multi-instance scaling.** Leases, `SKIP LOCKED`, and fencing are designed for N instances, and the integration
  tests exercise competing workers, but the throughput numbers here are one JVM plus one load generator plus one
  PostgreSQL on the same laptop. No horizontal-scaling numbers are claimed.
- **Production-grade storage.** PostgreSQL ran in Docker Desktop on the same host; shared CPU, disk, and loopback.
- **Long-running soak / memory / GC behavior.** Trials last seconds, not hours.
- **A real crash between a remote side effect and the DB commit.** Experiment C simulates that window with SQL.
- **Trial variance.** Roughly ±15–20% between identical trials (artifacts of the shared laptop and the demo's own
  queueing); only two trials per baseline size are reported.
