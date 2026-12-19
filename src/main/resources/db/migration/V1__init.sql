-- Weft schema. Flyway owns the schema; the application never runs DDL.

CREATE TABLE workflows (
    id          UUID PRIMARY KEY,
    name        TEXT        NOT NULL UNIQUE,
    description TEXT        NOT NULL DEFAULT '',
    definition  JSONB       NOT NULL,
    version     INTEGER     NOT NULL DEFAULT 1,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE runs (
    id                  UUID PRIMARY KEY,
    workflow_id         UUID        NOT NULL REFERENCES workflows (id),
    workflow_name       TEXT        NOT NULL,
    workflow_version    INTEGER     NOT NULL,
    definition          JSONB       NOT NULL,
    status              TEXT        NOT NULL,
    input               JSONB       NOT NULL,
    context             JSONB       NOT NULL,
    idempotency_key     TEXT UNIQUE,
    idempotency_fingerprint TEXT,
    current_step_index  INTEGER     NOT NULL DEFAULT -1,
    error               TEXT,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at         TIMESTAMPTZ,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_runs_created_at ON runs (created_at DESC);
CREATE INDEX idx_runs_status ON runs (status);

CREATE TABLE step_runs (
    id                      UUID PRIMARY KEY,
    run_id                  UUID        NOT NULL REFERENCES runs (id) ON DELETE CASCADE,
    step_index              INTEGER     NOT NULL,
    step_key                TEXT        NOT NULL,
    type                    TEXT        NOT NULL,
    status                  TEXT        NOT NULL,
    attempt                 INTEGER     NOT NULL DEFAULT 0,
    max_attempts            INTEGER     NOT NULL,
    scheduled_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_owner             TEXT,
    lease_expires_at        TIMESTAMPTZ,
    started_at              TIMESTAMPTZ,
    finished_at             TIMESTAMPTZ,
    duration_ms             BIGINT,
    output                  JSONB,
    error                   TEXT,
    approval_prompt         TEXT,
    approval_expires_at     TIMESTAMPTZ,
    approved_by             TEXT,
    decided_at              TIMESTAMPTZ,
    llm_prompt_tokens       INTEGER,
    llm_completion_tokens   INTEGER,
    llm_cost_micros         BIGINT,
    llm_model               TEXT,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (run_id, step_index)
);

-- Partial indexes keep the hot claim / reaper / approval sweeps proportional to
-- the work that is actually pending, not to table size.
CREATE INDEX idx_step_runs_claimable ON step_runs (scheduled_at)
    WHERE status IN ('QUEUED', 'RETRY_SCHEDULED');
CREATE INDEX idx_step_runs_running_lease ON step_runs (lease_expires_at)
    WHERE status = 'RUNNING';
CREATE INDEX idx_step_runs_waiting_approval ON step_runs (approval_expires_at)
    WHERE status = 'WAITING_APPROVAL';
CREATE INDEX idx_step_runs_run_id ON step_runs (run_id, step_index);

CREATE TABLE step_attempts (
    id           BIGSERIAL PRIMARY KEY,
    step_run_id  UUID        NOT NULL REFERENCES step_runs (id) ON DELETE CASCADE,
    attempt      INTEGER     NOT NULL,
    status       TEXT        NOT NULL,
    error        TEXT,
    started_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at  TIMESTAMPTZ,
    UNIQUE (step_run_id, attempt)
);

CREATE INDEX idx_step_attempts_step ON step_attempts (step_run_id, attempt);

CREATE TABLE run_events (
    id          BIGSERIAL PRIMARY KEY,
    run_id      UUID        NOT NULL REFERENCES runs (id) ON DELETE CASCADE,
    seq         INTEGER     NOT NULL,
    type        TEXT        NOT NULL,
    payload     JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (run_id, seq)
);

CREATE INDEX idx_run_events_run ON run_events (run_id, seq);

-- Side-effect ledger used by the demo "refund" HTTP tool. The primary key is the
-- Idempotency-Key sent by the workflow step, so a retried step cannot issue a
-- second refund even if the worker crashed after the first call succeeded.
CREATE TABLE demo_refunds (
    idempotency_key TEXT PRIMARY KEY,
    refund_id       TEXT        NOT NULL,
    order_id        TEXT        NOT NULL,
    amount          NUMERIC(12, 2) NOT NULL,
    reason          TEXT        NOT NULL DEFAULT '',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
