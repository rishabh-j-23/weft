package dev.weft.run;

import dev.weft.common.JsonCodec;
import dev.weft.common.RowSupport;
import dev.weft.workflow.WorkflowRow;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

public class RunStore {

    private final JdbcClient jdbc;
    private final JsonCodec json;
    private final RowMapper<RunRow> mapper = this::map;

    public RunStore(JdbcClient jdbc, JsonCodec json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public RunRow insert(UUID id, WorkflowRow workflow, String definitionJson, Map<String, Object> input,
                         Map<String, Object> context, String idempotencyKey, String idempotencyFingerprint,
                         String createdBy) {
        return jdbc.sql("""
                        INSERT INTO runs (id, workflow_id, workflow_name, workflow_version, definition,
                                          status, input, context, idempotency_key, idempotency_fingerprint,
                                          created_by, current_step_index)
                        VALUES (?, ?, ?, ?, ?::jsonb, 'RUNNING', ?::jsonb, ?::jsonb, ?, ?, ?, -1)
                        RETURNING *
                        """)
                .params(id, workflow.id(), workflow.name(), workflow.version(), definitionJson,
                        json.write(input), json.write(context), idempotencyKey, idempotencyFingerprint, createdBy)
                .query(mapper)
                .single();
    }

    public Optional<String> findFingerprintByKey(String key) {
        return jdbc.sql("SELECT idempotency_fingerprint FROM runs WHERE idempotency_key = ?")
                .param(key)
                .query(String.class)
                .optional();
    }

    public Optional<RunRow> findById(UUID id) {
        return jdbc.sql("SELECT * FROM runs WHERE id = ?").param(id).query(mapper).optional();
    }

    public Optional<RunRow> findByIdForUpdate(UUID id) {
        return jdbc.sql("SELECT * FROM runs WHERE id = ? FOR UPDATE").param(id).query(mapper).optional();
    }

    public Optional<RunRow> findByIdempotencyKey(String key) {
        return jdbc.sql("SELECT * FROM runs WHERE idempotency_key = ?").param(key).query(mapper).optional();
    }

    public void markRunning(UUID runId, Map<String, Object> context, int currentStepIndex) {
        jdbc.sql("""
                        UPDATE runs
                           SET status = 'RUNNING', context = ?::jsonb, current_step_index = ?,
                               error = NULL, updated_at = now()
                         WHERE id = ?
                        """)
                .params(json.write(context), currentStepIndex, runId)
                .update();
    }

    /**
     * Puts a FAILED run back into RUNNING at the failed step index for a manual retry.
     * The context (committed outputs of earlier steps) is preserved.
     */
    public void markRetrying(UUID runId, int stepIndex) {
        jdbc.sql("""
                        UPDATE runs
                           SET status = 'RUNNING', error = NULL, finished_at = NULL,
                               current_step_index = ?, updated_at = now()
                         WHERE id = ?
                        """)
                .params(stepIndex, runId)
                .update();
    }

    public void markSucceeded(UUID runId, Map<String, Object> context) {
        jdbc.sql("""
                        UPDATE runs
                           SET status = 'SUCCEEDED', context = ?::jsonb, error = NULL,
                               finished_at = now(), updated_at = now()
                         WHERE id = ?
                        """)
                .params(json.write(context), runId)
                .update();
    }

    public void markWaitingApproval(UUID runId) {
        jdbc.sql("UPDATE runs SET status = 'WAITING_APPROVAL', updated_at = now() WHERE id = ?")
                .param(runId)
                .update();
    }

    public void markFailed(UUID runId, String error) {
        jdbc.sql("""
                        UPDATE runs
                           SET status = 'FAILED', error = ?, finished_at = COALESCE(finished_at, now()),
                               updated_at = now()
                         WHERE id = ?
                        """)
                .params(truncate(error), runId)
                .update();
    }

    public List<RunSummary> list(RunStatus status, int limit) {
        String statusClause = status == null ? "" : "WHERE r.status = ?";
        String sql = """
                SELECT r.id, r.workflow_name, r.workflow_version, r.status, r.error, r.input,
                       r.created_at, r.finished_at,
                       (SELECT s.step_key FROM step_runs s WHERE s.run_id = r.id
                         ORDER BY s.step_index DESC LIMIT 1) AS current_step_key,
                       (SELECT count(*) FROM step_runs s WHERE s.run_id = r.id) AS steps_total
                  FROM runs r
                """ + statusClause + " ORDER BY r.created_at DESC, r.id DESC LIMIT ?";
        JdbcClient.StatementSpec spec = jdbc.sql(sql);
        if (status != null) {
            spec = spec.param(status.name());
        }
        return spec.param(limit).query((rs, rowNum) -> {
            Instant createdAt = RowSupport.instant(rs, "created_at");
            Instant finishedAt = RowSupport.instant(rs, "finished_at");
            Instant effectiveEnd = finishedAt == null ? Instant.now() : finishedAt;
            return new RunSummary(
                    rs.getObject("id", UUID.class),
                    rs.getString("workflow_name"),
                    rs.getInt("workflow_version"),
                    RunStatus.from(rs.getString("status")),
                    rs.getString("current_step_key"),
                    rs.getString("error"),
                    createdAt,
                    finishedAt,
                    Math.max(0, Duration.between(createdAt, effectiveEnd).toMillis()),
                    json.readMap(rs.getString("input")),
                    rs.getInt("steps_total"));
        }).list();
    }

    private RunRow map(ResultSet rs, int rowNum) throws SQLException {
        String definitionJson = rs.getString("definition");
        return new RunRow(
                rs.getObject("id", UUID.class),
                rs.getObject("workflow_id", UUID.class),
                rs.getString("workflow_name"),
                rs.getInt("workflow_version"),
                definitionJson,
                json.readDefinition(definitionJson),
                RunStatus.from(rs.getString("status")),
                json.readMap(rs.getString("input")),
                json.readMap(rs.getString("context")),
                rs.getString("idempotency_key"),
                rs.getString("created_by"),
                rs.getInt("current_step_index"),
                rs.getString("error"),
                RowSupport.instant(rs, "created_at"),
                RowSupport.instant(rs, "started_at"),
                RowSupport.instant(rs, "finished_at"),
                RowSupport.instant(rs, "updated_at"));
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 2000 ? value : value.substring(0, 2000);
    }
}
