package dev.weft.api;

import dev.weft.demo.DemoRefundStore;
import dev.weft.run.RunStatus;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Small aggregate view for the dashboard header. Prometheus remains the source of
 * truth for time-series data; this endpoint is just a cheap snapshot for the UI.
 */
@RestController
@RequestMapping("/api/stats")
public class StatsController {

    private final JdbcClient jdbc;
    private final DemoRefundStore refunds;

    public StatsController(JdbcClient jdbc, DemoRefundStore refunds) {
        this.jdbc = jdbc;
        this.refunds = refunds;
    }

    public record Stats(
            long runsTotal,
            Map<String, Long> runsByStatus,
            long stepRetries,
            long leaseRecoveries,
            long refundsInLedger,
            long llmPromptTokens,
            long llmCompletionTokens,
            long llmCostMicros) {
    }

    @GetMapping
    public Stats stats() {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (RunStatus status : RunStatus.values()) {
            byStatus.put(status.name(), 0L);
        }
        jdbc.sql("SELECT status, count(*) AS total FROM runs GROUP BY status")
                .query(rs -> {
                    byStatus.put(rs.getString("status"), rs.getLong("total"));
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

        return new Stats(
                runsTotal,
                Map.copyOf(byStatus),
                retries,
                leaseRecoveries,
                refunds.count(),
                ((Number) tokens.get("prompt")).longValue(),
                ((Number) tokens.get("completion")).longValue(),
                ((Number) tokens.get("cost")).longValue());
    }

    private long count(String sql) {
        Long value = jdbc.sql(sql).query(Long.class).single();
        return value == null ? 0L : value;
    }
}
