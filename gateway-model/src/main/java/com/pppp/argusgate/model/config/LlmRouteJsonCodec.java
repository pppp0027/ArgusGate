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

    private record ParsedCapabilities(List<String> inputModalities, List<String> outputModalities,
                                      int contextWindow, Integer maxOutputTokens, boolean toolCalling,
                                      List<String> structuredOutput, boolean webSearch, LlmModel.Thinking thinking) {
        LlmModel.Capabilities resolve(LlmModel.ModelType modelType) {
            List<String> outputs = outputModalities != null
                    ? outputModalities
                    : (modelType == LlmModel.ModelType.IMAGE_GEN ? List.of("image") : List.of("text"));
            return new LlmModel.Capabilities(inputModalities, outputs, contextWindow, maxOutputTokens,
                    toolCalling, structuredOutput, webSearch, thinking);
        }
    }

    private static LlmModel model(JsonParser parser, String path) throws IOException {
        String name = null;
        String displayName = null;
        LlmModel.ModelType modelType = null;
        LlmModel.Deployment primary = null;
        LlmModel.Deployment fallback = null;
        LlmModel.Quota quota = null;
        LlmModel.Failover failover = null;
        ParsedCapabilities rawCapabilities = null;
        LlmModel.Spec spec = null;
        Set<String> fields = new HashSet<>();
        while (nextField(parser, fields, path)) {
            String field = path + "." + parser.currentName();
            try {
                switch (parser.currentName()) {
                    case "name" -> name = readString(parser, field);
                    case "display-name" -> displayName = readString(parser, field);
                    case "model-type" -> modelType = LlmModel.ModelType.parse(readString(parser, field));
                    case "primary" -> primary = deployment(parser, field);
                    case "fallback" -> fallback = deployment(parser, field);
                    case "quota" -> quota = quota(parser, field);
                    case "failover" -> failover = failover(parser, field);
                    case "capabilities" -> rawCapabilities = capabilities(parser, field);
                    case "spec" -> spec = spec(parser, field);
                    default -> throw invalid(path, parser);
                }
            } catch (LlmModel.InvalidField exception) {
                String suffix = exception.field().equals(parser.currentName())
                        ? "" : "." + exception.field();
                throw invalid(field + suffix, parser);
            }
        }
        LlmModel.ModelType resolvedType = modelType == null ? LlmModel.ModelType.CHAT : modelType;
        LlmModel.Capabilities resolvedCapabilities;
        try {
            resolvedCapabilities = rawCapabilities == null ? null : rawCapabilities.resolve(resolvedType);
        } catch (LlmModel.InvalidField exception) {
            throw invalid(path + ".capabilities." + exception.field(), parser);
        }
        try {
            return new LlmModel(name, displayName, resolvedType, primary, fallback, quota, failover,
                    resolvedCapabilities, spec);
        } catch (LlmModel.InvalidField exception) {
            throw invalid(path + "." + exception.field(), parser);
        }
    }

    private static ParsedCapabilities capabilities(JsonParser parser, String path) throws IOException {
        require(parser, path, JsonToken.START_OBJECT);
        List<String> inputModalities = null;
        List<String> outputModalities = null;
        int contextWindow = 0;
        Integer maxOutputTokens = null;
        boolean toolCalling = false;
        List<String> structuredOutput = null;
        boolean webSearch = false;
        LlmModel.Thinking thinking = null;
        Set<String> fields = new HashSet<>();
        while (nextField(parser, fields, path)) {
            String field = path + "." + parser.currentName();
            try {
                switch (parser.currentName()) {
                    case "input-modalities" -> inputModalities = readStrings(parser, field);
                    case "output-modalities" -> outputModalities = readStrings(parser, field);
                    case "context-window" -> contextWindow = readInt(parser, field);
                    case "max-output-tokens" -> maxOutputTokens = readInt(parser, field);
                    case "tool-calling" -> toolCalling = readBoolean(parser, field);
                    case "structured-output" -> structuredOutput = readStrings(parser, field);
                    case "web-search" -> webSearch = readBoolean(parser, field);
                    case "thinking" -> thinking = thinking(parser, field);
                    default -> throw invalid(path, parser);
                }
            } catch (LlmModel.InvalidField exception) {
                throw invalid(field + "." + exception.field(), parser);
            }
        }
        return new ParsedCapabilities(inputModalities, outputModalities, contextWindow, maxOutputTokens,
                toolCalling, structuredOutput, webSearch, thinking);
    }

    private static LlmModel.Thinking thinking(JsonParser parser, String path) throws IOException {
        require(parser, path, JsonToken.START_OBJECT);
        LlmModel.ThinkingMode mode = null;
        List<String> supportedEfforts = null;
        String defaultEffort = null;
        boolean compatibleWithTools = true;
        Set<String> fields = new HashSet<>();
        while (nextField(parser, fields, path)) {
            String field = path + "." + parser.currentName();
            switch (parser.currentName()) {
                case "mode" -> mode = LlmModel.ThinkingMode.parse(readString(parser, field));
                case "supported-efforts" -> supportedEfforts = readStrings(parser, field);
                case "default-effort" -> defaultEffort = readString(parser, field);
                case "compatible-with-tools" -> compatibleWithTools = readBoolean(parser, field);
                default -> throw invalid(path, parser);
            }
        }
        return new LlmModel.Thinking(mode, supportedEfforts, defaultEffort, compatibleWithTools);
    }

    private static LlmModel.Spec spec(JsonParser parser, String path) throws IOException {
        require(parser, path, JsonToken.START_OBJECT);
        Integer dimension = null;
        Integer maxDocuments = null;
        List<String> sizes = null;
        List<String> qualities = null;
        Integer maxImages = null;
        Set<String> fields = new HashSet<>();
        while (nextField(parser, fields, path)) {
            String field = path + "." + parser.currentName();
            switch (parser.currentName()) {
                case "dimension" -> dimension = readInt(parser, field);
                case "max-documents" -> maxDocuments = readInt(parser, field);
                case "sizes" -> sizes = readStrings(parser, field);
                case "qualities" -> qualities = readStrings(parser, field);
                case "max-images" -> maxImages = readInt(parser, field);
                default -> throw invalid(path, parser);
            }
        }
        return new LlmModel.Spec(dimension, maxDocuments, sizes, qualities, maxImages);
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
        Integer output = null;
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
                case "enabled" -> enabled = readBoolean(parser, field);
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

    private static boolean readBoolean(JsonParser parser, String field) throws IOException {
        JsonToken next = token(parser, field);
        if (next != JsonToken.VALUE_TRUE && next != JsonToken.VALUE_FALSE) {
            throw invalid(field, parser);
        }
        return next == JsonToken.VALUE_TRUE;
    }

    private static List<String> readStrings(JsonParser parser, String path) throws IOException {
        require(parser, path, JsonToken.START_ARRAY);
        List<String> values = new ArrayList<>();
        while (true) {
            String item = path + "[" + values.size() + "]";
            JsonToken next = token(parser, item);
            if (next == JsonToken.END_ARRAY) {
                break;
            }
            if (next != JsonToken.VALUE_STRING) {
                throw invalid(item, parser);
            }
            values.add(parser.getText());
        }
        return values;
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
            if (model.displayName() != null) {
                generator.writeStringField("display-name", model.displayName());
            }
            if (model.modelType() != LlmModel.ModelType.CHAT) {
                generator.writeStringField("model-type", model.modelType().wireName());
            }
            writeDeployment(generator, "primary", model.primary());
            if (model.fallback() != null) {
                writeDeployment(generator, "fallback", model.fallback());
            }
            generator.writeObjectFieldStart("quota");
            generator.writeStringField("dimension", model.quota().dimension().name());
            generator.writeStringField("window", model.quota().window().name());
            generator.writeNumberField("token-limit", model.quota().tokenLimit());
            if (model.quota().maxOutputTokens() != null) {
                generator.writeNumberField("max-output-tokens", model.quota().maxOutputTokens());
            }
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
            var defaultCapabilities = LlmModel.Capabilities.defaultFor(model.modelType());
            if (!model.capabilities().equals(defaultCapabilities)) {
                writeCapabilities(generator, model.capabilities(), defaultCapabilities);
            }
            if (!model.spec().isEmpty()) {
                writeSpec(generator, model.spec());
            }
            generator.writeEndObject();
        }
        generator.writeEndArray();
        generator.writeEndObject();
    }

    private static void writeCapabilities(JsonGenerator generator, LlmModel.Capabilities capabilities,
                                          LlmModel.Capabilities defaults) throws IOException {
        generator.writeObjectFieldStart("capabilities");
        if (!capabilities.inputModalities().equals(defaults.inputModalities())) {
            writeStringArray(generator, "input-modalities", capabilities.inputModalities());
        }
        if (!capabilities.outputModalities().equals(defaults.outputModalities())) {
            writeStringArray(generator, "output-modalities", capabilities.outputModalities());
        }
        if (capabilities.contextWindow() != 0) {
            generator.writeNumberField("context-window", capabilities.contextWindow());
        }
        if (capabilities.maxOutputTokens() != null) {
            generator.writeNumberField("max-output-tokens", capabilities.maxOutputTokens());
        }
        if (capabilities.toolCalling()) {
            generator.writeBooleanField("tool-calling", true);
        }
        if (!capabilities.structuredOutput().isEmpty()) {
            writeStringArray(generator, "structured-output", capabilities.structuredOutput());
        }
        if (capabilities.webSearch()) {
            generator.writeBooleanField("web-search", true);
        }
        if (!capabilities.thinking().equals(LlmModel.Thinking.NONE)) {
            var thinking = capabilities.thinking();
            generator.writeObjectFieldStart("thinking");
            generator.writeStringField("mode", thinking.mode().name());
            if (!thinking.supportedEfforts().isEmpty()) {
                writeStringArray(generator, "supported-efforts", thinking.supportedEfforts());
            }
            if (!"none".equals(thinking.defaultEffort())) {
                generator.writeStringField("default-effort", thinking.defaultEffort());
            }
            if (!thinking.compatibleWithTools()) {
                generator.writeBooleanField("compatible-with-tools", false);
            }
            generator.writeEndObject();
        }
        generator.writeEndObject();
    }

    private static void writeSpec(JsonGenerator generator, LlmModel.Spec spec) throws IOException {
        generator.writeObjectFieldStart("spec");
        if (spec.dimension() != null) {
            generator.writeNumberField("dimension", spec.dimension());
        }
        if (spec.maxDocuments() != null) {
            generator.writeNumberField("max-documents", spec.maxDocuments());
        }
        if (!spec.sizes().isEmpty()) {
            writeStringArray(generator, "sizes", spec.sizes());
        }
        if (!spec.qualities().isEmpty()) {
            writeStringArray(generator, "qualities", spec.qualities());
        }
        if (spec.maxImages() != null) {
            generator.writeNumberField("max-images", spec.maxImages());
        }
        generator.writeEndObject();
    }

    private static void writeStringArray(JsonGenerator generator, String field, List<String> values)
            throws IOException {
        generator.writeArrayFieldStart(field);
        for (String value : values) {
            generator.writeString(value);
        }
        generator.writeEndArray();
    }

    private static void writeDeployment(JsonGenerator generator, String field, LlmModel.Deployment deployment)
            throws IOException {
        generator.writeObjectFieldStart(field);
        generator.writeStringField("provider", deployment.provider());
        generator.writeStringField("model", deployment.model());
        generator.writeEndObject();
    }
}
