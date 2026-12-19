#!/usr/bin/env node
/**
 * weft load generator — zero dependencies, Node 18+ (global fetch).
 *
 * Drives complete refund-triage runs through the public HTTP API and reports:
 *   - submit latency (POST /api/runs)
 *   - end-to-end latency (submit -> terminal status observed by polling)
 *   - throughput (runs/sec)
 *   - per-step durations taken from the run's audit data
 *   - server-side deltas from /api/stats (retries, lease recoveries, refunds)
 *
 * Scenarios:
 *   auto      ORD-2087, INR 199, low-risk message -> approval step is skipped
 *   approval  ORD-1042, INR 1499 -> parks at the approval step; this script then
 *             approves it (optionally after --reviewDelayMs) and waits for completion
 *
 * Usage:
 *   node loadtest/loadtest.mjs --label baseline --runs 200 --concurrency 24
 *   node loadtest/loadtest.mjs --label fault --runs 100 --concurrency 16 --faultRate 1
 *   node loadtest/loadtest.mjs --label approval --runs 50 --concurrency 16 --scenario approval --reviewDelayMs 250
 *
 * The demo API uses HTTP Basic (weft-spring-security-starter). Defaults match the demo
 * accounts; override with --user/--password (submit + read) and --approver1/--approver2
 * (user:password for the quorum's two distinct approvers in the approval scenario).
 */

import { mkdirSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";

const args = parseArgs(process.argv.slice(2));
const config = {
  url: (args.url || "http://localhost:8088").replace(/\/+$/, ""),
  runs: intArg(args.runs, 100),
  concurrency: intArg(args.concurrency, 16),
  scenario: args.scenario === "approval" ? "approval" : "auto",
  faultRate: numArg(args.faultRate, 0),
  reviewDelayMs: intArg(args.reviewDelayMs, 0),
  pollMs: intArg(args.pollMs, 15),
  maxPollMs: intArg(args.maxPollMs, 150),
  timeoutMs: intArg(args.timeoutMs, 120000),
  label: args.label || "loadtest",
  keyPrefix: args.keyPrefix || "load",
  out: args.out || `loadtest/results/${args.label || "loadtest"}.json`,
  apiKey: args.apiKey || process.env.WEFT_API_KEY || ""
};
const WORKFLOW = "refund-triage";
const RUN_TIMEOUT_MS = config.timeoutMs;
const defaultCredential = parseCredential(`${args.user || process.env.WEFT_USER || "requester"}:${args.password || process.env.WEFT_PASSWORD || args.user || "requester"}`);
const approver1 = parseCredential(args.approver1 || process.env.WEFT_APPROVER1 || "reviewer:reviewer");
const approver2 = parseCredential(args.approver2 || process.env.WEFT_APPROVER2 || "finance:finance");

function parseCredential(text) {
  const value = String(text);
  const index = value.indexOf(":");
  if (index <= 0) throw new Error("credentials must be given as user:password");
  const user = value.slice(0, index);
  const password = value.slice(index + 1);
  return { user, basic: Buffer.from(value, "utf8").toString("base64") };
}

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const token = argv[i];
    if (!token.startsWith("--")) continue;
    const eq = token.indexOf("=");
    if (eq > 0) {
      out[token.slice(2, eq)] = token.slice(eq + 1);
    } else {
      const next = argv[i + 1];
      if (next === undefined || next.startsWith("--")) out[token.slice(2)] = "true";
      else { out[token.slice(2)] = next; i++; }
    }
  }
  return out;
}

function intArg(value, fallback) {
  const n = Number.parseInt(value, 10);
  return Number.isFinite(n) ? n : fallback;
}

function numArg(value, fallback) {
  const n = Number.parseFloat(value);
  return Number.isFinite(n) ? n : fallback;
}

const sleep = (ms) => new Promise((resolvePromise) => setTimeout(resolvePromise, ms));

async function request(method, path, body, headers = {}, credential = defaultCredential) {
  const started = performance.now();
  const finalHeaders = { Accept: "application/json", ...headers };
  if (body !== undefined) finalHeaders["Content-Type"] = "application/json";
  if (credential && !finalHeaders.Authorization) finalHeaders.Authorization = "Basic " + credential.basic;
  if (config.apiKey && method !== "GET") finalHeaders["X-API-Key"] = config.apiKey;
  const response = await fetch(config.url + path, {
    method,
    headers: finalHeaders,
    body: body === undefined ? undefined : JSON.stringify(body)
  });
  const text = await response.text();
  let parsed = null;
  if (text) { try { parsed = JSON.parse(text); } catch { parsed = { raw: text }; } }
  if (!response.ok) {
    const message = parsed?.error?.message || `HTTP ${response.status}`;
    throw new Error(`${method} ${path} -> ${response.status}: ${message}`);
  }
  return { body: parsed, ms: performance.now() - started };
}

function percentile(sorted, p) {
  if (!sorted.length) return null;
  const index = Math.min(sorted.length - 1, Math.max(0, Math.ceil((p / 100) * sorted.length) - 1));
  return sorted[index];
}

