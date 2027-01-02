package com.pppp.argusgate.model.config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.CircuitBreakerPolicy;
import com.pppp.argusgate.model.route.GrayFallback;
import com.pppp.argusgate.model.route.GrayKey;
import com.pppp.argusgate.model.route.GrayPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.ResiliencePolicy;
import com.pppp.argusgate.model.route.RetryPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;

/**
 * Strict JSON to candidate conversion and deterministic canonical output. Whole-configuration
 * conflicts and references stay in {@link GatewayConfigValidator}; this class only checks text
 * shape and single-item domain rules.
 */
public final class GatewayConfigJsonCodec {

    public static final int MAX_CONTENT_BYTES = 1024 * 1024;
    private static final JsonFactory FACTORY = new JsonFactory();
    private final int maxContentBytes;

    public GatewayConfigJsonCodec() {
        this(MAX_CONTENT_BYTES);
    }

    public GatewayConfigJsonCodec(int maxContentBytes) {
        if (maxContentBytes < 1) {
            throw new IllegalArgumentException("configuration size limit must be positive");
        }
        this.maxContentBytes = maxContentBytes;
    }

    public GatewayConfigCandidate parse(String content) {
        if (content != null && content.getBytes(StandardCharsets.UTF_8).length > maxContentBytes) {
            throw new IllegalArgumentException("configuration exceeds size limit at $");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("configuration content must not be blank at $");
        }
        try (JsonParser parser = FACTORY.createParser(content)) {
            JsonToken token = token(parser, "$");
            if (token != JsonToken.START_OBJECT) {
                throw invalid("$", parser);
            }
            List<Route> routes = null;
            List<ApiKey> keys = null;
            boolean schema = false;
            Set<String> fields = new HashSet<>();
            while (true) {
                JsonToken next = token(parser, "$");
                if (next == JsonToken.END_OBJECT) {
                    break;
                }
                if (next != JsonToken.FIELD_NAME) {
                    throw invalid("$", parser);
                }
                String name = parser.currentName();
                String path = "$." + name;
                if ("schemaVersion".equals(name)) {
                    duplicate(fields, name, path, parser);
                    requireSchema(parser);
                    schema = true;
                } else if ("routes".equals(name)) {
                    duplicate(fields, name, path, parser);
                    routes = parseRoutes(parser);
                } else if ("api-keys".equals(name)) {
                    duplicate(fields, name, path, parser);
                    keys = parseKeys(parser);
                } else {
                    throw invalid("$", parser);
                }
            }
            if (!schema) { throw missing("$.schemaVersion", parser); }
            if (routes == null) { throw missing("$.routes", parser); }
            if (keys == null) { throw missing("$.api-keys", parser); }
            if (token(parser, "$") != null) {
                throw invalid("$", parser);
            }
            return new GatewayConfigCandidate(routes, keys);
        } catch (com.fasterxml.jackson.core.JsonParseException exception) {
            throw invalid("$", exception.getLocation());
        } catch (IOException exception) {
            throw new IllegalArgumentException("configuration could not be read at $");
        }
    }

