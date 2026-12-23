-- Side-effect ledger for the demo incident-response agent's remediation action
-- (rollback_deployment). The primary key is the engine's persisted per-tool-call
-- idempotency key (<runId>:<stepKey>:<toolCallId>), so a crash replay or lease takeover
-- can never perform a second rollback for the same agent tool call.

CREATE TABLE demo_remediations (
    idempotency_key TEXT PRIMARY KEY,
    remediation_id  TEXT        NOT NULL,
    incident_id     TEXT        NOT NULL,
    service         TEXT        NOT NULL,
    action          TEXT        NOT NULL,
    target_version  TEXT        NOT NULL DEFAULT '',
    reason          TEXT        NOT NULL DEFAULT '',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
