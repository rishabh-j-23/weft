package dev.weft.engine;

public record StepResult(
        Object output,
        long durationMs,
        String llmModel,
        Integer promptTokens,
        Integer completionTokens,
        Long costMicros) {

    public static StepResult of(Object output, long durationMs) {
        return new StepResult(output, durationMs, null, null, null, null);
    }
}
