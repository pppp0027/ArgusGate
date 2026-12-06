package com.pppp.argusgate.core.config;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Exercises the real ConfigData loader and configuration-properties binding before any gateway I/O. */
@ExtendWith(OutputCaptureExtension.class)
class GatewayRouteYamlStartupTest {

    private static final String FLAT_ROUTE = """
            argusgate.routes[0].route-id: demo
            argusgate.routes[0].path-pattern: /api/**
            argusgate.routes[0].methods: [GET]
            argusgate.routes[0].upstream-uri: http://localhost:12345
            argusgate.routes[0].auth-policy: NONE
            """;

    @TempDir
    Path directory;

    @Test
    void duplicateRouteFieldsFailWithoutYamlSnippetsOrRawValues(CapturedOutput output) throws Exception {
        String yaml = GatewayRouteYamlValidatorTest.routeYaml("resilience: {timeout: 1s, timeout: test-only-secret-value}");
        Throwable failure = catchThrowable(() -> start(yaml));
        assertThat(failure).isNotNull();
        assertThat(stackTrace(failure) + output)
                .contains("YAML configuration resource application.yml at line 8 column ")
                .contains("invalid YAML")
                .doesNotContain("test-only-secret-value");
    }

    @Test
    void unrelatedYamlSyntaxErrorDoesNotBlameRoutesOrLeakSecrets(CapturedOutput output) throws Exception {
        String yaml = """
                spring:
                  datasource:
                    password: [test-only-db-password
                """ + GatewayRouteYamlValidatorTest.routeYaml("resilience: {timeout: 1s}");
        Throwable failure = catchThrowable(() -> start(yaml));
        assertThat(failure).isNotNull();
        assertThat(stackTrace(failure) + output)
                .contains("YAML configuration resource application.yml")
                .contains("invalid YAML")
                .doesNotContain("argusgate.routes")
                .doesNotContain("test-only-db-password");
    }

    @ParameterizedTest
    @ValueSource(strings = {"test-only-secret-value", "2147483648", "999999999999999999999999999999"})
    void invalidRouteIntegerFailsBeforeBindingCanEchoItsValue(String value, CapturedOutput output) throws Exception {
        String yaml = GatewayRouteYamlValidatorTest.routeYaml("""
                resilience:
                  retry:
                    max-attempts: %s
                    initial-backoff: 0ms
                    max-backoff: 0ms
                """.formatted(value).stripTrailing().replace("\n", "\n      "));
        Throwable failure = catchThrowable(() -> start(yaml));
        assertThat(failure).isNotNull();
        assertThat(stackTrace(failure) + output)
                .contains("argusgate.routes[0].resilience.retry.max-attempts")
                .doesNotContain(value);
    }

    @Test
    void invalidUpstreamUriIsRejectedWithoutEchoingItsValue(CapturedOutput output) throws Exception {
        String yaml = GatewayRouteYamlValidatorTest.routeYaml("")
                .replace("http://localhost:12345", "http://test-only-private-value invalid");
        Throwable failure = catchThrowable(() -> start(yaml));
        assertThat(failure).isNotNull();
        assertThat(stackTrace(failure) + output).contains("argusgate.routes[0].upstream-uri")
                .doesNotContain("test-only-private-value");
    }

    @Test
    void inactiveProfileDocumentsDoNotResolveTheirRoutePlaceholders() throws Exception {
        String yaml = GatewayRouteYamlValidatorTest.routeYaml("resilience: {timeout: 1s}")
                + "---\nspring.config.activate.on-profile: never-enabled\n"
                + GatewayRouteYamlValidatorTest.routeYaml(
                        "resilience: {timeout: '${UNSET_PROFILE_SPECIFIC_TIMEOUT}'}");
        try (var context = start(yaml)) {
            assertThat(context.getBean(GatewayProperties.class).getRoutes().get(0)
                    .getResilience().getTimeout()).hasSeconds(1);
        }
    }

    @Test
    void flattenedYamlPreservesStrictIntegerTypesBeforeBinding(CapturedOutput output) throws Exception {
        String yaml = """
                argusgate.routes[0].route-id: demo
                argusgate.routes[0].path-pattern: /api/**
                argusgate.routes[0].methods: [GET]
                argusgate.routes[0].upstream-uri: http://localhost:12345
                argusgate.routes[0].auth-policy: NONE
                argusgate.routes[0].resilience.retry.max-attempts: '3'
                argusgate.routes[0].resilience.retry.initial-backoff: 0ms
                argusgate.routes[0].resilience.retry.max-backoff: 0ms
                """;
        Throwable failure = catchThrowable(() -> start(yaml));
        assertThat(failure).isNotNull();
        assertThat(stackTrace(failure) + output)
                .contains("argusgate.routes[0].resilience.retry.max-attempts", "must be an integer");
    }

