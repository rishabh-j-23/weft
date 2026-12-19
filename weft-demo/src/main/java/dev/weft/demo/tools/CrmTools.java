package dev.weft.demo.tools;

import dev.weft.tool.AgentTool;
import dev.weft.tool.StepContext;
import dev.weft.tool.ToolException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * Java tool step that calls the demo CRM over HTTP with Spring's modern
 * {@link RestClient}. Being a normal Spring bean, it receives the
 * {@code @AgentTool} proxy: every invocation is timed and counted by
 * {@code AgentToolAspect}.
 */
@Component
public class CrmTools {

    private final RestClient client;

    public CrmTools(RestClient weftDemoClient) {
        this.client = weftDemoClient;
    }

    @AgentTool(name = ToolNames.LOOKUP_ORDER,
            description = "Looks up an order in the demo CRM and returns its customer, item, and amount.")
    public CrmOrder lookupOrder(StepContext context) {
        RefundInput input = context.input(RefundInput.class);
        if (input == null || input.orderId() == null || input.orderId().isBlank()) {
            throw ToolException.permanent("Order lookup requires input.orderId");
        }
        String fault = input.fault() == null || input.fault().isBlank() ? "none" : input.fault();
        try {
            CrmOrder order = client.get()
                    .uri("/api/demo/crm/orders/{orderId}?fault={fault}", input.orderId(), fault)
                    // The demo CRM keys its transient-fault counter by run, so the two
                    // injected 503s apply per run exactly as they did for the JSON http step.
                    .header("X-Run-Id", context.runId().toString())
                    .retrieve()
                    .body(CrmOrder.class);
            if (order == null) {
                throw new ToolException("CRM lookup for order " + input.orderId() + " returned an empty response", true);
            }
            return order;
        } catch (RestClientResponseException e) {
            throw new ToolException(ToolHttp.httpError("CRM lookup", input.orderId(), e),
                    ToolHttp.isRetryable(e.getStatusCode().value()));
        } catch (ResourceAccessException e) {
            throw new ToolException("CRM lookup for order " + input.orderId() + " failed: "
                    + ToolHttp.rootMessage(e), true, e);
        }
    }
}
