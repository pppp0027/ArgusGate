package com.pppp.argusgate.core.invoker.dubbo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.pppp.argusgate.core.invoker.UpstreamCallException;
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
                results.add(CompletableFuture.supplyAsync(() -> get(cache, key("echo")), callers));
            }
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            for (var result : results) { assertThat(result.get(2, TimeUnit.SECONDS)).isSameAs(reference.service()); }
            assertThat(creations).hasValue(1);
        } finally { release.countDown(); callers.shutdownNow(); }
        assertThat(reference.closed).hasValue(1);
    }

    @Test void capacityClosesLeastRecentlyUsedReferenceBeforeReplacementCreation() throws Exception {
        List<String> events = new ArrayList<>();
        try (var cache = new DubboReferenceCache(1, key -> {
            events.add("create-" + key.service());
            return new FakeReference() {
                @Override public void close() { events.add("close-" + key.service()); super.close(); }
            };
        })) {
            cache.get(key("first"));
            cache.get(key("second"));
            assertThat(events).containsExactly("create-first", "close-first", "create-second");
        }
    }

    @Test void failedCreationIsNotCachedAndDoesNotLeakProviderFailureDetails() throws Exception {
        AtomicInteger creations = new AtomicInteger();
        try (var cache = new DubboReferenceCache(1, key -> {
            if (creations.incrementAndGet() == 1) { throw new IllegalStateException("private provider failure"); }
            return new FakeReference();
        })) {
            assertThatThrownBy(() -> cache.get(key("echo"))).isInstanceOfSatisfying(UpstreamCallException.class,
                    failure -> {
                        assertThat(failure.getCause()).isNull();
                        assertThat(failure.getMessage()).doesNotContain("private");
                    });
            assertThat(cache.get(key("echo"))).isNotNull();
            assertThat(creations).hasValue(2);
        }
    }

    @Test void retirementDuringCreationClosesLateReferenceAndForbidsOldRequestRecreation() throws Exception {
        AtomicBoolean valid = new AtomicBoolean(true);
        AtomicInteger creations = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        FakeReference reference = new FakeReference();
        var callers = Executors.newSingleThreadExecutor();
        try (var cache = new DubboReferenceCache(1, key -> {
            creations.incrementAndGet(); entered.countDown(); await(release); return reference;
        })) {
            cache.admission(key -> valid.get());
            var call = callers.submit(() -> cache.get(key("echo")));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            valid.set(false);
            cache.retireInvalid();
            release.countDown();
            assertThatThrownBy(() -> call.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(UpstreamCallException.class);
            assertThat(reference.closed).hasValue(1);
            assertThatThrownBy(() -> cache.get(key("echo"))).isInstanceOf(UpstreamCallException.class);
            assertThat(creations).hasValue(1);
        } finally { release.countDown(); callers.shutdownNow(); }
    }

    @Test void closeUnblocksWaitersAndClosesCreationThatFinishesAfterClose() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        FakeReference reference = new FakeReference();
        var callers = Executors.newFixedThreadPool(2);
        var cache = new DubboReferenceCache(1, key -> { entered.countDown(); await(release); return reference; });
        try {
            var creator = callers.submit(() -> cache.get(key("echo")));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var waiter = callers.submit(() -> cache.get(key("echo")));
            cache.close(); cache.close();
            assertThatThrownBy(() -> waiter.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(UpstreamCallException.class);
            release.countDown();
            assertThatThrownBy(() -> creator.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(UpstreamCallException.class);
            assertThat(reference.closed).hasValue(1);
            assertThatThrownBy(() -> cache.get(key("echo"))).isInstanceOf(UpstreamCallException.class);
        } finally { release.countDown(); cache.close(); callers.shutdownNow(); }
    }

    @Test void retirementClosesOutsideCacheMonitor() throws Exception {
        var slow = new BlockingCloseReference();
        var cache = new DubboReferenceCache(2,
                key -> "retired".equals(key.service()) ? slow : new FakeReference());
        var pool = Executors.newFixedThreadPool(2);
        try {
            cache.get(key("retired"));
            cache.admission(key -> !"retired".equals(key.service()));
            var retiring = pool.submit(cache::retireInvalid);
            assertThat(slow.closeEntered.await(2, TimeUnit.SECONDS)).isTrue();
            var other = pool.submit(() -> get(cache, key("other")));
            assertThat(other.get(1, TimeUnit.SECONDS)).isNotNull();
            slow.releaseClose.countDown();
            retiring.get(2, TimeUnit.SECONDS);
            assertThat(slow.closed).hasValue(1);
            assertThatThrownBy(() -> cache.get(key("retired"))).isInstanceOf(UpstreamCallException.class);
        } finally {
            slow.releaseClose.countDown();
            cache.close();
            pool.shutdownNow();
        }
    }

    @Test void evictionClosesOutsideCacheMonitor() throws Exception {
        var slow = new BlockingCloseReference();
        var cache = new DubboReferenceCache(2,
                key -> "first".equals(key.service()) ? slow : new FakeReference());
        var pool = Executors.newFixedThreadPool(2);
        try {
            cache.get(key("first"));
            cache.get(key("second"));
            var evicting = pool.submit(() -> get(cache, key("third")));
            assertThat(slow.closeEntered.await(2, TimeUnit.SECONDS)).isTrue();
            var existing = pool.submit(() -> get(cache, key("second")));
            assertThat(existing.get(1, TimeUnit.SECONDS)).isNotNull();
            slow.releaseClose.countDown();
            assertThat(evicting.get(3, TimeUnit.SECONDS)).isNotNull();
            assertThat(slow.closed).hasValue(1);
        } finally {
            slow.releaseClose.countDown();
            cache.close();
            pool.shutdownNow();
        }
    }

    private static GenericService get(DubboReferenceCache cache, DubboReferenceCache.Key key) {
        try { return cache.get(key); } catch (InterruptedException failure) { throw new AssertionError(failure); }
    }
    private static void await(CountDownLatch latch) {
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
