#!/usr/bin/env node
/**
 * weft chaos / crash-recovery experiment driver — zero dependencies, Node 18+.
 *
 * This script only talks to the public HTTP API. Killing and restarting the app
 * is done by the operator (or docs/BENCHMARKS.md commands) between subcommands,
 * which is the whole point: nothing inside the app coordinates the recovery.
 *
 *   node loadtest/chaos.mjs start-waiting     # run A: park a high-amount run at human approval
 *   <kill -9 the app, restart it>
 *   node loadtest/chaos.mjs resume-approval   # approve after restart, expect SUCCEEDED + 1 refund
 *
 *   node loadtest/chaos.mjs register-probe    # register a workflow with a slow HTTP step
 *   node loadtest/chaos.mjs start-probe       # run B: start it and wait until the step is RUNNING
 *   <kill -9 the app while the step is in flight, restart it>
 *   node loadtest/chaos.mjs await-probe       # expect lease_expired -> retry -> SUCCEEDED
 *
 * State is kept in loadtest/results/chaos-state.json between invocations.
 */

import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";

const args = process.argv.slice(2);
const command = args[0];
const flags = parseFlags(args.slice(1));
const base = (flags.url || process.env.WEFT_BASE_URL || "http://localhost:8088").replace(/\/+$/, "");
const apiKey = flags.apiKey || process.env.WEFT_API_KEY || "";
const statePath = resolve(flags.state || "loadtest/results/chaos-state.json");
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function parseFlags(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    if (!argv[i].startsWith("--")) continue;
    const eq = argv[i].indexOf("=");
    if (eq > 0) out[argv[i].slice(2, eq)] = argv[i].slice(eq + 1);
    else { out[argv[i].slice(2)] = argv[i + 1]; i++; }
  }
  return out;
}

function loadState() {
  return existsSync(statePath) ? JSON.parse(readFileSync(statePath, "utf8")) : {};
}

function saveState(state) {
  mkdirSync(dirname(statePath), { recursive: true });
  writeFileSync(statePath, JSON.stringify(state, null, 2));
}

async function call(method, path, body, headers = {}) {
  const finalHeaders = { Accept: "application/json", ...headers };
  if (body !== undefined) finalHeaders["Content-Type"] = "application/json";
  if (apiKey && method !== "GET") finalHeaders["X-API-Key"] = apiKey;
  const response = await fetch(base + path, {
    method,
    headers: finalHeaders,
    body: body === undefined ? undefined : JSON.stringify(body)
  });
  const text = await response.text();
  let parsed = null;
  try { parsed = text ? JSON.parse(text) : null; } catch { parsed = { raw: text }; }
  if (!response.ok) throw new Error(`${method} ${path} -> ${response.status}: ${text.slice(0, 300)}`);
  return parsed;
}

async function waitFor(runId, predicate, timeoutMs, label) {
  const deadline = Date.now() + timeoutMs;
  let last = null;
  while (Date.now() < deadline) {
    last = await call("GET", `/api/runs/${runId}`);
    if (predicate(last)) return last;
    await sleep(50);
  }
  throw new Error(`Timed out waiting for ${label}; last state: ${JSON.stringify(last && { status: last.status, steps: last.steps.map((s) => [s.key, s.status]) })}`);
}

function stepsSummary(run) {
  return {
    runId: run.id,
    status: run.status,
    error: run.error || null,
    elapsedMs: run.durationMs,
    steps: run.steps.map((s) => ({
      key: s.key,
      status: s.status,
      attempt: s.attempt,
      durationMs: s.durationMs,
      attempts: (s.attempts || []).map((a) => ({ attempt: a.attempt, status: a.status, durationMs: a.durationMs, error: a.error || null })),
      output: s.output ?? null
    })),
    events: run.events.map((e) => ({ seq: e.seq, type: e.type, payload: e.payload }))
  };
}

async function startWaiting() {
  const idempotencyKey = `chaos-wait-${Date.now()}`;
  const run = await call("POST", "/api/runs", {
    workflow: "refund-triage",
    input: {
      orderId: "ORD-1042",
      customerName: "Aarav Sharma",
      amount: 1499,
      message: "The headphones I received have a crackling sound in the left ear. I would like a refund.",
      fault: "none"
    }
  }, { "Idempotency-Key": idempotencyKey });
  const waiting = await waitFor(run.id, (r) => r.status === "WAITING_APPROVAL" || r.status === "FAILED", 20000, "WAITING_APPROVAL");
  const approval = waiting.steps.find((s) => s.type === "approval" && s.status === "WAITING_APPROVAL");
  const state = loadState();
  state.waitingRunId = waiting.id;
  state.waitingApprovalStepId = approval.id;
  saveState(state);
  console.log(JSON.stringify({ runId: waiting.id, status: waiting.status, approvalStepId: approval.id, prompt: approval.approvalPrompt }, null, 2));
}

