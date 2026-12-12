package com.pppp.argusgate.core.config;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.config.GatewayConfigJsonCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@Timeout(15)
class GatewayConfigUpdaterTest {

    private static final String A = content("a");
    private static final String B = content("b");
    private static final String C = content("c");
    private static final String INVALID = "{\"schemaVersion\":2,\"routes\":[],\"api-keys\":[]}";

    @Test
    void initializesBothDigestsWithoutParsingAndDropsRepeatedEffectiveContentInWorker() {
        Fixture fixture = fixture();
        GatewayConfigSnapshot initial = fixture.store.current();
        try (GatewayConfigUpdater updater = fixture.updater()) {
            verifyNoInteractions(fixture.parser);
            updater.offer(A);
            updater.offer(A);
            verifyNoInteractions(fixture.parser);
            assertThat(fixture.executor.queued()).isEqualTo(1);
            fixture.executor.runNext();
            verifyNoInteractions(fixture.parser);
            assertThat(fixture.store.current()).isSameAs(initial);
            assertSnapshot(fixture.store, "a", 1, A);
        }
    }

    @Test
    void publishesChangedContentOnceAndKeepsSourceRevisionWithSnapshot() {
        Fixture fixture = fixture();
        try (GatewayConfigUpdater updater = fixture.updater()) {
            updater.offer(B);
            fixture.executor.runNext();
            assertSnapshot(fixture.store, "b", 2, B);
            GatewayConfigSnapshot published = fixture.store.current();
            updater.offer(B);
            updater.offer(B);
            fixture.executor.runNext();
            assertThat(fixture.store.current()).isSameAs(published);
            verify(fixture.parser, times(1)).parse(B);
        }
    }

    @Test
    void processedInvalidContentDoesNotConsumeVersionOrRepeatParsingAndOriginalAStaysEffective() {
        Fixture fixture = fixture();
        GatewayConfigSnapshot initial = fixture.store.current();
        try (GatewayConfigUpdater updater = fixture.updater()) {
            updater.offer(INVALID);
            fixture.executor.runNext();
            updater.offer(INVALID);
            fixture.executor.runNext();
            updater.offer(A);
            fixture.executor.runNext();
            assertThat(fixture.store.current()).isSameAs(initial);
            verify(fixture.parser, times(1)).parse(INVALID);
            verify(fixture.parser, never()).parse(A);
            updater.offer(C);
            fixture.executor.runNext();
            assertSnapshot(fixture.store, "c", 2, C);
        }
    }

    @Test
    void permitsOriginalContentAgainAfterDifferentLegalContentWasPublished() {
        Fixture fixture = fixture();
        try (GatewayConfigUpdater updater = fixture.updater()) {
            updater.offer(C);
            fixture.executor.runNext();
            assertSnapshot(fixture.store, "c", 2, C);
            updater.offer(A);
            fixture.executor.runNext();
            assertSnapshot(fixture.store, "a", 3, A);
            verify(fixture.parser, times(1)).parse(C);
            verify(fixture.parser, times(1)).parse(A);
        }
    }

    @Test
    void latestEffectiveAReplacesPendingBInsteadOfBeingDiscardedAtOffer() {
        Fixture fixture = fixture();
        GatewayConfigSnapshot initial = fixture.store.current();
        try (GatewayConfigUpdater updater = fixture.updater()) {
            updater.offer(B);
            updater.offer(A);
            assertThat(fixture.executor.queued()).isEqualTo(1);
            fixture.executor.runNext();
            verifyNoInteractions(fixture.parser);
            assertThat(fixture.store.current()).isSameAs(initial);
        }
    }

    @Test
    void burstUsesOneDrainAndOnlyParsesLatestUnstartedContent() {
        Fixture fixture = fixture();
        try (GatewayConfigUpdater updater = fixture.updater()) {
            for (int index = 0; index < 10_000; index++) {
                updater.offer(index % 2 == 0 ? B : INVALID);
            }
            updater.offer(C);
            assertThat(fixture.executor.queued()).isEqualTo(1);
            verifyNoInteractions(fixture.parser);
            fixture.executor.runNext();
            assertSnapshot(fixture.store, "c", 2, C);
            verify(fixture.parser, times(1)).parse(C);
            verify(fixture.parser, never()).parse(B);
            verify(fixture.parser, never()).parse(INVALID);
            assertThat(fixture.executor.queued()).isZero();
        }
    }

