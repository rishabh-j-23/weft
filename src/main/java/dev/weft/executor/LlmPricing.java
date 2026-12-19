package dev.weft.executor;

import dev.weft.config.WeftProperties;
import org.springframework.stereotype.Component;

/**
 * Converts token counts into micro-dollars (1 USD = 1,000,000 micros) using the
 * configured per-million-token prices. Cost is an estimate, not a billing record.
 */
@Component
public class LlmPricing {

    private final WeftProperties properties;

    public LlmPricing(WeftProperties properties) {
        this.properties = properties;
    }

    public long costMicros(int promptTokens, int completionTokens) {
        double input = properties.llm().inputUsdPerMillionTokens();
        double output = properties.llm().outputUsdPerMillionTokens();
        return Math.max(0L, Math.round(promptTokens * input + completionTokens * output));
    }

    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return Math.max(1, (int) Math.ceil(text.length() / 4.0));
    }
}
