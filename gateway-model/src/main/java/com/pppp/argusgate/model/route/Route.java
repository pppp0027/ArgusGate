package com.pppp.argusgate.model.route;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

public record Route(String routeId, String pathPattern, Set<String> methods,
                    UpstreamTarget target, int stripPrefix, AuthPolicy authPolicy,
                    RateLimitPolicy rateLimitPolicy, ResiliencePolicy resiliencePolicy,
                    GrayPolicy grayPolicy, Integer maxRequestSizeBytes) {

    public Route(String routeId, String pathPattern, Set<String> methods, UpstreamTarget target,
                 int stripPrefix, AuthPolicy authPolicy, RateLimitPolicy rateLimitPolicy,
                 ResiliencePolicy resiliencePolicy, GrayPolicy grayPolicy) {
        this(routeId, pathPattern, methods, target, stripPrefix, authPolicy, rateLimitPolicy,
                resiliencePolicy, grayPolicy, null);
    }

    public Route(String routeId, String pathPattern, Set<String> methods, UpstreamTarget target,
                 int stripPrefix, AuthPolicy authPolicy) {
        this(routeId, pathPattern, methods, target, stripPrefix, authPolicy, null, null, null);
    }

    public Route(String routeId, String pathPattern, Set<String> methods, UpstreamTarget target,
                 int stripPrefix, AuthPolicy authPolicy, RateLimitPolicy rateLimitPolicy) {
        this(routeId, pathPattern, methods, target, stripPrefix, authPolicy, rateLimitPolicy, null, null);
    }

    public Route(String routeId, String pathPattern, Set<String> methods, UpstreamTarget target,
                 int stripPrefix, AuthPolicy authPolicy, RateLimitPolicy rateLimitPolicy,
                 ResiliencePolicy resiliencePolicy) {
        this(routeId, pathPattern, methods, target, stripPrefix, authPolicy, rateLimitPolicy,
                resiliencePolicy, null);
    }

    public Route(String routeId, String pathPattern, Set<String> methods, URI upstreamUri,
                 int stripPrefix, AuthPolicy authPolicy) {
        this(routeId, pathPattern, methods, UpstreamTarget.parse(upstreamUri), stripPrefix, authPolicy,
                null, null, null);
    }

    public Route(String routeId, String pathPattern, Set<String> methods, URI upstreamUri,
                 int stripPrefix, AuthPolicy authPolicy, RateLimitPolicy rateLimitPolicy) {
        this(routeId, pathPattern, methods, UpstreamTarget.parse(upstreamUri), stripPrefix, authPolicy,
                rateLimitPolicy, null, null);
    }

    public Route(String routeId, String pathPattern, Set<String> methods, URI upstreamUri,
                 int stripPrefix, AuthPolicy authPolicy, RateLimitPolicy rateLimitPolicy,
                 ResiliencePolicy resiliencePolicy) {
        this(routeId, pathPattern, methods, UpstreamTarget.parse(upstreamUri), stripPrefix, authPolicy,
                rateLimitPolicy, resiliencePolicy, null);
    }

    public URI upstreamUri() {
        return target.uri();
    }

    public Route {
        if (routeId == null || routeId.isBlank()) {
            throw new IllegalArgumentException("route-id must not be blank");
        }
        if (pathPattern == null || !pathPattern.startsWith("/") || pathPattern.startsWith("//")) {
            throw new IllegalArgumentException("path-pattern must be an absolute path");
        }
        String literal = pathPattern.endsWith("/**")
                ? pathPattern.substring(0, pathPattern.length() - 3) : pathPattern;
        if (literal.contains("*") || literal.contains("?") || literal.contains("#")) {
            throw new IllegalArgumentException("only a trailing /** wildcard is supported");
        }
        try {
            URI.create(literal.isEmpty() ? "/" : literal);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("path-pattern must be a valid URI path");
        }
        if (methods == null || methods.isEmpty()) {
            throw new IllegalArgumentException("methods must not be empty");
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String method : methods) {
            if (method == null || !method.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) {
                throw new IllegalArgumentException("invalid HTTP method");
            }
            normalized.add(method.toUpperCase(Locale.ROOT));
        }
        methods = Set.copyOf(normalized);
        if (target == null) {
            throw new IllegalArgumentException("upstream-uri target must not be null");
        }
        if (maxRequestSizeBytes != null && (maxRequestSizeBytes <= 0
                || target instanceof UpstreamTarget.Dubbo
                || target instanceof UpstreamTarget.LlmCatalog
                || (target instanceof UpstreamTarget.Llm && "/v1/images/generations".equals(pathPattern)))) {
            throw new IllegalArgumentException("max-request-size-bytes requires a positive HTTP body limit");
        }
        if (target instanceof UpstreamTarget.Llm llm) {
            LlmModel.ModelType expectedType = switch (pathPattern) {
                case "/v1/chat/completions" -> LlmModel.ModelType.CHAT;
                case "/v1/embeddings" -> LlmModel.ModelType.EMBEDDING;
                case "/v1/rerank" -> LlmModel.ModelType.RERANK;
                case "/v1/images/generations" -> LlmModel.ModelType.IMAGE_GEN;
                default -> throw new IllegalArgumentException(
                        "path-pattern must be a supported LLM endpoint for an LLM target");
            };
            if (!methods.equals(Set.of("POST"))) {
                throw new IllegalArgumentException("methods must contain only POST for an LLM target");
            }
            if (authPolicy != AuthPolicy.API_KEY) {
                throw new IllegalArgumentException("auth-policy must be API_KEY for an LLM target");
            }
            if (stripPrefix != 0) {
                throw new IllegalArgumentException("strip-prefix must be zero for an LLM target");
            }
            if (grayPolicy != null) {
                throw new IllegalArgumentException("gray is not allowed for an LLM target");
            }
            for (int i = 0; i < llm.models().size(); i++) {
                if (llm.models().get(i).modelType() != expectedType) {
                    throw new IllegalArgumentException(
                            "llm.models[" + i + "].model-type does not match path-pattern");
                }
            }
        }
        if (target instanceof UpstreamTarget.LlmCatalog) {
            if (!"/v1/models".equals(pathPattern)) {
                throw new IllegalArgumentException("path-pattern must be /v1/models for an LLM catalog target");
            }
            if (!methods.equals(Set.of("GET"))) {
                throw new IllegalArgumentException("methods must contain only GET for an LLM catalog target");
            }
            if (authPolicy != AuthPolicy.API_KEY) {
                throw new IllegalArgumentException("auth-policy must be API_KEY for an LLM catalog target");
            }
            if (stripPrefix != 0) {
                throw new IllegalArgumentException("strip-prefix must be zero for an LLM catalog target");
            }
            if (grayPolicy != null) {
                throw new IllegalArgumentException("gray is not allowed for an LLM catalog target");
            }
        }
        if (target instanceof UpstreamTarget.Dubbo && stripPrefix != 0) {
            throw new IllegalArgumentException("strip-prefix must be zero for a Dubbo target");
        }
        if (stripPrefix < 0) {
            throw new IllegalArgumentException("strip-prefix must not be negative");
        }
        int literalSegments = 0;
        for (String segment : literal.split("/")) {
            if (!segment.isEmpty()) {
                literalSegments++;
            }
        }
        if (stripPrefix > literalSegments) {
            throw new IllegalArgumentException("strip-prefix must not exceed literal path segment count");
        }
        if (authPolicy == null) {
            throw new IllegalArgumentException("auth-policy must be explicitly declared");
        }
        if (rateLimitPolicy != null
                && (rateLimitPolicy.dimension() == RateLimitDimension.API_KEY
                || rateLimitPolicy.dimension() == RateLimitDimension.OWNER)
                && authPolicy != AuthPolicy.API_KEY) {
            throw new IllegalArgumentException("rate-limit.dimension requires auth-policy API_KEY");
        }
        if (grayPolicy != null
                && (grayPolicy.key() == GrayKey.API_KEY_ID || grayPolicy.key() == GrayKey.OWNER)
                && authPolicy != AuthPolicy.API_KEY) {
            throw new IllegalArgumentException("gray.key requires auth-policy API_KEY");
        }
    }
}
