package com.pppp.argusgate.core.resilience;

/** Retry scheduling is closed or saturated; the caller stops retrying without a new upstream call. */
public final class RetrySchedulingException extends RuntimeException {

    public RetrySchedulingException(String message) {
        super(message);
    }
}
