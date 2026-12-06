package com.pppp.argusgate.model.route;

import java.net.URI;
import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class RateLimitPolicyTest {

    @Test
    void keepsCapacityRefillAndDimensionWithMillisecondProjection() {
        RateLimitPolicy policy = new RateLimitPolicy(20, 10, Duration.ofMillis(1500),
                RateLimitDimension.OWNER);

        assertThat(policy.capacity()).isEqualTo(20);
        assertThat(policy.refillTokens()).isEqualTo(10);
        assertThat(policy.refillPeriod()).isEqualTo(Duration.ofMillis(1500));
        assertThat(policy.refillPeriodMillis()).isEqualTo(1500);
        assertThat(policy.dimension()).isEqualTo(RateLimitDimension.OWNER);
    }

    @Test
    void acceptsBoundaryValues() {
        assertThat(new RateLimitPolicy(1, 1, Duration.ofMillis(100), RateLimitDimension.ROUTE).capacity())
                .isEqualTo(1);
        assertThat(new RateLimitPolicy(1_000_000, 1_000_000, Duration.ofDays(1),
                RateLimitDimension.CLIENT_IP).refillTokens()).isEqualTo(1_000_000);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1_000_001})
    void rejectsCapacityOutsideRange(int capacity) {
        assertThatIllegalArgumentException().isThrownBy(() -> new RateLimitPolicy(capacity, 1,
                Duration.ofSeconds(1), RateLimitDimension.ROUTE))
                .withMessage("capacity must be between 1 and 1000000");
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1_000_001})
    void rejectsRefillTokensOutsideRange(int refillTokens) {
        assertThatIllegalArgumentException().isThrownBy(() -> new RateLimitPolicy(1, refillTokens,
                Duration.ofSeconds(1), RateLimitDimension.ROUTE))
                .withMessage("refill-tokens must be between 1 and 1000000");
    }

    @Test
    void rejectsMissingAndOutOfRangeRefillPeriods() {
        assertThatIllegalArgumentException().isThrownBy(() -> new RateLimitPolicy(1, 1, null,
                RateLimitDimension.ROUTE)).withMessage("refill-period must be set");
        assertThatIllegalArgumentException().isThrownBy(() -> new RateLimitPolicy(1, 1,
                Duration.ofMillis(99), RateLimitDimension.ROUTE))
                .withMessage("refill-period must be between 100ms and 1d");
        assertThatIllegalArgumentException().isThrownBy(() -> new RateLimitPolicy(1, 1,
                Duration.ofDays(1).plusMillis(1), RateLimitDimension.ROUTE))
                .withMessage("refill-period must be between 100ms and 1d");
    }

    @Test
    void rejectsMissingDimension() {
        assertThatIllegalArgumentException().isThrownBy(() -> new RateLimitPolicy(1, 1,
                Duration.ofSeconds(1), null))
                .withMessage("dimension must be ROUTE, API_KEY, OWNER or CLIENT_IP");
    }

    @Test
    void publicRoutesCanLimitByRouteOrClientIpOnly() {
        assertThat(route(AuthPolicy.NONE, RateLimitDimension.ROUTE).rateLimitPolicy()).isNotNull();
        assertThat(route(AuthPolicy.NONE, RateLimitDimension.CLIENT_IP).rateLimitPolicy()).isNotNull();
        for (RateLimitDimension dimension : new RateLimitDimension[]{
                RateLimitDimension.API_KEY, RateLimitDimension.OWNER}) {
            assertThatIllegalArgumentException().isThrownBy(() -> route(AuthPolicy.NONE, dimension))
                    .withMessage("rate-limit.dimension requires auth-policy API_KEY");
        }
    }

    @Test
    void authenticatedRoutesCanUseEveryDimension() {
        for (RateLimitDimension dimension : RateLimitDimension.values()) {
            assertThat(route(AuthPolicy.API_KEY, dimension).rateLimitPolicy().dimension())
                    .isEqualTo(dimension);
        }
    }

    @Test
    void legacyConstructorsKeepRateLimitOptional() {
        Route route = new Route("demo", "/api/**", Set.of("GET"),
                URI.create("http://localhost:12345"), 0, AuthPolicy.NONE);
        assertThat(route.rateLimitPolicy()).isNull();
    }

    private static Route route(AuthPolicy auth, RateLimitDimension dimension) {
        return new Route("demo", "/api/**", Set.of("GET"), URI.create("http://localhost:12345"),
                0, auth, new RateLimitPolicy(10, 1, Duration.ofSeconds(1), dimension));
    }
}
