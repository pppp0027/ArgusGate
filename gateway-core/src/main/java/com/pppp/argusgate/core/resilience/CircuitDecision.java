package com.pppp.argusgate.core.resilience;

import java.time.Duration;

/** One admission decision, carrying the breaker identity and generation for a later result. */
public sealed interface CircuitDecision
        permits CircuitDecision.Allowed, CircuitDecision.Rejected, CircuitDecision.Untracked {

    CircuitState state();

    CircuitTransition transition();

    /** Identity-bearing, one-shot admission; settlement is guarded by the owning breaker's lock. */
    final class Allowed implements CircuitDecision {
        private final CircuitBreaker breaker;
        private final CircuitState state;
        private final long generation;
        private final boolean probe;
        private final CircuitTransition transition;
        private boolean settled;

        public Allowed(CircuitBreaker breaker, CircuitState state, long generation, boolean probe,
                       CircuitTransition transition) {
            if (breaker == null || state == null || (state != CircuitState.CLOSED
                    && state != CircuitState.HALF_OPEN) || probe != (state == CircuitState.HALF_OPEN)) {
                throw new IllegalArgumentException("allowed circuit decision is inconsistent");
            }
            this.breaker = breaker;
            this.state = state;
            this.generation = generation;
            this.probe = probe;
            this.transition = transition;
        }

        public CircuitBreaker breaker() { return breaker; }

        @Override
        public CircuitState state() { return state; }

        public long generation() { return generation; }

        public boolean probe() { return probe; }

        @Override
        public CircuitTransition transition() { return transition; }

        boolean settle() {
            if (settled) {
                return false;
            }
            settled = true;
            return true;
        }
    }

    record Rejected(CircuitState state, Duration retryAfter, CircuitTransition transition)
            implements CircuitDecision {
        public Rejected {
            if (state == null || (state != CircuitState.OPEN && state != CircuitState.HALF_OPEN)
                    || retryAfter == null || retryAfter.isNegative() || retryAfter.isZero()) {
                throw new IllegalArgumentException("rejected circuit decision is inconsistent");
            }
        }
    }

    record Untracked() implements CircuitDecision {
        @Override
        public CircuitState state() {
            return CircuitState.DISABLED;
        }

        @Override
        public CircuitTransition transition() {
            return null;
        }
    }
}
