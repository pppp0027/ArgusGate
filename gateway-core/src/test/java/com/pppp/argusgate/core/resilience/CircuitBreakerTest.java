package com.pppp.argusgate.core.resilience;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(10)
class CircuitBreakerTest {

    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    private static final Duration WAIT = Duration.ofSeconds(2);

    @Test
    void opensOnlyAtMinimumCallsAndInclusiveFailureThreshold() {
        CircuitBreaker breaker = new CircuitBreaker(policy(5, 4, 50, 2));
        record(breaker, CircuitResult.SUCCESS, NOW);
        record(breaker, CircuitResult.FAILURE, NOW);
        record(breaker, CircuitResult.SUCCESS, NOW);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        record(breaker, CircuitResult.FAILURE, NOW);
        assertThat(breaker.state()).isEqualTo(CircuitState.OPEN);
        assertThat(breaker.windowSize()).isEqualTo(4);
    }

    @Test
    void retryAfterRoundsUpWithoutTruncatingSubMillisecondRemaindersAndRejectionsDoNotExtendWait() {
        CircuitBreaker breaker = opened(2);
        CircuitDecision.Rejected first = (CircuitDecision.Rejected) breaker.admit(NOW.plusSeconds(1).minusNanos(1));
        assertThat(first.retryAfter()).isEqualTo(Duration.ofSeconds(2));
        assertThat(first.transition()).isNull();
        assertThat(((CircuitDecision.Rejected) breaker.admit(NOW.plusSeconds(1))).retryAfter())
                .isEqualTo(Duration.ofSeconds(1));
        assertThat(breaker.admit(NOW.plus(WAIT))).isInstanceOf(CircuitDecision.Allowed.class);
        assertThat(breaker.state()).isEqualTo(CircuitState.HALF_OPEN);
    }

