package com.pppp.argusgate.core.integration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.invoker.ResilientUpstreamExecutor;
import com.pppp.argusgate.core.invoker.UpstreamTargetResolver;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.ratelimit.RateLimitDecision;
import com.pppp.argusgate.core.ratelimit.RateLimitFailureMode;
import com.pppp.argusgate.core.ratelimit.RateLimitFilter;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.resilience.BackoffCalculator;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.DelayScheduler;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.RetryPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentMatchers;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(10)
class ResilienceIntegrationTest {

    private static final String TEST_KEY = "test-only-resilience-key";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void retriesRunAfterAuthenticationAndOneRateLimitDecisionWithTrustedHeadersAndOneAccessLog() throws Exception {
        try (Fixture f = new Fixture(Duration.ofSeconds(1))) {
            f.exchanges.add(response(503, "middle-private-body"));
            f.exchanges.add(response(200, "final-body"));
            GatewayResponse result = f.processor.process(request(TEST_KEY)).get(1, TimeUnit.SECONDS);
            assertThat(result.status()).isEqualTo(200);
            assertThat(new String(result.body(), StandardCharsets.UTF_8)).isEqualTo("final-body");
            assertThat(f.checks).hasValue(1);
            assertThat(f.sent).hasSize(2);
            assertThat(f.sent.get(0)).isNotSameAs(f.sent.get(1));
            for (HttpRequest request : f.sent) {
                assertThat(request.headers().firstValue("X-Api-Key")).isEmpty();
                assertThat(request.headers().firstValue("X-Gateway-Api-Key-Id")).contains("test-id");
                assertThat(request.headers().firstValue("X-Gateway-Owner")).contains("test-owner");
                assertThat(request.headers().firstValue("X-Trace-Id")).contains("resilience-trace");
                assertThat(request.uri().getRawQuery()).isEqualTo("private-query=value");
            }
            assertThat(result.headers()).containsEntry("X-RateLimit-Remaining", List.of("2"))
                    .containsEntry("X-Trace-Id", List.of("resilience-trace"));
            assertThat(f.accessLogs()).singleElement().asString()
                    .contains("upstreamAttempts=2", "circuitState=closed", "circuitOutcome=success", "status=200")
                    .doesNotContain(TEST_KEY, "private-query", "middle-private-body", "localhost", "final-body");
        }
    }

    @Test
    void circuitOpenHasRateLimitAndRetryHeadersButNeverSendsAnotherExchange() throws Exception {
        try (Fixture f = new Fixture(Duration.ofSeconds(1))) {
            f.exchanges.add(response(500, "downstream"));
            assertThat(f.processor.process(request(TEST_KEY)).join().status()).isEqualTo(500);
            GatewayResponse rejected = f.processor.process(request(TEST_KEY)).join();
            assertThat(rejected.status()).isEqualTo(503);
            assertThat(MAPPER.readTree(rejected.body()).get("code").asText()).isEqualTo("CIRCUIT_OPEN");
            assertThat(rejected.headers()).containsEntry("Retry-After", List.of("1"))
                    .containsEntry("X-RateLimit-Remaining", List.of("2"))
                    .containsEntry("X-Trace-Id", List.of("resilience-trace"));
            assertThat(f.sent).hasSize(1);
            assertThat(f.accessLogs().get(1)).contains("upstreamAttempts=0", "circuitState=open", "circuitOutcome=rejected");
        }
    }

    @Test
    void routeAuthAndRateLimitRejectionsShortCircuitBeforeTerminal() throws Exception {
        try (Fixture f = new Fixture(Duration.ofSeconds(1))) {
            assertThat(f.processor.process(request(null)).join().status()).isEqualTo(401);
            assertThat(f.processor.process(new GatewayRequest("GET", URI.create("/missing"), Map.of(),
                    new byte[0], "127.0.0.1", "resilience-trace")).join().status()).isEqualTo(404);
            assertThat(f.checks).hasValue(0);
            f.allow = false;
            assertThat(f.processor.process(request(TEST_KEY)).join().status()).isEqualTo(429);
            assertThat(f.checks).hasValue(1);
            assertThat(f.sent).isEmpty();
            assertThat(f.accessLogs()).allSatisfy(log -> assertThat(log)
                    .contains("upstreamAttempts=0", "circuitState=disabled", "circuitOutcome=not_applicable"));
        }
    }

    @Test
    void cancellingProcessorCancelsExchangeAndLogsCancellationBeforePropagationFinishes() throws Exception {
        try (Fixture f = new Fixture(Duration.ofSeconds(1))) {
            CompletableFuture<HttpResponse<byte[]>> exchange = new CompletableFuture<>();
            f.exchanges.add(exchange);
            var result = f.processor.process(request(TEST_KEY));
            assertThat(result.cancel(true)).isTrue();
            assertThat(exchange).isCancelled();
            assertThat(f.accessLogs()).singleElement().asString()
                    .contains("upstreamAttempts=1", "circuitState=closed", "circuitOutcome=cancelled", "status=499");
        }
    }

