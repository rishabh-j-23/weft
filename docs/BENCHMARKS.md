# Benchmarks & failure experiments

All numbers below were measured on a single developer laptop on 2026-12-19/20 (IST). The benchmark groups and the
three crash experiments were **re-measured after adding approval authorization (roles, quorum, separation of
duties) and the Spring Security starter** — they use the Dockerized demo built by the root `Dockerfile` from the
four-module reactor (`weft-core`, `weft-spring-boot-starter`, `weft-spring-security-starter`, `weft-demo`). Raw
outputs are checked in under [`loadtest/results/`](../loadtest/results). Read the
[method and caveats](#method-and-caveats) before quoting any figure.

## TL;DR

| Experiment | Runs | Succeeded | Throughput | E2E p50 / p95 / p99 (ms) | Submit p50 / p95 (ms) | Notes |
|---|---:|---:|---:|---|---|---|
| Baseline, 200 runs ([a](../loadtest/results/baseline-200.json), [b](../loadtest/results/baseline-200b.json)) | 200 | 100% | 39.3 – 53.1 runs/s | 653 / 1018 / 1169 · 498 / 740 / 775 | 80 / 340 · 59 / 131 | first trials, warming |
| Baseline, 400 runs ([a](../loadtest/results/baseline-400.json), [b](../loadtest/results/baseline-400b.json)) | 400 | 100% | 48.5 – 60.3 runs/s | 583 / 824 / 894 · 447 / 644 / 730 | 66 / 129 · 48 / 97 | steady state; HTTP Basic on every request |
| Injected faults: every lookup fails twice ([json](../loadtest/results/faults-100.json)) | 100 | 100% | 16.0 runs/s | 1254 / 1518 / 1592 | 35 / 83 | 200 retries observed & counted, 100 refunds, 0 duplicates |
| Human approval on every run ([json](../loadtest/results/approval-60.json)) | 60 | 100% | 24.0 runs/s | 492 / 557 / 578 | 28 / 48 | two distinct approvers (REVIEWER + FINANCE), 100 ms before first vote; approval wait p50 146 ms |
| Crash A: hard kill while parked at approval | 1 | 100% | — | — | — | parked run survived kill, two approvals after restart, finished |
| Crash B: hard kill mid-step | 1 | 100% | — | — | — | attempt #1 `LEASE_EXPIRED`, attempt #2 `SUCCEEDED` |
| Crash C: rewind a finished run's side-effecting step | 1 | 100% | — | — | — | `@AgentTool` refund replayed (`replayed: true`), same refund ID, 1 ledger row |

**Headline:** ~48–60 completed `refund-triage` runs/sec (≈ 194–241 executed step attempts/sec, or ≈ 242–302 of the
five defined steps/sec including skipped approvals) on a 6-core/12-thread laptop with a mock LLM, PostgreSQL in
Docker Desktop, and Spring Security on every request, with 100% success across 1,360 baseline/fault/approval runs
and a 1:1 correspondence between successful refund-triage runs and rows in the idempotent refund ledger.

## Method and caveats

**Hardware / software**

- Windows 11 Home, AMD Ryzen 5 5600H (6 cores / 12 logical processors), 23.3 GB RAM.
- Java 21.0.13.1 (Temurin), Spring Boot 3.5.16, Node v24.13.0, PostgreSQL 16.15 in Docker Desktop (`weft-postgres`).
- Demo app (`weft-demo`) running as Docker container `weft-app`, built by the multi-module `Dockerfile`
  (`mvn -DskipTests -pl weft-demo -am package`) and started with `docker compose --profile full up -d --build`.
- App, load generator, and PostgreSQL all on the same host. They compete for the same CPU and loopback interface.

**App configuration during benchmarks** (the `app` service in `docker-compose.yml`; defaults from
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
| HTTP security | `weft-spring-security-starter`, `weft.security.mode=basic`, stateless HTTP Basic on `/api/**`; demo in-memory users (`requester`, `reviewer`, `finance`, `admin`), BCrypt cost 4 |

**Workflow under test:** `refund-triage`, declared as a Java `Workflow` bean in `weft-demo` (now workflow version
3). In the `auto` scenario (`ORD-2087`, INR 199, low-risk message) the `approval` step is skipped, so each run
executes 4 real steps: LLM triage (in-process mock, ~0 ms), `lookup_order` (`@AgentTool` method calling the demo
CRM over `RestClient`, 20 ms simulated CRM latency), `issue_refund` (`@AgentTool` method calling the demo refunds
endpoint with `Idempotency-Key: <runId>:issue_refund`, 20 ms simulated latency + one Postgres insert), and LLM
reply (in-process mock, ~0 ms). Roughly 40 ms per run is the demo's own simulated latency; the rest is engine,
queueing, local HTTP round trips, AOP instrumentation, and authentication on each API request.

**Load generator:** [`loadtest/loadtest.mjs`](../loadtest/loadtest.mjs), a zero-dependency Node script. It is
closed-loop: `concurrency` workers repeatedly submit `POST /api/runs` with a fresh `Idempotency-Key`, then poll
`GET /api/runs/{id}` with adaptive intervals (15 ms, ×1.25 each poll, capped at 150 ms) until the run is terminal.
Every request carries HTTP Basic credentials (`requester` for submits/reads; `reviewer` and `finance` for the two
approval votes).

- The polling traffic is real load on the same app and competes with the worker. A push-based results channel
  would report lower end-to-end latency; the numbers here are **API-observed** latency including poll granularity.
- `endToEndLatencyMs` is measured from just before `POST /api/runs` until the first poll that observes a terminal
  status. It includes submit latency and up to ~150 ms of polling lag at the tail. Treat the p50–p99 spread as
  including that observation error.
- `submitLatencyMs` is the time for `POST /api/runs` to return, including HTTP Basic authentication.
- `stepDurationMs` comes from each step's recorded `durationMs` in `GET /api/runs/{id}` (millisecond resolution).
- The script snapshots `/api/stats` before and after and records the delta (`serverStatsDelta`), and counts
  `step.retry_scheduled` / `step.lease_expired` events in the runs it observed.
- Before the benchmark groups, `runs, demo_refunds` were truncated
  (`TRUNCATE runs, demo_refunds RESTART IDENTITY CASCADE`); workflow rows were kept (`refund-triage` had been
  republished as version 3 by the starter's `WorkflowRegistrar` because its approval policy changed). The app
  container had served smoke and UI-verification runs before the truncation, so the JVM was warm; no separate
  warm-up result file is kept.
- Trial-to-trial variance is roughly ±20–25% in this session (the two 200-run trials differ by ~26% in throughput,
  the two 400-run trials by ~20%; JIT compilation, GC, Docker Desktop VM scheduling, background load and BCrypt
  work all contribute). Two trials are reported for each baseline size for that reason; do not treat the best trial
  as the expected value.
- **Security cost:** the first secured benchmark run (default BCrypt cost 10 for the demo users) collapsed
  throughput to **9.0–11.2 runs/s** (submit p50 327–375 ms, E2E p50 2.5–3.2 s, tool step p50 253–377 ms): stateless
  HTTP Basic verifies the password on *every* API call, and the load generator polls heavily. The demo password
  encoder was changed to BCrypt cost 4 for these public local-demo accounts and the groups were re-run; the numbers
  above are from that re-run. This is a property of HTTP Basic with password hashing, not of the workflow engine —
  a JWT/OIDC resource server (supported by `weft.security.mode=jwt`) avoids the per-request password check. The
  earlier unsecured build measured 75–81 runs/s; the difference is not a controlled A/B and should not be read as
  an exact cost of security.

## Baseline (no faults)

| Trial | Runs | Concurrency | Wall (s) | Throughput | Submit p50 / p95 / p99 | E2E p50 / p95 / p99 | lookup p50 / p95 | refund p50 / p95 |
|---|---:|---:|---:|---:|---|---|---|---|
| `baseline-200` | 200 | 32 | 5.08 | 39.34 runs/s | 79.8 / 339.6 / 412.5 ms | 653 / 1018 / 1169 ms | 50 / 78 ms | 68 / 108 ms |
| `baseline-200b` | 200 | 32 | 3.76 | 53.13 runs/s | 59.4 / 130.6 / 155.6 ms | 498 / 740 / 775 ms | 40 / 64 ms | 56 / 82 ms |
| `baseline-400` | 400 | 32 | 8.24 | 48.52 runs/s | 66.3 / 129.2 / 154.3 ms | 583 / 824 / 894 ms | 35 / 53 ms | 58 / 101 ms |
| `baseline-400b` | 400 | 32 | 6.64 | 60.27 runs/s | 47.8 / 96.8 / 141.6 ms | 447 / 644 / 730 ms | 30 / 42 ms | 49 / 75 ms |

Observations:

- All 1,200 runs in these four trials ended `SUCCEEDED`; `serverStatsDelta.runs` and `.refunds` matched the run
  count in every trial (200/200, 200/200, 400/400, 400/400), and retries / lease recoveries were 0.
- The first trial after the reset was the slowest (`baseline-200` 39.3 runs/s), the second 200-run trial reached
  53.1, and the 400-run trials measured 48.5 and 60.3. Submit p95 and E2E p95 also dropped as the JVM, BCrypt
  caches and connection pools warmed. Results are reported as a range.
- `triage` and `reply` mock-LLM steps recorded 0 ms (occasionally 1–4 ms at p99); `lookup_order` and `issue_refund`
  are `tool` steps whose server-reported p50s include the 20 ms simulated latency plus a loopback `RestClient`
  call. Their p50s fell from 50/68 ms in the first 200-run trial to 30/49 ms in the last 400-run trial as queueing
  eased.
- Compared with the pre-security build in this repository (75–81 runs/s, E2E p50 349–369 ms, submit p50
  36–37 ms), the secured build is slower: every load-generator request now passes through the Spring Security
  filter chain and verifies HTTP Basic credentials (even low-cost BCrypt), and the load generator's polling
  frequency means several authenticated requests per run. The 400-run E2E p50 (~0.45–0.58 s) is still dominated by
  queueing behind the 16 worker permits plus the 100 ms poll tick, with auth overhead on top.

## Fault injection: every run retries twice

Command: `node loadtest/loadtest.mjs --label faults-100 --runs 100 --concurrency 24 --faultRate 1` (credentials
default to the demo accounts; see the script header for `--user`, `--password`, `--approver1`, `--approver2`).

With `fault: "transient"` in the input, the demo CRM returns HTTP 503 for the first two lookups of each run (keyed
by `X-Run-Id` + order). `lookup_order` is a Java tool (`CrmTools.lookupOrder`) that wraps the 503 as a retryable
`ToolException`; the step is configured with `maxAttempts: 4`, `initialDelayMs: 300`, `multiplier: 2.0`,
`maxDelayMs: 2000`, and the engine applies 0.8–1.2 jitter.

| Metric | Value |
|---|---|
| Runs / succeeded | 100 / 100 |
| Throughput | 15.97 runs/s (6.26 s wall) |
| Submit p50 / p95 | 34.8 / 83.1 ms |
| E2E p50 / p95 / p99 | 1254.3 / 1517.7 / 1592.1 ms |
| `step.retry_scheduled` events observed | 200 (2 per run) |
| Server-side retry delta (`/api/stats`) | 200 |
| Refunds issued | 100 (1:1 with runs) |
| Lease recoveries | 0 |
| Failures | 0 |

The retry backoff is visible in the end-to-end latency: two failures add roughly 240–360 ms + 480–720 ms of
scheduled backoff (first and second retry), i.e. ~0.7–1.1 s, which matches the ~0.7–0.8 s p50 increase over the
400-run baseline and the drop in throughput (closed-loop clients wait on the backoff). Timings from one failing
run (`c64621ce-3d69-499c-80ff-3163b134b3eb`):

```
attempt 1 failed after 25 ms  -> retry scheduled in 295 ms (300 ms * jitter ~0.98)
  error: HTTP 503 from CRM lookup ORD-2087: {"error":{"code":"UPSTREAM_TIMEOUT",
         "message":"Simulated CRM timeout (call 1 of 2 before recovery)"},...}
attempt 2 failed after 26 ms  -> retry scheduled in 543 ms (600 ms * jitter ~0.90)
attempt 3 succeeded after 28 ms
```

The important invariant is not the latency; it is that 200 failures produced exactly 200 retries, 100 runs, and
100 refunds — every step that failed transiently was retried by the durable engine, and the side-effecting
`issue_refund` tool was called exactly once per run.

## Human approval on every run

Command: `node loadtest/loadtest.mjs --label approval-60 --runs 60 --concurrency 12 --scenario approval --reviewDelayMs 100`.

The `approval` scenario uses `ORD-1042` / INR 1499, so the `approval` step's `when` guard is true. The workflow's
approval policy requires **two distinct eligible approvers** (roles REVIEWER or FINANCE), and separation of duties
blocks the requester (`requester` lacks those roles and is refused with `403 ROLE_REQUIRED`). The load generator
waits until the run is `WAITING_APPROVAL`, sleeps 100 ms (simulated reviewer), posts an approval as `reviewer`,
then immediately posts the second approval as `finance`, and waits for completion. `approvalWaitMs` measures from
first seeing `WAITING_APPROVAL` to after the second POST **returns**; the server-recorded `weft_approval_wait_seconds`
is from parking to the finalizing decision.

| Metric | Value |
|---|---|
| Runs / succeeded | 60 / 60 |
| Throughput | 24.02 runs/s (2.50 s wall) |
| Submit p50 / p95 | 27.7 / 48.4 ms |
| E2E p50 / p95 / p99 | 491.9 / 556.7 / 578.4 ms |
| Approval wait p50 / p95 (load generator, includes 100 ms sleep before the first vote) | 146.4 / 182.6 ms |
| `approval` step duration p50 / p95 (park → second approval; two HTTP votes) | 188 / 216 ms |
| Refunds issued | 60 (1:1) |
| Approvals skipped | 0 |
| Approval decisions in `approval_decisions` | 120 (2 per run) |

A parked run holds no worker permit and no lease: while it waits for a human, the worker that parked it has already
released its slot. The approval step stays `WAITING_APPROVAL` with attempt `WAITING` after the first approval
(`approval.vote_recorded` event) and is finalized only by the second distinct approval (`approval.approved`).
Waiting for days costs nothing (see Crash A).

## Crash experiment A — hard kill while parked at human approval

Goal: prove that a waiting human-in-the-loop run lives in PostgreSQL, not in a JVM, including its approval policy
and zero votes so far.

1. `node loadtest/chaos.mjs start-waiting` created run `7c5f413e-6179-48bc-8f24-9990046a4a7b` (`refund-triage`
   v3, INR 1499, `ORD-1042`, created by `requester`), approval step
   `d4c703be-861c-44d7-b008-de2b67c409a2`, status `WAITING_APPROVAL`; 284 ms after creation it was parked with the
   prompt intact and zero decisions.
2. The app container was hard-killed (`docker kill weft-app`, no graceful shutdown, no in-flight drain) while the
   run was parked.
3. `docker start weft-app` started a fresh JVM: log `Started WeftDemoApplication in 5.417 seconds` and
   `Workflow 'refund-triage' ready: version=3, steps=5`, `Workflow 'crash-probe' ready: version=2, steps=2`.
4. `GET /api/runs/7c5f413e-…` (authenticated) after restart showed the run still `WAITING_APPROVAL`, the approval
   step still `WAITING_APPROVAL`, and zero recorded decisions. `node loadtest/chaos.mjs resume-approval` then
   approved it as `reviewer`, followed by `finance`.

Result:

- Run `SUCCEEDED`, total elapsed 10,331 ms (finished 2026-12-19T18:34:43.924Z); the approval step recorded
  9,989 ms of wait and was finalized by `finance`; decisions `reviewer:approve`, `finance:approve`.
- Steps: `triage` (LLM, 0 ms), `lookup_order` (tool, 23 ms), `approval` (approval, 9,989 ms), `issue_refund`
  (tool, 145 ms), `reply` (LLM, 0 ms) — each attempt 1. Output of the approval step:
  `{"approved":true,"approvers":["reviewer","finance"],"decidedBy":"finance","requiredApprovals":2,
  "comment":"Second approval by finance after the restart","decidedAt":"2026-12-19T18:34:43.707513521Z"}`.
- Events: `run.created → step.queued → step.succeeded → step.queued → step.succeeded → step.queued →
  approval.requested → approval.vote_recorded → approval.approved → step.queued → step.succeeded → step.queued
  → step.succeeded → run.succeeded`.
- `issue_refund` output: `{"amount":1499,"status":"issued","orderId":"ORD-1042","currency":"INR",
  "refundId":"RF-5217C144","replayed":false,"ledgerTotal":1361}`.
- Ledger check: `SELECT count(*) FROM demo_refunds WHERE idempotency_key = '7c5f413e-…:issue_refund'` → **1**
  (`RF-5217C144`, 1499.00).

## Crash experiment B — hard kill mid-step, lease expiry, fencing, re-execution

Goal: prove that work in flight on a killed instance is detected via its expired lease, re-queued, and completed
by the restarted instance — without any in-process recovery code. (Two-instance takeover is covered by
`MultiInstanceIT` in `weft-demo`, which runs two full app contexts against one PostgreSQL.)

The `crash-probe` workflow is a Java `Workflow` bean in `weft-demo`: one slow declarative HTTP step (`slow_lookup`:
`GET {{ baseUrl }}/api/demo/crm/orders/ORD-1042?delayMs=9000`, timeout 20 s, `maxAttempts: 3`) followed by a
mock-LLM `summarise` step. `chaos.mjs check-probe` verifies it is registered (it does not upload a workflow).

1. `node loadtest/chaos.mjs start-probe` created run `b584cd95-f7dd-411c-8e34-46345d20dd4a` and waited until
   `slow_lookup` was `RUNNING`, attempt 1, owned by `worker-00cc53f2`.
2. The database row right after `docker kill weft-app` was
   `slow_lookup | RUNNING | attempt 1 | worker-00cc53f2 | lease still valid = t`.
3. `docker start weft-app` started a fresh JVM: log `Started WeftDemoApplication in 5.375 seconds` at
   18:35:04.402Z. At 18:35:06.419Z the reaper logged
   `Recovered expired lease on run b584cd95-… step slow_lookup attempt 1/3 (previous worker worker-00cc53f2)`.
4. `node loadtest/chaos.mjs await-probe` waited for the run to reach a terminal state and printed
   `PASS: recovered expired lease, re-ran the step, and completed the run`.

Result ([raw JSON](../loadtest/results/chaos-probe-output.json)):

- Run `SUCCEEDED`, elapsed 19,310 ms from creation (finished 2026-12-19T18:35:15.605Z), created and polled as
  `requester`. `slow_lookup` ended `SUCCEEDED` at attempt 2; `summarise` succeeded at attempt 1.
- Attempt history for `slow_lookup`:

  | Attempt | Status | Duration | Error |
  |---:|---|---:|---|
  | 1 | `LEASE_EXPIRED` | 10,003 ms (started → detected) | Worker lease expired |
  | 2 | `SUCCEEDED` | 9,083 ms | — |

- Events: `run.created → step.queued → step.lease_expired (attempt 1, worker-00cc53f2) →
  step.retry_scheduled (reason: lease_expired, delayMs 0, nextAttempt 2) → step.succeeded (attempt 2) →
  step.queued (summarise) → step.succeeded → run.succeeded`.
- Prometheus after recovery:
  `weft_runs_finished_total{application="weft",status="SUCCEEDED",workflow="crash-probe"} 1.0` and
  `weft_steps_attempts_total{application="weft",outcome="lease_expired",type="http"} 1.0` (scraped with the admin
  basic-auth credentials configured in `ops/prometheus.yml`).

Why the first attempt is ~10 s: the process died just after claiming the step; the remaining lease had to expire
before a reaper could recover it (the default 10 s lease and 2 s reaper were used). The restarted JVM was healthy
in ~5.4 s and recovered the step at 18:35:06.419Z; attempt 2's ~9.1 s is the demo endpoint's `delayMs=9000`
simulation.

The DB after the probe: `slow_lookup` has two attempt rows (attempt 1 `LEASE_EXPIRED`, attempt 2 `SUCCEEDED`), and
the worker that had claimed attempt 1 never wrote a success — if its process had somehow survived and returned
late, the fencing check in `StepLifecycleService.complete` (`step.status == RUNNING && lease_owner == workerId &&
step.attempt == claimedAttempt`) would have discarded the result and incremented
`weft_steps_stale_completions_total`. That counter is covered by the integration tests
(`EngineIT.expiredLeaseIsRequeuedAndStaleWorkerCannotCommitOrFailTheStep` and the real two-instance
`MultiInstanceIT`); it did not need to fire in this live run because the old process was dead.

## Crash experiment C — rewind a finished side-effecting step (idempotent tool replay)

Goal: prove that re-executing a step whose side effect already happened does not duplicate the side effect.
A process crash between "HTTP call succeeded" and "step result committed" is a narrow real window; this experiment
simulates landing in that window by rewinding the database with SQL.

Target: run `df294473-a2fd-44e3-a45a-a60ff8fd8978` from the baseline trials — INR 199, `ORD-2087`, `approval` skipped,
`lookup_order` had already succeeded, run `SUCCEEDED`. Before the rewind, the refund step's output was
`{"amount":199.0,"status":"issued","orderId":"ORD-2087","currency":"INR","refundId":"RF-F5EAA232","replayed":false,"ledgerTotal":4}`
and the ledger held exactly one row for key `df294473-…:issue_refund` (`RF-F5EAA232`, 199.00).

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
(`<run.id>:issue_refund`, here `df294473-…:issue_refund`), so the re-executed `RefundTools.issueRefund`
(`@AgentTool`) sent the same key to `POST /api/demo/refunds`.

Result (observed within seconds via authenticated `GET /api/runs/<id>` and SQL):

- Run `SUCCEEDED` again. `issue_refund`: `SUCCEEDED`, attempt 1, 95 ms, output
  `{"amount":199.0,"status":"issued","orderId":"ORD-2087","currency":"INR","refundId":"RF-F5EAA232","replayed":true,"ledgerTotal":1361}`.
  Same `refundId` as before; `replayed: true` tells the caller the ledger row already existed. (`ledgerTotal` is
  1361 now because the benchmark runs and Crash A's refund happened after the original run.)
- `reply` was re-run and re-created (mock LLM, 0 ms, deterministic).
- Ledger: `SELECT count(*) FROM demo_refunds WHERE idempotency_key = 'df294473-…:issue_refund'` → **1**.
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

After all benchmarks and crash experiments (1,362 runs, 15,566 events, workflow definitions at v3/v2):

| Table | Size (incl. indexes/toast) | Notes |
|---|---|---|
| `runs` | 5,896 kB | one row per run, includes the snapshotted workflow definition, `created_by`, and context JSONB |
| `step_runs` | 3,592 kB | materialized steps including 1,300 `SKIPPED` approval rows |
| `run_events` | 4,640 kB | ~11–19 events per refund-triage run |
| `step_attempts` | 1,416 kB | every attempt, including the 200 fault retries and the lease expiry |
| `approval_decisions` | 120 kB | 122 vote rows (2 per approval-required run across `approval-60` and Crash A) |
| `demo_refunds` | 488 kB | 1,361 refund ledger rows |
| `workflows` | 48 kB | two workflow definitions (`refund-triage` v3, `crash-probe` v2) |

Counts: 1,362 runs, all `SUCCEEDED`; 1,361 `demo_refunds` rows; 200 failed attempts from injected faults; 1
lease-expired attempt; 122 approval decisions; 1 `step_runs` row in `SKIPPED` state for each of 1,300 skipped
approvals; 1 step output with `replayed: true`; `/api/stats` reports `stepRetries: 201` (200 error retries + 1
lease-expiry requeue) and `leaseRecoveries: 1`.

## What was measured — and what was not

Measured:

- API-observed end-to-end latency and throughput of the full five-step `refund-triage` workflow through its HTTP
  API, with PostgreSQL-backed execution, polling workers, leases, retries, approval parking, idempotent Java
  `@AgentTool` calls (including AOP instrumentation), and Spring Security HTTP Basic authentication with
  two-approver quorum and separation of duties.
- Retry scheduling under injected CRM 503s; role-gated, two-approver human approval under a simulated reviewer;
  container kill/restart recovery of a parked run (including its two votes after restart); lease-expiry recovery
  of an in-flight step; idempotent replay of a side-effecting tool step.
- Two-instance behaviour in the separate `MultiInstanceIT`: two full app contexts sharing one PostgreSQL — one
  instance's worker takes over a lease-expired step from the other, the stalled attempt's late completion is
  fenced, a 12-run batch is processed across both, and an approval parked via one instance is decided via the
  other.
- Server-side accounting: runs, refunds, retries, lease recoveries, and approval decisions verified via
  `/api/stats`, the API, and SQL.

Not measured / caveats:

- **LLM latency.** The default provider is the in-process deterministic mock (~0 ms). Real LLM calls (hundreds of
  ms to seconds, with their own rate limits and failures) are not benchmarked. The demo's processed-token numbers
  are 4-chars-per-token estimates, and cost is a list-price estimate at `gpt-4o-mini` prices
  ($0.15 / $0.60 per million input/output tokens): e.g. `baseline-400` used 80,790 prompt + 37,200 completion
  estimated tokens ≈ $0.034; `baseline-200` used 40,390 + 18,600 ≈ $0.017.
- **Security performance.** These benchmarks use the demo's in-memory HTTP Basic accounts with BCrypt cost 4.
  HTTP Basic + password hashing on every request is not how a high-throughput production deployment should
  authenticate; `weft.security.mode=jwt` (OAuth2 resource server) or gateway-terminated auth is the intended
  production shape. A default BCrypt-cost-10 trial is described above but is not included in the raw result files.
- **Real tool latency / AOP cost attribution.** The demo tools call back into the same JVM over loopback HTTP with
  20 ms simulated latency each. The measured step durations include that HTTP round trip, the AOP aspect's timer/
  counter recording, and the real `RestClient` work; AOP overhead was not isolated in a separate A/B benchmark.
- **Multi-instance throughput scaling.** Multi-instance correctness is tested in `MultiInstanceIT`; throughput
  numbers here are one JVM plus one load generator plus one PostgreSQL on the same laptop. No horizontal-scaling
  throughput numbers are claimed.
- **Production-grade storage.** PostgreSQL ran in Docker Desktop on the same host; shared CPU, disk, and loopback.
- **Long-running soak / memory / GC behavior.** Trials last seconds, not hours.
- **A real crash between a remote side effect and the DB commit.** Experiment C simulates that window with SQL.
- **Trial variance.** Roughly ±20–25% between identical trials in this session (artifacts of the shared laptop,
  the demo's own queueing, and password-hash work); only two trials per baseline size are reported.

## Durable agent evaluation (correctness, not throughput)

The numbers above benchmark the declarative `refund-triage` workflow. The newly added durable `agent` step is
evaluated with deterministic, scripted scenarios instead of a throughput load test: real LLM latency dominates
in production and is not measured here. These are automated tests, run with the rest of the reactor:

```bash
./mvnw -pl weft-demo -am -Dtest=AgentEngineIT,AgentIT,AgentEvalIT -Dsurefire.failIfNoSpecifiedTests=false test
```

| Scenario | Invariant checked | Test |
|---|---|---|
| Worker dies after a tool call was marked `RUNNING` (side effect already applied remotely), lease expires, step reclaimed | The persisted `idempotency_key` is reused; the tool is invoked twice with the same key, the ledger contains **exactly one** side effect and the recovered result is the original one | `AgentEngineIT.runningToolCallReclaimedAfterLeaseExpiryReusesItsIdempotencyKeyAndDeduplicatesTheSideEffect` |
| Agent parks for a tool-call approval and an external decision arrives | Transcript and assistant tool call are loaded from PostgreSQL; the resumed model turn sees them; the approved call executes and the step completes | `AgentEngineIT.parksForToolApprovalAndResumesAfterAnExternalApprovalDecision` |
| Approval deadline passes without a decision | Call becomes `EXPIRED`; the step is requeued; the timeout is fed back as a tool error; the tool is never executed and the run can still succeed | `AgentEngineIT.expiredToolApprovalIsFedBackToTheModelAndTheStepCompletesWithoutTheTool` |
| `maxTurns` exhausted, then admin manual retry | First pass fails with `agent.budget_exceeded`; retry clears agent rows; the new loop completes with attempt counter preserved | `AgentEngineIT.maxTurnsStopsTheAgentAndManualRetryStartsAFreshDurableLoop` |
| Repeated identical tool call (default limit 2) | Third identical `(tool, arguments)` is not executed (`agent.loop_stopped`), state `FAILED` | `AgentEngineIT.loopDetectionStopsRepeatedIdenticalToolCalls` |
| Turn requests more tools than `maxToolCalls` | Guardrail trips before any tool executes (`max_tool_calls_exceeded`) | `AgentEngineIT.maxToolCallsRejectsATurnThatRequestsTooManyToolsBeforeAnyIsExecuted` |
| Token / cost budget exceeded | Step fails with the matching guardrail reason and accumulated usage | `AgentEngineIT.tokenBudgetStopsTheAgentAfterTheTurnThatExceedsIt`, `costBudgetStopsTheAgentWhenEstimatedCostExceedsTheLimit` |
| Invalid tool arguments / unknown tool / tool exception | Tool is not executed (or exception is caught); error is returned as a `tool` message; model recovers and step succeeds | `invalidArgumentsAreFedBackAsAToolErrorWithoutInvokingTheTool`, `unknownOrNotAllowedToolCallsAreFedBackWithoutExecutingAnything`, `toolErrorIsFedBackWithoutFailingTheAgent` |
| Invalid final JSON/output schema | Corrective feedback is persisted and the model is re-asked; valid answer completes with `schema_output`; no valid answer within `maxTurns` fails with `invalid_output` | `schemaInvalidFinalAnswerIsSentBackToTheModelUntilItValidates`, `invalidOutputOnTheLastAllowedTurnIsAFatalGuardrail` |
| Full HTTP stack with the two-person REVIEWER/FINANCE tool-call approval | No refund before approval; requester `403`; wrong `toolCallId` `409`; first vote stays `WAITING_APPROVAL`; replay is a no-op; changed vote `409`; second distinct approver resumes; **exactly one** refund row; `agent` view, events and `/api/stats` reflect the loop | `AgentIT.parksForTwoPersonApprovalThenResumesAndIssuesExactlyOneRefund` |
| Reviewer rejects the tool call | Call `DENIED`; denial is in the transcript as a `tool` message; run completes with `status: blocked`, empty `refundId`, zero refunds | `AgentIT.denialIsFedBackToTheModelAndTheRunStillCompletesWithoutARefund` |

### 30-scenario end-to-end evaluation (`AgentEvalIT`)

`AgentEvalIT` drives the real HTTP stack (Spring Security Basic auth, background workers, demo CRM/refunds over
loopback HTTP, PostgreSQL 16) with the deterministic `support-agent` workflow and the offline `MockAgentModel`.
Each scenario is a full run: submit as `requester`, wait for tool-call approval parking or completion, cast real
`reviewer`/`finance` decisions when required, then assert the run outcome, schema-validated final output, agent
tool-call states, reply step, and the cumulative refund ledger:

| Scenario family | Count | Action | Expected outcome | Refund ledger |
|---|---:|---|---|---|
| Valid order + amount (4 orders, partial/full amounts) | 12 | reviewer + finance approve | `issued`, refund id `RF-...` | +1 each |
| Valid order + amount, human denial | 6 | reviewer rejects with a comment | `blocked`, empty `refundId`, denial in summary | 0 |
| Amount greater than the order amount | 4 | reviewer + finance approve; refund service returns HTTP 422 | `blocked`, tool call `FAILED`, 422 fed back to model | 0 |
| Zero amount (violates schema `minimum: 0.01`) | 3 | none (no approval parking) | `blocked`, tool call `FAILED` with `Invalid arguments`, never executed | 0 |
| Unknown order id | 5 | none (no approval parking) | `not_issued`, lookup tool `FAILED` HTTP 404 fed back, refund tool never requested | 0 |

Result from the recorded run (raw JSON: [`loadtest/results/agent-eval.json`](../loadtest/results/agent-eval.json)):

- **30/30 runs `SUCCEEDED`**, all with `agent.stopReason = schema_output` and reply step `SUCCEEDED`.
- Outcomes: `issued = 12`, `blocked = 13`, `not_issued = 5`; refund ledger rows = **12** (one per issued run, zero
  for every denied/error scenario).
- 85 model turns, 55 tool calls, estimated 35,094 prompt + 3,243 completion tokens (mock pricing, ~7,207 micros).
- Suite duration **9.2 s** on the Testcontainers PostgreSQL (not a throughput benchmark; it is an end-to-end
  correctness evaluation with real HTTP, approvals and timing waits).

Also covered at the protocol level: `OpenAiCompatibleToolCallingModelTest` runs the OpenAI-compatible adapter
against a local `HttpServer` stub, asserting native `tools`/`tool_calls` encoding, assistant tool-call + `tool`
message replay, final answer parsing, usage fallback and retryable/permanent error mapping (3 unit tests). No real
LLM endpoint is called in the test suite.

Live multi-instance agent cases are covered by `MultiInstanceIT`: an approval parked on instance A is resumed by
instance B with one refund; a `RUNNING` agent tool call on instance A (side effect recorded) has its lease forced
to expire, instance B takes over attempt 2 with the same persisted idempotency key, records no second side effect,
completes the run, and the stalled worker's late completion is fenced (`weft_steps_stale_completions`).

### Agent vs fixed workflow - same 30 scenarios

`AgentVsWorkflowEvalIT` runs the same 30 scenarios through the fixed `refund-triage` workflow (triage LLM ->
`lookup_order` -> amount-based approval -> `issue_refund` -> reply) and through `support-agent`, resetting the
refund ledger between the two batches. Raw results:
[`loadtest/results/agent-vs-workflow.json`](../loadtest/results/agent-vs-workflow.json).

| Workflow | Task-correct | Runs `SUCCEEDED` | Runs `FAILED` | Refunds | Human decisions | Turns / model steps | Tool calls | Est. tokens (in + out) | Est. cost (micros) | Batch time |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `support-agent` (durable agent) | **30/30** | **30/30** | 0 | 12 | 38 | 85 | 55 | 38,384 + 6,218 | 9,484 | 8.6 s |
| `refund-triage` (fixed workflow) | 29/30 | 13/30 | 17 | 13 | 31 | 43 | 50 | 3,963 + 1,657 | 1,590 | 5.8 s |

Reading the table honestly:

- **Correctness:** 5 of the 6 human-denial scenarios in `refund-triage` had an amount over INR 250, so they parked
  at the amount-based approval step and were rejected (`FAILED`, no refund). The low-amount denial (INR 199,
  scenario E14) skipped the approval step by design of that workflow and auto-refunded - the single wrong outcome.
  The agent applies its approval policy per tool call, so every refund requires the two human approvers regardless
  of amount; rejection is fed back and the run still finishes with `blocked`.
- **Graceful degradation:** all 17 fixed-workflow failures are hard `FAILED` runs (6 rejections, 4 refund-service
  422s on over-amounts, 3 refund-service 422s on zero amounts, 5 lookup 404s). With the agent, tool errors and
  invalid arguments become `tool` messages and every run completes `SUCCEEDED` with a schema-valid outcome and no
  incorrect refund.
- **Cost of agency:** the agent is ~6x more expensive in estimated tokens and ~1.5x slower on this batch, because
  it re-sends the transcript and tool schemas every turn and runs an extra model turn after tool results. That is
  the trade-off: pay more tokens/latency for per-call policy, argument validation and recovery instead of a
  brittle linear workflow. Real-LLM pricing would change the absolute numbers; the mock numbers only isolate
  orchestration behaviour.

### Running the same 30 scenarios against a real LLM

The evaluation above is deterministic and offline. To measure a real tool-calling model, start the demo with an
OpenAI-compatible provider and run the zero-dependency driver (it submits the same 30 scenarios, casts real
reviewer/finance decisions when the agent parks, and records run status, final output, refund-ledger delta, turns,
tool calls, tokens, cost and p50/p95 wall-clock latency without enforcing mock-specific turn counts):

```bash
WEFT_LLM_PROVIDER=openai WEFT_LLM_API_KEY=... WEFT_LLM_MODEL=gpt-4o-mini make run
node loadtest/agent-eval-real.mjs --model gpt-4o-mini \
  --out loadtest/results/agent-eval-real-gpt-4o-mini.json
```

No real-model result is committed yet (that needs a provider key or a local tool-calling model); when you run it,
add the summary line and notable failure modes below with the raw JSON link, and note the model name and date.
Expect real models to be non-deterministic and slower; treat `strictCorrect` (run succeeded + refund-ledger delta
matches expectation + outcome label matches) and `taskCorrectByRefundLedger` as the headline numbers.

Result at the time of writing: `AgentEngineIT` **13/13**, `AgentIT` **2/2**, `AgentEvalIT` **30/30 scenarios**,
`AgentVsWorkflowEvalIT` **60/60 runs asserted** (30 agent + 30 fixed), `MultiInstanceIT` **3/3** (including
cross-instance agent approval and running-tool-call takeover), `AgentProfileIT` **1/1**, `IncidentAgentIT` **2/2**, full reactor **168 tests, 0 failures**
(`./mvnw test`). What this does **not** show: throughput, latency or cost of the agent loop against a real LLM,
behaviour under concurrent agents contending for the same approval, or token/latency distributions - the
scripted model has fixed usage, and the mock model is deterministic and local. The `weft.agent.*` timers and
counters exist so those measurements can be collected from a real deployment with Prometheus.

## Crash experiment D - hard kill while the agent is parked mid-loop for a tool-call approval

Goal: prove the durable agent loop survives a process death between the model requesting a side-effecting tool and
a human approving it - no transcript, pending tool call or approval state lives only in the dead JVM.

Driver: [`loadtest/agent-chaos.mjs`](../loadtest/agent-chaos.mjs) (HTTP API only; the operator kills/restarts the
app between subcommands). Recorded output:
[`loadtest/results/agent-chaos-approve.json`](../loadtest/results/agent-chaos-approve.json).

1. `node loadtest/agent-chaos.mjs start-waiting` submitted `support-agent` (INR 199, `ORD-2087`, `requester`) and
   got run `aafd70ad-f4b2-4ef2-a863-d255201d2a59` parked in `WAITING_APPROVAL` after 2 model turns:
   `get_order` was `SUCCEEDED`, `issue_refund_for_order` was `AWAITING_APPROVAL` with
   `idempotencyKey = aafd70ad-...:resolve:call-2`, and the refund ledger was empty.
2. Database state before the kill: `resolve | WAITING_APPROVAL | attempt 1 | WAITING_TOOL_APPROVAL | turns 2 |
   tool_calls 2 | pending call-2 | ledger 0`.
3. The JVM was force-killed (`Stop-Process -Force`, PID 17712); port 8088 closed. A fresh JVM started (log
   `Started WeftDemoApplication in 5.622 seconds`, PID 24744).
4. After restart `GET /api/runs/aafd70ad-...` still showed `WAITING_APPROVAL`, `resolve WAITING_APPROVAL`,
   `agent WAITING_TOOL_APPROVAL`, the same pending `call-2`, ledger still 0. `resume-approval` then voted as
   `reviewer` (still `WAITING_APPROVAL`), then `finance`.
5. The restarted worker resumed from the persisted transcript, executed `issue_refund_for_order` with the same
   `aafd70ad-...:resolve:call-2` key, got the final schema-valid JSON answer, and ran the `reply` step.

Result (checks all `true` in the recorded JSON): run `SUCCEEDED` in 26,142 ms wall-clock including the restart
wait; `resolve` `SUCCEEDED` at `agent.status=COMPLETED`, `stopReason=schema_output`, 3 turns, 2 tool calls;
`issue_refund_for_order` `SUCCEEDED`, `approvedBy=finance`, `refundId=RF-A91F0F8F`, `replayed=false`,
`ledgerTotal=1`; refund ledger before 0 / after **1**. Event tail: `... agent.tool_call.approval_requested ->
agent.tool_call.approval_vote_recorded -> agent.tool_call.approved -> agent.tool_call.completed -> agent.turn ->
agent.completed -> step.succeeded -> step.queued -> step.succeeded -> run.succeeded`.

## Crash experiment E - denial of the parked tool call after the restart

Same kill/restart flow on a second run (`3e4234e6-8fa6-4b64-91f5-0da168d1386e`), but `reviewer` rejects after
the restart. Recorded output: [`loadtest/results/agent-chaos-deny.json`](../loadtest/results/agent-chaos-deny.json).

- After restart the run was still `WAITING_APPROVAL` with pending `call-2` and ledger 1.
- `deny-after-restart` rejected with comment "Denied after restart: outside refund window". The restarted worker
  fed the denial back as a `tool` message, the model returned schema-valid JSON with `status: "blocked"`,
  `refundId: ""`, and the run **still completed `SUCCEEDED`** with the `reply` step `SUCCEEDED` (7,673 ms).
- `issue_refund_for_order` ended `DENIED`, `approvedBy=reviewer`, with the denial comment in `error`; refund ledger
  before 1 / after **1** (no new refund).
- Event tail: `agent.tool_call.requested -> agent.turn -> agent.tool_call.approval_requested ->
  agent.tool_call.denied -> agent.tool_call.denied_fed_back -> agent.turn -> agent.completed -> step.succeeded ->
  step.queued -> step.succeeded -> run.succeeded`.
