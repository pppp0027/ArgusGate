package com.pppp.argusgate.core.observability.micrometer;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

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
 * Service-instance gauges and health counters derived from two independent state sources.
 * Each entry stores the configuration reference ({@code configured}), the last observed
 * directory lifecycle with its tombstone ({@code lifecycle}/{@code removed}), and a global config
 * version watermark. Meter presence is always derived from
 * {@code configured || liveDirectory}; the registered meter pair is only a registration cache.
 * Config reconciliation writes only {@code configured}, directory notifications write only
 * {@code lifecycle}/{@code removed}, and every event re-reconciles the derived meter state.
 * A single lock linearizes all state transitions, meter reconciliation and shutdown, so closing
 * waits for an in-flight transition and no meter is created once close returns.
 */
final class ServiceMetrics implements ServiceDirectory.Observer {

    private static final long NO_LIFECYCLE = 0;
    private static final long NO_CONFIG_VERSION = -1;

    private final MeterRegistry registry;
    private final ServiceDirectory directory;
    private final Object lock = new Object();
    private final Map<String, Entry> entries = new HashMap<>();
    private long appliedConfigVersion = NO_CONFIG_VERSION;
    private volatile boolean closed;

    ServiceMetrics(MeterRegistry registry, ServiceDirectory directory) {
        this.registry = registry;
        this.directory = directory;
    }

    /**
     * Applies suite-wide config references at {@code version}. Older versions are ignored as a
     * whole; replaying the already applied version re-runs reconciliation without changing any
     * state, so a transient meter failure can heal on replay. This method never touches the
     * directory lifecycle or its tombstone.
     */
    void configuredServicesChanged(long version, Set<String> services) {
        if (closed) {
            return;
        }
        synchronized (lock) {
            if (closed || version < appliedConfigVersion) {
                return;
            }
            appliedConfigVersion = version;
            for (String service : services) {
                Entry entry = entry(service);
                entry.configured = true;
                reconcile(service, entry);
            }
            Iterator<Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, Entry> current = iterator.next();
                if (services.contains(current.getKey())) {
                    continue;
                }
                Entry entry = current.getValue();
                entry.configured = false;
                reconcile(current.getKey(), entry);
                // A never-synced entry may be dropped, but only after its meters are confirmed
                // gone. Failed removals keep their cached references for the next attempt, and
                // tombstoned entries are always retained to reject late lifecycle notifications.
                if (entry.lifecycle == NO_LIFECYCLE && !entry.hasMeters()) {
                    iterator.remove();
                }
            }
        }
    }

    @Override
    public void instancesReplaced(String service, long lifecycle) {
        if (lifecycle <= NO_LIFECYCLE || closed) {
            return;
        }
        synchronized (lock) {
            if (closed) {
                return;
            }
            Entry entry = entry(service);
            if (lifecycle > entry.lifecycle) {
                entry.lifecycle = lifecycle;
                entry.removed = false;
            }
            // Duplicate, stale and tombstoned replacements do not change state, but they still
            // re-reconcile so a missing placeholder is rebuilt from the current configured flag.
            reconcile(service, entry);
        }
    }

    @Override
    public void serviceRemoved(String service, long lifecycle) {
        if (lifecycle <= NO_LIFECYCLE || closed) {
            return;
        }
        synchronized (lock) {
            if (closed) {
                return;
            }
            Entry entry = entry(service);
            if (lifecycle > entry.lifecycle) {
                // A removal may arrive before its replacement; the tombstone still has to be
                // recorded so the late replacement cannot resurrect real gauges.
                entry.lifecycle = lifecycle;
                entry.removed = true;
            } else if (lifecycle == entry.lifecycle && !entry.removed) {
                entry.removed = true;
            }
            // Duplicate and stale removals re-reconcile as well: a configured service keeps its
            // zero placeholder, an unconfigured one loses its meters.
            reconcile(service, entry);
        }
    }

    @Override
    public void healthEvent(InstanceHealthEvent event) {
        if (closed) {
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

    /** Linearizes shutdown with every state transition; no meter is created after this returns. */
    void close() {
        synchronized (lock) {
            closed = true;
        }
    }

    private Entry entry(String service) {
        return entries.computeIfAbsent(service, ignored -> new Entry());
    }

    /**
     * Applies the single invariant {@code meterPresent = configured || liveDirectory}. Meter
     * failures are isolated to the affected service: the state written before reconciliation
     * stays authoritative and the next config or directory event tries again.
     */
    private void reconcile(String service, Entry entry) {
        try {
            if (entry.configured || entry.liveDirectory()) {
                entry.ensure(registry, directory, service);
            } else {
                entry.remove(registry);
            }
        } catch (RuntimeException ignored) {
            // Best-effort telemetry.
        }
    }

    private static final class Entry {

        /** Latest applied config snapshot references this service. */
        private boolean configured;
        /** Last observed directory lifecycle; {@link #NO_LIFECYCLE} means never synced. */
        private long lifecycle;
        /** Tombstone for {@link #lifecycle}; only directory notifications write it. */
        private boolean removed;
        private Meter availableMeter;
        private Meter ejectedMeter;

        private boolean liveDirectory() {
            return lifecycle != NO_LIFECYCLE && !removed;
        }

        private boolean hasMeters() {
            return availableMeter != null || ejectedMeter != null;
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
                try {
                    remove(registry);
                } catch (RuntimeException ignored) {
                    // Registrations whose removal failed stay cached for the next attempt.
                }
                throw failure;
            }
        }

        /**
         * Removes the cached pair, clearing only references that were actually removed. A failed
         * removal keeps its reference so later events retry, and callers can distinguish
         * confirmed-absent meters from stale cache entries.
         */
        private void remove(MeterRegistry registry) {
            RuntimeException failure = null;
            if (availableMeter != null) {
                try {
                    registry.remove(availableMeter);
                    availableMeter = null;
                } catch (RuntimeException exception) {
                    failure = exception;
                }
            }
            if (ejectedMeter != null) {
                try {
                    registry.remove(ejectedMeter);
                    ejectedMeter = null;
                } catch (RuntimeException exception) {
                    if (failure == null) {
                        failure = exception;
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }
}
