package com.pppp.argusgate.core.llm;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.UpstreamTarget;

/**
 * Unified {@code POST /v1/rerank} codec supporting standard Cohere/Jina/vLLM/SiliconFlow
 * upstreams as well as DashScope native rerank translation.
 */
final class RerankOperation implements LlmOperation {

    static final RerankOperation INSTANCE = new RerankOperation();
    static final int DEFAULT_MAX_DOCUMENTS = 256;

    private RerankOperation() { }

    @Override
    public ProviderRegistry.LlmEndpointKind endpointKind() {
        return ProviderRegistry.LlmEndpointKind.RERANK;
    }

    @Override
    public ParsedRequest parse(GatewayRequest input, UpstreamTarget.Llm target) {
        ObjectNode root = LlmJson.parsePostJsonRequest(input);
        LlmModel model = LlmJson.resolveModel(root, target);
        JsonNode queryNode = root.get("query");
        LlmJson.require(queryNode != null && queryNode.isTextual() && !queryNode.textValue().isEmpty());
        JsonNode docsNode = root.get("documents");
        int maxDocs = model.spec().maxDocuments() != null ? model.spec().maxDocuments() : DEFAULT_MAX_DOCUMENTS;
        LlmJson.require(docsNode != null && docsNode.isArray() && !docsNode.isEmpty() && docsNode.size() <= maxDocs);
        List<String> documents = new ArrayList<>(docsNode.size());
        for (JsonNode doc : docsNode) {
            LlmJson.require(doc.isTextual() && !doc.textValue().isEmpty());
            documents.add(doc.textValue());
        }
        Integer effectiveTopN = null;
        if (root.has("top_n")) {
            int requested = LlmJson.positiveInt(root.get("top_n"));
            // Clamp top_n > documents.size() instead of rejecting valid standard client requests.
            effectiveTopN = Math.min(requested, documents.size());
        }
        long reserved = (input.body().length + (LlmJson.BYTES_PER_TOKEN - 1L)) / LlmJson.BYTES_PER_TOKEN
                + LlmJson.STRUCTURE_TOKENS;
        return new Request(model, reserved, queryNode.textValue(), List.copyOf(documents), effectiveTopN, root);
    }

    @Override
    public DecodedResponse decodeSuccess(byte[] body, ParsedRequest rawRequest, ProviderRegistry.Provider provider) {
        Request request = (Request) rawRequest;
        ObjectNode response = LlmJson.object(body, GatewayErrorCode.BAD_GATEWAY);
        if (response.hasNonNull("error")) {
            throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
        }
        JsonNode rawResults;
        TokenUsage usage;
        String id;
        if (provider.dialect() == ProviderRegistry.ProviderDialect.DASHSCOPE) {
            if (response.hasNonNull("code") && !response.path("code").asText().isEmpty()) {
                throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
            }
            rawResults = response.path("output").path("results");
            usage = TokenUsage.readTotalOnly(response.get("usage"));
            id = response.path("request_id").isTextual()
                    ? response.path("request_id").textValue() : "rerank-" + UUID.randomUUID();
        } else {
            rawResults = response.path("results");
            usage = TokenUsage.readTotalOnly(response.get("usage"));
            id = response.path("id").isTextual()
                    ? response.path("id").textValue() : "rerank-" + UUID.randomUUID();
        }
        if (!rawResults.isArray()) {
            throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
        }
        List<ScoredItem> items = new ArrayList<>(rawResults.size());
        int docCount = request.documents().size();
        for (JsonNode item : rawResults) {
            if (!item.isObject()) {
                throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
            }
            JsonNode indexNode = item.get("index");
            if (indexNode == null || !indexNode.isIntegralNumber() || !indexNode.canConvertToInt()) {
                throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
            }
            int idx = indexNode.intValue();
            if (idx < 0 || idx >= docCount) {
                throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
            }
            JsonNode scoreNode = item.has("relevance_score") ? item.get("relevance_score") : item.get("score");
            if (scoreNode == null || !scoreNode.isNumber()) {
                throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
            }
            items.add(new ScoredItem(idx, scoreNode.decimalValue()));
        }
        items.sort(Comparator.comparing(ScoredItem::score).reversed().thenComparingInt(ScoredItem::index));
        if (request.effectiveTopN() != null && items.size() > request.effectiveTopN()) {
            items = items.subList(0, request.effectiveTopN());
        }

        ObjectNode normalized = LlmJson.MAPPER.createObjectNode();
        normalized.put("id", id);
        normalized.put("model", request.model().name());
        ArrayNode resultsArray = normalized.putArray("results");
        for (ScoredItem item : items) {
            ObjectNode entry = resultsArray.addObject();
            entry.put("index", item.index());
            entry.put("relevance_score", item.score());
        }
        if (usage != null) {
            normalized.putObject("usage").put("total_tokens", usage.total());
        }
        return new DecodedResponse(LlmJson.encode(normalized), usage);
    }

    @Override
    public TokenUsage decodeErrorUsage(byte[] body) {
        if (body.length == 0) {
            return null;
        }
        try {
            return TokenUsage.readTotalOnly(LlmJson.object(body, GatewayErrorCode.BAD_GATEWAY).get("usage"));
        } catch (GatewayException invalid) {
            return null;
        }
    }

    @Override
    public TokenUsage.Cost computeCost(TokenUsage usage, ProviderRegistry.Provider provider) {
        if (provider.rerankPriceMicrounitsPerCall() > 0) {
            return TokenUsage.fixedCost(provider.rerankPriceMicrounitsPerCall());
        }
        return usage.cost(provider.inputPriceMicrounitsPerMillion(), 0L);
    }

    private record ScoredItem(int index, BigDecimal score) { }

    private record Request(LlmModel model, long reservedTokens, String query, List<String> documents,
                           Integer effectiveTopN, ObjectNode tree) implements ParsedRequest {
        @Override
        public boolean stream() { return false; }

        @Override
        public byte[] forDeployment(LlmModel.Deployment deployment, ProviderRegistry.Provider provider) {
            if (provider.dialect() == ProviderRegistry.ProviderDialect.DASHSCOPE) {
                ObjectNode payload = LlmJson.MAPPER.createObjectNode();
                payload.put("model", deployment.model());
                ObjectNode input = payload.putObject("input");
                input.put("query", query);
                ArrayNode docs = input.putArray("documents");
                for (String doc : documents) {
                    docs.add(doc);
                }
                ObjectNode params = payload.putObject("parameters");
                params.put("top_n", effectiveTopN != null ? effectiveTopN : documents.size());
                params.put("return_documents", false);
                return LlmJson.encode(payload);
            }
            ObjectNode copy = tree.deepCopy();
            copy.put("model", deployment.model());
            if (effectiveTopN != null) {
                copy.put("top_n", effectiveTopN);
            }
            return LlmJson.encode(copy);
        }

        @Override
        public String toString() { return "RerankRequest[docs=" + documents.size() + "]"; }
    }
}
