package com.pppp.argusgate.core.invoker.dubbo;

import java.time.Duration;
import java.util.List;

import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The reference cache key must depend only on the fixed attempt timeout, never a live budget. */
class DubboReferenceKeyTest {
    private static final UpstreamTarget.Dubbo TARGET = new UpstreamTarget.Dubbo(
            "demo", "com.example.Fixture", "echo", List.of(), "g", "1", true);
    private static final UpstreamInstance INSTANCE =
            new UpstreamInstance("demo", "one", "127.0.0.1", 20880, 1, true, true, "dubbo");

    @Test void sameFixedAttemptTimeoutAlwaysProducesTheSameKey() {
        DubboReferenceCache.Key first = DubboReferenceCache.Key.of(TARGET, INSTANCE, Duration.ofMillis(2000));
        DubboReferenceCache.Key second = DubboReferenceCache.Key.of(TARGET, INSTANCE, Duration.ofMillis(2000));
        assertThat(first).isEqualTo(second).hasSameHashCodeAs(second);
        assertThat(first.timeoutMillis()).isEqualTo(2000);
    }

    @Test void partialMillisecondsRoundUpAndSubMillisecondBecomesOne() {
        assertThat(timeout(Duration.ofNanos(1))).isEqualTo(1);
        assertThat(timeout(Duration.ofMillis(1500))).isEqualTo(1500);
        assertThat(timeout(Duration.ofMillis(1500).plusNanos(1))).isEqualTo(1501);
        assertThat(timeout(Duration.ofMillis(2000).plusNanos(999_999))).isEqualTo(2001);
    }

    @Test void hugeTimeoutsSaturateAtTheIntegerLimit() {
        assertThat(timeout(Duration.ofMillis(Integer.MAX_VALUE))).isEqualTo(Integer.MAX_VALUE);
        assertThat(timeout(Duration.ofDays(30))).isEqualTo(Integer.MAX_VALUE);
    }

    private static int timeout(Duration attemptTimeout) {
        return DubboReferenceCache.Key.of(TARGET, INSTANCE, attemptTimeout).timeoutMillis();
    }
}
