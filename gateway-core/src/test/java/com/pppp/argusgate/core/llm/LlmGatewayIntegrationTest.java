package com.pppp.argusgate.core.llm;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.config.GatewayConfigOrigin;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.llm.quota.QuotaExceededException;
import com.pppp.argusgate.core.llm.quota.Reservation;
import com.pppp.argusgate.core.llm.quota.TokenQuota;
import com.pppp.argusgate.core.llm.transport.ProviderClient;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.observability.micrometer.LlmMetricsRecorder;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.server.NettyHttpServer;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.RetryPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.Duration.ofSeconds;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(15)
class LlmGatewayIntegrationTest {
    private static final String PATH = "/v1/chat/completions";
    private static final String USAGE = "{\"prompt_tokens\":7,\"completion_tokens\":4,\"total_tokens\":11}";
    private static final String ANSWER = "{\"model\":\"private\",\"choices\":[],\"usage\":" + USAGE + "}";
    private static final String HEARTBEAT = ": ping\r\n\r\n";
    private static final String DONE = "data: [DONE]\n\n";
    private static final String EVENTS = "data: {\"choices\":[{\"delta\":{\"content\":\"片段\"}}]}\n\n"
            + "data: {\"usage\":" + USAGE + "}\r\n\r\n" + DONE;
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final String clientSecret = UUID.randomUUID().toString();
    private final String upstreamSecret = UUID.randomUUID().toString();
    private final String prompt = UUID.randomUUID().toString();
    private final AtomicInteger primaryCalls = new AtomicInteger();
    private final AtomicInteger fallbackCalls = new AtomicInteger();
    private final AtomicReference<String> primaryBody = new AtomicReference<>();
    private final AtomicReference<String> fallbackBody = new AtomicReference<>();
    private final AtomicReference<com.sun.net.httpserver.Headers> headers = new AtomicReference<>();
    private final CountDownLatch unblock = new CountDownLatch(1);
    private final InFlightRequests inFlight = new InFlightRequests();
    private final FakeQuota quota = new FakeQuota();
    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final java.util.concurrent.ExecutorService workers = Executors.newCachedThreadPool();
    private final java.util.concurrent.ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
    private final ProviderClient providerClient = new ProviderClient(timers);
    private final Logger logger = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private HttpServer provider;
    private NettyHttpServer gateway;
    private GatewayConfigStore store;
    private LlmMetricsRecorder metrics;
    private GatewayRequestProcessor processor;
    private CircuitBreakerPolicy breaker;
    private Duration firstByte = ofSeconds(4);
    private Duration idle = ofSeconds(4);
    private Duration duration = ofSeconds(8);
    private Duration routeTimeout;
    private boolean connectFailure;

    private GatewayConfigCandidate config(String name) {
        var model = new LlmModel(name, new LlmModel.Deployment("main", "private"),
                new LlmModel.Deployment("backup", "standby"), LlmModel.Quota.parse("OWNER", "DAILY", 5000, 64),
                new LlmModel.Failover(true, List.of(429, 503)));
        var route = new Route("chat-route", PATH, Set.of("POST"), new UpstreamTarget.Llm(List.of(model)), 0,
                AuthPolicy.API_KEY, null, new ResiliencePolicy(routeTimeout,
                new RetryPolicy(3, Duration.ZERO, Duration.ZERO), breaker), null);
        var key = new ApiKey("client", "team", GatewayConfigOrigin.digest(clientSecret),
                ApiKey.Status.ACTIVE, null, Set.of(route.routeId()));
        return new GatewayConfigCandidate(List.of(route), List.of(key));
    }

