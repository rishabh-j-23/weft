package dev.weft.web;

/**
 * Contributes one extra numeric field to {@code GET /api/stats}. Applications use
 * this instead of the framework depending on their stores (the demo contributes
 * {@code refundsInLedger} from its refund ledger).
 */
public interface StatsExtension {

    /**
     * JSON field name, for example {@code refundsInLedger}.
     */
    String key();

    long value();
}
