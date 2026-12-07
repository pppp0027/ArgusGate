package com.pppp.argusgate.core.resilience;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

class CircuitBreakerRegistryTest {

    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final CircuitBreakerPolicy POLICY = new CircuitBreakerPolicy(5, 1, 100,
            Duration.ofSeconds(1), 2);

    @Test
    void routesAreIndependentAndOrdinaryPublicationPreservesBreakerAndWindow() {
        GatewayConfigStore store = new GatewayConfigStore(candidate(route("first", POLICY), route("second", POLICY)), CLOCK);
        CircuitBreakerRegistry registry = new CircuitBreakerRegistry();
        store.onReconcile(registry::reconcile);
        CircuitBreaker first = registry.breaker("first");
        CircuitDecision.Allowed admitted = (CircuitDecision.Allowed) registry.admit("first", NOW);
        CircuitBreakerPolicy newPolicy = new CircuitBreakerPolicy(10, 2, 50, Duration.ofSeconds(1), 2);
        store.update(candidate(route("first", newPolicy), route("second", POLICY)));
        registry.record("first", admitted, CircuitResult.FAILURE, NOW);
        assertThat(registry.breaker("first")).isSameAs(first);
        assertThat(first.windowSize()).isEqualTo(1);
        assertThat(registry.state("first")).contains(CircuitState.CLOSED);
        assertThat(registry.state("second")).contains(CircuitState.CLOSED);
        CircuitDecision.Allowed second = (CircuitDecision.Allowed) registry.admit("first", NOW);
        registry.record("first", second, CircuitResult.SUCCESS, NOW);
        assertThat(registry.state("first")).contains(CircuitState.OPEN);
        assertThat(registry.state("second")).contains(CircuitState.CLOSED);
    }

    @Test
    void disablingAndDeletingRetireOldStateAndLateResultsNeverResurrectIt() {
        GatewayConfigStore store = new GatewayConfigStore(candidate(route("first", POLICY), route("second", POLICY)), CLOCK);
        CircuitBreakerRegistry registry = new CircuitBreakerRegistry();
        store.onReconcile(registry::reconcile);
        CircuitBreaker retired = registry.breaker("first");
        CircuitDecision.Allowed late = (CircuitDecision.Allowed) registry.admit("first", NOW);
        store.update(candidate(route("second", null)));
        assertThat(registry.size()).isZero();
        assertThat(retired.isRetired()).isTrue();
        registry.record("first", late, CircuitResult.FAILURE, NOW);
        registry.release("first", late);
        assertThat(registry.admit("first", NOW)).isInstanceOf(CircuitDecision.Untracked.class);
        assertThat(registry.size()).isZero();
        store.update(candidate(route("first", POLICY)));
        CircuitBreaker replacement = registry.breaker("first");
        registry.record("first", late, CircuitResult.FAILURE, NOW);
        retired.record(late, CircuitResult.FAILURE, NOW);
        assertThat(retired.admit(NOW)).isInstanceOf(CircuitDecision.Untracked.class);
        assertThat(replacement).isNotSameAs(retired);
        assertThat(replacement.windowSize()).isZero();
        assertThat(registry.state("first")).contains(CircuitState.CLOSED);
    }

    @Test
    void routeChurnKeepsOnlyCurrentlyEnabledBreakers() {
        GatewayConfigStore store = new GatewayConfigStore(candidate(route("route-0", POLICY)), CLOCK);
        CircuitBreakerRegistry registry = new CircuitBreakerRegistry();
        store.onReconcile(registry::reconcile);
        for (int i = 1; i <= 20; i++) {
            store.update(candidate(route("route-" + i, POLICY)));
            assertThat(registry.size()).isEqualTo(1);
            assertThat(registry.state("route-" + (i - 1))).isEmpty();
        }
    }

    @Test
    void oldSnapshotUsesCurrentPolicyInTheSameLifecycleButCannotAttachAfterReenable() {
        GatewayConfigStore store = new GatewayConfigStore(candidate(route("route", POLICY)), CLOCK);
        CircuitBreakerRegistry registry = new CircuitBreakerRegistry();
        store.onReconcile(registry::reconcile);
        GatewayConfigSnapshot old = store.current();
        CircuitBreaker initial = registry.breaker("route");
        store.update(candidate(route("route", new CircuitBreakerPolicy(10, 2, 50, Duration.ofSeconds(1), 2))));
        CircuitDecision.Allowed oldRequest = (CircuitDecision.Allowed) registry.admit(old, "route", NOW);
        assertThat(oldRequest.breaker()).isSameAs(initial);
        registry.record("route", oldRequest, CircuitResult.FAILURE, NOW);
        assertThat(initial.state()).isEqualTo(CircuitState.CLOSED);
        store.update(candidate(route("route", null)));
        GatewayConfigSnapshot disabled = store.current();
        store.update(candidate(route("route", POLICY)));
        assertThat(registry.admit(old, "route", NOW)).isInstanceOf(CircuitDecision.Untracked.class);
        assertThat(registry.admit(disabled, "route", NOW)).isInstanceOf(CircuitDecision.Untracked.class);
        assertThat(registry.admit(store.current(), "route", NOW)).isInstanceOf(CircuitDecision.Allowed.class);
        assertThat(registry.breaker("route")).isNotSameAs(initial);
    }

