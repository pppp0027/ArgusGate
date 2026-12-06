package com.pppp.argusgate.core.filter;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.resilience.CircuitOutcome;
import com.pppp.argusgate.core.resilience.CircuitState;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AccessLogFilter implements GatewayFilter {

    private static final Logger LOG = LoggerFactory.getLogger(AccessLogFilter.class);

    @Override
    public CompletableFuture<GatewayResponse> filter(RequestContext context, Chain chain) {
        CompletableFuture<GatewayResponse> result = chain.next();
        result.whenComplete((response, failure) -> LOG.info(
                "access traceId={} configVersion={} method={} path={} routeId={} upstreamService={} upstreamInstance={} upstreamAttempts={} circuitState={} circuitOutcome={} status={} durationMs={} apiKeyId={} owner={} errorCode={} authFailure={} rateLimitOutcome={} rateLimitDimension={} rateLimitRemaining={}",
                context.traceId(), context.snapshot().version(), context.request().method(), context.request().path(),
                context.routeMatch() == null ? "-" : context.routeMatch().route().routeId(),
                context.upstreamService(), context.upstreamInstance(), context.upstreamAttempts(),
                context.circuitState().logValue(),
                (result.isCancelled() && context.circuitState() != CircuitState.DISABLED
                        ? CircuitOutcome.CANCELLED : context.circuitOutcome()).logValue(),
                response == null ? 499 : response.status(), context.elapsedMillis(),
                identityField(context, true), identityField(context, false),
                context.errorCode() == null ? "-" : context.errorCode().name(),
                context.authFailure() == null ? "-" : context.authFailure().name().toLowerCase(Locale.ROOT),
                context.rateLimitOutcome().name().toLowerCase(Locale.ROOT),
                context.rateLimitDimension() == null ? "-" : context.rateLimitDimension().name(),
                context.rateLimitRemaining() == null ? "-" : context.rateLimitRemaining()));
        return result;
    }

    private String identityField(RequestContext context, boolean keyId) {
        if (context.identity() == null || context.authFailure() != null) {
            return "-";
        }
        return keyId ? context.identity().keyId() : context.identity().owner();
    }
}
