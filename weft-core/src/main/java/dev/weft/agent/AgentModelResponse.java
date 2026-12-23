package dev.weft.agent;

/**
 * Model reply: an assistant message (final text or tool calls) plus usage accounting.
 */
public record AgentModelResponse(
        AgentMessage message,
        String model,
        int promptTokens,
        int completionTokens,
        long costMicros) {
}
