package com.pppp.argusgate.core.llm;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.llm.transport.SseFrameTransform;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.UpstreamTarget;

/** Strict, lossless Chat Completions codec with dialect translation and multimodal validation. */
final class ChatCompletions implements LlmOperation {

    static final ChatCompletions INSTANCE = new ChatCompletions();
    static final int BYTES_PER_TOKEN = LlmJson.BYTES_PER_TOKEN;
    static final int STRUCTURE_TOKENS = LlmJson.STRUCTURE_TOKENS;
    static final long ESTIMATED_TOKENS_PER_IMAGE = 1024L;
    static final int MAX_IMAGES_PER_REQUEST = 10;
    static final int MAX_DECODED_IMAGE_BYTES = 20 * 1024 * 1024;
    private static final Set<String> IMAGE_DETAILS = Set.of("auto", "low", "high");
    private static final Set<String> ALLOWED_IMAGE_MIMES = Set.of("png", "jpeg", "jpg", "webp", "gif", "bmp");

    private ChatCompletions() { }

    @Override
    public ProviderRegistry.LlmEndpointKind endpointKind() {
        return ProviderRegistry.LlmEndpointKind.CHAT;
    }

    @Override
    public Request parse(GatewayRequest input, UpstreamTarget.Llm target) {
        return parseRequest(input, target);
    }

    static Request parseRequest(GatewayRequest input, UpstreamTarget.Llm target) {
        ObjectNode root = LlmJson.parsePostJsonRequest(input);
        LlmModel model = LlmJson.resolveModel(root, target);
        JsonNode messages = root.path("messages");
        LlmJson.require(messages.isArray() && !messages.isEmpty());
        long imageUrlBytes = 0L;
        int imageCount = 0;
        for (JsonNode message : messages) {
            LlmJson.require(message.isObject() && message.path("role").isTextual());
            String role = message.path("role").textValue();
            LlmJson.require(!message.has("reasoning_content")
                    || message.get("reasoning_content").isTextual()
                    || message.get("reasoning_content").isNull());
            JsonNode content = message.path("content");
            if (content.isArray()) {
                for (JsonNode part : content) {
                    LlmJson.require(part.isObject());
                    String type = part.path("type").textValue();
                    if ("text".equals(type)) {
                        LlmJson.require(part.path("text").isTextual());
                    } else if ("image_url".equals(type)) {
                        long bytes = validateImagePart(part, role, model);
                        imageCount++;
                        LlmJson.require(imageCount <= MAX_IMAGES_PER_REQUEST);
                        imageUrlBytes += bytes;
                    } else {
                        throw new GatewayException(GatewayErrorCode.BAD_REQUEST);
                    }
                }
            } else {
                LlmJson.require(content.isTextual() || ((content.isMissingNode() || content.isNull())
                        && (message.path("tool_calls").isArray() || message.path("function_call").isObject())));
            }
            LlmJson.require(!message.has("audio"));
        }
        String effectiveEffort = ReasoningProtocolTranslator.resolveEffort(model, root.get("reasoning_effort"));
        LlmJson.require(!root.has("stream") || root.get("stream").isBoolean());
        LlmJson.require(!root.has("n") || LlmJson.positiveInt(root.get("n")) == 1);
        LlmJson.require(!root.has("max_tokens") || !root.has("max_completion_tokens"));
        int maximum = model.quota().maxOutputTokens();
        JsonNode limit = root.has("max_tokens") ? root.get("max_tokens") : root.get("max_completion_tokens");
        int output = limit == null ? maximum : LlmJson.positiveInt(limit);
        LlmJson.require(output <= maximum);
        if (limit == null) {
            root.put("max_completion_tokens", output);
        }
        boolean stream = root.path("stream").asBoolean(false);
        if (stream) {
            LlmJson.require(!root.has("stream_options") || root.get("stream_options").isObject());
            root.withObjectProperty("stream_options").put("include_usage", true);
        }
        long textBytes = Math.max(0L, input.body().length - imageUrlBytes);
        long imageEstimatedTokens = Math.multiplyExact((long) imageCount, ESTIMATED_TOKENS_PER_IMAGE);
        long reserved = (textBytes + (BYTES_PER_TOKEN - 1L)) / BYTES_PER_TOKEN
                + STRUCTURE_TOKENS + imageEstimatedTokens + output;
        return new Request(model, stream, reserved, effectiveEffort, root);
    }

