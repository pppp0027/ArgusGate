package com.pppp.argusgate.core.llm;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.UpstreamTarget;

/** Strict, lossless Chat Completions codec. Parsing exceptions never cross the protocol adapter. */
final class ChatCompletions {
    static final int BYTES_PER_TOKEN = 4;
    static final int STRUCTURE_TOKENS = 16;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).build();
    private static final Set<String> CONTROL_FIELDS = Set.of("provider", "providerid", "baseurl", "apibase",
            "apibaseurl", "baseuri", "url", "providerapikey", "providerurl", "providermodel", "credentials",
            "apikey", "authorization", "headers", "extraheaders", "extrabody", "extraquery", "endpoint",
            "deployment", "organization", "bestof", "audio", "modalities", "websearchoptions");

    private ChatCompletions() { }

    static Request parse(GatewayRequest input, UpstreamTarget.Llm target) {
        List<String> types = input.headerValues("Content-Type");
        require(input.method().equals("POST") && input.target().getRawQuery() == null
                && input.target().getRawFragment() == null && types.size() == 1
                && types.get(0).split(";", 2)[0].trim().equalsIgnoreCase("application/json"));
        ObjectNode root = object(input.body(), GatewayErrorCode.BAD_REQUEST);
        root.fieldNames().forEachRemaining(name -> require(!CONTROL_FIELDS.contains(
                name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", ""))));
        String name = root.path("model").textValue();
        LlmModel model = target.models().stream().filter(m -> m.name().equals(name)).findFirst()
                .orElseThrow(() -> new GatewayException(GatewayErrorCode.BAD_REQUEST));
        JsonNode messages = root.path("messages");
        require(messages.isArray() && !messages.isEmpty());
        for (JsonNode message : messages) {
            require(message.isObject() && message.path("role").isTextual());
            JsonNode content = message.path("content");
            if (content.isArray()) {
                for (JsonNode part : content) {
                    require("text".equals(part.path("type").textValue()) && part.path("text").isTextual());
                }
            } else {
                require(content.isTextual() || ((content.isMissingNode() || content.isNull())
                        && (message.path("tool_calls").isArray() || message.path("function_call").isObject())));
            }
            require(!message.has("audio"));
        }
        require(!root.has("stream") || root.get("stream").isBoolean());
        require(!root.has("n") || positive(root.get("n")) == 1);
        require(!root.has("max_tokens") || !root.has("max_completion_tokens"));
        int maximum = model.quota().maxOutputTokens();
        JsonNode limit = root.has("max_tokens") ? root.get("max_tokens") : root.get("max_completion_tokens");
        int output = limit == null ? maximum : positive(limit);
        require(output <= maximum);
        if (limit == null) {
            root.put("max_completion_tokens", output);
        }
        boolean stream = root.path("stream").asBoolean(false);
        if (stream) {
            require(!root.has("stream_options") || root.get("stream_options").isObject());
            root.withObjectProperty("stream_options").put("include_usage", true);
        }
        long reserved = (input.body().length + (BYTES_PER_TOKEN - 1L)) / BYTES_PER_TOKEN + STRUCTURE_TOKENS + output;
        return new Request(model, stream, reserved, root);
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new GatewayException(GatewayErrorCode.BAD_REQUEST);
        }
    }

    private static int positive(JsonNode value) {
        require(value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0);
        return value.intValue();
    }

    record Request(LlmModel model, boolean stream, long reservedTokens, ObjectNode tree) {
        byte[] forDeployment(LlmModel.Deployment deployment) {
            return encode(tree.deepCopy().put("model", deployment.model()));
        }
        @Override public String toString() { return "ChatRequest[stream=" + stream + "]"; }
    }

    record Answer(byte[] body, TokenUsage usage) { }

    static Answer answer(byte[] body, String model) {
        ObjectNode response = object(body, GatewayErrorCode.BAD_GATEWAY);
        TokenUsage usage = TokenUsage.read(response.get("usage"));
        if (usage == null || response.hasNonNull("error")) {
            throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
        }
        return new Answer(encode(response.put("model", model)), usage);
    }

    static TokenUsage errorUsage(byte[] body) {
        if (body.length == 0) {
            return null;
        }
        try {
            return TokenUsage.read(object(body, GatewayErrorCode.BAD_GATEWAY).get("usage"));
        } catch (GatewayException invalid) {
            return null;
        }
    }

    static TokenUsage eventUsage(String data) {
        if (data == null || data.isBlank() || "[DONE]".equals(data.strip())) {
            return null;
        }
        try {
            JsonNode event = JSON.readTree(data);
            return event == null ? null : TokenUsage.read(event.get("usage"));
        } catch (IOException | RuntimeException ignored) {
            // Incremental content remains opaque to the gateway. Missing usage is settled conservatively.
            return null;
        }
    }

    private static ObjectNode object(byte[] bytes, GatewayErrorCode failure) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (JSON.readTree(text) instanceof ObjectNode object) {
                return object;
            }
        } catch (IOException | RuntimeException invalid) {
            // Strip parser diagnostics, including excerpts of the body.
        }
        throw new GatewayException(failure);
    }

    private static byte[] encode(ObjectNode object) {
        try {
            return JSON.writeValueAsBytes(object);
        } catch (IOException | RuntimeException invalid) {
            throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
        }
    }
}
