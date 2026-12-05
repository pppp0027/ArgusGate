package com.pppp.argusgate.core.registry;

import java.time.Duration;
import java.util.Objects;

public record DiscoveryRetryPolicy(Duration initialDelay, Duration maxDelay, double jitter) {

    public DiscoveryRetryPolicy {
        Objects.requireNonNull(initialDelay, "initial delay is required");
        Objects.requireNonNull(maxDelay, "maximum delay is required");
        if (initialDelay.isNegative() || initialDelay.isZero() || maxDelay.compareTo(initialDelay) < 0
                || !Double.isFinite(jitter) || jitter < 0 || jitter > 1) {
            throw new IllegalArgumentException("discovery retry requires 0 < initialDelay <= maxDelay and 0 <= jitter <= 1");
        }
        try {
            maxDelay.toNanos();
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("discovery retry maximum delay is too large");
        }
    }

    public static DiscoveryRetryPolicy defaults() {
        return new DiscoveryRetryPolicy(Duration.ofSeconds(1), Duration.ofSeconds(30), 0.2);
    }

    /** failureCount starts at one. The random sample is in [0, 1]. */
    public Duration delay(int failureCount, double random) {
        if (failureCount < 1 || !Double.isFinite(random) || random < 0 || random > 1) {
            throw new IllegalArgumentException("invalid discovery retry sample");
        }
        long maximum = maxDelay.toNanos();
        long base = initialDelay.toNanos();
        for (int i = 1; i < failureCount && base < maximum; i++) {
            base = base > maximum / 2 ? maximum : Math.min(maximum, base * 2);
        }
        double adjusted = base * (1 + jitter * (2 * random - 1));
        return Duration.ofNanos(Math.max(1, Math.min(maximum, (long) adjusted)));
    }
}
