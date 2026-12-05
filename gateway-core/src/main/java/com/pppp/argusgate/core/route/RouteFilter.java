package com.pppp.argusgate.core.route;

import java.net.URI;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;

public final class RouteFilter implements GatewayFilter {

    private final RouteTable routes;

    public RouteFilter(RouteTable routes) {
        this.routes = routes;
    }

    @Override
    public CompletableFuture<GatewayResponse> filter(RequestContext context, Chain chain) {
        if (context.rejection() != null) {
            throw new GatewayException(context.rejection());
        }
        URI target = context.request().target();
        if (context.request().method().equals("CONNECT") || target == null || target.isAbsolute()
                || target.getRawAuthority() != null || target.getRawFragment() != null
                || target.getRawPath() == null || !target.getRawPath().startsWith("/")) {
            throw new GatewayException(GatewayErrorCode.BAD_REQUEST);
        }
        context.routeMatch(routes.match(context.request().method(), target.getRawPath()));
        return chain.next();
    }
}
