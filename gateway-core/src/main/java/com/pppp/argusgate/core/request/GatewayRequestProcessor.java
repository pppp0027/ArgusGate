package com.pppp.argusgate.core.request;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.FilterChain;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.invoker.UpstreamTargetResolver;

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
        return chain.execute(new RequestContext(request, snapshot));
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
        return chain.execute(new RequestContext(request, code, snapshot));
    }

    public GatewayResponse error(GatewayErrorCode code, String traceId) {
        return errors.response(new RequestContext(new GatewayRequest("-", null, Map.of(),
                new byte[0], "unknown", traceId), configStore.current()), code);
    }

    public static String traceId(String candidate) {
        return candidate != null && candidate.matches("[A-Za-z0-9_-]{1,64}")
                ? candidate : UUID.randomUUID().toString();
    }
}
