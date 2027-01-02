package com.pppp.argusgate.core.llm;

import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.core.llm.quota.Reservation;
import com.pppp.argusgate.core.llm.quota.TokenQuota;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.stream.StreamResult;
import com.pppp.argusgate.model.route.LlmModel;

final class LlmAccounting {
    private final RequestContext context;
    private final LlmOperation operation;
    private final LlmOperation.ParsedRequest request;
    private final TokenQuota quota;
    private final ScheduledExecutorService timers;
    private final LlmMetrics.Handle metrics;
    private final String route;
    private final CompletableFuture<String> logFields = new CompletableFuture<>();
    private volatile TokenUsage usage;
    private volatile long firstByte;
    private ProviderRegistry.Provider prices;
    private String failover;
    private boolean primaryUnknown;
    private boolean possiblyBilled;
    private volatile String statusClass = "-";

    LlmAccounting(RequestContext context, LlmOperation operation, LlmOperation.ParsedRequest request,
                  TokenQuota quota, ScheduledExecutorService timers, LlmMetrics recorder) {
        this.context = context;
        this.operation = operation;
        this.request = request;
        this.quota = quota;
        this.timers = timers;
        route = context.routeMatch().route().routeId();
        LlmMetrics.Handle handle;
        try {
            handle = recorder.model(context.snapshot().version(), route, request.model().name());
        } catch (RuntimeException failure) {
            handle = LlmMetrics.Handle.NOOP;
        }
        metrics = handle;
        context.llmLogFields(logFields.minimalCompletionStage());
    }

    CompletableFuture<Reservation> reserve(Duration duration) {
        var policy = request.model().quota();
        String identity = policy.dimension() == LlmModel.Dimension.OWNER
                ? context.identity().owner() : context.identity().keyId();
        try {
            return quota.reserve(route, request.model().name(), policy.dimension().name(), identity,
                    policy.tokenLimit(), request.reservedTokens(), duration);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    void sent(ProviderRegistry.Provider provider, String reason) {
        primaryUnknown = possiblyBilled;
        possiblyBilled = true;
        prices = provider;
        failover = reason;
        statusClass = "-";
    }

    void notBilled() {
        possiblyBilled = false;
    }

    void providerStatus(int status) {
        statusClass = status / 100 + "xx";
    }

    void event(String data) {
        TokenUsage observed = operation.decodeStreamUsage(data);
        if (observed != null) {
            usage = observed;
        }
    }

    void usage(TokenUsage usage) {
        this.usage = usage;
    }

    void firstByte() {
        firstByte = context.elapsedNanos();
    }

    void streamOpened() {
        observe(metrics::streamOpened);
    }

    void finish(Reservation held, boolean rejected, String outcome, StreamResult terminal, long firstWrite) {
        TokenUsage actual = usage;
        boolean conservative = actual == null && (possiblyBilled || primaryUnknown);
        String result = rejected ? "rejected" : "unknown";
        TokenUsage.Cost cost = actual != null && prices != null
                ? operation.computeCost(actual, prices)
                : ("success".equals(outcome) && prices != null && operation.endpointKind() == ProviderRegistry.LlmEndpointKind.RERANK
                && prices.rerankPriceMicrounitsPerCall() > 0
                ? TokenUsage.fixedCost(prices.rerankPriceMicrounitsPerCall()) : null);
        if (held != null) {
            Long tokens = actual != null ? Long.valueOf(actual.total())
                    : conservative ? Long.valueOf(held.tokens()) : null;
            long costMicrounits = cost != null && !cost.overflow() && cost.microunits() > 0 ? cost.microunits() : 0;
            result = finishQuota(held, tokens, costMicrounits, 0);
        } else if (!rejected && !"cancelled".equals(outcome)) {
            observe(() -> metrics.quotaFailure("reserve"));
        }
        String role = prices == null ? "none" : failover == null ? "primary" : "fallback";
        long elapsed = context.elapsedNanos();
        long latency = firstWrite == 0 ? firstByte : context.elapsedAt(firstWrite);
        var report = new LlmMetrics.Result(
                operation.endpointKind().tagValue(),
                role,
                request.stream(),
                outcome,
                terminal == null ? "none" : terminal.name().toLowerCase(Locale.ROOT),
                result,
                failover,
                conservative || primaryUnknown,
                conservative,
                actual != null && actual.inconsistent(),
                cost != null && cost.overflow(),
                actual == null ? null : actual.prompt(),
                actual == null ? null : actual.completion(),
                actual == null ? null : actual.reasoning(),
                cost == null ? null : cost.microunits(),
                latency,
                elapsed);
        logFields.complete(report.logFields(request.model().name()) + " providerStatus=" + statusClass);
        observe(() -> metrics.completed(report));
    }

    void releaseLate(Reservation held) {
        finishQuota(held, null, 0, 0);
    }

    private String finishQuota(Reservation held, Long tokens, long costMicrounits, int attempt) {
        CompletableFuture<Void> operationFuture;
        try {
            operationFuture = tokens == null ? quota.release(held) : quota.settle(held, tokens, costMicrounits);
        } catch (RuntimeException failure) {
            operationFuture = CompletableFuture.failedFuture(failure);
        }
        operationFuture.whenComplete((ignored, error) -> {
            if (error != null) {
                observe(() -> metrics.quotaFailure(tokens == null ? "release" : "settle"));
                if (attempt < 2) {
                    timers.schedule(() -> finishQuota(held, tokens, costMicrounits, attempt + 1),
                            50L << attempt, TimeUnit.MILLISECONDS);
                } else {
                    observe(() -> metrics.quotaFailure("exhausted"));
                }
            }
        });
        if (!operationFuture.isDone()) {
            return "reserved";
        }
        return operationFuture.isCompletedExceptionally() ? "unknown" : tokens == null ? "released" : "settled";
    }

    private static void observe(Runnable record) {
        try {
            record.run();
        } catch (RuntimeException ignored) {
        }
    }
}
