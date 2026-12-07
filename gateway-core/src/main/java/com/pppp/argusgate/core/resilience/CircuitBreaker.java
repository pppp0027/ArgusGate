package com.pppp.argusgate.core.resilience;

import java.time.Duration;
import java.time.Instant;

import com.pppp.argusgate.model.route.CircuitBreakerPolicy;

/**
 * Per-route count-based circuit breaker. All state changes happen in short synchronized sections;
 * I/O and scheduling never run while the lock is held. Every transition increments the generation,
 * so a late result from an earlier state cannot alter the new state.
 */
public final class CircuitBreaker {

    /** Atomic state/generation pair used for observer registration and gauge application. */
    public record Snapshot(CircuitState state, long generation) {

        public Snapshot {
            if (state == null) {
                throw new IllegalArgumentException("circuit snapshot state must not be null");
            }
            if (generation < 0) {
                throw new IllegalArgumentException("circuit snapshot generation must not be negative");
            }
        }
    }

    private final SlidingWindow window;
    private CircuitBreakerPolicy policy;
    private CircuitState state = CircuitState.CLOSED;
    private long generation;
    private Instant openedAt;
    private Instant openUntil;
    private int halfOpenPermits;
    private int halfOpenSuccesses;
    private boolean retired;

    public CircuitBreaker(CircuitBreakerPolicy policy) {
        if (policy == null) {
            throw new IllegalArgumentException("circuit breaker policy must not be null");
        }
        this.policy = policy;
        this.window = new SlidingWindow(policy.slidingWindowSize());
    }

    public synchronized CircuitDecision admit(Instant now) {
        if (now == null) {
            throw new IllegalArgumentException("circuit admission time must not be null");
        }
        if (retired) {
            return new CircuitDecision.Untracked();
        }
        CircuitTransition transition = null;
        if (state == CircuitState.OPEN) {
            if (now.isBefore(openUntil)) {
                return new CircuitDecision.Rejected(CircuitState.OPEN, remaining(now), null);
            }
            transition = transition(CircuitState.HALF_OPEN, "wait_elapsed", now);
        }
        if (state == CircuitState.HALF_OPEN) {
            if (halfOpenPermits < policy.permittedCallsInHalfOpen()) {
                halfOpenPermits++;
                return new CircuitDecision.Allowed(this, CircuitState.HALF_OPEN, generation, true, transition);
            }
            return new CircuitDecision.Rejected(CircuitState.HALF_OPEN, Duration.ofSeconds(1), transition);
        }
        if (window.shouldOpen(policy.minimumCalls(), policy.failureRateThreshold())) {
            transition = transition(CircuitState.OPEN, "failure_rate_threshold", now);
            return new CircuitDecision.Rejected(CircuitState.OPEN, remaining(now), transition);
        }
        return new CircuitDecision.Allowed(this, CircuitState.CLOSED, generation, false, null);
    }

    public synchronized CircuitTransition record(CircuitDecision.Allowed admission,
                                                 CircuitResult result, Instant now) {
        if (now == null) {
            throw new IllegalArgumentException("circuit result time must not be null");
        }
        if (result == null) {
            throw new IllegalArgumentException("circuit result must not be null");
        }
        if (retired || admission == null || admission.breaker() != this || !admission.settle()) {
            return null;
        }
        if (result == CircuitResult.NOT_RECORDED) {
            releaseInternal(admission);
            return null;
        }
        if (admission.generation() != generation) {
            return null;
        }
        if (state == CircuitState.CLOSED && admission.state() == CircuitState.CLOSED && !admission.probe()) {
            window.record(result == CircuitResult.SUCCESS);
            if (window.shouldOpen(policy.minimumCalls(), policy.failureRateThreshold())) {
                return transition(CircuitState.OPEN, "failure_rate_threshold", now);
            }
            return null;
        }
        if (state == CircuitState.HALF_OPEN && admission.state() == CircuitState.HALF_OPEN && admission.probe()) {
            if (result == CircuitResult.FAILURE) {
                return transition(CircuitState.OPEN, "probe_failed", now);
            }
            halfOpenSuccesses++;
            if (halfOpenSuccesses >= policy.permittedCallsInHalfOpen()) {
                return transition(CircuitState.CLOSED, "probe_succeeded", now);
            }
            return null;
        }
        return null;
    }

    public synchronized void release(CircuitDecision.Allowed admission) {
        if (retired || admission == null || admission.breaker() != this || !admission.settle()) {
            return;
        }
        releaseInternal(admission);
    }

    public synchronized CircuitTransition updatePolicy(CircuitBreakerPolicy next, Instant now) {
        if (next == null || now == null) {
            throw new IllegalArgumentException("circuit breaker policy and update time must not be null");
        }
        if (retired) {
            return null;
        }
        policy = next;
        window.resize(next.slidingWindowSize());
        if (state == CircuitState.OPEN) {
            openUntil = openedAt.plus(next.waitDurationInOpenState());
        }
        if (state == CircuitState.HALF_OPEN && halfOpenSuccesses >= next.permittedCallsInHalfOpen()) {
            return transition(CircuitState.CLOSED, "policy_update", now);
        }
        return null;
    }

    public synchronized CircuitState state() {
        return state;
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(state, generation);
    }

    public synchronized long generation() {
        return generation;
    }

    public synchronized int windowSize() {
        return window.size();
    }

    public synchronized boolean isRetired() {
        return retired;
    }

    public synchronized void retire() {
        retired = true;
        window.clear();
        halfOpenPermits = 0;
        halfOpenSuccesses = 0;
    }

    private void releaseInternal(CircuitDecision.Allowed admission) {
        if (admission.probe() && state == CircuitState.HALF_OPEN
                && admission.generation() == generation && halfOpenPermits > 0) {
            halfOpenPermits--;
        }
    }

    private Duration remaining(Instant now) {
        Duration remaining = Duration.between(now, openUntil);
        long seconds = remaining.getSeconds() + (remaining.getNano() == 0 ? 0 : 1);
        return Duration.ofSeconds(Math.max(1, seconds));
    }

    private CircuitTransition transition(CircuitState next, String reason, Instant now) {
        CircuitState from = state;
        if (from == next) {
            return null;
        }
        state = next;
        generation++;
        if (next == CircuitState.OPEN) {
            openedAt = now;
            openUntil = openedAt.plus(policy.waitDurationInOpenState());
            halfOpenPermits = 0;
            halfOpenSuccesses = 0;
            return new CircuitTransition(from, next, reason, openUntil, generation);
        }
        openedAt = null;
        openUntil = null;
        halfOpenPermits = 0;
        halfOpenSuccesses = 0;
        if (next == CircuitState.CLOSED) {
            window.clear();
        }
        return new CircuitTransition(from, next, reason, null, generation);
    }
}
