#!/usr/bin/env node
/**
 * Live crash/recovery experiment for the durable support-agent workflow - Node 18+.
 *
 * Like loadtest/chaos.mjs, this script only talks to the public HTTP API. Killing and
 * restarting the app is done by the operator between subcommands; nothing inside the
 * app coordinates recovery.
 *
 *   node loadtest/agent-chaos.mjs start-waiting
 *   <docker kill weft-app; docker start weft-app  (or kill/start the local JVM)>
 *   node loadtest/agent-chaos.mjs resume-approval   # reviewer + finance approve the parked tool call
 *   node loadtest/agent-chaos.mjs deny-after-restart # alternative: reject after restart
 *
 * State is stored in loadtest/results/agent-chaos-state.json between invocations.
 */

import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";

const args = process.argv.slice(2);
const command = args[0];
const flags = parseFlags(args.slice(1));
const base = (flags.url || process.env.WEFT_BASE_URL || "http://localhost:8088").replace(/\/+$/, "");
const apiKey = flags.apiKey || process.env.WEFT_API_KEY || "";
const statePath = resolve(flags.state || "loadtest/results/agent-chaos-state.json");
const requester = parseCredential(`${flags.user || process.env.WEFT_USER || "requester"}:${flags.password || process.env.WEFT_PASSWORD || flags.user || "requester"}`);
const reviewer = parseCredential(flags.reviewer || process.env.WEFT_REVIEWER || "reviewer:reviewer");
const finance = parseCredential(flags.finance || process.env.WEFT_FINANCE || "finance:finance");
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function parseCredential(text) {
  const value = String(text);
  const index = value.indexOf(":");
  if (index <= 0) throw new Error("credentials must be given as user:password");
  return { user: value.slice(0, index), basic: Buffer.from(value, "utf8").toString("base64") };
}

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

async function call(method, path, body, headers = {}, credential = requester) {
  const finalHeaders = { Accept: "application/json", ...headers };
  if (body !== undefined) finalHeaders["Content-Type"] = "application/json";
  if (credential && !finalHeaders.Authorization) finalHeaders.Authorization = "Basic " + credential.basic;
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
  throw new Error(`Timed out waiting for ${label}; last state: ${JSON.stringify(last && {
    status: last.status,
    steps: last.steps.map((s) => [s.key, s.status])
  })}`);
}

async function refundsInLedger() {
  const stats = await call("GET", "/api/stats");
  return Number(stats.refundsInLedger || 0);
}

function resolveStep(run) {
  return run.steps.find((s) => s.key === "resolve");
}

function toolCalls(run) {
  return (resolveStep(run).agent || {}).toolCalls || [];
}

function summarize(run) {
  const resolveStepView = resolveStep(run);
  const agent = resolveStepView.agent || {};
  return {
    runId: run.id,
    status: run.status,
    elapsedMs: run.durationMs,
    resolveStatus: resolveStepView.status,
    agentStatus: agent.status,
    stopReason: agent.stopReason,
    turns: agent.turns,
    toolCallCount: agent.toolCallCount,
    finalOutput: agent.finalOutput ?? null,
    toolCalls: (agent.toolCalls || []).map((c) => ({
      tool: c.tool,
      toolCallId: c.toolCallId,
      idempotencyKey: c.idempotencyKey,
      status: c.status,
      approvedBy: c.approvedBy ?? null,
      error: c.error ?? null,
      result: c.result ?? null
    })),
    replyStatus: (run.steps.find((s) => s.key === "reply") || {}).status || null,
    eventTypes: (run.events || []).map((e) => e.type)
  };
}

async function startWaiting() {
  const before = await refundsInLedger();
  const run = await call("POST", "/api/runs", {
    workflow: "support-agent",
    input: {
      orderId: "ORD-2087",
      customerName: "Meera Iyer",
      amount: 199,
      message: "Bought by mistake, please refund."
    }
  }, { "Idempotency-Key": `agent-chaos-wait-${Date.now()}` });
  const waiting = await waitFor(run.id, (r) => r.status === "WAITING_APPROVAL" || r.status === "FAILED", 20000, "WAITING_APPROVAL");
  if (waiting.status !== "WAITING_APPROVAL") throw new Error(`Expected WAITING_APPROVAL, got ${waiting.status}`);
  const step = resolveStep(waiting);
  const agent = step.agent || {};
  const pending = (agent.toolCalls || []).find((c) => c.toolCallId === agent.pendingToolCallId);
  const state = loadState();
  state.agentWaitingRunId = waiting.id;
  state.agentStepId = step.id;
  state.pendingToolCallId = agent.pendingToolCallId;
  state.pendingTool = pending ? pending.tool : null;
  state.idempotencyKey = pending ? pending.idempotencyKey : null;
  state.refundsBefore = before;
  saveState(state);
  console.log(JSON.stringify({
    runId: waiting.id,
    status: waiting.status,
    resolveStepId: step.id,
    pendingToolCallId: agent.pendingToolCallId,
    pendingTool: pending ? pending.tool : null,
    idempotencyKey: pending ? pending.idempotencyKey : null,
    refundsBefore: before,
    turns: agent.turns,
    toolCalls: (agent.toolCalls || []).map((c) => `${c.tool}:${c.status}`)
  }, null, 2));
}

