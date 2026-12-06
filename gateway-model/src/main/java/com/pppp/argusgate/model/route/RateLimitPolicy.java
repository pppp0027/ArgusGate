package com.pppp.argusgate.model.route;

import java.time.Duration;

/** A token bucket policy: burst capacity, continuous refill and the bucket dimension. */
public record RateLimitPolicy(int capacity, int refillTokens, Duration refillPeriod,
                              RateLimitDimension dimension) {

    private static final int MAX_COUNT = 1_000_000;
    private static final Duration MIN_PERIOD = Duration.ofMillis(100);
    private static final Duration MAX_PERIOD = Duration.ofDays(1);

    public RateLimitPolicy {
        if (capacity < 1 || capacity > MAX_COUNT) {
            throw new IllegalArgumentException("capacity must be between 1 and 1000000");
        }
        if (refillTokens < 1 || refillTokens > MAX_COUNT) {
            throw new IllegalArgumentException("refill-tokens must be between 1 and 1000000");
        }
        if (refillPeriod == null) {
            throw new IllegalArgumentException("refill-period must be set");
        }
        if (refillPeriod.compareTo(MIN_PERIOD) < 0 || refillPeriod.compareTo(MAX_PERIOD) > 0) {
            throw new IllegalArgumentException("refill-period must be between 100ms and 1d");
        }
        if (dimension == null) {
            throw new IllegalArgumentException("dimension must be ROUTE, API_KEY, OWNER or CLIENT_IP");
        }
    }

    public long refillPeriodMillis() {
        return refillPeriod.toMillis();
    }
}
