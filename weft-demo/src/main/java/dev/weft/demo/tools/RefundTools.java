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
 * Java tool step that issues the refund through the demo refunds endpoint. It sends
 * the step's stable idempotency key ({@code runId:stepKey}); the endpoint records it
 * in a ledger with that key as primary key, so a retry or crash replay receives the
 * same refund id instead of issuing a second refund.
 */
@Component
public class RefundTools {

    private final RestClient client;

    public RefundTools(RestClient weftDemoClient) {
        this.client = weftDemoClient;
    }

    @AgentTool(name = ToolNames.ISSUE_REFUND,
            description = "Issues a refund for the order through the demo refunds service; idempotent per run and step.")
    public RefundResult issueRefund(StepContext context) {
        RefundInput input = context.input(RefundInput.class);
        if (input == null || input.orderId() == null || input.amount() == null) {
            throw ToolException.permanent("Refund requires input.orderId and input.amount");
        }
        TriageResult triage = context.hasOutput("triage") ? context.output("triage", TriageResult.class) : null;
        String reason = triage == null || triage.reason() == null ? "" : triage.reason();
        RefundRequest request = new RefundRequest(input.orderId(), input.amount(), reason);
        try {
            RefundResult result = client.post()
                    .uri("/api/demo/refunds")
                    .header("Idempotency-Key", context.idempotencyKey())
                    .header("X-Run-Id", context.runId().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(RefundResult.class);
            if (result == null) {
                throw new ToolException("Refund issue for order " + input.orderId() + " returned an empty response", true);
            }
            return result;
        } catch (RestClientResponseException e) {
            throw new ToolException(ToolHttp.httpError("refund issue", input.orderId(), e),
                    ToolHttp.isRetryable(e.getStatusCode().value()));
        } catch (ResourceAccessException e) {
            throw new ToolException("Refund issue for order " + input.orderId() + " failed: "
                    + ToolHttp.rootMessage(e), true, e);
        }
    }
}
