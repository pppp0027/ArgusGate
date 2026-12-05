package com.pppp.argusgate.core.config;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(GatewayConfiguration.class)
            .withPropertyValues("argusgate.server.port=0", "spring.main.web-application-type=none",
                    "argusgate.routes[0].route-id=demo", "argusgate.routes[0].path-pattern=/api/**",
                    "argusgate.routes[0].methods[0]=GET", "argusgate.routes[0].upstream-uri=http://localhost:12345");

    @Test
    void bindsUnitsAndDefaultsAndStartsAndStopsListener() {
        runner.withPropertyValues("argusgate.server.max-request-size=2KB", "argusgate.upstream.response-timeout=150ms")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    GatewayProperties props = context.getBean(GatewayProperties.class);
                    assertThat(props.getServer().getMaxRequestSize().toBytes()).isEqualTo(2048);
                    assertThat(props.getUpstream().getConnectTimeout()).isEqualTo(Duration.ofSeconds(2));
                    assertThat(props.getUpstream().getResponseTimeout()).isEqualTo(Duration.ofMillis(150));
                    assertThat(props.validatedRoutes()).hasSize(1);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"argusgate.routes[0].path-pattern=/api/*", "argusgate.routes[0].upstream-uri=ftp://localhost",
            "argusgate.routes[0].methods[0]=BAD METHOD", "argusgate.routes[0].strip-prefix=-1",
            "argusgate.upstream.connect-timeout=0s", "argusgate.upstream.response-timeout=-1s",
            "argusgate.upstream.response-timeout=1ns", "argusgate.server.max-request-size=0B",
            "argusgate.server.max-request-size=3GB", "argusgate.server.port=65536"})
    void invalidConfigurationFailsContextStartup(String property) {
        runner.withPropertyValues(property).run(context -> assertThat(context).hasFailed());
    }

    @Test
    void duplicateRouteIdsFailWithLocatableError() {
        runner.withPropertyValues("argusgate.routes[1].route-id=demo", "argusgate.routes[1].path-pattern=/other/**",
                        "argusgate.routes[1].methods[0]=GET", "argusgate.routes[1].upstream-uri=http://localhost:12345")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasRootCauseMessage("argusgate.routes: duplicate route-id demo"));
    }
}
