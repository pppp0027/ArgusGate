package com.pppp.argusgate.model.config;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.GrayFallback;
import com.pppp.argusgate.model.route.GrayKey;
import com.pppp.argusgate.model.route.GrayPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.catchThrowable;

class GatewayConfigJsonCodecTest {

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
    private static final String GRAY = """
            {"baseline-version": "v1", "candidate-version": "v2",
             "candidate-basis-points": 500, "key": "OWNER"}""";

    private final GatewayConfigJsonCodec codec = new GatewayConfigJsonCodec();

    @Test
    void optionalHttpBodyLimitRoundTripsAndRejectsInvalidSizes() {
        var json = JSON.replace("\"strip-prefix\": 1", "\"strip-prefix\": 1, \"max-request-size-bytes\": 23068672");
        assertThat(codec.write(codec.parse(json))).contains("\"max-request-size-bytes\":23068672");
        assertThat(codec.write(codec.parse(JSON))).doesNotContain("max-request-size-bytes");
        for (String invalid : List.of("0", "-1", "2147483648", "1.5")) {
            assertThatIllegalArgumentException().isThrownBy(() -> codec.parse(json.replace("23068672", invalid)));
        }
    }

    @Test
    void convertsCompleteJsonToDomainCandidateWithoutChangingFieldSemantics() {
        GatewayConfigCandidate candidate = codec.parse(JSON);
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
        GatewayConfigCandidate limited = codec.parse(withRateLimit(JSON, RATE_LIMIT));
        assertThat(limited.routes().get(0).rateLimitPolicy()).satisfies(policy -> {
            assertThat(policy.capacity()).isEqualTo(20);
            assertThat(policy.refillTokens()).isEqualTo(10);
            assertThat(policy.refillPeriod()).isEqualTo(Duration.ofSeconds(1));
            assertThat(policy.refillPeriodMillis()).isEqualTo(1000);
            assertThat(policy.dimension()).isEqualTo(RateLimitDimension.OWNER);
        });
        assertThat(codec.parse(JSON).routes().get(0).rateLimitPolicy()).isNull();
    }

    @Test
    void parsesOptionalGrayPolicyWithBaselineFallbackByDefault() {
        String json = withGray(JSON.replace("http://localhost:8082/base", "lb://demo-provider/base"), GRAY);
        GatewayConfigCandidate candidate = codec.parse(json);

        assertThat(candidate.routes().get(0).grayPolicy()).satisfies(policy -> {
            assertThat(policy.baselineVersion()).isEqualTo("v1");
            assertThat(policy.candidateVersion()).isEqualTo("v2");
            assertThat(policy.candidateBasisPoints()).isEqualTo(500);
            assertThat(policy.key()).isEqualTo(GrayKey.OWNER);
            assertThat(policy.headerName()).isNull();
            assertThat(policy.fallback()).isEqualTo(GrayFallback.BASELINE);
        });
        assertThat(codec.parse(JSON).routes().get(0).grayPolicy()).isNull();
    }

    @Test
    void writesAndRoundTripsExplicitGrayFallbackAndHeaderName() {
        Route grayRoute = new Route("gray", "/api/**", Set.of("GET"),
                new UpstreamTarget.Service("demo-provider", ""), 0, AuthPolicy.NONE, null, null,
                new GrayPolicy("v1", "v2", 1000, GrayKey.HEADER, "X-User-Id", GrayFallback.FAIL));
        GatewayConfigCandidate candidate = new GatewayConfigCandidate(List.of(grayRoute), List.of());

        String canonical = codec.write(candidate);

        assertThat(canonical).contains("\"gray\":{")
                .contains("\"baseline-version\":\"v1\"")
                .contains("\"candidate-version\":\"v2\"")
                .contains("\"candidate-basis-points\":1000")
                .contains("\"key\":\"HEADER\"")
                .contains("\"header-name\":\"X-User-Id\"")
                .contains("\"fallback\":\"FAIL\"");
        GatewayConfigCandidate parsed = codec.parse(canonical);
        assertThat(parsed.routes().get(0).grayPolicy()).isEqualTo(grayRoute.grayPolicy());
    }

