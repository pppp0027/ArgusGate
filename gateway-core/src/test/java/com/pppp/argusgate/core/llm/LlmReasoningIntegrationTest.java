package com.pppp.argusgate.core.llm;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.config.GatewayConfigOrigin;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.lifecycle.GatewayLifecycleState;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.llm.ProviderRegistry.EndpointPaths;
import com.pppp.argusgate.core.llm.ProviderRegistry.Provider;
import com.pppp.argusgate.core.llm.ProviderRegistry.ProviderDialect;
import com.pppp.argusgate.core.llm.ProviderRegistry.ThinkingBudgets;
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
import org.slf4j.LoggerFactory;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.Duration.ofSeconds;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(15)
class LlmReasoningIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private final String clientSecret = UUID.randomUUID().toString();
    private final String upstreamSecret = UUID.randomUUID().toString();
    private final InFlightRequests inFlight = new InFlightRequests();
    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final java.util.concurrent.ExecutorService workers = Executors.newCachedThreadPool();
    private final java.util.concurrent.ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
    private final ProviderClient providerClient = new ProviderClient(timers);
    private final Logger logger = (Logger) LoggerFactory.getLogger(AccessLogFilter.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private HttpServer provider;
    private NettyHttpServer gateway;
    private LlmMetricsRecorder metrics;

    @AfterEach
    void close() {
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

    @Test
    void supportsHeterogeneousFailoverOpenRouterSseNormalizationReasoningTokensAndTraceId() throws Exception {
        AtomicReference<String> primaryBody = new AtomicReference<>();
        AtomicReference<String> primaryTrace = new AtomicReference<>();
        AtomicReference<String> fallbackBody = new AtomicReference<>();
        AtomicReference<String> fallbackTrace = new AtomicReference<>();
        AtomicReference<String> openrouterTrace = new AtomicReference<>();
        AtomicInteger quotaReserves = new AtomicInteger();
        AtomicInteger quotaSettled = new AtomicInteger();
        AtomicInteger quotaCost = new AtomicInteger();

        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.setExecutor(workers);
        provider.createContext("/openai/v1/chat/completions", exchange -> {
            try (exchange) {
                primaryTrace.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
                primaryBody.set(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
                exchange.sendResponseHeaders(503, 0);
            }
        });
        provider.createContext("/dashscope/v1/chat/completions", exchange -> {
            try (exchange) {
                fallbackTrace.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
                fallbackBody.set(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
                byte[] reply = """
                        {"model":"qwen-real","choices":[{"message":{"role":"assistant",
                         "reasoning_content":"step-a","content":"final"}}],
                         "usage":{"prompt_tokens":100,"completion_tokens":500,"total_tokens":600,
                          "completion_tokens_details":{"reasoning_tokens":350}}}
                        """.getBytes(UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        provider.createContext("/openrouter/v1/chat/completions", exchange -> {
            try (exchange) {
                openrouterTrace.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
                exchange.getRequestBody().readAllBytes();
                String sse = ": keep-alive\n\n"
                        + "data: {\"choices\":[{\"delta\":{\"reasoning\":\"plan\"}}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{\"content\":\"done\"}}]}\n\n"
                        + "data: {\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":500,\"total_tokens\":600,"
                        + "\"completion_tokens_details\":{\"reasoning_tokens\":350}}}\n\n"
                        + "data: [DONE]\n\n";
                byte[] bytes = sse.getBytes(UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=UTF-8");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        provider.start();

        String base = "http://127.0.0.1:" + provider.getAddress().getPort();
        var providers = new ProviderRegistry(true, Map.of(
                "openai", new Provider(base + "/openai", upstreamSecret, ofSeconds(1), ofSeconds(4),
                        ofSeconds(4), ofSeconds(8), 1_000_000L, 2_000_000L, ProviderDialect.OPENAI,
                        ThinkingBudgets.DEFAULT, EndpointPaths.EMPTY, 0L, 0L, ProviderClient.MAX_RESPONSE_BYTES, null),
                "dashscope", new Provider(base + "/dashscope", upstreamSecret, ofSeconds(1), ofSeconds(4),
                        ofSeconds(4), ofSeconds(8), 1_000_000L, 2_000_000L, ProviderDialect.DASHSCOPE,
                        new ThinkingBudgets(1024, 4096, 16384), EndpointPaths.EMPTY, 0L, 0L,
                        ProviderClient.MAX_RESPONSE_BYTES, null),
                "openrouter", new Provider(base + "/openrouter", upstreamSecret, ofSeconds(1), ofSeconds(4),
                        ofSeconds(4), ofSeconds(8), 1_000_000L, 2_000_000L, ProviderDialect.OPENROUTER,
                        ThinkingBudgets.DEFAULT, EndpointPaths.EMPTY, 0L, 0L, ProviderClient.MAX_RESPONSE_BYTES, null)));

        LlmModel failoverModel = new LlmModel("reasoner-ha", "Reasoner HA", LlmModel.ModelType.CHAT,
                new LlmModel.Deployment("openai", "gpt-5"),
                new LlmModel.Deployment("dashscope", "qwen-real"),
                LlmModel.Quota.parse("OWNER", "DAILY", 100_000L, 2048),
                new LlmModel.Failover(true, List.of(503)),
                new LlmModel.Capabilities(List.of("text"), List.of("text"), 64000, 2048, true, List.of(), false,
                        new LlmModel.Thinking(LlmModel.ThinkingMode.OPTIONAL,
                                List.of("low", "medium", "high"), "none", true)),
                LlmModel.Spec.EMPTY);
        LlmModel orModel = new LlmModel("reasoner-or", "Reasoner OR", LlmModel.ModelType.CHAT,
                new LlmModel.Deployment("openrouter", "or-model"), null,
                LlmModel.Quota.parse("OWNER", "DAILY", 100_000L, 2048), null,
                new LlmModel.Capabilities(List.of("text"), List.of("text"), 64000, 2048, true, List.of(), false,
                        new LlmModel.Thinking(LlmModel.ThinkingMode.OPTIONAL,
                                List.of("low", "medium", "high"), "none", true)),
                LlmModel.Spec.EMPTY);
        LlmModel plainModel = new LlmModel("plain-chat", new LlmModel.Deployment("openai", "plain"), null,
                LlmModel.Quota.parse("OWNER", "DAILY", 100_000L, 1024), null);

        Route chatRoute = new Route("llm-chat", "/v1/chat/completions", Set.of("POST"),
                new UpstreamTarget.Llm(List.of(failoverModel, orModel, plainModel)), 0, AuthPolicy.API_KEY, null,
                new ResiliencePolicy(null, null, new CircuitBreakerPolicy(5, 1, 50, ofSeconds(30), 1)));
        ApiKey key = new ApiKey("k1", "team", GatewayConfigOrigin.digest(clientSecret),
                ApiKey.Status.ACTIVE, null, Set.of("llm-chat"));

        Clock clock = Clock.systemUTC();
        var store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(chatRoute), List.of(key)),
                clock, new GatewayConfigCapabilities(false, true, false, true, providers.ids()), null);
        var circuits = new CircuitBreakerRegistry();
        store.onReconcile(circuits::reconcile);
        metrics = new LlmMetricsRecorder(store, registry);
        TokenQuota quota = new TokenQuota() {
            @Override
            public CompletableFuture<Reservation> reserve(String route, String model, String dimension,
                                                          String identity, long limit, long tokens, Duration ttl) {
                quotaReserves.incrementAndGet();
                return CompletableFuture.completedFuture(new Reservation("d", UUID.randomUUID().toString(),
                        tokens, Long.MAX_VALUE));
            }

            @Override
            public CompletableFuture<Void> settle(Reservation reservation, long actualTokens, long costMicrounits) {
                quotaSettled.set(Math.toIntExact(actualTokens));
                quotaCost.set(Math.toIntExact(costMicrounits));
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletableFuture<Void> settle(Reservation reservation, long actualTokens) {
                return settle(reservation, actualTokens, 0);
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
        props.getLifecycle().setShutdownTimeout(ofSeconds(1));
        logs.start();
        logger.addAppender(logs);
        gateway = new NettyHttpServer(props, processor, inFlight, new GatewayLifecycleState());
        gateway.start();

        // 1. Heterogeneous primary (OPENAI) -> fallback (DASHSCOPE) failover + X-Trace-Id + no double billing
        var resp1 = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gateway.port() + "/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + clientSecret)
                .header("X-Trace-Id", "trace_ha_001")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"model":"reasoner-ha","reasoning_effort":"medium",
                         "messages":[{"role":"user","content":"solve"}]}
                        """)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(resp1.statusCode()).isEqualTo(200);
        assertThat(resp1.headers().firstValue("X-Trace-Id")).contains("trace_ha_001");
        assertThat(primaryTrace.get()).isEqualTo("trace_ha_001");
        assertThat(fallbackTrace.get()).isEqualTo("trace_ha_001");
        assertThat(JSON.readTree(primaryBody.get()).path("reasoning_effort").asText()).isEqualTo("medium");
        JsonNode fbJson = JSON.readTree(fallbackBody.get());
        assertThat(fbJson.has("reasoning_effort")).isFalse();
        assertThat(fbJson.path("enable_thinking").asBoolean()).isTrue();
        assertThat(fbJson.path("thinking_budget").asInt()).isEqualTo(4096);
        assertThat(quotaSettled).hasValue(600);
        assertThat(quotaCost).hasValue(1100);
        assertThat(resp1.body()).contains("\"reasoning_tokens\":350");

        // 2. OpenRouter SSE normalization + reasoning_tokens metric
        var resp2 = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gateway.port() + "/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + clientSecret)
                .header("X-Trace-Id", "trace_or_002")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"model":"reasoner-or","stream":true,"reasoning_effort":"low",
                         "messages":[{"role":"user","content":"stream"}]}
                        """)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(resp2.statusCode()).isEqualTo(200);
        assertThat(openrouterTrace.get()).isEqualTo("trace_or_002");
        assertThat(resp2.body()).contains(": keep-alive\n\n", "\"reasoning_content\":\"plan\"",
                "\"content\":\"done\"", "data: [DONE]\n\n").doesNotContain("\"reasoning\":\"plan\"");
        assertThat(inFlight.awaitZero(ofSeconds(3))).isTrue();
        assertThat(registry.get("argusgate.llm.tokens").tag("model", "reasoner-or")
                .tag("endpoint", "chat").tag("kind", "reasoning").counter().count()).isEqualTo(350);
        assertThat(registry.get("argusgate.llm.tokens").tag("model", "reasoner-or")
                .tag("endpoint", "chat").tag("kind", "total").counter().count()).isEqualTo(600);

        // 3. INVALID_CAPABILITY returns 400, does not reserve quota, does not trip circuit breaker
        int reservesBefore = quotaReserves.get();
        var resp3 = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gateway.port() + "/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + clientSecret)
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"model":"plain-chat","reasoning_effort":"high",
                         "messages":[{"role":"user","content":"no thinking"}]}
                        """)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(resp3.statusCode()).isEqualTo(400);
        assertThat(resp3.body()).contains("INVALID_CAPABILITY");
        assertThat(quotaReserves).hasValue(reservesBefore);
        assertThat(circuits.stateOf("llm-chat")).isEqualTo(CircuitState.CLOSED);

        assertThat(inFlight.awaitZero(ofSeconds(3))).isTrue();
        String allLogs = logs.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
        assertThat(allLogs).contains("llmEndpoint=chat", "reasoningTokens=350", "totalTokens=600");
    }
}
