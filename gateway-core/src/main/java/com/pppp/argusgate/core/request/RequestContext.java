package com.pppp.argusgate.core.request;

import java.util.Map;
import java.util.Objects;

import com.pppp.argusgate.core.auth.ApiKeyAuthenticator;
import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.ratelimit.RateLimitOutcome;
import com.pppp.argusgate.core.route.RouteMatch;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;
import com.pppp.argusgate.model.route.RateLimitDimension;

public final class RequestContext {

    private final GatewayRequest request;
    private final GatewayErrorCode rejection;
    private final long startedNanos = System.nanoTime();
    private RouteMatch routeMatch;
    private ApiKeyIdentity identity;
    private GatewayErrorCode errorCode;
    private ApiKeyAuthenticator.Failure authFailure;
    private String upstreamService;
    private String upstreamInstance;
    private RateLimitOutcome rateLimitOutcome = RateLimitOutcome.NOT_APPLICABLE;
    private RateLimitDimension rateLimitDimension;
    private Long rateLimitRemaining;
    private Map<String, String> rateLimitResponseHeaders;

    private final GatewayConfigSnapshot snapshot;

    public RequestContext(GatewayRequest request, GatewayConfigSnapshot snapshot) {
        this(request, null, snapshot);
    }

    public RequestContext(GatewayRequest request, GatewayErrorCode rejection, GatewayConfigSnapshot snapshot) {
        this.request = request;
        this.rejection = rejection;
        this.snapshot = Objects.requireNonNull(snapshot);
    }

    public GatewayConfigSnapshot snapshot() { return snapshot; }
    public GatewayRequest request() { return request; }
    public String traceId() { return request.traceId(); }
    public GatewayErrorCode rejection() { return rejection; }
    public long elapsedMillis() { return (System.nanoTime() - startedNanos) / 1_000_000; }
    public RouteMatch routeMatch() { return routeMatch; }
    public void routeMatch(RouteMatch routeMatch) { this.routeMatch = routeMatch; }
    public ApiKeyIdentity identity() { return identity; }
    public void identity(ApiKeyIdentity identity) { this.identity = identity; }
    public GatewayErrorCode errorCode() { return errorCode; }
    public void errorCode(GatewayErrorCode errorCode) { this.errorCode = errorCode; }
    public ApiKeyAuthenticator.Failure authFailure() { return authFailure; }
    public void authFailure(ApiKeyAuthenticator.Failure authFailure) { this.authFailure = authFailure; }
    public String upstreamService() { return upstreamService == null ? "-" : upstreamService; }
    public void upstreamService(String service) { upstreamService = service; }
    public String upstreamInstance() { return upstreamInstance == null ? "-" : upstreamInstance; }
    public void upstreamInstance(String instanceId) { upstreamInstance = instanceId; }
    public RateLimitOutcome rateLimitOutcome() { return rateLimitOutcome; }
    public void rateLimitOutcome(RateLimitOutcome outcome) { rateLimitOutcome = outcome; }
    public RateLimitDimension rateLimitDimension() { return rateLimitDimension; }
    public void rateLimitDimension(RateLimitDimension dimension) { rateLimitDimension = dimension; }
    public Long rateLimitRemaining() { return rateLimitRemaining; }
    public void rateLimitRemaining(Long remaining) { rateLimitRemaining = remaining; }
    public Map<String, String> rateLimitResponseHeaders() { return rateLimitResponseHeaders; }
    public void rateLimitResponseHeaders(Map<String, String> headers) {
        rateLimitResponseHeaders = headers == null ? null : Map.copyOf(headers);
    }
}
