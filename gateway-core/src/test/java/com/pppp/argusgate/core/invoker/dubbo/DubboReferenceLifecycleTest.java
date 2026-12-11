package com.pppp.argusgate.core.invoker.dubbo;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.core.config.GatewayConfigCapabilities;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DubboReferenceLifecycleTest {
    private static final Clock CLOCK = Clock.systemUTC();

    @Test void viewTracksRouteAndInstanceValidityWithoutReadingItPerAcquire() {
        var target = new UpstreamTarget.Dubbo("demo", "com.example.Fixture", "echo", List.of(), "", "", true);
        var dubboRoute = new Route("dubbo", "/rpc", Set.of("POST"), target, 0, AuthPolicy.NONE);
        var httpRoute = new Route("http", "/health", Set.of("GET"), URI.create("http://localhost:8080"),
                0, AuthPolicy.NONE);
        var store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(dubboRoute), List.of()), CLOCK,
                new GatewayConfigCapabilities(true, true, true), null);
        var directory = new ServiceDirectory();
        var instance = new UpstreamInstance("demo", "one", "127.0.0.1", 1234, 1, true, true, "dubbo");
        directory.replace("demo", List.of(instance));
        var key = DubboReferenceCache.Key.of(target, instance, Duration.ofSeconds(1));
        try (var cache = new DubboReferenceCache(4, ignored -> new DubboReferenceCacheTest.FakeReference());
             var lifecycle = new DubboReferenceLifecycle(store, directory, cache)) {
            assertThat(lifecycle.retirementView().version()).isEqualTo(1);
            assertThat(lifecycle.retirementView().judge(key))
                    .isEqualTo(ReferenceRetirementView.Validity.VALID);

            store.update(new GatewayConfigCandidate(List.of(httpRoute), List.of()));
            var missingRoute = lifecycle.retirementView();
            assertThat(missingRoute.version()).isEqualTo(2);
            assertThat(missingRoute.judge(key)).isEqualTo(ReferenceRetirementView.Validity.ROUTE_RETIRED);

            store.update(new GatewayConfigCandidate(List.of(dubboRoute), List.of()));
            directory.replace("demo", List.of(new UpstreamInstance("demo", "two", "127.0.0.1", 5678,
                    1, true, true, "dubbo")));
            assertThat(lifecycle.retirementView().judge(key))
                    .isEqualTo(ReferenceRetirementView.Validity.INSTANCE_RETIRED);

            directory.replace("demo", List.of(instance));
            assertThat(lifecycle.retirementView().judge(key))
                    .isEqualTo(ReferenceRetirementView.Validity.VALID);
        }
    }
}
