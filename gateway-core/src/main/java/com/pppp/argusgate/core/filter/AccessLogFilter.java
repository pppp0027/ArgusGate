package com.pppp.argusgate.core.filter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.management.AccessLogBuffer;
import com.pppp.argusgate.core.management.AccessLogEntry;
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

    private final AccessLogBuffer buffer;

    public AccessLogFilter() {
        this(null);
    }

    public AccessLogFilter(AccessLogBuffer buffer) {
        this.buffer = buffer;
    }

    @Override
    public CompletableFuture<GatewayResponse> filter(RequestContext context, Chain chain) {
        CompletableFuture<GatewayResponse> result = chain.next();
        result.whenComplete((response, failure) -> {
            if (response != null && response.stream() != null) {
                response.stream().completion().thenAccept(terminal -> write(context, response, terminal, false, buffer));
            } else {
                write(context, response, null, result.isCancelled(), buffer);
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
            write(context, response, null, false, null);
        } catch (RuntimeException ignored) {
            // The response has already been produced; logging must not change it.
        }
    }

    private static void write(RequestContext context, GatewayResponse response, StreamResult terminal,
                              boolean nonStreamCancelled, AccessLogBuffer buffer) {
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
            write(context, response, cancelled, outcome, "", buffer);
        } else {
            fields.thenAccept(llm -> write(context, response, cancelled, outcome, llm, buffer));
        }
    }

    private static String cancellationOutcome(RequestContext context, GatewayResponse response) {
        CancellationSource source = response != null && response.stream() != null
                ? response.stream().cancellationSource() : context.cancellationSource();
        return source.outcome();
    }

    private static void write(RequestContext context, GatewayResponse response, boolean cancelled,
                              String outcome, String llm, AccessLogBuffer buffer) {
        String traceId = safe(context.traceId());
        long configVersion = context.snapshot().version();
        String method = safe(context.request().method());
        String path = safe(context.request().path());
        String routeId = safe(context.routeMatch() == null ? null : context.routeMatch().route().routeId());
        String upstreamService = safe(context.upstreamService());
        String upstreamInstance = safe(context.upstreamInstance());
        int upstreamAttempts = context.upstreamAttempts();
        String circuitState = context.circuitState().logValue();
        String circuitOutcome = (cancelled && context.circuitState() != CircuitState.DISABLED
                ? CircuitOutcome.CANCELLED : context.circuitOutcome()).logValue();
        String status = response == null ? (context.llmRoute() ? "-" : "499")
                : response.stream() != null && !response.stream().committed() ? "-" : Integer.toString(response.status());
        long durationMs = context.elapsedMillis();
        String keyId = identityField(context, true);
        String owner = identityField(context, false);
        String errorCode = context.errorCode() == null ? "-" : context.errorCode().name();
        String authFailure = context.authFailure() == null ? "-" : context.authFailure().name().toLowerCase(Locale.ROOT);
        String rateLimitOutcome = context.rateLimitOutcome().name().toLowerCase(Locale.ROOT);
        String rateLimitDimension = context.rateLimitDimension() == null ? "-" : context.rateLimitDimension().name();
        String rateLimitRemaining = context.rateLimitRemaining() == null ? "-" : Long.toString(context.rateLimitRemaining());
        String grayCohort = context.grayCohort().logValue();
        String grayVersion = context.grayVersion() == null ? "-" : safe(context.grayVersion());
        boolean grayFallback = context.grayFallback();

        if (context.llmRoute() && llm.isEmpty()) {
            llm = " llmModel=- llmDeployment=none llmStream=false promptTokens=- completionTokens=-"
                    + " totalTokens=- costMicrounits=- quotaResult=unknown failover=false streamResult=none";
        }
        LOG.info(
                "access traceId={} configVersion={} method={} path={} routeId={} upstreamService={} upstreamInstance={} upstreamAttempts={} circuitState={} circuitOutcome={} status={} durationMs={} apiKeyId={} owner={} errorCode={} authFailure={} rateLimitOutcome={} rateLimitDimension={} rateLimitRemaining={} grayCohort={} grayVersion={} grayFallback={} outcome={}{}",
                traceId, configVersion, method, path, routeId, upstreamService, upstreamInstance, upstreamAttempts,
                circuitState, circuitOutcome, status, durationMs, safe(keyId), safe(owner), errorCode, authFailure,
                rateLimitOutcome, rateLimitDimension, rateLimitRemaining, grayCohort, grayVersion, grayFallback,
                outcome, llm);
        if (buffer != null) {
            try {
                buffer.record(new AccessLogEntry(
                        Instant.now(), traceId, configVersion, method, path, routeId,
                        upstreamService, upstreamInstance, upstreamAttempts, circuitState, circuitOutcome,
                        status, durationMs, redactKeyRef(keyId), errorCode, authFailure,
                        rateLimitOutcome, rateLimitDimension, rateLimitRemaining,
                        grayCohort, grayVersion, grayFallback, outcome,
                        context.llmRoute() ? parseLlmSummary(llm) : null));
            } catch (RuntimeException ignored) {
                // Buffering is best-effort and must never affect the decided response.
            }
        }
    }

    private static String identityField(RequestContext context, boolean keyId) {
        if (context.identity() == null || context.authFailure() != null) {
            return "-";
        }
        return keyId ? context.identity().keyId() : context.identity().owner();
    }

    private static String redactKeyRef(String keyId) {
        if ("-".equals(keyId) || keyId == null || keyId.isBlank()) {
            return "-";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("log:" + keyId).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException impossible) {
            return "redacted";
        }
    }

    private static AccessLogEntry.LlmSummary parseLlmSummary(String llm) {
        Map<String, String> values = new HashMap<>();
        if (llm != null && !llm.isBlank()) {
            for (String token : llm.trim().split("\\s+")) {
                int eq = token.indexOf('=');
                if (eq > 0 && eq < token.length() - 1) {
                    values.put(token.substring(0, eq), safe(token.substring(eq + 1)));
                }
            }
        }
        return new AccessLogEntry.LlmSummary(
                values.getOrDefault("llmModel", "-"),
                values.getOrDefault("llmDeployment", "none"),
                Boolean.parseBoolean(values.getOrDefault("llmStream", "false")),
                values.getOrDefault("promptTokens", "-"),
                values.getOrDefault("completionTokens", "-"),
                values.getOrDefault("totalTokens", "-"),
                values.getOrDefault("costMicrounits", "-"),
                values.getOrDefault("quotaResult", "unknown"),
                Boolean.parseBoolean(values.getOrDefault("failover", "false")),
                values.getOrDefault("streamResult", "none"),
                values.getOrDefault("providerStatus", "-"));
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
