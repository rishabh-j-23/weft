package dev.weft.executor;

import dev.weft.common.JsonCodec;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic, offline LLM stand-in used for local development, tests, and the
 * public demo. It heuristically handles the two prompts in the demo workflow and
 * returns a generic JSON object for anything else. Set WEFT_LLM_PROVIDER=openai
 * to call a real OpenAI-compatible endpoint instead.
 */
public class MockLlmProvider implements LlmProvider {

    private static final Pattern REPLY_CUSTOMER = Pattern.compile("Write the reply to (.+?) about order ");
    private static final Pattern REPLY_ORDER = Pattern.compile("about order (ORD-[A-Za-z0-9-]+) \\((.*?)\\)");
    // The prompt embeds the refund tool output as JSON, e.g. {"refundId":"RF-1A2B","status":"issued"}.
    private static final Pattern REFUND_ID = Pattern.compile("\"refundId\"\\s*:\\s*\"([A-Za-z0-9-]+)\"");
    private static final Pattern REFUND_STATUS = Pattern.compile("\"status\"\\s*:\\s*\"([A-Za-z0-9-]+)\"");
    private static final Pattern INCIDENT_ID = Pattern.compile("INC-[0-9]{4}");
    private static final Pattern INCIDENT_ROOT_CAUSE = Pattern.compile("\"rootCause\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern INCIDENT_SUMMARY = Pattern.compile("\"summary\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern INCIDENT_STATUS = Pattern.compile("\"status\"\\s*:\\s*\"([^\"]+)\"");

    private final JsonCodec json;
    private final LlmPricing pricing;

    public MockLlmProvider(JsonCodec json, LlmPricing pricing) {
        this.json = json;
        this.pricing = pricing;
    }

    @Override
    public LlmResponse complete(LlmRequest request) {
        String system = request.system() == null ? "" : request.system();
        String responseText;
        if (system.contains("\"risk\"") || system.toLowerCase(Locale.ROOT).contains("triage classifier")) {
            responseText = triage(request.prompt());
        } else if (system.toLowerCase(Locale.ROOT).contains("customer support")) {
            responseText = reply(request.prompt());
        } else if (system.toLowerCase(Locale.ROOT).contains("incident communications")
                || system.toLowerCase(Locale.ROOT).contains("status update")) {
            responseText = incidentUpdate(request.prompt());
        } else {
            Map<String, Object> generic = new LinkedHashMap<>();
            generic.put("mock", true);
            generic.put("summary", "Deterministic mock response for: " + oneLine(request.prompt(), 90));
            responseText = json.write(generic);
        }

        int promptTokens = LlmPricing.estimateTokens(system + "\n" + request.prompt());
        int completionTokens = LlmPricing.estimateTokens(responseText);
        String model = "mock/" + (request.model() == null || request.model().isBlank() ? "default" : request.model());
        return new LlmResponse(responseText, model, promptTokens, completionTokens,
                pricing.costMicros(promptTokens, completionTokens));
    }

    private String triage(String prompt) {
        String lower = prompt.toLowerCase(Locale.ROOT);
        boolean highRisk = lower.contains("chargeback") || lower.contains("lawyer") || lower.contains("legal")
                || lower.contains("sue") || lower.contains("fraud") || lower.contains("social media")
                || lower.contains("consumer court") || lower.contains("angry") || lower.contains("furious");
        String reason = highRisk
                ? "Escalation language requires a human reviewer"
                : "Standard refund request within policy";

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("intent", "refund");
        result.put("decision", "approve");
        result.put("risk", highRisk ? "high" : "low");
        result.put("reason", reason);
        return json.write(result);
    }

    private String reply(String prompt) {
        Matcher customer = REPLY_CUSTOMER.matcher(prompt);
        Matcher order = REPLY_ORDER.matcher(prompt);
        Matcher refundId = REFUND_ID.matcher(prompt);
        Matcher refundStatus = REFUND_STATUS.matcher(prompt);
        String name = customer.find() ? customer.group(1).trim() : "there";
        boolean hasOrder = order.find();
        String orderId = hasOrder ? order.group(1) : "your order";
        String item = hasOrder ? order.group(2).trim() : "your item";
        String reference = refundId.find() ? refundId.group(1) : null;
        String status = refundStatus.find() ? refundStatus.group(1) : "completed";

        StringBuilder text = new StringBuilder();
        text.append("Hi ").append(name).append(",\n\n");
        text.append("Thanks for reaching out about your ").append(item).append(" (order ").append(orderId).append("). ");
        if ("issued".equalsIgnoreCase(status) || "completed".equalsIgnoreCase(status)) {
            text.append("Your refund has been approved and processed");
            if (reference != null) {
                text.append(" under reference ").append(reference);
            }
            text.append(". You should see the amount back on your original payment method within 5-7 business days.\n\n");
        } else {
            text.append("We have reviewed your request and our support team will follow up with the next steps shortly.\n\n");
        }
        text.append("Best,\nTeam Weft");
        return text.toString();
    }

    private String incidentUpdate(String prompt) {
        Matcher incident = INCIDENT_ID.matcher(prompt);
        Matcher rootCause = INCIDENT_ROOT_CAUSE.matcher(prompt);
        Matcher summary = INCIDENT_SUMMARY.matcher(prompt);
        Matcher status = INCIDENT_STATUS.matcher(prompt);
        String id = incident.find() ? incident.group() : "the incident";
        String cause = rootCause.find() ? rootCause.group(1) : "under investigation";
        String outcome = summary.find() ? summary.group(1) : "Mitigation is being coordinated.";
        String mitigationStatus = status.find() ? status.group(1) : "in_progress";
        return "Incident " + id + " status update\n"
                + "- Root cause: " + cause + "\n"
                + "- Mitigation (" + mitigationStatus + "): " + outcome + "\n"
                + "- Next steps: monitor error rate and latency for 30 minutes, keep the previous version on standby, "
                + "and attach this update to the incident timeline.";
    }

    private static String oneLine(String text, int max) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max) + "...";
    }
}
