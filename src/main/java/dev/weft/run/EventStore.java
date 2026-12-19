package dev.weft.run;

import dev.weft.common.JsonCodec;
import dev.weft.common.RowSupport;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Append-only audit log. Events are written in the same transaction as the state
 * change they describe, so a run can never be missing the event for a committed step.
 */
@Repository
public class EventStore {

    private final JdbcClient jdbc;
    private final JsonCodec json;

    public EventStore(JdbcClient jdbc, JsonCodec json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void append(UUID runId, String type, Map<String, Object> payload) {
        jdbc.sql("""
                        INSERT INTO run_events (run_id, seq, type, payload)
                        SELECT ?, COALESCE(MAX(seq), 0) + 1, ?, ?::jsonb
                          FROM run_events
                         WHERE run_id = ?
                        """)
                .params(runId, type, json.write(payload == null ? Map.of() : payload), runId)
                .update();
    }

    public List<EventRow> findByRunId(UUID runId) {
        return jdbc.sql("SELECT * FROM run_events WHERE run_id = ? ORDER BY seq")
                .param(runId)
                .query((rs, rowNum) -> new EventRow(
                        rs.getLong("id"),
                        rs.getObject("run_id", UUID.class),
                        rs.getInt("seq"),
                        rs.getString("type"),
                        json.readMap(rs.getString("payload")),
                        RowSupport.instant(rs, "created_at")))
                .list();
    }
}
