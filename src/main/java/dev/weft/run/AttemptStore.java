package dev.weft.run;

import dev.weft.common.RowSupport;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AttemptStore {

    public static final String RUNNING = "RUNNING";
    public static final String WAITING = "WAITING";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String LEASE_EXPIRED = "LEASE_EXPIRED";
    public static final String APPROVED = "APPROVED";
    public static final String REJECTED = "REJECTED";
    public static final String EXPIRED = "EXPIRED";

    private final JdbcClient jdbc;

    public AttemptStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insertRunning(UUID stepRunId, int attempt) {
        jdbc.sql("INSERT INTO step_attempts (step_run_id, attempt, status) VALUES (?, ?, 'RUNNING')")
                .params(stepRunId, attempt)
                .update();
    }

    public void markWaiting(UUID stepRunId, int attempt) {
        jdbc.sql("UPDATE step_attempts SET status = 'WAITING' WHERE step_run_id = ? AND attempt = ? AND status = 'RUNNING'")
                .params(stepRunId, attempt)
                .update();
    }

    /**
     * Closes whichever attempt is still open, whether it was RUNNING or WAITING for approval.
     */
    public void finishOpen(UUID stepRunId, int attempt, String status, String error) {
        jdbc.sql("""
                        UPDATE step_attempts
                           SET status = ?, error = ?, finished_at = now()
                         WHERE step_run_id = ? AND attempt = ? AND finished_at IS NULL
                        """)
                .params(status, truncate(error), stepRunId, attempt)
                .update();
    }

    public List<AttemptRow> findByRunId(UUID runId) {
        return jdbc.sql("""
                        SELECT a.*
                          FROM step_attempts a
                          JOIN step_runs s ON s.id = a.step_run_id
                         WHERE s.run_id = ?
                         ORDER BY s.step_index, a.attempt
                        """)
                .param(runId)
                .query((rs, rowNum) -> new AttemptRow(
                        rs.getLong("id"),
                        rs.getObject("step_run_id", UUID.class),
                        rs.getInt("attempt"),
                        rs.getString("status"),
                        rs.getString("error"),
                        RowSupport.instant(rs, "started_at"),
                        RowSupport.instant(rs, "finished_at")))
                .list();
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 2000 ? value : value.substring(0, 2000);
    }
}
