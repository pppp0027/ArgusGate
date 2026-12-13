package com.pppp.argusgate.core.config;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.UpstreamTarget;

public record LlmRouteProperties(List<Model> models) {
    public record Model(String name, Deployment primary, Deployment fallback, Quota quota, Failover failover) { }
    public record Deployment(String provider, String model) { }
    public record Quota(String dimension, String window, long tokenLimit, int maxOutputTokens) { }
    public record Failover(boolean enabled, List<Integer> statuses) { }

    UpstreamTarget.Llm toTarget() {
        List<LlmModel> result = new ArrayList<>();
        if (models != null) {
            for (Model model : models) {
                String path = "llm.models[" + result.size() + "].";
                Quota quota = model.quota();
                Failover failover = model.failover();
                var primary = deployment(model.primary(), path + "primary.");
                var fallback = deployment(model.fallback(), path + "fallback.");
                var limit = quota == null ? null : at(path + "quota.", () -> LlmModel.Quota.parse(
                        quota.dimension(), quota.window(), quota.tokenLimit(), quota.maxOutputTokens()));
                var policy = failover == null ? null : at(path + "failover.",
                        () -> new LlmModel.Failover(failover.enabled(), failover.statuses()));
                result.add(at(path, () -> new LlmModel(model.name(), primary, fallback, limit, policy)));
            }
        }
        return new UpstreamTarget.Llm(result);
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
