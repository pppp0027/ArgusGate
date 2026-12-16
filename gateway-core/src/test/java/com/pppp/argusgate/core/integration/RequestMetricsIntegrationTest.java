package com.pppp.argusgate.core.integration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.gray.GrayRoutingFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.invoker.ResilientUpstreamExecutor;
import com.pppp.argusgate.core.invoker.UpstreamTargetResolver;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.observability.micrometer.MicrometerGatewayMetrics;
import com.pppp.argusgate.core.ratelimit.RateLimitDecision;
import com.pppp.argusgate.core.ratelimit.RateLimitFailureMode;
import com.pppp.argusgate.core.ratelimit.RateLimitFilter;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.ServiceVersionStatus;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.resilience.BackoffCalculator;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.DelayScheduler;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.stream.CancellationSource;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.GrayKey;
import com.pppp.argusgate.model.route.GrayPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.RetryPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(10)
class RequestMetricsIntegrationTest {

    private static final String TEST_KEY = "test-only-metrics-key";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void retriesRecordOneLogicalRequestAndEachAttemptWithItsRetryReason() throws Exception {
        try (Fixture fixture = new Fixture(retryingRoute(), Duration.ofSeconds(2))) {
            fixture.exchanges.add(response(503, "first"));
            fixture.exchanges.add(response(200, "second"));

            assertThat(fixture.processor.process(request(TEST_KEY)).get(2, TimeUnit.SECONDS).status())
                    .isEqualTo(200);

            assertThat(counter(fixture, "argusgate.http.requests", "route", "demo", "method", "GET",
                    "status", "200", "error_code", "none", "outcome", "success")).isEqualTo(1.0);
            assertThat(fixture.registry.find("argusgate.http.requests").tag("route", "demo")
                    .tag("status", "503").counter()).isNull();
            assertThat(fixture.registry.get("argusgate.http.request.duration").timer().count()).isEqualTo(1);
            assertThat(counter(fixture, "argusgate.http.upstream.attempts", "route", "demo", "result", "failure"))
                    .isEqualTo(1.0);
            assertThat(counter(fixture, "argusgate.http.upstream.attempts", "route", "demo", "result", "success"))
                    .isEqualTo(1.0);
            assertThat(fixture.registry.get("argusgate.http.upstream.duration")
                    .tag("result", "failure").timer().count()).isEqualTo(1);
            assertThat(fixture.registry.get("argusgate.http.upstream.duration")
                    .tag("result", "success").timer().count()).isEqualTo(1);
            assertThat(counter(fixture, "argusgate.http.retries", "route", "demo", "reason", "status_503"))
                    .isEqualTo(1.0);
        }
    }

    @Test
    void grayMetricsSeparateIntentFirstDispatchRetryAndFallbackAfterAuth() throws Exception {
        Route route = new Route("demo", "/api/**", Set.of("GET"), new UpstreamTarget.Service("demo", ""),
                1, AuthPolicy.API_KEY, null, retryingRoute().resiliencePolicy(),
                new GrayPolicy("v1", "v2", 10000, GrayKey.API_KEY_ID));
        try (Fixture fixture = new Fixture(route, Duration.ofSeconds(2))) {
            fixture.directory.replace("demo", List.of(versioned("a", "v2", 8081),
                    versioned("b", "v2", 8082), versioned("c", "v1", 8083)));
            assertThat(fixture.processor.process(request(null)).join().status()).isEqualTo(401);
            assertThat(fixture.registry.find("argusgate.gray.decisions").counters()).isEmpty();
            fixture.exchanges.add(response(503, "unavailable"));
            fixture.exchanges.add(CompletableFuture.failedFuture(new HttpConnectTimeoutException("connect timeout")));
            fixture.exchanges.add(response(200, "ok"));
            assertThat(fixture.processor.process(request(TEST_KEY)).join().status()).isEqualTo(200);
            assertThat(counter(fixture, "argusgate.gray.decisions", "cohort", "candidate")).isEqualTo(1);
            assertThat(counter(fixture, "argusgate.gray.outcomes", "outcome", "fallback",
                    "reason", "candidate_exhausted")).isEqualTo(1);
            assertThat(counter(fixture, "argusgate.http.requests", "cohort", "candidate",
                    "fallback", "true", "status", "200")).isEqualTo(1);
            String attempts = "argusgate.http.upstream.attempts";
            assertThat(counter(fixture, attempts, "cohort", "candidate", "initial", "true",
                    "http_5xx", "true", "result", "failure")).isEqualTo(1);
            assertThat(counter(fixture, attempts, "cohort", "candidate", "initial", "false",
                    "http_5xx", "false", "result", "failure")).isEqualTo(1);
            assertThat(counter(fixture, attempts, "cohort", "baseline", "initial", "false",
                    "http_5xx", "false", "result", "success")).isEqualTo(1);
        }
    }

