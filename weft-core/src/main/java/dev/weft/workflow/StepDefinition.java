package dev.weft.workflow;

public record StepDefinition(
        String key,
        String name,
        StepType type,
        String when,
        RetryPolicy retry,
        LlmConfig llm,
        HttpConfig http,
        ApprovalConfig approval,
        ToolConfig tool,
        AgentConfig agent) {

    /**
     * Convenience constructor for the original declarative + tool step types.
     */
    public StepDefinition(String key, String name, StepType type, String when, RetryPolicy retry,
                          LlmConfig llm, HttpConfig http, ApprovalConfig approval, ToolConfig tool) {
        this(key, name, type, when, retry, llm, http, approval, tool, null);
    }

    /**
     * Convenience constructor for the three original declarative step types (no tool/agent config).
     */
    public StepDefinition(String key, String name, StepType type, String when, RetryPolicy retry,
                          LlmConfig llm, HttpConfig http, ApprovalConfig approval) {
        this(key, name, type, when, retry, llm, http, approval, null, null);
    }

    public String label() {
        return name == null || name.isBlank() ? key : name;
    }

    public RetryPolicy effectiveRetry() {
        return retry == null ? RetryPolicy.single() : retry;
    }

    public boolean hasCondition() {
        return when != null && !when.isBlank();
    }

    /**
     * Tool handler name to dispatch to. Defaults to the step key when {@code tool.name} is blank.
     */
    public String effectiveToolName() {
        if (tool == null || tool.name() == null || tool.name().isBlank()) {
            return key;
        }
        return tool.name().trim();
    }
}