    /**
     * Writes the existing schema in a deterministic order: schema, routes sorted by route ID,
     * API keys sorted by key ID, sorted string collections and omitted default-valued optional
     * fields. Positional Dubbo parameter lists keep their order.
     */
    public String write(GatewayConfigCandidate candidate) {
        if (candidate == null) {
            throw new IllegalArgumentException("argusgate configuration candidate must not be null");
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (JsonGenerator generator = FACTORY.createGenerator(output, JsonEncoding.UTF8)) {
            generator.writeStartObject();
            generator.writeNumberField("schemaVersion", 1);
            generator.writeArrayFieldStart("routes");
            for (Route route : candidate.routes().stream().sorted(
                    java.util.Comparator.comparing(Route::routeId)).toList()) {
                writeRoute(generator, route);
            }
            generator.writeEndArray();
            generator.writeArrayFieldStart("api-keys");
            for (ApiKey key : candidate.apiKeys().stream().sorted(
                    java.util.Comparator.comparing(ApiKey::keyId)).toList()) {
                writeKey(generator, key);
            }
            generator.writeEndArray();
            generator.writeEndObject();
        } catch (IOException exception) {
            throw new IllegalArgumentException("configuration could not be serialized at $");
        }
        byte[] bytes = output.toByteArray();
        if (bytes.length > maxContentBytes) {
            throw new IllegalArgumentException("configuration exceeds size limit at $");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeRoute(JsonGenerator generator, Route route) throws IOException {
        generator.writeStartObject();
        generator.writeStringField("route-id", route.routeId());
        generator.writeStringField("path-pattern", route.pathPattern());
        generator.writeArrayFieldStart("methods");
        for (String method : route.methods().stream().sorted().toList()) {
            generator.writeString(method);
        }
        generator.writeEndArray();
        if (route.target() instanceof UpstreamTarget.Dubbo dubbo) {
            writeDubbo(generator, dubbo);
        } else if (route.target() instanceof UpstreamTarget.Llm llm) {
            LlmRouteJsonCodec.write(generator, llm);
        } else if (route.target() instanceof UpstreamTarget.LlmCatalog) {
            generator.writeBooleanField("llm-catalog", true);
        } else {
            generator.writeStringField("upstream-uri", route.upstreamUri().toString());
        }
        if (route.maxRequestSizeBytes() != null) {
            generator.writeNumberField("max-request-size-bytes", route.maxRequestSizeBytes());
        }
        if (route.stripPrefix() != 0) {
            generator.writeNumberField("strip-prefix", route.stripPrefix());
        }
        generator.writeStringField("auth-policy", route.authPolicy().name());
        if (route.rateLimitPolicy() != null) {
            writeRateLimit(generator, route.rateLimitPolicy());
        }
        if (route.resiliencePolicy() != null) {
            writeResilience(generator, route.resiliencePolicy());
        }
        if (route.grayPolicy() != null) {
            writeGray(generator, route.grayPolicy());
        }
        generator.writeEndObject();
    }

    private static void writeGray(JsonGenerator generator, GrayPolicy policy) throws IOException {
        generator.writeObjectFieldStart("gray");
        generator.writeStringField("baseline-version", policy.baselineVersion());
        generator.writeStringField("candidate-version", policy.candidateVersion());
        generator.writeNumberField("candidate-basis-points", policy.candidateBasisPoints());
        generator.writeStringField("key", policy.key().name());
        if (policy.key() == GrayKey.HEADER) {
            generator.writeStringField("header-name", policy.headerName());
        }
        generator.writeStringField("fallback", policy.fallback().name());
        generator.writeEndObject();
    }

    private static void writeDubbo(JsonGenerator generator, UpstreamTarget.Dubbo dubbo) throws IOException {
        generator.writeObjectFieldStart("dubbo");
        generator.writeStringField("service", dubbo.serviceName());
        generator.writeStringField("interface", dubbo.interfaceName());
        generator.writeStringField("method", dubbo.method());
        generator.writeArrayFieldStart("parameter-types");
        for (String type : dubbo.parameterTypes()) {
            generator.writeString(type);
        }
        generator.writeEndArray();
        if (!dubbo.group().isEmpty()) {
            generator.writeStringField("group", dubbo.group());
        }
        if (!dubbo.version().isEmpty()) {
            generator.writeStringField("version", dubbo.version());
        }
        if (dubbo.idempotent()) {
            generator.writeBooleanField("idempotent", true);
        }
        generator.writeEndObject();
    }

    private static void writeRateLimit(JsonGenerator generator, RateLimitPolicy policy) throws IOException {
        generator.writeObjectFieldStart("rate-limit");
        generator.writeNumberField("capacity", policy.capacity());
        generator.writeNumberField("refill-tokens", policy.refillTokens());
        generator.writeNumberField("refill-period-ms", millis(policy.refillPeriod(), "rate-limit.refill-period"));
        generator.writeStringField("dimension", policy.dimension().name());
        generator.writeEndObject();
    }

    private static void writeResilience(JsonGenerator generator, ResiliencePolicy policy) throws IOException {
        generator.writeObjectFieldStart("resilience");
        if (policy.timeout() != null) {
            generator.writeNumberField("timeout-ms", millis(policy.timeout(), "resilience.timeout"));
        }
        if (policy.retry() != null) {
            RetryPolicy retry = policy.retry();
            generator.writeObjectFieldStart("retry");
            generator.writeNumberField("max-attempts", retry.maxAttempts());
            generator.writeNumberField("initial-backoff-ms",
                    millis(retry.initialBackoff(), "retry.initial-backoff"));
            generator.writeNumberField("max-backoff-ms", millis(retry.maxBackoff(), "retry.max-backoff"));
            generator.writeEndObject();
        }
        if (policy.circuitBreaker() != null) {
            CircuitBreakerPolicy circuit = policy.circuitBreaker();
            generator.writeObjectFieldStart("circuit-breaker");
            generator.writeNumberField("sliding-window-size", circuit.slidingWindowSize());
            generator.writeNumberField("minimum-calls", circuit.minimumCalls());
            generator.writeNumberField("failure-rate-threshold", circuit.failureRateThreshold());
            generator.writeNumberField("wait-duration-in-open-state-ms",
                    millis(circuit.waitDurationInOpenState(), "circuit-breaker.wait-duration-in-open-state"));
            generator.writeNumberField("permitted-calls-in-half-open", circuit.permittedCallsInHalfOpen());
            generator.writeEndObject();
        }
        generator.writeEndObject();
    }

    private static void writeKey(JsonGenerator generator, ApiKey key) throws IOException {
        generator.writeStartObject();
        generator.writeStringField("key-id", key.keyId());
        generator.writeStringField("owner", key.owner());
        generator.writeStringField("key-hash", key.keyHash());
        generator.writeStringField("status", key.status().name());
        if (key.expiresAt() != null) {
            generator.writeStringField("expires-at", key.expiresAt().toString());
        }
        generator.writeArrayFieldStart("allowed-routes");
        for (String routeId : key.allowedRoutes().stream().sorted().toList()) {
            generator.writeString(routeId);
        }
        generator.writeEndArray();
        generator.writeEndObject();
    }

    private static long millis(Duration duration, String field) {
        if (duration.getNano() % 1_000_000 != 0) {
            throw new IllegalArgumentException(field + " must be a whole number of milliseconds");
        }
        try {
            return duration.toMillis();
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException(field + " is too large");
        }
    }

    static void duplicate(Set<String> fields, String name, String path, JsonParser parser) {
        if (!fields.add(name)) {
            throw new IllegalArgumentException("duplicate configuration field " + path + location(parser.currentLocation()));
        }
    }

    private static void requireSchema(JsonParser parser) throws IOException {
        String path = "$.schemaVersion";
        JsonToken token = token(parser, path);
        if (token != JsonToken.VALUE_NUMBER_INT) {
            throw invalid(path, parser);
        }
        String value = parser.getText();
        if (!"1".equals(value)) {
            throw new IllegalArgumentException("unsupported configuration schemaVersion at " + path
                    + location(parser.currentLocation()));
        }
    }

    private static List<Route> parseRoutes(JsonParser parser) throws IOException {
        JsonToken token = token(parser, "$.routes");
        if (token != JsonToken.START_ARRAY) {
            throw invalid("$.routes", parser);
        }
        List<Route> routes = new ArrayList<>();
        int index = 0;
        while (true) {
            JsonToken item = token(parser, "$.routes[" + index + "]");
            if (item == JsonToken.END_ARRAY) {
                break;
            }
            if (item != JsonToken.START_OBJECT) {
                throw invalid("$.routes[" + index + "]", parser);
            }
            routes.add(parseRoute(parser, index));
            index++;
        }
        return routes;
    }

    private static Route parseRoute(JsonParser parser, int index) throws IOException {
        String path = "$.routes[" + index + "]";
        String routeId = null;
        String pattern = null;
        List<String> methods = null;
        String upstream = null;
        UpstreamTarget.Dubbo dubbo = null;
        UpstreamTarget.Llm llm = null;
        boolean llmCatalog = false;
        Integer strip = null;
        Integer maxRequestSizeBytes = null;
        String policy = null;
        RateLimitPolicy rateLimit = null;
        ResiliencePolicy resilience = null;
        GrayPolicy gray = null;
        Set<String> fields = new HashSet<>();
        while (true) {
            JsonToken next = token(parser, path);
            if (next == JsonToken.END_OBJECT) {
                break;
            }
            if (next != JsonToken.FIELD_NAME) {
                throw invalid(path, parser);
            }
            String name = parser.currentName();
            String field = path + "." + name;
            switch (name) {
                case "route-id", "path-pattern", "auth-policy" -> {
                    duplicate(fields, name, field, parser);
                    String value = readString(parser, field);
                    if ("route-id".equals(name)) { routeId = value; }
                    else if ("path-pattern".equals(name)) { pattern = value; }
                    else { policy = value; }
                }
                case "upstream-uri" -> {
                    duplicate(fields, name, field, parser);
                    upstream = readString(parser, field);
                }
                case "dubbo" -> {
                    duplicate(fields, name, field, parser);
                    dubbo = parseDubbo(parser, field);
                }
                case "llm" -> {
                    duplicate(fields, name, field, parser);
                    llm = LlmRouteJsonCodec.parse(parser, path);
                }
                case "llm-catalog" -> {
                    duplicate(fields, name, field, parser);
                    if (token(parser, field) != JsonToken.VALUE_TRUE) {
                        throw invalid(field, parser);
                    }
                    llmCatalog = true;
                }
                case "methods" -> {
                    duplicate(fields, name, field, parser);
                    methods = readStringArray(parser, field, false);
                }
                case "max-request-size-bytes" -> {
                    duplicate(fields, name, field, parser);
                    maxRequestSizeBytes = readInt(parser, field);
                }
                case "strip-prefix" -> {
                    duplicate(fields, name, field, parser);
                    strip = readInt(parser, field);
                }
                case "rate-limit" -> {
                    duplicate(fields, name, field, parser);
                    rateLimit = parseRateLimit(parser, field);
                }
                case "resilience" -> {
                    duplicate(fields, name, field, parser);
                    resilience = parseResilience(parser, field);
                }
                case "gray" -> {
                    duplicate(fields, name, field, parser);
                    gray = parseGray(parser, field);
                }
                default -> throw invalid(path, parser);
            }
        }
        if (routeId == null) { throw missing(path + ".route-id", parser); }
        if (pattern == null) { throw missing(path + ".path-pattern", parser); }
        if (methods == null) { throw missing(path + ".methods", parser); }
        if ((upstream == null ? 0 : 1) + (dubbo == null ? 0 : 1)
                + (llm == null ? 0 : 1) + (llmCatalog ? 1 : 0) != 1) {
            throw new IllegalArgumentException(
                    "exactly one of upstream-uri, dubbo, llm or llm-catalog must be set at " + path
                            + location(parser.currentLocation()));
        }
        if (policy == null) { throw missing(path + ".auth-policy", parser); }
        AuthPolicy authPolicy;
        try {
            authPolicy = AuthPolicy.valueOf(policy);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("invalid auth-policy at " + path + ".auth-policy"
                    + location(parser.currentLocation()));
        }
        UpstreamTarget target = llm != null ? llm : llmCatalog ? UpstreamTarget.LlmCatalog.INSTANCE : dubbo;
        if (upstream != null) {
            try {
                target = UpstreamTarget.parse(URI.create(upstream));
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("invalid upstream-uri at " + path + ".upstream-uri"
                        + location(parser.currentLocation()));
            }
        }
        try {
            return new Route(routeId, pattern, new LinkedHashSet<>(methods), target,
                    strip == null ? 0 : strip, authPolicy, rateLimit, resilience, gray, maxRequestSizeBytes);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(exception.getMessage() + " at " + path + "."
                    + routeField(exception.getMessage()) + location(parser.currentLocation()));
        }
    }

    private static UpstreamTarget.Dubbo parseDubbo(JsonParser parser, String path) throws IOException {
        if (token(parser, path) != JsonToken.START_OBJECT) {
            throw invalid(path, parser);
        }
        String service = null;
        String interfaceName = null;
        String method = null;
        List<String> parameterTypes = null;
        String group = "";
        String version = "";
        boolean idempotent = false;
        Set<String> fields = new HashSet<>();
        while (true) {
            JsonToken next = token(parser, path);
            if (next == JsonToken.END_OBJECT) { break; }
            if (next != JsonToken.FIELD_NAME) { throw invalid(path, parser); }
            String name = parser.currentName();
            String field = path + "." + name;
            switch (name) {
                case "service", "interface", "method", "group", "version" -> {
                    duplicate(fields, name, field, parser);
                    String value = readString(parser, field);
                    switch (name) {
                        case "service" -> service = value;
                        case "interface" -> interfaceName = value;
                        case "method" -> method = value;
                        case "group" -> group = value;
                        default -> version = value;
                    }
                }
                case "parameter-types" -> {
                    duplicate(fields, name, field, parser);
                    parameterTypes = readStringArray(parser, field, false);
                }
                case "idempotent" -> {
                    duplicate(fields, name, field, parser);
                    JsonToken value = token(parser, field);
                    if (value != JsonToken.VALUE_TRUE && value != JsonToken.VALUE_FALSE) {
                        throw invalid(field, parser);
                    }
                    idempotent = value == JsonToken.VALUE_TRUE;
                }
                default -> throw invalid(path, parser);
            }
        }
        for (String required : List.of("service", "interface", "method", "parameter-types")) {
            if (!fields.contains(required)) { throw missing(path + "." + required, parser); }
        }
        try {
            return new UpstreamTarget.Dubbo(service, interfaceName, method, parameterTypes, group, version, idempotent);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(exception.getMessage() + " at " + path
                    + location(parser.currentLocation()));
        }
    }

    private static RateLimitPolicy parseRateLimit(JsonParser parser, String path) throws IOException {
        if (token(parser, path) != JsonToken.START_OBJECT) {
            throw invalid(path, parser);
        }
        Integer capacity = null;
        Integer refillTokens = null;
        Integer refillPeriodMs = null;
        String dimension = null;
        Set<String> fields = new HashSet<>();
        while (true) {
            JsonToken next = token(parser, path);
            if (next == JsonToken.END_OBJECT) {
                break;
            }
            if (next != JsonToken.FIELD_NAME) {
                throw invalid(path, parser);
            }
            String name = parser.currentName();
            String field = path + "." + name;
            switch (name) {
                case "capacity" -> {
                    duplicate(fields, name, field, parser);
                    capacity = readInt(parser, field);
                }
                case "refill-tokens" -> {
                    duplicate(fields, name, field, parser);
                    refillTokens = readInt(parser, field);
                }
                case "refill-period-ms" -> {
                    duplicate(fields, name, field, parser);
                    refillPeriodMs = readInt(parser, field);
                }
                case "dimension" -> {
                    duplicate(fields, name, field, parser);
                    dimension = readString(parser, field);
                }
                default -> throw invalid(path, parser);
            }
        }
        if (capacity == null) { throw missing(path + ".capacity", parser); }
        if (refillTokens == null) { throw missing(path + ".refill-tokens", parser); }
        if (refillPeriodMs == null) { throw missing(path + ".refill-period-ms", parser); }
        if (dimension == null) { throw missing(path + ".dimension", parser); }
        RateLimitDimension parsedDimension;
        try {
            parsedDimension = RateLimitDimension.valueOf(dimension);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("invalid dimension at " + path + ".dimension"
                    + location(parser.currentLocation()));
        }
        try {
            return new RateLimitPolicy(capacity, refillTokens, Duration.ofMillis(refillPeriodMs),
                    parsedDimension);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(exception.getMessage() + " at " + path + "."
                    + rateLimitField(exception.getMessage()) + location(parser.currentLocation()));
        }
    }

    private static String rateLimitField(String message) {
        String lower = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("refill-tokens")) {
            return "refill-tokens";
        }
        if (lower.contains("refill-period")) {
            return "refill-period-ms";
        }
        if (lower.contains("dimension")) {
            return "dimension";
        }
        return "capacity";
    }

    private static ResiliencePolicy parseResilience(JsonParser parser, String path) throws IOException {
        if (token(parser, path) != JsonToken.START_OBJECT) {
            throw invalid(path, parser);
        }
        Integer timeoutMs = null;
        RetryPolicy retry = null;
        CircuitBreakerPolicy circuitBreaker = null;
        Set<String> fields = new HashSet<>();
        while (true) {
            JsonToken next = token(parser, path);
            if (next == JsonToken.END_OBJECT) {
                break;
            }
            if (next != JsonToken.FIELD_NAME) {
                throw invalid(path, parser);
            }
            String name = parser.currentName();
            String field = path + "." + name;
            switch (name) {
                case "timeout-ms" -> {
                    duplicate(fields, name, field, parser);
                    timeoutMs = readInt(parser, field);
                }
                case "retry" -> {
                    duplicate(fields, name, field, parser);
                    retry = parseRetry(parser, field);
                }
                case "circuit-breaker" -> {
                    duplicate(fields, name, field, parser);
                    circuitBreaker = parseCircuitBreaker(parser, field);
                }
                default -> throw invalid(path, parser);
            }
        }
        if (timeoutMs == null && retry == null && circuitBreaker == null) {
            throw new IllegalArgumentException("resilience must declare at least one of timeout, retry or "
                    + "circuit-breaker at " + path + location(parser.currentLocation()));
        }
        try {
            return new ResiliencePolicy(timeoutMs == null ? null : Duration.ofMillis(timeoutMs),
                    retry, circuitBreaker);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(exception.getMessage() + " at " + path + "."
                    + resilienceField(exception.getMessage()) + location(parser.currentLocation()));
        }
    }

    private static GrayPolicy parseGray(JsonParser parser, String path) throws IOException {
        if (token(parser, path) != JsonToken.START_OBJECT) {
            throw invalid(path, parser);
        }
        String baseline = null;
        String candidate = null;
        Integer basisPoints = null;
        String key = null;
        String headerName = null;
        boolean headerPresent = false;
        String fallback = null;
        Set<String> fields = new HashSet<>();
        while (true) {
            JsonToken next = token(parser, path);
            if (next == JsonToken.END_OBJECT) {
                break;
            }
            if (next != JsonToken.FIELD_NAME) {
                throw invalid(path, parser);
            }
            String name = parser.currentName();
            String field = path + "." + name;
            switch (name) {
                case "baseline-version" -> {
                    duplicate(fields, name, field, parser);
                    baseline = readString(parser, field);
                }
                case "candidate-version" -> {
                    duplicate(fields, name, field, parser);
                    candidate = readString(parser, field);
                }
                case "candidate-basis-points" -> {
                    duplicate(fields, name, field, parser);
                    basisPoints = readInt(parser, field);
                }
                case "key" -> {
                    duplicate(fields, name, field, parser);
                    key = readString(parser, field);
                }
                case "header-name" -> {
                    duplicate(fields, name, field, parser);
                    headerPresent = true;
                    headerName = readString(parser, field);
                }
                case "fallback" -> {
                    duplicate(fields, name, field, parser);
                    fallback = readString(parser, field);
                }
                default -> throw invalid(path, parser);
            }
        }
        if (baseline == null) { throw missing(path + ".baseline-version", parser); }
        if (candidate == null) { throw missing(path + ".candidate-version", parser); }
        if (basisPoints == null) { throw missing(path + ".candidate-basis-points", parser); }
        if (key == null) { throw missing(path + ".key", parser); }
        GrayKey parsedKey;
        try {
            parsedKey = GrayKey.valueOf(key);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("invalid key at " + path + ".key"
                    + location(parser.currentLocation()));
        }
        if (parsedKey == GrayKey.HEADER) {
            if (!headerPresent) { throw missing(path + ".header-name", parser); }
        } else if (headerPresent) {
            throw new IllegalArgumentException("gray.header-name is only allowed when key is HEADER at "
                    + path + ".header-name" + location(parser.currentLocation()));
        }
        GrayFallback parsedFallback = GrayFallback.BASELINE;
        if (fallback != null) {
            try {
                parsedFallback = GrayFallback.valueOf(fallback);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("invalid fallback at " + path + ".fallback"
                        + location(parser.currentLocation()));
            }
        }
        try {
            return new GrayPolicy(baseline, candidate, basisPoints, parsedKey, headerName, parsedFallback);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(exception.getMessage() + " at " + path + "."
                    + grayField(exception.getMessage()) + location(parser.currentLocation()));
        }
    }

    private static String grayField(String message) {
        String lower = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("candidate-basis-points")) {
            return "candidate-basis-points";
        }
        if (lower.contains("candidate-version")) {
            return "candidate-version";
        }
        if (lower.contains("baseline-version")) {
            return "baseline-version";
        }
        if (lower.contains("header-name")) {
            return "header-name";
        }
        if (lower.contains("fallback")) {
            return "fallback";
        }
        if (lower.contains("key")) {
            return "key";
        }
        return "baseline-version";
    }

    private static RetryPolicy parseRetry(JsonParser parser, String path) throws IOException {
        if (token(parser, path) != JsonToken.START_OBJECT) {
            throw invalid(path, parser);
        }
        Integer maxAttempts = null;
        Integer initialBackoffMs = null;
        Integer maxBackoffMs = null;
        Set<String> fields = new HashSet<>();
        while (true) {
            JsonToken next = token(parser, path);
            if (next == JsonToken.END_OBJECT) {
                break;
            }
            if (next != JsonToken.FIELD_NAME) {
                throw invalid(path, parser);
            }
            String name = parser.currentName();
            String field = path + "." + name;
            switch (name) {
                case "max-attempts" -> {
                    duplicate(fields, name, field, parser);
                    maxAttempts = readInt(parser, field);
                }
                case "initial-backoff-ms" -> {
                    duplicate(fields, name, field, parser);
                    initialBackoffMs = readInt(parser, field);
                }
                case "max-backoff-ms" -> {
                    duplicate(fields, name, field, parser);
                    maxBackoffMs = readInt(parser, field);
                }
                default -> throw invalid(path, parser);
            }
        }
        if (maxAttempts == null) { throw missing(path + ".max-attempts", parser); }
        if (initialBackoffMs == null) { throw missing(path + ".initial-backoff-ms", parser); }
        if (maxBackoffMs == null) { throw missing(path + ".max-backoff-ms", parser); }
        try {
            return new RetryPolicy(maxAttempts, Duration.ofMillis(initialBackoffMs),
                    Duration.ofMillis(maxBackoffMs));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(exception.getMessage() + " at " + path + "."
                    + retryField(exception.getMessage()) + location(parser.currentLocation()));
        }
    }

    private static CircuitBreakerPolicy parseCircuitBreaker(JsonParser parser, String path) throws IOException {
        if (token(parser, path) != JsonToken.START_OBJECT) {
            throw invalid(path, parser);
        }
        Integer slidingWindowSize = null;
        Integer minimumCalls = null;
        Integer failureRateThreshold = null;
        Integer waitDurationMs = null;
        Integer permittedCalls = null;
        Set<String> fields = new HashSet<>();
        while (true) {
            JsonToken next = token(parser, path);
            if (next == JsonToken.END_OBJECT) {
                break;
            }
            if (next != JsonToken.FIELD_NAME) {
                throw invalid(path, parser);
            }
            String name = parser.currentName();
            String field = path + "." + name;
            switch (name) {
                case "sliding-window-size" -> {
                    duplicate(fields, name, field, parser);
                    slidingWindowSize = readInt(parser, field);
                }
                case "minimum-calls" -> {
                    duplicate(fields, name, field, parser);
                    minimumCalls = readInt(parser, field);
                }
                case "failure-rate-threshold" -> {
                    duplicate(fields, name, field, parser);
                    failureRateThreshold = readInt(parser, field);
                }
                case "wait-duration-in-open-state-ms" -> {
                    duplicate(fields, name, field, parser);
                    waitDurationMs = readInt(parser, field);
                }
                case "permitted-calls-in-half-open" -> {
                    duplicate(fields, name, field, parser);
                    permittedCalls = readInt(parser, field);
                }
                default -> throw invalid(path, parser);
            }
        }
        if (slidingWindowSize == null) { throw missing(path + ".sliding-window-size", parser); }
        if (minimumCalls == null) { throw missing(path + ".minimum-calls", parser); }
        if (failureRateThreshold == null) { throw missing(path + ".failure-rate-threshold", parser); }
        if (waitDurationMs == null) { throw missing(path + ".wait-duration-in-open-state-ms", parser); }
        if (permittedCalls == null) { throw missing(path + ".permitted-calls-in-half-open", parser); }
        try {
            return new CircuitBreakerPolicy(slidingWindowSize, minimumCalls, failureRateThreshold,
                    Duration.ofMillis(waitDurationMs), permittedCalls);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(exception.getMessage() + " at " + path + "."
                    + circuitBreakerField(exception.getMessage()) + location(parser.currentLocation()));
        }
    }

    private static String resilienceField(String message) {
        String lower = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("timeout")) {
            return "timeout-ms";
        }
        if (lower.contains("max-attempts") || lower.contains("initial-backoff")
                || lower.contains("max-backoff")) {
            return "retry." + (lower.contains("max-attempts") ? "max-attempts"
                    : lower.contains("max-backoff") ? "max-backoff-ms" : "initial-backoff-ms");
        }
        if (lower.contains("sliding-window-size") || lower.contains("minimum-calls")
                || lower.contains("failure-rate-threshold") || lower.contains("wait-duration")
                || lower.contains("permitted-calls")) {
            return "circuit-breaker." + circuitBreakerField(message);
        }
        return "timeout-ms";
    }

