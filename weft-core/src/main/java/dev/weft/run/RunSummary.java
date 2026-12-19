package dev.weft.run;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record RunSummary(
        UUID id,
        String workflow,
        int workflowVersion,
        RunStatus status,
        String currentStepKey,
        String error,
        Instant createdAt,
        Instant finishedAt,
        long durationMs,
        Map<String, Object> input,
        int stepsTotal) {
}
