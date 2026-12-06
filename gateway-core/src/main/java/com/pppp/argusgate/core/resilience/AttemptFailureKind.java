package com.pppp.argusgate.core.resilience;

/** Framework-neutral classification of a failed upstream attempt. */
public enum AttemptFailureKind {
    CONNECT_FAILURE,
    CONNECT_TIMEOUT,
    RESPONSE_TIMEOUT,
    CANCELLED,
    INTERNAL;

    public boolean retryable() {
        return this == CONNECT_FAILURE || this == CONNECT_TIMEOUT || this == RESPONSE_TIMEOUT;
    }

    public boolean upstreamFailure() {
        return retryable();
    }
}
