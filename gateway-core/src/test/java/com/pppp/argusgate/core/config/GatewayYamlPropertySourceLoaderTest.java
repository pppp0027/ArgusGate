package com.pppp.argusgate.core.config;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class GatewayYamlPropertySourceLoaderTest {

    private final GatewayYamlPropertySourceLoader loader = new GatewayYamlPropertySourceLoader();

    @Test
    void routeSectionSyntaxErrorReportsSafeResourceAndExactPositionWithoutEchoingSource() {
        String yaml = """
                argusgate:
                  routes:
                    - route-id: demo
                      upstream-uri: [test-only-route-secret
                """;
        Throwable failure = catchThrowable(() -> loader.load("Config resource 'application.yml'",
                yamlResource("application.yml", yaml)));
        assertThat(failure).isInstanceOf(IllegalArgumentException.class);
        assertThat(failure.getCause()).isNull();
        assertThat(failure.getMessage())
                .contains("YAML configuration resource application.yml")
                .contains("at line ")
                .contains("column ")
                .contains("invalid YAML")
                .doesNotContain("test-only-route-secret")
                .doesNotContain("upstream-uri");
    }

    @Test
    void unrelatedSectionSyntaxErrorDoesNotAttributeFailureToRoutes() {
        String yaml = """
                logging:
                  level:
                    root: [INFO
                """;
        Throwable failure = catchThrowable(() -> loader.load("Config resource 'custom.yml'",
                yamlResource("custom.yml", yaml)));
        assertThat(failure).isInstanceOf(IllegalArgumentException.class);
        assertThat(failure.getCause()).isNull();
        assertThat(failure.getMessage())
                .contains("YAML configuration resource custom.yml")
                .contains("at line 4 column 1")
                .contains("invalid YAML")
                .doesNotContain("argusgate.routes")
                .doesNotContain("INFO");
    }

    @Test
    void credentialsNearSyntaxOrDuplicateErrorsNeverLeakInMessageOrCauseChain() {
        String yaml = """
                app:
                  password: test-only-password-value
                  token: test-only-bearer-token
                  api-key: test-only-api-key-value
                  api-key: [unclosed-test-only-secret
                """;
        Throwable failure = catchThrowable(() -> loader.load("secret-config",
                yamlResource("/var/private/dir/secrets.yml", yaml)));
        assertThat(failure).isInstanceOf(IllegalArgumentException.class);
        assertThat(failure.getCause()).isNull();
        assertThat(failure.getMessage())
                .contains("YAML configuration resource secrets.yml")
                .doesNotContain("/var/private/dir")
                .doesNotContain("argusgate.routes")
                .doesNotContain("test-only-password-value")
                .doesNotContain("test-only-bearer-token")
                .doesNotContain("test-only-api-key-value")
                .doesNotContain("unclosed-test-only-secret");
    }

    @Test
    void preservesSpringBootMultiDocumentOrderProfilesAndPlaceholders() throws Exception {
        String yaml = """
                spring:
                  application:
                    name: ${APP_NAME:argusgate}
                ---
                spring:
                  config:
                    activate:
                      on-profile: prod
                argusgate:
                  server:
                    port: 9090
                """;
        Resource resource = yamlResource("application.yml", yaml);
        List<PropertySource<?>> actual = loader.load("application", resource);
        List<PropertySource<?>> expected = new YamlPropertySourceLoader().load("application", resource);

        assertThat(actual).hasSameSizeAs(expected);
        for (int index = 0; index < expected.size(); index++) {
            assertThat(actual.get(index).getName()).isEqualTo(expected.get(index).getName());
            assertThat(actual.get(index).getSource()).isEqualTo(expected.get(index).getSource());
        }
        assertThat(actual.get(0).getProperty("spring.application.name")).isEqualTo("${APP_NAME:argusgate}");
        assertThat(actual.get(1).getProperty("spring.config.activate.on-profile")).isEqualTo("prod");
        assertThat(actual.get(1).getProperty("argusgate.server.port")).isEqualTo(9090);
    }

    private static ByteArrayResource yamlResource(String filename, String content) {
        return new ByteArrayResource(content.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return filename;
            }
        };
    }
}
