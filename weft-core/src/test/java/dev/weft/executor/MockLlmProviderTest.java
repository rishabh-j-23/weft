package dev.weft.executor;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.common.JsonCodec;
import dev.weft.config.WeftProperties;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MockLlmProviderTest {

    private final JsonCodec json = new JsonCodec(new ObjectMapper());
    private final WeftProperties properties = new WeftProperties(
            "", "http://localhost:8088",
            new WeftProperties.Worker(true, 8, 100, 10_000, 2_000, 2_000),
            new WeftProperties.Llm("mock", "", "", "gpt-4o-mini", 30, 0.15, 0.60));
    private final MockLlmProvider provider = new MockLlmProvider(json, new LlmPricing(properties));

    @Test
    void triageReturnsStructuredLowRiskJson() {
        LlmResponse response = provider.complete(new LlmRequest("gpt-4o-mini",
                "You are a refund triage classifier. Reply with strict JSON only: {\"risk\":\"low|high\"}",
                "Customer: Aarav Sharma\nRefund amount (INR): 1499\nMessage: The headphones crackle, please refund.",
                0.0, 200));

        Map<String, Object> parsed = json.readMap(response.text());
        assertThat(parsed).containsEntry("intent", "refund")
                .containsEntry("decision", "approve")
                .containsEntry("risk", "low");
        assertThat(response.model()).isEqualTo("mock/gpt-4o-mini");
        assertThat(response.promptTokens()).isPositive();
        assertThat(response.completionTokens()).isPositive();
        assertThat(response.costMicros()).isPositive();
    }

    @Test
    void triageEscalatesOnHighRiskLanguage() {
        for (String phrase : new String[]{"my lawyer", "chargeback", "post on social media", "consumer court"}) {
            LlmResponse response = provider.complete(new LlmRequest("gpt-4o-mini",
                    "You are a refund triage classifier. Reply with JSON containing \"risk\".",
                    "Refund amount (INR): 199\nMessage: Refund or I will contact " + phrase, 0.0, 200));
            assertThat(json.readMap(response.text())).containsEntry("risk", "high");
        }
    }

    @Test
    void replyMentionsCustomerItemAndRefundReference() {
        LlmResponse response = provider.complete(new LlmRequest("gpt-4o-mini",
                "You are a warm, concise customer support agent.",
                "Write the reply to Aarav Sharma about order ORD-1042 (Noise-cancelling headphones). "
                        + "Refund tool result: {\"refundId\":\"RF-1A2B3C4D\",\"status\":\"issued\"}.",
                0.2, 180));

        assertThat(response.text())
                .contains("Hi Aarav Sharma")
                .contains("Noise-cancelling headphones")
                .contains("ORD-1042")
                .contains("RF-1A2B3C4D")
                .contains("5-7 business days");
    }

    @Test
    void incidentStatusUpdateUsesPostmortemFacts() {
        LlmResponse response = provider.complete(new LlmRequest("gpt-4o-mini",
                "You are an incident communications lead. Write a short stakeholder status update.",
                "Write an incident status update for stakeholders from this structured postmortem JSON: "
                        + "{\"incidentId\":\"INC-2041\",\"service\":\"checkout-api\",\"severity\":\"high\","
                        + "\"rootCause\":\"NullPointerException in PaymentIntentProcessor.applyRetryPolicy\","
                        + "\"mitigation\":{\"action\":\"rollback_deployment\",\"targetVersion\":\"4.8.1\","
                        + "\"status\":\"completed\",\"remediationId\":\"REM-AB12\"},"
                        + "\"summary\":\"Rolled back checkout-api to 4.8.1; service health is healthy.\"}",
                0.2, 220));
        assertThat(response.text())
                .contains("Incident INC-2041 status update")
                .contains("Root cause: NullPointerException in PaymentIntentProcessor.applyRetryPolicy")
                .contains("Mitigation (completed): Rolled back checkout-api to 4.8.1; service health is healthy.")
                .contains("Next steps:");
    }

    @Test
    void unknownPromptGetsGenericJson() {
        LlmResponse response = provider.complete(new LlmRequest(null, "You summarize things.", "hello world", 0.0, 50));
        Map<String, Object> parsed = json.readMap(response.text());
        assertThat(parsed).containsEntry("mock", true);
        assertThat(response.model()).isEqualTo("mock/default");
    }

    @Test
    void pricingConvertsPerMillionPricesToMicroDollars() {
        LlmPricing pricing = new LlmPricing(properties);
        assertThat(pricing.costMicros(1_000_000, 0)).isEqualTo(150_000);
        assertThat(pricing.costMicros(0, 1_000_000)).isEqualTo(600_000);
        assertThat(pricing.costMicros(0, 0)).isZero();
    }
}
