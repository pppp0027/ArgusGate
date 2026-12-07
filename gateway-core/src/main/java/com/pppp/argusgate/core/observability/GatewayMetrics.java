package com.pppp.argusgate.core.observability;

/**
 * Narrow telemetry boundary for the request path. Implementations must never throw into a
 * request path; the default methods keep tests and disabled deployments allocation-free.
 */
public interface GatewayMetrics {

    GatewayMetrics NOOP = new GatewayMetrics() {
        // Not part of the telemetry contract: management closes the adapter bean by this method.
        public void close() {
        }
    };

    default void request(String route, String method, String status, String errorCode,
                         String outcome, long durationNanos) {
    }

    default void upstreamAttempt(String route, String result, long durationNanos) {
    }

    default void retry(String route, String reason) {
    }

    default void rateLimit(String route, String dimension, String outcome) {
    }
}
