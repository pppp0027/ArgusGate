package com.pppp.argusgate.core.registry;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import com.pppp.argusgate.core.resilience.AttemptOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

@Timeout(10)
class InstanceHealthTest {

    private static final String SERVICE = "demo";
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    private static final Duration EJECTION = Duration.ofSeconds(1);

    @Test
    void invalidVersionCannotBeMarkedValidByAnAdapter() {
        assertThatIllegalArgumentException().isThrownBy(() ->
                new UpstreamInstance(SERVICE, "a", "127.0.0.1", 8080, 1, true, true, "http",
                        ServiceVersionStatus.VALID, "v 2"));
    }

    @Test
    void thresholdCountsConsecutiveDistinctFailuresAndSuccessResetsTheCount() {
        Harness h = new Harness(3, instance("A", 1), instance("B", 1));
        InstanceSelection first = h.select("A");
        h.record(first, AttemptOutcome.FAILURE);
        h.record(first, AttemptOutcome.FAILURE);
        assertThat(first.health().consecutiveFailures()).isEqualTo(1);
        assertThat(first.health().ejectedUntil()).isNull();
        h.record(h.select("A"), AttemptOutcome.CANCELLED);
        h.directory.releaseAttempt(h.select("A"));
        assertThat(first.health().consecutiveFailures()).isEqualTo(1);
        h.record(h.select("A"), AttemptOutcome.SUCCESS);
        assertThat(first.health().consecutiveFailures()).isZero();
        h.record(h.select("A"), AttemptOutcome.FAILURE);
        h.record(h.select("A"), AttemptOutcome.FAILURE);
        assertThat(first.health().ejectedUntil()).isNull();
        h.record(h.select("A"), AttemptOutcome.FAILURE);
        assertThat(first.health().ejectedUntil()).isEqualTo(NOW.plus(EJECTION));
        assertThat(first.health().ejectionCount()).isEqualTo(1);
        for (int i = 0; i < 8; i++) {
            assertThat(h.pick().instance().instanceId()).isEqualTo("B");
            assertThat(h.directory.select(SERVICE).orElseThrow().instanceId()).isEqualTo("B");
        }
    }

