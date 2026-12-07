package com.pppp.argusgate.core.dependency;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DependencyStateRegistryTest {

    @Test
    void disabledDependenciesIgnoreRuntimeUpdates() {
        DependencyStateRegistry registry = new DependencyStateRegistry();
        List<DependencyEvent> events = new ArrayList<>();
        registry.onEvent(events::add);

        registry.update(Dependency.NACOS_CONFIG, DependencyState.UP, Instant.parse("2026-12-07T00:00:00Z"));
        registry.recordEvent(Dependency.REDIS, "connection_lost", "failure");

        assertThat(registry.status(Dependency.NACOS_CONFIG).state()).isEqualTo(DependencyState.DISABLED);
        assertThat(registry.status(Dependency.NACOS_CONFIG).enabled()).isFalse();
        assertThat(events).isEmpty();
    }

    @Test
    void connectionTransitionsEmitFixedEventsWithoutDuplicates() {
        DependencyStateRegistry registry = new DependencyStateRegistry();
        registry.configure(Dependency.NACOS_DISCOVERY, true);
        List<DependencyEvent> events = new ArrayList<>();
        registry.onEvent(events::add);
        Instant first = Instant.parse("2026-12-07T00:00:00Z");
        Instant second = Instant.parse("2026-12-07T00:01:00Z");

        registry.update(Dependency.NACOS_DISCOVERY, DependencyState.UP, first);
        registry.update(Dependency.NACOS_DISCOVERY, DependencyState.UP, second);
        registry.update(Dependency.NACOS_DISCOVERY, DependencyState.DEGRADED, second);
        registry.update(Dependency.NACOS_DISCOVERY, DependencyState.UP, second);

        assertThat(events).containsExactly(
                new DependencyEvent(Dependency.NACOS_DISCOVERY, "connection_restored", "success"),
                new DependencyEvent(Dependency.NACOS_DISCOVERY, "connection_lost", "failure"),
                new DependencyEvent(Dependency.NACOS_DISCOVERY, "connection_restored", "success"));
        assertThat(registry.status(Dependency.NACOS_DISCOVERY).lastSuccess()).isEqualTo(second);
    }

    @Test
    void snapshotIsUnmodifiableAndFollowsDependencyDeclarationOrder() {
        DependencyStateRegistry registry = new DependencyStateRegistry();
        Map<Dependency, DependencyStatus> snapshot = registry.snapshot();

        assertThat(snapshot.keySet()).containsExactly(Dependency.values());
        assertThatThrownBy(() -> snapshot.put(Dependency.REDIS, snapshot.get(Dependency.REDIS)))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void listenerFailuresDoNotPreventOtherListenersOrUpdates() {
        DependencyStateRegistry registry = new DependencyStateRegistry();
        registry.configure(Dependency.REDIS, true);
        AtomicInteger observed = new AtomicInteger();
        registry.onEvent(event -> {
            throw new IllegalStateException("test-only-listener-failure");
        });
        registry.onEvent(event -> observed.incrementAndGet());

        registry.update(Dependency.REDIS, DependencyState.UP, Instant.now());
        registry.recordEvent(Dependency.REDIS, "sync_failed", "failure");

        assertThat(observed).hasValue(2);
        assertThat(registry.status(Dependency.REDIS).state()).isEqualTo(DependencyState.UP);
    }
}
