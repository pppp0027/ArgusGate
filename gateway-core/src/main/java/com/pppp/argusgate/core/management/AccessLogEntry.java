package com.pppp.argusgate.core.management;

import java.time.Instant;

/**
 * Redacted read-only snapshot of one access-log record. Raw owner, client IP, API key, keyId,
 * query string and request/response bodies are intentionally excluded.
 */
public record AccessLogEntry(
        Instant timestamp,
        String traceId,
        long configVersion,
        String method,
        String path,
        String routeId,
        String upstreamService,
        String upstreamInstance,
        int upstreamAttempts,
        String circuitState,
        String circuitOutcome,
        String status,
        long durationMs,
        String keyRef,
        String errorCode,
        String authFailure,
        String rateLimitOutcome,
        String rateLimitDimension,
        String rateLimitRemaining,
        String grayCohort,
        String grayVersion,
        boolean grayFallback,
        String outcome,
        LlmSummary llm) {

    public record LlmSummary(
            String model,
            String deployment,
            boolean stream,
            String promptTokens,
            String completionTokens,
            String totalTokens,
            String costMicrounits,
            String quotaResult,
            boolean failover,
            String streamResult,
            String providerStatus) { }
}
