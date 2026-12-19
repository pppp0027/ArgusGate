package com.pppp.argusgate.core.management;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.registry.InstanceHealthSettings;
import com.pppp.argusgate.core.registry.InstanceHealthState.ProbeState;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.resilience.AttemptOutcome;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConsoleEndpointTest {
    @Test
    void boundedPagesIncludeEmptyServicesAndRedactInstanceIds() throws Exception {
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo", List.of(instance("private-id"), instance("second-id")));
        var result = ConsoleInstancesSnapshot.read(Set.of("absent", "demo"), directory, null, 1, 2);
        assertThat(result.total()).isEqualTo(3);
        assertThat(result.services()).hasSize(2);
        assertThat(result.services().get(0).instances()).isEmpty();
        assertThat(result.services().get(1).instances()).hasSize(1);
        String json = new ObjectMapper().writeValueAsString(result);
        assertThat(json).contains("[::1]:8082").doesNotContain("private-id", "second-id", "http://");
        var next = ConsoleInstancesSnapshot.read(Set.of("absent", "demo"), directory, null, 2, 2);
        assertThat(next.services().get(0).instances()).hasSize(1)
                .doesNotContainAnyElementsOf(result.services().get(1).instances());
    }

    @Test
    void addressExcludesUserInfoPathsAndQueryStrings() throws Exception {
        var directory = new ServiceDirectory();
        directory.replace("demo", List.of(new UpstreamInstance("demo", "raw-id",
                "private@demo.test/internal?token=hidden", 8082, 1, true, true, "http")));
        var result = ConsoleInstancesSnapshot.read(Set.of("demo"), directory, null, 1, 10);
        assertThat(result.services().get(0).instances()).singleElement()
                .extracting(ConsoleInstancesSnapshot.Instance::address).isEqualTo("demo.test:8082");
        assertThat(new ObjectMapper().writeValueAsString(result))
                .doesNotContain("private", "internal", "token", "hidden", "raw-id");
    }

    @Test
    void readingProbeStateNeverClaimsAPermitAndRecoveryClearsTheReason() {
        Clock clock = mock(Clock.class);
        Instant start = Instant.EPOCH;
        when(clock.instant()).thenReturn(start);
        var settings = new InstanceHealthSettings(1, Duration.ofSeconds(1), Duration.ofSeconds(2));
        var directory = new ServiceDirectory(settings, clock);
        directory.replace("demo", List.of(instance("private-id")));
        directory.recordAttempt(directory.selectForAttempt("demo", Set.of(), start).orElseThrow(), AttemptOutcome.FAILURE);
        var waiting = directory.snapshot("demo", 0, 1).instances().get(0).health();
        assertThat(waiting.ejectionReason()).isEqualTo("failure_threshold");
        assertThat(waiting.probeState()).isEqualTo(ProbeState.WAITING);
        when(clock.instant()).thenReturn(start.plusSeconds(1));
        assertThat(directory.snapshot("demo", 0, 1).instances().get(0).health().probeState())
                .isEqualTo(ProbeState.ELIGIBLE);
        var probe = directory.selectForAttempt("demo", Set.of(), clock.instant()).orElseThrow();
        assertThat(directory.snapshot("demo", 0, 1).instances().get(0).health().probeState())
                .isEqualTo(ProbeState.IN_FLIGHT);
        directory.recordAttempt(probe, AttemptOutcome.FAILURE);
        assertThat(directory.snapshot("demo", 0, 1).instances().get(0).health().ejectionReason())
                .isEqualTo("probe_failed");
        when(clock.instant()).thenReturn(start.plusSeconds(3));
        directory.recordAttempt(directory.selectForAttempt("demo", Set.of(), clock.instant()).orElseThrow(),
                AttemptOutcome.SUCCESS);
        var recovered = directory.snapshot("demo", 0, 1).instances().get(0).health();
        assertThat(recovered.ejectionReason()).isNull();
        assertThat(recovered.probeState()).isEqualTo(ProbeState.NONE);
    }

    private UpstreamInstance instance(String id) {
        return new UpstreamInstance("demo", id, "::1", 8082, 1, true, true, "http");
    }
}
