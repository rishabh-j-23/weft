package dev.weft.workflow;

public record LlmConfig(
        String model,
        String system,
        String prompt,
        Double temperature,
        Integer maxTokens,
        Boolean expectJson) {

    public double temperatureOrDefault() {
        return temperature == null ? 0.0 : temperature;
    }

    public int maxTokensOrDefault() {
        return maxTokens == null ? 512 : maxTokens;
    }

    public boolean expectJsonOrDefault() {
        return expectJson != null && expectJson;
    }
}
