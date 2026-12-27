package com.pppp.argusgate.core.management;

import java.util.List;
import java.util.Map;

record ConsoleMetricsSnapshot(String window, String routeId, List<String> routeIds,
                              int bucketSeconds, long requestCount, List<Point> qps,
                              Map<String, Long> statusDistribution, Map<String, Long> outcomeDistribution,
                              Latency latencyMs, long rateLimitRejected, long circuitOpened, Llm llm) {
    record Point(long timestamp, double qps) { }
    record Latency(double p50, double p95, double p99) { }
    record Llm(long requests, long totalTokens, long costMicrounits, long activeStreams) { }
}
