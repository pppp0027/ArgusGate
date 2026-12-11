package com.pppp.argusgate.core.config;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.read.ListAppender;
import com.pppp.argusgate.core.observability.ObservationHandle;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.CircuitDecision;
import com.pppp.argusgate.core.resilience.CircuitState;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

@Timeout(20)
class GatewayConfigStoreTest {

    private static final String TEST_KEY = "test-only-api-key";
    private static final String HASH = "84a3441a2ab0ae44267ee4a2d80df899b645f71fec8b5d50547946fa820946cc";
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void initializesAtOneAndReturnsSuccessfulUpdateMetadata() {
        GatewayConfigStore store = new GatewayConfigStore(candidate("old"), CLOCK);
        assertThat(store.current().version()).isEqualTo(1);
        assertThat(store.current().loadedAt()).isEqualTo(NOW);
        GatewayConfigUpdateResult result = store.update(candidate("new"));
        assertThat(result).isEqualTo(new GatewayConfigUpdateResult(1, 2, 1, 1));
        assertSnapshot(store.current(), "new");
        assertThat(store.update(candidate("last")).newVersion()).isEqualTo(3);
    }

    @Test
    void publicationListenerReceivesInitialSnapshotAndEverySuccessfulUpdateOnly() {
        GatewayConfigStore store = new GatewayConfigStore(candidate("old"), CLOCK);
        List<GatewayConfigSnapshot> published = new ArrayList<>();
        store.onPublish(published::add);

        assertThat(published).extracting(GatewayConfigSnapshot::version).containsExactly(1L);
        store.update(candidate("new"));
        assertThat(published).extracting(GatewayConfigSnapshot::version).containsExactly(1L, 2L);
        assertThatIllegalArgumentException().isThrownBy(
                () -> store.update(new GatewayConfigCandidate(List.of(), List.of())));
        assertThat(published).hasSize(2);
    }

    @Test
    void publicationListenerFailureDoesNotRollBackTheCommittedSnapshot() {
        GatewayConfigStore store = new GatewayConfigStore(candidate("old"), CLOCK);
        store.onPublish(snapshot -> {
            throw new IllegalStateException("test-only-listener-failure");
        });

        assertThat(store.update(candidate("new")).newVersion()).isEqualTo(2);
        assertSnapshot(store.current(), "new");
    }

