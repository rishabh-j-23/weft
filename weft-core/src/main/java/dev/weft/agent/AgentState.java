package dev.weft.agent;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Durable state of one agent step attempt lifecycle. It survives worker crashes and
 * approval parks; the row is keyed by {@code step_runs.id}.
 */
public record AgentState(
        UUID stepRunId,
        String status,
        String model,
        int turnCount,
        int toolCallCount,
        int promptTokens,
        int completionTokens,
        long costMicros,
        String pendingToolCallId,
        List<AgentMessage> transcript,
        Object finalOutput,
        String stopReason,
        Instant createdAt,
        Instant updatedAt) {

    public static final String RUNNING = "RUNNING";
    public static final String WAITING_TOOL_APPROVAL = "WAITING_TOOL_APPROVAL";
    public static final String COMPLETED = "COMPLETED";
    public static final String FAILED = "FAILED";

    public AgentState {
        transcript = transcript == null ? List.of() : List.copyOf(transcript);
    }

    public AgentState withStatus(String newStatus) {
        return new AgentState(stepRunId, newStatus, model, turnCount, toolCallCount, promptTokens,
                completionTokens, costMicros, pendingToolCallId, transcript, finalOutput, stopReason,
                createdAt, updatedAt);
    }

    public AgentState withPendingToolCallId(String callId) {
        return new AgentState(stepRunId, status, model, turnCount, toolCallCount, promptTokens,
                completionTokens, costMicros, callId, transcript, finalOutput, stopReason,
                createdAt, updatedAt);
    }

    public AgentState withMessages(List<AgentMessage> messages) {
        return new AgentState(stepRunId, status, model, turnCount, toolCallCount, promptTokens,
                completionTokens, costMicros, pendingToolCallId, messages, finalOutput, stopReason,
                createdAt, updatedAt);
    }

    public AgentState withUsage(String newModel, int turns, int toolCalls, int prompt, int completion,
                                long cost) {
        return new AgentState(stepRunId, status, newModel, turns, toolCalls, prompt, completion,
                cost, pendingToolCallId, transcript, finalOutput, stopReason, createdAt, updatedAt);
    }

    public AgentState completed(Object output, String reason) {
        return new AgentState(stepRunId, COMPLETED, model, turnCount, toolCallCount, promptTokens,
                completionTokens, costMicros, null, transcript, output, reason, createdAt, updatedAt);
    }

    public AgentState failed(String reason) {
        return new AgentState(stepRunId, FAILED, model, turnCount, toolCallCount, promptTokens,
                completionTokens, costMicros, null, transcript, finalOutput, reason, createdAt, updatedAt);
    }
}
