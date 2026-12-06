package com.pppp.argusgate.core.resilience;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SlidingWindowTest {

    @Test
    void evictionSubtractsTheActualOldOutcomeAndThresholdUsesCurrentSampleCount() {
        SlidingWindow window = new SlidingWindow(5);
        window.record(false);
        window.record(false);
        window.record(true);
        window.record(true);
        window.record(true);
        assertThat(window.shouldOpen(5, 40)).isTrue();
        window.record(true);
        assertThat(window.size()).isEqualTo(5);
        assertThat(window.failures()).isEqualTo(1);
        assertThat(window.successes()).isEqualTo(4);
        assertThat(window.shouldOpen(5, 40)).isFalse();
        window.record(false);
        assertThat(window.failures()).isEqualTo(1);
        assertThat(window.successes()).isEqualTo(4);
        window.record(false);
        assertThat(window.failures()).isEqualTo(2);
        assertThat(window.successes()).isEqualTo(3);
        assertThat(window.shouldOpen(5, 40)).isTrue();
    }

    @Test
    void shrinkingKeepsOnlyNewestSamplesAndGrowthAndClearMaintainCounters() {
        SlidingWindow window = new SlidingWindow(5);
        window.record(false);
        window.record(false);
        window.record(true);
        window.record(false);
        window.record(true);
        window.resize(3);
        assertThat(window.size()).isEqualTo(3);
        assertThat(window.failures()).isEqualTo(1);
        assertThat(window.successes()).isEqualTo(2);
        window.resize(10);
        assertThat(window.capacity()).isEqualTo(10);
        assertThat(window.size()).isEqualTo(3);
        assertThat(window.shouldOpen(4, 1)).isFalse();
        window.clear();
        assertThat(window.size()).isZero();
        assertThat(window.failures()).isZero();
        assertThat(window.successes()).isZero();
        window.record(false);
        assertThat(window.shouldOpen(1, 100)).isTrue();
    }
}
