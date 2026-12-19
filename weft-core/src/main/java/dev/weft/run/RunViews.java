package dev.weft.run;

import dev.weft.workflow.StepType;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class RunViews {

    private RunViews() {
    }

    public record LlmUsageView(String model, Integer promptTokens, Integer completionTokens, Long costMicros) {
    }

    public record AttemptDetail(int attempt, String status, String error, Instant startedAt, Instant finishedAt,
                                Long durationMs) {
    }

    /**
     * One recorded vote on an approval step (including partial approvals while a quorum is
     * still pending). {@code roles} are the principal's normalised roles at decision time.
     */
    public record ApprovalDecisionView(String subject, List<String> roles, String decision, String comment,
                                       Instant decidedAt) {
    }

    public record StepDetail(
            UUID id,
            String key,
            String name,
            int index,
            StepType type,
            StepStatus status,
            int attempt,
            int maxAttempts,
            Instant scheduledAt,
            Instant startedAt,
            Instant finishedAt,
            Long durationMs,
            Object output,
            String error,
            String approvalPrompt,
            Instant approvalExpiresAt,
            String approvedBy,
            Instant decidedAt,
            Integer approvalsRequired,
            List<String> approverRoles,
            Boolean separationOfDuties,
            Integer approvalTimeoutSeconds,
            LlmUsageView llm,
            List<ApprovalDecisionView> approvalDecisions,
            List<AttemptDetail> attempts) {
    }

    public record EventDetail(int seq, String type, Map<String, Object> payload, Instant createdAt) {
    }

    public record RunDetail(
            UUID id,
            String workflow,
            int workflowVersion,
            RunStatus status,
            String createdBy,
            Map<String, Object> input,
            String error,
            Instant createdAt,
            Instant startedAt,
            Instant finishedAt,
            Long durationMs,
            List<StepDetail> steps,
            List<EventDetail> events) {
    }
}
