package dev.weft.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.common.JsonCodec;
import dev.weft.config.WeftProperties;
import dev.weft.executor.LlmPricing;
import dev.weft.tool.ToolDefinition;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MockAgentModelTest {

    private final JsonCodec json = new JsonCodec(new ObjectMapper().findAndRegisterModules());
    private final MockAgentModel model = new MockAgentModel(json, new LlmPricing(new WeftProperties(null, null, null, null)));

    private static ToolDefinition lookupTool() {
        return new ToolDefinition("get_order", "Lookup", Map.of("type", "object", "properties", Map.of(
                "orderId", Map.of("type", "string"),
                "fault", Map.of("type", "string"))), true, (context, arguments) -> Map.of());
    }

    private static ToolDefinition refundTool() {
        return new ToolDefinition("issue_refund_for_order", "Refund", Map.of("type", "object", "properties", Map.of(
                "orderId", Map.of("type", "string"),
                "amount", Map.of("type", "number"),
                "reason", Map.of("type", "string"))), true, (context, arguments) -> Map.of());
    }

    private List<AgentMessage> initialMessages() {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system("You are a refund agent. Return strict JSON with refundId, status and summary."));
        messages.add(AgentMessage.user("Customer: Aarav Sharma\nOrder: ORD-1042\nRefund amount (INR): 1499\nMessage: Headphones crackle"));
        return messages;
    }

    private AgentModelRequest request(List<AgentMessage> messages) {
        return new AgentModelRequest("gpt-4o-mini", messages, List.of(lookupTool(), refundTool()), 0.0, 400);
    }

    @Test
    void followsLookupRefundThenStructuredAnswerPolicy() {
        List<AgentMessage> messages = initialMessages();

        AgentModelResponse lookup = model.complete(request(messages));
        assertThat(lookup.message().toolCalls()).hasSize(1);
        ToolCall lookupCall = lookup.message().toolCalls().get(0);
        assertThat(lookupCall.name()).isEqualTo("get_order");
        assertThat(lookupCall.arguments()).containsEntry("orderId", "ORD-1042").containsEntry("fault", "none");
        messages.add(lookup.message());
        messages.add(AgentMessage.tool(lookupCall.id(), "get_order", json.write(Map.of(
                "orderId", "ORD-1042", "eligibleForRefund", true))));

        AgentModelResponse refund = model.complete(request(messages));
        ToolCall refundCall = refund.message().toolCalls().get(0);
        assertThat(refundCall.name()).isEqualTo("issue_refund_for_order");
        assertThat(refundCall.arguments().get("orderId")).isEqualTo("ORD-1042");
        assertThat(((Number) refundCall.arguments().get("amount")).doubleValue()).isEqualTo(1499.0);
        assertThat(refundCall.arguments().get("reason")).isEqualTo("Headphones crackle");
        messages.add(refund.message());
        messages.add(AgentMessage.tool(refundCall.id(), "issue_refund_for_order", json.write(Map.of(
                "refundId", "RF-ABCD", "status", "issued"))));

        AgentModelResponse answer = model.complete(request(messages));
        assertThat(answer.message().hasToolCalls()).isFalse();
        Map<String, Object> parsed = json.readMap(answer.message().content());
        assertThat(parsed).containsEntry("refundId", "RF-ABCD").containsEntry("status", "issued");
        assertThat(String.valueOf(parsed.get("summary"))).contains("ORD-1042");
        assertThat(answer.promptTokens()).isPositive();
        assertThat(answer.costMicros()).isGreaterThanOrEqualTo(0L);
    }

    @Test
    void stopsWithoutRefundWhenLookupReportsIneligibleOrDenied() {
        List<AgentMessage> messages = initialMessages();
        AgentModelResponse lookup = model.complete(request(messages));
        ToolCall lookupCall = lookup.message().toolCalls().get(0);
        messages.add(lookup.message());
        messages.add(AgentMessage.tool(lookupCall.id(), "get_order", json.write(Map.of(
                "orderId", "ORD-1042", "eligibleForRefund", false))));
        AgentModelResponse ineligible = model.complete(request(messages));
        assertThat(ineligible.message().hasToolCalls()).isFalse();
        assertThat(json.readMap(ineligible.message().content()))
                .containsEntry("refundId", "").containsEntry("status", "not_eligible");

        // A denied refund tool result is fed back as data, and the model answers without retrying it.
        messages = initialMessages();
        lookup = model.complete(request(messages));
        lookupCall = lookup.message().toolCalls().get(0);
        messages.add(lookup.message());
        messages.add(AgentMessage.tool(lookupCall.id(), "get_order", json.write(Map.of(
                "orderId", "ORD-1042", "eligibleForRefund", true))));
        AgentModelResponse refund = model.complete(request(messages));
        ToolCall refundCall = refund.message().toolCalls().get(0);
        messages.add(refund.message());
        messages.add(AgentMessage.tool(refundCall.id(), "issue_refund_for_order",
                json.write(Map.of("ok", false, "error", "Tool call denied by reviewer"))));
        AgentModelResponse blocked = model.complete(request(messages));
        assertThat(blocked.message().hasToolCalls()).isFalse();
        Map<String, Object> parsed = json.readMap(blocked.message().content());
        assertThat(parsed).containsEntry("refundId", "").containsEntry("status", "blocked");
        assertThat(String.valueOf(parsed.get("summary"))).contains("denied by reviewer");
    }
}
