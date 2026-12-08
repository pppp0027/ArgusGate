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
 * Placeholders for configured services that have not synced yet are reconciled from published
 * config snapshots; directory-backed gauges remain owned by directory lifecycles. Removed
 * services keep a tombstone so a late replacement notification for the old lifecycle cannot
 * re-create a gauge or delete a newer lifecycle's gauge.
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
     * Reconciles placeholders with the services referenced by the published config. Only
     * placeholder entries are touched here: services that already have a directory lifecycle keep
     * their gauges until the directory removal notification retires them.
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

    /** Registers a zero-valued gauge for a configured service that has not synced yet. */
    void ensurePlaceholder(String service) {
        if (closed.getAsBoolean()) {
            return;
        }
        try {
            meters.compute(service, (name, current) -> {
                if (closed.getAsBoolean()) {
                    return current;
                }
                Meters next = current == null ? new Meters(NO_LIFECYCLE, false) : current;
                if (next.lifecycle == NO_LIFECYCLE || !next.removed) {
                    next.ensure(registry, directory, name);
                }
                return next;
            });
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    private void removePlaceholder(String service) {
        try {
            meters.compute(service, (name, current) -> {
                if (closed.getAsBoolean() || current == null || current.lifecycle != NO_LIFECYCLE) {
                    return current;
                }
                current.remove(registry);
                return null;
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
                Meters next = current == null ? new Meters(NO_LIFECYCLE, false) : current;
                if (lifecycle < next.lifecycle) {
                    return next;
                }
                if (lifecycle == next.lifecycle) {
                    if (next.removed) {
                        return next;
                    }
                } else {
                    next.lifecycle = lifecycle;
                    next.removed = false;
                }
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
                if (current == null) {
                    return new Meters(lifecycle, true);
                }
                if (lifecycle < current.lifecycle) {
                    return current;
                }
                current.remove(registry);
                if (lifecycle > current.lifecycle) {
                    current.lifecycle = lifecycle;
                }
                current.removed = true;
                return current;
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

        private long lifecycle;
        private boolean removed;
        private Meter availableMeter;
        private Meter ejectedMeter;

        private Meters(long lifecycle, boolean removed) {
            this.lifecycle = lifecycle;
            this.removed = removed;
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
