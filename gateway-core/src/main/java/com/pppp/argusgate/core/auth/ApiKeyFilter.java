package com.pppp.argusgate.core.auth;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.route.AuthPolicy;

public final class ApiKeyFilter implements GatewayFilter {

    @Override
    public CompletableFuture<GatewayResponse> filter(RequestContext context, Chain chain) {
        if (context.routeMatch().route().authPolicy() == AuthPolicy.NONE) {
            return chain.next();
        }
        ApiKeyAuthenticator.Result result = context.snapshot().authenticator().authenticate(
                credentials(context), context.routeMatch().route().routeId());
        context.identity(result.identity());
        context.allowedRoutes(result.allowedRoutes());
        context.authFailure(result.failure());
        if (result.failure() != null) {
            throw new GatewayException(result.failure() == ApiKeyAuthenticator.Failure.FORBIDDEN
                    ? GatewayErrorCode.FORBIDDEN : GatewayErrorCode.UNAUTHORIZED);
        }
        return chain.next();
    }

    private List<String> credentials(RequestContext context) {
        List<String> keys = context.request().headerValues("X-API-Key");
        if (!context.llmRoute()) {
            return keys;
        }
        List<String> authorization = context.request().headerValues("Authorization");
        if (authorization.isEmpty()) {
            return keys;
        }
        if (!keys.isEmpty() || authorization.size() != 1
                || !authorization.get(0).regionMatches(true, 0, "Bearer ", 0, 7)) {
            return List.of(""); // Authenticator classifies conflicting or malformed credentials as INVALID.
        }
        return List.of(authorization.get(0).substring(7));
    }
}
