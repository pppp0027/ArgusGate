package com.pppp.argusgate.core.llm;

import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.UpstreamTarget;

/** Strict OpenAI-compatible {@code POST /v1/embeddings} codec. */
final class EmbeddingsOperation implements LlmOperation {

    static final EmbeddingsOperation INSTANCE = new EmbeddingsOperation();
    private static final int MAX_INPUT_ITEMS = 2048;
    private static final Set<String> ENCODING_FORMATS = Set.of("float", "base64");

    private EmbeddingsOperation() { }

    @Override
    public ProviderRegistry.LlmEndpointKind endpointKind() {
        return ProviderRegistry.LlmEndpointKind.EMBEDDING;
    }

    @Override
    public ParsedRequest parse(GatewayRequest input, UpstreamTarget.Llm target) {
        ObjectNode root = LlmJson.parsePostJsonRequest(input);
        LlmModel model = LlmJson.resolveModel(root, target);
        validateInput(root.get("input"));
        if (root.has("encoding_format")) {
            JsonNode format = root.get("encoding_format");
            LlmJson.require(format.isTextual() && ENCODING_FORMATS.contains(format.textValue()));
        }
        if (root.has("dimensions")) {
            int dimensions = LlmJson.positiveInt(root.get("dimensions"));
            Integer configured = model.spec().dimension();
            if (configured != null) {
                LlmJson.requireCapability(dimensions <= configured);
            }
        }
        long reserved = (input.body().length + (LlmJson.BYTES_PER_TOKEN - 1L)) / LlmJson.BYTES_PER_TOKEN
                + LlmJson.STRUCTURE_TOKENS;
        return new Request(model, reserved, root);
    }

    private static void validateInput(JsonNode node) {
        LlmJson.require(node != null && !node.isMissingNode() && !node.isNull());
        if (node.isTextual()) {
            LlmJson.require(!node.textValue().isEmpty());
            return;
        }
        LlmJson.require(node.isArray() && !node.isEmpty() && node.size() <= MAX_INPUT_ITEMS);
        JsonNode first = node.get(0);
        if (first.isTextual()) {
            for (JsonNode item : node) {
                LlmJson.require(item.isTextual() && !item.textValue().isEmpty());
            }
        } else if (first.isIntegralNumber()) {
            for (JsonNode item : node) {
                LlmJson.require(item.isIntegralNumber() && item.canConvertToInt());
            }
        } else if (first.isArray()) {
            for (JsonNode inner : node) {
                LlmJson.require(inner.isArray() && !inner.isEmpty());
                for (JsonNode token : inner) {
                    LlmJson.require(token.isIntegralNumber() && token.canConvertToInt());
                }
            }
        } else {
            throw new GatewayException(GatewayErrorCode.BAD_REQUEST);
        }
    }

    @Override
    public DecodedResponse decodeSuccess(byte[] body, ParsedRequest request, ProviderRegistry.Provider provider) {
        ObjectNode response = LlmJson.object(body, GatewayErrorCode.BAD_GATEWAY);
        if (!response.path("data").isArray() || response.hasNonNull("error")) {
            throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
        }
        TokenUsage usage = TokenUsage.readPromptOnly(response.get("usage"));
        if (usage == null) {
            throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
        }
        return new DecodedResponse(LlmJson.encode(response.put("model", request.model().name())), usage);
    }

    @Override
    public TokenUsage decodeErrorUsage(byte[] body) {
        if (body.length == 0) {
            return null;
        }
        try {
            return TokenUsage.readPromptOnly(LlmJson.object(body, GatewayErrorCode.BAD_GATEWAY).get("usage"));
        } catch (GatewayException invalid) {
            return null;
        }
    }

    @Override
    public TokenUsage.Cost computeCost(TokenUsage usage, ProviderRegistry.Provider provider) {
        return usage.cost(provider.inputPriceMicrounitsPerMillion(), 0L);
    }

    private record Request(LlmModel model, long reservedTokens, ObjectNode tree) implements ParsedRequest {
        @Override
        public boolean stream() { return false; }

        @Override
        public byte[] forDeployment(LlmModel.Deployment deployment, ProviderRegistry.Provider provider) {
            return LlmJson.encode(tree.deepCopy().put("model", deployment.model()));
        }

        @Override
        public String toString() { return "EmbeddingsRequest[model=" + model.name() + "]"; }
    }
}
