package dev.weft.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "weft")
public record WeftProperties(String apiKey, String baseUrl, Worker worker, Llm llm) {

    public record Worker(
            boolean enabled,
            int concurrency,
            long pollIntervalMs,
            long leaseDurationMs,
            long heartbeatIntervalMs,
            long reaperIntervalMs) {
    }

    public record Llm(
            String provider,
            String baseUrl,
            String apiKey,
            String defaultModel,
            int timeoutSeconds,
            double inputUsdPerMillionTokens,
            double outputUsdPerMillionTokens) {
    }
}
