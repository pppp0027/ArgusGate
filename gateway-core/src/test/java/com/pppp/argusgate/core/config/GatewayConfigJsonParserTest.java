package com.pppp.argusgate.core.config;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.stream.Stream;

import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.catchThrowable;

class GatewayConfigJsonParserTest {

    private static final String HASH = "a".repeat(64);
    private static final String JSON = """
            {
              "schemaVersion": 1,
              "routes": [{
                "route-id": "demo", "path-pattern": "/api/**", "methods": ["get", "POST"],
                "upstream-uri": "http://localhost:8082/base", "strip-prefix": 1, "auth-policy": "API_KEY"
              }],
              "api-keys": [{
                "key-id": "local", "owner": "test-owner", "key-hash": "%s", "status": "ACTIVE",
                "expires-at": "2030-01-02T03:04:05Z", "allowed-routes": ["demo"]
              }]
            }
            """.formatted(HASH);
    private static final String RATE_LIMIT = """
            {"capacity": 20, "refill-tokens": 10, "refill-period-ms": 1000, "dimension": "OWNER"}""";

    private final GatewayConfigJsonParser parser = new GatewayConfigJsonParser();

    @Test
    void convertsCompleteJsonToDomainCandidateWithoutChangingFieldSemantics() {
        GatewayConfigCandidate candidate = parser.parse(JSON);
        assertThat(candidate.routes()).singleElement().satisfies(route -> {
            assertThat(route.routeId()).isEqualTo("demo");
            assertThat(route.pathPattern()).isEqualTo("/api/**");
            assertThat(route.methods()).containsExactlyInAnyOrder("GET", "POST");
            assertThat(route.upstreamUri().toString()).isEqualTo("http://localhost:8082/base");
            assertThat(route.stripPrefix()).isEqualTo(1);
            assertThat(route.authPolicy()).isEqualTo(AuthPolicy.API_KEY);
        });
        assertThat(candidate.apiKeys()).singleElement().satisfies(key -> {
            assertThat(key.keyId()).isEqualTo("local");
            assertThat(key.owner()).isEqualTo("test-owner");
            assertThat(key.keyHash()).isEqualTo(HASH);
            assertThat(key.status().name()).isEqualTo("ACTIVE");
            assertThat(key.expiresAt()).isEqualTo(Instant.parse("2030-01-02T03:04:05Z"));
            assertThat(key.allowedRoutes()).containsExactly("demo");
        });
    }

    @Test
    void parsesOptionalRateLimitPolicyAndKeepsLegacySchemaOneDocumentsValid() {
        GatewayConfigCandidate limited = parser.parse(withRateLimit(JSON, RATE_LIMIT));
        assertThat(limited.routes().get(0).rateLimitPolicy()).satisfies(policy -> {
            assertThat(policy.capacity()).isEqualTo(20);
            assertThat(policy.refillTokens()).isEqualTo(10);
            assertThat(policy.refillPeriod()).isEqualTo(Duration.ofSeconds(1));
            assertThat(policy.refillPeriodMillis()).isEqualTo(1000);
            assertThat(policy.dimension()).isEqualTo(RateLimitDimension.OWNER);
        });
        assertThat(parser.parse(JSON).routes().get(0).rateLimitPolicy()).isNull();
    }

    @Test
    void publicRouteMayUseRouteOrClientIpDimensions() {
        String routeDimension = RATE_LIMIT.replace("OWNER", "ROUTE");
        assertThat(parser.parse(withRateLimit(
                JSON.replace("\"auth-policy\": \"API_KEY\"", "\"auth-policy\": \"NONE\""), routeDimension))
                .routes().get(0).rateLimitPolicy().dimension()).isEqualTo(RateLimitDimension.ROUTE);
        String clientIp = RATE_LIMIT.replace("OWNER", "CLIENT_IP");
        assertThat(parser.parse(withRateLimit(
                JSON.replace("\"auth-policy\": \"API_KEY\"", "\"auth-policy\": \"NONE\""), clientIp))
                .routes().get(0).rateLimitPolicy().dimension()).isEqualTo(RateLimitDimension.CLIENT_IP);
    }

