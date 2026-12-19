# weft

**Durable execution for AI agents — crash-safe workflows in Java 21 + Spring Boot + PostgreSQL.**

Weft is a small workflow engine for AI-agent style workflows: sequential `llm`, `http`, and `approval` steps
that survive process crashes, retry transient failures with backoff, pause for human review without holding a
thread, and make retried side effects safe through idempotency keys. PostgreSQL is both the queue and the state
store — no broker, no external workflow service, and every state transition is an explicit transaction you can
read in the SQL.

The goal is to make the hard parts of running agents in production — crash recovery, retries, approvals, and
idempotent side effects — explicit, testable, and measurable.

```bash
docker compose up -d postgres      # PostgreSQL 16 on localhost:5433
./mvnw spring-boot:run             # app on http://localhost:8088  (Windows: mvnw.cmd)
```

Or build and start the whole stack (app + Prometheus + Grafana) with one command:

```bash
docker compose --profile full up -d --build
```

| URL | What |
|---|---|
| http://localhost:8088 | Dashboard (launch scenarios, approve/reject, inspect steps/attempts/events) |
| http://localhost:8088/actuator/prometheus | Micrometer/Prometheus metrics |
| http://localhost:9090 | Prometheus (scrapes `app:8088` every 5 s) |
| http://localhost:3001 | Grafana (anonymous viewer; dashboard "weft — durable agent runtime" is provisioned) |