    @Test
    void arrivalsDuringParsingAreDrainedSeriallyAndConvergeAfterInvalidContent() {
        Fixture fixture = fixture();
        try (GatewayConfigUpdater updater = fixture.updater()) {
            doAnswer(invocation -> {
                updater.offer(INVALID);
                return invocation.callRealMethod();
            }).when(fixture.parser).parse(B);
            doAnswer(invocation -> {
                updater.offer(C);
                return invocation.callRealMethod();
            }).when(fixture.parser).parse(INVALID);
            updater.offer(B);
            fixture.executor.runNext();
            assertSnapshot(fixture.store, "c", 3, C);
            verify(fixture.parser, times(1)).parse(B);
            verify(fixture.parser, times(1)).parse(INVALID);
            verify(fixture.parser, times(1)).parse(C);
            assertThat(fixture.executor.queued()).isZero();
        }
    }

    @Test
    void rejectedGrayUpdatesKeepTheSnapshotAndValidRollbackRestoresTheOriginalMapping() {
        String original = """
                {"schemaVersion":1,"routes":[{"route-id":"demo","path-pattern":"/api/**",
                 "methods":["GET"],"auth-policy":"NONE","upstream-uri":"lb://demo-provider",
                 "gray":{"baseline-version":"v1","candidate-version":"v2","key":"HEADER",
                         "header-name":"X-User-Id","candidate-basis-points":1000}}],"api-keys":[]}
                """;
        var parser = new GatewayConfigJsonCodec();
        var store = new GatewayConfigStore(parser.parse(original), Clock.systemUTC(),
                new GatewayConfigCapabilities(true, false), GatewayConfigOrigin.nacos(original));
        var initial = store.current();
        var executor = new ManualExecutor();
        try (var updater = new GatewayConfigUpdater(store, parser, original, executor)) {
            for (String invalid : List.of(original.replace("1000", "10001"),
                    original.replace("lb://demo-provider", "https://demo-provider"))) {
                updater.offer(invalid);
                executor.runNext();
                assertThat(store.current()).isSameAs(initial);
            }
            updater.offer(original.replace("1000", "5000").replace("v2", "v3"));
            executor.runNext();
            var expanded = store.current().routes().match("GET", "/api/item").route().grayPolicy();
            assertThat(expanded.candidateVersion()).isEqualTo("v3");
            assertThat(expanded.candidateBasisPoints()).isEqualTo(5000);
            updater.offer(original);
            executor.runNext();
            assertThat(store.current().version()).isEqualTo(3);
            assertThat(store.current().routes().match("GET", "/api/item").route().grayPolicy())
                    .isEqualTo(initial.routes().match("GET", "/api/item").route().grayPolicy());
        }
    }

    @Test
    void rateLimitPolicyUpdateWithoutRedisCapabilityPreservesSnapshotAndVersion() {
        GatewayConfigJsonCodec parser = new GatewayConfigJsonCodec();
        GatewayConfigStore store = new GatewayConfigStore(parser.parse(A), Clock.systemUTC(),
                new GatewayConfigCapabilities(true, false), GatewayConfigOrigin.nacos(A));
        ManualExecutor executor = new ManualExecutor();
        String limited = content("b").replace("\"auth-policy\":\"NONE\"",
                "\"auth-policy\":\"NONE\",\"rate-limit\":{\"capacity\":5,\"refill-tokens\":1,"
                        + "\"refill-period-ms\":10000,\"dimension\":\"ROUTE\"}");
        try (GatewayConfigUpdater updater = new GatewayConfigUpdater(store, parser, A, executor)) {
            updater.offer(limited);
            executor.runNext();
            assertThat(store.current().version()).isEqualTo(1);
            assertThat(store.current().routes().match("GET", "/api/item").route().routeId()).isEqualTo("a");
            updater.offer(C);
            executor.runNext();
            assertSnapshot(store, "c", 2, C);
        }
    }

    @Test
    void compilerValidationFailurePreservesSnapshotAndDoesNotPreventLaterValidUpdate() {
        Fixture fixture = fixture();
        String invalidReference = B.replace("\"auth-policy\":\"NONE\"", "\"auth-policy\":\"API_KEY\"");
        GatewayConfigSnapshot initial = fixture.store.current();
        try (GatewayConfigUpdater updater = fixture.updater()) {
            updater.offer(invalidReference);
            fixture.executor.runNext();
            updater.offer(invalidReference);
            fixture.executor.runNext();
            assertThat(fixture.store.current()).isSameAs(initial);
            verify(fixture.parser, times(1)).parse(invalidReference);
            updater.offer(C);
            fixture.executor.runNext();
            assertSnapshot(fixture.store, "c", 2, C);
        }
    }

