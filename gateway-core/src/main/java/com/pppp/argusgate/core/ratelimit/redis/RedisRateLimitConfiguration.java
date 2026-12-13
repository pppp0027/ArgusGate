package com.pppp.argusgate.core.ratelimit.redis;

import java.time.Clock;
import java.util.concurrent.CompletableFuture;

import com.pppp.argusgate.core.config.GatewayProperties;
import com.pppp.argusgate.core.dependency.DependencyStateRegistry;
import com.pppp.argusgate.core.ratelimit.RateLimitChecker;
import com.pppp.argusgate.core.ratelimit.RateLimitUnavailableException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Redis beans exist only when enabled; disabled mode creates no client at all. */
@Configuration(proxyBeanMethods = false)
public class RedisRateLimitConfiguration {

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "argusgate.redis", name = "enabled", havingValue = "true")
    RedisRateLimitRuntime redisRateLimitRuntime(GatewayProperties properties, Clock authClock,
                                                DependencyStateRegistry dependencies) {
        properties.validateStartup();
        GatewayProperties.Redis redis = properties.getRedis();
        RedisRateLimitSettings settings = new RedisRateLimitSettings(redis.getHost(), redis.getPort(),
                redis.getUsername(), redis.getPassword(), redis.getDatabase(), redis.isSsl(),
                redis.getConnectTimeout(), redis.getCommandTimeout(), redis.getMaxInFlight());
        RedisScriptExecutor executor = new LettuceScriptExecutor(settings, authClock, dependencies);
        RedisTokenBucketRateLimiter limiter = new RedisTokenBucketRateLimiter(executor,
                new TokenBucketScript(), settings.commandTimeout(), settings.maxInFlight());
        return new RedisRateLimitRuntime(executor, limiter);
    }

    @Bean(destroyMethod = "")
    @ConditionalOnProperty(prefix = "argusgate.redis", name = "enabled", havingValue = "true")
    RedisScriptExecutor redisScriptExecutor(RedisRateLimitRuntime runtime) {
        return runtime.executor();
    }

    @Bean
    @ConditionalOnProperty(prefix = "argusgate.redis", name = "enabled", havingValue = "true")
    RateLimitChecker rateLimitChecker(RedisRateLimitRuntime runtime) {
        return runtime.checker();
    }

    @Bean
    @ConditionalOnProperty(prefix = "argusgate.redis", name = "enabled", havingValue = "false",
            matchIfMissing = true)
    RateLimitChecker disabledRateLimitChecker() {
        return (routeId, policy, dimensionValue) -> CompletableFuture.failedFuture(
                new RateLimitUnavailableException("Redis rate limiting is disabled"));
    }
}
