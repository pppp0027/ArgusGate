package com.pppp.argusgate.core.request;

import com.pppp.argusgate.core.auth.ApiKeyAuthenticator;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.route.RouteMatch;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;

public final class RequestContext {

    private final GatewayRequest request;
    private final GatewayErrorCode rejection;
    private final long startedNanos = System.nanoTime();
    private RouteMatch routeMatch;
    private ApiKeyIdentity identity;
    private GatewayErrorCode errorCode;
    private ApiKeyAuthenticator.Failure authFailure;

    public RequestContext(GatewayRequest request) {
        this(request, null);
    }

    public RequestContext(GatewayRequest request, GatewayErrorCode rejection) {
        this.request = request;
        this.rejection = rejection;
    }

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
}
