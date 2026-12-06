package com.pppp.argusgate.model.route;

import java.time.Duration;

/** Count-based circuit breaker policy for one route. */
public record CircuitBreakerPolicy(int slidingWindowSize, int minimumCalls, int failureRateThreshold,
                                   Duration waitDurationInOpenState, int permittedCallsInHalfOpen) {

    private static final Duration MIN_WAIT = Duration.ofMillis(100);
    private static final Duration MAX_WAIT = Duration.ofMinutes(10);

    public CircuitBreakerPolicy {
        if (slidingWindowSize < 5 || slidingWindowSize > 1000) {
            throw new IllegalArgumentException("sliding-window-size must be between 5 and 1000");
        }
        if (minimumCalls < 1 || minimumCalls > slidingWindowSize) {
            throw new IllegalArgumentException("minimum-calls must be between 1 and sliding-window-size");
        }
        if (failureRateThreshold < 1 || failureRateThreshold > 100) {
            throw new IllegalArgumentException("failure-rate-threshold must be between 1 and 100");
        }
        if (waitDurationInOpenState == null || waitDurationInOpenState.compareTo(MIN_WAIT) < 0
                || waitDurationInOpenState.compareTo(MAX_WAIT) > 0) {
            throw new IllegalArgumentException("wait-duration-in-open-state must be between 100ms and 10m");
        }
        if (permittedCallsInHalfOpen < 1 || permittedCallsInHalfOpen > 20) {
            throw new IllegalArgumentException("permitted-calls-in-half-open must be between 1 and 20");
        }
    }
}
