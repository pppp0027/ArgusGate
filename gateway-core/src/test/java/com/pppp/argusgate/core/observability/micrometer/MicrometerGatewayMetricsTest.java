package com.pppp.argusgate.core.observability.micrometer;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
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
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class MicrometerGatewayMetricsTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-07T04:05:06Z"), ZoneOffset.UTC);
    private static final List<String> FROZEN_NAMES = List.of(
            "argusgate.http.requests",
            "argusgate.http.request.duration",
            "argusgate.http.upstream.attempts",
            "argusgate.http.upstream.duration",
            "argusgate.http.retries",
            "argusgate.rate.limit.decisions",
            "argusgate.gray.decisions",
            "argusgate.gray.outcomes",
            "argusgate.circuit.state",
            "argusgate.circuit.transitions",
            "argusgate.circuit.rejections",
            "argusgate.instance.health.events",
            "argusgate.service.instances",
            "argusgate.config.version",
            "argusgate.config.routes",
            "argusgate.config.api.keys",
            "argusgate.config.updates",
            "argusgate.config.last.success.timestamp",
            "argusgate.dependency.state",
            "argusgate.dependency.events");

    private static final Route SERVICE_ROUTE = new Route("service-route", "/svc/**", Set.of("GET"),
            new UpstreamTarget.Service("demo-provider", ""), 0, AuthPolicy.NONE);
    private static final Route CIRCUIT_ROUTE = new Route("cb route/with spaces", "/cb/**", Set.of("GET"),
            URI.create("http://127.0.0.1:9"), 0, AuthPolicy.NONE, null,
            new ResiliencePolicy(null, null,
                    new CircuitBreakerPolicy(5, 1, 50, Duration.ofMillis(100), 1)));

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final GatewayConfigStore store = new GatewayConfigStore(
            new GatewayConfigCandidate(List.of(SERVICE_ROUTE, CIRCUIT_ROUTE), List.of()),
            CLOCK, new GatewayConfigCapabilities(true, true), null);
    private final ServiceDirectory directory = new ServiceDirectory();
    private final CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
    private final DependencyStateRegistry dependencies = new DependencyStateRegistry();

    @Test
    void recordsCountersAndTimersWithOnlyFrozenLowCardinalityLabels() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-07T04:05:06Z"));
        ServiceDirectory liveDirectory = new ServiceDirectory(
                new InstanceHealthSettings(1, Duration.ofMillis(100), Duration.ofSeconds(1)), clock);
        dependencies.configure(Dependency.NACOS_CONFIG, true);
        store.onReconcile(circuits::reconcile);
        MicrometerGatewayMetrics metrics = new MicrometerGatewayMetrics(
                registry, store, liveDirectory, circuits, dependencies);

        metrics.request("bad route/with spaces", "brew", "429", "RATE_LIMITED", "failure",
                "candidate", true, 2_000_000);
        metrics.request(null, "get", "200", "none", "success", null, false, 1_000_000);
        metrics.upstreamAttempt("bad route/with spaces", "candidate", "failure", true, true, 3_000_000);
        metrics.retry("bad route/with spaces", "status_503");
        metrics.rateLimit("rate route", "API_KEY", "degraded");
        metrics.grayDecision("bad route/with spaces", "candidate", "bucket");
        metrics.grayOutcome("bad route/with spaces", "fallback", "candidate_unavailable");

        String routeId = CIRCUIT_ROUTE.routeId();
        CircuitDecision.Allowed admission =
                (CircuitDecision.Allowed) circuits.admit(routeId, clock.instant());
        circuits.record(routeId, admission, CircuitResult.FAILURE, clock.instant());
        circuits.admit(routeId, clock.instant());

        liveDirectory.replace("demo-provider", List.of(new UpstreamInstance(
                "demo-provider", "instance-1", "127.0.0.1", 18082, 1.0, true, true, "http")));
        InstanceSelection selection = liveDirectory.selectForAttempt(
                "demo-provider", Set.of(), clock.instant()).orElseThrow();
        liveDirectory.recordAttempt(selection, AttemptOutcome.FAILURE);

        store.update(new GatewayConfigCandidate(List.of(SERVICE_ROUTE, CIRCUIT_ROUTE), List.of()));
        dependencies.update(Dependency.NACOS_CONFIG, DependencyState.UP,
                Instant.parse("2026-12-07T04:05:06Z"));

        Counter requests = registry.get("argusgate.http.requests")
                .tag("route", "bad_route_with_spaces").tag("method", "OTHER").tag("status", "429")
                .tag("error_code", "RATE_LIMITED").tag("outcome", "failure")
                .tag("cohort", "candidate").tag("fallback", "true").counter();
        assertThat(requests.count()).isEqualTo(1.0);
        assertThat(requests.getId().getTags()).extracting(Tag::getKey)
                .containsExactlyInAnyOrder(
                        "route", "method", "status", "error_code", "outcome", "cohort", "fallback");
        assertThat(registry.get("argusgate.http.requests").tag("route", "unmatched")
                .tag("method", "GET").tag("outcome", "success").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("argusgate.http.request.duration").tag("route", "bad_route_with_spaces")
                .timer().count()).isEqualTo(1);
        assertThat(registry.get("argusgate.http.request.duration").tag("route", "bad_route_with_spaces")
                .timer().totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(2.0);
        assertThat(registry.get("argusgate.http.upstream.attempts").tag("route", "bad_route_with_spaces")
                .tag("cohort", "candidate").tag("result", "failure")
                .tag("initial", "true").tag("http_5xx", "true").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("argusgate.http.upstream.duration").timer().count()).isEqualTo(1);
        assertThat(registry.get("argusgate.http.retries").tag("reason", "status_503").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("argusgate.rate.limit.decisions").tag("route", "rate_route")
                .tag("dimension", "api_key").tag("outcome", "degraded").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("argusgate.gray.decisions").tag("route", "bad_route_with_spaces")
                .tag("cohort", "candidate").tag("reason", "bucket").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("argusgate.gray.outcomes").tag("route", "bad_route_with_spaces")
                .tag("outcome", "fallback").tag("reason", "candidate_unavailable").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("argusgate.circuit.transitions").tag("route", "cb_route_with_spaces")
                .tag("from_state", "closed").tag("to_state", "open").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("argusgate.circuit.rejections").tag("state", "open").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("argusgate.instance.health.events").tag("service", "demo-provider")
                .tag("event", "ejected").tag("reason", "failure_threshold").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("argusgate.config.updates").tag("source", "static")
                .tag("result", "success").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("argusgate.dependency.events").tag("dependency", "nacos_config")
                .tag("event", "connection_restored").counter().count()).isEqualTo(1.0);
        FROZEN_NAMES.forEach(name -> assertThat(registry.find(name).meters())
                .as("frozen metric %s", name).isNotEmpty());
        metrics.close();
    }

    @Test
    void gaugesFollowLiveStateAndAreRemovedWithTheirRoutesAndServices() {
        dependencies.configure(Dependency.NACOS_CONFIG, true);
        store.onReconcile(circuits::reconcile);
        MicrometerGatewayMetrics metrics = metrics();

        assertThat(gauge("argusgate.config.version", "source", "static")).isEqualTo(1.0);
        assertThat(gauge("argusgate.config.routes")).isEqualTo(2.0);
        assertThat(gauge("argusgate.config.api.keys")).isZero();
        assertThat(gauge("argusgate.config.last.success.timestamp")).isPositive();
        assertThat(gauge("argusgate.dependency.state", "dependency", "nacos_config", "state", "down"))
                .isEqualTo(1.0);
        assertThat(gauge("argusgate.circuit.state", "route", "cb_route_with_spaces", "state", "closed"))
                .isEqualTo(1.0);
        assertThat(gauge("argusgate.service.instances", "service", "demo-provider", "state", "available"))
                .isZero();

        directory.replace("demo-provider", List.of(new UpstreamInstance(
                "demo-provider", "instance-1", "127.0.0.1", 18082, 1.0, true, true, "http")));
        assertThat(gauge("argusgate.service.instances", "service", "demo-provider", "state", "available"))
                .isEqualTo(1.0);
        assertThat(gauge("argusgate.service.instances", "service", "demo-provider", "state", "ejected"))
                .isZero();

        store.update(new GatewayConfigCandidate(List.of(SERVICE_ROUTE), List.of()));
        assertThat(gauge("argusgate.config.version", "source", "static")).isEqualTo(2.0);
        assertThat(gauge("argusgate.config.routes")).isEqualTo(1.0);
        assertThat(registry.find("argusgate.circuit.state").gauges()).isEmpty();
        assertThat(registry.get("argusgate.config.updates").tag("source", "static")
                .tag("result", "success").counter().count()).isEqualTo(1.0);

        dependencies.update(Dependency.NACOS_CONFIG, DependencyState.UP,
                Instant.parse("2026-12-07T04:05:06Z"));
        assertThat(gauge("argusgate.dependency.state", "dependency", "nacos_config", "state", "down"))
                .isZero();
        assertThat(gauge("argusgate.dependency.state", "dependency", "nacos_config", "state", "up"))
                .isEqualTo(1.0);
        assertThat(registry.get("argusgate.dependency.events").tag("dependency", "nacos_config")
                .tag("event", "connection_restored").counter().count()).isEqualTo(1.0);

        directory.remove("demo-provider");
        // The service is still referenced by the published config, so its gauge pair remains as
        // a zero-valued placeholder after the directory lifecycle is tombstoned.
        assertThat(registry.find("argusgate.service.instances").gauges()).hasSize(2);
        assertThat(gauge("argusgate.service.instances", "service", "demo-provider", "state", "available"))
                .isZero();
        metrics.close();
    }

    @Test
    void circuitObserverRecordsTransitionsRejectionsAndStateGauges() {
        store.onReconcile(circuits::reconcile);
        MicrometerGatewayMetrics metrics = metrics();
        Instant now = CLOCK.instant();
        String routeId = CIRCUIT_ROUTE.routeId();

        CircuitDecision.Allowed admission = (CircuitDecision.Allowed) circuits.admit(routeId, now);
        circuits.record(routeId, admission, CircuitResult.FAILURE, now);

        assertThat(gauge("argusgate.circuit.state", "route", "cb_route_with_spaces", "state", "open"))
                .isEqualTo(1.0);
        assertThat(gauge("argusgate.circuit.state", "route", "cb_route_with_spaces", "state", "closed"))
                .isZero();
        assertThat(registry.get("argusgate.circuit.transitions").tag("route", "cb_route_with_spaces")
                .tag("from_state", "closed").tag("to_state", "open").counter().count()).isEqualTo(1.0);

        assertThat(circuits.admit(routeId, now))
                .isInstanceOf(CircuitDecision.Rejected.class);
        assertThat(registry.get("argusgate.circuit.rejections").tag("route", "cb_route_with_spaces")
                .tag("state", "open").counter().count()).isEqualTo(1.0);
        metrics.close();
    }

    @Test
    void directoryObserverRecordsEjectionRecoveryAndLiveInstanceCounts() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-07T04:05:06Z"));
        ServiceDirectory liveDirectory = new ServiceDirectory(
                new InstanceHealthSettings(1, Duration.ofMillis(100), Duration.ofSeconds(1)), clock);
        MicrometerGatewayMetrics metrics = new MicrometerGatewayMetrics(
                registry, store, liveDirectory, circuits, dependencies);
        liveDirectory.replace("demo-provider", List.of(new UpstreamInstance(
                "demo-provider", "instance-1", "127.0.0.1", 18082, 1.0, true, true, "http")));
        assertThat(gauge("argusgate.service.instances", "service", "demo-provider", "state", "available"))
                .isEqualTo(1.0);

        InstanceSelection selection = liveDirectory.selectForAttempt(
                "demo-provider", Set.of(), clock.instant()).orElseThrow();
        liveDirectory.recordAttempt(selection, AttemptOutcome.FAILURE);
        assertThat(registry.get("argusgate.instance.health.events").tag("service", "demo-provider")
                .tag("event", "ejected").tag("reason", "failure_threshold").counter().count())
                .isEqualTo(1.0);
        assertThat(gauge("argusgate.service.instances", "service", "demo-provider", "state", "ejected"))
                .isEqualTo(1.0);

        clock.advance(Duration.ofMillis(100));
        InstanceSelection probe = liveDirectory.selectForAttempt(
                "demo-provider", Set.of(), clock.instant()).orElseThrow();
        assertThat(probe.probe()).isTrue();
        liveDirectory.recordAttempt(probe, AttemptOutcome.SUCCESS);
        assertThat(registry.get("argusgate.instance.health.events").tag("service", "demo-provider")
                .tag("event", "recovered").tag("reason", "probe_succeeded").counter().count())
                .isEqualTo(1.0);
        assertThat(gauge("argusgate.service.instances", "service", "demo-provider", "state", "available"))
                .isEqualTo(1.0);
        metrics.close();
    }

    @Test
    void closeUnregistersCircuitAndDirectoryObservers() {
        store.onReconcile(circuits::reconcile);
        MutableClock clock = new MutableClock(Instant.parse("2026-12-07T04:05:06Z"));
        ServiceDirectory liveDirectory = new ServiceDirectory(
                new InstanceHealthSettings(1, Duration.ofMillis(100), Duration.ofSeconds(1)), clock);
        MicrometerGatewayMetrics metrics = new MicrometerGatewayMetrics(
                registry, store, liveDirectory, circuits, dependencies);
        metrics.close();

        String routeId = CIRCUIT_ROUTE.routeId();
        CircuitDecision.Allowed admission = (CircuitDecision.Allowed) circuits.admit(routeId, clock.instant());
        circuits.record(routeId, admission, CircuitResult.FAILURE, clock.instant());
        assertThat(registry.find("argusgate.circuit.transitions").counters()).isEmpty();
        assertThat(registry.find("argusgate.circuit.rejections").counters()).isEmpty();

        liveDirectory.replace("late-service", List.of(new UpstreamInstance(
                "late-service", "late-1", "127.0.0.1", 18082, 1.0, true, true, "http")));
        assertThat(registry.find("argusgate.service.instances").tag("service", "late-service").gauges())
                .isEmpty();
        InstanceSelection selection = liveDirectory.selectForAttempt(
                "late-service", Set.of(), clock.instant()).orElseThrow();
        liveDirectory.recordAttempt(selection, AttemptOutcome.FAILURE);
        assertThat(registry.find("argusgate.instance.health.events").counters()).isEmpty();
    }

    @Test
    void telemetryFailuresNeverEscapeToTheCaller() {
        SimpleMeterRegistry failing = new SimpleMeterRegistry() {
            @Override
            public Counter counter(String name, String... tags) {
                throw new IllegalStateException("test-only-counter-failure");
            }
        };
        dependencies.configure(Dependency.NACOS_CONFIG, true);
        store.onReconcile(circuits::reconcile);
        MicrometerGatewayMetrics metrics = new MicrometerGatewayMetrics(
                failing, store, directory, circuits, dependencies);

        assertThatCode(() -> {
            metrics.request("route", "GET", "200", "none", "success", "none", false, 1);
            metrics.upstreamAttempt("route", "none", "success", true, false, 1);
            metrics.retry("route", "status_503");
            metrics.rateLimit("route", "ROUTE", "allowed");
            String routeId = CIRCUIT_ROUTE.routeId();
            CircuitDecision.Allowed admission =
                    (CircuitDecision.Allowed) circuits.admit(routeId, CLOCK.instant());
            circuits.record(routeId, admission, CircuitResult.FAILURE, CLOCK.instant());
            circuits.admit(routeId, CLOCK.instant());
            store.update(new GatewayConfigCandidate(List.of(SERVICE_ROUTE), List.of()));
            dependencies.update(Dependency.NACOS_CONFIG, DependencyState.UP, Instant.now());
        }).doesNotThrowAnyException();
        metrics.close();
    }

    @Test
    void closeIsIdempotent() {
        dependencies.configure(Dependency.NACOS_CONFIG, true);
        MicrometerGatewayMetrics metrics = metrics();

        metrics.close();
        assertThatCode(metrics::close).doesNotThrowAnyException();
    }

    private MicrometerGatewayMetrics metrics() {
        return new MicrometerGatewayMetrics(registry, store, directory, circuits, dependencies);
    }

    private double gauge(String name, String... tags) {
        return registry.get(name).tags(tags).gauge().value();
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
