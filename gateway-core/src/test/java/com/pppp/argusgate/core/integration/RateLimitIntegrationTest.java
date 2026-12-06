package com.pppp.argusgate.core.integration;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.config.GatewayConfigCapabilities;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.ratelimit.RateLimitChecker;
import com.pppp.argusgate.core.ratelimit.RateLimitDecision;
import com.pppp.argusgate.core.ratelimit.RateLimitFailureMode;
import com.pppp.argusgate.core.ratelimit.RateLimitFilter;
import com.pppp.argusgate.core.ratelimit.RateLimitUnavailableException;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentMatchers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(10)
class RateLimitIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TEST_KEY = "test-only-integration-key";
    private static final RateLimitPolicy POLICY = new RateLimitPolicy(3, 1, Duration.ofSeconds(10),
            RateLimitDimension.OWNER);

    @Test
    void allowedRequestReachesUpstreamAndReplacesDownstreamRateLimitHeaders() throws Exception {
        Fixture fixture = fixture(RateLimitFailureMode.FAIL_OPEN,
                () -> CompletableFuture.completedFuture(new RateLimitDecision(true, 2, 0, 1234)));

        GatewayResponse response = fixture.processor.process(request("/api/limited/echo", TEST_KEY))
                .get(1, TimeUnit.SECONDS);

        assertThat(response.status()).isEqualTo(200);
        assertThat(fixture.forwarded).hasValue(1);
        assertThat(fixture.checker.calls).hasValue(1);
        assertThat(fixture.checker.dimensionValues).containsExactly("owner-a");
        assertThat(fixture.checker.policies.get(0).capacity()).isEqualTo(3);
        assertThat(response.headers()).containsEntry("X-RateLimit-Limit", List.of("3"))
                .containsEntry("X-RateLimit-Remaining", List.of("2"))
                .containsEntry("X-RateLimit-Reset", List.of("1234"))
                .containsEntry("x-upstream", List.of("yes"));
        assertThat(response.headers().keySet().stream()
                .filter(name -> name.toLowerCase(java.util.Locale.ROOT).startsWith("x-ratelimit-")))
                .hasSize(3);
    }

    @Test
    void rejectedRequestReturns429AndNeverInvokesUpstream() throws Exception {
        Fixture fixture = fixture(RateLimitFailureMode.FAIL_OPEN,
                () -> CompletableFuture.completedFuture(new RateLimitDecision(false, 0, 2500, 1300)));

        GatewayResponse response = fixture.processor.process(request("/api/limited/echo", TEST_KEY))
                .get(1, TimeUnit.SECONDS);

        assertThat(response.status()).isEqualTo(429);
        assertThat(fixture.forwarded).hasValue(0);
        assertThat(response.headers()).containsEntry("Retry-After", List.of("3"))
                .containsEntry("X-RateLimit-Limit", List.of("3"))
                .containsEntry("X-RateLimit-Remaining", List.of("0"))
                .containsEntry("X-RateLimit-Reset", List.of("1300"))
                .containsEntry("X-Trace-Id", List.of("trace"));
        assertThat(errorCode(response)).isEqualTo("RATE_LIMITED");
    }

    @Test
    void unauthenticatedAndForbiddenRequestsNeverCallTheChecker() throws Exception {
        Fixture fixture = fixture(RateLimitFailureMode.FAIL_OPEN,
                () -> CompletableFuture.completedFuture(new RateLimitDecision(true, 2, 0, 1234)));

        GatewayResponse missing = fixture.processor.process(request("/api/limited/echo", null))
                .get(1, TimeUnit.SECONDS);
        GatewayResponse forbidden = fixture.processor.process(request("/other/echo", TEST_KEY))
                .get(1, TimeUnit.SECONDS);

        assertThat(missing.status()).isEqualTo(401);
        assertThat(forbidden.status()).isEqualTo(403);
        assertThat(fixture.checker.calls).hasValue(0);
        assertThat(fixture.forwarded).hasValue(0);
        assertThat(missing.headers()).doesNotContainKeys("X-RateLimit-Limit", "X-RateLimit-Remaining",
                "X-RateLimit-Reset");
        assertThat(forbidden.headers()).doesNotContainKeys("X-RateLimit-Limit", "X-RateLimit-Remaining",
                "X-RateLimit-Reset");
    }

    @Test
    void routeAndMethodRejectionsNeverCallTheChecker() throws Exception {
        Fixture fixture = fixture(RateLimitFailureMode.FAIL_OPEN,
                () -> CompletableFuture.completedFuture(new RateLimitDecision(true, 2, 0, 1234)));

        GatewayResponse notFound = fixture.processor.process(request("/not-found", TEST_KEY))
                .get(1, TimeUnit.SECONDS);
        GatewayResponse wrongMethod = fixture.processor.process(new GatewayRequest("POST",
                URI.create("/api/limited/echo"), Map.of("X-API-Key", List.of(TEST_KEY)), new byte[0],
                "127.0.0.1", "trace")).get(1, TimeUnit.SECONDS);

        assertThat(notFound.status()).isEqualTo(404);
        assertThat(wrongMethod.status()).isEqualTo(405);
        assertThat(fixture.checker.calls).hasValue(0);
        assertThat(fixture.forwarded).hasValue(0);
    }

    @Test
    void redisFailureFollowsFailOpenAndFailClosed() throws Exception {
        Fixture open = fixture(RateLimitFailureMode.FAIL_OPEN,
                () -> CompletableFuture.failedFuture(new RateLimitUnavailableException("test-only-private")));
        GatewayResponse openResponse = open.processor.process(request("/api/limited/echo", TEST_KEY))
                .get(1, TimeUnit.SECONDS);

        Fixture closed = fixture(RateLimitFailureMode.FAIL_CLOSED,
                () -> CompletableFuture.failedFuture(new RateLimitUnavailableException("test-only-private")));
        GatewayResponse closedResponse = closed.processor.process(request("/api/limited/echo", TEST_KEY))
                .get(1, TimeUnit.SECONDS);

        assertThat(openResponse.status()).isEqualTo(200);
        assertThat(open.forwarded).hasValue(1);
        // Degraded mode adds no gateway rate-limit values; the upstream's own headers pass through.
        assertThat(openResponse.headers()).containsEntry("x-ratelimit-limit", List.of("999"))
                .doesNotContainKey("X-RateLimit-Reset");
        assertThat(closedResponse.status()).isEqualTo(503);
        assertThat(errorCode(closedResponse)).isEqualTo("RATE_LIMIT_UNAVAILABLE");
        assertThat(closed.forwarded).hasValue(0);
        assertThat(open.checker.calls).hasValue(1);
        assertThat(closed.checker.calls).hasValue(1);
    }

    @Test
    void unlimitedRouteIsUnaffectedByRedisFailureInEitherMode() throws Exception {
        for (RateLimitFailureMode mode : RateLimitFailureMode.values()) {
            Fixture fixture = fixture(mode, () -> CompletableFuture.failedFuture(
                    new RateLimitUnavailableException("test-only-private")));
            GatewayResponse response = fixture.processor.process(request("/api/free/echo", null))
                    .get(1, TimeUnit.SECONDS);

            assertThat(response.status()).isEqualTo(200);
            assertThat(fixture.checker.calls).hasValue(0);
            assertThat(fixture.forwarded).hasValue(1);
        }
    }

    @Test
    void asynchronousUpstreamFailureAfterAllowedStillCarriesRateLimitHeaders() throws Exception {
        Fixture fixture = fixture(RateLimitFailureMode.FAIL_OPEN, allowedChecker(), failingClient(true),
                new AtomicInteger());

        GatewayResponse response = fixture.processor.process(request("/api/limited/echo", TEST_KEY))
                .get(1, TimeUnit.SECONDS);

        assertThat(response.status()).isEqualTo(502);
        assertThat(errorCode(response)).isEqualTo("BAD_GATEWAY");
        assertThat(response.headers()).containsEntry("X-RateLimit-Limit", List.of("3"))
                .containsEntry("X-RateLimit-Remaining", List.of("2"))
                .containsEntry("X-RateLimit-Reset", List.of("1234"))
                .containsEntry("X-Trace-Id", List.of("trace"));
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).doesNotContain("test-only");
    }

    @Test
    void synchronousUpstreamFailureAfterAllowedStillCarriesRateLimitHeaders() throws Exception {
        Fixture fixture = fixture(RateLimitFailureMode.FAIL_OPEN, allowedChecker(), failingClient(false),
                new AtomicInteger());

        GatewayResponse response = fixture.processor.process(request("/api/limited/echo", TEST_KEY))
                .get(1, TimeUnit.SECONDS);

        assertThat(response.status()).isEqualTo(502);
        assertThat(errorCode(response)).isEqualTo("BAD_GATEWAY");
        assertThat(response.headers()).containsEntry("X-RateLimit-Limit", List.of("3"))
                .containsEntry("X-RateLimit-Remaining", List.of("2"))
                .containsEntry("X-RateLimit-Reset", List.of("1234"));
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).doesNotContain("test-only");
    }

    @Test
    void inFlightRequestKeepsItsPolicyWhileLaterRequestsSeeTheHotUpdate() throws Exception {
        CompletableFuture<RateLimitDecision> firstDecision = new CompletableFuture<>();
        List<CompletableFuture<RateLimitDecision>> decisions = new ArrayList<>();
        decisions.add(firstDecision);
        decisions.add(CompletableFuture.completedFuture(new RateLimitDecision(true, 4, 0, 1234)));
        FakeChecker checker = new FakeChecker(() -> decisions.remove(0));
        Fixture fixture = fixture(RateLimitFailureMode.FAIL_OPEN, checker);

        CompletableFuture<GatewayResponse> inFlight = fixture.processor.process(request("/api/limited/echo", TEST_KEY));
        assertThat(checker.policies.get(0).capacity()).isEqualTo(3);
        fixture.store.update(candidate(new RateLimitPolicy(5, 1, Duration.ofSeconds(10),
                RateLimitDimension.OWNER)));

        firstDecision.complete(new RateLimitDecision(true, 2, 0, 1234));
        GatewayResponse first = inFlight.get(1, TimeUnit.SECONDS);
        GatewayResponse second = fixture.processor.process(request("/api/limited/echo", TEST_KEY))
                .get(1, TimeUnit.SECONDS);

        assertThat(first.headers()).containsEntry("X-RateLimit-Limit", List.of("3"));
        assertThat(second.headers()).containsEntry("X-RateLimit-Limit", List.of("5"));
        assertThat(checker.policies).extracting(RateLimitPolicy::capacity).containsExactly(3, 5);
    }

    private static Fixture fixture(RateLimitFailureMode mode,
                                   Supplier<CompletableFuture<RateLimitDecision>> response) {
        return fixture(mode, new FakeChecker(response));
    }

    private static Fixture fixture(RateLimitFailureMode mode, FakeChecker checker) {
        AtomicInteger forwarded = new AtomicInteger();
        return fixture(mode, checker, successfulClient(forwarded), forwarded);
    }

    private static Fixture fixture(RateLimitFailureMode mode, FakeChecker checker, HttpClient client,
                                   AtomicInteger forwarded) {
        GatewayConfigStore store = new GatewayConfigStore(candidate(POLICY), Clock.systemUTC(),
                new GatewayConfigCapabilities(true, true), null);
        HttpUpstreamInvoker invoker = new HttpUpstreamInvoker(client, Duration.ofSeconds(1),
                new HttpHeaderPolicy());
        GatewayRequestProcessor processor = new GatewayRequestProcessor(store,
                List.of(new AccessLogFilter(), new RouteFilter(), new ApiKeyFilter(),
                        new RateLimitFilter(checker, true, mode)),
                invoker, new GatewayErrors(MAPPER));
        return new Fixture(processor, store, checker, forwarded);
    }

    private static HttpClient successfulClient(AtomicInteger forwarded) {
        HttpClient client = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<byte[]> upstream = mock(HttpResponse.class);
        when(upstream.statusCode()).thenReturn(200);
        Map<String, List<String>> upstreamHeaders = new LinkedHashMap<>();
        upstreamHeaders.put("X-RateLimit-Limit", List.of("999"));
        upstreamHeaders.put("x-ratelimit-remaining", List.of("999"));
        upstreamHeaders.put("X-Upstream", List.of("yes"));
        when(upstream.headers()).thenReturn(HttpHeaders.of(upstreamHeaders, (name, value) -> true));
        when(upstream.body()).thenReturn(new byte[0]);
        when(client.sendAsync(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenAnswer(invocation -> {
                    forwarded.incrementAndGet();
                    return CompletableFuture.completedFuture(upstream);
                });
        return client;
    }

    private static HttpClient failingClient(boolean asynchronous) {
        HttpClient client = mock(HttpClient.class);
        if (asynchronous) {
            when(client.sendAsync(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                    .thenReturn(CompletableFuture.failedFuture(new ConnectException("test-only")));
        } else {
            when(client.sendAsync(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                    .thenThrow(new IllegalStateException("test-only"));
        }
        return client;
    }

    private static FakeChecker allowedChecker() {
        return new FakeChecker(() -> CompletableFuture.completedFuture(new RateLimitDecision(true, 2, 0, 1234)));
    }

    private static GatewayConfigCandidate candidate(RateLimitPolicy policy) {
        Route limited = new Route("limited", "/api/limited/**", Set.of("GET"),
                URI.create("http://localhost:8082"), 0, AuthPolicy.API_KEY, policy);
        Route free = new Route("free", "/api/free/**", Set.of("GET"),
                URI.create("http://localhost:8082"), 0, AuthPolicy.NONE);
        Route other = new Route("other", "/other/**", Set.of("GET"),
                URI.create("http://localhost:8082"), 0, AuthPolicy.API_KEY);
        ApiKey key = new ApiKey("key-a", "owner-a", hash(TEST_KEY), ApiKey.Status.ACTIVE, null,
                Set.of("limited"));
        return new GatewayConfigCandidate(List.of(limited, free, other), List.of(key));
    }

    private static GatewayRequest request(String path, String apiKey) {
        Map<String, List<String>> headers = apiKey == null ? Map.of()
                : Map.of("X-API-Key", List.of(apiKey));
        return new GatewayRequest("GET", URI.create(path), headers, new byte[0], "127.0.0.1", "trace");
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new AssertionError(exception);
        }
    }

    private static String errorCode(GatewayResponse response) throws Exception {
        JsonNode body = MAPPER.readTree(response.body());
        return body.get("code").asText();
    }

    private record Fixture(GatewayRequestProcessor processor, GatewayConfigStore store,
                           FakeChecker checker, AtomicInteger forwarded) {
    }

    private static final class FakeChecker implements RateLimitChecker {
        private final Supplier<CompletableFuture<RateLimitDecision>> response;
        private final AtomicInteger calls = new AtomicInteger();
        private final List<String> dimensionValues = new ArrayList<>();
        private final List<RateLimitPolicy> policies = new ArrayList<>();

        private FakeChecker(Supplier<CompletableFuture<RateLimitDecision>> response) {
            this.response = response;
        }

        @Override
        public synchronized CompletableFuture<RateLimitDecision> check(String routeId, RateLimitPolicy policy,
                                                                       String dimensionValue) {
            calls.incrementAndGet();
            dimensionValues.add(dimensionValue);
            policies.add(policy);
            return response.get();
        }
    }
}
