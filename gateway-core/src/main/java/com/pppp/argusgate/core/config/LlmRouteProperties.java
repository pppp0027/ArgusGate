package com.pppp.argusgate.core.config;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.UpstreamTarget;

public record LlmRouteProperties(List<Model> models) {
    public record Model(String name, String displayName, String modelType,
                        Deployment primary, Deployment fallback, Quota quota, Failover failover,
                        Capabilities capabilities, Spec spec) { }

    public record Deployment(String provider, String model) { }

    public record Quota(String dimension, String window, long tokenLimit, Integer maxOutputTokens) { }

    public record Failover(boolean enabled, List<Integer> statuses) { }

    public record Capabilities(List<String> inputModalities, List<String> outputModalities,
                               Integer contextWindow, Integer maxOutputTokens, Boolean toolCalling,
                               List<String> structuredOutput, Boolean webSearch, Thinking thinking) { }

    public record Thinking(String mode, List<String> supportedEfforts, String defaultEffort,
                           Boolean compatibleWithTools) { }

    public record Spec(Integer dimension, Integer maxDocuments, List<String> sizes,
                       List<String> qualities, Integer maxImages) { }

    UpstreamTarget.Llm toTarget() {
        List<LlmModel> result = new ArrayList<>();
        if (models != null) {
            for (Model model : models) {
                String path = "llm.models[" + result.size() + "].";
                LlmModel.ModelType type = model.modelType() == null
                        ? LlmModel.ModelType.CHAT
                        : at(path, () -> LlmModel.ModelType.parse(model.modelType()));
                Quota quota = model.quota();
                Failover failover = model.failover();
                var primary = deployment(model.primary(), path + "primary.");
                var fallback = deployment(model.fallback(), path + "fallback.");
                var limit = quota == null ? null : at(path + "quota.", () -> LlmModel.Quota.parse(
                        quota.dimension(), quota.window(), quota.tokenLimit(), quota.maxOutputTokens()));
                var policy = failover == null ? null : at(path + "failover.",
                        () -> new LlmModel.Failover(failover.enabled(), failover.statuses()));
                var capabilities = capabilities(model.capabilities(), type, path + "capabilities.");
                var spec = spec(model.spec(), path + "spec.");
                result.add(at(path, () -> new LlmModel(model.name(), model.displayName(), type,
                        primary, fallback, limit, policy, capabilities, spec)));
            }
        }
        return new UpstreamTarget.Llm(result);
    }

    private static LlmModel.Capabilities capabilities(Capabilities value, LlmModel.ModelType type, String path) {
        if (value == null) {
            return null;
        }
        var thinking = value.thinking() == null ? null : at(path + "thinking.", () -> {
            Thinking raw = value.thinking();
            LlmModel.ThinkingMode mode = raw.mode() == null
                    ? LlmModel.ThinkingMode.NONE : LlmModel.ThinkingMode.parse(raw.mode());
            return new LlmModel.Thinking(mode, raw.supportedEfforts(), raw.defaultEffort(),
                    raw.compatibleWithTools() == null || raw.compatibleWithTools());
        });
        List<String> outputs = value.outputModalities() != null
                ? value.outputModalities()
                : (type == LlmModel.ModelType.IMAGE_GEN ? List.of("image") : List.of("text"));
        return at(path, () -> new LlmModel.Capabilities(
                value.inputModalities(),
                outputs,
                value.contextWindow() == null ? 0 : value.contextWindow(),
                value.maxOutputTokens(),
                Boolean.TRUE.equals(value.toolCalling()),
                value.structuredOutput(),
                Boolean.TRUE.equals(value.webSearch()),
                thinking));
    }

    private static LlmModel.Spec spec(Spec value, String path) {
        if (value == null) {
            return null;
        }
        return at(path, () -> new LlmModel.Spec(
                value.dimension(), value.maxDocuments(), value.sizes(), value.qualities(), value.maxImages()));
    }

    private static LlmModel.Deployment deployment(Deployment value, String path) {
        return value == null ? null : at(path, () -> new LlmModel.Deployment(value.provider(), value.model()));
    }

    private static <T> T at(String path, Supplier<T> conversion) {
        try {
            return conversion.get();
        } catch (LlmModel.InvalidField failure) {
            throw new IllegalArgumentException(path + failure.getMessage());
        }
    }
}
