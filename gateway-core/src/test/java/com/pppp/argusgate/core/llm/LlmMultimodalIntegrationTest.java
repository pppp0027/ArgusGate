package com.pppp.argusgate.core.llm;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.CircuitState;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.server.NettyHttpServer;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.Duration.ofSeconds;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(20)
class LlmMultimodalIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final String TINY_PNG = "data:image/png;base64,"
            + Base64.getEncoder().encodeToString(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 1, 2, 3});

    private final String clientSecret = UUID.randomUUID().toString();
    private final String upstreamSecret = UUID.randomUUID().toString();
    private final InFlightRequests inFlight = new InFlightRequests();
    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final java.util.concurrent.ExecutorService workers = Executors.newCachedThreadPool();
    private final java.util.concurrent.ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
    private final ProviderClient providerClient = new ProviderClient(timers);

    private HttpServer provider;
    private NettyHttpServer gateway;
    private LlmMetricsRecorder metrics;
    private CircuitBreakerRegistry circuits;
    private final AtomicInteger quotaReserves = new AtomicInteger();
    private final AtomicLong lastReservedTokens = new AtomicLong();

    private void startGateway(int maxRouteBodyBytes) throws Exception {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.setExecutor(workers);
        provider.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] reply = """
                        {"model":"vision-upstream","choices":[{"message":{"role":"assistant","content":"a cat"}}],
                         "usage":{"prompt_tokens":300,"completion_tokens":20,"total_tokens":320}}
                        """.getBytes(UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        provider.start();

        String base = "http://127.0.0.1:" + provider.getAddress().getPort();
        var providers = new ProviderRegistry(true, Map.of("main", new ProviderRegistry.Provider(
                base, upstreamSecret, ofSeconds(1), ofSeconds(5), ofSeconds(5), ofSeconds(10), 100_000L, 400_000L)));

        LlmModel visionModel = new LlmModel("vision-chat", "Vision Chat", LlmModel.ModelType.CHAT,
                new LlmModel.Deployment("main", "vision-upstream"), null,
                LlmModel.Quota.parse("OWNER", "DAILY", 10_000L, 512), null,
                new LlmModel.Capabilities(List.of("text", "image"), List.of("text"), 64000, 512,
                        false, List.of(), false, LlmModel.Thinking.NONE),
                LlmModel.Spec.EMPTY);
        LlmModel textOnlyModel = new LlmModel("text-only", "Text Only", LlmModel.ModelType.CHAT,
                new LlmModel.Deployment("main", "text-upstream"), null,
                LlmModel.Quota.parse("OWNER", "DAILY", 10_000L, 512), null,
                LlmModel.Capabilities.defaultFor(LlmModel.ModelType.CHAT),
                LlmModel.Spec.EMPTY);

        Route route = new Route("llm-chat", "/v1/chat/completions", Set.of("POST"),
                new UpstreamTarget.Llm(List.of(visionModel, textOnlyModel)), 0, AuthPolicy.API_KEY, null,
                new ResiliencePolicy(null, null, new CircuitBreakerPolicy(5, 1, 50, ofSeconds(30), 1)),
                null, maxRouteBodyBytes);
        ApiKey key = new ApiKey("k1", "team", GatewayConfigOrigin.digest(clientSecret),
                ApiKey.Status.ACTIVE, null, Set.of("llm-chat"));

        Clock clock = Clock.systemUTC();
        var store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of(key)),
                clock, new GatewayConfigCapabilities(false, true, false, true, providers.ids()), null);
        circuits = new CircuitBreakerRegistry();
        store.onReconcile(circuits::reconcile);
        metrics = new LlmMetricsRecorder(store, registry);
        TokenQuota quota = new TokenQuota() {
            @Override
            public CompletableFuture<Reservation> reserve(String r, String m, String d, String id,
                                                          long limit, long tokens, Duration ttl) {
                quotaReserves.incrementAndGet();
                lastReservedTokens.set(tokens);
                if (tokens > limit) {
                    return CompletableFuture.failedFuture(new QuotaExceededException(60));
                }
                return CompletableFuture.completedFuture(new Reservation("k", UUID.randomUUID().toString(),
                        tokens, Long.MAX_VALUE));
            }

            @Override
            public CompletableFuture<Void> settle(Reservation reservation, long actualTokens) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletableFuture<Void> release(Reservation reservation) {
                return CompletableFuture.completedFuture(null);
            }
        };
        var executor = new LlmExecutor(providers, providerClient, quota, circuits, timers, clock, metrics);
        var processor = new GatewayRequestProcessor(store, List.of(new AccessLogFilter(), new RouteFilter(),
                new ApiKeyFilter()), executor::execute, new GatewayErrors(JSON), inFlight, GatewayMetrics.NOOP);
        var props = new GatewayProperties();
        props.getServer().setPort(0);
        props.getServer().setMaxRequestSize(DataSize.ofKilobytes(64));
        props.getServer().setLargeRequestBudget(DataSize.ofMegabytes(64));
        props.getLifecycle().setShutdownTimeout(ofSeconds(1));
        gateway = new NettyHttpServer(props, processor, inFlight, new GatewayLifecycleState());
        gateway.start();
    }

    @AfterEach
    void close() {
        if (gateway != null) gateway.stop();
        providerClient.close();
        if (metrics != null) metrics.close();
        registry.close();
        if (provider != null) provider.stop(0);
        workers.shutdownNow();
        timers.shutdownNow();
    }

    private HttpResponse<String> post(String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gateway.port() + "/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + clientSecret)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void twoMibBase64ImageSucceedsWithoutExplodingQuotaReservationAndOversizedBodyReturns413() throws Exception {
        startGateway(23_068_672); // 22 MiB
        byte[] twoMibImage = new byte[2 * 1024 * 1024];
        String dataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(twoMibImage);
        String body = """
                {"model":"vision-chat","messages":[{"role":"user","content":[
                  {"type":"text","text":"describe this image"},
                  {"type":"image_url","image_url":{"url":"%s","detail":"low"}}
                ]}]}
                """.formatted(dataUri);

        var resp = post(body);
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("\"model\":\"vision-chat\"", "a cat");
        // Reservation must be ~1600 tokens, NOT ~700,000 tokens from raw Base64 bytes!
        assertThat(lastReservedTokens.get()).isLessThan(2_500L);
        assertThat(lastReservedTokens.get()).isGreaterThan(1_500L);

        // Text-only model returns 400 INVALID_CAPABILITY without reserving quota or opening circuit breaker
        int reservesBefore = quotaReserves.get();
        var rejected = post("""
                {"model":"text-only","messages":[{"role":"user","content":[
                  {"type":"image_url","image_url":{"url":"%s"}}
                ]}]}
                """.formatted(TINY_PNG));
        assertThat(rejected.statusCode()).isEqualTo(400);
        assertThat(rejected.body()).contains("INVALID_CAPABILITY");
        assertThat(quotaReserves).hasValue(reservesBefore);
        assertThat(circuits.stateOf("llm-chat")).isEqualTo(CircuitState.CLOSED);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:text/html;base64,PGh0bWw+",
            "http://127.0.0.1:8080/internal.png",
            "https://example.invalid/pic.png",
            "data:image/png;base64,not valid base64!!!"
    })
    void rejectsDisallowedOrMalformedImageUrlsWith400BadRequest(String url) throws Exception {
        startGateway(1_048_576);
        var resp = post("""
                {"model":"vision-chat","messages":[{"role":"user","content":[
                  {"type":"image_url","image_url":{"url":"%s"}}
                ]}]}
                """.formatted(url));
        assertThat(resp.statusCode()).isEqualTo(400);
        assertThat(resp.body()).contains("BAD_REQUEST");
        assertThat(quotaReserves).hasValue(0);
    }

    @Test
    void rejectsNonUserRoleTooManyImagesAndBodyExceedingRouteLimit() throws Exception {
        startGateway(256 * 1024); // 256 KiB limit
        var sysImg = post("""
                {"model":"vision-chat","messages":[{"role":"system","content":[
                  {"type":"image_url","image_url":{"url":"%s"}}
                ]}]}
                """.formatted(TINY_PNG));
        assertThat(sysImg.statusCode()).isEqualTo(400);
        assertThat(sysImg.body()).contains("BAD_REQUEST");

        StringBuilder eleven = new StringBuilder("{\"model\":\"vision-chat\",\"messages\":[{\"role\":\"user\",\"content\":[");
        for (int i = 0; i < 11; i++) {
            if (i > 0) eleven.append(',');
            eleven.append("{\"type\":\"image_url\",\"image_url\":{\"url\":\"").append(TINY_PNG).append("\"}}");
        }
        eleven.append("]}]}");
        assertThat(post(eleven.toString()).statusCode()).isEqualTo(400);

        // Exceeding route max-request-size-bytes (256 KiB) returns 413
        String oversized = "{\"model\":\"vision-chat\",\"messages\":[{\"role\":\"user\",\"content\":\""
                + "a".repeat(300 * 1024) + "\"}]}";
        assertThat(post(oversized).statusCode()).isEqualTo(413);
        assertThat(quotaReserves).hasValue(0);
    }
}
