package com.pppp.argusgate.core.observability.micrometer;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.core.observability.MetricLabels;
import com.pppp.argusgate.core.observability.MetricsContract.Label;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import static com.pppp.argusgate.core.observability.MetricsContract.HTTP_REQUEST_DURATION;
import static com.pppp.argusgate.core.observability.MetricsContract.HTTP_REQUESTS;
import static com.pppp.argusgate.core.observability.MetricsContract.HTTP_RETRIES;
import static com.pppp.argusgate.core.observability.MetricsContract.HTTP_UPSTREAM_ATTEMPTS;
import static com.pppp.argusgate.core.observability.MetricsContract.HTTP_UPSTREAM_DURATION;
import static com.pppp.argusgate.core.observability.MetricsContract.RATE_LIMIT_DECISIONS;

/** Hot-path request, attempt, retry and rate-limit recording. All failures are swallowed. */
final class RequestMetricsRecorder {

    private final MeterRegistry registry;

    RequestMetricsRecorder(MeterRegistry registry) {
        this.registry = registry;
    }

    void request(String route, String method, String status, String errorCode,
                 String outcome, long durationNanos) {
        try {
            String routeLabel = MetricLabels.route(route);
            String methodLabel = MetricLabels.method(method);
            registry.counter(HTTP_REQUESTS,
                    Label.ROUTE, routeLabel, Label.METHOD, methodLabel, Label.STATUS, status,
                    Label.ERROR_CODE, errorCode, Label.OUTCOME, outcome).increment();
            Timer.builder(HTTP_REQUEST_DURATION)
                    .tags(Label.ROUTE, routeLabel, Label.METHOD, methodLabel, Label.STATUS, status,
                            Label.OUTCOME, outcome)
                    .register(registry)
                    .record(durationNanos, TimeUnit.NANOSECONDS);
        } catch (RuntimeException ignored) {
            // Telemetry is best-effort; the response has already been decided.
        }
    }

    void upstreamAttempt(String route, String result, long durationNanos) {
        try {
            String routeLabel = MetricLabels.route(route);
            registry.counter(HTTP_UPSTREAM_ATTEMPTS, Label.ROUTE, routeLabel, Label.RESULT, result)
                    .increment();
            Timer.builder(HTTP_UPSTREAM_DURATION).tags(Label.ROUTE, routeLabel, Label.RESULT, result)
                    .register(registry)
                    .record(durationNanos, TimeUnit.NANOSECONDS);
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    void retry(String route, String reason) {
        try {
            registry.counter(HTTP_RETRIES, Label.ROUTE, MetricLabels.route(route), Label.REASON, reason)
                    .increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    void rateLimit(String route, String dimension, String outcome) {
        try {
            registry.counter(RATE_LIMIT_DECISIONS, Label.ROUTE, MetricLabels.route(route),
                    Label.DIMENSION, dimension.toLowerCase(Locale.ROOT), Label.OUTCOME, outcome).increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }
}
