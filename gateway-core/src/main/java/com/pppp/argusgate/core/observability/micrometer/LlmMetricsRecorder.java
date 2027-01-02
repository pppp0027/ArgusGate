package com.pppp.argusgate.core.observability.micrometer;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.llm.LlmMetrics;
import com.pppp.argusgate.core.observability.ObservationHandle;
import com.pppp.argusgate.model.route.UpstreamTarget;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;

/** Retire deleted route/model pairs on publication. Late completions cannot recreate retired meters. */
public final class LlmMetricsRecorder implements LlmMetrics, AutoCloseable {
    private record Key(String route, String model) { }
    private final Map<Key, Series> live = new HashMap<>();
    private final MeterRegistry registry;
    private final ObservationHandle subscription;

    public LlmMetricsRecorder(GatewayConfigStore store, MeterRegistry registry) {
        this.registry = registry;
        subscription = store.onPublish(this::update);
    }

    private synchronized void update(GatewayConfigSnapshot snapshot) {
        Set<Key> desired = new HashSet<>();
        snapshot.routes().routes().forEach(route -> {
            if (route.target() instanceof UpstreamTarget.Llm llm) {
                llm.models().forEach(model -> desired.add(new Key(route.routeId(), model.name())));
            }
        });
        live.keySet().removeIf(key -> {
            if (desired.contains(key)) {
                return false;
            }
            live.get(key).retire();
            return true;
        });
        desired.forEach(key -> live.computeIfAbsent(key, k -> new Series(k, snapshot.version())));
    }

    @Override public synchronized Handle model(long version, String route, String model) {
        Series series = live.get(new Key(route, model));
        return series == null || version < series.created || registry == null ? Handle.NOOP : series;
    }

    @Override public void close() {
        subscription.close();
        synchronized (this) {
            live.values().forEach(Series::retire);
            live.clear();
        }
    }

    private final class Series implements Handle {
        private final long created;
        private final Tags tags;
        private final AtomicInteger active = new AtomicInteger();
        private final Set<Meter> meters = new HashSet<>();
        private boolean retired;

        Series(Key key, long created) {
            this.created = created;
            tags = Tags.of("route", key.route(), "model", key.model());
        }

        private synchronized void retire() {
            retired = true;
            for (Meter meter : meters) {
                try {
                    registry.remove(meter);
                } catch (RuntimeException ignored) { /* isolate registry failures during publication */ }
            }
            meters.clear();
        }

        @Override public synchronized void streamOpened() {
            if (!retired) {
                active.incrementAndGet();
                meters.add(Gauge.builder("argusgate.llm.streams.active", active, AtomicInteger::get)
                        .tags(tags).register(registry));
            }
        }

        @Override public synchronized void quotaFailure(String phase) {
            if (!retired) {
                count("quota.errors", tags.and("reason", phase), 1);
            }
        }

        @Override public synchronized void completed(Result r) {
            if (retired) {
                return;
            }
            boolean opened = !r.streamResult().equals("none");
            if (opened) {
                active.decrementAndGet();
            }
            String endpoint = r.endpoint() == null ? "chat" : r.endpoint();
            Tags target = tags.and("deployment", r.deployment(), "stream", Boolean.toString(r.stream()),
                    "endpoint", endpoint);
            Tags outcome = target.and("result", r.outcome());
            time("duration", outcome, r.durationNanos());
            if (r.firstByteNanos() > 0) {
                time("first.byte", target, r.firstByteNanos());
            }
            if (opened) {
                time("stream.duration", target.and("result", r.streamResult()), r.durationNanos());
            }
            count("quota", tags.and("result", r.quota()), 1);
            if (r.failoverReason() != null) {
                count("failover", tags.and("reason", r.failoverReason()), 1);
            }
            if (r.prompt() != null) {
                count("tokens", target.and("kind", "prompt"), r.prompt());
                count("tokens", target.and("kind", "completion"), r.completion());
                count("tokens", target.and("kind", "total"), r.prompt() + r.completion());
                if (r.reasoning() != null && r.reasoning() > 0) {
                    count("tokens", target.and("kind", "reasoning"), r.reasoning());
                }
                count("cost.microunits", target, r.cost());
            }
            if (r.usageUnknown()) count("accounting", target.and("result", "usage_missing"), 1);
            if (r.conservative()) count("accounting", target.and("result", "conservative"), 1);
            if (r.inconsistent()) count("accounting", target.and("result", "inconsistent"), 1);
            if (r.overflow()) count("accounting", target.and("result", "overflow"), 1);
        }

        private void count(String name, Tags labels, long amount) {
            var counter = registry.counter("argusgate.llm." + name, labels);
            meters.add(counter);
            counter.increment(amount);
        }

        private void time(String name, Tags labels, long nanos) {
            var timer = Timer.builder("argusgate.llm." + name).tags(labels)
                    .serviceLevelObjectives(java.time.Duration.ofMillis(100), java.time.Duration.ofMillis(500),
                            java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(5),
                            java.time.Duration.ofSeconds(30), java.time.Duration.ofMinutes(1),
                            java.time.Duration.ofMinutes(5), java.time.Duration.ofMinutes(10),
                            java.time.Duration.ofHours(1))
                    .register(registry);
            meters.add(timer);
            timer.record(nanos, TimeUnit.NANOSECONDS);
        }
    }
}
