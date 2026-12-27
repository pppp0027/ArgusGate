package com.pppp.argusgate.core.config;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.convert.ConversionException;
import org.springframework.core.env.ConfigurableEnvironment;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

/**
 * Validates extracted route YAML AST nodes against the canonical route schema, enforcing object
 * shape, required policy fields, and native scalar tags while reusing Spring conversion for
 * placeholder-backed integers and durations.
 */
final class RouteYamlNodeValidator {

    private RouteYamlNodeValidator() {
    }

    static void validateRoutes(Node routesNode, ConfigurableEnvironment environment) {
        if (!(routesNode instanceof SequenceNode routes)) {
            throw RouteYamlSchema.invalid(RouteYamlSchema.ROOT, "must be a list");
        }
        if (routes.getValue().isEmpty()) {
            throw RouteYamlSchema.invalid(RouteYamlSchema.ROOT, "must not be empty");
        }
        for (int index = 0; index < routes.getValue().size(); index++) {
            String path = RouteYamlSchema.ROOT + "[" + index + "]";
            Map<String, Node> route = requireObject(routes.getValue().get(index), path,
                    RouteYamlSchema.ROUTE_FIELDS, false);
            for (var entry : route.entrySet()) {
                String field = path + "." + entry.getKey();
                switch (entry.getKey()) {
                    case "dubbo" -> validateDubbo(entry.getValue(), field);
                    case "llm" -> validateLlm(entry.getValue(), field, environment);
                    case "resilience" -> validateResilience(entry.getValue(), field, environment);
                    case "rate-limit" -> validatePolicy(entry.getValue(), field,
                            RouteYamlSchema.RATE_LIMIT_FIELDS, environment);
                    case "gray" -> validateGray(entry.getValue(), field, environment);
                    case "methods" -> validateMethods(entry.getValue(), field);
                    case "strip-prefix", "max-request-size-bytes" -> requireInteger(entry.getValue(), field, environment);
                    default -> requireScalar(entry.getValue(), field, Tag.STR);
                }
            }
        }
    }

    private static void validateLlm(Node value, String path, ConfigurableEnvironment environment) {
        Node models = requireObject(value, path, Set.of("models"), true).get("models");
        if (!(models instanceof SequenceNode list) || list.getValue().isEmpty()) {
            throw RouteYamlSchema.invalid(path + ".models", "must be a nonempty list");
        }
        for (int index = 0; index < list.getValue().size(); index++) {
            String item = path + ".models[" + index + "]";
            var model = requireObject(list.getValue().get(index), item,
                    Set.of("name", "primary", "fallback", "quota", "failover"), false);
            requireScalar(model.get("name"), item + ".name", Tag.STR);
            for (String role : List.of("primary", "fallback")) {
                if ("primary".equals(role) || model.containsKey(role)) {
                    String deployment = item + "." + role;
                    requireObject(model.get(role), deployment, Set.of("provider", "model"), true)
                            .forEach((key, node) -> requireScalar(node, deployment + "." + key, Tag.STR));
                }
            }
            String quota = item + ".quota";
            var fields = requireObject(model.get("quota"), quota,
                    Set.of("dimension", "window", "token-limit", "max-output-tokens"), true);
            requireScalar(fields.get("dimension"), quota + ".dimension", Tag.STR);
            requireScalar(fields.get("window"), quota + ".window", Tag.STR);
            requireInteger(fields.get("max-output-tokens"), quota + ".max-output-tokens", environment);
            requireInteger(fields.get("token-limit"), quota + ".token-limit", environment, Long.class);
            if (model.containsKey("failover")) {
                validateFailover(model.get("failover"), item + ".failover", environment);
            }
        }
    }

    private static void validateFailover(Node value, String path, ConfigurableEnvironment environment) {
        var fields = requireObject(value, path, Set.of("enabled", "statuses"), false);
        if (fields.containsKey("enabled") && (!(fields.get("enabled") instanceof ScalarNode scalar)
                || !Tag.BOOL.equals(scalar.getTag()) || !Set.of("true", "false").contains(scalar.getValue()))) {
            throw RouteYamlSchema.invalid(path + ".enabled", "must be a boolean");
        }
        if (fields.containsKey("statuses")) {
            if (!(fields.get("statuses") instanceof SequenceNode statuses)) {
                throw RouteYamlSchema.invalid(path + ".statuses", "must be a list");
            }
            for (int index = 0; index < statuses.getValue().size(); index++) {
                requireInteger(statuses.getValue().get(index), path + ".statuses[" + index + "]", environment);
            }
        }
    }

    private static void validateDubbo(Node value, String path) {
        Map<String, Node> dubbo = requireObject(value, path, RouteYamlSchema.DUBBO_FIELDS, false);
        for (String required : Set.of("service", "interface", "method", "parameter-types")) {
            if (!dubbo.containsKey(required)) {
                throw RouteYamlSchema.invalid(path + "." + required, "must be set");
            }
        }
        for (var entry : dubbo.entrySet()) {
            String field = path + "." + entry.getKey();
            switch (entry.getKey()) {
                case "parameter-types" -> validateMethods(entry.getValue(), field);
                case "idempotent" -> {
                    if (!(entry.getValue() instanceof ScalarNode scalar) || !Tag.BOOL.equals(scalar.getTag())
                            || !("true".equals(scalar.getValue()) || "false".equals(scalar.getValue()))) {
                        throw RouteYamlSchema.invalid(field, "must be a boolean");
                    }
                }
                default -> requireScalar(entry.getValue(), field, Tag.STR);
            }
        }
    }

