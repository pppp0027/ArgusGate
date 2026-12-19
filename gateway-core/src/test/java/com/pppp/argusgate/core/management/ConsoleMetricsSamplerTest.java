package com.pppp.argusgate.core.management;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;

import static com.pppp.argusgate.core.observability.MetricsContract.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConsoleMetricsSamplerTest {
    @Test
    void aggregatesDeltasAndHistogramAcrossSeriesAndHandlesMeterRetirement() {
        Clock clock = mock(Clock.class);
        when(clock.millis()).thenReturn(0L, 5000L, 10000L, 10000L, 305000L);
        var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try (var sampler = new ConsoleMetricsSampler(registry, clock)) {
            registry.counter(HTTP_REQUESTS, "status", "200", "outcome", "success").increment(9);
            Timer.builder(HTTP_REQUEST_DURATION).tag("status", "200")
                    .serviceLevelObjectives(Duration.ofMillis(10), Duration.ofMillis(100))
                    .register(registry).record(Duration.ofMillis(9));
            registry.counter(RATE_LIMIT_DECISIONS, "outcome", "allowed").increment(9);
            registry.counter(RATE_LIMIT_DECISIONS, "outcome", "rejected").increment();
            registry.counter(CIRCUIT_TRANSITIONS, "to_state", "open").increment(2);
            registry.timer("argusgate.llm.duration").record(Duration.ofMillis(10));
            registry.counter("argusgate.llm.tokens", "kind", "prompt").increment(5);
            var tokens = registry.counter("argusgate.llm.tokens", "kind", "total");
            tokens.increment(7);
            registry.counter("argusgate.llm.cost.microunits").increment(17);
            var streams = registry.gauge("argusgate.llm.streams.active", new AtomicInteger(2));
            sampler.sample();

            streams.set(1);
            registry.remove(tokens);
            registry.counter("argusgate.llm.tokens", "kind", "total").increment(10);
            registry.counter(HTTP_REQUESTS, "status", "-", "outcome", "cancelled").increment();
            Timer.builder(HTTP_REQUEST_DURATION).tag("status", "-")
                    .serviceLevelObjectives(Duration.ofMillis(10), Duration.ofMillis(100))
                    .register(registry).record(Duration.ofMillis(50));
            sampler.sample();

            var result = sampler.snapshot("5m");
            assertThat(result.requestCount()).isEqualTo(10);
            assertThat(result.statusDistribution()).containsEntry("-", 1L).containsEntry("200", 9L);
            assertThat(result.outcomeDistribution()).containsEntry("cancelled", 1L);
            assertThat(result.latencyMs().p50()).isEqualTo(10);
            assertThat(result.latencyMs().p95()).isBetween(90.0, 92.0);
            assertThat(result.latencyMs().p99()).isBetween(98.0, 99.0);
            assertThat(result.rateLimitRejected()).isEqualTo(1);
            assertThat(result.circuitOpened()).isEqualTo(2);
            assertThat(result.llm()).isEqualTo(new ConsoleMetricsSnapshot.Llm(1, 17, 17, 1));
            assertThat(sampler.snapshot("5m").requestCount()).isEqualTo(1);
        } finally {
            registry.close();
        }
    }
}
