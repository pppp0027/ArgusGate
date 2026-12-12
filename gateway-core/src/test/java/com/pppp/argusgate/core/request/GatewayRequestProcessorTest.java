package com.pppp.argusgate.core.request;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.filter.GatewayFilter;
import com.pppp.argusgate.core.invoker.HttpHeaderPolicy;
import com.pppp.argusgate.core.invoker.HttpUpstreamInvoker;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.support.GatewayTestProcessors;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GatewayRequestProcessorTest {

    @Test
    void connectionTimeoutReturns502WithTraceId() throws Exception {
        assertFailureResponse(new HttpConnectTimeoutException("connection timed out"), 502, "BAD_GATEWAY");
    }

    @Test
    void completionWrappedConnectionTimeoutReturns502WithTraceId() throws Exception {
        assertFailureResponse(new CompletionException(new HttpConnectTimeoutException("connection timed out")),
                502, "BAD_GATEWAY");
    }

    @Test
    void executionWrappedConnectionTimeoutReturns502WithTraceId() throws Exception {
        assertFailureResponse(new ExecutionException(new HttpConnectTimeoutException("connection timed out")),
                502, "BAD_GATEWAY");
    }

    @Test
    void nestedConnectionTimeoutReturns502WithTraceId() throws Exception {
        assertFailureResponse(new CompletionException(new ExecutionException(
                new CompletionException(new HttpConnectTimeoutException("connection timed out")))),
                502, "BAD_GATEWAY");
    }

    @Test
    void responseTimeoutReturns504() throws Exception {
        assertFailureResponse(new HttpTimeoutException("response timed out"), 504, "GATEWAY_TIMEOUT");
    }

    @Test
    void responseDeadlineReturns504() throws Exception {
        assertFailureResponse(new TimeoutException("response deadline exceeded"), 504, "GATEWAY_TIMEOUT");
    }

    @Test
    void connectionFailureReturns502() throws Exception {
        assertFailureResponse(new ConnectException("connection refused"), 502, "BAD_GATEWAY");
    }

    @Test
    void firstCancellationSucceedsRepeatsFailAndCancelHttpClientExchange() {
        HttpClient client = mock(HttpClient.class);
        CompletableFuture<HttpResponse<byte[]>> exchange = new CompletableFuture<>();
        when(client.sendAsync(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenReturn(exchange);
        GatewayRequestProcessor processor = processorWith(client, List.of(new AccessLogFilter(), new RouteFilter()));

        CompletableFuture<GatewayResponse> result = processor.process(request("trace-cancel"));

        assertThat(result.cancel(true)).isTrue();
        assertThat(result.cancel(true)).isFalse();
        assertThat(result).isCancelled();
        assertThat(exchange.isCancelled()).isTrue();
    }

    @Test
    void synchronousDownstreamCancellationCallbackStillReportsFirstCancel() {
        HttpClient client = mock(HttpClient.class);
        CompletableFuture<HttpResponse<byte[]>> exchange = new CompletableFuture<>();
        when(client.sendAsync(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenReturn(exchange);
        AtomicBoolean callbackRan = new AtomicBoolean();
        AtomicBoolean sawCancellation = new AtomicBoolean();
        GatewayFilter observer = (context, next) -> {
            CompletableFuture<GatewayResponse> downstream = next.next();
            downstream.whenComplete((response, failure) -> {
                callbackRan.set(true);
                sawCancellation.set(failure != null
                        && GatewayErrors.unwrap(failure) instanceof CancellationException);
            });
            return downstream;
        };
        GatewayRequestProcessor processor = processorWith(client,
                List.of(new AccessLogFilter(), new RouteFilter(), observer));

        CompletableFuture<GatewayResponse> result = processor.process(request("trace-sync-cancel"));

        assertThat(result.cancel(true)).isTrue();
        assertThat(callbackRan).isTrue();
        assertThat(sawCancellation).isTrue();
        assertThat(result).isCancelled();
    }

    @Test
    void completedRequestCannotBeCancelledOrRewritten() {
        HttpClient client = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<byte[]> upstreamResponse = mock(HttpResponse.class);
        when(upstreamResponse.statusCode()).thenReturn(200);
        when(upstreamResponse.headers()).thenReturn(HttpHeaders.of(Map.of(), (name, value) -> true));
        when(upstreamResponse.body()).thenReturn(new byte[] {7});
        when(client.sendAsync(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenReturn(CompletableFuture.completedFuture(upstreamResponse));
        GatewayRequestProcessor processor = processorWith(client, List.of(new AccessLogFilter(), new RouteFilter()));

        CompletableFuture<GatewayResponse> result = processor.process(request("trace-complete"));
        GatewayResponse response = result.join();

        assertThat(result.cancel(true)).isFalse();
        assertThat(result.join()).isSameAs(response);
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(new byte[] {7});
    }

    @Test
    void concurrentCancellationHasExactlyOneWinner() throws Exception {
        HttpClient client = mock(HttpClient.class);
        CompletableFuture<HttpResponse<byte[]>> exchange = new CompletableFuture<>();
        when(client.sendAsync(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenReturn(exchange);
        GatewayRequestProcessor processor = processorWith(client, List.of(new AccessLogFilter(), new RouteFilter()));
        CompletableFuture<GatewayResponse> result = processor.process(request("trace-concurrent-cancel"));
        var workers = Executors.newFixedThreadPool(2);
        try {
            var barrier = new CyclicBarrier(2);
            var first = workers.submit(() -> { barrier.await(); return result.cancel(true); });
            var second = workers.submit(() -> { barrier.await(); return result.cancel(true); });
            boolean firstResult = first.get(5, TimeUnit.SECONDS);
            boolean secondResult = second.get(5, TimeUnit.SECONDS);
            assertThat(firstResult ^ secondResult).isTrue();
            assertThat(result).isCancelled();
            assertThat(exchange.isCancelled()).isTrue();
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void cancellationCallbackAndAccessLogRunOutsideContextMonitor() {
        HttpClient client = mock(HttpClient.class);
        CompletableFuture<HttpResponse<byte[]>> exchange = new CompletableFuture<>();
        when(client.sendAsync(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenReturn(exchange);
        String traceId = "trace-cancel-outside";
        AtomicReference<RequestContext> observedContext = new AtomicReference<>();
        GatewayFilter capture = (context, next) -> {
            observedContext.set(context);
            return next.next();
        };
        AtomicBoolean callbackOutsideMonitor = new AtomicBoolean();
        AtomicBoolean logObserved = new AtomicBoolean();
        AtomicBoolean logOutsideMonitor = new AtomicBoolean();
        Logger logger = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
        AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (!event.getFormattedMessage().contains("traceId=" + traceId + " ")) {
                    return;
                }
                RequestContext context = observedContext.get();
                logObserved.set(true);
                logOutsideMonitor.set(context != null && !Thread.holdsLock(context));
            }
        };
        appender.start();
        logger.addAppender(appender);
        try {
            GatewayRequestProcessor processor = processorWith(client,
                    List.of(new AccessLogFilter(), capture, new RouteFilter()));
            CompletableFuture<GatewayResponse> result = processor.process(request(traceId));
            result.whenComplete((response, failure) -> {
                RequestContext context = observedContext.get();
                callbackOutsideMonitor.set(context != null && !Thread.holdsLock(context));
            });

            assertThat(result.cancel(true)).isTrue();

            assertThat(logObserved).isTrue();
            assertThat(logOutsideMonitor).isTrue();
            assertThat(callbackOutsideMonitor).isTrue();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void inFlightRequestKeepsOldRouteAndAuthenticationAfterConfigPublication() throws Exception {
        String oldKey = "test-only-old-config-key";
        String newKey = "test-only-new-config-key";
        GatewayConfigStore store = new GatewayConfigStore(candidate("http://localhost:8082/old", 2,
                "old-id", oldKey), Clock.systemUTC());
        CompletableFuture<Void> resume = new CompletableFuture<>();
        AtomicInteger entered = new AtomicInteger();
        GatewayFilter pauseFirstRequest = (context, next) -> entered.incrementAndGet() == 1
                ? resume.thenCompose(ignored -> next.next()) : next.next();
        List<HttpRequest> forwarded = new ArrayList<>();
        HttpClient client = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<byte[]> upstreamResponse = mock(HttpResponse.class);
        when(upstreamResponse.statusCode()).thenReturn(200);
        when(upstreamResponse.headers()).thenReturn(HttpHeaders.of(Map.of(), (name, value) -> true));
        when(upstreamResponse.body()).thenReturn(new byte[0]);
        when(client.sendAsync(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenAnswer(invocation -> {
                    forwarded.add(invocation.getArgument(0));
                    return CompletableFuture.completedFuture(upstreamResponse);
                });
        GatewayRequestProcessor processor = GatewayTestProcessors.create(store,
                List.of(new AccessLogFilter(), pauseFirstRequest, new RouteFilter(), new ApiKeyFilter()),
                new HttpUpstreamInvoker(client, Duration.ofSeconds(3), new HttpHeaderPolicy()), Duration.ofSeconds(3),
                new GatewayErrors(new ObjectMapper()));

        CompletableFuture<GatewayResponse> inFlight = processor.process(authenticatedRequest(oldKey));
        assertThat(entered.get()).isEqualTo(1);
        assertThat(inFlight).isNotDone();
        assertThat(forwarded).isEmpty();

        store.update(candidate("http://localhost:8083/new", 1, "new-id", newKey));
        assertThat(store.current().version()).isEqualTo(2);
        resume.complete(null);

        assertThat(inFlight.get(5, TimeUnit.SECONDS).status()).isEqualTo(200);
        assertThat(forwarded).singleElement().satisfies(request -> {
            assertThat(request.uri()).isEqualTo(URI.create("http://localhost:8082/old/echo"));
            assertThat(request.headers().firstValue("X-Gateway-Api-Key-Id")).contains("old-id");
        });
        GatewayResponse rejected = processor.process(authenticatedRequest(oldKey)).get(5, TimeUnit.SECONDS);
        assertThat(rejected.status()).isEqualTo(401);
        assertThat(new ObjectMapper().readTree(rejected.body()).has("configVersion")).isFalse();
        assertThat(forwarded).hasSize(1);
        assertThat(processor.process(authenticatedRequest(newKey)).get(5, TimeUnit.SECONDS).status()).isEqualTo(200);
        assertThat(forwarded).hasSize(2);
        assertThat(forwarded.get(1).uri()).isEqualTo(URI.create("http://localhost:8083/new/demo/echo"));
        assertThat(forwarded.get(1).headers().firstValue("X-Gateway-Api-Key-Id")).contains("new-id");
    }

    @Test
    void shutdownRejectionIsLoggedAndCountedWithoutEnteringFilters() {
        InFlightRequests inFlight = new InFlightRequests();
        AtomicReference<String> route = new AtomicReference<>();
        AtomicReference<String> status = new AtomicReference<>();
        AtomicReference<String> errorCode = new AtomicReference<>();
        AtomicReference<String> outcome = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        GatewayMetrics metrics = new GatewayMetrics() {
            @Override
            public void request(String routeLabel, String method, String statusLabel, String errorCodeLabel,
                                String outcomeLabel, String cohort, boolean fallback, long durationNanos) {
                calls.incrementAndGet();
                route.set(routeLabel);
                status.set(statusLabel);
                errorCode.set(errorCodeLabel);
                outcome.set(outcomeLabel);
            }
        };
        GatewayRequestProcessor processor = GatewayTestProcessors.create(
                new GatewayConfigStore(new GatewayConfigCandidate(List.of(
                        new Route("demo", "/api/demo/**", Set.of("GET"), URI.create("http://localhost:8082"),
                                2, AuthPolicy.NONE)), List.of()), Clock.systemUTC()),
                List.of(new AccessLogFilter(), (context, chain) -> {
                    throw new AssertionError("shutdown rejection must not enter the filter chain");
                }),
                new HttpUpstreamInvoker(HttpClient.newHttpClient(), Duration.ofSeconds(1), new HttpHeaderPolicy()),
                Duration.ofSeconds(1), new GatewayErrors(new ObjectMapper()), new ServiceDirectory(),
                inFlight, metrics);

        List<String> logs = new ArrayList<>();
        Logger logger = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
        AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                String message = event.getFormattedMessage();
                if (message.contains("traceId=trace-shutdown ")) {
                    logs.add(message);
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        try {
            inFlight.beginShutdown();
            GatewayResponse response = processor.process(request("trace-shutdown")).join();

            assertThat(response.status()).isEqualTo(503);
            assertThat(calls).hasValue(1);
            assertThat(route.get()).isEqualTo("unmatched");
            assertThat(status.get()).isEqualTo("503");
            assertThat(errorCode.get()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(outcome.get()).isEqualTo("failure");
            assertThat(logs).singleElement().satisfies(log -> assertThat(log)
                    .contains("status=503", "errorCode=SERVICE_UNAVAILABLE", "routeId=-", "configVersion=1"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private GatewayConfigCandidate candidate(String upstream, int stripPrefix, String keyId, String plaintext)
            throws Exception {
        Route route = new Route("demo", "/api/demo/**", Set.of("GET"), URI.create(upstream),
                stripPrefix, AuthPolicy.API_KEY);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(plaintext.getBytes(StandardCharsets.US_ASCII)));
        ApiKey key = new ApiKey(keyId, "test-owner", hash, ApiKey.Status.ACTIVE, null, Set.of("demo"));
        return new GatewayConfigCandidate(List.of(route), List.of(key));
    }

    private GatewayRequest authenticatedRequest(String key) {
        return new GatewayRequest("GET", URI.create("/api/demo/echo"), Map.of("X-API-Key", List.of(key)),
                new byte[0], "127.0.0.1", "snapshot-test");
    }

    private GatewayRequest request(String traceId) {
        return new GatewayRequest("GET", URI.create("/api/demo/echo"), Map.of(),
                new byte[0], "127.0.0.1", traceId);
    }

    private GatewayRequestProcessor processorWith(HttpClient client, List<GatewayFilter> filters) {
        Route route = new Route("demo", "/api/demo/**", Set.of("GET"), URI.create("http://localhost:8082"),
                2, AuthPolicy.NONE);
        return GatewayTestProcessors.create(
                new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of()), Clock.systemUTC()),
                filters, new HttpUpstreamInvoker(client, Duration.ofSeconds(3), new HttpHeaderPolicy()),
                Duration.ofSeconds(3), new GatewayErrors(new ObjectMapper()));
    }

    private void assertFailureResponse(Throwable failure, int expectedStatus, String expectedCode) throws Exception {
        HttpClient client = mock(HttpClient.class);
        when(client.sendAsync(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenReturn(CompletableFuture.failedFuture(failure));
        Route route = new Route("demo", "/api/demo/**", Set.of("GET"), URI.create("http://localhost:8082"),
                2, AuthPolicy.NONE);
        ObjectMapper mapper = new ObjectMapper();
        GatewayRequestProcessor processor = GatewayTestProcessors.create(
                new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of()), Clock.systemUTC()),
                List.of(new AccessLogFilter(), new RouteFilter()),
                new HttpUpstreamInvoker(client, Duration.ofSeconds(3), new HttpHeaderPolicy()),
                Duration.ofSeconds(3), new GatewayErrors(mapper));
        GatewayRequest request = new GatewayRequest("GET", URI.create("/api/demo/echo"), Map.of(),
                new byte[0], "127.0.0.1", "trace-timeout_1");

        GatewayResponse response = processor.process(request).join();

        assertThat(response.status()).isEqualTo(expectedStatus);
        JsonNode error = mapper.readTree(response.body());
        assertThat(error.get("code").asText()).isEqualTo(expectedCode);
        assertThat(error.get("traceId").asText()).isEqualTo("trace-timeout_1");
        assertThat(response.headers().get("X-Trace-Id")).containsExactly("trace-timeout_1");
    }
}
