package com.pppp.argusgate.core.registry;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SmoothWeightedRoundRobinTest {

    @Test
    void stableOrderBreaksTiesAndProducesFixedFiveOneOneCycle() {
        SmoothWeightedRoundRobin selector = new SmoothWeightedRoundRobin();
        selector.update(List.of(instance("C", 1), instance("B", 1), instance("A", 5)));
        assertThat(select(selector, 7)).containsExactly("A", "A", "B", "A", "C", "A", "A");
        assertThat(select(selector, 7)).containsExactly("A", "A", "B", "A", "C", "A", "A");
        selector.update(List.of(instance("C", 1), instance("A", 1), instance("B", 1)));
        assertThat(select(selector, 6)).containsExactly("A", "B", "C", "A", "B", "C");
    }

    @Test
    void retainsLiveScoresAcrossWeightChangeAndStartsReaddedInstancesAtZero() {
        SmoothWeightedRoundRobin selector = new SmoothWeightedRoundRobin();
        selector.update(List.of(instance("A", 5), instance("B", 1), instance("C", 1)));
        assertThat(select(selector, 2)).containsExactly("A", "A"); // scores are A=-4, B=2, C=2
        selector.update(List.of(instance("A", 1), instance("B", 1), instance("C", 1)));
        assertThat(select(selector, 1)).containsExactly("B"); // resetting would choose A
        selector.update(List.of(instance("A", 1), instance("B", 1)));
        assertThat(select(selector, 1)).containsExactly("B");
        selector.update(List.of(instance("A", 1), instance("B", 1), instance("C", 1)));
        assertThat(select(selector, 1)).containsExactly("C"); // C re-enters at neutral, not its removed score
        selector.update(List.of());
        assertThat(selector.select()).isEmpty();
    }

    @Test
    void finiteWeightsRemainCorrectWhenTheirDoubleSumOverflows() {
        SmoothWeightedRoundRobin selector = new SmoothWeightedRoundRobin();
        selector.update(List.of(instance("A", Double.MAX_VALUE), instance("B", Double.MAX_VALUE)));
        assertThat(select(selector, 6)).containsExactly("A", "B", "A", "B", "A", "B");
        selector.update(List.of(instance("A", Double.MIN_VALUE), instance("B", Double.MIN_VALUE)));
        assertThat(select(selector, 4)).containsExactly("A", "B", "A", "B");
    }

    static UpstreamInstance instance(String id, double weight) {
        return new UpstreamInstance("demo", id, "127.0.0.1", 8082, weight, true, true, "http");
    }

    private static List<String> select(SmoothWeightedRoundRobin selector, int count) {
        List<String> result = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            result.add(selector.select().orElseThrow().instanceId());
        }
        return result;
    }
}
