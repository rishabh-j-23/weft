package dev.weft.agent;

import java.util.List;

/**
 * One message in the durable agent transcript. Roles follow the OpenAI chat format:
 * {@code system}, {@code user}, {@code assistant} (possibly carrying tool calls), and
 * {@code tool} (the result of one tool call, linked by {@code toolCallId}).
 */
public record AgentMessage(
        String role,
        String content,
        String toolCallId,
        String toolName,
        List<ToolCall> toolCalls) {

    public AgentMessage {
        role = role == null ? "" : role;
        content = content == null ? "" : content;
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    public static AgentMessage system(String content) {
        return new AgentMessage("system", content, null, null, List.of());
    }

    public static AgentMessage user(String content) {
        return new AgentMessage("user", content, null, null, List.of());
    }

    public static AgentMessage assistant(String content) {
        return new AgentMessage("assistant", content, null, null, List.of());
    }

    public static AgentMessage assistantToolCalls(String content, List<ToolCall> toolCalls) {
        return new AgentMessage("assistant", content, null, null, toolCalls);
    }

    public static AgentMessage tool(String toolCallId, String toolName, String content) {
        return new AgentMessage("tool", content, toolCallId, toolName, List.of());
    }

    public boolean hasToolCalls() {
        return toolCalls != null && !toolCalls.isEmpty();
    }
}