    private static long validateImagePart(JsonNode part, String role, LlmModel model) {
        JsonNode imageNode = part.get("image_url");
        LlmJson.require(imageNode != null && imageNode.isObject());
        imageNode.fieldNames().forEachRemaining(field -> LlmJson.require("url".equals(field) || "detail".equals(field)));
        JsonNode urlNode = imageNode.get("url");
        LlmJson.require(urlNode != null && urlNode.isTextual());
        if (imageNode.has("detail")) {
            JsonNode detail = imageNode.get("detail");
            LlmJson.require(detail.isTextual() && IMAGE_DETAILS.contains(detail.textValue()));
        }
        LlmJson.require("user".equals(role));
        LlmJson.requireCapability(model.capabilities().supportsImageInput());
        String url = urlNode.textValue();
        validateImageDataUri(url);
        return url.getBytes(StandardCharsets.UTF_8).length;
    }

    private static void validateImageDataUri(String url) {
        LlmJson.require(url.regionMatches(true, 0, "data:image/", 0, 11));
        int semi = url.indexOf(";base64,", 11);
        LlmJson.require(semi > 11);
        String mime = url.substring(11, semi).toLowerCase(java.util.Locale.ROOT);
        LlmJson.require(ALLOWED_IMAGE_MIMES.contains(mime));
        int payloadStart = semi + 8;
        int len = url.length() - payloadStart;
        LlmJson.require(len > 0 && len % 4 == 0);
        int padding = 0;
        for (int i = payloadStart; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '=') {
                padding++;
                LlmJson.require(padding <= 2 && i >= url.length() - 2);
            } else {
                LlmJson.require(padding == 0 && isBase64Char(c));
            }
        }
        long decodedBytes = ((long) len / 4L) * 3L - padding;
        LlmJson.require(decodedBytes > 0 && decodedBytes <= MAX_DECODED_IMAGE_BYTES);
    }

    private static boolean isBase64Char(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '+' || c == '/';
    }

    @Override
    public DecodedResponse decodeSuccess(byte[] body, ParsedRequest request, ProviderRegistry.Provider provider) {
        Answer answer = answer(body, request.model().name());
        return new DecodedResponse(answer.body(), answer.usage());
    }

    @Override
    public TokenUsage decodeErrorUsage(byte[] body) {
        return errorUsage(body);
    }

    @Override
    public TokenUsage decodeStreamUsage(String eventPayload) {
        return eventUsage(eventPayload);
    }

    @Override
    public SseFrameTransform sseTransform(ProviderRegistry.Provider provider) {
        return SseEventNormalizer.forDialect(provider.dialect());
    }

    record Request(LlmModel model, boolean stream, long reservedTokens, String effectiveEffort,
                   ObjectNode tree) implements LlmOperation.ParsedRequest {

        byte[] forDeployment(LlmModel.Deployment deployment) {
            return LlmJson.encode(tree.deepCopy().put("model", deployment.model()));
        }

        @Override
        public byte[] forDeployment(LlmModel.Deployment deployment, ProviderRegistry.Provider provider) {
            ObjectNode copy = tree.deepCopy();
            copy.put("model", deployment.model());
            ReasoningProtocolTranslator.translateRequest(copy, provider, model, effectiveEffort);
            return LlmJson.encode(copy);
        }

        @Override
        public String toString() { return "ChatRequest[stream=" + stream + "]"; }
    }

    record Answer(byte[] body, TokenUsage usage) { }

    static Answer answer(byte[] body, String model) {
        ObjectNode response = LlmJson.object(body, GatewayErrorCode.BAD_GATEWAY);
        TokenUsage usage = TokenUsage.read(response.get("usage"));
        if (usage == null || response.hasNonNull("error")) {
            throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
        }
        ReasoningProtocolTranslator.normalizeBlockingResponse(response);
        return new Answer(LlmJson.encode(response.put("model", model)), usage);
    }

    static TokenUsage errorUsage(byte[] body) {
        if (body.length == 0) {
            return null;
        }
        try {
            return TokenUsage.read(LlmJson.object(body, GatewayErrorCode.BAD_GATEWAY).get("usage"));
        } catch (GatewayException invalid) {
            return null;
        }
    }

    static TokenUsage eventUsage(String data) {
        if (data == null || data.isBlank() || "[DONE]".equals(data.strip())) {
            return null;
        }
        JsonNode event = LlmJson.readTreeQuietly(data);
        return event == null ? null : TokenUsage.read(event.get("usage"));
    }
}
