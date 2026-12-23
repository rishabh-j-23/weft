package dev.weft.agent;

import dev.weft.common.JsonCodec;
import dev.weft.common.RowSupport;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * All SQL for the durable agent transcript and usage counters.
 */
public class AgentStateStore {

    private final JdbcClient jdbc;
    private final JsonCodec json;
    private final RowMapper<AgentState> mapper = this::map;

    public AgentStateStore(JdbcClient jdbc, JsonCodec json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void insert(AgentState state) {
        jdbc.sql("""
                        INSERT INTO agent_state (step_run_id, status, model, turn_count, tool_call_count,
                                                 prompt_tokens, completion_tokens, cost_micros,
                                                 pending_tool_call_id, transcript, final_output, stop_reason)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?)
                        """)
                .params(state.stepRunId(), state.status(), state.model(), state.turnCount(), state.toolCallCount(),
                        state.promptTokens(), state.completionTokens(), state.costMicros(),
                        state.pendingToolCallId(), json.write(state.transcript()),
                        state.finalOutput() == null ? null : json.write(state.finalOutput()), state.stopReason())
                .update();
    }

    public Optional<AgentState> find(UUID stepRunId) {
        return jdbc.sql("SELECT * FROM agent_state WHERE step_run_id = ?")
                .param(stepRunId)
                .query(mapper)
                .optional();
    }

    public void update(AgentState state) {
        jdbc.sql("""
                        UPDATE agent_state
                           SET status = ?, model = ?, turn_count = ?, tool_call_count = ?,
                               prompt_tokens = ?, completion_tokens = ?, cost_micros = ?,
                               pending_tool_call_id = ?, transcript = ?::jsonb, final_output = ?::jsonb,
                               stop_reason = ?, updated_at = now()
                         WHERE step_run_id = ?
                        """)
                .params(state.status(), state.model(), state.turnCount(), state.toolCallCount(),
                        state.promptTokens(), state.completionTokens(), state.costMicros(),
                        state.pendingToolCallId(), json.write(state.transcript()),
                        state.finalOutput() == null ? null : json.write(state.finalOutput()),
                        state.stopReason(), state.stepRunId())
                .update();
    }

    /**
     * Flips the agent back to RUNNING after a parked tool-call approval is decided (or
     * expired) so the next worker claim can resume the loop.
     */
    public void setRunning(UUID stepRunId, String pendingToolCallId) {
        jdbc.sql("""
                        UPDATE agent_state
                           SET status = 'RUNNING', pending_tool_call_id = ?, updated_at = now()
                         WHERE step_run_id = ?
                        """)
                .params(pendingToolCallId, stepRunId)
                .update();
    }

    public void deleteByStepId(UUID stepRunId) {
        jdbc.sql("DELETE FROM agent_state WHERE step_run_id = ?").param(stepRunId).update();
    }

    private AgentState map(ResultSet rs, int rowNum) throws SQLException {
        List<AgentMessage> transcript = json.convertList(json.readAny(rs.getString("transcript")), AgentMessage.class);
        String finalOutput = rs.getString("final_output");
        return new AgentState(
                rs.getObject("step_run_id", UUID.class),
                rs.getString("status"),
                rs.getString("model"),
                rs.getInt("turn_count"),
                rs.getInt("tool_call_count"),
                rs.getInt("prompt_tokens"),
                rs.getInt("completion_tokens"),
                rs.getLong("cost_micros"),
                rs.getString("pending_tool_call_id"),
                transcript,
                finalOutput == null ? null : json.readAny(finalOutput),
                rs.getString("stop_reason"),
                RowSupport.instant(rs, "created_at"),
                RowSupport.instant(rs, "updated_at"));
    }
}
