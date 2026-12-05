package com.pppp.argusgate.core.auth;

import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.route.AuthPolicy;

public final class ApiKeyFilter implements GatewayFilter {

    private final ApiKeyAuthenticator authenticator;

    public ApiKeyFilter(ApiKeyAuthenticator authenticator) {
        this.authenticator = authenticator;
    }

    @Override
    public CompletableFuture<GatewayResponse> filter(RequestContext context, Chain chain) {
        if (context.routeMatch().route().authPolicy() == AuthPolicy.NONE) {
            return chain.next();
        }
        ApiKeyAuthenticator.Result result = authenticator.authenticate(
                context.request().headerValues("X-API-Key"), context.routeMatch().route().routeId());
        context.identity(result.identity());
        context.authFailure(result.failure());
        if (result.failure() != null) {
            throw new GatewayException(result.failure() == ApiKeyAuthenticator.Failure.FORBIDDEN
                    ? GatewayErrorCode.FORBIDDEN : GatewayErrorCode.UNAUTHORIZED);
        }
        return chain.next();
    }
}