    @Test
    void publicRouteMayUseRouteOrClientIpDimensions() {
        String routeDimension = RATE_LIMIT.replace("OWNER", "ROUTE");
        assertThat(codec.parse(withRateLimit(
                JSON.replace("\"auth-policy\": \"API_KEY\"", "\"auth-policy\": \"NONE\""), routeDimension))
                .routes().get(0).rateLimitPolicy().dimension()).isEqualTo(RateLimitDimension.ROUTE);
        String clientIp = RATE_LIMIT.replace("OWNER", "CLIENT_IP");
        assertThat(codec.parse(withRateLimit(
                JSON.replace("\"auth-policy\": \"API_KEY\"", "\"auth-policy\": \"NONE\""), clientIp))
                .routes().get(0).rateLimitPolicy().dimension()).isEqualTo(RateLimitDimension.CLIENT_IP);
    }

    @Test
    void defaultsOnlyOptionalFieldsAndSupportsDiscoveryTargets() {
        GatewayConfigCandidate candidate = codec.parse(JSON
                .replace("\"strip-prefix\": 1, ", "")
                .replace("\"expires-at\": \"2030-01-02T03:04:05Z\", ", "")
                .replace("http://localhost:8082/base", "lb://demo-provider/base"));
        assertThat(candidate.routes().get(0).stripPrefix()).isZero();
        assertThat(candidate.routes().get(0).upstreamUri().toString()).isEqualTo("lb://demo-provider/base");
        assertThat(candidate.apiKeys().get(0).expiresAt()).isNull();
    }

    @Test
    void writesDeterministicCanonicalJsonWithFixedOrderAndSortedCollections() {
        GatewayConfigCandidate candidate = new GatewayConfigCandidate(List.of(
                route("z-route", "/z/**", Set.of("POST", "GET"), null),
                route("a-route", "/a/**", Set.of("DELETE", "get"), null)),
                List.of(
                        key("z-key", "owner-z", HASH, Set.of("z-route", "a-route"), null),
                        key("a-key", "owner-a", "b".repeat(64), Set.of("a-route"), null)));
        String canonical = codec.write(candidate);
        assertThat(canonical).startsWith("{\"schemaVersion\":1,\"routes\":[")
                .contains("\"route-id\":\"a-route\"")
                .contains("\"methods\":[\"DELETE\",\"GET\"]")
                .contains("\"route-id\":\"z-route\"")
                .contains("\"key-id\":\"a-key\"")
                .contains("\"key-id\":\"z-key\"");
        assertThat(canonical.indexOf("\"a-route\"")).isLessThan(canonical.indexOf("\"z-route\""));
        assertThat(canonical.indexOf("\"a-key\"")).isLessThan(canonical.indexOf("\"z-key\""));
        assertThat(canonical).doesNotContain("strip-prefix").doesNotContain("expires-at");
        assertThat(codec.write(codec.parse(canonical))).isEqualTo(canonical);
    }

    @Test
    void sameSemanticsWithDifferentWhitespaceAndOrderProduceSameCanonicalContentAndSha256() {
        String first = """
                {"schemaVersion":1,"routes":[
                  {"route-id":"b","path-pattern":"/b/**","methods":["GET"],"upstream-uri":"http://localhost","auth-policy":"NONE"},
                  {"route-id":"a","path-pattern":"/a/**","methods":["POST","GET"],"upstream-uri":"http://localhost","auth-policy":"NONE"}
                ],"api-keys":[]}
                """;
        String second = """
                {
                  "api-keys": [],
                  "routes": [
                    {"auth-policy":"NONE","upstream-uri":"http://localhost","methods":["GET","POST"],"path-pattern":"/a/**","route-id":"a"},
                    {"route-id":"b","path-pattern":"/b/**","methods":["GET"],"upstream-uri":"http://localhost","auth-policy":"NONE"}
                  ],
                  "schemaVersion": 1
                }
                """;
        String canonicalFirst = codec.write(codec.parse(first));
        String canonicalSecond = codec.write(codec.parse(second));
        assertThat(canonicalFirst).isEqualTo(canonicalSecond);
        assertThat(GatewayConfigDocument.sha256(canonicalFirst))
                .isEqualTo(GatewayConfigDocument.sha256(canonicalSecond));
        assertThat(GatewayConfigDocument.md5(canonicalFirst))
                .isEqualTo(GatewayConfigDocument.md5(canonicalSecond));
    }

