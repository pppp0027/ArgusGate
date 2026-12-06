package com.pppp.argusgate.core.resilience;

import java.time.Duration;
import java.util.function.DoubleSupplier;

import com.pppp.argusgate.model.route.RetryPolicy;

/** Exponential capped base backoff plus equal jitter in {@code [base / 2, base]}. */
public final class BackoffCalculator {

    private final DoubleSupplier random;

    public BackoffCalculator(DoubleSupplier random) {
        if (random == null) {
            throw new IllegalArgumentException("random source must not be null");
        }
        this.random = random;
    }

    /**
     * Base delay after the given retry (1 for the first retry, 2 for the second, and so on).
     */
    public Duration base(int retryNumber, RetryPolicy policy) {
        if (retryNumber < 1 || policy == null) {
            throw new IllegalArgumentException("retry number and policy must be valid");
        }
        Duration base = policy.initialBackoff();
        if (base.isZero()) {
            return Duration.ZERO;
        }
        for (int i = 1; i < retryNumber && base.compareTo(policy.maxBackoff()) < 0; i++) {
            try {
                base = base.multipliedBy(2);
            } catch (ArithmeticException exception) {
                return policy.maxBackoff();
            }
        }
        return base.compareTo(policy.maxBackoff()) > 0 ? policy.maxBackoff() : base;
    }

    public Duration jitter(Duration base) {
        if (base == null || base.isNegative()) {
            throw new IllegalArgumentException("base backoff must not be negative");
        }
        if (base.isZero()) {
            return Duration.ZERO;
        }
        double value = random.getAsDouble();
        if (Double.isNaN(value) || value < 0) {
            value = 0;
        } else if (value >= 1) {
            value = Math.nextDown(1.0);
        }
        long nanos = base.toNanos();
        long half = nanos / 2;
        long extra = (long) (value * (nanos - half));
        return Duration.ofNanos(half + extra);
    }

    /**
     * Total logical-request budget: {@code timeout * max-attempts + sum(base backoffs)}.
     */
    public Duration totalBudget(Duration timeout, int maxAttempts, RetryPolicy retry) {
        if (timeout == null || maxAttempts < 1) {
            throw new IllegalArgumentException("timeout and max attempts must be valid");
        }
        try {
            Duration total = timeout.multipliedBy(maxAttempts);
            if (retry != null) {
                for (int i = 1; i < maxAttempts; i++) {
                    total = total.plus(base(i, retry));
                }
            }
            return total;
        } catch (ArithmeticException exception) {
            return Duration.ofNanos(Long.MAX_VALUE);
        }
    }
}