async function resumeApproval() {
  const state = loadState();
  if (!state.waitingRunId) throw new Error("No waitingRunId in state; run start-waiting first");
  const before = await call("GET", `/api/runs/${state.waitingRunId}`);
  console.log(`after restart: status=${before.status} approval=${before.steps.find((s) => s.key === "approval").status} prompt="${before.steps.find((s) => s.key === "approval").approvalPrompt}"`);
  await call("POST", `/api/runs/${state.waitingRunId}/steps/${state.waitingApprovalStepId}/decision`, {
    decision: "approve",
    decidedBy: "chaos-operator",
    comment: "Approved after the app was hard-killed and restarted"
  });
  const done = await waitFor(state.waitingRunId, (r) => r.status === "SUCCEEDED" || r.status === "FAILED", 20000, "terminal status after approval");
  const summary = stepsSummary(done);
  summary.refund = done.steps.find((s) => s.key === "issue_refund").output;
  console.log(JSON.stringify(summary, null, 2));
  if (done.status !== "SUCCEEDED") process.exitCode = 1;
}

const PROBE_WORKFLOW = {
  name: "crash-probe",
  description: "Chaos experiment: slow HTTP step used to hard-kill the app while work is in flight.",
  steps: [
    {
      key: "slow_lookup",
      name: "Slow CRM lookup",
      type: "http",
      retry: { maxAttempts: 3, initialDelayMs: 200, multiplier: 2.0, maxDelayMs: 1000 },
      http: {
        method: "GET",
        url: "{{ baseUrl }}/api/demo/crm/orders/ORD-1042?delayMs=" + (flags.delayMs || "9000"),
        timeoutSeconds: 20
      }
    },
    {
      key: "summarise",
      name: "Summarise order",
      type: "llm",
      retry: { maxAttempts: 2, initialDelayMs: 200, multiplier: 2.0, maxDelayMs: 1000 },
      llm: {
        system: "You are a concise order summariser. Reply with strict JSON.",
        prompt: "Summarise {{ steps.slow_lookup.output.item }} for order {{ input.orderId }}",
        temperature: 0,
        maxTokens: 120,
        expectJson: true
      }
    }
  ]
};

async function registerProbe() {
  const saved = await call("POST", "/api/workflows", PROBE_WORKFLOW);
  console.log(JSON.stringify({ name: saved.name, version: saved.version, steps: saved.steps.map((s) => s.key) }, null, 2));
}

async function startProbe() {
  const run = await call("POST", "/api/runs", { workflow: "crash-probe", input: { orderId: "ORD-1042", note: "chaos" } },
    { "Idempotency-Key": `chaos-probe-${Date.now()}` });
  const running = await waitFor(run.id, (r) => {
    const step = r.steps.find((s) => s.key === "slow_lookup");
    return (step && step.status === "RUNNING") || r.status === "FAILED";
  }, 15000, "slow_lookup RUNNING");
  const state = loadState();
  state.probeRunId = running.id;
  saveState(state);
  const step = running.steps.find((s) => s.key === "slow_lookup");
  console.log(JSON.stringify({
    runId: running.id, status: running.status,
    slowLookup: { status: step.status, attempt: step.attempt, durationMs: step.durationMs }
  }, null, 2));
}

async function awaitProbe() {
  const state = loadState();
  if (!state.probeRunId) throw new Error("No probeRunId in state; run start-probe first");
  const done = await waitFor(state.probeRunId, (r) => ["SUCCEEDED", "FAILED"].includes(r.status), 60000, "probe run terminal status");
  console.log(JSON.stringify(stepsSummary(done), null, 2));
  const step = done.steps.find((s) => s.key === "slow_lookup");
  const ok = done.status === "SUCCEEDED"
    && step.attempts.length === 2
    && step.attempts[0].status === "LEASE_EXPIRED"
    && step.attempts[1].status === "SUCCEEDED";
  console.log(ok ? "PASS: recovered expired lease, re-ran the step, and completed the run" : "FAIL: unexpected recovery outcome");
  if (!ok) process.exitCode = 1;
}

const commands = { "start-waiting": startWaiting, "resume-approval": resumeApproval, "register-probe": registerProbe, "start-probe": startProbe, "await-probe": awaitProbe };

if (!commands[command]) {
  console.error("usage: node loadtest/chaos.mjs <start-waiting|resume-approval|register-probe|start-probe|await-probe> [--url http://localhost:8088]");
  process.exit(2);
}
commands[command]().catch((e) => { console.error(e.message); process.exitCode = 1; });
