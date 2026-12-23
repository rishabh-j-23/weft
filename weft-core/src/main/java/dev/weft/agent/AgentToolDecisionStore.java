package dev.weft.agent;

import dev.weft.common.RowSupport;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Durable human votes on dynamic agent tool-call approvals. The quorum and
 * separation-of-duties semantics are the same as step-level approvals, but the
 * uniqueness key includes the tool call.
 */
public class AgentToolDecisionStore {

    private final JdbcClient jdbc;
    private final RowMapper<AgentToolDecision> mapper = this::map;

    public AgentToolDecisionStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<AgentToolDecision> findByCallAndSubject(UUID stepRunId, String toolCallId, String subject) {
        return jdbc.sql("""
                        SELECT * FROM agent_tool_decisions
                         WHERE step_run_id = ? AND tool_call_id = ? AND subject = ?
                        """)
                .params(stepRunId, toolCallId, subject)
                .query(mapper)
                .optional();
    }

    public void insert(UUID stepRunId, String toolCallId, String subject, Collection<String> roles,
                       String decision, String comment) {
        jdbc.sql("""
                        INSERT INTO agent_tool_decisions (step_run_id, tool_call_id, subject, roles, decision, comment)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """)
                .params(stepRunId, toolCallId, subject, joinRoles(roles), decision, comment == null ? "" : comment)
                .update();
    }

    public List<AgentToolDecision> findByCall(UUID stepRunId, String toolCallId) {
        return jdbc.sql("""
                        SELECT * FROM agent_tool_decisions
                         WHERE step_run_id = ? AND tool_call_id = ?
                         ORDER BY decided_at, id
                        """)
                .params(stepRunId, toolCallId)
                .query(mapper)
                .list();
    }

    public List<AgentToolDecision> findByStepId(UUID stepRunId) {
        return jdbc.sql("""
                        SELECT * FROM agent_tool_decisions
                         WHERE step_run_id = ?
                         ORDER BY tool_call_id, decided_at, id
                        """)
                .param(stepRunId)
                .query(mapper)
                .list();
    }

    public void deleteByStepId(UUID stepRunId) {
        jdbc.sql("DELETE FROM agent_tool_decisions WHERE step_run_id = ?")
                .param(stepRunId)
                .update();
    }

    private AgentToolDecision map(ResultSet rs, int rowNum) throws SQLException {
        return new AgentToolDecision(
                rs.getLong("id"),
                rs.getString("tool_call_id"),
                rs.getString("subject"),
                splitRoles(rs.getString("roles")),
                rs.getString("decision"),
                rs.getString("comment"),
                RowSupport.instant(rs, "decided_at"));
    }

    private static String joinRoles(Collection<String> roles) {
        TreeSet<String> sorted = new TreeSet<>();
        if (roles != null) {
            for (String role : roles) {
                String cleaned = role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
                if (!cleaned.isEmpty()) {
                    sorted.add(cleaned);
                }
            }
        }
        return String.join(",", sorted);
    }

    private static List<String> splitRoles(String value) {
        List<String> roles = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return List.of();
        }
        for (String part : value.split(",")) {
            String cleaned = part.trim();
            if (!cleaned.isEmpty()) {
                roles.add(cleaned);
            }
        }
        return List.copyOf(roles);
    }
}
