package com.pppp.argusgate.core.management;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.Dependency;
import com.pppp.argusgate.core.dependency.DependencyState;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayHealthIndicatorsTest {

    private final GatewayConfigStore store = store();
    private final DependencyStateRegistry dependencies = new DependencyStateRegistry();
    private final GatewayLifecycleState lifecycle = new GatewayLifecycleState();

    @Test
    void livenessIgnoresDependencyFailuresButStopsWithTheBusinessLifecycle() {
        dependencies.configure(Dependency.NACOS_CONFIG, true);
        dependencies.configure(Dependency.REDIS, true);
        GatewayLivenessHealthIndicator liveness = new GatewayLivenessHealthIndicator(lifecycle);

        assertThat(liveness.health().getStatus()).isEqualTo(Status.UP);
        lifecycle.running();
        dependencies.update(Dependency.NACOS_CONFIG, DependencyState.DEGRADED, Instant.now());
        dependencies.update(Dependency.REDIS, DependencyState.DEGRADED, Instant.now());
        assertThat(liveness.health().getStatus()).isEqualTo(Status.UP);

        lifecycle.stopping();
        assertThat(liveness.health().getStatus()).isEqualTo(Status.DOWN);
        lifecycle.stopped();
        assertThat(liveness.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    void readinessIsDownUntilTheBusinessServerRuns() {
        GatewayReadinessHealthIndicator readiness = readiness(() -> true);
        assertThat(readiness.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(readiness.health().getDetails()).containsEntry("reason", "starting");

        lifecycle.running();
        assertThat(readiness.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void initialConfigurationAndDependencyGapsAreNotReady() {
        lifecycle.running();
        dependencies.configure(Dependency.NACOS_CONFIG, true);
        dependencies.configure(Dependency.NACOS_DISCOVERY, true);
        dependencies.configure(Dependency.REDIS, true);
        GatewayReadinessHealthIndicator readiness = readiness(() -> false);

        assertThat(readiness.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(readiness.health().getDetails()).containsEntry("reason", "nacos_config_not_loaded");

        dependencies.update(Dependency.NACOS_CONFIG, DependencyState.UP, Instant.parse("2026-12-07T00:00:00Z"));
        assertThat(readiness.health().getDetails()).containsEntry("reason", "nacos_discovery_initial_sync_pending");

        dependencies.update(Dependency.NACOS_DISCOVERY, DependencyState.DEGRADED, null);
        readiness = readiness(() -> true);
        assertThat(readiness.health().getDetails()).containsEntry("reason", "redis_not_connected");
    }

    @Test
    void runtimeDegradationStaysReadyAndOnlyAppearsInComponentDetails() {
        lifecycle.running();
        dependencies.configure(Dependency.NACOS_CONFIG, true);
        dependencies.configure(Dependency.NACOS_DISCOVERY, true);
        dependencies.configure(Dependency.REDIS, true);
        Instant lastSuccess = Instant.parse("2026-12-07T00:00:00Z");
        dependencies.update(Dependency.NACOS_CONFIG, DependencyState.DEGRADED, lastSuccess);
        dependencies.update(Dependency.NACOS_DISCOVERY, DependencyState.DEGRADED, lastSuccess);
        dependencies.update(Dependency.REDIS, DependencyState.DEGRADED, lastSuccess);
        GatewayReadinessHealthIndicator readiness = readiness(() -> true);

        Health health = readiness.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        String details = health.getDetails().toString();
        assertThat(details).contains("nacos_config", "nacos_discovery", "redis", "degraded",
                "2026-12-07T00:00:00Z");
        assertThat(details).doesNotContain("password", "token", "api", "127.0.0.1:8848", "redis://");
    }

    private GatewayReadinessHealthIndicator readiness(com.pppp.argusgate.core.registry.DiscoveryReadiness discovery) {
        return new GatewayReadinessHealthIndicator(lifecycle, store, dependencies, discovery);
    }

    private GatewayConfigStore store() {
        Route route = new Route("health-demo", "/api/**", Set.of("GET"), URI.create("http://127.0.0.1:9"),
                0, AuthPolicy.NONE);
        return new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of()), Clock.systemUTC());
    }
}
