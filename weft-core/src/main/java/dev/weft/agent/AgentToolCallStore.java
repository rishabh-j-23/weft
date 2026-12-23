package dev.weft.agent;

import dev.weft.common.JsonCodec;
import dev.weft.common.RowSupport;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * All SQL for durable per-tool-call state. Rows are inserted before execution so the
 * stable idempotency key is always on disk first.
 */
public class AgentToolCallStore {

    private final JdbcClient jdbc;
    private final JsonCodec json;
    private final RowMapper<AgentToolCall> mapper = this::map;

    public AgentToolCallStore(JdbcClient jdbc, JsonCodec json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void insert(UUID stepRunId, String toolCallId, int sequence, String idempotencyKey,
                       String toolName, Map<String, Object> arguments, String status) {
        jdbc.sql("""
                        INSERT INTO agent_tool_calls (step_run_id, tool_call_id, sequence, idempotency_key,
                                                      tool_name, arguments, status)
                        VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)
                        """)
                .params(stepRunId, toolCallId, sequence, idempotencyKey, toolName,
                        json.write(arguments == null ? Map.of() : arguments), status)
                .update();
    }

    public Optional<AgentToolCall> find(UUID stepRunId, String toolCallId) {
        return jdbc.sql("SELECT * FROM agent_tool_calls WHERE step_run_id = ? AND tool_call_id = ?")
                .params(stepRunId, toolCallId)
                .query(mapper)
                .optional();
    }

    public List<AgentToolCall> findByStepId(UUID stepRunId) {
        return jdbc.sql("SELECT * FROM agent_tool_calls WHERE step_run_id = ? ORDER BY sequence")
                .param(stepRunId)
                .query(mapper)
                .list();
    }

    public Optional<AgentToolCall> findPendingForUpdate(UUID stepRunId, String toolCallId) {
        return jdbc.sql("SELECT * FROM agent_tool_calls WHERE step_run_id = ? AND tool_call_id = ? FOR UPDATE")
                .params(stepRunId, toolCallId)
                .query(mapper)
                .optional();
    }

    public int nextSequence(UUID stepRunId) {
        Integer next = jdbc.sql("SELECT COALESCE(MAX(sequence), 0) + 1 FROM agent_tool_calls WHERE step_run_id = ?")
                .param(stepRunId)
                .query(Integer.class)
                .single();
        return next == null ? 1 : next;
    }

    public void markRunning(UUID stepRunId, String toolCallId) {
        jdbc.sql("""
                        UPDATE agent_tool_calls
                           SET status = 'RUNNING', started_at = COALESCE(started_at, now()),
                               finished_at = NULL, error = NULL, updated_at = now()
                         WHERE step_run_id = ? AND tool_call_id = ?
                        """)
                .params(stepRunId, toolCallId)
                .update();
    }

    public void markAwaitingApproval(UUID stepRunId, String toolCallId, String prompt, int timeoutSeconds) {
        jdbc.sql("""
                        UPDATE agent_tool_calls
                           SET status = 'AWAITING_APPROVAL', approval_prompt = ?,
                               approval_expires_at = now() + make_interval(secs => CAST(? AS double precision)),
                               error = NULL, updated_at = now()
                         WHERE step_run_id = ? AND tool_call_id = ?
                        """)
                .params(prompt, (double) timeoutSeconds, stepRunId, toolCallId)
                .update();
    }

    public void markApproved(UUID stepRunId, String toolCallId, String approvedBy) {
        jdbc.sql("""
                        UPDATE agent_tool_calls
                           SET status = 'APPROVED', approved_by = ?, decided_at = now(),
                               approval_expires_at = NULL, error = NULL, updated_at = now()
                         WHERE step_run_id = ? AND tool_call_id = ?
                        """)
                .params(approvedBy, stepRunId, toolCallId)
                .update();
    }

    public void markDenied(UUID stepRunId, String toolCallId, String approvedBy, String error) {
        jdbc.sql("""
                        UPDATE agent_tool_calls
                           SET status = 'DENIED', approved_by = ?, decided_at = now(),
                               approval_expires_at = NULL, error = ?, finished_at = now(), updated_at = now()
                         WHERE step_run_id = ? AND tool_call_id = ?
                        """)
                .params(approvedBy, truncate(error), stepRunId, toolCallId)
                .update();
    }

    public void markExpired(UUID stepRunId, String toolCallId, String error) {
        jdbc.sql("""
                        UPDATE agent_tool_calls
                           SET status = 'EXPIRED', error = ?, approval_expires_at = NULL,
                               finished_at = now(), updated_at = now()
                         WHERE step_run_id = ? AND tool_call_id = ?
                        """)
                .params(truncate(error), stepRunId, toolCallId)
                .update();
    }

    public void finish(UUID stepRunId, String toolCallId, String status, Object result, String error,
                       long durationMs) {
        jdbc.sql("""
                        UPDATE agent_tool_calls
                           SET status = ?, result = ?::jsonb, error = ?, duration_ms = ?,
                               finished_at = now(), updated_at = now()
                         WHERE step_run_id = ? AND tool_call_id = ?
                        """)
                .params(status, result == null ? null : json.write(result), truncate(error), durationMs,
                        stepRunId, toolCallId)
                .update();
    }

    public void deleteByStepId(UUID stepRunId) {
        jdbc.sql("DELETE FROM agent_tool_decisions WHERE step_run_id = ?").param(stepRunId).update();
        jdbc.sql("DELETE FROM agent_tool_calls WHERE step_run_id = ?").param(stepRunId).update();
    }

    private AgentToolCall map(ResultSet rs, int rowNum) throws SQLException {
        String result = rs.getString("result");
        return new AgentToolCall(
                rs.getObject("step_run_id", UUID.class),
                rs.getString("tool_call_id"),
                rs.getInt("sequence"),
                rs.getString("idempotency_key"),
                rs.getString("tool_name"),
                json.readMap(rs.getString("arguments")),
                rs.getString("status"),
                result == null ? null : json.readAny(result),
                rs.getString("error"),
                rs.getString("approval_prompt"),
                RowSupport.instant(rs, "approval_expires_at"),
                rs.getString("approved_by"),
                RowSupport.instant(rs, "decided_at"),
                RowSupport.instant(rs, "started_at"),
                RowSupport.instant(rs, "finished_at"),
                RowSupport.nullableLong(rs, "duration_ms"),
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