    @Test
    void enablingDoesNotBackfillAnUntrackedInflightRequest() {
        GatewayConfigStore store = new GatewayConfigStore(candidate(route("route", null)), CLOCK);
        CircuitBreakerRegistry registry = new CircuitBreakerRegistry();
        store.onReconcile(registry::reconcile);
        GatewayConfigSnapshot disabled = store.current();
        assertThat(registry.admit(disabled, "route", NOW)).isInstanceOf(CircuitDecision.Untracked.class);
        store.update(candidate(route("route", POLICY)));
        assertThat(registry.admit(disabled, "route", NOW)).isInstanceOf(CircuitDecision.Untracked.class);
        assertThat(registry.breaker("route").windowSize()).isZero();
    }

    @Test
    void slowTransitionLoggingDoesNotHoldTheRegistryAdmissionLock() throws Exception {
        GatewayConfigStore store = new GatewayConfigStore(candidate(route("first", POLICY), route("second", POLICY)), CLOCK);
        CircuitBreakerRegistry registry = new CircuitBreakerRegistry();
        store.onReconcile(registry::reconcile);
        GatewayConfigSnapshot snapshot = store.current();
        CircuitDecision.Allowed failure = (CircuitDecision.Allowed) registry.admit(snapshot, "first", NOW);
        registry.record("first", failure, CircuitResult.FAILURE, NOW);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        Logger logger = (Logger) LoggerFactory.getLogger(CircuitBreakerRegistry.class);
        AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getFormattedMessage().contains("routeId=first from=open to=half_open")) {
                    entered.countDown();
                    try {
                        if (!resume.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("transition logger was not released");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(exception);
                    }
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        var threads = Executors.newFixedThreadPool(2);
        try {
            var first = threads.submit(() -> registry.admit(snapshot, "first", NOW.plusSeconds(1)));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var unrelated = threads.submit(() -> registry.admit(snapshot, "second", NOW.plusSeconds(1)));
            assertThat(unrelated.get(1, TimeUnit.SECONDS)).isInstanceOf(CircuitDecision.Allowed.class);
            resume.countDown();
            assertThat(first.get(2, TimeUnit.SECONDS)).isInstanceOf(CircuitDecision.Allowed.class);
        } finally {
            resume.countDown();
            threads.shutdownNow();
            assertThat(threads.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void observerRegistrationSnapshotsInitialStateAndReplacementInvalidatesOldHandle() {
        GatewayConfigStore store = new GatewayConfigStore(candidate(route("first", POLICY)), CLOCK);
        CircuitBreakerRegistry registry = new CircuitBreakerRegistry();
        store.onReconcile(registry::reconcile);

        RecordingObserver first = new RecordingObserver();
        CircuitBreakerRegistry.Observation firstObservation = registry.observe(first);
        assertThat(firstObservation.initialStates()).singleElement().satisfies(view -> {
            assertThat(view.routeId()).isEqualTo("first");
            assertThat(view.lifecycle()).isPositive();
            assertThat(view.state()).isEqualTo(CircuitState.CLOSED);
            assertThat(view.generation()).isZero();
        });
        long lifecycle = firstObservation.initialStates().get(0).lifecycle();

        RecordingObserver second = new RecordingObserver();
        CircuitBreakerRegistry.Observation secondObservation = registry.observe(second);
        assertThat(secondObservation.initialStates()).singleElement()
                .satisfies(view -> assertThat(view.lifecycle()).isEqualTo(lifecycle));

        firstObservation.close();
        CircuitDecision.Allowed admitted = (CircuitDecision.Allowed) registry.admit("first", NOW);
        registry.record("first", admitted, CircuitResult.FAILURE, NOW);

        assertThat(first.transitions).isEmpty();
        assertThat(second.transitions).singleElement()
                .satisfies(view -> assertThat(view.state()).isEqualTo(CircuitState.OPEN));
    }

    @Test
    void removedAndRecreatedRouteIsReportedWithIncreasingLifecycles() {
        GatewayConfigStore store = new GatewayConfigStore(candidate(route("first", POLICY)), CLOCK);
        CircuitBreakerRegistry registry = new CircuitBreakerRegistry();
        store.onReconcile(registry::reconcile);
        RecordingObserver observer = new RecordingObserver();
        CircuitBreakerRegistry.Observation observation = registry.observe(observer);
        long firstLifecycle = observation.initialStates().get(0).lifecycle();

        store.update(candidate(route("second", POLICY)));
        assertThat(observer.removals).containsExactly("first:" + firstLifecycle);

        store.update(candidate(route("first", POLICY)));
        assertThat(observer.registrations)
                .filteredOn(view -> view.routeId().equals("first"))
                .singleElement()
                .satisfies(view -> assertThat(view.lifecycle()).isGreaterThan(firstLifecycle));
    }

    @Test
    void blockingObserverNotificationDoesNotHoldTheRegistryLock() throws Exception {
        GatewayConfigStore store = new GatewayConfigStore(
                candidate(route("first", POLICY), route("second", POLICY)), CLOCK);
        CircuitBreakerRegistry registry = new CircuitBreakerRegistry();
        store.onReconcile(registry::reconcile);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        registry.observe(new CircuitBreakerRegistry.Observer() {
            @Override
            public void transitioned(CircuitBreakerRegistry.StateView view, CircuitState from, String reason) {
                if (view.routeId().equals("first")) {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("observer was not released");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(exception);
                    }
                }
            }
        });
        var threads = Executors.newFixedThreadPool(2);
        try {
            var transition = threads.submit(() -> {
                CircuitDecision decision = registry.admit("first", NOW);
                if (decision instanceof CircuitDecision.Allowed allowed) {
                    registry.record("first", allowed, CircuitResult.FAILURE, NOW);
                }
                return null;
            });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

            assertThat(threads.submit(() -> registry.admit("second", NOW)).get(1, TimeUnit.SECONDS))
                    .isInstanceOf(CircuitDecision.Allowed.class);

            release.countDown();
            transition.get(2, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            threads.shutdownNow();
            assertThat(threads.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void observerFailuresDoNotChangeCircuitBehavior() {
        GatewayConfigStore store = new GatewayConfigStore(candidate(route("first", POLICY)), CLOCK);
        CircuitBreakerRegistry registry = new CircuitBreakerRegistry();
        store.onReconcile(registry::reconcile);
        registry.observe(new CircuitBreakerRegistry.Observer() {
            @Override
            public void registered(CircuitBreakerRegistry.StateView view) {
                throw new IllegalStateException("test-only-registered-failure");
            }

            @Override
            public void transitioned(CircuitBreakerRegistry.StateView view, CircuitState from, String reason) {
                throw new IllegalStateException("test-only-transitioned-failure");
            }

            @Override
            public void rejected(String routeId, long lifecycle, CircuitState state) {
                throw new IllegalStateException("test-only-rejected-failure");
            }

            @Override
            public void removed(String routeId, long lifecycle) {
                throw new IllegalStateException("test-only-removed-failure");
            }
        });

        CircuitDecision.Allowed admitted = (CircuitDecision.Allowed) registry.admit("first", NOW);
        registry.record("first", admitted, CircuitResult.FAILURE, NOW);
        assertThat(registry.state("first")).contains(CircuitState.OPEN);
        assertThat(registry.admit("first", NOW)).isInstanceOf(CircuitDecision.Rejected.class);

        store.update(candidate(route("second", POLICY)));
        assertThat(registry.size()).isEqualTo(1);
        assertThat(registry.state("second")).contains(CircuitState.CLOSED);
    }

    private static final class RecordingObserver implements CircuitBreakerRegistry.Observer {

        private final List<CircuitBreakerRegistry.StateView> registrations = new CopyOnWriteArrayList<>();
        private final List<CircuitBreakerRegistry.StateView> transitions = new CopyOnWriteArrayList<>();
        private final List<String> removals = new CopyOnWriteArrayList<>();

        @Override
        public void registered(CircuitBreakerRegistry.StateView view) {
            registrations.add(view);
        }

        @Override
        public void transitioned(CircuitBreakerRegistry.StateView view, CircuitState from, String reason) {
            transitions.add(view);
        }

        @Override
        public void removed(String routeId, long lifecycle) {
            removals.add(routeId + ":" + lifecycle);
        }
    }

    private static GatewayConfigCandidate candidate(Route... routes) {
        return new GatewayConfigCandidate(List.of(routes), List.of());
    }
    private static Route route(String id, CircuitBreakerPolicy policy) {
        return new Route(id, "/" + id + "/**", Set.of("GET"), URI.create("http://localhost:12345"),
                0, AuthPolicy.NONE, null, policy == null ? null : new ResiliencePolicy(null, null, policy));
    }
}
