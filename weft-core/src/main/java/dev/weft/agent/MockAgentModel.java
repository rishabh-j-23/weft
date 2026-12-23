package dev.weft.agent;

import dev.weft.common.JsonCodec;
import dev.weft.executor.LlmPricing;
import dev.weft.tool.ToolDefinition;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic offline tool-calling model for the demo, local development and tests.
 * It follows a small lookup -> refund -> final-answer policy over the exposed tools
 * and never invents a tool that is not in the request. Real deployments select the
 * OpenAI-compatible adapter or supply their own {@link ToolCallingModel} bean.
 */
public class MockAgentModel implements ToolCallingModel {

    private static final Pattern ORDER_ID = Pattern.compile("ORD-[A-Za-z0-9-]+");
    private static final Pattern REFUND_ID = Pattern.compile("\"refundId\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern STATUS = Pattern.compile("\"status\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern INCIDENT_ID = Pattern.compile("INC-[0-9]{4}");
    private static final Pattern SERVICE = Pattern.compile("\"service\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern SEVERITY = Pattern.compile("\"severity\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern SUSPECT_VERSION = Pattern.compile("\"suspectVersion\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern ERROR_SIGNATURE = Pattern.compile("\"errorSignature\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern REMEDIATION_ID = Pattern.compile("\"remediationId\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern VERSION = Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"");

    private final JsonCodec json;
    private final LlmPricing pricing;

    public MockAgentModel(JsonCodec json, LlmPricing pricing) {
        this.json = json;
        this.pricing = pricing;
    }

    @Override
    public AgentModelResponse complete(AgentModelRequest request) {
        if (request.tools().stream().anyMatch(tool -> "get_incident".equals(tool.name()))) {
            return completeIncident(request);
        }
        String allText = joinText(request.messages());
        String userText = lastUserText(request.messages());
        String orderId = firstMatch(ORDER_ID, allText, firstMatch(ORDER_ID, userText, "ORD-0000"));
        BigDecimal amount = extractAmount(allText);
        String reason = extractReason(userText);

        List<String> available = request.tools().stream().map(ToolDefinition::name).toList();
        String lookupName = pick(available, "lookup_order", "get_order", "lookupOrder");
        String refundName = pick(available, "issue_refund_for_order", "issue_refund", "refund_order", "refundOrder");
        if (lookupName == null) {
            lookupName = available.stream().filter(n -> n.toLowerCase(Locale.ROOT).contains("lookup")
                    || n.toLowerCase(Locale.ROOT).contains("get")).findFirst().orElse(null);
        }
        if (refundName == null) {
            refundName = available.stream().filter(n -> n.toLowerCase(Locale.ROOT).contains("refund"))
                    .findFirst().orElse(null);
        }

        AgentMessage lookupResult = lastToolResult(request.messages(), lookupName);
        AgentMessage refundResult = lastToolResult(request.messages(), refundName);
        int nextId = countToolCalls(request.messages()) + 1;

        if (lookupName != null && lookupResult == null) {
            Map<String, Object> args = argumentsFor(request, lookupName, orderId, amount, reason, true);
            AgentMessage message = AgentMessage.assistantToolCalls("",
                    List.of(new ToolCall("call-" + nextId, lookupName, args)));
            return response(request, message);
        }
        if (lookupResult != null && isFailure(lookupResult.content())) {
            return finalResponse(request, "", "not_issued", "I could not look up order " + orderId + " because the order service failed. "
                    + "No changes were made.");
        }
        if (lookupResult != null && lookupIsIneligible(lookupResult.content())) {
            return finalResponse(request, "", "not_eligible", "Order " + orderId + " is not eligible for a refund under the current policy. "
                    + "No refund was issued.");
        }
        if (refundName != null && refundResult == null) {
            Map<String, Object> args = argumentsFor(request, refundName, orderId, amount, reason, false);
            AgentMessage message = AgentMessage.assistantToolCalls("",
                    List.of(new ToolCall("call-" + nextId, refundName, args)));
            return response(request, message);
        }
        if (refundResult != null) {
            if (isFailure(refundResult.content())) {
                return finalResponse(request, "", "blocked", "I could not issue a refund for order " + orderId + " because the refund "
                        + "tool was not allowed to run: " + failureMessage(refundResult.content()) + " No refund was issued.");
            }
            String refundId = firstMatch(REFUND_ID, refundResult.content(), "");
            String status = firstMatch(STATUS, refundResult.content(), "issued");
            return finalResponse(request, refundId, status, "Refund for order " + orderId + " was processed"
                    + (refundId.isBlank() ? "" : " under reference " + refundId)
                    + " with status " + status + ". The customer will see the amount within 5-7 business days.");
        }
        if (lookupResult != null) {
            return finalResponse(request, "", "not_issued", "Order " + orderId + " was found and is eligible for a refund.");
        }
        if (available.isEmpty()) {
            return finalResponse(request, "", "not_issued", "I reviewed the request and do not have tools available to take further action.");
        }
        return finalResponse(request, "", "not_issued", "I reviewed the request for order " + orderId + " and could not find an applicable tool.");
    }

    private Map<String, Object> argumentsFor(AgentModelRequest request, String toolName, String orderId,
                                             BigDecimal amount, String reason, boolean lookup) {
        Optional<ToolDefinition> definition = request.tools().stream()
                .filter(tool -> tool.name().equals(toolName)).findFirst();
        if (definition.isEmpty() || !definition.get().typedArguments()) {
            return Map.of();
        }
        Map<String, Object> properties = definition.get().inputSchema().get("properties") instanceof Map<?, ?> map
                ? castMap(map) : Map.of();
        Map<String, Object> args = new LinkedHashMap<>();
        if (properties.containsKey("orderId")) {
            args.put("orderId", orderId);
        }
        if (!lookup) {
            if (properties.containsKey("amount")) {
                args.put("amount", amount);
            }
            if (properties.containsKey("reason")) {
                args.put("reason", reason);
            }
        }
        if (lookup && properties.containsKey("fault")) {
            args.put("fault", "none");
        }
        return args;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> map) {
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private AgentModelResponse finalResponse(AgentModelRequest request, String refundId, String status, String summary) {
        String system = joinSystem(request.messages());
        boolean wantsJson = system.contains("refundId")
                || system.toLowerCase(Locale.ROOT).contains("strict json");
        String content;
        if (wantsJson) {
            Map<String, Object> structured = new LinkedHashMap<>();
            structured.put("refundId", refundId == null ? "" : refundId);
            structured.put("status", status == null ? "not_issued" : status);
            structured.put("summary", summary);
            content = json.write(structured);
        } else {
            content = summary;
        }
        return response(request, AgentMessage.assistant(content));
    }

    private static String joinSystem(List<AgentMessage> messages) {
        StringBuilder text = new StringBuilder();
        for (AgentMessage message : messages) {
            if ("system".equals(message.role())) {
                text.append(message.content()).append('\n');
            }
        }
        return text.toString();
    }

    private AgentModelResponse response(AgentModelRequest request, AgentMessage message) {
        int promptTokens = 0;
        for (AgentMessage m : request.messages()) {
            promptTokens += LlmPricing.estimateTokens(m.role() + ":" + m.content() + ":"
                    + json.write(m.toolCalls()));
        }
        for (ToolDefinition tool : request.tools()) {
            promptTokens += LlmPricing.estimateTokens(tool.name() + tool.description() + json.write(tool.inputSchema()));
        }
        String replyText = message.hasToolCalls() ? json.write(message.toolCalls()) : message.content();
        int completionTokens = LlmPricing.estimateTokens(replyText);
        String model = "mock/" + (request.model() == null || request.model().isBlank() ? "default" : request.model());
        return new AgentModelResponse(message, model, promptTokens, completionTokens,
                pricing.costMicros(promptTokens, completionTokens));
    }

    /**
     * Deterministic incident-commander policy: identify the incident, inspect logs, deploys and
     * runbooks, roll back the suspect deployment (the workflow approval-gates that call), verify
     * service health, then return a structured postmortem. Any tool failure or human denial ends
     * with a schema-valid "blocked" mitigation instead of inventing a successful remediation.
     */
    private AgentModelResponse completeIncident(AgentModelRequest request) {
        List<AgentMessage> messages = request.messages();
        List<String> available = request.tools().stream().map(ToolDefinition::name).toList();
        String incidentId = firstMatch(INCIDENT_ID, joinText(messages), "INC-0000");
        String nextCallId = "call-" + (countToolCalls(messages) + 1);

        AgentMessage incidentResult = lastToolResult(messages, "get_incident");
        if (available.contains("get_incident") && incidentResult == null) {
            return toolCall(request, nextCallId, "get_incident", mapOf("incidentId", incidentId));
        }
        if (incidentResult != null && isFailure(incidentResult.content())) {
            return incidentFinal(request, incidentId, "unknown", "medium", "incident lookup failed",
                    "none", "", "blocked", "", "Could not load incident " + incidentId + ": "
                            + failureMessage(incidentResult.content()) + " No changes were made.");
        }
        String service = firstMatch(SERVICE, incidentResult == null ? "" : incidentResult.content(), "unknown-service");
        String severity = firstMatch(SEVERITY, incidentResult == null ? "" : incidentResult.content(), "medium");

        AgentMessage logsResult = lastToolResult(messages, "query_logs");
        if (available.contains("query_logs") && logsResult == null) {
            return toolCall(request, nextCallId, "query_logs", mapOf("incidentId", incidentId));
        }
        if (logsResult != null && isFailure(logsResult.content())) {
            return incidentFinal(request, incidentId, service, severity, "log inspection failed",
                    "none", "", "blocked", "", "Could not inspect logs for " + incidentId + ": "
                            + failureMessage(logsResult.content()) + " No changes were made.");
        }
        String rootCause = firstMatch(ERROR_SIGNATURE, logsResult == null ? "" : logsResult.content(), "unknown error");

        AgentMessage deploysResult = lastToolResult(messages, "get_recent_deploys");
        if (available.contains("get_recent_deploys") && deploysResult == null) {
            return toolCall(request, nextCallId, "get_recent_deploys", mapOf("service", service));
        }
        if (deploysResult != null && isFailure(deploysResult.content())) {
            return incidentFinal(request, incidentId, service, severity, rootCause,
                    "none", "", "blocked", "", "Could not inspect recent deploys for " + service + ": "
                            + failureMessage(deploysResult.content()) + " No changes were made.");
        }
        String suspectVersion = firstMatch(SUSPECT_VERSION, deploysResult == null ? "" : deploysResult.content(), "");
        String targetVersion = previousVersion(deploysResult == null ? "" : deploysResult.content(), suspectVersion);

        AgentMessage runbooksResult = lastToolResult(messages, "search_runbooks");
        if (available.contains("search_runbooks") && runbooksResult == null) {
            return toolCall(request, nextCallId, "search_runbooks", mapOf("service", service));
        }

        if (!available.contains("rollback_deployment") || targetVersion.isBlank()) {
            return incidentFinal(request, incidentId, service, severity, rootCause,
                    "none", "", "blocked", "", "Diagnosed " + rootCause + " on " + service
                            + " (suspect deploy " + suspectVersion + "), but no rollback tool or previous version was available. No changes were made.");
        }

        AgentMessage rollbackResult = lastToolResult(messages, "rollback_deployment");
        if (rollbackResult == null) {
            String reason = truncate("Rollback " + service + " from " + suspectVersion + " to " + targetVersion
                    + " after " + rootCause, 180);
            return toolCall(request, nextCallId, "rollback_deployment", mapOf(
                    "incidentId", incidentId, "service", service, "targetVersion", targetVersion, "reason", reason));
        }
        if (isFailure(rollbackResult.content())) {
            String failure = failureMessage(rollbackResult.content());
            return incidentFinal(request, incidentId, service, severity, rootCause,
                    "rollback_deployment", targetVersion, "blocked", "",
                    "Rollback of " + service + " to " + targetVersion + " was not executed: " + failure
                            + " No changes were made; the incident remains under investigation.");
        }
        String remediationId = firstMatch(REMEDIATION_ID, rollbackResult.content(), "");

        AgentMessage healthResult = lastToolResult(messages, "check_service_health");
        if (available.contains("check_service_health") && healthResult == null) {
            return toolCall(request, nextCallId, "check_service_health", mapOf("service", service));
        }
        String health = healthResult == null || isFailure(healthResult.content())
                ? "not verified" : firstMatch(STATUS, healthResult.content(), "unknown");
        return incidentFinal(request, incidentId, service, severity, rootCause,
                "rollback_deployment", targetVersion, "completed", remediationId,
                "Correlated " + rootCause + " with deploy " + suspectVersion + ". Rolled " + service
                        + " back to " + targetVersion + (remediationId.isBlank() ? "" : " (" + remediationId + ")")
                        + "; service health is " + health + ".");
    }

    private AgentModelResponse toolCall(AgentModelRequest request, String id, String toolName, Map<String, Object> args) {
        return response(request, AgentMessage.assistantToolCalls("", List.of(new ToolCall(id, toolName, args))));
    }

    private AgentModelResponse incidentFinal(AgentModelRequest request, String incidentId, String service, String severity,
                                             String rootCause, String action, String targetVersion, String status,
                                             String remediationId, String summary) {
        Map<String, Object> mitigation = new LinkedHashMap<>();
        mitigation.put("action", action);
        mitigation.put("targetVersion", targetVersion);
        mitigation.put("status", status);
        mitigation.put("remediationId", remediationId);
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("incidentId", incidentId);
        output.put("service", service);
        output.put("severity", severity);
        output.put("rootCause", rootCause);
        output.put("mitigation", mitigation);
        output.put("summary", summary);
        return response(request, AgentMessage.assistant(json.write(output)));
    }

    private static String previousVersion(String deploysJson, String suspectVersion) {
        Matcher matcher = VERSION.matcher(deploysJson == null ? "" : deploysJson);
        while (matcher.find()) {
            String version = matcher.group(1);
            if (!version.equals(suspectVersion)) {
                return version;
            }
        }
        return "";
    }

    private static Map<String, Object> mapOf(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }

    private String lastUserText(List<AgentMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            AgentMessage message = messages.get(i);
            if ("user".equals(message.role())) {
                return message.content();
            }
        }
        return "";
    }

    private static String joinText(List<AgentMessage> messages) {
        StringBuilder text = new StringBuilder();
        for (AgentMessage message : messages) {
            if (!"tool".equals(message.role())) {
                text.append(message.content()).append('\n');
            }
        }
        return text.toString();
    }

    private static AgentMessage lastToolResult(List<AgentMessage> messages, String toolName) {
        if (toolName == null) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            AgentMessage message = messages.get(i);
            if ("tool".equals(message.role()) && toolName.equals(message.toolName())) {
                return message;
            }
        }
        return null;
    }

    private static int countToolCalls(List<AgentMessage> messages) {
        int count = 0;
        for (AgentMessage message : messages) {
            count += message.toolCalls().size();
        }
        return count;
    }

    private static String pick(List<String> available, String... preferred) {
        for (String name : preferred) {
            if (available.contains(name)) {
                return name;
            }
        }
        return null;
    }

    private boolean isFailure(String content) {
        Optional<Object> parsed = json.tryParseJson(content);
        if (parsed.isPresent() && parsed.get() instanceof Map<?, ?> map) {
            return Boolean.FALSE.equals(map.get("ok")) || map.containsKey("error");
        }
        return false;
    }

    private String failureMessage(String content) {
        Optional<Object> parsed = json.tryParseJson(content);
        if (parsed.isPresent() && parsed.get() instanceof Map<?, ?> map && map.get("error") != null) {
            return String.valueOf(map.get("error")) + ".";
        }
        return "the tool call failed.";
    }

    private boolean lookupIsIneligible(String content) {
        Optional<Object> parsed = json.tryParseJson(content);
        if (parsed.isPresent() && parsed.get() instanceof Map<?, ?> map) {
            Object payload = map.get("result");
            if (payload instanceof Map<?, ?> result && result.get("eligibleForRefund") instanceof Boolean eligible) {
                return !eligible;
            }
            if (map.get("eligibleForRefund") instanceof Boolean eligible) {
                return !eligible;
            }
        }
        return false;
    }

    private static BigDecimal extractAmount(String text) {
        Pattern pattern = Pattern.compile("(?i)(?:amount|inr|refund)[^0-9]{0,20}([0-9]+(?:\\.[0-9]+)?)");
        Matcher matcher = pattern.matcher(text);
        if (matcher.find()) {
            try {
                return new BigDecimal(matcher.group(1));
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return BigDecimal.ZERO;
    }

    private static String extractReason(String text) {
        Matcher matcher = Pattern.compile("(?i)message\\s*:\\s*(.+)").matcher(text);
        if (matcher.find()) {
            String reason = matcher.group(1).replaceAll("\\s+", " ").trim();
            return reason.length() > 200 ? reason.substring(0, 200) : reason;
        }
        return "Customer requested a refund";
    }

    private static String firstMatch(Pattern pattern, String text, String fallback) {
        if (text == null) {
            return fallback;
        }
        Matcher matcher = pattern.matcher(text);
        if (!matcher.find()) {
            return fallback;
        }
        String found = matcher.groupCount() > 0 ? matcher.group(1) : matcher.group();
        return found == null || found.isBlank() ? fallback : found;
    }
}
