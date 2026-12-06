package com.pppp.argusgate.core.ratelimit;

/** Result of the rate-limit stage for access logging. */
public enum RateLimitOutcome {
    NOT_APPLICABLE,
    ALLOWED,
    REJECTED,
    DEGRADED
}
