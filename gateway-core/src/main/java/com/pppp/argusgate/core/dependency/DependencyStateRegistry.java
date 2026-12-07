package com.pppp.argusgate.core.dependency;

import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cached dependency status shared by health checks and metrics. Updates come from connection
 * and subscription owners; nothing here performs network I/O, so probes cannot amplify load.
 */
public final class DependencyStateRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(DependencyStateRegistry.class);
    private final ConcurrentHashMap<Dependency, DependencyStatus> statuses = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Consumer<DependencyEvent>> listeners = new CopyOnWriteArrayList<>();

    public DependencyStateRegistry() {
        for (Dependency dependency : Dependency.values()) {
            statuses.put(dependency, new DependencyStatus(dependency, DependencyState.DISABLED, false, null));
        }
    }

    public void configure(Dependency dependency, boolean enabled) {
        Objects.requireNonNull(dependency, "dependency");
        statuses.put(dependency, new DependencyStatus(dependency,
                enabled ? DependencyState.DOWN : DependencyState.DISABLED, enabled, null));
    }

    public boolean enabled(Dependency dependency) {
        DependencyStatus status = statuses.get(Objects.requireNonNull(dependency, "dependency"));
        return status != null && status.enabled();
    }

    public DependencyStatus status(Dependency dependency) {
        return statuses.get(Objects.requireNonNull(dependency, "dependency"));
    }

    /** Stable, unmodifiable snapshot in {@link Dependency} declaration order. */
    public Map<Dependency, DependencyStatus> snapshot() {
        EnumMap<Dependency, DependencyStatus> copy = new EnumMap<>(Dependency.class);
        for (Dependency dependency : Dependency.values()) {
            DependencyStatus status = statuses.get(dependency);
            if (status != null) {
                copy.put(dependency, status);
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Updates a cached state without touching the dependency. A listener is notified only on
     * connection-shaped transitions, and listener failures are isolated from the owner thread.
     */
    public void update(Dependency dependency, DependencyState state, Instant lastSuccess) {
        Objects.requireNonNull(dependency, "dependency");
        Objects.requireNonNull(state, "state");
        DependencyStatus previous = statuses.get(dependency);
        if (previous == null || !previous.enabled()) {
            return;
        }
        Instant success = lastSuccess == null ? previous.lastSuccess() : lastSuccess;
        DependencyStatus next = new DependencyStatus(dependency, state, true, success);
        statuses.put(dependency, next);
        DependencyEvent event = transitionEvent(dependency, previous.state(), state);
        if (event != null) {
            emit(event);
        }
    }

    public void recordEvent(Dependency dependency, String event, String result) {
        if (enabled(dependency)) {
            emit(new DependencyEvent(dependency, event, result));
        }
    }

    /** Registers a metric sink; the initial state is already available through {@link #snapshot()}. */
    public Runnable onEvent(Consumer<DependencyEvent> listener) {
        Consumer<DependencyEvent> checked = Objects.requireNonNull(listener);
        listeners.add(checked);
        return () -> listeners.remove(checked);
    }

    private void emit(DependencyEvent event) {
        for (Consumer<DependencyEvent> listener : listeners) {
            try {
                listener.accept(event);
            } catch (RuntimeException exception) {
                LOG.warn("dependency event listener failed dependency={} event={}",
                        event.dependency().label(), event.event());
            }
        }
    }

    private static DependencyEvent transitionEvent(Dependency dependency, DependencyState previous,
                                                   DependencyState next) {
        if (previous == DependencyState.DISABLED || previous == next) {
            return null;
        }
        if (next == DependencyState.UP && (previous == DependencyState.DOWN
                || previous == DependencyState.DEGRADED)) {
            return new DependencyEvent(dependency, "connection_restored", "success");
        }
        if (previous == DependencyState.UP && (next == DependencyState.DOWN
                || next == DependencyState.DEGRADED)) {
            return new DependencyEvent(dependency, "connection_lost", "failure");
        }
        return null;
    }
}
