package com.pppp.argusgate.core.config;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import com.pppp.argusgate.core.ratelimit.RateLimitFailureMode;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class RedisFailureModeBindingTest {

    @Test
    void applicationYamlDeclaresExplicitEnvironmentPlaceholder() throws IOException {
        PropertySource<?> yaml = applicationYaml();
        assertThat(yaml.getProperty("argusgate.redis.failure-mode"))
                .isEqualTo("${ARGUSGATE_REDIS_FAILURE_MODE:FAIL_OPEN}");
    }

    @Test
    void defaultsToFailOpenWhenTheEnvironmentVariableIsAbsent() throws IOException {
        GatewayProperties properties = bind(environment(applicationYaml()));

        assertThat(properties.getRedis().getFailureMode()).isEqualTo("FAIL_OPEN");
        assertThat(properties.getRedis().resolveFailureMode()).isEqualTo(RateLimitFailureMode.FAIL_OPEN);
    }

    @Test
    void bindsFailClosedFromTheDocumentedEnvironmentVariable() throws IOException {
        GatewayProperties properties = bind(environment(applicationYaml(),
                Map.of("ARGUSGATE_REDIS_FAILURE_MODE", "FAIL_CLOSED")));

        assertThat(properties.getRedis().getFailureMode()).isEqualTo("FAIL_CLOSED");
        assertThat(properties.getRedis().resolveFailureMode()).isEqualTo(RateLimitFailureMode.FAIL_CLOSED);
    }

    @Test
    void invalidEnvironmentValueIsIgnoredWhenRedisIsDisabled() throws IOException {
        GatewayProperties properties = bind(environment(applicationYaml(),
                Map.of("ARGUSGATE_REDIS_FAILURE_MODE", "UNKNOWN")));

        assertThat(properties.getRedis().isEnabled()).isFalse();
        assertThat(properties.getRedis().getFailureMode()).isEqualTo("UNKNOWN");
        properties.validateStartup();
        assertThat(properties.getRedis().resolveFailureMode()).isEqualTo(RateLimitFailureMode.FAIL_OPEN);
    }

    @Test
    void invalidEnvironmentValueFailsValidationWhenRedisIsEnabled() throws IOException {
        GatewayProperties properties = bind(environment(applicationYaml(),
                Map.of("ARGUSGATE_REDIS_FAILURE_MODE", "UNKNOWN", "ARGUSGATE_REDIS_ENABLED", "true")));

        assertThat(properties.getRedis().isEnabled()).isTrue();
        assertThat(properties.getRedis().getFailureMode()).isEqualTo("UNKNOWN");
        assertThatIllegalArgumentException().isThrownBy(properties::validateStartup)
                .withMessage("argusgate.redis.failure-mode must be FAIL_OPEN or FAIL_CLOSED");
    }

    private static PropertySource<?> applicationYaml() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));
        assertThat(sources).hasSize(1);
        return sources.get(0);
    }

    private static MockEnvironment environment(PropertySource<?> yaml) {
        MockEnvironment environment = new MockEnvironment();
        environment.getPropertySources().addLast(yaml);
        return environment;
    }

    private static MockEnvironment environment(PropertySource<?> yaml, Map<String, Object> variables) {
        MockEnvironment environment = environment(yaml);
        environment.getPropertySources().addFirst(new MapPropertySource("simulated-environment", variables));
        return environment;
    }

    private static GatewayProperties bind(MockEnvironment environment) {
        return Binder.get(environment).bind("argusgate", Bindable.of(GatewayProperties.class)).get();
    }
}
