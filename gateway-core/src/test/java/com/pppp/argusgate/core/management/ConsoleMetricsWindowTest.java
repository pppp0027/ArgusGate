package com.pppp.argusgate.core.management;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConsoleMetricsWindowTest {
    private final ConsoleMetricsWindow history = new ConsoleMetricsWindow();

    @Test
    void emptyHistoryAndInvalidWindow() {
        var result = history.snapshot("5m", 0);
        assertThat(result.qps()).isEmpty();
        assertThat(result.requestCount()).isZero();
        assertThat(result.latencyMs().p99()).isZero();
        assertThat(result.llm().activeStreams()).isZero();
        assertThatThrownBy(() -> history.snapshot("5h", 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ringEvictsOldestAndBucketsExcludeTheLeftBoundary() {
        for (int index = 1; index <= 721; index++) {
            var counts = new ConsoleMetricsWindow.Counts();
            counts.requests = 10;
            history.append(new ConsoleMetricsWindow.Sample(index * 5000L, 5000, counts, index));
        }
        long now = 721 * 5000L;
        for (String window : new String[]{"5m", "15m", "1h"}) {
            var result = history.snapshot(window, now);
            assertThat(result.qps()).hasSize(60).allMatch(point -> point.qps() == 2);
            assertThat(result.requestCount()).isEqualTo(result.bucketSeconds() * 120);
            assertThat(result.llm().activeStreams()).isEqualTo(721);
        }
        assertThat(history.snapshot("5m", now + 300_000).qps()).isEmpty();
        assertThat(history.snapshot("1h", now + 3_600_000).requestCount()).isZero();
    }

    @Test
    void delayedIntervalsUseObservedDuration() {
        var counts = new ConsoleMetricsWindow.Counts();
        counts.requests = 9;
        history.append(new ConsoleMetricsWindow.Sample(6000, 6000, counts, 0));
        assertThat(history.snapshot("15m", 6000).qps())
                .containsExactly(new ConsoleMetricsSnapshot.Point(6000, 1.5));
    }
}
