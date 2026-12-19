package com.pppp.argusgate.core.management;

import java.time.Clock;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.llm.quota.TokenQuota;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.registry.DiscoveryReadiness;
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
    AccessLogBuffer accessLogBuffer() {
        return new AccessLogBuffer();
    }

    @Bean
    ConsoleEndpoint consoleEndpoint(ConsoleMetricsSampler sampler, GatewayConfigStore store,
                                    ServiceDirectory directory,
                                    ObjectProvider<ServiceSubscriptionCoordinator> discovery,
                                    AccessLogBuffer accessLogBuffer,
                                    ObjectProvider<TokenQuota> tokenQuota) {
        return new ConsoleEndpoint(sampler, store, directory, discovery.getIfAvailable(),
                accessLogBuffer, tokenQuota.getIfAvailable());
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    ConsoleMetricsSampler consoleMetricsSampler(ObjectProvider<MeterRegistry> registries) {
        return new ConsoleMetricsSampler(registries.getIfAvailable(), Clock.systemUTC());
    }

    @Bean
    ConfigSnapshotEndpoint configSnapshotEndpoint(GatewayConfigStore store) {
        return new ConfigSnapshotEndpoint(store);
    }
}
