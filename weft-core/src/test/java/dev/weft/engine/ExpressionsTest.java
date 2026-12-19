package dev.weft.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.common.JsonCodec;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ExpressionsTest {

    private final Expressions expressions = new Expressions(new JsonCodec(new ObjectMapper()));

    private Map<String, Object> context(int amount, String risk) {
        Map<String, Object> triageOutput = new LinkedHashMap<>();
        triageOutput.put("decision", "approve");
        triageOutput.put("risk", risk);
        triageOutput.put("reason", "Standard refund request within policy");
        Map<String, Object> steps = new LinkedHashMap<>();
        steps.put("triage", Map.of("output", triageOutput));

        Map<String, Object> input = new LinkedHashMap<>();
        input.put("amount", amount);
        input.put("orderId", "ORD-1042");
        input.put("message", "refund");
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("input", input);
        root.put("steps", steps);
        root.put("baseUrl", "http://localhost:8088");
        root.put("run", Map.of("id", "run-123"));
        return root;
    }

    @Test
    void approvalConditionMatchesAmountOrRisk() {
        String when = "input.amount > 250 or steps.triage.output.risk == 'high'";
        assertThat(expressions.condition(when, context(199, "low"))).isFalse();
        assertThat(expressions.condition(when, context(199, "high"))).isTrue();
        assertThat(expressions.condition(when, context(1499, "low"))).isTrue();
        assertThat(expressions.condition(when, context(250, "low"))).isFalse();
    }

    @Test
    void rendersScalarAndNestedPlaceholders() {
        String template = "{{ baseUrl }}/api/demo/crm/orders/{{ input.orderId }}?fault={{ input.fault }}";
        Map<String, Object> root = context(199, "low");
        ((Map<String, Object>) root.get("input")).put("fault", "transient");
        assertThat(expressions.render(template, root))
                .isEqualTo("http://localhost:8088/api/demo/crm/orders/ORD-1042?fault=transient");
    }

    @Test
    void rendersStructuredOutputAsJson() {
        Map<String, Object> root = context(199, "low");
        Map<String, Object> steps = new LinkedHashMap<>((Map<String, Object>) root.get("steps"));
        steps.put("issue_refund", Map.of("output", Map.of("refundId", "RF-ABC", "status", "issued")));
        root.put("steps", steps);

        String rendered = expressions.render("refund {{ steps.issue_refund.output }}", root);
        assertThat(rendered).contains("\"refundId\":\"RF-ABC\"").contains("\"status\":\"issued\"");
    }

    @Test
    void missingPropertyFailsLoudly() {
        assertThatThrownBy(() -> expressions.condition("input.amount > 250", Map.of("input", Map.of())))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void rejectsNonBooleanCondition() {
        assertThatThrownBy(() -> expressions.condition("input.orderId", context(10, "low")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("boolean");
    }

    @Test
    void simpleEvaluationContextBlocksTypeReferencesAndMethodInvocation() {
        // SimpleEvaluationContext has no type locator, no bean resolver, and no method
        // resolvers, so a hostile workflow cannot reach Runtime or arbitrary methods.
        assertThatThrownBy(() -> expressions.evaluate("T(java.lang.Runtime).getRuntime()", Map.of()))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> expressions.evaluate("input.orderId.toUpperCase()", context(10, "low")))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void validatesTemplatesAndExpressionsAtRegistrationTime() {
        assertThat(expressions.placeholders("a {{ input.x }} b {{ input.y + 1 }}"))
                .containsExactly("input.x", "input.y + 1");
        expressions.validateTemplate("{{ input.amount > 10 }}", "test");
        assertThatThrownBy(() -> expressions.validateTemplate("{{ input.amount > }}", "test"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid expression in test");
        assertThatThrownBy(() -> expressions.validateExpression("input.amount >", "test"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
