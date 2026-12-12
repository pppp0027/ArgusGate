package com.pppp.argusgate.core.management;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static com.pppp.argusgate.core.observability.MetricsContract.CONFIG_UPDATES;
import static com.pppp.argusgate.core.observability.MetricsContract.SERVICE_INSTANCES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class ManagementConfigurationTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-07T04:05:06Z"), ZoneOffset.UTC);
    private static final Route ROUTE = new Route("demo", "/api/**", Set.of("GET"),
            URI.create("http://localhost:12345"), 0, AuthPolicy.NONE);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ManagementConfiguration.class)
            .withBean(GatewayLifecycleState.class, GatewayLifecycleState::new)
            .withBean(GatewayConfigStore.class, () -> new GatewayConfigStore(
                    new GatewayConfigCandidate(List.of(ROUTE), List.of()), CLOCK))
            .withBean(ServiceDirectory.class, ServiceDirectory::new)
            .withBean(CircuitBreakerRegistry.class, CircuitBreakerRegistry::new)
            .withBean(DependencyStateRegistry.class, DependencyStateRegistry::new);

    @Test
    void contextStartsAndClosesWithoutMeterRegistry() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            GatewayMetrics metrics = context.getBean(GatewayMetrics.class);
            assertThat(metrics).isSameAs(GatewayMetrics.NOOP);

            assertThatCode(() -> {
                metrics.request("route", "GET", "200", "none", "success", "none", false, 1);
                metrics.upstreamAttempt("route", "none", "success", true, false, 1);
                metrics.retry("route", "status_503");
                metrics.rateLimit("route", "ROUTE", "allowed");
            }).doesNotThrowAnyException();
        });
    }

    @Test
    void contextCloseUnregistersObserversWhenMeterRegistryIsPresent() {
        AtomicReference<NonClosingMeterRegistry> registry = new AtomicReference<>();
        AtomicReference<ServiceDirectory> directory = new AtomicReference<>();
        AtomicReference<GatewayConfigStore> store = new AtomicReference<>();

        runner.withBean(NonClosingMeterRegistry.class, NonClosingMeterRegistry::new)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    registry.set(context.getBean(NonClosingMeterRegistry.class));
                    directory.set(context.getBean(ServiceDirectory.class));
                    store.set(context.getBean(GatewayConfigStore.class));

                    directory.get().replace("observed", List.of(instance("observed")));
                    assertThat(registry.get().find(SERVICE_INSTANCES).gauges()).hasSize(2);

                    context.close();
                    context.close();

                    // Keep the registry usable after shutdown so observer activity stays visible.
                    registry.get().clear();
                    directory.get().replace("after-close", List.of(instance("after-close")));
                    assertThat(registry.get().find(SERVICE_INSTANCES).gauges()).isEmpty();

                    store.get().update(new GatewayConfigCandidate(List.of(ROUTE), List.of()));
                    assertThat(registry.get().find(CONFIG_UPDATES).counters()).isEmpty();
                });
    }

    private static UpstreamInstance instance(String service) {
        return new UpstreamInstance(service, "late-1", "127.0.0.1", 18082, 1.0, true, true, "http");
    }

    private static final class NonClosingMeterRegistry extends SimpleMeterRegistry {
        @Override
        public void close() {
            // Spring closes the registry after the metrics lifecycle; keep meters observable.
        }
    }
}
