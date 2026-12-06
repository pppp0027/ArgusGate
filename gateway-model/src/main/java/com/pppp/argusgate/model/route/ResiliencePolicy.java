package com.pppp.argusgate.model.route;

import java.time.Duration;

/**
 * Optional per-route resilience policy. Each sub-policy is independently optional, but a present
 * policy must configure at least one of timeout, retry or circuit breaker.
 */
public record ResiliencePolicy(Duration timeout, RetryPolicy retry, CircuitBreakerPolicy circuitBreaker) {

    private static final Duration MIN_TIMEOUT = Duration.ofMillis(10);
    private static final Duration MAX_TIMEOUT = Duration.ofSeconds(30);

    public ResiliencePolicy {
        if (timeout == null && retry == null && circuitBreaker == null) {
            throw new IllegalArgumentException(
                    "resilience must declare at least one of timeout, retry or circuit-breaker");
        }
        if (timeout != null && (timeout.compareTo(MIN_TIMEOUT) < 0 || timeout.compareTo(MAX_TIMEOUT) > 0)) {
            throw new IllegalArgumentException("timeout must be between 10ms and 30s");
        }
    }
}
