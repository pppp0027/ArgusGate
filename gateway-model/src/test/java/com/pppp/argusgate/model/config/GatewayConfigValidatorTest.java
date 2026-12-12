package com.pppp.argusgate.model.config;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.GrayKey;
import com.pppp.argusgate.model.route.GrayPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.catchThrowable;

class GatewayConfigValidatorTest {

    private static final String HASH = "a".repeat(64);

    @Test
    void rejectsEmptyRoutes() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> GatewayConfigValidator.validate(
                        new GatewayConfigCandidate(List.of(), List.of()), enabled()))
                .withMessage("argusgate.routes must not be empty");
    }

    @Test
    void rejectsCapabilityMismatchesWithJsonFields() {
        GatewayConfigCapabilities disabled = new GatewayConfigCapabilities(false, false);
        Route service = new Route("demo", "/api/**", Set.of("GET"),
                URI.create("lb://demo-provider/base"), 0, AuthPolicy.NONE);
        assertFailure(new GatewayConfigCandidate(List.of(service), List.of()), disabled,
                "$.routes[0].upstream-uri", "requires service discovery");

        Route dubbo = new Route("rpc", "/rpc/**", Set.of("GET"),
                new com.pppp.argusgate.model.route.UpstreamTarget.Dubbo("demo-dubbo", "com.example.DemoService",
                        "call", List.of("java.lang.String"), "", "", false), 0, AuthPolicy.NONE);
        assertFailure(new GatewayConfigCandidate(List.of(dubbo), List.of()),
                new GatewayConfigCapabilities(true, false, false), "$.routes[0].dubbo",
                "requires Dubbo infrastructure");
        assertFailure(new GatewayConfigCandidate(List.of(dubbo), List.of()),
                new GatewayConfigCapabilities(false, false, true), "$.routes[0].dubbo",
                "requires service discovery");

        Route limited = new Route("limited", "/api/**", Set.of("GET"), URI.create("http://localhost"), 0,
                AuthPolicy.NONE, new RateLimitPolicy(10, 1, Duration.ofSeconds(1), RateLimitDimension.ROUTE));
        assertFailure(new GatewayConfigCandidate(List.of(limited), List.of()),
                new GatewayConfigCapabilities(false, false), "$.routes[0].rate-limit",
                "requires Redis rate limiting");
    }

    @Test
    void grayPoliciesRequireDiscoveryTargetsAndTheDiscoveryCapability() {
        GrayPolicy policy = new GrayPolicy("v1", "v2", 500, GrayKey.HEADER, "X-User-Id");
        Route staticTarget = new Route("demo", "/api/**", Set.of("GET"),
                com.pppp.argusgate.model.route.UpstreamTarget.parse(URI.create("http://localhost:12345")),
                0, AuthPolicy.NONE, null, null, policy);
        assertFailure(new GatewayConfigCandidate(List.of(staticTarget), List.of()), enabled(),
                "$.routes[0].gray", "requires a service discovery target");

        Route serviceTarget = new Route("demo", "/api/**", Set.of("GET"),
                new com.pppp.argusgate.model.route.UpstreamTarget.Service("demo-provider", ""),
                0, AuthPolicy.NONE, null, null, policy);
        assertFailure(new GatewayConfigCandidate(List.of(serviceTarget), List.of()),
                new GatewayConfigCapabilities(false, true, false), "$.routes[0].gray",
                "requires service discovery");
    }

    @Test
    void rejectsDuplicateRouteIdsAndOverlappingMethods() {
        Route first = route("demo", "/api/**", "GET", AuthPolicy.NONE);
        assertFailure(new GatewayConfigCandidate(List.of(first,
                route("demo", "/other", "POST", AuthPolicy.NONE)), List.of()), enabled(),
                "$.routes[1].route-id", "must be unique");
        assertFailure(new GatewayConfigCandidate(List.of(first,
                route("other", "/api/**", "GET", AuthPolicy.NONE)), List.of()), enabled(),
                "$.routes[1].methods", "overlap");
    }

    @Test
    void rejectsMissingKeyConflictsAndUnknownReferences() {
        Route route = route("demo", "/api/**", "GET", AuthPolicy.API_KEY);
        assertFailure(new GatewayConfigCandidate(List.of(route), List.of()), enabled(),
                "$.api-keys", "must not be empty");
        ApiKey first = key("key", HASH, "demo");
        assertFailure(new GatewayConfigCandidate(List.of(route), List.of(first,
                key("key", "b".repeat(64), "demo"))), enabled(),
                "$.api-keys[1].key-id", "must be unique");
        assertFailure(new GatewayConfigCandidate(List.of(route), List.of(first,
                key("other", HASH, "demo"))), enabled(),
                "$.api-keys[1].key-hash", "must be unique");
        assertFailure(new GatewayConfigCandidate(List.of(route), List.of(
                key("key", HASH, "missing"))), enabled(),
                "$.api-keys[0].allowed-routes", "must reference existing route IDs");
    }

    @Test
    void doesNotUseCurrentTimeToRejectDisabledOrExpiredKeys() {
        Route route = route("demo", "/api/**", "GET", AuthPolicy.API_KEY);
        ApiKey expired = new ApiKey("key", "owner", HASH, ApiKey.Status.ACTIVE,
                java.time.Instant.parse("2000-01-01T00:00:00Z"), Set.of("demo"));
        ApiKey disabled = new ApiKey("other", "owner", "b".repeat(64), ApiKey.Status.DISABLED,
                null, Set.of("demo"));
        GatewayConfigValidator.validate(new GatewayConfigCandidate(List.of(route),
                List.of(expired, disabled)), enabled());
    }

    private static void assertFailure(GatewayConfigCandidate candidate, GatewayConfigCapabilities capabilities,
                                      String field, String message) {
        Throwable error = catchThrowable(() -> GatewayConfigValidator.validate(candidate, capabilities));
        org.assertj.core.api.Assertions.assertThat(error)
                .isInstanceOf(GatewayConfigValidationException.class)
                .hasMessageContaining(message);
        org.assertj.core.api.Assertions.assertThat(((GatewayConfigValidationException) error).field())
                .isEqualTo(field);
    }

    private static GatewayConfigCapabilities enabled() {
        return new GatewayConfigCapabilities(true, true, true);
    }

    private static Route route(String id, String path, String method, AuthPolicy policy) {
        return new Route(id, path, Set.of(method), URI.create("http://localhost:12345"), 0, policy);
    }

    private static ApiKey key(String id, String hash, String allowed) {
        return new ApiKey(id, "owner", hash, ApiKey.Status.ACTIVE, null, Set.of(allowed));
    }
}
