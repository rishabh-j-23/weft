package dev.weft.demo.tools;

import dev.weft.tool.ToolParam;
import java.math.BigDecimal;

/**
 * Typed argument object for {@code issue_refund_for_order}. Amount has a schema minimum
 * and reason a maximum length, so an out-of-range model call is rejected by the engine
 * and fed back to the model as a tool error without touching the refund service.
 */
public record IssueRefundArgs(
        @ToolParam(description = "Order id to refund, for example ORD-1042", pattern = "ORD-[A-Za-z0-9-]+")
        String orderId,
        @ToolParam(description = "Refund amount in INR; must not exceed the order amount", minimum = 0.01)
        BigDecimal amount,
        @ToolParam(description = "Short customer-facing reason for the refund", required = false, maxLength = 200)
        String reason) {
}
