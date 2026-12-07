package com.pppp.argusgate.core.registry;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pppp.argusgate.core.resilience.AttemptOutcome;

/** Per-service discovery list, SWRR state and passive endpoint health. */
public final class ServiceDirectory {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceDirectory.class);

    /** Metric-only view of directory changes; implementations must not block selection. */
    public interface Observer {
        Observer NOOP = new Observer() { };

        default void instancesReplaced(String service) { }

        default void serviceRemoved(String service) { }

        default void healthEvent(InstanceHealthEvent event) { }
    }

    public enum InstanceState {
        AVAILABLE,
        EJECTED
    }

    private static final Comparator<UpstreamInstance> ORDER = Comparator.comparing(UpstreamInstance::instanceId)
            .thenComparing(UpstreamInstance::host).thenComparingInt(UpstreamInstance::port)
            .thenComparing(UpstreamInstance::scheme).thenComparingDouble(UpstreamInstance::weight);
    private final ConcurrentHashMap<String, Entry> services = new ConcurrentHashMap<>();
    private final InstanceHealthSettings healthSettings;
    private final Clock clock;
    private final AtomicReference<Observer> observer = new AtomicReference<>(Observer.NOOP);

    /** Installs the single metric observer; the returned handle clears it only while still current. */
    public Runnable observer(Observer observer) {
        Observer next = observer == null ? Observer.NOOP : observer;
        this.observer.set(next);
        return () -> this.observer.compareAndSet(next, Observer.NOOP);
    }

    public ServiceDirectory() {
        this(InstanceHealthSettings.DEFAULTS, Clock.systemUTC());
    }

    public ServiceDirectory(InstanceHealthSettings healthSettings, Clock clock) {
        if (healthSettings == null || clock == null) {
            throw new IllegalArgumentException("instance health settings and clock must not be null");
        }
        this.healthSettings = healthSettings;
        this.clock = clock;
    }

    public void replace(String service, List<UpstreamInstance> instances) {
        if (service == null || !service.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("discovery service name is invalid");
        }
        if (instances == null) {
            throw new IllegalArgumentException("discovery instance list must not be null");
        }
        Set<String> ids = new HashSet<>();
        List<UpstreamInstance> selectable = instances.stream()
                .filter(instance -> instance != null && service.equals(instance.serviceName()) && instance.selectable())
                .sorted(ORDER).filter(instance -> ids.add(instance.instanceId())).toList();
        if (selectable.size() != instances.size()) {
            LOG.warn("discovery instances filtered rejectedCount={}", instances.size() - selectable.size());
        }
        services.compute(service, (name, current) -> {
            Entry entry = current == null ? new Entry() : current;
            entry.replace(selectable);
            return entry;
        });
        notifyObserver(() -> observer.get().instancesReplaced(service));
    }

    public List<UpstreamInstance> instances(String service) {
        Entry entry = services.get(service);
        return entry == null ? List.of() : entry.instances;
    }

    /** Non-probe selection kept for callers that do not run resilience orchestration. */
    public Optional<UpstreamInstance> select(String service) {
        Entry entry = services.get(service);
        return entry == null ? Optional.empty() : entry.selectHealthy();
    }

    /**
     * Selects for one attempt: a recovery probe first (earliest expired ejection, one per request),
     * otherwise a healthy SWRR instance that was not already tried by this request.
     */
    public Optional<InstanceSelection> selectForAttempt(String service, Set<String> excludedInstanceIds,
                                                        Instant now) {
        return selectForAttempt(service, excludedInstanceIds, now, true);
    }

    public Optional<InstanceSelection> selectForAttempt(String service, Set<String> excludedInstanceIds,
                                                        Instant now, boolean allowProbe) {
        Entry entry = services.get(service);
        return entry == null ? Optional.empty()
                : entry.selectForAttempt(excludedInstanceIds == null ? Set.of() : excludedInstanceIds, now, allowProbe);
    }

    public void recordAttempt(InstanceSelection selection, AttemptOutcome outcome) {
        if (selection == null || selection.health() == null) {
            return;
        }
        AtomicReference<InstanceHealthEvent> event = new AtomicReference<>();
        services.computeIfPresent(selection.instance().serviceName(), (service, entry) -> {
            entry.record(selection, outcome, clock.instant(), healthSettings).ifPresent(event::set);
            return entry;
        });
        InstanceHealthEvent recorded = event.get();
        if (recorded != null) {
            logHealthEvent(recorded);
            notifyObserver(() -> observer.get().healthEvent(recorded));
        }
    }

    public void releaseAttempt(InstanceSelection selection) {
        recordAttempt(selection, AttemptOutcome.NOT_RECORDED);
    }

    public void remove(String service) {
        Entry removed = services.remove(service);
        if (removed != null) {
            removed.retire();
            notifyObserver(() -> observer.get().serviceRemoved(service));
        }
    }

    /** Live count for the service-instance gauge; never touches the network. */
    public int instanceCount(String service, InstanceState state) {
        Entry entry = services.get(service);
        return entry == null ? 0 : entry.count(state == InstanceState.EJECTED);
    }

    private static void notifyObserver(Runnable notification) {
        try {
            notification.run();
        } catch (RuntimeException exception) {
            // Metrics and health must never change discovery or selection behavior.
        }
    }

    private static void logHealthEvent(InstanceHealthEvent event) {
        LOG.info("instance health changed service={} instanceId={} state={} reason={} nextProbeAt={}",
                event.key().serviceName(), event.key().instanceId(),
                event.kind() == InstanceHealthEvent.Kind.EJECTED ? "ejected" : "recovered",
                event.reason(), event.nextProbeAt() == null ? "-" : event.nextProbeAt());
    }

    private static final class Entry {
        private volatile List<UpstreamInstance> instances = List.of();
        private final SmoothWeightedRoundRobin selector = new SmoothWeightedRoundRobin();
        private final Map<InstanceKey, InstanceHealthState> health = new HashMap<>();

        private synchronized void replace(List<UpstreamInstance> latest) {
            Map<InstanceKey, InstanceHealthState> next = new HashMap<>();
            for (UpstreamInstance instance : latest) {
                InstanceKey key = InstanceKey.of(instance);
                InstanceHealthState state = health.get(key);
                next.put(key, state == null ? new InstanceHealthState(key) : state);
            }
            health.forEach((key, state) -> {
                if (!next.containsKey(key)) {
                    state.retire();
                }
            });
            health.clear();
            health.putAll(next);
            selector.update(latest);
            instances = latest;
        }

        private synchronized Optional<InstanceHealthEvent> record(InstanceSelection selection, AttemptOutcome outcome,
                                                                   Instant now, InstanceHealthSettings settings) {
            if (health.get(InstanceKey.of(selection.instance())) != selection.health()) {
                return Optional.empty();
            }
            return selection.record(outcome, now, settings);
        }

        private synchronized void retire() {
            health.values().forEach(InstanceHealthState::retire);
            health.clear();
            instances = List.of();
            selector.update(List.of());
        }

        private synchronized Optional<UpstreamInstance> selectHealthy() {
            return selector.select(instance -> {
                InstanceHealthState state = health.get(InstanceKey.of(instance));
                return state == null || state.ejectedUntil() == null;
            });
        }

        private synchronized int count(boolean ejected) {
            int count = 0;
            for (UpstreamInstance instance : instances) {
                InstanceHealthState state = health.get(InstanceKey.of(instance));
                boolean isEjected = state != null && state.ejectedUntil() != null;
                if (isEjected == ejected) {
                    count++;
                }
            }
            return count;
        }

        private synchronized Optional<InstanceSelection> selectForAttempt(Set<String> excluded, Instant now,
                                                                          boolean allowProbe) {
            InstanceSelection probe = allowProbe ? selectProbe(excluded, now) : null;
            if (probe != null) {
                return Optional.of(probe);
            }
            Optional<UpstreamInstance> selected = selector.select(instance -> {
                if (excluded.contains(instance.instanceId())) {
                    return false;
                }
                InstanceHealthState state = health.get(InstanceKey.of(instance));
                return state == null || state.ejectedUntil() == null;
            });
            return selected.map(instance -> health.get(InstanceKey.of(instance)).select(instance));
        }

        private InstanceSelection selectProbe(Set<String> excluded, Instant now) {
            UpstreamInstance chosen = null;
            InstanceHealthState chosenState = null;
            Instant earliest = null;
            for (UpstreamInstance instance : instances) {
                if (excluded.contains(instance.instanceId())) {
                    continue;
                }
                InstanceHealthState state = health.get(InstanceKey.of(instance));
                if (state == null || !state.isProbeEligible(now)) {
                    continue;
                }
                Instant until = state.ejectedUntil();
                if (chosen == null || until.isBefore(earliest)
                        || (until.equals(earliest) && instance.instanceId().compareTo(chosen.instanceId()) < 0)) {
                    chosen = instance;
                    chosenState = state;
                    earliest = until;
                }
            }
            return chosen == null ? null : chosenState.claimProbe(chosen, now);
        }
    }
}
