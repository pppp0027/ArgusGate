package com.pppp.argusgate.core.management;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.observability.micrometer.MicrometerGatewayMetrics;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.ServiceSubscriptionCoordinator;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Actuator-facing management plane: metrics adapter, health indicators and the read-only snapshot. */
@Configuration(proxyBeanMethods = false)
public class ManagementConfiguration {

    @Bean
    GatewayMetrics gatewayMetrics(ObjectProvider<MeterRegistry> meterRegistries, GatewayConfigStore configStore,
                                  ServiceDirectory directory, CircuitBreakerRegistry circuits,
                                  DependencyStateRegistry dependencies) {
        MeterRegistry registry = meterRegistries.getIfAvailable();
        return registry == null ? GatewayMetrics.NOOP
                : new MicrometerGatewayMetrics(registry, configStore, directory, circuits, dependencies);
    }

    @Bean
    GatewayLivenessHealthIndicator argusgateLiveness(GatewayLifecycleState lifecycle) {
        return new GatewayLivenessHealthIndicator(lifecycle);
    }

    @Bean
    GatewayReadinessHealthIndicator argusgateReadiness(GatewayLifecycleState lifecycle, GatewayConfigStore store,
                                                      DependencyStateRegistry dependencies,
                                                      ObjectProvider<ServiceSubscriptionCoordinator> subscriptions) {
        return new GatewayReadinessHealthIndicator(lifecycle, store, dependencies, subscriptions.getIfAvailable());
    }

    @Bean
    ConfigSnapshotEndpoint configSnapshotEndpoint(GatewayConfigStore store) {
        return new ConfigSnapshotEndpoint(store);
    }
}
