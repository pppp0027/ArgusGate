package com.pppp.argusgate.core.registry;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class DiscoveryRetryPolicyTest {

    @Test
    void defaultsExponentiallyBackOffWithoutLimitingAttemptsAndNeverExceedMaximumAfterJitter() {
        DiscoveryRetryPolicy policy = DiscoveryRetryPolicy.defaults();
        assertThat(policy.initialDelay()).isEqualTo(Duration.ofSeconds(1));
        assertThat(policy.maxDelay()).isEqualTo(Duration.ofSeconds(30));
        assertThat(policy.jitter()).isEqualTo(0.2);
        assertThat(policy.delay(1, 0)).isEqualTo(Duration.ofMillis(800));
        assertThat(policy.delay(1, 1)).isEqualTo(Duration.ofMillis(1200));
        assertThat(policy.delay(2, 0.5)).isEqualTo(Duration.ofSeconds(2));
        assertThat(policy.delay(5, 0.5)).isEqualTo(Duration.ofSeconds(16));
        assertThat(policy.delay(6, 0)).isEqualTo(Duration.ofSeconds(24));
        assertThat(policy.delay(6, 1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(policy.delay(Integer.MAX_VALUE, 1)).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void validatesDurationsAndJitterWithoutOverflow() {
        for (Duration duration : new Duration[] {Duration.ZERO, Duration.ofSeconds(-1)}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new DiscoveryRetryPolicy(duration, Duration.ofSeconds(30), 0.2));
        }
        assertThatIllegalArgumentException().isThrownBy(() -> new DiscoveryRetryPolicy(Duration.ofSeconds(2), Duration.ofSeconds(1), 0));
        assertThatIllegalArgumentException().isThrownBy(() -> new DiscoveryRetryPolicy(Duration.ofNanos(1), Duration.ofSeconds(Long.MAX_VALUE), 0));
        for (double jitter : new double[] {-0.1, 1.1, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new DiscoveryRetryPolicy(Duration.ofSeconds(1), Duration.ofSeconds(30), jitter));
        }
        assertThat(new DiscoveryRetryPolicy(Duration.ofNanos(1), Duration.ofNanos(1), 1).delay(1, 0))
                .isEqualTo(Duration.ofNanos(1));
    }
}
