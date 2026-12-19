package dev.weft.demo;

import dev.weft.demo.tools.ToolNames;
import dev.weft.workflow.HttpConfig;
import dev.weft.workflow.LlmConfig;
import dev.weft.workflow.dsl.Workflow;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Workflows are Java beans built with the typed workflow DSL. The starter's
 * {@code WorkflowRegistrar} publishes them at startup; tool steps reference the
 * {@code @AgentTool} handlers defined in {@code dev.weft.demo.tools}.
 */
@Configuration(proxyBeanMethods = false)
public class WorkflowConfiguration {

    /**
     * Refund triage: LLM classification -> Java CRM tool -> human approval when the
     * amount is over INR 250 or triage flags high risk -> idempotent Java refund tool
     * -> LLM reply.
     */
    @Bean
    public Workflow refundTriage() {
        return Workflow.named("refund-triage")
                .description("Classifies a customer refund request with an LLM, checks the order with a Java tool, "
                        + "pauses for two distinct human approvers (REVIEWER or FINANCE, never the requester) "
                        + "when the amount is over INR 250 or the request is high-risk, issues an idempotent "
                        + "refund, and drafts the reply.")
                .step("triage", s -> s
                        .name("Classify request with LLM")
                        .retry(2, 200, 2.0, 1000)
                        .llm(new LlmConfig(null,
                                "You are a refund triage classifier. Reply with strict JSON only: "
                                        + "{\"intent\":\"refund\",\"decision\":\"approve\",\"risk\":\"low|high\","
                                        + "\"reason\":\"one short sentence\"}. Mark risk high when the customer mentions "
                                        + "chargeback, legal action, fraud, or public escalation.",
                                "Customer: {{ input.customerName }}\nOrder: {{ input.orderId }}\n"
                                        + "Refund amount (INR): {{ input.amount }}\nMessage: {{ input.message }}",
                                0.0, 200, true)))
                .step("lookup_order", s -> s
                        .name("Look up order in CRM")
                        .retry(4, 300, 2.0, 2000)
                        .tool(ToolNames.LOOKUP_ORDER))
                .step("approval", s -> s
                        .name("Human approval")
                        .when("input.amount > 250 or steps.triage.output.risk == 'high'")
                        .approval("Approve a refund of INR {{ input.amount }} for {{ input.orderId }} "
                                + "({{ steps.lookup_order.output.item }})? Triage says: {{ steps.triage.output.reason }}",
                                3600)
                        .approvers("REVIEWER", "FINANCE")
                        .requiredApprovals(2)
                        .separationOfDuties(true))
                .step("issue_refund", s -> s
                        .name("Issue refund")
                        .when("steps.triage.output.decision == 'approve'")
                        .retry(4, 300, 2.0, 2000)
                        .tool(ToolNames.ISSUE_REFUND))
                .step("reply", s -> s
                        .name("Draft customer reply")
                        .when("steps.triage.output.decision == 'approve'")
                        .retry(2, 200, 2.0, 1000)
                        .llm(new LlmConfig(null,
                                "You are a warm, concise customer support agent. Write a 3-sentence email. "
                                        + "Do not invent policies or amounts that are not in the facts.",
                                "Write the reply to {{ input.customerName }} about order {{ input.orderId }} "
                                        + "({{ steps.lookup_order.output.item }}). Triage reason: "
                                        + "{{ steps.triage.output.reason }}. Refund tool result: "
                                        + "{{ steps.issue_refund.output }}.",
                                0.2, 180, false)))
                .build();
    }

    /**
     * Chaos experiment workflow: a slow declarative HTTP step used by loadtest/chaos.mjs
     * to hard-kill the app while work is in flight and observe lease-expiry recovery.
     */
    @Bean
    public Workflow crashProbe() {
        return Workflow.named("crash-probe")
                .description("Chaos experiment: a slow HTTP step used to hard-kill the app while work is in flight.")
                .step("slow_lookup", s -> s
                        .name("Slow CRM lookup")
                        .retry(3, 200, 2.0, 1000)
                        .http(new HttpConfig("GET",
                                "{{ baseUrl }}/api/demo/crm/orders/ORD-1042?delayMs=9000",
                                null, null, 20)))
                .step("summarise", s -> s
                        .name("Summarise order")
                        .retry(2, 200, 2.0, 1000)
                        .llm(new LlmConfig(null,
                                "You are a concise order summariser. Reply with strict JSON.",
                                "Summarise {{ steps.slow_lookup.output.item }} for order {{ input.orderId }}",
                                0.0, 120, true)))
                .build();
    }
}
