package com.pppp.argusgate.core.invoker;

import java.time.Duration;

/**
 * Timing for one upstream attempt: the route-fixed single-attempt timeout and the request's
 * remaining total budget. Protocol adapters decide which value applies to which operation;
 * the orchestrator keeps owning budget and retry accounting.
 */
public record AttemptTiming(Duration attemptTimeout, Duration remainingBudget) {
    public AttemptTiming {
        if (attemptTimeout == null || remainingBudget == null
                || attemptTimeout.isZero() || attemptTimeout.isNegative()
                || remainingBudget.isZero() || remainingBudget.isNegative()) {
            throw new IllegalArgumentException("attempt timing must be positive");
        }
    }

    /** The smaller of the fixed attempt timeout and this attempt's remaining budget. */
    public Duration effectiveTimeout() {
        return attemptTimeout.compareTo(remainingBudget) <= 0 ? attemptTimeout : remainingBudget;
    }
}
