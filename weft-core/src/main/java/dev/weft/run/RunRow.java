package dev.weft.run;

import dev.weft.workflow.WorkflowDefinition;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record RunRow(
        UUID id,
        UUID workflowId,
        String workflowName,
        int workflowVersion,
        String definitionJson,
        WorkflowDefinition definition,
        RunStatus status,
        Map<String, Object> input,
        Map<String, Object> context,
        String idempotencyKey,
        String createdBy,
        int currentStepIndex,
        String error,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt,
        Instant updatedAt) {
}
