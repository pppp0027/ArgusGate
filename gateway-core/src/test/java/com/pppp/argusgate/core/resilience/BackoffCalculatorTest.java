package com.pppp.argusgate.core.resilience;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import com.pppp.argusgate.model.route.RetryPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(2)
class BackoffCalculatorTest {

    @Test
    void doublesTheBaseAndCapsBeforeComputingTheNextRetry() {
        BackoffCalculator calculator = new BackoffCalculator(() -> 0);
        RetryPolicy policy = new RetryPolicy(3, Duration.ofMillis(300), Duration.ofMillis(500));
        assertThat(calculator.base(1, policy)).isEqualTo(Duration.ofMillis(300));
        assertThat(calculator.base(2, policy)).isEqualTo(Duration.ofMillis(500));
        assertThat(calculator.base(Integer.MAX_VALUE, policy)).isEqualTo(Duration.ofMillis(500));
    }

    @Test
    void zeroInitialBackoffStaysZeroWithoutConsultingRandom() {
        AtomicInteger randomCalls = new AtomicInteger();
        BackoffCalculator calculator = new BackoffCalculator(() -> {
            randomCalls.incrementAndGet();
            return 0.5;
        });
        RetryPolicy policy = new RetryPolicy(3, Duration.ZERO, Duration.ofSeconds(1));
        assertThat(calculator.base(Integer.MAX_VALUE, policy)).isEqualTo(Duration.ZERO);
        assertThat(calculator.jitter(Duration.ZERO)).isEqualTo(Duration.ZERO);
        assertThat(randomCalls.get()).isZero();
    }

    @Test
    void equalJitterIsDeterministicAndRemainsWithinTheSpecifiedBounds() {
        Duration base = Duration.ofMillis(100);
        assertThat(new BackoffCalculator(() -> 0).jitter(base)).isEqualTo(Duration.ofMillis(50));
        assertThat(new BackoffCalculator(() -> 0.5).jitter(base)).isEqualTo(Duration.ofMillis(75));
        for (double random : new double[] {0, 0.1, 0.5, 0.99999, 1, Double.NaN, -1, Double.POSITIVE_INFINITY}) {
            assertThat(new BackoffCalculator(() -> random).jitter(base))
                    .isBetween(base.dividedBy(2), base);
        }
    }

    @Test
    void totalBudgetAddsEachCappedBaseOnceAndIsIndependentOfJitter() {
        BackoffCalculator calculator = new BackoffCalculator(() -> {
            throw new AssertionError("budget must not consume jitter");
        });
        RetryPolicy policy = new RetryPolicy(3, Duration.ofMillis(300), Duration.ofMillis(500));
        assertThat(calculator.totalBudget(Duration.ofSeconds(2), 3, policy)).isEqualTo(Duration.ofMillis(6800));
        assertThat(calculator.totalBudget(Duration.ofSeconds(2), 1, policy)).isEqualTo(Duration.ofSeconds(2));
        assertThat(calculator.totalBudget(Duration.ofSeconds(2), 1, null)).isEqualTo(Duration.ofSeconds(2));
    }
}