    @Test
    void perAttemptFullBodyDeadlineReturns504AndCancelsTransport() throws Exception {
        try (Fixture f = new Fixture(Duration.ofMillis(20))) {
            CompletableFuture<HttpResponse<byte[]>> stalled = new CompletableFuture<>();
            f.exchanges.add(stalled);
            // POST never retries; the incomplete transport models headers/body not yet complete.
            GatewayRequest post = new GatewayRequest("POST", URI.create("/api/echo"),
                    Map.of("X-Api-Key", List.of(TEST_KEY)), new byte[0], "127.0.0.1", "resilience-trace");
            GatewayResponse result = f.processor.process(post).get(2, TimeUnit.SECONDS);
            assertThat(result.status()).isEqualTo(504);
            assertThat(MAPPER.readTree(result.body()).get("code").asText()).isEqualTo("GATEWAY_TIMEOUT");
            // Completion callbacks can finish after the response reaches its consumer.
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(1)).until(stalled::isCancelled);
            assertThat(f.sent).singleElement().satisfies(sent ->
                    assertThat(sent.timeout()).contains(Duration.ofMillis(20)));
            assertThat(f.accessLogs()).singleElement().asString().contains("upstreamAttempts=1", "circuitOutcome=failure");
        }
    }

    private static GatewayRequest request(String key) {
        return new GatewayRequest("GET", URI.create("/api/echo?private-query=value"),
                key == null ? Map.of() : Map.of("X-Api-Key", List.of(key),
                        "X-Gateway-Owner", List.of("spoofed")),
                "replayable-test-body".getBytes(StandardCharsets.UTF_8), "127.0.0.1", "resilience-trace");
    }

    private static CompletableFuture<HttpResponse<byte[]>> response(int status, String body) {
        @SuppressWarnings("unchecked") HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of("X-RateLimit-Remaining", List.of("999")), (a, b) -> true));
        when(response.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        return CompletableFuture.completedFuture(response);
    }

    private static final class Fixture implements AutoCloseable {
        final Logger logger = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
        final ListAppender<ILoggingEvent> logs = new ListAppender<>();
        final AtomicInteger checks = new AtomicInteger();
        final List<HttpRequest> sent = new ArrayList<>();
        final Deque<CompletableFuture<HttpResponse<byte[]>>> exchanges = new ArrayDeque<>();
        final GatewayRequestProcessor processor;
        boolean allow = true;

        Fixture(Duration timeout) throws Exception {
            logs.start();
            logger.addAppender(logs);
            Clock clock = Clock.systemUTC();
            var policy = new ResiliencePolicy(timeout, new RetryPolicy(3, Duration.ZERO, Duration.ZERO),
                    new CircuitBreakerPolicy(5, 1, 50, Duration.ofSeconds(1), 1));
            Route route = new Route("demo", "/api/**", Set.of("GET", "POST"), URI.create("http://localhost:8082"),
                    1, AuthPolicy.API_KEY, new RateLimitPolicy(3, 1, Duration.ofSeconds(10), RateLimitDimension.OWNER), policy);
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(TEST_KEY.getBytes(StandardCharsets.UTF_8)));
            ApiKey key = new ApiKey("test-id", "test-owner", hash, ApiKey.Status.ACTIVE, null, Set.of("demo"));
            GatewayConfigStore store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of(key)),
                    clock, new GatewayConfigCapabilities(false, true), null);
            CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
            store.onReconcile(circuits::reconcile);
            HttpClient client = mock(HttpClient.class);
            when(client.sendAsync(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                    .thenAnswer(call -> { sent.add(call.getArgument(0)); return exchanges.removeFirst(); });
            DelayScheduler immediate = new DelayScheduler() {
                public CompletableFuture<Void> schedule(Duration ignored) { return CompletableFuture.completedFuture(null); }
                public void close() { }
            };
            var executor = new ResilientUpstreamExecutor(new HttpUpstreamInvoker(client, Duration.ofSeconds(3), new HttpHeaderPolicy()),
                    new UpstreamTargetResolver(null), null, circuits, immediate, Duration.ofSeconds(3), clock,
                    System::nanoTime, new BackoffCalculator(() -> 0.5), GatewayMetrics.NOOP);
            processor = new GatewayRequestProcessor(store, List.of(new AccessLogFilter(), new RouteFilter(), new ApiKeyFilter(),
                    new RateLimitFilter((id, p, value) -> {
                        checks.incrementAndGet();
                        return CompletableFuture.completedFuture(new RateLimitDecision(allow, allow ? 2 : 0, allow ? 0 : 1000, 1234));
                    }, true, RateLimitFailureMode.FAIL_OPEN, GatewayMetrics.NOOP)), executor, new GatewayErrors(MAPPER),
                    new InFlightRequests(), GatewayMetrics.NOOP);
        }

        List<String> accessLogs() { return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList(); }
        public void close() { logger.detachAppender(logs); logs.stop(); }
    }
}
