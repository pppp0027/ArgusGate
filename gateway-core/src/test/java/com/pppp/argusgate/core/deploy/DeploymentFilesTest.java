package com.pppp.argusgate.core.deploy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
                "gateway-center", new ImageUser("10003", "argusgate-center"),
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
        String center = Files.readString(ROOT.resolve("gateway-center/Dockerfile"));
        assertThat(center)
                .contains("/actuator/health/readiness")
                .contains("EXPOSE 8081")
                .doesNotContain("ARGUSGATE_CENTER_ADMIN_TOKEN")
                .doesNotContain("ARGUSGATE_CENTER_DB_PASSWORD")
                .doesNotContain("NACOS_PASSWORD");
    }

    @Test
    void composeDefinesTheWholeLocalStackWithPinnedImagesAndLoopbackPorts() throws Exception {
        Map<String, Object> compose = yaml(ROOT.resolve("deploy/docker-compose.yml"));
        assertThat(compose).containsEntry("name", "argusgate");
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> services =
                (Map<String, Map<String, Object>>) compose.get("services");
        assertThat(services).containsKeys("nacos", "redis", "postgres", "gateway-center", "gateway-core",
                "demo-provider-a", "demo-provider-b", "prometheus");

        for (Map.Entry<String, Map<String, Object>> entry : services.entrySet()) {
            String service = entry.getKey();
            Map<String, Object> definition = entry.getValue();
            assertThat((String) definition.get("image")).as("%s image", service)
                    .isNotBlank().doesNotEndWith(":latest");
            if (!service.startsWith("demo-provider") && !service.equals("gateway-core")) {
                assertThat(definition).as("%s healthcheck", service).containsKey("healthcheck");
                assertThat(healthcheckTest(definition)).as("%s healthcheck command", service)
                        .doesNotContain("sleep").containsAnyOf("curl", "redis-cli", "/dev/tcp", "wget",
                                "promtool", "pg_isready");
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
        assertThat(services.get("postgres").get("image")).isEqualTo("postgres:17.2-alpine");
        assertThat(services.get("gateway-center").get("image"))
                .isEqualTo("argusgate/gateway-center:0.1.0-SNAPSHOT");
        assertThat(services.get("prometheus").get("image")).isEqualTo("prom/prometheus:v3.1.0");
        assertThat(services.get("gateway-core").get("stop_grace_period")).isEqualTo("25s");
        assertThat(services.get("gateway-center").get("stop_grace_period")).isEqualTo("30s");

        assertThat(ports(services.get("postgres"))).as("PostgreSQL is not published to the host").isEmpty();
        assertThat(ports(services.get("gateway-center"))).containsExactly("127.0.0.1:8081:8081");
        Map<String, Object> centerDependsOn = (Map<String, Object>) services.get("gateway-center").get("depends_on");
        assertThat(centerDependsOn.keySet()).containsExactlyInAnyOrder("postgres", "nacos");
        for (Object dependency : centerDependsOn.values()) {
            assertThat((Map<String, Object>) dependency).containsEntry("condition", "service_healthy");
        }
        Map<String, String> centerEnvironment =
                (Map<String, String>) services.get("gateway-center").get("environment");
        assertThat(centerEnvironment)
                .containsEntry("ARGUSGATE_CENTER_NACOS_SERVER_ADDR", "nacos:8848")
                .containsEntry("ARGUSGATE_CENTER_DB_URL",
                        "jdbc:postgresql://postgres:5432/${ARGUSGATE_CENTER_DB_NAME:-argusgate_center}")
                .containsEntry("ARGUSGATE_CENTER_NACOS_DATA_ID", "argusgate-gateway.json");
        assertThat(centerEnvironment).doesNotContainKeys("ARGUSGATE_CENTER_ADMIN_TOKEN");

        @SuppressWarnings("unchecked")
        Map<String, Object> volumes = (Map<String, Object>) compose.get("volumes");
        assertThat(volumes).containsKeys("nacos-data", "postgres-data", "prometheus-data");

        String composeText = Files.readString(ROOT.resolve("deploy/docker-compose.yml"));
        assertThat(composeText).doesNotContain(":latest").doesNotContain("\n    privileged:")
                .doesNotContain("network_mode: host").doesNotContain("./.env:");
    }

    @Test
    void bothExistingDemoContainersExportDubboInternallyUnderOneIndependentServiceName() throws Exception {
        Map<String, Object> compose = yaml(ROOT.resolve("deploy/docker-compose.yml"));
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> services = (Map<String, Map<String, Object>>) compose.get("services");
        for (String name : List.of("demo-provider-a", "demo-provider-b")) {
            @SuppressWarnings("unchecked")
            Map<String, String> environment = (Map<String, String>) services.get(name).get("environment");
            assertThat(environment).containsEntry("DEMO_DUBBO_ENABLED", "true")
                    .containsEntry("DEMO_DUBBO_PORT", "20880")
                    .containsEntry("DEMO_DUBBO_SERVICE_NAME", "demo-dubbo-provider")
                    .containsEntry("DEMO_NACOS_PORT", "8082");
            assertThat(ports(services.get(name))).noneMatch(port -> port.endsWith(":20880"));
        }
        assertThat(services.keySet()).filteredOn(name -> name.startsWith("demo-provider")).hasSize(2);
        assertThat((Map<String, String>) services.get("demo-provider-a").get("environment"))
                .containsEntry("DEMO_SERVICE_VERSION", "v1");
        assertThat((Map<String, String>) services.get("demo-provider-b").get("environment"))
                .containsEntry("DEMO_SERVICE_VERSION", "v2");
    }

    @Test
    @SuppressWarnings("unchecked")
    void sdkMigrationKeepsExistingDemoEnvironmentMappingsAndWeights() throws Exception {
        Map<String, Object> application = yaml(ROOT.resolve("demo-provider/src/main/resources/application.yml"));
        Map<String, Object> argusgate = (Map<String, Object>) application.get("argusgate");
        Map<String, Object> sdk = (Map<String, Object>) argusgate.get("sdk");
        assertThat(sdk).containsEntry("enabled", "${ARGUSGATE_NACOS_ENABLED:false}")
                .containsEntry("fail-fast", true);
        assertThat((Map<String, Object>) sdk.get("nacos"))
                .containsEntry("server-addr", "${NACOS_SERVER_ADDR:127.0.0.1:8848}")
                .containsEntry("namespace", "${NACOS_NAMESPACE:public}")
                .containsEntry("username", "${NACOS_USERNAME:}")
                .containsEntry("password", "${NACOS_PASSWORD:}");
        assertThat((Map<String, Object>) sdk.get("registration"))
                .containsEntry("group", "${DEMO_NACOS_GROUP:DEFAULT_GROUP}")
                .containsEntry("ip", "${DEMO_NACOS_IP:127.0.0.1}")
                .containsEntry("weight", "${DEMO_NACOS_WEIGHT:1.0}");
        Map<String, Object> demo = (Map<String, Object>) argusgate.get("demo");
        assertThat((Map<String, Object>) demo.get("http"))
                .containsEntry("service-name", "${DEMO_NACOS_SERVICE_NAME:demo-provider}")
                .containsEntry("port", "${DEMO_NACOS_PORT:}");
        assertThat((Map<String, Object>) demo.get("dubbo"))
                .containsEntry("enabled", "${DEMO_DUBBO_ENABLED:false}")
                .containsEntry("service-name", "${DEMO_DUBBO_SERVICE_NAME:demo-dubbo-provider}")
                .containsEntry("port", "${DEMO_DUBBO_PORT:20880}");
        assertThat(argusgate).doesNotContainKey("nacos");

        Map<String, Object> compose = yaml(ROOT.resolve("deploy/docker-compose.yml"));
        Map<String, Map<String, Object>> services = (Map<String, Map<String, Object>>) compose.get("services");
        assertThat((Map<String, String>) services.get("demo-provider-a").get("environment"))
                .containsEntry("DEMO_NACOS_WEIGHT", "5.0");
        assertThat((Map<String, String>) services.get("demo-provider-b").get("environment"))
                .containsEntry("DEMO_NACOS_WEIGHT", "1.0");
    }

    @Test
    void sdkOwnsNacosAdapterAndDemoProductionSourcesDoNotReferenceNacosTypes() throws Exception {
        String sdk = Files.readString(ROOT.resolve("gateway-sdk/pom.xml"));
        assertThat(sdk).contains("<artifactId>nacos-client</artifactId>", "<version>3.3.0</version>")
                .doesNotContain("<artifactId>gateway-core</artifactId>", "<artifactId>gateway-center</artifactId>",
                        "<artifactId>gateway-model</artifactId>", "<artifactId>dubbo</artifactId>",
                        "<groupId>io.netty</groupId>", "<groupId>org.springframework.cloud</groupId>",
                        "<artifactId>spring-boot-starter-web</artifactId>");
        String demo = Files.readString(ROOT.resolve("demo-provider/pom.xml"));
        assertThat(demo).contains("<artifactId>gateway-sdk</artifactId>")
                .doesNotContain("<artifactId>nacos-client</artifactId>");
        try (var sources = Files.walk(ROOT.resolve("demo-provider/src/main/java"))) {
            for (Path source : sources.filter(path -> path.toString().endsWith(".java")).toList()) {
                assertThat(Files.readString(source)).as("%s has no Nacos SDK types", source)
                        .doesNotContain("com.alibaba.nacos");
            }
        }
    }

    @Test
    void nacosExampleAllowsOnlyTheFourConfiguredDemoRpcMethodsAndKeepsKeyUnusable() throws Exception {
        JsonNode config = new ObjectMapper().readTree(ROOT.resolve("deploy/nacos/argusgate-gateway.json").toFile());
        assertThat(config.path("schemaVersion").intValue()).isEqualTo(1);
        assertThat(config.path("routes")).hasSize(5);
        Set<String> methods = Set.of("echo", "add", "fail", "delay");
        for (JsonNode route : config.path("routes")) {
            if (!route.has("dubbo")) {
                assertThat(route.path("route-id").textValue()).isEqualTo("demo-http");
                assertThat(route.path("upstream-uri").textValue()).isEqualTo("lb://demo-provider");
                JsonNode gray = route.path("gray");
                assertThat(gray.path("baseline-version").textValue()).isEqualTo("v1");
                assertThat(gray.path("candidate-version").textValue()).isEqualTo("v2");
                assertThat(gray.path("candidate-basis-points").intValue()).isEqualTo(1000);
                assertThat(gray.path("key").textValue()).isEqualTo("API_KEY_ID");
                assertThat(gray.path("fallback").textValue()).isEqualTo("BASELINE");
                assertThat(gray.has("header-name")).isFalse();
                continue;
            }
            JsonNode dubbo = route.path("dubbo");
            String method = dubbo.path("method").textValue();
            assertThat(methods).contains(method);
            assertThat(route.path("route-id").textValue()).isEqualTo("demo-dubbo-" + method);
            assertThat(route.path("path-pattern").textValue()).isEqualTo("/api/dubbo/" + method);
            assertThat(route.has("upstream-uri")).isFalse();
            assertThat(route.path("strip-prefix").intValue()).isZero();
            assertThat(route.path("methods").toString()).isEqualTo("[\"POST\"]");
            assertThat(route.path("auth-policy").textValue()).isEqualTo("API_KEY");
            assertThat(dubbo.path("service").textValue()).isEqualTo("demo-dubbo-provider");
            assertThat(dubbo.path("interface").textValue()).isEqualTo("com.pppp.argusgate.demo.dubbo.DemoEchoService");
            String signature = switch (method) {
                case "echo" -> "[\"java.lang.String\"]";
                case "add" -> "[\"int\",\"int\"]";
                case "delay" -> "[\"long\"]";
                default -> "[]";
            };
            assertThat(dubbo.path("parameter-types").toString()).isEqualTo(signature);
            if (method.equals("delay")) {
                assertThat(route.path("resilience").path("timeout-ms").intValue()).isEqualTo(100);
            }
        }
        JsonNode key = config.path("api-keys").get(0);
        assertThat(key.path("key-hash").textValue()).startsWith("REPLACE_").doesNotMatch("[0-9a-f]{64}");
        java.util.Set<String> allowed = new java.util.HashSet<>();
        key.path("allowed-routes").forEach(route -> allowed.add(route.textValue()));
        assertThat(allowed).containsExactlyInAnyOrder("demo-http", "demo-dubbo-echo", "demo-dubbo-add",
                "demo-dubbo-fail", "demo-dubbo-delay");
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
                "ARGUSGATE_DEMO_API_KEY_HASH=<", "ARGUSGATE_CENTER_DB_PASSWORD=<",
                "ARGUSGATE_CENTER_ADMIN_TOKEN_HASH=<")
                .doesNotContainPattern("[0-9a-f]{64}")
                .doesNotContainPattern("(?m)^\\s*ARGUSGATE_CENTER_ADMIN_TOKEN\\s*=")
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
