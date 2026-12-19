package dev.weft.demo.tools;

import java.math.BigDecimal;

/** Request body sent to the demo refunds endpoint. */
public record RefundRequest(String orderId, BigDecimal amount, String reason) {
}
