package dev.weft.workflow;

import dev.weft.common.JsonCodec;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class WorkflowStore {

    private final JdbcClient jdbc;
    private final JsonCodec json;
    private final RowMapper<WorkflowRow> mapper = this::map;

    public WorkflowStore(JdbcClient jdbc, JsonCodec json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public Optional<WorkflowRow> findByName(String name) {
        return jdbc.sql("SELECT * FROM workflows WHERE name = ?")
                .param(name)
                .query(mapper)
                .optional();
    }

    public List<WorkflowRow> findAll() {
        return jdbc.sql("SELECT * FROM workflows ORDER BY name")
                .query(mapper)
                .list();
    }

    /**
     * Registers a new workflow or publishes a new version. Runs snapshot the
     * definition they started with, so bumping a workflow never mutates in-flight runs.
     */
    public WorkflowRow upsert(WorkflowDefinition definition) {
        UUID id = UUID.randomUUID();
        String definitionJson = json.write(definition);
        return jdbc.sql("""
                        INSERT INTO workflows (id, name, description, definition, version)
                        VALUES (?, ?, ?, ?::jsonb, 1)
                        ON CONFLICT (name) DO UPDATE
                           SET description = EXCLUDED.description,
                               definition = EXCLUDED.definition,
                               version = workflows.version + 1,
                               updated_at = now()
                        RETURNING *
                        """)
                .params(id, definition.name(), definition.description(), definitionJson)
                .query(mapper)
                .single();
    }

    private WorkflowRow map(ResultSet rs, int rowNum) throws SQLException {
        return new WorkflowRow(
                rs.getObject("id", UUID.class),
                rs.getString("name"),
                rs.getString("description"),
                json.readDefinition(rs.getString("definition")),
                rs.getInt("version"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
