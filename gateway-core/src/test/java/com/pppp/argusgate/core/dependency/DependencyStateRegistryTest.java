package com.pppp.argusgate.core.dependency;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.pppp.argusgate.core.observability.ObservationHandle;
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

    @Test
    void concurrentUpdatesKeepLastSuccessMonotonicAndTransitionsOrdered() throws Exception {
        DependencyStateRegistry registry = new DependencyStateRegistry();
        registry.configure(Dependency.REDIS, true);
        List<DependencyEvent> events = new CopyOnWriteArrayList<>();
        registry.onEvent(events::add);
        Instant base = Instant.parse("2026-12-07T00:00:00Z");
        int workers = 4;
        int updates = 100;
        ExecutorService threads = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int worker = 0; worker < workers; worker++) {
                int id = worker;
                futures.add(threads.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    for (int round = 0; round < updates; round++) {
                        registry.update(Dependency.REDIS, (id + round) % 2 == 0
                                        ? DependencyState.UP : DependencyState.DOWN,
                                base.plusSeconds((long) id * updates + round));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            threads.shutdownNow();
            assertThat(threads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }

        Instant latest = base.plusSeconds((long) (workers - 1) * updates + updates - 1);
        assertThat(registry.status(Dependency.REDIS).lastSuccess()).isEqualTo(latest);
        assertThat(events).isNotEmpty();
        assertThat(events.get(0).event()).isEqualTo("connection_restored");
        for (int i = 1; i < events.size(); i++) {
            assertThat(events.get(i).event()).isNotEqualTo(events.get(i - 1).event());
        }
        boolean lastRestored = events.get(events.size() - 1).event().equals("connection_restored");
        assertThat(registry.status(Dependency.REDIS).state())
                .isEqualTo(lastRestored ? DependencyState.UP : DependencyState.DOWN);
    }

    @Test
    void blockedListenerDoesNotBlockStatePublicationAndEventsStayOrdered() throws Exception {
        DependencyStateRegistry registry = new DependencyStateRegistry();
        registry.configure(Dependency.REDIS, true);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger firstCalls = new AtomicInteger();
        registry.onEvent(event -> {
            if (firstCalls.incrementAndGet() == 1) {
                entered.countDown();
                await(release, "blocked listener");
            }
        });
        List<DependencyEvent> observed = new CopyOnWriteArrayList<>();
        registry.onEvent(observed::add);
        Instant first = Instant.parse("2030-01-01T00:00:00Z");
        Instant second = first.plusSeconds(1);

        ExecutorService threads = Executors.newFixedThreadPool(2);
        Future<?> restore = threads.submit(() -> registry.update(Dependency.REDIS, DependencyState.UP, first));
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            Future<?> loss = threads.submit(() -> registry.update(Dependency.REDIS, DependencyState.DOWN, second));

            // The second compute commits while the first listener still blocks; only emission waits.
            awaitState(registry, Dependency.REDIS, DependencyState.DOWN);
            assertThat(registry.status(Dependency.REDIS).lastSuccess()).isEqualTo(second);

            release.countDown();
            restore.get(5, TimeUnit.SECONDS);
            loss.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            threads.shutdownNow();
            assertThat(threads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(observed).containsExactly(
                new DependencyEvent(Dependency.REDIS, "connection_restored", "success"),
                new DependencyEvent(Dependency.REDIS, "connection_lost", "failure"));
        assertThat(registry.status(Dependency.REDIS).state()).isEqualTo(DependencyState.DOWN);
    }

    @Test
    void duplicateStatesEmitNothingAndOlderLastSuccessNeverMovesItBackwards() {
        DependencyStateRegistry registry = new DependencyStateRegistry();
        registry.configure(Dependency.REDIS, true);
        List<DependencyEvent> events = new ArrayList<>();
        registry.onEvent(events::add);
        Instant newest = Instant.parse("2030-01-01T00:01:00Z");
        Instant older = Instant.parse("2030-01-01T00:00:00Z");

        registry.update(Dependency.REDIS, DependencyState.UP, newest);
        registry.update(Dependency.REDIS, DependencyState.UP, older);
        assertThat(registry.status(Dependency.REDIS).lastSuccess()).isEqualTo(newest);

        registry.update(Dependency.REDIS, DependencyState.DOWN, older);
        assertThat(registry.status(Dependency.REDIS).lastSuccess()).isEqualTo(newest);
        assertThat(events).containsExactly(
                new DependencyEvent(Dependency.REDIS, "connection_restored", "success"),
                new DependencyEvent(Dependency.REDIS, "connection_lost", "failure"));
    }

    @Test
    void handleCloseRemovesOnlyItsOwnListenerAndIsIdempotent() {
        DependencyStateRegistry registry = new DependencyStateRegistry();
        registry.configure(Dependency.REDIS, true);
        AtomicInteger removedCalls = new AtomicInteger();
        ObservationHandle removed = registry.onEvent(event -> removedCalls.incrementAndGet());
        List<DependencyEvent> retained = new ArrayList<>();
        registry.onEvent(retained::add);

        removed.close();
        removed.close();
        registry.update(Dependency.REDIS, DependencyState.UP, Instant.parse("2030-01-01T00:00:00Z"));

        assertThat(removedCalls).hasValue(0);
        assertThat(retained).containsExactly(
                new DependencyEvent(Dependency.REDIS, "connection_restored", "success"));
    }

    private static void awaitState(DependencyStateRegistry registry, Dependency dependency,
                                   DependencyState expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (registry.status(dependency).state() != expected) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("dependency state did not become " + expected);
            }
            Thread.onSpinWait();
        }
    }

    private static void await(CountDownLatch latch, String name) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError(name + " was not released");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }
}
