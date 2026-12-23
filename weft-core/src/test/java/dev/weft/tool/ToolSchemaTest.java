package dev.weft.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolSchemaTest {

    enum Priority { LOW, HIGH }

    record Lookup(@ToolParam(description = "Order id", pattern = "ORD-[A-Z]+") String orderId,
                  @ToolParam(description = "Optional note", required = false, maxLength = 20) String note) {
    }

    record Refund(@ToolParam(description = "Order id") String orderId,
                  @ToolParam(description = "Amount", minimum = 0.01, maximum = 5000) BigDecimal amount,
                  @ToolParam(description = "Priority", required = false) Priority priority,
                  @ToolParam(description = "Lines", required = false) List<String> lines) {
    }

    @Test
    void generatesObjectSchemaFromRecordsWithRequiredOptionalAndConstraints() {
        Map<String, Object> schema = ToolSchemaGenerator.generate(Lookup.class);
        assertThat(schema.get("type")).isEqualTo("object");
        assertThat(schema.get("additionalProperties")).isEqualTo(false);
        assertThat(schema.get("required")).isEqualTo(List.of("orderId"));
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> orderId = (Map<String, Object>) properties.get("orderId");
        assertThat(orderId).containsEntry("type", "string")
                .containsEntry("description", "Order id")
                .containsEntry("pattern", "ORD-[A-Z]+");
        @SuppressWarnings("unchecked")
        Map<String, Object> note = (Map<String, Object>) properties.get("note");
        assertThat(note).containsEntry("maxLength", 20).doesNotContainKey("minLength");
    }

    @Test
    void generatesEnumsNumbersAndArrays() {
        Map<String, Object> schema = ToolSchemaGenerator.generate(Refund.class);
        assertThat(schema.get("required")).isEqualTo(List.of("orderId", "amount"));
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> amount = (Map<String, Object>) properties.get("amount");
        assertThat(amount).containsEntry("type", "number").containsEntry("minimum", 0.01).containsEntry("maximum", 5000.0);
        @SuppressWarnings("unchecked")
        Map<String, Object> priority = (Map<String, Object>) properties.get("priority");
        assertThat(priority).containsEntry("type", "string").containsEntry("enum", List.of("LOW", "HIGH"));
        @SuppressWarnings("unchecked")
        Map<String, Object> lines = (Map<String, Object>) properties.get("lines");
        assertThat(lines).containsEntry("type", "array");
        @SuppressWarnings("unchecked")
        Map<String, Object> items = (Map<String, Object>) lines.get("items");
        assertThat(items).containsEntry("type", "string");
    }

    @Test
    void validatorAcceptsValidArgumentsAndReportsEveryViolation() {
        Map<String, Object> schema = ToolSchemaGenerator.generate(Refund.class);
        assertThat(JsonSchemaValidator.errors(schema, Map.of(
                "orderId", "ORD-1042", "amount", new BigDecimal("1499.00"), "priority", "HIGH",
                "lines", List.of("a", "b")))).isEmpty();

        List<String> errors = JsonSchemaValidator.errors(schema, Map.of(
                "amount", -1, "priority", "URGENT", "lines", List.of("a", 7), "extra", true));
        assertThat(errors).anyMatch(e -> e.contains("missing required property 'orderId'"));
        assertThat(errors).anyMatch(e -> e.contains("amount must be >= 0.01"));
        assertThat(errors).anyMatch(e -> e.contains("priority must be one of"));
        assertThat(errors).anyMatch(e -> e.contains("lines[1] expected string"));
        assertThat(errors).anyMatch(e -> e.contains("unknown property 'extra'"));
    }

    @Test
    void requireValidThrowsWithLabel() {
        Map<String, Object> schema = ToolSchemaGenerator.generate(Lookup.class);
        assertThatThrownBy(() -> JsonSchemaValidator.requireValid(schema, Map.of("orderId", "BAD"), "arguments"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("arguments does not match JSON Schema")
                .hasMessageContaining("must match pattern");
    }

    @Test
    void registryStoresTypedDefinitionsAndKeepsContextOnlyView() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ToolDefinition("typed", "Typed tool", Map.of("type", "object"), true,
                (context, arguments) -> "got " + arguments.get("orderId")));
        registry.register("legacy", context -> "legacy-" + (context == null ? "none" : context.stepKey()));

        ToolDefinition typed = registry.findDefinition("typed").orElseThrow();
        assertThat(typed.typedArguments()).isTrue();
        assertThat(typed.description()).isEqualTo("Typed tool");
        assertThat(registry.find("typed").orElseThrow().execute(null)).isEqualTo("got null");
        assertThat(registry.find("legacy").orElseThrow().execute(null)).isEqualTo("legacy-none");
        assertThat(registry.findDefinition("legacy").orElseThrow().typedArguments()).isFalse();
        assertThat(registry.definitions()).containsOnlyKeys("legacy", "typed");
    }
}
