package dev.weft.agent;

import dev.weft.tool.ToolDefinition;
import java.util.List;

/**
 * Input to a tool-calling model adapter. Only the allowed tools are exposed.
 */
public record AgentModelRequest(
        String model,
        List<AgentMessage> messages,
        List<ToolDefinition> tools,
        double temperature,
        int maxTokens) {

    public AgentModelRequest {
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }
}
