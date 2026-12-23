package dev.weft.run;

import dev.weft.agent.AgentMessage;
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

    /**
     * One human vote on a dynamic agent tool-call approval.
     */
    public record AgentToolDecisionView(String subject, List<String> roles, String decision, String comment,
                                        Instant decidedAt) {
    }

    /**
     * Durable state of one tool call requested by the model inside an agent step.
     */
    public record AgentToolCallView(
            String toolCallId,
            int sequence,
            String idempotencyKey,
            String tool,
            Map<String, Object> arguments,
            String status,
            Object result,
            String error,
            String approvalPrompt,
            Instant approvalExpiresAt,
            String approvedBy,
            Instant decidedAt,
            Instant startedAt,
            Instant finishedAt,
            Long durationMs,
            List<AgentToolDecisionView> decisions) {
    }

    /**
     * Agent timeline attached to an {@code AGENT} step: the persisted transcript (including
     * tool calls/results and corrective feedback), usage counters, and every durable tool
     * call with its approval state.
     */
    public record AgentView(
            String status,
            String model,
            int turns,
            int toolCallCount,
            int promptTokens,
            int completionTokens,
            long costMicros,
            String pendingToolCallId,
            String stopReason,
            Object finalOutput,
            List<AgentMessage> transcript,
            List<AgentToolCallView> toolCalls) {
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
            List<AttemptDetail> attempts,
            AgentView agent) {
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
