package dev.weft.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.api.ApiException;
import dev.weft.common.JsonCodec;
import dev.weft.engine.Expressions;
import dev.weft.tool.ToolRegistry;
import dev.weft.workflow.dsl.StepBuilder;
import dev.weft.workflow.dsl.Workflow;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AgentWorkflowTest {

    private final JsonCodec json = new JsonCodec(new ObjectMapper().findAndRegisterModules());

    private static ToolRegistry registry(String... names) {
        ToolRegistry registry = new ToolRegistry();
        for (String name : names) {
            registry.register(name, context -> Map.of());
        }
        return registry;
    }

    private static AgentConfig.Builder validAgent() {
        return AgentConfig.builder()
                .system("You are a careful support agent.")
                .prompt("Resolve {{ input.orderId }}")
                .tools("get_order", "issue_refund")
                .maxTurns(8)
                .maxToolCalls(6)
                .maxIdenticalToolCalls(2)
                .expectJson(true)
                .outputSchema(Map.of("type", "object",
                        "properties", Map.of("status", Map.of("type", "string")),
                        "required", List.of("status")))
                .toolApproval("issue_refund", new ApprovalConfig("Refund {{ input.amount }}?",
                        600, List.of("REVIEWER", "FINANCE"), 2, true));
    }

    @Test
    void dslBuildsAgentStepThatRoundTripsAndValidates() {
        Workflow workflow = Workflow.named("support-agent")
                .description("Durable agent")
                .step("resolve", s -> s.name("Resolve").retry(3, 300, 2.0, 2000).agent(validAgent().build()))
                .build();

        StepDefinition step = workflow.definition().steps().get(0);
        assertThat(step.type()).isEqualTo(StepType.AGENT);
        assertThat(step.agent().toolsOrEmpty()).containsExactly("get_order", "issue_refund");
        assertThat(step.agent().maxTurnsOrDefault()).isEqualTo(8);
        assertThat(step.agent().maxTokensOrDefault()).isEqualTo(512);
        assertThat(step.agent().expectJsonEffective()).isTrue();
        assertThat(step.agent().approvalFor("issue_refund").effectiveRequiredApprovals()).isEqualTo(2);
        assertThat(step.agent().approvalFor("get_order")).isNull();

        String encoded = json.write(workflow.definition());
        assertThat(encoded).contains("\"type\":\"agent\"").contains("\"toolApprovals\"");
        WorkflowDefinition decoded = json.readDefinitionStrict(encoded);
        assertThat(decoded).isEqualTo(workflow.definition());

        WorkflowValidator validator = new WorkflowValidator(new Expressions(json), registry("get_order", "issue_refund"));
        assertThatCode(() -> validator.validate(decoded)).doesNotThrowAnyException();
    }

    @Test
    void agentProfilesMergeWithInlineOverrides() {
        AgentConfig profile = AgentConfig.builder()
                .model("base-model").system("profile system").tools("get_order")
                .maxTurns(6).maxToolCalls(4).temperature(0.2)
                .toolApproval("get_order", new ApprovalConfig("Approve lookup?", 60))
                .build();
        AgentConfig inline = AgentConfig.builder().profile("support-profile")
                .prompt("Inline prompt {{ input.orderId }}").maxTurns(3).build();
        AgentConfig merged = AgentConfig.merge(inline, profile);
        assertThat(merged.profile()).isNull();
        assertThat(merged.model()).isEqualTo("base-model");
        assertThat(merged.system()).isEqualTo("profile system");
        assertThat(merged.prompt()).isEqualTo("Inline prompt {{ input.orderId }}");
        assertThat(merged.toolsOrEmpty()).containsExactly("get_order");
        assertThat(merged.maxTurnsOrDefault()).isEqualTo(3);
        assertThat(merged.maxToolCallsOrDefault()).isEqualTo(4);
        assertThat(merged.temperatureOrDefault()).isEqualTo(0.2);
        assertThat(merged.approvalFor("get_order")).isNotNull();
        // Lists/maps are replaced as a whole when set inline.
        AgentConfig override = AgentConfig.merge(AgentConfig.builder().prompt("p").tools("issue_refund").build(), profile);
        assertThat(override.toolsOrEmpty()).containsExactly("issue_refund");
        assertThat(override.toolApprovalsOrEmpty()).containsKey("get_order");
        // Unconfigured builder fields stay null so they can inherit from a profile.
        AgentConfig bare = AgentConfig.builder().prompt("only prompt").build();
        assertThat(bare.tools()).isNull();
        assertThat(bare.toolApprovals()).isNull();
        assertThat(bare.expectJson()).isNull();
    }

    @Test
    void agentProfileNamesAreValidated() {
        WorkflowValidator validator = new WorkflowValidator(new Expressions(json));
        assertInvalid(agent(validAgent().profile("Bad Name")), ".agent.profile must match", validator);
        assertInvalid(agent(validAgent().profile("  ")), ".agent.profile must match", validator);
        assertThatCode(() -> validator.validate(agent(validAgent().profile("refund-policy"))))
                .doesNotThrowAnyException();
    }

    @Test
    void wildcardToolApprovalAppliesToEveryTool() {
        AgentConfig config = validAgent().toolApproval("*", new ApprovalConfig("Approve?", 60)).build();
        assertThat(config.approvalFor("get_order").timeoutOrDefault()).isEqualTo(60);
        assertThat(config.approvalFor("issue_refund").effectiveRequiredApprovals()).isEqualTo(2);
    }

    @Test
    void agentStepConfigurationConflictsAndMissingConfigAreRejected() {
        StepDefinition wrongLayout = new StepDefinition("a", null, StepType.TOOL, null, null, null, null, null,
                new ToolConfig("get_order"), validAgent().build());
        WorkflowDefinition definition = new WorkflowDefinition("bad-flow", "", List.of(wrongLayout));
        assertInvalid(definition, ".agent is only valid for an agent step", new WorkflowValidator(new Expressions(json)));

        StepDefinition agentOnLlm = new StepDefinition("a", null, StepType.LLM, null, null,
                new LlmConfig(null, "s", "p", null, null, null), null, null, null, validAgent().build());
        assertInvalid(new WorkflowDefinition("bad-flow", "", List.of(agentOnLlm)), ".agent is only valid",
                new WorkflowValidator(new Expressions(json)));

        StepDefinition missing = new StepDefinition("a", null, StepType.AGENT, null, null, null, null, null, null, null);
        assertInvalid(new WorkflowDefinition("bad-flow", "", List.of(missing)),
                ".agent configuration is required", new WorkflowValidator(new Expressions(json)));
    }

    @Test
    void agentStepRequiresPromptAndValidTemplates() {
        WorkflowValidator validator = new WorkflowValidator(new Expressions(json));
        assertInvalid(agent(validAgent().prompt("  ")), ".agent.prompt is required", validator);
        assertInvalid(agent(validAgent().system("Hi {{ input.name ")), "Unclosed", validator);
        assertInvalid(agent(validAgent().prompt("{{ input.orderId + }}")), "Invalid expression", validator);
    }

    @Test
    void agentStepRejectsUnknownToolsAndInvalidLimits() {
        WorkflowValidator withTools = new WorkflowValidator(new Expressions(json), registry("get_order"));
        assertInvalid(agent(validAgent()), ".agent references unknown tool 'issue_refund'", withTools);

        WorkflowValidator validator = new WorkflowValidator(new Expressions(json));
        assertInvalid(agent(validAgent().maxTurns(0)), ".agent.maxTurns must be between 1 and 32", validator);
        assertInvalid(agent(validAgent().maxToolCalls(-1)), ".agent.maxToolCalls must be between 0 and 128", validator);
        assertInvalid(agent(validAgent().maxIdenticalToolCalls(0)), ".agent.maxIdenticalToolCalls must be between 1 and 10", validator);
        assertInvalid(agent(validAgent().maxTotalTokens(0)), ".agent.maxTotalTokens must be at least 1", validator);
        assertInvalid(agent(validAgent().maxCostMicros(-5L)), ".agent.maxCostMicros must not be negative", validator);
        assertInvalid(agent(validAgent().temperature(3.0)), ".agent.temperature must be between 0 and 2", validator);
        assertInvalid(agent(validAgent().maxTokens(0)), ".agent.maxTokens must be between 1 and 16384", validator);
        assertInvalid(agent(validAgent().tools("get_order", "get_order")), "lists tool 'get_order' more than once", validator);
        assertInvalid(agent(validAgent().tools("bad tool")), "invalid tool name", validator);
    }

    @Test
    void agentStepValidatesOutputSchemaAndToolApprovalPolicies() {
        WorkflowValidator validator = new WorkflowValidator(new Expressions(json));
        assertInvalid(agent(validAgent().outputSchema(Map.of())), ".agent.outputSchema must not be empty", validator);
        assertInvalid(agent(validAgent().outputSchema(Map.of("type", "array"))),
                ".agent.outputSchema must describe a JSON object", validator);

        assertInvalid(agent(validAgent().toolApproval("not_listed", new ApprovalConfig("Approve?", 60))),
                "which is not in agent.tools", validator);
        assertInvalid(agent(validAgent().toolApproval("get_order", new ApprovalConfig("Approve?", 0))),
                ".agent.toolApprovals[get_order].timeoutSeconds must be between 1 and 2592000", validator);
        assertInvalid(agent(validAgent().toolApproval("get_order",
                        new ApprovalConfig("Approve?", 60, List.of("bad role!"), 1, true))),
                ".agent.toolApprovals[get_order].approverRoles contains an invalid role name", validator);
        assertInvalid(agent(validAgent().toolApproval("get_order",
                        new ApprovalConfig("Approve?", 60, List.of("REVIEWER"), 0, true))),
                ".agent.toolApprovals[get_order].requiredApprovals must be between 1 and 10", validator);
        assertInvalid(agent(validAgent().toolApproval("get_order",
                        new ApprovalConfig("Approve {{ input.x ", 60, null, null, null))),
                "Unclosed", validator);
    }

    @Test
    void legacyToolAndApprovalStepMessagesAreUnchanged() {
        Workflow workflow = Workflow.named("legacy-flow")
                .step("call", s -> s.tool("get_order"))
                .step("gate", s -> s.approval("Ship?").approvers("REVIEWER"))
                .build();
        assertThatCode(() -> new WorkflowValidator(new Expressions(json), registry("get_order"))
                .validate(workflow.definition())).doesNotThrowAnyException();
        assertThatThrownBy(() -> new StepBuilder("empty").build())
                .hasMessageContaining("needs one of llm(...), http(...), approval(...), or tool(...)");
    }

    private WorkflowDefinition agent(AgentConfig.Builder builder) {
        return new WorkflowDefinition("agent-flow", "", List.of(
                new StepDefinition("resolve", null, StepType.AGENT, null, null, null, null, null, null, builder.build())));
    }

    private static void assertInvalid(WorkflowDefinition definition, String expectedFragment, WorkflowValidator validator) {
        assertThatThrownBy(() -> validator.validate(definition))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining(expectedFragment)
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo("INVALID_WORKFLOW");
    }
}
