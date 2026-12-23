package dev.weft.demo.tools;

import dev.weft.tool.AgentTool;
import dev.weft.tool.StepContext;
import dev.weft.tool.ToolException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * Typed tools used by the durable {@code support-agent} workflow. Unlike the classic
 * context-only tools ({@link CrmTools}, {@link RefundTools}), these take a typed
 * argument object supplied by the model. The scanner publishes their generated JSON
 * Schema, the agent loop validates every model call against it, and the Spring proxy
 * still records the AOP tool metrics around each invocation.
 */
@Component
public class AgentTools {

    private final RestClient client;

    public AgentTools(RestClient weftDemoClient) {
        this.client = weftDemoClient;
    }

    @AgentTool(name = ToolNames.GET_ORDER,
            description = "Looks up an order in the demo CRM and returns customer, item, amount and refund eligibility.")
    public CrmOrder getOrder(OrderLookupArgs args, StepContext context) {
        if (args == null || args.orderId() == null || args.orderId().isBlank()) {
            throw ToolException.permanent("get_order requires orderId");
        }
        String fault = args.fault() == null || args.fault().isBlank() ? "none" : args.fault();
        try {
            CrmOrder order = client.get()
                    .uri("/api/demo/crm/orders/{orderId}?fault={fault}", args.orderId(), fault)
                    .header("X-Run-Id", context.runId().toString())
                    .retrieve()
                    .body(CrmOrder.class);
            if (order == null) {
                throw new ToolException("CRM lookup for order " + args.orderId() + " returned an empty response", true);
            }
            return order;
        } catch (RestClientResponseException e) {
            throw new ToolException(ToolHttp.httpError("CRM lookup", args.orderId(), e),
                    ToolHttp.isRetryable(e.getStatusCode().value()));
        } catch (ResourceAccessException e) {
            throw new ToolException("CRM lookup for order " + args.orderId() + " failed: "
                    + ToolHttp.rootMessage(e), true, e);
        }
    }

    @AgentTool(name = ToolNames.ISSUE_REFUND_FOR_ORDER,
            description = "Issues a refund for an order. Idempotent per run, step and model tool-call id.")
    public RefundResult issueRefund(IssueRefundArgs args, StepContext context) {
        if (args == null || args.orderId() == null || args.amount() == null) {
            throw ToolException.permanent("issue_refund_for_order requires orderId and amount");
        }
        RefundRequest request = new RefundRequest(args.orderId(), args.amount(),
                args.reason() == null ? "" : args.reason());
        try {
            RefundResult result = client.post()
                    .uri("/api/demo/refunds")
                    // <runId>:<stepKey>:<toolCallId> is persisted before the call executes,
                    // so a crash replay or lease recovery returns the same refund.
                    .header("Idempotency-Key", context.idempotencyKey())
                    .header("X-Run-Id", context.runId().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(RefundResult.class);
            if (result == null) {
                throw new ToolException("Refund issue for order " + args.orderId() + " returned an empty response", true);
            }
            return result;
        } catch (RestClientResponseException e) {
            throw new ToolException(ToolHttp.httpError("refund issue", args.orderId(), e),
                    ToolHttp.isRetryable(e.getStatusCode().value()));
        } catch (ResourceAccessException e) {
            throw new ToolException("Refund issue for order " + args.orderId() + " failed: "
                    + ToolHttp.rootMessage(e), true, e);
        }
    }
}
