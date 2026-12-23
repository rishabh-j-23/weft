package dev.weft.agent;

/**
 * Multi-turn tool-calling model SPI. Implementations only perform one model round trip;
 * durability, tool execution, approvals and budgets belong to the engine.
 *
 * <p>Override this bean to plug in Spring AI, LangChain4j, Anthropic, a local model, or
 * a deterministic scripted model for evals.
 */
@FunctionalInterface
public interface ToolCallingModel {

    AgentModelResponse complete(AgentModelRequest request);
}