    private static void validateResilience(Node value, String path, ConfigurableEnvironment environment) {
        Map<String, Node> policy = requireObject(value, path, RouteYamlSchema.RESILIENCE_FIELDS, false);
        for (var entry : policy.entrySet()) {
            String field = path + "." + entry.getKey();
            switch (entry.getKey()) {
                case "retry" -> validatePolicy(entry.getValue(), field, RouteYamlSchema.RETRY_FIELDS, environment);
                case "circuit-breaker" -> validatePolicy(entry.getValue(), field,
                        RouteYamlSchema.CIRCUIT_BREAKER_FIELDS, environment);
                case "timeout" -> requireDuration(entry.getValue(), field, environment);
                default -> throw RouteYamlSchema.invalid(field, "is unsupported");
            }
        }
    }

    private static void validateGray(Node value, String path, ConfigurableEnvironment environment) {
        Map<String, Node> gray = requireObject(value, path, RouteYamlSchema.GRAY_FIELDS, false);
        for (String required : List.of("baseline-version", "candidate-version",
                "candidate-basis-points", "key")) {
            if (!gray.containsKey(required)) {
                throw RouteYamlSchema.invalid(path + "." + required, "must be set");
            }
        }
        for (var entry : gray.entrySet()) {
            String field = path + "." + entry.getKey();
            switch (entry.getKey()) {
                case "candidate-basis-points" -> requireInteger(entry.getValue(), field, environment);
                case "baseline-version", "candidate-version", "key", "header-name", "fallback" ->
                        requireScalar(entry.getValue(), field, Tag.STR);
                default -> throw RouteYamlSchema.invalid(field, "is unsupported");
            }
        }
    }

    private static void validatePolicy(Node value, String path, Set<String> fields,
                                       ConfigurableEnvironment environment) {
        Map<String, Node> policy = requireObject(value, path, fields, true);
        for (var entry : policy.entrySet()) {
            String field = path + "." + entry.getKey();
            switch (entry.getKey()) {
                case "initial-backoff", "max-backoff", "wait-duration-in-open-state", "refill-period" ->
                        requireDuration(entry.getValue(), field, environment);
                case "dimension" -> requireScalar(entry.getValue(), field, Tag.STR);
                default -> requireInteger(entry.getValue(), field, environment);
            }
        }
    }

    private static Map<String, Node> requireObject(Node value, String path, Set<String> allowed, boolean required) {
        if (!(value instanceof MappingNode mapping)) {
            throw RouteYamlSchema.invalid(path, "must be an object");
        }
        Map<String, Node> result = RouteYamlTree.resolveMapping(mapping, path, RouteYamlTree.MappingScope.STRICT);
        if (result.isEmpty()) {
            throw RouteYamlSchema.invalid(path, "must not be empty");
        }
        for (String key : result.keySet()) {
            if (!allowed.contains(key)) {
                throw RouteYamlSchema.invalid(path + "." + key, "is unsupported");
            }
        }
        if (required) {
            for (String key : allowed) {
                if (!result.containsKey(key)) {
                    throw RouteYamlSchema.invalid(path + "." + key, "must be set");
                }
            }
        }
        return result;
    }

    private static void validateMethods(Node value, String path) {
        if (!(value instanceof SequenceNode sequence)) {
            throw RouteYamlSchema.invalid(path, "must be a list");
        }
        for (int index = 0; index < sequence.getValue().size(); index++) {
            requireScalar(sequence.getValue().get(index), path + "[" + index + "]", Tag.STR);
        }
    }

    private static void requireScalar(Node value, String path, Tag tag) {
        if (!(value instanceof ScalarNode scalar) || !tag.equals(scalar.getTag())) {
            throw RouteYamlSchema.invalid(path, Tag.INT.equals(tag) ? "must be an integer" : "must be a string");
        }
    }

    private static void requireInteger(Node value, String path, ConfigurableEnvironment environment) {
        requireInteger(value, path, environment, Integer.class);
    }

    private static void requireInteger(Node value, String path, ConfigurableEnvironment environment, Class<?> type) {
        if (!(value instanceof ScalarNode scalar)
                || !(Tag.INT.equals(scalar.getTag()) || Tag.STR.equals(scalar.getTag())
                && scalar.getValue().contains("${"))) {
            throw RouteYamlSchema.invalid(path, "must be an integer");
        }
        try {
            ApplicationConversionService.getSharedInstance().convert(
                    environment.resolveRequiredPlaceholders(scalar.getValue()), type);
        } catch (IllegalArgumentException | ConversionException exception) {
            throw RouteYamlSchema.invalid(path, "must be an integer in the supported range");
        }
    }

    private static void requireDuration(Node value, String path, ConfigurableEnvironment environment) {
        if (!(value instanceof ScalarNode scalar)
                || !(Tag.STR.equals(scalar.getTag()) || Tag.INT.equals(scalar.getTag()))) {
            throw RouteYamlSchema.invalid(path, "must be a duration");
        }
        try {
            DurationStyle.detectAndParse(environment.resolveRequiredPlaceholders(scalar.getValue()));
        } catch (IllegalArgumentException | ArithmeticException exception) {
            throw RouteYamlSchema.invalid(path, "must be a duration");
        }
    }
}
