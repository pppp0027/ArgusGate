package com.pppp.argusgate.model.route;

import java.time.Duration;

/** Bounded retry policy for a route; the attempt count includes the first call. */
public record RetryPolicy(int maxAttempts, Duration initialBackoff, Duration maxBackoff) {

    private static final Duration MAX_INITIAL_BACKOFF = Duration.ofSeconds(5);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(10);

    public RetryPolicy {
        if (maxAttempts < 1 || maxAttempts > 3) {
            throw new IllegalArgumentException("max-attempts must be between 1 and 3");
        }
        if (initialBackoff == null || initialBackoff.isNegative()
                || initialBackoff.compareTo(MAX_INITIAL_BACKOFF) > 0) {
            throw new IllegalArgumentException("initial-backoff must be between 0ms and 5s");
        }
        if (maxBackoff == null || maxBackoff.isNegative()
                || maxBackoff.compareTo(MAX_BACKOFF) > 0) {
            throw new IllegalArgumentException("max-backoff must be between 0ms and 10s");
        }
        if (maxBackoff.compareTo(initialBackoff) < 0) {
            throw new IllegalArgumentException("max-backoff must not be less than initial-backoff");
        }
    }
}
