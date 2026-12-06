package com.pppp.argusgate.core.ratelimit;

/** A safe, client-independent signal that the rate-limit check could not be completed. */
public class RateLimitUnavailableException extends RuntimeException {

    public RateLimitUnavailableException(String message) {
        super(message);
    }

    public RateLimitUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
