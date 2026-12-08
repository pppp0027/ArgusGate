package com.pppp.argusgate.core.management;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.registry.DiscoveryReadiness;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Actuator-facing management plane: metrics adapter, health indicators and the read-only snapshot. */
@Configuration(proxyBeanMethods = false)
public class ManagementConfiguration {

    @Bean(destroyMethod = "close")
    GatewayMetricsLifecycle gatewayMetricsLifecycle(ObjectProvider<MeterRegistry> meterRegistries,
                                                    GatewayConfigStore configStore, ServiceDirectory directory,
                                                    CircuitBreakerRegistry circuits,
                                                    DependencyStateRegistry dependencies) {
        MeterRegistry registry = meterRegistries.getIfAvailable();
        return registry == null ? GatewayMetricsLifecycle.noop()
                : GatewayMetricsLifecycle.micrometer(registry, configStore, directory, circuits, dependencies);
    }

    @Bean
    GatewayMetrics gatewayMetrics(GatewayMetricsLifecycle lifecycle) {
        return lifecycle.metrics();
    }

    @Bean
    GatewayLivenessHealthIndicator argusgateLiveness(GatewayLifecycleState lifecycle) {
        return new GatewayLivenessHealthIndicator(lifecycle);
    }

    @Bean
    GatewayReadinessHealthIndicator argusgateReadiness(GatewayLifecycleState lifecycle, GatewayConfigStore store,
                                                      DependencyStateRegistry dependencies,
                                                      ObjectProvider<DiscoveryReadiness> discovery) {
        return new GatewayReadinessHealthIndicator(lifecycle, store, dependencies, discovery.getIfAvailable());
    }

    @Bean
    ConfigSnapshotEndpoint configSnapshotEndpoint(GatewayConfigStore store) {
        return new ConfigSnapshotEndpoint(store);
    }
}
