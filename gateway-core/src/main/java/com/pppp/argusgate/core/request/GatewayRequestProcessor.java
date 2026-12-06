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
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.invoker.UpstreamTargetResolver;
import com.pppp.argusgate.core.ratelimit.RateLimitHeaders;

public final class GatewayRequestProcessor {

    private final GatewayConfigStore configStore;
    private final FilterChain chain;
    private final GatewayErrors errors;

    public GatewayRequestProcessor(GatewayConfigStore configStore, List<GatewayFilter> filters,
                                   HttpUpstreamInvoker invoker, GatewayErrors errors) {
        this(configStore, filters, invoker, errors, new UpstreamTargetResolver(null));
    }

    public GatewayRequestProcessor(GatewayConfigStore configStore, List<GatewayFilter> filters,
                                   HttpUpstreamInvoker invoker, GatewayErrors errors,
                                   UpstreamTargetResolver resolver) {
        this.configStore = configStore;
        this.errors = errors;
        this.chain = new FilterChain(filters,
                context -> invoker.invoke(context.routeMatch(), context.request(), context.identity(),
                        resolver.resolve(context.routeMatch().route(), context)), errors);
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
     * rate-limit headers of the decision already made for this request.
     */
    private CompletableFuture<GatewayResponse> execute(RequestContext context) {
        CompletableFuture<GatewayResponse> stage = chain.execute(context);
        CompletableFuture<GatewayResponse> output = new CompletableFuture<>();
        stage.whenComplete((response, failure) -> {
            if (failure != null) {
                if (GatewayErrors.unwrap(failure) instanceof CancellationException) {
                    output.cancel(false);
                } else {
                    output.completeExceptionally(failure);
                }
                return;
            }
            output.complete(withRateLimitHeaders(context, response));
        });
        output.whenComplete((response, failure) -> {
            if (output.isCancelled() && !stage.isDone()) {
                stage.cancel(true);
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