function summarize(values) {
  const clean = values.filter((v) => typeof v === "number" && Number.isFinite(v)).sort((a, b) => a - b);
  if (!clean.length) return { n: 0 };
  const sum = clean.reduce((a, b) => a + b, 0);
  return {
    n: clean.length,
    min: round(clean[0]),
    mean: round(sum / clean.length),
    p50: round(percentile(clean, 50)),
    p90: round(percentile(clean, 90)),
    p95: round(percentile(clean, 95)),
    p99: round(percentile(clean, 99)),
    max: round(clean[clean.length - 1])
  };
}

function round(value) {
  return value == null ? null : Math.round(value * 100) / 100;
}

function buildInput(index) {
  if (config.scenario === "approval") {
    return {
      orderId: "ORD-1042",
      customerName: "Aarav Sharma",
      amount: 1499,
      message: "The headphones I received have a crackling sound in the left ear. I would like a refund.",
      fault: "none"
    };
  }
  return {
    orderId: "ORD-2087",
    customerName: "Meera Iyer",
    amount: 199,
    message: `Load test refund request #${index}: bought the Python course by mistake.`,
    fault: Math.random() < config.faultRate ? "transient" : "none"
  };
}

async function driveOne(index) {
  const key = `${config.keyPrefix}-${config.label}-${Date.now()}-${index}`;
  const input = buildInput(index);
  const result = {
    index,
    fault: input.fault,
    submitMs: null,
    e2eMs: null,
    status: null,
    error: null,
    approvalWaitMs: null,
    observedWaits: 0
  };

  let created;
  try {
    created = await request("POST", "/api/runs", { workflow: WORKFLOW, input }, { "Idempotency-Key": key });
  } catch (e) {
    result.status = "SUBMIT_FAILED";
    result.error = e.message;
    return result;
  }
  result.submitMs = created.ms;
  const runId = created.body.id;
  const startedAt = performance.now();
  const deadline = startedAt + RUN_TIMEOUT_MS;
  let sawWaitingAt = null;
  let approved = false;
  let terminal = null;
  let lastStatus = created.body.status;

  // Adaptive poll interval: check quickly right after submit, then back off so a
  // slow run does not flood the API being measured (poll load shares the server
  // and connection pool with the engine under test).
  let pollInterval = config.pollMs;
  try {
    while (performance.now() < deadline) {
      await sleep(pollInterval);
      pollInterval = Math.min(config.maxPollMs, pollInterval * 1.25);
      const { body: run } = await request("GET", `/api/runs/${runId}`);
      lastStatus = run.status;

      if (run.status === "WAITING_APPROVAL" && config.scenario === "approval" && !approved) {
        if (sawWaitingAt === null) sawWaitingAt = performance.now();
        const step = (run.steps || []).find((s) => s.type === "approval" && s.status === "WAITING_APPROVAL");
        if (step) {
          if (config.reviewDelayMs > 0) await sleep(config.reviewDelayMs);
          // The demo's approval policy requires two distinct eligible approvers
          // (REVIEWER/FINANCE); both votes are recorded, the second resumes the run.
          await request("POST", `/api/runs/${runId}/steps/${step.id}/decision`, {
            decision: "approve",
            comment: "Approved by reviewer (load test)"
          }, {}, approver1);
          await request("POST", `/api/runs/${runId}/steps/${step.id}/decision`, {
            decision: "approve",
            comment: "Approved by finance (load test)"
          }, {}, approver2);
          result.approvalWaitMs = performance.now() - sawWaitingAt;
          approved = true;
        }
      }

      if (run.status === "SUCCEEDED" || run.status === "FAILED") {
        result.observedWaits++;
        terminal = run;
        break;
      }
      result.observedWaits++;
    }
  } catch (e) {
    result.error = e.message;
  }

  result.status = terminal ? terminal.status : lastStatus;
  result.e2eMs = performance.now() - startedAt;
  result.runId = runId;
  if (terminal) {
    result.runError = terminal.error || null;
    result.steps = {};
    for (const step of terminal.steps || []) {
      result.steps[step.key] = {
        status: step.status,
        attempt: step.attempt,
        durationMs: step.durationMs
      };
    }
    result.events = (terminal.events || []).map((e) => ({ type: e.type, payload: e.payload }));
  }
  return result;
}

async function statsSnapshot() {
  try {
    const { body } = await request("GET", "/api/stats");
    return body;
  } catch {
    return null;
  }
}

async function waitForHealthy() {
  const deadline = Date.now() + 30000;
  while (Date.now() < deadline) {
    try {
      const response = await fetch(config.url + "/actuator/health");
      if (response.ok) return;
    } catch {
      /* retry */
    }
    await sleep(250);
  }
  throw new Error(`Application at ${config.url} is not healthy`);
}

