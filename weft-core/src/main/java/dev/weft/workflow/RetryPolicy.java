package dev.weft.workflow;

/**
 * Per-step retry configuration. A missing field falls back to a conservative default.
 */
public record RetryPolicy(Integer maxAttempts, Long initialDelayMs, Double multiplier, Long maxDelayMs) {

    public static final RetryPolicy SINGLE = new RetryPolicy(1, 0L, 1.0, 0L);
    public static final RetryPolicy DEFAULT = new RetryPolicy(3, 250L, 2.0, 5_000L);

    public int attempts() {
        return maxAttempts == null ? DEFAULT.maxAttempts() : maxAttempts;
    }

    public long initial() {
        return initialDelayMs == null ? DEFAULT.initialDelayMs() : initialDelayMs;
    }

    public double factor() {
        return multiplier == null ? DEFAULT.multiplier() : multiplier;
    }

    public long maxDelay() {
        return maxDelayMs == null ? DEFAULT.maxDelayMs() : maxDelayMs;
    }

    public static RetryPolicy single() {
        return SINGLE;
    }

    /**
     * Exponential backoff for the failed attempt number (1-based), capped at maxDelayMs,
     * then multiplied by a caller-supplied jitter factor (typically 0.8..1.2) to avoid
     * synchronised retry storms.
     */
    public long delayForFailure(int failedAttempt, double jitterFactor) {
        long base = initial();
        double grown = base * Math.pow(factor(), Math.max(0, failedAttempt - 1));
        long capped = (long) Math.min(Math.max(grown, 0d), maxDelay());
        return Math.max(0L, Math.round(capped * jitterFactor));
    }
}
