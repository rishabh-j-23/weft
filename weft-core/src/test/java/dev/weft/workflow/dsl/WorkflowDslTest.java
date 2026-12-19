package dev.weft.workflow.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.common.JsonCodec;
import dev.weft.engine.Expressions;
import dev.weft.tool.ToolRegistry;
import dev.weft.workflow.ApprovalConfig;
import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.StepType;
import dev.weft.workflow.WorkflowDefinition;
import dev.weft.workflow.WorkflowValidator;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WorkflowDslTest {

    private final JsonCodec json = new JsonCodec(new ObjectMapper());

    @Test
    void buildsDeclarativeAndToolStepsThatValidateAndRoundTrip() {
        Workflow workflow = Workflow.named("refund-triage")
                .description("Test flow")
                .step("triage", s -> s.name("Classify").retry(2, 200, 2.0, 1000)
                        .llmJson("You are a triage classifier.", "Message: {{ input.message }}"))
                .step("lookup_order", s -> s.name("Look up").retry(4, 300, 2.0, 2000).tool("lookup_order"))
                .step("approval", s -> s.when("input.amount > 250").approval("Approve {{ input.amount }}?", 600))
                .step("issue_refund", s -> s.when("steps.triage.output.decision == 'approve'").tool("issue_refund"))
                .step("reply", s -> s.llm("You are a support agent.", "Reply to {{ input.customerName }}"))
                .build();

        WorkflowDefinition definition = workflow.definition();
        assertThat(definition.name()).isEqualTo("refund-triage");
        assertThat(definition.description()).isEqualTo("Test flow");
        assertThat(definition.steps()).extracting(StepDefinition::key)
                .containsExactly("triage", "lookup_order", "approval", "issue_refund", "reply");
        assertThat(definition.steps()).extracting(StepDefinition::type).containsExactly(
                StepType.LLM, StepType.TOOL, StepType.APPROVAL, StepType.TOOL, StepType.LLM);
        assertThat(definition.steps().get(0).name()).isEqualTo("Classify");
        assertThat(definition.steps().get(0).llm().expectJsonOrDefault()).isTrue();
        assertThat(definition.steps().get(0).llm().temperatureOrDefault()).isZero();
        assertThat(definition.steps().get(1).effectiveToolName()).isEqualTo("lookup_order");
        assertThat(definition.steps().get(1).effectiveRetry().attempts()).isEqualTo(4);
        assertThat(definition.steps().get(2).when()).isEqualTo("input.amount > 250");
        assertThat(definition.steps().get(2).approval().timeoutOrDefault()).isEqualTo(600);
        assertThat(definition.steps().get(3).when()).isEqualTo("steps.triage.output.decision == 'approve'");
        assertThat(definition.steps().get(4).retry()).isNull();

        ToolRegistry registry = new ToolRegistry();
        registry.register("lookup_order", context -> Map.of());
        registry.register("issue_refund", context -> Map.of());
        assertThatCode(() -> new WorkflowValidator(new Expressions(json), registry).validate(definition))
                .doesNotThrowAnyException();

        // The DSL produces the same serialisable definition the JSON API uses.
        String encoded = json.write(definition);
        WorkflowDefinition decoded = json.readDefinitionStrict(encoded);
        assertThat(decoded).isEqualTo(definition);
        assertThat(encoded).contains("\"type\":\"tool\"").contains("\"name\":\"lookup_order\"");
    }

    @Test
    void approvalPolicyCanBeConfiguredOnTheDslAndRoundTrips() {
        Workflow workflow = Workflow.named("approval-flow")
                .step("gate", s -> s.approval("Approve refund?")
                        .approvers("reviewer", "finance")
                        .requiredApprovals(2)
                        .separationOfDuties(true))
                .step("legacy_gate", s -> s.approval("Approve as before?", 60))
                .build();

        ApprovalConfig policy = workflow.definition().steps().get(0).approval();
        assertThat(policy.approverRolesOrEmpty()).containsExactly("reviewer", "finance");
        assertThat(policy.effectiveRequiredApprovals()).isEqualTo(2);
        assertThat(policy.separationOfDutiesEnabled()).isTrue();

        ApprovalConfig legacy = workflow.definition().steps().get(1).approval();
        assertThat(legacy.approverRolesOrEmpty()).isEmpty();
        assertThat(legacy.effectiveRequiredApprovals()).isEqualTo(1);
        assertThat(legacy.separationOfDutiesEnabled()).isFalse();

        WorkflowDefinition decoded = json.readDefinitionStrict(json.write(workflow.definition()));
        assertThat(decoded).isEqualTo(workflow.definition());
        assertThatCode(() -> new WorkflowValidator(new Expressions(json)).validate(decoded))
                .doesNotThrowAnyException();
    }

    @Test
    void stepNeedsExactlyOneAction() {
        assertThatThrownBy(() -> new StepBuilder("empty").build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("needs one of llm(...), http(...), approval(...), or tool(...)");
    }

    @Test
    void mixingActionTypesOnOneStepIsRejected() {
        StepBuilder step = new StepBuilder("mixed").tool("echo");
        assertThatThrownBy(() -> step.http("GET", "https://example.com"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already configured as a tool step");

        // Duplicate step keys are rejected by WorkflowValidator at registration time.
        Workflow duplicateKeys = Workflow.named("dup-flow")
                .step("a", s -> s.llm("system", "prompt"))
                .step("a", s -> s.llm("system", "other"))
                .build();
        assertThatThrownBy(() -> new WorkflowValidator(new Expressions(json)).validate(duplicateKeys.definition()))
                .hasMessageContaining("duplicate step key");
    }

    @Test
    void standaloneStepBuilderAndConvenienceOverloadsPopulateDefinitions() {
        StepBuilder http = new StepBuilder("call")
                .name("Call API")
                .when("input.go == true")
                .retry(3, 100, 1.5, 500)
                .http("POST", "https://api.example.com", Map.of("X-Test", "1"), "{\"a\":1}", 7);
        StepDefinition step = http.build();
        assertThat(step.type()).isEqualTo(StepType.HTTP);
        assertThat(step.http().methodOrDefault()).isEqualTo("POST");
        assertThat(step.http().timeoutOrDefault()).isEqualTo(7);
        assertThat(step.http().headersOrEmpty()).containsEntry("X-Test", "1");
        assertThat(step.effectiveRetry().factor()).isEqualTo(1.5);

        StepDefinition approval = new StepBuilder("gate").approval("Ship?").build();
        assertThat(approval.approval().timeoutOrDefault()).isEqualTo(3600);

        Workflow workflow = Workflow.named("via-builder")
                .step(http)
                .step("ask", s -> s.llm("system", "prompt"))
                .build();
        assertThat(workflow.steps()).hasSize(2);
        assertThat(workflow.toString()).contains("via-builder").contains("2 steps");
    }
}
