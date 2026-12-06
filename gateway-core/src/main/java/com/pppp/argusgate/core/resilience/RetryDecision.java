package com.pppp.argusgate.core.resilience;

/** Pure retry eligibility rules; HTTP and discovery details stay outside. */
public final class RetryDecision {

    private RetryDecision() {
    }

    public static boolean methodSafeToRetry(String method) {
        return "GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method);
    }

    public static boolean statusRetryable(int status) {
        return status == 502 || status == 503 || status == 504;
    }

    public static boolean failureRetryable(AttemptFailureKind kind) {
        return kind != null && kind.retryable();
    }
}
