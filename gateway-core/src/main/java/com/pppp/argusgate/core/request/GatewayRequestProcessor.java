package com.pppp.argusgate.core.request;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.filter.FilterChain;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.invoker.ResilientUpstreamExecutor;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.ratelimit.RateLimitHeaders;

public final class GatewayRequestProcessor {

    private final GatewayConfigStore configStore;
    private final FilterChain chain;
    private final GatewayErrors errors;
    private final InFlightRequests inFlight;
    private final GatewayMetrics metrics;

    public GatewayRequestProcessor(GatewayConfigStore configStore, List<GatewayFilter> filters,
                                   ResilientUpstreamExecutor executor, GatewayErrors errors,
                                   InFlightRequests inFlight, GatewayMetrics metrics) {
        this.configStore = configStore;
        this.errors = errors;
        this.inFlight = inFlight;
        this.metrics = metrics;
        this.chain = new FilterChain(filters, executor::execute, errors);
    }

    public CompletableFuture<GatewayResponse> process(GatewayRequest request) {
        GatewayConfigSnapshot snapshot = configStore.current();
        return execute(new RequestContext(request, snapshot));
    }

    public CompletableFuture<GatewayResponse> reject(GatewayErrorCode code, String method, String target, String traceId) {
        GatewayConfigSnapshot snapshot = configStore.current();
        URI parsed = null;
        try {
            parsed = target == null ? null : URI.create(target);
        } catch (IllegalArgumentException ignored) {
            // Never log an unparsed request target, which may contain credentials or control characters.
        }
        GatewayRequest request = new GatewayRequest(method == null ? "-" : method, parsed, Map.of(),
                new byte[0], "unknown", traceId);
        return execute(new RequestContext(request, code, snapshot));
    }

    public GatewayResponse error(GatewayErrorCode code, String traceId) {
        return errors.response(new RequestContext(new GatewayRequest("-", null, Map.of(),
                new byte[0], "unknown", traceId), configStore.current()), code);
    }

    /**
     * Single request boundary: the final response, however it was produced, receives the
     * rate-limit headers of the decision already made for this request. The context monitor
     * only guards settlement/cancellation ownership; completion and cancellation propagation
     * always execute outside the monitor.
     */
    private CompletableFuture<GatewayResponse> execute(RequestContext context) {
        InFlightRequests.Registration registration = inFlight.tryEnter();
        if (registration == null) {
            // Shutdown must not let a new request enter filters, executors or clients. The
            // terminal response still keeps the frozen access-log and request-metric contract.
            GatewayResponse response = errors.response(context, GatewayErrorCode.SERVICE_UNAVAILABLE);
            recordRequest(context, response, null, false);
            AccessLogFilter.logTerminal(context, response);
            return CompletableFuture.completedFuture(response);
        }
        try {
            CompletableFuture<GatewayResponse> output = executeTracked(context);
            registration.attach(output);
            output.whenComplete((response, failure) -> registration.close());
            return output;
        } catch (RuntimeException exception) {
            registration.close();
            throw exception;
        }
    }

    private CompletableFuture<GatewayResponse> executeTracked(RequestContext context) {
        CompletableFuture<GatewayResponse> stage = chain.execute(context);
        final class RequestFuture extends CompletableFuture<GatewayResponse> {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                synchronized (context) {
                    // Only the caller that moves the context ACTIVE -> CANCELLED owns the
                    // cancellation; repeats, settled requests and completed outputs report false.
                    if (isDone() || context.cancelled() || !context.claimCancel()) {
                        return false;
                    }
                }
                if (!stage.isDone()) {
                    stage.cancel(mayInterruptIfRunning);
                }
                finishCancel();
                return true;
            }

            boolean finishCancel() {
                return super.cancel(false);
            }
        }
        RequestFuture output = new RequestFuture();
        stage.whenComplete((response, failure) -> {
            boolean cancelOutcome;
            synchronized (context) {
                if (context.cancelled() || (failure != null && GatewayErrors.unwrap(failure) instanceof CancellationException)) {
                    context.claimCancel();
                    cancelOutcome = true;
                } else {
                    context.claimSettlement();
                    cancelOutcome = false;
                }
            }
            recordRequest(context, response, failure, cancelOutcome);
            if (cancelOutcome) {
                output.finishCancel();
            } else if (failure != null) {
                output.completeExceptionally(failure);
            } else {
                output.complete(withRateLimitHeaders(context, response));
            }
        });
        return output;
    }

    private void recordRequest(RequestContext context, GatewayResponse response, Throwable failure,
                               boolean cancelled) {
        try {
            String route = context.routeMatch() == null ? "unmatched"
                    : context.routeMatch().route().routeId();
            String method = context.request().method();
            String cohort = context.grayCohort().logValue();
            boolean fallback = context.grayFallback();
            if (cancelled) {
                metrics.request(route, method, "-", "CANCELLED", "cancelled", cohort, fallback,
                        context.elapsedNanos());
                return;
            }
            if (response == null) {
                String errorCode = context.errorCode() == null ? "INTERNAL_ERROR" : context.errorCode().name();
                metrics.request(route, method, Integer.toString(GatewayErrorCode.INTERNAL_ERROR.status()),
                        errorCode, "failure", cohort, fallback, context.elapsedNanos());
                return;
            }
            String outcome = response.status() < 400 ? "success" : "failure";
            String errorCode = context.errorCode() == null ? "none" : context.errorCode().name();
            metrics.request(route, method, Integer.toString(response.status()), errorCode, outcome,
                    cohort, fallback, context.elapsedNanos());
        } catch (RuntimeException ignored) {
            // A metric failure must never change the response already produced for this request.
        }
    }

    private static GatewayResponse withRateLimitHeaders(RequestContext context, GatewayResponse response) {
        Map<String, String> rateLimitHeaders = context.rateLimitResponseHeaders();
        if (rateLimitHeaders == null) {
            return response;
        }
        Map<String, List<String>> headers = new LinkedHashMap<>(response.headers());
        RateLimitHeaders.replaceIn(headers, rateLimitHeaders);
        return new GatewayResponse(response.status(), headers, response.body());
    }

    public static String traceId(String candidate) {
        return candidate != null && candidate.matches("[A-Za-z0-9_-]{1,64}")
                ? candidate : UUID.randomUUID().toString();
    }
}
