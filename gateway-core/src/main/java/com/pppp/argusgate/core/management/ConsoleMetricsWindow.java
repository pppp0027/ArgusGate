package com.pppp.argusgate.core.management;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.pppp.argusgate.core.observability.MetricLabels;
import com.pppp.argusgate.core.management.ConsoleMetricsSnapshot.Latency;
import com.pppp.argusgate.core.management.ConsoleMetricsSnapshot.Llm;
import com.pppp.argusgate.core.management.ConsoleMetricsSnapshot.Point;

/** Only completed intervals enter the ring. Each sample retains sparse deltas by route label. */
final class ConsoleMetricsWindow {
    static final int SAMPLE_SECONDS = 5;
    private static final int CAPACITY = 3600 / SAMPLE_SECONDS;
    private static final int BUCKETS = 60;
    private final Deque<Sample> samples = new ArrayDeque<>(CAPACITY);

    record Sample(long endMillis, long elapsedMillis, Counts counts, long activeStreams, Map<String, Counts> routes) {
        Sample(long endMillis, long elapsedMillis, Counts counts, long activeStreams) {
            this(endMillis, elapsedMillis, counts, activeStreams, Map.of());
        }
    }

    static final class Counts {
        final Map<String, Long> statuses = new TreeMap<>();
        final Map<String, Long> outcomes = new TreeMap<>();
        final TreeMap<Double, Long> latency = new TreeMap<>();
        long requests;
        long rejected;
        long opened;
        long llmRequests;
        long tokens;
        long cost;

        void add(Counts delta) {
            delta.statuses.forEach((key, value) -> statuses.merge(key, value, Long::sum));
            delta.outcomes.forEach((key, value) -> outcomes.merge(key, value, Long::sum));
            delta.latency.forEach((key, value) -> latency.merge(key, value, Long::sum));
            requests += delta.requests;
            rejected += delta.rejected;
            opened += delta.opened;
            llmRequests += delta.llmRequests;
            tokens += delta.tokens;
            cost += delta.cost;
        }

        // Interpolate between adjacent cumulative histogram boundaries, in milliseconds.
        double percentile(double fraction) {
            if (latency.isEmpty() || latency.lastEntry().getValue() == 0) {
                return 0;
            }
            double rank = fraction * latency.lastEntry().getValue();
            double lower = 0;
            long preceding = 0;
            for (var bucket : latency.entrySet()) {
                if (bucket.getValue() >= rank) {
                    if (!Double.isFinite(bucket.getKey())) {
                        return lower;
                    }
                    double part = (rank - preceding) / (bucket.getValue() - preceding);
                    return lower + (bucket.getKey() - lower) * part;
                }
                lower = bucket.getKey();
                preceding = bucket.getValue();
            }
            return lower;
        }
    }

    synchronized void append(Sample sample) {
        if (samples.size() == CAPACITY) {
            samples.removeFirst();
        }
        samples.addLast(sample);
    }

    ConsoleMetricsSnapshot snapshot(String window, long now) {
        return snapshot(window, now, null, List.of());
    }

    synchronized ConsoleMetricsSnapshot snapshot(String window, long now, String routeId, List<String> routeIds) {
        String label = routeId == null ? null : MetricLabels.route(routeId);
        int seconds = switch (window) {
            case "5m" -> 5;
            case "15m" -> 15;
            case "1h" -> 60;
            default -> throw new IllegalArgumentException("Invalid console window");
        };
        long width = seconds * 1000L;
        long start = now - width * BUCKETS;
        Counts totals = new Counts();
        long active = 0;
        long[] requests = new long[BUCKETS];
        long[] elapsed = new long[BUCKETS];
        long[] ends = new long[BUCKETS];
        for (Sample sample : samples) {
            if (sample.endMillis() <= start || sample.endMillis() > now) {
                continue;
            }
            int index = BUCKETS - 1 - (int) ((now - sample.endMillis()) / width);
            Counts selected = label == null ? sample.counts() : sample.routes().get(label);
            if (selected != null) {
                requests[index] += selected.requests;
                totals.add(selected);
            }
            elapsed[index] += sample.elapsedMillis();
            ends[index] = sample.endMillis();
            active = sample.activeStreams();
        }
        var points = new ArrayList<Point>();
        if (totals.requests > 0) {
            for (int i = 0; i < BUCKETS; i++) {
                if (elapsed[i] > 0) {
                    points.add(new Point(ends[i], requests[i] * 1000.0 / elapsed[i]));
                }
            }
        }
        var latency = new Latency(totals.percentile(0.5), totals.percentile(0.95), totals.percentile(0.99));
        var llm = label == null ? new Llm(totals.llmRequests, totals.tokens, totals.cost, active) : null;
        return new ConsoleMetricsSnapshot(window, routeId, routeIds, seconds, totals.requests, points,
                totals.statuses, totals.outcomes, latency, totals.rejected, totals.opened, llm);
    }
}
