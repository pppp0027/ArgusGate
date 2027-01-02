package com.pppp.argusgate.core.llm;

import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.UpstreamTarget;

/**
 * OpenAI-compatible {@code POST /v1/images/generations} codec for synchronous image upstreams.
 * Quota and cost are accounted in integer image counts and microunits per image.
 */
final class ImageGenerationsOperation implements LlmOperation {

    static final ImageGenerationsOperation INSTANCE = new ImageGenerationsOperation();
    static final int MAX_PROMPT_LENGTH = 16_384;
    static final int DEFAULT_MAX_IMAGES = 4;
    private static final Set<String> RESPONSE_FORMATS = Set.of("url", "b64_json");

    private ImageGenerationsOperation() { }

    @Override
    public ProviderRegistry.LlmEndpointKind endpointKind() {
        return ProviderRegistry.LlmEndpointKind.IMAGE_GEN;
    }

    @Override
    public ParsedRequest parse(GatewayRequest input, UpstreamTarget.Llm target) {
        ObjectNode root = LlmJson.parsePostJsonRequest(input);
        LlmModel model = LlmJson.resolveModel(root, target);
        JsonNode promptNode = root.get("prompt");
        LlmJson.require(promptNode != null && promptNode.isTextual()
                && !promptNode.textValue().isBlank() && promptNode.textValue().length() <= MAX_PROMPT_LENGTH);
        int maxImages = model.spec().maxImages() != null ? model.spec().maxImages() : DEFAULT_MAX_IMAGES;
        int n = 1;
        if (root.has("n")) {
            n = LlmJson.positiveInt(root.get("n"));
            LlmJson.requireCapability(n <= maxImages);
        }
        if (root.has("size")) {
            JsonNode sizeNode = root.get("size");
            LlmJson.require(sizeNode.isTextual() && !sizeNode.textValue().isBlank());
            if (!model.spec().sizes().isEmpty()) {
                LlmJson.requireCapability(model.spec().sizes().contains(sizeNode.textValue()));
            }
        }
        if (root.has("quality")) {
            JsonNode qualityNode = root.get("quality");
            LlmJson.require(qualityNode.isTextual() && !qualityNode.textValue().isBlank());
            if (!model.spec().qualities().isEmpty()) {
                LlmJson.requireCapability(model.spec().qualities().contains(qualityNode.textValue()));
            }
        }
        if (root.has("response_format")) {
            JsonNode formatNode = root.get("response_format");
            LlmJson.require(formatNode.isTextual() && RESPONSE_FORMATS.contains(formatNode.textValue()));
        }
        return new Request(model, n, root);
    }

    @Override
    public DecodedResponse decodeSuccess(byte[] body, ParsedRequest request, ProviderRegistry.Provider provider) {
        ObjectNode response = LlmJson.object(body, GatewayErrorCode.BAD_GATEWAY);
        JsonNode data = response.get("data");
        if (data == null || !data.isArray() || data.isEmpty() || response.hasNonNull("error")) {
            throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
        }
        return new DecodedResponse(LlmJson.encode(response), TokenUsage.units(data.size()));
    }

    @Override
    public TokenUsage decodeErrorUsage(byte[] body) {
        return null;
    }

    @Override
    public TokenUsage.Cost computeCost(TokenUsage usage, ProviderRegistry.Provider provider) {
        return TokenUsage.unitCost(usage.total(), provider.imagePriceMicrounitsPerImage());
    }

    private record Request(LlmModel model, long reservedTokens, ObjectNode tree) implements ParsedRequest {
        @Override
        public boolean stream() { return false; }

        @Override
        public byte[] forDeployment(LlmModel.Deployment deployment, ProviderRegistry.Provider provider) {
            return LlmJson.encode(tree.deepCopy().put("model", deployment.model()));
        }

        @Override
        public String toString() { return "ImageGenerationsRequest[n=" + reservedTokens + "]"; }
    }
}
