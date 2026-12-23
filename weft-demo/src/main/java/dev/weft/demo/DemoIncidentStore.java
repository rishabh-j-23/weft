package dev.weft.demo;

import dev.weft.common.RowSupport;
import dev.weft.web.StatsExtension;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Idempotency ledger for the demo incident-response agent's remediation action. Lookups
 * and inserts are keyed by the agent's persisted tool-call idempotency key, so replaying
 * a rollback after a worker crash returns the original remediation instead of creating
 * another one. Also contributes {@code remediationsInLedger} to {@code GET /api/stats}.
 */
@Repository
public class DemoIncidentStore implements StatsExtension {

    public record RemediationRow(String idempotencyKey, String remediationId, String incidentId, String service,
                                 String action, String targetVersion, String reason, Instant createdAt) {
    }

    private final JdbcClient jdbc;

    public DemoIncidentStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String key() {
        return "remediationsInLedger";
    }

    @Override
    public long value() {
        return count();
    }

    /**
     * @return true if this call created the remediation, false if the key already existed.
     */
    public boolean insertIfAbsent(String key, String remediationId, String incidentId, String service,
                                  String action, String targetVersion, String reason) {
        int inserted = jdbc.sql("""
                        INSERT INTO demo_remediations (idempotency_key, remediation_id, incident_id, service,
                                                       action, target_version, reason)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (idempotency_key) DO NOTHING
                        """)
                .params(key, remediationId, incidentId, service, action, targetVersion, reason)
                .update();
        return inserted == 1;
    }

    public Optional<RemediationRow> findByKey(String key) {
        return jdbc.sql("SELECT * FROM demo_remediations WHERE idempotency_key = ?")
                .param(key)
                .query((rs, rowNum) -> new RemediationRow(
                        rs.getString("idempotency_key"),
                        rs.getString("remediation_id"),
                        rs.getString("incident_id"),
                        rs.getString("service"),
                        rs.getString("action"),
                        rs.getString("target_version"),
                        rs.getString("reason"),
                        RowSupport.instant(rs, "created_at")))
                .optional();
    }

    public long countForIncident(String incidentId) {
        Long count = jdbc.sql("SELECT count(*) FROM demo_remediations WHERE incident_id = ?")
                .param(incidentId)
                .query(Long.class)
                .single();
        return count == null ? 0L : count;
    }

    public long count() {
        Long count = jdbc.sql("SELECT count(*) FROM demo_remediations").query(Long.class).single();
        return count == null ? 0L : count;
    }
}
