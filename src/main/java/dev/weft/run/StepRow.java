package dev.weft.run;

import dev.weft.workflow.StepType;
import java.time.Instant;
import java.util.UUID;

public record StepRow(
        UUID id,
        UUID runId,
        int stepIndex,
        String stepKey,
        StepType type,
        StepStatus status,
        int attempt,
        int maxAttempts,
        Instant scheduledAt,
        String leaseOwner,
        Instant leaseExpiresAt,
        Instant startedAt,
        Instant finishedAt,
        Long durationMs,
        Object output,
        String error,
        String approvalPrompt,
        Instant approvalExpiresAt,
        String approvedBy,
        Instant decidedAt,
        Integer llmPromptTokens,
        Integer llmCompletionTokens,
        Long llmCostMicros,
        String llmModel,
        Instant createdAt,
        Instant updatedAt) {
}