    @Test
    void slowPublicationObserverDoesNotBlockRequestsReadingTheCommittedSnapshot() throws Exception {
        GatewayConfigStore store = new GatewayConfigStore(candidate("old"), CLOCK);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        store.onPublish(snapshot -> {
            if (snapshot.version() == 2) {
                entered.countDown();
                try {
                    if (!resume.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("publication observer was not released");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(exception);
                }
            }
        });
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<?> publication = threads.submit(() -> store.update(candidate("new")));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            GatewayConfigSnapshot visible = threads.submit(store::current).get(1, TimeUnit.SECONDS);
            assertThat(visible.version()).isEqualTo(2);
            assertSnapshot(visible, "new");
            resume.countDown();
            publication.get(2, TimeUnit.SECONDS);
        } finally {
            resume.countDown();
            threads.shutdownNow();
            assertThat(threads.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void disabledDiscoveryRejectsLbUpdateWithoutChangingTheSnapshot() {
        GatewayConfigStore store = new GatewayConfigStore(candidate("old"), CLOCK, false, null);
        GatewayConfigSnapshot previous = store.current();
        GatewayConfigCandidate discovered = new GatewayConfigCandidate(List.of(new Route("lb", "/api/**",
                Set.of("GET"), URI.create("lb://demo-provider"), 0, AuthPolicy.NONE)), List.of());

        assertThatIllegalArgumentException().isThrownBy(() -> store.update(discovered))
                .withMessageContaining("requires service discovery");
        assertThat(store.current()).isSameAs(previous);
    }

    @Test
    void missingRateLimitCapabilityRejectsInitialAndHotConfigurationWithoutConsumingVersion() {
        assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigStore(
                rateLimitedCandidate(10), CLOCK, new GatewayConfigCapabilities(true, false), null))
                .withMessage("argusgate.routes[0].rate-limit requires Redis rate limiting routeId=demo");

        GatewayConfigStore store = new GatewayConfigStore(candidate("old"), CLOCK,
                new GatewayConfigCapabilities(true, false), null);
        GatewayConfigSnapshot previous = store.current();
        assertThatIllegalArgumentException().isThrownBy(() -> store.update(rateLimitedCandidate(20)))
                .withMessage("argusgate.routes[0].rate-limit requires Redis rate limiting routeId=demo");
        assertThat(store.current()).isSameAs(previous);
        assertThat(store.current().version()).isEqualTo(1);
        assertThat(store.update(candidate("new")).newVersion()).isEqualTo(2);
    }

    @Test
    void rateLimitCapabilityPublishesPolicyAndReplacesItOnHotUpdate() {
        GatewayConfigStore store = new GatewayConfigStore(rateLimitedCandidate(10), CLOCK,
                new GatewayConfigCapabilities(true, true), null);
        assertThat(store.current().routes().match("GET", "/api/item").route().rateLimitPolicy().capacity())
                .isEqualTo(10);

        assertThat(store.update(rateLimitedCandidate(25)).newVersion()).isEqualTo(2);
        assertThat(store.current().routes().match("GET", "/api/item").route().rateLimitPolicy().capacity())
                .isEqualTo(25);
    }

    @Test
    void failedUpdatePreservesSnapshotIdentityAndDoesNotConsumeVersionOrExposeHash() {
        GatewayConfigStore store = new GatewayConfigStore(candidate("old"), CLOCK);
        GatewayConfigSnapshot previous = store.current();
        GatewayConfigCandidate invalid = new GatewayConfigCandidate(candidate("new").routes(),
                List.of(key("new", HASH)));
        assertThatIllegalArgumentException().isThrownBy(() -> store.update(invalid))
                .withMessage("argusgate.api-keys[0].allowed-routes must reference existing route IDs");
        assertThat(store.current()).isSameAs(previous);
        assertSnapshot(store.current(), "old");
        assertThatIllegalArgumentException().isThrownBy(() -> store.update(new GatewayConfigCandidate(List.of(), List.of())))
                .withMessage("argusgate.routes must not be empty");
        assertThat(store.current()).isSameAs(previous);
        assertThat(store.update(candidate("valid")).newVersion()).isEqualTo(2);
        assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigStore(invalid, CLOCK))
                .withMessage("argusgate.api-keys[0].allowed-routes must reference existing route IDs");
    }

    @Test
    void sourceListMutationAfterPublicationCannotChangeSnapshot() {
        List<Route> routes = new ArrayList<>(candidate("old").routes());
        List<ApiKey> keys = new ArrayList<>(candidate("old").apiKeys());
        GatewayConfigCandidate submitted = new GatewayConfigCandidate(routes, keys);
        GatewayConfigStore store = new GatewayConfigStore(candidate("initial"), CLOCK);
        store.update(submitted);
        routes.clear();
        keys.clear();
        assertSnapshot(store.current(), "old");
        assertThat(store.current().routeCount()).isEqualTo(1);
        assertThat(store.current().keyCount()).isEqualTo(1);
    }

    @Test
    void logsOnlyVersionCountsAndSafeFailureReasons() {
        Logger logger = (Logger) LoggerFactory.getLogger(GatewayConfigStore.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            GatewayConfigStore store = new GatewayConfigStore(candidate("old"), CLOCK);
            store.update(candidate("new"));
            assertThatIllegalArgumentException().isThrownBy(() -> store.update(new GatewayConfigCandidate(
                    candidate("new").routes(), List.of(key("new", "new"), key("other", "new")))));
            List<String> logs = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(logs).anySatisfy(log -> assertThat(log).contains(
                    "oldVersion=1", "newVersion=2", "routeCount=1", "keyCount=1"));
            assertThat(logs).anySatisfy(log -> assertThat(log).contains(
                    "currentVersion=2", "argusgate.api-keys[1].key-hash must be unique"));
            assertThat(String.join("\n", logs)).doesNotContain(HASH, TEST_KEY, "http://", "GatewayConfigCandidate[");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void readersRemainLockFreeDuringCompilationAndOldSnapshotRemainsUsable() throws Exception {
        BlockingClock clock = new BlockingClock();
        GatewayConfigStore store = new GatewayConfigStore(candidate("old"), clock);
        GatewayConfigSnapshot previous = store.current();
        ExecutorService threads = Executors.newFixedThreadPool(3);
        try {
            clock.blockNext.set(true);
            Future<GatewayConfigUpdateResult> first = threads.submit(() -> store.update(candidate("first")));
            assertThat(clock.entered.await(5, TimeUnit.SECONDS)).isTrue();
            CountDownLatch secondStarted = new CountDownLatch(1);
            Future<GatewayConfigUpdateResult> second = threads.submit(() -> {
                secondStarted.countDown();
                return store.update(candidate("second"));
            });
            assertThat(secondStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(threads.submit(store::current).get(5, TimeUnit.SECONDS)).isSameAs(previous);
            assertSnapshot(previous, "old");
            clock.release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(new GatewayConfigUpdateResult(1, 2, 1, 1));
            assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(new GatewayConfigUpdateResult(2, 3, 1, 1));
            assertSnapshot(store.current(), "second");
            assertSnapshot(previous, "old");
        } finally {
            clock.release.countDown();
            threads.shutdownNow();
            assertThat(threads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void concurrentUpdatesAndReadersObserveWholeSnapshotsAndContiguousSuccessfulVersions() throws Exception {
        int writers = 4;
        int readers = 4;
        int rounds = 12;
        GatewayConfigStore store = new GatewayConfigStore(candidate("initial"), CLOCK);
        CyclicBarrier barrier = new CyclicBarrier(writers + readers);
        ExecutorService threads = Executors.newFixedThreadPool(writers + readers);
        List<Future<List<GatewayConfigUpdateResult>>> updates = new ArrayList<>();
        List<Future<?>> reads = new ArrayList<>();
        try {
            for (int writer = 0; writer < writers; writer++) {
                int id = writer;
                updates.add(threads.submit(() -> {
                    List<GatewayConfigUpdateResult> results = new ArrayList<>();
                    for (int round = 0; round < rounds; round++) {
                        barrier.await(5, TimeUnit.SECONDS);
                        results.add(store.update(candidate("writer-" + id + "-" + round)));
                        barrier.await(5, TimeUnit.SECONDS);
                        barrier.await(5, TimeUnit.SECONDS);
                    }
                    return results;
                }));
            }
            for (int reader = 0; reader < readers; reader++) {
                reads.add(threads.submit(() -> {
                    for (int round = 0; round < rounds; round++) {
                        barrier.await(5, TimeUnit.SECONDS);
                        for (int read = 0; read < 30; read++) {
                            GatewayConfigSnapshot snapshot = store.current();
                            String id = snapshot.routes().match("GET", "/api/item").route().routeId();
                            assertSnapshot(snapshot, id);
                        }
                        barrier.await(5, TimeUnit.SECONDS);
                        assertThat(store.current().version()).isEqualTo(1L + writers * (round + 1));
                        barrier.await(5, TimeUnit.SECONDS);
                    }
                    return null;
                }));
            }
            List<GatewayConfigUpdateResult> results = new ArrayList<>();
            for (Future<List<GatewayConfigUpdateResult>> update : updates) {
                results.addAll(update.get(15, TimeUnit.SECONDS));
            }
            for (Future<?> read : reads) {
                read.get(5, TimeUnit.SECONDS);
            }
            assertThat(results.stream().map(GatewayConfigUpdateResult::newVersion).sorted().toList())
                    .containsExactlyElementsOf(java.util.stream.LongStream.rangeClosed(2, 1L + writers * rounds).boxed().toList());
            assertThat(results).allSatisfy(result -> {
                assertThat(result.newVersion()).isEqualTo(result.oldVersion() + 1);
                assertThat(result.routeCount()).isEqualTo(1);
                assertThat(result.keyCount()).isEqualTo(1);
            });
        } finally {
            threads.shutdownNow();
            assertThat(threads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void slowReconciliationDoesNotBlockCurrentReadsAndKeepsNewSnapshotHiddenUntilReconciled() throws Exception {
        GatewayConfigStore store = new GatewayConfigStore(resilientCandidate("v1"), CLOCK);
        CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
        store.onReconcile(circuits::reconcile);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        store.onReconcile(snapshot -> {
            if (snapshot.version() == 2) {
                entered.countDown();
                awaitLatch(resume, "reconciliation listener");
            }
        });

        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<GatewayConfigUpdateResult> update = threads.submit(() -> store.update(resilientCandidate("v2")));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

            GatewayConfigSnapshot whileReconciling = threads.submit(store::current).get(1, TimeUnit.SECONDS);
            assertThat(whileReconciling.version()).isEqualTo(1);
            assertSnapshot(whileReconciling, "v1");

            resume.countDown();
            assertThat(update.get(2, TimeUnit.SECONDS).newVersion()).isEqualTo(2);

            GatewayConfigSnapshot published = store.current();
            assertThat(published.version()).isEqualTo(2);
            assertSnapshot(published, "v2");
            CircuitDecision decision = circuits.admit(published, "v2", NOW);
            assertThat(decision).isInstanceOf(CircuitDecision.Allowed.class);
            assertThat(decision.state()).isEqualTo(CircuitState.CLOSED);
        } finally {
            resume.countDown();
            threads.shutdownNow();
            assertThat(threads.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void slowReconciliationAndPublicationLoggingDoNotBlockCurrentReads() throws Exception {
        GatewayConfigStore store = new GatewayConfigStore(resilientCandidate("v1"), CLOCK);
        CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
        store.onReconcile(circuits::reconcile);

        Logger circuitLogger = (Logger) LoggerFactory.getLogger(CircuitBreakerRegistry.class);
        Logger storeLogger = (Logger) LoggerFactory.getLogger(GatewayConfigStore.class);
        BlockingAppender circuitLogBlocker = new BlockingAppender("routeId=v2");
        BlockingAppender storeLogBlocker = new BlockingAppender("newVersion=2");
        circuitLogBlocker.start();
        storeLogBlocker.start();
        circuitLogger.addAppender(circuitLogBlocker);
        storeLogger.addAppender(storeLogBlocker);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<GatewayConfigUpdateResult> update = threads.submit(() -> store.update(resilientCandidate("v2")));
            assertThat(circuitLogBlocker.entered.await(2, TimeUnit.SECONDS)).isTrue();

            // Slow reconciliation logging happens before snapshot swap: readers stay lock-free on v1.
            GatewayConfigSnapshot duringReconcileLog = threads.submit(store::current).get(1, TimeUnit.SECONDS);
            assertThat(duringReconcileLog.version()).isEqualTo(1);
            assertSnapshot(duringReconcileLog, "v1");

            circuitLogBlocker.resume.countDown();
            assertThat(storeLogBlocker.entered.await(2, TimeUnit.SECONDS)).isTrue();

            // Slow publication logging happens after snapshot swap: readers stay lock-free on v2 with reconciled circuit.
            GatewayConfigSnapshot duringPublishLog = threads.submit(store::current).get(1, TimeUnit.SECONDS);
            assertThat(duringPublishLog.version()).isEqualTo(2);
            assertSnapshot(duringPublishLog, "v2");
            assertThat(circuits.admit(duringPublishLog, "v2", NOW)).isInstanceOf(CircuitDecision.Allowed.class);

            storeLogBlocker.resume.countDown();
            assertThat(update.get(2, TimeUnit.SECONDS).newVersion()).isEqualTo(2);
        } finally {
            circuitLogBlocker.resume.countDown();
            storeLogBlocker.resume.countDown();
            circuitLogger.detachAppender(circuitLogBlocker);
            storeLogger.detachAppender(storeLogBlocker);
            circuitLogBlocker.stop();
            storeLogBlocker.stop();
            threads.shutdownNow();
            assertThat(threads.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void concurrentUpdatesPreserveMonotonicReaderVersionsAndOrderedNotifications() throws Exception {
        int writers = 4;
        int readers = 4;
        int rounds = 10;
        GatewayConfigStore store = new GatewayConfigStore(resilientCandidate("initial"), CLOCK);
        CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
        List<Long> reconciledVersions = new CopyOnWriteArrayList<>();
        List<Long> publishedVersions = new CopyOnWriteArrayList<>();
        store.onReconcile(snapshot -> {
            circuits.reconcile(snapshot);
            reconciledVersions.add(snapshot.version());
        });
        store.onPublish(snapshot -> publishedVersions.add(snapshot.version()));

        CyclicBarrier barrier = new CyclicBarrier(writers + readers);
        ExecutorService threads = Executors.newFixedThreadPool(writers + readers);
        List<Future<?>> tasks = new ArrayList<>();
        try {
            for (int writer = 0; writer < writers; writer++) {
                int id = writer;
                tasks.add(threads.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    for (int round = 0; round < rounds; round++) {
                        store.update(resilientCandidate("w-" + id + "-" + round));
                    }
                    return null;
                }));
            }
            for (int reader = 0; reader < readers; reader++) {
                tasks.add(threads.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    long lastVersion = 0;
                    for (int i = 0; i < 200; i++) {
                        GatewayConfigSnapshot snapshot = store.current();
                        assertThat(snapshot.version()).isGreaterThanOrEqualTo(lastVersion);
                        lastVersion = snapshot.version();
                        String routeId = snapshot.routes().match("GET", "/api/item").route().routeId();
                        assertSnapshot(snapshot, routeId);
                        CircuitDecision decision = circuits.admit(snapshot, routeId, NOW);
                        assertThat(decision).isNotNull();
                    }
                    return null;
                }));
            }
            for (Future<?> task : tasks) {
                task.get(15, TimeUnit.SECONDS);
            }
            List<Long> expected = java.util.stream.LongStream.rangeClosed(1, 1L + (long) writers * rounds)
                    .boxed().toList();
            assertThat(reconciledVersions).containsExactlyElementsOf(expected);
            assertThat(publishedVersions).containsExactlyElementsOf(expected);
        } finally {
            threads.shutdownNow();
            assertThat(threads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void updateListenerHandlesAreIdempotentAndListenerFailuresStayIsolated() {
        GatewayConfigStore store = new GatewayConfigStore(candidate("old"), CLOCK);
        List<String> first = new ArrayList<>();
        List<String> second = new ArrayList<>();
        ObservationHandle firstHandle = store.onUpdate(
                (source, success) -> first.add(source + ":" + success));
        store.onUpdate((source, success) -> {
            throw new IllegalStateException("test-only-update-listener-failure");
        });
        store.onUpdate((source, success) -> second.add(source + ":" + success));
        firstHandle.close();
        firstHandle.close();
        assertThat(first).isEmpty();
        assertThat(second).isEmpty();

        store.update(candidate("new"));
        assertThat(first).isEmpty();
        assertThat(second).containsExactly("STATIC:true");

        assertThatIllegalArgumentException().isThrownBy(
                () -> store.update(new GatewayConfigCandidate(List.of(), List.of())));
        assertThat(second).containsExactly("STATIC:true", "STATIC:false");
    }

    private static void awaitLatch(CountDownLatch latch, String name) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError(name + " was not released");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static GatewayConfigCandidate resilientCandidate(String id) {
        Route route = new Route(id, "/api/**", Set.of("GET"), URI.create("http://localhost:12345"),
                0, AuthPolicy.API_KEY, null, new ResiliencePolicy(Duration.ofSeconds(1), null,
                new CircuitBreakerPolicy(5, 2, 50, Duration.ofSeconds(10), 1)));
        return new GatewayConfigCandidate(List.of(route), List.of(key(id, id)));
    }

    private static final class BlockingAppender extends AppenderBase<ILoggingEvent> {
        private final String match;
        private final AtomicBoolean armed = new AtomicBoolean(true);
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);

        private BlockingAppender(String match) {
            this.match = match;
        }

        @Override
        protected void append(ILoggingEvent event) {
            if (event.getFormattedMessage().contains(match) && armed.compareAndSet(true, false)) {
                entered.countDown();
                awaitLatch(resume, "log appender " + match);
            }
        }
    }

    private static void assertSnapshot(GatewayConfigSnapshot snapshot, String id) {
        assertThat(snapshot.routes().match("GET", "/api/item").route().routeId()).isEqualTo(id);
        var auth = snapshot.authenticator().authenticate(List.of(TEST_KEY), id);
        assertThat(auth.failure()).isNull();
        assertThat(auth.identity().keyId()).isEqualTo(id);
    }

    private static GatewayConfigCandidate candidate(String id) {
        return new GatewayConfigCandidate(List.of(new Route(id, "/api/**", Set.of("GET"),
                URI.create("http://localhost:12345"), 0, AuthPolicy.API_KEY)), List.of(key(id, id)));
    }

    private static GatewayConfigCandidate rateLimitedCandidate(int capacity) {
        Route route = new Route("demo", "/api/**", Set.of("GET"), URI.create("http://localhost:12345"),
                0, AuthPolicy.API_KEY, new RateLimitPolicy(capacity, 1, Duration.ofSeconds(1),
                RateLimitDimension.OWNER));
        return new GatewayConfigCandidate(List.of(route), List.of(key("demo", "demo")));
    }

    private static ApiKey key(String id, String allowed) {
        return new ApiKey(id, "test-owner", HASH, ApiKey.Status.ACTIVE, null, Set.of(allowed));
    }

    private static final class BlockingClock extends Clock {
        private final AtomicBoolean blockNext = new AtomicBoolean();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override
        public Clock withZone(ZoneId zone) { return this; }

        @Override
        public Instant instant() {
            if (blockNext.compareAndSet(true, false)) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test clock release timed out");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("test clock interrupted", exception);
                }
            }
            return NOW;
        }
    }
}
