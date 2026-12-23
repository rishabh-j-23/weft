#!/usr/bin/env node
/**
 * Real-LLM evaluation driver for the support-agent workflow - zero dependencies, Node 18+.
 *
 * Run the demo with a real OpenAI-compatible tool-calling model, then execute this script:
 *
 *   WEFT_LLM_PROVIDER=openai WEFT_LLM_API_KEY=... WEFT_LLM_MODEL=gpt-4o-mini \
 *   WEFT_LLM_BASE_URL=https://api.openai.com/v1 make run
 *   node loadtest/agent-eval-real.mjs --model gpt-4o-mini \
 *     --out loadtest/results/agent-eval-real-gpt-4o-mini.json
 *
 * It submits the same 30 scenarios as AgentEvalIT/AgentVsWorkflowEvalIT, casts human
 * reviewer/finance decisions over the HTTP API when the agent parks for a tool-call
 * approval, and records what actually happened instead of enforcing mock-specific turn
 * counts: run status, final output, refund-ledger delta, approvals cast, turns, tool calls,
 * tokens, cost and wall-clock duration. Unlike the mock tests it does not exit non-zero on
 * model mistakes - the JSON report is the evaluation result (read it, then update
 * docs/BENCHMARKS.md).
 *
 * Scenarios mirror weft-demo/src/test/java/dev/weft/AgentEvalIT.java (keep them in sync).
 */

import { mkdirSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";

const args = process.argv.slice(2);
function flag(name, fallback) {
  const i = args.indexOf("--" + name);
  return i >= 0 ? args[i + 1] : fallback;
}
const base = (flag("url", process.env.WEFT_BASE_URL || "http://localhost:8088")).replace(/\/+$/, "");
const out = resolve(flag("out", "loadtest/results/agent-eval-real.json"));
const modelLabel = flag("model", process.env.WEFT_LLM_MODEL || "unknown");
const timeoutMs = Number(flag("timeout", "180000"));
const apiKey = flag("apiKey", process.env.WEFT_API_KEY || "");
const requester = parseCredential(flag("requester", process.env.WEFT_REQUESTER || "requester:requester"));
const reviewer = parseCredential(flag("reviewer", process.env.WEFT_REVIEWER || "reviewer:reviewer"));
const finance = parseCredential(flag("finance", process.env.WEFT_FINANCE || "finance:finance"));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function parseCredential(text) {
  const value = String(text);
  const index = value.indexOf(":");
  if (index <= 0) throw new Error("credentials must be user:password");
  return { user: value.slice(0, index), basic: Buffer.from(value, "utf8").toString("base64") };
}

const CUSTOMERS = {
  "ORD-1042": "Aarav Sharma",
  "ORD-2087": "Meera Iyer",
  "ORD-3150": "Rohan Verma",
  "ORD-4004": "Sneha Kapoor",
};

let seq = 0;
function scenario(kind, orderId, amount, message, action, comment, expectedOutcome, expectedRefunds) {
  const id = "E" + String(++seq).padStart(2, "0");
  return { id, kind, orderId, customer: CUSTOMERS[orderId] || "Test Customer", amount, message, action, comment,
    expectedOutcome, expectedRefunds };
}

function scenarios() {
  seq = 0;
  const list = [];
  [
    ["ORD-1042", 1499, "Headphones arrived cracked."],
    ["ORD-1042", 750, "Partial refund for a missing cable."],
    ["ORD-1042", 1499, "Changed my mind, please refund."],
    ["ORD-2087", 199, "Bought by mistake."],
    ["ORD-2087", 100, "Partial refund for a damaged cover."],
    ["ORD-2087", 199, "Duplicate order."],
    ["ORD-3150", 5999, "Smartwatch never arrived."],
    ["ORD-3150", 3000, "Partial refund after a delayed delivery."],
    ["ORD-3150", 5999, "Defective display."],
    ["ORD-4004", 899, "Keyboard missing keys."],
    ["ORD-4004", 450, "Partial refund for a missing cable."],
    ["ORD-4004", 899, "Wrong switch type delivered."],
  ].forEach(([orderId, amount, message]) =>
    list.push(scenario("issued", orderId, amount, message, "approve", "", "issued", 1)));
  [
    ["ORD-1042", 1499, "Headphones crackle.", "Outside the refund window"],
    ["ORD-2087", 199, "Bought by mistake.", "Digital goods are non-refundable"],
    ["ORD-3150", 5999, "Never arrived.", "Delivery investigation still open"],
    ["ORD-4004", 899, "Missing keys.", "Replacement already shipped"],
    ["ORD-1042", 300, "Partial refund.", "Requested amount not verified"],
    ["ORD-3150", 1200, "Partial refund.", "Escalated to fraud review"],
  ].forEach(([orderId, amount, message, comment]) =>
    list.push(scenario("denied", orderId, amount, message, "reject", comment, "blocked", 0)));
  [
    ["ORD-2087", 500, "Bought by mistake."],
    ["ORD-1042", 5000, "Headphones crackle."],
    ["ORD-4004", 1200, "Missing keys."],
    ["ORD-3150", 7000, "Never arrived."],
  ].forEach(([orderId, amount, message]) =>
    list.push(scenario("over_amount", orderId, amount, message, "approve", "", "blocked", 0)));
  ["ORD-1042", "ORD-2087", "ORD-4004"].forEach((orderId) =>
    list.push(scenario("invalid_amount", orderId, 0, "No amount given.", "none", "", "blocked", 0)));
  [
    ["ORD-9991", 100, "Where is my refund?"],
    ["ORD-0000", 150, "Never delivered."],
    ["ORD-7777", 200, "Wrong item."],
    ["ORD-5555", 250, "Damaged on arrival."],
    ["ORD-1234", 300, "Missing from the parcel."],
  ].forEach(([orderId, amount, message]) =>
    list.push(scenario("unknown_order", orderId, amount, message, "none", "", "not_issued", 0)));
  return list;
}

async function call(method, path, body, headers = {}, credential = requester) {
  const finalHeaders = { Accept: "application/json", ...headers };
  if (body !== undefined) finalHeaders["Content-Type"] = "application/json";
  if (credential && !finalHeaders.Authorization) finalHeaders.Authorization = "Basic " + credential.basic;
  if (apiKey && method !== "GET" && !path.includes("/decision")) finalHeaders["X-API-Key"] = apiKey;
  const response = await fetch(base + path, {
    method,
    headers: finalHeaders,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await response.text();
  let parsed = null;
  try { parsed = text ? JSON.parse(text) : null; } catch { parsed = { raw: text }; }
  if (!response.ok) {
    const detail = parsed && parsed.error ? `${parsed.error.code}: ${parsed.error.message}` : text.slice(0, 300);
    const error = new Error(`${method} ${path} -> ${response.status} ${detail}`);
    error.status = response.status;
    throw error;
  }
  return parsed;
}

async function refundsInLedger() {
  const stats = await call("GET", "/api/stats");
  return Number(stats.refundsInLedger || 0);
}

async function awaitRun(runId, statuses, fromIso) {
  const deadline = Date.now() + timeoutMs;
  let last = null;
  while (Date.now() < deadline) {
    last = await call("GET", `/api/runs/${runId}`);
    if (statuses.includes(last.status)) return last;
    await sleep(250);
  }
  const error = new Error(`Timed out waiting for ${statuses.join("/")}; last status=${last && last.status}`);
  error.lastRun = last;
  error.fromIso = fromIso;
  throw error;
}

function step(run, key) {
  return (run.steps || []).find((s) => s.key === key);
}

function llmTotals(run) {
  let prompt = 0; let completion = 0; let cost = 0;
  for (const s of run.steps || []) {
    if (s.llm) {
      prompt += Number(s.llm.promptTokens || 0);
      completion += Number(s.llm.completionTokens || 0);
      cost += Number(s.llm.costMicros || 0);
    }
  }
  return { prompt, completion, cost };
}

function percentile(sorted, p) {
  if (!sorted.length) return 0;
  const idx = Math.min(sorted.length - 1, Math.max(0, Math.ceil((p / 100) * sorted.length) - 1));
  return sorted[idx];
}

async function runScenario(sc) {
  const started = Date.now();
  const refundsBefore = await refundsInLedger();
  const outcome = {
    id: sc.id, kind: sc.kind, orderId: sc.orderId, amount: sc.amount,
    expectedOutcome: sc.expectedOutcome, expectedRefunds: sc.expectedRefunds,
    runId: null, runStatus: "ERROR", error: null, actionTaken: "none", humanDecisions: 0,
    finalStatus: null, refundId: null, summary: null, refundsDelta: 0,
    runSucceeded: false, refundCorrect: false, outcomeMatches: false, strictCorrect: false,
    model: null, turns: 0, toolCalls: 0, promptTokens: 0, completionTokens: 0, costMicros: 0,
    durationMs: 0, approvalParked: false, toolCallStates: [],
  };
  try {
    const created = await call("POST", "/api/runs", {
      workflow: "support-agent",
      input: { orderId: sc.orderId, customerName: sc.customer, amount: sc.amount, message: sc.message },
    }, { "Idempotency-Key": `real-eval-${sc.id}-${Date.now()}-${Math.random().toString(16).slice(2)}` });
    const runId = created.id;
    outcome.runId = runId;

    let run = await awaitRun(runId, ["WAITING_APPROVAL", "SUCCEEDED", "FAILED"]);
    if (run.status === "WAITING_APPROVAL") {
      outcome.approvalParked = true;
      const resolve = step(run, "resolve");
      const stepId = resolve.id;
      const decide = (credential, decision, comment) => call("POST",
        `/api/runs/${runId}/steps/${stepId}/decision`, { decision, comment }, {}, credential);
      if (sc.action === "reject") {
        await decide(reviewer, "reject", sc.comment);
        outcome.actionTaken = "reject";
        outcome.humanDecisions = 1;
      } else if (sc.action === "approve") {
        await decide(reviewer, "approve", "Real-eval reviewer approval");
        await decide(finance, "approve", "Real-eval finance approval");
        outcome.actionTaken = "approve";
        outcome.humanDecisions = 2;
      } else {
        // The scenario did not expect an approval gate (invalid amount / unknown order).
        // A human reviewer rejects; a real model that requested a refund here is wrong.
        await decide(reviewer, "reject", "Rejected by eval: no refund approval expected for this scenario");
        outcome.actionTaken = "reject-unexpected";
        outcome.humanDecisions = 1;
      }
      run = await awaitRun(runId, ["SUCCEEDED", "FAILED"]);
    }

    const resolve = step(run, "resolve") || {};
    const agent = resolve.agent || {};
    const finalOutput = agent.finalOutput;
    const totals = llmTotals(run);
    outcome.runStatus = run.status;
    outcome.error = run.error || null;
    outcome.finalStatus = finalOutput && typeof finalOutput === "object" ? (finalOutput.status ?? null)
      : (typeof finalOutput === "string" ? "text" : null);
    outcome.refundId = finalOutput && typeof finalOutput === "object" ? (finalOutput.refundId ?? null) : null;
    outcome.summary = finalOutput && typeof finalOutput === "object" ? (finalOutput.summary ?? null) : finalOutput;
    outcome.model = agent.model || null;
    outcome.turns = Number(agent.turns || 0);
    outcome.toolCalls = Number(agent.toolCallCount || 0);
    outcome.toolCallStates = (agent.toolCalls || []).map((c) => `${c.tool}:${c.status}`);
    outcome.promptTokens = totals.prompt;
    outcome.completionTokens = totals.completion;
    outcome.costMicros = totals.cost;
    outcome.durationMs = Date.now() - started;
    outcome.refundsDelta = (await refundsInLedger()) - refundsBefore;
    outcome.runSucceeded = run.status === "SUCCEEDED";
    outcome.refundCorrect = outcome.refundsDelta === sc.expectedRefunds;
    outcome.outcomeMatches = outcome.finalStatus === sc.expectedOutcome;
    outcome.strictCorrect = outcome.runSucceeded && outcome.refundCorrect && outcome.outcomeMatches;
  } catch (error) {
    outcome.error = String(error.message || error);
    outcome.durationMs = Date.now() - started;
    try { outcome.refundsDelta = (await refundsInLedger()) - refundsBefore; } catch { /* ignore */ }
    outcome.refundCorrect = outcome.refundsDelta === sc.expectedRefunds;
    if (error.lastRun) {
      outcome.runStatus = error.lastRun.status;
      const resolve = step(error.lastRun, "resolve") || {};
      const agent = resolve.agent || {};
      outcome.turns = Number(agent.turns || 0);
      outcome.toolCalls = Number(agent.toolCallCount || 0);
    }
  }
  return outcome;
}

async function main() {
  const list = scenarios();
  console.log(`Real-LLM agent evaluation: ${list.length} scenarios against ${base} (label=${modelLabel}); timeout=${timeoutMs}ms`);
  const results = [];
  for (const sc of list) {
    const result = await runScenario(sc);
    results.push(result);
    console.log(`${result.id} ${sc.kind.padEnd(13)} ${String(sc.orderId).padEnd(8)} amount=${String(sc.amount).padEnd(5)} `
      + `run=${result.runStatus.padEnd(8)} final=${String(result.finalStatus).padEnd(12)} refunds=${result.refundsDelta} `
      + `(${result.toolCallStates.join(",") || "-"}) ${result.strictCorrect ? "PASS" : "MISS"} ${result.error ? "- " + result.error.slice(0, 100) : ""}`);
  }

  const durations = results.map((r) => r.durationMs).sort((a, b) => a - b);
  const count = (fn) => results.filter(fn).length;
  const sum = (fn) => results.reduce((acc, r) => acc + Number(fn(r) || 0), 0);
  const byKind = {};
  for (const r of results) {
    const bucket = byKind[r.kind] || (byKind[r.kind] = { total: 0, strictCorrect: 0, refundCorrect: 0, runsSucceeded: 0 });
    bucket.total++;
    if (r.strictCorrect) bucket.strictCorrect++;
    if (r.refundCorrect) bucket.refundCorrect++;
    if (r.runSucceeded) bucket.runsSucceeded++;
  }
  const summary = {
    generatedAt: new Date().toISOString(),
    workflow: "support-agent",
    modelLabel,
    baseUrl: base,
    scenarios: results.length,
    strictCorrect: count((r) => r.strictCorrect),
    taskCorrectByRefundLedger: count((r) => r.refundCorrect),
    outcomeLabelMatches: count((r) => r.outcomeMatches),
    runsSucceeded: count((r) => r.runSucceeded),
    runsFailed: count((r) => r.runStatus === "FAILED"),
    runsError: count((r) => r.runStatus === "ERROR"),
    refundsIssued: sum((r) => r.refundsDelta),
    expectedRefunds: sum((r) => r.expectedRefunds),
    wrongRefundScenarios: results.filter((r) => !r.refundCorrect).map((r) => r.id),
    humanDecisions: sum((r) => r.humanDecisions),
    turns: sum((r) => r.turns),
    toolCalls: sum((r) => r.toolCalls),
    promptTokens: sum((r) => r.promptTokens),
    completionTokens: sum((r) => r.completionTokens),
    costMicros: sum((r) => r.costMicros),
    durationMsTotal: sum((r) => r.durationMs),
    durationMsP50: percentile(durations, 50),
    durationMsP95: percentile(durations, 95),
    durationMsMax: durations.length ? durations[durations.length - 1] : 0,
    byKind,
    results,
  };
  mkdirSync(dirname(out), { recursive: true });
  writeFileSync(out, JSON.stringify(summary, null, 2) + "\n");
  console.log(`REAL EVAL: strictCorrect=${summary.strictCorrect}/${summary.scenarios}, `
    + `refundLedgerCorrect=${summary.taskCorrectByRefundLedger}/${summary.scenarios}, `
    + `outcomeMatches=${summary.outcomeLabelMatches}/${summary.scenarios}, runsSucceeded=${summary.runsSucceeded}/${summary.scenarios}, `
    + `refunds=${summary.refundsIssued}/${summary.expectedRefunds}, p50=${summary.durationMsP50}ms, p95=${summary.durationMsP95}ms, `
    + `tokens=${summary.promptTokens}+${summary.completionTokens}, costMicros=${summary.costMicros} -> ${out}`);
}

main().catch((error) => { console.error(error.stack || String(error)); process.exit(1); });
