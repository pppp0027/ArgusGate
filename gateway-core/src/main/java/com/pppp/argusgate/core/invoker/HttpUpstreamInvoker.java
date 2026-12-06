package com.pppp.argusgate.core.invoker;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.route.RouteMatch;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;

public final class HttpUpstreamInvoker {

    private final HttpClient client;
    private final Duration responseTimeout;
    private final HttpHeaderPolicy headerPolicy;

    public HttpUpstreamInvoker(HttpClient client, Duration responseTimeout, HttpHeaderPolicy headerPolicy) {
        this.client = client;
        this.responseTimeout = responseTimeout;
        this.headerPolicy = headerPolicy;
    }

    public CompletableFuture<GatewayResponse> invoke(RouteMatch match, GatewayRequest request, ApiKeyIdentity identity) {
        return invoke(match, request, identity, match.route().upstreamUri());
    }

    public CompletableFuture<GatewayResponse> invoke(RouteMatch match, GatewayRequest request,
                                                     ApiKeyIdentity identity, URI base) {
        return invoke(match, request, identity, base, responseTimeout);
    }

    /**
     * One upstream attempt with a per-attempt deadline. The deadline covers the complete response
     * body, not only the response headers.
     */
    public CompletableFuture<GatewayResponse> invoke(RouteMatch match, GatewayRequest request,
                                                     ApiKeyIdentity identity, URI base,
                                                     Duration attemptTimeout) {
        if (attemptTimeout == null || attemptTimeout.isNegative() || attemptTimeout.isZero()) {
            throw new IllegalArgumentException("attempt timeout must be positive");
        }
        String basePath = base.getRawPath() == null ? "" : base.getRawPath();
        if (basePath.endsWith("/")) {
            basePath = basePath.substring(0, basePath.length() - 1);
        }
        String query = request.target().getRawQuery();
        URI target = URI.create(base.getScheme() + "://" + base.getRawAuthority() + basePath + match.path()
                + (query == null ? "" : "?" + query));
        HttpRequest.Builder builder = HttpRequest.newBuilder(target).timeout(attemptTimeout)
                .method(request.method(), request.body().length == 0
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(request.body()));
        headerPolicy.requestHeaders(request, identity).forEach((name, values) -> values.forEach(value -> builder.header(name, value)));
        CompletableFuture<HttpResponse<byte[]>> exchange = client.sendAsync(
                builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        CompletableFuture<GatewayResponse> result = new CompletableFuture<>();
        exchange.whenComplete((response, error) -> {
            if (error != null) {
                result.completeExceptionally(error);
            } else {
                result.complete(new GatewayResponse(response.statusCode(),
                        headerPolicy.responseHeaders(response.headers().map()), response.body()));
            }
        });
        // The full-body deadline also covers peers that send headers then stall mid-body.
        result.orTimeout(attemptTimeout.toNanos(), TimeUnit.NANOSECONDS);
        result.whenComplete((response, error) -> {
            if (error != null) {
                exchange.cancel(true);
            }
        });
        return result;
    }
}
