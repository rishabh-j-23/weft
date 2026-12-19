package dev.weft.executor;

public record LlmRequest(String model, String system, String prompt, double temperature, int maxTokens) {
}