    @Test
    void concurrentEjectionNeverHidesAnotherHealthyInstance() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 200; i++) {
                Harness h = new Harness(1, instance("A", 1), instance("B", 1));
                InstanceSelection earlier = h.select("A");
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<?> failure = workers.submit(() -> {
                    barrier.await();
                    h.record(earlier, AttemptOutcome.FAILURE);
                    return null;
                });
                Future<Optional<InstanceSelection>> selection = workers.submit(() -> {
                    barrier.await();
                    return h.tryPick();
                });
                failure.get(2, TimeUnit.SECONDS);
                assertThat(selection.get(2, TimeUnit.SECONDS)).isPresent();
                assertThat(h.pick().instance().instanceId()).isEqualTo("B");
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void allEjectedInstancesAreUnavailableUntilExactlyTheProbeDeadline() {
        Harness h = new Harness(1, instance("A", 1));
        InstanceSelection failure = h.select("A");
        h.record(failure, AttemptOutcome.FAILURE);
        h.clock.set(NOW.plus(EJECTION).minusNanos(1));
        assertThat(h.tryPick()).isEmpty();
        assertThat(h.directory.select(SERVICE)).isEmpty();
        h.clock.set(NOW.plus(EJECTION));
        assertThat(h.directory.select(SERVICE)).isEmpty();
        InstanceSelection probe = h.pick();
        assertThat(probe.probe()).isTrue();
        assertThat(h.tryPick()).isEmpty();
        h.record(probe, AttemptOutcome.SUCCESS);
        assertThat(h.pick().probe()).isFalse();
    }

    @Test
    void earliestExpiredInstanceIsProbedBeforeHealthyHighWeightTrafficOrLaterExpirations() {
        Harness h = new Harness(1, instance("A", 1), instance("B", 1), instance("C", 1000));
        h.eject("B");
        h.clock.set(NOW.plusMillis(100));
        h.eject("A");
        h.clock.set(NOW.plus(EJECTION).plusMillis(100));
        InstanceSelection earliest = h.pick();
        assertThat(earliest.probe()).isTrue();
        assertThat(earliest.instance().instanceId()).isEqualTo("B");
        InstanceSelection next = h.pick();
        assertThat(next.probe()).isTrue();
        assertThat(next.instance().instanceId()).isEqualTo("A");
        InstanceSelection healthy = h.pick();
        assertThat(healthy.probe()).isFalse();
        assertThat(healthy.instance().instanceId()).isEqualTo("C");
    }

    @Test
    void equallyExpiredProbesUseStableInstanceOrder() {
        Harness h = new Harness(1, instance("B", 1), instance("A", 1));
        h.eject("B");
        h.eject("A");
        h.clock.set(NOW.plus(EJECTION));
        assertThat(h.pick().instance().instanceId()).isEqualTo("A");
        assertThat(h.pick().instance().instanceId()).isEqualTo("B");
    }

    @Test
    void suppressingFurtherProbesForALogicalRequestStillAllowsUntriedHealthyInstances() {
        Harness h = new Harness(1, instance("A", 1), instance("B", 1), instance("C", 1));
        h.eject("A");
        h.eject("B");
        h.clock.set(NOW.plus(EJECTION));
        InstanceSelection first = h.pick();
        assertThat(first.probe()).isTrue();
        assertThat(first.instance().instanceId()).isEqualTo("A");
        h.record(first, AttemptOutcome.FAILURE);
        InstanceSelection remaining = h.directory.selectForAttempt(SERVICE, Set.of("A"), h.clock.instant(), false)
                .orElseThrow();
        assertThat(remaining.probe()).isFalse();
        assertThat(remaining.instance().instanceId()).isEqualTo("C");
        assertThat(h.directory.selectForAttempt(SERVICE, Set.of("A", "C"), h.clock.instant(), false)).isEmpty();
        InstanceSelection independentRequest = h.pick();
        assertThat(independentRequest.probe()).isTrue();
        assertThat(independentRequest.instance().instanceId()).isEqualTo("B");
    }

    @Test
    void recoveryProbeDoesNotSelectAnAlreadyTriedInstance() {
        Harness h = new Harness(1, instance("A", 1), instance("B", 1));
        h.eject("A");
        h.clock.set(NOW.plus(EJECTION));
        InstanceSelection selection = h.directory.selectForAttempt(SERVICE, Set.of("A"), h.clock.instant())
                .orElseThrow();
        assertThat(selection.instance().instanceId()).isEqualTo("B");
        assertThat(selection.probe()).isFalse();
        assertThat(h.pick().instance().instanceId()).isEqualTo("A");
    }

    @Test
    void concurrentRequestsClaimOnlyOneRecoveryProbeAndOthersUseHealthyInstances() throws Exception {
        Harness h = new Harness(1, instance("A", 1), instance("B", 1));
        h.eject("A");
        h.clock.set(NOW.plus(EJECTION));
        int requests = 16;
        ExecutorService workers = Executors.newFixedThreadPool(requests);
        CyclicBarrier start = new CyclicBarrier(requests);
        try {
            List<Future<InstanceSelection>> futures = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                futures.add(workers.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return h.pick();
                }));
            }
            List<InstanceSelection> selections = new ArrayList<>();
            for (Future<InstanceSelection> future : futures) {
                selections.add(future.get(5, TimeUnit.SECONDS));
            }
            assertThat(selections.stream().filter(InstanceSelection::probe)).hasSize(1);
            assertThat(selections.stream().filter(selection -> selection.instance().instanceId().equals("A")))
                    .hasSize(1);
            assertThat(selections.stream().filter(selection -> !selection.probe()))
                    .hasSize(requests - 1).allSatisfy(selection ->
                            assertThat(selection.instance().instanceId()).isEqualTo("B"));
        } finally {
            workers.shutdownNow();
            assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void lateNormalResultsCannotSettleOrRecoverAProbeOrChangeItsSuccessorGeneration() {
        Harness h = new Harness(1, instance("A", 1));
        InstanceSelection oldSuccess = h.pick();
        InstanceSelection oldFailure = h.pick();
        InstanceSelection afterRecovery = h.pick();
        h.eject("A");
        h.clock.set(NOW.plus(EJECTION));
        InstanceSelection probe = h.pick();
        Instant deadline = probe.health().ejectedUntil();
        h.record(oldSuccess, AttemptOutcome.SUCCESS);
        h.record(oldFailure, AttemptOutcome.FAILURE);
        assertThat(probe.health().probeInFlight()).isTrue();
        assertThat(probe.health().ejectedUntil()).isEqualTo(deadline);
        assertThat(probe.health().consecutiveFailures()).isEqualTo(1);
        assertThat(h.tryPick()).isEmpty();
        h.record(probe, AttemptOutcome.SUCCESS);
        h.record(afterRecovery, AttemptOutcome.FAILURE);
        assertThat(probe.health().ejectedUntil()).isNull();
        assertThat(probe.health().consecutiveFailures()).isZero();
        assertThat(h.pick().probe()).isFalse();
    }

    @Test
    void cancellationAndUnrecordedResultsReleaseOnlyTheirOwnProbeAndDoNotIncreaseBackoff() {
        for (AttemptOutcome outcome : new AttemptOutcome[] {AttemptOutcome.CANCELLED, AttemptOutcome.NOT_RECORDED}) {
            Harness h = new Harness(1, instance("A", 1));
            h.eject("A");
            h.clock.set(NOW.plus(EJECTION));
            InstanceSelection cancelled = h.pick();
            Instant deadline = cancelled.health().ejectedUntil();
            h.record(cancelled, outcome);
            assertThat(cancelled.health().probeInFlight()).isFalse();
            assertThat(cancelled.health().ejectionCount()).isEqualTo(1);
            assertThat(cancelled.health().ejectedUntil()).isEqualTo(deadline);
            InstanceSelection successor = h.pick();
            h.directory.releaseAttempt(cancelled);
            h.record(cancelled, AttemptOutcome.CANCELLED);
            h.record(cancelled, AttemptOutcome.FAILURE);
            assertThat(successor.health().probeInFlight()).isTrue();
            assertThat(h.tryPick()).isEmpty();
            h.record(successor, AttemptOutcome.SUCCESS);
            assertThat(successor.health().ejectedUntil()).isNull();
            assertThat(successor.health().ejectionCount()).isZero();
        }
    }

    @Test
    void failedProbesDoubleEjectionUntilTheCapAndRecoveryResetsFailuresAndBackoff() {
        Harness h = new Harness(new InstanceHealthSettings(1, Duration.ofMillis(100), Duration.ofMillis(350)),
                instance("A", 1));
        InstanceSelection initial = h.pick();
        h.record(initial, AttemptOutcome.FAILURE);
        assertThat(initial.health().ejectedUntil()).isEqualTo(NOW.plusMillis(100));
        for (long delay : new long[] {200, 350, 350}) {
            h.clock.set(initial.health().ejectedUntil());
            InstanceSelection probe = h.pick();
            h.record(probe, AttemptOutcome.FAILURE);
            assertThat(probe.health().ejectedUntil()).isEqualTo(h.clock.instant().plusMillis(delay));
            assertThat(h.tryPick()).isEmpty();
        }
        h.clock.set(initial.health().ejectedUntil());
        h.record(h.pick(), AttemptOutcome.SUCCESS);
        assertThat(initial.health().consecutiveFailures()).isZero();
        assertThat(initial.health().ejectionCount()).isZero();
        assertThat(initial.health().ejectedUntil()).isNull();
        h.record(h.pick(), AttemptOutcome.FAILURE);
        assertThat(initial.health().ejectionCount()).isEqualTo(1);
        assertThat(initial.health().ejectedUntil()).isEqualTo(h.clock.instant().plusMillis(100));
    }

    @Test
    void ordinaryDiscoveryRefreshAndWeightChangesPreserveEndpointHealthAndProbeOwnership() {
        Harness h = new Harness(1, instance("A", 1), instance("B", 1));
        InstanceSelection failed = h.select("A");
        h.record(failed, AttemptOutcome.FAILURE);
        h.directory.replace(SERVICE, List.of(instance("A", 100), instance("B", 1)));
        assertThat(h.pick().instance().instanceId()).isEqualTo("B");
        h.clock.set(NOW.plus(EJECTION));
        InstanceSelection probe = h.pick();
        assertThat(probe.health()).isSameAs(failed.health());
        h.directory.replace(SERVICE, List.of(instance("A", 50), instance("B", 1)));
        assertThat(h.pick().instance().instanceId()).isEqualTo("B");
        h.record(probe, AttemptOutcome.SUCCESS);
        InstanceSelection recovered = h.select("A");
        assertThat(recovered.health()).isSameAs(failed.health());
        assertThat(recovered.probe()).isFalse();
        assertThat(recovered.instance().weight()).isEqualTo(50);
    }

    @Test
    void deletingAndReaddingTheSameEndpointRetiresProbeAndDoesNotInheritHealth() {
        Harness h = new Harness(1, instance("A", 1), instance("B", 1));
        h.eject("A");
        h.clock.set(NOW.plus(EJECTION));
        InstanceSelection removedProbe = h.pick();
        h.directory.replace(SERVICE, List.of(instance("B", 1)));
        assertThat(removedProbe.health().isRetired()).isTrue();
        assertThat(removedProbe.health().probeInFlight()).isFalse();
        h.directory.replace(SERVICE, List.of(instance("A", 1), instance("B", 1)));
        InstanceSelection replacement = h.select("A");
        assertThat(replacement.health()).isNotSameAs(removedProbe.health());
        assertThat(replacement.probe()).isFalse();
        h.record(removedProbe, AttemptOutcome.FAILURE);
        h.directory.releaseAttempt(removedProbe);
        assertThat(replacement.health().consecutiveFailures()).isZero();
        assertThat(replacement.health().ejectedUntil()).isNull();
    }

    @Test
    void removingAServiceAndEmptyDirectoryRefreshRetireAllOldState() {
        for (boolean removeService : new boolean[] {true, false}) {
            Harness h = new Harness(1, instance("A", 1));
            InstanceSelection late = h.pick();
            h.eject("A");
            if (removeService) {
                h.directory.remove(SERVICE);
            } else {
                h.directory.replace(SERVICE, List.of());
            }
            assertThat(late.health().isRetired()).isTrue();
            assertThat(h.tryPick()).isEmpty();
            h.directory.replace(SERVICE, List.of(instance("A", 1)));
            InstanceSelection replacement = h.pick();
            h.record(late, AttemptOutcome.FAILURE);
            assertThat(replacement.health()).isNotSameAs(late.health());
            assertThat(replacement.health().consecutiveFailures()).isZero();
            assertThat(replacement.probe()).isFalse();
        }
    }

    @Test
    void reusedInstanceIdWithDifferentSchemeHostOrPortGetsIndependentHealth() {
        List<UpstreamInstance> replacements = List.of(
                new UpstreamInstance(SERVICE, "A", "127.0.0.1", 8082, 1, true, true, "https"),
                new UpstreamInstance(SERVICE, "A", "127.0.0.2", 8082, 1, true, true, "http"),
                new UpstreamInstance(SERVICE, "A", "127.0.0.1", 8083, 1, true, true, "http"));
        for (UpstreamInstance changed : replacements) {
            Harness h = new Harness(1, instance("A", 1));
            InstanceSelection old = h.pick();
            h.eject("A");
            h.directory.replace(SERVICE, List.of(changed));
            InstanceSelection current = h.pick();
            assertThat(current.instance()).isEqualTo(changed);
            assertThat(old.health().isRetired()).isTrue();
            assertThat(current.health()).isNotSameAs(old.health());
            h.record(old, AttemptOutcome.FAILURE);
            assertThat(current.health().ejectedUntil()).isNull();
            assertThat(current.health().consecutiveFailures()).isZero();
        }
    }

    @Test
    void endpointIdentityIncludesServiceName() {
        Harness h = new Harness(1, instance("A", 1));
        h.directory.replace("other", List.of(new UpstreamInstance("other", "A", "127.0.0.1", 8082,
                1, true, true, "http")));
        h.eject("A");
        InstanceSelection other = h.directory.selectForAttempt("other", Set.of(), h.clock.instant()).orElseThrow();
        assertThat(other.probe()).isFalse();
        assertThat(other.health().consecutiveFailures()).isZero();
        assertThat(other.health().ejectedUntil()).isNull();
    }

    @Test
    void recoveryProbeDoesNotAdvanceNormalSmoothWeightedRoundRobinState() {
        UpstreamInstance[] instances = {instance("A", 5), instance("B", 1), instance("C", 1)};
        Harness actual = new Harness(1, instances);
        Harness control = new Harness(1, instances);
        for (int i = 0; i < 2; i++) {
            assertThat(actual.pick().instance()).isEqualTo(control.pick().instance());
        }
        actual.eject("C");
        control.directory.releaseAttempt(control.select("C"));
        actual.clock.set(NOW.plus(EJECTION));
        control.clock.set(NOW.plus(EJECTION));
        InstanceSelection probe = actual.pick();
        assertThat(probe.probe()).isTrue();
        assertThat(probe.instance().instanceId()).isEqualTo("C");
        actual.record(probe, AttemptOutcome.SUCCESS);
        List<String> actualSequence = new ArrayList<>();
        List<String> controlSequence = new ArrayList<>();
        for (int i = 0; i < 14; i++) {
            actualSequence.add(actual.pick().instance().instanceId());
            controlSequence.add(control.pick().instance().instanceId());
        }
        assertThat(actualSequence).containsExactlyElementsOf(controlSequence);
        assertThat(actualSequence.stream().filter("A"::equals)).hasSize(10);
        assertThat(actualSequence.stream().filter("B"::equals)).hasSize(2);
        assertThat(actualSequence.stream().filter("C"::equals)).hasSize(2);
    }

    @Test
    void versionChangeRetiresOldHealthEvenWhenTheInstanceIdIsReused() {
        Harness h = new Harness(1, versioned("A", 1, "v1"));
        InstanceSelection old = h.pick();
        h.eject("A");
        assertThat(old.health().ejectedUntil()).isNotNull();

        UpstreamInstance v2 = versioned("A", 1, "v2");
        h.directory.replace(SERVICE, List.of(v2));
        InstanceSelection current = h.pick();

        assertThat(current.instance()).isEqualTo(v2);
        assertThat(old.health().isRetired()).isTrue();
        assertThat(current.health()).isNotSameAs(old.health());
        assertThat(current.health().ejectedUntil()).isNull();
        assertThat(current.health().consecutiveFailures()).isZero();
        h.record(old, AttemptOutcome.FAILURE);
        assertThat(current.health().ejectedUntil()).isNull();
    }

    @Test
    void versionChangesResetOnlyTheChangedInstancesRetainedScore() {
        List<UpstreamInstance> v1 = List.of(versioned("A", 5, "v1"), versioned("B", 1, "v1"));
        List<UpstreamInstance> v2 = List.of(versioned("A", 5, "v2"), versioned("B", 1, "v1"));
        Harness actual = new Harness(1, v1.toArray(UpstreamInstance[]::new));
        assertThat(actual.pick().instance().instanceId()).isEqualTo("A");
        actual.directory.replace(SERVICE, v2);

        SmoothWeightedRoundRobin control = new SmoothWeightedRoundRobin();
        control.update(v1);
        assertThat(control.select().orElseThrow().instanceId()).isEqualTo("A");
        control.reset("A");
        control.update(v2);

        for (int i = 0; i < 12; i++) {
            assertThat(actual.pick().instance().instanceId())
                    .isEqualTo(control.select().orElseThrow().instanceId());
        }
    }

    @Test
    void oneInstanceIdCannotEnterThePoolTwiceWithDifferentVersions() {
        Harness h = new Harness(1, versioned("A", 1, "v2"), versioned("A", 1, "v1"));

        assertThat(h.directory.instances(SERVICE)).hasSize(1);
        assertThat(h.directory.instances(SERVICE).get(0).serviceVersion()).isEqualTo("v1");
    }

    private static UpstreamInstance instance(String id, double weight) {
        return new UpstreamInstance(SERVICE, id, "127.0.0.1", 8082, weight, true, true, "http");
    }

    private static UpstreamInstance versioned(String id, double weight, String version) {
        return new UpstreamInstance(SERVICE, id, "127.0.0.1", 8082, weight, true, true, "http",
                ServiceVersionStatus.VALID, version);
    }

    private static final class Harness {
        private final MutableClock clock = new MutableClock();
        private final ServiceDirectory directory;

        private Harness(int threshold, UpstreamInstance... instances) {
            this(new InstanceHealthSettings(threshold, EJECTION, Duration.ofSeconds(4)), instances);
        }

        private Harness(InstanceHealthSettings settings, UpstreamInstance... instances) {
            directory = new ServiceDirectory(settings, clock);
            directory.replace(SERVICE, List.of(instances));
        }

        private Optional<InstanceSelection> tryPick() {
            return directory.selectForAttempt(SERVICE, Set.of(), clock.instant());
        }

        private InstanceSelection pick() {
            return tryPick().orElseThrow();
        }

        private InstanceSelection select(String id) {
            Set<String> excluded = directory.instances(SERVICE).stream().map(UpstreamInstance::instanceId)
                    .filter(candidate -> !candidate.equals(id)).collect(Collectors.toSet());
            return directory.selectForAttempt(SERVICE, excluded, clock.instant()).orElseThrow();
        }

        private void eject(String id) {
            record(select(id), AttemptOutcome.FAILURE);
        }

        private void record(InstanceSelection selection, AttemptOutcome outcome) {
            directory.recordAttempt(selection, outcome);
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(NOW);

        private void set(Instant instant) {
            now.set(instant);
        }

        @Override
        public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override
        public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }

        @Override
        public Instant instant() { return now.get(); }
    }
}
