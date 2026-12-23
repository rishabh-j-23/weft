package dev.weft.web;

import dev.weft.run.RunStatus;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Small aggregate view for the dashboard header. Prometheus remains the source of
 * truth for time-series data; this endpoint is just a cheap snapshot for the UI.
 *
 * <p>Application-specific counters are added by {@link StatsExtension} beans rather
 * than hard-coded here, so the framework does not depend on demo tables.
 */
@RestController
@RequestMapping("/api/stats")
public class StatsController {

    private final JdbcClient jdbc;
    private final List<StatsExtension> extensions;

    public StatsController(JdbcClient jdbc, List<StatsExtension> extensions) {
        this.jdbc = jdbc;
        this.extensions = extensions == null ? List.of() : List.copyOf(extensions);
    }

    @GetMapping
    public Map<String, Object> stats() {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (RunStatus status : RunStatus.values()) {
            byStatus.put(status.name(), 0L);
        }
        jdbc.sql("SELECT status, count(*) AS total FROM runs GROUP BY status")
                .query(rs -> {
                    String status = rs.getString("status");
                    if (byStatus.containsKey(status)) {
                        byStatus.put(status, rs.getLong("total"));
                    }
                });

        long runsTotal = byStatus.values().stream().mapToLong(Long::longValue).sum();
        long retries = count("SELECT count(*) FROM run_events WHERE type = 'step.retry_scheduled'");
        long leaseRecoveries = count("SELECT count(*) FROM step_attempts WHERE status = 'LEASE_EXPIRED'");

        Map<String, Object> tokens = jdbc.sql("""
                        SELECT COALESCE(SUM(llm_prompt_tokens), 0) AS prompt,
                               COALESCE(SUM(llm_completion_tokens), 0) AS completion,
                               COALESCE(SUM(llm_cost_micros), 0) AS cost
                          FROM step_runs
                        """)
                .query()
                .singleRow();

        long agentSteps = count("SELECT count(*) FROM agent_state");
        long agentTurns = count("SELECT COALESCE(SUM(turn_count), 0) FROM agent_state");
        long agentToolCalls = count("SELECT count(*) FROM agent_tool_calls");
        long agentPendingToolApprovals = count(
                "SELECT count(*) FROM agent_tool_calls WHERE status = 'AWAITING_APPROVAL'");
        long agentDeniedToolCalls = count("SELECT count(*) FROM agent_tool_calls WHERE status = 'DENIED'");
        Map<String, Object> agentTokens = jdbc.sql("""
                        SELECT COALESCE(SUM(prompt_tokens), 0) AS prompt,
                               COALESCE(SUM(completion_tokens), 0) AS completion,
                               COALESCE(SUM(cost_micros), 0) AS cost
                          FROM agent_state
                        """)
                .query()
                .singleRow();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("runsTotal", runsTotal);
        result.put("runsByStatus", new LinkedHashMap<>(byStatus));
        result.put("stepRetries", retries);
        result.put("leaseRecoveries", leaseRecoveries);
        result.put("agentSteps", agentSteps);
        result.put("agentTurns", agentTurns);
        result.put("agentToolCalls", agentToolCalls);
        result.put("agentPendingToolApprovals", agentPendingToolApprovals);
        result.put("agentDeniedToolCalls", agentDeniedToolCalls);
        result.put("agentPromptTokens", ((Number) agentTokens.get("prompt")).longValue());
        result.put("agentCompletionTokens", ((Number) agentTokens.get("completion")).longValue());
        result.put("agentCostMicros", ((Number) agentTokens.get("cost")).longValue());
        for (StatsExtension extension : extensions) {
            result.put(extension.key(), extension.value());
        }
        result.put("llmPromptTokens", ((Number) tokens.get("prompt")).longValue());
        result.put("llmCompletionTokens", ((Number) tokens.get("completion")).longValue());
        result.put("llmCostMicros", ((Number) tokens.get("cost")).longValue());
        return result;
    }

    private long count(String sql) {
        Long value = jdbc.sql(sql).query(Long.class).single();
        return value == null ? 0L : value;
    }
}
