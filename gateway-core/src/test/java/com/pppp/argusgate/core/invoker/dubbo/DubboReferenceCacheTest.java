package com.pppp.argusgate.core.invoker.dubbo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.pppp.argusgate.core.invoker.UpstreamCallException;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.apache.dubbo.rpc.service.GenericService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DubboReferenceCacheTest {
    @Test void concurrentFirstUseCreatesOneReference() throws Exception {
        AtomicInteger creations = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var reference = new FakeReference();
        var callers = Executors.newFixedThreadPool(8);
        try (var cache = new DubboReferenceCache(2, key -> {
            creations.incrementAndGet(); entered.countDown(); await(release); return reference;
        })) {
            List<CompletableFuture<GenericService>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(CompletableFuture.supplyAsync(() -> {
                    try (var lease = cache.acquire(key("echo"), 1)) { return lease.service(); }
                    catch (InterruptedException failure) { throw new AssertionError(failure); }
                }, callers));
            }
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            for (var result : results) { assertThat(result.get(2, TimeUnit.SECONDS)).isSameAs(reference.service()); }
            assertThat(creations).hasValue(1);
        } finally { release.countDown(); callers.shutdownNow(); }
        assertThat(reference.closed).hasValue(1);
    }

    @Test void capacityClosesLeastRecentlyUsedReferenceBeforeReplacementCreation() {
        List<String> events = new ArrayList<>();
        try (var cache = new DubboReferenceCache(1, key -> {
            events.add("create-" + key.service());
            return new FakeReference() {
                @Override public void close() { events.add("close-" + key.service()); super.close(); }
            };
        })) {
            use(cache, key("first"));
            use(cache, key("second"));
            assertThat(events).containsExactly("create-first", "close-first", "create-second");
        }
    }

    @Test void failedCreationIsNotCachedAndDoesNotLeakProviderFailureDetails() {
        AtomicInteger creations = new AtomicInteger();
        try (var cache = new DubboReferenceCache(1, key -> {
            if (creations.incrementAndGet() == 1) { throw new IllegalStateException("private provider failure"); }
            return new FakeReference();
        })) {
            assertThatThrownBy(() -> use(cache, key("echo"))).isInstanceOfSatisfying(UpstreamCallException.class,
                    failure -> {
                        assertThat(failure.getCause()).isNull();
                        assertThat(failure.getMessage()).doesNotContain("private");
                    });
            use(cache, key("echo"));
            assertThat(creations).hasValue(2);
        }
    }

    @Test void retirementKeepsServingLeasedAndOldSnapshotRequestsOnly() {
        FakeReference reference = new FakeReference();
        try (var cache = new DubboReferenceCache(2, key -> reference)) {
            var lease = acquire(cache, key("echo"), 1);
            cache.reconcile(routeRetired(2, key("echo")));
            assertThat(reference.closed).hasValue(0);
            var oldLease = acquire(cache, key("echo"), 1);
            assertThatThrownBy(() -> acquire(cache, key("echo"), 2)).isInstanceOf(UpstreamCallException.class);
            lease.close();
            assertThat(reference.closed).hasValue(0);
            oldLease.close();
            assertThat(reference.closed).hasValue(1);
            assertThatThrownBy(() -> acquire(cache, key("echo"), 2)).isInstanceOf(UpstreamCallException.class);
        }
    }

    @Test void instanceRetirementIgnoresSnapshotVersionAndClosesAfterUse() {
        AtomicInteger creations = new AtomicInteger();
        FakeReference reference = new FakeReference();
        try (var cache = new DubboReferenceCache(2, key -> {
            creations.incrementAndGet();
            return reference;
        })) {
            var lease = acquire(cache, key("echo"), 1);
            cache.reconcile(instanceRetired(2, key("echo")));
            var late = acquire(cache, key("echo"), 9);
            lease.close();
            assertThat(reference.closed).hasValue(0);
            late.close();
            assertThat(reference.closed).hasValue(1);
            try (var recreated = acquire(cache, key("echo"), 9)) {
                assertThat(recreated.service()).isSameAs(reference.service());
            }
            assertThat(creations).hasValue(2);
            assertThat(reference.closed).hasValue(2);
        }
    }

    @Test void retirementDuringCreationServesOldSnapshotWaitersOnly() throws Exception {
        AtomicInteger creations = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeReference reference = new FakeReference();
        var callers = Executors.newFixedThreadPool(2);
        try (var cache = new DubboReferenceCache(1, key -> {
            creations.incrementAndGet(); entered.countDown(); await(release); return reference;
        })) {
            var oldRequest = callers.submit(() -> acquire(cache, key("echo"), 1));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            cache.reconcile(routeRetired(2, key("echo")));
            var newRequest = callers.submit(() -> acquire(cache, key("echo"), 2));
            assertThatThrownBy(() -> newRequest.get(2, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(UpstreamCallException.class);
            release.countDown();
            var lease = oldRequest.get(2, TimeUnit.SECONDS);
            assertThat(reference.closed).hasValue(0);
            lease.close();
            assertThat(reference.closed).hasValue(1);
            assertThat(creations).hasValue(1);
        } finally { release.countDown(); callers.shutdownNow(); }
    }

    @Test void oldSnapshotCreatesImmediatelyRetiredEntryAfterScan() {
        AtomicInteger creations = new AtomicInteger();
        FakeReference reference = new FakeReference();
        try (var cache = new DubboReferenceCache(1, key -> {
            creations.incrementAndGet();
            return reference;
        })) {
            cache.reconcile(routeRetired(2, key("echo")));
            try (var lease = acquire(cache, key("echo"), 1)) {
                assertThat(lease.service()).isSameAs(reference.service());
            }
            assertThat(reference.closed).hasValue(1);
            assertThat(creations).hasValue(1);
        }
    }

    @Test void revalidationRestoresReuseWhileGenerationIsStillOpen() {
        FakeReference reference = new FakeReference();
        try (var cache = new DubboReferenceCache(1, key -> reference)) {
            var lease = acquire(cache, key("echo"), 1);
            cache.reconcile(routeRetired(2, key("echo")));
            cache.reconcile(valid(3, key("echo")));
            var current = acquire(cache, key("echo"), 3);
            lease.close();
            current.close();
            assertThat(reference.closed).hasValue(0);
        }
        assertThat(reference.closed).hasValue(1);
    }

    @Test void closedGenerationIsNotResurrectedByRevalidation() {
        AtomicInteger creations = new AtomicInteger();
        try (var cache = new DubboReferenceCache(2, key -> {
            creations.incrementAndGet();
            return new FakeReference();
        })) {
            use(cache, key("echo"));
            cache.reconcile(routeRetired(2, key("echo")));
            cache.reconcile(valid(3, key("echo")));
            use(cache, key("echo"));
            assertThat(creations).hasValue(2);
        }
    }

    @Test void concurrentLeaseReleasesCloseRetiredReferenceOnce() throws Exception {
        FakeReference reference = new FakeReference();
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try (var cache = new DubboReferenceCache(2, key -> reference)) {
            var first = acquire(cache, key("echo"), 1);
            var second = acquire(cache, key("echo"), 1);
            cache.reconcile(routeRetired(2, key("echo")));
            var one = pool.submit(() -> { barrier.await(); first.close(); first.close(); return null; });
            var two = pool.submit(() -> { barrier.await(); second.close(); second.close(); return null; });
            one.get(2, TimeUnit.SECONDS);
            two.get(2, TimeUnit.SECONDS);
            assertThat(reference.closed).hasValue(1);
        } finally { pool.shutdownNow(); }
    }

    @Test void capacityFullOfLeasesFailsFastWithoutClosingInUseReferences() {
        FakeReference reference = new FakeReference();
        try (var cache = new DubboReferenceCache(1, key -> reference)) {
            var lease = acquire(cache, key("first"), 1);
            assertThatThrownBy(() -> acquire(cache, key("second"), 1))
                    .isInstanceOf(UpstreamCallException.class);
            assertThat(reference.closed).hasValue(0);
            lease.close();
        }
        assertThat(reference.closed).hasValue(1);
    }

    @Test void closingGenerationsCountAgainstCapacityWhileReplacementIsCreated() throws Exception {
        var slow = new BlockingCloseReference();
        var pool = Executors.newFixedThreadPool(3);
        try (var cache = new DubboReferenceCache(1,
                key -> "first".equals(key.service()) ? slow : new FakeReference())) {
            use(cache, key("first"));
            var evicting = pool.submit(() -> { use(cache, key("second")); return null; });
            assertThat(slow.closeEntered.await(2, TimeUnit.SECONDS)).isTrue();
            var third = pool.submit(() -> acquire(cache, key("third"), 1));
            assertThatThrownBy(() -> third.get(1, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(UpstreamCallException.class);
            slow.releaseClose.countDown();
            evicting.get(3, TimeUnit.SECONDS);
            assertThat(slow.closed).hasValue(1);
        } finally {
            slow.releaseClose.countDown();
            pool.shutdownNow();
        }
    }

    @Test void retirementClosesOutsideCacheMonitor() throws Exception {
        var slow = new BlockingCloseReference();
        var pool = Executors.newFixedThreadPool(2);
        try (var cache = new DubboReferenceCache(2,
                key -> "echo".equals(key.service()) ? slow : new FakeReference())) {
            use(cache, key("echo"));
            var retiring = pool.submit(() -> { cache.reconcile(routeRetired(2, key("echo"))); return null; });
            assertThat(slow.closeEntered.await(2, TimeUnit.SECONDS)).isTrue();
            var other = pool.submit(() -> { use(cache, key("other")); return null; });
            assertThat(other.get(1, TimeUnit.SECONDS)).isNull();
            slow.releaseClose.countDown();
            retiring.get(2, TimeUnit.SECONDS);
            assertThat(slow.closed).hasValue(1);
            assertThatThrownBy(() -> acquire(cache, key("echo"), 2)).isInstanceOf(UpstreamCallException.class);
        } finally {
            slow.releaseClose.countDown();
            pool.shutdownNow();
        }
    }

    @Test void closeRejectsNewAcquiresAndCreations() {
        AtomicInteger creations = new AtomicInteger();
        var cache = new DubboReferenceCache(1, key -> {
            creations.incrementAndGet();
            return new FakeReference();
        });
        cache.close();
        cache.close();
        assertThatThrownBy(() -> acquire(cache, key("echo"), 1)).isInstanceOf(UpstreamCallException.class);
        assertThat(creations).hasValue(0);
    }

    @Test void closeWaitsForReleasedLeasesBeforeClosing() throws Exception {
        FakeReference reference = new FakeReference();
        var cache = new DubboReferenceCache(1, key -> reference);
        var lease = acquire(cache, key("echo"), 1);
        var closing = CompletableFuture.runAsync(cache::close);
        lease.close();
        closing.get(3, TimeUnit.SECONDS);
        assertThat(reference.closed).hasValue(1);
    }

    @Test void closeForceClosesAfterBoundedWaitAndLateReleaseIsSafe() {
        FakeReference reference = new FakeReference();
        var cache = new DubboReferenceCache(1, key -> reference);
        var lease = acquire(cache, key("echo"), 1);
        cache.close();
        assertThat(reference.closed).hasValue(1);
        lease.close();
        assertThat(reference.closed).hasValue(1);
        assertThatThrownBy(() -> acquire(cache, key("echo"), 1)).isInstanceOf(UpstreamCallException.class);
    }

    @Test void referenceKeyRoundsFixedTimeoutUpToStableWholeMilliseconds() {
        UpstreamTarget.Dubbo target = new UpstreamTarget.Dubbo("demo", "com.example.Fixture", "echo",
                List.of(), "", "", true);
        UpstreamInstance instance = new UpstreamInstance("demo", "one", "127.0.0.1", 1234, 1, true, true, "dubbo");
        assertThat(DubboReferenceCache.Key.of(target, instance, Duration.ofNanos(1_500_500_000)).timeoutMillis())
                .isEqualTo(1501);
        assertThat(DubboReferenceCache.Key.of(target, instance, Duration.ofNanos(1_500_500_000)))
                .isEqualTo(DubboReferenceCache.Key.of(target, instance, Duration.ofNanos(1_500_500_000)));
        assertThat(DubboReferenceCache.Key.of(target, instance, Duration.ofNanos(1)).timeoutMillis())
                .isEqualTo(1);
        assertThat(DubboReferenceCache.Key.of(target, instance, Duration.ofNanos(999_999)).timeoutMillis())
                .isEqualTo(1);
        assertThat(DubboReferenceCache.Key.of(target, instance, Duration.ofMillis(1500)).timeoutMillis())
                .isEqualTo(1500);
        assertThat(DubboReferenceCache.Key.of(target, instance, Duration.ofSeconds(Long.MAX_VALUE)).timeoutMillis())
                .isEqualTo(Integer.MAX_VALUE);
    }

    static ReferenceRetirementView valid(long version, DubboReferenceCache.Key key) {
        return new ReferenceRetirementView(version,
                Map.of(key.service(), Set.of(new ReferenceRetirementView.RouteIdentity(
                        key.interfaceName(), key.group(), key.version()))),
                Map.of(key.service(), Set.of(new ReferenceRetirementView.InstanceAddress(
                        key.host(), key.port()))));
    }

    static ReferenceRetirementView routeRetired(long version, DubboReferenceCache.Key key) {
        return new ReferenceRetirementView(version, Map.of(),
                Map.of(key.service(), Set.of(new ReferenceRetirementView.InstanceAddress(
                        key.host(), key.port()))));
    }

    static ReferenceRetirementView instanceRetired(long version, DubboReferenceCache.Key key) {
        return new ReferenceRetirementView(version,
                Map.of(key.service(), Set.of(new ReferenceRetirementView.RouteIdentity(
                        key.interfaceName(), key.group(), key.version()))),
                Map.of());
    }

    static DubboReferenceCache.Lease acquire(DubboReferenceCache cache,
                                             DubboReferenceCache.Key key, long requestSnapshotVersion) {
        try { return cache.acquire(key, requestSnapshotVersion); }
        catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    static void use(DubboReferenceCache cache, DubboReferenceCache.Key key) {
        acquire(cache, key, 1).close();
    }

    static void await(CountDownLatch latch) {
        try { if (!latch.await(3, TimeUnit.SECONDS)) { throw new AssertionError("latch timed out"); } }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }

    static DubboReferenceCache.Key key(String service) {
        return new DubboReferenceCache.Key(service, "com.example.Fixture", "", "", "127.0.0.1", 1234, 1000);
    }

    static class FakeReference implements DubboReferenceCache.Reference {
        final AtomicInteger closed = new AtomicInteger();
        private final GenericService service = (method, types, args) -> null;
        public GenericService service() { return service; }
        public void close() { closed.incrementAndGet(); }
    }

    static final class BlockingCloseReference implements DubboReferenceCache.Reference {
        final CountDownLatch closeEntered = new CountDownLatch(1);
        final CountDownLatch releaseClose = new CountDownLatch(1);
        final AtomicInteger closed = new AtomicInteger();
        private final GenericService service = (method, types, args) -> null;
        public GenericService service() { return service; }
        public void close() {
            closeEntered.countDown();
            await(releaseClose);
            closed.incrementAndGet();
        }
    }
}
