package com.pppp.argusgate.core.ratelimit.redis;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

import com.pppp.argusgate.core.ratelimit.RateLimitUnavailableException;
import com.pppp.argusgate.model.route.RateLimitDimension;
import com.pppp.argusgate.model.route.RateLimitPolicy;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisRateLimitConfigurationTest {

    @Test
    void disabledCheckerFailsChecksWithoutCreatingAClient() {
        var checker = new RedisRateLimitConfiguration().disabledRateLimitChecker();

        assertThatThrownBy(() -> checker.check("demo", new RateLimitPolicy(1, 1,
                Duration.ofSeconds(1), RateLimitDimension.ROUTE), "").join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(RateLimitUnavailableException.class)
                .hasMessageContaining("disabled")
                .isNotInstanceOf(CancellationException.class);
    }
}
