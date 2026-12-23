-- Reusable agent configuration profiles. A profile stores an AgentConfig JSON fragment
-- (model, system prompt, tool allowlist, budgets, output schema, per-tool approval policies)
-- that workflow steps reference with agent.profile. WorkflowService merges the profile
-- with any inline fields and snapshots the resolved config into the workflow definition,
-- so editing a profile never mutates an already-registered workflow or in-flight run.

CREATE TABLE agent_profiles (
    name        TEXT PRIMARY KEY,
    description TEXT        NOT NULL DEFAULT '',
    config      JSONB       NOT NULL,
    version     INTEGER     NOT NULL DEFAULT 1,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
