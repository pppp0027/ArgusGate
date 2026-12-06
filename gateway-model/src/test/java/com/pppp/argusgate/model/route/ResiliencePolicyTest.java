package com.pppp.argusgate.model.route;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ResiliencePolicyTest {

    @Test
    void acceptsBoundaryValuesAndKeepsSubPoliciesOptional() {
        RetryPolicy retry = new RetryPolicy(3, Duration.ZERO, Duration.ofSeconds(10));
        CircuitBreakerPolicy circuit = new CircuitBreakerPolicy(1000, 1, 100,
                Duration.ofMinutes(10), 20);
        ResiliencePolicy policy = new ResiliencePolicy(Duration.ofMillis(10), retry, circuit);

        assertThat(policy.timeout()).isEqualTo(Duration.ofMillis(10));
        assertThat(policy.retry()).isSameAs(retry);
        assertThat(policy.circuitBreaker()).isSameAs(circuit);
        assertThat(new ResiliencePolicy(null, retry, null).timeout()).isNull();
        assertThat(new ResiliencePolicy(Duration.ofSeconds(30), null, null).retry()).isNull();
    }

    @Test
    void rejectsEmptyPolicyAndOutOfRangeTimeout() {
        assertThatIllegalArgumentException().isThrownBy(() -> new ResiliencePolicy(null, null, null))
                .withMessageContaining("at least one");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new ResiliencePolicy(Duration.ofMillis(9), null, null))
                .withMessageContaining("timeout");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new ResiliencePolicy(Duration.ofSeconds(31), null, null))
                .withMessageContaining("timeout");
    }

    @Test
    void retryPolicyEnforcesBoundedAttemptsAndBackoff() {
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new RetryPolicy(0, Duration.ZERO, Duration.ZERO))
                .withMessageContaining("max-attempts");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new RetryPolicy(4, Duration.ZERO, Duration.ZERO))
                .withMessageContaining("max-attempts");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new RetryPolicy(2, Duration.ofMillis(5001), Duration.ofSeconds(10)))
                .withMessageContaining("initial-backoff");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new RetryPolicy(2, Duration.ZERO, Duration.ofMillis(10001)))
                .withMessageContaining("max-backoff");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new RetryPolicy(2, Duration.ofSeconds(3), Duration.ofSeconds(1)))
                .withMessageContaining("max-backoff");
    }

    @Test
    void circuitBreakerPolicyEnforcesEveryRange() {
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new CircuitBreakerPolicy(4, 1, 50, Duration.ofSeconds(1), 1))
                .withMessageContaining("sliding-window-size");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new CircuitBreakerPolicy(20, 0, 50, Duration.ofSeconds(1), 1))
                .withMessageContaining("minimum-calls");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new CircuitBreakerPolicy(20, 21, 50, Duration.ofSeconds(1), 1))
                .withMessageContaining("minimum-calls");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new CircuitBreakerPolicy(20, 10, 0, Duration.ofSeconds(1), 1))
                .withMessageContaining("failure-rate-threshold");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new CircuitBreakerPolicy(20, 10, 101, Duration.ofSeconds(1), 1))
                .withMessageContaining("failure-rate-threshold");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new CircuitBreakerPolicy(20, 10, 50, Duration.ofMillis(99), 1))
                .withMessageContaining("wait-duration");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new CircuitBreakerPolicy(20, 10, 50, Duration.ofSeconds(1), 0))
                .withMessageContaining("permitted-calls");
        assertThatIllegalArgumentException().isThrownBy(
                        () -> new CircuitBreakerPolicy(20, 10, 50, Duration.ofSeconds(1), 21))
                .withMessageContaining("permitted-calls");
    }
}
