package com.pppp.argusgate.core.observability.micrometer;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.Dependency;
import com.pppp.argusgate.core.dependency.DependencyState;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.registry.InstanceHealthSettings;
import com.pppp.argusgate.core.registry.InstanceSelection;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.resilience.AttemptOutcome;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.CircuitDecision;
import com.pppp.argusgate.core.resilience.CircuitResult;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static com.pppp.argusgate.core.observability.MetricsContract.CIRCUIT_STATE;
import static com.pppp.argusgate.core.observability.MetricsContract.CIRCUIT_TRANSITIONS;
import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_ROUTES;
import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_UPDATES;
import static com.pppp.argusgate.core.observability.MetricsContract.DEPENDENCY_EVENTS;
import static com.pppp.argusgate.core.observability.MetricsContract.DEPENDENCY_STATE;
import static com.pppp.argusgate.core.observability.MetricsContract.INSTANCE_HEALTH_EVENTS;
import static com.pppp.argusgate.core.observability.MetricsContract.SERVICE_INSTANCES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StateMetricsRegistrationTest {

    private static final Instant NOW = Instant.parse("2026-12-07T04:05:06Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String SERVICE = "demo-provider";
    private static final String OTHER_SERVICE = "other-provider";
    private static final Route CIRCUIT_ROUTE = new Route("cb", "/cb/**", Set.of("GET"),
            URI.create("http://localhost:12345"), 0, AuthPolicy.NONE, null,
            new ResiliencePolicy(null, null,
                    new CircuitBreakerPolicy(5, 1, 50, Duration.ofSeconds(1), 1)));
    private static final Route SERVICE_ROUTE = new Route("svc", "/svc/**", Set.of("GET"),
            new UpstreamTarget.Service(SERVICE, ""), 0, AuthPolicy.NONE);
    private static final Route OTHER_SERVICE_ROUTE = new Route("other-svc", "/other-svc/**", Set.of("GET"),
            new UpstreamTarget.Service(OTHER_SERVICE, ""), 0, AuthPolicy.NONE);
    private static final Route STATIC_ROUTE = new Route("static", "/static/**", Set.of("GET"),
            URI.create("http://localhost:12345"), 0, AuthPolicy.NONE);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
    private final DependencyStateRegistry dependencies = new DependencyStateRegistry();

    @Test
    void registrationAppliesCircuitDirectoryConfigAndDependencyStateAtomically() {
        GatewayConfigStore store = store();
        store.onReconcile(circuits::reconcile);
        ServiceDirectory directory = directory();
        directory.replace(SERVICE, List.of(instance("A")));
        dependencies.configure(Dependency.NACOS_CONFIG, true);

        StateMetrics metrics = new StateMetrics(registry, store, directory, circuits, dependencies);

        assertThat(registry.find(CIRCUIT_STATE).gauges()).hasSize(3);
        assertThat(registry.get(CIRCUIT_STATE).tag("route", "cb").tag("state", "closed").gauge().value())
                .isEqualTo(1.0);
        assertThat(registry.get(SERVICE_INSTANCES).tag("service", SERVICE).tag("state", "available")
                .gauge().value()).isEqualTo(1.0);
        assertThat(registry.get(CONFIG_ROUTES).gauge().value()).isEqualTo(1.0);
        assertThat(registry.find(DEPENDENCY_STATE).gauges()).isNotEmpty();

        metrics.close();
        assertThatCode(metrics::close).doesNotThrowAnyException();
    }

    @Test
    void configuredServicePlaceholdersFollowSnapshotsWithoutDirectoryEntries() {
        GatewayConfigStore store = new GatewayConfigStore(
                new GatewayConfigCandidate(List.of(SERVICE_ROUTE), List.of()), CLOCK, true, null);
        ServiceDirectory directory = directory();

        StateMetrics metrics = new StateMetrics(registry, store, directory, circuits, dependencies);

        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instanceGauge("available")).isZero();
        assertThat(instanceGauge("ejected")).isZero();

        store.update(new GatewayConfigCandidate(List.of(STATIC_ROUTE), List.of()));
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();

        store.update(new GatewayConfigCandidate(List.of(SERVICE_ROUTE), List.of()));
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instanceGauge("available")).isZero();

        metrics.close();
    }

    @Test
    void initialDirectoryOnlyServiceKeepsRealGaugeAlongsideConfigPlaceholder() {
        GatewayConfigStore store = new GatewayConfigStore(
                new GatewayConfigCandidate(List.of(SERVICE_ROUTE), List.of()), CLOCK, true, null);
        ServiceDirectory directory = directory();
        directory.replace(OTHER_SERVICE, List.of(instance(OTHER_SERVICE, "B")));

        StateMetrics metrics = new StateMetrics(registry, store, directory, circuits, dependencies);

        assertThat(registry.find(SERVICE_INSTANCES).tag("service", SERVICE).gauges()).hasSize(2);
        assertThat(instanceGauge(SERVICE, "available")).isZero();
        assertThat(registry.find(SERVICE_INSTANCES).tag("service", OTHER_SERVICE).gauges()).hasSize(2);
        assertThat(instanceGauge(OTHER_SERVICE, "available")).isEqualTo(1.0);

        // Config no longer references the placeholder service; the directory-only service stays.
        store.update(new GatewayConfigCandidate(List.of(STATIC_ROUTE), List.of()));
        assertThat(registry.find(SERVICE_INSTANCES).tag("service", SERVICE).gauges()).isEmpty();
        assertThat(instanceGauge(OTHER_SERVICE, "available")).isEqualTo(1.0);

        // Directory removal cleans the directory-owned gauges; no config placeholder remains.
        directory.remove(OTHER_SERVICE);
        assertThat(registry.find(SERVICE_INSTANCES).tag("service", OTHER_SERVICE).gauges()).isEmpty();

        metrics.close();
    }

    @Test
    void closingStateMetricsIgnoresLaterConfigAndDirectoryChanges() {
        GatewayConfigStore store = new GatewayConfigStore(
                new GatewayConfigCandidate(List.of(CIRCUIT_ROUTE), List.of()), CLOCK, true, null);
        ServiceDirectory directory = directory();
        StateMetrics metrics = new StateMetrics(registry, store, directory, circuits, dependencies);

        metrics.close();
        assertThatCode(metrics::close).doesNotThrowAnyException();

        store.update(new GatewayConfigCandidate(List.of(SERVICE_ROUTE, OTHER_SERVICE_ROUTE), List.of()));
        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));
        directory.remove(SERVICE);

        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();
        assertThat(registry.find(CONFIG_UPDATES).counters()).isEmpty();
    }

    @Test
    void constructionFailureRollsBackAlreadyInstalledObservers() {
        GatewayConfigStore store = store();
        store.onReconcile(circuits::reconcile);
        GatewayConfigSnapshot snapshot = store.current();
        ServiceDirectory directory = directory();
        dependencies.configure(Dependency.NACOS_CONFIG, true);

        GatewayConfigStore failingStore = mock(GatewayConfigStore.class);
        when(failingStore.current()).thenReturn(snapshot);
        when(failingStore.onPublish(any())).thenThrow(
                new IllegalStateException("test-only-initial-snapshot-failure"));

        assertThatThrownBy(() -> new StateMetrics(registry, failingStore, directory, circuits, dependencies))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("test-only-initial-snapshot-failure");

        // The circuit observer was installed before the failure and must have been rolled back.
        CircuitDecision.Allowed admission =
                (CircuitDecision.Allowed) circuits.admit(CIRCUIT_ROUTE.routeId(), NOW);
        circuits.record(CIRCUIT_ROUTE.routeId(), admission, CircuitResult.FAILURE, NOW);
        assertThat(registry.find(CIRCUIT_TRANSITIONS).counters()).isEmpty();

        // The directory observer must be rolled back as well.
        directory.replace(SERVICE, List.of(instance("A")));
        InstanceSelection selection = directory.selectForAttempt(SERVICE, Set.of(), NOW).orElseThrow();
        directory.recordAttempt(selection, AttemptOutcome.FAILURE);
        assertThat(registry.find(INSTANCE_HEALTH_EVENTS).counters()).isEmpty();

        // The dependency listener is registered last and was never installed.
        dependencies.update(Dependency.NACOS_CONFIG, DependencyState.UP, NOW);
        assertThat(registry.find(DEPENDENCY_EVENTS).counters()).isEmpty();
    }

    private double instanceGauge(String state) {
        return instanceGauge(SERVICE, state);
    }

    private double instanceGauge(String service, String state) {
        return registry.get(SERVICE_INSTANCES).tag("service", service).tag("state", state).gauge().value();
    }

    private static GatewayConfigStore store() {
        return new GatewayConfigStore(new GatewayConfigCandidate(List.of(CIRCUIT_ROUTE), List.of()), CLOCK);
    }

    private static ServiceDirectory directory() {
        return new ServiceDirectory(
                new InstanceHealthSettings(1, Duration.ofMillis(100), Duration.ofSeconds(1)), CLOCK);
    }

    private static UpstreamInstance instance(String id) {
        return instance(SERVICE, id);
    }

    private static UpstreamInstance instance(String service, String id) {
        return new UpstreamInstance(service, id, "127.0.0.1", 18082, 1.0, true, true, "http");
    }
}