async function main() {
  await waitForHealthy();
  await request("GET", `/api/workflows/${WORKFLOW}`);
  const before = await statsSnapshot();

  console.log(`weft load test — label=${config.label} scenario=${config.scenario} runs=${config.runs} concurrency=${config.concurrency} faultRate=${config.faultRate} reviewDelayMs=${config.reviewDelayMs}`);
  console.log(`target=${config.url} workflow=${WORKFLOW} user=${defaultCredential.user} approvers=${approver1.user}+${approver2.user} (started ${new Date().toISOString()})`);

  const results = new Array(config.runs);
  let nextIndex = 0;
  const wallStart = performance.now();

  async function lane() {
    while (true) {
      const index = nextIndex++;
      if (index >= config.runs) return;
      results[index] = await driveOne(index);
    }
  }

  await Promise.all(Array.from({ length: Math.min(config.concurrency, config.runs) }, () => lane()));
  const wallMs = performance.now() - wallStart;
  const after = await statsSnapshot();

  const byStatus = {};
  for (const r of results) byStatus[r.status] = (byStatus[r.status] || 0) + 1;

  const stepSummary = {};
  const stepKeys = new Set();
  for (const r of results) Object.keys(r.steps || {}).forEach((k) => stepKeys.add(k));
  for (const key of stepKeys) {
    stepSummary[key] = summarize(results.filter((r) => r.steps?.[key]?.status === "SUCCEEDED").map((r) => r.steps[key].durationMs));
  }

  const retryEvents = results.reduce((total, r) => total + (r.events || []).filter((e) => e.type === "step.retry_scheduled").length, 0);
  const leaseEvents = results.reduce((total, r) => total + (r.events || []).filter((e) => e.type === "step.lease_expired").length, 0);
  const skippedApprovals = results.filter((r) => r.steps?.approval?.status === "SKIPPED").length;

  const summary = {
    label: config.label,
    startedAt: new Date().toISOString(),
    config,
    wallMs: round(wallMs),
    wallSeconds: round(wallMs / 1000),
    throughputRunsPerSecond: round((config.runs / wallMs) * 1000),
    statusCounts: byStatus,
    submitLatencyMs: summarize(results.map((r) => r.submitMs)),
    endToEndLatencyMs: summarize(results.map((r) => r.e2eMs)),
    approvalWaitMs: summarize(results.map((r) => r.approvalWaitMs)),
    stepDurationMs: stepSummary,
    observedRetryEvents: retryEvents,
    observedLeaseExpiredEvents: leaseEvents,
    approvalStepsSkipped: skippedApprovals,
    serverStatsDelta: before && after ? {
      runs: after.runsTotal - before.runsTotal,
      retries: after.stepRetries - before.stepRetries,
      leaseRecoveries: after.leaseRecoveries - before.leaseRecoveries,
      refunds: after.refundsInLedger - before.refundsInLedger,
      llmPromptTokens: after.llmPromptTokens - before.llmPromptTokens,
      llmCompletionTokens: after.llmCompletionTokens - before.llmCompletionTokens,
      llmCostMicros: after.llmCostMicros - before.llmCostMicros
    } : null,
    failures: results.filter((r) => r.status !== "SUCCEEDED").map((r) => ({ index: r.index, status: r.status, error: r.error || r.runError }))
  };

  console.log("");
  console.log(`wall time            ${summary.wallSeconds} s`);
  console.log(`throughput           ${summary.throughputRunsPerSecond} runs/s (end-to-end)`);
  console.log(`status counts        ${JSON.stringify(byStatus)}`);
  console.log(`submit latency (ms)  p50=${summary.submitLatencyMs.p50} p95=${summary.submitLatencyMs.p95} p99=${summary.submitLatencyMs.p99} max=${summary.submitLatencyMs.max}`);
  console.log(`end-to-end (ms)      p50=${summary.endToEndLatencyMs.p50} p95=${summary.endToEndLatencyMs.p95} p99=${summary.endToEndLatencyMs.p99} max=${summary.endToEndLatencyMs.max}`);
  if (config.scenario === "approval") {
    console.log(`approval wait (ms)   p50=${summary.approvalWaitMs.p50} p95=${summary.approvalWaitMs.p95} mean=${summary.approvalWaitMs.mean}`);
  }
  console.log("step durations (ms, server-reported):");
  for (const [key, s] of Object.entries(stepSummary)) {
    if (!s.n) continue; // e.g. approval in the auto scenario is skipped, not executed
    console.log(`  ${key.padEnd(13)} n=${s.n} p50=${s.p50} p95=${s.p95} p99=${s.p99} max=${s.max}`);
  }
  console.log(`retries observed=${retryEvents} lease-expired events=${leaseEvents} approval steps skipped=${skippedApprovals}`);
  if (summary.serverStatsDelta) {
    console.log(`server delta: ${JSON.stringify(summary.serverStatsDelta)}`);
  }
  if (summary.failures.length) {
    console.log(`FAILURES: ${JSON.stringify(summary.failures.slice(0, 5))}`);
  }

  if (config.out) {
    const outPath = resolve(config.out);
    mkdirSync(dirname(outPath), { recursive: true });
    writeFileSync(outPath, JSON.stringify(summary, null, 2));
    console.log(`raw results written to ${config.out}`);
  }

  if (Object.keys(byStatus).some((status) => status !== "SUCCEEDED")) {
    process.exitCode = 1;
  }
}

main().catch((e) => {
  console.error("load test failed:", e.message);
  process.exitCode = 1;
});
