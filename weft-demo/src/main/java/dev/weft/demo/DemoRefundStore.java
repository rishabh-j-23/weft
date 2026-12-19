package dev.weft.demo;

import dev.weft.common.RowSupport;
import dev.weft.web.StatsExtension;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class DemoRefundStore implements StatsExtension {

    /** Contributed under this key in GET /api/stats (read by the demo dashboard). */
    @Override
    public String key() {
        return "refundsInLedger";
    }

    @Override
    public long value() {
        return count();
    }

    public record RefundRow(String idempotencyKey, String refundId, String orderId, BigDecimal amount, String reason,
                            Instant createdAt) {
    }

    private final JdbcClient jdbc;

    public DemoRefundStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @return true if this call created the refund, false if the key already existed.
     */
    public boolean insertIfAbsent(String key, String refundId, String orderId, BigDecimal amount, String reason) {
        int inserted = jdbc.sql("""
                        INSERT INTO demo_refunds (idempotency_key, refund_id, order_id, amount, reason)
                        VALUES (?, ?, ?, ?, ?)
                        ON CONFLICT (idempotency_key) DO NOTHING
                        """)
                .params(key, refundId, orderId, amount, reason)
                .update();
        return inserted == 1;
    }

    public Optional<RefundRow> findByKey(String key) {
        return jdbc.sql("SELECT * FROM demo_refunds WHERE idempotency_key = ?")
                .param(key)
                .query((rs, rowNum) -> new RefundRow(
                        rs.getString("idempotency_key"),
                        rs.getString("refund_id"),
                        rs.getString("order_id"),
                        rs.getBigDecimal("amount"),
                        rs.getString("reason"),
                        RowSupport.instant(rs, "created_at")))
                .optional();
    }

    public long count() {
        return jdbc.sql("SELECT count(*) FROM demo_refunds").query(Long.class).single();
    }
}