async function afterRestart() {
  const state = loadState();
  if (!state.agentWaitingRunId) throw new Error("No agentWaitingRunId in state; run start-waiting first");
  const before = await call("GET", `/api/runs/${state.agentWaitingRunId}`);
  const step = resolveStep(before);
  const agent = step.agent || {};
  console.log(JSON.stringify({
    afterRestart: {
      runId: before.id,
      status: before.status,
      resolveStatus: step.status,
      agentStatus: agent.status,
      pendingToolCallId: agent.pendingToolCallId,
      samePendingTool: agent.pendingToolCallId === state.pendingToolCallId,
      refundsInLedger: await refundsInLedger()
    }
  }, null, 2));
  if (before.status !== "WAITING_APPROVAL") throw new Error(`Expected the run to still be WAITING_APPROVAL after restart, got ${before.status}`);
  if (agent.pendingToolCallId !== state.pendingToolCallId) throw new Error("Pending tool call changed across restart");
  return state;
}

async function resumeApproval() {
  const state = await afterRestart();
  const runId = state.agentWaitingRunId;
  const stepId = state.agentStepId;
  const before = state.refundsBefore ?? (await refundsInLedger());
  const first = await call("POST", `/api/runs/${runId}/steps/${stepId}/decision`,
      { decision: "approve", comment: "Reviewer approved after restart" }, {}, reviewer);
  if (first.status !== "WAITING_APPROVAL") throw new Error(`First vote should keep WAITING_APPROVAL, got ${first.status}`);
  const second = await call("POST", `/api/runs/${runId}/steps/${stepId}/decision`,
      { decision: "approve", comment: "Finance approved after restart" }, {}, finance);
  const done = await waitFor(runId, (r) => r.status === "SUCCEEDED" || r.status === "FAILED", 20000, "terminal state");
  const after = await refundsInLedger();
  const summary = summarize(done);
  const agent = resolveStep(done).agent || {};
  const refundCall = (agent.toolCalls || []).find((c) => c.tool === "issue_refund_for_order");
  const refundId = agent.finalOutput ? agent.finalOutput.refundId : "";
  const checks = {
    runSucceeded: done.status === "SUCCEEDED",
    outputIssued: Boolean(agent.finalOutput && agent.finalOutput.status === "issued"),
    refundToolSucceeded: Boolean(refundCall && refundCall.status === "SUCCEEDED"),
    refundIdMatchesTool: Boolean(refundCall && refundCall.result && refundCall.result.refundId === refundId),
    idempotencyKeyStable: Boolean(refundCall && refundCall.idempotencyKey === state.idempotencyKey),
    exactlyOneNewRefund: after === before + 1,
    replySucceeded: summary.replyStatus === "SUCCEEDED"
  };
  const passed = Object.values(checks).every(Boolean);
  const output = { passed, checks, refundsBefore: before, refundsAfter: after, summary };
  saveState({ ...state, lastResult: output });
  console.log(JSON.stringify(output, null, 2));
  if (!passed) process.exit(1);
}

async function denyAfterRestart() {
  const state = await afterRestart();
  const runId = state.agentWaitingRunId;
  const stepId = state.agentStepId;
  const before = state.refundsBefore ?? (await refundsInLedger());
  await call("POST", `/api/runs/${runId}/steps/${stepId}/decision`,
      { decision: "reject", comment: "Denied after restart: outside refund window" }, {}, reviewer);
  const done = await waitFor(runId, (r) => r.status === "SUCCEEDED" || r.status === "FAILED", 20000, "terminal state");
  const after = await refundsInLedger();
  const summary = summarize(done);
  const agent = resolveStep(done).agent || {};
  const refundCall = (agent.toolCalls || []).find((c) => c.tool === "issue_refund_for_order");
  const checks = {
    runSucceeded: done.status === "SUCCEEDED",
    outputBlocked: Boolean(agent.finalOutput && agent.finalOutput.status === "blocked"),
    emptyRefundId: Boolean(agent.finalOutput && agent.finalOutput.refundId === ""),
    refundToolDenied: Boolean(refundCall && refundCall.status === "DENIED"),
    noNewRefund: after === before,
    replySucceeded: summary.replyStatus === "SUCCEEDED"
  };
  const passed = Object.values(checks).every(Boolean);
  const output = { passed, checks, refundsBefore: before, refundsAfter: after, summary };
  saveState({ ...state, lastResult: output });
  console.log(JSON.stringify(output, null, 2));
  if (!passed) process.exit(1);
}

async function status() {
  const state = loadState();
  if (!state.agentWaitingRunId) throw new Error("No agentWaitingRunId in state; run start-waiting first");
  const run = await call("GET", `/api/runs/${state.agentWaitingRunId}`);
  console.log(JSON.stringify(summarize(run), null, 2));
}

const commands = { "start-waiting": startWaiting, "resume-approval": resumeApproval, "deny-after-restart": denyAfterRestart, status };
const handler = commands[command];
if (!handler) {
  console.error("usage: node loadtest/agent-chaos.mjs <start-waiting|resume-approval|deny-after-restart|status> [--url http://localhost:8088]");
  process.exit(2);
}
handler().catch((error) => { console.error(error.stack || String(error)); process.exit(1); });
