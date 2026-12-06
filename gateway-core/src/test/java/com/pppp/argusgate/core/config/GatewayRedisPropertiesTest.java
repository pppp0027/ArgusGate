package com.pppp.argusgate.core.config;

import java.time.Duration;

import com.pppp.argusgate.core.ratelimit.RateLimitChecker;
import com.pppp.argusgate.core.ratelimit.RateLimitFailureMode;
import com.pppp.argusgate.core.ratelimit.redis.RedisRateLimitRuntime;
import com.pppp.argusgate.model.route.RateLimitDimension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class GatewayRedisPropertiesTest {

    private final ApplicationContextRunner bindingRunner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfiguration.class);
    private final ApplicationContextRunner gatewayRunner = new ApplicationContextRunner()
            .withUserConfiguration(GatewayConfiguration.class)
            .withPropertyValues("argusgate.server.port=0", "spring.main.web-application-type=none",
                    "argusgate.routes[0].route-id=demo", "argusgate.routes[0].path-pattern=/api/**",
                    "argusgate.routes[0].methods[0]=GET", "argusgate.routes[0].upstream-uri=http://localhost:12345",
                    "argusgate.routes[0].auth-policy=NONE");

    @Test
    void bindsRedisDefaultsAndRateLimitYamlWithoutStartingRedis() {
        bindingRunner.withPropertyValues(
                "argusgate.routes[0].route-id=demo", "argusgate.routes[0].path-pattern=/api/**",
                "argusgate.routes[0].methods[0]=GET", "argusgate.routes[0].upstream-uri=http://localhost:12345",
                "argusgate.routes[0].auth-policy=API_KEY",
                "argusgate.routes[0].rate-limit.capacity=20",
                "argusgate.routes[0].rate-limit.refill-tokens=10",
                "argusgate.routes[0].rate-limit.refill-period=1500ms",
                "argusgate.routes[0].rate-limit.dimension=OWNER").run(context -> {
            assertThat(context).hasNotFailed();
            GatewayProperties properties = context.getBean(GatewayProperties.class);
            GatewayProperties.Redis redis = properties.getRedis();
            assertThat(redis.isEnabled()).isFalse();
            assertThat(redis.getHost()).isEqualTo("127.0.0.1");
            assertThat(redis.getPort()).isEqualTo(6379);
            assertThat(redis.getUsername()).isEmpty();
            assertThat(redis.getPassword()).isEmpty();
            assertThat(redis.getDatabase()).isZero();
            assertThat(redis.isSsl()).isFalse();
            assertThat(redis.getConnectTimeout()).isEqualTo(Duration.ofSeconds(2));
            assertThat(redis.getCommandTimeout()).isEqualTo(Duration.ofMillis(200));
            assertThat(redis.getMaxInFlight()).isEqualTo(256);
            assertThat(redis.getFailureMode()).isEqualTo("FAIL_OPEN");

            var policy = properties.toCandidate().routes().get(0).rateLimitPolicy();
            assertThat(policy.capacity()).isEqualTo(20);
            assertThat(policy.refillTokens()).isEqualTo(10);
            assertThat(policy.refillPeriod()).isEqualTo(Duration.ofMillis(1500));
            assertThat(policy.dimension()).isEqualTo(RateLimitDimension.OWNER);
        });
    }

    @Test
    void disabledRedisDoesNotValidateBoundParametersAndCreatesNoRuntime() {
        gatewayRunner.withPropertyValues("argusgate.redis.host=bad host", "argusgate.redis.port=0",
                        "argusgate.redis.database=99", "argusgate.redis.connect-timeout=0ms",
                        "argusgate.redis.command-timeout=6m", "argusgate.redis.max-in-flight=0",
                        "argusgate.redis.failure-mode=UNKNOWN")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    GatewayProperties.Redis redis = context.getBean(GatewayProperties.class).getRedis();
                    assertThat(redis.getFailureMode()).isEqualTo("UNKNOWN");
                    assertThat(redis.resolveFailureMode()).isEqualTo(RateLimitFailureMode.FAIL_OPEN);
                    assertThat(context).doesNotHaveBean(RedisRateLimitRuntime.class);
                    assertThat(context).hasSingleBean(RateLimitChecker.class);
                    assertThat(context.getBean(GatewayConfigStore.class).current().version()).isEqualTo(1);
                });
    }

    @Test
    void disabledRedisRejectsRoutePolicyAtStartupWithoutStartingTheGateway() {
        gatewayRunner.withPropertyValues("argusgate.routes[0].rate-limit.capacity=5",
                        "argusgate.routes[0].rate-limit.refill-tokens=1",
                        "argusgate.routes[0].rate-limit.refill-period=10s",
                        "argusgate.routes[0].rate-limit.dimension=ROUTE")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasRootCauseMessage("argusgate.routes[0].rate-limit requires Redis rate limiting routeId=demo"));
    }

    @Test
    void enabledRedisValidatesEachBoundParameterThroughStartupConfiguration() {
        gatewayRunner.withPropertyValues("argusgate.redis.enabled=true", "argusgate.redis.port=0")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("argusgate.redis.port must be between 1 and 65535"));
    }

    @Test
    void enabledRedisRejectsInvalidFailureModeThroughStartupConfiguration() {
        gatewayRunner.withPropertyValues("argusgate.redis.enabled=true", "argusgate.redis.failure-mode=UNKNOWN")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("argusgate.redis.failure-mode must be FAIL_OPEN or FAIL_CLOSED"));
    }

    @Test
    void enabledRedisAcceptsBoundaryValuesAndBothFailureModes() {
        GatewayProperties properties = new GatewayProperties();
        GatewayProperties.Redis redis = properties.getRedis();
        redis.setEnabled(true);
        redis.setHost("redis.internal");
        redis.setPort(1);
        redis.setDatabase(0);
        redis.setConnectTimeout(Duration.ofMillis(1));
        redis.setCommandTimeout(Duration.ofMinutes(5));
        redis.setMaxInFlight(1);
        redis.setFailureMode("FAIL_CLOSED");
        properties.validateStartup();

        redis.setPort(65535);
        redis.setDatabase(15);
        redis.setConnectTimeout(Duration.ofMinutes(5));
        redis.setCommandTimeout(Duration.ofMillis(1));
        redis.setMaxInFlight(65536);
        redis.setFailureMode("FAIL_OPEN");
        properties.validateStartup();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "host=null", "host=", "host=bad host", "host=bad\u0001host",
            "port=0", "port=65536", "database=-1", "database=16",
            "connect-timeout=0ms", "connect-timeout=6m",
            "command-timeout=0ms", "command-timeout=6m",
            "max-in-flight=0", "max-in-flight=65537", "failure-mode=null", "failure-mode=UNKNOWN"})
    void enabledRedisRejectsInvalidParametersWithoutEchoingPassword(String setting) {
        GatewayProperties properties = new GatewayProperties();
        GatewayProperties.Redis redis = properties.getRedis();
        redis.setEnabled(true);
        redis.setPassword("test-only-private-password");
        String field = setting.substring(0, setting.indexOf('='));
        String value = setting.substring(setting.indexOf('=') + 1);
        switch (field) {
            case "host" -> redis.setHost("null".equals(value) ? null : value);
            case "port" -> redis.setPort(Integer.parseInt(value));
            case "database" -> redis.setDatabase(Integer.parseInt(value));
            case "connect-timeout" -> redis.setConnectTimeout(
                    "0ms".equals(value) ? Duration.ZERO : Duration.ofMinutes(6));
            case "command-timeout" -> redis.setCommandTimeout(
                    "0ms".equals(value) ? Duration.ZERO : Duration.ofMinutes(6));
            case "max-in-flight" -> redis.setMaxInFlight(Integer.parseInt(value));
            case "failure-mode" -> redis.setFailureMode("null".equals(value) ? null : value);
            default -> throw new AssertionError("unknown setting " + setting);
        }
        assertThatIllegalArgumentException().isThrownBy(properties::validateStartup)
                .withMessageContaining("argusgate.redis." + field)
                .withMessageNotContaining("test-only-private-password");
    }

    @Test
    void yamlRateLimitRequiresEveryFieldAndValidDimension() {
        GatewayProperties properties = new GatewayProperties();
        GatewayProperties.RouteProperties route = new GatewayProperties.RouteProperties();
        route.setRouteId("demo");
        route.setPathPattern("/api/**");
        route.setMethods(java.util.List.of("GET"));
        route.setUpstreamUri(java.net.URI.create("http://localhost:12345"));
        route.setAuthPolicy("NONE");
        route.setRateLimit(new GatewayProperties.RateLimitProperties());
        properties.getRoutes().add(route);

        assertThatIllegalArgumentException().isThrownBy(properties::toCandidate)
                .withMessage("argusgate.routes[0].rate-limit.capacity must be set");
        route.getRateLimit().setCapacity(5);
        assertThatIllegalArgumentException().isThrownBy(properties::toCandidate)
                .withMessage("argusgate.routes[0].rate-limit.refill-tokens must be set");
        route.getRateLimit().setRefillTokens(1);
        assertThatIllegalArgumentException().isThrownBy(properties::toCandidate)
                .withMessage("argusgate.routes[0].rate-limit.refill-period must be set");
        route.getRateLimit().setRefillPeriod(Duration.ofSeconds(10));
        route.getRateLimit().setDimension("owner");
        assertThatIllegalArgumentException().isThrownBy(properties::toCandidate)
                .withMessage("argusgate.routes[0].rate-limit.dimension must be ROUTE, API_KEY, OWNER or CLIENT_IP");
        route.getRateLimit().setDimension("ROUTE");
        route.getRateLimit().setCapacity(0);
        assertThatIllegalArgumentException().isThrownBy(properties::toCandidate)
                .withMessage("argusgate.routes[0].rate-limit.capacity must be between 1 and 1000000");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(GatewayProperties.class)
    static class PropertiesConfiguration {
    }
}
