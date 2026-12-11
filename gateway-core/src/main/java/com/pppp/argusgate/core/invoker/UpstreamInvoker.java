package com.pppp.argusgate.core.invoker;

import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;

/** Protocol boundary: validate once, then dispatch isolated attempts without owning resilience. */
public interface UpstreamInvoker {
    PreparedCall prepare(RequestContext context);

    interface PreparedCall {
        /**
         * started must be claimed immediately before dispatch; false forbids contacting the provider.
         * The timing carries both the route-fixed attempt timeout and this attempt's remaining
         * budget so adapters can keep cache identity stable while deadlines stay budget-bounded.
         */
        CompletableFuture<GatewayResponse> invoke(ResolvedTarget target, AttemptTiming timing,
                                                 BooleanSupplier started);
        default boolean retryAllowed() { return true; }
    }

    static UpstreamInvoker routing(UpstreamInvoker http, UpstreamInvoker dubbo) {
        return context -> {
            if (context.routeMatch().route().target() instanceof com.pppp.argusgate.model.route.UpstreamTarget.Dubbo) {
                if (dubbo == null) {
                    throw new com.pppp.argusgate.core.error.GatewayException(
                            com.pppp.argusgate.core.error.GatewayErrorCode.SERVICE_UNAVAILABLE);
                }
                return dubbo.prepare(context);
            }
            return http.prepare(context);
        };
    }

    static UpstreamInvoker http(HttpUpstreamInvoker http) {
        return context -> (target, timing, started) -> {
            if (!started.getAsBoolean()) {
                return CompletableFuture.failedFuture(new java.util.concurrent.CancellationException());
            }
            return http.invoke(context.routeMatch(), context.request(), context.identity(), target.base(),
                    timing.effectiveTimeout());
        };
    }
}