    @Test
    void canonicalRoundTripKeepsDubboParameterOrderAndExplicitEmptyList() {
        UpstreamTarget.Dubbo ordered = new UpstreamTarget.Dubbo("demo-dubbo", "com.example.DemoService",
                "call", List.of("java.lang.String", "int"), "", "", false);
        UpstreamTarget.Dubbo empty = new UpstreamTarget.Dubbo("demo-dubbo", "com.example.DemoService",
                "ping", List.of(), "", "", false);
        GatewayConfigCandidate candidate = new GatewayConfigCandidate(List.of(
                new Route("ordered", "/ordered/**", Set.of("GET"), ordered, 0, AuthPolicy.NONE),
                new Route("empty", "/empty/**", Set.of("GET"), empty, 0, AuthPolicy.NONE)), List.of());
        String canonical = codec.write(candidate);
        assertThat(canonical).contains("\"parameter-types\":[\"java.lang.String\",\"int\"]")
                .contains("\"parameter-types\":[]")
                .doesNotContain("\"group\"")
                .doesNotContain("\"version\"")
                .doesNotContain("\"idempotent\"");
        GatewayConfigCandidate reparsed = codec.parse(canonical);
        assertThat(((UpstreamTarget.Dubbo) reparsed.routes().stream()
                .filter(route -> route.routeId().equals("ordered")).findFirst().orElseThrow().target())
                .parameterTypes()).containsExactly("java.lang.String", "int");
        assertThat(((UpstreamTarget.Dubbo) reparsed.routes().stream()
                .filter(route -> route.routeId().equals("empty")).findFirst().orElseThrow().target())
                .parameterTypes()).isEmpty();
    }

