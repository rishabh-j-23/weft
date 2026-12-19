# Benchmarks & failure experiments

All numbers below were measured on a single developer laptop on 2026-12-19. Raw
outputs are checked in under [`loadtest/results/`](../loadtest/results). Read the
[method and caveats](#method-and-caveats) before quoting any figure.

## TL;DR

| Experiment | Runs | Succeeded | Throughput | E2E p50 / p95 / p99 (ms) | Submit p50 / p95 (ms) | Notes |
|---|---:|---:|---:|---|---|---|
| Baseline, 200 runs ([a](../loadtest/results/baseline-200.json), [b](../loadtest/results/baseline-200b.json)) | 200 | 100% | 29.7 – 36.9 runs/s | 924 / 1420 / 1606 · 817 / 970 / 1013 | 59 / 182 · 48 / 146 | cold-ish JVM vs. warm JVM |
| Baseline, 400 runs ([a](../loadtest/results/baseline-400.json), [b](../loadtest/results/baseline-400b.json)) | 400 | 100% | 43.2 – 46.0 runs/s | 656 / 901 / 1015 · 630 / 830 / 873 | 30 / 93 · 30 / 96 | steady state |
| Injected faults: every lookup fails twice ([json](../loadtest/results/faults-100.json)) | 100 | 100% | 14.5 runs/s | 1321 / 1660 / 1731 | 25 / 76 | 200 retries observed & counted, 100 refunds, 0 duplicates |
| Human approval on every run ([json](../loadtest/results/approval-60.json)) | 60 | 100% | 24.9 runs/s | 402 / 560 / 564 | 24 / 86 | 100 ms simulated reviewer delay; approval wait p50 126 ms |
| Crash A: hard kill while parked at approval | 1 | 100% | — | — | — | approval survived kill, run finished after restart |
| Crash B: hard kill mid-step, short lease | 1 | 100% | — | — | — | attempt #1 `LEASE_EXPIRED`, attempt #2 `SUCCEEDED` |
| Crash C: rewind a finished run's side-effecting step | 1 | 100% | — | — | — | tool call replayed (`replayed: true`), same refund ID, 1 ledger row |

**Headline:** ~43–46 completed five-step runs/sec (≈ 215–230 steps/sec) on a 6-core/12-thread laptop with a mock LLM and
PostgreSQL running in Docker Desktop, with 100% success across 1,384 baseline/fault/approval runs and a 1:1
correspondence between successful runs and rows in the idempotent refund ledger.

## Method and caveats

**Hardware / software**

- Windows 11 Home, AMD Ryzen 5 5600H (6 cores / 12 logical processors), 23.3 GB RAM.
- Java 21.0.13.1 (Temurin), Spring Boot 3.5.16, Node v24.13.0, PostgreSQL 16.15 in Docker Desktop (`weft-postgres`).
- App, load generator, and PostgreSQL all on the same host. They compete for the same CPU and loopback interface.

**App configuration during benchmarks** (all defaults from `application.yml`):

| Setting | Value |
|---|---|
| `WEFT_WORKER_CONCURRENCY` | 8 |
| `WEFT_WORKER_POLL_INTERVAL_MS` | 100 |
| `WEFT_WORKER_LEASE_DURATION_MS` | 10000 |
| `WEFT_WORKER_HEARTBEAT_INTERVAL_MS` | 2000 |
| `WEFT_WORKER_REAPER_INTERVAL_MS` | 2000 |
| Hikari pool (`DB_POOL_SIZE`) | 16 |
| `WEFT_LLM_PROVIDER` | `mock` (in-process, deterministic, ~0 ms; token counts are estimated at 4 chars/token) |
| Demo CRM / refund latency | `Thread.sleep(20)` ms each |

**Workflow under test:** the bundled `refund-triage` workflow. In the `auto` scenario (`ORD-2087`, INR 199, low-risk
message) the `approval` step is skipped, so each run executes 4 real steps: LLM triage (in-process mock, ~0 ms),
HTTP lookup (20 ms simulated CRM latency), HTTP refund (20 ms simulated latency + one Postgres insert), LLM reply
(in-process mock, ~0 ms). So roughly 40 ms per run is the demo's own simulated latency and the rest is engine,
queueing, and HTTP overhead.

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
- The DB was truncated (`runs, workflows, demo_refunds`) between the benchmark groups; the workflow seeder
  re-registers `refund-triage` when the app starts. A 24-run warm-up (`warmup.json`) was run and then discarded.
- Trial-to-trial variance is roughly ±15% (JIT compilation, GC, Docker Desktop VM scheduling). Two trials are
  reported for each baseline size for that reason; do not treat the best trial as the expected value.

## Baseline (no faults)

| Trial | Runs | Concurrency | Wall (s) | Throughput | Submit p50 / p95 / p99 | E2E p50 / p95 / p99 | lookup p50 / p95 | refund p50 / p95 |
|---|---:|---:|---:|---:|---|---|---|---|
| `baseline-200` | 200 | 32 | 6.75 | 29.65 runs/s | 59 / 182 / 217 ms | 924 / 1420 / 1606 ms | 31 / 37 ms | 40 / 56 ms |
| `baseline-200b` | 200 | 32 | 5.42 | 36.92 runs/s | 48 / 146 / 152 ms | 817 / 970 / 1013 ms | 30 / 37 ms | 37 / 64 ms |
| `baseline-400` | 400 | 32 | 9.25 | 43.23 runs/s | 30 / 93 / 125 ms | 656 / 901 / 1015 ms | 28 / 35 ms | 35 / 45 ms |
| `baseline-400b` | 400 | 32 | 8.70 | 45.96 runs/s | 30 / 96 / 151 ms | 630 / 830 / 873 ms | 29 / 35 ms | 35 / 43 ms |

Observations:

- All 1,200 runs in these four trials ended `SUCCEEDED`; `serverStatsDelta.runs` and `.refunds` matched the run
  count in every trial, and retries / lease recoveries were 0.
- The first trial of each pair is slower: `baseline-200` (29.7 runs/s) ran first after warm-up and `baseline-400`
  (43.2) ran before `baseline-400b` (46.0). That is why results are reported as a range.
- The `triage` and `reply` mock-LLM steps record 0 ms; the p50 of the whole run (~0.6–0.9 s) is therefore dominated
  by queueing behind the 8 worker permits plus the 100 ms poll tick for delayed work, not by the step bodies.
- **Exploration trials that are NOT in the headline numbers** (worse, kept for honesty): worker concurrency 16 →
  31.6 runs/s; concurrency 12 with a 32-connection pool → 26.9 runs/s; concurrency 64 → plateaus at ~36–46 runs/s.
  More in-process worker permits did not raise throughput because the box (app + Postgres + loadgen on one laptop)
  is the bottleneck; concurrency is a config knob, not a benchmark result.

## Fault injection: every run retries twice

Command: `node loadtest/loadtest.mjs --label faults-100 --runs 100 --concurrency 24 --faultRate 1`.

With `fault: "transient"` in the input, the demo CRM returns HTTP 503 for the first two lookups of each run.
`lookup_order` is configured with `maxAttempts: 4`, `initialDelayMs: 300`, `multiplier: 2.0`,
`maxDelayMs: 2000`, and the engine applies 0.8–1.2 jitter.

| Metric | Value |
|---|---|
| Runs / succeeded | 100 / 100 |
| Throughput | 14.47 runs/s (6.91 s wall) |
| Submit p50 / p95 | 24.5 / 76.4 ms |
| E2E p50 / p95 / p99 | 1320.7 / 1660.4 / 1731.3 ms |
| `step.retry_scheduled` events observed | 200 (2 per run) |
| Server-side retry delta (`/api/stats`) | 200 |
| Refunds issued | 100 (1:1 with runs) |
| Lease recoveries | 0 |
| Failures | 0 |

The retry backoff is visible in the end-to-end latency: two failures add roughly 240–360 ms + 480–720 ms of
scheduled backoff (first and second retry), i.e. ~0.7–1.1 s, which matches the ~0.7 s p50 increase over the baseline
and the drop in throughput (the closed-loop clients wait on the backoff). Timings from the first failing run:

```
attempt 1 failed after 32 ms  -> retry scheduled in 341 ms (300 ms * jitter 1.137)
attempt 2 failed after 32 ms  -> retry scheduled in 685 ms (600 ms * jitter 1.142)
attempt 3 succeeded after 23 ms
```

The important invariant is not the latency; it is that 200 failures produced exactly 200 retries, 100 runs, and
100 refunds — every step that failed transiently was retried by the durable engine, and the side-effecting refund
step was called once per run.

## Human approval on every run

Command: `node loadtest/loadtest.mjs --label approval-60 --runs 60 --concurrency 12 --scenario approval --reviewDelayMs 100`.

The `approval` scenario uses `ORD-1042` / INR 1499, so the `approval` step's `when` guard is true. The load
generator waits until the run is `WAITING_APPROVAL`, sleeps 100 ms (simulated reviewer), posts an approval, then
waits for completion.

| Metric | Value |
|---|---|
| Runs / succeeded | 60 / 60 |
| Throughput | 24.92 runs/s (2.41 s wall) |
| E2E p50 / p95 / p99 | 401.9 / 560.5 / 563.7 ms |
| Approval wait p50 / p95 (server-recorded, `approval.startedAt → decidedAt`) | 126.3 / 142.4 ms |
| `approval` step duration p50 / p95 (includes wait) | 162 / 197 ms |
| Refunds issued | 60 (1:1) |
| Approvals skipped | 0 |

A parked run holds no worker permit and no lease: while it waits for a human, the worker that parked it has already
released its slot. Waiting for days costs nothing (see Crash A for the kill-and-restart proof).

## Crash experiment A — hard kill while parked at human approval

Goal: prove that a waiting human-in-the-loop run lives in PostgreSQL, not in a JVM.

1. `node loadtest/chaos.mjs start-waiting` created run `b100019f-0b56-4ef3-83c5-e4c7992c5d54` (`refund-triage`,
   INR 1499, `ORD-1042`), approval step `c1243f87-39ce-42cd-91f0-97efc4ecff6f`, status `WAITING_APPROVAL`.
2. The app process was hard-killed (`Stop-Process -Force`, no graceful shutdown, no drain) while the run was parked.
3. The app was restarted with `WEFT_WORKER_LEASE_DURATION_MS=8000`, `HEARTBEAT=1500`, `REAPER=500`,
   `CONCURRENCY=8`, `POLL=100`. It was healthy ~5 s after launch (log: `Started WeftApplication in 4.127 seconds`).
4. `node loadtest/chaos.mjs resume-approval` fetched the run: status was still `WAITING_APPROVAL` with the intact
   prompt, then approved it as `chaos-operator`.

Result:

- Run `SUCCEEDED`, total elapsed 17,537 ms; approval step recorded 17,133 ms of wait (kill + restart + reviewer
  included); steps `triage`, `lookup_order`, `approval` ran once each; `issue_refund` and `reply` ran after approval.
- Events: `run.created → step.queued → step.succeeded → step.queued → step.succeeded → step.queued →
  approval.requested → approval.approved → step.queued → step.succeeded → step.queued → step.succeeded →
  run.succeeded`.
- `issue_refund` output: `{"refundId":"RF-3C6B10BD","status":"issued","amount":1499.0,"replayed":false,...}`.
- Ledger check: `SELECT count(*) FROM demo_refunds WHERE idempotency_key = 'b100019f-…:issue_refund'` → **1**.

## Crash experiment B — hard kill mid-step, lease expiry, fencing, re-execution

Goal: prove that work in flight on a killed instance is detected via its expired lease, re-queued, and completed
by the restarted instance — without any in-process recovery code.

The `crash-probe` workflow registered by `chaos.mjs register-probe` has one slow HTTP step (`slow_lookup`:
`GET {{ baseUrl }}/api/demo/crm/orders/ORD-1042?delayMs=9000`, timeout 20 s, `maxAttempts: 3`) followed by a
mock-LLM `summarise` step.

1. `node loadtest/chaos.mjs start-probe` created run `3455876a-6bea-4d5f-909d-9468133e0376` and waited until
   `slow_lookup` was `RUNNING`, attempt 1, owned by `worker-3f005b84` with a valid lease.
2. The app was hard-killed at `2026-12-19T19:58:48.718+05:30` while the 9 s HTTP call was in flight. Database
   state after the kill: `slow_lookup | RUNNING | attempt 1 | worker-3f005b84 | lease still valid = t`.
3. The app was restarted with a deliberately short lease for the experiment:
   `WEFT_WORKER_LEASE_DURATION_MS=8000`, `WEFT_WORKER_HEARTBEAT_INTERVAL_MS=1500`,
   `WEFT_WORKER_REAPER_INTERVAL_MS=500` (default lease is 10 s and reaper 2 s; the test suite uses even shorter
   values). Healthy after 5.2 s.
4. `node loadtest/chaos.mjs await-probe` waited for the run to reach a terminal state (finished 14.5 s after the
   restart command started).

Result ([raw JSON](../loadtest/results/chaos-probe-output.json)):

- Run `SUCCEEDED`, elapsed 28,256 ms from creation. `slow_lookup` ended `SUCCEEDED` at attempt 2 after 9,127 ms.
- Attempt history for `slow_lookup`:

  | Attempt | Status | Duration | Error |
  |---:|---|---:|---|
  | 1 | `LEASE_EXPIRED` | 18,892 ms (started → detected) | Worker lease expired |
  | 2 | `SUCCEEDED` | 9,168 ms | — |

- Events: `run.created → step.queued → step.lease_expired (attempt 1, worker-3f005b84) →
  step.retry_scheduled (reason: lease_expired, delayMs 0, nextAttempt 2) → step.succeeded (attempt 2) →
  step.queued (summarise) → step.succeeded → run.succeeded`.
- App log on restart: `WARN … Recovered expired lease on run 3455876a-… step slow_lookup attempt 1/3 (previous
  worker worker-3f005b84)`.
- Prometheus after recovery:
  `weft_runs_finished_total{application="weft",status="SUCCEEDED",workflow="crash-probe"} 1.0` and
  `weft_steps_attempts_total{application="weft",outcome="lease_expired",type="http"} 1.0`.

Why the first attempt is 18,892 ms: the process died ~0.1 s into the step; the remaining ~8 s of the old lease had
to expire before the reaper could recover it, plus ~5 s for the JVM to restart and ~5 s while the restarted worker
heartbeated the new attempt. Attempt 2's ~9.1 s is the demo endpoint's `delayMs=9000` simulation.

The DB after the probe: `slow_lookup` has two attempt rows (attempt 1 `LEASE_EXPIRED`, attempt 2 `SUCCEEDED`), and
the worker that had claimed attempt 1 never wrote a success — if its process had somehow survived and returned
late, the fencing check in `StepLifecycleService.complete` (`step.status == RUNNING && lease_owner == workerId &&
step.attempt == claimedAttempt`) would have discarded the result and incremented
`weft_steps_stale_completions_total`. That counter is covered by the integration tests
(`EngineIT.expiredLeaseIsRequeuedAndStaleWorkerCannotCommitOrFailTheStep`); it did not need to fire in this live run because the old process was
dead.

## Crash experiment C — rewind a finished side-effecting step (idempotent tool replay)

Goal: prove that re-executing a step whose side effect already happened does not duplicate the side effect.
A process crash between "HTTP call succeeded" and "step result committed" is a narrow real window; this experiment
simulates landing in that window by rewinding the database with SQL.

Target: run `48481889-8ade-4318-9f94-ccd8483a3c88` from the load trials — INR 199, `ORD-2087`, `approval` skipped,
`lookup_order` had already recovered from two injected 503s, run `SUCCEEDED`. Before the rewind, the refund step's
output was `{"refundId":"RF-FABFFD75","replayed":false,...}` and the ledger held exactly one row for key
`48481889-…:issue_refund`.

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

Only the step was re-queued; the `Idempotency-Key` (`<run.id>:issue_refund`) is derived from immutable run data,
so the re-executed HTTP call sent the same key to `POST /api/demo/refunds`.

Result (observed ~2 s later via `GET /api/runs/<id>` and SQL):

- Run `SUCCEEDED` again. `issue_refund`: `SUCCEEDED`, attempt 1, 46 ms, output
  `{"amount":199.0,"status":"issued","orderId":"ORD-2087","currency":"INR","refundId":"RF-FABFFD75","replayed":true,"ledgerTotal":1385}`.
  Same `refundId` as before; `replayed: true` tells the caller the ledger row already existed.
- `reply` was re-run and re-created (mock LLM, 0 ms, deterministic).
- Ledger: `SELECT count(*) FROM demo_refunds WHERE idempotency_key = '48481889-…:issue_refund'` → **1**.
- Event log tail: `… → step.succeeded → run.succeeded → step.succeeded (issue_refund, re-run) → step.queued (reply)
  → step.succeeded → run.succeeded`.
- Across the refund-triage runs at the end of the experiment session: 1,385 runs, 1,385 ledger rows (1:1,
  plus one separate `crash-probe` run that issues no refund), and exactly one step output with `replayed: true`
  (the rewound one).

Honest limit: this is a **simulated** crash window (SQL rewind), not a live kill between the remote call and the
commit. The real guarantee comes from the tool's idempotency contract plus the engine's at-least-once step
semantics: any step may run more than once, so tools with side effects must be idempotent and the workflow must
supply a stable key. In the bundled workflow that key is `{{ run.id }}:issue_refund`.

## Database footprint

After all benchmarks and experiments (1,386 runs, ~15.8k events):

| Table | Size (incl. indexes/toast) | Notes |
|---|---|---|
| `runs` | 6,224 kB | one row per run, includes the snapshotted workflow definition and context JSONB |
| `run_events` | 4,728 kB | ~11–19 events per refund-triage run |

Counts: 1,386 runs, all `SUCCEEDED`; 1,385 `demo_refunds` rows; 200 failed attempts from injected faults; 1
lease-expired attempt; 61 approved approval steps; 1 `step_runs` row in `SKIPPED` state for each of 1,324
skipped approvals.

## What was measured — and what was not

Measured:

- API-observed end-to-end latency and throughput of the full five-step `refund-triage` workflow through its HTTP
  API, with PostgreSQL-backed execution, polling workers, leases, retries, approval parking, and idempotent tool
  calls.
- Retry scheduling under injected HTTP 503s; approval waiting under a simulated reviewer; kill/restart recovery
  of a parked run; lease-expiry recovery of an in-flight step; idempotent replay of a side-effecting step.
- Server-side accounting: runs, refunds, retries, and lease recoveries verified via `/api/stats`, the API, and SQL.

Not measured / caveats:

- **LLM latency.** The default provider is the in-process deterministic mock (~0 ms). Real LLM calls (hundreds of
  ms to seconds, with their own rate limits and failures) are not benchmarked. The demo's processed-token numbers
  are 4-chars-per-token estimates, and cost is a list-price estimate at `gpt-4o-mini` prices
  ($0.15 / $0.60 per million input/output tokens): e.g. 200 runs used 40,390 prompt + 18,600 completion estimated
  tokens ≈ $0.017.
- **Multi-instance scaling.** Leases, `SKIP LOCKED`, and fencing are designed for N instances, and the integration
  tests exercise competing workers, but the throughput numbers here are one JVM plus one load generator plus one
  PostgreSQL on the same laptop. No horizontal-scaling numbers are claimed.
- **Production-grade storage.** PostgreSQL ran in Docker Desktop on the same host; shared CPU, disk, and loopback.
- **Long-running soak / memory / GC behavior.** Trials last seconds, not hours.
- **A real crash between a remote side effect and the DB commit.** Experiment C simulates that window with SQL.
- **Trial variance.** ±15% between identical trials; only two trials per baseline size are reported.
