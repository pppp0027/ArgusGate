package com.pppp.argusgate.core.observability.micrometer;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import com.pppp.argusgate.core.observability.MetricLabels;
import com.pppp.argusgate.core.observability.MetricsContract.Label;
import com.pppp.argusgate.core.registry.InstanceHealthEvent;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;

import static com.pppp.argusgate.core.observability.MetricsContract.INSTANCE_HEALTH_EVENTS;
import static com.pppp.argusgate.core.observability.MetricsContract.SERVICE_INSTANCES;

/**
 * Service-instance gauges and health counters driven by lifecycle-tagged directory events.
 * Each entry keeps two independently written states: {@code lifecycle}/{@code removed} are the
 * directory lifecycle and its tombstone, while the registered meter pair expresses placeholder
 * or real gauge presence. Config reconciliation only creates or removes the meter pair and never
 * mutates the lifecycle tombstone; directory notifications never delete a placeholder restored
 * over an already-tombstoned lifecycle. A new lifecycle takes over the same meter pair, and a
 * tombstone only rejects late notifications for retired lifecycles.
 */
final class ServiceMetrics implements ServiceDirectory.Observer {

    private static final long NO_LIFECYCLE = 0;

    private final MeterRegistry registry;
    private final ServiceDirectory directory;
    private final BooleanSupplier closed;
    private final ConcurrentHashMap<String, Meters> meters = new ConcurrentHashMap<>();

    ServiceMetrics(MeterRegistry registry, ServiceDirectory directory, BooleanSupplier closed) {
        this.registry = registry;
        this.directory = directory;
        this.closed = closed;
    }

    void applyInitial(ServiceDirectory.ServiceView view) {
        instancesReplaced(view.service(), view.lifecycle());
    }

    /**
     * Reconciles placeholders with the services referenced by the published config. Only the
     * meter pair is touched here: a service with a live directory lifecycle keeps its real
     * gauges, while a tombstoned service regains a zero-valued placeholder.
     */
    void configuredServicesChanged(Set<String> services) {
        if (closed.getAsBoolean()) {
            return;
        }
        for (String service : services) {
            ensurePlaceholder(service);
        }
        for (String service : meters.keySet()) {
            if (!services.contains(service)) {
                removePlaceholder(service);
            }
        }
    }

    /** Registers the gauge pair for a configured service and leaves a live lifecycle untouched. */
    void ensurePlaceholder(String service) {
        if (closed.getAsBoolean()) {
            return;
        }
        try {
            meters.compute(service, (name, current) -> {
                if (closed.getAsBoolean()) {
                    return current;
                }
                Meters next = current == null ? new Meters() : current;
                next.ensure(registry, directory, name);
                return next;
            });
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    /**
     * Removes the placeholder when the service is no longer configured. A live directory
     * lifecycle keeps its gauge pair; a tombstoned entry loses its meters but stays as a
     * tombstone, and a never-synced entry is dropped entirely.
     */
    private void removePlaceholder(String service) {
        try {
            meters.compute(service, (name, current) -> {
                if (closed.getAsBoolean() || current == null || current.liveDirectory()) {
                    return current;
                }
                current.remove(registry);
                return current.lifecycle == NO_LIFECYCLE ? null : current;
            });
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    @Override
    public void instancesReplaced(String service, long lifecycle) {
        if (closed.getAsBoolean()) {
            return;
        }
        try {
            meters.compute(service, (name, current) -> {
                if (closed.getAsBoolean()) {
                    return current;
                }
                Meters next = current == null ? new Meters() : current;
                if (lifecycle < next.lifecycle) {
                    return next;
                }
                if (lifecycle == next.lifecycle && next.removed) {
                    return next;
                }
                next.lifecycle = lifecycle;
                next.removed = false;
                next.ensure(registry, directory, name);
                return next;
            });
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    @Override
    public void serviceRemoved(String service, long lifecycle) {
        if (closed.getAsBoolean()) {
            return;
        }
        try {
            meters.compute(service, (name, current) -> {
                if (closed.getAsBoolean()) {
                    return current;
                }
                Meters next = current == null ? new Meters() : current;
                if (lifecycle < next.lifecycle) {
                    return next;
                }
                if (lifecycle == next.lifecycle && next.removed) {
                    // Duplicate or late removal: a placeholder restored after the tombstone stays.
                    return next;
                }
                next.lifecycle = lifecycle;
                next.removed = true;
                next.remove(registry);
                return next;
            });
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    @Override
    public void healthEvent(InstanceHealthEvent event) {
        if (closed.getAsBoolean()) {
            return;
        }
        try {
            registry.counter(INSTANCE_HEALTH_EVENTS, Label.SERVICE,
                    MetricLabels.service(event.key().serviceName()),
                    Label.EVENT, event.kind() == InstanceHealthEvent.Kind.EJECTED ? "ejected" : "recovered",
                    Label.REASON, event.reason()).increment();
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    private static final class Meters {

        /** Last observed directory lifecycle; {@link #NO_LIFECYCLE} means the service never synced. */
        private long lifecycle;
        /** Set once that lifecycle was removed; only directory notifications write this tombstone. */
        private boolean removed;
        private Meter availableMeter;
        private Meter ejectedMeter;

        private boolean liveDirectory() {
            return lifecycle != NO_LIFECYCLE && !removed;
        }

        private void ensure(MeterRegistry registry, ServiceDirectory directory, String service) {
            String serviceLabel = MetricLabels.service(service);
            try {
                if (availableMeter == null) {
                    availableMeter = Gauge.builder(SERVICE_INSTANCES, directory,
                                    current -> current.instanceCount(service, ServiceDirectory.InstanceState.AVAILABLE))
                            .tags(Label.SERVICE, serviceLabel, Label.STATE, "available")
                            .register(registry);
                }
                if (ejectedMeter == null) {
                    ejectedMeter = Gauge.builder(SERVICE_INSTANCES, directory,
                                    current -> current.instanceCount(service, ServiceDirectory.InstanceState.EJECTED))
                            .tags(Label.SERVICE, serviceLabel, Label.STATE, "ejected")
                            .register(registry);
                }
            } catch (RuntimeException failure) {
                remove(registry);
                throw failure;
            }
        }

        private void remove(MeterRegistry registry) {
            if (availableMeter != null) {
                registry.remove(availableMeter);
                availableMeter = null;
            }
            if (ejectedMeter != null) {
                registry.remove(ejectedMeter);
                ejectedMeter = null;
            }
        }
    }
}
