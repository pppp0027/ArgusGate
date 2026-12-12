package com.pppp.argusgate.core.observability.micrometer;

import java.util.Objects;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Facade for the neutral telemetry boundary. Request recording is delegated to the hot-path
 * recorder; state gauges, event adaptation and observer lifetimes live in {@link StateMetrics}.
 * Closing is idempotent and stops state notifications.
 */
public final class MicrometerGatewayMetrics implements GatewayMetrics, AutoCloseable {

    private final RequestMetricsRecorder requestMetrics;
    private final StateMetrics stateMetrics;

    public MicrometerGatewayMetrics(MeterRegistry registry, GatewayConfigStore configStore,
                                    ServiceDirectory directory, CircuitBreakerRegistry circuits,
                                    DependencyStateRegistry dependencies) {
        Objects.requireNonNull(registry, "meter registry");
        this.requestMetrics = new RequestMetricsRecorder(registry);
        this.stateMetrics = new StateMetrics(registry, configStore, directory, circuits, dependencies);
    }

    @Override
    public void request(String route, String method, String status, String errorCode,
                        String outcome, String cohort, boolean fallback, long durationNanos) {
        requestMetrics.request(route, method, status, errorCode, outcome, cohort, fallback, durationNanos);
    }

    @Override
    public void upstreamAttempt(String route, String cohort, String result,
            boolean initial, boolean http5xx, long durationNanos) {
        requestMetrics.upstreamAttempt(route, cohort, result, initial, http5xx, durationNanos);
    }

    @Override
    public void retry(String route, String reason) {
        requestMetrics.retry(route, reason);
    }

    @Override
    public void rateLimit(String route, String dimension, String outcome) {
        requestMetrics.rateLimit(route, dimension, outcome);
    }

    @Override
    public void grayDecision(String route, String cohort, String reason) {
        requestMetrics.grayDecision(route, cohort, reason);
    }

    @Override
    public void grayOutcome(String route, String outcome, String reason) {
        requestMetrics.grayOutcome(route, outcome, reason);
    }

    @Override
    public void close() {
        stateMetrics.close();
    }
}
