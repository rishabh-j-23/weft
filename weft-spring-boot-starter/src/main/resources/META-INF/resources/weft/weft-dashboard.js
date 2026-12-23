/* weft control room — generic, customizable operations dashboard (vanilla JS, zero dependencies).
 * It talks only to the starter's public JSON API, so it works in any host app using weft. */
(() => {
    "use strict";

    const LS_CONFIG = "weft.dashboard.config.v1";
    const LS_AUTH = "weft.dashboard.auth.v1";
    const LS_INPUTS = "weft.dashboard.inputs.v1";

    const DEFAULT_KPIS = [
        { key: "runsTotal", visible: true },
        { key: "runsByStatus.SUCCEEDED", visible: true },
        { key: "runsByStatus.RUNNING", visible: true },
        { key: "runsByStatus.WAITING_APPROVAL", visible: true },
        { key: "runsByStatus.FAILED", visible: true },
        { key: "stepRetries", visible: true },
        { key: "leaseRecoveries", visible: true },
        { key: "llmPromptTokens", visible: false },
        { key: "llmCompletionTokens", visible: false },
        { key: "llmCostMicros", visible: false },
        { key: "agentToolCalls", visible: false },
        { key: "agentPendingToolApprovals", visible: false },
        { key: "agentDeniedToolCalls", visible: false },
        { key: "agentTurns", visible: false }
    ];

    const KPI_META = {
        runsTotal: { label: "runs", tone: "" },
        "runsByStatus.RUNNING": { label: "running", tone: "info" },
        "runsByStatus.WAITING_APPROVAL": { label: "awaiting approval", tone: "warn" },
        "runsByStatus.SUCCEEDED": { label: "succeeded", tone: "ok" },
        "runsByStatus.FAILED": { label: "failed", tone: "bad" },
        stepRetries: { label: "retries", tone: "warn" },
        leaseRecoveries: { label: "lease recoveries", tone: "warn" },
        llmPromptTokens: { label: "prompt tokens", tone: "" },
        llmCompletionTokens: { label: "completion tokens", tone: "" },
        llmCostMicros: { label: "LLM cost", tone: "" },
        agentToolCalls: { label: "agent tool calls", tone: "info" },
        agentPendingToolApprovals: { label: "agent pending approvals", tone: "warn" },
        agentDeniedToolCalls: { label: "agent denied tool calls", tone: "warn" },
        agentTurns: { label: "agent turns", tone: "" }
    };

    const STATUS_FILTERS = [
        ["", "All"],
        ["RUNNING", "Running"],
        ["WAITING_APPROVAL", "Awaiting approval"],
        ["SUCCEEDED", "Succeeded"],
        ["FAILED", "Failed"]
    ];

    const PANEL_KEYS = ["submit", "workflows", "runs", "detail"];
    const REFRESH_OPTIONS = [0, 1000, 2000, 5000, 10000, 30000];
    const RUN_LIMITS = [20, 50, 100, 200];
    const AUTH_MODES = ["basic", "bearer", "apikey"];

    const NEW_WORKFLOW_TEMPLATE = {
        name: "my-workflow",
        description: "Describe what this workflow does",
        steps: [
            {
                key: "greet",
                name: "Greet with an LLM",
                type: "llm",
                retry: { maxAttempts: 2, initialDelayMs: 200, multiplier: 2.0, maxDelayMs: 1000 },
                llm: { prompt: "Say hello to {{ input.name }}" }
            }
        ]
    };

    function defaultConfig() {
        return {
            title: "weft control room",
            accent: "emerald",
            density: "comfortable",
            refreshMs: 2000,
            showStats: true,
            panels: { submit: true, workflows: true, runs: true, detail: true },
            kpis: DEFAULT_KPIS.map((k) => ({ key: k.key, visible: k.visible })),
            runLimit: 50,
            autoKey: true,
            lastWorkflow: null
        };
    }

    function clone(value) {
        return JSON.parse(JSON.stringify(value));
    }

    function mergeConfig(saved) {
        const cfg = defaultConfig();
        if (saved && typeof saved === "object" && !Array.isArray(saved)) {
            if (typeof saved.title === "string" && saved.title.trim()) cfg.title = saved.title.trim().slice(0, 80);
            if (["emerald", "blue", "violet", "amber"].includes(saved.accent)) cfg.accent = saved.accent;
            if (["comfortable", "compact"].includes(saved.density)) cfg.density = saved.density;
            if (REFRESH_OPTIONS.includes(saved.refreshMs)) cfg.refreshMs = saved.refreshMs;
            if (typeof saved.showStats === "boolean") cfg.showStats = saved.showStats;
            if (saved.panels && typeof saved.panels === "object") {
                for (const key of PANEL_KEYS) {
                    if (typeof saved.panels[key] === "boolean") cfg.panels[key] = saved.panels[key];
                }
            }
            if (Array.isArray(saved.kpis)) {
                const list = [];
                for (const item of saved.kpis) {
                    if (item && typeof item.key === "string" && !list.some((k) => k.key === item.key)) {
                        list.push({ key: item.key, visible: item.visible !== false });
                    }
                }
                if (list.length) cfg.kpis = list;
            }
            if (RUN_LIMITS.includes(saved.runLimit)) cfg.runLimit = saved.runLimit;
            if (typeof saved.autoKey === "boolean") cfg.autoKey = saved.autoKey;
            if (typeof saved.lastWorkflow === "string") cfg.lastWorkflow = saved.lastWorkflow;
        }
        for (const def of DEFAULT_KPIS) {
            if (!cfg.kpis.some((k) => k.key === def.key)) cfg.kpis.push({ key: def.key, visible: def.visible });
        }
        return cfg;
    }

    function loadConfig() {
        let saved = null;
        try { saved = JSON.parse(localStorage.getItem(LS_CONFIG) || "null"); } catch (e) { /* ignore */ }
        return mergeConfig(saved);
    }

    function saveConfig() {
        try { localStorage.setItem(LS_CONFIG, JSON.stringify(state.config)); } catch (e) { /* ignore quota */ }
    }

    function loadInputs() {
        try {
            const parsed = JSON.parse(localStorage.getItem(LS_INPUTS) || "{}");
            return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : {};
        } catch (e) {
            return {};
        }
    }

    function saveInputs() {
        try { localStorage.setItem(LS_INPUTS, JSON.stringify(state.inputs)); } catch (e) { /* ignore */ }
    }

    function validAuth(a) {
        if (!a || typeof a !== "object" || !AUTH_MODES.includes(a.mode)) return false;
        if (a.mode === "basic") return typeof a.username === "string" && a.username.length > 0 && typeof a.password === "string" && a.password.length > 0;
        if (a.mode === "bearer") return typeof a.token === "string" && a.token.length > 0;
        return typeof a.key === "string" && a.key.length > 0;
    }

    function loadAuth() {
        for (const store of [localStorage, sessionStorage]) {
            try {
                const parsed = JSON.parse(store.getItem(LS_AUTH) || "null");
                if (validAuth(parsed)) return parsed;
            } catch (e) { /* ignore */ }
        }
        return null;
    }

    function saveAuth(auth, remember) {
        clearAuth();
        try {
            (remember ? localStorage : sessionStorage).setItem(LS_AUTH, JSON.stringify(auth));
        } catch (e) { /* ignore */ }
    }

    function clearAuth() {
        try { localStorage.removeItem(LS_AUTH); } catch (e) { /* ignore */ }
        try { sessionStorage.removeItem(LS_AUTH); } catch (e) { /* ignore */ }
    }

    const state = {
        config: loadConfig(),
        stats: null,
        workflows: [],
        selectedWorkflow: null,
        workflowJsonDirty: false,
        tools: [],
        toolsLoaded: false,
        toolSig: "",
        profiles: [],
        profilesLoaded: false,
        profileSig: "",
        selectedProfile: null,
        builder: null,
        editorMode: "builder",
        runs: [],
        selectedRunId: null,
        detail: null,
        detailSig: "",
        filter: "",
        search: "",
        drafts: {},
        submitting: false,
        deciding: false,
        retrying: false,
        registering: false,
        auth: loadAuth(),
        authMode: "basic",
        authOpen: false,
        canAccess: false,
        refreshing: false,
        lastUpdated: null,
        pollTimer: null,
        inputs: loadInputs(),
        lastAuthUser: ""
    };

    const $ = (id) => document.getElementById(id);

    /* ---------------- small helpers ---------------- */

    function esc(value) {
        return String(value == null ? "" : value)
            .replace(/&/g, "&amp;")
            .replace(/</g, "&lt;")
            .replace(/>/g, "&gt;")
            .replace(/"/g, "&quot;")
            .replace(/'/g, "&#39;");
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

    function remaining(iso) {
        if (!iso) return "–";
        const diff = new Date(iso).getTime() - Date.now();
        if (Number.isNaN(diff)) return "–";
        if (diff <= 0) return "soon";
        if (diff < 60000) return Math.max(1, Math.round(diff / 1000)) + "s";
        if (diff < 3600000) return Math.round(diff / 60000) + "m";
        return Math.round(diff / 3600000) + "h";
    }

    function fmtTimeout(seconds) {
        if (seconds == null) return "–";
        if (seconds < 60) return seconds + "s";
        if (seconds < 3600) return Math.round(seconds / 60) + "m";
        const h = seconds / 3600;
        return (Number.isInteger(h) ? h : h.toFixed(1)) + "h";
    }

    function shortId(id) {
        return String(id || "").slice(0, 8);
    }

    function pretty(value) {
        if (typeof value === "string") return value;
        try { return JSON.stringify(value, null, 2); } catch (e) { return String(value); }
    }

    function genKey() {
        return "ui-" + (crypto.randomUUID ? crypto.randomUUID() : Date.now() + "-" + Math.random().toString(16).slice(2));
    }

    let toastTimer = null;
    function toast(message, isError) {
        const el = $("toast");
        el.textContent = message;
        el.classList.toggle("error", !!isError);
        el.classList.add("show");
        clearTimeout(toastTimer);
        toastTimer = setTimeout(() => el.classList.remove("show"), 3800);
    }

    function errorMessage(err) {
        if (!err) return "Request failed";
        return err.message || "Request failed";
    }

    function humanizeKey(key) {
        return String(key || "").split(".").pop()
            .replace(/([a-z0-9])([A-Z])/g, "$1 $2")
            .replace(/[_-]+/g, " ")
            .toLowerCase();
    }

    function kpiLabel(key) {
        const meta = KPI_META[key];
        if (meta) return meta.label;
        return humanizeKey(key);
    }

    /* ---------------- auth headers + API ---------------- */

    function toBasic(user, pass) {
        return btoa(unescape(encodeURIComponent(user + ":" + pass)));
    }

    function applyAuth(headers, auth) {
        if (!auth) return;
        if (auth.mode === "basic") headers.Authorization = "Basic " + toBasic(auth.username, auth.password);
        else if (auth.mode === "bearer") headers.Authorization = "Bearer " + auth.token;
        else if (auth.mode === "apikey") headers["X-API-Key"] = auth.key;
    }

    function authLabel(auth) {
        if (!auth) return "not signed in";
        if (auth.mode === "basic") return auth.username;
        if (auth.mode === "bearer") return "bearer token";
        return "API key";
    }

    async function probe(auth) {
        try {
            const headers = { Accept: "application/json", "X-Requested-With": "XMLHttpRequest" };
            applyAuth(headers, auth);
            const res = await fetch("/api/stats", { headers, cache: "no-store" });
            return { ok: res.ok, status: res.status };
        } catch (e) {
            return { ok: false, status: 0, error: e.message };
        }
    }

    async function api(path, options) {
        const opts = options || {};
        const headers = Object.assign({ Accept: "application/json", "X-Requested-With": "XMLHttpRequest" }, opts.headers || {});
        if (opts.body !== undefined) headers["Content-Type"] = "application/json";
        applyAuth(headers, state.auth);
        const res = await fetch(path, { method: opts.method || "GET", headers, body: opts.body });
        const text = await res.text();
        let body = null;
        if (text) {
            try { body = JSON.parse(text); } catch (e) { body = { raw: text }; }
        }
        if (res.status === 401) {
            handleUnauthorized();
            const err = new Error("Authentication required (401).");
            err.status = 401;
            err.code = "UNAUTHORIZED";
            throw err;
        }
        if (!res.ok) {
            const code = body && body.error && body.error.code;
            const message = body && body.error && body.error.message ? body.error.message : "Request failed (" + res.status + ")";
            const err = new Error((code ? code + ": " : "") + message);
            err.status = res.status;
            err.code = code;
            throw err;
        }
        return { status: res.status, replayed: res.headers.get("Idempotency-Replayed") === "true", body };
    }

    function syncAccountUi() {
        const label = $("accountLabel");
        const btn = $("accountBtn");
        if (state.auth) {
            if (state.auth.mode === "basic") label.textContent = "Signed in: " + state.auth.username;
            else if (state.auth.mode === "bearer") label.textContent = "Bearer token";
            else label.textContent = "API key";
            btn.classList.add("has-auth");
            btn.title = "Connected as " + authLabel(state.auth) + " — click to switch or sign out";
        } else {
            label.textContent = state.canAccess ? "Open API" : "Sign in";
            btn.classList.remove("has-auth");
            btn.title = "Sign in, switch credentials or sign out";
        }
    }

    /* ---------------- config application ---------------- */

    function applyConfig() {
        const cfg = state.config;
        document.body.dataset.accent = cfg.accent;
        document.body.dataset.density = cfg.density;
        const title = cfg.title || "weft control room";
        $("brandTitle").textContent = title;
        document.title = title;

        $("panelSubmit").hidden = !cfg.panels.submit;
        $("panelWorkflows").hidden = !cfg.panels.workflows;
        $("panelRuns").hidden = !cfg.panels.runs;
        $("panelDetail").hidden = !cfg.panels.detail;

        const hasLeft = cfg.panels.submit || cfg.panels.workflows;
        $("leftCol").hidden = !hasLeft;
        const parts = [];
        if (hasLeft) parts.push("left");
        if (cfg.panels.runs) parts.push("mid");
        if (cfg.panels.detail) parts.push("detail");
        document.body.dataset.layout = parts.length ? parts.join("-") : "none";
        $("allHidden").hidden = parts.length > 0;
        $("kpiStrip").hidden = !cfg.showStats;

        if ($("runLimit").value !== String(cfg.runLimit)) $("runLimit").value = String(cfg.runLimit);
        $("autoKey").checked = cfg.autoKey;
    }

    function schedulePolling() {
        if (state.pollTimer) {
            clearInterval(state.pollTimer);
            state.pollTimer = null;
        }
        const ms = state.config.refreshMs;
        if (ms > 0) {
            state.pollTimer = setInterval(() => {
                if (!document.hidden && state.canAccess) refreshAll(false);
            }, ms);
        }
        updateLiveStatus();
    }

    function updateLiveStatus(pollError) {
        const el = $("liveStatus");
        const parts = [];
        if (state.refreshing) parts.push("refreshing…");
        else if (state.lastUpdated) parts.push("updated " + clock(state.lastUpdated.toISOString()));
        else parts.push("not loaded");
        parts.push(state.config.refreshMs === 0 ? "manual refresh" : "every " + (state.config.refreshMs / 1000) + "s");
        el.textContent = parts.join(" · ");
        el.classList.toggle("err", !!pollError);
        if (pollError) el.title = "Last poll failed: " + pollError;
        else el.title = "Polling status";
    }

    /* ---------------- stats + KPI strip ---------------- */

    function getStat(stats, key) {
        let current = stats;
        for (const part of String(key).split(".")) {
            if (current == null || typeof current !== "object") return undefined;
            current = current[part];
        }
        return current;
    }

    function formatKpiValue(key, value) {
        if (value == null) return "–";
        if (key === "llmCostMicros") return "$" + (Number(value) / 1e6).toFixed(4);
        if (typeof value === "number") return value.toLocaleString("en-US", { maximumFractionDigits: 2 });
        return String(value);
    }

    function syncKpiCatalog() {
        const stats = state.stats;
        if (!stats) return;
        let changed = false;
        for (const [key, value] of Object.entries(stats)) {
            if (key === "runsByStatus" && value && typeof value === "object") {
                for (const status of Object.keys(value)) {
                    const k = "runsByStatus." + status;
                    if (!state.config.kpis.some((x) => x.key === k)) {
                        state.config.kpis.push({ key: k, visible: true });
                        changed = true;
                    }
                }
            } else if ((typeof value === "number" || typeof value === "string") && !state.config.kpis.some((x) => x.key === key)) {
                state.config.kpis.push({ key, visible: true });
                changed = true;
            }
        }
        if (changed) saveConfig();
    }

    function renderKpis() {
        const container = $("kpiStrip");
        if (!state.config.showStats) {
            container.innerHTML = "";
            return;
        }
        const visible = state.config.kpis.filter((k) => k.visible);
        if (!visible.length) {
            container.innerHTML = `<span class="kpi-label">No KPI cards shown — configure them in Customize.</span>`;
            return;
        }
        container.innerHTML = visible.map((item) => {
            const key = item.key;
            const meta = KPI_META[key] || { tone: "" };
            const value = formatKpiValue(key, state.stats ? getStat(state.stats, key) : undefined);
            const label = kpiLabel(key);
            const filterable = key === "runsTotal" || key.startsWith("runsByStatus.");
            const status = key === "runsTotal" ? "" : key.slice("runsByStatus.".length);
            const inner = `<span class="kpi-value ${meta.tone ? "tone-" + meta.tone : ""}">${esc(value)}</span><span class="kpi-label">${esc(label)}</span>`;
            if (filterable) {
                return `<button type="button" class="kpi" data-kpi-filter="${esc(status)}" title="Click to filter runs">${inner}</button>`;
            }
            return `<div class="kpi" title="${esc(key)}">${inner}</div>`;
        }).join("");
    }

    function renderFilters() {
        const stats = state.stats;
        const counts = {
            "": stats ? stats.runsTotal : null,
            RUNNING: stats && stats.runsByStatus ? stats.runsByStatus.RUNNING : null,
            WAITING_APPROVAL: stats && stats.runsByStatus ? stats.runsByStatus.WAITING_APPROVAL : null,
            SUCCEEDED: stats && stats.runsByStatus ? stats.runsByStatus.SUCCEEDED : null,
            FAILED: stats && stats.runsByStatus ? stats.runsByStatus.FAILED : null
        };
        $("statusFilters").innerHTML = STATUS_FILTERS.map(([status, label]) => {
            const count = counts[status];
            return `<button type="button" class="filter${state.filter === status ? " active" : ""}" data-status="${status}">${esc(label)}${count != null ? ` <span class="filter-count">${esc(count)}</span>` : ""}</button>`;
        }).join("");
    }

    async function refreshStats() {
        const res = await api("/api/stats");
        state.stats = res.body;
        syncKpiCatalog();
        renderKpis();
        renderFilters();
    }

    /* ---------------- workflows + submit form ---------------- */

    function currentWorkflow() {
        return state.workflows.find((w) => w.name === state.selectedWorkflow) || null;
    }

    function loadInputDraftFor(name) {
        const saved = name && typeof state.inputs[name] === "string" ? state.inputs[name] : "{}";
        $("runInput").value = saved;
    }

    function loadWorkflowJsonFromSelected() {
        const wf = currentWorkflow();
        const text = wf ? pretty(wf) : "";
        if ($("workflowJson").value !== text) $("workflowJson").value = text;
    }

    function updateSubmitChip() {
        $("submitWorkflowChip").textContent = state.selectedWorkflow || "no workflow";
        const disabled = !state.workflows.length || state.submitting;
        $("submitRunBtn").disabled = disabled;
    }

    function renderWorkflowSelect() {
        const select = $("submitWorkflow");
        if (!state.workflows.length) {
            select.innerHTML = `<option value="">No workflows registered</option>`;
            select.disabled = true;
        } else {
            select.disabled = false;
            select.innerHTML = state.workflows.map((w) =>
                `<option value="${esc(w.name)}"${w.name === state.selectedWorkflow ? " selected" : ""}>${esc(w.name)}</option>`).join("");
        }
        updateSubmitChip();
    }

    function workflowStepChain(definition) {
        const steps = definition.steps || [];
        if (!steps.length) return `<span class="chain-step">no steps</span>`;
        return steps.map((step, i) => {
            const tip = (step.name || step.key || "") + " · " + (step.type || "");
            return `<span class="chain-step" title="${esc(tip)}">${esc(step.key)}</span>${i < steps.length - 1 ? `<span class="chain-arrow">→</span>` : ""}`;
        }).join("");
    }

    function renderWorkflowList() {
        const list = $("workflowList");
        $("workflowCount").textContent = String(state.workflows.length);
        if (!state.workflows.length) {
            list.innerHTML = `<div class="empty">No workflows registered yet. Use <strong>New JSON</strong> / the JSON editor below to register one on the API.</div>`;
            return;
        }
        list.innerHTML = state.workflows.map((w) => {
            const active = w.name === state.selectedWorkflow ? " active" : "";
            const steps = (w.steps || []).length;
            return `<button type="button" class="workflow-item${active}" data-workflow="${esc(w.name)}" title="Select ${esc(w.name)}">
                <div class="workflow-item-top">
                    <span class="workflow-name">${esc(w.name)}</span>
                    <span class="chip subtle">${steps} step${steps === 1 ? "" : "s"}</span>
                </div>
                ${w.description ? `<div class="workflow-desc">${esc(w.description)}</div>` : ""}
                <div class="workflow-chain">${workflowStepChain(w)}</div>
            </button>`;
        }).join("");
    }

    function applySelectedWorkflow(name, loadInput) {
        const exists = state.workflows.some((w) => w.name === name);
        state.selectedWorkflow = exists ? name : null;
        if (exists) {
            state.config.lastWorkflow = name;
            saveConfig();
        }
        if (loadInput) loadInputDraftFor(state.selectedWorkflow);
        state.workflowJsonDirty = false;
        setWorkflowMsg("", "error");
        loadWorkflowJsonFromSelected();
        const wf = currentWorkflow();
        state.builder = wf ? builderFromDefinition(wf) : null;
        renderBuilder();
        renderWorkflowSelect();
        renderWorkflowList();
    }

    function selectWorkflow(name) {
        if (name === state.selectedWorkflow) return;
        applySelectedWorkflow(name, true);
    }

    async function refreshWorkflows() {
        const res = await api("/api/workflows");
        state.workflows = Array.isArray(res.body) ? res.body : [];
        const names = state.workflows.map((w) => w.name);
        if (!state.selectedWorkflow || !names.includes(state.selectedWorkflow)) {
            const preferred = state.config.lastWorkflow && names.includes(state.config.lastWorkflow)
                ? state.config.lastWorkflow : (names[0] || null);
            applySelectedWorkflow(preferred, true);
        } else {
            renderWorkflowSelect();
            renderWorkflowList();
            if (!state.workflowJsonDirty) {
                loadWorkflowJsonFromSelected();
                const wf = currentWorkflow();
                if (state.editorMode === "builder" && wf) {
                    state.builder = builderFromDefinition(wf);
                    renderBuilder();
                }
            }
        }
    }

    function setWorkflowMsg(text, kind) {
        const el = $("workflowMsg");
        el.textContent = text || "";
        el.className = kind === "ok" ? "inline-ok" : "inline-error";
    }

    function setSubmitError(text) {
        $("submitError").textContent = text || "";
    }

    async function submitRun() {
        if (state.submitting) return;
        if (!state.selectedWorkflow) {
            setSubmitError("Select a workflow first (register one with the JSON editor if the list is empty).");
            return;
        }
        const text = $("runInput").value.trim() || "{}";
        let input;
        try {
            input = JSON.parse(text);
        } catch (e) {
            setSubmitError("Invalid input JSON: " + e.message);
            return;
        }
        if (!input || typeof input !== "object" || Array.isArray(input)) {
            setSubmitError("Run input must be a JSON object.");
            return;
        }

        setSubmitError("");
        state.submitting = true;
        const btn = $("submitRunBtn");
        btn.classList.add("loading");
        updateSubmitChip();

        const headers = {};
        const key = $("idempotencyKey").value.trim();
        if (key) headers["Idempotency-Key"] = key;

        try {
            const res = await api("/api/runs", {
                method: "POST",
                headers,
                body: JSON.stringify({ workflow: state.selectedWorkflow, input })
            });
            state.inputs[state.selectedWorkflow] = text;
            saveInputs();
            if ($("autoKey").checked) $("idempotencyKey").value = genKey();
            state.filter = "";
            renderFilters();
            state.selectedRunId = res.body.id;
            state.detail = res.body;
            state.detailSig = JSON.stringify(res.body);
            await loadRuns();
            renderDetail();
            toast(res.replayed
                ? "Idempotent replay — showing existing run " + shortId(res.body.id)
                : "Run " + shortId(res.body.id) + " submitted");
            refreshAll(false);
        } catch (e) {
            if (e.status !== 401) setSubmitError(errorMessage(e));
        } finally {
            state.submitting = false;
            btn.classList.remove("loading");
            updateSubmitChip();
        }
    }

    async function registerWorkflow() {
        if (state.registering) return;
        let definition;
        try {
            definition = JSON.parse($("workflowJson").value);
        } catch (e) {
            setWorkflowMsg("Invalid JSON: " + e.message, "error");
            return;
        }
        if (!definition || typeof definition !== "object" || Array.isArray(definition)) {
            setWorkflowMsg("A workflow definition must be a JSON object.", "error");
            return;
        }
        const btn = $("registerWorkflowBtn");
        state.registering = true;
        btn.disabled = true;
        btn.textContent = "Registering…";
        setWorkflowMsg("", "error");
        try {
            const res = await api("/api/workflows", { method: "POST", body: JSON.stringify(definition) });
            const saved = res.body;
            state.workflowJsonDirty = false;
            state.selectedWorkflow = saved.name;
            state.config.lastWorkflow = saved.name;
            saveConfig();
            $("workflowJson").value = pretty(saved);
            state.builder = builderFromDefinition(saved);
            renderBuilder();
            setWorkflowMsg("Registered '" + saved.name + "' (" + (saved.steps || []).length + " step(s)). Existing runs keep their snapshotted definition.", "ok");
            await refreshWorkflows();
            toast("Workflow '" + saved.name + "' registered / updated");
            refreshAll(false);
        } catch (e) {
            if (e.status !== 401) setWorkflowMsg(errorMessage(e), "error");
        } finally {
            state.registering = false;
            btn.disabled = false;
            btn.textContent = "Register / update";
        }
    }

    /* ---------------- tools, agent profiles, config drawer ---------------- */

    function toolNames() {
        return (state.tools || []).map((tool) => tool.name);
    }

    function toolByName(name) {
        return (state.tools || []).find((tool) => tool.name === name) || null;
    }

    async function refreshTools() {
        try {
            const res = await api("/api/tools");
            state.tools = Array.isArray(res.body) ? res.body : [];
        } catch (e) {
            if (e.status === 401) throw e;
        }
        state.toolsLoaded = true;
        const toolSig = JSON.stringify(state.tools.map((tool) => [tool.name, tool.typedArguments, tool.description || ""]));
        const changed = toolSig !== state.toolSig;
        state.toolSig = toolSig;
        if (changed && state.editorMode === "builder" && state.builder) {
            renderBuilder();
        }
    }

    async function refreshProfiles() {
        try {
            const res = await api("/api/agent-profiles");
            state.profiles = Array.isArray(res.body) ? res.body : [];
        } catch (e) {
            if (e.status === 401) throw e;
            state.profiles = state.profiles || [];
        }
        state.profilesLoaded = true;
        const sig = JSON.stringify(state.profiles.map((p) => [p.name, p.version, p.description || ""]));
        const changed = sig !== state.profileSig;
        state.profileSig = sig;
        renderProfileList();
        if (changed && state.editorMode === "builder" && state.builder) {
            renderBuilder();
        }
    }

    function renderProfileList() {
        const list = $("profileList");
        if (!list) return;
        if (!state.profiles.length) {
            list.innerHTML = `<div class="empty">No agent profiles yet. Save one below, then reference it from an agent step with <code>profile</code>.</div>`;
            return;
        }
        list.innerHTML = state.profiles.map((profile) => {
            const active = profile.name === state.selectedProfile ? " active" : "";
            const desc = profile.description ? `<span class="profile-desc">${esc(profile.description)}</span>` : "";
            return `<button type="button" class="profile-item${active}" data-profile="${esc(profile.name)}" title="Load ${esc(profile.name)}">
                <span class="profile-name">${esc(profile.name)}</span>
                <span class="chip subtle">v${esc(profile.version)}</span>${desc}
            </button>`;
        }).join("");
    }

    function setProfileMsg(text, kind) {
        const el = $("profileMsg");
        if (!el) return;
        el.textContent = text || "";
        el.className = kind === "ok" ? "inline-ok" : "inline-error";
    }

    function selectProfile(name) {
        const profile = state.profiles.find((p) => p.name === name);
        if (!profile) return;
        state.selectedProfile = profile.name;
        $("profileName").value = profile.name;
        $("profileDesc").value = profile.description || "";
        $("profileJson").value = pretty(profile.config || {});
        $("profileDeleteBtn").disabled = false;
        setProfileMsg("", "error");
        renderProfileList();
    }

    function newProfile() {
        state.selectedProfile = null;
        $("profileName").value = "";
        $("profileDesc").value = "";
        $("profileJson").value = pretty({
            system: "You are a careful support agent. Finish with strict JSON.",
            tools: ["get_order", "issue_refund_for_order"],
            maxTurns: 6,
            maxToolCalls: 4,
            maxIdenticalToolCalls: 2,
            expectJson: true,
            toolApprovals: {
                issue_refund_for_order: {
                    description: "Approve the agent's refund of INR {{ input.amount }} for {{ input.orderId }}?",
                    timeoutSeconds: 3600,
                    approverRoles: ["REVIEWER", "FINANCE"],
                    requiredApprovals: 2,
                    separationOfDuties: true
                }
            }
        });
        $("profileDeleteBtn").disabled = true;
        setProfileMsg("New profile - edit the fields and Save.", "ok");
        renderProfileList();
    }

    async function saveProfile() {
        const name = $("profileName").value.trim();
        if (!name) {
            setProfileMsg("Profile name is required.", "error");
            return;
        }
        let config;
        try {
            config = JSON.parse($("profileJson").value.trim() || "{}");
        } catch (e) {
            setProfileMsg("Config JSON is invalid: " + e.message, "error");
            return;
        }
        if (!config || typeof config !== "object" || Array.isArray(config)) {
            setProfileMsg("Config must be a JSON object with AgentConfig fields.", "error");
            return;
        }
        const btn = $("profileSaveBtn");
        btn.disabled = true;
        setProfileMsg("", "error");
        try {
            const res = await api("/api/agent-profiles", {
                method: "POST",
                body: JSON.stringify({ name, description: $("profileDesc").value.trim(), config })
            });
            const saved = res.body;
            state.selectedProfile = saved.name;
            $("profileName").value = saved.name;
            $("profileDesc").value = saved.description || "";
            $("profileJson").value = pretty(saved.config || {});
            setProfileMsg("Saved profile '" + saved.name + "' (v" + saved.version + "). Re-register a workflow to pick up changes.", "ok");
            await refreshProfiles();
            toast("Agent profile '" + saved.name + "' saved");
        } catch (e) {
            if (e.status !== 401) setProfileMsg(errorMessage(e), "error");
        } finally {
            btn.disabled = false;
        }
    }

    async function deleteProfile() {
        const name = state.selectedProfile;
        if (!name) return;
        if (!window.confirm("Delete agent profile '" + name + "'? Registered workflows keep their snapshotted config.")) return;
        try {
            await api("/api/agent-profiles/" + encodeURIComponent(name), { method: "DELETE" });
            state.selectedProfile = null;
            state.profileSig = "";
            await refreshProfiles();
            newProfile();
            setProfileMsg("Deleted profile '" + name + "'.", "ok");
            toast("Agent profile '" + name + "' deleted");
        } catch (e) {
            if (e.status !== 401) setProfileMsg(errorMessage(e), "error");
        }
    }

    function openConfig() {
        $("configOverlay").hidden = false;
        $("configBody").innerHTML = `<div class="empty">Loading configuration.</div>`;
        loadConfigView();
    }

    function closeConfig() {
        $("configOverlay").hidden = true;
    }

    async function loadConfigView() {
        try {
            const res = await api("/api/config");
            renderConfigView(res.body);
        } catch (e) {
            if (e.status === 401) return;
            const message = e.status === 403
                ? "ADMIN role required to view effective configuration."
                : errorMessage(e);
            $("configBody").innerHTML = `<div class="empty">${esc(message)}</div>`;
        }
    }

    function formatConfigValue(value) {
        if (Array.isArray(value)) return value.join("  ·  ");
        if (typeof value === "boolean") return value ? "yes" : "no";
        if (value === null || value === undefined) return "-";
        return String(value);
    }

    function configSectionHtml(title, object) {
        const rows = Object.entries(object || {}).map(([key, value]) =>
            `<div class="kv-row"><span class="kv-key">${esc(humanizeKey(key))}</span><span class="kv-value">${esc(formatConfigValue(value))}</span></div>`).join("");
        return `<section class="cfg-section"><div class="cfg-title">${esc(title)}</div><div class="kv-grid">${rows}</div></section>`;
    }

    function renderConfigView(cfg) {
        const body = $("configBody");
        if (!cfg || typeof cfg !== "object") {
            body.innerHTML = `<div class="empty">Configuration response was empty.</div>`;
            return;
        }
        const general = { baseUrl: cfg.baseUrl, apiKeyConfigured: cfg.apiKeyConfigured };
        let html = configSectionHtml("General", general)
            + configSectionHtml("Engine", cfg.engine)
            + configSectionHtml("Worker", cfg.worker)
            + configSectionHtml("LLM provider (LLM + agent steps)", cfg.llm)
            + configSectionHtml("Security", cfg.security);
        if (Array.isArray(cfg.notes) && cfg.notes.length) {
            html += `<section class="cfg-section"><div class="cfg-title">Notes</div><ul class="config-notes">${cfg.notes.map((note) => `<li>${esc(note)}</li>`).join("")}</ul></section>`;
        }
        body.innerHTML = html;
    }

    function exportDashboardConfig() {
        const blob = new Blob([JSON.stringify(state.config, null, 2) + "\n"], { type: "application/json" });
        const url = URL.createObjectURL(blob);
        const link = document.createElement("a");
        link.href = url;
        link.download = "weft-dashboard-config.json";
        document.body.appendChild(link);
        link.click();
        link.remove();
        setTimeout(() => URL.revokeObjectURL(url), 1000);
        toast("Dashboard settings exported");
    }

    function importDashboardConfig(file) {
        const reader = new FileReader();
        reader.onload = () => {
            try {
                const parsed = JSON.parse(String(reader.result));
                if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
                    throw new Error("Expected a JSON object");
                }
                state.config = mergeConfig(parsed);
                saveConfig();
                applyConfig();
                if (state.stats) syncKpiCatalog();
                renderCustomizer();
                schedulePolling();
                renderKpis();
                renderFilters();
                renderRuns();
                toast("Dashboard settings imported");
            } catch (e) {
                toast("Import failed: " + e.message, true);
            } finally {
                $("cfgImportFile").value = "";
            }
        };
        reader.readAsText(file);
    }

    /* ---------------- visual workflow / agent builder ---------------- */

    const STEP_TYPES = ["llm", "http", "approval", "tool", "agent"];
    const NUMBER_FIELDS = new Set(["temperature", "maxTokens", "maxTurns", "maxToolCalls", "maxTotalTokens",
        "maxCostMicros", "maxIdenticalToolCalls", "timeoutSeconds", "requiredApprovals", "maxAttempts",
        "initialDelayMs", "multiplier", "maxDelayMs"]);

    function ensureTypeConfig(step, type) {
        if (type === "llm") step.llm = step.llm || { system: "", prompt: "" };
        else if (type === "http") step.http = step.http || { method: "GET", url: "" };
        else if (type === "approval") step.approval = step.approval || { description: "", timeoutSeconds: 3600 };
        else if (type === "tool") step.tool = step.tool || { name: "" };
        else if (type === "agent") step.agent = step.agent || { system: "", prompt: "" };
    }

    function builderFromDefinition(definition) {
        const def = definition && typeof definition === "object" ? definition : {};
        const steps = Array.isArray(def.steps) ? def.steps.map((raw) => {
            if (!raw || typeof raw !== "object") return { key: "step", type: "llm", llm: { system: "", prompt: "" } };
            const step = clone(raw);
            step.type = STEP_TYPES.includes(step.type) ? step.type : "llm";
            ensureTypeConfig(step, step.type);
            return step;
        }) : [];
        return { name: def.name || "", description: def.description || "", steps };
    }

    function nextStepKey(prefix) {
        const steps = (state.builder && state.builder.steps) || [];
        let n = 1;
        while (steps.some((step) => step.key === prefix + "_" + n)) n++;
        return prefix + "_" + n;
    }

    function addBuilderStep(type) {
        if (!state.builder) state.builder = { name: "", description: "", steps: [] };
        const step = { key: nextStepKey(type), type };
        ensureTypeConfig(step, type);
        if (type === "llm") step.llm = { system: "", prompt: "" };
        if (type === "http") step.http = { method: "GET", url: "" };
        if (type === "approval") step.approval = { description: "", timeoutSeconds: 3600 };
        if (type === "tool") step.tool = { name: "" };
        if (type === "agent") step.agent = { system: "", prompt: "" };
        state.builder.steps.push(step);
        renderBuilder();
        syncBuilderToJson();
        $("workflowEditorWrap").open = true;
    }

    function builderField(label, controlHtml, className) {
        return `<div class="builder-field${className ? " " + className : ""}"><span class="field-label">${label}</span>${controlHtml}</div>`;
    }

    function toolChipsHtml(stepIndex, agent) {
        if (!state.tools.length) {
            return `<div class="builder-hint">No tools are registered in this application. Register <code>@AgentTool</code> methods to expose them here.</div>`;
        }
        const selected = Array.isArray(agent.tools) ? agent.tools : [];
        return `<div class="tool-chip-list">` + state.tools.map((tool) => {
            const checked = selected.includes(tool.name);
            const title = (tool.description || "") + (tool.typedArguments ? " (typed args)" : " (context-only)");
            return `<label class="tool-chip${checked ? " on" : ""}" title="${esc(title)}">
                <input type="checkbox" data-b="agent-tool" data-step="${stepIndex}" data-tool="${esc(tool.name)}"${checked ? " checked" : ""}>
                <span>${esc(tool.name)}</span>
            </label>`;
        }).join("") + `</div>`;
    }

    function approvalToolOptions(current) {
        const names = ["*", ...toolNames()];
        if (!names.includes(current)) names.push(current);
        return names.map((name) =>
            `<option value="${esc(name)}"${name === current ? " selected" : ""}>${esc(name === "*" ? "* (any tool)" : name)}</option>`).join("");
    }

    function approvalsEditorHtml(step, index) {
        const agent = step.agent || {};
        const approvals = agent.toolApprovals && typeof agent.toolApprovals === "object" ? agent.toolApprovals : {};
        const entries = Object.entries(approvals);
        const rows = entries.map(([key, raw]) => {
            const policy = raw && typeof raw === "object" ? raw : {};
            const roles = Array.isArray(policy.approverRoles) ? policy.approverRoles.join(", ") : "";
            const num = (value) => (value === undefined || value === null ? "" : esc(value));
            return `<div class="approval-row">
                <select data-b="approval-key" data-step="${index}" data-key="${esc(key)}" title="Tool name or *">${approvalToolOptions(key)}</select>
                <input type="text" data-b="approval" data-step="${index}" data-key="${esc(key)}" data-prop="description" value="${esc(policy.description || "")}" placeholder="Approval prompt (template)" title="Prompt shown to approvers">
                <input type="number" data-b="approval" data-step="${index}" data-key="${esc(key)}" data-prop="timeoutSeconds" value="${num(policy.timeoutSeconds)}" placeholder="3600" min="1" title="Timeout seconds">
                <input type="text" data-b="approval" data-step="${index}" data-key="${esc(key)}" data-prop="approverRoles" value="${esc(roles)}" placeholder="Roles (e.g. REVIEWER, FINANCE)" title="Eligible roles, comma separated">
                <input type="number" data-b="approval" data-step="${index}" data-key="${esc(key)}" data-prop="requiredApprovals" value="${num(policy.requiredApprovals)}" placeholder="1" min="1" title="Required distinct approvals">
                <label class="checkbox cfg-check" title="Separation of duties (requester cannot approve)"><input type="checkbox" data-b="approval" data-step="${index}" data-key="${esc(key)}" data-prop="separationOfDuties"${policy.separationOfDuties ? " checked" : ""}><span>SoD</span></label>
                <button type="button" class="icon-btn danger" data-b="remove-approval" data-step="${index}" data-key="${esc(key)}" title="Remove approval policy">&#10005;</button>
            </div>`;
        }).join("");
        return `<div class="approval-rows">${rows}<button type="button" class="ghost-btn small" data-b="add-approval" data-step="${index}">+ Add tool approval</button></div>`;
    }

    function stepEditorHtml(step, index) {
        const type = step.type || "llm";
        const cfg = step[type] && typeof step[type] === "object" ? step[type] : {};
        const retry = step.retry && typeof step.retry === "object" ? step.retry : {};
        const val = (v) => esc(v === undefined || v === null ? "" : v);
        const toolHint = type === "tool" && toolByName(cfg.name)
            ? `<div class="builder-hint">${esc(toolByName(cfg.name).description || "Registered tool")}${toolByName(cfg.name).typedArguments ? " · typed arguments (JSON Schema available to the model)" : " · context-only tool"}</div>`
            : "";
        let fields = "";
        if (type === "llm") {
            fields = `
                ${builderField("System prompt", `<textarea rows="2" data-b="cfg" data-step="${index}" data-config="llm" data-prop="system" placeholder="Optional system instructions">${esc(cfg.system || "")}</textarea>`)}
                ${builderField("User prompt *", `<textarea rows="3" data-b="cfg" data-step="${index}" data-config="llm" data-prop="prompt" placeholder="Prompt, e.g. Classify {{ input.message }}">${esc(cfg.prompt || "")}</textarea>`)}
                <div class="builder-grid">
                    ${builderField("Model", `<input type="text" data-b="cfg" data-step="${index}" data-config="llm" data-prop="model" value="${val(cfg.model)}" placeholder="default model" spellcheck="false">`)}
                    ${builderField("Temperature", `<input type="number" step="0.1" min="0" max="2" data-b="cfg" data-step="${index}" data-config="llm" data-prop="temperature" value="${val(cfg.temperature)}" placeholder="0">`)}
                    ${builderField("Max tokens", `<input type="number" min="1" data-b="cfg" data-step="${index}" data-config="llm" data-prop="maxTokens" value="${val(cfg.maxTokens)}" placeholder="512">`)}
                    ${builderField("Strict JSON", `<label class="checkbox cfg-check builder-check"><input type="checkbox" data-b="cfg" data-step="${index}" data-config="llm" data-prop="expectJson"${cfg.expectJson ? " checked" : ""}><span>expectJson</span></label>`)}
                </div>`;
        } else if (type === "http") {
            const method = String(cfg.method || "GET").toUpperCase();
            fields = `
                <div class="builder-grid">
                    ${builderField("Method", `<select data-b="cfg" data-step="${index}" data-config="http" data-prop="method">${["GET", "POST", "PUT", "PATCH", "DELETE"].map((m) => `<option${m === method ? " selected" : ""}>${m}</option>`).join("")}</select>`)}
                    ${builderField("URL *", `<input type="text" data-b="cfg" data-step="${index}" data-config="http" data-prop="url" value="${val(cfg.url)}" placeholder="https://api.example.com or {{ baseUrl }}/..." spellcheck="false">`)}
                    ${builderField("Timeout (s)", `<input type="number" min="1" max="30" data-b="cfg" data-step="${index}" data-config="http" data-prop="timeoutSeconds" value="${val(cfg.timeoutSeconds)}" placeholder="10">`)}
                </div>
                ${builderField("Body (optional)", `<textarea rows="2" data-b="cfg" data-step="${index}" data-config="http" data-prop="body" placeholder='{"orderId":"{{ input.orderId }}"}'>${esc(cfg.body || "")}</textarea>`)}`;
        } else if (type === "approval") {
            fields = `
                ${builderField("Prompt template", `<textarea rows="2" data-b="cfg" data-step="${index}" data-config="approval" data-prop="description" placeholder="Approve refund of INR {{ input.amount }}?">${esc(cfg.description || "")}</textarea>`)}
                <div class="builder-grid">
                    ${builderField("Timeout (s)", `<input type="number" min="1" data-b="cfg" data-step="${index}" data-config="approval" data-prop="timeoutSeconds" value="${val(cfg.timeoutSeconds)}" placeholder="3600">`)}
                    ${builderField("Eligible roles", `<input type="text" data-b="cfg" data-step="${index}" data-config="approval" data-prop="approverRoles" value="${esc(Array.isArray(cfg.approverRoles) ? cfg.approverRoles.join(", ") : "")}" placeholder="any authenticated approver" spellcheck="false">`)}
                    ${builderField("Required approvals", `<input type="number" min="1" max="10" data-b="cfg" data-step="${index}" data-config="approval" data-prop="requiredApprovals" value="${val(cfg.requiredApprovals)}" placeholder="1">`)}
                    ${builderField("Separation of duties", `<label class="checkbox cfg-check builder-check"><input type="checkbox" data-b="cfg" data-step="${index}" data-config="approval" data-prop="separationOfDuties"${cfg.separationOfDuties ? " checked" : ""}><span>requester cannot approve</span></label>`)}
                </div>`;
        } else if (type === "tool") {
            fields = `
                ${builderField("Tool handler *", `<input type="text" list="weftToolsDatalist" data-b="cfg" data-step="${index}" data-config="tool" data-prop="name" value="${val(cfg.name)}" placeholder="registered tool name" spellcheck="false">`)}
                ${toolHint}`;
        } else if (type === "agent") {
            const profileName = cfg.profile || "";
            const profiles = state.profiles || [];
            const profileOptions = `<option value="">- none (inline config) -</option>` + profiles.map((p) =>
                `<option value="${esc(p.name)}"${p.name === profileName ? " selected" : ""}>${esc(p.name)} (v${esc(p.version)})</option>`).join("");
            if (profileName && !profiles.some((p) => p.name === profileName)) {
                profileOptions += `<option value="${esc(profileName)}" selected>${esc(profileName)} (missing?)</option>`;
            }
            const inherit = profileName ? " (blank = inherit from profile)" : "";
            fields = `
                <div class="builder-grid">
                    ${builderField("Agent profile", `<select data-b="cfg" data-step="${index}" data-config="agent" data-prop="profile">${profileOptions}</select>`)}
                    ${builderField("Model" + inherit, `<input type="text" data-b="cfg" data-step="${index}" data-config="agent" data-prop="model" value="${val(cfg.model)}" placeholder="default model" spellcheck="false">`)}
                    <div class="builder-field"><span class="field-label">Strict JSON output</span><label class="checkbox cfg-check builder-check"><input type="checkbox" data-b="cfg" data-step="${index}" data-config="agent" data-prop="expectJson"${cfg.expectJson ? " checked" : ""}><span>expectJson</span></label></div>
                </div>
                ${profileName ? `<div class="builder-hint">Unset fields inherit from profile <strong>${esc(profileName)}</strong>; fields filled here override it. Prompt is usually supplied inline.</div>` : ""}
                ${builderField("System prompt" + inherit, `<textarea rows="2" data-b="cfg" data-step="${index}" data-config="agent" data-prop="system" placeholder="You are a careful support agent..." spellcheck="false">${esc(cfg.system || "")}</textarea>`)}
                ${builderField("User prompt" + (profileName ? " (required unless the profile supplies one)" : " *"), `<textarea rows="3" data-b="cfg" data-step="${index}" data-config="agent" data-prop="prompt" placeholder="Order: {{ input.orderId }} | {{ input.message }}" spellcheck="false">${esc(cfg.prompt || "")}</textarea>`)}
                <div class="builder-grid">
                    ${builderField("Temperature", `<input type="number" step="0.1" min="0" max="2" data-b="cfg" data-step="${index}" data-config="agent" data-prop="temperature" value="${val(cfg.temperature)}" placeholder="0">`)}
                    ${builderField("Max tokens/turn", `<input type="number" min="1" data-b="cfg" data-step="${index}" data-config="agent" data-prop="maxTokens" value="${val(cfg.maxTokens)}" placeholder="512">`)}
                    ${builderField("Max turns", `<input type="number" min="1" max="32" data-b="cfg" data-step="${index}" data-config="agent" data-prop="maxTurns" value="${val(cfg.maxTurns)}" placeholder="8">`)}
                    ${builderField("Max tool calls", `<input type="number" min="0" max="128" data-b="cfg" data-step="${index}" data-config="agent" data-prop="maxToolCalls" value="${val(cfg.maxToolCalls)}" placeholder="16">`)}
                </div>
                <div class="builder-grid">
                    ${builderField("Max identical calls", `<input type="number" min="1" max="10" data-b="cfg" data-step="${index}" data-config="agent" data-prop="maxIdenticalToolCalls" value="${val(cfg.maxIdenticalToolCalls)}" placeholder="2">`)}
                    ${builderField("Token budget", `<input type="number" min="1" data-b="cfg" data-step="${index}" data-config="agent" data-prop="maxTotalTokens" value="${val(cfg.maxTotalTokens)}" placeholder="unlimited">`)}
                    ${builderField("Cost budget (micros)", `<input type="number" min="0" data-b="cfg" data-step="${index}" data-config="agent" data-prop="maxCostMicros" value="${val(cfg.maxCostMicros)}" placeholder="unlimited">`)}
                </div>
                <div class="builder-field"><span class="field-label">Tool allowlist${profileName ? " (checked tools override the profile; leave all unchecked to inherit)" : " (only checked tools are exposed to the model)"}</span>${toolChipsHtml(index, cfg)}</div>
                ${builderField("Output schema JSON <span class=\"cfg-note-inline\">(optional; implies strict JSON final answer)</span>", `<textarea rows="3" data-b="cfg" data-step="${index}" data-config="agent" data-prop="outputSchema" data-json="true" placeholder='{"type":"object","properties":{"status":{"type":"string"}},"required":["status"]}' spellcheck="false">${esc(cfg.outputSchema ? JSON.stringify(cfg.outputSchema, null, 2) : "")}</textarea>`)}
                <div class="builder-field"><span class="field-label">Per-tool approvals</span>${approvalsEditorHtml(step, index)}</div>`;
        }
        return `<div class="step-editor" data-step-card="${index}">
            <div class="step-editor-head">
                <span class="step-index">${String(index + 1).padStart(2, "0")}</span>
                <input class="builder-key" type="text" data-b="step" data-step="${index}" data-prop="key" value="${val(step.key)}" placeholder="key" title="Step key (identified in outputs and expressions)" spellcheck="false">
                <select data-b="step" data-step="${index}" data-prop="type" title="Step type">${STEP_TYPES.map((t) => `<option value="${t}"${t === type ? " selected" : ""}>${t}</option>`).join("")}</select>
                <input class="builder-name" type="text" data-b="step" data-step="${index}" data-prop="name" value="${val(step.name)}" placeholder="Label" title="Step label" spellcheck="false">
                <button type="button" class="icon-btn" data-b="move-step" data-step="${index}" data-dir="-1" title="Move step up"${index === 0 ? " disabled" : ""}>&#8593;</button>
                <button type="button" class="icon-btn" data-b="move-step" data-step="${index}" data-dir="1" title="Move step down"${index === state.builder.steps.length - 1 ? " disabled" : ""}>&#8595;</button>
                <button type="button" class="icon-btn danger" data-b="remove-step" data-step="${index}" title="Remove step">&#10005;</button>
            </div>
            <div class="step-editor-body">
                <div class="builder-grid">
                    ${builderField("When (optional expression)", `<input type="text" data-b="step" data-step="${index}" data-prop="when" value="${val(step.when)}" placeholder="input.amount &gt; 250 or steps.triage.output.risk == 'high'" spellcheck="false">`)}
                    ${builderField("Retry attempts", `<input type="number" min="1" max="10" data-b="retry" data-step="${index}" data-prop="maxAttempts" value="${val(retry.maxAttempts)}" placeholder="1">`)}
                    ${builderField("Initial delay (ms)", `<input type="number" min="0" data-b="retry" data-step="${index}" data-prop="initialDelayMs" value="${val(retry.initialDelayMs)}" placeholder="250">`)}
                    ${builderField("Multiplier", `<input type="number" step="0.1" min="1" data-b="retry" data-step="${index}" data-prop="multiplier" value="${val(retry.multiplier)}" placeholder="2.0">`)}
                    ${builderField("Max delay (ms)", `<input type="number" min="0" data-b="retry" data-step="${index}" data-prop="maxDelayMs" value="${val(retry.maxDelayMs)}" placeholder="5000">`)}
                </div>
                <div class="builder-config-fields">${fields}</div>
            </div>
        </div>`;
    }

    function renderBuilder() {
        const host = $("workflowBuilder");
        if (!host) return;
        const toolsList = `<datalist id="weftToolsDatalist">${toolNames().map((name) => `<option value="${esc(name)}"></option>`).join("")}</datalist>`;
        if (!state.builder) {
            host.innerHTML = toolsList + `<div class="empty">No workflow loaded. Select one above, or press <strong>New JSON</strong> to start from a template.</div>`;
            return;
        }
        const b = state.builder;
        const steps = Array.isArray(b.steps) ? b.steps : [];
        host.innerHTML = toolsList + `
            <div class="builder-top">
                <div class="cfg-row">
                    <div>${builderField("Workflow name *", `<input type="text" data-b="workflow" data-prop="name" value="${esc(b.name || "")}" placeholder="refund-triage" spellcheck="false">`)}</div>
                    <div>${builderField("Description", `<input type="text" data-b="workflow" data-prop="description" value="${esc(b.description || "")}" placeholder="Optional summary" spellcheck="false">`)}</div>
                </div>
                <div class="builder-steps">${steps.length ? steps.map((step, index) => stepEditorHtml(step, index)).join("") : `<div class="empty">No steps yet - add one below.</div>`}</div>
                <div class="builder-add"><span class="field-label">Add step</span>${STEP_TYPES.map((type) => `<button type="button" class="ghost-btn small" data-b="add-step" data-type="${type}">+ ${type.toUpperCase()}</button>`).join("")}</div>
            </div>`;
    }

    function cleanEmpty(raw) {
        const out = raw && typeof raw === "object" ? clone(raw) : {};
        for (const key of Object.keys(out)) {
            const value = out[key];
            if (value === "" || value === null || value === undefined) delete out[key];
            else if (Array.isArray(value) && value.length === 0) delete out[key];
            else if (value && typeof value === "object" && !Array.isArray(value) && Object.keys(value).length === 0) delete out[key];
        }
        return out;
    }

    function cleanBuilderStep(step) {
        const type = STEP_TYPES.includes(step.type) ? step.type : "llm";
        const out = { key: (step.key || "").trim(), type };
        if ((step.name || "").trim()) out.name = step.name.trim();
        if ((step.when || "").trim()) out.when = step.when.trim();
        const retry = cleanEmpty(step.retry);
        if (Object.keys(retry).length) out.retry = retry;
        for (const [key, value] of Object.entries(step)) {
            if (["key", "name", "type", "when", "retry", "llm", "http", "approval", "tool", "agent"].includes(key)) continue;
            out[key] = clone(value);
        }
        const cfg = cleanEmpty(step[type]);
        if (type === "agent") {
            if (!cfg.prompt && cfg.profile) delete cfg.prompt;
            if (Array.isArray(cfg.tools) && cfg.tools.length === 0) delete cfg.tools;
        }
        out[type] = cfg;
        return out;
    }

    function cleanBuilderDefinition() {
        const b = state.builder || { name: "", description: "", steps: [] };
        const definition = { name: (b.name || "").trim(), description: (b.description || "").trim(), steps: (b.steps || []).map(cleanBuilderStep) };
        if (!definition.description) delete definition.description;
        return definition;
    }

    function syncBuilderToJson() {
        if (!state.builder) return;
        $("workflowJson").value = pretty(cleanBuilderDefinition());
        state.workflowJsonDirty = true;
    }

    function setEditorMode(mode) {
        if (mode === state.editorMode) return;
        if (mode === "builder") {
            let parsed;
            try {
                parsed = JSON.parse($("workflowJson").value || "{}");
            } catch (e) {
                setWorkflowMsg("Fix the JSON before switching to the visual builder: " + e.message, "error");
                return;
            }
            if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
                setWorkflowMsg("Workflow JSON must be an object before switching to the visual builder.", "error");
                return;
            }
            state.builder = builderFromDefinition(parsed);
            state.editorMode = "builder";
            renderBuilder();
        } else {
            if (state.builder) syncBuilderToJson();
            state.editorMode = "json";
        }
        $("builderTabBtn").classList.toggle("active", state.editorMode === "builder");
        $("jsonTabBtn").classList.toggle("active", state.editorMode === "json");
        $("workflowBuilder").hidden = state.editorMode !== "builder";
        $("workflowJsonPane").hidden = state.editorMode !== "json";
        if (state.editorMode === "json") $("workflowJson").focus();
    }

    function parseBuilderField(target, el) {
        const prop = el.dataset.prop;
        if (!prop) return true;
        if (el.type === "checkbox") {
            target[prop] = el.checked;
            return true;
        }
        const raw = el.value;
        if (el.dataset.json === "true") {
            if (!raw.trim()) {
                delete target[prop];
                el.classList.remove("invalid");
                return true;
            }
            try {
                const wasInvalid = el.classList.contains("invalid");
                target[prop] = JSON.parse(raw);
                el.classList.remove("invalid");
                if (wasInvalid) setWorkflowMsg("", "error");
                return true;
            } catch (e) {
                el.classList.add("invalid");
                setWorkflowMsg("Invalid JSON in " + prop + ": " + e.message, "error");
                return false;
            }
        }
        if (prop === "approverRoles") {
            const roles = raw.split(",").map((role) => role.trim()).filter(Boolean);
            if (roles.length) target[prop] = roles;
            else delete target[prop];
            return true;
        }
        if (NUMBER_FIELDS.has(prop)) {
            if (raw.trim() === "") {
                delete target[prop];
                return true;
            }
            const number = Number(raw);
            if (Number.isFinite(number)) {
                target[prop] = number;
                return true;
            }
            el.classList.add("invalid");
            return false;
        }
        if (raw === "") delete target[prop];
        else target[prop] = raw;
        return true;
    }

    function builderStep(index) {
        return state.builder && state.builder.steps ? state.builder.steps[index] : null;
    }

    function onBuilderInput(el) {
        if (!state.builder || !el || !el.dataset || !el.dataset.b) return;
        const kind = el.dataset.b;
        const step = builderStep(Number(el.dataset.step));
        if (kind === "workflow") {
            state.builder[el.dataset.prop] = el.value;
            syncBuilderToJson();
            return;
        }
        if (kind === "step" && step) {
            if (el.dataset.prop === "type") return;
            if (parseBuilderField(step, el)) syncBuilderToJson();
            return;
        }
        if (kind === "retry" && step) {
            step.retry = step.retry || {};
            if (parseBuilderField(step.retry, el)) {
                if (!Object.keys(step.retry).length) delete step.retry;
                syncBuilderToJson();
            }
            return;
        }
        if (kind === "cfg" && step) {
            const key = el.dataset.config;
            step[key] = step[key] || {};
            if (parseBuilderField(step[key], el)) syncBuilderToJson();
            return;
        }
        if (kind === "approval" && step) {
            step.agent = step.agent || {};
            step.agent.toolApprovals = step.agent.toolApprovals || {};
            const policy = step.agent.toolApprovals[el.dataset.key];
            if (policy && parseBuilderField(policy, el)) syncBuilderToJson();
        }
    }

    function onBuilderAction(el) {
        if (!el || !el.dataset || !el.dataset.b) return;
        const kind = el.dataset.b;
        const index = Number(el.dataset.step);
        if (kind === "add-step") {
            addBuilderStep(el.dataset.type);
            return;
        }
        const step = builderStep(index);
        if (!step) return;
        if (kind === "remove-step") {
            state.builder.steps.splice(index, 1);
            renderBuilder();
            syncBuilderToJson();
            return;
        }
        if (kind === "move-step") {
            const dir = Number(el.dataset.dir);
            const target = index + dir;
            if (target < 0 || target >= state.builder.steps.length) return;
            const steps = state.builder.steps;
            const tmp = steps[index];
            steps[index] = steps[target];
            steps[target] = tmp;
            renderBuilder();
            syncBuilderToJson();
            return;
        }
        if (kind === "agent-tool") {
            const card = el.closest(".step-editor");
            const names = card ? Array.from(card.querySelectorAll('[data-b="agent-tool"]:checked')).map((box) => box.dataset.tool) : [];
            step.agent = step.agent || {};
            if (names.length) step.agent.tools = names;
            else delete step.agent.tools;
            el.closest(".tool-chip")?.classList.toggle("on", el.checked);
            syncBuilderToJson();
            return;
        }
        if (kind === "add-approval") {
            step.agent = step.agent || {};
            const approvals = step.agent.toolApprovals = step.agent.toolApprovals || {};
            let key = "*";
            if (Object.prototype.hasOwnProperty.call(approvals, "*")) {
                const used = new Set(Object.keys(approvals));
                key = toolNames().find((name) => !used.has(name));
                if (!key) {
                    let n = 2;
                    while (used.has("tool_" + n)) n++;
                    key = "tool_" + n;
                }
            }
            approvals[key] = { description: "Approve tool call '{{ tool.name }}'?", timeoutSeconds: 3600 };
            renderBuilder();
            syncBuilderToJson();
            return;
        }
        if (kind === "remove-approval") {
            if (step.agent && step.agent.toolApprovals) {
                delete step.agent.toolApprovals[el.dataset.key];
                if (!Object.keys(step.agent.toolApprovals).length) delete step.agent.toolApprovals;
            }
            renderBuilder();
            syncBuilderToJson();
            return;
        }
        if (kind === "approval-key") {
            if (!step.agent || !step.agent.toolApprovals) return;
            const oldKey = el.dataset.key;
            const newKey = el.value;
            if (oldKey === newKey) return;
            const approvals = step.agent.toolApprovals;
            const next = {};
            for (const [key, value] of Object.entries(approvals)) {
                if (key === oldKey) next[newKey] = value;
                else next[key] = value;
            }
            step.agent.toolApprovals = next;
            renderBuilder();
            syncBuilderToJson();
            return;
        }
        if (kind === "step" && el.dataset.prop === "type") {
            const nextType = STEP_TYPES.includes(el.value) ? el.value : "llm";
            step.type = nextType;
            ensureTypeConfig(step, nextType);
            renderBuilder();
            syncBuilderToJson();
            return;
        }
        if (kind === "cfg" && el.dataset.prop === "profile") {
            const key = el.dataset.config;
            step[key] = step[key] || {};
            if (el.value) step[key].profile = el.value;
            else delete step[key].profile;
            renderBuilder();
            syncBuilderToJson();
            return;
        }
        // Generic change events (checkboxes, selects, text blur).
        if (kind === "retry") {
            step.retry = step.retry || {};
            if (parseBuilderField(step.retry, el)) {
                if (!Object.keys(step.retry).length) delete step.retry;
                syncBuilderToJson();
            }
        } else if (kind === "cfg") {
            step[el.dataset.config] = step[el.dataset.config] || {};
            if (parseBuilderField(step[el.dataset.config], el)) syncBuilderToJson();
        } else if (kind === "step") {
            if (parseBuilderField(step, el)) syncBuilderToJson();
        } else if (kind === "approval" && step.agent && step.agent.toolApprovals && step.agent.toolApprovals[el.dataset.key]) {
            if (parseBuilderField(step.agent.toolApprovals[el.dataset.key], el)) syncBuilderToJson();
        }
    }

    /* ---------------- runs list ---------------- */

    function inputSummary(input) {
        if (!input || typeof input !== "object") return "";
        const entries = Object.entries(input).filter(([key, value]) =>
            key !== "message" && (typeof value === "string" || typeof value === "number" || typeof value === "boolean"));
        const primaryKey = /^(orderId|id|reference|name|customerName|subject|title|email)$/i;
        const prioritized = entries.filter(([key]) => primaryKey.test(key));
        const numeric = entries.filter(([key, value]) => typeof value === "number" && !primaryKey.test(key));
        const rest = entries.filter(([key, value]) => !primaryKey.test(key) && typeof value !== "number");
        return [...prioritized, ...numeric, ...rest].slice(0, 2).map(([key, value]) => {
            let shown = String(value);
            if (shown.length > 26) shown = shown.slice(0, 25) + "…";
            return key + "=" + shown;
        }).join(" · ");
    }

    function filteredRuns() {
        const q = state.search.trim().toLowerCase();
        if (!q) return state.runs;
        return state.runs.filter((run) => JSON.stringify(run).toLowerCase().includes(q) || run.id.toLowerCase().includes(q));
    }

    function runItemHtml(run) {
        const selected = run.id === state.selectedRunId ? " selected" : "";
        const active = run.status === "RUNNING" || run.status === "WAITING_APPROVAL" || run.status === "RETRY_SCHEDULED";
        const pulse = active ? " pulse" : "";
        const title = inputSummary(run.input) || run.workflow;
        const step = run.currentStepKey ? "at " + run.currentStepKey : (run.status === "SUCCEEDED" ? "all steps done" : "");
        const subtitle = run.workflow + " v" + run.workflowVersion + " · " + run.stepsTotal + " step" + (run.stepsTotal === 1 ? "" : "s");
        return `<button type="button" class="run-item${selected}" data-run-id="${esc(run.id)}">
            <div class="run-item-top">
                <span class="run-item-title">${esc(title)}</span>
                <span class="pill ${esc(run.status)}${pulse}">${esc(run.status)}</span>
            </div>
            <div class="run-item-sub">${esc(subtitle)}</div>
            <div class="run-item-meta">
                <span class="step-now">${esc(step)}</span>
                <span>${esc(shortId(run.id))} · ${esc(fmtDuration(run.durationMs))} · ${esc(ago(run.createdAt))}</span>
            </div>
        </button>`;
    }

    function renderRuns() {
        const list = $("runsList");
        if (!state.canAccess) {
            $("runsMeta").textContent = "";
            list.innerHTML = `<div class="empty">Sign in to load runs.</div>`;
            return;
        }
        const items = filteredRuns();
        const total = state.runs.length;
        $("runsMeta").textContent = items.length + " of " + total + " loaded · limit " + state.config.runLimit + (state.filter ? " · " + state.filter : "");
        if (!items.length) {
            const msg = total ? "No runs match the search." : (state.filter ? "No runs with this status." : "No runs yet. Submit one from the left.");
            list.innerHTML = `<div class="empty">${esc(msg)}</div>`;
            return;
        }
        list.innerHTML = items.map(runItemHtml).join("");
    }

    async function loadRuns() {
        const query = "/api/runs?limit=" + encodeURIComponent(state.config.runLimit)
            + (state.filter ? "&status=" + encodeURIComponent(state.filter) : "");
        const res = await api(query);
        state.runs = Array.isArray(res.body) ? res.body : [];
        renderRuns();
    }

    /* ---------------- run detail ---------------- */

    function approvalVotesHtml(decisions, extraClass) {
        if (!decisions || !decisions.length) return "";
        return `<div class="approval-votes ${extraClass || ""}">` + decisions.map((d) => {
            const roles = d.roles && d.roles.length ? `<span class="vote-roles">${esc(d.roles.join(", "))}</span>` : "";
            const comment = d.comment ? `<span class="vote-comment">"${esc(d.comment)}"</span>` : "";
            return `<div class="approval-vote ${esc(d.decision)}">
                <span class="vote-subject">${esc(d.subject)}</span>
                <span class="vote-decision">${d.decision === "approve" ? "approved" : "rejected"}</span>
                ${roles}${comment}
            </div>`;
        }).join("") + `</div>`;
    }

    function agentTimelineHtml(agent) {
        if (!agent) return "";
        const calls = agent.toolCalls || [];
        const transcript = agent.transcript || [];
        const cost = "$" + (Number(agent.costMicros || 0) / 1e6).toFixed(6);
        let html = `<div class="agent-panel">
            <div class="agent-summary">
                <span class="policy-chip">model: ${esc(agent.model || "-")}</span>
                <span class="policy-chip">turns: ${esc(agent.turns)}</span>
                <span class="policy-chip">tool calls: ${esc(agent.toolCallCount)}</span>
                <span class="policy-chip">tokens: ${esc(agent.promptTokens)} in / ${esc(agent.completionTokens)} out</span>
                <span class="policy-chip">est. ${esc(cost)}</span>
                ${agent.status ? `<span class="policy-chip">state: ${esc(agent.status)}</span>` : ""}
                ${agent.stopReason ? `<span class="policy-chip on">stop: ${esc(agent.stopReason)}</span>` : ""}
            </div>
            ${agent.finalOutput != null ? `<div class="agent-call-args"><span class="k">final</span> <code>${esc(typeof agent.finalOutput === "string" ? agent.finalOutput : JSON.stringify(agent.finalOutput))}</code></div>` : ""}`;
        if (calls.length) {
            html += `<div class="agent-calls">` + calls.map((c) => {
                const decisions = c.decisions || [];
                const args = c.arguments && Object.keys(c.arguments).length ? JSON.stringify(c.arguments) : "";
                const pill = c.status === "SUCCEEDED" ? "SUCCEEDED"
                    : c.status === "AWAITING_APPROVAL" ? "WAITING_APPROVAL" : "FAILED";
                let result = "";
                if (c.status === "SUCCEEDED" && c.result != null) result = `<pre class="json">${esc(pretty(c.result))}</pre>`;
                if (c.error) result = `<div class="step-error">${esc(c.error)}</div>`;
                return `<div class="agent-call">
                    <div class="agent-call-head">
                        <span class="step-index">${String(c.sequence || 0).padStart(2, "0")}</span>
                        <span class="step-key">${esc(c.tool)}</span>
                        <span class="pill ${pill}">${esc(c.status)}</span>
                        ${c.durationMs != null ? `<span class="step-dur">${esc(fmtDuration(c.durationMs))}</span>` : ""}
                    </div>
                    <div class="agent-call-meta"><code>${esc(c.toolCallId)}</code> &rarr; <code>${esc(c.idempotencyKey)}</code></div>
                    ${args ? `<div class="agent-call-args"><span class="k">args</span> <code>${esc(args)}</code></div>` : ""}
                    ${c.approvalPrompt ? `<div class="approval-prompt">${esc(c.approvalPrompt)}</div>` : ""}
                    ${approvalVotesHtml(decisions)}
                    ${c.approvedBy ? `<div class="approval-decided">Decided by <strong>${esc(c.approvedBy)}</strong>${c.decidedAt ? ` - ${esc(ago(c.decidedAt))}` : ""}</div>` : ""}
                    ${result}
                </div>`;
            }).join("") + `</div>`;
        }
        if (transcript.length) {
            html += `<details class="agent-transcript"><summary>Agent transcript - ${transcript.length} message(s)</summary>` + transcript.map((m) => {
                const tc = m.toolCalls && m.toolCalls.length
                    ? `<div class="agent-call-meta">tool calls: ${m.toolCalls.map((t) => `<code>${esc(t.name)}(${esc(JSON.stringify(t.arguments || {}))})</code>`).join(" ")}</div>`
                    : "";
                const role = m.role === "tool" ? `tool: ${esc(m.toolName || "")} [${esc(m.toolCallId || "")}]` : esc(m.role);
                return `<div class="agent-message role-${esc(m.role)}"><div class="agent-message-role">${role}</div><pre class="json">${esc(m.content || "")}</pre>${tc}</div>`;
            }).join("") + `</details>`;
        }
        html += `</div>`;
        return html;
    }

    function eventClass(type) {
        if (type.indexOf("fail") >= 0 || type.indexOf("reject") >= 0 || type.indexOf("expire") >= 0
            || type.indexOf("guardrail") >= 0 || type.indexOf("denied") >= 0 || type.indexOf("budget") >= 0
            || type.indexOf("loop_stopped") >= 0) return "failed";
        if (type.indexOf("succeeded") >= 0 || type.indexOf("approved") >= 0) return "succeeded";
        if (type.indexOf("approval") >= 0 || type.indexOf("lease") >= 0 || type.indexOf("retry") >= 0) return "waiting";
        return "";
    }

    function stepCard(step) {
        const status = step.status;
        let cls = "step-card";
        let pulse = "";
        if (status === "SUCCEEDED") cls += " is-succeeded";
        else if (status === "FAILED") cls += " is-failed";
        else if (status === "WAITING_APPROVAL") { cls += " is-waiting"; pulse = " pulse"; }
        else if (status === "SKIPPED") cls += " is-skipped";
        else if (status === "RUNNING" || status === "RETRY_SCHEDULED" || status === "QUEUED") { cls += " is-active"; pulse = " pulse"; }

        const isApproval = step.type === "approval";
        // Agent steps expose the pending tool-call policy through the same fields while parked.
        const policyStep = isApproval || (step.type === "agent" && step.approvalsRequired != null);
        const decisions = step.approvalDecisions || [];
        const required = step.approvalsRequired || 1;
        const approvedVotes = decisions.filter((d) => d.decision === "approve").length;
        const roles = step.approverRoles || [];
        const duration = step.durationMs != null ? fmtDuration(step.durationMs) : "";

        let html = `<div class="${cls}">
            <div class="step-head">
                <span class="step-index">${String((step.index || 0) + 1).padStart(2, "0")}</span>
                <span class="step-key">${esc(step.key)}</span>
                <span class="type-badge type-${esc(step.type)}">${esc(step.type)}</span>
                <span class="step-name">${esc(step.name || "")}</span>
                <span class="attempt-count">try ${esc(step.attempt)}/${esc(step.maxAttempts)}</span>
                <span class="pill ${esc(status)}${pulse}">${esc(status === "RETRY_SCHEDULED" ? "RETRYING" : status)}</span>
                ${duration ? `<span class="step-dur">${esc(duration)}</span>` : ""}
            </div>`;

        if (policyStep) {
            const policy = [];
            policy.push(`<span class="policy-chip">roles: ${roles.length ? esc(roles.join(", ")) : "any authenticated"}</span>`);
            policy.push(`<span class="policy-chip">quorum: ${esc(required)} distinct approver${required === 1 ? "" : "s"}</span>`);
            if (step.separationOfDuties != null) {
                policy.push(`<span class="policy-chip${step.separationOfDuties ? " on" : ""}">separation of duties: ${step.separationOfDuties ? "ON" : "off"}</span>`);
            }
            if (step.approvalTimeoutSeconds != null) {
                policy.push(`<span class="policy-chip">timeout: ${esc(fmtTimeout(step.approvalTimeoutSeconds))}</span>`);
            }
            html += `<div class="step-policy">${policy.join("")}</div>`;
        }

        if (status === "WAITING_APPROVAL" && step.approvalPrompt) {
            const draft = state.drafts[step.id] || "";
            const disabled = state.deciding ? " disabled" : "";
            html += `<div class="approval-box">
                <div class="approval-label">Human decision required · ${approvedVotes} of ${required} approvals</div>
                <div class="approval-prompt">${esc(step.approvalPrompt)}</div>
                <div class="approval-expiry">expires in ${esc(remaining(step.approvalExpiresAt))} · attempt ${esc(step.attempt)} of ${esc(step.maxAttempts)}</div>
                ${approvalVotesHtml(decisions)}
                <div class="approval-form">
                    <input type="text" maxlength="500" placeholder="Optional comment for the audit log" data-comment="${esc(step.id)}" value="${esc(draft)}">
                    <button type="button" class="reject-btn" data-decision="reject" data-step="${esc(step.id)}"${disabled}>Reject</button>
                    <button type="button" class="approve-btn" data-decision="approve" data-step="${esc(step.id)}"${disabled}>${required > 1 && approvedVotes < required ? "Approve (vote)" : "Approve &amp; resume"}</button>
                </div>
                <div class="approval-actor">Acting as <strong>${esc(authLabel(state.auth))}</strong>${state.auth ? "" : (state.canAccess ? " (open API)" : "")}. ${required > 1 ? `Distinct eligible approvers are required (${required}). ` : ""}Eligibility, quorum and separation of duties are enforced by the engine.</div>
            </div>`;
        }

        if (step.approvedBy) {
            const approved = step.output && step.output.approved === true;
            const comment = step.output && step.output.comment ? ` — "${esc(step.output.comment)}"` : "";
            html += `<div class="approval-decided">${approved ? "Approved" : "Rejected"} by <strong>${esc(step.approvedBy)}</strong>${comment} · ${esc(ago(step.decidedAt))}</div>`;
        }
        if (step.agent) html += agentTimelineHtml(step.agent);
        if (decisions.length && status !== "WAITING_APPROVAL" && isApproval) {
            html += approvalVotesHtml(decisions);
        }

        if (step.attempts && step.attempts.length && status !== "SKIPPED" && !isApproval) {
            html += `<div class="attempts">` + step.attempts.map((a) => {
                const label = a.status === "LEASE_EXPIRED" ? "LEASE EXPIRED" : a.status;
                return `<span class="attempt-chip ${esc(a.status)}" title="${esc(a.error || "")}"><span class="dot"></span>#${esc(a.attempt)} ${esc(label)} · ${esc(fmtDuration(a.durationMs))}</span>`;
            }).join("") + `</div>`;
        }

        if (step.error) html += `<div class="step-error">${esc(step.error)}</div>`;

        if (step.llm) {
            const cost = step.llm.costMicros != null ? "$" + (Number(step.llm.costMicros) / 1e6).toFixed(6) : "–";
            html += `<div class="llm-usage">
                <span>${esc(step.llm.model || "model")}</span>
                <span>${step.llm.promptTokens != null ? esc(step.llm.promptTokens) + " in" : ""}</span>
                <span>${step.llm.completionTokens != null ? esc(step.llm.completionTokens) + " out" : ""}</span>
                <span>est. ${esc(cost)}</span>
            </div>`;
        }

        if (step.output != null && status === "SUCCEEDED" && !isApproval && !step.agent) {
            html += `<div class="step-output"><details class="output-details" open><summary>Output</summary><pre class="json">${esc(pretty(step.output))}</pre></details></div>`;
        }

        html += `</div>`;
        return html;
    }

    function renderDetail() {
        const run = state.detail;
        const empty = $("detailEmpty");
        const container = $("runDetail");
        if (!run) {
            empty.hidden = false;
            container.hidden = true;
            container.innerHTML = "";
            return;
        }
        empty.hidden = true;
        container.hidden = false;

        const input = run.input || {};
        const steps = run.steps || [];
        const events = run.events || [];
        const waitingStep = steps.find((s) => s.status === "WAITING_APPROVAL");

        let html = `<div class="detail-head">
            <div>
                <div class="detail-title">
                    <span class="order">${esc(run.workflow)}</span>
                    <span class="chip subtle">v${esc(run.workflowVersion)}</span>
                    <span class="pill ${esc(run.status)}${run.status === "RUNNING" || run.status === "WAITING_APPROVAL" ? " pulse" : ""}">${esc(run.status)}</span>
                </div>
                <div class="detail-id" title="${esc(run.id)}">run ${esc(run.id)}</div>
            </div>
            <div class="detail-facts">
                <div class="fact"><span class="k">Created by</span><span class="v">${esc(run.createdBy || "–")}</span></div>
                <div class="fact"><span class="k">Elapsed</span><span class="v">${esc(fmtDuration(run.durationMs))}</span></div>
                <div class="fact"><span class="k">Steps run</span><span class="v">${steps.filter((s) => s.status !== "SKIPPED").length}/${steps.length}</span></div>
                <div class="fact"><span class="k">Created</span><span class="v">${esc(ago(run.createdAt))}</span></div>
            </div>
        </div>`;

        if (run.status === "FAILED") {
            html += `<div class="banner error">
                <div class="banner-body"><strong>Run failed.</strong> ${esc(run.error || "No error message recorded.")}</div>
                <button type="button" class="retry-btn" data-action="retry"${state.retrying ? " disabled" : ""}>${state.retrying ? "Retrying…" : "Retry failed step"}<span class="retry-note">ADMIN role required</span></button>
            </div>`;
        } else if (run.status === "WAITING_APPROVAL" && waitingStep) {
            html += `<div class="banner waiting"><div class="banner-body"><strong>Durable wait.</strong> The run is parked in PostgreSQL with no worker or lease held. It survives restarts and can be decided from any instance.</div></div>`;
        } else if (run.status === "SUCCEEDED") {
            html += `<div class="banner ok"><div class="banner-body"><strong>Completed.</strong> Run finished ${esc(run.finishedAt ? ago(run.finishedAt) : "")} in ${esc(fmtDuration(run.durationMs))}.</div></div>`;
        }

        html += `<div class="section-label">Input</div><div class="input-json"><pre class="json">${esc(pretty(input))}</pre></div>`;

        html += `<div class="section-label">Step timeline</div><div class="steps">${steps.map(stepCard).join("")}</div>`;

        html += `<div class="events"><details>
            <summary>Audit log — ${events.length} events (append-only, same transaction as each state change)</summary>
            <div class="events-list">${events.map((ev) => `<div class="event-row">
                <span class="event-seq">${String(ev.seq).padStart(2, "0")}</span>
                <span class="event-type ${eventClass(ev.type)}">${esc(ev.type)}</span>
                <span class="event-time" title="${esc(ev.createdAt || "")}">${esc(clock(ev.createdAt))}</span>
                <span class="event-payload">${esc(Object.keys(ev.payload || {}).length ? JSON.stringify(ev.payload) : "")}</span>
            </div>`).join("")}</div>
        </details></div>`;

        html += `<details class="raw-details"><summary>Raw RunDetail JSON</summary><pre class="json">${esc(pretty(run))}</pre></details>`;

        container.innerHTML = html;
    }

    async function refreshDetail() {
        const id = state.selectedRunId;
        if (!id) return;
        const res = await api("/api/runs/" + encodeURIComponent(id));
        if (state.selectedRunId !== id) return;
        const sig = JSON.stringify(res.body);
        if (sig !== state.detailSig) {
            state.detailSig = sig;
            state.detail = res.body;
            renderDetail();
        }
    }

    async function selectRun(runId) {
        if (!runId) return;
        state.selectedRunId = runId;
        state.detail = null;
        state.detailSig = "";
        state.retrying = false;
        renderRuns();
        $("detailEmpty").hidden = true;
        const container = $("runDetail");
        container.hidden = false;
        container.innerHTML = `<div class="empty">Loading run…</div>`;
        try {
            await refreshDetail();
            if (!state.detail && state.selectedRunId === runId) {
                container.innerHTML = `<div class="empty">Run details are not available.</div>`;
            }
        } catch (e) {
            if (e.status !== 401 && state.selectedRunId === runId) {
                container.innerHTML = `<div class="empty">Could not load run: ${esc(errorMessage(e))}</div>`;
            }
        }
    }

    async function decide(stepId, decision) {
        const run = state.detail;
        if (!run || state.deciding) return;
        state.deciding = true;
        renderDetail();
        try {
            const comment = (state.drafts[stepId] || "").trim();
            const res = await api("/api/runs/" + encodeURIComponent(run.id) + "/steps/" + encodeURIComponent(stepId) + "/decision", {
                method: "POST",
                body: JSON.stringify({ decision: decision, comment: comment })
            });
            delete state.drafts[stepId];
            if (state.selectedRunId === res.body.id) {
                state.detail = res.body;
                state.detailSig = JSON.stringify(res.body);
            }
            const stillWaiting = res.body.status === "WAITING_APPROVAL";
            toast(decision === "reject"
                ? "Rejected — the run stopped"
                : stillWaiting ? "Vote recorded — waiting for another eligible approver" : "Approved — run resumed");
            renderDetail();
            refreshAll(false);
        } catch (e) {
            if (e.status !== 401) toast(errorMessage(e), true);
        } finally {
            state.deciding = false;
            renderDetail();
        }
    }

    async function retrySelected() {
        const run = state.detail;
        if (!run || state.retrying) return;
        state.retrying = true;
        renderDetail();
        try {
            const res = await api("/api/runs/" + encodeURIComponent(run.id) + "/retry", { method: "POST" });
            if (state.selectedRunId === res.body.id) {
                state.detail = res.body;
                state.detailSig = JSON.stringify(res.body);
            }
            toast("Retry requested — the failed step was re-queued");
            renderDetail();
            refreshAll(false);
        } catch (e) {
            if (e.status !== 401) toast(errorMessage(e), true);
        } finally {
            state.retrying = false;
            renderDetail();
        }
    }

    /* ---------------- refresh loop ---------------- */

    async function refreshAll(manual) {
        if (!state.canAccess || state.refreshing) return;
        state.refreshing = true;
        updateLiveStatus();
        const tasks = [refreshStats(), refreshWorkflows()];
        if (!state.toolsLoaded || manual) tasks.push(refreshTools());
        if (!state.profilesLoaded || manual) tasks.push(refreshProfiles());
        if (state.config.panels.runs) tasks.push(loadRuns());
        if (state.selectedRunId) tasks.push(refreshDetail());
        const results = await Promise.allSettled(tasks);
        state.lastUpdated = new Date();
        state.refreshing = false;
        let pollError = null;
        for (const result of results) {
            if (result.status === "rejected" && result.reason && result.reason.status !== 401) {
                pollError = errorMessage(result.reason);
            }
        }
        updateLiveStatus(pollError);
        if (manual) {
            if (pollError) toast("Refresh failed: " + pollError, true);
            else toast("Dashboard refreshed");
        }
    }

    /* ---------------- customize drawer ---------------- */

    function openCustomizer() {
        renderCustomizer();
        $("customizeOverlay").hidden = false;
    }

    function closeCustomizer() {
        $("customizeOverlay").hidden = true;
    }

    function renderCustomizer() {
        const cfg = state.config;
        $("cfgTitle").value = cfg.title;
        $("cfgAccent").value = cfg.accent;
        $("cfgDensity").value = cfg.density;
        $("cfgShowStats").checked = cfg.showStats;
        $("cfgRefresh").value = String(cfg.refreshMs);
        document.querySelectorAll("[data-panel-toggle]").forEach((input) => {
            input.checked = !!cfg.panels[input.dataset.panelToggle];
        });
        const list = $("kpiConfigList");
        list.innerHTML = cfg.kpis.map((item, index) => {
            const label = kpiLabel(item.key);
            return `<div class="kpi-config-row">
                <button type="button" class="move-btn" data-kpi-move="-1" data-kpi-index="${index}"${index === 0 ? " disabled" : ""} title="Move up" aria-label="Move ${esc(label)} up">↑</button>
                <button type="button" class="move-btn" data-kpi-move="1" data-kpi-index="${index}"${index === cfg.kpis.length - 1 ? " disabled" : ""} title="Move down" aria-label="Move ${esc(label)} down">↓</button>
                <label class="cfg-check kpi-config-label">
                    <input type="checkbox" data-kpi-toggle="${index}"${item.visible ? " checked" : ""}>
                    <span>${esc(label)}<span class="kpi-config-key">${esc(item.key)}</span></span>
                </label>
            </div>`;
        }).join("");
    }

    function wireCustomizer() {
        $("customizeBtn").addEventListener("click", openCustomizer);
        $("allHiddenCustomize").addEventListener("click", openCustomizer);
        $("customizeClose").addEventListener("click", closeCustomizer);
        $("customizeOverlay").addEventListener("click", (event) => {
            if (event.target === $("customizeOverlay")) closeCustomizer();
        });
        $("cfgTitle").addEventListener("input", () => {
            state.config.title = $("cfgTitle").value.trim() || "weft control room";
            applyConfig();
            saveConfig();
        });
        $("cfgAccent").addEventListener("change", () => {
            state.config.accent = $("cfgAccent").value;
            applyConfig();
            saveConfig();
        });
        $("cfgDensity").addEventListener("change", () => {
            state.config.density = $("cfgDensity").value;
            applyConfig();
            saveConfig();
        });
        $("cfgRefresh").addEventListener("change", () => {
            state.config.refreshMs = Number($("cfgRefresh").value);
            saveConfig();
            schedulePolling();
        });
        $("cfgShowStats").addEventListener("change", () => {
            state.config.showStats = $("cfgShowStats").checked;
            saveConfig();
            applyConfig();
            renderKpis();
        });
        document.querySelectorAll("[data-panel-toggle]").forEach((input) => {
            input.addEventListener("change", () => {
                state.config.panels[input.dataset.panelToggle] = input.checked;
                saveConfig();
                applyConfig();
                if (input.dataset.panelToggle === "runs" && input.checked && state.canAccess) {
                    loadRuns().catch((e) => { if (e.status !== 401) toast(errorMessage(e), true); });
                }
            });
        });
        $("kpiConfigList").addEventListener("change", (event) => {
            const box = event.target.closest("[data-kpi-toggle]");
            if (!box) return;
            const index = Number(box.dataset.kpiToggle);
            if (!state.config.kpis[index]) return;
            state.config.kpis[index].visible = box.checked;
            saveConfig();
            renderKpis();
        });
        $("kpiConfigList").addEventListener("click", (event) => {
            const button = event.target.closest("[data-kpi-move]");
            if (!button) return;
            const index = Number(button.dataset.kpiIndex);
            const dir = Number(button.dataset.kpiMove);
            const target = index + dir;
            if (target < 0 || target >= state.config.kpis.length) return;
            const list = state.config.kpis;
            const tmp = list[index];
            list[index] = list[target];
            list[target] = tmp;
            saveConfig();
            renderKpis();
            renderCustomizer();
        });
        $("cfgReset").addEventListener("click", () => {
            state.config = defaultConfig();
            saveConfig();
            applyConfig();
            renderCustomizer();
            schedulePolling();
            renderKpis();
            renderFilters();
            renderRuns();
            toast("Dashboard settings reset to defaults");
        });
        $("cfgExportBtn").addEventListener("click", exportDashboardConfig);
        $("cfgImportBtn").addEventListener("click", () => $("cfgImportFile").click());
        $("cfgImportFile").addEventListener("change", () => {
            const file = $("cfgImportFile").files && $("cfgImportFile").files[0];
            if (file) importDashboardConfig(file);
        });
    }

    /* ---------------- auth overlay ---------------- */

    function setAuthError(text) {
        $("authError").textContent = text || "";
    }

    function setAuthMode(mode) {
        state.authMode = AUTH_MODES.includes(mode) ? mode : "basic";
        document.querySelectorAll("[data-auth-mode]").forEach((tab) => {
            tab.classList.toggle("active", tab.dataset.authMode === state.authMode);
        });
        document.querySelectorAll("[data-auth-panel]").forEach((panel) => {
            panel.hidden = panel.dataset.authPanel !== state.authMode;
        });
    }

    function fillAuthForm(message) {
        const auth = state.auth;
        const rememberedLocally = (() => {
            try { return localStorage.getItem(LS_AUTH) !== null; } catch (e) { return true; }
        })();
        $("authUser").value = auth && auth.mode === "basic" ? auth.username : state.lastAuthUser;
        $("authPass").value = auth && auth.mode === "basic" ? auth.password : "";
        $("authToken").value = auth && auth.mode === "bearer" ? auth.token : "";
        $("authApiKey").value = auth && auth.mode === "apikey" ? auth.key : "";
        $("authRemember").checked = auth ? rememberedLocally : true;
        $("authSignOut").hidden = !auth;
        $("authCancel").hidden = !state.canAccess;
        setAuthError(message || "");
        setAuthMode(auth ? auth.mode : state.authMode);
    }

    function openAuth(message) {
        state.authOpen = true;
        $("authOverlay").hidden = false;
        fillAuthForm(message);
        setTimeout(() => {
            const mode = state.authMode;
            const field = mode === "basic" ? $("authUser") : mode === "bearer" ? $("authToken") : $("authApiKey");
            if (field) field.focus();
        }, 0);
    }

    function closeAuth() {
        $("authOverlay").hidden = true;
        state.authOpen = false;
    }

    function handleUnauthorized() {
        const hadAuth = !!state.auth;
        state.auth = null;
        clearAuth();
        state.canAccess = false;
        syncAccountUi();
        state.runs = [];
        state.stats = null;
        state.workflows = [];
        state.selectedWorkflow = null;
        state.detail = null;
        state.detailSig = "";
        state.selectedRunId = null;
        state.drafts = {};
        renderKpis();
        renderFilters();
        renderRuns();
        renderWorkflowList();
        renderWorkflowSelect();
        renderDetail();
        updateLiveStatus();
        if (!state.authOpen) {
            openAuth(hadAuth ? "Your session was rejected (401). Sign in again." : "Authentication is required to use this API.");
        } else if (hadAuth) {
            setAuthError("Your session was rejected (401). Sign in again.");
        }
    }

    function candidateAuthFromForm() {
        const mode = state.authMode;
        if (mode === "basic") {
            const username = $("authUser").value.trim();
            const password = $("authPass").value;
            if (!username || !password) { setAuthError("Enter a username and password."); return null; }
            state.lastAuthUser = username;
            return { mode: "basic", username: username, password: password };
        }
        if (mode === "bearer") {
            const token = $("authToken").value.trim();
            if (!token) { setAuthError("Paste a bearer token."); return null; }
            return { mode: "bearer", token: token };
        }
        const key = $("authApiKey").value.trim();
        if (!key) { setAuthError("Enter an API key."); return null; }
        return { mode: "apikey", key: key };
    }

    async function onAuthSubmit(event) {
        event.preventDefault();
        setAuthError("");
        const candidate = candidateAuthFromForm();
        if (!candidate) return;
        const submit = $("authSubmit");
        submit.disabled = true;
        submit.textContent = "Connecting…";
        try {
            const result = await probe(candidate);
            if (!result.ok) {
                setAuthError(result.status === 401
                    ? "Credentials were rejected (401)."
                    : result.status === 0 ? "Could not reach the API: " + (result.error || "network error") + "."
                    : "Could not connect to the API (HTTP " + result.status + ").");
                return;
            }
            state.auth = candidate;
            saveAuth(candidate, $("authRemember").checked);
            state.canAccess = true;
            syncAccountUi();
            closeAuth();
            toast("Connected as " + authLabel(candidate));
            schedulePolling();
            await refreshAll(false);
        } finally {
            submit.disabled = false;
            submit.textContent = "Sign in";
        }
    }

    async function useWithoutCredentials() {
        setAuthError("");
        const result = await probe(null);
        if (!result.ok) {
            setAuthError(result.status === 401 || result.status === 403
                ? "This API requires authentication — sign in with a supported mode."
                : "Could not reach the API (HTTP " + result.status + ").");
            return;
        }
        state.auth = null;
        clearAuth();
        state.canAccess = true;
        syncAccountUi();
        closeAuth();
        toast("Using the API without credentials");
        schedulePolling();
        await refreshAll(false);
    }

    async function signOut() {
        state.auth = null;
        clearAuth();
        $("authPass").value = "";
        $("authToken").value = "";
        $("authApiKey").value = "";
        syncAccountUi();
        const result = await probe(null);
        if (result.ok) {
            state.canAccess = true;
            state.authOpen = false;
            closeAuth();
            toast("Signed out — API is open without credentials");
            schedulePolling();
            await refreshAll(false);
        } else {
            state.canAccess = false;
            state.runs = [];
            state.stats = null;
            state.workflows = [];
            state.selectedWorkflow = null;
            state.detail = null;
            state.detailSig = "";
            state.selectedRunId = null;
            renderKpis();
            renderFilters();
            renderRuns();
            renderWorkflowList();
            renderWorkflowSelect();
            renderDetail();
            fillAuthForm("Signed out. Sign in to continue.");
            syncAccountUi();
        }
    }

    function wireAuth() {
        $("accountBtn").addEventListener("click", () => openAuth());
        $("authForm").addEventListener("submit", onAuthSubmit);
        $("authAnonBtn").addEventListener("click", useWithoutCredentials);
        $("authCancel").addEventListener("click", () => {
            if (state.canAccess) closeAuth();
        });
        $("authSignOut").addEventListener("click", signOut);
        document.querySelectorAll("[data-auth-mode]").forEach((tab) => {
            tab.addEventListener("click", () => setAuthMode(tab.dataset.authMode));
        });
        $("authOverlay").addEventListener("click", (event) => {
            if (event.target === $("authOverlay") && state.canAccess) closeAuth();
        });
    }

    /* ---------------- wiring ---------------- */

    function wire() {
        $("refreshBtn").addEventListener("click", () => refreshAll(true));

        $("submitRunBtn").addEventListener("click", submitRun);
        $("newKeyBtn").addEventListener("click", () => {
            $("idempotencyKey").value = genKey();
            $("autoKey").checked = false;
            state.config.autoKey = false;
            saveConfig();
        });
        $("autoKey").addEventListener("change", () => {
            state.config.autoKey = $("autoKey").checked;
            saveConfig();
            if (state.config.autoKey && !$("idempotencyKey").value.trim()) $("idempotencyKey").value = genKey();
        });
        $("submitWorkflow").addEventListener("change", () => selectWorkflow($("submitWorkflow").value));
        $("runInput").addEventListener("input", () => {
            if (state.selectedWorkflow) {
                state.inputs[state.selectedWorkflow] = $("runInput").value;
                saveInputs();
            }
        });

        $("workflowList").addEventListener("click", (event) => {
            const button = event.target.closest("[data-workflow]");
            if (button) selectWorkflow(button.dataset.workflow);
        });
        $("workflowJson").addEventListener("input", () => {
            state.workflowJsonDirty = true;
        });
        $("registerWorkflowBtn").addEventListener("click", registerWorkflow);
        $("resetWorkflowJsonBtn").addEventListener("click", () => {
            state.workflowJsonDirty = false;
            loadWorkflowJsonFromSelected();
            const wf = currentWorkflow();
            state.builder = wf ? builderFromDefinition(wf) : null;
            renderBuilder();
            setWorkflowMsg("", "error");
            toast("Editor reset to the loaded definition");
        });
        $("newWorkflowBtn").addEventListener("click", () => {
            const template = clone(NEW_WORKFLOW_TEMPLATE);
            state.workflowJsonDirty = true;
            state.builder = builderFromDefinition(template);
            if (state.editorMode === "builder") {
                renderBuilder();
                syncBuilderToJson();
            } else {
                $("workflowJson").value = pretty(template);
            }
            $("workflowEditorWrap").open = true;
            setWorkflowMsg("New workflow template loaded - edit and Register / update.", "ok");
            const target = document.querySelector('#workflowBuilder [data-b="workflow"][data-prop="name"]');
            if (target) target.focus();
        });
        document.querySelectorAll("[data-editor-mode]").forEach((button) => {
            button.addEventListener("click", () => setEditorMode(button.dataset.editorMode));
        });
        $("workflowBuilder").addEventListener("input", (event) => onBuilderInput(event.target));
        $("workflowBuilder").addEventListener("change", (event) => onBuilderAction(event.target));
        $("workflowBuilder").addEventListener("click", (event) => {
            const button = event.target.closest("[data-b]");
            if (!button) return;
            if (["add-step", "remove-step", "move-step", "add-approval", "remove-approval"].includes(button.dataset.b)) {
                event.preventDefault();
                onBuilderAction(button);
            }
        });

        $("profileList").addEventListener("click", (event) => {
            const item = event.target.closest("[data-profile]");
            if (item) selectProfile(item.dataset.profile);
        });
        $("profileNewBtn").addEventListener("click", newProfile);
        $("profileSaveBtn").addEventListener("click", saveProfile);
        $("profileDeleteBtn").addEventListener("click", deleteProfile);

        $("configBtn").addEventListener("click", openConfig);
        $("configClose").addEventListener("click", closeConfig);
        $("configOverlay").addEventListener("click", (event) => {
            if (event.target === $("configOverlay")) closeConfig();
        });

        $("statusFilters").addEventListener("click", (event) => {
            const button = event.target.closest(".filter");
            if (!button) return;
            state.filter = button.dataset.status || "";
            renderFilters();
            loadRuns().catch((e) => { if (e.status !== 401) toast(errorMessage(e), true); });
        });
        $("runSearch").addEventListener("input", () => {
            state.search = $("runSearch").value;
            renderRuns();
        });
        $("runLimit").addEventListener("change", () => {
            const value = Number($("runLimit").value);
            state.config.runLimit = RUN_LIMITS.includes(value) ? value : 50;
            saveConfig();
            loadRuns().catch((e) => { if (e.status !== 401) toast(errorMessage(e), true); });
        });
        $("runsList").addEventListener("click", (event) => {
            const item = event.target.closest("[data-run-id]");
            if (item) selectRun(item.dataset.runId);
        });
        $("kpiStrip").addEventListener("click", (event) => {
            const card = event.target.closest("[data-kpi-filter]");
            if (!card) return;
            state.filter = card.dataset.kpiFilter || "";
            renderFilters();
            if (!state.config.panels.runs) {
                toast("The Runs panel is hidden — show it in Customize.", true);
                return;
            }
            loadRuns().catch((e) => { if (e.status !== 401) toast(errorMessage(e), true); });
        });

        const detail = $("runDetail");
        detail.addEventListener("input", (event) => {
            const input = event.target.closest("[data-comment]");
            if (input) state.drafts[input.dataset.comment] = input.value;
        });
        detail.addEventListener("click", (event) => {
            const decision = event.target.closest("[data-decision]");
            if (decision) {
                decide(decision.dataset.step, decision.dataset.decision);
                return;
            }
            const retry = event.target.closest("[data-action='retry']");
            if (retry) retrySelected();
        });

        document.addEventListener("keydown", (event) => {
            if (event.key !== "Escape") return;
            if (!$("configOverlay").hidden) closeConfig();
            else if (!$("customizeOverlay").hidden) closeCustomizer();
            else if (state.authOpen && state.canAccess) closeAuth();
        });
        document.addEventListener("visibilitychange", () => {
            if (!document.hidden && state.canAccess) refreshAll(false);
        });

        wireCustomizer();
        wireAuth();
    }

    /* ---------------- startup ---------------- */

    function resetViewForNoAccess() {
        renderKpis();
        renderFilters();
        renderRuns();
        renderWorkflowList();
        renderWorkflowSelect();
        renderDetail();
    }

    async function init() {
        wire();
        applyConfig();
        schedulePolling();
        syncAccountUi();
        $("idempotencyKey").value = genKey();
        setAuthMode("basic");

        if (state.auth) {
            const result = await probe(state.auth);
            if (result.ok) {
                state.canAccess = true;
                syncAccountUi();
                refreshAll(false);
            } else {
                state.auth = null;
                clearAuth();
                syncAccountUi();
                resetViewForNoAccess();
                openAuth(result.status === 401
                    ? "Saved credentials were rejected. Sign in again."
                    : result.status === 0 ? "Could not reach the API: " + (result.error || "network error") + "." : "");
            }
            return;
        }

        const result = await probe(null);
        if (result.ok) {
            state.canAccess = true;
            syncAccountUi();
            refreshAll(false);
        } else {
            syncAccountUi();
            resetViewForNoAccess();
            openAuth(result.status === 0 ? "Could not reach the API: " + (result.error || "network error") + "." : "");
        }
    }

    init();
})();
