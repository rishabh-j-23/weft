package dev.weft.demo;

import dev.weft.api.ApiException;
import dev.weft.demo.DemoRefundStore.RefundRow;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tiny stand-ins for the "systems" a workflow calls: a CRM and a refunds service.
 * They exist so the demo is fully runnable offline. The refunds endpoint records
 * side effects in PostgreSQL keyed by Idempotency-Key, which is exactly how a real
 * payment integration would make retried steps safe.
 */
@RestController
@RequestMapping("/api/demo")
public class DemoController {

    private final DemoData data;
    private final DemoRefundStore refunds;
    private final ConcurrentHashMap<String, AtomicInteger> transientFaultCounts = new ConcurrentHashMap<>();

    public DemoController(DemoData data, DemoRefundStore refunds) {
        this.data = data;
        this.refunds = refunds;
    }

    public record RefundRequest(String orderId, BigDecimal amount, String reason) {
    }

    @GetMapping("/orders")
    public List<DemoOrder> orders() {
        return data.all();
    }

    @GetMapping("/crm/orders/{orderId}")
    public Map<String, Object> crmOrder(@PathVariable String orderId,
                                        @RequestParam(required = false) String fault,
                                        @RequestParam(required = false) Integer delayMs,
                                        @RequestHeader(value = "X-Run-Id", required = false) String runId) {
        simulateLatency();
        // Optional slow-upstream simulation for the crash/lease-recovery experiment
        // (docs/BENCHMARKS.md). Capped so a workflow cannot pin a worker thread for long.
        if (delayMs != null && delayMs > 0) {
            try {
                Thread.sleep(Math.min(delayMs, 15_000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "INTERRUPTED", "Request interrupted during simulated delay");
            }
        }
        DemoOrder order = data.find(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "No demo order " + orderId));

        if ("transient".equalsIgnoreCase(fault)) {
            String key = (runId == null || runId.isBlank() ? "anonymous" : runId) + ":" + orderId;
            if (transientFaultCounts.size() > 50_000) {
                transientFaultCounts.clear();
            }
            int call = transientFaultCounts.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
            if (call <= 2) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "UPSTREAM_TIMEOUT",
                        "Simulated CRM timeout (call " + call + " of 2 before recovery)");
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("orderId", order.orderId());
        result.put("customerName", order.customerName());
        result.put("item", order.item());
        result.put("amount", order.amount());
        result.put("currency", "INR");
        result.put("eligibleForRefund", order.eligible());
        result.put("source", "demo-crm");
        return result;
    }

    @PostMapping("/refunds")
    public Map<String, Object> issueRefund(@RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                           @RequestBody RefundRequest request) {
        simulateLatency();
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw ApiException.badRequest("IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header is required");
        }
        if (idempotencyKey.length() > 200) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be at most 200 characters");
        }
        if (request == null || request.orderId() == null || request.amount() == null) {
            throw ApiException.badRequest("INVALID_REFUND", "orderId and amount are required");
        }
        DemoOrder order = data.find(request.orderId())
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "No demo order " + request.orderId()));
        if (request.amount().signum() <= 0 || request.amount().compareTo(order.amount()) > 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "REFUND_AMOUNT_INVALID",
                    "Refund amount must be positive and no more than the order amount " + order.amount());
        }

        String refundId = refundIdFor(idempotencyKey.trim());
        String reason = request.reason() == null ? "" : request.reason().trim();
        if (reason.length() > 300) {
            reason = reason.substring(0, 300);
        }
        boolean created = refunds.insertIfAbsent(idempotencyKey.trim(), refundId, order.orderId(), request.amount(), reason);
        RefundRow row = refunds.findByKey(idempotencyKey.trim()).orElseThrow();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("refundId", row.refundId());
        result.put("orderId", row.orderId());
        result.put("amount", row.amount());
        result.put("currency", "INR");
        result.put("status", "issued");
        result.put("replayed", !created);
        result.put("ledgerTotal", refunds.count());
        return result;
    }

    private static String refundIdFor(String key) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(key.getBytes(StandardCharsets.UTF_8));
            return "RF-" + HexFormat.of().formatHex(hash, 0, 4).toUpperCase();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void simulateLatency() {
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
