package com.pppp.argusgate.core.observability;

/**
 * Narrow telemetry boundary for the request path. Implementations must never throw into a
 * request path; the default methods keep tests and disabled deployments allocation-free.
 */
public interface GatewayMetrics {

    GatewayMetrics NOOP = new GatewayMetrics() {
    };

    default void request(String route, String method, String status, String errorCode,
                         String outcome, String cohort, boolean fallback, long durationNanos) {
    }

    default void upstreamAttempt(String route, String cohort, String result,
            boolean initial, boolean http5xx, long durationNanos) {
    }

    default void retry(String route, String reason) {
    }

    default void rateLimit(String route, String dimension, String outcome) {
    }

    default void grayDecision(String route, String cohort, String reason) {
    }

    default void grayOutcome(String route, String outcome, String reason) {
    }
}