    private void start(HttpHandler main, HttpHandler backup) throws Exception {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.setExecutor(workers);
        provider.createContext("/main" + PATH, exchange -> {
            try (exchange) {
                primaryCalls.incrementAndGet();
                headers.set(exchange.getRequestHeaders());
                primaryBody.set(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
                main.handle(exchange);
            }
        });
        provider.createContext("/backup" + PATH, exchange -> {
            try (exchange) {
                fallbackCalls.incrementAndGet();
                fallbackBody.set(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
                backup.handle(exchange);
            }
        });
        provider.start();
        String base = "http://127.0.0.1:" + provider.getAddress().getPort();
        String primary = base + "/main";
        if (connectFailure) {
            try (var closed = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
                primary = "http://127.0.0.1:" + closed.getLocalPort();
            }
        }
        var providers = new ProviderRegistry(true, Map.of(
                "main", new ProviderRegistry.Provider(primary, upstreamSecret,
                        ofSeconds(1), firstByte, idle, duration, 150000L, 600000L),
                "backup", new ProviderRegistry.Provider(base + "/backup/", upstreamSecret,
                        ofSeconds(1), ofSeconds(3), idle, duration, 1000000L, 1000000L)));
        Clock clock = Clock.systemUTC();
        store = new GatewayConfigStore(config("chat"), clock,
                new GatewayConfigCapabilities(false, true, false, true, providers.ids()), null);
        var circuits = new CircuitBreakerRegistry();
        store.onReconcile(circuits::reconcile);
        metrics = new LlmMetricsRecorder(store, registry);
        var executor = new LlmExecutor(providers, providerClient, quota, circuits, timers, clock, metrics);
        processor = new GatewayRequestProcessor(store, List.of(new AccessLogFilter(), new RouteFilter(),
                new ApiKeyFilter()), executor::execute, new GatewayErrors(new ObjectMapper()), inFlight, GatewayMetrics.NOOP);
        var properties = new GatewayProperties();
        properties.getServer().setPort(0);
        properties.getServer().setMaxRequestSize(org.springframework.util.unit.DataSize.ofKilobytes(2));
        properties.getLifecycle().setShutdownTimeout(ofSeconds(1));
        logs.start();
        logger.addAppender(logs);
        gateway = new NettyHttpServer(properties, processor, inFlight, new GatewayLifecycleState());
        gateway.start();
    }

    @AfterEach
    void close() {
        unblock.countDown();
        if (gateway != null) gateway.stop();
        providerClient.close();
        if (metrics != null) metrics.close();
        registry.close();
        if (provider != null) provider.stop(0);
        workers.shutdownNow();
        timers.shutdownNow();
        logger.detachAppender(logs);
        logs.stop();
    }

    private HttpRequest.Builder request(boolean stream) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gateway.port() + PATH))
                .timeout(ofSeconds(10)).header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + clientSecret).header("Cookie", "private")
                .header("X-Internal-Identity", "forged").header("X-Provider", "forged")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"model":"chat","stream":%s,"messages":[{"role":"user","content":"%s"}]}
                        """.formatted(stream, prompt)));
    }

    private HttpResponse<String> send(boolean stream) throws Exception {
        return HTTP.send(request(stream).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpHandler reply(int status, String body) {
        return exchange -> {
            exchange.getResponseHeaders().add("Set-Cookie", "hidden");
            exchange.getResponseHeaders().add("X-Private", "hidden");
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            byte[] bytes = body.getBytes(UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        };
    }

    private HttpHandler events(String first, String rest) {
        return exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=UTF-8");
            exchange.sendResponseHeaders(200, 0);
            write(exchange, first);
            if (rest != null) {
                try {
                    unblock.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                write(exchange, rest);
            }
        };
    }

    private void write(HttpExchange exchange, String event) throws IOException {
        exchange.getResponseBody().write(event.getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
    }

    private String log() {
        assertThat(inFlight.awaitZero(ofSeconds(3))).isTrue();
        // AccessLogFilter and InFlightRequests release register sibling whenComplete callbacks,
        // so inFlight can hit zero slightly before the access log line is appended.
        long deadline = System.nanoTime() + ofSeconds(3).toNanos();
        List<ILoggingEvent> snapshot;
        while (true) {
            synchronized (logs) {
                snapshot = List.copyOf(logs.list);
            }
            if (!snapshot.isEmpty() || System.nanoTime() >= deadline) {
                break;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertThat(snapshot).hasSize(1);
        String line = snapshot.get(0).getFormattedMessage();
        assertThat(line).doesNotContain(clientSecret, upstreamSecret, prompt, "片段", "hidden");
        registry.forEachMeter(meter -> assertThat(meter.getId().toString())
                .doesNotContain(clientSecret, upstreamSecret, prompt, "team", "client", "片段"));
        return line;
    }

    @Test
    void fullRequestUsesOnlyRegisteredCredentialsAndSettlesActualUsage() throws Exception {
        start(reply(200, ANSWER), reply(500, ""));
        var response = send(false);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"model\":\"chat\"").doesNotContain("private");
        assertThat(response.headers().firstValue("X-ArgusGate-Deployment")).contains("primary");
        assertThat(response.headers().map()).doesNotContainKeys("set-cookie", "x-private");
        assertThat(primaryBody.get()).contains(prompt, "\"model\":\"private\"", "\"max_completion_tokens\":64");
        assertThat(headers.get().getFirst("Authorization")).isEqualTo("Bearer " + upstreamSecret);
        assertThat(headers.get()).doesNotContainKeys("Cookie", "X-Internal-Identity", "X-Provider", "X-API-Key");
        assertThat(fallbackCalls).hasValue(0);
        assertThat(quota.settled).hasValue(11);
        assertThat(quota.identity).isEqualTo("team");
        assertThat(log()).contains("costMicrounits=5", "quotaResult=settled", "llmDeployment=primary");
        assertThat(registry.get("argusgate.llm.tokens").tag("kind", "total").counter().count()).isEqualTo(11);
        assertThat(registry.get("argusgate.llm.first.byte").timer().count()).isOne();
        assertThat(registry.scrape()).contains("argusgate_llm_first_byte_seconds_bucket",
                "argusgate_llm_tokens_total", "argusgate_llm_cost_microunits_total", "argusgate_llm_duration_seconds_count")
                .doesNotContain(prompt, clientSecret, upstreamSecret, "team");
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 429, 503})
    void retriesOnlyConfiguredStatusesAndNeverRepeatsTheSameDeployment(int status) throws Exception {
        start(reply(status, upstreamSecret), reply(200, ANSWER));
        var response = send(false);
        assertThat(response.body()).doesNotContain(upstreamSecret);
        assertThat(primaryCalls).hasValue(1);
        assertThat(quota.reserves).hasValue(1);
        if (status == 429 || status == 503) {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(fallbackCalls).hasValue(1);
            assertThat(fallbackBody.get()).contains("\"model\":\"standby\"");
            assertThat(quota.settled).hasValue(11);
            assertThat(quota.settlements).hasValue(1);
            assertThat(log()).contains("failover=true", "costMicrounits=11", "usage_unknown=" + (status == 503));
        } else {
            assertThat(response.statusCode()).isEqualTo(status == 401 || status == 403 ? 502 : 400);
            assertThat(response.body()).contains("\"error\"");
            assertThat(quota.releases).hasValue(1);
            assertThat(fallbackCalls).hasValue(0);
        }
    }

    @Test
    void billedErrorsNeverTriggerASecondGeneration() throws Exception {
        start(reply(503, "{\"error\":\"hidden\",\"usage\":" + USAGE + "}"), reply(200, ANSWER));
        assertThat(send(true).statusCode()).isEqualTo(503);
        assertThat(fallbackCalls).hasValue(0);
        assertThat(quota.settled).hasValue(11);
        assertThat(log()).contains("providerStatus=5xx", "totalTokens=11", "costMicrounits=5");
    }

    @Test
    void cancellationRacingWithRedisConfirmationReleasesTheLateHold() throws Exception {
        quota.pending = new CompletableFuture<>();
        start(reply(200, ANSWER), reply(200, ANSWER));
        var pending = processor.process(new GatewayRequest("POST", URI.create(PATH), Map.of(
                "Content-Type", List.of("application/json"), "X-API-Key", List.of(clientSecret)),
                "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"text\"}]}".getBytes(UTF_8),
                "local", "test"));
        assertThat(quota.reserves).hasValue(1);
        assertThat(pending.cancel(true)).isTrue();
        quota.pending.complete(new Reservation("key", UUID.randomUUID().toString(), quota.reserved, Long.MAX_VALUE));
        assertThat(quota.releases).hasValue(1);
        assertThat(primaryCalls).hasValue(0);
        assertThat(log()).contains("status=-", "llmModel=chat", "llmDeployment=none");
    }

    @Test
    void circuitRecordsOnlyFinalAvailabilityAndReleasesRejectedReservation() throws Exception {
        breaker = new CircuitBreakerPolicy(5, 1, 50, ofSeconds(30), 1);
        start(reply(503, ""), exchange -> reply(fallbackCalls.get() == 1 ? 200 : 503, ANSWER).handle(exchange));
        assertThat(send(false).statusCode()).isEqualTo(200);
        assertThat(send(false).statusCode()).isEqualTo(503);
        assertThat(send(false).body()).contains("CIRCUIT_OPEN");
        assertThat(primaryCalls).hasValue(2);
        assertThat(fallbackCalls).hasValue(2);
        assertThat(quota.releases).hasValue(1);
    }

    @Test
    void cancellationAfterUsageConsumesActualTokensWithoutWaitingForDone() throws Exception {
        String usage = "data: {\"usage\":" + USAGE + "}\n\n";
        start(events(usage, DONE), reply(500, ""));
        var response = HTTP.send(request(true).build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream input = response.body()) {
            assertThat(new String(input.readNBytes(usage.length()), UTF_8)).isEqualTo(usage);
        }
        assertThat(log()).contains("streamResult=cancelled", "usage_unknown=false", "totalTokens=11");
        assertThat(quota.settled).hasValue(11);
        assertThat(fallbackCalls).hasValue(0);
    }

    @Test
    void bothUnavailableNeverRetryOrRefundAmbiguousGeneration() throws Exception {
        start(reply(503, ""), reply(503, ""));
        assertThat(send(false).statusCode()).isEqualTo(503);
        assertThat(primaryCalls).hasValue(1);
        assertThat(fallbackCalls).hasValue(1);
        assertThat(quota.settled).hasValue(quota.reserved);
        assertThat(log()).contains("usage_unknown=true", "costMicrounits=-");
    }

    @Test
    void connectionFailureSwitchesWithoutChargingPrimary() throws Exception {
        connectFailure = true;
        start(reply(200, ""), reply(200, ANSWER));
        assertThat(send(false).statusCode()).isEqualTo(200);
        assertThat(log()).contains("failover=true", "usage_unknown=false");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "broken", "{\"usage\":null}", "oversize"})
    void protocolErrorsAfterBodyDoNotTriggerRegeneration(String body) throws Exception {
        start(reply(200, body.equals("oversize") ? "x".repeat(ProviderClient.MAX_RESPONSE_BYTES + 1) : body),
                reply(200, ANSWER));
        assertThat(send(false).statusCode()).isEqualTo(502);
        assertThat(fallbackCalls).hasValue(0);
        assertThat(quota.settled).hasValue(quota.reserved);
        assertThat(log()).contains("usage_unknown=true");
    }

    @Test
    void authAndRequestLimitPrecedeQuotaAndRedisFailuresFailClosed() throws Exception {
        start(reply(200, ANSWER), reply(200, ANSWER));
        for (var invalid : List.of(request(false).header("X-API-Key", clientSecret),
                request(false).header("Authorization", "Bearer " + clientSecret))) {
            assertThat(HTTP.send(invalid.build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
        }
        var oversized = request(false).POST(HttpRequest.BodyPublishers.ofString("x".repeat(4096)));
        assertThat(HTTP.send(oversized.build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(413);
        assertThat(quota.reserves).hasValue(0);
        quota.fail = new QuotaExceededException(17);
        var rejected = send(false);
        assertThat(rejected.statusCode()).isEqualTo(429);
        assertThat(rejected.headers().firstValue("Retry-After")).contains("17");
        assertThat(rejected.body()).contains("LLM_QUOTA_EXCEEDED");
        quota.fail = new IllegalStateException("hidden");
        assertThat(send(false).statusCode()).isEqualTo(503);
        assertThat(primaryCalls).hasValue(0);
        assertThat(registry.get("argusgate.llm.quota.errors").tag("reason", "reserve").counter().count()).isOne();
    }

    @Test
    void settlementRetriesAreBoundedAndDoNotChangeClientResult() throws Exception {
        quota.failSettlement = true;
        start(reply(200, ANSWER), reply(200, ANSWER));
        assertThat(send(false).statusCode()).isEqualTo(200);
        assertThat(quota.attempts.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(quota.settlements).hasValue(3);
        assertThat(primaryCalls).hasValue(1);
    }

    @Test
    void firstEventIsVisibleBeforeEndAndStreamingUsesTheOriginalSnapshot() throws Exception {
        start(events(HEARTBEAT, EVENTS), reply(500, ""));
        var response = HTTP.send(request(true).build(), HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Length")).isEmpty();
        assertThat(response.headers().firstValue("Connection")).contains("close");
        assertThat(response.headers().firstValue("X-Accel-Buffering")).contains("no");
        try (InputStream body = response.body()) {
            assertThat(new String(body.readNBytes(HEARTBEAT.length()), UTF_8)).isEqualTo(HEARTBEAT);
            assertThat(primaryBody.get()).contains("\"include_usage\":true");
            assertThat(logs.list).isEmpty();
            assertThat(inFlight.size()).isOne();
            assertThat(registry.get("argusgate.llm.streams.active").gauge().value()).isOne();
            store.update(config("renamed"));
            assertThat(registry.find("argusgate.llm.streams.active").gauge()).isNull();
            unblock.countDown();
            assertThat(new String(body.readAllBytes(), UTF_8)).isEqualTo(EVENTS);
        }
        assertThat(log()).contains("configVersion=1", "streamResult=completed", "costMicrounits=5", "totalTokens=11");
        assertThat(quota.settled).hasValue(11);
        assertThat(registry.find("argusgate.llm.tokens").counters()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void switchesOnTimeoutOrEofBeforeFirstCompleteEvent(boolean stalled) throws Exception {
        firstByte = Duration.ofMillis(250);
        start(events("data: partial", stalled ? DONE : null), events(EVENTS, null));
        var response = send(true);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(EVENTS);
        assertThat(log()).contains("llmDeployment=fallback", "streamResult=completed", "usage_unknown=true");
        assertThat(quota.reserves).hasValue(1);
        assertThat(quota.settlements).hasValue(1);
        assertThat(registry.get("argusgate.llm.stream.duration").timer().count()).isOne();
        assertThat(registry.get("argusgate.llm.streams.active").gauge().value()).isZero();
    }

    @Test
    void wrongEventContentTypeIsNotRetryable() throws Exception {
        start(reply(200, ANSWER), events(EVENTS, null));
        assertThat(send(true).statusCode()).isEqualTo(502);
        assertThat(quota.settled).hasValue(quota.reserved);
        assertThat(fallbackCalls).hasValue(0);
    }

    @Test
    void missingUsageAtDoneSettlesConservatively() throws Exception {
        start(events(HEARTBEAT + DONE, null), reply(500, ""));
        assertThat(send(true).body()).isEqualTo(HEARTBEAT + DONE);
        assertThat(log()).contains("usage_unknown=true", "streamResult=completed");
        assertThat(quota.settled).hasValue(quota.reserved);
    }

    @Test
    void totalDeadlineDoesNotResetOnFailover() throws Exception {
        routeTimeout = Duration.ofMillis(90);
        start(reply(503, ""), reply(200, ANSWER));
        assertThat(send(false).statusCode()).isEqualTo(504);
        assertThat(fallbackCalls).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancelled", "shutdown", "idle_timeout", "max_duration", "aborted"})
    void afterHeartbeatEveryTerminalPathSettlesExactlyOnceWithoutFallback(String mode) throws Exception {
        if (mode.equals("idle_timeout")) idle = Duration.ofMillis(500);
        if (mode.equals("max_duration")) duration = Duration.ofMillis(750);
        start(events(HEARTBEAT, ""), events(EVENTS, null));
        var response = HTTP.send(request(true).build(), HttpResponse.BodyHandlers.ofInputStream());
        var body = response.body();
        assertThat(new String(body.readNBytes(HEARTBEAT.length()), UTF_8)).isEqualTo(HEARTBEAT);
        switch (mode) {
            case "cancelled" -> body.close();
            case "shutdown" -> gateway.stop();
            case "aborted" -> unblock.countDown();
            default -> { }
        }
        String expectedOutcome = mode.equals("shutdown") ? "shutdown_cancelled"
                : mode.equals("cancelled") ? "client_disconnected" : "failure";
        assertThat(log()).contains("status=200", "outcome=" + expectedOutcome,
                "streamResult=" + (mode.equals("shutdown") ? "cancelled" : mode));
        body.close();
        assertThat(quota.settled).hasValue(quota.reserved);
        assertThat(quota.settlements).hasValue(1);
        assertThat(fallbackCalls).hasValue(0);
    }

    private static final class FakeQuota implements TokenQuota {
        final AtomicInteger reserves = new AtomicInteger();
        final AtomicInteger settlements = new AtomicInteger();
        final AtomicInteger releases = new AtomicInteger();
        final AtomicInteger settled = new AtomicInteger();
        final CountDownLatch attempts = new CountDownLatch(3);
        volatile int reserved;
        volatile String identity;
        volatile RuntimeException fail;
        volatile CompletableFuture<Reservation> pending;
        volatile boolean failSettlement;

        public CompletableFuture<Reservation> reserve(String route, String name, String dimension, String identity,
                                                       long limit, long tokens, Duration duration) {
            reserves.incrementAndGet();
            this.identity = identity;
            reserved = Math.toIntExact(tokens);
            if (pending != null) return pending;
            return fail == null ? CompletableFuture.completedFuture(new Reservation(
                    "digest", UUID.randomUUID().toString(), tokens, Long.MAX_VALUE)) : CompletableFuture.failedFuture(fail);
        }

        public CompletableFuture<Void> settle(Reservation reservation, long actualTokens) {
            settled.set(Math.toIntExact(actualTokens));
            settlements.incrementAndGet();
            attempts.countDown();
            return failSettlement ? CompletableFuture.failedFuture(new IllegalStateException("hidden"))
                    : CompletableFuture.completedFuture(null);
        }

        public CompletableFuture<Void> release(Reservation reservation) {
            releases.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }
    }
}
