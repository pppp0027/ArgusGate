package com.pppp.argusgate.core.invoker.dubbo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.invoker.UpstreamCallException;
import org.apache.dubbo.rpc.service.GenericService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DubboReferenceCacheTest {
    private static final long V1 = 1;
    private static final long V2 = 2;

    @Test void concurrentFirstUseCreatesOneReference() throws Exception {
        AtomicInteger creations = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeReference reference = new FakeReference();
        ExecutorService callers = Executors.newFixedThreadPool(8);
        var cache = new DubboReferenceCache(2, key -> {
            creations.incrementAndGet();
            entered.countDown();
            await(release);
            return reference;
        });
        try {
            List<CompletableFuture<GenericService>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(CompletableFuture.supplyAsync(() -> callAndRelease(cache, key("echo"), V1), callers));
            }
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            for (var result : results) {
                assertThat(result.get(2, TimeUnit.SECONDS)).isSameAs(reference.service());
            }
            assertThat(creations).hasValue(1);
            assertThat(reference.closed).hasValue(0);
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
        cache.close();
        assertThat(reference.closed).hasValue(1);
    }

    @Test void evictionPrefersLeastRecentlyUsedIdleEntry() {
        List<String> events = new ArrayList<>();
        try (var cache = new DubboReferenceCache(2, key -> {
            events.add("create-" + key.service());
            return new FakeReference() {
                @Override public void close() {
                    events.add("close-" + key.service());
                    super.close();
                }
            };
        })) {
            callAndRelease(cache, key("first"), V1);
            callAndRelease(cache, key("second"), V1);
            callAndRelease(cache, key("first"), V1);
            callAndRelease(cache, key("third"), V1);
            assertThat(events).containsExactly(
                    "create-first", "create-second", "close-second", "create-third");
        }
    }

    @Test void failedCreationIsNotCachedAndDoesNotLeakProviderFailureDetails() {
        AtomicInteger creations = new AtomicInteger();
        try (var cache = new DubboReferenceCache(1, key -> {
            if (creations.incrementAndGet() == 1) { throw new IllegalStateException("private provider failure"); }
            return new FakeReference();
        })) {
            assertThatThrownBy(() -> cache.acquire(key("echo"), V1))
                    .isInstanceOfSatisfying(UpstreamCallException.class, failure -> {
                        assertThat(failure.getCause()).isNull();
                        assertThat(failure.getMessage()).doesNotContain("private");
                    });
            try (var lease = acquire(cache, key("echo"), V1)) {
                assertThat(lease.service()).isNotNull();
            }
            assertThat(creations).hasValue(2);
        }
    }

    @Test void oldSnapshotLeaseSurvivesConfigRetirementButNewSnapshotIsRejected() {
        AtomicInteger creations = new AtomicInteger();
        FakeReference reference = new FakeReference();
        FakeValidity validity = new FakeValidity();
        try (var cache = new DubboReferenceCache(2, key -> {
            creations.incrementAndGet();
            return reference;
        })) {
            cache.validity(validity);
            var held = acquire(cache, key("echo"), V1);
            validity.routeDeleted(V2);
            cache.reconcile();
            var oldSnapshot = acquire(cache, key("echo"), V1);
            assertThat(oldSnapshot.service()).isSameAs(reference.service());
            assertThatThrownBy(() -> cache.acquire(key("echo"), V2)).isInstanceOf(UpstreamCallException.class);
            oldSnapshot.close();
            assertThat(reference.closed).hasValue(0);
            held.close();
            assertThat(reference.closed).hasValue(1);
            assertThat(creations).hasValue(1);
        }
    }

    @Test void retiredEntryReactivatesWhenTheRouteReturns() {
        AtomicInteger creations = new AtomicInteger();
        FakeReference reference = new FakeReference();
        FakeValidity validity = new FakeValidity();
        try (var cache = new DubboReferenceCache(2, key -> {
            creations.incrementAndGet();
            return reference;
        })) {
            cache.validity(validity);
            var held = acquire(cache, key("echo"), V1);
            validity.routeDeleted(V2);
            cache.reconcile();
            validity.valid();
            try (var resumed = acquire(cache, key("echo"), V2)) {
                assertThat(resumed.service()).isSameAs(reference.service());
            }
            held.close();
            assertThat(reference.closed).hasValue(0);
            assertThat(creations).hasValue(1);
        }
        assertThat(reference.closed).hasValue(1);
    }

    @Test void instanceLossNeitherRejectsNorClosesHeldLeases() {
        AtomicInteger creations = new AtomicInteger();
        FakeReference reference = new FakeReference();
        FakeValidity validity = new FakeValidity();
        try (var cache = new DubboReferenceCache(2, key -> {
            creations.incrementAndGet();
            return reference;
        })) {
            cache.validity(validity);
            var held = acquire(cache, key("echo"), V1);
            validity.instanceMissing(V2);
            cache.reconcile();
            try (var second = acquire(cache, key("echo"), V2)) {
                assertThat(second.service()).isSameAs(reference.service());
            }
            assertThat(reference.closed).hasValue(0);
            held.close();
            assertThat(reference.closed).hasValue(1);
            assertThat(creations).hasValue(1);
        }
    }

    @Test void instanceRetiredEntryCreatedAfterTheScanClosesAfterItsLease() {
        AtomicInteger creations = new AtomicInteger();
        FakeReference reference = new FakeReference();
        FakeValidity validity = new FakeValidity();
        try (var cache = new DubboReferenceCache(1, key -> {
            creations.incrementAndGet();
            return reference;
        })) {
            cache.validity(validity);
            validity.instanceMissing(V2);
            cache.reconcile();
            try (var lease = acquire(cache, key("echo"), V1)) {
                assertThat(lease.service()).isSameAs(reference.service());
                assertThat(reference.closed).hasValue(0);
            }
            assertThat(reference.closed).hasValue(1);
            assertThat(creations).hasValue(1);
        }
    }

    @Test void routeDeletionScanDoesNotLeakAFreshOldSnapshotEntry() {
        AtomicInteger creations = new AtomicInteger();
        FakeReference reference = new FakeReference();
        FakeValidity validity = new FakeValidity();
        try (var cache = new DubboReferenceCache(1, key -> {
            creations.incrementAndGet();
            return reference;
        })) {
            cache.validity(validity);
            validity.routeDeleted(V2);
            cache.reconcile();
            try (var lease = acquire(cache, key("echo"), V1)) {
                assertThat(lease.service()).isSameAs(reference.service());
            }
            assertThat(reference.closed).hasValue(1);
            assertThat(creations).hasValue(1);
        }
    }

    @Test void retirementDuringCreationStillGrantsTheOldSnapshotCreator() throws Exception {
        AtomicInteger creations = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeReference reference = new FakeReference();
        FakeValidity validity = new FakeValidity();
        ExecutorService callers = Executors.newFixedThreadPool(2);
        var cache = new DubboReferenceCache(2, key -> {
            creations.incrementAndGet();
            entered.countDown();
            await(release);
            return reference;
        });
        cache.validity(validity);
        try {
            Future<DubboReferenceCache.Lease> creator = callers.submit(() -> acquire(cache, key("echo"), V1));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            validity.routeDeleted(V2);
            cache.reconcile();
            release.countDown();
            try (var lease = creator.get(2, TimeUnit.SECONDS)) {
                assertThat(lease.service()).isSameAs(reference.service());
                assertThatThrownBy(() -> cache.acquire(key("echo"), V2)).isInstanceOf(UpstreamCallException.class);
            }
            assertThat(reference.closed).hasValue(1);
            assertThat(creations).hasValue(1);
        } finally {
            release.countDown();
            cache.close();
            callers.shutdownNow();
        }
    }

    @Test void evictionNeverClosesLeasedEntriesAndFailsFastWhenNothingIsEvictable() {
        List<FakeReference> created = java.util.Collections.synchronizedList(new ArrayList<>());
        try (var cache = new DubboReferenceCache(1, key -> {
            FakeReference reference = new FakeReference();
            created.add(reference);
            return reference;
        })) {
            var held = acquire(cache, key("first"), V1);
            assertThatThrownBy(() -> cache.acquire(key("second"), V1)).isInstanceOf(UpstreamCallException.class);
            assertThat(held.service()).isNotNull();
            assertThat(created.get(0).closed).hasValue(0);
            held.close();
            try (var replacement = acquire(cache, key("second"), V1)) {
                assertThat(replacement.service()).isNotNull();
            }
            assertThat(created.get(0).closed).hasValue(1);
            assertThat(created).hasSize(2);
        }
    }

    @Test void closingGenerationCountsAgainstCapacity() throws Exception {
        AtomicInteger creations = new AtomicInteger();
        BlockingCloseReference slow = new BlockingCloseReference();
        FakeReference second = new FakeReference();
        FakeValidity validity = new FakeValidity();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        var cache = new DubboReferenceCache(1, key -> {
            creations.incrementAndGet();
            return "first".equals(key.service()) ? slow : second;
        });
        cache.validity(validity);
        try {
            callAndRelease(cache, key("first"), V1);
            validity.routeDeleted(V2);
            Future<?> retiring = pool.submit(cache::reconcile);
            assertThat(slow.closeEntered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> cache.acquire(key("second"), V1)).isInstanceOf(UpstreamCallException.class);
            slow.releaseClose.countDown();
            retiring.get(2, TimeUnit.SECONDS);
            validity.valid();
            try (var lease = acquire(cache, key("second"), V1)) {
                assertThat(lease.service()).isSameAs(second.service());
            }
            assertThat(slow.closed).hasValue(1);
        } finally {
            slow.releaseClose.countDown();
            cache.close();
            pool.shutdownNow();
        }
    }

    @Test void lastLeaseReleaseClosesOnceAndRepeatedLeaseCloseIsIdempotent() {
        FakeReference reference = new FakeReference();
        FakeValidity validity = new FakeValidity();
        try (var cache = new DubboReferenceCache(2, key -> reference)) {
            cache.validity(validity);
            var first = acquire(cache, key("echo"), V1);
            var second = acquire(cache, key("echo"), V1);
            validity.routeDeleted(V2);
            cache.reconcile();
            first.close();
            first.close();
            assertThat(reference.closed).hasValue(0);
            second.close();
            assertThat(reference.closed).hasValue(1);
        }
    }

    @Test void concurrentLeaseReleasesCloseTheRetiredReferenceOnlyOnce() throws Exception {
        FakeReference reference = new FakeReference();
        FakeValidity validity = new FakeValidity();
        int callers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try (var cache = new DubboReferenceCache(2, key -> reference)) {
            cache.validity(validity);
            List<DubboReferenceCache.Lease> held = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                held.add(acquire(cache, key("echo"), V1));
            }
            validity.routeDeleted(V2);
            cache.reconcile();
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> releases = new ArrayList<>();
            for (var lease : held) {
                releases.add(pool.submit(() -> {
                    await(start);
                    lease.close();
                    return null;
                }));
            }
            start.countDown();
            for (var release : releases) {
                release.get(2, TimeUnit.SECONDS);
            }
            assertThat(reference.closed).hasValue(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void closeWaitsForOutstandingLeasesAndRejectsNewAcquires() throws Exception {
        FakeReference reference = new FakeReference();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        var cache = new DubboReferenceCache(2, key -> reference);
        try {
            var held = acquire(cache, key("echo"), V1);
            Future<?> closer = pool.submit(cache::close);
            awaitClosed(cache, key("echo"));
            assertThat(reference.closed).hasValue(0);
            held.close();
            closer.get(5, TimeUnit.SECONDS);
            assertThat(reference.closed).hasValue(1);
            cache.close();
            assertThat(reference.closed).hasValue(1);
        } finally {
            cache.close();
            pool.shutdownNow();
        }
    }

    @Test void closeForceClosesAfterTheBoundedLeaseWait() {
        FakeReference reference = new FakeReference();
        AtomicInteger modelClosed = new AtomicInteger();
        var cache = new DubboReferenceCache(2, key -> reference, modelClosed::incrementAndGet,
                Duration.ofSeconds(2), Duration.ofSeconds(1));
        try (var log = new ShutdownLog()) {
            var held = acquire(cache, key("echo"), V1);
            cache.close();
            assertThat(reference.closed).hasValue(1);
            assertThat(modelClosed).hasValue(1);
            assertThat(log.timeouts()).isZero();
            assertUnavailable(cache);
            held.close();
            held.close();
            cache.close();
            assertThat(reference.closed).hasValue(1);
            assertThat(modelClosed).hasValue(1);
        } finally {
            cache.close();
        }
    }

    @Test void closeUnblocksReservedWaiterAndPromptlyDiscardsCreation() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeReference reference = new FakeReference();
        AtomicInteger modelClosed = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        var cache = new DubboReferenceCache(1, key -> {
            entered.countDown();
            await(release);
            return reference;
        }, modelClosed::incrementAndGet, Duration.ofSeconds(2), Duration.ofSeconds(1));
        FutureTask<DubboReferenceCache.Lease> waiter = new FutureTask<>(() -> acquire(cache, key("echo"), V1));
        Thread waiterThread = new Thread(waiter, "reference-creation-waiter");
        try (var log = new ShutdownLog()) {
            Future<DubboReferenceCache.Lease> creator = pool.submit(() -> acquire(cache, key("echo"), V1));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            waiterThread.start();
            awaitWaiting(waiterThread);
            Future<?> closer = pool.submit(cache::close);
            awaitClosed(cache, key("echo"));
            assertUnavailable(waiter);
            release.countDown();
            assertUnavailable(creator);
            // A leaked creator reservation would consume the remaining two-second drain budget.
            closer.get(1, TimeUnit.SECONDS);
            assertThat(reference.closed).hasValue(1);
            assertThat(modelClosed).hasValue(1);
            assertThat(log.timeouts()).isZero();
            cache.close();
            assertThat(reference.closed).hasValue(1);
            assertThat(modelClosed).hasValue(1);
        } finally {
            release.countDown();
            cache.close();
            waiterThread.join(2000);
            pool.shutdownNow();
        }
    }

    @Test void discardCloseDelaysModelDestructionIncludingDuringCleanupGrace() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        BlockingCloseReference reference = new BlockingCloseReference();
        CountDownLatch modelClosed = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        var cache = new DubboReferenceCache(1, key -> {
            entered.countDown();
            await(release);
            return reference;
        }, modelClosed::countDown, Duration.ofMillis(100), Duration.ofSeconds(1));
        try (var log = new ShutdownLog()) {
            Future<?> creator = pool.submit(() -> acquire(cache, key("echo"), V1));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            Future<?> closer = pool.submit(cache::close);
            awaitClosed(cache, key("echo"));
            release.countDown();
            assertThat(reference.closeEntered.await(2, TimeUnit.SECONDS)).isTrue();
            // Cross the drain deadline while the physical close is held by a latch.
            assertThat(modelClosed.await(250, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(closer.isDone()).isFalse();
            synchronized (cache) {
                assertUnavailable(cache);
            }
            reference.releaseClose.countDown();
            assertUnavailable(creator);
            closer.get(1, TimeUnit.SECONDS);
            assertThat(modelClosed.getCount()).isZero();
            assertThat(reference.closed).hasValue(1);
            assertThat(log.timeouts()).isZero();
        } finally {
            release.countDown();
            reference.releaseClose.countDown();
            cache.close();
            pool.shutdownNow();
        }
    }

    @Test void creationFinishingAfterShutdownReturnsIsDiscardedOnce() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeReference reference = new FakeReference();
        AtomicInteger creations = new AtomicInteger();
        AtomicInteger modelClosed = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        var cache = new DubboReferenceCache(1, key -> {
            creations.incrementAndGet();
            entered.countDown();
            await(release);
            return reference;
        }, modelClosed::incrementAndGet, Duration.ofMillis(100), Duration.ofMillis(100));
        try (var log = new ShutdownLog()) {
            Future<?> creator = pool.submit(() -> acquire(cache, key("echo"), V1));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            pool.submit(cache::close).get(1, TimeUnit.SECONDS);
            assertThat(modelClosed).hasValue(1);
            assertThat(reference.closed).hasValue(0);
            assertUnavailable(cache);
            release.countDown();
            assertUnavailable(creator);
            assertThat(reference.closed).hasValue(1);
            cache.close();
            assertThat(reference.closed).hasValue(1);
            assertThat(modelClosed).hasValue(1);
            assertThat(creations).hasValue(1);
            assertThat(log.timeouts()).isZero();
        } finally {
            release.countDown();
            cache.close();
            pool.shutdownNow();
        }
    }

    @Test void stuckPhysicalCloseReturnsWithinBudgetWithoutInterruptingCleanup() throws Exception {
        BlockingCloseReference reference = new BlockingCloseReference();
        CountDownLatch modelClosed = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        var cache = new DubboReferenceCache(1, key -> reference, modelClosed::countDown,
                Duration.ofMillis(100), Duration.ofMillis(100));
        try (var log = new ShutdownLog()) {
            callAndRelease(cache, key("echo"), V1);
            Future<?> closer = pool.submit(cache::close);
            assertThat(reference.closeEntered.await(2, TimeUnit.SECONDS)).isTrue();
            closer.get(1, TimeUnit.SECONDS);
            assertThat(log.timeouts()).isPositive();
            assertThat(reference.closeThread.isInterrupted()).isFalse();
            assertThat(reference.closed).hasValue(0);
            assertThat(modelClosed.getCount()).isEqualTo(1);
            assertUnavailable(cache);
            cache.close();
            reference.releaseClose.countDown();
            assertThat(modelClosed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(reference.closed).hasValue(1);
        } finally {
            reference.releaseClose.countDown();
            cache.close();
            pool.shutdownNow();
        }
    }

    @Test void stuckModelDestructionReturnsWithinBudgetWithoutInterruptingCleanup() throws Exception {
        FakeReference reference = new FakeReference();
        CountDownLatch modelEntered = new CountDownLatch(1);
        CountDownLatch releaseModel = new CountDownLatch(1);
        CountDownLatch modelClosed = new CountDownLatch(1);
        AtomicReference<Thread> modelThread = new AtomicReference<>();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        var cache = new DubboReferenceCache(1, key -> reference, () -> {
            modelThread.set(Thread.currentThread());
            modelEntered.countDown();
            await(releaseModel);
            modelClosed.countDown();
        }, Duration.ofMillis(100), Duration.ofMillis(100));
        try (var log = new ShutdownLog()) {
            callAndRelease(cache, key("echo"), V1);
            Future<?> closer = pool.submit(cache::close);
            assertThat(modelEntered.await(2, TimeUnit.SECONDS)).isTrue();
            closer.get(1, TimeUnit.SECONDS);
            assertThat(reference.closed).hasValue(1);
            assertThat(modelClosed.getCount()).isEqualTo(1);
            assertThat(modelThread.get().isInterrupted()).isFalse();
            assertThat(log.timeouts()).isPositive();
            synchronized (cache) {
                assertUnavailable(cache);
            }
            releaseModel.countDown();
            assertThat(modelClosed.await(2, TimeUnit.SECONDS)).isTrue();
            cache.close();
            assertThat(reference.closed).hasValue(1);
        } finally {
            releaseModel.countDown();
            cache.close();
            pool.shutdownNow();
        }
    }

    @Test void detachedCloseAndHeldLeaseShareTheTotalShutdownBudget() throws Exception {
        FakeReference heldReference = new FakeReference();
        BlockingCloseReference detached = new BlockingCloseReference();
        CountDownLatch modelClosed = new CountDownLatch(1);
        FakeValidity validity = new FakeValidity();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        var cache = new DubboReferenceCache(2,
                key -> "held".equals(key.service()) ? heldReference : detached,
                modelClosed::countDown, Duration.ofMillis(100), Duration.ofMillis(100));
        cache.validity(validity);
        try (var log = new ShutdownLog()) {
            var held = acquire(cache, key("held"), V1);
            callAndRelease(cache, key("detached"), V1);
            validity.routeDeleted(V2);
            Future<?> retiring = pool.submit(cache::reconcile);
            assertThat(detached.closeEntered.await(2, TimeUnit.SECONDS)).isTrue();
            pool.submit(cache::close).get(1, TimeUnit.SECONDS);
            assertThat(modelClosed.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(log.timeouts()).isPositive();
            assertThat(heldReference.closed).hasValue(1);
            assertThat(detached.closed).hasValue(0);
            assertThat(detached.closeThread.isInterrupted()).isFalse();
            held.close();
            held.close();
            detached.releaseClose.countDown();
            retiring.get(2, TimeUnit.SECONDS);
            cache.close();
            assertThat(heldReference.closed).hasValue(1);
            assertThat(detached.closed).hasValue(1);
        } finally {
            detached.releaseClose.countDown();
            cache.close();
            pool.shutdownNow();
        }
    }

    @Test void retirementClosesOutsideCacheMonitor() throws Exception {
        BlockingCloseReference slow = new BlockingCloseReference();
        FakeValidity validity = new FakeValidity();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        var cache = new DubboReferenceCache(2,
                key -> "retired".equals(key.service()) ? slow : new FakeReference());
        cache.validity(validity);
        try {
            callAndRelease(cache, key("retired"), V1);
            validity.routeDeleted(V2);
            Future<?> retiring = pool.submit(cache::reconcile);
            assertThat(slow.closeEntered.await(2, TimeUnit.SECONDS)).isTrue();
            try (var other = acquire(cache, key("other"), V1)) {
                assertThat(other.service()).isNotNull();
            }
            slow.releaseClose.countDown();
            retiring.get(2, TimeUnit.SECONDS);
            assertThat(slow.closed).hasValue(1);
        } finally {
            slow.releaseClose.countDown();
            cache.close();
            pool.shutdownNow();
        }
    }

    @Test void evictionClosesOutsideCacheMonitor() throws Exception {
        BlockingCloseReference slow = new BlockingCloseReference();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        var cache = new DubboReferenceCache(2,
                key -> "first".equals(key.service()) ? slow : new FakeReference());
        try {
            callAndRelease(cache, key("first"), V1);
            callAndRelease(cache, key("second"), V1);
            Future<GenericService> evicting = pool.submit(() -> callAndRelease(cache, key("third"), V1));
            assertThat(slow.closeEntered.await(2, TimeUnit.SECONDS)).isTrue();
            try (var existing = acquire(cache, key("second"), V1)) {
                assertThat(existing.service()).isNotNull();
            }
            slow.releaseClose.countDown();
            assertThat(evicting.get(3, TimeUnit.SECONDS)).isNotNull();
            assertThat(slow.closed).hasValue(1);
        } finally {
            slow.releaseClose.countDown();
            cache.close();
            pool.shutdownNow();
        }
    }

    private static void assertUnavailable(Future<?> caller) {
        assertThatThrownBy(() -> caller.get(2, TimeUnit.SECONDS))
                .isInstanceOfSatisfying(ExecutionException.class, failure ->
                        assertThat(failure.getCause()).isInstanceOfSatisfying(UpstreamCallException.class,
                                DubboReferenceCacheTest::assertSafeUnavailable));
    }

    private static void assertUnavailable(DubboReferenceCache cache) {
        assertThatThrownBy(() -> cache.acquire(key("echo"), V1))
                .isInstanceOfSatisfying(UpstreamCallException.class, DubboReferenceCacheTest::assertSafeUnavailable);
    }

    private static void assertSafeUnavailable(UpstreamCallException failure) {
        assertThat(failure.code()).isEqualTo(GatewayErrorCode.SERVICE_UNAVAILABLE);
        assertThat(failure.getCause()).isNull();
        assertThat(failure.getMessage()).isEqualTo(GatewayErrorCode.SERVICE_UNAVAILABLE.message());
        assertThat(failure.downstreamFailure()).isFalse();
        assertThat(failure.retryable()).isFalse();
    }

    private static void awaitWaiting(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            // This dedicated thread's only wait is the cache's single-flight creation wait.
            if (thread.getState() == Thread.State.WAITING) { return; }
            Thread.onSpinWait();
        }
        throw new AssertionError("waiter did not reserve a creation lease");
    }

    private static void awaitClosed(DubboReferenceCache cache, DubboReferenceCache.Key key) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            try (var ignored = cache.acquire(key, V1)) {
                // Still accepting leases; keep probing.
            } catch (UpstreamCallException closed) {
                return;
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError(failure);
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("cache did not start closing");
    }

    private static GenericService callAndRelease(DubboReferenceCache cache, DubboReferenceCache.Key key,
                                                 long version) {
        try (var lease = cache.acquire(key, version)) {
            return lease.service();
        } catch (InterruptedException failure) {
            throw new AssertionError(failure);
        }
    }

    private static DubboReferenceCache.Lease acquire(DubboReferenceCache cache, DubboReferenceCache.Key key,
                                                     long version) {
        try {
            return cache.acquire(key, version);
        } catch (InterruptedException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) { throw new AssertionError("latch timed out"); }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    static DubboReferenceCache.Key key(String service) {
        return new DubboReferenceCache.Key(service, "com.example.Fixture", "", "", "127.0.0.1", 1234, 1000);
    }

    static class FakeValidity implements DubboReferenceCache.Validity {
        private volatile Target target = new Target(true, true, 1);

        @Override public Target inspect(DubboReferenceCache.Key key) { return target; }
        void valid() { target = new Target(true, true, V1); }
        void instanceMissing(long version) { target = new Target(true, false, version); }
        void routeDeleted(long version) { target = new Target(false, false, version); }
    }

    static class FakeReference implements DubboReferenceCache.Reference {
        final AtomicInteger closed = new AtomicInteger();
        private final GenericService service = (method, types, args) -> null;
        public GenericService service() { return service; }
        public void close() { closed.incrementAndGet(); }
    }

    private static final class ShutdownLog implements AutoCloseable {
        private final Logger logger = (Logger) org.slf4j.LoggerFactory.getLogger(DubboReferenceCache.class);
        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        private ShutdownLog() {
            appender.list = new CopyOnWriteArrayList<>();
            appender.start();
            logger.addAppender(appender);
        }

        private long timeouts() {
            return appender.list.stream().filter(event ->
                    event.getFormattedMessage().equals("Dubbo references shutdown timed out")).count();
        }

        @Override public void close() {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    static final class BlockingCloseReference implements DubboReferenceCache.Reference {
        final CountDownLatch closeEntered = new CountDownLatch(1);
        final CountDownLatch releaseClose = new CountDownLatch(1);
        final AtomicInteger closed = new AtomicInteger();
        volatile Thread closeThread;
        private final GenericService service = (method, types, args) -> null;
        public GenericService service() { return service; }
        public void close() {
            closeThread = Thread.currentThread();
            closeEntered.countDown();
            await(releaseClose);
            closed.incrementAndGet();
        }
    }
}