    @Test
    void rejectsDurationsThatCannotBeWrittenAsWholeMilliseconds() {
        Route route = new Route("demo", "/api/**", Set.of("GET"), UpstreamTarget.parse(
                java.net.URI.create("http://localhost")), 0, AuthPolicy.NONE,
                new RateLimitPolicy(10, 1, Duration.ofNanos(100_500_000), RateLimitDimension.ROUTE));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> codec.write(new GatewayConfigCandidate(List.of(route), List.of())))
                .withMessageContaining("whole number of milliseconds");
    }

    @Test
    void rejectsCanonicalContentOverTheConfiguredLimit() {
        String canonical = codec.write(codec.parse(JSON));
        GatewayConfigJsonCodec strict = new GatewayConfigJsonCodec(canonical.getBytes(StandardCharsets.UTF_8).length - 1);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> strict.write(codec.parse(JSON)))
                .withMessageContaining("size limit");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidDocuments")
    void rejectsMissingUnknownDuplicateAndIncorrectlyTypedFields(String description, String content, String field) {
        Throwable error = catchThrowable(() -> codec.parse(content));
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
                        RATE_LIMIT.replace("\"OWNER\"", "\"API_KEY\"")), "$.routes[0].rate-limit.dimension"),
                invalid("scalar gray", withGray(JSON, "1"), "$.routes[0].gray"),
                invalid("null gray", withGray(JSON, "null"), "$.routes[0].gray"),
                invalid("array gray", withGray(JSON, "[]"), "$.routes[0].gray"),
                invalid("unknown gray field", withGray(JSON, GRAY.replace("\"key\": \"OWNER\"",
                        "\"key\": \"OWNER\", \"private-unknown\": 1")), "$.routes[0].gray"),
                invalid("duplicate gray field", withGray(JSON, GRAY.replace("\"baseline-version\": \"v1\",",
                        "\"baseline-version\": \"v1\", \"baseline-version\": \"v1\",")),
                        "$.routes[0].gray.baseline-version"),
                invalid("missing baseline version", withGray(JSON,
                        GRAY.replace("\"baseline-version\": \"v1\", ", "")),
                        "$.routes[0].gray.baseline-version"),
                invalid("missing candidate version", withGray(JSON,
                        GRAY.replace("\"candidate-version\": \"v2\",", "")),
                        "$.routes[0].gray.candidate-version"),
                invalid("missing basis points", withGray(JSON,
                        GRAY.replace("\"candidate-basis-points\": 500, ", "")),
                        "$.routes[0].gray.candidate-basis-points"),
                invalid("missing gray key", withGray(JSON, GRAY.replace(", \"key\": \"OWNER\"", "")),
                        "$.routes[0].gray.key"),
                invalid("same gray versions", withGray(JSON,
                        GRAY.replace("\"candidate-version\": \"v2\"", "\"candidate-version\": \"v1\"")),
                        "$.routes[0].gray.candidate-version"),
                invalid("basis points above range", withGray(JSON,
                        GRAY.replace("\"candidate-basis-points\": 500", "\"candidate-basis-points\": 10001")),
                        "$.routes[0].gray.candidate-basis-points"),
                invalid("header key without header name", withGray(JSON,
                        GRAY.replace("\"OWNER\"", "\"HEADER\"")), "$.routes[0].gray.header-name"),
                invalid("non-header key with header name", withGray(JSON,
                        GRAY.replace("\"key\": \"OWNER\"", "\"key\": \"OWNER\", \"header-name\": \"X-User-Id\"")),
                        "$.routes[0].gray.header-name"),
                invalid("lowercase gray key", withGray(JSON, GRAY.replace("\"OWNER\"", "\"owner\"")),
                        "$.routes[0].gray.key"),
                invalid("invalid gray fallback", withGray(JSON,
                        GRAY.replace("\"key\": \"OWNER\"", "\"key\": \"OWNER\", \"fallback\": \"BASELINE_V2\"")),
                        "$.routes[0].gray.fallback"),
                invalid("numeric baseline version", withGray(JSON,
                        GRAY.replace("\"baseline-version\": \"v1\"", "\"baseline-version\": 1")),
                        "$.routes[0].gray.baseline-version")
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidDomainFields")
    void appliesSingleItemDomainRulesWithSafeFieldLocations(String description, String content, String field) {
        assertThatIllegalArgumentException().isThrownBy(() -> codec.parse(content)).withMessageContaining(field);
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
    void leavesWholeConfigurationConflictAndReferenceValidationToValidator() {
        assertThat(codec.parse("{\"schemaVersion\":1,\"routes\":[],\"api-keys\":[]}").routes()).isEmpty();
        assertThat(codec.parse(JSON.replace("\"allowed-routes\": [\"demo\"]", "\"allowed-routes\": [\"missing\"]"))
                .apiKeys().get(0).allowedRoutes()).containsExactly("missing");
        String route = "{\"route-id\":\"same\",\"path-pattern\":\"/\",\"methods\":[\"GET\"],"
                + "\"upstream-uri\":\"http://localhost\",\"auth-policy\":\"NONE\"}";
        assertThat(codec.parse("{\"schemaVersion\":1,\"routes\":[" + route + "," + route + "],\"api-keys\":[]}")
                .routes()).hasSize(2);
    }

    @Test
    void enforcesUtf8ByteLimitIncludingBoundaryAndRejectsInvalidLimits() {
        String unicode = JSON.replace("\"route-id\": \"demo\"", "\"route-id\": \"路由\"");
        int bytes = unicode.getBytes(StandardCharsets.UTF_8).length;
        assertThat(new GatewayConfigJsonCodec(bytes).parse(unicode).routes()).hasSize(1);
        assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigJsonCodec(bytes - 1).parse(unicode))
                .withMessageContaining("size limit");
        assertThatIllegalArgumentException().isThrownBy(() -> codec.parse(" ".repeat(GatewayConfigJsonCodec.MAX_CONTENT_BYTES + 1)))
                .withMessageContaining("size limit");
        assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigJsonCodec(0));
        assertThatIllegalArgumentException().isThrownBy(() -> new GatewayConfigJsonCodec(-1));
    }

    @Test
    void sanitizesSyntaxErrorsWithoutAttachingJacksonCauseOrInput() {
        for (String content : new String[] {null, "", "  ", "{\"schemaVersion\":", "{\"" + HASH + "\":\"private-value\"}",
                JSON.replace("\"key-hash\": \"" + HASH + "\"", "\"key-hash\": " + HASH)}) {
            Throwable error = catchThrowable(() -> codec.parse(content));
            assertThat(error).isInstanceOf(IllegalArgumentException.class).hasNoCause();
            assertThat(error.getMessage()).doesNotContain(HASH, "private-value", "Source:", "com.fasterxml.jackson");
            assertThat(error.getSuppressed()).isEmpty();
        }
    }

    private static Route route(String id, String path, Set<String> methods, RateLimitPolicy limit) {
        return new Route(id, path, methods, UpstreamTarget.parse(java.net.URI.create("http://localhost")), 0,
                AuthPolicy.NONE, limit);
    }

    private static ApiKey key(String id, String owner, String hash, Set<String> allowed, Instant expiry) {
        return new ApiKey(id, owner, hash, ApiKey.Status.ACTIVE, expiry, allowed);
    }

    private static String withRateLimit(String json, String body) {
        return withRouteField(json, "rate-limit", body);
    }

    private static String withGray(String json, String body) {
        return withRouteField(json, "gray", body);
    }

    private static String withRouteField(String json, String name, String body) {
        String marker = "\"auth-policy\": \"";
        int start = json.indexOf(marker);
        int valueEnd = json.indexOf('"', start + marker.length());
        return json.substring(0, valueEnd + 1) + ", \"" + name + "\": " + body
                + json.substring(valueEnd + 1);
    }

    private static Arguments invalid(String description, String content, String field) {
        return Arguments.of(description, content, field);
    }
}
