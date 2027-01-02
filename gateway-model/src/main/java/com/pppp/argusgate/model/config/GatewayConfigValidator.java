package com.pppp.argusgate.model.config;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;

/**
 * Whole-configuration rules shared by the gateway and the configuration center. Single-field
 * shape and domain rules stay with the JSON codec and the model types themselves.
 */
public final class GatewayConfigValidator {

    private GatewayConfigValidator() {
    }

    public static void validate(GatewayConfigCandidate candidate, GatewayConfigCapabilities capabilities) {
        if (candidate == null) {
            throw new IllegalArgumentException("argusgate configuration candidate must not be null");
        }
        Objects.requireNonNull(capabilities, "argusgate configuration capabilities must not be null");
        if (candidate.routes().isEmpty()) {
            throw new GatewayConfigValidationException("$.routes", "argusgate.routes must not be empty");
        }
        Set<String> routeIds = new HashSet<>();
        Map<String, UpstreamTarget.Llm> llmRoutesById = new HashMap<>();
        Map<String, Set<String>> methodsByPattern = new HashMap<>();
        boolean protectedRoute = false;
        for (int index = 0; index < candidate.routes().size(); index++) {
            Route route = candidate.routes().get(index);
            String path = "$.routes[" + index + "]";
            String field = "argusgate.routes[" + index + "]";
            if (route.grayPolicy() != null) {
                if (route.target() instanceof UpstreamTarget.Static) {
                    throw new GatewayConfigValidationException(path + ".gray",
                            field + ".gray requires a service discovery target routeId="
                                    + safe(route.routeId()));
                }
                if (!capabilities.serviceDiscovery()) {
                    throw new GatewayConfigValidationException(path + ".gray",
                            field + ".gray requires service discovery routeId=" + safe(route.routeId()));
                }
            }
            if (route.target() instanceof UpstreamTarget.Service service) {
                if (!capabilities.serviceDiscovery()) {
                    throw new GatewayConfigValidationException(path + ".upstream-uri",
                            field + ".upstream-uri requires service discovery routeId="
                                    + safe(route.routeId()) + " service=" + service.serviceName());
                }
            }
            if (route.target() instanceof UpstreamTarget.Dubbo dubbo) {
                if (!capabilities.serviceDiscovery()) {
                    throw new GatewayConfigValidationException(path + ".dubbo",
                            field + ".dubbo requires service discovery routeId=" + safe(route.routeId()));
                }
                if (!capabilities.dubbo()) {
                    throw new GatewayConfigValidationException(path + ".dubbo",
                            field + ".dubbo requires Dubbo infrastructure routeId=" + safe(route.routeId()));
                }
            }
            if (route.target() instanceof UpstreamTarget.Llm llm) {
                validateLlm(llm, capabilities, path + ".llm");
                llmRoutesById.put(route.routeId(), llm);
            }
            if (route.target() instanceof UpstreamTarget.LlmCatalog) {
                if (!capabilities.llm()) {
                    throw new GatewayConfigValidationException(path + ".llm-catalog",
                            path + ".llm-catalog requires LLM infrastructure");
                }
            }
            if (route.rateLimitPolicy() != null && !capabilities.rateLimit()) {
                throw new GatewayConfigValidationException(path + ".rate-limit",
                        field + ".rate-limit requires Redis rate limiting routeId=" + safe(route.routeId()));
            }
            if (!routeIds.add(route.routeId())) {
                throw new GatewayConfigValidationException(path + ".route-id",
                        field + ".route-id must be unique");
            }
            Set<String> methods = methodsByPattern.computeIfAbsent(route.pathPattern(), ignored -> new HashSet<>());
            for (String method : route.methods()) {
                if (!methods.add(method)) {
                    throw new GatewayConfigValidationException(path + ".methods",
                            field + ".methods must not overlap another route with the same path-pattern");
                }
            }
            protectedRoute |= route.authPolicy() == AuthPolicy.API_KEY;
        }
        if (protectedRoute && candidate.apiKeys().isEmpty()) {
            throw new GatewayConfigValidationException("$.api-keys",
                    "argusgate.api-keys must not be empty when a route uses API_KEY");
        }
        Set<String> keyIds = new HashSet<>();
        Set<String> hashes = new HashSet<>();
        for (int index = 0; index < candidate.apiKeys().size(); index++) {
            ApiKey key = candidate.apiKeys().get(index);
            String path = "$.api-keys[" + index + "]";
            String field = "argusgate.api-keys[" + index + "]";
            if (!keyIds.add(key.keyId())) {
                throw new GatewayConfigValidationException(path + ".key-id",
                        field + ".key-id must be unique");
            }
            if (!hashes.add(key.keyHash())) {
                throw new GatewayConfigValidationException(path + ".key-hash",
                        field + ".key-hash must be unique");
            }
            if (!routeIds.containsAll(key.allowedRoutes())) {
                throw new GatewayConfigValidationException(path + ".allowed-routes",
                        field + ".allowed-routes must reference existing route IDs");
            }
            Set<String> visibleLlmModels = new HashSet<>();
            for (String allowedRouteId : key.allowedRoutes()) {
                UpstreamTarget.Llm llm = llmRoutesById.get(allowedRouteId);
                if (llm != null) {
                    for (var model : llm.models()) {
                        if (!visibleLlmModels.add(model.name())) {
                            throw new GatewayConfigValidationException(path + ".allowed-routes",
                                    field + ".allowed-routes exposes duplicate LLM model name across routes");
                        }
                    }
                }
            }
        }
    }

    private static void validateLlm(UpstreamTarget.Llm llm, GatewayConfigCapabilities capabilities, String path) {
        if (!capabilities.llm()) {
            throw new GatewayConfigValidationException(path, path + " requires LLM infrastructure");
        }
        if (!capabilities.rateLimit()) {
            throw new GatewayConfigValidationException(path, path + " requires Redis token quota");
        }
        for (int i = 0; i < llm.models().size(); i++) {
            var model = llm.models().get(i);
            String field = path + ".models[" + i + "]";
            if (!capabilities.llmProviderIds().contains(model.primary().provider())) {
                throw new GatewayConfigValidationException(field + ".primary.provider",
                        field + ".primary.provider is not registered");
            }
            if (model.fallback() != null && !capabilities.llmProviderIds().contains(model.fallback().provider())) {
                throw new GatewayConfigValidationException(field + ".fallback.provider",
                        field + ".fallback.provider is not registered");
            }
        }
    }

    private static String safe(String value) {
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
