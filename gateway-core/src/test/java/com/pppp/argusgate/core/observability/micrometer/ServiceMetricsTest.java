package com.pppp.argusgate.core.observability.micrometer;

import java.util.List;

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

    private double instances(String state) {
        return registry.get(SERVICE_INSTANCES).tag("service", SERVICE).tag("state", state).gauge().value();
    }

    private static UpstreamInstance instance(String id) {
        return new UpstreamInstance(SERVICE, id, "127.0.0.1", 18082, 1.0, true, true, "http");
    }
}