No API key or LLM key is needed: the default provider is a deterministic offline mock. Set
`WEFT_LLM_PROVIDER=openai` and `WEFT_LLM_API_KEY` to call any OpenAI-compatible `/chat/completions` endpoint
(see [docs/API.md](docs/API.md#configuration)).

![Dashboard](docs/screenshots/01-dashboard.png)

<table>
<tr>
<td width="50%"><img src="docs/screenshots/02-awaiting-approval.png" alt="Run parked for human approval after two retried CRM faults"></td>
<td width="50%"><img src="docs/screenshots/03-completed.png" alt="Completed run with reply and audit timeline"></td>
</tr>
</table>

![Provisioned Grafana dashboard](docs/screenshots/04-grafana.png)

## Why durable execution

Agent workflows combine slow, unreliable LLM and HTTP calls with actions that must not happen twice. That creates
a few hard requirements:

- **Crash safety.** An in-process run dies with its process. A checkpoint preserves data, not execution —
  something still has to notice the failure, re-enter the workflow, and resume from committed step outputs.
- **Retries without duplicate side effects.** Transient failures need backoff, but a step whose call succeeded
  just before a crash must not issue a second refund.
- **Human-in-the-loop waits.** Approvals can take hours or days; a parked run should hold no thread, worker slot,
  or lease, and should survive restarts.
- **Auditability.** For any run you should be able to answer what happened, in what order, and on which attempt.

Weft implements those mechanics in one repository, with no broker or external workflow service. See
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the state machines, SQL, and design trade-offs.

## What's inside

| Capability | How |
|---|---|
| **Durable queue & state** | Flyway migration `V1__init.sql`; `runs`, `step_runs`, `step_attempts`, `run_events`, `workflows`, `demo_refunds`. Claiming uses `FOR UPDATE SKIP LOCKED` against partial indexes. |
| **At-least-once steps, crash recovery** | Leases with heartbeat. An expired lease is re-queued by a reaper; **attempt number + lease owner** fence out stale workers that wake up late. |
| **Retries with exponential backoff + jitter** | Per-step policy (`maxAttempts`, `initialDelayMs`, `multiplier`, `maxDelayMs`); only transient errors retry. Delays are persisted as `scheduled_at`. |
| **Durable human approval** | An `approval` step parks the run (`WAITING_APPROVAL`) with no lease and no worker slot. Any instance can record `approve` or `reject`; decisions can't be applied twice; unapproved steps expire. |
| **Idempotent side effects** | Workflows supply a stable key (`{{ run.id }}:issue_refund`). The demo refund tool enforces it with a Postgres primary-key ledger. |
| **Idempotent run submission** | Optional `Idempotency-Key` on `POST /api/runs`, stored with a SHA-256 workflow+input fingerprint; duplicates return the original run (replays are 200, conflicts 409), including concurrent duplicates. |
| **Safe workflow expressions** | Conditions and templates use SpEL inside `SimpleEvaluationContext` + `MapAccessor` — no type references, constructors, or method calls. Workflow JSON is validated strictly at registration. |
| **Snapshotted workflow versions** | Each run stores the definition it started with; publishing a new version never changes an in-flight run. |
| **Java 21 concurrency** | Steps run on a virtual-thread executor behind a semaphore; web tier runs with virtual threads enabled. |
| **Observability** | Request-id correlated logs; Micrometer counters/timers for runs, attempts, retries, lease expiries, approvals, LLM tokens/cost; provisioned 21-panel Grafana dashboard; health/readiness probes. |
| **Audit trail** | Every run exposes an ordered `events[]` list (`run.created`, `step.queued`, `step.retry_scheduled`, `step.lease_expired`, `approval.requested`, …) and per-attempt history through the API and dashboard. |
| **Demo systems included** | A simulated CRM (optional transient 503s, optional latency) and an idempotent refunds service, so the demo runs offline. |
| **No-dependency load & chaos tooling** | `loadtest/loadtest.mjs` and `loadtest/chaos.mjs` (Node 18+), raw results committed under `loadtest/results/`. |

The bundled workflow, `refund-triage`:

```
triage (LLM, JSON risk)
  → lookup_order (HTTP GET CRM; retries transient faults)
  → approval (human; ONLY when input.amount > 250 or risk == 'high')
  → issue_refund (HTTP POST with Idempotency-Key {{ run.id }}:issue_refund)
  → reply (LLM, drafts customer email from the committed tool output)
```

## Measured results

Measured on 2026-12-19 on one laptop (AMD Ryzen 5 5600H, 6 cores / 12 threads, 23 GB RAM, Windows 11; app,
load generator, and PostgreSQL 16 in Docker Desktop on the same host). Full method, per-step numbers, raw JSON,
and caveats: [docs/BENCHMARKS.md](docs/BENCHMARKS.md).

| Experiment | Runs | Success | Throughput | E2E p50 / p95 / p99 | Submit p50 / p95 |
|---|---:|---:|---:|---|---|
| Baseline, 400 runs (two trials) | 400 | 100% | **43.2 – 46.0 runs/s** | 656 / 901 / 1015 ms · 630 / 830 / 873 ms | 30 / 93 · 30 / 96 ms |
| Injected faults: every lookup fails twice | 100 | 100% | 14.5 runs/s | 1321 / 1660 / 1731 ms | 25 / 76 ms |
| Approval required on every run (100 ms reviewer) | 60 | 100% | 24.9 runs/s | 402 / 560 / 564 ms | 24 / 86 ms |

- **Baseline:** 1,200 runs across four trials, 100% `SUCCEEDED`; retry and lease-recovery counters were 0.
- **Faults:** 200 retries were scheduled and counted, all 100 runs still succeeded, and **100 refunds** were issued
  (one per run — no duplicates).
- **Approvals:** 60 parked runs, 60 approvals, 60 refunds; approval wait p50 126 ms. A parked run holds no worker.

**Three crash experiments** ([details](docs/BENCHMARKS.md#crash-experiment-a--hard-kill-while-parked-at-human-approval)):

| Experiment | What happened |
|---|---|
| **A. Hard kill while parked at approval** | Run `b100019f…` was `WAITING_APPROVAL`; the app was force-killed and restarted. The run was still parked with its prompt intact, approved after restart, and `SUCCEEDED`. Ledger rows for its refund key: **1**. |
| **B. Hard kill mid-step** | `crash-probe` workflow with a 9 s slow HTTP step; the app was force-killed while the step was `RUNNING`. After restart with an 8 s lease, attempt 1 was marked `LEASE_EXPIRED`, the step was re-queued and ran as attempt 2, then `SUCCEEDED`. Prometheus: `weft_steps_attempts_total{outcome="lease_expired"} 1`. |
| **C. Rewind a finished side-effecting step** | The DB was rewound to re-queue `issue_refund` of an already-succeeded run. The tool call replayed with the **same** `refundId` (`replayed: true`); the ledger still had **exactly 1 row** and the run succeeded again. |

**Honest limits of these numbers:** the default LLM is the in-process mock (~0 ms), so real LLM latency/cost are
not measured; the demo CRM/refund endpoints add ~20 ms of simulated latency each; the load generator polls over
the same HTTP API and competes for CPU on the same laptop; single-instance only; trial variance ≈ ±15%;
Experiment C is a SQL-simulated crash window, not a live kill between the remote call and commit. Full caveats
are in [docs/BENCHMARKS.md](docs/BENCHMARKS.md#what-was-measured--and-what-was-not).

## Tests

**56 tests, 0 failures** (`mvn test`, ~20 s). Integration tests start a real PostgreSQL 16 container with
Testcontainers (same `postgres:16-alpine` image as Compose).

```bash
./mvnw test
```

- `EngineIT` (11): drives the lifecycle directly — durable parking/resume, rejection, lease expiry + **fencing**
  of a stale worker's late success/failure, final-attempt expiry failure, approval timeout, retryable vs
  non-retryable failure and backoff, workflow snapshot immutability, idempotency replay/conflict, concurrent
  duplicate submissions converging on one run.
- `EndToEndIT` (7): full stack over real HTTP with polling workers — low-amount runs skip approval and issue
  exactly one refund, transient CRM faults retry then park for approval, high-risk language forces approval,
  rejection has no side effect, idempotent resubmission, 8 concurrent runs get distinct refunds, structured
  correlated errors, health/metrics/dashboard/stats.
- `ApiKeySecurityIT` (1) + `ApiKeyInterceptorTest` (5): optional API-key gate for writes; reads stay open.
- `ExpressionsTest` (7): conditions, rendering, fail-loudly on missing properties, **SpEL sandbox blocks type
  references and method invocation**, validation at registration.
- `WorkflowValidatorTest` (10), `RetryPolicyTest` (5), `LlmExecutorTest` (5), `MockLlmProviderTest` (5):
  strict schema validation, backoff math, JSON-code-fence handling, mock provider, cost estimate.

## Try it

Submit a run and fetch it:

```bash
curl -s -X POST http://localhost:8088/api/runs \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-1042' \
  -d '{
    "workflow": "refund-triage",
    "input": {
      "orderId": "ORD-1042", "customerName": "Aarav Sharma", "amount": 1499,
      "message": "The headphones I received have a crackling sound in the left ear. I would like a refund.",
      "fault": "transient"
    }
  }'
```

The response is the run detail (status `RUNNING` or `WAITING_APPROVAL`, with `steps[]`). The demo CRM will time
out twice (HTTP 503), the engine retries with backoff, then the run parks at the `approval` step. Approve it:

```bash
RUN_ID=...   # from the POST response
STEP_ID=...  # steps[] entry where key == "approval"
curl -s -X POST "http://localhost:8088/api/runs/$RUN_ID/steps/$STEP_ID/decision" \
  -H 'Content-Type: application/json' \
  -d '{"decision":"approve","decidedBy":"meera@support","comment":"Verified with customer"}'
```

`issue_refund` and `reply` then run and the run reaches `SUCCEEDED`. Run the desktop flow instead by opening
http://localhost:8088, choosing **Aarav Sharma**, ticking **Inject CRM fault**, and pressing **Start workflow**.

Resubmitting the same `POST /api/runs` with `Idempotency-Key: demo-1042` returns the original run (`200`,
`Idempotency-Replayed: true`). Reusing the key with different input returns `409 IDEMPOTENCY_KEY_REUSED`.

Load test and crash-recovery driver:

```bash
node loadtest/loadtest.mjs --label baseline --runs 200 --concurrency 32
node loadtest/loadtest.mjs --label faults --runs 100 --concurrency 24 --faultRate 1
node loadtest/loadtest.mjs --label approval --runs 60 --concurrency 12 --scenario approval --reviewDelayMs 100

# crash experiment A (needs two terminals; kill and restart the app in between)
node loadtest/chaos.mjs start-waiting
node loadtest/chaos.mjs resume-approval
```

The complete endpoint reference, workflow JSON schema, error codes, metrics, and environment variables are in
[docs/API.md](docs/API.md).

## Design decisions (short version)

- **PostgreSQL as queue + state store:** one dependency gives ACID state transitions, `SKIP LOCKED` claiming,
  partial indexes, JSONB, and the audit log in the same transaction. Claiming and state changes can never
  disagree.
- **Leases + attempt fencing, not locks held by a process:** a crashed worker cannot hold a lock, and a stalled
  worker that wakes up late is rejected at commit (`status = RUNNING`, same `lease_owner`, same `attempt`).
- **Lock order `step_runs → runs` everywhere** (worker commit, reaper, approval decision) to keep them
  deadlock-free.
- **Explicit SQL with `JdbcClient` + `TransactionTemplate`** so row locks, `FOR UPDATE`, `SKIP LOCKED`, and
  partial indexes are visible in the stores rather than generated.
- **Virtual threads for steps** (I/O-bound LLM/HTTP calls) behind a semaphore that bounds in-flight work per
  instance.
- **Snapshotted workflow definition per run** so publishing a new version cannot mutate in-flight runs.
- **Deterministic offline mock LLM by default** with a pluggable OpenAI-compatible provider.

The longer version — state machines, lock order, exact SQL, fencing, failure modes, and alternatives considered
(Temporal, Kafka/Redis, JPA, advisory locks) — is in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Limitations

This is a focused single-module project, not a platform. Things it deliberately does not do (and what I'd build
next):

- **Sequential steps only** — no parallel branches, loops, timers, or child workflows.
- **Textual templating only** — `{{ … }}` is not JSON-escaping, so a quote in an input breaks a JSON request body
  or can confuse a prompt. A structured JSON template renderer is the next fix.
- **SSRF is possible through `http` steps** — workflow authors can point a step at internal URLs; a real
  deployment needs an egress allowlist or a tool registry with approved hosts.
- **One shared API key (optional, off by default), open reads** — not multi-tenant; anyone who can reach the UI
  can read runs. No RBAC for approvals, no secret interpolation or payload encryption.
- **No dead-letter/replay API** — failed runs can be inspected but not re-driven from the UI (Experiment C
  required SQL). A "retry from failed step" command is the natural next feature.
- **LLM latency/cost are not benchmarked** — the mock is ~0 ms and token/cost numbers are estimates at
  `gpt-4o-mini` list prices. A benchmark against a local OpenAI-compatible stub with injected latency is the next
  measurement.
- **Scale is unproven** — no multi-instance or soak numbers; the lease protocol is designed for N instances and
  tested with competing workers, but only one JVM was measured on this laptop. The definition snapshot also
  duplicates workflow JSON per run.
- **Zero-event counters are absent until first increment**, so Grafana shows "No data" for panels like Failed
  runs or Stale worker results until the first such event occurs.

## Repository map

```
src/main/java/dev/weft/
  api/          error envelope, request correlation, /api/stats
  config/       properties, EngineConfig (clock, HTTP client, virtual-thread executor, scheduler),
                RequestIdFilter, optional ApiKeyInterceptor
  workflow/     strict definition model, WorkflowValidator, store/service, seeder
  run/          RunService, ApprovalService, stores (RunStore, StepStore, AttemptStore, EventStore),
                view factory, RunController
  engine/       WorkerLoop (poll/execute/heartbeat/reap), StepLifecycleService (fenced transitions),
                Advancer (guards + next step), Expressions (sandboxed SpEL), WeftMetrics
  executor/     LlmExecutor + Mock/OpenAI-compatible providers + pricing, HttpExecutor
  demo/         demo CRM + idempotent refunds ledger
src/main/resources/
  db/migration/V1__init.sql   schema, partial indexes, demo ledger
  workflows/refund-triage.json
  static/                     dashboard (index.html, styles.css, app.js)
  application.yml
src/test/java/dev/weft/       56 unit + Testcontainers integration tests
loadtest/                     loadtest.mjs, chaos.mjs, results/*.json (raw evidence)
ops/                          prometheus.yml, Grafana provisioning + 21-panel dashboard
docs/                         ARCHITECTURE.md, API.md, BENCHMARKS.md, screenshots/
docker-compose.yml, Dockerfile, Makefile, .env.example, pom.xml, mvnw
```

## Documentation

| Document | What's in it |
|---|---|
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | State machines, SQL, fencing, worker path, security posture, decisions and alternatives, limitations |
| [docs/API.md](docs/API.md) | Every endpoint, workflow JSON schema, expressions, statuses, events, error codes, metrics, env vars |
| [docs/BENCHMARKS.md](docs/BENCHMARKS.md) | Method, raw results, crash experiments A/B/C, database footprint, caveats |

## License

MIT — see [LICENSE](LICENSE).
