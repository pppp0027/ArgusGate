package com.pppp.argusgate.core.error;

import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.config.GatewayConfigCapabilities;
import com.pppp.argusgate.core.config.GatewayConfigCompiler;
import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.ratelimit.RateLimitOutcome;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayErrorsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Map<String, String> DECISION_HEADERS = Map.of(
            "X-RateLimit-Limit", "10",
            "X-RateLimit-Remaining", "4",
            "X-RateLimit-Reset", "1234");

    private final GatewayErrors errors = new GatewayErrors(MAPPER);

    @Test
    void errorResponseAfterAnAllowedDecisionCarriesTheDecisionHeaders() {
        RequestContext context = allowedContext();

        GatewayResponse response = errors.response(context, GatewayErrorCode.BAD_GATEWAY);

        assertThat(response.status()).isEqualTo(502);
        assertThat(response.headers()).containsEntry("X-RateLimit-Limit", List.of("10"))
                .containsEntry("X-RateLimit-Remaining", List.of("4"))
                .containsEntry("X-RateLimit-Reset", List.of("1234"))
                .containsEntry("X-Trace-Id", List.of("trace"));
        assertThat(rateLimitHeaderCount(response)).isEqualTo(3);
    }

    @Test
    void mappedUpstreamFailureAfterAnAllowedDecisionCarriesTheDecisionHeaders() {
        RequestContext context = allowedContext();

        GatewayResponse response = errors.failure(context, new HttpConnectTimeoutException("test-only"), true);

        assertThat(response.status()).isEqualTo(502);
        assertThat(response.headers()).containsEntry("X-RateLimit-Limit", List.of("10"))
                .containsEntry("X-RateLimit-Remaining", List.of("4"))
                .containsEntry("X-RateLimit-Reset", List.of("1234"));
        assertThat(rateLimitHeaderCount(response)).isEqualTo(3);
    }

    @Test
    void errorHeadersArePreservedAndSameNamedRateLimitHeadersAreReplaced() {
        RequestContext context = allowedContext();
        GatewayException failure = new GatewayException(GatewayErrorCode.SERVICE_UNAVAILABLE, Map.of(
                "Retry-After", "7",
                "X-RateLimit-Limit", "999",
                "x-ratelimit-remaining", "999",
                "X-RATELIMIT-RESET", "1"));

        GatewayResponse response = errors.failure(context, failure, false);

        assertThat(response.status()).isEqualTo(503);
        assertThat(response.headers()).containsEntry("Retry-After", List.of("7"))
                .containsEntry("X-RateLimit-Limit", List.of("10"))
                .containsEntry("X-RateLimit-Remaining", List.of("4"))
                .containsEntry("X-RateLimit-Reset", List.of("1234"))
                .containsEntry("X-Trace-Id", List.of("trace"));
        assertThat(rateLimitHeaderCount(response)).isEqualTo(3);
    }

    @Test
    void contextsWithoutAnAllowedDecisionCarryNoRateLimitHeaders() {
        GatewayResponse unconfigured = errors.response(context(), GatewayErrorCode.BAD_GATEWAY);

        RequestContext degraded = context();
        degraded.rateLimitOutcome(RateLimitOutcome.DEGRADED);
        GatewayResponse unavailable = errors.failure(degraded,
                new GatewayException(GatewayErrorCode.RATE_LIMIT_UNAVAILABLE), false);

        assertThat(rateLimitHeaderCount(unconfigured)).isZero();
        assertThat(unconfigured.headers()).doesNotContainKeys("X-RateLimit-Limit", "X-RateLimit-Remaining",
                "X-RateLimit-Reset");
        assertThat(unavailable.status()).isEqualTo(503);
        assertThat(rateLimitHeaderCount(unavailable)).isZero();
    }

    private static RequestContext allowedContext() {
        RequestContext context = context();
        context.rateLimitOutcome(RateLimitOutcome.ALLOWED);
        context.rateLimitResponseHeaders(DECISION_HEADERS);
        return context;
    }

    private static RequestContext context() {
        Route route = new Route("demo", "/api/**", Set.of("GET"), URI.create("http://localhost:12345"),
                0, AuthPolicy.NONE, null);
        GatewayConfigSnapshot snapshot = new GatewayConfigCompiler(Clock.systemUTC(),
                new GatewayConfigCapabilities(false, false))
                .compile(new GatewayConfigCandidate(List.of(route), List.of()), 1);
        GatewayRequest request = new GatewayRequest("GET", URI.create("/api/echo"), Map.of(), new byte[0],
                "198.51.100.7", "trace");
        return new RequestContext(request, snapshot);
    }

    private static long rateLimitHeaderCount(GatewayResponse response) {
        return response.headers().keySet().stream()
                .filter(name -> name.toLowerCase(Locale.ROOT).startsWith("x-ratelimit-"))
                .count();
    }
}
