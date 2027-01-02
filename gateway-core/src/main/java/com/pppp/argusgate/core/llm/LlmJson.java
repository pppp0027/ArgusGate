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

/** Shared strict JSON codec helpers and request-envelope checks for LLM operations. */
final class LlmJson {

    static final int BYTES_PER_TOKEN = 4;
    static final int STRUCTURE_TOKENS = 16;

    static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build();

    private static final Set<String> CONTROL_FIELDS = Set.of("provider", "providerid", "baseurl", "apibase",
            "apibaseurl", "baseuri", "url", "providerapikey", "providerurl", "providermodel", "credentials",
            "apikey", "authorization", "headers", "extraheaders", "extrabody", "extraquery", "endpoint",
            "deployment", "organization", "bestof", "audio", "modalities", "websearchoptions");

    private LlmJson() { }

    static ObjectNode parsePostJsonRequest(GatewayRequest input) {
        List<String> types = input.headerValues("Content-Type");
        require("POST".equals(input.method()) && input.target().getRawQuery() == null
                && input.target().getRawFragment() == null && types.size() == 1
                && types.get(0).split(";", 2)[0].trim().equalsIgnoreCase("application/json"));
        ObjectNode root = object(input.body(), GatewayErrorCode.BAD_REQUEST);
        rejectControlFields(root);
        return root;
    }

    static void rejectControlFields(ObjectNode root) {
        root.fieldNames().forEachRemaining(name -> require(!CONTROL_FIELDS.contains(
                name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", ""))));
    }

    static LlmModel resolveModel(ObjectNode root, UpstreamTarget.Llm target) {
        String name = root.path("model").textValue();
        return target.models().stream().filter(m -> m.name().equals(name)).findFirst()
                .orElseThrow(() -> new GatewayException(GatewayErrorCode.BAD_REQUEST));
    }

    static void require(boolean valid) {
        if (!valid) {
            throw new GatewayException(GatewayErrorCode.BAD_REQUEST);
        }
    }

    static void requireCapability(boolean supported) {
        if (!supported) {
            throw new GatewayException(GatewayErrorCode.INVALID_CAPABILITY);
        }
    }

    static int positiveInt(JsonNode value) {
        require(value != null && value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0);
        return value.intValue();
    }

    static ObjectNode object(byte[] bytes, GatewayErrorCode failure) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (MAPPER.readTree(text) instanceof ObjectNode object) {
                return object;
            }
        } catch (IOException | RuntimeException invalid) {
            // Strip parser diagnostics, including excerpts of the body.
        }
        throw new GatewayException(failure);
    }

    static byte[] encode(ObjectNode object) {
        try {
            return MAPPER.writeValueAsBytes(object);
        } catch (IOException | RuntimeException invalid) {
            throw new GatewayException(GatewayErrorCode.BAD_GATEWAY);
        }
    }

    static JsonNode readTreeQuietly(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }
}
