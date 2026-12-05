package com.pppp.argusgate.core.filter;

import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;

@FunctionalInterface
public interface GatewayFilter {

    CompletableFuture<GatewayResponse> filter(RequestContext context, Chain chain);

    @FunctionalInterface
    interface Chain {
        CompletableFuture<GatewayResponse> next();
    }
}
