package com.pppp.argusgate.core.llm;

import com.pppp.argusgate.core.llm.transport.SseFrameTransform;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.UpstreamTarget;

/** Narrow per-endpoint protocol contract consumed by {@link LlmExecutionSupport}. */
interface LlmOperation {

    interface ParsedRequest {
        LlmModel model();
        boolean stream();
        long reservedTokens();
        byte[] forDeployment(LlmModel.Deployment deployment, ProviderRegistry.Provider provider);
    }

    record DecodedResponse(byte[] body, TokenUsage usage) { }

    ProviderRegistry.LlmEndpointKind endpointKind();

    ParsedRequest parse(GatewayRequest input, UpstreamTarget.Llm target);

    DecodedResponse decodeSuccess(byte[] body, ParsedRequest request, ProviderRegistry.Provider provider);

    TokenUsage decodeErrorUsage(byte[] body);

    default TokenUsage decodeStreamUsage(String eventPayload) {
        return null;
    }

    default SseFrameTransform sseTransform(ProviderRegistry.Provider provider) {
        return SseFrameTransform.IDENTITY;
    }

    default TokenUsage.Cost computeCost(TokenUsage usage, ProviderRegistry.Provider provider) {
        return usage.cost(provider.inputPriceMicrounitsPerMillion(), provider.outputPriceMicrounitsPerMillion());
    }
}
