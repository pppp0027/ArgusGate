package com.pppp.argusgate.core.invoker;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.route.RouteMatch;
import com.pppp.argusgate.core.stream.StreamResult;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;

public final class HttpUpstreamInvoker {

    private final HttpClient client;
    private final Duration responseTimeout;
    private final HttpHeaderPolicy headerPolicy;
    private final Duration sseIdleTimeout;

    public HttpUpstreamInvoker(HttpClient client, Duration responseTimeout, HttpHeaderPolicy headerPolicy) {
        this(client, responseTimeout, headerPolicy, Duration.ofMinutes(6));
    }

    public HttpUpstreamInvoker(HttpClient client, Duration responseTimeout, HttpHeaderPolicy headerPolicy,
                               Duration sseIdleTimeout) {
        this.sseIdleTimeout = sseIdleTimeout;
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
     * One upstream attempt with a per-attempt deadline. The deadline covers the first SSE bytes or the complete aggregate.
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
        headerPolicy.requestHeaders(request, identity, match.route().routeId())
                .forEach((name, values) -> values.forEach(value -> builder.header(name, value)));
        CompletableFuture<GatewayResponse> result = new CompletableFuture<>();
        var streaming = new AtomicReference<HttpSseBodySubscriber>();
        CompletableFuture<HttpResponse<byte[]>> exchange = client.sendAsync(builder.build(), info -> {
            int status = info.statusCode();
            String type = info.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
            if (status >= 200 && status < 300 && status != 204 && status != 205
                    && !"HEAD".equals(request.method()) && type.equalsIgnoreCase("text/event-stream")) {
                var body = new HttpSseBodySubscriber(sseIdleTimeout);
                streaming.set(body);
                if (result.isDone()) {
                    body.cancel();
                }
                return body;
            }
            return HttpResponse.BodySubscribers.ofByteArray();
        });
        exchange.whenComplete((response, error) -> {
            if (error != null) {
                result.completeExceptionally(error);
                return;
            }
            var headers = headerPolicy.responseHeaders(response.headers().map());
            var body = streaming.get();
            if (body == null || response.body() == null) {
                result.complete(new GatewayResponse(response.statusCode(), headers,
                        body == null ? response.body() : new byte[0]));
            } else {
                var stream = body.stream(response.body());
                if (!result.complete(new GatewayResponse(response.statusCode(), headers, new byte[0], stream))) {
                    stream.finish(StreamResult.CANCELLED);
                }
            }
        });
        result.orTimeout(attemptTimeout.toNanos(), TimeUnit.NANOSECONDS);
        result.whenComplete((response, error) -> {
            if (error != null) {
                exchange.cancel(true);
                var body = streaming.get();
                if (body != null) {
                    body.cancel();
                }
            }
        });
        return result;
    }
}
