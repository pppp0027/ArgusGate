package com.pppp.argusgate.core.ratelimit;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pppp.argusgate.core.config.GatewayConfigCompiler;
import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class RateLimitDimensionResolverTest {

    private final RateLimitDimensionResolver resolver = new RateLimitDimensionResolver();

    @Test
    void routeDimensionIsIndependentOfIdentityAndAddress() {
        assertThat(resolver.resolve(context("198.51.100.7", Map.of()), policy(RateLimitDimension.ROUTE)))
                .isEmpty();
        RequestContext authenticated = context("198.51.100.7", Map.of());
        authenticated.identity(new ApiKeyIdentity("key", "owner"));
        assertThat(resolver.resolve(authenticated, policy(RateLimitDimension.ROUTE))).isEmpty();
    }

    @Test
    void apiKeyAndOwnerUseTrustedIdentityValuesSeparately() {
        RequestContext context = context("198.51.100.7", Map.of());
        context.identity(new ApiKeyIdentity("key-a", "owner-a"));

        assertThat(resolver.resolve(context, policy(RateLimitDimension.API_KEY))).isEqualTo("key-a");
        assertThat(resolver.resolve(context, policy(RateLimitDimension.OWNER))).isEqualTo("owner-a");
    }

    @Test
    void sameOwnerKeysShareTheOwnerBucketButUseSeparateApiKeyBuckets() {
        RequestContext first = context("198.51.100.7", Map.of());
        first.identity(new ApiKeyIdentity("key-a", "owner-a"));
        RequestContext second = context("198.51.100.7", Map.of());
        second.identity(new ApiKeyIdentity("key-b", "owner-a"));

        String firstApiKey = resolver.resolve(first, policy(RateLimitDimension.API_KEY));
        String secondApiKey = resolver.resolve(second, policy(RateLimitDimension.API_KEY));
        String firstOwner = resolver.resolve(first, policy(RateLimitDimension.OWNER));
        String secondOwner = resolver.resolve(second, policy(RateLimitDimension.OWNER));

        assertThat(firstApiKey).isNotEqualTo(secondApiKey);
        assertThat(firstOwner).isEqualTo("owner-a").isEqualTo(secondOwner);
        assertThat(RateLimitBucketKey.from("demo", RateLimitDimension.API_KEY, firstApiKey))
                .isNotEqualTo(RateLimitBucketKey.from("demo", RateLimitDimension.API_KEY, secondApiKey));
        assertThat(RateLimitBucketKey.from("demo", RateLimitDimension.OWNER, firstOwner))
                .isEqualTo(RateLimitBucketKey.from("demo", RateLimitDimension.OWNER, secondOwner));
    }

    @Test
    void identityDimensionsWithoutAuthenticationFailClosed() {
        RequestContext context = context("198.51.100.7", Map.of());
        assertThatIllegalStateException().isThrownBy(
                () -> resolver.resolve(context, policy(RateLimitDimension.API_KEY)));
        assertThatIllegalStateException().isThrownBy(
                () -> resolver.resolve(context, policy(RateLimitDimension.OWNER)));
    }

    @Test
    void clientIpIgnoresForwardedHeadersAndUsesTheConnectionAddress() {
        RequestContext context = context("198.51.100.7", Map.of(
                "X-Forwarded-For", List.of("203.0.113.9"),
                "Forwarded", List.of("for=203.0.113.10")));

        assertThat(resolver.resolve(context, policy(RateLimitDimension.CLIENT_IP)))
                .isEqualTo("198.51.100.7");
    }

    @Test
    void nullOrBlankRemoteAddressSharesAnUnknownBucketWithoutFabricatingAnAddress() {
        assertThat(resolver.resolve(context(null, Map.of()), policy(RateLimitDimension.CLIENT_IP)))
                .isEqualTo("unknown");
        assertThat(resolver.resolve(context("  ", Map.of()), policy(RateLimitDimension.CLIENT_IP)))
                .isEqualTo("unknown");
    }

    private static RateLimitPolicy policy(RateLimitDimension dimension) {
        return new RateLimitPolicy(10, 1, Duration.ofSeconds(1), dimension);
    }

    private static RequestContext context(String remoteAddress, Map<String, List<String>> headers) {
        Route route = new Route("demo", "/api/**", Set.of("GET"), URI.create("http://localhost:12345"),
                0, AuthPolicy.NONE);
        GatewayConfigSnapshot snapshot = new GatewayConfigCompiler(Clock.systemUTC())
                .compile(new GatewayConfigCandidate(List.of(route), List.of()), 1);
        return new RequestContext(new GatewayRequest("GET", URI.create("/api/echo"), headers, new byte[0],
                remoteAddress, "trace"), snapshot);
    }
}
