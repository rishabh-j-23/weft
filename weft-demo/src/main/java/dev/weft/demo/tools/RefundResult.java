package dev.weft.demo.tools;

import java.math.BigDecimal;

/**
 * Refund result returned by the demo refunds endpoint; persisted as the issue_refund
 * tool's step output and used to draft the customer reply.
 */
public record RefundResult(
        String refundId,
        String orderId,
        BigDecimal amount,
        String currency,
        String status,
        boolean replayed,
        long ledgerTotal) {
}
