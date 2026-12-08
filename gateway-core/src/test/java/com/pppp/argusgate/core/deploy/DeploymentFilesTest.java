package com.pppp.argusgate.core.deploy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Static contract checks for deployment files. They never start Docker, pull images or bind ports.
 */
class DeploymentFilesTest {

    private static final Path ROOT = repositoryRoot();

    @Test
    void dockerfilesBuildReproducibleNonRootImagesWithHealthChecks() throws Exception {
        Map<String, ImageUser> users = Map.of(
                "gateway-core", new ImageUser("10001", "argusgate"),
                "demo-provider", new ImageUser("10002", "demo"));
        for (Map.Entry<String, ImageUser> entry : users.entrySet()) {
            String module = entry.getKey();
            ImageUser user = entry.getValue();
            String dockerfile = Files.readString(ROOT.resolve(module).resolve("Dockerfile"));
            assertThat(dockerfile)
                    .as("%s Dockerfile", module)
                    .contains("FROM maven:3.9.9-eclipse-temurin-17 AS build")
                    .contains("FROM eclipse-temurin:17.0.13_11-jre-jammy")
                    .contains("groupadd --gid " + user.uid() + " " + user.name())
                    .contains("useradd --uid " + user.uid() + " --gid " + user.uid())
                    .contains("--create-home")
                    .containsPattern("(?m)^USER " + user.uid() + ":" + user.uid() + "\\s*$")
                    .doesNotContain("USER root")
                    .contains("HEALTHCHECK")
                    .contains("JAVA_OPTS")
                    .contains("COPY --from=build")
                    .doesNotContain(":latest")
                    .doesNotContain("RUN mvn test");
        }

        String gateway = Files.readString(ROOT.resolve("gateway-core/Dockerfile"));
        assertThat(gateway)
                .contains("/actuator/health/readiness")
                .contains("ARGUSGATE_MANAGEMENT_ADDRESS=0.0.0.0")
                .contains("EXPOSE 8080 18081");
        String demo = Files.readString(ROOT.resolve("demo-provider/Dockerfile"));
        assertThat(demo).contains("http://127.0.0.1:8082/echo").contains("EXPOSE 8082");
    }

    @Test
    void composeDefinesTheWholeLocalStackWithPinnedImagesAndLoopbackPorts() throws Exception {
        Map<String, Object> compose = yaml(ROOT.resolve("deploy/docker-compose.yml"));
        assertThat(compose).containsEntry("name", "argusgate");
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> services =
                (Map<String, Map<String, Object>>) compose.get("services");
        assertThat(services).containsKeys("nacos", "redis", "gateway-core", "demo-provider-a",
                "demo-provider-b", "prometheus");

        for (Map.Entry<String, Map<String, Object>> entry : services.entrySet()) {
            String service = entry.getKey();
            Map<String, Object> definition = entry.getValue();
            assertThat((String) definition.get("image")).as("%s image", service)
                    .isNotBlank().doesNotEndWith(":latest");
            if (!service.startsWith("demo-provider") && !service.equals("gateway-core")) {
                assertThat(definition).as("%s healthcheck", service).containsKey("healthcheck");
                assertThat(healthcheckTest(definition)).as("%s healthcheck command", service)
                        .doesNotContain("sleep").containsAnyOf("curl", "redis-cli", "/dev/tcp", "wget", "promtool");
            }
            assertThat(definition).as("%s restart policy", service).containsEntry("restart", "no");
            for (String mapping : ports(definition)) {
                assertThat(mapping).as("%s port %s", service, mapping).startsWith("127.0.0.1:");
            }
        }

        @SuppressWarnings("unchecked")
        Map<String, String> gatewayEnvironment = (Map<String, String>) services.get("gateway-core").get("environment");
        assertThat(gatewayEnvironment)
                .containsEntry("ARGUSGATE_MANAGEMENT_ADDRESS", "0.0.0.0")
                .containsEntry("ARGUSGATE_MANAGEMENT_PORT", "18081")
                .containsEntry("ARGUSGATE_REDIS_FAILURE_MODE", "FAIL_OPEN");
        assertThat(ports(services.get("gateway-core"))).contains("127.0.0.1:8080:8080", "127.0.0.1:18081:18081");

        assertThat(services.get("nacos").get("image")).isEqualTo("nacos/nacos-server:v3.3.0");
        assertThat(services.get("redis").get("image")).isEqualTo("redis:8.12.0-alpine");
        assertThat(services.get("prometheus").get("image")).isEqualTo("prom/prometheus:v3.1.0");
        assertThat(services.get("gateway-core").get("stop_grace_period")).isEqualTo("25s");

        String composeText = Files.readString(ROOT.resolve("deploy/docker-compose.yml"));
        assertThat(composeText).doesNotContain(":latest").doesNotContain("\n    privileged:")
                .doesNotContain("network_mode: host").doesNotContain("./.env:");
    }

    @Test
    void prometheusScrapesOnlyTheGatewayManagementPlane() throws Exception {
        Map<String, Object> prometheus = yaml(ROOT.resolve("deploy/prometheus/prometheus.yml"));
        @SuppressWarnings("unchecked")
        Map<String, Object> global = (Map<String, Object>) prometheus.get("global");
        assertThat(global).containsEntry("scrape_interval", "15s").containsEntry("scrape_timeout", "5s");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> scrapeConfigs = (List<Map<String, Object>>) prometheus.get("scrape_configs");
        assertThat(scrapeConfigs).hasSize(1);
        Map<String, Object> job = scrapeConfigs.get(0);
        assertThat(job).containsEntry("job_name", "argusgate")
                .containsEntry("metrics_path", "/actuator/prometheus");
        assertThat(job.toString()).contains("gateway-core:18081").doesNotContain(":8080");
    }

    @Test
    void environmentTemplateAndDockerIgnoreDoNotContainRealSecrets() throws Exception {
        String template = Files.readString(ROOT.resolve("deploy/.env.example"));
        assertThat(template).contains("NACOS_PASSWORD=<", "REDIS_PASSWORD=<",
                "ARGUSGATE_DEMO_API_KEY_HASH=<").doesNotContainPattern("[0-9a-f]{64}")
                .doesNotContain("nacos/nacos-server").doesNotContain("password=");
        String ignore = Files.readString(ROOT.resolve(".dockerignore"));
        assertThat(ignore).contains("**/target", "deploy/.env", ".git");
    }

    private static Map<String, Object> yaml(Path file) throws IOException {
        try (var reader = Files.newBufferedReader(file)) {
            return new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
        }
    }

    /** Resolves the repository root from any working directory below it (module or IDE). */
    private static Path repositoryRoot() {
        Path candidate = Path.of("").toAbsolutePath().normalize();
        while (candidate != null) {
            if (Files.isRegularFile(candidate.resolve("pom.xml"))
                    && Files.isRegularFile(candidate.resolve("gateway-core/Dockerfile"))
                    && Files.isRegularFile(candidate.resolve("deploy/docker-compose.yml"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        throw new IllegalStateException("cannot locate repository root from " + Path.of("").toAbsolutePath());
    }

    private record ImageUser(String uid, String name) {
    }

    @SuppressWarnings("unchecked")
    private static String healthcheckTest(Map<String, Object> definition) {
        Map<String, Object> healthcheck = (Map<String, Object>) definition.get("healthcheck");
        Object test = healthcheck.get("test");
        return test == null ? "" : test.toString();
    }

    @SuppressWarnings("unchecked")
    private static List<String> ports(Map<String, Object> definition) {
        Object ports = definition.get("ports");
        return ports == null ? List.of() : (List<String>) ports;
    }
}
