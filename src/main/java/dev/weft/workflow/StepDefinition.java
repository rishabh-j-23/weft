package dev.weft.workflow;

public record StepDefinition(
        String key,
        String name,
        StepType type,
        String when,
        RetryPolicy retry,
        LlmConfig llm,
        HttpConfig http,
        ApprovalConfig approval) {

    public String label() {
        return name == null || name.isBlank() ? key : name;
    }

    public RetryPolicy effectiveRetry() {
        return retry == null ? RetryPolicy.single() : retry;
    }

    public boolean hasCondition() {
        return when != null && !when.isBlank();
    }
}
