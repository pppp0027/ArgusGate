package com.pppp.argusgate.model.config;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.UpstreamTarget;

import static com.pppp.argusgate.model.config.GatewayConfigJsonCodec.duplicate;
import static com.pppp.argusgate.model.config.GatewayConfigJsonCodec.invalid;
import static com.pppp.argusgate.model.config.GatewayConfigJsonCodec.readInt;
import static com.pppp.argusgate.model.config.GatewayConfigJsonCodec.readString;
import static com.pppp.argusgate.model.config.GatewayConfigJsonCodec.token;

/** Strict streaming codec for the llm subtree, with paths made only from known keys and array indices. */
final class LlmRouteJsonCodec {
    private LlmRouteJsonCodec() {
    }

    static UpstreamTarget.Llm parse(JsonParser parser, String route) throws IOException {
        String path = route + ".llm";
        require(parser, path, JsonToken.START_OBJECT);
        Set<String> fields = new HashSet<>();
        List<LlmModel> models = new ArrayList<>();
        while (nextField(parser, fields, path)) {
            if (!"models".equals(parser.currentName())) {
                throw invalid(path, parser);
            }
            String list = path + ".models";
            require(parser, list, JsonToken.START_ARRAY);
            while (true) {
                String item = list + "[" + models.size() + "]";
                JsonToken next = token(parser, item);
                if (next == JsonToken.END_ARRAY) {
                    break;
                }
                if (next != JsonToken.START_OBJECT) {
                    throw invalid(item, parser);
                }
                models.add(model(parser, item));
            }
        }
        try {
            return new UpstreamTarget.Llm(models);
        } catch (LlmModel.InvalidField exception) {
            throw invalid(route + "." + exception.field(), parser);
        }
    }

    private static LlmModel model(JsonParser parser, String path) throws IOException {
        String name = null;
        LlmModel.Deployment primary = null;
        LlmModel.Deployment fallback = null;
        LlmModel.Quota quota = null;
        LlmModel.Failover failover = null;
        Set<String> fields = new HashSet<>();
        while (nextField(parser, fields, path)) {
            String field = path + "." + parser.currentName();
            try {
                switch (parser.currentName()) {
                    case "name" -> name = readString(parser, field);
                    case "primary" -> primary = deployment(parser, field);
                    case "fallback" -> fallback = deployment(parser, field);
                    case "quota" -> quota = quota(parser, field);
                    case "failover" -> failover = failover(parser, field);
                    default -> throw invalid(path, parser);
                }
            } catch (LlmModel.InvalidField exception) {
                throw invalid(field + "." + exception.field(), parser);
            }
        }
        try {
            return new LlmModel(name, primary, fallback, quota, failover);
        } catch (LlmModel.InvalidField exception) {
            throw invalid(path + "." + exception.field(), parser);
        }
    }

    private static LlmModel.Deployment deployment(JsonParser parser, String path) throws IOException {
        require(parser, path, JsonToken.START_OBJECT);
        String provider = null;
        String model = null;
        Set<String> fields = new HashSet<>();
        while (nextField(parser, fields, path)) {
            switch (parser.currentName()) {
                case "provider" -> provider = readString(parser, path + ".provider");
                case "model" -> model = readString(parser, path + ".model");
                default -> throw invalid(path, parser);
            }
        }
        return new LlmModel.Deployment(provider, model);
    }

    private static LlmModel.Quota quota(JsonParser parser, String path) throws IOException {
        require(parser, path, JsonToken.START_OBJECT);
        String dimension = null;
        String window = null;
        long limit = 0;
        int output = 0;
        Set<String> fields = new HashSet<>();
        while (nextField(parser, fields, path)) {
            String field = path + "." + parser.currentName();
            switch (parser.currentName()) {
                case "dimension" -> dimension = readString(parser, field);
                case "window" -> window = readString(parser, field);
                case "max-output-tokens" -> output = readInt(parser, field);
                case "token-limit" -> {
                    require(parser, field, JsonToken.VALUE_NUMBER_INT);
                    try {
                        limit = Long.parseLong(parser.getText());
                    } catch (NumberFormatException exception) {
                        throw invalid(field, parser);
                    }
                }
                default -> throw invalid(path, parser);
            }
        }
        return LlmModel.Quota.parse(dimension, window, limit, output);
    }

