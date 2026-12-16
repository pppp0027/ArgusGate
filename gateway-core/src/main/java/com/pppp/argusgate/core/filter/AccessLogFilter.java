package com.pppp.argusgate.core.filter;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.resilience.CircuitOutcome;
import com.pppp.argusgate.core.resilience.CircuitState;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.stream.CancellationSource;
import com.pppp.argusgate.core.stream.StreamResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AccessLogFilter implements GatewayFilter {

    private static final Logger LOG = LoggerFactory.getLogger(AccessLogFilter.class);

    @Override
    public CompletableFuture<GatewayResponse> filter(RequestContext context, Chain chain) {
        CompletableFuture<GatewayResponse> result = chain.next();
        result.whenComplete((response, failure) -> {
            if (response != null && response.stream() != null) {
                response.stream().completion().thenAccept(terminal -> write(context, response, terminal, false));
            } else {
                write(context, response, null, result.isCancelled());
            }
        });
        return result;
    }

    /**
     * Writes the same frozen line for a request that terminated before the filter chain, such as a
     * shutdown rejection. Logging is best-effort and must never alter the decided response.
     */
    public static void logTerminal(RequestContext context, GatewayResponse response) {
        try {
            write(context, response, null, false);
        } catch (RuntimeException ignored) {
            // The response has already been produced; logging must not change it.
        }
    }

    private static void write(RequestContext context, GatewayResponse response, StreamResult terminal,
                              boolean nonStreamCancelled) {
        boolean cancelled = terminal == StreamResult.CANCELLED || (terminal == null && nonStreamCancelled);
        String outcome;
        if (terminal != null) {
            outcome = switch (terminal) {
                case COMPLETED -> "success";
                case CANCELLED -> cancellationOutcome(context, response);
                default -> "failure";
            };
        } else if (cancelled) {
            outcome = context.cancellationSource().outcome();
        } else {
            outcome = response != null && response.status() < 400 ? "success" : "failure";
        }
        var fields = context.llmLogFields();
        if (fields == null) {
            write(context, response, cancelled, outcome, "");
        } else {
            fields.thenAccept(llm -> write(context, response, cancelled, outcome, llm));
        }
    }

    private static String cancellationOutcome(RequestContext context, GatewayResponse response) {
        CancellationSource source = response != null && response.stream() != null
                ? response.stream().cancellationSource() : context.cancellationSource();
        return source.outcome();
    }

    private static void write(RequestContext context, GatewayResponse response, boolean cancelled,
                              String outcome, String llm) {
        String status = response == null ? (context.llmRoute() ? "-" : "499")
                : response.stream() != null && !response.stream().committed() ? "-" : Integer.toString(response.status());
        if (context.llmRoute() && llm.isEmpty()) {
            llm = " llmModel=- llmDeployment=none llmStream=false promptTokens=- completionTokens=-"
                    + " totalTokens=- costMicrounits=- quotaResult=unknown failover=false streamResult=none";
        }
        LOG.info(
                "access traceId={} configVersion={} method={} path={} routeId={} upstreamService={} upstreamInstance={} upstreamAttempts={} circuitState={} circuitOutcome={} status={} durationMs={} apiKeyId={} owner={} errorCode={} authFailure={} rateLimitOutcome={} rateLimitDimension={} rateLimitRemaining={} grayCohort={} grayVersion={} grayFallback={} outcome={}{}",
                safe(context.traceId()), context.snapshot().version(), safe(context.request().method()),
                safe(context.request().path()),
                safe(context.routeMatch() == null ? null : context.routeMatch().route().routeId()),
                safe(context.upstreamService()), safe(context.upstreamInstance()), context.upstreamAttempts(),
                context.circuitState().logValue(),
                (cancelled && context.circuitState() != CircuitState.DISABLED
                        ? CircuitOutcome.CANCELLED : context.circuitOutcome()).logValue(),
                status, context.elapsedMillis(),
                safe(identityField(context, true)), safe(identityField(context, false)),
                context.errorCode() == null ? "-" : context.errorCode().name(),
                context.authFailure() == null ? "-" : context.authFailure().name().toLowerCase(Locale.ROOT),
                context.rateLimitOutcome().name().toLowerCase(Locale.ROOT),
                context.rateLimitDimension() == null ? "-" : context.rateLimitDimension().name(),
                context.rateLimitRemaining() == null ? "-" : context.rateLimitRemaining(),
                context.grayCohort().logValue(),
                context.grayVersion() == null ? "-" : safe(context.grayVersion()),
                context.grayFallback(), outcome, llm);
    }

    private static String identityField(RequestContext context, boolean keyId) {
        if (context.identity() == null || context.authFailure() != null) {
            return "-";
        }
        return keyId ? context.identity().keyId() : context.identity().owner();
    }

    /** Keeps every access-log value on one parseable line, including hostile request metadata. */
    private static String safe(String value) {
        if (value == null) {
            return "-";
        }
        StringBuilder sanitized = new StringBuilder(Math.min(value.length(), 512));
        int limit = Math.min(value.length(), 512);
        for (int index = 0; index < limit; index++) {
            char character = value.charAt(index);
            sanitized.append(Character.isWhitespace(character) || Character.isISOControl(character)
                    ? '_' : character);
        }
        return sanitized.length() == 0 ? "-" : sanitized.toString();
    }
}
