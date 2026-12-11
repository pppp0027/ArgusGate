package com.pppp.argusgate.core.ratelimit;

import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.core.config.GatewayConfigCompiler;
import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.filter.FilterChain;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.route.RouteMatch;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitFilterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final RateLimitPolicy POLICY = new RateLimitPolicy(10, 1, Duration.ofSeconds(1),
            RateLimitDimension.OWNER);

    @Test
    void routeWithoutPolicyBypassesTheCheckerAndAddsNoHeaders() {
        RequestContext context = context(null);
        AtomicInteger checks = new AtomicInteger();
        AtomicInteger terminal = new AtomicInteger();
        RateLimitChecker checker = (routeId, policy, value) -> {
            checks.incrementAndGet();
            return CompletableFuture.completedFuture(new RateLimitDecision(true, 1, 0, 1));
        };

        GatewayResponse response = execute(new RateLimitFilter(checker, true, RateLimitFailureMode.FAIL_OPEN, GatewayMetrics.NOOP),
                context, terminal, new GatewayResponse(200, Map.of(), new byte[0])).join();

        assertThat(response.status()).isEqualTo(200);
        assertThat(checks).hasValue(0);
        assertThat(terminal).hasValue(1);
        assertThat(response.headers()).doesNotContainKeys("X-RateLimit-Limit", "X-RateLimit-Remaining",
                "X-RateLimit-Reset");
        assertThat(context.rateLimitOutcome()).isEqualTo(RateLimitOutcome.NOT_APPLICABLE);
        assertThat(context.rateLimitDimension()).isNull();
        assertThat(context.rateLimitRemaining()).isNull();
    }

    @Test
    void allowedRequestSetsStateAndReplacesDownstreamRateLimitHeaders() {
        RequestContext context = context(POLICY);
        AtomicInteger terminal = new AtomicInteger();
        Map<String, List<String>> downstreamHeaders = new LinkedHashMap<>();
        downstreamHeaders.put("X-RateLimit-Limit", List.of("999"));
        downstreamHeaders.put("x-ratelimit-remaining", List.of("999"));
        downstreamHeaders.put("X-RATELIMIT-RESET", List.of("1"));
        downstreamHeaders.put("X-Upstream", List.of("yes"));
        RateLimitChecker checker = (routeId, policy, value) -> {
            assertThat(routeId).isEqualTo("demo");
            assertThat(value).isEqualTo("owner-a");
            return CompletableFuture.completedFuture(new RateLimitDecision(true, 4, 0, 1234));
        };

        GatewayResponse response = execute(new RateLimitFilter(checker, true, RateLimitFailureMode.FAIL_OPEN, GatewayMetrics.NOOP),
                context, terminal, new GatewayResponse(200, downstreamHeaders, new byte[0])).join();

        assertThat(response.status()).isEqualTo(200);
        assertThat(terminal).hasValue(1);
        assertThat(response.headers()).containsEntry("X-RateLimit-Limit", List.of("10"))
                .containsEntry("X-RateLimit-Remaining", List.of("4"))
                .containsEntry("X-RateLimit-Reset", List.of("1234"))
                .containsEntry("X-Upstream", List.of("yes"));
        assertThat(response.headers().keySet().stream()
                .filter(name -> name.equalsIgnoreCase("x-ratelimit-limit")
                        || name.equalsIgnoreCase("x-ratelimit-remaining")
                        || name.equalsIgnoreCase("x-ratelimit-reset")))
                .hasSize(3);
        assertThat(context.rateLimitOutcome()).isEqualTo(RateLimitOutcome.ALLOWED);
        assertThat(context.rateLimitDimension()).isEqualTo(RateLimitDimension.OWNER);
        assertThat(context.rateLimitRemaining()).isEqualTo(4);
        assertThat(context.rateLimitResponseHeaders())
                .containsEntry("X-RateLimit-Limit", "10")
                .containsEntry("X-RateLimit-Remaining", "4")
                .containsEntry("X-RateLimit-Reset", "1234");
    }

    @Test
    void asynchronousTerminalFailureAfterAllowedStillCarriesRateLimitHeaders() {
        RequestContext context = context(POLICY);
        RateLimitFilter filter = new RateLimitFilter(allowedChecker(), true, RateLimitFailureMode.FAIL_OPEN, GatewayMetrics.NOOP);

        GatewayResponse response = executeWithTerminal(filter, context,
                () -> CompletableFuture.failedFuture(new HttpConnectTimeoutException("test-only-private"))).join();

        assertThat(response.status()).isEqualTo(502);
        assertThat(errorCode(response)).isEqualTo("BAD_GATEWAY");
        assertThat(response.headers()).containsEntry("X-RateLimit-Limit", List.of("10"))
                .containsEntry("X-RateLimit-Remaining", List.of("4"))
                .containsEntry("X-RateLimit-Reset", List.of("1234"))
                .containsEntry("X-Trace-Id", List.of("trace"));
        assertThat(rateLimitHeaderCount(response)).isEqualTo(3);
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).doesNotContain("test-only-private");
        assertThat(context.rateLimitOutcome()).isEqualTo(RateLimitOutcome.ALLOWED);
    }

    @Test
    void asynchronousTerminalTimeoutAfterAllowedStillCarriesRateLimitHeaders() {
        RequestContext context = context(POLICY);
        RateLimitFilter filter = new RateLimitFilter(allowedChecker(), true, RateLimitFailureMode.FAIL_OPEN, GatewayMetrics.NOOP);

        GatewayResponse response = executeWithTerminal(filter, context,
                () -> CompletableFuture.failedFuture(new HttpTimeoutException("test-only-private"))).join();

        assertThat(response.status()).isEqualTo(504);
        assertThat(errorCode(response)).isEqualTo("GATEWAY_TIMEOUT");
        assertThat(response.headers()).containsEntry("X-RateLimit-Limit", List.of("10"))
                .containsEntry("X-RateLimit-Remaining", List.of("4"))
                .containsEntry("X-RateLimit-Reset", List.of("1234"))
                .containsEntry("X-Trace-Id", List.of("trace"));
        assertThat(rateLimitHeaderCount(response)).isEqualTo(3);
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).doesNotContain("test-only-private");
    }

    @Test
    void synchronousTerminalGatewayExceptionAfterAllowedStillCarriesRateLimitHeaders() {
        RequestContext context = context(POLICY);
        RateLimitFilter filter = new RateLimitFilter(allowedChecker(), true, RateLimitFailureMode.FAIL_OPEN, GatewayMetrics.NOOP);

        GatewayResponse response = executeWithTerminal(filter, context,
                () -> { throw new GatewayException(GatewayErrorCode.INTERNAL_ERROR); }).join();

        assertThat(response.status()).isEqualTo(500);
        assertThat(errorCode(response)).isEqualTo("INTERNAL_ERROR");
        assertThat(response.headers()).containsEntry("X-RateLimit-Limit", List.of("10"))
                .containsEntry("X-RateLimit-Remaining", List.of("4"))
                .containsEntry("X-RateLimit-Reset", List.of("1234"))
                .containsEntry("X-Trace-Id", List.of("trace"));
        assertThat(rateLimitHeaderCount(response)).isEqualTo(3);
        assertThat(context.rateLimitOutcome()).isEqualTo(RateLimitOutcome.ALLOWED);
    }

    @Test
    void terminalErrorHeadersArePreservedWhileRateLimitHeadersAreReplacedWithoutDuplicates() {
        RequestContext context = context(POLICY);
        RateLimitFilter filter = new RateLimitFilter(allowedChecker(), true, RateLimitFailureMode.FAIL_OPEN, GatewayMetrics.NOOP);
        GatewayException failure = new GatewayException(GatewayErrorCode.SERVICE_UNAVAILABLE, Map.of(
                "Retry-After", "7",
                "X-RateLimit-Limit", "999",
                "x-ratelimit-remaining", "999",
                "X-RATELIMIT-RESET", "1"));

        GatewayResponse response = executeWithTerminal(filter, context,
                () -> { throw failure; }).join();

        assertThat(response.status()).isEqualTo(503);
        assertThat(response.headers()).containsEntry("Retry-After", List.of("7"))
                .containsEntry("X-RateLimit-Limit", List.of("10"))
                .containsEntry("X-RateLimit-Remaining", List.of("4"))
                .containsEntry("X-RateLimit-Reset", List.of("1234"))
                .containsEntry("X-Trace-Id", List.of("trace"));
        assertThat(rateLimitHeaderCount(response)).isEqualTo(3);
    }

    @Test
    void rejectedRequestReturns429WithHeadersAndNeverCallsTheTerminal() {
        RequestContext context = context(POLICY);
        AtomicInteger terminal = new AtomicInteger();
        RateLimitChecker checker = (routeId, policy, value) -> CompletableFuture.completedFuture(
                new RateLimitDecision(false, 0, 2500, 1300));

        GatewayResponse response = execute(new RateLimitFilter(checker, true, RateLimitFailureMode.FAIL_CLOSED, GatewayMetrics.NOOP),
                context, terminal, new GatewayResponse(200, Map.of(), new byte[0])).join();

        assertThat(response.status()).isEqualTo(429);
        assertThat(terminal).hasValue(0);
        assertThat(response.headers()).containsEntry("X-RateLimit-Limit", List.of("10"))
                .containsEntry("X-RateLimit-Remaining", List.of("0"))
                .containsEntry("X-RateLimit-Reset", List.of("1300"))
                .containsEntry("Retry-After", List.of("3"))
                .containsEntry("X-Trace-Id", List.of("trace"));
        assertThat(errorCode(response)).isEqualTo("RATE_LIMITED");
        assertThat(context.rateLimitOutcome()).isEqualTo(RateLimitOutcome.REJECTED);
        assertThat(context.rateLimitDimension()).isEqualTo(RateLimitDimension.OWNER);
        assertThat(context.rateLimitRemaining()).isZero();
        assertThat(context.rateLimitResponseHeaders())
                .containsEntry("X-RateLimit-Limit", "10")
                .containsEntry("X-RateLimit-Remaining", "0")
                .containsEntry("X-RateLimit-Reset", "1300")
                .doesNotContainKey("Retry-After");
        assertThat(context.errorCode()).isEqualTo(GatewayErrorCode.RATE_LIMITED);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 1, 999, 1000, 1001, 2500})
    void retryAfterRoundsUpAndHasAMinimumOfOneSecond(long retryAfterMillis) {
        RequestContext context = context(POLICY);
        RateLimitChecker checker = (routeId, policy, value) -> CompletableFuture.completedFuture(
                new RateLimitDecision(false, 0, retryAfterMillis, 1300));
        GatewayResponse response = execute(new RateLimitFilter(checker, true, RateLimitFailureMode.FAIL_OPEN, GatewayMetrics.NOOP),
                context, new AtomicInteger(), new GatewayResponse(200, Map.of(), new byte[0])).join();

        assertThat(response.headers().get("Retry-After"))
                .containsExactly(Long.toString(Math.max(1, (retryAfterMillis + 999) / 1000)));
    }

    @Test
    void asynchronousRedisFailureFollowsFailOpenWithoutFakeHeadersOrRemainingCount() {
        RequestContext context = context(POLICY);
        AtomicInteger terminal = new AtomicInteger();
        RateLimitChecker checker = (routeId, policy, value) -> CompletableFuture.failedFuture(
                new RateLimitUnavailableException("test-only-private-address"));
        GatewayResponse response = execute(new RateLimitFilter(checker, true, RateLimitFailureMode.FAIL_OPEN, GatewayMetrics.NOOP),
                context, terminal, new GatewayResponse(200, Map.of(), new byte[0])).join();

        assertThat(response.status()).isEqualTo(200);
        assertThat(terminal).hasValue(1);
        assertThat(response.headers()).doesNotContainKeys("X-RateLimit-Limit", "X-RateLimit-Remaining",
                "X-RateLimit-Reset");
        assertThat(new String(response.body(), java.nio.charset.StandardCharsets.UTF_8))
                .doesNotContain("test-only-private-address");
        assertThat(context.rateLimitOutcome()).isEqualTo(RateLimitOutcome.DEGRADED);
        assertThat(context.rateLimitDimension()).isEqualTo(RateLimitDimension.OWNER);
        assertThat(context.rateLimitRemaining()).isNull();
        assertThat(context.errorCode()).isNull();
    }

    @Test
    void asynchronousRedisFailureFollowsFailClosedWith503AndNoUpstreamCall() {
        RequestContext context = context(POLICY);
        AtomicInteger terminal = new AtomicInteger();
        RateLimitChecker checker = (routeId, policy, value) -> CompletableFuture.failedFuture(
                new RateLimitUnavailableException("test-only-private-address"));
        GatewayResponse response = execute(new RateLimitFilter(checker, true, RateLimitFailureMode.FAIL_CLOSED, GatewayMetrics.NOOP),
                context, terminal, new GatewayResponse(200, Map.of(), new byte[0])).join();

        assertThat(response.status()).isEqualTo(503);
        assertThat(errorCode(response)).isEqualTo("RATE_LIMIT_UNAVAILABLE");
        assertThat(terminal).hasValue(0);
        assertThat(response.headers()).doesNotContainKeys("X-RateLimit-Limit", "X-RateLimit-Remaining",
                "X-RateLimit-Reset");
        assertThat(context.rateLimitOutcome()).isEqualTo(RateLimitOutcome.DEGRADED);
        assertThat(context.rateLimitDimension()).isEqualTo(RateLimitDimension.OWNER);
        assertThat(context.rateLimitRemaining()).isNull();
        assertThat(context.errorCode()).isEqualTo(GatewayErrorCode.RATE_LIMIT_UNAVAILABLE);
    }

    @Test
    void synchronousCheckerFailureIsHandledLikeAnAsynchronousFailure() {
        for (RateLimitFailureMode mode : RateLimitFailureMode.values()) {
            RequestContext context = context(POLICY);
            AtomicInteger terminal = new AtomicInteger();
            RateLimitChecker checker = (routeId, policy, value) -> {
                throw new IllegalStateException("test-only-private-address");
            };
            GatewayResponse response = execute(new RateLimitFilter(checker, true, mode, GatewayMetrics.NOOP), context, terminal,
                    new GatewayResponse(200, Map.of(), new byte[0])).join();

            assertThat(response.status()).isEqualTo(mode == RateLimitFailureMode.FAIL_OPEN ? 200 : 503);
            assertThat(terminal).hasValue(mode == RateLimitFailureMode.FAIL_OPEN ? 1 : 0);
            assertThat(context.rateLimitOutcome()).isEqualTo(RateLimitOutcome.DEGRADED);
            assertThat(context.rateLimitDimension()).isEqualTo(RateLimitDimension.OWNER);
            assertThat(context.rateLimitRemaining()).isNull();
        }
    }

    @Test
    void disabledRedisFailsClosedWithoutCallingTheCheckerForAConfiguredPolicy() {
        RequestContext context = context(POLICY);
        AtomicInteger checks = new AtomicInteger();
        AtomicInteger terminal = new AtomicInteger();
        RateLimitChecker checker = (routeId, policy, value) -> {
            checks.incrementAndGet();
            return CompletableFuture.completedFuture(new RateLimitDecision(true, 1, 0, 1));
        };

        GatewayResponse response = execute(new RateLimitFilter(checker, false, RateLimitFailureMode.FAIL_OPEN, GatewayMetrics.NOOP),
                context, terminal, new GatewayResponse(200, Map.of(), new byte[0])).join();

        assertThat(response.status()).isEqualTo(503);
        assertThat(errorCode(response)).isEqualTo("RATE_LIMIT_UNAVAILABLE");
        assertThat(checks).hasValue(0);
        assertThat(terminal).hasValue(0);
        assertThat(context.rateLimitOutcome()).isEqualTo(RateLimitOutcome.DEGRADED);
        assertThat(context.rateLimitDimension()).isEqualTo(RateLimitDimension.OWNER);
    }

    @Test
    void cancellationPropagatesToThePendingCheckerFuture() {
        RequestContext context = context(POLICY);
        CompletableFuture<RateLimitDecision> pending = new CompletableFuture<>();
        RateLimitFilter filter = new RateLimitFilter((routeId, policy, value) -> pending, true,
                RateLimitFailureMode.FAIL_OPEN, GatewayMetrics.NOOP);
        AtomicInteger terminal = new AtomicInteger();

        CompletableFuture<GatewayResponse> output = filter.filter(context, () -> {
            terminal.incrementAndGet();
            return CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0]));
        });
        assertThat(output.isDone()).isFalse();
        output.cancel(true);

        assertThat(pending).isCancelled();
        assertThat(terminal).hasValue(0);
    }

    @Test
    void identityResolutionFailureDoesNotCallTheCheckerAndUsesInternalError() {
        RequestContext context = context(new RateLimitPolicy(5, 1, Duration.ofSeconds(1),
                RateLimitDimension.API_KEY));
        context.identity(null);
        AtomicInteger checks = new AtomicInteger();
        RateLimitChecker checker = (routeId, policy, value) -> {
            checks.incrementAndGet();
            return CompletableFuture.completedFuture(new RateLimitDecision(true, 1, 0, 1));
        };

        GatewayResponse response = execute(new RateLimitFilter(checker, true, RateLimitFailureMode.FAIL_OPEN, GatewayMetrics.NOOP),
                context, new AtomicInteger(), new GatewayResponse(200, Map.of(), new byte[0])).join();

        assertThat(response.status()).isEqualTo(500);
        assertThat(errorCode(response)).isEqualTo("INTERNAL_ERROR");
        assertThat(checks).hasValue(0);
    }

    private static CompletableFuture<GatewayResponse> execute(RateLimitFilter filter, RequestContext context,
                                                              AtomicInteger terminal,
                                                              GatewayResponse terminalResponse) {
        FilterChain chain = new FilterChain(List.of(filter), ignored -> {
            terminal.incrementAndGet();
            return CompletableFuture.completedFuture(terminalResponse);
        }, new GatewayErrors(MAPPER));
        return chain.execute(context);
    }

    private static CompletableFuture<GatewayResponse> executeWithTerminal(RateLimitFilter filter, RequestContext context,
                                                                          Supplier<CompletableFuture<GatewayResponse>> terminal) {
        FilterChain chain = new FilterChain(List.of(filter), ignored -> terminal.get(), new GatewayErrors(MAPPER));
        return chain.execute(context);
    }

    private static RateLimitChecker allowedChecker() {
        return (routeId, policy, value) -> CompletableFuture.completedFuture(new RateLimitDecision(true, 4, 0, 1234));
    }

    private static long rateLimitHeaderCount(GatewayResponse response) {
        return response.headers().keySet().stream()
                .filter(name -> name.toLowerCase(Locale.ROOT).startsWith("x-ratelimit-"))
                .count();
    }

    private static RequestContext context(RateLimitPolicy policy) {
        Route route = new Route("demo", "/api/**", Set.of("GET"), URI.create("http://localhost:12345"),
                0, AuthPolicy.API_KEY, policy);
        ApiKey key = new ApiKey("key-a", "owner-a", "a".repeat(64), ApiKey.Status.ACTIVE, null,
                Set.of("demo"));
        GatewayConfigSnapshot snapshot = new GatewayConfigCompiler(Clock.systemUTC(),
                new GatewayConfigCapabilities(false, true))
                .compile(new GatewayConfigCandidate(List.of(route), List.of(key)), 1);
        GatewayRequest request = new GatewayRequest("GET", URI.create("/api/echo"), Map.of(), new byte[0],
                "198.51.100.7", "trace");
        RequestContext context = new RequestContext(request, snapshot);
        context.routeMatch(new RouteMatch(route, "/api/echo"));
        context.identity(new ApiKeyIdentity("key-a", "owner-a"));
        return context;
    }

    private static String errorCode(GatewayResponse response) {
        try {
            return MAPPER.readTree(response.body()).get("code").asText();
        } catch (java.io.IOException exception) {
            throw new AssertionError(exception);
        }
    }
}
