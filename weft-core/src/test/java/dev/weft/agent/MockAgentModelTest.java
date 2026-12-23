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

    private static List<ToolDefinition> incidentTools() {
        return List.of(
                tool("get_incident", "incidentId"),
                tool("query_logs", "incidentId"),
                tool("get_recent_deploys", "service"),
                tool("search_runbooks", "service"),
                tool("rollback_deployment", "incidentId", "service", "targetVersion", "reason"),
                tool("check_service_health", "service"));
    }

    private static ToolDefinition tool(String name, String... properties) {
        Map<String, Object> props = new LinkedHashMap<>();
        for (String prop : properties) {
            props.put(prop, Map.of("type", "string"));
        }
        return new ToolDefinition(name, name, Map.of("type", "object", "properties", props), true,
                (context, arguments) -> Map.of());
    }

    private AgentModelRequest incidentRequest(List<AgentMessage> messages) {
        return new AgentModelRequest("gpt-4o-mini", messages, incidentTools(), 0.0, 700);
    }

    private void addToolResult(List<AgentMessage> messages, AgentModelResponse response, String content) {
        ToolCall call = response.message().toolCalls().get(0);
        messages.add(response.message());
        messages.add(AgentMessage.tool(call.id(), call.name(), content));
    }

    @Test
    void followsIncidentCommanderPolicyThroughApprovedRollbackAndHealthCheck() {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system("You are an expert SRE incident commander. Finish with strict JSON."));
        messages.add(AgentMessage.user("Incident INC-2041 reported by on-call-bot.\n"
                + "Title: Checkout 5xx spike after release 4.8.2\nSymptom: p99 latency 2.4s and 18% 500s"));

        AgentModelResponse r1 = model.complete(incidentRequest(messages));
        ToolCall c1 = r1.message().toolCalls().get(0);
        assertThat(c1.name()).isEqualTo("get_incident");
        assertThat(c1.arguments()).containsEntry("incidentId", "INC-2041");
        addToolResult(messages, r1, json.write(Map.of("incidentId", "INC-2041", "service", "checkout-api",
                "severity", "high", "title", "Checkout 5xx spike", "symptom", "p99 latency 2.4s")));

        AgentModelResponse r2 = model.complete(incidentRequest(messages));
        ToolCall c2 = r2.message().toolCalls().get(0);
        assertThat(c2.name()).isEqualTo("query_logs");
        assertThat(c2.arguments()).containsEntry("incidentId", "INC-2041");
        addToolResult(messages, r2, json.write(Map.of("incidentId", "INC-2041",
                "errorSignature", "NullPointerException in PaymentIntentProcessor.applyRetryPolicy")));

        AgentModelResponse r3 = model.complete(incidentRequest(messages));
        ToolCall c3 = r3.message().toolCalls().get(0);
        assertThat(c3.name()).isEqualTo("get_recent_deploys");
        assertThat(c3.arguments()).containsEntry("service", "checkout-api");
        addToolResult(messages, r3, "{\"service\":\"checkout-api\",\"suspectVersion\":\"4.8.2\",\"deploys\":["
                + "{\"version\":\"4.8.2\",\"change\":\"Refactor retry policy\"},{\"version\":\"4.8.1\"}]}");

        AgentModelResponse r4 = model.complete(incidentRequest(messages));
        ToolCall c4 = r4.message().toolCalls().get(0);
        assertThat(c4.name()).isEqualTo("search_runbooks");
        assertThat(c4.arguments()).containsEntry("service", "checkout-api");
        addToolResult(messages, r4, json.write(Map.of("service", "checkout-api")));

        AgentModelResponse r5 = model.complete(incidentRequest(messages));
        ToolCall c5 = r5.message().toolCalls().get(0);
        assertThat(c5.name()).isEqualTo("rollback_deployment");
        assertThat(c5.arguments()).containsEntry("incidentId", "INC-2041")
                .containsEntry("service", "checkout-api")
                .containsEntry("targetVersion", "4.8.1");
        assertThat(String.valueOf(c5.arguments().get("reason"))).contains("NullPointerException");
        addToolResult(messages, r5, json.write(Map.of("remediationId", "REM-AB12CD34", "status", "completed",
                "targetVersion", "4.8.1", "replayed", false)));

        AgentModelResponse r6 = model.complete(incidentRequest(messages));
        ToolCall c6 = r6.message().toolCalls().get(0);
        assertThat(c6.name()).isEqualTo("check_service_health");
        assertThat(c6.arguments()).containsEntry("service", "checkout-api");
        addToolResult(messages, r6, json.write(Map.of("service", "checkout-api", "status", "healthy",
                "p99LatencyMs", 180)));

        AgentModelResponse answer = model.complete(incidentRequest(messages));
        assertThat(answer.message().hasToolCalls()).isFalse();
        Map<String, Object> parsed = json.readMap(answer.message().content());
        assertThat(parsed).containsEntry("incidentId", "INC-2041")
                .containsEntry("service", "checkout-api")
                .containsEntry("severity", "high");
        assertThat(String.valueOf(parsed.get("rootCause"))).contains("PaymentIntentProcessor.applyRetryPolicy");
        @SuppressWarnings("unchecked")
        Map<String, Object> mitigation = (Map<String, Object>) parsed.get("mitigation");
        assertThat(mitigation).containsEntry("action", "rollback_deployment")
                .containsEntry("targetVersion", "4.8.1")
                .containsEntry("status", "completed")
                .containsEntry("remediationId", "REM-AB12CD34");
        assertThat(String.valueOf(parsed.get("summary"))).contains("Rolled checkout-api back to 4.8.1")
                .contains("service health is healthy");
    }

    @Test
    void deniedOrFailedIncidentRollbackProducesBlockedPostmortem() {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system("incident commander"));
        messages.add(AgentMessage.user("Incident INC-2042 reported by kube-events."));
        for (String[] step : new String[][]{
                {"get_incident", json.write(Map.of("incidentId", "INC-2042", "service", "catalog-api", "severity", "medium"))},
                {"query_logs", json.write(Map.of("incidentId", "INC-2042", "errorSignature", "java.lang.OutOfMemoryError: Java heap space"))},
                {"get_recent_deploys", "{\"service\":\"catalog-api\",\"suspectVersion\":\"7.1.0\",\"deploys\":[{\"version\":\"7.1.0\"},{\"version\":\"7.0.9\"}]}"},
                {"search_runbooks", json.write(Map.of("service", "catalog-api"))},
        }) {
            AgentModelResponse response = model.complete(incidentRequest(messages));
            ToolCall call = response.message().toolCalls().get(0);
            assertThat(call.name()).isEqualTo(step[0]);
            addToolResult(messages, response, step[1]);
        }
        AgentModelResponse rollback = model.complete(incidentRequest(messages));
        ToolCall rollbackCall = rollback.message().toolCalls().get(0);
        assertThat(rollbackCall.name()).isEqualTo("rollback_deployment");
        assertThat(rollbackCall.arguments()).containsEntry("targetVersion", "7.0.9");
        addToolResult(messages, rollback, json.write(Map.of("ok", false,
                "error", "Tool call 'rollback_deployment' denied by reviewer: Change freeze during peak sale")));

        AgentModelResponse blocked = model.complete(incidentRequest(messages));
        assertThat(blocked.message().hasToolCalls()).isFalse();
        Map<String, Object> parsed = json.readMap(blocked.message().content());
        assertThat(parsed).containsEntry("incidentId", "INC-2042").containsEntry("service", "catalog-api");
        assertThat(String.valueOf(parsed.get("rootCause"))).contains("OutOfMemoryError");
        @SuppressWarnings("unchecked")
        Map<String, Object> mitigation = (Map<String, Object>) parsed.get("mitigation");
        assertThat(mitigation).containsEntry("action", "rollback_deployment")
                .containsEntry("targetVersion", "7.0.9")
                .containsEntry("status", "blocked")
                .containsEntry("remediationId", "");
        assertThat(String.valueOf(parsed.get("summary")))
                .contains("denied by reviewer").contains("No changes were made");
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
