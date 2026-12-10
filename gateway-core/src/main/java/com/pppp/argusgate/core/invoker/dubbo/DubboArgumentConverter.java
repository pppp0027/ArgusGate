package com.pppp.argusgate.core.invoker.dubbo;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.request.GatewayRequest;

/** Validates JSON values without loading provider classes and supplies isolated attempt arguments. */
public final class DubboArgumentConverter {
    private final ObjectMapper mapper;

    public DubboArgumentConverter(ObjectMapper mapper) {
        this.mapper = mapper.copy().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    public Arguments convert(GatewayRequest request, List<String> types) {
        try {
            byte[] body = request.body();
            if ((body == null || body.length == 0) && types.isEmpty()) {
                return new Arguments(new Object[0]);
            }
            String contentType = request.firstHeader("Content-Type");
            if (contentType == null) { throw badRequest(); }
            String media = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (!media.equals("application/json") && !(media.startsWith("application/") && media.endsWith("+json"))) {
                throw badRequest();
            }
            JsonNode root = mapper.readTree(body);
            if (root == null || !root.isArray() || root.size() != types.size()) { throw badRequest(); }
            Object[] values = new Object[types.size()];
            for (int i = 0; i < values.length; i++) { values[i] = convertValue(root.get(i), types.get(i)); }
            return new Arguments(values);
        } catch (GatewayException failure) {
            throw failure;
        } catch (Exception failure) {
            throw badRequest();
        }
    }

    private Object convertValue(JsonNode value, String type) {
        if (value.isNull()) {
            if (List.of("boolean", "byte", "short", "int", "long", "float", "double").contains(type)) {
                throw badRequest();
            }
            return null;
        }
        return switch (type) {
            case "boolean", "java.lang.Boolean" -> {
                if (!value.isBoolean()) { throw badRequest(); }
                yield value.booleanValue();
            }
            case "java.lang.String" -> {
                if (!value.isTextual()) { throw badRequest(); }
                yield value.textValue();
            }
            case "byte", "java.lang.Byte" -> number(value).byteValueExact();
            case "short", "java.lang.Short" -> number(value).shortValueExact();
            case "int", "java.lang.Integer" -> number(value).intValueExact();
            case "long", "java.lang.Long" -> number(value).longValueExact();
            case "float", "java.lang.Float" -> {
                BigDecimal decimal = number(value);
                float converted = decimal.floatValue();
                if (!Float.isFinite(converted) || (converted == 0 && decimal.signum() != 0)) { throw badRequest(); }
                yield converted;
            }
            case "double", "java.lang.Double" -> {
                BigDecimal decimal = number(value);
                double converted = decimal.doubleValue();
                if (!Double.isFinite(converted) || (converted == 0 && decimal.signum() != 0)) { throw badRequest(); }
                yield converted;
            }
            case "java.math.BigDecimal" -> number(value);
            case "java.util.List" -> {
                if (!value.isArray()) { throw badRequest(); }
                yield jsonValue(value);
            }
            case "java.util.Map" -> {
                if (!value.isObject()) { throw badRequest(); }
                yield jsonValue(value);
            }
            default -> {
                if (!value.isObject() || !value.path("class").isTextual()
                        || !type.equals(value.path("class").textValue())) { throw badRequest(); }
                yield jsonValue(value);
            }
        };
    }

    private static BigDecimal number(JsonNode node) {
        if (!node.isNumber()) { throw badRequest(); }
        return node.decimalValue();
    }

    private Object jsonValue(JsonNode node) {
        if (node.isObject()) {
            Map<String, Object> values = new LinkedHashMap<>();
            node.fields().forEachRemaining(entry -> values.put(entry.getKey(), jsonValue(entry.getValue())));
            return values;
        }
        if (node.isArray()) {
            List<Object> values = new ArrayList<>();
            node.forEach(item -> values.add(jsonValue(item)));
            return values;
        }
        if (node.isNull()) { return null; }
        if (node.isTextual()) { return node.textValue(); }
        if (node.isBoolean()) { return node.booleanValue(); }
        return node.numberValue();
    }

    private static GatewayException badRequest() { return new GatewayException(GatewayErrorCode.BAD_REQUEST); }

    public static final class Arguments {
        private final Object[] values;
        private Arguments(Object[] values) { this.values = values; }
        public Object[] copy() {
            Object[] result = new Object[values.length];
            for (int i = 0; i < result.length; i++) { result[i] = copyValue(values[i]); }
            return result;
        }
        private static Object copyValue(Object value) {
            if (value instanceof Map<?, ?> map) {
                Map<Object, Object> result = new LinkedHashMap<>();
                map.forEach((key, item) -> result.put(key, copyValue(item)));
                return result;
            }
            if (value instanceof List<?> list) {
                List<Object> result = new ArrayList<>(list.size());
                list.forEach(item -> result.add(copyValue(item)));
                return result;
            }
            return value;
        }
    }
}
