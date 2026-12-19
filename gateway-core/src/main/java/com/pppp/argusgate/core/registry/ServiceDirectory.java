package com.pppp.argusgate.core.registry;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pppp.argusgate.core.observability.ObservationHandle;
import com.pppp.argusgate.core.resilience.AttemptOutcome;

/** Per-service discovery list, SWRR state and passive endpoint health. */
public final class ServiceDirectory {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceDirectory.class);

    /** Metric-only view of directory changes; implementations must not block selection. */
    public interface Observer {
        Observer NOOP = new Observer() { };

        default void instancesReplaced(String service, long lifecycle) { }

        default void serviceRemoved(String service, long lifecycle) { }

        default void healthEvent(InstanceHealthEvent event) { }
    }

    /** Immutable view of one service lifecycle captured at observer registration. */
    public record ServiceView(String service, long lifecycle) {

        public ServiceView {
            Objects.requireNonNull(service, "service");
            if (lifecycle <= 0) {
                throw new IllegalArgumentException("service lifecycle must be positive");
            }
        }
    }

    /** Atomic result of installing an observer together with the directory's current services. */
    public static final class Observation implements ObservationHandle {

        private final ObservationHandle registration;
        private final List<ServiceView> initialServices;

        private Observation(ObservationHandle registration, List<ServiceView> initialServices) {
            this.registration = registration;
            this.initialServices = initialServices;
        }

        public List<ServiceView> initialServices() {
            return initialServices;
        }

        @Override
        public void close() {
            registration.close();
        }
    }

    public enum InstanceState {
        AVAILABLE,
        EJECTED
    }

    private static final Comparator<UpstreamInstance> ORDER = Comparator.comparing(UpstreamInstance::instanceId)
            .thenComparingInt(ServiceDirectory::versionRank)
            .thenComparing(UpstreamInstance::serviceVersion,
                    Comparator.nullsFirst(Comparator.<String>naturalOrder()))
            .thenComparing(UpstreamInstance::host).thenComparingInt(UpstreamInstance::port)
            .thenComparing(UpstreamInstance::scheme).thenComparingDouble(UpstreamInstance::weight);

    private static int versionRank(UpstreamInstance instance) {
        return switch (instance.versionStatus()) {
            case VALID -> 0;
            case ABSENT -> 1;
            case INVALID -> 2;
        };
    }

    private static boolean sameVersion(UpstreamInstance left, UpstreamInstance right) {
        return left.versionStatus() == right.versionStatus()
                && Objects.equals(left.serviceVersion(), right.serviceVersion());
    }
    private final ConcurrentHashMap<String, Entry> services = new ConcurrentHashMap<>();
    private final InstanceHealthSettings healthSettings;
    private final Clock clock;
    private final AtomicReference<Observer> observer = new AtomicReference<>(Observer.NOOP);
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final AtomicLong nextLifecycle = new AtomicLong();
    private final DirectoryChangeSubscriptions instanceChanges = new DirectoryChangeSubscriptions();

    /**
     * Multi-subscriber invalidation, separate from the metric-only observer. Registration precedes
     * the initial wakeup; callbacks run outside directory locks and must only schedule/re-read.
     * Closing removes this subscription; an already running callback may finish.
     */
    public ObservationHandle onInstancesChanged(Runnable listener) {
        ObservationHandle handle;
        lifecycleLock.lock();
        try { handle = instanceChanges.add(listener); }
        finally { lifecycleLock.unlock(); }
        DirectoryChangeSubscriptions.notifyInitial(listener);
        return handle;
    }

    /**
     * Installs the single metric observer atomically with the current service lifecycles. The
     * observer is installed before the snapshot is read, so a replacement racing with registration
     * either is already visible in the snapshot or reaches the observer with its lifecycle.
     */
    public Observation observe(Observer observer) {
        Observer next = observer == null ? Observer.NOOP : observer;
        List<ServiceView> initial;
        lifecycleLock.lock();
        try {
            this.observer.set(next);
            initial = services.entrySet().stream()
                    .map(entry -> new ServiceView(entry.getKey(), entry.getValue().lifecycle()))
                    .toList();
        } catch (RuntimeException | Error failure) {
            this.observer.compareAndSet(next, Observer.NOOP);
            throw failure;
        } finally {
            lifecycleLock.unlock();
        }
        return new Observation(() -> this.observer.compareAndSet(next, Observer.NOOP), initial);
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
        long lifecycle;
        lifecycleLock.lock();
        try {
            long[] assigned = new long[1];
            services.compute(service, (name, current) -> {
                Entry entry = current == null ? new Entry(nextLifecycle.incrementAndGet()) : current;
                entry.replace(selectable);
                assigned[0] = entry.lifecycle();
                return entry;
            });
            lifecycle = assigned[0];
        } finally {
            lifecycleLock.unlock();
        }
        notifyObserver(() -> observer.get().instancesReplaced(service, lifecycle));
        instanceChanges.changed();
    }

    public List<UpstreamInstance> instances(String service) {
        Entry entry = services.get(service);
        return entry == null ? List.of() : entry.instances;
    }

    public record InstanceView(UpstreamInstance instance, InstanceHealthState.Snapshot health) { }

    public record InstancePage(int total, List<InstanceView> instances) { }

    /** Read membership and passive health together, without selecting or reserving a probe. */
    public InstancePage snapshot(String service, long offset, int limit) {
        Entry entry = services.get(service);
        return entry == null ? new InstancePage(0, List.of()) : entry.snapshot(offset, limit, clock.instant());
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
        return selectForAttempt(service, excludedInstanceIds, now, allowProbe,
                instance -> "http".equals(instance.scheme()) || "https".equals(instance.scheme()));
    }

    public Optional<InstanceSelection> selectForAttempt(String service, Set<String> excludedInstanceIds,
            Instant now, boolean allowProbe, Predicate<UpstreamInstance> protocol) {
        return selectForAttempt(service, excludedInstanceIds, now, allowProbe, protocol, null, null);
    }

    /** Check the preferred and optional fallback pools against one directory generation. */
    public Optional<InstanceSelection> selectForAttempt(String service, Set<String> excludedInstanceIds,
            Instant now, boolean allowProbe, Predicate<UpstreamInstance> protocol,
            String preferredVersion, String fallbackVersion) {
        Entry entry = services.get(service);
        if (entry == null) {
            return Optional.empty();
        }
        return entry.selectForAttempt(excludedInstanceIds == null ? Set.of() : excludedInstanceIds,
                now, allowProbe, protocol, preferredVersion, fallbackVersion);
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
        Entry removed;
        lifecycleLock.lock();
        try {
            removed = services.remove(service);
        } finally {
            lifecycleLock.unlock();
        }
        if (removed != null) {
            removed.retire();
            long lifecycle = removed.lifecycle();
            notifyObserver(() -> observer.get().serviceRemoved(service, lifecycle));
            instanceChanges.changed();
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
        private final long lifecycle;
        private volatile List<UpstreamInstance> instances = List.of();
        private final SmoothWeightedRoundRobin selector = new SmoothWeightedRoundRobin();
        private final Map<InstanceKey, InstanceHealthState> health = new HashMap<>();

        private Entry(long lifecycle) {
            this.lifecycle = lifecycle;
        }

        private long lifecycle() {
            return lifecycle;
        }

        private synchronized void replace(List<UpstreamInstance> latest) {
            Map<String, UpstreamInstance> previousById = new HashMap<>();
            for (UpstreamInstance instance : instances) {
                previousById.put(instance.instanceId(), instance);
            }
            for (UpstreamInstance instance : latest) {
                UpstreamInstance previous = previousById.get(instance.instanceId());
                if (previous != null && (!sameVersion(previous, instance)
                        || "dubbo".equals(previous.scheme()) != "dubbo".equals(instance.scheme()))) {
                    selector.reset(instance.instanceId());
                }
            }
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
                if (!("http".equals(instance.scheme()) || "https".equals(instance.scheme()))) {
                    return false;
                }
                InstanceHealthState state = health.get(InstanceKey.of(instance));
                return state == null || state.ejectedUntil() == null;
            });
        }

        private synchronized InstancePage snapshot(long offset, int limit, Instant now) {
            if (offset >= instances.size() || limit == 0) {
                return new InstancePage(instances.size(), List.of());
            }
            int from = Math.toIntExact(offset);
            int to = from + Math.min(limit, instances.size() - from);
            return new InstancePage(instances.size(), instances.subList(from, to).stream()
                    .map(instance -> new InstanceView(instance, health.get(InstanceKey.of(instance)).snapshot(now)))
                    .toList());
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
                boolean allowProbe, Predicate<UpstreamInstance> protocol,
                String preferredVersion, String fallbackVersion) {
            var selected = selectPool(excluded, now, allowProbe, protocol, preferredVersion);
            return selected.isPresent() || fallbackVersion == null ? selected
                    : selectPool(excluded, now, allowProbe, protocol, fallbackVersion);
        }

        private Optional<InstanceSelection> selectPool(Set<String> excluded, Instant now,
                boolean allowProbe, Predicate<UpstreamInstance> protocol, String version) {
            var pool = version == null ? protocol : protocol.and(instance -> instance.hasServiceVersion(version));
            InstanceSelection probe = allowProbe ? selectProbe(excluded, now, pool) : null;
            if (probe != null) {
                return Optional.of(probe);
            }
            var eligible = pool.and(instance -> !excluded.contains(instance.instanceId())
                    && health.get(InstanceKey.of(instance)).ejectedUntil() == null);
            Optional<UpstreamInstance> selected = version == null
                    ? selector.select(eligible) : selector.selectVersioned(eligible);
            return selected.map(instance -> health.get(InstanceKey.of(instance)).select(instance));
        }

        private InstanceSelection selectProbe(Set<String> excluded, Instant now,
                                              Predicate<UpstreamInstance> protocol) {
            UpstreamInstance chosen = null;
            InstanceHealthState chosenState = null;
            Instant earliest = null;
            for (UpstreamInstance instance : instances) {
                if (excluded.contains(instance.instanceId()) || !protocol.test(instance)) {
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
