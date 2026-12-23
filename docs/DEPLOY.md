# Deploying the demo

The demo (`weft-demo`) is a self-contained Spring Boot app: it serves the demo dashboard at `/`, the generic
operations dashboard at `/weft/`, the JSON API, actuator health/metrics, and the stand-in CRM/refund endpoints the
agent tools call back into. It needs **one PostgreSQL 16 database** and no other infrastructure. Docker builds the
jar in a multi-stage build (`Dockerfile`), and Flyway applies `V1`-`V3` on first start.

Deploy configs in the repo:

| Platform | File | Notes |
|---|---|---|
| Render | [`render.yaml`](../render.yaml) | Blueprint creates the web service + a free PostgreSQL 16 database |
| Railway | [`railway.json`](../railway.json) | Dockerfile builder + health check; add the Postgres plugin |
| Fly.io | [`fly.toml`](../fly.toml) | 1 shared CPU / 1 GB machine, 8088 internal port, worker kept running |
| Any Docker host / VPS | `Dockerfile` | `docker build` + `docker run` with the env vars below |

## Environment variables

| Variable | Required | Example | Purpose |
|---|---|---|---|
| `DB_HOST` / `DB_PORT` | yes | `ep-xxx.neon.tech` / `5432` | PostgreSQL host and port |
| `DB_NAME` / `DB_USER` / `DB_PASSWORD` | yes | `weft` / `weft` / secret | Database credentials |
| `WEFT_BASE_URL` | yes | `https://weft-demo.onrender.com` | Public base URL the demo tools use to call `GET /api/demo/crm/orders/...` and `POST /api/demo/refunds` back into the same instance. No trailing slash. If wrong, `get_order` and `issue_refund_for_order` fail to connect. |
| `WEFT_LLM_PROVIDER` | no | `mock` (default) or `openai` | `mock` is deterministic and costs nothing; `openai` uses an OpenAI-compatible endpoint for both LLM steps and agent steps |
| `WEFT_LLM_API_KEY` | only for `openai` | `sk-...` | Provider key |
| `WEFT_LLM_BASE_URL` / `WEFT_LLM_MODEL` | no | `https://api.openai.com/v1` / `gpt-4o-mini` | Provider endpoint and model when `openai` |
| `WEFT_WORKER_CONCURRENCY` | no | `4` | In-flight steps per instance |
| `PORT` or `SERVER_PORT` | no | platform-provided | Listen port. `SERVER_PORT` wins; otherwise `PORT` is honoured, else `8088`. |
| `JAVA_OPTS` | no | `-XX:MaxRAMPercentage=70` | JVM options |

`WEFT_SECURITY_ENABLED=true` and `mode=basic` are the defaults and use the in-memory demo accounts
(`requester`/`reviewer`/`finance`/`admin`, password = username). The demo needs no other secrets.

## Render (fastest: Blueprint)

1. Push this repository to GitHub (already done on `main`).
2. In Render: **New → Blueprint**, select the repo. Render reads `render.yaml`, creates the Docker web service and
   `weft-postgres`, and wires `DB_HOST`/`DB_PORT`/`DB_NAME`/`DB_USER`/`DB_PASSWORD`.
3. After the first deploy, copy the service URL (for example `https://weft-demo.onrender.com`) into the
   `WEFT_BASE_URL` environment variable (the Blueprint has a placeholder) and save; Render redeploys.
4. Open `https://<service>.onrender.com/weft/`, sign in as `requester` / `requester`, submit `support-agent`.
   The demo dashboard is at `/`.

Notes: Render's free web instance spins down after inactivity. In-flight runs are durable in Postgres - the next
request wakes the instance and its worker recovers any expired leases (a parked approval simply waits). Free
Render Postgres instances expire after 30 days; recreate or use Neon if you need it longer.

## Railway

1. **New Project → Deploy from GitHub repo**, pick the repo. `railway.json` selects the Dockerfile build and
   `/actuator/health`.
2. Add **PostgreSQL** from the Railway palette. On the web service, set:
   ```
   DB_HOST=${{Postgres.PGHOST}}
   DB_PORT=${{Postgres.PGPORT}}
   DB_NAME=${{Postgres.PGDATABASE}}
   DB_USER=${{Postgres.PGUSER}}
   DB_PASSWORD=${{Postgres.PGPASSWORD}}
   WEFT_LLM_PROVIDER=mock
   WEFT_WORKER_CONCURRENCY=4
   ```
