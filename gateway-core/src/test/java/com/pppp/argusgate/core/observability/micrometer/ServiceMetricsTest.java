package com.pppp.argusgate.core.observability.micrometer;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static com.pppp.argusgate.core.observability.MetricsContract.SERVICE_INSTANCES;
import static org.assertj.core.api.Assertions.assertThat;

class ServiceMetricsTest {

    private static final String SERVICE = "demo-provider";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ServiceDirectory directory = new ServiceDirectory();
    private final ServiceMetrics metrics = new ServiceMetrics(registry, directory, () -> false);

    @Test
    void placeholderIsReplacedByLiveCountsAndDuplicateLifecycleKeepsOneGaugePair() {
        metrics.ensurePlaceholder(SERVICE);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);

        directory.replace(SERVICE, List.of(instance("A")));
        metrics.instancesReplaced(SERVICE, 1);
        assertThat(instances("available")).isEqualTo(1.0);

        metrics.instancesReplaced(SERVICE, 1);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);
    }

    @Test
    void staleLifecycleCannotResurrectARemovedGaugeOrDeleteANewerOne() {
        directory.replace(SERVICE, List.of(instance("A")));
        metrics.instancesReplaced(SERVICE, 5);
        assertThat(instances("available")).isEqualTo(1.0);

        metrics.serviceRemoved(SERVICE, 5);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();

        metrics.instancesReplaced(SERVICE, 4);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();

        metrics.instancesReplaced(SERVICE, 6);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);

        // A late removal of the retired lifecycle must not touch the re-created service.
        metrics.serviceRemoved(SERVICE, 5);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);

        metrics.serviceRemoved(SERVICE, 6);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();
    }

    @Test
    void olderInitialSnapshotCannotLowerTheLifecycleObservedByALateRemoval() {
        directory.replace(SERVICE, List.of(instance("A")));
        metrics.instancesReplaced(SERVICE, 2);
        metrics.applyInitial(new ServiceDirectory.ServiceView(SERVICE, 1));

        metrics.serviceRemoved(SERVICE, 1);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);

        metrics.serviceRemoved(SERVICE, 2);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();
    }

    @Test
    void removedLifecycleKeepsATombstoneEvenBeforeAnyGaugeWasCreated() {
        metrics.serviceRemoved("unknown-service", 3);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();

        metrics.instancesReplaced("unknown-service", 2);
        metrics.instancesReplaced("unknown-service", 3);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();

        metrics.instancesReplaced("unknown-service", 4);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
    }

    @Test
    void configuredPlaceholderIsRemovedWithoutADirectoryEntryAndRestoredOnReAdd() {
        metrics.configuredServicesChanged(Set.of(SERVICE));
        metrics.configuredServicesChanged(Set.of(SERVICE));
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();

        // The service never entered the directory; config removal must still clean the gauges.
        metrics.configuredServicesChanged(Set.of());
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();

        metrics.configuredServicesChanged(Set.of(SERVICE));
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);

        directory.replace(SERVICE, List.of(instance("A")));
        metrics.instancesReplaced(SERVICE, 1);
        assertThat(instances("available")).isEqualTo(1.0);
    }

    @Test
    void configReconciliationLeavesDirectoryOwnedGaugesToLifecycleRemoval() {
        directory.replace(SERVICE, List.of(instance("A")));
        metrics.instancesReplaced(SERVICE, 5);
        assertThat(instances("available")).isEqualTo(1.0);

        // The service is configured away, but its real gauge belongs to the directory lifecycle.
        metrics.configuredServicesChanged(Set.of());
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);

        metrics.serviceRemoved(SERVICE, 5);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();

        // A late replacement of the retired lifecycle must not rebuild the removed gauge.
        metrics.instancesReplaced(SERVICE, 4);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();

        metrics.instancesReplaced(SERVICE, 6);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);

        // A late removal of the retired lifecycle must not delete the new lifecycle's gauges.
        metrics.serviceRemoved(SERVICE, 5);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);
    }

    @Test
    void reAddedConfiguredServiceRegainsZeroPlaceholderAfterItsLifecycleTombstone() {
        metrics.configuredServicesChanged(Set.of(SERVICE));
        directory.replace(SERVICE, List.of(instance("A")));
        metrics.instancesReplaced(SERVICE, 5);
        assertThat(instances("available")).isEqualTo(1.0);

        metrics.configuredServicesChanged(Set.of());
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);

        directory.remove(SERVICE);
        metrics.serviceRemoved(SERVICE, 5);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();

        // Re-referenced but not synced yet: the old lifecycle tombstone must not block a placeholder.
        metrics.configuredServicesChanged(Set.of(SERVICE));
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();

        metrics.configuredServicesChanged(Set.of());
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();

        metrics.configuredServicesChanged(Set.of(SERVICE));
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();
    }

    @Test
    void lateDirectoryNotificationsCannotTouchAPlaceholderRestoredOverATombstone() {
        directory.replace(SERVICE, List.of(instance("A")));
        metrics.instancesReplaced(SERVICE, 5);
        directory.remove(SERVICE);
        metrics.serviceRemoved(SERVICE, 5);
        metrics.configuredServicesChanged(Set.of(SERVICE));
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instances("available")).isZero();

        // Late replacements of the tombstoned lifecycle must not turn the placeholder into a gauge.
        metrics.instancesReplaced(SERVICE, 5);
        metrics.instancesReplaced(SERVICE, 4);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();

        // Late removals of the tombstoned lifecycle must not delete the placeholder.
        metrics.serviceRemoved(SERVICE, 5);
        metrics.serviceRemoved(SERVICE, 4);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instances("available")).isZero();
        assertThat(instances("ejected")).isZero();
    }

    @Test
    void newLifecycleTakesOverThePlaceholderPairAndLateEventsCannotResurrectIt() {
        directory.replace(SERVICE, List.of(instance("A")));
        metrics.instancesReplaced(SERVICE, 5);
        directory.remove(SERVICE);
        metrics.serviceRemoved(SERVICE, 5);
        metrics.configuredServicesChanged(Set.of(SERVICE));
        assertThat(instances("available")).isZero();

        directory.replace(SERVICE, List.of(instance("B")));
        metrics.instancesReplaced(SERVICE, 6);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);

        // A late removal of the retired lifecycle must not touch the new lifecycle's gauges.
        metrics.serviceRemoved(SERVICE, 5);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);
        assertThat(instances("available")).isEqualTo(1.0);

        // The new lifecycle removal retires the real gauges and leaves a tombstone.
        directory.remove(SERVICE);
        metrics.serviceRemoved(SERVICE, 6);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();

        // Neither retired lifecycle may resurrect real counts through a late replacement.
        metrics.instancesReplaced(SERVICE, 5);
        metrics.instancesReplaced(SERVICE, 6);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();
    }

    @Test
    void closedAdapterDoesNotCreateOrRestorePlaceholders() {
        AtomicBoolean closed = new AtomicBoolean();
        ServiceMetrics adapter = new ServiceMetrics(registry, directory, closed::get);

        adapter.configuredServicesChanged(Set.of(SERVICE));
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).hasSize(2);

        adapter.configuredServicesChanged(Set.of());
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();

        closed.set(true);
        adapter.ensurePlaceholder(SERVICE);
        adapter.configuredServicesChanged(Set.of(SERVICE));
        adapter.instancesReplaced(SERVICE, 1);
        assertThat(registry.find(SERVICE_INSTANCES).gauges()).isEmpty();
    }

    private double instances(String state) {
        return registry.get(SERVICE_INSTANCES).tag("service", SERVICE).tag("state", state).gauge().value();
    }

    private static UpstreamInstance instance(String id) {
        return new UpstreamInstance(SERVICE, id, "127.0.0.1", 18082, 1.0, true, true, "http");
    }
}
