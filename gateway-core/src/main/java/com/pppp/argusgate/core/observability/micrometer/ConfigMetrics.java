package com.pppp.argusgate.core.observability.micrometer;

import java.util.Locale;
import java.util.function.BooleanSupplier;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.observability.MetricsContract.Label;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_API_KEYS;
import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_LAST_SUCCESS_TIMESTAMP;
import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_ROUTES;
import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_UPDATES;
import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_VERSION;

/** Config version/count gauges and update outcomes. The gauges read the live snapshot. */
final class ConfigMetrics implements GatewayConfigStore.UpdateListener {

    private final MeterRegistry registry;
    private final BooleanSupplier closed;

    ConfigMetrics(MeterRegistry registry, GatewayConfigStore configStore, BooleanSupplier closed) {
        this.registry = registry;
        this.closed = closed;
        String source = configStore.current().origin().source().toLowerCase(Locale.ROOT);
        Gauge.builder(CONFIG_VERSION, configStore, store -> store.current().version())
                .tags(Label.SOURCE, source).register(registry);
        Gauge.builder(CONFIG_ROUTES, configStore, store -> store.current().routeCount())
                .register(registry);
        Gauge.builder(CONFIG_API_KEYS, configStore, store -> store.current().keyCount())
                .register(registry);
        Gauge.builder(CONFIG_LAST_SUCCESS_TIMESTAMP, configStore,
                        store -> store.current().loadedAt().toEpochMilli() / 1000.0)
                .tags(Label.SOURCE, source).register(registry);
    }

    @Override
    public void update(String source, boolean success) {
        if (closed.getAsBoolean()) {
            return;
        }
        try {
            registry.counter(CONFIG_UPDATES, Label.SOURCE, source.toLowerCase(Locale.ROOT),
                    Label.RESULT, success ? "success" : "failure").increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }
}