3. **Settings → Networking → Generate Domain**, then set `WEFT_BASE_URL=https://<generated-domain>` and redeploy.
4. Open `https://<generated-domain>/weft/`.

## Fly.io

```bash
fly launch --no-deploy --copy-config --name weft-demo   # uses fly.toml + Dockerfile
# Use a Neon (or other) PostgreSQL 16 database; create one and copy its host/user/password.
fly secrets set \
  DB_HOST=<host> DB_PORT=5432 DB_NAME=<database> DB_USER=<user> DB_PASSWORD=<password> \
  WEFT_BASE_URL=https://weft-demo.fly.dev
fly deploy
fly status
```

Notes: the config keeps one machine running (`auto_stop_machines = "off"`) because a worker must poll for queued
and retry-scheduled steps. Fly's internal Postgres is not recommended for a public demo unless you map its
connection details to `DB_*`; Neon works well. `fly logs` shows Flyway and workflow registration on boot.

## Docker / VPS / Neon (generic)

```bash
docker build -t weft-demo .
docker run -d --name weft-demo -p 8088:8088 \
  -e DB_HOST=<host> -e DB_PORT=5432 -e DB_NAME=<db> -e DB_USER=<user> -e DB_PASSWORD=<password> \
  -e WEFT_BASE_URL=http://localhost:8088 \
  -e WEFT_LLM_PROVIDER=mock \
  weft-demo
```

Put a TLS-terminating reverse proxy in front for HTTPS and set `WEFT_BASE_URL=https://your-domain`. Neon/Supabase
work as managed PostgreSQL 16; add `?sslmode=require` support through your provider's JDBC URL if needed (the demo
builds its URL from `DB_*`; most providers accept TLS by default).

## Smoke test after deploy

```bash
BASE=https://<your-domain>

# health + stats (stats requires auth; demo users are username = password)
curl -s $BASE/actuator/health
curl -s -u requester:requester $BASE/api/stats

# submit the durable support-agent workflow
curl -s -u requester:requester -X POST $BASE/api/runs \
  -H 'Content-Type: application/json' -H "Idempotency-Key: deploy-smoke-$(date +%s)" \
  -d '{"workflow":"support-agent","input":{"orderId":"ORD-2087","customerName":"Meera Iyer","amount":199,"message":"Bought by mistake, please refund."}}'
# -> run id; poll GET /api/runs/{id} until WAITING_APPROVAL, then approve the resolve step id as reviewer and finance
curl -s -u reviewer:reviewer -X POST $BASE/api/runs/$RUN_ID/steps/$STEP_ID/decision \
  -H 'Content-Type: application/json' -d '{"decision":"approve","comment":"Looks right"}'
curl -s -u finance:finance -X POST $BASE/api/runs/$RUN_ID/steps/$STEP_ID/decision \
  -H 'Content-Type: application/json' -d '{"decision":"approve","comment":"Approved"}'
```

The run should finish `SUCCEEDED` with `finalOutput.status = "issued"` and a stable `refundId`.

## Public demo notes

- **Demo accounts are intentionally public** (username = password, BCrypt cost 4). Anyone with the URL can submit
  runs, approve, register JSON workflows as `admin`, and call `/api/demo/**`. Use a throwaway database and keep the
  default `WEFT_LLM_PROVIDER=mock` so the demo has no per-request model cost. If you expose it with a real model
  key, expect strangers to spend tokens or put the demo behind an access proxy/rate limit.
- **No secrets in the repo.** Keep `WEFT_LLM_API_KEY` and database credentials in the platform's secret store.
- **One instance is enough for the demo.** Multiple instances work against the same database (see `MultiInstanceIT`
  and Crash experiments D/E in `docs/BENCHMARKS.md`), but a single small instance keeps free-tier costs and
  poll pressure low.
- **After deploying**, put the URL at the top of `README.md`, take fresh screenshots of `/weft/` with the agent
  timeline, and record the 2-minute walkthrough in `docs/DEMO.md`.
