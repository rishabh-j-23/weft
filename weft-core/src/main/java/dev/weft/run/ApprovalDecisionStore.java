package dev.weft.run;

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
 * Durable votes on approval steps. Every eligible decision is stored with the principal
 * that made it, even when more approvals are still required; the step is finalized only
 * when the workflow's approval policy is satisfied (or vetoed by a rejection).
 */
public class ApprovalDecisionStore {

    public record Decision(
            long id,
            UUID stepRunId,
            String subject,
            List<String> roles,
            String decision,
            String comment,
            Instant decidedAt) {
    }

    private final JdbcClient jdbc;
    private final RowMapper<Decision> mapper = this::map;

    public ApprovalDecisionStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Decision> findByStepAndSubject(UUID stepRunId, String subject) {
        return jdbc.sql("SELECT * FROM approval_decisions WHERE step_run_id = ? AND subject = ?")
                .params(stepRunId, subject)
                .query(mapper)
                .optional();
    }

    public void insert(UUID stepRunId, String subject, Collection<String> roles, String decision, String comment) {
        jdbc.sql("""
                        INSERT INTO approval_decisions (step_run_id, subject, roles, decision, comment)
                        VALUES (?, ?, ?, ?, ?)
                        """)
                .params(stepRunId, subject, joinRoles(roles), decision, comment == null ? "" : comment)
                .update();
    }

    /**
     * Clears the previous approval round when a failed approval step is manually retried.
     * Prior votes remain in run_events for audit; the fresh round starts with no votes.
     */
    public void deleteByStepId(UUID stepRunId) {
        jdbc.sql("DELETE FROM approval_decisions WHERE step_run_id = ?")
                .param(stepRunId)
                .update();
    }

    public List<Decision> findByStepId(UUID stepRunId) {
        return jdbc.sql("SELECT * FROM approval_decisions WHERE step_run_id = ? ORDER BY decided_at, id")
                .param(stepRunId)
                .query(mapper)
                .list();
    }

    /**
     * Decisions for every approval step of a run, ordered by step index and then decision time.
     */
    public List<Decision> findByRunId(UUID runId) {
        return jdbc.sql("""
                        SELECT d.*
                          FROM approval_decisions d
                          JOIN step_runs s ON s.id = d.step_run_id
                         WHERE s.run_id = ?
                         ORDER BY s.step_index, d.decided_at, d.id
                        """)
                .param(runId)
                .query(mapper)
                .list();
    }

    public long countApprovals(UUID stepRunId) {
        Long count = jdbc.sql("SELECT count(*) FROM approval_decisions WHERE step_run_id = ? AND decision = 'approve'")
                .param(stepRunId)
                .query(Long.class)
                .single();
        return count == null ? 0L : count;
    }

    private Decision map(ResultSet rs, int rowNum) throws SQLException {
        return new Decision(
                rs.getLong("id"),
                rs.getObject("step_run_id", UUID.class),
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