    private static UpstreamInstance versioned(String id, String version, int port) {
        return new UpstreamInstance("demo", id, "127.0.0.1", port, 1, true, true, "http",
                ServiceVersionStatus.VALID, version);
    }

    @Test
    void everyRequestStatusUsesTheFrozenOutcomeAndErrorCodeSemantics() throws Exception {
        try (Fixture fixture = new Fixture(rateLimitedRoute(), Duration.ofMillis(50))) {
            assertThat(fixture.processor.process(request(null)).join().status()).isEqualTo(401);
            assertThat(fixture.processor.process(request(null, "/missing")).join().status()).isEqualTo(404);
            assertThat(fixture.processor.process(new GatewayRequest("PUT", URI.create("/api/echo"),
                    Map.of("X-Api-Key", List.of(TEST_KEY)), new byte[0], "127.0.0.1", "metrics-trace"))
                    .join().status()).isEqualTo(405);

            fixture.allow = false;
            assertThat(fixture.processor.process(request(TEST_KEY)).join().status()).isEqualTo(429);
            fixture.allow = true;

            fixture.exchanges.add(CompletableFuture.failedFuture(
                    new HttpConnectTimeoutException("test-only-connect-timeout")));
            assertThat(fixture.processor.process(post(TEST_KEY)).join().status()).isEqualTo(502);

            fixture.exchanges.add(new CompletableFuture<>());
            assertThat(fixture.processor.process(post(TEST_KEY)).get(2, TimeUnit.SECONDS).status())
                    .isEqualTo(504);

            GatewayResponse rejected = fixture.processor.reject(GatewayErrorCode.PAYLOAD_TOO_LARGE,
                    "POST", "/api/echo", "metrics-trace").join();
            assertThat(rejected.status()).isEqualTo(413);

            GatewayResponse forbidden = fixture.processor.reject(GatewayErrorCode.FORBIDDEN,
                    "GET", "/api/echo", "metrics-trace").join();
            assertThat(forbidden.status()).isEqualTo(403);

            GatewayResponse circuitOpen = fixture.processor.reject(GatewayErrorCode.CIRCUIT_OPEN,
                    "GET", "/api/echo", "metrics-trace").join();
            assertThat(circuitOpen.status()).isEqualTo(503);

            fixture.exchanges.add(response(200, "ok"));
            assertThat(fixture.processor.process(request(TEST_KEY)).join().status()).isEqualTo(200);

            assertRequest(fixture, "401", "UNAUTHORIZED", "failure");
            assertRequest(fixture, "404", "ROUTE_NOT_FOUND", "failure");
            assertRequest(fixture, "405", "METHOD_NOT_ALLOWED", "failure");
            assertRequest(fixture, "429", "RATE_LIMITED", "failure");
            assertRequest(fixture, "502", "BAD_GATEWAY", "failure");
            assertRequest(fixture, "504", "GATEWAY_TIMEOUT", "failure");
            assertRequest(fixture, "413", "PAYLOAD_TOO_LARGE", "failure");
            assertRequest(fixture, "403", "FORBIDDEN", "failure");
            assertRequest(fixture, "503", "CIRCUIT_OPEN", "failure");
            assertRequest(fixture, "200", "none", "success");
            assertThat(counter(fixture, "argusgate.http.upstream.attempts", "route", "demo", "result", "failure"))
                    .isEqualTo(2.0);
        }
    }

