package dev.weft.executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.common.JsonCodec;
import dev.weft.config.WeftProperties;
import dev.weft.engine.Expressions;
import dev.weft.engine.StepResult;
import dev.weft.workflow.LlmConfig;
import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.StepType;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LlmExecutorTest {

    private final JsonCodec json = new JsonCodec(new ObjectMapper());
    private final Expressions expressions = new Expressions(json);
    private final WeftProperties properties = new WeftProperties(
            "", "http://localhost:8088",
            new WeftProperties.Worker(true, 8, 100, 10_000, 2_000, 2_000),
            new WeftProperties.Llm("mock", "", "", "gpt-4o-mini", 30, 0.15, 0.60));

    private LlmExecutor executorReturning(String text) {
        return new LlmExecutor(request -> new LlmResponse(text, "stub/model", 11, 7, 42L),
                expressions, json, properties);
    }

    private StepDefinition step(LlmConfig config) {
        return new StepDefinition("ask", "Ask", StepType.LLM, null, null, config, null, null);
    }

    @Test
    void parsesJsonResponseAndStripsMarkdownFence() {
        LlmExecutor executor = executorReturning("```json\n{\"risk\":\"high\",\"score\":0.9}\n```");
        StepResult result = executor.execute(
                step(new LlmConfig(null, null, "Assess {{ input.message }}", 0.0, 100, true)),
                Map.of("input", Map.of("message", "I want a chargeback")));

        assertThat(result.output()).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) result.output()).get("risk")).isEqualTo("high");
        assertThat(result.llmModel()).isEqualTo("stub/model");
        assertThat(result.promptTokens()).isEqualTo(11);
        assertThat(result.completionTokens()).isEqualTo(7);
        assertThat(result.costMicros()).isEqualTo(42L);
    }

    @Test
    void keepsPlainTextWhenJsonIsNotExpected() {
        LlmExecutor executor = executorReturning("Hi Aarav, your refund is on its way.");
        StepResult result = executor.execute(
                step(new LlmConfig("custom-model", null, "Write to {{ input.name }}", 0.2, 80, false)),
                Map.of("input", Map.of("name", "Aarav")));

        assertThat(result.output()).isEqualTo("Hi Aarav, your refund is on its way.");
    }

    @Test
    void nonJsonAnswerForJsonStepIsRetryable() {
        LlmExecutor executor = executorReturning("Sorry, I cannot help with that.");
        assertThatThrownBy(() -> executor.execute(
                step(new LlmConfig(null, null, "Classify", 0.0, 100, true)), Map.of()))
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("Expected a JSON object")
                .satisfies(e -> assertThat(((LlmException) e).retryable()).isTrue());
    }

    @Test
    void providerFailuresPropagateRetryability() {
        LlmExecutor executor = new LlmExecutor(request -> {
            throw new LlmException("HTTP 429", true);
        }, expressions, json, properties);
        assertThatThrownBy(() -> executor.execute(
                step(new LlmConfig(null, null, "Classify", 0.0, 100, true)), Map.of()))
                .isInstanceOf(LlmException.class)
                .satisfies(e -> assertThat(((LlmException) e).retryable()).isTrue());
    }

    @Test
    void promptTemplateErrorsAreNotRetryable() {
        LlmExecutor executor = executorReturning("{}");
        assertThatThrownBy(() -> executor.execute(
                step(new LlmConfig(null, null, "Use {{ input.missing }}", 0.0, 100, true)), Map.of("input", Map.of())))
                .isInstanceOf(LlmException.class)
                .satisfies(e -> assertThat(((LlmException) e).retryable()).isFalse());
    }
}
