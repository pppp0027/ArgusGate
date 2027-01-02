package com.pppp.argusgate.core.llm;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;

import com.pppp.argusgate.core.llm.quota.TokenQuota;
import com.pppp.argusgate.core.llm.transport.ProviderClient;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.resilience.CircuitBreakerRegistry;

/** Public terminal facade for LLM catalog and inference routes, delegating to {@link LlmDispatcher}. */
public final class LlmExecutor {
    private final LlmDispatcher dispatcher;

    public LlmExecutor(ProviderRegistry providers, ProviderClient client, TokenQuota quota,
                       CircuitBreakerRegistry circuits, ScheduledExecutorService timers,
                       Clock clock, LlmMetrics metrics) {
        LlmCatalogResponder catalog = new LlmCatalogResponder(circuits);
        LlmExecutionSupport support = new LlmExecutionSupport(providers, client, quota, circuits, timers, clock, metrics);
        this.dispatcher = new LlmDispatcher(catalog, support, Map.of(
                "/v1/chat/completions", ChatCompletions.INSTANCE,
                "/v1/embeddings", EmbeddingsOperation.INSTANCE,
                "/v1/rerank", RerankOperation.INSTANCE,
                "/v1/images/generations", ImageGenerationsOperation.INSTANCE));
    }

    public CompletableFuture<GatewayResponse> execute(RequestContext context) {
        return dispatcher.dispatch(context);
    }
}
