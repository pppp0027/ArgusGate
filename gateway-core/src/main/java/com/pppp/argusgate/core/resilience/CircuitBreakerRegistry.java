package com.pppp.argusgate.core.resilience;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.Route;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Owns route breaker lifecycles; snapshot lookup and individual breaker admission use separate locks. */
public final class CircuitBreakerRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(CircuitBreakerRegistry.class);

    /** Metric-only lifecycle observer; it must never affect breaker decisions. */
    public interface Observer {
        Observer NOOP = new Observer() { };

        default void registered(String routeId, CircuitState state) { }

        default void transitioned(String routeId, CircuitState from, CircuitState to, String reason) { }

        default void rejected(String routeId, CircuitState state) { }

        default void removed(String routeId) { }
    }

    private final ConcurrentHashMap<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();
    // A live request keeps its snapshot, and therefore its original route lifecycle, reachable.
    // Values never reference the snapshot, so old versions are collectible once requests finish.
    private final Map<GatewayConfigSnapshot, Map<String, CircuitBreaker>> snapshotBreakers = new WeakHashMap<>();
    private final AtomicReference<Observer> observer = new AtomicReference<>(Observer.NOOP);

    /** Installs the single metric observer; the returned handle clears it only while still current. */
    public Runnable observer(Observer observer) {
        Observer next = observer == null ? Observer.NOOP : observer;
        this.observer.set(next);
        return () -> this.observer.compareAndSet(next, Observer.NOOP);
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
                    CircuitBreaker removed = breakers.remove(routeId);
                    if (removed != null) {
                        removed.retire();
                        actions.add(() -> LOG.info("circuit state removed routeId={} reason=route_removed_or_disabled nextProbeAt=-",
                                safe(routeId)));
                        actions.add(() -> notifyObserver(() -> observer.get().removed(routeId)));
                    }
                }
            }
            for (Map.Entry<String, CircuitBreakerPolicy> entry : desired.entrySet()) {
                String routeId = entry.getKey();
                CircuitBreaker breaker = breakers.get(routeId);
                if (breaker == null) {
                    breaker = new CircuitBreaker(entry.getValue());
                    breakers.put(routeId, breaker);
                    actions.add(() -> LOG.info("circuit state initialized routeId={} state=closed nextProbeAt=-", safe(routeId)));
                }
                CircuitTransition transition = breaker.updatePolicy(entry.getValue(), snapshot.loadedAt());
                if (transition != null) {
                    actions.add(() -> logTransition(routeId, transition));
                    actions.add(() -> notifyObserver(() -> observer.get().transitioned(routeId, transition.from(),
                            transition.to(), transition.reason())));
                }
                CircuitBreaker current = breaker;
                actions.add(() -> notifyObserver(() -> observer.get().registered(routeId, current.state())));
            }
            // Repeated reconciliation must not rebind an old snapshot to a re-created route.
            snapshotBreakers.putIfAbsent(snapshot, Map.copyOf(breakers));
        }
        actions.forEach(Runnable::run);
    }

    /** Admits only into the route lifecycle associated with the request's fixed snapshot. */
    public CircuitDecision admit(GatewayConfigSnapshot snapshot, String routeId, Instant now) {
        CircuitBreaker breaker;
        synchronized (this) {
            Map<String, CircuitBreaker> attached = snapshotBreakers.get(snapshot);
            breaker = attached == null ? null : attached.get(routeId);
        }
        return admit(routeId, breaker, now);
    }

    public CircuitDecision admit(String routeId, Instant now) {
        return admit(routeId, breakers.get(routeId), now);
    }

    private CircuitDecision admit(String routeId, CircuitBreaker breaker, Instant now) {
        if (breaker == null) {
            return new CircuitDecision.Untracked();
        }
        CircuitDecision decision = breaker.admit(now);
        CircuitTransition transition = decision.transition();
        logTransition(routeId, transition);
        if (transition != null) {
            notifyObserver(() -> observer.get().transitioned(routeId, transition.from(), transition.to(),
                    transition.reason()));
        }
        if (decision instanceof CircuitDecision.Rejected) {
            CircuitState state = decision.state();
            notifyObserver(() -> observer.get().rejected(routeId, state));
        }
        return decision;
    }

    public void record(String routeId, CircuitDecision.Allowed admission, CircuitResult result, Instant now) {
        CircuitBreaker breaker = breakers.get(routeId);
        if (breaker == null || breaker != admission.breaker()) {
            return;
        }
        CircuitTransition transition = breaker.record(admission, result, now);
        logTransition(routeId, transition);
        if (transition != null) {
            notifyObserver(() -> observer.get().transitioned(routeId, transition.from(), transition.to(),
                    transition.reason()));
        }
    }

    public void release(String routeId, CircuitDecision.Allowed admission) {
        CircuitBreaker breaker = breakers.get(routeId);
        if (breaker == null || breaker != admission.breaker()) {
            return;
        }
        breaker.release(admission);
    }

    public Optional<CircuitState> state(String routeId) {
        CircuitBreaker breaker = breakers.get(routeId);
        return breaker == null || breaker.isRetired() ? Optional.empty() : Optional.of(breaker.state());
    }

    int size() {
        return breakers.size();
    }

    CircuitBreaker breaker(String routeId) {
        return breakers.get(routeId);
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
