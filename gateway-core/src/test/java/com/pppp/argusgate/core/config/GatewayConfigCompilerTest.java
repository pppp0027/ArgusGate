package com.pppp.argusgate.core.config;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import com.pppp.argusgate.core.auth.ApiKeyAuthenticator;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayConfigCompilerTest {

    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    // SHA-256 of "test-only-api-key" and "test-only-api-key-rotated".
    private static final String HASH = "84a3441a2ab0ae44267ee4a2d80df899b645f71fec8b5d50547946fa820946cc";
    private static final String OTHER_HASH = "d03b302022e50ef68788f4d240f228d6c056baa5af9d869983cd8f27e52bc278";
    private final GatewayConfigCompiler compiler = new GatewayConfigCompiler(Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void compilesSnapshotWithMetadataAndAllowsDisjointMethodsOnOnePattern() {
        GatewayConfigSnapshot snapshot = compiler.compile(new GatewayConfigCandidate(List.of(
                route("get", "/api/**", "get", AuthPolicy.API_KEY),
                route("post", "/api/**", "POST", AuthPolicy.NONE),
                route("exact", "/api/health", "GET", AuthPolicy.NONE)),
                List.of(key("key", HASH, "get", ApiKey.Status.ACTIVE, null))), 7);
        assertThat(snapshot.version()).isEqualTo(7);
        assertThat(snapshot.loadedAt()).isEqualTo(NOW);
        assertThat(snapshot.routeCount()).isEqualTo(3);
        assertThat(snapshot.keyCount()).isEqualTo(1);
        assertThat(snapshot.routes().match("GET", "/api/item").route().routeId()).isEqualTo("get");
        assertThat(snapshot.routes().match("POST", "/api/item").route().routeId()).isEqualTo("post");
        assertThat(snapshot.routes().match("GET", "/api/health").route().routeId()).isEqualTo("exact");
        assertThat(snapshot.authenticator().authenticate(List.of("test-only-api-key"), "get").failure()).isNull();
        assertThat(snapshot.toString()).contains("version=7", "routeCount=3", "keyCount=1").doesNotContain(HASH);
        assertThatThrownBy(() -> snapshot.routes().match("POST", "/api/health"))
                .isInstanceOfSatisfying(GatewayException.class,
                        ex -> assertThat(ex.code()).isEqualTo(GatewayErrorCode.METHOD_NOT_ALLOWED));
    }

    @Test
    void rejectsNullAndEmptyConfigurationAndInvalidVersion() {
        assertThatIllegalArgumentException().isThrownBy(() -> compiler.compile(null, 1))
                .withMessageContaining("candidate");
        assertThatIllegalArgumentException().isThrownBy(() -> compiler.compile(new GatewayConfigCandidate(List.of(), List.of()), 1))
                .withMessage("argusgate.routes must not be empty");
        assertThatIllegalArgumentException().isThrownBy(() -> compiler.compile(publicCandidate(), 0))
                .withMessageContaining("config.version");
    }

    @Test
    void rejectsServiceTargetWhenDiscoveryDisabledAndCollectsItWhenEnabled() {
        Route route = new Route("demo", "/api/**", Set.of("GET"),
                URI.create("lb://demo-provider/base"), 0, AuthPolicy.NONE);
        GatewayConfigCandidate candidate = new GatewayConfigCandidate(List.of(route), List.of());

        assertThatIllegalArgumentException().isThrownBy(() -> compiler.compile(candidate, 1))
                .withMessage("argusgate.routes[0].upstream-uri requires service discovery "
                        + "routeId=demo service=demo-provider");
        GatewayConfigSnapshot enabled = new GatewayConfigCompiler(Clock.fixed(NOW, ZoneOffset.UTC), true)
                .compile(candidate, 1);
        assertThat(enabled.referencedServices()).containsExactly("demo-provider");
    }

    @Test
    void rejectsRateLimitPolicyWhenRedisCapabilityIsMissing() {
        Route route = rateLimitedRoute(RateLimitDimension.ROUTE);
        GatewayConfigCandidate candidate = new GatewayConfigCandidate(List.of(route), List.of());

        assertThatIllegalArgumentException().isThrownBy(() -> compiler.compile(candidate, 1))
                .withMessage("argusgate.routes[0].rate-limit requires Redis rate limiting routeId=demo");
        GatewayConfigSnapshot enabled = new GatewayConfigCompiler(Clock.fixed(NOW, ZoneOffset.UTC),
                new GatewayConfigCapabilities(false, true)).compile(candidate, 1);
        assertThat(enabled.routes().match("GET", "/api/item").route().rateLimitPolicy())
                .isEqualTo(route.rateLimitPolicy());
    }

    @Test
    void rejectsDuplicateIdsAndOverlappingMethodsAfterNormalization() {
        Route first = route("demo", "/api/**", "GET", AuthPolicy.NONE);
        assertThatIllegalArgumentException().isThrownBy(() -> compiler.compile(new GatewayConfigCandidate(
                List.of(first, route("demo", "/other", "POST", AuthPolicy.NONE)), List.of()), 1))
                .withMessage("argusgate.routes[1].route-id must be unique");
        assertThatIllegalArgumentException().isThrownBy(() -> compiler.compile(new GatewayConfigCandidate(
                List.of(first, route("other", "/api/**", "get", AuthPolicy.NONE)), List.of()), 1))
                .withMessageContaining("argusgate.routes[1].methods", "overlap");
    }

    @Test
    void rejectsDuplicateKeyIdsHashesAndUnknownReferencesWithoutEchoingValues() {
        Route route = route("demo", "/api/**", "GET", AuthPolicy.API_KEY);
        ApiKey first = key("key", HASH, "demo", ApiKey.Status.ACTIVE, null);
        assertThatIllegalArgumentException().isThrownBy(() -> compiler.compile(new GatewayConfigCandidate(List.of(route),
                List.of(first, key("key", OTHER_HASH, "demo", ApiKey.Status.ACTIVE, null))), 1))
                .withMessage("argusgate.api-keys[1].key-id must be unique");
        assertThatIllegalArgumentException().isThrownBy(() -> compiler.compile(new GatewayConfigCandidate(List.of(route),
                List.of(first, key("other", HASH, "demo", ApiKey.Status.ACTIVE, null))), 1))
                .withMessage("argusgate.api-keys[1].key-hash must be unique");
        assertThatIllegalArgumentException().isThrownBy(() -> compiler.compile(new GatewayConfigCandidate(List.of(route),
                List.of(key("key", HASH, HASH, ApiKey.Status.ACTIVE, null))), 1))
                .withMessage("argusgate.api-keys[0].allowed-routes must reference existing route IDs");
        assertThatIllegalArgumentException().isThrownBy(() -> compiler.compile(new GatewayConfigCandidate(List.of(route), List.of()), 1))
                .withMessage("argusgate.api-keys must not be empty when a route uses API_KEY");
    }

    @Test
    void allowsDisabledAndExpiredKeysButAuthenticationStillRejectsThem() {
        Route route = route("demo", "/api/**", "GET", AuthPolicy.API_KEY);
        for (ApiKey key : List.of(key("key", HASH, "demo", ApiKey.Status.DISABLED, null),
                key("key", HASH, "demo", ApiKey.Status.ACTIVE, NOW))) {
            GatewayConfigSnapshot snapshot = compiler.compile(new GatewayConfigCandidate(List.of(route), List.of(key)), 1);
            assertThat(snapshot.authenticator().authenticate(List.of("test-only-api-key"), "demo").failure())
                    .isEqualTo(key.status() == ApiKey.Status.DISABLED
                            ? ApiKeyAuthenticator.Failure.DISABLED : ApiKeyAuthenticator.Failure.EXPIRED);
        }
    }

    private GatewayConfigCandidate publicCandidate() {
        return new GatewayConfigCandidate(List.of(route("demo", "/**", "GET", AuthPolicy.NONE)), List.of());
    }

    private Route route(String id, String path, String method, AuthPolicy policy) {
        return new Route(id, path, Set.of(method), URI.create("http://localhost:12345"), 0, policy);
    }

    private Route rateLimitedRoute(RateLimitDimension dimension) {
        return new Route("demo", "/api/**", Set.of("GET"), URI.create("http://localhost:12345"), 0,
                AuthPolicy.NONE, new RateLimitPolicy(10, 1, Duration.ofSeconds(1), dimension));
    }

    private ApiKey key(String id, String hash, String allowed, ApiKey.Status status, Instant expiry) {
        return new ApiKey(id, "owner", hash, status, expiry, Set.of(allowed));
    }
}
