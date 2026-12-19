package dev.weft.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.common.JsonCodec;
import dev.weft.engine.StepResult;
import dev.weft.workflow.RetryPolicy;
import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.StepType;
import dev.weft.workflow.ToolConfig;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ToolExecutorTest {

    private static final UUID RUN_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");

    private final JsonCodec json = new JsonCodec(new ObjectMapper().findAndRegisterModules());

    record Input(String orderId, BigDecimal amount, String message, String fault) {
    }

    record Triage(String intent, String decision, String risk, String reason) {
    }

    record Refund(String refundId, BigDecimal amount, String status) {
    }

    private StepContext context(int attempt) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("orderId", "ORD-1042");
        input.put("amount", 1499);
        input.put("message", "Headphones crackle");
        input.put("fault", "none");
        Map<String, Object> triage = new LinkedHashMap<>();
        triage.put("intent", "refund");
        triage.put("decision", "approve");
        triage.put("risk", "low");
        triage.put("reason", "Standard refund request within policy");
        return new StepContext(json, RUN_ID, "refund-triage", 1, "issue_refund", attempt,
                input, Map.of("triage", triage), "http://localhost:8088");
    }

    private StepDefinition toolStep(String key, String toolName, int maxAttempts) {
        return new StepDefinition(key, null, StepType.TOOL, null, new RetryPolicy(maxAttempts, 100L, 2.0, 1000L),
                null, null, null, new ToolConfig(toolName));
    }

    @Test
    void exposesRunMetadataAndStableIdempotencyKey() {
        StepContext context = context(3);
        assertThat(context.runId()).isEqualTo(RUN_ID);
        assertThat(context.workflowName()).isEqualTo("refund-triage");
        assertThat(context.workflowVersion()).isEqualTo(1);
        assertThat(context.stepKey()).isEqualTo("issue_refund");
        assertThat(context.attempt()).isEqualTo(3);
        assertThat(context.baseUrl()).isEqualTo("http://localhost:8088");
        assertThat(context.idempotencyKey()).isEqualTo(RUN_ID + ":issue_refund");
        // The key is identical across retries of the same step.
        assertThat(context(1).idempotencyKey()).isEqualTo(context(3).idempotencyKey());
    }

    @Test
    void convertsWholeInputAndSingleFieldsIntoJavaRecords() {
        StepContext context = context(1);
        Input input = context.input(Input.class);
        assertThat(input.orderId()).isEqualTo("ORD-1042");
        assertThat(input.amount()).isEqualByComparingTo("1499");
        assertThat(input.message()).isEqualTo("Headphones crackle");
        assertThat(context.input("orderId", String.class)).isEqualTo("ORD-1042");
        assertThat(context.input("missing", String.class)).isNull();
    }

    @Test
    void readsCommittedOutputsAsTypedRecordsAndRejectsUnknownOnes() {
        StepContext context = context(1);
        Triage triage = context.output("triage", Triage.class);
        assertThat(triage.decision()).isEqualTo("approve");
        assertThat(triage.risk()).isEqualTo("low");
        assertThat(context.hasOutput("triage")).isTrue();
        assertThat(context.hasOutput("issue_refund")).isFalse();
        assertThat(context.outputs()).containsOnlyKeys("triage");

        assertThatThrownBy(() -> context.output("issue_refund", Refund.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No committed output for step 'issue_refund'");
        assertThatThrownBy(() -> context.input("orderId", Integer.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unable to convert value to Integer");
    }

    @Test
    void executesHandlerAndNormalisesRecordOutputToJsonMaps() {
        ToolRegistry registry = new ToolRegistry();
        registry.register("issue_refund", context -> new Refund("RF-ABC", new BigDecimal("1499.00"), "issued"));
        ToolExecutor executor = new ToolExecutor(registry, json);

        StepResult result = executor.execute(toolStep("issue_refund", "issue_refund", 4), context(2));

        assertThat(result.output()).isInstanceOf(Map.class);
        Map<String, Object> output = json.convertMap(result.output());
        assertThat(output).containsOnlyKeys("refundId", "amount", "status");
        assertThat(output.get("refundId")).isEqualTo("RF-ABC");
        assertThat(output.get("status")).isEqualTo("issued");
        assertThat(((Number) output.get("amount")).doubleValue()).isEqualTo(1499.0);
        assertThat(result.durationMs()).isGreaterThanOrEqualTo(0L);
    }

    @Test
    void normalisesNullAndScalarOutputs() {
        JsonCodec codec = json;
        assertThat(codec.normalize(null)).isEqualTo(Map.of());
        assertThat(codec.normalize("plain text")).isEqualTo("plain text");
        assertThat(codec.normalize(42)).isEqualTo(42);
        assertThat(codec.normalize(true)).isEqualTo(true);
        assertThat(codec.normalize(java.util.List.of(Map.of("a", 1)))).isEqualTo(java.util.List.of(Map.of("a", 1)));

        ToolRegistry registry = new ToolRegistry();
        registry.register("void_tool", context -> null);
        StepResult result = new ToolExecutor(registry, codec).execute(toolStep("x", "void_tool", 1), context(1));
        assertThat(result.output()).isEqualTo(Map.of());
    }

    @Test
    void preservesRetryabilityFromToolException() {
        ToolRegistry registry = new ToolRegistry();
        registry.register("flaky", context -> {
            throw new ToolException("HTTP 503 from CRM", true);
        });
        registry.register("fatal", context -> {
            throw new ToolException("HTTP 422 invalid amount", false);
        });
        ToolExecutor executor = new ToolExecutor(registry, json);

        assertThatThrownBy(() -> executor.execute(toolStep("x", "flaky", 3), context(1)))
                .isInstanceOf(ToolException.class)
                .hasMessage("HTTP 503 from CRM")
                .satisfies(e -> assertThat(((ToolException) e).retryable()).isTrue());
        assertThatThrownBy(() -> executor.execute(toolStep("x", "fatal", 3), context(1)))
                .isInstanceOf(ToolException.class)
                .satisfies(e -> assertThat(((ToolException) e).retryable()).isFalse());
    }

    @Test
    void unexpectedExceptionsAndUnknownToolsArePermanentFailures() {
        ToolRegistry registry = new ToolRegistry();
        registry.register("buggy", context -> {
            throw new IllegalStateException("NullPointerException-ish bug");
        });
        ToolExecutor executor = new ToolExecutor(registry, json);

        assertThatThrownBy(() -> executor.execute(toolStep("x", "buggy", 3), context(1)))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Tool 'buggy' failed")
                .hasMessageContaining("NullPointerException-ish bug")
                .satisfies(e -> assertThat(((ToolException) e).retryable()).isFalse());

        assertThatThrownBy(() -> executor.execute(toolStep("x", "ghost", 3), context(1)))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("No tool handler registered for 'ghost'")
                .satisfies(e -> assertThat(((ToolException) e).retryable()).isFalse());
    }

    @Test
    void registryRejectsDuplicatesBlankNamesAndReportsRegisteredTools() {
        ToolRegistry registry = new ToolRegistry();
        registry.register("zeta", context -> null);
        registry.register("alpha", context -> null);
        assertThat(registry.names()).containsExactly("alpha", "zeta");
        assertThat(registry.size()).isEqualTo(2);
        assertThat(registry.contains("alpha")).isTrue();
        assertThat(registry.contains("missing")).isFalse();
        assertThatThrownBy(() -> registry.register("alpha", context -> null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already registered");
        assertThatThrownBy(() -> registry.register("  ", context -> null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
