package com.pppp.argusgate.core.registry;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ServiceSubscriptionCoordinatorTest {

    private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    private final Queue<Runnable> control = new ArrayDeque<>();
    private final Queue<Runnable> retries = new ArrayDeque<>();
    private final Queue<Runnable> reconciles = new ArrayDeque<>();
    private final List<Long> delays = new ArrayList<>();
    private final List<Long> reconcileDelays = new ArrayList<>();
    private final FakeClient client = new FakeClient();
    private final ServiceDirectory directory = new ServiceDirectory();
    private double randomValue = 0.5;
    private ServiceSubscriptionCoordinator coordinator;

    @BeforeEach
    void setUp() {
        doAnswer(invocation -> {
            control.add(invocation.getArgument(0));
            return null;
        }).when(scheduler).execute(any(Runnable.class));
        doAnswer(invocation -> {
            long delay = invocation.getArgument(1);
            if (delay >= Duration.ofSeconds(10).toNanos()) {
                reconciles.add(invocation.getArgument(0));
                reconcileDelays.add(delay);
            } else {
                retries.add(invocation.getArgument(0));
                delays.add(delay);
            }
            return mock(ScheduledFuture.class);
        }).when(scheduler).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
        coordinator = coordinator(Duration.ofSeconds(15));
    }

    private ServiceSubscriptionCoordinator coordinator(Duration reconcileInterval) {
        return new ServiceSubscriptionCoordinator(directory, client,
                new DiscoveryRetryPolicy(Duration.ofSeconds(1), Duration.ofSeconds(8), 0.2),
                Clock.systemUTC(), scheduler, () -> randomValue, new DependencyStateRegistry(),
                reconcileInterval);
    }

    @Test
    void reconcileSubscribesFetchesAndRemovalUnsubscribes() {
        client.values.put("demo", List.of(instance("A")));
        coordinator.reconcile(1, Set.of("demo"));
        assertThat(directory.instances("demo")).isEmpty();
        runControl();
        assertThat(client.subscribes).isEqualTo(1);
        assertThat(client.fetches).isEqualTo(1);
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId).containsExactly("A");
        assertThat(coordinator.lastSuccessfulSync()).isNotNull();
        assertThat(coordinator.lastSuccessfulSync("demo")).isEqualTo(coordinator.lastSuccessfulSync());
        coordinator.reconcile(2, Set.of());
        runControl();
        assertThat(coordinator.lastSuccessfulSync("demo")).isNull();
        assertThat(client.unsubscribes).isEqualTo(1);
        assertThat(directory.instances("demo")).isEmpty();
    }

    @Test
    void subscribeFailureUsesOneRetryAndRecoversAfterSuccess() {
        client.failSubscribe = true;
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        assertThat(client.subscribes).isEqualTo(1);
        assertThat(delays).hasSize(1);
        assertThat(delays.get(0)).isBetween(Duration.ofMillis(800).toNanos(), Duration.ofMillis(1200).toNanos());
        coordinator.reconcile(2, Set.of("demo"));
        runControl();
        assertThat(delays).hasSize(1);
        client.failSubscribe = false;
        client.values.put("demo", List.of(instance("A")));
        runRetry();
        assertThat(client.subscribes).isEqualTo(2);
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId).containsExactly("A");
    }

    @Test
    void failureAndRecoveryLogsIdentifyTheService() {
        Logger logger = (Logger) LoggerFactory.getLogger(ServiceSubscriptionCoordinator.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            client.failSubscribe = true;
            coordinator.reconcile(1, Set.of("demo"));
            runControl();
            client.failSubscribe = false;
            client.values.put("demo", List.of(instance("A")));
            runRetry();

            List<String> logs = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(logs).anySatisfy(log -> assertThat(log)
                    .contains("sync=failed", "service=demo", "operation=subscribe"));
            assertThat(logs).anySatisfy(log -> assertThat(log)
                    .contains("sync=recovered", "service=demo"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void fetchFailureRetainsLastListAndRetriesOnlyFetch() {
        client.values.put("demo", List.of(instance("A")));
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        client.connected = false;
        coordinator.checkConnection();
        runControl();
        client.connected = true;
        client.failFetch = true;
        coordinator.checkConnection();
        runControl();
        assertThat(client.fetches).isEqualTo(2);
        assertThat(client.subscribes).isEqualTo(1);
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId).containsExactly("A");
        assertThat(delays).hasSize(1);
        client.failFetch = false;
        client.values.put("demo", List.of(instance("B")));
        runRetry();
        assertThat(client.fetches).isEqualTo(3);
        assertThat(client.subscribes).isEqualTo(1);
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId).containsExactly("B");
    }

    @Test
    void eventDuringInitialFetchWinsAndStaleFetchIsDiscarded() {
        client.values.put("demo", List.of(instance("OLD")));
        client.onFetch = () -> client.emit("demo", List.of(instance("NEW")));
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        runControl();
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId).containsExactly("NEW");
    }

    @Test
    void reconnectAttemptsAgainAndKeepsOldInstancesWhileFetchFails() {
        client.values.put("demo", List.of(instance("A")));
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        client.connected = false;
        coordinator.checkConnection();
        runControl();
        client.connected = true;
        client.failFetch = true;
        coordinator.checkConnection();
        runControl();
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId).containsExactly("A");
        client.failFetch = false;
        client.values.put("demo", List.of(instance("B")));
        runRetry();
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId).containsExactly("B");
    }

    @Test
    void reconnectEmptyResultRetainsOldDirectoryUntilConfirmedThenClearsRecovery() {
        Logger logger = (Logger) LoggerFactory.getLogger(ServiceSubscriptionCoordinator.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            client.values.put("demo", List.of(instance("A")));
            coordinator.reconcile(1, Set.of("demo"));
            runControl();
            client.connected = false;
            coordinator.checkConnection();
            runControl();
            assertThat(coordinator.degraded()).isTrue();
            assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId)
                    .containsExactly("A");

            client.connected = true;
            client.values.put("demo", List.of());
            coordinator.checkConnection();
            runControl();
            assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId)
                    .containsExactly("A");
            assertThat(coordinator.degraded()).isTrue();
            assertThat(reconcileDelays).hasSize(1);

            runReconcile();
            assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId)
                    .containsExactly("A");
            assertThat(coordinator.degraded()).isTrue();
            assertThat(reconciles).hasSize(1);

            runReconcile();
            assertThat(directory.instances("demo")).isEmpty();
            assertThat(coordinator.degraded()).isFalse();
            assertThat(reconciles).isEmpty();
            List<String> logs = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(logs).anySatisfy(log -> assertThat(log)
                    .contains("sync=recovered", "service=demo", "instances=0"));
            assertThat(client.subscribes).isEqualTo(1);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void reconnectWithAlreadyEmptyDirectoryExitsRecoveryAfterConfirmations() {
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        assertThat(directory.instances("demo")).isEmpty();
        assertThat(coordinator.degraded()).isFalse();

        client.connected = false;
        coordinator.checkConnection();
        runControl();
        assertThat(coordinator.degraded()).isTrue();

        client.connected = true;
        coordinator.checkConnection();
        runControl();
        assertThat(directory.instances("demo")).isEmpty();
        assertThat(coordinator.degraded()).isTrue();
        assertThat(reconcileDelays).hasSize(1);

        runReconcile();
        assertThat(coordinator.degraded()).isTrue();
        assertThat(reconciles).hasSize(1);

        runReconcile();
        assertThat(directory.instances("demo")).isEmpty();
        assertThat(coordinator.degraded()).isFalse();
        assertThat(reconciles).isEmpty();

        client.emit("demo", List.of(instance("B")));
        runControl();
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId)
                .containsExactly("B");
        assertThat(coordinator.degraded()).isFalse();
        assertThat(reconciles).isEmpty();
    }

    @Test
    void confirmedEmptyDirectoryRecoversWhenInstancesRegisterThroughPushEvent() {
        client.values.put("demo", List.of(instance("A")));
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        client.connected = false;
        coordinator.checkConnection();
        runControl();
        client.connected = true;
        client.values.put("demo", List.of());
        coordinator.checkConnection();
        runControl();
        runReconcile();
        runReconcile();
        assertThat(directory.instances("demo")).isEmpty();
        assertThat(coordinator.degraded()).isFalse();
        assertThat(reconciles).isEmpty();
        int fetchesAfterConfirm = client.fetches;

        client.emit("demo", List.of(instance("B")));
        runControl();
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId)
                .containsExactly("B");
        assertThat(coordinator.degraded()).isFalse();
        assertThat(client.fetches).isEqualTo(fetchesAfterConfirm);
        assertThat(reconciles).isEmpty();
        assertThat(client.subscribes).isEqualTo(1);
    }

    @Test
    void reconnectEmptyRaceRecoversThroughFallbackReconcileWithoutNewEventOrResubscribe() {
        client.values.put("demo", List.of(instance("A")));
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        client.connected = false;
        coordinator.checkConnection();
        runControl();
        client.connected = true;
        client.values.put("demo", List.of());
        coordinator.checkConnection();
        runControl();
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId).containsExactly("A");
        assertThat(client.subscribes).isEqualTo(1);

        client.values.put("demo", List.of(instance("B")));
        runReconcile();
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId).containsExactly("B");
        assertThat(coordinator.degraded()).isFalse();
        assertThat(client.subscribes).isEqualTo(1);
        assertThat(reconcileDelays).hasSize(1);
        assertThat(client.fetches).isEqualTo(3);
        assertThat(reconciles).isEmpty();
    }

    @Test
    void repeatedReconnectsRecoverWithoutDuplicateSubscriptionsOrMetadataLoss() {
        client.values.put("demo", List.of(versioned("A", "v2", 5)));
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        assertThat(directory.instances("demo")).singleElement().satisfies(instance -> {
            assertThat(instance.instanceId()).isEqualTo("A");
            assertThat(instance.weight()).isEqualTo(5);
            assertThat(instance.serviceVersion()).isEqualTo("v2");
            assertThat(instance.versionStatus()).isEqualTo(ServiceVersionStatus.VALID);
        });

        String previous = "A";
        for (String id : List.of("B", "C", "D")) {
            client.connected = false;
            coordinator.checkConnection();
            runControl();
            assertThat(coordinator.degraded()).isTrue();
            assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId)
                    .containsExactly(previous);

            client.connected = true;
            client.values.put("demo", List.of(versioned(id, "v2", 5)));
            coordinator.checkConnection();
            runControl();
            assertThat(directory.instances("demo")).singleElement().satisfies(instance -> {
                assertThat(instance.instanceId()).isEqualTo(id);
                assertThat(instance.weight()).isEqualTo(5);
                assertThat(instance.serviceVersion()).isEqualTo("v2");
                assertThat(instance.versionStatus()).isEqualTo(ServiceVersionStatus.VALID);
            });
            assertThat(coordinator.degraded()).isFalse();
            assertThat(client.subscribes).isEqualTo(1);
            assertThat(client.unsubscribes).isZero();
            previous = id;
        }
    }

    @Test
    void pushEventIsPrimaryAndStopsDegradedReconcile() {
        client.values.put("demo", List.of(instance("A")));
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        client.connected = false;
        coordinator.checkConnection();
        runControl();
        client.connected = true;
        client.values.put("demo", List.of());
        coordinator.checkConnection();
        runControl();
        assertThat(reconcileDelays).hasSize(1);
        assertThat(coordinator.degraded()).isTrue();

        client.emit("demo", List.of(instance("B")));
        runControl();
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId).containsExactly("B");
        assertThat(coordinator.degraded()).isFalse();
        int fetchesAfterEvent = client.fetches;
        runReconcile();
        assertThat(client.fetches).isEqualTo(fetchesAfterEvent);
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId).containsExactly("B");
    }

    @Test
    void fallbackReconcileUsesFifteenSecondsWithTwentyPercentJitter() {
        client.values.put("demo", List.of(instance("A")));
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        client.connected = false;
        coordinator.checkConnection();
        runControl();

        randomValue = 0.0;
        client.connected = true;
        client.failFetch = true;
        coordinator.checkConnection();
        runControl();
        assertThat(reconcileDelays).containsExactly(Duration.ofSeconds(12).toNanos());

        client.failFetch = false;
        client.values.put("demo", List.of(instance("B")));
        runRetry();
        assertThat(coordinator.degraded()).isFalse();
        reconciles.clear();
        reconcileDelays.clear();

        client.connected = false;
        coordinator.checkConnection();
        runControl();
        randomValue = 1.0;
        client.connected = true;
        client.failFetch = true;
        coordinator.checkConnection();
        runControl();
        assertThat(reconcileDelays).containsExactly(Duration.ofSeconds(18).toNanos());
    }

    @Test
    void degradedReconcileIsSingleFlightAndStopsAfterClose() {
        client.values.put("demo", List.of(instance("A")));
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        client.connected = false;
        coordinator.checkConnection();
        runControl();
        client.connected = true;
        client.failFetch = true;
        coordinator.checkConnection();
        runControl();
        assertThat(reconcileDelays).hasSize(1);
        assertThat(delays).hasSize(1);

        runRetry();
        assertThat(delays).hasSize(2);
        assertThat(reconcileDelays).hasSize(1);

        runReconcile();
        assertThat(reconcileDelays).hasSize(2);
        assertThat(delays).hasSize(2);

        coordinator.close();
        int fetchesAfterClose = client.fetches;
        runReconcile();
        assertThat(client.fetches).isEqualTo(fetchesAfterClose);
        assertThat(reconcileDelays).hasSize(2);
    }

    @Test
    void removedServiceCancelsRetryWorkAndLateCallbacksCannotResurrectIt() {
        client.values.put("demo", List.of(instance("A")));
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        client.connected = false;
        coordinator.checkConnection();
        runControl();
        client.connected = true;
        client.failFetch = true;
        coordinator.checkConnection();
        runControl();
        assertThat(delays).hasSize(1);
        coordinator.reconcile(2, Set.of());
        runControl();
        runRetry();
        client.emitLate(List.of(instance("LATE")));
        assertThat(directory.instances("demo")).isEmpty();
        assertThat(client.subscribes).isEqualTo(1);
    }

    @Test
    void repeatedFailuresKeepOneRetryAndContinueAtTheCappedInterval() {
        client.failSubscribe = true;
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        assertThat(delays).containsExactly(Duration.ofSeconds(1).toNanos());

        coordinator.reconcile(2, Set.of("demo"));
        runControl();
        assertThat(delays).hasSize(1);

        runRetry();
        assertThat(delays).extracting(delay -> delay / 1_000_000_000L).containsExactly(1L, 2L);
        runRetry();
        assertThat(delays).extracting(delay -> delay / 1_000_000_000L).containsExactly(1L, 2L, 4L);
        runRetry();
        assertThat(delays).extracting(delay -> delay / 1_000_000_000L).containsExactly(1L, 2L, 4L, 8L);
        runRetry();
        assertThat(delays).extracting(delay -> delay / 1_000_000_000L).containsExactly(1L, 2L, 4L, 8L, 8L);
        runRetry();
        assertThat(delays).extracting(delay -> delay / 1_000_000_000L).containsExactly(1L, 2L, 4L, 8L, 8L, 8L);
        assertThat(client.subscribes).isEqualTo(6);
    }

    @Test
    void closeIsIdempotentAndUnsubscribesAndClosesTheClient() {
        client.values.put("demo", List.of(instance("A")));
        coordinator.reconcile(1, Set.of("demo"));
        runControl();
        coordinator.close();
        coordinator.close();
        assertThat(client.unsubscribes).isEqualTo(1);
        assertThat(client.closed).isTrue();
        client.emit("demo", List.of(instance("LATE")));
        assertThat(directory.instances("demo")).extracting(UpstreamInstance::instanceId).containsExactly("A");
    }

    private void runControl() {
        Runnable task = control.poll();
        assertThat(task).as("queued control task").isNotNull();
        task.run();
    }

    private void runRetry() {
        Runnable task = retries.poll();
        assertThat(task).as("queued retry task").isNotNull();
        task.run();
    }

    private void runReconcile() {
        Runnable task = reconciles.poll();
        assertThat(task).as("queued reconcile task").isNotNull();
        task.run();
    }

    private static UpstreamInstance instance(String id) {
        return new UpstreamInstance("demo", id, "127.0.0.1", 8082, 1, true, true, "http");
    }

    private static UpstreamInstance versioned(String id, String version, double weight) {
        return new UpstreamInstance("demo", id, "127.0.0.1", 8082, weight, true, true, "http",
                ServiceVersionStatus.VALID, version);
    }

    private static final class FakeClient implements ServiceDiscoveryClient {
        private final Map<String, List<UpstreamInstance>> values = new HashMap<>();
        private final Map<String, Consumer<List<UpstreamInstance>>> listeners = new LinkedHashMap<>();
        private boolean connected = true;
        private boolean failSubscribe;
        private boolean failFetch;
        private int subscribes;
        private int unsubscribes;
        private int fetches;
        private boolean closed;
        private Runnable onFetch;
        private Consumer<List<UpstreamInstance>> lastListener;

        @Override
        public void subscribe(String service, Consumer<List<UpstreamInstance>> listener) {
            subscribes++;
            if (failSubscribe) {
                throw new IllegalStateException("sdk secret value");
            }
            listeners.put(service, listener);
            lastListener = listener;
        }

        @Override
        public void unsubscribe(String service, Consumer<List<UpstreamInstance>> listener) {
            unsubscribes++;
            listeners.remove(service, listener);
        }

        @Override
        public List<UpstreamInstance> instances(String service) {
            fetches++;
            if (failFetch) {
                throw new IllegalStateException("sdk secret value");
            }
            Runnable callback = onFetch;
            onFetch = null;
            if (callback != null) {
                callback.run();
            }
            return values.getOrDefault(service, List.of());
        }

        @Override
        public boolean connected() {
            return connected;
        }

        @Override
        public void close() {
            closed = true;
        }

        private void emit(String service, List<UpstreamInstance> instances) {
            Consumer<List<UpstreamInstance>> listener = listeners.get(service);
            if (listener != null) {
                listener.accept(instances);
            }
        }

        private void emitLate(List<UpstreamInstance> instances) {
            if (lastListener != null) {
                lastListener.accept(instances);
            }
        }
    }
}
