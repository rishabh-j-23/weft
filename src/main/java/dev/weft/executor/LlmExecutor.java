package dev.weft.executor;

import dev.weft.common.JsonCodec;
import dev.weft.config.WeftProperties;
import dev.weft.engine.Expressions;
import dev.weft.engine.StepResult;
import dev.weft.workflow.LlmConfig;
import dev.weft.workflow.StepDefinition;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class LlmExecutor {

    private final LlmProvider provider;
    private final Expressions expressions;
    private final JsonCodec json;
    private final WeftProperties properties;

    public LlmExecutor(LlmProvider provider, Expressions expressions, JsonCodec json, WeftProperties properties) {
        this.provider = provider;
        this.expressions = expressions;
        this.json = json;
        this.properties = properties;
    }

    public StepResult execute(StepDefinition definition, Map<String, Object> root) {
        LlmConfig config = definition.llm();
        String system;
        String prompt;
        try {
            system = config.system() == null ? null : expressions.render(config.system(), root);
            prompt = expressions.render(config.prompt(), root);
        } catch (RuntimeException e) {
            throw new LlmException("Unable to render LLM prompt: " + e.getMessage(), false);
        }
        String model = config.model() == null || config.model().isBlank()
                ? properties.llm().defaultModel()
                : config.model();

        long started = System.nanoTime();
        LlmResponse response = provider.complete(new LlmRequest(
                model, system, prompt, config.temperatureOrDefault(), config.maxTokensOrDefault()));
        String cleaned = stripCodeFence(response.text());

        Object output;
        if (config.expectJsonOrDefault()) {
            Optional<Object> parsed = json.tryParseJson(cleaned);
            if (parsed.isEmpty() || !(parsed.get() instanceof Map<?, ?>)) {
                throw new LlmException("Expected a JSON object from the LLM, got: " + oneLine(cleaned, 160), true);
            }
            output = parsed.get();
        } else {
            output = json.tryParseJson(cleaned).orElse(cleaned);
        }
        long durationMs = (System.nanoTime() - started) / 1_000_000L;
        return new StepResult(output, durationMs, response.model(), response.promptTokens(),
                response.completionTokens(), response.costMicros());
    }

    private static String stripCodeFence(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline > 0) {
                trimmed = trimmed.substring(firstNewline + 1).trim();
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3).trim();
            }
        }
        return trimmed;
    }

    private static String oneLine(String text, int max) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max) + "...";
    }
}