    private static String retryField(String message) {
        String lower = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("max-backoff")) {
            return "max-backoff-ms";
        }
        if (lower.contains("initial-backoff")) {
            return "initial-backoff-ms";
        }
        return "max-attempts";
    }

    private static String circuitBreakerField(String message) {
        String lower = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("minimum-calls")) {
            return "minimum-calls";
        }
        if (lower.contains("failure-rate-threshold")) {
            return "failure-rate-threshold";
        }
        if (lower.contains("wait-duration")) {
            return "wait-duration-in-open-state-ms";
        }
        if (lower.contains("permitted-calls")) {
            return "permitted-calls-in-half-open";
        }
        return "sliding-window-size";
    }

    private static String routeField(String message) {
        if (message != null && message.startsWith("llm.")) {
            int space = message.indexOf(' ');
            return space > 0 ? message.substring(0, space) : message;
        }
        String lower = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("path-pattern") || lower.contains("wildcard") || lower.contains("absolute path") || lower.contains("uri path")) {
            return "path-pattern";
        }
        if (lower.contains("method")) {
            return "methods";
        }
        if (lower.contains("upstream-uri") || lower.contains("upstream")) {
            return "upstream-uri";
        }
        if (lower.contains("max-request-size-bytes")) {
            return "max-request-size-bytes";
        }
        if (lower.contains("strip-prefix")) {
            return "strip-prefix";
        }
        if (lower.contains("route-id")) {
            return "route-id";
        }
        if (lower.contains("rate-limit") || lower.contains("dimension")) {
            return "rate-limit.dimension";
        }
        if (lower.contains("gray")) {
            if (lower.contains("header-name")) {
                return "gray.header-name";
            }
            if (lower.contains("key")) {
                return "gray.key";
            }
            return "gray";
        }
        if (lower.contains("auth-policy")) {
            return "auth-policy";
        }
        return "upstream-uri";
    }

    private static List<ApiKey> parseKeys(JsonParser parser) throws IOException {
        JsonToken token = token(parser, "$.api-keys");
        if (token != JsonToken.START_ARRAY) {
            throw invalid("$.api-keys", parser);
        }
        List<ApiKey> keys = new ArrayList<>();
        int index = 0;
        while (true) {
            JsonToken item = token(parser, "$.api-keys[" + index + "]");
            if (item == JsonToken.END_ARRAY) {
                break;
            }
            if (item != JsonToken.START_OBJECT) {
                throw invalid("$.api-keys[" + index + "]", parser);
            }
            keys.add(parseKey(parser, index));
            index++;
        }
        return keys;
    }

    private static ApiKey parseKey(JsonParser parser, int index) throws IOException {
        String path = "$.api-keys[" + index + "]";
        String keyId = null;
        String owner = null;
        String hash = null;
        String status = null;
        String expiry = null;
        List<String> allowed = null;
        Set<String> fields = new HashSet<>();
        while (true) {
            JsonToken next = token(parser, path);
            if (next == JsonToken.END_OBJECT) {
                break;
            }
            if (next != JsonToken.FIELD_NAME) {
                throw invalid(path, parser);
            }
            String name = parser.currentName();
            String field = path + "." + name;
            switch (name) {
                case "key-id", "owner", "key-hash", "status" -> {
                    duplicate(fields, name, field, parser);
                    String value = readString(parser, field);
                    switch (name) {
                        case "key-id" -> keyId = value;
                        case "owner" -> owner = value;
                        case "key-hash" -> hash = value;
                        default -> status = value;
                    }
                }
                case "expires-at" -> {
                    duplicate(fields, name, field, parser);
                    expiry = readString(parser, field);
                }
                case "allowed-routes" -> {
                    duplicate(fields, name, field, parser);
                    allowed = readStringArray(parser, field, true);
                }
                default -> throw invalid(path, parser);
            }
        }
        if (keyId == null) { throw missing(path + ".key-id", parser); }
        if (owner == null) { throw missing(path + ".owner", parser); }
        if (hash == null) { throw missing(path + ".key-hash", parser); }
        if (status == null) { throw missing(path + ".status", parser); }
        if (allowed == null) { throw missing(path + ".allowed-routes", parser); }
        if (allowed.isEmpty()) {
            throw new IllegalArgumentException("allowed-routes must not be empty at " + path
                    + ".allowed-routes" + location(parser.currentLocation()));
        }
        ApiKey.Status parsedStatus;
        try {
            parsedStatus = ApiKey.Status.valueOf(status);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("invalid status at " + path + ".status"
                    + location(parser.currentLocation()));
        }
        Instant expiresAt = null;
        if (expiry != null) {
            try {
                expiresAt = Instant.parse(expiry);
            } catch (DateTimeParseException exception) {
                throw new IllegalArgumentException("expires-at must be an ISO-8601 instant at " + path
                        + ".expires-at" + location(parser.currentLocation()));
            }
        }
        try {
            return new ApiKey(keyId, owner, hash, parsedStatus, expiresAt, new LinkedHashSet<>(allowed));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(exception.getMessage() + " at " + path
                    + location(parser.currentLocation()));
        }
    }

    private static List<String> readStringArray(JsonParser parser, String path, boolean rejectDuplicates)
            throws IOException {
        if (token(parser, path) != JsonToken.START_ARRAY) {
            throw invalid(path, parser);
        }
        List<String> values = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int index = 0;
        while (true) {
            JsonToken token = token(parser, path + "[" + index + "]");
            if (token == JsonToken.END_ARRAY) {
                break;
            }
            if (token != JsonToken.VALUE_STRING) {
                throw invalid(path + "[" + index + "]", parser);
            }
            String value = parser.getText();
            if (rejectDuplicates && !seen.add(value)) {
                throw new IllegalArgumentException("duplicate allowed route at " + path + "[" + index + "]"
                        + location(parser.currentLocation()));
            }
            values.add(value);
            index++;
        }
        return values;
    }

    static String readString(JsonParser parser, String path) throws IOException {
        if (token(parser, path) != JsonToken.VALUE_STRING) {
            throw invalid(path, parser);
        }
        return parser.getText();
    }

    static Integer readInt(JsonParser parser, String path) throws IOException {
        if (token(parser, path) != JsonToken.VALUE_NUMBER_INT) {
            throw invalid(path, parser);
        }
        String text = parser.getText();
        if (!text.matches("-?[0-9]{1,10}")) {
            throw invalid(path, parser);
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException exception) {
            throw invalid(path, parser);
        }
    }

    static JsonToken token(JsonParser parser, String path) throws IOException {
        try {
            return parser.nextToken();
        } catch (com.fasterxml.jackson.core.JsonParseException exception) {
            String name = parser.currentName();
            String suffix = name != null && name.matches("[A-Za-z0-9_-]{1,32}") && !path.endsWith("." + name)
                    ? "." + name : "";
            throw invalid(path + suffix, exception.getLocation());
        } catch (IOException exception) {
            throw new IllegalArgumentException("configuration could not be read at " + path);
        }
    }

    static IllegalArgumentException invalid(String path, JsonParser parser) {
        return invalid(path, parser.currentLocation());
    }

    private static IllegalArgumentException invalid(String path, JsonLocation location) {
        return new IllegalArgumentException("invalid configuration field " + path + location(location));
    }

    private static IllegalArgumentException missing(String path, JsonParser parser) {
        return new IllegalArgumentException("missing configuration field " + path + location(parser.currentLocation()));
    }

    private static String location(JsonLocation location) {
        return " at line " + location.getLineNr() + ", column " + location.getColumnNr();
    }
}
