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
import com.pppp.argusgate.core.filter.FilterChain;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.invoker.ResilientUpstreamExecutor;
import com.pppp.argusgate.core.ratelimit.RateLimitHeaders;

public final class GatewayRequestProcessor {

    private final GatewayConfigStore configStore;
    private final FilterChain chain;
    private final GatewayErrors errors;

    public GatewayRequestProcessor(GatewayConfigStore configStore, List<GatewayFilter> filters,
                                   ResilientUpstreamExecutor executor, GatewayErrors errors) {
        this.configStore = configStore;
        this.errors = errors;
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
