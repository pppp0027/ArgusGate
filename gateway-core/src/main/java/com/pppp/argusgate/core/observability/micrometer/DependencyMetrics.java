package com.pppp.argusgate.core.observability.micrometer;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.pppp.argusgate.core.dependency.Dependency;
import com.pppp.argusgate.core.dependency.DependencyEvent;
import com.pppp.argusgate.core.dependency.DependencyState;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.observability.MetricsContract.Label;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import static com.pppp.argusgate.core.observability.MetricsContract.DEPENDENCY_EVENTS;
import static com.pppp.argusgate.core.observability.MetricsContract.DEPENDENCY_STATE;

/** Dependency state gauges and transition/event counters; gauges read the cached state only. */
final class DependencyMetrics implements Consumer<DependencyEvent> {

    private final MeterRegistry registry;
    private final BooleanSupplier closed;

    DependencyMetrics(MeterRegistry registry, DependencyStateRegistry dependencies, BooleanSupplier closed) {
        this.registry = registry;
        this.closed = closed;
        for (Dependency dependency : Dependency.values()) {
            for (DependencyState state : DependencyState.values()) {
                Gauge.builder(DEPENDENCY_STATE, dependencies,
                                value -> value.status(dependency).state() == state ? 1.0 : 0.0)
                        .tags(Label.DEPENDENCY, dependency.label(), Label.STATE, state.label())
                        .register(registry);
            }
        }
    }

    @Override
    public void accept(DependencyEvent event) {
        if (closed.getAsBoolean()) {
            return;
        }
        try {
            registry.counter(DEPENDENCY_EVENTS, Label.DEPENDENCY, event.dependency().label(),
                    Label.EVENT, event.event(), Label.RESULT, event.result()).increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }
}
