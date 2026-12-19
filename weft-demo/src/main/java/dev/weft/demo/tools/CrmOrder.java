package dev.weft.demo.tools;

import java.math.BigDecimal;

/**
 * Order as returned by the demo CRM endpoint (and stored as the lookup tool's output).
 */
public record CrmOrder(
        String orderId,
        String customerName,
        String item,
        BigDecimal amount,
        String currency,
        boolean eligibleForRefund,
        String source) {
}