    private static LlmModel.Failover failover(JsonParser parser, String path) throws IOException {
        require(parser, path, JsonToken.START_OBJECT);
        boolean enabled = false;
        List<Integer> statuses = new ArrayList<>();
        Set<String> fields = new HashSet<>();
        while (nextField(parser, fields, path)) {
            String field = path + "." + parser.currentName();
            switch (parser.currentName()) {
                case "enabled" -> {
                    JsonToken next = token(parser, field);
                    if (next != JsonToken.VALUE_TRUE && next != JsonToken.VALUE_FALSE) {
                        throw invalid(field, parser);
                    }
                    enabled = next == JsonToken.VALUE_TRUE;
                }
                case "statuses" -> {
                    require(parser, field, JsonToken.START_ARRAY);
                    while (true) {
                        String item = field + "[" + statuses.size() + "]";
                        JsonToken next = token(parser, item);
                        if (next == JsonToken.END_ARRAY) {
                            break;
                        }
                        if (next != JsonToken.VALUE_NUMBER_INT || parser.getTextLength() != 3) {
                            throw invalid(item, parser);
                        }
                        statuses.add(parser.getIntValue());
                    }
                }
                default -> throw invalid(path, parser);
            }
        }
        return new LlmModel.Failover(enabled, statuses);
    }

    private static void require(JsonParser parser, String path, JsonToken expected) throws IOException {
        if (token(parser, path) != expected) {
            throw invalid(path, parser);
        }
    }

    private static boolean nextField(JsonParser parser, Set<String> fields, String path) throws IOException {
        JsonToken next = token(parser, path);
        if (next == JsonToken.END_OBJECT) {
            return false;
        }
        if (next != JsonToken.FIELD_NAME) {
            throw invalid(path, parser);
        }
        String name = parser.currentName();
        duplicate(fields, name, path + "." + name, parser);
        return true;
    }

    static void write(JsonGenerator generator, UpstreamTarget.Llm llm) throws IOException {
        generator.writeObjectFieldStart("llm");
        generator.writeArrayFieldStart("models");
        for (var model : llm.models().stream().sorted(Comparator.comparing(LlmModel::name)).toList()) {
            generator.writeStartObject();
            generator.writeStringField("name", model.name());
            writeDeployment(generator, "primary", model.primary());
            if (model.fallback() != null) {
                writeDeployment(generator, "fallback", model.fallback());
            }
            generator.writeObjectFieldStart("quota");
            generator.writeStringField("dimension", model.quota().dimension().name());
            generator.writeStringField("window", model.quota().window().name());
            generator.writeNumberField("token-limit", model.quota().tokenLimit());
            generator.writeNumberField("max-output-tokens", model.quota().maxOutputTokens());
            generator.writeEndObject();
            var failover = model.failover();
            if (failover.enabled() || !failover.statuses().isEmpty()) {
                generator.writeObjectFieldStart("failover");
                generator.writeBooleanField("enabled", failover.enabled());
                if (!failover.statuses().isEmpty()) {
                    generator.writeArrayFieldStart("statuses");
                    for (int status : failover.statuses()) {
                        generator.writeNumber(status);
                    }
                    generator.writeEndArray();
                }
                generator.writeEndObject();
            }
            generator.writeEndObject();
        }
        generator.writeEndArray();
        generator.writeEndObject();
    }

    private static void writeDeployment(JsonGenerator generator, String field, LlmModel.Deployment deployment)
            throws IOException {
        generator.writeObjectFieldStart(field);
        generator.writeStringField("provider", deployment.provider());
        generator.writeStringField("model", deployment.model());
        generator.writeEndObject();
    }
}
