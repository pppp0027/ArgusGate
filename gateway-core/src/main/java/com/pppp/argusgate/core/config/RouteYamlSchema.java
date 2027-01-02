package com.pppp.argusgate.core.config;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Canonical route configuration schema, flattened key grammar, and sanitized error builder. */
final class RouteYamlSchema {

    static final String ROOT = "argusgate.routes";
    static final Set<String> ROUTE_FIELDS = Set.of(
            "route-id", "path-pattern", "methods", "upstream-uri", "strip-prefix", "auth-policy", "max-request-size-bytes",
            "rate-limit", "resilience", "dubbo", "gray", "llm", "llm-catalog");
    static final Set<String> DUBBO_FIELDS = Set.of("service", "interface", "method", "parameter-types",
            "group", "version", "idempotent");
    static final Set<String> GRAY_FIELDS = Set.of("baseline-version", "candidate-version",
            "candidate-basis-points", "key", "header-name", "fallback");
    static final Set<String> RATE_LIMIT_FIELDS = Set.of("capacity", "refill-tokens",
            "refill-period", "dimension");
    static final Set<String> RESILIENCE_FIELDS = Set.of("timeout", "retry", "circuit-breaker");
    static final Set<String> RETRY_FIELDS = Set.of("max-attempts", "initial-backoff", "max-backoff");
    static final Set<String> CIRCUIT_BREAKER_FIELDS = Set.of("sliding-window-size", "minimum-calls",
            "failure-rate-threshold", "wait-duration-in-open-state", "permitted-calls-in-half-open");
    static final Set<String> OBJECT_PATHS = Set.of(
            "dubbo", "rate-limit", "resilience", "resilience.retry", "resilience.circuit-breaker", "gray", "llm");

    private static final Pattern LLM_PROPERTY = Pattern.compile("llm\\.models\\[(?:0|[1-9][0-9]*)]\\."
            + "(?:name|display-name|model-type"
            + "|(?:primary|fallback)\\.(?:model|provider)"
            + "|quota\\.(?:dimension|window|token-limit|max-output-tokens)"
            + "|failover\\.(?:enabled|statuses(?:\\[(?:0|[1-9][0-9]*)])?)"
            + "|capabilities\\.(?:(?:input-modalities|output-modalities|structured-output)(?:\\[(?:0|[1-9][0-9]*)])?"
            + "|context-window|max-output-tokens|tool-calling|web-search"
            + "|thinking\\.(?:mode|default-effort|compatible-with-tools|supported-efforts(?:\\[(?:0|[1-9][0-9]*)])?))"
            + "|spec\\.(?:dimension|max-documents|max-images|(?:sizes|qualities)(?:\\[(?:0|[1-9][0-9]*)])?))");

    private static final Set<String> ALLOWED = allAllowed();
    private static final Pattern ROUTE_PROPERTY = Pattern.compile(
            "argusgate\\.routes\\[(0|[1-9][0-9]*)](?:\\.(.+))?");
    private static final Pattern METHOD_PROPERTY = Pattern.compile("methods\\[(0|[1-9][0-9]*)]");

    private RouteYamlSchema() {
    }

    record RoutePropertyKey(int index, String fieldPath) {
    }

    static boolean isUnderRoutes(String name) {
        return name.equals(ROOT) || name.startsWith(ROOT + ".") || name.startsWith(ROOT + "[");
    }

    static boolean isObjectPath(String fieldPath) {
        return OBJECT_PATHS.contains(fieldPath);
    }

    static RoutePropertyKey parseRouteProperty(String name) {
        Matcher matcher = ROUTE_PROPERTY.matcher(name);
        if (!matcher.matches() || matcher.group(2) == null) {
            throw invalid(name, "must name a route field using a numeric list index");
        }
        String fieldPath = matcher.group(2);
        if (fieldPath.startsWith("llm.") && !LLM_PROPERTY.matcher(fieldPath).matches()) {
            throw invalid(ROOT + "[" + matcher.group(1) + "].llm", "has an unsupported model field");
        }
        if (!ALLOWED.contains(fieldPath) && !METHOD_PROPERTY.matcher(fieldPath).matches()
                && !LLM_PROPERTY.matcher(fieldPath).matches()
                && !fieldPath.matches("dubbo\\.parameter-types\\[(0|[1-9][0-9]*)]")) {
            throw invalid(name, "is unsupported");
        }
        return new RoutePropertyKey(parseIndex(matcher.group(1), ROOT), fieldPath);
    }

    static Integer matchListIndex(String fieldName, String routePath, String listName) {
        Matcher matcher = Pattern.compile(Pattern.quote(listName) + "\\[(0|[1-9][0-9]*)]").matcher(fieldName);
        if (!matcher.matches()) {
            return null;
        }
        return parseIndex(matcher.group(1), routePath + "." + listName);
    }

    static int parseIndex(String value, String path) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exception) {
            throw invalid(path, "has an unsupported list index");
        }
    }

    static IllegalArgumentException invalid(String path, String reason) {
        String safe = path.replaceAll("[^A-Za-z0-9._\\[\\]-]", "_");
        return new IllegalArgumentException("configuration field "
                + (safe.length() <= 200 ? safe : safe.substring(0, 200)) + " " + reason);
    }

    private static Set<String> allAllowed() {
        Set<String> allowed = new HashSet<>(ROUTE_FIELDS);
        for (String field : DUBBO_FIELDS) {
            allowed.add("dubbo." + field);
        }
        for (String field : RATE_LIMIT_FIELDS) {
            allowed.add("rate-limit." + field);
        }
        for (String field : GRAY_FIELDS) {
            allowed.add("gray." + field);
        }
        for (String field : RESILIENCE_FIELDS) {
            allowed.add("resilience." + field);
        }
        for (String field : RETRY_FIELDS) {
            allowed.add("resilience.retry." + field);
        }
        for (String field : CIRCUIT_BREAKER_FIELDS) {
            allowed.add("resilience.circuit-breaker." + field);
        }
        return Set.copyOf(allowed);
    }
}
