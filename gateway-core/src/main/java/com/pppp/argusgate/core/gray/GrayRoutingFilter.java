package com.pppp.argusgate.core.gray;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.route.GrayPolicy;

/**
 * Decides a gray cohort exactly once per logical request. It runs after authentication and rate
 * limiting, so rejected requests never consume candidate traffic. The split key value is used only
 * for hashing and is never stored in the request context, logs or metrics.
 */
public final class GrayRoutingFilter implements GatewayFilter {

    private static final int MAX_HEADER_VALUE_BYTES = 1024;

    private final GatewayMetrics metrics;

    public GrayRoutingFilter(GatewayMetrics metrics) {
        this.metrics = metrics == null ? GatewayMetrics.NOOP : metrics;
    }

    @Override
    public CompletableFuture<GatewayResponse> filter(RequestContext context, Chain chain) {
        if (context.routeMatch() != null) {
            var route = context.routeMatch().route();
            GrayPolicy policy = route.grayPolicy();
            if (policy != null) {
                Decision decision = decide(context, route.routeId(), policy);
                context.grayCohort(decision.cohort());
                record(route.routeId(), decision);
            }
        }
        return chain.next();
    }

    private Decision decide(RequestContext context, String routeId, GrayPolicy policy) {
        String value;
        switch (policy.key()) {
            case API_KEY_ID -> {
                if (context.identity() == null || context.identity().keyId() == null
                        || context.identity().keyId().isEmpty()) {
                    return new Decision(GrayCohort.BASELINE, GrayReason.IDENTITY_MISSING);
                }
                value = context.identity().keyId();
            }
            case OWNER -> {
                if (context.identity() == null || context.identity().owner() == null
                        || context.identity().owner().isEmpty()) {
                    return new Decision(GrayCohort.BASELINE, GrayReason.IDENTITY_MISSING);
                }
                value = context.identity().owner();
            }
            case HEADER -> {
                List<String> values = context.request().headerValues(policy.headerName());
                if (values.isEmpty()) {
                    return new Decision(GrayCohort.BASELINE, GrayReason.KEY_MISSING);
                }
                if (values.size() > 1) {
                    return new Decision(GrayCohort.BASELINE, GrayReason.HEADER_MULTIPLE);
                }
                value = values.get(0);
                if (value == null || value.isEmpty()) {
                    return new Decision(GrayCohort.BASELINE, GrayReason.KEY_MISSING);
                }
                if (value.length() > MAX_HEADER_VALUE_BYTES) {
                    return new Decision(GrayCohort.BASELINE, GrayReason.HEADER_TOO_LONG);
                }
                if (value.chars().anyMatch(ch -> ch > 0x7f)) {
                    byte[] bytes = context.request().headerOctets(value);
                    if (bytes.length > MAX_HEADER_VALUE_BYTES) {
                        return new Decision(GrayCohort.BASELINE, GrayReason.HEADER_TOO_LONG);
                    }
                    try {
                        value = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                    } catch (CharacterCodingException invalid) {
                        return new Decision(GrayCohort.BASELINE, GrayReason.KEY_INVALID);
                    }
                }
                if (value.codePoints().anyMatch(Character::isISOControl)) {
                    return new Decision(GrayCohort.BASELINE, GrayReason.KEY_INVALID);
                }
            }
            default -> throw new IllegalStateException("unsupported gray key");
        }
        int bucket = GrayBucket.bucket(routeId, policy.key(), value);
        return new Decision(bucket < policy.candidateBasisPoints()
                ? GrayCohort.CANDIDATE : GrayCohort.BASELINE, GrayReason.BUCKET);
    }

    private void record(String routeId, Decision decision) {
        try {
            metrics.grayDecision(routeId, decision.cohort().logValue(), decision.reason().logValue());
        } catch (RuntimeException ignored) {
            // Telemetry must not change the routing decision.
        }
    }

    private record Decision(GrayCohort cohort, GrayReason reason) {
    }
}
