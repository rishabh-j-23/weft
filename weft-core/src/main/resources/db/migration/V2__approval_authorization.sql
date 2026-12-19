-- Approval authorization and multi-approver support.
-- V1__init.sql is intentionally untouched: Flyway databases already applied V1 keep
-- their checksum, and existing rows simply have NULL created_by / no decision rows.

ALTER TABLE runs ADD COLUMN created_by TEXT;

-- One row per principal vote on an approval step. UNIQUE(step_run_id, subject) makes a
-- principal's second vote detectable (idempotent replay or 409 conflict) and lets a
-- quorum be evaluated with a simple count of approving rows.
CREATE TABLE approval_decisions (
    id          BIGSERIAL PRIMARY KEY,
    step_run_id UUID        NOT NULL REFERENCES step_runs (id) ON DELETE CASCADE,
    subject     TEXT        NOT NULL,
    roles       TEXT        NOT NULL DEFAULT '',
    decision    TEXT        NOT NULL CHECK (decision IN ('approve', 'reject')),
    comment     TEXT        NOT NULL DEFAULT '',
    decided_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (step_run_id, subject)
);

CREATE INDEX idx_approval_decisions_step ON approval_decisions (step_run_id, decided_at);
