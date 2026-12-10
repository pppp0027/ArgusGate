package com.pppp.argusgate.core.invoker;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AttemptTimingTest {

    @Test void effectiveTimeoutIsTheSmallerOfAttemptAndRemainingBudget() {
        assertThat(new AttemptTiming(Duration.ofSeconds(2), Duration.ofSeconds(3)).effectiveTimeout())
                .isEqualTo(Duration.ofSeconds(2));
        assertThat(new AttemptTiming(Duration.ofSeconds(2), Duration.ofMillis(1500)).effectiveTimeout())
                .isEqualTo(Duration.ofMillis(1500));
    }

    @Test void invalidTimingValuesAreRejected() {
        assertThatThrownBy(() -> new AttemptTiming(Duration.ZERO, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AttemptTiming(Duration.ofSeconds(1), Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
