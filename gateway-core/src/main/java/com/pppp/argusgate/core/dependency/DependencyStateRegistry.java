package com.pppp.argusgate.core.dependency;

import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import com.pppp.argusgate.core.observability.ObservationHandle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cached dependency status shared by health checks and metrics. Updates come from connection
 * and subscription owners; nothing here performs network I/O, so probes cannot amplify load.
 *
 * <p>State reads, transition detection and the new state publication happen atomically inside a
 * per-dependency {@code compute}. Transition notifications are then delivered in commit order by
 * a per-dependency ticket gate; listeners run outside that gate and outside the state lock.</p>
 */
public final class DependencyStateRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(DependencyStateRegistry.class);

    private record Slot(DependencyStatus status, long eventSequence) { }

    private final ConcurrentHashMap<Dependency, Slot> slots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Dependency, EventGate> gates = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Consumer<DependencyEvent>> listeners = new CopyOnWriteArrayList<>();

    public DependencyStateRegistry() {
        for (Dependency dependency : Dependency.values()) {
            slots.put(dependency, new Slot(
                    new DependencyStatus(dependency, DependencyState.DISABLED, false, null), 0));
            gates.put(dependency, new EventGate());
        }
    }

    public void configure(Dependency dependency, boolean enabled) {
        Objects.requireNonNull(dependency, "dependency");
        slots.compute(dependency, (key, current) -> {
            DependencyStatus next = new DependencyStatus(dependency,
                    enabled ? DependencyState.DOWN : DependencyState.DISABLED, enabled, null);
            return new Slot(next, current == null ? 0 : current.eventSequence());
        });
    }

    public boolean enabled(Dependency dependency) {
        Slot slot = slots.get(Objects.requireNonNull(dependency, "dependency"));
        return slot != null && slot.status().enabled();
    }

    public DependencyStatus status(Dependency dependency) {
        Slot slot = slots.get(Objects.requireNonNull(dependency, "dependency"));
        return slot == null ? null : slot.status();
    }

    /** Stable, unmodifiable snapshot in {@link Dependency} declaration order. */
    public Map<Dependency, DependencyStatus> snapshot() {
        EnumMap<Dependency, DependencyStatus> copy = new EnumMap<>(Dependency.class);
        for (Dependency dependency : Dependency.values()) {
            Slot slot = slots.get(dependency);
            if (slot != null) {
                copy.put(dependency, slot.status());
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Updates a cached state without touching the dependency. A listener is notified only on
     * connection-shaped transitions, in commit order. A null {@code lastSuccess} keeps the current
     * value, and an older value can never move it backwards.
     */
    public void update(Dependency dependency, DependencyState state, Instant lastSuccess) {
        Objects.requireNonNull(dependency, "dependency");
        Objects.requireNonNull(state, "state");
        AtomicReference<DependencyEvent> event = new AtomicReference<>();
        long[] ticket = new long[1];
        slots.compute(dependency, (key, current) -> {
            if (current == null || !current.status().enabled()) {
                return current;
            }
            DependencyStatus previous = current.status();
            Instant success = later(previous.lastSuccess(), lastSuccess);
            DependencyEvent transition = transitionEvent(dependency, previous.state(), state);
            long sequence = current.eventSequence();
            if (transition != null) {
                sequence++;
                event.set(transition);
                ticket[0] = sequence;
            }
            return new Slot(new DependencyStatus(dependency, state, true, success), sequence);
        });
        DependencyEvent emitted = event.get();
        if (emitted != null) {
            EventGate gate = gates.get(dependency);
            gate.emit(ticket[0], () -> emit(emitted));
        }
    }

    public void recordEvent(Dependency dependency, String event, String result) {
        if (enabled(dependency)) {
            emit(new DependencyEvent(dependency, event, result));
        }
    }

    /** Registers a metric sink; closing the handle removes only this listener. */
    public ObservationHandle onEvent(Consumer<DependencyEvent> listener) {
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

    private static Instant later(Instant existing, Instant candidate) {
        if (existing == null) {
            return candidate;
        }
        if (candidate == null || !candidate.isAfter(existing)) {
            return existing;
        }
        return candidate;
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

    /**
     * Serializes transition notifications for one dependency by commit ticket. The lock is only
     * used to wait for the turn; listeners execute after it is released.
     */
    private static final class EventGate {

        private final ReentrantLock lock = new ReentrantLock();
        private final Condition turn = lock.newCondition();
        private long nextTicket = 1;

        private void emit(long ticket, Runnable emission) {
            lock.lock();
            try {
                while (nextTicket != ticket) {
                    turn.awaitUninterruptibly();
                }
            } finally {
                lock.unlock();
            }
            try {
                emission.run();
            } finally {
                lock.lock();
                try {
                    nextTicket = ticket + 1;
                    turn.signalAll();
                } finally {
                    lock.unlock();
                }
            }
        }
    }
}
