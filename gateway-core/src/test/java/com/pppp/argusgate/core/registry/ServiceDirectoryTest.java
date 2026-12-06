package com.pppp.argusgate.core.registry;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.read.ListAppender;
import com.pppp.argusgate.core.resilience.AttemptOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import static com.pppp.argusgate.core.registry.SmoothWeightedRoundRobinTest.instance;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

@Timeout(20)
class ServiceDirectoryTest {

    @Test
    void replacesImmutableSortedTablesAndFiltersEachInvalidInstanceWithoutLoggingItsValues() {
        Logger logger = (Logger) LoggerFactory.getLogger(ServiceDirectory.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            ServiceDirectory directory = new ServiceDirectory();
            String oversizedId = "b".repeat(257);
            List<UpstreamInstance> input = new ArrayList<>(Arrays.asList(instance("B", 1), instance("A", 1), null,
                    invalid("credential-host", 80, 1, true, true, "http"),
                    invalid("bad host password-secret", 80, 1, true, true, "http"),
                    invalid("localhost", 0, 1, true, true, "http"),
                    invalid("localhost", 65536, 1, true, true, "http"),
                    invalid("localhost", 80, Double.NaN, true, true, "http"),
                    invalid("localhost", 80, Double.POSITIVE_INFINITY, true, true, "http"),
                    invalid("localhost", 80, 0, true, true, "http"),
                    invalid("localhost", 80, -1, true, true, "http"),
                    invalid("localhost", 80, 1, false, true, "http"),
                    invalid("localhost", 80, 1, true, false, "http"),
                    invalid("localhost", 80, 1, true, true, "ftp"),
                    withId("unsafe id space", "localhost", 80),
                    withId("unsafe\nid=equals/slash", "localhost", 80),
                    withId(oversizedId, "localhost", 80)));
            // This otherwise valid instance belongs to another service and is rejected independently.
            input.set(3, new UpstreamInstance("other", "secret-id", "credential-host", 80, 1, true, true, "http"));
            directory.replace("demo", input);
            input.clear();
            List<UpstreamInstance> first = directory.instances("demo");
            assertThat(first).extracting(UpstreamInstance::instanceId).containsExactly("A", "B");
            assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(() -> first.clear());
            directory.replace("demo", List.of(instance("C", 1)));
            assertThat(first).hasSize(2);
            assertThat(directory.select("demo").orElseThrow().instanceId()).isEqualTo("C");
            assertThat(String.join("\n", logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList()))
                    .contains("rejectedCount=15").doesNotContain("password-secret", "credential-host", "secret-id",
                            "unsafe id space", "unsafe\nid=equals/slash", oversizedId);
            directory.replace("demo", List.of());
            assertThat(directory.select("demo")).isEmpty();
            directory.remove("demo");
            assertThat(directory.instances("demo")).isEmpty();
            assertThat(directory.select("missing")).isEmpty();
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void changedAddressAndSchemeWithStableIdReturnLatestValueAndDoNotResetScores() {
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo", List.of(instance("A", 5), instance("B", 1), instance("C", 1)));
        directory.select("demo");
        directory.select("demo");
        UpstreamInstance changed = new UpstreamInstance("demo", "B", "localhost", 9999, 1, true, true, "https");
        directory.replace("demo", List.of(instance("A", 5), changed, instance("C", 1)));
        assertThat(directory.select("demo")).contains(changed);
    }

    @Test
    void duplicateStableIdsAreResolvedDeterministically() {
        ServiceDirectory directory = new ServiceDirectory();
        UpstreamInstance other = new UpstreamInstance("demo", "A", "localhost", 9999, 1, true, true, "https");
        directory.replace("demo", List.of(other, instance("A", 1)));
        assertThat(directory.instances("demo")).containsExactly(instance("A", 1));
        directory.replace("demo", List.of(instance("A", 1), other));
        assertThat(directory.instances("demo")).containsExactly(instance("A", 1));
    }

    @Test
    void concurrentEqualWeightSelectionsAreExactlyBalanced() throws Exception {
        assertDistribution(List.of(instance("C", 1), instance("A", 1), instance("B", 1)), 30_000,
                Map.of("A", 10_000, "B", 10_000, "C", 10_000));
    }

    @Test
    void concurrentFiveOneOneSelectionsHaveAtMostOneCountDeviation() throws Exception {
        assertDistribution(List.of(instance("A", 5), instance("B", 1), instance("C", 1)), 70_000,
                Map.of("A", 50_000, "B", 10_000, "C", 10_000));
    }

    @Test
    void churnAndWeightChangesOnlySelectCurrentInstancesAndConvergeToNewRatio() {
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo", List.of(instance("A", 5), instance("B", 1), instance("C", 1)));
        for (int i = 0; i < 2; i++) {
            directory.select("demo");
        }
        directory.replace("demo", List.of(instance("B", 1), instance("C", 1)));
        Map<String, Long> offline = counts(directory, 10_000);
        assertThat(offline).containsOnlyKeys("B", "C");
        assertThat(Math.abs(offline.get("B") - offline.get("C"))).isLessThanOrEqualTo(1);
        directory.replace("demo", List.of(instance("A", 1), instance("B", 5), instance("C", 1)));
        Map<String, Long> changed = counts(directory, 70_000);
        assertThat(Math.abs(changed.get("A") - 10_000)).isLessThanOrEqualTo(1);
        assertThat(Math.abs(changed.get("B") - 50_000)).isLessThanOrEqualTo(1);
        assertThat(Math.abs(changed.get("C") - 10_000)).isLessThanOrEqualTo(1);
    }

    @Test
    void concurrentReplacementNeverReintroducesCapturedOldInstances() throws Exception {
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo", List.of(instance("A", 1)));
        ExecutorService workers = Executors.newFixedThreadPool(4);
        CyclicBarrier barrier = new CyclicBarrier(4);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                futures.add(workers.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    for (int n = 0; n < 5000; n++) {
                        directory.select("demo");
                    }
                    return null;
                }));
            }
            futures.add(workers.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                for (int n = 0; n < 1000; n++) {
                    directory.replace("demo", List.of(instance("B", 1)));
                    assertThat(directory.select("demo").orElseThrow().instanceId()).isEqualTo("B");
                }
                return null;
            }));
            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
            assertThat(directory.select("demo").orElseThrow().instanceId()).isEqualTo("B");
        } finally {
            workers.shutdownNow();
            assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void blockingHealthEventLogDoesNotBlockUnrelatedOrSameServiceDirectoryOperations() throws Exception {
        Instant now = Instant.parse("2030-01-01T00:00:00Z");
        ServiceDirectory directory = new ServiceDirectory(
                new InstanceHealthSettings(1, Duration.ofSeconds(10), Duration.ofSeconds(60)),
                Clock.fixed(now, ZoneOffset.UTC));
        directory.replace("alpha", List.of(
                new UpstreamInstance("alpha", "A1", "127.0.0.1", 8081, 1, true, true, "http"),
                new UpstreamInstance("alpha", "A2", "127.0.0.1", 8082, 1, true, true, "http")));
        directory.replace("beta", List.of(
                new UpstreamInstance("beta", "B1", "127.0.0.1", 9081, 1, true, true, "http")));

        InstanceSelection selected = directory.selectForAttempt("alpha", Set.of(), now).orElseThrow();
        String ejectedId = selected.instance().instanceId();
        String survivingId = ejectedId.equals("A1") ? "A2" : "A1";

        Logger logger = (Logger) LoggerFactory.getLogger(ServiceDirectory.class);
        CountDownLatch logEntered = new CountDownLatch(1);
        CountDownLatch logResume = new CountDownLatch(1);
        AppenderBase<ILoggingEvent> blockingAppender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getFormattedMessage().contains("instance health changed")
                        && event.getFormattedMessage().contains("service=alpha")) {
                    logEntered.countDown();
                    try {
                        if (!logResume.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("health log appender was not released");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(exception);
                    }
                }
            }
        };
        blockingAppender.start();
        logger.addAppender(blockingAppender);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<?> record = threads.submit(() -> directory.recordAttempt(selected, AttemptOutcome.FAILURE));
            assertThat(logEntered.await(2, TimeUnit.SECONDS)).isTrue();

            // Unrelated service replacement and selection must not be blocked by alpha's health log.
            threads.submit(() -> directory.replace("beta", List.of(
                    new UpstreamInstance("beta", "B2", "127.0.0.1", 9082, 1, true, true, "http"))))
                    .get(1, TimeUnit.SECONDS);
            assertThat(threads.submit(() -> directory.select("beta").orElseThrow().instanceId())
                    .get(1, TimeUnit.SECONDS)).isEqualTo("B2");

            // Same-service selection and replacement must also proceed because computeIfPresent already returned.
            assertThat(threads.submit(() -> directory.select("alpha").orElseThrow().instanceId())
                    .get(1, TimeUnit.SECONDS)).isEqualTo(survivingId);
            threads.submit(() -> directory.replace("alpha", List.of(
                    new UpstreamInstance("alpha", "A1", "127.0.0.1", 8081, 1, true, true, "http"),
                    new UpstreamInstance("alpha", "A2", "127.0.0.1", 8082, 1, true, true, "http"),
                    new UpstreamInstance("alpha", "A3", "127.0.0.1", 8083, 1, true, true, "http"))))
                    .get(1, TimeUnit.SECONDS);

            logResume.countDown();
            record.get(2, TimeUnit.SECONDS);
        } finally {
            logResume.countDown();
            logger.detachAppender(blockingAppender);
            blockingAppender.stop();
            threads.shutdownNow();
            assertThat(threads.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static Map<String, Long> counts(ServiceDirectory directory, int count) {
        return java.util.stream.IntStream.range(0, count).mapToObj(i -> directory.select("demo").orElseThrow().instanceId())
                .collect(Collectors.groupingBy(id -> id, Collectors.counting()));
    }

    private static void assertDistribution(List<UpstreamInstance> instances, int count, Map<String, Integer> expected)
            throws Exception {
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo", instances);
        Map<String, AtomicInteger> actual = Map.of("A", new AtomicInteger(), "B", new AtomicInteger(), "C", new AtomicInteger());
        ExecutorService workers = Executors.newFixedThreadPool(10);
        CyclicBarrier barrier = new CyclicBarrier(10);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 10; i++) {
                futures.add(workers.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    for (int n = 0; n < count / 10; n++) {
                        actual.get(directory.select("demo").orElseThrow().instanceId()).incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
            assertThat(actual.values().stream().mapToInt(AtomicInteger::get).sum()).isEqualTo(count);
            expected.forEach((id, wanted) -> assertThat(Math.abs(actual.get(id).get() - wanted)).isLessThanOrEqualTo(1));
            assertThat(actual.get("A").get()).isEqualTo(expected.get("A"));
            assertThat(actual.get("B").get()).isEqualTo(expected.get("B"));
            assertThat(actual.get("C").get()).isEqualTo(expected.get("C"));
        } finally {
            workers.shutdownNow();
            assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static UpstreamInstance invalid(String host, int port, double weight, boolean healthy, boolean enabled,
                                             String scheme) {
        return new UpstreamInstance("demo", "invalid", host, port, weight, healthy, enabled, scheme);
    }

    private static UpstreamInstance withId(String instanceId, String host, int port) {
        return new UpstreamInstance("demo", instanceId, host, port, 1, true, true, "http");
    }
}
