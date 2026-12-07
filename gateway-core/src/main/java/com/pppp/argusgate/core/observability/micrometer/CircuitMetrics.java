package com.pppp.argusgate.core.observability.micrometer;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import com.pppp.argusgate.core.observability.MetricLabels;
import com.pppp.argusgate.core.observability.MetricsContract.Label;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.CircuitState;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;

import static com.pppp.argusgate.core.observability.MetricsContract.CIRCUIT_REJECTIONS;
import static com.pppp.argusgate.core.observability.MetricsContract.CIRCUIT_STATE;
import static com.pppp.argusgate.core.observability.MetricsContract.CIRCUIT_TRANSITIONS;

/**
 * Circuit gauges and counters driven by lifecycle-tagged registry events. Route entries are
 * retained as tombstones after removal so a late event from the old lifecycle can never
 * re-create or delete a newer lifecycle's gauge.
 */
final class CircuitMetrics implements CircuitBreakerRegistry.Observer {

    private final MeterRegistry registry;
    private final BooleanSupplier closed;
    private final ConcurrentHashMap<String, Meters> meters = new ConcurrentHashMap<>();

    CircuitMetrics(MeterRegistry registry, BooleanSupplier closed) {
        this.registry = registry;
        this.closed = closed;
    }

    void applyInitial(CircuitBreakerRegistry.StateView view) {
        applyState(view);
    }

    @Override
    public void registered(CircuitBreakerRegistry.StateView view) {
        applyState(view);
    }

    @Override
    public void transitioned(CircuitBreakerRegistry.StateView view, CircuitState from, String reason) {
        if (closed.getAsBoolean()) {
            return;
        }
        try {
            registry.counter(CIRCUIT_TRANSITIONS, Label.ROUTE, MetricLabels.route(view.routeId()),
                    Label.FROM_STATE, from.logValue(), Label.TO_STATE, view.state().logValue(),
                    Label.REASON, reason).increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
        applyState(view);
    }

    @Override
    public void rejected(String routeId, long lifecycle, CircuitState state) {
        if (closed.getAsBoolean()) {
            return;
        }
        try {
            registry.counter(CIRCUIT_REJECTIONS, Label.ROUTE, MetricLabels.route(routeId),
                    Label.STATE, state.logValue()).increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    @Override
    public void removed(String routeId, long lifecycle) {
        if (closed.getAsBoolean()) {
            return;
        }
        try {
            meters.compute(routeId, (route, current) -> {
                if (closed.getAsBoolean()) {
                    return current;
                }
                if (current == null) {
                    return new Meters(lifecycle, true);
                }
                if (lifecycle < current.lifecycle) {
                    return current;
                }
                current.remove(registry);
                if (lifecycle > current.lifecycle) {
                    return new Meters(lifecycle, true);
                }
                current.removed = true;
                return current;
            });
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    private void applyState(CircuitBreakerRegistry.StateView view) {
        if (closed.getAsBoolean()) {
            return;
        }
        try {
            meters.compute(view.routeId(), (route, current) -> {
                if (closed.getAsBoolean()) {
                    return current;
                }
                Meters next = current;
                if (next == null || view.lifecycle() > next.lifecycle) {
                    if (next != null) {
                        next.remove(registry);
                    }
                    next = Meters.create(registry, route, view.lifecycle());
                } else if (view.lifecycle() < next.lifecycle || next.removed) {
                    return next;
                }
                if (view.generation() >= next.generation) {
                    next.generation = view.generation();
                    next.state.set(view.state());
                }
                return next;
            });
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    private static final class Meters {

        private final long lifecycle;
        private final AtomicReference<CircuitState> state = new AtomicReference<>(CircuitState.CLOSED);
        private long generation = -1;
        private boolean removed;
        private Meter closedMeter;
        private Meter openMeter;
        private Meter halfOpenMeter;

        private Meters(long lifecycle, boolean removed) {
            this.lifecycle = lifecycle;
            this.removed = removed;
        }

        private static Meters create(MeterRegistry registry, String routeId, long lifecycle) {
            Meters meters = new Meters(lifecycle, false);
            String routeLabel = MetricLabels.route(routeId);
            try {
                meters.closedMeter = Gauge.builder(CIRCUIT_STATE, meters.state,
                                value -> value.get() == CircuitState.CLOSED ? 1.0 : 0.0)
                        .tags(Label.ROUTE, routeLabel, Label.STATE, CircuitState.CLOSED.logValue())
                        .register(registry);
                meters.openMeter = Gauge.builder(CIRCUIT_STATE, meters.state,
                                value -> value.get() == CircuitState.OPEN ? 1.0 : 0.0)
                        .tags(Label.ROUTE, routeLabel, Label.STATE, CircuitState.OPEN.logValue())
                        .register(registry);
                meters.halfOpenMeter = Gauge.builder(CIRCUIT_STATE, meters.state,
                                value -> value.get() == CircuitState.HALF_OPEN ? 1.0 : 0.0)
                        .tags(Label.ROUTE, routeLabel, Label.STATE, CircuitState.HALF_OPEN.logValue())
                        .register(registry);
                return meters;
            } catch (RuntimeException failure) {
                meters.remove(registry);
                throw failure;
            }
        }

        private void remove(MeterRegistry registry) {
            remove(registry, closedMeter);
            closedMeter = null;
            remove(registry, openMeter);
            openMeter = null;
            remove(registry, halfOpenMeter);
            halfOpenMeter = null;
        }

        private static void remove(MeterRegistry registry, Meter meter) {
            if (meter != null) {
                registry.remove(meter);
            }
        }
    }
}
