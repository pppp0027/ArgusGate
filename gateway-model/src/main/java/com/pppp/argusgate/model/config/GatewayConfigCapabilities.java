package com.pppp.argusgate.model.config;

import java.util.Set;

import com.pppp.argusgate.model.route.LlmModel;

/**
 * Runtime capabilities available to configuration validation. A configuration may only
 * reference features enabled by the target gateway; the same gate is used at startup,
 * on every runtime update and before an administrator publishes a draft.
 */
public record GatewayConfigCapabilities(boolean serviceDiscovery, boolean rateLimit, boolean dubbo,
                                        boolean llm, Set<String> llmProviderIds) {
    public GatewayConfigCapabilities {
        if (llm && !rateLimit) {
            throw new IllegalArgumentException("LLM requires Redis token quota");
        }
        if (llmProviderIds == null || !llmProviderIds.stream().allMatch(LlmModel::validProviderId)) {
            throw new IllegalArgumentException("llm-provider-ids must contain only valid provider IDs");
        }
        llmProviderIds = Set.copyOf(llmProviderIds);
    }

    public GatewayConfigCapabilities(boolean serviceDiscovery, boolean rateLimit, boolean dubbo) {
        this(serviceDiscovery, rateLimit, dubbo, false, Set.of());
    }

    public GatewayConfigCapabilities(boolean serviceDiscovery, boolean rateLimit) {
        this(serviceDiscovery, rateLimit, false);
    }
}
