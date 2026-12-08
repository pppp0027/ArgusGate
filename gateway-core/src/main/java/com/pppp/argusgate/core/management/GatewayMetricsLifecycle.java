package com.pppp.argusgate.core.management;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.observability.micrometer.MicrometerGatewayMetrics;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Spring-owned lifecycle for the optional metrics adapter. The hot-path {@link GatewayMetrics}
 * boundary stays free of close semantics: without a registry this lifecycle has nothing to
 * destroy, and with one it closes the adapter and unregisters its observers. Closing is
 * idempotent and never fails context shutdown.
 */
final class GatewayMetricsLifecycle implements AutoCloseable {

    private final GatewayMetrics metrics;
    private final MicrometerGatewayMetrics adapter;

    private GatewayMetricsLifecycle(GatewayMetrics metrics, MicrometerGatewayMetrics adapter) {
        this.metrics = metrics;
        this.adapter = adapter;
    }

    static GatewayMetricsLifecycle noop() {
        return new GatewayMetricsLifecycle(GatewayMetrics.NOOP, null);
    }

    static GatewayMetricsLifecycle micrometer(MeterRegistry registry, GatewayConfigStore configStore,
                                              ServiceDirectory directory, CircuitBreakerRegistry circuits,
                                              DependencyStateRegistry dependencies) {
        MicrometerGatewayMetrics adapter = new MicrometerGatewayMetrics(
                registry, configStore, directory, circuits, dependencies);
        return new GatewayMetricsLifecycle(adapter, adapter);
    }

    GatewayMetrics metrics() {
        return metrics;
    }

    @Override
    public void close() {
        if (adapter == null) {
            return;
        }
        try {
            adapter.close();
        } catch (RuntimeException ignored) {
            // Telemetry shutdown must not fail the Spring context.
        }
    }
}
