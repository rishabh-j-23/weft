package dev.weft.demo.tools;

import java.math.BigDecimal;

/**
 * Typed run input for the refund workflow, converted from the run's JSON input map
 * by {@code StepContext.input(RefundInput.class)}.
 */
public record RefundInput(String orderId, String customerName, BigDecimal amount, String message, String fault) {
}
