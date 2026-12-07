package com.pppp.argusgate.core.ratelimit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.route.RateLimitPolicy;

/**
 * Executes the rate-limit stage after authentication and before upstream selection. The
 * filter never builds Redis keys or executes scripts itself; those stay behind the checker.
 */
public final class RateLimitFilter implements GatewayFilter {

    private final RateLimitChecker checker;
    private final RateLimitDimensionResolver resolver = new RateLimitDimensionResolver();
    private final boolean enabled;
    private final RateLimitFailureMode failureMode;
    private final GatewayMetrics metrics;

    public RateLimitFilter(RateLimitChecker checker, boolean enabled, RateLimitFailureMode failureMode) {
        this(checker, enabled, failureMode, GatewayMetrics.NOOP);
    }

    public RateLimitFilter(RateLimitChecker checker, boolean enabled, RateLimitFailureMode failureMode,
                           GatewayMetrics metrics) {
        this.checker = Objects.requireNonNull(checker);
        this.enabled = enabled;
        this.failureMode = Objects.requireNonNull(failureMode);
        this.metrics = Objects.requireNonNull(metrics);
    }

    @Override
    public CompletableFuture<GatewayResponse> filter(RequestContext context, Chain chain) {
        RateLimitPolicy policy = context.routeMatch().route().rateLimitPolicy();
        if (policy == null) {
            return chain.next();
        }
        context.rateLimitDimension(policy.dimension());
        if (!enabled) {
            // The compiler rejects this configuration; keep a defensive 503 instead of silently ignoring it.
            recordDecision(context, policy, RateLimitOutcome.DEGRADED);
            throw new GatewayException(GatewayErrorCode.RATE_LIMIT_UNAVAILABLE);
        }
        String dimensionValue;
        try {
            dimensionValue = resolver.resolve(context, policy);
        } catch (RuntimeException exception) {
            recordDecision(context, policy, RateLimitOutcome.DEGRADED);
            throw new GatewayException(GatewayErrorCode.INTERNAL_ERROR);
        }
        CompletableFuture<RateLimitDecision> check;
        try {
            check = checker.check(context.routeMatch().route().routeId(), policy, dimensionValue);
        } catch (RuntimeException exception) {
            return failure(context, chain);
        }
        if (check == null) {
            return failure(context, chain);
        }
        CompletableFuture<GatewayResponse> output = new CompletableFuture<>();
        check.whenComplete((decision, error) -> {
            if (output.isDone()) {
                return;
            }
            if (error != null) {
                if (GatewayErrors.unwrap(error) instanceof CancellationException) {
                    output.cancel(false);
                } else {
                    completeFailure(context, chain, output);
                }
                return;
            }
            if (decision == null) {
                completeFailure(context, chain, output);
                return;
            }
            if (!decision.allowed()) {
                recordDecision(context, policy, RateLimitOutcome.REJECTED);
                context.rateLimitRemaining(decision.remainingTokens());
                Map<String, String> rateLimitHeaders = headers(policy, decision);
                context.rateLimitResponseHeaders(rateLimitHeaders);
                Map<String, String> errorHeaders = new LinkedHashMap<>(rateLimitHeaders);
                errorHeaders.put("Retry-After", Long.toString(retrySeconds(decision.retryAfterMillis())));
                output.completeExceptionally(new GatewayException(GatewayErrorCode.RATE_LIMITED, errorHeaders));
                return;
            }
            recordDecision(context, policy, RateLimitOutcome.ALLOWED);
            context.rateLimitRemaining(decision.remainingTokens());
            Map<String, String> rateLimitHeaders = headers(policy, decision);
            // Errors mapped outside this filter receive these headers at the request boundary.
            context.rateLimitResponseHeaders(rateLimitHeaders);
            CompletableFuture<GatewayResponse> downstream;
            try {
                downstream = chain.next();
            } catch (RuntimeException exception) {
                output.completeExceptionally(exception);
                return;
            }
            if (downstream == null) {
                output.completeExceptionally(new IllegalStateException("terminal returned no future"));
                return;
            }
            downstream.whenComplete((response, downstreamError) -> {
                if (downstreamError != null) {
                    output.completeExceptionally(downstreamError);
                } else if (response == null) {
                    output.completeExceptionally(new IllegalStateException("terminal returned no response"));
                } else {
                    output.complete(withHeaders(response, rateLimitHeaders));
                }
            });
        });
        output.whenComplete((response, error) -> {
            if (output.isCancelled() && !check.isDone()) {
                check.cancel(true);
            }
        });
        return output;
    }

    private CompletableFuture<GatewayResponse> failure(RequestContext context, Chain chain) {
        recordDecision(context, context.routeMatch().route().rateLimitPolicy(), RateLimitOutcome.DEGRADED);
        if (failureMode == RateLimitFailureMode.FAIL_CLOSED) {
            return CompletableFuture.failedFuture(
                    new GatewayException(GatewayErrorCode.RATE_LIMIT_UNAVAILABLE));
        }
        return chain.next();
    }

    private void completeFailure(RequestContext context, Chain chain,
                                 CompletableFuture<GatewayResponse> output) {
        recordDecision(context, context.routeMatch().route().rateLimitPolicy(), RateLimitOutcome.DEGRADED);
        if (failureMode == RateLimitFailureMode.FAIL_CLOSED) {
            output.completeExceptionally(new GatewayException(GatewayErrorCode.RATE_LIMIT_UNAVAILABLE));
            return;
        }
        try {
            CompletableFuture<GatewayResponse> downstream = chain.next();
            if (downstream == null) {
                output.completeExceptionally(new IllegalStateException("terminal returned no future"));
                return;
            }
            downstream.whenComplete((response, error) -> {
                if (error != null) {
                    output.completeExceptionally(error);
                } else if (response == null) {
                    output.completeExceptionally(new IllegalStateException("terminal returned no response"));
                } else {
                    output.complete(response);
                }
            });
        } catch (RuntimeException exception) {
            output.completeExceptionally(exception);
        }
    }

    private void recordDecision(RequestContext context, RateLimitPolicy policy, RateLimitOutcome outcome) {
        context.rateLimitOutcome(outcome);
        try {
            metrics.rateLimit(context.routeMatch().route().routeId(), policy.dimension().name(),
                    outcome.name().toLowerCase(Locale.ROOT));
        } catch (RuntimeException ignored) {
            // Telemetry must not change the rate-limit decision or its response.
        }
    }

    private static Map<String, String> headers(RateLimitPolicy policy, RateLimitDecision decision) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-RateLimit-Limit", Integer.toString(policy.capacity()));
        headers.put("X-RateLimit-Remaining", Long.toString(Math.max(0, decision.remainingTokens())));
        headers.put("X-RateLimit-Reset", Long.toString(decision.resetEpochSecond()));
        return headers;
    }

    private static GatewayResponse withHeaders(GatewayResponse response, Map<String, String> rateLimitHeaders) {
        Map<String, List<String>> headers = new LinkedHashMap<>(response.headers());
        RateLimitHeaders.replaceIn(headers, rateLimitHeaders);
        return new GatewayResponse(response.status(), headers, response.body());
    }

    private static long retrySeconds(long retryAfterMillis) {
        long seconds = retryAfterMillis / 1000 + (retryAfterMillis % 1000 == 0 ? 0 : 1);
        return Math.max(1, seconds);
    }
}
