package dev.weft.workflow;

import dev.weft.common.JsonCodec;
import dev.weft.common.RowSupport;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Durable storage for reusable agent configuration profiles ({@code agent_profiles}).
 * Profiles are versioned: saving an existing name bumps its version, while already
 * registered workflows keep their resolved snapshot.
 */
public class AgentProfileStore {

    private final JdbcClient jdbc;
    private final JsonCodec json;
    private final RowMapper<AgentProfile> mapper = this::map;

    public AgentProfileStore(JdbcClient jdbc, JsonCodec json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public List<AgentProfile> findAll() {
        return jdbc.sql("SELECT * FROM agent_profiles ORDER BY name").query(mapper).list();
    }

    public Optional<AgentProfile> findByName(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return jdbc.sql("SELECT * FROM agent_profiles WHERE name = ?")
                .param(name.trim())
                .query(mapper)
                .optional();
    }

    public AgentProfile upsert(String name, String description, AgentConfig config) {
        return jdbc.sql("""
                        INSERT INTO agent_profiles (name, description, config, version)
                        VALUES (?, ?, ?::jsonb, 1)
                        ON CONFLICT (name) DO UPDATE
                           SET description = EXCLUDED.description,
                               config = EXCLUDED.config,
                               version = agent_profiles.version + 1,
                               updated_at = now()
                        RETURNING *
                        """)
                .params(name, description == null ? "" : description, json.write(config))
                .query(mapper)
                .single();
    }

    public boolean delete(String name) {
        return jdbc.sql("DELETE FROM agent_profiles WHERE name = ?").param(name).update() > 0;
    }

    private AgentProfile map(ResultSet rs, int rowNum) throws SQLException {
        return new AgentProfile(
                rs.getString("name"),
                rs.getString("description"),
                json.convert(json.readAny(rs.getString("config")), AgentConfig.class),
                rs.getInt("version"),
                RowSupport.instant(rs, "created_at"),
                RowSupport.instant(rs, "updated_at"));
    }
}
