package dev.weft.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class WeftPropertiesTest {

    @Test
    void compactConstructorFillsDefaultsForDirectConstruction() {
        WeftProperties properties = new WeftProperties(null, null, null, null);

        assertThat(properties.apiKey()).isEmpty();
        assertThat(properties.apiKeyConfigured()).isFalse();
        assertThat(properties.baseUrl()).isEqualTo("http://localhost:8088");
        assertThat(properties.worker()).isEqualTo(new WeftProperties.Worker(true, 8, 100, 10_000, 2_000, 2_000));
        assertThat(properties.llm()).isEqualTo(new WeftProperties.Llm(
                "mock", "https://api.openai.com/v1", "", "gpt-4o-mini", 30, 0.15, 0.60));
    }

    @Test
    void normalisesBlankValuesAndOutOfRangeDefaults() {
        WeftProperties properties = new WeftProperties("  secret  ", "   ",
                new WeftProperties.Worker(true, 0, 0, -1, 0, 0),
                new WeftProperties.Llm("  ", "", null, " ", 0, -1.0, -2.0));

        assertThat(properties.apiKey()).isEqualTo("secret");
        assertThat(properties.apiKeyConfigured()).isTrue();
        assertThat(properties.baseUrl()).isEqualTo("http://localhost:8088");
        assertThat(properties.worker().concurrency()).isEqualTo(1);
        assertThat(properties.worker().pollIntervalMs()).isEqualTo(100);
        assertThat(properties.worker().leaseDurationMs()).isEqualTo(10_000);
        assertThat(properties.worker().heartbeatIntervalMs()).isEqualTo(2_000);
        assertThat(properties.worker().reaperIntervalMs()).isEqualTo(2_000);
        assertThat(properties.llm().provider()).isEqualTo("mock");
        assertThat(properties.llm().baseUrl()).isEqualTo("https://api.openai.com/v1");
        assertThat(properties.llm().apiKey()).isEmpty();
        assertThat(properties.llm().defaultModel()).isEqualTo("gpt-4o-mini");
        assertThat(properties.llm().timeoutSeconds()).isEqualTo(30);
        assertThat(properties.llm().inputUsdPerMillionTokens()).isZero();
        assertThat(properties.llm().outputUsdPerMillionTokens()).isZero();
    }
}
