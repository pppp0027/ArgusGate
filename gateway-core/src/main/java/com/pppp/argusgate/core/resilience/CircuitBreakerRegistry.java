package com.pppp.argusgate.core.resilience;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.observability.ObservationHandle;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.Route;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Owns route breaker lifecycles; snapshot lookup and individual breaker admission use separate locks. */
public final class CircuitBreakerRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(CircuitBreakerRegistry.class);

    /**
     * Metric-only lifecycle observer. Notifications run outside registry locks and carry the
     * breaker lifecycle and state generation, so a late event can never be mistaken for a newer
     * route lifecycle. The registry keeps a single observer slot; {@link #observe} atomically
     * replaces it and invalidates the previous handle.
     */
    public interface Observer {
        Observer NOOP = new Observer() { };

        default void registered(StateView view) { }

        default void transitioned(StateView view, CircuitState from, String reason) { }

        default void rejected(String routeId, long lifecycle, CircuitState state) { }

        default void removed(String routeId, long lifecycle) { }
    }

    /** Immutable view of one breaker at a known lifecycle generation. */
    public record StateView(String routeId, long lifecycle, CircuitState state, long generation) {

        public StateView {
            Objects.requireNonNull(routeId, "routeId");
            Objects.requireNonNull(state, "state");
            if (lifecycle <= 0 || generation < 0) {
                throw new IllegalArgumentException("circuit state view lifecycle and generation are invalid");
            }
        }
    }

    /** Atomic result of installing an observer together with the registry's current states. */
    public static final class Observation implements ObservationHandle {

        private final ObservationHandle registration;
        private final List<StateView> initialStates;

        private Observation(ObservationHandle registration, List<StateView> initialStates) {
            this.registration = registration;
            this.initialStates = initialStates;
        }

        public List<StateView> initialStates() {
            return initialStates;
        }

        @Override
        public void close() {
            registration.close();
        }
    }

    private record Tracked(CircuitBreaker breaker, long lifecycle) { }

    private final ConcurrentHashMap<String, Tracked> breakers = new ConcurrentHashMap<>();
    // A live request keeps its snapshot, and therefore its original route lifecycle, reachable.
    // Values never reference the snapshot, so old versions are collectible once requests finish.
    private final Map<GatewayConfigSnapshot, Map<String, Tracked>> snapshotBreakers = new WeakHashMap<>();
    private final AtomicReference<Observer> observer = new AtomicReference<>(Observer.NOOP);
    private final AtomicLong nextLifecycle = new AtomicLong();

    /**
     * Installs the single metric observer atomically with the current state snapshot. The observer
     * is installed before the snapshot is read, so a transition racing with registration either is
     * already visible in the snapshot or reaches the installed observer with a newer generation.
     */
    public Observation observe(Observer observer) {
        Observer next = observer == null ? Observer.NOOP : observer;
        List<StateView> initial = new ArrayList<>();
        synchronized (this) {
            this.observer.set(next);
            try {
                for (Map.Entry<String, Tracked> entry : breakers.entrySet()) {
                    CircuitBreaker breaker = entry.getValue().breaker();
                    if (breaker.isRetired()) {
                        continue;
                    }
                    CircuitBreaker.Snapshot snapshot = breaker.snapshot();
                    initial.add(new StateView(entry.getKey(), entry.getValue().lifecycle(),
                            snapshot.state(), snapshot.generation()));
                }
            } catch (RuntimeException | Error failure) {
                this.observer.compareAndSet(next, Observer.NOOP);
                throw failure;
            }
        }
        return new Observation(() -> this.observer.compareAndSet(next, Observer.NOOP), List.copyOf(initial));
    }

    public void reconcile(GatewayConfigSnapshot snapshot) {
        if (snapshot == null) {
            throw new IllegalArgumentException("config snapshot must not be null");
        }
        Map<String, CircuitBreakerPolicy> desired = new HashMap<>();
        for (Route route : snapshot.routes().routes()) {
            if (route.resiliencePolicy() != null && route.resiliencePolicy().circuitBreaker() != null) {
                desired.put(route.routeId(), route.resiliencePolicy().circuitBreaker());
            }
        }
        List<Runnable> actions = new ArrayList<>();
        synchronized (this) {
            for (String routeId : List.copyOf(breakers.keySet())) {
                if (!desired.containsKey(routeId)) {
                    Tracked removed = breakers.remove(routeId);
                    if (removed != null) {
                        removed.breaker().retire();
                        long lifecycle = removed.lifecycle();
                        actions.add(() -> LOG.info(
                                "circuit state removed routeId={} reason=route_removed_or_disabled nextProbeAt=-",
                                safe(routeId)));
                        actions.add(() -> notifyObserver(() -> observer.get().removed(routeId, lifecycle)));
                    }
                }
            }
            for (Map.Entry<String, CircuitBreakerPolicy> entry : desired.entrySet()) {
                String routeId = entry.getKey();
                Tracked tracked = breakers.get(routeId);
                if (tracked == null) {
                    tracked = new Tracked(new CircuitBreaker(entry.getValue()), nextLifecycle.incrementAndGet());
                    breakers.put(routeId, tracked);
                    actions.add(() -> LOG.info(
                            "circuit state initialized routeId={} state=closed nextProbeAt=-", safe(routeId)));
                }
                Tracked current = tracked;
                long lifecycle = tracked.lifecycle();
                CircuitBreaker breaker = tracked.breaker();
                CircuitTransition transition = breaker.updatePolicy(entry.getValue(), snapshot.loadedAt());
                if (transition != null) {
                    actions.add(() -> logTransition(routeId, transition));
                    actions.add(() -> notifyObserver(() -> observer.get().transitioned(
                            new StateView(routeId, lifecycle, transition.to(), transition.generation()),
                            transition.from(), transition.reason())));
                }
                actions.add(() -> notifyObserver(() -> {
                    CircuitBreaker.Snapshot currentState = current.breaker().snapshot();
                    observer.get().registered(new StateView(routeId, lifecycle,
                            currentState.state(), currentState.generation()));
                }));
            }
            // Repeated reconciliation must not rebind an old snapshot to a re-created route.
            snapshotBreakers.putIfAbsent(snapshot, Map.copyOf(breakers));
        }
        actions.forEach(Runnable::run);
    }

    /** Admits only into the route lifecycle associated with the request's fixed snapshot. */
    public CircuitDecision admit(GatewayConfigSnapshot snapshot, String routeId, Instant now) {
        Tracked tracked;
        synchronized (this) {
            Map<String, Tracked> attached = snapshotBreakers.get(snapshot);
            tracked = attached == null ? null : attached.get(routeId);
        }
        return admit(routeId, tracked, now);
    }

    public CircuitDecision admit(String routeId, Instant now) {
        return admit(routeId, breakers.get(routeId), now);
    }

    private CircuitDecision admit(String routeId, Tracked tracked, Instant now) {
        if (tracked == null) {
            return new CircuitDecision.Untracked();
        }
        long lifecycle = tracked.lifecycle();
        CircuitDecision decision = tracked.breaker().admit(now);
        CircuitTransition transition = decision.transition();
        logTransition(routeId, transition);
        if (transition != null) {
            notifyObserver(() -> observer.get().transitioned(
                    new StateView(routeId, lifecycle, transition.to(), transition.generation()),
                    transition.from(), transition.reason()));
        }
        if (decision instanceof CircuitDecision.Rejected) {
            CircuitState state = decision.state();
            notifyObserver(() -> observer.get().rejected(routeId, lifecycle, state));
        }
        return decision;
    }

    public void record(String routeId, CircuitDecision.Allowed admission, CircuitResult result, Instant now) {
        Tracked tracked = breakers.get(routeId);
        if (tracked == null || tracked.breaker() != admission.breaker()) {
            return;
        }
        long lifecycle = tracked.lifecycle();
        CircuitTransition transition = tracked.breaker().record(admission, result, now);
        logTransition(routeId, transition);
        if (transition != null) {
            notifyObserver(() -> observer.get().transitioned(
                    new StateView(routeId, lifecycle, transition.to(), transition.generation()),
                    transition.from(), transition.reason()));
        }
    }

    public void release(String routeId, CircuitDecision.Allowed admission) {
        Tracked tracked = breakers.get(routeId);
        if (tracked == null || tracked.breaker() != admission.breaker()) {
            return;
        }
        tracked.breaker().release(admission);
    }

    public Optional<CircuitState> state(String routeId) {
        Tracked tracked = breakers.get(routeId);
        return tracked == null || tracked.breaker().isRetired()
                ? Optional.empty() : Optional.of(tracked.breaker().state());
    }

    /** Side-effect-free read of the current route breaker state, or DISABLED when unconfigured. */
    public CircuitState stateOf(String routeId) {
        return state(routeId).orElse(CircuitState.DISABLED);
    }

    int size() {
        return breakers.size();
    }

    CircuitBreaker breaker(String routeId) {
        Tracked tracked = breakers.get(routeId);
        return tracked == null ? null : tracked.breaker();
    }

    private static void logTransition(String routeId, CircuitTransition transition) {
        if (transition == null) {
            return;
        }
        LOG.info("circuit state changed routeId={} from={} to={} reason={} nextProbeAt={}",
                safe(routeId), transition.from().logValue(), transition.to().logValue(),
                transition.reason(), transition.nextProbeAt() == null ? "-" : transition.nextProbeAt());
    }

    private static void notifyObserver(Runnable notification) {
        try {
            notification.run();
        } catch (RuntimeException exception) {
            // Metrics and health must never change circuit behavior.
        }
    }

    private static String safe(String value) {
        return value == null ? "-" : value.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
