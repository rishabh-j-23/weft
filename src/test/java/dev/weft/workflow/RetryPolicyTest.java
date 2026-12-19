package dev.weft.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RetryPolicyTest {

    private final RetryPolicy policy = new RetryPolicy(4, 300L, 2.0, 2_000L);

    @Test
    void growsExponentiallyFromInitialDelay() {
        assertThat(policy.delayForFailure(1, 1.0)).isEqualTo(300);
        assertThat(policy.delayForFailure(2, 1.0)).isEqualTo(600);
        assertThat(policy.delayForFailure(3, 1.0)).isEqualTo(1_200);
    }

    @Test
    void capsAtMaxDelay() {
        assertThat(policy.delayForFailure(4, 1.0)).isEqualTo(2_000);
        assertThat(policy.delayForFailure(20, 1.0)).isEqualTo(2_000);
    }

    @Test
    void appliesJitterAfterCapping() {
        assertThat(policy.delayForFailure(1, 0.8)).isEqualTo(240);
        assertThat(policy.delayForFailure(1, 1.2)).isEqualTo(360);
        assertThat(policy.delayForFailure(10, 0.9)).isEqualTo(1_800);
    }

    @Test
    void missingFieldsFallBackToDefaults() {
        RetryPolicy empty = new RetryPolicy(null, null, null, null);
        assertThat(empty.attempts()).isEqualTo(3);
        assertThat(empty.initial()).isEqualTo(250);
        assertThat(empty.factor()).isEqualTo(2.0);
        assertThat(empty.maxDelay()).isEqualTo(5_000);
    }

    @Test
    void zeroInitialDelayNeverGoesNegative() {
        RetryPolicy zero = new RetryPolicy(2, 0L, 3.0, 0L);
        assertThat(zero.delayForFailure(1, 1.0)).isZero();
        assertThat(zero.delayForFailure(5, 0.1)).isZero();
    }
}
