package com.pppp.argusgate.core.ratelimit;

/**
 * Validated outcome of one token bucket check. Remaining tokens are already floored and
 * reset is the Unix second at which the bucket is full again.
 */
public record RateLimitDecision(boolean allowed, long remainingTokens, long retryAfterMillis,
                                long resetEpochSecond) {

    public RateLimitDecision {
        if (remainingTokens < 0 || retryAfterMillis < 0 || resetEpochSecond < 0) {
            throw new IllegalArgumentException("rate limit decision values must not be negative");
        }
    }
}
