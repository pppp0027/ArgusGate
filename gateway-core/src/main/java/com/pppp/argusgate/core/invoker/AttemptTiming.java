package com.pppp.argusgate.core.invoker;

import java.time.Duration;

/**
 * One attempt's two time values: the route-fixed attempt timeout and the request's remaining
 * total budget. Adapters reuse connections by the attempt timeout and enforce deadlines with the
 * effective {@code min} of both, so retry budget variation never changes reusable identity.
 */
public record AttemptTiming(Duration attemptTimeout, Duration remainingBudget) {

    public AttemptTiming {
        if (attemptTimeout == null || attemptTimeout.isZero() || attemptTimeout.isNegative()) {
            throw new IllegalArgumentException("attempt timeout must be positive");
        }
        if (remainingBudget == null || remainingBudget.isNegative()) {
            throw new IllegalArgumentException("remaining budget must not be negative");
        }
    }

    /** One attempt's deadline: the fixed timeout capped by the remaining total budget. */
    public Duration effectiveTimeout() {
        return remainingBudget.compareTo(attemptTimeout) < 0 ? remainingBudget : attemptTimeout;
    }
}