    @Test
    void rateLimitDecisionsRecordAllowedRejectedAndDegraded() throws Exception {
        try (Fixture fixture = new Fixture(rateLimitedRoute(), Duration.ofSeconds(2))) {
            fixture.exchanges.add(response(200, "allowed"));
            assertThat(fixture.processor.process(request(TEST_KEY)).join().status()).isEqualTo(200);

            fixture.allow = false;
            assertThat(fixture.processor.process(request(TEST_KEY)).join().status()).isEqualTo(429);

            fixture.allow = true;
            fixture.rateLimitFailure = true;
            fixture.exchanges.add(response(200, "degraded-open"));
            assertThat(fixture.processor.process(request(TEST_KEY)).join().status()).isEqualTo(200);

            assertThat(counter(fixture, "argusgate.rate.limit.decisions", "route", "demo",
                    "dimension", "route", "outcome", "allowed")).isEqualTo(1.0);
            assertThat(counter(fixture, "argusgate.rate.limit.decisions", "route", "demo",
                    "dimension", "route", "outcome", "rejected")).isEqualTo(1.0);
            assertThat(counter(fixture, "argusgate.rate.limit.decisions", "route", "demo",
                    "dimension", "route", "outcome", "degraded")).isEqualTo(1.0);
        }
    }

