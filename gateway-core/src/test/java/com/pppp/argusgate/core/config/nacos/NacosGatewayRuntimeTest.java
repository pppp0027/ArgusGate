package com.pppp.argusgate.core.config.nacos;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.Dependency;
import com.pppp.argusgate.core.dependency.DependencyState;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.registry.ServiceSubscriptionCoordinator;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NacosGatewayRuntimeTest {

    @Test
    void startWiresInitialAndUpdatedSnapshotServicesToSubscriptions() {
        NacosConfigSource source = mock(NacosConfigSource.class);
        ServiceSubscriptionCoordinator subscriptions = mock(ServiceSubscriptionCoordinator.class);
        GatewayConfigStore store = new GatewayConfigStore(
                candidate("first", "lb://demo-provider"), Clock.systemUTC(), true, null);
        NacosGatewayRuntime runtime = new NacosGatewayRuntime(source, store, subscriptions,
                new DependencyStateRegistry());
        try {
            runtime.start();
            runtime.start();
            store.update(candidate("second", "lb://other-service"));
            assertThat(runtime.isRunning()).isTrue();
        } finally {
            runtime.close();
        }
        // Verify Mockito interactions after close() stops the background argusgate-nacos-status thread.
        assertThat(runtime.isRunning()).isFalse();
        InOrder startup = inOrder(subscriptions, source);
        startup.verify(subscriptions).reconcile(1, Set.of("demo-provider"));
        startup.verify(source, times(1)).activate();
        verify(subscriptions).reconcile(2, Set.of("other-service"));
        verify(source).close();
        verify(subscriptions).close();
    }

    @Test
    void statusCheckFailureDoesNotPreventTheOtherCheckOrStopTheMonitorLoop() {
        NacosConfigSource source = mock(NacosConfigSource.class);
        ServiceSubscriptionCoordinator subscriptions = mock(ServiceSubscriptionCoordinator.class);
        GatewayConfigStore store = new GatewayConfigStore(
                candidate("first", "lb://demo-provider"), Clock.systemUTC(), true, null);
        doThrow(new IllegalStateException("test-only-monitor-failure")).when(source).checkConnection();
        NacosGatewayRuntime runtime = new NacosGatewayRuntime(source, store, subscriptions,
                new DependencyStateRegistry());
        try {
            runtime.checkConnectionsOnce();
            runtime.checkConnectionsOnce();

            verify(source, times(2)).checkConnection();
            verify(subscriptions, times(2)).checkConnection();
        } finally {
            runtime.close();
        }
        verify(source).close();
        verify(subscriptions).close();
    }

    @Test
    void discoveryStaysDegradedUntilCoordinatorConfirmsRecovery() {
        NacosConfigSource source = mock(NacosConfigSource.class);
        ServiceSubscriptionCoordinator subscriptions = mock(ServiceSubscriptionCoordinator.class);
        AtomicBoolean connected = new AtomicBoolean(true);
        AtomicBoolean degraded = new AtomicBoolean(true);
        AtomicReference<Instant> lastSuccess = new AtomicReference<>(Instant.parse("2026-12-16T00:00:00Z"));
        // Stub before start() so the background argusgate-nacos-status thread never races with Mockito stubbing.
        when(subscriptions.connected()).thenAnswer(invocation -> connected.get());
        when(subscriptions.degraded()).thenAnswer(invocation -> degraded.get());
        when(subscriptions.lastSuccessfulSync()).thenAnswer(invocation -> lastSuccess.get());
        GatewayConfigStore store = new GatewayConfigStore(
                candidate("first", "lb://demo-provider"), Clock.systemUTC(), true, null);
        DependencyStateRegistry dependencies = new DependencyStateRegistry();
        dependencies.configure(Dependency.NACOS_DISCOVERY, true);
        NacosGatewayRuntime runtime = new NacosGatewayRuntime(source, store, subscriptions, dependencies);
        try {
            runtime.start();

            runtime.checkConnectionsOnce();
            assertThat(dependencies.status(Dependency.NACOS_DISCOVERY).state())
                    .isEqualTo(DependencyState.DEGRADED);

            degraded.set(false);
            runtime.checkConnectionsOnce();
            assertThat(dependencies.status(Dependency.NACOS_DISCOVERY).state())
                    .isEqualTo(DependencyState.UP);
        } finally {
            runtime.close();
        }
        verify(subscriptions).reconcile(1, Set.of("demo-provider"));
    }

    private static GatewayConfigCandidate candidate(String id, String upstream) {
        return new GatewayConfigCandidate(List.of(new Route(id, "/api/**", Set.of("GET"),
                URI.create(upstream), 0, AuthPolicy.NONE)), List.of());
    }
}
