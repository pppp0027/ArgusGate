package com.pppp.argusgate.core.management;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.Dependency;
import com.pppp.argusgate.core.dependency.DependencyState;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.dependency.DependencyStatus;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.registry.DiscoveryReadiness;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

/**
 * Readiness answers whether this process can accept and serve requests. Initialization gaps make
 * it non-UP; runtime dependency degradation is reported in component details while cached config
 * and the business server can still serve. Health checks read only cached state.
 */
public final class GatewayReadinessHealthIndicator implements HealthIndicator {

    private final GatewayLifecycleState lifecycle;
    private final GatewayConfigStore configStore;
    private final DependencyStateRegistry dependencies;
    private final DiscoveryReadiness discovery;

    public GatewayReadinessHealthIndicator(GatewayLifecycleState lifecycle, GatewayConfigStore configStore,
                                           DependencyStateRegistry dependencies, DiscoveryReadiness discovery) {
        this.lifecycle = lifecycle;
        this.configStore = configStore;
        this.dependencies = dependencies;
        this.discovery = discovery;
    }

    @Override
    public Health health() {
        Map<String, Object> details = details();
        GatewayLifecycleState.Phase phase = lifecycle.phase();
        if (phase != GatewayLifecycleState.Phase.RUNNING) {
            return Health.down().withDetail("reason",
                    phase == GatewayLifecycleState.Phase.STARTING ? "starting" : "shutting_down")
                    .withDetails(details).build();
        }
        GatewayConfigSnapshot snapshot = configStore.current();
        if (snapshot == null) {
            return Health.down().withDetail("reason", "config_not_loaded").withDetails(details).build();
        }
        DependencyStatus config = dependencies.status(Dependency.NACOS_CONFIG);
        if (config.enabled() && config.state() == DependencyState.DOWN) {
            return Health.down().withDetail("reason", "nacos_config_not_loaded")
                    .withDetails(details).build();
        }
        DependencyStatus registry = dependencies.status(Dependency.NACOS_DISCOVERY);
        if (registry.enabled()) {
            if (discovery == null) {
                return Health.down().withDetail("reason", "nacos_discovery_not_initialized")
                        .withDetails(details).build();
            }
            if (!discovery.initialSyncAttempted()) {
                return Health.down().withDetail("reason", "nacos_discovery_initial_sync_pending")
                        .withDetails(details).build();
            }
        }
        DependencyStatus redis = dependencies.status(Dependency.REDIS);
        if (redis.enabled() && redis.state() == DependencyState.DOWN) {
            return Health.down().withDetail("reason", "redis_not_connected")
                    .withDetails(details).build();
        }
        return Health.up().withDetails(details).build();
    }

    private Map<String, Object> details() {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("phase", lifecycle.phase().name().toLowerCase(Locale.ROOT));
        GatewayConfigSnapshot snapshot = configStore.current();
        if (snapshot != null) {
            details.put("configVersion", snapshot.version());
        }
        List<Map<String, Object>> components = new ArrayList<>();
        for (DependencyStatus status : dependencies.snapshot().values()) {
            Map<String, Object> component = new LinkedHashMap<>();
            component.put("dependency", status.dependency().label());
            component.put("enabled", status.enabled());
            component.put("state", status.state().label());
            component.put("lastSuccess", status.lastSuccess() == null ? null
                    : DateTimeFormatter.ISO_INSTANT.format(status.lastSuccess()));
            components.add(component);
        }
        details.put("components", components);
        return details;
    }
}
