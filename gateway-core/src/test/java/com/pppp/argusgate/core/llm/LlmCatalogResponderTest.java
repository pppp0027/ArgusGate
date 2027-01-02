package com.pppp.argusgate.core.llm;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.auth.ApiKeyFilter;
import com.pppp.argusgate.core.config.GatewayConfigOrigin;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrors;
import com.pppp.argusgate.core.filter.AccessLogFilter;
import com.pppp.argusgate.core.lifecycle.InFlightRequests;
import com.pppp.argusgate.core.management.ConfigSnapshotEndpoint;
import com.pppp.argusgate.core.observability.GatewayMetrics;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayRequestProcessor;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;
import com.pppp.argusgate.core.resilience.CircuitDecision;
import com.pppp.argusgate.core.resilience.CircuitResult;
import com.pppp.argusgate.core.resilience.CircuitState;
import com.pppp.argusgate.core.route.RouteFilter;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LlmCatalogResponderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final String chatOnlySecret = UUID.randomUUID().toString();
    private final String fullAccessSecret = UUID.randomUUID().toString();
    private final String noCatalogSecret = UUID.randomUUID().toString();

    @Test
    void filtersModelsByAllowedRoutesRedactsPrivateFieldsAndTracksCircuitHealth() throws Exception {
        Instant now = Instant.parse("2026-06-01T00:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);

        LlmModel chatModel = new LlmModel(
                "gpt-5.4-mini",
                "GPT-5.4 Mini",
                LlmModel.ModelType.CHAT,
                new LlmModel.Deployment("openai-primary", "secret-upstream-chat-id"),
                new LlmModel.Deployment("backup-provider", "secret-fallback-chat-id"),
                LlmModel.Quota.parse("OWNER", "DAILY", 10_000_000L, 16384),
                new LlmModel.Failover(true, List.of(503)),
                new LlmModel.Capabilities(
                        List.of("text", "image"),
                        List.of("text"),
                        272000,
                        16384,
                        true,
                        List.of("json_object", "json_schema"),
                        false,
                        new LlmModel.Thinking(LlmModel.ThinkingMode.OPTIONAL,
                                List.of("low", "medium", "high"), "none", true)),
                LlmModel.Spec.EMPTY);

        LlmModel embModel = new LlmModel(
                "text-embedding-3-small",
                "Text Embedding 3 Small",
                LlmModel.ModelType.EMBEDDING,
                new LlmModel.Deployment("openai-primary", "secret-emb-id"),
                null,
                LlmModel.Quota.parse("OWNER", "DAILY", 50_000_000L, null),
                null,
                new LlmModel.Capabilities(List.of("text"), List.of("text"), 8191, null,
                        false, List.of(), false, LlmModel.Thinking.NONE),
                new LlmModel.Spec(1536, null, List.of(), List.of(), null));

        LlmModel rerankModel = new LlmModel(
                "gte-rerank-v2",
                null,
                LlmModel.ModelType.RERANK,
                new LlmModel.Deployment("dashscope-primary", "secret-rerank-id"),
                null,
                LlmModel.Quota.parse("OWNER", "DAILY", 5_000_000L, null),
                null,
                null,
                new LlmModel.Spec(null, 256, List.of(), List.of(), null));

        LlmModel imageModel = new LlmModel(
                "gpt-image-1",
                "GPT Image 1",
                LlmModel.ModelType.IMAGE_GEN,
                new LlmModel.Deployment("openai-primary", "secret-img-id"),
                null,
                LlmModel.Quota.parse("OWNER", "DAILY", 200L, null),
                null,
                null,
                new LlmModel.Spec(null, null, List.of("1024x1024", "1536x1024"),
                        List.of("low", "medium", "high"), 4));

        Route catalogRoute = new Route("llm-models", "/v1/models", Set.of("GET"),
                UpstreamTarget.LlmCatalog.INSTANCE, 0, AuthPolicy.API_KEY);
        Route chatRoute = new Route("llm-chat", "/v1/chat/completions", Set.of("POST"),
                new UpstreamTarget.Llm(List.of(chatModel)), 0, AuthPolicy.API_KEY, null,
                new ResiliencePolicy(null, null, new CircuitBreakerPolicy(5, 1, 50, Duration.ofSeconds(30), 1)));
        Route embRoute = new Route("llm-emb", "/v1/embeddings", Set.of("POST"),
                new UpstreamTarget.Llm(List.of(embModel)), 0, AuthPolicy.API_KEY);
        Route rerankRoute = new Route("llm-rerank", "/v1/rerank", Set.of("POST"),
                new UpstreamTarget.Llm(List.of(rerankModel)), 0, AuthPolicy.API_KEY);
        Route imageRoute = new Route("llm-img", "/v1/images/generations", Set.of("POST"),
                new UpstreamTarget.Llm(List.of(imageModel)), 0, AuthPolicy.API_KEY);

        ApiKey chatOnlyKey = new ApiKey("key-chat", "app-a", GatewayConfigOrigin.digest(chatOnlySecret),
                ApiKey.Status.ACTIVE, null, Set.of("llm-models", "llm-chat"));
        ApiKey fullKey = new ApiKey("key-full", "app-b", GatewayConfigOrigin.digest(fullAccessSecret),
                ApiKey.Status.ACTIVE, null, Set.of("llm-models", "llm-chat", "llm-emb", "llm-rerank", "llm-img"));
        ApiKey noCatalogKey = new ApiKey("key-nocat", "app-c", GatewayConfigOrigin.digest(noCatalogSecret),
                ApiKey.Status.ACTIVE, null, Set.of("llm-chat"));

        GatewayConfigCandidate candidate = new GatewayConfigCandidate(
                List.of(catalogRoute, chatRoute, embRoute, rerankRoute, imageRoute),
                List.of(chatOnlyKey, fullKey, noCatalogKey));
        GatewayConfigStore store = new GatewayConfigStore(candidate, clock,
                new GatewayConfigCapabilities(false, true, false, true,
                        Set.of("openai-primary", "backup-provider", "dashscope-primary")), null);
        CircuitBreakerRegistry circuits = new CircuitBreakerRegistry();
        store.onReconcile(circuits::reconcile);
        LlmCatalogResponder responder = new LlmCatalogResponder(circuits);
        GatewayRequestProcessor processor = new GatewayRequestProcessor(
                store,
                List.of(new AccessLogFilter(), new RouteFilter(), new ApiKeyFilter()),
                responder::respond,
                new GatewayErrors(JSON),
                new InFlightRequests(),
                GatewayMetrics.NOOP);

        // Chat-only key via Authorization Bearer sees only chat model
        GatewayResponse chatOnlyResp = processor.process(new GatewayRequest("GET", URI.create("/v1/models"),
                Map.of("Authorization", List.of("Bearer " + chatOnlySecret)), new byte[0], "127.0.0.1", "t1")).join();
        assertThat(chatOnlyResp.status()).isEqualTo(200);
        String chatOnlyBody = new String(chatOnlyResp.body(), StandardCharsets.UTF_8);
        assertThat(chatOnlyBody).doesNotContain("secret-upstream-chat-id", "secret-fallback-chat-id",
                "backup-provider", "token-limit", "10000000");
        JsonNode chatOnlyJson = JSON.readTree(chatOnlyBody);
        assertThat(chatOnlyJson.path("object").asText()).isEqualTo("list");
        assertThat(chatOnlyJson.path("data")).hasSize(1);
        JsonNode first = chatOnlyJson.path("data").get(0);
        assertThat(first.path("id").asText()).isEqualTo("gpt-5.4-mini");
        assertThat(first.path("object").asText()).isEqualTo("model");
        assertThat(first.path("owned_by").asText()).isEqualTo("openai-primary");
        assertThat(first.path("display_name").asText()).isEqualTo("GPT-5.4 Mini");
        assertThat(first.path("model_type").asText()).isEqualTo("chat");
        assertThat(first.path("status").asText()).isEqualTo("healthy");
        assertThat(first.path("capabilities").path("thinking").path("mode").asText()).isEqualTo("OPTIONAL");
        assertThat(first.path("capabilities").path("thinking").path("default_effort").asText()).isEqualTo("none");
        assertThat(first.path("spec").isObject()).isTrue();
        assertThat(first.path("spec")).isEmpty();

        // Full key via X-API-Key sees all 4 model types
        GatewayResponse fullResp = processor.process(new GatewayRequest("GET", URI.create("/v1/models"),
                Map.of("X-API-Key", List.of(fullAccessSecret)), new byte[0], "127.0.0.1", "t2")).join();
        assertThat(fullResp.status()).isEqualTo(200);
        JsonNode fullData = JSON.readTree(fullResp.body()).path("data");
        assertThat(fullData).hasSize(4);
        assertThat(fullData.toString()).contains("\"dimension\":1536", "\"max_documents\":256",
                "\"sizes\":[\"1024x1024\",\"1536x1024\"]", "\"max_images\":4", "\"default_effort\":\"none\"");

        // Opening circuit breaker on llm-chat transitions only chat model status to degraded
        CircuitDecision.Allowed admission = (CircuitDecision.Allowed) circuits.admit(store.current(), "llm-chat", now);
        circuits.record("llm-chat", admission, CircuitResult.FAILURE, now);
        assertThat(circuits.stateOf("llm-chat")).isEqualTo(CircuitState.OPEN);
        assertThat(circuits.stateOf("llm-emb")).isEqualTo(CircuitState.DISABLED);

        GatewayResponse degradedResp = processor.process(new GatewayRequest("GET", URI.create("/v1/models"),
                Map.of("Authorization", List.of("Bearer " + fullAccessSecret)), new byte[0], "127.0.0.1", "t3")).join();
        JsonNode degradedData = JSON.readTree(degradedResp.body()).path("data");
        for (JsonNode item : degradedData) {
            String expected = "gpt-5.4-mini".equals(item.path("id").asText()) ? "degraded" : "healthy";
            assertThat(item.path("status").asText()).isEqualTo(expected);
        }

        // Key without llm-models route permission receives 403
        GatewayResponse forbidden = processor.process(new GatewayRequest("GET", URI.create("/v1/models"),
                Map.of("Authorization", List.of("Bearer " + noCatalogSecret)), new byte[0], "127.0.0.1", "t4")).join();
        assertThat(forbidden.status()).isEqualTo(403);

        // Missing key receives 401
        GatewayResponse unauthorized = processor.process(new GatewayRequest("GET", URI.create("/v1/models"),
                Map.of(), new byte[0], "127.0.0.1", "t5")).join();
        assertThat(unauthorized.status()).isEqualTo(401);

        // Unexpected query string receives 400
        GatewayResponse badQuery = processor.process(new GatewayRequest("GET", URI.create("/v1/models?extra=1"),
                Map.of("Authorization", List.of("Bearer " + chatOnlySecret)), new byte[0], "127.0.0.1", "t6")).join();
        assertThat(badQuery.status()).isEqualTo(400);

        // Config snapshot exposes LLM_CATALOG cleanly
        var snapshotJson = JSON.writeValueAsString(new ConfigSnapshotEndpoint(store).snapshot());
        assertThat(snapshotJson).contains("\"targetKind\":\"LLM_CATALOG\"", "\"targetKind\":\"LLM\"");
    }
}
