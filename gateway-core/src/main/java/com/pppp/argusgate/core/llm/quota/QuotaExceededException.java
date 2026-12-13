package com.pppp.argusgate.core.llm.quota;

/** Retry after the current UTC day ends. */
public final class QuotaExceededException extends RuntimeException {

    private final long retryAfterSeconds;

    public QuotaExceededException(long retryAfterSeconds) {
        super("LLM token quota exceeded");
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
