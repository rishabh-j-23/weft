package dev.weft.executor;

public record LlmResponse(
        String text,
        String model,
        int promptTokens,
        int completionTokens,
        long costMicros) {
}
