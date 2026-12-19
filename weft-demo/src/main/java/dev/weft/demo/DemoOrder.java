package dev.weft.demo;

import java.math.BigDecimal;

public record DemoOrder(String orderId, String customerName, String item, BigDecimal amount, boolean eligible) {
}
