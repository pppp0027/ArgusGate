package com.pppp.argusgate.core.observability.micrometer;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToDoubleFunction;

import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static com.pppp.argusgate.core.observability.MetricsContract.SERVICE_INSTANCES;
import static org.assertj.core.api.Assertions.assertThat;

class ServiceMetricsTest {

    private static final String SERVICE = "demo-provider";
    private static final String OTHER_SERVICE = "other-provider";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ServiceDirectory directory = new ServiceDirectory();
    private final ServiceMetrics metrics = new ServiceMetrics(registry, directory);

    @Test
    void configuredPlaceholderIsReplacedByLiveCountsWithoutDuplicateRegistration() {
        config(1, SERVICE);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();

        // Replaying the applied version re-reconciles idempotently.
        config(1, SERVICE);
        assertThat(gauges(SERVICE)).hasSize(2);

        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));
        metrics.instancesReplaced(SERVICE, 1);
        assertThat(instances("available")).isEqualTo(1.0);

        metrics.instancesReplaced(SERVICE, 1);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);
    }

    @Test
    void staleLifecycleCannotResurrectARemovedGaugeOrDeleteANewerOne() {
        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));
        metrics.instancesReplaced(SERVICE, 5);
        assertThat(instances("available")).isEqualTo(1.0);

        metrics.serviceRemoved(SERVICE, 5);
        assertThat(gauges(SERVICE)).isEmpty();

        metrics.instancesReplaced(SERVICE, 4);
        assertThat(gauges(SERVICE)).isEmpty();

        metrics.instancesReplaced(SERVICE, 6);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);

        // A late removal of the retired lifecycle must not touch the re-created service.
        metrics.serviceRemoved(SERVICE, 5);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);

        metrics.serviceRemoved(SERVICE, 6);
        assertThat(gauges(SERVICE)).isEmpty();
    }

    @Test
    void staleDirectorySnapshotCannotLowerTheLifecycleObservedByALateRemoval() {
        metrics.instancesReplaced(SERVICE, 2);
        // An older initial directory snapshot applied late must not lower the lifecycle.
        metrics.instancesReplaced(SERVICE, 1);

        metrics.serviceRemoved(SERVICE, 1);
        assertThat(gauges(SERVICE)).hasSize(2);

        metrics.serviceRemoved(SERVICE, 2);
        assertThat(gauges(SERVICE)).isEmpty();
    }

    @Test
    void removedLifecycleKeepsATombstoneEvenBeforeAnyGaugeWasCreated() {
        metrics.serviceRemoved("unknown-service", 3);
        assertThat(gauges("unknown-service")).isEmpty();

        metrics.instancesReplaced("unknown-service", 2);
        metrics.instancesReplaced("unknown-service", 3);
        assertThat(gauges("unknown-service")).isEmpty();

        metrics.instancesReplaced("unknown-service", 4);
        assertThat(gauges("unknown-service")).hasSize(2);
    }

    @Test
    void nonPositiveLifecyclesAreIgnoredWithoutCreatingEntriesOrMeters() {
        metrics.instancesReplaced(SERVICE, 0);
        metrics.serviceRemoved(SERVICE, -1);
        assertThat(gauges(SERVICE)).isEmpty();

        config(1, SERVICE);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();

        // Non-positive notifications must not remove a configured placeholder either.
        metrics.instancesReplaced(SERVICE, 0);
        metrics.serviceRemoved(SERVICE, 0);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();
    }

    @Test
    void configuredPlaceholderIsRemovedWithoutADirectoryEntryAndRestoredOnReAdd() {
        config(1, SERVICE);
        config(1, SERVICE);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();

        // The service never entered the directory; config removal must still clean the gauges.
        config(2);
        assertThat(gauges(SERVICE)).isEmpty();

        config(3, SERVICE);
        assertThat(gauges(SERVICE)).hasSize(2);

        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));
        metrics.instancesReplaced(SERVICE, 1);
        assertThat(instances("available")).isEqualTo(1.0);
    }

    @Test
    void configReconciliationLeavesDirectoryOwnedGaugesToLifecycleRemoval() {
        config(1, SERVICE);
        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));
        metrics.instancesReplaced(SERVICE, 5);
        assertThat(instances("available")).isEqualTo(1.0);

        // The service is configured away, but its real gauge belongs to the directory lifecycle.
        config(2);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);

        metrics.serviceRemoved(SERVICE, 5);
        assertThat(gauges(SERVICE)).isEmpty();

        // A late replacement of the retired lifecycle must not rebuild the removed gauge.
        metrics.instancesReplaced(SERVICE, 4);
        assertThat(gauges(SERVICE)).isEmpty();

        metrics.instancesReplaced(SERVICE, 6);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);

        // A late removal of the retired lifecycle must not delete the new lifecycle's gauges.
        metrics.serviceRemoved(SERVICE, 5);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);

        metrics.serviceRemoved(SERVICE, 6);
        assertThat(gauges(SERVICE)).isEmpty();
    }

    @Test
    void reAddedConfiguredServiceRegainsZeroPlaceholderAfterItsLifecycleTombstone() {
        config(1, SERVICE);
        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));
        metrics.instancesReplaced(SERVICE, 5);
        assertThat(instances("available")).isEqualTo(1.0);

        config(2);
        assertThat(gauges(SERVICE)).hasSize(2);

        directory.remove(SERVICE);
        metrics.serviceRemoved(SERVICE, 5);
        assertThat(gauges(SERVICE)).isEmpty();

        // Re-referenced but not synced yet: the old lifecycle tombstone must not block a placeholder.
        config(3, SERVICE);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();

        config(4);
        assertThat(gauges(SERVICE)).isEmpty();

        config(5, SERVICE);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();
    }

    @Test
    void delayedRemovalAfterConfiguredReAddStillLeavesPlaceholder() {
        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));
        metrics.instancesReplaced(SERVICE, 5);
        config(1, SERVICE);
        config(2);

        // The directory already removed the service, but its notification is still in flight.
        directory.remove(SERVICE);
        config(3, SERVICE);
        metrics.serviceRemoved(SERVICE, 5);

        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();
    }

    @Test
    void tombstoneBeforeConfiguredReAddStillLeavesPlaceholder() {
        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));
        metrics.instancesReplaced(SERVICE, 5);
        directory.remove(SERVICE);
        metrics.serviceRemoved(SERVICE, 5);

        config(1, SERVICE);

        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();
    }

    @Test
    void lateDirectoryNotificationsCannotTouchAPlaceholderRestoredOverATombstone() {
        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));
        metrics.instancesReplaced(SERVICE, 5);
        directory.remove(SERVICE);
        metrics.serviceRemoved(SERVICE, 5);
        config(1, SERVICE);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();

        // Late replacements of the tombstoned lifecycle must not turn the placeholder into a gauge.
        metrics.instancesReplaced(SERVICE, 5);
        metrics.instancesReplaced(SERVICE, 4);
        // Late removals of the tombstoned lifecycle must not delete the placeholder.
        metrics.serviceRemoved(SERVICE, 5);
        metrics.serviceRemoved(SERVICE, 4);
        metrics.serviceRemoved(SERVICE, 3);

        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();
    }

    @Test
    void newLifecycleTakesOverThePlaceholderPairAndLateEventsCannotResurrectIt() {
        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));
        metrics.instancesReplaced(SERVICE, 5);
        directory.remove(SERVICE);
        metrics.serviceRemoved(SERVICE, 5);
        config(1, SERVICE);
        assertThat(instances("available")).isZero();

        directory.replace(SERVICE, List.of(instance(SERVICE, "B")));
        metrics.instancesReplaced(SERVICE, 6);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);

        // A late removal of the retired lifecycle must not touch the new lifecycle's gauges.
        metrics.serviceRemoved(SERVICE, 5);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);

        // The new lifecycle removal retires the real gauges, but the configured service keeps
        // its pair as a zero-valued placeholder.
        directory.remove(SERVICE);
        metrics.serviceRemoved(SERVICE, 6);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();

        // Neither retired lifecycle may resurrect real counts through a late replacement.
        metrics.instancesReplaced(SERVICE, 5);
        metrics.instancesReplaced(SERVICE, 6);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();

        // Config removal is the only way to drop the placeholder.
        config(2);
        assertThat(gauges(SERVICE)).isEmpty();
    }

    @Test
    void configRemovalBeforeRemovalNotificationKeepsLiveGaugesThenCleansThem() {
        config(1, SERVICE);
        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));
        metrics.instancesReplaced(SERVICE, 1);

        config(2);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);

        metrics.serviceRemoved(SERVICE, 1);
        assertThat(gauges(SERVICE)).isEmpty();
    }

    @Test
    void removalNotificationBeforeConfigRemovalLeavesPlaceholderThenCleansIt() {
        config(1, SERVICE);
        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));
        metrics.instancesReplaced(SERVICE, 1);

        directory.remove(SERVICE);
        metrics.serviceRemoved(SERVICE, 1);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();

        config(2);
        assertThat(gauges(SERVICE)).isEmpty();
    }

    @Test
    void oldConfigVersionCannotRemoveAConfiguredPlaceholder() {
        config(2, SERVICE);

        config(1);

        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();
    }

    @Test
    void oldConfigVersionCannotRestoreRemovedMeters() {
        config(1, SERVICE);
        assertThat(gauges(SERVICE)).hasSize(2);

        config(2);
        assertThat(gauges(SERVICE)).isEmpty();

        config(1, SERVICE);
        assertThat(gauges(SERVICE)).isEmpty();
    }

    @Test
    void repeatedConfigRemoveAndReAddKeepsOneGaugePair() {
        long version = 1;
        for (int cycle = 0; cycle < 3; cycle++) {
            config(version++, SERVICE);
            assertThat(gauges(SERVICE)).hasSize(2);
            assertThat(instances("available")).isZero();

            config(version++);
            assertThat(gauges(SERVICE)).isEmpty();
        }

        config(version, SERVICE);
        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();
    }

    @Test
    void meterRegistrationFailureIsIsolatedPerServiceAndHealsOnSameVersionReplay() {
        FailingGaugeRegistry failing = new FailingGaugeRegistry("broken-service", 1);
        ServiceMetrics adapter = new ServiceMetrics(failing, directory);

        adapter.configuredServicesChanged(1, Set.of("broken-service", SERVICE));

        assertThat(failing.find(SERVICE_INSTANCES).tag("service", "broken-service").gauges()).isEmpty();
        assertThat(failing.find(SERVICE_INSTANCES).tag("service", SERVICE).gauges()).hasSize(2);

        // The same version replay re-reconciles and retries the failed registration.
        adapter.configuredServicesChanged(1, Set.of("broken-service", SERVICE));

        assertThat(failing.find(SERVICE_INSTANCES).tag("service", "broken-service").gauges()).hasSize(2);
    }

    @Test
    void failedRemovalKeepsTombstonedStateAndCacheUntilALaterEventRetries() {
        FailingRemoveRegistry failing = new FailingRemoveRegistry();
        ServiceMetrics adapter = new ServiceMetrics(failing, directory);
        directory.replace(SERVICE, List.of(instance(SERVICE, "A")));

        adapter.configuredServicesChanged(1, Set.of(SERVICE));
        adapter.instancesReplaced(SERVICE, 5);
        adapter.configuredServicesChanged(2, Set.of());
        assertThat(failing.find(SERVICE_INSTANCES).tag("service", SERVICE).gauges()).hasSize(2);

        failing.failRemovals = true;
        directory.remove(SERVICE);
        adapter.serviceRemoved(SERVICE, 5);
        assertThat(failing.find(SERVICE_INSTANCES).tag("service", SERVICE).gauges()).hasSize(2);

        failing.failRemovals = false;
        // The tombstoned lifecycle stays retained: a late replacement is rejected and its
        // reconciliation retries the pending removal instead of resurrecting a real gauge.
        adapter.instancesReplaced(SERVICE, 5);

        assertThat(failing.find(SERVICE_INSTANCES).tag("service", SERVICE).gauges()).isEmpty();
    }

    @Test
    void failedRemovalOfANeverSyncedEntryKeepsItUntilRemovalSucceeds() {
        FailingRemoveRegistry failing = new FailingRemoveRegistry();
        ServiceMetrics adapter = new ServiceMetrics(failing, directory);

        adapter.configuredServicesChanged(1, Set.of(SERVICE));
        failing.failRemovals = true;
        adapter.configuredServicesChanged(2, Set.of());
        adapter.configuredServicesChanged(2, Set.of());

        failing.failRemovals = false;
        adapter.configuredServicesChanged(2, Set.of());

        assertThat(failing.find(SERVICE_INSTANCES).tag("service", SERVICE).gauges()).isEmpty();
    }

    @Test
    void closeWaitsForInFlightConfigReconciliationAndStopsLaterMeters() throws Exception {
        BlockingRegistry blocking = new BlockingRegistry();
        ServiceMetrics adapter = new ServiceMetrics(blocking, directory);

        closeDuringTransition(blocking, adapter,
                () -> adapter.configuredServicesChanged(1, Set.of(SERVICE)));

        assertThat(blocking.find(SERVICE_INSTANCES).tag("service", SERVICE).gauges()).hasSize(2);
        adapter.configuredServicesChanged(2, Set.of(OTHER_SERVICE));
        adapter.instancesReplaced(OTHER_SERVICE, 1);
        adapter.serviceRemoved(OTHER_SERVICE, 1);
        adapter.serviceRemoved(SERVICE, 1);

        assertThat(blocking.find(SERVICE_INSTANCES).tag("service", OTHER_SERVICE).gauges()).isEmpty();
        assertThat(blocking.find(SERVICE_INSTANCES).tag("service", SERVICE).gauges()).hasSize(2);
    }

    @Test
    void closeWaitsForInFlightDirectoryReplacementAndStopsLaterMeters() throws Exception {
        BlockingRegistry blocking = new BlockingRegistry();
        ServiceMetrics adapter = new ServiceMetrics(blocking, directory);

        closeDuringTransition(blocking, adapter, () -> adapter.instancesReplaced(SERVICE, 1));

        assertThat(blocking.find(SERVICE_INSTANCES).tag("service", SERVICE).gauges()).hasSize(2);
        adapter.instancesReplaced(OTHER_SERVICE, 1);
        adapter.serviceRemoved(OTHER_SERVICE, 1);
        adapter.instancesReplaced(SERVICE, 2);

        assertThat(blocking.find(SERVICE_INSTANCES).tag("service", OTHER_SERVICE).gauges()).isEmpty();
        assertThat(blocking.find(SERVICE_INSTANCES).tag("service", SERVICE).gauges()).hasSize(2);
    }

    @Test
    void closedAdapterDoesNotCreateRestoreOrRemoveMeters() {
        ServiceMetrics adapter = new ServiceMetrics(registry, directory);
        adapter.configuredServicesChanged(1, Set.of(SERVICE));
        assertThat(gauges(SERVICE)).hasSize(2);

        adapter.close();
        adapter.close();

        adapter.configuredServicesChanged(2, Set.of(OTHER_SERVICE));
        adapter.configuredServicesChanged(3, Set.of());
        adapter.instancesReplaced(SERVICE, 1);
        adapter.serviceRemoved(SERVICE, 1);

        assertThat(gauges(SERVICE)).hasSize(2);
        assertThat(gauges(OTHER_SERVICE)).isEmpty();
    }

    private void config(long version, String... services) {
        metrics.configuredServicesChanged(version, Set.of(services));
    }

    private Collection<Gauge> gauges(String service) {
        return registry.find(SERVICE_INSTANCES).tag("service", service).gauges();
    }

    private double instances(String state) {
        return registry.get(SERVICE_INSTANCES).tag("service", SERVICE).tag("state", state).gauge().value();
    }

    private static UpstreamInstance instance(String service, String id) {
        return new UpstreamInstance(service, id, "127.0.0.1", 18082, 1.0, true, true, "http");
    }

    private static void closeDuringTransition(BlockingRegistry blocking, ServiceMetrics adapter,
                                              Runnable transition) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> running = executor.submit(transition);
            assertThat(blocking.registrationStarted.await(5, TimeUnit.SECONDS)).isTrue();

            CountDownLatch closeStarted = new CountDownLatch(1);
            CountDownLatch closeFinished = new CountDownLatch(1);
            Future<?> closing = executor.submit(() -> {
                closeStarted.countDown();
                adapter.close();
                closeFinished.countDown();
            });
            assertThat(closeStarted.await(5, TimeUnit.SECONDS)).isTrue();
            // The transition holds the state lock while blocked inside gauge registration, so
            // close cannot complete before the transition is released.
            assertThat(closeFinished.await(100, TimeUnit.MILLISECONDS)).isFalse();

            blocking.allowRegistration.countDown();
            running.get(5, TimeUnit.SECONDS);
            closing.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    /** Blocks the first gauge registration so close/transition interleavings are deterministic. */
    private static final class BlockingRegistry extends SimpleMeterRegistry {

        private final CountDownLatch registrationStarted = new CountDownLatch(1);
        private final CountDownLatch allowRegistration = new CountDownLatch(1);

        @Override
        protected <T> Gauge newGauge(Meter.Id id, T obj, ToDoubleFunction<T> valueFunction) {
            registrationStarted.countDown();
            try {
                if (!allowRegistration.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test-only-registration-timeout");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(exception);
            }
            return super.newGauge(id, obj, valueFunction);
        }
    }

    /** Fails the first gauge registrations of one service to model meter creation failures. */
    private static final class FailingGaugeRegistry extends SimpleMeterRegistry {

        private final String failingService;
        private final AtomicInteger remainingFailures;

        private FailingGaugeRegistry(String failingService, int failures) {
            this.failingService = failingService;
            this.remainingFailures = new AtomicInteger(failures);
        }

        @Override
        protected <T> Gauge newGauge(Meter.Id id, T obj, ToDoubleFunction<T> valueFunction) {
            if (failingService.equals(id.getTag("service"))
                    && remainingFailures.getAndUpdate(remaining -> Math.max(0, remaining - 1)) > 0) {
                throw new IllegalStateException("test-only-gauge-failure");
            }
            return super.newGauge(id, obj, valueFunction);
        }
    }

    /** Models a registry whose meter removal fails until the test flips the flag. */
    private static final class FailingRemoveRegistry extends SimpleMeterRegistry {

        private boolean failRemovals;

        @Override
        public Meter remove(Meter meter) {
            if (failRemovals) {
                throw new IllegalStateException("test-only-remove-failure");
            }
            return super.remove(meter);
        }
    }
}
