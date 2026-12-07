package com.pppp.argusgate.core.observability;

/**
 * Narrow telemetry boundary for gateway domain rules. Implementations must never throw into a
 * request path; the default methods keep tests and disabled deployments allocation-free.
 */
public interface GatewayMetrics {

    GatewayMetrics NOOP = new GatewayMetrics() {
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

    default void circuitTransition(String route, String fromState, String toState, String reason) {
    }

    default void circuitRejection(String route, String state) {
    }

    default void instanceHealth(String service, String event, String reason) {
    }

    default void configUpdate(String source, String result) {
    }

    default void dependencyEvent(String dependency, String event, String result) {
    }
}
