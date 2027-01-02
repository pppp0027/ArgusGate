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
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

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
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.core.server.NettyHttpServer;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.Duration.ofSeconds;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(20)
class LlmNonChatEndpointsIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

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

    @Test
    void routesEmbeddingsRerankWithDashScopeAndLargeB64ImageGenerationsEndToEnd() throws Exception {
        AtomicInteger embPrimaryCalls = new AtomicInteger();
        AtomicReference<String> embTrace = new AtomicReference<>();
        AtomicReference<String> dashRerankBody = new AtomicReference<>();
        AtomicReference<String> stdRerankBody = new AtomicReference<>();
        AtomicInteger imgFailNext = new AtomicInteger();
        AtomicLong lastSettledTokens = new AtomicLong();
        AtomicLong lastSettledCost = new AtomicLong();
        AtomicInteger releases = new AtomicInteger();
        AtomicLong lastReserved = new AtomicLong();

        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.setExecutor(workers);

        // Embeddings: primary 503 -> fallback 200
        provider.createContext("/openai/v1/embeddings", exchange -> {
            try (exchange) {
                embPrimaryCalls.incrementAndGet();
                embTrace.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(503, 0);
            }
        });
        provider.createContext("/backup/v1/embeddings", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] reply = """
                        {"object":"list","model":"emb-backup-real",
                         "data":[{"object":"embedding","index":0,"embedding":[0.1,0.2]}],
                         "usage":{"prompt_tokens":42,"total_tokens":42}}
                        """.getBytes(UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });

        // Rerank: standard & DashScope
        provider.createContext("/openai/v1/rerank", exchange -> {
            try (exchange) {
                stdRerankBody.set(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
                byte[] reply = """
                        {"id":"rr-std","results":[{"index":1,"score":0.4},{"index":0,"score":0.95}],
                         "usage":{"total_tokens":120}}
                        """.getBytes(UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        provider.createContext("/dashscope/api/v1/services/rerank/text-rerank/text-rerank", exchange -> {
            try (exchange) {
                dashRerankBody.set(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
                byte[] reply = """
                        {"request_id":"ds-req-1",
                         "output":{"results":[{"index":0,"relevance_score":0.2},{"index":1,"relevance_score":0.88}]},
                         "usage":{"total_tokens":250}}
                        """.getBytes(UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });

        // Images: supports >4 MiB b64_json payload and error release
        provider.createContext("/openai/v1/images/generations", exchange -> {
            try (exchange) {
                String req = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
                if (imgFailNext.getAndSet(0) > 0) {
                    exchange.sendResponseHeaders(400, 0);
                    return;
                }
                String payload = req.contains("b64_json")
                        ? "{\"created\":1735689600,\"data\":[{\"b64_json\":\"" + "A".repeat(5 * 1024 * 1024) + "\"},"
                        + "{\"b64_json\":\"BBBB\"}]}"
                        : "{\"created\":1735689600,\"data\":[{\"url\":\"https://cdn.example.invalid/1.png\"}]}";
                byte[] reply = payload.getBytes(UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        provider.start();

        String base = "http://127.0.0.1:" + provider.getAddress().getPort();
        var providers = new ProviderRegistry(true, Map.of(
                "openai", new Provider(base + "/openai", upstreamSecret, ofSeconds(1), ofSeconds(5),
                        ofSeconds(5), ofSeconds(10), 1_000_000L, 2_000_000L, ProviderDialect.OPENAI,
                        ThinkingBudgets.DEFAULT, EndpointPaths.EMPTY, 40_000L, 0L, 8 * 1024 * 1024, null),
                "backup", new Provider(base + "/backup", upstreamSecret, ofSeconds(1), ofSeconds(5),
                        ofSeconds(5), ofSeconds(10), 500_000L, 0L, ProviderDialect.OPENAI,
                        ThinkingBudgets.DEFAULT, EndpointPaths.EMPTY, 0L, 0L, ProviderClient.MAX_RESPONSE_BYTES, null),
                "dashscope", new Provider(base + "/dashscope", upstreamSecret, ofSeconds(1), ofSeconds(5),
                        ofSeconds(5), ofSeconds(10), 100_000L, 0L, ProviderDialect.DASHSCOPE,
                        ThinkingBudgets.DEFAULT, EndpointPaths.EMPTY, 0L, 1_500L,
                        ProviderClient.MAX_RESPONSE_BYTES, null)));

        LlmModel embModel = new LlmModel("emb-small", "Emb Small", LlmModel.ModelType.EMBEDDING,
                new LlmModel.Deployment("openai", "emb-main"),
                new LlmModel.Deployment("backup", "emb-backup-real"),
                LlmModel.Quota.parse("OWNER", "DAILY", 100_000L, null),
                new LlmModel.Failover(true, List.of(503)), null,
                new LlmModel.Spec(1536, null, List.of(), List.of(), null));

        LlmModel stdRerank = new LlmModel("rerank-std", null, LlmModel.ModelType.RERANK,
                new LlmModel.Deployment("openai", "bge-reranker"), null,
                LlmModel.Quota.parse("OWNER", "DAILY", 100_000L, null), null, null,
                new LlmModel.Spec(null, 3, List.of(), List.of(), null));
        LlmModel dashRerank = new LlmModel("rerank-dash", null, LlmModel.ModelType.RERANK,
                new LlmModel.Deployment("dashscope", "gte-rerank-v2"), null,
                LlmModel.Quota.parse("OWNER", "DAILY", 100_000L, null), null, null,
                new LlmModel.Spec(null, 10, List.of(), List.of(), null));

        LlmModel imgModel = new LlmModel("img-gen-1", null, LlmModel.ModelType.IMAGE_GEN,
                new LlmModel.Deployment("openai", "gpt-image-1"), null,
                LlmModel.Quota.parse("OWNER", "DAILY", 50L, null), null, null,
                new LlmModel.Spec(null, null, List.of("1024x1024", "1536x1024"),
                        List.of("low", "medium", "high"), 2));

        Route embRoute = new Route("llm-emb", "/v1/embeddings", Set.of("POST"),
                new UpstreamTarget.Llm(List.of(embModel)), 0, AuthPolicy.API_KEY);
        Route rerankRoute = new Route("llm-rerank", "/v1/rerank", Set.of("POST"),
                new UpstreamTarget.Llm(List.of(stdRerank, dashRerank)), 0, AuthPolicy.API_KEY);
        Route imgRoute = new Route("llm-img", "/v1/images/generations", Set.of("POST"),
                new UpstreamTarget.Llm(List.of(imgModel)), 0, AuthPolicy.API_KEY);
        ApiKey key = new ApiKey("k1", "team", GatewayConfigOrigin.digest(clientSecret),
                ApiKey.Status.ACTIVE, null, Set.of("llm-emb", "llm-rerank", "llm-img"));

        Clock clock = Clock.systemUTC();
        var store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(embRoute, rerankRoute, imgRoute), List.of(key)),
                clock, new GatewayConfigCapabilities(false, true, false, true, providers.ids()), null);
        var circuits = new CircuitBreakerRegistry();
        store.onReconcile(circuits::reconcile);
        metrics = new LlmMetricsRecorder(store, registry);
        TokenQuota quota = new TokenQuota() {
            @Override
            public CompletableFuture<Reservation> reserve(String r, String m, String d, String id,
                                                          long limit, long tokens, Duration ttl) {
                lastReserved.set(tokens);
                return CompletableFuture.completedFuture(new Reservation("k", UUID.randomUUID().toString(),
                        tokens, Long.MAX_VALUE));
            }

            @Override
            public CompletableFuture<Void> settle(Reservation reservation, long actualTokens, long costMicrounits) {
                lastSettledTokens.set(actualTokens);
                lastSettledCost.set(costMicrounits);
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletableFuture<Void> settle(Reservation reservation, long actualTokens) {
                return settle(reservation, actualTokens, 0);
            }

            @Override
            public CompletableFuture<Void> release(Reservation reservation) {
                releases.incrementAndGet();
                return CompletableFuture.completedFuture(null);
            }
        };
        var executor = new LlmExecutor(providers, providerClient, quota, circuits, timers, clock, metrics);
        var processor = new GatewayRequestProcessor(store, List.of(new AccessLogFilter(), new RouteFilter(),
                new ApiKeyFilter()), executor::execute, new GatewayErrors(JSON), inFlight, GatewayMetrics.NOOP);
        var props = new GatewayProperties();
        props.getServer().setPort(0);
        props.getLifecycle().setShutdownTimeout(ofSeconds(1));
        gateway = new NettyHttpServer(props, processor, inFlight, new GatewayLifecycleState());
        gateway.start();

        // AC-7: Embeddings failover + logical model rewrite + X-Trace-Id + dimensions capability guard
        var embResp = post("/v1/embeddings", "trace_emb_1", """
                {"model":"emb-small","input":["chunk 1","chunk 2"],"dimensions":512}
                """);
        assertThat(embResp.statusCode()).isEqualTo(200);
        assertThat(embPrimaryCalls).hasValue(1);
        assertThat(embTrace.get()).isEqualTo("trace_emb_1");
        assertThat(JSON.readTree(embResp.body()).path("model").asText()).isEqualTo("emb-small");
        assertThat(lastSettledTokens).hasValue(42L);
        assertThat(lastSettledCost).hasValue(21L); // ceil(42 * 500_000 / 1_000_000) = 21

        var embTooWide = post("/v1/embeddings", "trace_emb_2", """
                {"model":"emb-small","input":"hello","dimensions":3072}
                """);
        assertThat(embTooWide.statusCode()).isEqualTo(400);
        assertThat(embTooWide.body()).contains("INVALID_CAPABILITY");

        // AC-8: Standard rerank with top_n > documents.size() clamped cleanly + descending sort
        var stdResp = post("/v1/rerank", "trace_rr_1", """
                {"model":"rerank-std","query":"q","documents":["doc0","doc1"],"top_n":10}
                """);
        assertThat(stdResp.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(stdRerankBody.get()).path("top_n").asInt()).isEqualTo(2);
        JsonNode stdOut = JSON.readTree(stdResp.body());
        assertThat(stdOut.path("model").asText()).isEqualTo("rerank-std");
        assertThat(stdOut.path("results").get(0).path("index").asInt()).isEqualTo(0);
        assertThat(stdOut.path("results").get(0).path("relevance_score").asDouble()).isEqualTo(0.95);
        assertThat(stdOut.path("results").get(1).path("index").asInt()).isEqualTo(1);

        // AC-8: DashScope rerank dialect translation + per-call fixed cost
        var dsResp = post("/v1/rerank", "trace_rr_2", """
                {"model":"rerank-dash","query":"find","documents":["a","b"],"top_n":2}
                """);
        assertThat(dsResp.statusCode()).isEqualTo(200);
        JsonNode dsReq = JSON.readTree(dashRerankBody.get());
        assertThat(dsReq.path("input").path("query").asText()).isEqualTo("find");
        assertThat(dsReq.path("parameters").path("top_n").asInt()).isEqualTo(2);
        assertThat(dsReq.path("parameters").path("return_documents").asBoolean()).isFalse();
        JsonNode dsOut = JSON.readTree(dsResp.body());
        assertThat(dsOut.path("model").asText()).isEqualTo("rerank-dash");
        assertThat(dsOut.path("results").get(0).path("index").asInt()).isEqualTo(1);
        assertThat(dsOut.path("usage").path("total_tokens").asInt()).isEqualTo(250);
        assertThat(lastSettledTokens).hasValue(250L);
        assertThat(lastSettledCost).hasValue(1_500L);

        // AC-8: Invalid top_n <= 0 or > max-documents returns 400
        assertThat(post("/v1/rerank", "t", """
                {"model":"rerank-std","query":"q","documents":["a"],"top_n":0}
                """).statusCode()).isEqualTo(400);
        assertThat(post("/v1/rerank", "t", """
                {"model":"rerank-std","query":"q","documents":["a","b","c","d"]}
                """).statusCode()).isEqualTo(400);

        // AC-9: Images >4 MiB b64_json succeeds, accounts image count and integer microunits cost
        var imgResp = post("/v1/images/generations", "trace_img_1", """
                {"model":"img-gen-1","prompt":"shiba coding","n":2,"size":"1024x1024","quality":"medium","response_format":"b64_json"}
                """);
        assertThat(imgResp.statusCode()).isEqualTo(200);
        assertThat(imgResp.body().length()).isGreaterThan(5 * 1024 * 1024);
        assertThat(lastReserved).hasValue(2L);
        assertThat(lastSettledTokens).hasValue(2L);
        assertThat(lastSettledCost).hasValue(80_000L); // 2 * 40_000

        // AC-9: Invalid size/quality/n returns 400 INVALID_CAPABILITY; upstream 400 releases quota
        var badSize = post("/v1/images/generations", "t", """
                {"model":"img-gen-1","prompt":"shiba","size":"512x512"}
                """);
        assertThat(badSize.statusCode()).isEqualTo(400);
        assertThat(badSize.body()).contains("INVALID_CAPABILITY");

        var badQuality = post("/v1/images/generations", "t", """
                {"model":"img-gen-1","prompt":"shiba","quality":"hd"}
                """);
        assertThat(badQuality.statusCode()).isEqualTo(400);
        assertThat(badQuality.body()).contains("INVALID_CAPABILITY");

        imgFailNext.set(1);
        int releasesBefore = releases.get();
        assertThat(post("/v1/images/generations", "t", """
                {"model":"img-gen-1","prompt":"shiba","n":1}
                """).statusCode()).isEqualTo(400);
        assertThat(releases).hasValue(releasesBefore + 1);
    }

    private HttpResponse<String> post(String path, String traceId, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gateway.port() + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + clientSecret)
                .header("X-Trace-Id", traceId)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