    @Test
    void defaultsOnlyOptionalFieldsAndSupportsDiscoveryTargets() {
        GatewayConfigCandidate candidate = parser.parse(JSON
                .replace("\"strip-prefix\": 1, ", "")
                .replace("\"expires-at\": \"2030-01-02T03:04:05Z\", ", "")
                .replace("http://localhost:8082/base", "lb://demo-provider/base"));
        assertThat(candidate.routes().get(0).stripPrefix()).isZero();
        assertThat(candidate.routes().get(0).upstreamUri().toString()).isEqualTo("lb://demo-provider/base");
        assertThat(candidate.apiKeys().get(0).expiresAt()).isNull();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidDocuments")
    void rejectsMissingUnknownDuplicateAndIncorrectlyTypedFields(String description, String content, String field) {
        Throwable error = catchThrowable(() -> parser.parse(content));
        assertThat(error).as(description).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(field).hasMessageMatching("(?s).*line \\d+, column \\d+.*")
                .hasNoCause();
        assertThat(error.getMessage()).doesNotContain(HASH, "private-unknown-field", "private-value");
    }

    static Stream<Arguments> invalidDocuments() {
        return Stream.of(
                invalid("missing schema", JSON.replace("\"schemaVersion\": 1,", ""), "$.schemaVersion"),
                invalid("unknown schema", JSON.replace("\"schemaVersion\": 1", "\"schemaVersion\": 2"), "$.schemaVersion"),
                invalid("decimal schema", JSON.replace("\"schemaVersion\": 1", "\"schemaVersion\": 1.0"), "$.schemaVersion"),
                invalid("string schema", JSON.replace("\"schemaVersion\": 1", "\"schemaVersion\": \"1\""), "$.schemaVersion"),
                invalid("null schema", JSON.replace("\"schemaVersion\": 1", "\"schemaVersion\": null"), "$.schemaVersion"),
                invalid("huge schema", JSON.replace("\"schemaVersion\": 1", "\"schemaVersion\": 999999999999999999999999999999999"), "$.schemaVersion"),
                invalid("missing routes", "{\"schemaVersion\":1,\"api-keys\":[]}", "$.routes"),
                invalid("missing keys", "{\"schemaVersion\":1,\"routes\":[]}", "$.api-keys"),
                invalid("null routes", "{\"schemaVersion\":1,\"routes\":null,\"api-keys\":[]}", "$.routes"),
                invalid("null keys", "{\"schemaVersion\":1,\"routes\":[],\"api-keys\":null}", "$.api-keys"),
                invalid("root array", "[]", "$"),
                invalid("root null", "null", "$"),
                invalid("unknown root", JSON.replace("\"schemaVersion\": 1", "\"private-unknown-field\":\"private-value\",\"schemaVersion\": 1"), "$"),
                invalid("unknown route", JSON.replace("\"route-id\": \"demo\"", "\"private-unknown-field\":\"private-value\",\"route-id\": \"demo\""), "$.routes[0]"),
                invalid("unknown key", JSON.replace("\"key-id\": \"local\"", "\"private-unknown-field\":\"private-value\",\"key-id\": \"local\""), "$.api-keys[0]"),
                invalid("duplicate root", JSON.replace("\"schemaVersion\": 1", "\"schemaVersion\": 1, \"schemaVersion\": 1"), "$.schemaVersion"),
                invalid("duplicate route", JSON.replace("\"route-id\": \"demo\"", "\"route-id\": \"demo\", \"route-id\": \"demo\""), "$.routes[0].route-id"),
                invalid("duplicate key hash", JSON.replace("\"key-hash\": \"" + HASH + "\"", "\"key-hash\": \"" + HASH + "\", \"key-hash\": \"" + HASH + "\""), "$.api-keys[0].key-hash"),
                invalid("trailing object", JSON + " {}", "$"),
                invalid("trailing token", JSON + " private-value", "$"),
                invalid("missing auth policy", JSON.replace(", \"auth-policy\": \"API_KEY\"", ""), "$.routes[0].auth-policy"),
                invalid("numeric route ID", JSON.replace("\"route-id\": \"demo\"", "\"route-id\": 1"), "$.routes[0].route-id"),
                invalid("null route item", "{\"schemaVersion\":1,\"routes\":[null],\"api-keys\":[]}", "$.routes[0]"),
                invalid("methods scalar", JSON.replace("[\"get\", \"POST\"]", "\"GET\""), "$.routes[0].methods"),
                invalid("boolean method", JSON.replace("[\"get\", \"POST\"]", "[true]"), "$.routes[0].methods[0]"),
                invalid("decimal strip", JSON.replace("\"strip-prefix\": 1", "\"strip-prefix\": 1.0"), "$.routes[0].strip-prefix"),
                invalid("string strip", JSON.replace("\"strip-prefix\": 1", "\"strip-prefix\": \"1\""), "$.routes[0].strip-prefix"),
                invalid("overflow strip", JSON.replace("\"strip-prefix\": 1", "\"strip-prefix\": 2147483648"), "$.routes[0].strip-prefix"),
                invalid("null strip", JSON.replace("\"strip-prefix\": 1", "\"strip-prefix\": null"), "$.routes[0].strip-prefix"),
                invalid("invalid policy", JSON.replace("\"auth-policy\": \"API_KEY\"", "\"auth-policy\": \"api_key\""), "$.routes[0].auth-policy"),
                invalid("numeric hash", JSON.replace("\"key-hash\": \"" + HASH + "\"", "\"key-hash\": 123"), "$.api-keys[0].key-hash"),
                invalid("invalid status", JSON.replace("\"status\": \"ACTIVE\"", "\"status\": \"active\""), "$.api-keys[0].status"),
                invalid("numeric expiry", JSON.replace("\"2030-01-02T03:04:05Z\"", "123"), "$.api-keys[0].expires-at"),
                invalid("empty expiry", JSON.replace("2030-01-02T03:04:05Z", ""), "$.api-keys[0].expires-at"),
                invalid("duplicate allowed route", JSON.replace("\"allowed-routes\": [\"demo\"]", "\"allowed-routes\": [\"demo\", \"demo\"]"), "$.api-keys[0].allowed-routes[1]"),
                invalid("null allowed route", JSON.replace("\"allowed-routes\": [\"demo\"]", "\"allowed-routes\": [null]"), "$.api-keys[0].allowed-routes[0]"),
                invalid("syntax near hash", JSON.replace("\"key-hash\":", "\"key-hash\" "), "$.api-keys[0].key-hash"),
                invalid("scalar rate limit", withRateLimit(JSON, "1"), "$.routes[0].rate-limit"),
                invalid("null rate limit", withRateLimit(JSON, "null"), "$.routes[0].rate-limit"),
                invalid("array rate limit", withRateLimit(JSON, "[]"), "$.routes[0].rate-limit"),
                invalid("unknown rate limit field", withRateLimit(JSON, RATE_LIMIT.replace("}",
                        ", \"private-unknown-field\": \"private-value\"}")), "$.routes[0].rate-limit"),
                invalid("duplicate rate limit field", withRateLimit(JSON, RATE_LIMIT.replace(
                        "\"capacity\": 20", "\"capacity\": 20, \"capacity\": 20")), "$.routes[0].rate-limit.capacity"),
                invalid("duplicate rate limit object", withRateLimit(withRateLimit(JSON, RATE_LIMIT), RATE_LIMIT),
                        "$.routes[0].rate-limit"),
                invalid("missing capacity", withRateLimit(JSON, RATE_LIMIT.replace("\"capacity\": 20, ", "")),
                        "$.routes[0].rate-limit.capacity"),
                invalid("missing refill tokens", withRateLimit(JSON,
                        RATE_LIMIT.replace("\"refill-tokens\": 10, ", "")), "$.routes[0].rate-limit.refill-tokens"),
                invalid("missing refill period", withRateLimit(JSON,
                        RATE_LIMIT.replace("\"refill-period-ms\": 1000, ", "")), "$.routes[0].rate-limit.refill-period-ms"),
                invalid("missing dimension", withRateLimit(JSON,
                        RATE_LIMIT.replace(", \"dimension\": \"OWNER\"", "")), "$.routes[0].rate-limit.dimension"),
                invalid("string capacity", withRateLimit(JSON, RATE_LIMIT.replace("\"capacity\": 20",
                        "\"capacity\": \"20\"")), "$.routes[0].rate-limit.capacity"),
                invalid("decimal capacity", withRateLimit(JSON, RATE_LIMIT.replace("\"capacity\": 20",
                        "\"capacity\": 20.0")), "$.routes[0].rate-limit.capacity"),
                invalid("overflow capacity", withRateLimit(JSON, RATE_LIMIT.replace("\"capacity\": 20",
                        "\"capacity\": 2147483648")), "$.routes[0].rate-limit.capacity"),
                invalid("zero capacity", withRateLimit(JSON, RATE_LIMIT.replace("\"capacity\": 20",
                        "\"capacity\": 0")), "$.routes[0].rate-limit.capacity"),
                invalid("excess capacity", withRateLimit(JSON, RATE_LIMIT.replace("\"capacity\": 20",
                        "\"capacity\": 1000001")), "$.routes[0].rate-limit.capacity"),
                invalid("zero refill tokens", withRateLimit(JSON, RATE_LIMIT.replace("\"refill-tokens\": 10",
                        "\"refill-tokens\": 0")), "$.routes[0].rate-limit.refill-tokens"),
                invalid("string refill period", withRateLimit(JSON, RATE_LIMIT.replace("\"refill-period-ms\": 1000",
                        "\"refill-period-ms\": \"1000\"")), "$.routes[0].rate-limit.refill-period-ms"),
                invalid("short refill period", withRateLimit(JSON, RATE_LIMIT.replace("\"refill-period-ms\": 1000",
                        "\"refill-period-ms\": 99")), "$.routes[0].rate-limit.refill-period-ms"),
                invalid("long refill period", withRateLimit(JSON, RATE_LIMIT.replace("\"refill-period-ms\": 1000",
                        "\"refill-period-ms\": 86400001")), "$.routes[0].rate-limit.refill-period-ms"),
                invalid("unknown dimension", withRateLimit(JSON, RATE_LIMIT.replace("\"OWNER\"", "\"owner\"")),
                        "$.routes[0].rate-limit.dimension"),
                invalid("numeric dimension", withRateLimit(JSON, RATE_LIMIT.replace("\"OWNER\"", "1")),
                        "$.routes[0].rate-limit.dimension"),
                invalid("null dimension", withRateLimit(JSON, RATE_LIMIT.replace("\"OWNER\"", "null")),
                        "$.routes[0].rate-limit.dimension"),
                invalid("owner dimension on public route", withRateLimit(JSON.replace(
                                "\"auth-policy\": \"API_KEY\"", "\"auth-policy\": \"NONE\""), RATE_LIMIT),
                        "$.routes[0].rate-limit.dimension"),
                invalid("api key dimension on public route", withRateLimit(JSON.replace(
                                "\"auth-policy\": \"API_KEY\"", "\"auth-policy\": \"NONE\""),
                        RATE_LIMIT.replace("\"OWNER\"", "\"API_KEY\"")), "$.routes[0].rate-limit.dimension")
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidDomainFields")
    void appliesSingleItemDomainRulesWithSafeFieldLocations(String description, String content, String field) {
        assertThatIllegalArgumentException().isThrownBy(() -> parser.parse(content)).withMessageContaining(field);
    }

    static Stream<Arguments> invalidDomainFields() {
        return Stream.of(
                invalid("blank route", JSON.replace("\"route-id\": \"demo\"", "\"route-id\": \" \""), "route-id"),
                invalid("invalid pattern", JSON.replace("/api/**", "/a*b"), "path-pattern"),
                invalid("empty methods", JSON.replace("[\"get\", \"POST\"]", "[]"), "methods"),
                invalid("bad method", JSON.replace("[\"get\", \"POST\"]", "[\"GET POST\"]"), "methods"),
                invalid("invalid URI", JSON.replace("http://localhost:8082/base", "http://bad host"), "upstream-uri"),
                invalid("unsafe URI", JSON.replace("http://localhost:8082/base", "http://user:private-value@localhost"), "upstream-uri"),
                invalid("negative strip", JSON.replace("\"strip-prefix\": 1", "\"strip-prefix\": -1"), "strip-prefix"),
                invalid("excess strip", JSON.replace("\"strip-prefix\": 1", "\"strip-prefix\": 2"), "strip-prefix"),
                invalid("invalid identity", JSON.replace("\"key-id\": \"local\"", "\"key-id\": \"bad id\""), "key-id"),
                invalid("invalid owner", JSON.replace("test-owner", "bad owner"), "owner"),
                invalid("invalid hash", JSON.replace(HASH, HASH + "private-value"), "key-hash"),
                invalid("empty allowed routes", JSON.replace("\"allowed-routes\": [\"demo\"]", "\"allowed-routes\": []"), "allowed-routes")
        );
    }

    @Test
    void leavesWholeConfigurationConflictAndReferenceValidationToCompiler() {
        assertThat(parser.parse("{\"schemaVersion\":1,\"routes\":[],\"api-keys\":[]}").routes()).isEmpty();
        assertThat(parser.parse(JSON.replace("\"allowed-routes\": [\"demo\"]", "\"allowed-routes\": [\"missing\"]"))
                .apiKeys().get(0).allowedRoutes()).containsExactly("missing");
        String route = "{\"route-id\":\"same\",\"path-pattern\":\"/\",\"methods\":[\"GET\"],"
                + "\"upstream-uri\":\"http://localhost\",\"auth-policy\":\"NONE\"}";
        assertThat(parser.parse("{\"schemaVersion\":1,\"routes\":[" + route + "," + route + "],\"api-keys\":[]}")
                .routes()).hasSize(2);
    }

    @Test
    void enforcesUtf8ByteLimitIncludingBoundaryAndRejectsInvalidLimits() {
        String unicode = JSON.replace("\"route-id\": \"demo\"", "\"route-id\": \"路由\"");
        int bytes = unicode.getBytes(StandardCharsets.UTF_8).length;
        assertThat(new GatewayConfigJsonParser(bytes).parse(unicode).routes()).hasSize(1);
        assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigJsonParser(bytes - 1).parse(unicode))
                .withMessageContaining("size limit");
        assertThatIllegalArgumentException().isThrownBy(() -> parser.parse(" ".repeat(GatewayConfigJsonParser.MAX_CONTENT_BYTES + 1)))
                .withMessageContaining("size limit");
        assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigJsonParser(0));
        assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigJsonParser(-1));
    }

    @Test
    void sanitizesSyntaxErrorsWithoutAttachingJacksonCauseOrInput() {
        for (String content : new String[] {null, "", "  ", "{\"schemaVersion\":", "{\"" + HASH + "\":\"private-value\"}",
                JSON.replace("\"key-hash\": \"" + HASH + "\"", "\"key-hash\": " + HASH)}) {
            Throwable error = catchThrowable(() -> parser.parse(content));
            assertThat(error).isInstanceOf(IllegalArgumentException.class).hasNoCause();
            assertThat(error.getMessage()).doesNotContain(HASH, "private-value", "Source:", "com.fasterxml.jackson");
            assertThat(error.getSuppressed()).isEmpty();
        }
    }

    private static String withRateLimit(String json, String body) {
        String marker = "\"auth-policy\": \"";
        int start = json.indexOf(marker);
        int valueEnd = json.indexOf('"', start + marker.length());
        return json.substring(0, valueEnd + 1) + ", \"rate-limit\": " + body
                + json.substring(valueEnd + 1);
    }

    private static Arguments invalid(String description, String content, String field) {
        return Arguments.of(description, content, field);
    }
}
