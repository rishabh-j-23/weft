package dev.weft.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.api.ApiException;
import dev.weft.common.JsonCodec;
import dev.weft.engine.Expressions;
import dev.weft.tool.ToolRegistry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WorkflowValidatorTest {

    private final JsonCodec json = new JsonCodec(new ObjectMapper());
    private final WorkflowValidator validator = new WorkflowValidator(new Expressions(json));

    private static ToolRegistry registryWith(String... names) {
        ToolRegistry registry = new ToolRegistry();
        for (String name : names) {
            registry.register(name, context -> Map.of("ok", true));
        }
        return registry;
    }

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
    void jsonDefinitionWithToolStepIsParsedStrictlyAndValidated() {
        String raw = """
                {"name":"json-flow","description":"d","steps":[
                  {"key":"work","type":"tool","tool":{"name":"echo"},
                   "retry":{"maxAttempts":2,"initialDelayMs":100,"multiplier":2.0,"maxDelayMs":1000}},
                  {"key":"ask","type":"llm","when":"steps.work.output.ok == true",
                   "llm":{"system":"s","prompt":"{{ steps.work.output }}","expectJson":true}}
                ]}
                """;
        WorkflowDefinition parsed = json.readDefinitionStrict(raw);
        assertThat(parsed.name()).isEqualTo("json-flow");
        assertThat(parsed.steps()).extracting(StepDefinition::key).containsExactly("work", "ask");
        assertThat(parsed.steps().get(0).type()).isEqualTo(StepType.TOOL);
        assertThat(parsed.steps().get(0).effectiveToolName()).isEqualTo("echo");
        assertThat(parsed.steps().get(0).effectiveRetry().attempts()).isEqualTo(2);
        assertThat(parsed.steps().get(1).hasCondition()).isTrue();

        WorkflowValidator withTools = new WorkflowValidator(new Expressions(json), registryWith("echo"));
        assertThatCode(() -> withTools.validate(parsed)).doesNotThrowAnyException();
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
                new HttpConfig("GET", "https://example.com", Map.of("Bad Header", "x"), null, 5), null);
        assertInvalid(definition(badHeader), "invalid header name");
    }

    @Test
    void toolStepNeedsAConfigAndAMatchingHandlerName() {
        StepDefinition noConfig = new StepDefinition("call", null, StepType.TOOL, null, null, null, null, null);
        assertInvalid(definition(noConfig), "tool configuration is required");

        StepDefinition badName = new StepDefinition("call", null, StepType.TOOL, null, null, null, null, null,
                new ToolConfig("not a tool!"));
        assertInvalid(definition(badName), "tool.name must start with a letter");

        StepDefinition mismatchedConfig = new StepDefinition("call", null, StepType.TOOL, null, null, null, null, null,
                new ToolConfig("not a tool!"));
        assertThatThrownBy(() -> new WorkflowValidator(new Expressions(json), registryWith("echo"))
                .validate(definition(mismatchedConfig)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("tool.name must start with a letter");

        // Empty tool name defaults to the step key.
        StepDefinition defaultedName = new StepDefinition("echo", null, StepType.TOOL, null, null, null, null, null,
                new ToolConfig(""));
        assertThat(defaultedName.effectiveToolName()).isEqualTo("echo");
        assertThatCode(() -> new WorkflowValidator(new Expressions(json), registryWith("echo"))
                .validate(definition(defaultedName))).doesNotThrowAnyException();
    }

    @Test
    void toolStepMustReferenceARegisteredHandlerAtRegistrationTime() {
        StepDefinition unknown = new StepDefinition("call", null, StepType.TOOL, null, null, null, null, null,
                new ToolConfig("missing_tool"));
        assertThatThrownBy(() -> new WorkflowValidator(new Expressions(json), registryWith("echo"))
                .validate(definition(unknown)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("unknown tool 'missing_tool'")
                .hasMessageContaining("echo");

        StepDefinition known = new StepDefinition("call", null, StepType.TOOL, null, new RetryPolicy(3, 100L, 2.0, 1000L),
                null, null, null, new ToolConfig("echo"));
        assertThatCode(() -> new WorkflowValidator(new Expressions(json), registryWith("echo"))
                .validate(definition(known))).doesNotThrowAnyException();
    }

    @Test
    void configurationBlocksForOtherStepTypesAreRejected() {
        StepDefinition toolOnLlm = new StepDefinition("a", null, StepType.LLM, null, null,
                new LlmConfig(null, null, "hi", 0.0, 10, false), null, null, new ToolConfig("echo"));
        assertInvalid(definition(toolOnLlm), "tool is only valid for a tool step");

        StepDefinition llmOnTool = new StepDefinition("a", null, StepType.TOOL, null, null,
                new LlmConfig(null, null, "hi", 0.0, 10, false), null, null, new ToolConfig("echo"));
        assertInvalid(definition(llmOnTool), "llm is only valid for an llm step");
    }

    @Test
    void approvalPolicyFieldsAreValidated() {
        StepDefinition badRole = new StepDefinition("gate", null, StepType.APPROVAL, null, null, null, null,
                new ApprovalConfig("Approve?", 60, List.of("bad role!"), 1, true));
        assertInvalid(definition(badRole), "invalid role name");

        StepDefinition duplicateRole = new StepDefinition("gate", null, StepType.APPROVAL, null, null, null, null,
                new ApprovalConfig("Approve?", 60, List.of("Reviewer", "reviewer"), 1, null));
        assertInvalid(definition(duplicateRole), "more than once");

        StepDefinition tooManyApprovals = new StepDefinition("gate", null, StepType.APPROVAL, null, null, null, null,
                new ApprovalConfig("Approve?", 60, List.of("REVIEWER"), 11, null));
        assertInvalid(definition(tooManyApprovals), "requiredApprovals must be between 1 and 10");

        List<String> elevenRoles = List.of("R1", "R2", "R3", "R4", "R5", "R6", "R7", "R8", "R9", "R10", "R11");
        StepDefinition tooManyRoles = new StepDefinition("gate", null, StepType.APPROVAL, null, null, null, null,
                new ApprovalConfig("Approve?", 60, elevenRoles, 1, null));
        assertInvalid(definition(tooManyRoles), "at most 10 roles");

        StepDefinition valid = new StepDefinition("gate", null, StepType.APPROVAL, null, null, null, null,
                new ApprovalConfig("Approve?", 60, List.of("REVIEWER", "FINANCE"), 2, true));
        assertThatCode(() -> validator.validate(definition(valid))).doesNotThrowAnyException();
        assertThat(valid.approval().effectiveRequiredApprovals()).isEqualTo(2);
        assertThat(valid.approval().separationOfDutiesEnabled()).isTrue();
    }

    @Test
    void legacyApprovalConfigKeepsSingleApproverDefaults() {
        ApprovalConfig legacy = new ApprovalConfig("Approve?", 60);
        assertThat(legacy.approverRolesOrEmpty()).isEmpty();
        assertThat(legacy.effectiveRequiredApprovals()).isEqualTo(1);
        assertThat(legacy.separationOfDutiesEnabled()).isFalse();
        assertThat(legacy.timeoutOrDefault()).isEqualTo(60);
        assertThat(new ApprovalConfig(null, 10).with(List.of("REVIEWER"), 2, true))
                .extracting(ApprovalConfig::approverRoles, ApprovalConfig::requiredApprovals,
                        ApprovalConfig::separationOfDuties)
                .containsExactly(List.of("REVIEWER"), 2, true);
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