    @Test
    void successfulProbesConsumeTheirSlotsUntilEnoughDistinctProbesCloseAndClearWindow() {
        CircuitBreaker breaker = opened(2);
        Instant probeTime = NOW.plus(WAIT);
        CircuitDecision.Allowed first = allowed(breaker, probeTime);
        assertThat(first.transition().to()).isEqualTo(CircuitState.HALF_OPEN);
        breaker.record(first, CircuitResult.SUCCESS, probeTime);
        breaker.record(first, CircuitResult.SUCCESS, probeTime);
        breaker.release(first);
        assertThat(breaker.state()).isEqualTo(CircuitState.HALF_OPEN);
        CircuitDecision.Allowed second = allowed(breaker, probeTime);
        CircuitDecision.Rejected rejected = (CircuitDecision.Rejected) breaker.admit(probeTime);
        assertThat(rejected.state()).isEqualTo(CircuitState.HALF_OPEN);
        assertThat(rejected.retryAfter()).isEqualTo(Duration.ofSeconds(1));
        breaker.record(second, CircuitResult.SUCCESS, probeTime);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.windowSize()).isZero();
    }

    @Test
    void cancellationIsOneShotAndCannotReleaseAnotherProbesSlotOrRecordALateResult() {
        CircuitBreaker breaker = opened(2);
        Instant time = NOW.plus(WAIT);
        CircuitDecision.Allowed cancelled = allowed(breaker, time);
        CircuitDecision.Allowed active = allowed(breaker, time);
        breaker.release(cancelled);
        breaker.release(cancelled);
        CircuitDecision.Allowed replacement = allowed(breaker, time);
        assertThat(breaker.admit(time)).isInstanceOf(CircuitDecision.Rejected.class);
        breaker.record(cancelled, CircuitResult.FAILURE, time);
        assertThat(breaker.state()).isEqualTo(CircuitState.HALF_OPEN);
        breaker.record(active, CircuitResult.SUCCESS, time);
        breaker.record(replacement, CircuitResult.SUCCESS, time);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
    }

    @Test
    void unrecordedProbeReleasesPermitWithoutSuccessOrFailure() {
        CircuitBreaker breaker = opened(1);
        Instant time = NOW.plus(WAIT);
        CircuitDecision.Allowed ignored = allowed(breaker, time);
        breaker.record(ignored, CircuitResult.NOT_RECORDED, time);
        breaker.record(ignored, CircuitResult.SUCCESS, time);
        assertThat(breaker.state()).isEqualTo(CircuitState.HALF_OPEN);
        CircuitDecision.Allowed replacement = allowed(breaker, time);
        breaker.record(replacement, CircuitResult.SUCCESS, time);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
    }

    @Test
    void staleClosedAndHalfOpenResultsCannotChangeLaterGenerations() {
        CircuitBreaker breaker = new CircuitBreaker(policy(5, 1, 100, 2));
        CircuitDecision.Allowed oldClosed = allowed(breaker, NOW);
        record(breaker, CircuitResult.FAILURE, NOW);
        Instant firstRound = NOW.plus(WAIT);
        CircuitDecision.Allowed failed = allowed(breaker, firstRound);
        CircuitDecision.Allowed stale = allowed(breaker, firstRound);
        breaker.record(failed, CircuitResult.FAILURE, firstRound);
        assertThat(breaker.admit(firstRound.plusSeconds(1))).isInstanceOf(CircuitDecision.Rejected.class);
        Instant secondRound = firstRound.plus(WAIT);
        CircuitDecision.Allowed current = allowed(breaker, secondRound);
        breaker.release(stale);
        breaker.record(stale, CircuitResult.SUCCESS, secondRound);
        breaker.record(oldClosed, CircuitResult.FAILURE, secondRound);
        CircuitDecision.Allowed other = allowed(breaker, secondRound);
        assertThat(breaker.admit(secondRound)).isInstanceOf(CircuitDecision.Rejected.class);
        breaker.record(current, CircuitResult.SUCCESS, secondRound);
        breaker.record(other, CircuitResult.SUCCESS, secondRound);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.windowSize()).isZero();
    }

    @Test
    void eachClosedAdmissionCountsOnceIncludingCancelledAdmissions() {
        CircuitBreaker breaker = new CircuitBreaker(policy(5, 5, 100, 1));
        CircuitDecision.Allowed once = allowed(breaker, NOW);
        breaker.record(once, CircuitResult.FAILURE, NOW);
        breaker.record(once, CircuitResult.FAILURE, NOW);
        CircuitDecision.Allowed cancelled = allowed(breaker, NOW);
        breaker.release(cancelled);
        breaker.record(cancelled, CircuitResult.FAILURE, NOW);
        assertThat(breaker.windowSize()).isEqualTo(1);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
    }

    @Test
    void hotPolicyUsesRecentWindowAndCurrentThresholdForPreviouslyAdmittedResults() {
        CircuitBreaker breaker = new CircuitBreaker(policy(10, 10, 100, 2));
        for (int i = 0; i < 5; i++) {
            record(breaker, CircuitResult.SUCCESS, NOW);
        }
        for (int i = 0; i < 4; i++) {
            record(breaker, CircuitResult.FAILURE, NOW);
        }
        CircuitDecision.Allowed oldAdmission = allowed(breaker, NOW);
        breaker.updatePolicy(policy(5, 5, 80, 2), NOW);
        assertThat(breaker.windowSize()).isEqualTo(5);
        breaker.record(oldAdmission, CircuitResult.SUCCESS, NOW);
        assertThat(breaker.state()).isEqualTo(CircuitState.OPEN);
    }

    @Test
    void hotThresholdAppliesAtAdmissionAndWindowGrowthPreservesSamples() {
        CircuitBreaker breaker = new CircuitBreaker(policy(5, 5, 100, 2));
        record(breaker, CircuitResult.FAILURE, NOW);
        record(breaker, CircuitResult.SUCCESS, NOW);
        breaker.updatePolicy(policy(10, 2, 50, 2), NOW);
        assertThat(breaker.windowSize()).isEqualTo(2);
        assertThat(breaker.admit(NOW)).isInstanceOf(CircuitDecision.Rejected.class);
    }

    @Test
    void hotOpenWaitUsesOriginalOpeningTimeAndCurrentPolicy() {
        CircuitBreaker breaker = opened(2);
        breaker.updatePolicy(new CircuitBreakerPolicy(5, 1, 100, Duration.ofSeconds(4), 2), NOW.plusSeconds(1));
        assertThat(breaker.admit(NOW.plus(WAIT))).isInstanceOf(CircuitDecision.Rejected.class);
        breaker.updatePolicy(new CircuitBreakerPolicy(5, 1, 100, Duration.ofSeconds(1), 2), NOW.plusSeconds(2));
        assertThat(breaker.admit(NOW.plusSeconds(2))).isInstanceOf(CircuitDecision.Allowed.class);
    }

    @Test
    void hotHalfOpenLimitPreservesSuccessesAndDoesNotOverAdmitOutstandingProbes() {
        CircuitBreaker breaker = opened(3);
        Instant time = NOW.plus(WAIT);
        CircuitDecision.Allowed first = allowed(breaker, time);
        CircuitDecision.Allowed second = allowed(breaker, time);
        breaker.record(first, CircuitResult.SUCCESS, time);
        breaker.updatePolicy(policy(5, 1, 100, 2), time);
        assertThat(breaker.admit(time)).isInstanceOf(CircuitDecision.Rejected.class);
        breaker.record(second, CircuitResult.SUCCESS, time);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
    }

    @Test
    void shrinkingHalfOpenLimitToCompletedSuccessesClosesAndIgnoresOutstandingFailures() {
        CircuitBreaker breaker = opened(3);
        Instant time = NOW.plus(WAIT);
        CircuitDecision.Allowed success = allowed(breaker, time);
        CircuitDecision.Allowed late = allowed(breaker, time);
        breaker.record(success, CircuitResult.SUCCESS, time);
        breaker.updatePolicy(policy(5, 1, 100, 1), time);
        breaker.record(late, CircuitResult.FAILURE, time);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.windowSize()).isZero();
    }

    @Test
    void concurrentHalfOpenAdmissionIsBoundedAndConcurrentSuccessClosesExactlyOnce() throws Exception {
        CircuitBreaker breaker = opened(4);
        Instant time = NOW.plus(WAIT);
        List<CircuitDecision> decisions = concurrently(16, () -> breaker.admit(time));
        List<CircuitDecision.Allowed> admissions = decisions.stream()
                .filter(CircuitDecision.Allowed.class::isInstance).map(CircuitDecision.Allowed.class::cast).toList();
        assertThat(admissions).hasSize(4);
        List<CircuitTransition> transitions = concurrently(4,
                index -> breaker.record(admissions.get(index), CircuitResult.SUCCESS, time));
        assertThat(transitions.stream().filter(java.util.Objects::nonNull)).hasSize(1);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
    }

    @Test
    void concurrentClosedResultsAreNotLostAndDuplicateRacingResultsCountOnce() throws Exception {
        CircuitBreaker breaker = new CircuitBreaker(policy(1000, 1000, 100, 1));
        List<CircuitDecision.Allowed> admissions = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            admissions.add(allowed(breaker, NOW));
        }
        concurrently(10, index -> {
            for (int i = index * 10; i < index * 10 + 10; i++) {
                breaker.record(admissions.get(i), CircuitResult.FAILURE, NOW);
            }
            return true;
        });
        assertThat(breaker.windowSize()).isEqualTo(100);
        CircuitDecision.Allowed duplicate = allowed(breaker, NOW);
        concurrently(10, () -> breaker.record(duplicate, CircuitResult.FAILURE, NOW));
        assertThat(breaker.windowSize()).isEqualTo(101);
    }

    private static CircuitBreaker opened(int probes) {
        CircuitBreaker breaker = new CircuitBreaker(policy(5, 1, 100, probes));
        record(breaker, CircuitResult.FAILURE, NOW);
        return breaker;
    }

    private static CircuitBreakerPolicy policy(int window, int minimum, int threshold, int probes) {
        return new CircuitBreakerPolicy(window, minimum, threshold, WAIT, probes);
    }

    private static CircuitDecision.Allowed allowed(CircuitBreaker breaker, Instant time) {
        CircuitDecision decision = breaker.admit(time);
        assertThat(decision).isInstanceOf(CircuitDecision.Allowed.class);
        return (CircuitDecision.Allowed) decision;
    }

    private static void record(CircuitBreaker breaker, CircuitResult result, Instant time) {
        breaker.record(allowed(breaker, time), result, time);
    }

    private static <T> List<T> concurrently(int count, Callable<T> action) throws Exception {
        return concurrently(count, ignored -> action.call());
    }

    private static <T> List<T> concurrently(int count, IndexedAction<T> action) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(count);
        CyclicBarrier start = new CyclicBarrier(count);
        try {
            List<Future<T>> tasks = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int index = i;
                tasks.add(executor.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return action.run(index);
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> task : tasks) {
                results.add(task.get(5, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private interface IndexedAction<T> {
        T run(int index) throws Exception;
    }
}