    @Test
    void cancellationRecordsCancelledOutcomeWithoutAFakeStatusCode() throws Exception {
        try (Fixture fixture = new Fixture(route(), Duration.ofSeconds(2))) {
            fixture.exchanges.add(new CompletableFuture<>());
            CompletableFuture<GatewayResponse> result = fixture.processor.process(request(TEST_KEY));
            assertThat(result.cancel(true)).isTrue();

            Awaitility.await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                    assertThat(counter(fixture, "argusgate.http.requests", "route", "demo", "method", "GET",
                            "status", "-", "error_code", "CANCELLED", "outcome", "cancelled"))
                            .isEqualTo(1.0));
            assertThat(counter(fixture, "argusgate.http.upstream.attempts", "route", "demo", "result", "cancelled"))
                    .isEqualTo(1.0);
        }
    }

    @Test
    void shutdownAndClientDisconnectHaveDistinctOutcomesFromGenericCancellation() throws Exception {
        try (Fixture fixture = new Fixture(route(), Duration.ofSeconds(2))) {
            fixture.exchanges.add(new CompletableFuture<>());
            CompletableFuture<GatewayResponse> result = fixture.processor.process(request(TEST_KEY));
            assertThat(fixture.processor.cancel(result, CancellationSource.CLIENT_DISCONNECTED)).isTrue();

            Awaitility.await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                    assertThat(counter(fixture, "argusgate.http.requests", "route", "demo", "method", "GET",
                            "status", "-", "error_code", "CANCELLED", "outcome", "client_disconnected"))
                            .isEqualTo(1.0));
        }
        try (Fixture fixture = new Fixture(route(), Duration.ofSeconds(2))) {
            fixture.exchanges.add(new CompletableFuture<>());
            CompletableFuture<GatewayResponse> result = fixture.processor.process(request(TEST_KEY));
            fixture.inFlight.beginShutdown();
            fixture.inFlight.cancelAll();

            Awaitility.await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                    assertThat(counter(fixture, "argusgate.http.requests", "route", "demo", "method", "GET",
                            "status", "-", "error_code", "CANCELLED", "outcome", "shutdown_cancelled"))
                            .isEqualTo(1.0));
            assertThat(result).isCancelled();
        }
    }

    private static void assertRequest(Fixture fixture, String status, String errorCode, String outcome) {
        assertThat(counter(fixture, "argusgate.http.requests", "status", status,
                "error_code", errorCode, "outcome", outcome)).isEqualTo(1.0);
    }

    private static double counter(Fixture fixture, String name, String... tags) {
        return fixture.registry.get(name).tags(tags).counter().count();
    }

    private static Route route() {
        return new Route("demo", "/api/**", Set.of("GET", "POST"), URI.create("http://localhost:8082"),
                1, AuthPolicy.API_KEY);
    }

    private static Route retryingRoute() {
        return new Route("demo", "/api/**", Set.of("GET"), URI.create("http://localhost:8082"),
                1, AuthPolicy.API_KEY, null,
                new ResiliencePolicy(null, new RetryPolicy(3, Duration.ZERO, Duration.ZERO), null));
    }

    private static Route rateLimitedRoute() {
        return new Route("demo", "/api/**", Set.of("GET", "POST"), URI.create("http://localhost:8082"),
                1, AuthPolicy.API_KEY,
                new RateLimitPolicy(3, 1, Duration.ofSeconds(10), RateLimitDimension.ROUTE));
    }

    private static GatewayRequest request(String key) {
        return request(key, "/api/echo");
    }

    private static GatewayRequest request(String key, String path) {
        return new GatewayRequest("GET", URI.create(path),
                key == null ? Map.of() : Map.of("X-Api-Key", List.of(key)),
                new byte[0], "127.0.0.1", "metrics-trace");
    }

    private static GatewayRequest post(String key) {
        return new GatewayRequest("POST", URI.create("/api/echo"), Map.of("X-Api-Key", List.of(key)),
                new byte[0], "127.0.0.1", "metrics-trace");
    }

    private static CompletableFuture<HttpResponse<byte[]>> response(int status, String body) {
        @SuppressWarnings("unchecked") HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
        when(response.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        return CompletableFuture.completedFuture(response);
    }

    private final class Fixture implements AutoCloseable {
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final Deque<CompletableFuture<HttpResponse<byte[]>>> exchanges = new ArrayDeque<>();
        final GatewayRequestProcessor processor;
        final InFlightRequests inFlight = new InFlightRequests();
        final ServiceDirectory directory = new ServiceDirectory();
        boolean allow = true;
        boolean rateLimitFailure;

        Fixture(Route route, Duration responseTimeout) throws Exception {
            Clock clock = Clock.systemUTC();
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(TEST_KEY.getBytes(StandardCharsets.UTF_8)));
            ApiKey key = new ApiKey("test-id", "test-owner", hash, ApiKey.Status.ACTIVE, null, Set.of("demo"));
            GatewayConfigStore store = new GatewayConfigStore(
                    new GatewayConfigCandidate(List.of(route), List.of(key)), clock,
                    new GatewayConfigCapabilities(true, true), null);
            CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
            store.onReconcile(circuits::reconcile);
            MicrometerGatewayMetrics metrics = new MicrometerGatewayMetrics(registry, store, directory,
                    circuits, new DependencyStateRegistry());
            HttpClient client = mock(HttpClient.class);
            when(client.sendAsync(any(HttpRequest.class),
                    org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                    .thenAnswer(call -> exchanges.removeFirst());
            DelayScheduler immediate = new DelayScheduler() {
                @Override
                public CompletableFuture<Void> schedule(Duration ignored) {
                    return CompletableFuture.completedFuture(null);
                }

                @Override
                public void close() {
                }
            };
            ResilientUpstreamExecutor executor = new ResilientUpstreamExecutor(
                    new HttpUpstreamInvoker(client, Duration.ofSeconds(3), new HttpHeaderPolicy()),
                    new UpstreamTargetResolver(directory), directory, circuits, immediate,
                    responseTimeout, clock, System::nanoTime, new BackoffCalculator(() -> 0.5), metrics);
            processor = new GatewayRequestProcessor(store,
                    List.of(new AccessLogFilter(), new RouteFilter(), new ApiKeyFilter(),
                            new RateLimitFilter((routeId, policy, value) -> {
                                if (rateLimitFailure) {
                                    return CompletableFuture.failedFuture(
                                            new IllegalStateException("test-only-rate-limit-failure"));
                                }
                                return CompletableFuture.completedFuture(new RateLimitDecision(
                                        allow, allow ? 2 : 0, allow ? 0 : 1000, 1234));
                            }, true, RateLimitFailureMode.FAIL_OPEN, metrics), new GrayRoutingFilter(metrics)),
                    executor, new GatewayErrors(MAPPER), inFlight, metrics);
        }

        @Override
        public void close() {
        }
    }
}