    @Test
    void unexpectedRuntimeCompilationFailureDoesNotStrandDrainOrExposeExceptionMessage() {
        Fixture fixture = fixture();
        GatewayConfigStore store = spy(fixture.store);
        String secret = "test-only-private-compilation-message";
        doThrow(new IllegalStateException(secret)).doCallRealMethod()
                .when(store).update(any(GatewayConfigCandidate.class), any(GatewayConfigOrigin.class));
        Logger logger = (Logger) LoggerFactory.getLogger(GatewayConfigUpdater.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try (GatewayConfigUpdater updater = new GatewayConfigUpdater(store, fixture.parser, A, fixture.executor)) {
            doAnswer(invocation -> {
                updater.offer(C);
                return invocation.callRealMethod();
            }).when(fixture.parser).parse(B);
            updater.offer(B);
            fixture.executor.runNext();
            assertSnapshot(store, "c", 2, C);
            assertThat(appender.list).anySatisfy(event -> assertThat(event.getLevel().toString()).isEqualTo("WARN"));
            assertThat(appender.list).allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).doesNotContain(secret, B, C);
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void parsingRunsOnWorkerThreadAndProductionExecutorStopsOnClose() throws Exception {
        GatewayConfigJsonCodec parser = spy(new GatewayConfigJsonCodec());
        GatewayConfigStore store = store(parser);
        clearInvocations(parser);
        AtomicReference<Thread> parsingThread = new AtomicReference<>();
        CountDownLatch parsed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            parsingThread.set(Thread.currentThread());
            parsed.countDown();
            await(release);
            return invocation.callRealMethod();
        }).when(parser).parse(B);
        GatewayConfigUpdater updater = new GatewayConfigUpdater(store, parser, A);
        try {
            updater.offer(B);
            assertThat(parsed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(parsingThread.get()).isNotSameAs(Thread.currentThread());
            updater.close();
        } finally {
            release.countDown();
            updater.close();
            Thread worker = parsingThread.get();
            if (worker != null) {
                worker.join(5_000);
                assertThat(worker.isAlive()).isFalse();
            }
        }
        assertSnapshot(store, "a", 1, A);
    }

    @Test
    void closeCreatesPublicationBarrierEvenWhenAlreadyParsingTaskCompletesLater() throws Exception {
        Fixture fixture = fixture();
        GatewayConfigSnapshot initial = fixture.store.current();
        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            parsing.countDown();
            await(release);
            return invocation.callRealMethod();
        }).when(fixture.parser).parse(B);
        ExecutorService runner = Executors.newSingleThreadExecutor();
        GatewayConfigUpdater updater = fixture.updater();
        try {
            updater.offer(B);
            Future<?> drain = runner.submit(fixture.executor::runNext);
            assertThat(parsing.await(5, TimeUnit.SECONDS)).isTrue();
            updater.offer(C);
            updater.close();
            updater.close();
            assertThat(fixture.executor.isShutdown()).isTrue();
            assertThatIllegalStateException().isThrownBy(() -> updater.offer(C));
            release.countDown();
            drain.get(5, TimeUnit.SECONDS);
            assertThat(fixture.store.current()).isSameAs(initial);
            verify(fixture.parser, never()).parse(C);
            assertThat(fixture.executor.queued()).isZero();
        } finally {
            release.countDown();
            updater.close();
            runner.shutdownNow();
            assertThat(runner.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void closeCancelsUnstartedContentAndRejectsLaterOffers() {
        Fixture fixture = fixture();
        GatewayConfigUpdater updater = fixture.updater();
        updater.offer(B);
        updater.close();
        updater.close();
        assertThat(fixture.executor.queued()).isZero();
        assertThatIllegalStateException().isThrownBy(() -> updater.offer(C));
        verifyNoInteractions(fixture.parser);
        assertSnapshot(fixture.store, "a", 1, A);
    }

    @Test
    void logsRejectedContentOnlyOnceWithoutHashInputUnknownFieldOrCause() {
        Fixture fixture = fixture();
        String hash = "a".repeat(64);
        String invalid = "{\"schemaVersion\":1,\"" + hash + "\":\"test-only-private-value\"}";
        Logger logger = (Logger) LoggerFactory.getLogger(GatewayConfigUpdater.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try (GatewayConfigUpdater updater = fixture.updater()) {
            updater.offer(invalid);
            fixture.executor.runNext();
            updater.offer(invalid);
            fixture.executor.runNext();
            assertThat(appender.list).hasSize(1);
            assertThat(appender.list.get(0).getFormattedMessage()).contains("currentVersion=1")
                    .doesNotContain(hash, invalid, "test-only-private-value", GatewayConfigOrigin.digest(invalid));
            assertThat(appender.list.get(0).getThrowableProxy()).isNull();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void parseFailureLogsSafeFieldLocationInsteadOfAnOpaquePlaceholder() {
        Fixture fixture = fixture();
        String invalid = "{\"schemaVersion\":1,\"routes\":[{\"route-id\":\"a\",\"path-pattern\":\"/api/**\","
                + "\"methods\":\"GET\",\"upstream-uri\":\"http://localhost:8082\",\"auth-policy\":\"NONE\"}],"
                + "\"api-keys\":[]}";
        Logger logger = (Logger) LoggerFactory.getLogger(GatewayConfigUpdater.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try (GatewayConfigUpdater updater = fixture.updater()) {
            updater.offer(invalid);
            fixture.executor.runNext();
            assertThat(appender.list).hasSize(1);
            String message = appender.list.get(0).getFormattedMessage();
            assertThat(message)
                    .contains("currentVersion=1", "reason=invalid configuration field $.routes[0].methods")
                    .doesNotContain("reason=safe", invalid, GatewayConfigOrigin.digest(invalid));
            assertThat(appender.list.get(0).getThrowableProxy()).isNull();
            assertSnapshot(fixture.store, "a", 1, A);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void doesNotSwallowFatalErrorsAndCanScheduleAgainAfterAbortedWorker() {
        Fixture fixture = fixture();
        doThrow(new AssertionError("test fatal error")).when(fixture.parser).parse(B);
        try (GatewayConfigUpdater updater = fixture.updater()) {
            updater.offer(B);
            assertThatThrownBy(fixture.executor::runNext).isInstanceOf(AssertionError.class);
            updater.offer(C);
            fixture.executor.runNext();
            assertSnapshot(fixture.store, "c", 2, C);
        }
    }

    private static Fixture fixture() {
        GatewayConfigJsonCodec parser = spy(new GatewayConfigJsonCodec());
        GatewayConfigStore store = store(parser);
        clearInvocations(parser);
        return new Fixture(parser, store, new ManualExecutor());
    }

    private static GatewayConfigStore store(GatewayConfigJsonCodec parser) {
        return new GatewayConfigStore(parser.parse(A), Clock.systemUTC(), true, GatewayConfigOrigin.nacos(A));
    }

    private static void assertSnapshot(GatewayConfigStore store, String route, long version, String content) {
        GatewayConfigSnapshot snapshot = store.current();
        assertThat(snapshot.version()).isEqualTo(version);
        assertThat(snapshot.routes().match("GET", "/api/item").route().routeId()).isEqualTo(route);
        assertThat(snapshot.origin().source()).isEqualTo("NACOS");
        assertThat(snapshot.origin().revision()).isEqualTo(GatewayConfigOrigin.digest(content));
    }

    private static String content(String id) {
        return "{\"schemaVersion\":1,\"routes\":[{\"route-id\":\"" + id + "\",\"path-pattern\":\"/api/**\","
                + "\"methods\":[\"GET\"],\"upstream-uri\":\"http://localhost:8082\",\"auth-policy\":\"NONE\"}],\"api-keys\":[]}";
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("test barrier timed out");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            // Closing the production worker interrupts parsing; finish the parse to exercise the publication gate.
        }
    }

    private record Fixture(GatewayConfigJsonCodec parser, GatewayConfigStore store, ManualExecutor executor) {
        GatewayConfigUpdater updater() {
            return new GatewayConfigUpdater(store, parser, A, executor);
        }
    }

    private static final class ManualExecutor extends AbstractExecutorService {
        private final Queue<Runnable> tasks = new ArrayDeque<>();
        private boolean shutdown;

        @Override
        public synchronized void execute(Runnable command) {
            if (shutdown) {
                throw new RejectedExecutionException("test executor closed");
            }
            tasks.add(command);
        }

        synchronized int queued() {
            return tasks.size();
        }

        void runNext() {
            Runnable command;
            synchronized (this) {
                command = tasks.poll();
            }
            assertThat(command).as("one scheduled drain").isNotNull();
            command.run();
        }

        @Override
        public synchronized void shutdown() {
            shutdown = true;
        }

        @Override
        public synchronized List<Runnable> shutdownNow() {
            shutdown = true;
            List<Runnable> removed = List.copyOf(tasks);
            tasks.clear();
            return removed;
        }

        @Override
        public synchronized boolean isShutdown() {
            return shutdown;
        }

        @Override
        public synchronized boolean isTerminated() {
            return shutdown && tasks.isEmpty();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return isTerminated();
        }
    }
}
