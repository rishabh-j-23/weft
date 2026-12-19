package dev.weft.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.api.ApiException;
import dev.weft.common.JsonCodec;
import dev.weft.engine.Expressions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

class WorkflowValidatorTest {

    private final JsonCodec json = new JsonCodec(new ObjectMapper());
    private final WorkflowValidator validator = new WorkflowValidator(new Expressions(json));

    private WorkflowDefinition definition(StepDefinition... steps) {
        return new WorkflowDefinition("test-flow", "test", List.of(steps));
    }

    private StepDefinition llmStep(String key, String prompt) {
        return new StepDefinition(key, "test step", StepType.LLM, null, null,
                new LlmConfig(null, "system", prompt, 0.0, 100, true), null, null);
    }

    private void assertInvalid(WorkflowDefinition definition, String expectedFragment) {
        assertThatThrownBy(() -> validator.validate(definition))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining(expectedFragment)
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo("INVALID_WORKFLOW");
    }

    @Test
    void bundledRefundTriageWorkflowIsValid() throws IOException {
        String raw = new ClassPathResource("workflows/refund-triage.json").getContentAsString(StandardCharsets.UTF_8);
        WorkflowDefinition parsed = json.readDefinitionStrict(raw);
        assertThatCode(() -> validator.validate(parsed)).doesNotThrowAnyException();
        assertThat(parsed.name()).isEqualTo("refund-triage");
        assertThat(parsed.steps()).extracting(StepDefinition::key)
                .containsExactly("triage", "lookup_order", "approval", "issue_refund", "reply");
        assertThat(parsed.steps().get(1).effectiveRetry().attempts()).isEqualTo(4);
        assertThat(parsed.steps().get(2).hasCondition()).isTrue();
    }

    @Test
    void unknownFieldsInDefinitionAreRejectedNotIgnored() {
        String raw = """
                {"name":"typo-flow","description":"d","steps":[
                  {"key":"a","type":"http","htp":{"url":"http://example.com"}}
                ]}
                """;
        assertThatThrownBy(() -> json.readDefinitionStrict(raw))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("htp");
    }

    @Test
    void duplicateStepKeysAreRejected() {
        assertInvalid(definition(llmStep("same", "a"), llmStep("same", "b")), "duplicate step key");
    }

    @Test
    void needsAtLeastOneStep() {
        assertInvalid(new WorkflowDefinition("empty-flow", "", List.of()), "at least one step");
    }

    @Test
    void workflowNameMustBeSlug() {
        assertInvalid(new WorkflowDefinition("Bad Name!", "", List.of(llmStep("a", "hi"))), "workflow name");
    }

    @Test
    void llmStepRequiresPromptAndValidTemplates() {
        assertInvalid(definition(llmStep("a", "   ")), "prompt is required");
        assertInvalid(definition(llmStep("a", "Hello {{ input.name ")), "Unclosed");
        assertInvalid(definition(llmStep("a", "{{ input.name + }}")), "Invalid expression");
    }

    @Test
    void httpStepRequiresUrlAndKnownMethod() {
        StepDefinition noUrl = new StepDefinition("call", null, StepType.HTTP, null, null, null,
                new HttpConfig("GET", "  ", null, null, 5), null);
        assertInvalid(definition(noUrl), "url is required");

        StepDefinition badScheme = new StepDefinition("call", null, StepType.HTTP, null, null, null,
                new HttpConfig("GET", "ftp://example.com", null, null, 5), null);
        assertInvalid(definition(badScheme), "must start with http");

        StepDefinition badMethod = new StepDefinition("call", null, StepType.HTTP, null, null, null,
                new HttpConfig("TRACE", "https://example.com", null, null, 5), null);
        assertInvalid(definition(badMethod), "method must be one of");

        StepDefinition badHeader = new StepDefinition("call", null, StepType.HTTP, null, null, null,
                new HttpConfig("GET", "https://example.com", java.util.Map.of("Bad Header", "x"), null, 5), null);
        assertInvalid(definition(badHeader), "invalid header name");
    }

    @Test
    void retryPolicyBoundsAreEnforced() {
        StepDefinition tooMany = new StepDefinition("a", null, StepType.LLM, null,
                new RetryPolicy(11, 100L, 2.0, 1000L), new LlmConfig(null, null, "hi", 0.0, 10, false), null, null);
        assertInvalid(definition(tooMany), "maxAttempts");

        StepDefinition badFactor = new StepDefinition("a", null, StepType.LLM, null,
                new RetryPolicy(2, 100L, 0.5, 1000L), new LlmConfig(null, null, "hi", 0.0, 10, false), null, null);
        assertInvalid(definition(badFactor), "multiplier");
    }

    @Test
    void invalidConditionIsRejectedAtRegistration() {
        StepDefinition badWhen = new StepDefinition("a", null, StepType.LLM, "input.amount >", null,
                new LlmConfig(null, null, "hi", 0.0, 10, false), null, null);
        assertInvalid(definition(badWhen), "Invalid expression in step 'a'.when");
    }

    @Test
    void templatedUrlWithStaticSchemeIsAccepted() {
        StepDefinition step = new StepDefinition("call", null, StepType.HTTP, null, null, null,
                new HttpConfig("GET", "https://api.example.com/orders/{{ input.orderId }}", null, null, 5), null);
        assertThatCode(() -> validator.validate(definition(step))).doesNotThrowAnyException();
    }
}
