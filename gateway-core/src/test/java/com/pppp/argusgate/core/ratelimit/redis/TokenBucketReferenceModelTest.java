package com.pppp.argusgate.core.ratelimit.redis;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deterministic reference model of the documented token-bucket semantics. Real Lua execution is
 * intentionally only evidenced by the local Redis manual drill; this test fixes the arithmetic
 * the script must implement and the values the Java adapter must accept.
 */
class TokenBucketReferenceModelTest {

    @Test
    void newBucketStartsFullAndEachAllowedRequestConsumesExactlyOne() {
        ReferenceBucket bucket = new ReferenceBucket();
        Decision first = bucket.execute(0, 5, 1, 10_000);
        Decision second = bucket.execute(0, 5, 1, 10_000);

        assertThat(first).isEqualTo(new Decision(true, 4, 0, 10));
        assertThat(second).isEqualTo(new Decision(true, 3, 0, 20));
        assertThat(bucket.tokens).isEqualTo(3.0);
    }

    @Test
    void deniedRequestDoesNotDeductAndRetryIsCeilOfTimeToTheNextWholeToken() {
        ReferenceBucket bucket = new ReferenceBucket();
        for (int request = 0; request < 5; request++) {
            bucket.execute(0, 5, 1, 8_192);
        }
        Decision denied = bucket.execute(1_024, 5, 1, 8_192);

        assertThat(denied).isEqualTo(new Decision(false, 0, 7_168, 41));
        assertThat(bucket.tokens).isEqualTo(0.125);
        Decision stillDenied = bucket.execute(1_024, 5, 1, 8_192);
        assertThat(stillDenied.allowed()).isFalse();
        assertThat(stillDenied.retryAfterMillis()).isEqualTo(7_168);
    }

    @Test
    void refillIsContinuousAndClampedToCapacity() {
        ReferenceBucket bucket = new ReferenceBucket();
        for (int request = 0; request < 4; request++) {
            bucket.execute(0, 4, 1, 1_000);
        }
        assertThat(bucket.execute(500, 4, 1, 1_000))
                .isEqualTo(new Decision(false, 0, 500, 4));
        assertThat(bucket.execute(1_000, 4, 1, 1_000))
                .isEqualTo(new Decision(true, 0, 0, 5));
        assertThat(bucket.execute(5_000, 4, 1, 1_000))
                .isEqualTo(new Decision(true, 3, 0, 6));
        assertThat(bucket.tokens).isEqualTo(3.0);
    }

    @Test
    void policyChangeStartsANewIntervalAndNeverRefillsPriorElapsedTime() {
        ReferenceBucket bucket = new ReferenceBucket();
        for (int request = 0; request < 5; request++) {
            bucket.execute(0, 5, 1, 1_000);
        }

        Decision afterChange = bucket.execute(10_000, 5, 1, 10_000);

        assertThat(afterChange.allowed()).isFalse();
        assertThat(afterChange.retryAfterMillis()).isEqualTo(10_000);
        assertThat(bucket.execute(20_000, 5, 1, 10_000))
                .isEqualTo(new Decision(true, 0, 0, 70));
    }

    @Test
    void capacityShrinkTruncatesExistingTokensAndRaisingItDoesNotCreateTokens() {
        ReferenceBucket bucket = new ReferenceBucket();
        bucket.execute(0, 100, 1, 1_000);

        Decision shrunk = bucket.execute(500, 2, 1, 1_000);

        assertThat(shrunk).isEqualTo(new Decision(true, 1, 0, 1));
        Decision raised = bucket.execute(600, 50, 1, 1_000);
        assertThat(raised.allowed()).isTrue();
        assertThat(raised.remainingTokens()).isZero();
    }

    @Test
    void ttlCoversAFullRefillPlusOnePeriodAndOneMinute() {
        ReferenceBucket bucket = new ReferenceBucket();
        bucket.execute(0, 5, 1, 1_000);
        assertThat(bucket.lastTtlMillis).isEqualTo(5_000 + 1_000 + 60_000);

        ReferenceBucket fast = new ReferenceBucket();
        fast.execute(0, 1, 1_000_000, 100);
        assertThat(fast.lastTtlMillis).isGreaterThanOrEqualTo(60_000);
    }

    @Test
    void scriptResourceKeepsTimeStatePolicyAndExpiryInOneVersionedFile() {
        String script = new TokenBucketScript().body();

        assertThat(script).contains("token bucket, version 1")
                .contains("redis.call('TIME')")
                .contains("HMGET", "tokens", "ts", "capacity", "refill_tokens", "refill_period_ms")
                .contains("HSET", "PEXPIRE")
                .contains("return {allowed, remaining, retry_after_ms, reset_sec}");
    }

    private record Decision(boolean allowed, long remainingTokens, long retryAfterMillis,
                            long resetEpochSecond) {
    }

    private static final class ReferenceBucket {
        private double tokens;
        private long updatedAtMs;
        private long capacity;
        private long refillTokens;
        private long refillPeriodMs;
        private boolean initialized;
        private long lastTtlMillis;

        Decision execute(long nowMs, int newCapacity, int newRefillTokens, long newRefillPeriodMs) {
            if (!initialized) {
                tokens = newCapacity;
                updatedAtMs = nowMs;
                initialized = true;
            } else if (capacity != newCapacity || refillTokens != newRefillTokens
                    || refillPeriodMs != newRefillPeriodMs) {
                tokens = Math.min(tokens, newCapacity);
                updatedAtMs = nowMs;
            } else {
                long elapsed = Math.max(0, nowMs - updatedAtMs);
                tokens = Math.min(newCapacity, tokens + elapsed * (double) newRefillTokens / newRefillPeriodMs);
                updatedAtMs = nowMs;
            }
            capacity = newCapacity;
            refillTokens = newRefillTokens;
            refillPeriodMs = newRefillPeriodMs;

            boolean allowed = false;
            long retryAfterMillis = 0;
            if (tokens >= 1) {
                tokens -= 1;
                allowed = true;
            } else {
                retryAfterMillis = (long) Math.ceil((1 - tokens) * refillPeriodMs / refillTokens);
            }
            long remaining = Math.max(0, (long) Math.floor(tokens));
            long secondsToFull = tokens < capacity
                    ? (long) Math.ceil((capacity - tokens) * refillPeriodMs / refillTokens / 1000) : 0;
            lastTtlMillis = Math.max(60_000,
                    (long) Math.ceil(capacity * (double) refillPeriodMs / refillTokens)
                            + refillPeriodMs + 60_000);
            return new Decision(allowed, remaining, retryAfterMillis, nowMs / 1000 + secondsToFull);
        }
    }
}
