/* weft dashboard — dependency-free vanilla JS. Polls the JSON API and renders. */
(() => {
    "use strict";

    const WORKFLOW = "refund-triage";
    const POLL_MS = 1200;

    const MESSAGES = {
        "ORD-1042": "The headphones I received have a crackling sound in the left ear. I would like a refund.",
        "ORD-2087": "I bought the Python course by mistake and have not started it. Please refund the amount.",
        "ORD-3150": "The smartwatch battery dies in four hours. I want my money back or I will post about this on social media and contact my lawyer.",
        "ORD-4004": "The keyboard switches are not what I ordered. I am requesting a refund."
    };

    function toBasic(user, pass) {
        return btoa(unescape(encodeURIComponent(user + ":" + pass)));
    }

    function loadAuth() {
        try {
            const saved = JSON.parse(localStorage.getItem("weft.auth") || "null");
            if (saved && saved.username && saved.password) {
                return { username: saved.username, password: saved.password, basic: toBasic(saved.username, saved.password) };
            }
        } catch (e) { /* ignore corrupt local storage */ }
        return null;
    }

    const state = {
        orders: [],
        scenario: null,
        ordersLoaded: false,
        runs: [],
        selectedRunId: null,
        filter: "",
        detail: null,
        detailSignature: "",
        drafts: {},
        launching: false,
        deciding: false,
        auth: loadAuth()
    };

    const $ = (id) => document.getElementById(id);

    /* ---------------- helpers ---------------- */

    function esc(value) {
        return String(value == null ? "" : value)
            .replace(/&/g, "&amp;")
            .replace(/</g, "&lt;")
            .replace(/>/g, "&gt;")
            .replace(/"/g, "&quot;")
            .replace(/'/g, "&#39;");
    }

    function money(value) {
        const n = Number(value);
        if (!Number.isFinite(n)) return esc(value);
        return "INR " + n.toLocaleString("en-IN", { maximumFractionDigits: 2 });
    }

    function fmtDuration(ms) {
        if (ms == null) return "–";
        if (ms < 1000) return Math.round(ms) + " ms";
        if (ms < 60000) return (ms / 1000).toFixed(2) + " s";
        const m = Math.floor(ms / 60000);
        const s = Math.round((ms % 60000) / 1000);
        return m + "m " + s + "s";
    }

    function ago(iso) {
        if (!iso) return "–";
        const then = new Date(iso).getTime();
        if (Number.isNaN(then)) return "–";
        const diff = Math.max(0, Date.now() - then);
        if (diff < 4000) return "just now";
        if (diff < 60000) return Math.round(diff / 1000) + "s ago";
        if (diff < 3600000) return Math.round(diff / 60000) + "m ago";
        if (diff < 86400000) return Math.round(diff / 3600000) + "h ago";
        return new Date(iso).toLocaleDateString();
    }

    function clock(iso) {
        if (!iso) return "";
        const d = new Date(iso);
        return Number.isNaN(d.getTime()) ? "" : d.toLocaleTimeString([], { hour12: false });
    }

    function titleCase(value) {
        return String(value || "").toLowerCase().replace(/(^|[_\s])([a-z])/g, (_, sep, ch) => (sep ? " " : "") + ch.toUpperCase());
    }

    function shortId(id) {
        return String(id || "").slice(0, 8);
    }

    function pretty(value) {
        if (typeof value === "string") return value;
        try {
            return JSON.stringify(value, null, 2);
        } catch (e) {
            return String(value);
        }
    }

    let toastTimer = null;
    function toast(message, isError) {
        const el = $("toast");
        el.textContent = message;
        el.classList.toggle("error", !!isError);
        el.classList.add("show");
        clearTimeout(toastTimer);
        toastTimer = setTimeout(() => el.classList.remove("show"), 3600);
    }

    async function api(path, options) {
        const opts = Object.assign({ headers: {} }, options || {});
        opts.headers = Object.assign({ Accept: "application/json", "X-Requested-With": "XMLHttpRequest" }, opts.headers);
        if (opts.body) opts.headers["Content-Type"] = "application/json";
        if (state.auth) opts.headers.Authorization = "Basic " + state.auth.basic;
        const response = await fetch(path, opts);
        let body = null;
        const text = await response.text();
        if (text) {
            try { body = JSON.parse(text); } catch (e) { body = { raw: text }; }
        }
        if (!response.ok) {
            if (response.status === 401) {
                throw new Error("Sign in is required — use the Sign in button with a demo account.");
            }
            const message = body && body.error && body.error.message ? body.error.message : "Request failed (" + response.status + ")";
            throw new Error(message);
        }
        return body;
    }

    /* ---------------- scenarios + workflow ---------------- */

    function defaultScenario() {
        const withId = state.orders.find((o) => o.orderId === "ORD-1042") || state.orders[0];
        return withId ? withId.orderId : null;
    }

    function currentOrder() {
        return state.orders.find((o) => o.orderId === state.scenario) || null;
    }

    function renderScenarios() {
        const container = $("scenarios");
        container.innerHTML = state.orders.map((order) => {
            const active = order.orderId === state.scenario ? " active" : "";
            return `<button type="button" class="scenario${active}" data-order="${esc(order.orderId)}" role="radio" aria-checked="${active ? "true" : "false"}">
                <span class="s-name">${esc(order.customerName)}</span>
                <span class="s-meta"><span>${esc(order.orderId)}</span><span class="s-amount">₹${Number(order.amount).toLocaleString("en-IN")}</span></span>
            </button>`;
        }).join("");
    }

    function selectScenario(orderId) {
        state.scenario = orderId;
        const order = currentOrder();
        $("message").value = order ? (MESSAGES[orderId] || "Please refund order " + orderId + ".") : "";
        renderScenarios();
        updateLaunchHint();
    }

    function updateLaunchHint() {
        const order = currentOrder();
        const amount = order ? Number(order.amount) : 0;
        const fault = $("fault").checked;
        const parts = [];
        if (amount > 250) parts.push("amount > INR 250 → human approval step will pause the run");
        else parts.push("amount ≤ INR 250 → approval step is skipped automatically");
        if (fault) parts.push("CRM lookup fails twice, retried with backoff");
        $("launchHint").textContent = parts.join(" · ") + ".";
    }

    async function loadOrders() {
        try {
            state.orders = await api("/api/demo/orders");
        } catch (e) {
            state.orders = [];
        }
        state.ordersLoaded = true;
        if (!state.scenario) selectScenario(defaultScenario());
        else renderScenarios();
    }

    async function loadWorkflow() {
        try {
            const wf = await api("/api/workflows/" + WORKFLOW);
            const steps = wf.steps || [];
            $("wfSteps").innerHTML = steps.map((step, i) => `
                <li>
                    <span class="wf-num">${i + 1}</span>
                    <div>
                        <div class="wf-key"><span class="type-badge type-${esc(step.type)}">${esc(step.type)}</span>${esc(step.key)}</div>
                        <div class="wf-desc">${esc(step.name || "")}</div>
                        ${step.when ? `<div class="wf-cond">when ${esc(step.when)}</div>` : ""}
                    </div>
                </li>`).join("");
        } catch (e) {
            $("wfSteps").innerHTML = `<li><div class="wf-desc">Could not load workflow: ${esc(e.message)}</div></li>`;
        }
    }

    /* ---------------- login ---------------- */

    function syncAuthUi() {
        const label = $("accountLabel");
        if (label) label.textContent = state.auth ? "Signed in: " + state.auth.username : "Sign in";
        const btn = $("accountBtn");
        if (btn) btn.classList.toggle("has-key", !!state.auth);
        const out = $("logoutBtn");
        if (out) out.hidden = !state.auth;
    }

    function showLogin(message) {
        const overlay = $("loginOverlay");
        if (!overlay) return;
        overlay.hidden = false;
        $("loginUser").value = state.auth ? state.auth.username : "requester";
        $("loginPass").value = state.auth ? state.auth.password : "requester";
        $("loginError").textContent = message || "";
        setTimeout(() => $("loginUser").focus(), 0);
    }

    function hideLogin() {
        const overlay = $("loginOverlay");
        if (overlay) overlay.hidden = true;
        if ($("loginError")) $("loginError").textContent = "";
    }

    async function verifyCredentials(username, password) {
        const basic = toBasic(username, password);
        const response = await fetch("/api/stats", { headers: { Accept: "application/json", "X-Requested-With": "XMLHttpRequest", Authorization: "Basic " + basic } });
        if (response.status === 401) throw new Error("Wrong username or password.");
        if (!response.ok) throw new Error("Sign in failed (" + response.status + ")");
        return basic;
    }

    async function signIn(username, password) {
        const basic = await verifyCredentials(username, password);
        state.auth = { username: username, password: password, basic: basic };
        localStorage.setItem("weft.auth", JSON.stringify({ username: username, password: password }));
        state.detailSignature = "";
        state.detail = null;
        syncAuthUi();
        hideLogin();
        await loadWorkflow();
        await refresh();
        toast("Signed in as " + username);
    }

    function signOut() {
        state.auth = null;
        localStorage.removeItem("weft.auth");
        state.detail = null;
        state.detailSignature = "";
        state.runs = [];
        state.selectedRunId = null;
        syncAuthUi();
        renderRuns();
        renderDetail();
        showLogin("Signed out. Sign in to continue.");
    }

    /* ---------------- stats + runs ---------------- */

    function renderStats(stats) {
        if (!stats) return;
        $("statRuns").textContent = stats.runsTotal;
        $("statSucceeded").textContent = (stats.runsByStatus && stats.runsByStatus.SUCCEEDED) || 0;
        $("statWaiting").textContent = (stats.runsByStatus && stats.runsByStatus.WAITING_APPROVAL) || 0;
        $("statFailed").textContent = (stats.runsByStatus && stats.runsByStatus.FAILED) || 0;
        $("statRetries").textContent = stats.stepRetries;
        $("statRecoveries").textContent = stats.leaseRecoveries;
        $("statRefunds").textContent = stats.refundsInLedger;
    }

    function runTitle(run) {
        const input = run.input || {};
        if (input.orderId) return input.orderId + (input.customerName ? " · " + input.customerName : "");
        return run.workflow || "run";
    }

    function runSubtitle(run) {
        const input = run.input || {};
        const bits = [];
        if (input.amount != null) bits.push(money(input.amount));
        if (input.fault && input.fault !== "none") bits.push("fault=" + input.fault);
        bits.push(run.workflow + " v" + run.workflowVersion);
        return bits.join(" · ");
    }

    function renderRuns() {
        const list = $("runsList");
        if (!state.runs.length) {
            list.innerHTML = `<div class="empty">${state.filter ? "No runs with this status." : "No runs yet. Launch one on the left."}</div>`;
            return;
        }
        list.innerHTML = state.runs.map((run) => {
            const selected = run.id === state.selectedRunId ? " selected" : "";
            const pulse = (run.status === "RUNNING" || run.status === "WAITING_APPROVAL") ? " pulse" : "";
            const step = run.currentStepKey ? "at " + run.currentStepKey : (run.status === "SUCCEEDED" ? "all steps done" : "");
            return `<button type="button" class="run-item${selected}" data-run-id="${esc(run.id)}">
                <div class="run-item-top">
                    <span class="run-item-title">${esc(runTitle(run))}</span>
                    <span class="pill ${esc(run.status)}${pulse}">${esc(run.status)}</span>
                </div>
                <div class="run-item-sub">${esc(runSubtitle(run))}</div>
                <div class="run-item-meta">
                    <span class="step-now">${esc(step)}</span>
                    <span>${esc(shortId(run.id))} · ${esc(fmtDuration(run.durationMs))} · ${esc(ago(run.createdAt))}</span>
                </div>
            </button>`;
        }).join("");
    }

    async function loadRuns() {
        const query = "/api/runs?limit=60" + (state.filter ? "&status=" + encodeURIComponent(state.filter) : "");
        try {
            state.runs = await api(query);
            renderRuns();
        } catch (e) {
            /* keep the previous list; the next poll will retry */
        }
    }

    /* ---------------- run detail ---------------- */

    function approvalVotes(decisions) {
        if (!decisions || !decisions.length) return "";
        return decisions.map((d) => `<div class="approval-vote ${esc(d.decision)}">
            <span class="vote-subject">${esc(d.subject)}</span>
            <span class="vote-decision">${d.decision === "approve" ? "approved" : "rejected"}</span>
            ${d.roles && d.roles.length ? `<span class="vote-roles">${esc(d.roles.join(", "))}</span>` : ""}
            ${d.comment ? `<span class="vote-comment">"${esc(d.comment)}"</span>` : ""}
        </div>`).join("");
    }

    function stepCard(step, run) {
        const status = step.status;
        let cls = "step-card";
        let pulse = "";
        if (status === "SUCCEEDED") cls += " is-succeeded";
        else if (status === "FAILED") cls += " is-failed";
        else if (status === "WAITING_APPROVAL") { cls += " is-waiting"; pulse = " pulse"; }
        else if (status === "SKIPPED") cls += " is-skipped";
        else if (status === "RUNNING" || status === "RETRY_SCHEDULED" || status === "QUEUED") { cls += " is-active"; pulse = " pulse"; }

        const duration = step.durationMs != null ? fmtDuration(step.durationMs) : "";
        const isReply = step.key === "reply";
        const decisions = step.approvalDecisions || [];
        const requiredApprovals = step.approvalsRequired || 1;
        const approvedVotes = decisions.filter((d) => d.decision === "approve").length;
        const eligibleRoles = (step.approverRoles || []).join(", ");

        let html = `<div class="${cls}">
            <div class="step-head">
                <span class="step-index">${String(step.index + 1).padStart(2, "0")}</span>
                <span class="step-key">${esc(step.key)}</span>
                <span class="type-badge type-${esc(step.type)}">${esc(step.type)}</span>
                <span class="step-name">${esc(step.name || "")}</span>
                <span class="pill ${esc(status)}${pulse}">${esc(status === "RETRY_SCHEDULED" ? "RETRYING" : status)}</span>
                ${duration ? `<span class="step-dur">${esc(duration)}</span>` : ""}
            </div>`;

        if (status === "WAITING_APPROVAL" && step.approvalPrompt) {
            const draft = state.drafts[step.id] || "";
            const disabled = state.deciding ? " disabled" : "";
            html += `<div class="approval-box">
                <div class="approval-label">Human decision required · ${approvedVotes} of ${requiredApprovals} approvals</div>
                <div class="approval-prompt">${esc(step.approvalPrompt)}</div>
                <div class="approval-expiry">expires ${esc(ago(step.approvalExpiresAt) === "just now" ? "soon" : "in " + remaining(step.approvalExpiresAt))} · attempt ${step.attempt} of ${step.maxAttempts}${eligibleRoles ? ` · eligible roles: <strong>${esc(eligibleRoles)}</strong>` : ""}</div>
                ${decisions.length ? `<div class="approval-votes">${approvalVotes(decisions)}</div>` : ""}
                <div class="approval-form">
                    <input type="text" maxlength="500" placeholder="Optional comment for the audit log" data-comment="${esc(step.id)}" value="${esc(draft)}">
                    <button type="button" class="reject-btn" data-decision="reject" data-step="${esc(step.id)}"${disabled}>Reject</button>
                    <button type="button" class="approve-btn" data-decision="approve" data-step="${esc(step.id)}"${disabled}>${requiredApprovals > 1 && approvedVotes < requiredApprovals ? "Approve (vote)" : "Approve &amp; resume"}</button>
                </div>
                <div class="approval-actor">Acting as <strong>${esc(state.auth ? state.auth.username : "not signed in")}</strong>. ${requiredApprovals > 1 ? `Distinct eligible approvers are required (${requiredApprovals}). ` : ""}Switch accounts with the header button.</div>
            </div>`;
        }

        if (step.approvedBy) {
            const approved = step.output && step.output.approved === true;
            const comment = step.output && step.output.comment ? ` - "${esc(step.output.comment)}"` : "";
            html += `<div class="approval-decided">${approved ? "Approved" : "Rejected"} by <strong>${esc(step.approvedBy)}</strong>${comment} · ${esc(ago(step.decidedAt))}</div>`;
        }
        if (decisions.length && status !== "WAITING_APPROVAL") {
            html += `<div class="approval-votes final">${approvalVotes(decisions)}</div>`;
        }

        if (step.attempts && step.attempts.length && status !== "SKIPPED" && step.type !== "approval") {
            html += `<div class="attempts">${step.attempts.map((a) => {
                const label = a.status === "LEASE_EXPIRED" ? "LEASE EXPIRED" : a.status;
                return `<span class="attempt-chip ${esc(a.status)}" title="${esc(a.error || "")}"><span class="dot"></span>#${a.attempt} ${esc(label)} · ${esc(fmtDuration(a.durationMs))}</span>`;
            }).join("")}</div>`;
        }

        if (step.error) {
            html += `<div class="step-error">${esc(step.error)}</div>`;
        }

        if (step.llm) {
            const costUsd = step.llm.costMicros != null ? "$" + (Number(step.llm.costMicros) / 1e6).toFixed(6) : "–";
            html += `<div class="llm-usage">
                <span>${esc(step.llm.model || "model")}</span>
                <span>${step.llm.promptTokens != null ? step.llm.promptTokens + " in" : ""}</span>
                <span>${step.llm.completionTokens != null ? step.llm.completionTokens + " out" : ""}</span>
                <span>est. ${esc(costUsd)}</span>
            </div>`;
        }

        if (step.output != null && status === "SUCCEEDED" && step.type !== "approval" && !isReply) {
            html += `<div class="step-output"><details open><summary>Output</summary><pre class="json">${esc(pretty(step.output))}</pre></details></div>`;
        }

        html += `</div>`;
        return html;
    }

    function remaining(iso) {
        if (!iso) return "–";
        const diff = new Date(iso).getTime() - Date.now();
        if (diff <= 0) return "soon";
        if (diff < 60000) return Math.round(diff / 1000) + "s";
        if (diff < 3600000) return Math.round(diff / 60000) + "m";
        return Math.round(diff / 3600000) + "h";
    }

    function eventClass(type) {
        if (type.indexOf("fail") >= 0 || type.indexOf("reject") >= 0 || type.indexOf("expire") >= 0) return "failed";
        if (type.indexOf("succeeded") >= 0 || type.indexOf("approved") >= 0) return "succeeded";
        if (type.indexOf("approval") >= 0 || type.indexOf("lease") >= 0 || type.indexOf("retry") >= 0) return "waiting";
        return "";
    }

    function renderDetail() {
        const run = state.detail;
        const empty = $("detailEmpty");
        const container = $("detail");
        if (!run) {
            empty.hidden = false;
            container.hidden = true;
            return;
        }
        empty.hidden = true;
        container.hidden = false;

        const input = run.input || {};
        const steps = run.steps || [];
        const events = run.events || [];
        const waiting = steps.find((s) => s.status === "WAITING_APPROVAL");
        const replyStep = steps.find((s) => s.key === "reply" && s.status === "SUCCEEDED");
        const title = input.orderId || titleCase(run.workflow);

        let html = `<div class="detail-head">
            <div>
                <div class="detail-title">
                    <span class="order">${esc(title)}</span>
                    <span class="pill ${esc(run.status)}${run.status === "RUNNING" || run.status === "WAITING_APPROVAL" ? " pulse" : ""}">${esc(run.status)}</span>
                </div>
                <div class="detail-id">run ${esc(run.id)} · ${esc(run.workflow)} v${run.workflowVersion}</div>
            </div>
            <div class="detail-facts">
                <div class="fact"><span class="k">Elapsed</span><span class="v">${esc(fmtDuration(run.durationMs))}</span></div>
                <div class="fact"><span class="k">Steps run</span><span class="v">${steps.filter((s) => s.status !== "SKIPPED").length}/${steps.length}</span></div>
                <div class="fact"><span class="k">Started</span><span class="v">${esc(clock(run.createdAt))}</span></div>
            </div>
        </div>`;

        if (run.status === "FAILED" && run.error) {
            html += `<div class="banner error"><strong>Run failed.</strong><span>${esc(run.error)}</span></div>`;
        } else if (run.status === "WAITING_APPROVAL" && waiting) {
            html += `<div class="banner waiting"><strong>Durable wait.</strong><span>The worker is not blocked and no thread is held — the run is parked in PostgreSQL until a human decides. It survives restarts and can be resumed by any instance.</span></div>`;
        } else if (run.status === "SUCCEEDED" && replyStep) {
            html += `<div class="banner ok" style="white-space: pre-wrap"><span>${esc(replyStep.output)}</span></div>`;
        }

        html += `<div class="section-label">Input</div>
        <div class="input-card">
            <div><strong style="color:var(--text)">${esc(input.customerName || "Customer")}</strong> · order ${esc(input.orderId || "–")} · <span class="amt">${money(input.amount)}</span>${input.fault && input.fault !== "none" ? ` · <span style="color:var(--amber)">CRM fault: ${esc(input.fault)}</span>` : ""}</div>
            ${input.message ? `<div class="msg">“${esc(input.message)}”</div>` : ""}
        </div>`;

        html += `<div class="section-label">Step timeline</div>
        <div class="steps">${steps.map((step) => stepCard(step, run)).join("")}</div>`;

        html += `<div class="events">
            <details><summary>Audit log — ${events.length} events (append-only, written in the same transaction as each state change)</summary>
                <div class="events-list">${events.map((ev) => `<div class="event-row">
                    <span class="event-seq">${String(ev.seq).padStart(2, "0")}</span>
                    <span class="event-type ${eventClass(ev.type)}">${esc(ev.type)}</span>
                    <span class="event-payload">${esc(Object.keys(ev.payload || {}).length ? JSON.stringify(ev.payload) : "")}</span>
                </div>`).join("")}</div>
            </details>
        </div>`;

        container.innerHTML = html;
    }

    async function loadDetail() {
        if (!state.selectedRunId) {
            state.detail = null;
            state.detailSignature = "";
            renderDetail();
            return;
        }
        let run;
        try {
            run = await api("/api/runs/" + encodeURIComponent(state.selectedRunId));
        } catch (e) {
            return;
        }
        if (!state.selectedRunId || run.id !== state.selectedRunId) return;
        const sig = JSON.stringify(run);
        if (sig !== state.detailSignature) {
            state.detailSignature = sig;
            state.detail = run;
            renderDetail();
        }
    }

    function selectRun(runId) {
        state.selectedRunId = runId;
        state.detail = null;
        state.detailSignature = "";
        const container = $("detail");
        container.hidden = true;
        container.innerHTML = `<div class="empty">Loading run…</div>`;
        container.hidden = false;
        $("detailEmpty").hidden = true;
        renderRuns();
        loadDetail();
    }

    /* ---------------- actions ---------------- */

    async function launch() {
        if (state.launching) return;
        if (!state.auth) { showLogin("Sign in as requester to launch a run."); return; }
        const order = currentOrder();
        if (!order) { toast("Orders are still loading.", true); return; }
        const message = $("message").value.trim();
        if (!message) { toast("Write a short customer message first.", true); return; }

        state.launching = true;
        const btn = $("launchBtn");
        btn.classList.add("loading");
        btn.disabled = true;

        const key = "ui-" + (crypto.randomUUID ? crypto.randomUUID() : Date.now() + "-" + Math.random().toString(16).slice(2));
        const payload = {
            workflow: WORKFLOW,
            input: {
                orderId: order.orderId,
                customerName: order.customerName,
                amount: Number(order.amount),
                message: message,
                fault: $("fault").checked ? "transient" : "none"
            }
        };
        try {
            const run = await api("/api/runs", {
                method: "POST",
                headers: { "Idempotency-Key": key },
                body: JSON.stringify(payload)
            });
            state.filter = "";
            document.querySelectorAll(".filter").forEach((b) => b.classList.toggle("active", b.dataset.status === ""));
            state.selectedRunId = run.id;
            state.detailSignature = "";
            state.detail = run;
            renderDetail();
            renderRuns();
            toast("Run " + shortId(run.id) + " started" + (payload.input.fault === "transient" ? " with a flaky CRM" : ""));
            refresh();
        } catch (e) {
            toast(e.message, true);
        } finally {
            state.launching = false;
            btn.classList.remove("loading");
            btn.disabled = false;
        }
    }

    async function decide(stepId, decision) {
        const run = state.detail;
        if (!run || state.deciding) return;
        state.deciding = true;
        renderDetail();
        try {
            const comment = (state.drafts[stepId] || "").trim();
            const updated = await api("/api/runs/" + encodeURIComponent(run.id) + "/steps/" + encodeURIComponent(stepId) + "/decision", {
                method: "POST",
                body: JSON.stringify({ decision: decision, comment: comment })
            });
            delete state.drafts[stepId];
            state.detail = updated;
            state.detailSignature = JSON.stringify(updated);
            const stillWaiting = updated.status === "WAITING_APPROVAL";
            toast(decision === "reject" ? "Rejected - run stopped" : stillWaiting ? "Approval recorded - waiting for another eligible approver" : "Approved - run resumed");
            renderDetail();
            refresh();
        } catch (e) {
            toast(e.message, true);
        } finally {
            state.deciding = false;
            renderDetail();
        }
    }

    /* ---------------- polling ---------------- */

    let refreshing = false;
    async function refresh() {
        if (!state.auth || refreshing) return;
        refreshing = true;
        try {
            const statsPromise = api("/api/stats").then(renderStats).catch(() => {});
            const runsPromise = loadRuns();
            const detailPromise = loadDetail();
            await Promise.all([statsPromise, runsPromise, detailPromise]);
        } finally {
            refreshing = false;
        }
    }

    /* ---------------- wiring ---------------- */

    function wire() {
        $("scenarios").addEventListener("click", (event) => {
            const button = event.target.closest("[data-order]");
            if (button) selectScenario(button.dataset.order);
        });
        $("fault").addEventListener("change", updateLaunchHint);
        $("launchBtn").addEventListener("click", launch);
        $("message").addEventListener("keydown", (event) => {
            if (event.key === "Enter" && (event.ctrlKey || event.metaKey)) launch();
        });

        $("filters").addEventListener("click", (event) => {
            const button = event.target.closest(".filter");
            if (!button) return;
            state.filter = button.dataset.status || "";
            document.querySelectorAll(".filter").forEach((b) => b.classList.toggle("active", b === button));
            loadRuns();
        });

        $("runsList").addEventListener("click", (event) => {
            const item = event.target.closest("[data-run-id]");
            if (item) selectRun(item.dataset.runId);
        });

        const detail = $("detail");
        detail.addEventListener("input", (event) => {
            const input = event.target.closest("[data-comment]");
            if (input) state.drafts[input.dataset.comment] = input.value;
        });
        detail.addEventListener("click", (event) => {
            const button = event.target.closest("[data-decision]");
            if (button) decide(button.dataset.step, button.dataset.decision);
        });

        $("accountBtn").addEventListener("click", () => showLogin());
        $("loginCancel").addEventListener("click", hideLogin);
        $("logoutBtn").addEventListener("click", signOut);
        $("loginOverlay").addEventListener("click", (event) => {
            if (event.target === $("loginOverlay")) hideLogin();
        });
        $("loginForm").addEventListener("submit", async (event) => {
            event.preventDefault();
            const username = $("loginUser").value.trim();
            const password = $("loginPass").value;
            if (!username || !password) {
                $("loginError").textContent = "Enter a username and password.";
                return;
            }
            $("loginError").textContent = "";
            $("loginSubmit").disabled = true;
            try {
                await signIn(username, password);
            } catch (e) {
                $("loginError").textContent = e.message;
            } finally {
                $("loginSubmit").disabled = false;
            }
        });
    }

    async function start() {
        wire();
        syncAuthUi();
        await loadOrders();
        if (state.auth) {
            try {
                await verifyCredentials(state.auth.username, state.auth.password);
                await loadWorkflow();
                refresh();
            } catch (e) {
                state.auth = null;
                localStorage.removeItem("weft.auth");
                syncAuthUi();
                showLogin("Please sign in to continue.");
            }
        } else {
            showLogin();
        }
        setInterval(refresh, POLL_MS);
    }

    start();
})();
