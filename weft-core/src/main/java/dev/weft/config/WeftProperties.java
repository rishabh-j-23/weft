package dev.weft.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * All user-facing configuration lives under {@code weft.*}. Every field has a
 * sensible default so an application can add the starter and run with zero weft
 * configuration.
 *
 * <p>The compact constructors also fill defaults, so directly constructed instances
 * (tests, plain Spring contexts) behave the same as bound ones.
 */
@ConfigurationProperties(prefix = "weft")
public record WeftProperties(
        @DefaultValue("") String apiKey,
        @DefaultValue("http://localhost:8088") String baseUrl,
        @DefaultValue Worker worker,
        @DefaultValue Llm llm) {

    public WeftProperties {
        apiKey = apiKey == null ? "" : apiKey.trim();
        baseUrl = (baseUrl == null || baseUrl.isBlank()) ? "http://localhost:8088" : baseUrl.trim();
        worker = worker == null ? Worker.DEFAULTS : worker;
        llm = llm == null ? Llm.DEFAULTS : llm;
    }

    public boolean apiKeyConfigured() {
        return !apiKey.isBlank();
    }

    public record Worker(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("8") int concurrency,
            @DefaultValue("100") long pollIntervalMs,
            @DefaultValue("10000") long leaseDurationMs,
            @DefaultValue("2000") long heartbeatIntervalMs,
            @DefaultValue("2000") long reaperIntervalMs) {

        static final Worker DEFAULTS = new Worker(true, 8, 100, 10_000, 2_000, 2_000);

        public Worker {
            concurrency = Math.max(1, concurrency);
            pollIntervalMs = pollIntervalMs <= 0 ? 100 : pollIntervalMs;
            leaseDurationMs = leaseDurationMs <= 0 ? 10_000 : leaseDurationMs;
            heartbeatIntervalMs = heartbeatIntervalMs <= 0 ? 2_000 : heartbeatIntervalMs;
            reaperIntervalMs = reaperIntervalMs <= 0 ? 2_000 : reaperIntervalMs;
        }
    }

    public record Llm(
            @DefaultValue("mock") String provider,
            @DefaultValue("https://api.openai.com/v1") String baseUrl,
            @DefaultValue("") String apiKey,
            @DefaultValue("gpt-4o-mini") String defaultModel,
            @DefaultValue("30") int timeoutSeconds,
            @DefaultValue("0.15") double inputUsdPerMillionTokens,
            @DefaultValue("0.60") double outputUsdPerMillionTokens) {

        static final Llm DEFAULTS = new Llm("mock", "https://api.openai.com/v1", "", "gpt-4o-mini", 30, 0.15, 0.60);

        public Llm {
            provider = (provider == null || provider.isBlank()) ? "mock" : provider.trim();
            baseUrl = (baseUrl == null || baseUrl.isBlank()) ? "https://api.openai.com/v1" : baseUrl.trim();
            apiKey = apiKey == null ? "" : apiKey.trim();
            defaultModel = (defaultModel == null || defaultModel.isBlank()) ? "gpt-4o-mini" : defaultModel.trim();
            timeoutSeconds = timeoutSeconds <= 0 ? 30 : timeoutSeconds;
            inputUsdPerMillionTokens = Math.max(0.0, inputUsdPerMillionTokens);
            outputUsdPerMillionTokens = Math.max(0.0, outputUsdPerMillionTokens);
        }
    }
}
