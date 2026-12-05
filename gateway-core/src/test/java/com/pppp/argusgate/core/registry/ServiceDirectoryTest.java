package com.pppp.argusgate.core.registry;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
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
