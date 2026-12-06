package com.pppp.argusgate.core.ratelimit;

/** Startup policy for technical rate-limit failures. */
public enum RateLimitFailureMode {
    FAIL_OPEN,
    FAIL_CLOSED
}
