package com.pppp.argusgate.core.management;

import java.time.Clock;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.core.management.ConsoleMetricsWindow.Counts;
import com.pppp.argusgate.core.management.ConsoleMetricsWindow.Sample;
import com.pppp.argusgate.core.observability.MetricsContract;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class ConsoleMetricsSampler implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ConsoleMetricsSampler.class);
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "console-metrics");
        thread.setDaemon(true);
        return thread;
    });
    private final MeterRegistry registry;
    private final Clock clock;
    private final ConsoleMetricsWindow history = new ConsoleMetricsWindow();
    // Meter identity distinguishes a republished LLM model from its retired series with identical tags.
    private Map<Meter, Long> previous = new IdentityHashMap<>();
    private Map<Timer, long[]> previousBuckets = new IdentityHashMap<>();
    private long lastSample;

    ConsoleMetricsSampler(MeterRegistry registry, Clock clock) {
        this.registry = registry;
        this.clock = clock;
        lastSample = clock.millis();
    }

    public void start() {
        if (registry != null) {
            int interval = ConsoleMetricsWindow.SAMPLE_SECONDS;
            executor.scheduleAtFixedRate(() -> {
                try {
                    sample();
                } catch (RuntimeException failure) {
                    LOG.warn("Console metrics sample unavailable", failure);
                }
            }, interval, interval, TimeUnit.SECONDS);
        }
    }

    ConsoleMetricsSnapshot snapshot(String window) {
        return history.snapshot(window, clock.millis());
    }

    ConsoleMetricsSnapshot snapshot(String window, String routeId, List<String> routeIds) {
        return history.snapshot(window, clock.millis(), routeId, routeIds);
    }

    void sample() {
        long now = clock.millis();
        if (now <= lastSample) {
            return;
        }
        var current = new IdentityHashMap<Meter, Long>();
        var buckets = new IdentityHashMap<Timer, long[]>();
        var totals = new Counts();
        var routes = new HashMap<String, Counts>();
        long active = 0;
        for (Meter meter : registry.getMeters()) {
            var id = meter.getId();
            String route = id.getTag("route");
            switch (id.getName()) {
                case MetricsContract.HTTP_REQUESTS -> {
                    long amount = delta(meter, current);
                    if (amount > 0) {
                        Counts counts = group(routes, route, totals);
                        counts.requests += amount;
                        counts.statuses.merge(id.getTag("status"), amount, Long::sum);
                        counts.outcomes.merge(id.getTag("outcome"), amount, Long::sum);
                    }
                }
                case MetricsContract.HTTP_REQUEST_DURATION -> histogram((Timer) meter, buckets,
                        group(routes, route, totals));
                case MetricsContract.RATE_LIMIT_DECISIONS -> {
                    if ("rejected".equals(id.getTag("outcome"))) {
                        group(routes, route, totals).rejected += delta(meter, current);
                    }
                }
                case MetricsContract.CIRCUIT_TRANSITIONS -> {
                    if ("open".equals(id.getTag("to_state"))) {
                        group(routes, route, totals).opened += delta(meter, current);
                    }
                }
                case "argusgate.llm.duration" -> totals.llmRequests += delta(meter, current);
                case "argusgate.llm.tokens" -> {
                    if ("total".equals(id.getTag("kind"))) {
                        totals.tokens += delta(meter, current);
                    }
                }
                case "argusgate.llm.cost.microunits" -> totals.cost += delta(meter, current);
                case "argusgate.llm.streams.active" -> active += (long) ((Gauge) meter).value();
            }
        }
        routes.values().removeIf(counts -> counts.requests == 0 && counts.opened == 0 && counts.rejected == 0
                && counts.latency.values().stream().allMatch(value -> value == 0));
        routes.values().forEach(totals::add);
        history.append(new Sample(now, now - lastSample, totals, active, routes));
        previous = current;
        previousBuckets = buckets;
        lastSample = now;
    }

    private static Counts group(Map<String, Counts> routes, String route, Counts totals) {
        return route == null || route.equals("unmatched") ? totals : routes.computeIfAbsent(route, key -> new Counts());
    }

    private long delta(Meter meter, Map<Meter, Long> current) {
        long value = meter instanceof Timer timer ? timer.count() : (long) ((Counter) meter).count();
        current.put(meter, value);
        long before = previous.getOrDefault(meter, 0L);
        return value >= before ? value - before : value;
    }

    private void histogram(Timer timer, Map<Timer, long[]> current, Counts counts) {
        var buckets = timer.takeSnapshot().histogramCounts();
        long[] before = previousBuckets.get(timer);
        long[] values = new long[buckets.length];
        for (int i = 0; i < buckets.length; i++) {
            var bucket = buckets[i];
            values[i] = (long) bucket.count();
            long prior = before == null || before.length != values.length ? 0 : before[i];
            long delta = values[i] >= prior ? values[i] - prior : values[i];
            counts.latency.merge(bucket.bucket(TimeUnit.MILLISECONDS), delta, Long::sum);
        }
        current.put(timer, values);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
