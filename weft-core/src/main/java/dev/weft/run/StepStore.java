package dev.weft.run;

import dev.weft.common.JsonCodec;
import dev.weft.common.RowSupport;
import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.StepType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * All SQL for durable step state. Locking order across the engine is always
 * step_runs -> runs, which is what keeps concurrent workers, the lease reaper,
 * and approval endpoints deadlock-free.
 */
public class StepStore {

    private final JdbcClient jdbc;
    private final JsonCodec json;
    private final RowMapper<StepRow> mapper = this::map;

    public StepStore(JdbcClient jdbc, JsonCodec json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public StepRow insert(UUID runId, int stepIndex, StepDefinition definition, StepStatus status, UUID id) {
        boolean skipped = status == StepStatus.SKIPPED;
        // Approval steps do not run user code, but a worker can still crash between
        // claiming the step and persisting the WAITING_APPROVAL state. Keep a few
        // claim attempts so that tiny window is recoverable without user retries.
        // Agent steps get the same floor: a step can be re-claimed after each dynamic
        // tool-call approval or crash without consuming the model's error retry budget.
        int maxAttempts = definition.type() == StepType.APPROVAL || definition.type() == StepType.AGENT
                ? Math.max(3, definition.effectiveRetry().attempts())
                : definition.effectiveRetry().attempts();
        return jdbc.sql("""
                        INSERT INTO step_runs (id, run_id, step_index, step_key, type, status, attempt, max_attempts,
                                               scheduled_at, started_at, finished_at, duration_ms)
                        VALUES (?, ?, ?, ?, ?, ?, 0, ?, now(),
                                CASE WHEN ? THEN now() END,
                                CASE WHEN ? THEN now() END,
                                CASE WHEN ? THEN 0 END)
                        RETURNING *
                        """)
                .params(id, runId, stepIndex, definition.key(), definition.type().wire(), status.name(),
                        maxAttempts, skipped, skipped, skipped)
                .query(mapper)
                .single();
    }

    public Optional<StepRow> findById(UUID id) {
        return jdbc.sql("SELECT * FROM step_runs WHERE id = ?").param(id).query(mapper).optional();
    }

    public Optional<StepRow> findByIdForUpdate(UUID id) {
        return jdbc.sql("SELECT * FROM step_runs WHERE id = ? FOR UPDATE").param(id).query(mapper).optional();
    }

    public List<StepRow> findByRunId(UUID runId) {
        return jdbc.sql("SELECT * FROM step_runs WHERE run_id = ? ORDER BY step_index")
                .param(runId)
                .query(mapper)
                .list();
    }

    /**
     * Atomically claims one runnable step. FOR UPDATE SKIP LOCKED lets any number of
     * workers poll the same table without handing the same step to two of them.
     */
    public Optional<StepRow> claimNext(String workerId, long leaseDurationMs) {
        return jdbc.sql("""
                        WITH candidate AS (
                            SELECT s.id
                              FROM step_runs s
                              JOIN runs r ON r.id = s.run_id
                             WHERE s.status IN ('QUEUED', 'RETRY_SCHEDULED')
                               AND s.scheduled_at <= now()
                               AND r.status = 'RUNNING'
                             ORDER BY s.scheduled_at, s.id
                             FOR UPDATE OF s SKIP LOCKED
                             LIMIT 1
                        )
                        UPDATE step_runs s
                           SET status = 'RUNNING',
                               attempt = s.attempt + 1,
                               lease_owner = ?,
                               lease_expires_at = now() + make_interval(secs => CAST(? AS double precision)),
                               started_at = COALESCE(s.started_at, now()),
                               error = NULL,
                               updated_at = now()
                          FROM candidate c
                         WHERE s.id = c.id
                        RETURNING s.*
                        """)
                .params(workerId, leaseDurationMs / 1000.0)
                .query(mapper)
                .optional();
    }

    public int heartbeat(UUID stepId, String workerId, long leaseDurationMs) {
        return jdbc.sql("""
                        UPDATE step_runs
                           SET lease_expires_at = now() + make_interval(secs => CAST(? AS double precision)),
                               updated_at = now()
                         WHERE id = ? AND lease_owner = ? AND status = 'RUNNING'
                        """)
                .params(leaseDurationMs / 1000.0, stepId, workerId)
                .update();
    }

    public List<StepRow> findExpiredLeases(int limit) {
        return jdbc.sql("""
                        SELECT * FROM step_runs
                         WHERE status = 'RUNNING' AND lease_expires_at < now()
                         ORDER BY lease_expires_at
                         FOR UPDATE SKIP LOCKED
                         LIMIT ?
                        """)
                .param(limit)
                .query(mapper)
                .list();
    }

    public List<StepRow> findExpiredApprovals(int limit) {
        return jdbc.sql("""
                        SELECT * FROM step_runs
                         WHERE status = 'WAITING_APPROVAL' AND approval_expires_at < now()
                         ORDER BY approval_expires_at
                         FOR UPDATE SKIP LOCKED
                         LIMIT ?
                        """)
                .param(limit)
                .query(mapper)
                .list();
    }

    public void markSucceeded(UUID stepId, Object output, long durationMs, String llmModel,
                             Integer promptTokens, Integer completionTokens, Long costMicros) {
        jdbc.sql("""
                        UPDATE step_runs
                           SET status = 'SUCCEEDED', output = ?::jsonb, error = NULL, duration_ms = ?,
                               finished_at = now(), lease_owner = NULL, lease_expires_at = NULL,
                               llm_model = ?, llm_prompt_tokens = ?, llm_completion_tokens = ?, llm_cost_micros = ?,
                               updated_at = now()
                         WHERE id = ?
                        """)
                .params(json.write(output == null ? java.util.Map.of() : output), durationMs, llmModel,
                        promptTokens, completionTokens, costMicros, stepId)
                .update();
    }

    /**
     * Re-queues an agent step after a dynamic tool-call approval was approved, rejected
     * or expired. The agent's transcript and tool-call rows stay intact; only the step's
     * approval-parking fields are cleared and the claim budget is extended so the next
     * worker can resume the loop.
     */
    public void requeueAfterToolApproval(UUID stepId, int maxAttempts) {
        jdbc.sql("""
                        UPDATE step_runs
                           SET status = 'QUEUED', scheduled_at = now(), max_attempts = ?,
                               lease_owner = NULL, lease_expires_at = NULL,
                               approval_prompt = NULL, approval_expires_at = NULL,
                               approved_by = NULL, decided_at = NULL,
                               error = NULL, updated_at = now()
                         WHERE id = ?
                        """)
                .params(maxAttempts, stepId)
                .update();
    }

    /**
     * Locks the failed step (if any) for a failed run. Returns empty when the run failed
     * without a failed step (for example a condition evaluation error). Always call this
     * before locking the run row to preserve the step_runs -> runs lock order.
     */
    public Optional<StepRow> findFailedByRunIdForUpdate(UUID runId) {
        return jdbc.sql("""
                        SELECT * FROM step_runs
                         WHERE run_id = ? AND status = 'FAILED'
                         ORDER BY step_index
                         LIMIT 1
                         FOR UPDATE
                        """)
                .param(runId)
                .query(mapper)
                .optional();
    }

    /**
     * Re-queues a terminally failed step for a manual retry. The attempt counter is kept
     * (it is the fencing token and never resets); fresh attempt budget is granted by
     * raising max_attempts. Prior output, error, approval round and lease are cleared.
     */
    public void requeueAfterManualRetry(UUID stepId, int maxAttempts) {
        jdbc.sql("""
                        UPDATE step_runs
                           SET status = 'QUEUED', scheduled_at = now(), max_attempts = ?,
                               lease_owner = NULL, lease_expires_at = NULL,
                               started_at = NULL, finished_at = NULL, duration_ms = NULL,
                               output = NULL, error = NULL,
                               approval_prompt = NULL, approval_expires_at = NULL,
                               approved_by = NULL, decided_at = NULL,
                               llm_model = NULL, llm_prompt_tokens = NULL, llm_completion_tokens = NULL,
                               llm_cost_micros = NULL,
                               updated_at = now()
                         WHERE id = ?
                        """)
                .params(maxAttempts, stepId)
                .update();
    }

    public void scheduleRetry(UUID stepId, long delayMs, String error) {
        jdbc.sql("""
                        UPDATE step_runs
                           SET status = 'RETRY_SCHEDULED',
                               scheduled_at = now() + make_interval(secs => CAST(? AS double precision)),
                               lease_owner = NULL, lease_expires_at = NULL,
                               error = ?, updated_at = now()
                         WHERE id = ?
                        """)
                .params(delayMs / 1000.0, truncate(error), stepId)
                .update();
    }

    public void requeueAfterLeaseExpiry(UUID stepId, String error) {
        jdbc.sql("""
                        UPDATE step_runs
                           SET status = 'QUEUED', scheduled_at = now(),
                               lease_owner = NULL, lease_expires_at = NULL,
                               error = ?, updated_at = now()
                         WHERE id = ?
                        """)
                .params(truncate(error), stepId)
                .update();
    }

    public void markFailed(UUID stepId, String error, long durationMs) {
        jdbc.sql("""
                        UPDATE step_runs
                           SET status = 'FAILED', error = ?, duration_ms = ?, finished_at = now(),
                               lease_owner = NULL, lease_expires_at = NULL, updated_at = now()
                         WHERE id = ?
                        """)
                .params(truncate(error), durationMs, stepId)
                .update();
    }

    public void parkForApproval(UUID stepId, String prompt, int timeoutSeconds) {
        jdbc.sql("""
                        UPDATE step_runs
                           SET status = 'WAITING_APPROVAL', approval_prompt = ?,
                               approval_expires_at = now() + make_interval(secs => CAST(? AS double precision)),
                               lease_owner = NULL, lease_expires_at = NULL, updated_at = now()
                         WHERE id = ?
                        """)
                .params(prompt, (double) timeoutSeconds, stepId)
                .update();
    }

    public void approve(UUID stepId, Object output, String approvedBy, long waitedMs) {
        jdbc.sql("""
                        UPDATE step_runs
                           SET status = 'SUCCEEDED', output = ?::jsonb, error = NULL,
                               approved_by = ?, decided_at = now(), finished_at = now(),
                               duration_ms = ?, updated_at = now()
                         WHERE id = ?
                        """)
                .params(json.write(output), approvedBy, waitedMs, stepId)
                .update();
    }

    public void reject(UUID stepId, Object output, String approvedBy, long waitedMs, String error) {
        jdbc.sql("""
                        UPDATE step_runs
                           SET status = 'FAILED', output = ?::jsonb, error = ?,
                               approved_by = ?, decided_at = now(), finished_at = now(),
                               duration_ms = ?, updated_at = now()
                         WHERE id = ?
                        """)
                .params(json.write(output), truncate(error), approvedBy, waitedMs, stepId)
                .update();
    }

    public void expireApproval(UUID stepId, String error, long waitedMs) {
        jdbc.sql("""
                        UPDATE step_runs
                           SET status = 'FAILED', error = ?, finished_at = now(),
                               duration_ms = ?, updated_at = now()
                         WHERE id = ?
                        """)
                .params(truncate(error), waitedMs, stepId)
                .update();
    }

    public long countWaitingApproval() {
        return jdbc.sql("SELECT count(*) FROM step_runs WHERE status = 'WAITING_APPROVAL'")
                .query(Long.class)
                .single();
    }

    private StepRow map(ResultSet rs, int rowNum) throws SQLException {
        String outputJson = rs.getString("output");
        return new StepRow(
                rs.getObject("id", UUID.class),
                rs.getObject("run_id", UUID.class),
                rs.getInt("step_index"),
                rs.getString("step_key"),
                StepType.from(rs.getString("type")),
                StepStatus.from(rs.getString("status")),
                rs.getInt("attempt"),
                rs.getInt("max_attempts"),
                RowSupport.instant(rs, "scheduled_at"),
                rs.getString("lease_owner"),
                RowSupport.instant(rs, "lease_expires_at"),
                RowSupport.instant(rs, "started_at"),
                RowSupport.instant(rs, "finished_at"),
                RowSupport.nullableLong(rs, "duration_ms"),
                outputJson == null ? null : json.readAny(outputJson),
                rs.getString("error"),
                rs.getString("approval_prompt"),
                RowSupport.instant(rs, "approval_expires_at"),
                rs.getString("approved_by"),
                RowSupport.instant(rs, "decided_at"),
                RowSupport.nullableInt(rs, "llm_prompt_tokens"),
                RowSupport.nullableInt(rs, "llm_completion_tokens"),
                RowSupport.nullableLong(rs, "llm_cost_micros"),
                rs.getString("llm_model"),
                RowSupport.instant(rs, "created_at"),
                RowSupport.instant(rs, "updated_at"));
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 2000 ? value : value.substring(0, 2000);
    }
}