    @Test
    void activatedProfileReplacesTheWholeLowerPriorityRouteList() throws Exception {
        String yaml = GatewayRouteYamlValidatorTest.routeYaml(
                "resilience: {timeout: '${UNSET_OVERRIDDEN_TIMEOUT}'}")
                + "---\nspring.config.activate.on-profile: selected\n"
                + GatewayRouteYamlValidatorTest.routeYaml("resilience: {timeout: 2s}");
        try (var context = start(yaml, "--spring.profiles.active=selected")) {
            assertThat(context.getBean(GatewayProperties.class).getRoutes()).hasSize(1);
            assertThat(context.getBean(GatewayProperties.class).getRoutes().get(0)
                    .getResilience().getTimeout()).hasSeconds(2);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "argusgate.routes[0].resilience: {}",
            "argusgate.routes[0].resilience.retry: []",
            "argusgate.routes[0].resilience.retry: {max-attempts: 3, initial-backoff: 0ms}",
            "argusgate.routes[0].resilience.retry.max-attempts: 3\nargusgate.routes[0].resilience.retry.initial-backoff: 0ms",
            "argusgate.routes[0].resilience.retry.maxAttempts: 3",
            "argusgate.routes[0].resilience.retry.max_attempts: 3",
            "argusgate.routes[0].resilience.timeout: {value: 1s}",
            "argusgate.routes[0].resilience.circuit-breaker.sliding-window-size: 20"})
    void flattenedYamlEnforcesTheSameObjectRequiredFieldAndAliasRules(String field) throws Exception {
        Throwable failure = catchThrowable(() -> start(FLAT_ROUTE + field + "\n"));
        assertThat(failure).isNotNull();
        assertThat(stackTrace(failure)).contains("argusgate.routes[0].resilience");
    }

    @Test
    void flattenedYamlBindsNativeIntegersAndIndexedMethodLists() throws Exception {
        String yaml = FLAT_ROUTE.replace("argusgate.routes[0].methods: [GET]", "argusgate.routes[0].methods[0]: GET")
                + """
                argusgate.routes[0].resilience.retry.max-attempts: 3
                argusgate.routes[0].resilience.retry.initial-backoff: 0ms
                argusgate.routes[0].resilience.retry.max-backoff: 0ms
                """;
        try (var context = start(yaml)) {
            var route = context.getBean(GatewayProperties.class).getRoutes().get(0);
            assertThat(route.getMethods()).containsExactly("GET");
            assertThat(route.getResilience().getRetry().getMaxAttempts()).isEqualTo(3);
        }
    }

    @Test
    void flattenedYamlStillSupportsAnchorsAndUnrelatedRelaxedFields() throws Exception {
        String yaml = """
                defaults: &retry {max-attempts: 3, initial-backoff: 0ms, max-backoff: 0ms}
                argusgate.server.maxRequestSize: 2KB
                argusgate.upstream.response_timeout: 150ms
                """ + FLAT_ROUTE + "argusgate.routes[0].resilience.retry: {<<: *retry}\n";
        try (var context = start(yaml)) {
            var properties = context.getBean(GatewayProperties.class);
            assertThat(properties.getRoutes().get(0).getResilience().getRetry().getMaxAttempts()).isEqualTo(3);
            assertThat(properties.getServer().getMaxRequestSize().toBytes()).isEqualTo(2048);
            assertThat(properties.getUpstream().getResponseTimeout()).hasMillis(150);
        }
    }

    @Test
    void productionGatewayConfigurationValidatesBeforeBindingWithoutEchoingSecrets(CapturedOutput output)
            throws Exception {
        String yaml = GatewayRouteYamlValidatorTest.routeYaml("""
                resilience:
                  retry:
                    max-attempts: test-only-secret-value
                    initial-backoff: 0ms
                    max-backoff: 0ms
                """.stripTrailing().replace("\n", "\n      "));
        Throwable failure = catchThrowable(() -> startWith(GatewayConfiguration.class, yaml, "--argusgate.server.port=0"));
        assertThat(failure).isNotNull();
        assertThat(stackTrace(failure) + output)
                .contains("argusgate.routes[0].resilience.retry.max-attempts")
                .doesNotContain("test-only-secret-value");
    }

    @Test
    void initializerPropertyOverridesAreValidatedBeforeBinding() throws Exception {
        Path file = directory.resolve("application.yml");
        Files.writeString(file, GatewayRouteYamlValidatorTest.routeYaml("resilience: {timeout: 1s}"));
        SpringApplication application = new SpringApplication(BindingApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setBannerMode(Banner.Mode.OFF);
        application.setLogStartupInfo(false);
        application.addInitializers(context -> context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("initializer-override",
                        Map.of("argusgate.routes[0].resilience.retry.maxAttempts", "3"))));
        Throwable failure = catchThrowable(() -> application.run("--spring.config.location=" + file.toUri()));
        assertThat(failure).isNotNull();
        assertThat(stackTrace(failure)).contains("argusgate.routes[0].resilience.retry.maxAttempts");
    }

    private ConfigurableApplicationContext start(String yaml, String... extraArguments) throws Exception {
        return startWith(BindingApplication.class, yaml, extraArguments);
    }

    private ConfigurableApplicationContext startWith(Class<?> primarySource, String yaml,
                                                     String... extraArguments) throws Exception {
        Path file = directory.resolve("application.yml");
        Files.writeString(file, yaml);
        SpringApplication application = new SpringApplication(primarySource);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setBannerMode(Banner.Mode.OFF);
        application.setLogStartupInfo(false);
        String[] arguments = new String[extraArguments.length + 1];
        arguments[0] = "--spring.config.location=" + file.toUri();
        System.arraycopy(extraArguments, 0, arguments, 1, extraArguments.length);
        return application.run(arguments);
    }

    private static String stackTrace(Throwable failure) {
        StringWriter result = new StringWriter();
        failure.printStackTrace(new PrintWriter(result));
        return result.toString();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(GatewayProperties.class)
    static class BindingApplication {
        @Bean
        static BeanFactoryPostProcessor gatewayRouteConfigValidator() {
            return GatewayConfiguration.gatewayRouteConfigValidator();
        }

        @Bean
        Object configuredRoutes(GatewayProperties properties) {
            return properties.toCandidate();
        }
    }
}
