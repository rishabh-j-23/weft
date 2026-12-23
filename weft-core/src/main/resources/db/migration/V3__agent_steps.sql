-- Durable agent steps. An agent step is a persisted, resumable tool-calling loop:
-- the transcript and usage live in agent_state, every tool call gets a stable
-- idempotency key before execution, and dynamic per-tool-call approvals are recorded
-- separately from step-level approval votes.

CREATE TABLE agent_state (
    step_run_id           UUID PRIMARY KEY REFERENCES step_runs (id) ON DELETE CASCADE,
    status                TEXT        NOT NULL,
    model                 TEXT,
    turn_count            INTEGER     NOT NULL DEFAULT 0,
    tool_call_count       INTEGER     NOT NULL DEFAULT 0,
    prompt_tokens         INTEGER     NOT NULL DEFAULT 0,
    completion_tokens     INTEGER     NOT NULL DEFAULT 0,
    cost_micros           BIGINT      NOT NULL DEFAULT 0,
    pending_tool_call_id  TEXT,
    transcript            JSONB       NOT NULL DEFAULT '[]'::jsonb,
    final_output          JSONB,
    stop_reason           TEXT,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- One row per tool call requested by the model. The idempotency key is
-- <runId>:<stepKey>:<toolCallId> and is unique across the whole engine, so a tool
-- side effect can be deduplicated even when a worker crashes and replays the call.
CREATE TABLE agent_tool_calls (
    step_run_id          UUID        NOT NULL REFERENCES step_runs (id) ON DELETE CASCADE,
    tool_call_id         TEXT        NOT NULL,
    sequence             INTEGER     NOT NULL,
    idempotency_key      TEXT        NOT NULL UNIQUE,
    tool_name            TEXT        NOT NULL,
    arguments            JSONB       NOT NULL DEFAULT '{}'::jsonb,
    status               TEXT        NOT NULL,
    result               JSONB,
    error                TEXT,
    approval_prompt      TEXT,
    approval_expires_at  TIMESTAMPTZ,
    approved_by          TEXT,
    decided_at           TIMESTAMPTZ,
    started_at           TIMESTAMPTZ,
    finished_at          TIMESTAMPTZ,
    duration_ms          BIGINT,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (step_run_id, tool_call_id),
    UNIQUE (step_run_id, sequence)
);

-- Partial index for the hot resume scan: only unresolved tool calls need to be read
-- when a worker picks the agent step back up after a crash or a human decision.
CREATE INDEX idx_agent_tool_calls_open ON agent_tool_calls (step_run_id, sequence)
    WHERE status IN ('NEW', 'AWAITING_APPROVAL', 'APPROVED', 'RUNNING');

CREATE TABLE agent_tool_decisions (
    id           BIGSERIAL PRIMARY KEY,
    step_run_id  UUID        NOT NULL,
    tool_call_id TEXT        NOT NULL,
    subject      TEXT        NOT NULL,
    roles        TEXT        NOT NULL DEFAULT '',
    decision     TEXT        NOT NULL CHECK (decision IN ('approve', 'reject')),
    comment      TEXT        NOT NULL DEFAULT '',
    decided_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (step_run_id, tool_call_id, subject),
    FOREIGN KEY (step_run_id, tool_call_id)
        REFERENCES agent_tool_calls (step_run_id, tool_call_id) ON DELETE CASCADE
);

CREATE INDEX idx_agent_tool_decisions_call ON agent_tool_decisions (step_run_id, tool_call_id, decided_at);
